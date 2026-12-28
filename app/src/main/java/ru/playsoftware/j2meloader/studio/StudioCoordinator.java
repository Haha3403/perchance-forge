package ru.playsoftware.j2meloader.studio;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import ru.playsoftware.j2meloader.util.FileUtils;

public final class StudioCoordinator {
	public interface CoordinatorListener {
		void onWakeAgentRequested(String targetAgentId, String message, String reason);
		void onSpawnPeerRequested(String reason, String suggestedRole, String initialTask);
		void onTellAgentRequested(String fromAgentId, String toAgentId, String message);
		void onTrimExcessTabsRequested(int minKeepCount);
		void onTeamMessagePosted(JSONObject message, boolean deliverToChat);
		void onGoalDirectivePushRequested(String targetMode, String directiveText);
		void onStateUpdated();
	}

	public static final class AgentInfo {
		public final String agentId;
		public String role;
		public String url = "";
		public String currentTask = "";
		public String status = "STANDBY"; // ACTIVE, STANDBY, SLEEPING, TIMED_OUT, CLOSED
		public long lastHeartbeatMs;
		public int consecutiveFailures;

		AgentInfo(String agentId, String role) {
			this.agentId = agentId;
			this.role = role;
			this.lastHeartbeatMs = System.currentTimeMillis();
		}

		JSONObject toJson(String controllerOwner, long now) throws JSONException {
			JSONObject o = new JSONObject();
			o.put("agentId", agentId);
			o.put("role", role);
			o.put("url", url);
			o.put("task", currentTask);
			o.put("status", status);
			o.put("isController", agentId.equals(controllerOwner));
			o.put("idleSec", Math.max(0L, (now - lastHeartbeatMs) / 1000L));
			o.put("failures", consecutiveFailures);
			return o;
		}
	}

	public static final class ResourceLock {
		public final String resource;
		public final String ownerAgentId;
		public long expiresAtMs;

		ResourceLock(String resource, String ownerAgentId, long expiresAtMs) {
			this.resource = resource;
			this.ownerAgentId = ownerAgentId;
			this.expiresAtMs = expiresAtMs;
		}
	}

	public static final int MIN_LIVE_AGENTS = 2;

	private static StudioCoordinator instance;

	private final Context appContext;
	private final Map<String, AgentInfo> agents = new LinkedHashMap<>();
	private final Map<String, ResourceLock> resourceLocks = new LinkedHashMap<>();
	private final List<JSONObject> notices = Collections.synchronizedList(new LinkedList<>());
	private final Map<String, JSONObject> pendingApprovals = new LinkedHashMap<>();
	private final CopyOnWriteArrayList<CoordinatorListener> listeners = new CopyOnWriteArrayList<>();
	private final List<JSONObject> teamMessages = Collections.synchronizedList(new LinkedList<>());
	private final Map<String, Integer> teamReadCursor = new LinkedHashMap<>();
	private final Map<String, JSONObject> blackboard = new LinkedHashMap<>();
	private final AtomicInteger seq = new AtomicInteger(1);
	private final AtomicInteger teamMsgSeq = new AtomicInteger(1);

	private String controllerOwner = "";
	private long controllerLeaseUntilMs = 0L;
	private long lastAutoWakeMs = 0L;
	private long lastRamAlertMs = 0L;
	private long lastDirectiveSentMs = 0L;
	private int directiveSentCount = 0;

	private JSONObject missionBoard;
	private JSONArray automations;

	private StudioCoordinator(Context context) {
		this.appContext = context.getApplicationContext();
		StageManager.ensureStudioDirectories(this.appContext);
		loadMissionBoard();
		loadAutomations();
		loadBlackboard();
	}

	public static synchronized StudioCoordinator getInstance(Context context) {
		if (instance == null) {
			instance = new StudioCoordinator(context);
		}
		return instance;
	}

	public void addListener(CoordinatorListener l) {
		if (l != null) {
			listeners.addIfAbsent(l);
		}
	}

	public void removeListener(CoordinatorListener l) {
		listeners.remove(l);
	}

	public synchronized void registerAgent(String agentId, String role, String url) {
		if (agentId == null || agentId.isEmpty()) {
			return;
		}
		AgentInfo info = agents.get(agentId);
		if (info == null) {
			info = new AgentInfo(agentId, role == null || role.isEmpty() ? "worker" : role);
			agents.put(agentId, info);
		} else if (role != null && !role.isEmpty()) {
			info.role = role;
		}
		if (url != null) {
			info.url = url;
		}
		info.status = "STANDBY";
		info.lastHeartbeatMs = System.currentTimeMillis();
		if (controllerOwner.isEmpty() || !isAgentAlive(controllerOwner)) {
			grantControllerInternal(agentId);
		} else if (agentId.equals(controllerOwner)) {
			info.status = "ACTIVE";
		}
		notifyState();
	}

	public synchronized void markAgentClosed(String agentId) {
		if (agentId == null) {
			return;
		}
		AgentInfo info = agents.remove(agentId);
		releaseAllForAgentInternal(agentId);
		if (agentId.equals(controllerOwner)) {
			controllerOwner = "";
			controllerLeaseUntilMs = 0L;
			promoteNextAgent("Tab " + agentId + " da dong");
		} else if (info != null) {
			checkMinQuorum("Tab " + agentId + " da dong");
		}
		notifyState();
	}

	public synchronized void setAgentSleeping(String agentId, boolean sleeping) {
		AgentInfo info = agents.get(agentId);
		if (info != null) {
			info.status = sleeping ? "SLEEPING" : (agentId.equals(controllerOwner) ? "ACTIVE" : "STANDBY");
			notifyState();
		}
	}

	public synchronized void heartbeat(String agentId, String task) {
		if (agentId == null || agentId.isEmpty() || "local".equals(agentId)) {
			return;
		}
		AgentInfo info = agents.get(agentId);
		if (info == null) {
			info = new AgentInfo(agentId, "worker");
			agents.put(agentId, info);
		}
		info.lastHeartbeatMs = System.currentTimeMillis();
		info.consecutiveFailures = 0;
		if (task != null && !task.isEmpty()) {
			info.currentTask = task;
		}
		if (controllerOwner.isEmpty()) {
			grantControllerInternal(agentId);
		} else if (agentId.equals(controllerOwner)) {
			info.status = "ACTIVE";
			controllerLeaseUntilMs = System.currentTimeMillis() + getLeaseDurationMs();
		} else if ("TIMED_OUT".equals(info.status) || "SLEEPING".equals(info.status)) {
			info.status = "STANDBY";
		}
		notifyState();
	}

	public synchronized String getControllerOwner() {
		return controllerOwner;
	}

	public synchronized JSONObject claimController(String agentId, boolean force) {
		JSONObject res = new JSONObject();
		try {
			if (agentId == null || agentId.isEmpty() || "local".equals(agentId)) {
				res.put("ok", true);
				res.put("owner", controllerOwner);
				return res;
			}
			long now = System.currentTimeMillis();
			if (force || controllerOwner.isEmpty() || controllerOwner.equals(agentId)
					|| now > controllerLeaseUntilMs || !isAgentAlive(controllerOwner)) {
				if (!controllerOwner.isEmpty() && !controllerOwner.equals(agentId)) {
					releaseAllForAgentInternal(controllerOwner);
				}
				grantControllerInternal(agentId);
				res.put("ok", true);
				res.put("owner", controllerOwner);
				res.put("leaseSec", getLeaseDurationMs() / 1000L);
				notifyState();
				return res;
			}
			res.put("ok", false);
			res.put("error", "CONTROLLER_LOCKED_BY_PEER");
			res.put("owner", controllerOwner);
			res.put("retryAfterMs", Math.max(500L, controllerLeaseUntilMs - now));
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject checkAndRenewController(String agentId) {
		if (agentId == null || agentId.isEmpty() || "local".equals(agentId)) {
			return null;
		}
		long now = System.currentTimeMillis();
		if (controllerOwner.isEmpty() || now > controllerLeaseUntilMs || !isAgentAlive(controllerOwner)) {
			if (!controllerOwner.isEmpty() && !controllerOwner.equals(agentId)) {
				releaseAllForAgentInternal(controllerOwner);
			}
			grantControllerInternal(agentId);
			return null;
		}
		if (controllerOwner.equals(agentId)) {
			controllerLeaseUntilMs = now + getLeaseDurationMs();
			AgentInfo info = agents.get(agentId);
			if (info != null) {
				info.lastHeartbeatMs = now;
				info.status = "ACTIVE";
			}
			return null;
		}
		AgentInfo ownerInfo = agents.get(controllerOwner);
		JSONObject err = new JSONObject();
		try {
			err.put("ok", false);
			err.put("error", "CONTROLLER_LOCKED_BY_PEER");
			err.put("owner", controllerOwner);
			err.put("ownerTask", ownerInfo != null ? ownerInfo.currentTask : "");
			err.put("retryAfterMs", Math.max(1000L, controllerLeaseUntilMs - now));
		} catch (JSONException ignored) {
		}
		return err;
	}

	public synchronized JSONObject acquireResourceLock(String agentId, String resourceKey, long ttlMs) {
		if (agentId == null || agentId.isEmpty() || "local".equals(agentId)
				|| resourceKey == null || resourceKey.isEmpty()) {
			return null;
		}
		pruneExpiredLocks();
		ResourceLock existing = resourceLocks.get(resourceKey);
		long now = System.currentTimeMillis();
		long ttl = Math.max(5000L, Math.min(120000L, ttlMs));
		if (existing == null || existing.ownerAgentId.equals(agentId) || !isAgentAlive(existing.ownerAgentId)) {
			resourceLocks.put(resourceKey, new ResourceLock(resourceKey, agentId, now + ttl));
			notifyState();
			return null;
		}
		JSONObject err = new JSONObject();
		try {
			err.put("ok", false);
			err.put("error", "LOCKED_BY_PEER");
			err.put("resource", resourceKey);
			err.put("owner", existing.ownerAgentId);
			err.put("retryAfterMs", Math.max(1000L, existing.expiresAtMs - now));
		} catch (JSONException ignored) {
		}
		return err;
	}

	public synchronized void releaseResourceLock(String agentId, String resourceKey) {
		if (resourceKey == null || resourceKey.isEmpty()) {
			return;
		}
		ResourceLock existing = resourceLocks.get(resourceKey);
		if (existing != null && ("local".equals(agentId) || existing.ownerAgentId.equals(agentId))) {
			resourceLocks.remove(resourceKey);
			notifyState();
		}
	}

	public synchronized void releaseAllForAgent(String agentId) {
		releaseAllForAgentInternal(agentId);
		notifyState();
	}

	public synchronized JSONObject handoff(String fromAgentId, String toAgentId, String summary) {
		JSONObject res = new JSONObject();
		try {
			String target = (toAgentId == null || toAgentId.trim().isEmpty())
					? findNextHealthyAgent(fromAgentId)
					: toAgentId.trim();
			if (target == null || target.isEmpty() || !agents.containsKey(target)) {
				res.put("ok", false);
				res.put("error", "Target agent not available for handoff");
				return res;
			}
			releaseAllForAgentInternal(fromAgentId);
			grantControllerInternal(target);
			String note = nowStr() + " [" + safe(fromAgentId) + " -> " + target + "] " + safe(summary);
			appendHandoffNote(note);
			addNotice("DONE", "Chuyen quyen: " + safe(fromAgentId) + " -> " + target);
			sendTeamMessage(fromAgentId, target, "handoff", "handoff", "", safe(summary), null, false);
			String wakeMsg = buildWakeMessage(target, "Ban giao tu " + safe(fromAgentId) + ": " + safe(summary));
			for (CoordinatorListener l : listeners) {
				l.onWakeAgentRequested(target, wakeMsg, "handoff");
			}
			res.put("ok", true);
			res.put("newController", target);
			res.put("summary", note);
			notifyState();
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized void forceSwitchController(String toAgentId, String reason) {
		if (!agents.containsKey(toAgentId)) {
			return;
		}
		if (!controllerOwner.isEmpty()) {
			releaseAllForAgentInternal(controllerOwner);
		}
		grantControllerInternal(toAgentId);
		appendHandoffNote(nowStr() + " [User -> " + toAgentId + "] " + safe(reason));
		notifyState();
	}

	public synchronized void tickWatchdog() {
		long now = System.currentTimeMillis();
		pruneExpiredLocks();

		// 1. Check RAM & protect device (>80% alerts & trims excess tabs keeping >=2)
		JSONObject sys = StudioSystemMonitor.snapshot(appContext);
		if (sys.optBoolean("ramOver80", false)) {
			if (now - lastRamAlertMs > 20000L) {
				lastRamAlertMs = now;
				addNotice("STORAGE_RAM", "RAM cao (" + sys.optInt("ramUsedPercent") + "%) — dung script phu & cat tab thua");
				StudioBridgeServer.getInstance(appContext).triggerEmergencyStopIfOverloaded();
				for (CoordinatorListener l : listeners) {
					l.onTrimExcessTabsRequested(MIN_LIVE_AGENTS);
				}
			}
		} else if (sys.optBoolean("ramOver70", false)) {
			for (AgentInfo info : agents.values()) {
				if (!info.agentId.equals(controllerOwner) && !isSecondWatcher(info.agentId)
						&& "STANDBY".equals(info.status)) {
					info.status = "SLEEPING";
				}
			}
		}

		// 2. Check Controller Lease timeout -> auto release & wake peer!
		if (!controllerOwner.isEmpty() && now > controllerLeaseUntilMs) {
			AgentInfo expired = agents.get(controllerOwner);
			if (expired != null) {
				expired.status = "TIMED_OUT";
			}
			String prev = controllerOwner;
			releaseAllForAgentInternal(prev);
			controllerOwner = "";
			promoteNextAgent("Het gio im lang (" + prev + ")");
		}

		// 3. Check periodic automations
		tickAutomations(now, sys);

		// 4. Periodic Goal Directive Re-injector
		tickGoalDirective(now, sys);
	}

	private void promoteNextAgent(String reason) {
		String next = findNextHealthyAgent(null);
		if (next != null) {
			grantControllerInternal(next);
			String note = nowStr() + " [Auto -> " + next + "] " + reason;
			appendHandoffNote(note);
			addNotice("DONE", "Tu chuyen quyen sang " + next + " (" + reason + ")");
			String wakeMsg = buildWakeMessage(next, reason);
			for (CoordinatorListener l : listeners) {
				l.onWakeAgentRequested(next, wakeMsg, reason);
			}
		} else {
			checkMinQuorum(reason);
		}
	}

	private void checkMinQuorum(String reason) {
		long now = System.currentTimeMillis();
		if (countLiveAgents() < MIN_LIVE_AGENTS && (now - lastAutoWakeMs) > 12000L) {
			JSONObject sys = StudioSystemMonitor.snapshot(appContext);
			if (!sys.optBoolean("ramOver80", false)) {
				lastAutoWakeMs = now;
				for (CoordinatorListener l : listeners) {
					l.onSpawnPeerRequested(reason, "backup", "Doc goal() va giu ket noi dong doi");
				}
			}
		}
	}

	private int countLiveAgents() {
		int c = 0;
		for (AgentInfo a : agents.values()) {
			if (!"CLOSED".equals(a.status) && !"TIMED_OUT".equals(a.status)) {
				c++;
			}
		}
		return c;
	}

	private boolean isSecondWatcher(String agentId) {
		int idx = 0;
		for (AgentInfo a : agents.values()) {
			if (!a.agentId.equals(controllerOwner) && !"CLOSED".equals(a.status)) {
				if (idx == 0 && a.agentId.equals(agentId)) {
					return true;
				}
				idx++;
			}
		}
		return false;
	}

	private String findNextHealthyAgent(String excludeId) {
		for (AgentInfo a : agents.values()) {
			if (!a.agentId.equals(excludeId)
					&& !"CLOSED".equals(a.status)
					&& !"TIMED_OUT".equals(a.status)) {
				return a.agentId;
			}
		}
		return null;
	}

	private boolean isAgentAlive(String agentId) {
		AgentInfo a = agents.get(agentId);
		return a != null && !"CLOSED".equals(a.status) && !"TIMED_OUT".equals(a.status);
	}

	private void grantControllerInternal(String agentId) {
		for (AgentInfo a : agents.values()) {
			if ("ACTIVE".equals(a.status) && !a.agentId.equals(agentId)) {
				a.status = "STANDBY";
			}
		}
		controllerOwner = agentId;
		controllerLeaseUntilMs = System.currentTimeMillis() + getLeaseDurationMs();
		AgentInfo target = agents.get(agentId);
		if (target != null) {
			target.status = "ACTIVE";
			target.lastHeartbeatMs = System.currentTimeMillis();
		}
	}

	private void releaseAllForAgentInternal(String agentId) {
		if (agentId == null) {
			return;
		}
		Iterator<Map.Entry<String, ResourceLock>> it = resourceLocks.entrySet().iterator();
		while (it.hasNext()) {
			if (agentId.equals(it.next().getValue().ownerAgentId)) {
				it.remove();
			}
		}
	}

	private void pruneExpiredLocks() {
		long now = System.currentTimeMillis();
		Iterator<Map.Entry<String, ResourceLock>> it = resourceLocks.entrySet().iterator();
		while (it.hasNext()) {
			ResourceLock lock = it.next().getValue();
			if (now > lock.expiresAtMs || !isAgentAlive(lock.ownerAgentId)) {
				it.remove();
			}
		}
	}

	public long getLeaseDurationMs() {
		return StudioPreferences.getLeaseTimeoutSec(appContext) * 1000L;
	}

	public synchronized JSONObject getRosterSnapshot() {
		long now = System.currentTimeMillis();
		pruneExpiredLocks();
		JSONObject res = new JSONObject();
		try {
			res.put("ok", true);
			res.put("controllerOwner", controllerOwner);
			res.put("controllerLeaseRemainingSec", controllerOwner.isEmpty() ? 0L : Math.max(0L, (controllerLeaseUntilMs - now) / 1000L));
			res.put("minKeepTabs", MIN_LIVE_AGENTS);
			JSONArray arr = new JSONArray();
			for (AgentInfo a : agents.values()) {
				arr.put(a.toJson(controllerOwner, now));
			}
			res.put("agents", arr);
			JSONArray locks = new JSONArray();
			for (ResourceLock l : resourceLocks.values()) {
				JSONObject lo = new JSONObject();
				lo.put("resource", l.resource);
				lo.put("owner", l.ownerAgentId);
				lo.put("expiresInSec", Math.max(0L, (l.expiresAtMs - now) / 1000L));
				locks.put(lo);
			}
			res.put("locks", locks);
		} catch (Exception ignored) {
		}
		return res;
	}

	// --- Shared Mission Board ---
	private void loadMissionBoard() {
		try {
			File f = StageManager.getMissionBoardFile();
			if (f.isFile()) {
				missionBoard = new JSONObject(FileUtils.getText(f.getAbsolutePath()));
				return;
			}
		} catch (Exception ignored) {
		}
		missionBoard = new JSONObject();
		try {
			missionBoard.put("goal", "Thu nghiem mo tap, ket noi game va phoi hop nhom AI.");
			missionBoard.put("checklist", new JSONArray());
			missionBoard.put("findings", new JSONArray());
			missionBoard.put("handoffNotes", new JSONArray());
			missionBoard.put("updatedAt", nowStr());
		} catch (JSONException ignored) {
		}
	}

	private void saveMissionBoard() {
		try {
			missionBoard.put("updatedAt", nowStr());
			File f = StageManager.getMissionBoardFile();
			File parent = f.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			FileUtils.writeText(f, missionBoard.toString(2));
		} catch (Exception ignored) {
		}
	}

	public synchronized JSONObject getMissionBoard() {
		try {
			JSONObject copy = new JSONObject(missionBoard.toString());
			copy.put("ok", true);
			return copy;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject setMissionGoal(String goal, JSONArray checklist) {
		try {
			if (goal != null) {
				missionBoard.put("goal", goal.trim());
			}
			if (checklist != null) {
				missionBoard.put("checklist", checklist);
			}
			saveMissionBoard();
			notifyState();
			return getMissionBoard();
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject updateTask(String id, String title, String status, String owner, String note) {
		try {
			JSONArray list = missionBoard.optJSONArray("checklist");
			if (list == null) {
				list = new JSONArray();
				missionBoard.put("checklist", list);
			}
			String taskId = (id == null || id.trim().isEmpty()) ? ("t_" + seq.getAndIncrement()) : id.trim();
			JSONObject found = null;
			for (int i = 0; i < list.length(); i++) {
				JSONObject item = list.optJSONObject(i);
				if (item != null && taskId.equals(item.optString("id"))) {
					found = item;
					break;
				}
			}
			if (found == null) {
				found = new JSONObject();
				found.put("id", taskId);
				list.put(found);
			}
			if (title != null && !title.isEmpty()) found.put("title", title);
			if (status != null && !status.isEmpty()) found.put("status", status);
			if (owner != null && !owner.isEmpty()) found.put("owner", owner);
			if (note != null) found.put("note", note);
			found.put("updatedAt", nowStr());
			saveMissionBoard();
			notifyState();
			return getMissionBoard();
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject addFinding(String agentId, String text) {
		try {
			if (text != null && !text.trim().isEmpty()) {
				JSONArray findings = missionBoard.optJSONArray("findings");
				if (findings == null) {
					findings = new JSONArray();
					missionBoard.put("findings", findings);
				}
				findings.put(nowStr() + " [" + safe(agentId) + "] " + text.trim());
				while (findings.length() > 30) {
					findings.remove(0);
				}
				saveMissionBoard();
				notifyState();
			}
			return getMissionBoard();
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	private void appendHandoffNote(String note) {
		try {
			JSONArray arr = missionBoard.optJSONArray("handoffNotes");
			if (arr == null) {
				arr = new JSONArray();
				missionBoard.put("handoffNotes", arr);
			}
			arr.put(note);
			while (arr.length() > 20) {
				arr.remove(0);
			}
			saveMissionBoard();
		} catch (Exception ignored) {
		}
	}

	// --- Notices & Approval Queue ---
	public void addNotice(String level, String message) {
		try {
			JSONObject n = new JSONObject();
			n.put("id", "n_" + seq.getAndIncrement());
			n.put("level", safe(level)); // DONE, ERROR, APPROVAL, STORAGE_RAM
			n.put("message", safe(message));
			n.put("ts", nowStr());
			synchronized (notices) {
				notices.add(0, n);
				while (notices.size() > 40) {
					notices.remove(notices.size() - 1);
				}
			}
			notifyState();
		} catch (Exception ignored) {
		}
	}

	public List<JSONObject> getNotices() {
		synchronized (notices) {
			return new ArrayList<>(notices);
		}
	}

	public synchronized JSONObject submitApproval(String type, String title, String summary, String requestedBy, JSONObject payload) {
		try {
			String id = "apr_" + seq.getAndIncrement();
			JSONObject item = new JSONObject();
			item.put("id", id);
			item.put("type", safe(type));
			item.put("title", safe(title));
			item.put("summary", safe(summary));
			item.put("requestedBy", safe(requestedBy));
			item.put("payload", payload != null ? payload : new JSONObject());
			item.put("status", "PENDING");
			item.put("ts", nowStr());
			pendingApprovals.put(id, item);
			addNotice("APPROVAL", "Can duyet [" + title + "] tu " + safe(requestedBy));
			return item;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized List<JSONObject> getPendingApprovals() {
		List<JSONObject> out = new ArrayList<>();
		for (JSONObject o : pendingApprovals.values()) {
			if ("PENDING".equals(o.optString("status"))) {
				out.add(o);
			}
		}
		return out;
	}

	public synchronized JSONObject resolveApproval(String id, boolean approve) {
		JSONObject item = pendingApprovals.get(id);
		if (item == null) {
			return errorObj("Approval not found: " + id);
		}
		try {
			item.put("status", approve ? "APPROVED" : "REJECTED");
			String type = item.optString("type");
			JSONObject payload = item.optJSONObject("payload");
			if ("automation".equals(type)) {
				if (approve && payload != null) {
					payload.put("approved", true);
					payload.put("enabled", true);
					payload.put("consecutiveFailures", 0);
					automations.put(payload);
					saveAutomations();
				}
				addNotice("DONE", (approve ? "Da duyet kich ban tu dong: " : "Da tu choi: ") + item.optString("title"));
			} else if ("script".equals(type)) {
				String scriptId = payload != null ? payload.optString("scriptId", "") : "";
				if (!scriptId.isEmpty()) {
					StudioScriptEngine.getInstance(appContext).setScriptApproved(scriptId, approve);
				}
				addNotice("DONE", (approve ? "Da duyet script: " : "Da tu choi script: ") + item.optString("title"));
			} else if ("domain".equals(type)) {
				String domain = payload != null ? payload.optString("domain", "") : "";
				if (approve && !domain.isEmpty()) {
					StudioPreferences.approveNetDomain(appContext, domain);
				}
				addNotice("DONE", (approve ? "Da mo quyen ten mien: " : "Da chan ten mien: ") + domain);
			} else if (!approve) {
				addNotice("DONE", "Da tu choi: " + item.optString("title"));
			}
			notifyState();
			return item;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Inter-AI Messaging Bus & Shared Blackboard ---
	public synchronized JSONObject sendTeamMessage(String fromAgentId, String toAgentId,
												   String channel, String type, String replyTo,
												   String text, JSONObject payload, boolean deliverToChat) {
		try {
			int idNum = teamMsgSeq.getAndIncrement();
			String cleanFrom = safe(fromAgentId).isEmpty() ? "system" : safe(fromAgentId);
			String cleanTo = safe(toAgentId).isEmpty() ? "all" : safe(toAgentId);
			String cleanChannel = safe(channel).isEmpty() ? "general" : safe(channel);
			String cleanType = safe(type).isEmpty() ? "chat" : safe(type);

			JSONObject msg = new JSONObject();
			msg.put("seq", idNum);
			msg.put("id", "msg_" + idNum);
			msg.put("from", cleanFrom);
			msg.put("to", cleanTo);
			msg.put("channel", cleanChannel);
			msg.put("type", cleanType);
			msg.put("replyTo", safe(replyTo));
			msg.put("text", safe(text));
			msg.put("payload", payload != null ? payload : new JSONObject());
			msg.put("deliverToChat", deliverToChat);
			msg.put("ts", nowStr());
			msg.put("epochMs", System.currentTimeMillis());

			synchronized (teamMessages) {
				teamMessages.add(msg);
				while (teamMessages.size() > 250) {
					teamMessages.remove(0);
				}
			}
			for (CoordinatorListener l : listeners) {
				try {
					l.onTeamMessagePosted(new JSONObject(msg.toString()), deliverToChat);
				} catch (Exception ignored) {
				}
			}
			notifyState();
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("message", msg);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject pollTeamMessages(String agentId, String channel, int sinceSeq,
												   boolean unreadOnly, int limit) {
		try {
			int readCursor = (agentId != null && !agentId.isEmpty())
					? (teamReadCursor.containsKey(agentId) ? teamReadCursor.get(agentId) : 0)
					: 0;
			int minSeq = unreadOnly ? Math.max(sinceSeq, readCursor) : sinceSeq;
			int maxItems = Math.max(1, Math.min(200, limit <= 0 ? 50 : limit));
			JSONArray out = new JSONArray();
			int latestSeq = 0;
			int unreadCount = 0;

			synchronized (teamMessages) {
				for (JSONObject m : teamMessages) {
					int mSeq = m.optInt("seq", 0);
					if (mSeq > latestSeq) latestSeq = mSeq;
					String mTo = m.optString("to", "all");
					String mFrom = m.optString("from", "");
					boolean targetedToMe = "all".equalsIgnoreCase(mTo)
							|| "*".equals(mTo)
							|| (agentId != null && !agentId.isEmpty()
							&& (agentId.equals(mTo) || agentId.equals(mFrom)));
					if (!targetedToMe && agentId != null && !agentId.isEmpty() && !"local".equals(agentId)) {
						continue;
					}
					if (channel != null && !channel.trim().isEmpty() && !channel.equalsIgnoreCase(m.optString("channel"))) {
						continue;
					}
					if (mSeq > readCursor && !mFrom.equals(agentId)) {
						unreadCount++;
					}
					if (mSeq > minSeq) {
						out.put(m);
					}
				}
			}
			if (out.length() > maxItems) {
				JSONArray sliced = new JSONArray();
				for (int i = out.length() - maxItems; i < out.length(); i++) {
					sliced.put(out.get(i));
				}
				out = sliced;
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("messages", out);
			res.put("unreadCount", unreadCount);
			res.put("lastSeq", latestSeq);
			res.put("readCursor", readCursor);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject ackTeamMessages(String agentId, int upToSeq) {
		try {
			if (agentId != null && !agentId.isEmpty()) {
				int prev = teamReadCursor.containsKey(agentId) ? teamReadCursor.get(agentId) : 0;
				int next = upToSeq <= 0 ? Math.max(prev, teamMsgSeq.get() - 1) : Math.max(prev, upToSeq);
				teamReadCursor.put(agentId, next);
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("agentId", safe(agentId));
			res.put("readCursor", agentId != null && teamReadCursor.containsKey(agentId) ? teamReadCursor.get(agentId) : 0);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	private File getBlackboardFile() {
		return new File(StageManager.getStudioRootDir(), "blackboard.json");
	}

	private void loadBlackboard() {
		blackboard.clear();
		try {
			File f = getBlackboardFile();
			if (!f.isFile()) return;
			JSONObject root = new JSONObject(FileUtils.getText(f.getAbsolutePath()));
			Iterator<String> keys = root.keys();
			long now = System.currentTimeMillis();
			while (keys.hasNext()) {
				String k = keys.next();
				JSONObject entry = root.optJSONObject(k);
				if (entry == null) continue;
				long exp = entry.optLong("expiresAtMs", 0L);
				if (exp == 0L || exp > now) {
					blackboard.put(k, entry);
				}
			}
		} catch (Exception ignored) {
		}
	}

	private void saveBlackboard() {
		try {
			JSONObject root = new JSONObject();
			for (Map.Entry<String, JSONObject> e : blackboard.entrySet()) {
				root.put(e.getKey(), e.getValue());
			}
			File f = getBlackboardFile();
			File p = f.getParentFile();
			if (p != null && !p.exists()) {
				//noinspection ResultOfMethodCallIgnored
				p.mkdirs();
			}
			FileUtils.writeText(f, root.toString(2));
		} catch (Exception ignored) {
		}
	}

	public synchronized JSONObject setBlackboard(String agentId, String key, Object value, long ttlSec) {
		try {
			if (key == null || key.trim().isEmpty()) {
				return errorObj("Missing blackboard key");
			}
			String cleanKey = key.trim();
			if (value == null || JSONObject.NULL.equals(value)) {
				blackboard.remove(cleanKey);
			} else {
				JSONObject entry = new JSONObject();
				entry.put("key", cleanKey);
				entry.put("value", value);
				entry.put("owner", safe(agentId));
				entry.put("updatedAt", nowStr());
				entry.put("expiresAtMs", ttlSec > 0 ? (System.currentTimeMillis() + ttlSec * 1000L) : 0L);
				blackboard.put(cleanKey, entry);
			}
			saveBlackboard();
			notifyState();
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("key", cleanKey);
			res.put("value", value == null ? JSONObject.NULL : value);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject getBlackboard(String prefix) {
		try {
			long now = System.currentTimeMillis();
			boolean changed = false;
			Iterator<Map.Entry<String, JSONObject>> it = blackboard.entrySet().iterator();
			while (it.hasNext()) {
				long exp = it.next().getValue().optLong("expiresAtMs", 0L);
				if (exp > 0L && exp <= now) {
					it.remove();
					changed = true;
				}
			}
			if (changed) saveBlackboard();

			JSONObject entries = new JSONObject();
			for (Map.Entry<String, JSONObject> e : blackboard.entrySet()) {
				if (prefix == null || prefix.isEmpty() || e.getKey().startsWith(prefix)) {
					entries.put(e.getKey(), e.getValue());
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("entries", entries);
			res.put("count", entries.length());
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Periodic Goal Directive Re-injector ---
	public synchronized JSONObject getGoalDirectiveStatus() {
		JSONObject res = new JSONObject();
		try {
			boolean enabled = StudioPreferences.isGoalDirectiveEnabled(appContext);
			String text = StudioPreferences.getGoalDirectiveText(appContext);
			int intervalSec = StudioPreferences.getGoalDirectiveIntervalSec(appContext);
			String targetMode = StudioPreferences.getGoalDirectiveTarget(appContext);
			long nextDueSec = 0L;
			if (enabled && !text.trim().isEmpty()) {
				long elapsed = Math.max(0L, System.currentTimeMillis() - lastDirectiveSentMs);
				long remain = Math.max(0L, (intervalSec * 1000L) - elapsed);
				nextDueSec = (remain + 999L) / 1000L;
			}
			res.put("ok", true);
			res.put("enabled", enabled);
			res.put("text", text);
			res.put("intervalSec", intervalSec);
			res.put("targetMode", targetMode);
			res.put("lastSentMs", lastDirectiveSentMs);
			res.put("nextDueSec", nextDueSec);
			res.put("sentCount", directiveSentCount);
		} catch (Exception ignored) {
		}
		return res;
	}

	public synchronized JSONObject setGoalDirectiveConfig(boolean enabled, String text, int intervalSec, String targetMode) {
		StudioPreferences.setGoalDirectiveEnabled(appContext, enabled);
		if (text != null) {
			StudioPreferences.setGoalDirectiveText(appContext, text);
		}
		if (intervalSec > 0) {
			StudioPreferences.setGoalDirectiveIntervalSec(appContext, intervalSec);
		}
		if (targetMode != null && !targetMode.isEmpty()) {
			StudioPreferences.setGoalDirectiveTarget(appContext, targetMode);
		}
		if (enabled && lastDirectiveSentMs == 0L) {
			lastDirectiveSentMs = System.currentTimeMillis();
		}
		notifyState();
		return getGoalDirectiveStatus();
	}

	public synchronized JSONObject triggerGoalDirectiveNow(String reason) {
		String directive = StudioPreferences.getGoalDirectiveText(appContext).trim();
		if (directive.isEmpty()) {
			directive = missionBoard != null ? missionBoard.optString("goal", "").trim() : "";
		}
		if (directive.isEmpty()) {
			return errorObj("Chua co noi dung chi thi muc tieu de gui.");
		}
		String targetMode = StudioPreferences.getGoalDirectiveTarget(appContext);
		String formatted = buildGoalDirectivePayload(directive, reason);
		lastDirectiveSentMs = System.currentTimeMillis();
		directiveSentCount++;
		sendTeamMessage("user", "all", "directive", "directive", "", formatted, null, false);
		for (CoordinatorListener l : listeners) {
			try {
				l.onGoalDirectivePushRequested(targetMode, formatted);
			} catch (Exception ignored) {
			}
		}
		addNotice("DONE", "Da gui chi thi dinh ky #" + directiveSentCount + " (" + targetMode + ")");
		notifyState();
		return getGoalDirectiveStatus();
	}

	private void tickGoalDirective(long now, JSONObject sys) {
		if (!StudioPreferences.isGoalDirectiveEnabled(appContext)) {
			return;
		}
		if (StudioBridgeServer.getInstance(appContext).isEmergencyStopped()
				|| sys.optBoolean("ramOver80", false)) {
			return;
		}
		String directive = StudioPreferences.getGoalDirectiveText(appContext).trim();
		if (directive.isEmpty()) {
			return;
		}
		long intervalMs = StudioPreferences.getGoalDirectiveIntervalSec(appContext) * 1000L;
		if (lastDirectiveSentMs == 0L) {
			lastDirectiveSentMs = now;
			return;
		}
		if ((now - lastDirectiveSentMs) < intervalMs) {
			return;
		}
		String targetMode = StudioPreferences.getGoalDirectiveTarget(appContext);
		String formatted = buildGoalDirectivePayload(directive, "auto_interval");
		lastDirectiveSentMs = now;
		directiveSentCount++;
		for (CoordinatorListener l : listeners) {
			try {
				l.onGoalDirectivePushRequested(targetMode, formatted);
			} catch (Exception ignored) {
			}
		}
		notifyState();
	}

	private String buildGoalDirectivePayload(String directive, String reason) {
		int port = StudioBridgeServer.getInstance(appContext).getPort();
		String goal = missionBoard != null ? missionBoard.optString("goal", "") : "";
		return "[J2ME FORGE - NHAC MUC TIEU & CHI THI DINH KY #" + (directiveSentCount + 1) + "]\n"
				+ "Chi huy hien tai: " + (controllerOwner.isEmpty() ? "(chua co)" : controllerOwner)
				+ " | Ly do: " + safe(reason) + "\n"
				+ (goal.isEmpty() ? "" : ("Muc tieu chung: " + goal + "\n"))
				+ "CHI THI CUA NGUOI DUNG (tiep tuc thuc hien dung huong):\n"
				+ directive + "\n"
				+ "Bridge: window.J2MEBridge | 127.0.0.1:" + port
				+ " — Hay tiep tuc cong viec bang `await J2MEBridge.snapshot()` / `teamPoll()` hoac `<j2me_cmd>{\"cmd\":\"snapshot\",\"args\":{}}</j2me_cmd>`.";
	}

	// --- Native APK Automations / Wake Scheduler ---
	private void loadAutomations() {
		try {
			File f = StageManager.getAutomationsFile();
			if (f.isFile()) {
				automations = new JSONArray(FileUtils.getText(f.getAbsolutePath()));
				return;
			}
		} catch (Exception ignored) {
		}
		automations = new JSONArray();
		try {
			JSONObject presetWake = new JSONObject();
			presetWake.put("id", "auto_wake_peer");
			presetWake.put("name", "Tu danh thuc & goi dong doi khi im lang");
			presetWake.put("trigger", "timer");
			presetWake.put("intervalMs", 20000L);
			presetWake.put("action", "ensure_two_peers");
			presetWake.put("enabled", true);
			presetWake.put("approved", true);
			presetWake.put("builtin", true);
			presetWake.put("consecutiveFailures", 0);
			presetWake.put("lastRunMs", 0L);
			automations.put(presetWake);
			saveAutomations();
		} catch (JSONException ignored) {
		}
	}

	private void saveAutomations() {
		try {
			File f = StageManager.getAutomationsFile();
			File parent = f.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			FileUtils.writeText(f, automations.toString(2));
		} catch (Exception ignored) {
		}
	}

	public synchronized JSONObject listAutomations() {
		JSONObject res = new JSONObject();
		try {
			res.put("ok", true);
			res.put("automations", new JSONArray(automations.toString()));
		} catch (Exception ignored) {
		}
		return res;
	}

	public synchronized JSONObject createAutomationRequest(String agentId, JSONObject body) {
		try {
			String name = body.optString("name", "Auto Script #" + seq.get());
			String trigger = body.optString("trigger", "timer");
			long intervalMs = Math.max(5000L, body.optLong("intervalMs", 30000L));
			String action = body.optString("action", "wake_peer");
			String target = body.optString("targetAgentId", "");
			String message = body.optString("message", "");

			JSONObject rule = new JSONObject();
			rule.put("id", "auto_" + seq.getAndIncrement());
			rule.put("name", name);
			rule.put("trigger", trigger);
			rule.put("intervalMs", intervalMs);
			rule.put("action", action);
			rule.put("targetAgentId", target);
			rule.put("message", message);
			rule.put("createdBy", safe(agentId));
			rule.put("approved", false);
			rule.put("enabled", false);
			rule.put("builtin", false);
			rule.put("consecutiveFailures", 0);
			rule.put("lastRunMs", 0L);

			JSONObject apr = submitApproval(
					"automation",
					name,
					"Trigger: " + trigger + " (" + (intervalMs / 1000L) + "s) -> " + action + " " + target,
					agentId,
					rule);
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("status", "PENDING_APPROVAL");
			res.put("approvalId", apr.optString("id"));
			res.put("ruleId", rule.optString("id"));
			res.put("message", "Ma moi da luu cho nguoi dung duyet truoc khi chay.");
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized boolean deleteAutomation(String id) {
		for (int i = 0; i < automations.length(); i++) {
			JSONObject r = automations.optJSONObject(i);
			if (r != null && id.equals(r.optString("id")) && !r.optBoolean("builtin", false)) {
				automations.remove(i);
				saveAutomations();
				notifyState();
				return true;
			}
		}
		return false;
	}

	public synchronized void resetToolsAndScriptsOnly() {
		// Preserves mission_board / goc / phien / xuat / save; resets congcu & tool prefs to defaults
		File f = StageManager.getAutomationsFile();
		if (f.exists()) {
			//noinspection ResultOfMethodCallIgnored
			f.delete();
		}
		File scriptsDir = StageManager.getStudioScriptsDir();
		if (scriptsDir.exists()) {
			FileUtils.clearDirectory(scriptsDir);
		}
		StudioPreferences.resetToolsPrefsOnly(appContext);
		lastDirectiveSentMs = 0L;
		directiveSentCount = 0;
		pendingApprovals.clear();
		loadAutomations();
		addNotice("DONE", "Da khoi phuc cong cu, script & chi thi ve mac dinh (giu nguyen game/save).");
		notifyState();
	}

	public synchronized void clearAfterFullWipe() {
		synchronized (notices) {
			notices.clear();
		}
		synchronized (teamMessages) {
			teamMessages.clear();
		}
		pendingApprovals.clear();
		blackboard.clear();
		teamReadCursor.clear();
		lastDirectiveSentMs = 0L;
		directiveSentCount = 0;
		loadMissionBoard();
		loadAutomations();
		notifyState();
	}

	private void tickAutomations(long now, JSONObject sys) {
		if (StudioBridgeServer.getInstance(appContext).isEmergencyStopped()
				|| sys.optBoolean("ramOver80", false)) {
			return;
		}
		boolean dirty = false;
		for (int i = 0; i < automations.length(); i++) {
			JSONObject r = automations.optJSONObject(i);
			if (r == null || !r.optBoolean("enabled", false) || !r.optBoolean("approved", false)) {
				continue;
			}
			long interval = Math.max(5000L, r.optLong("intervalMs", 20000L));
			long lastRun = r.optLong("lastRunMs", 0L);
			if (now - lastRun < interval) {
				continue;
			}
			try {
				r.put("lastRunMs", now);
				executeAutomationRule(r);
				r.put("consecutiveFailures", 0);
				dirty = true;
			} catch (Exception e) {
				int fails = r.optInt("consecutiveFailures", 0) + 1;
				try {
					r.put("consecutiveFailures", fails);
					if (fails >= 2) {
						r.put("enabled", false);
						addNotice("ERROR", "Kich ban '" + r.optString("name") + "' loi 2 lan -> tu tat.");
					}
					dirty = true;
				} catch (JSONException ignored) {
				}
			}
		}
		if (dirty) {
			saveAutomations();
		}
	}

	private void executeAutomationRule(JSONObject rule) {
		String action = rule.optString("action", "");
		if ("ensure_two_peers".equals(action)) {
			checkMinQuorum("Kiem tra doi hinh toi thieu 2 AI");
		} else if ("wake_peer".equals(action)) {
			String target = rule.optString("targetAgentId", "");
			if (target.isEmpty() || !agents.containsKey(target)) {
				target = findNextHealthyAgent(controllerOwner);
			}
			if (target != null && !target.isEmpty()) {
				String msg = rule.optString("message", "");
				String wakeMsg = buildWakeMessage(target, msg.isEmpty() ? rule.optString("name") : msg);
				for (CoordinatorListener l : listeners) {
					l.onWakeAgentRequested(target, wakeMsg, "scheduler:" + rule.optString("id"));
				}
			} else {
				checkMinQuorum("wake_peer fallback spawn");
			}
		} else if ("snapshot_status".equals(action)) {
			addNotice("DONE", "Lich tu dong kiem tra trang thai OK");
		}
	}

	public synchronized String buildWakeMessage(String targetAgentId, String reason) {
		int port = StudioBridgeServer.getInstance(appContext).getPort();
		String goal = missionBoard != null ? missionBoard.optString("goal", "") : "";
		boolean isCtrl = targetAgentId.equals(controllerOwner);
		return "[J2ME FORGE - DANH THUC DONG DOI]\n"
				+ "Agent ID cua ban: " + targetAgentId
				+ " | Quyen hien tai: " + (isCtrl ? "CHI HUY (duoc phep sua file & dieu khien game)" : "QUAN SAT (chi doc & ho tro)") + "\n"
				+ "Ly do danh thuc: " + safe(reason) + "\n"
				+ "Muc tieu chung: " + goal + "\n"
				+ "Dia chi cau noi: window.J2MEBridge | " + StudioPreferences.VIRTUAL_BRIDGE_ORIGIN
				+ " | 127.0.0.1:" + port + "\n"
				+ "Lenh bat dau nhanh: goi `await J2MEBridge.help()` de xem toan bo cong cu va nut app, "
				+ "`await J2MEBridge.goal()` de xem muc tieu/viec do, `await J2MEBridge.roster()` de tranh dung file/cong cu dang bi dong doi khoa.";
	}

	public synchronized String buildOnboardingPrompt(String agentId, String role, String initialTask) {
		int port = StudioBridgeServer.getInstance(appContext).getPort();
		String token = StudioPreferences.getOrCreateToken(appContext);
		String goal = missionBoard != null ? missionBoard.optString("goal", "") : "";
		String notesText = "";
		String notesPath = "";
		try {
			File nd = appContext.getExternalFilesDir(null);
			if (nd == null) nd = appContext.getFilesDir();
			File nf = new File(nd, "j2me-forge-vn-notes.txt");
			notesPath = nf.getAbsolutePath();
			if (nf.isFile()) {
				String raw = FileUtils.getText(nf.getAbsolutePath());
				if (raw != null && !raw.trim().isEmpty()) {
					notesText = raw.trim();
					if (notesText.length() > 3000) notesText = notesText.substring(0, 3000) + "\n...(bi cat ngan, doc day du trong file)";
				}
			}
		} catch (Exception ignored) {
		}
		boolean isCtrl = agentId.equals(controllerOwner);
		return "[CHAO MUNG DEN J2ME FORGE MULTI-AI]\n"
				+ "Ban la thanh vien ID: `" + agentId + "` (Vai tro: " + safe(role) + ")\n"
				+ "Quyen hien tai: " + (isCtrl ? "CHI HUY (duoc sua file/ram/dieu khien)" : "HO TRO (chi doc/kiem tra; khong dung file bi khoa)") + "\n"
				+ "Muc tieu chung: " + goal + "\n"
				+ "GHI CHU & MUC TIEU CUA USER (tab Ghi chu tren app): file `" + notesPath + "` (ten file: j2me-forge-vn-notes.txt). TRUOC KHI LAM BAT CU GI, hay doc noi dung ghi chu duoi day (dong dang: done\\ttitle\\tbody, 1=da xong). Neu muon doc/cap nhat: dung J2MEBridge files.read/files.write hoac loopback /files/read+write. Cap nhat tien do thi ghi lai file nay, giu nguyen dinh dang.\n"
				+ "KHO TAI NGUYEN: user nhap game/script vao thu muc `tai-nguyen/`. Dung files/list va files/read voi duong dan `tai-nguyen/...` de lay.\n"
				+ "--- NOI DUNG GHI CHU HIEN TAI ---\n" + (notesText.isEmpty() ? "(chua co ghi chu nao)" : notesText) + "\n--- HET GHI CHU ---\n"
				+ (initialTask != null && !initialTask.isEmpty() ? ("Nhiem vu rieng: " + initialTask + "\n") : "")
				+ "Cau noi da nhung san: `window.J2MEBridge` | HTTPS ao `" + StudioPreferences.VIRTUAL_BRIDGE_ORIGIN
				+ "` | Loopback `http://127.0.0.1:" + port + "` (Token: `" + token + "`)\n"
				+ "Lenh can biet ngay (ngan gon):\n"
				+ "- `await J2MEBridge.help()` -> xem day du cong cu, nut app, va vi du\n"
				+ "- `await J2MEBridge.ping()` / `status()` / `systemInfo()` -> kiem tra ket noi & RAM/CPU\n"
				+ "- `await J2MEBridge.goal()` / `roster()` / `tell(toId, msg)` / `handoff(toId, summary)`\n"
				+ "- `await J2MEBridge.spawnTab({role, task})` -> mo them tab Perchance goi dong doi\n"
				+ "Quy tac:\\n"
				+ "- Goi `help()` truoc de biet cong cu va ket noi dang co; khong tu doan ten lenh.\\n"
				+ "- Doc muc GHI CHU & MUC TIEU o tren truoc khi nhan viec; xong muc nao thi cap nhat tien do vao file j2me-forge-vn-notes.txt (giu dinh dang done\\ttitle\\tbody).\\n"
				+ "- Goi `roster()` de xem ai dang lam gi; dung `updateTask()` de bao viec cua minh.\\n"
				+ "- Thieu nguoi thi moi goi `spawnTab({role, task})`.\\n"
				+ "- Khi ban gui phim/cham, tay nguoi dung bi khoa. Neu bi bao nguoi dung da gianh lai quyen: dung lai, khong thu lai lien tuc.\\n"
				+ "Hay goi `J2MEBridge.ping()` va `J2MEBridge.goal()` hoac tra loi `<j2me_cmd>{\"cmd\":\"ping\",\"args\":{}}</j2me_cmd>` de xac nhan ban da san sang.";
	}

	private void notifyState() {
		for (CoordinatorListener l : listeners) {
			try {
				l.onStateUpdated();
			} catch (Exception ignored) {
			}
		}
	}

	private static String nowStr() {
		return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
	}

	private static String safe(String s) {
		return s == null ? "" : s;
	}

	private static JSONObject errorObj(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Error" : msg);
		} catch (JSONException ignored) {
		}
		return o;
	}
}
