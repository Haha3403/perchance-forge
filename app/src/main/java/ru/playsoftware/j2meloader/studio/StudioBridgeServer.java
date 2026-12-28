package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import com.android.dx.command.dexer.Main;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;
import ru.playsoftware.j2meloader.util.IOUtils;

public final class StudioBridgeServer {
	public interface UIActionListener {
		JSONObject onUiAction(String actionId, JSONObject args, String callerAgentId);
	}

	private static final String TAG = "StudioBridgeServer";
	public static final int PREFERRED_PORT = 38921;
	public static final Object DEX_LOCK = new Object();

	private static StudioBridgeServer instance;

	private final Context appContext;
	private final ExecutorService workers = Executors.newCachedThreadPool();
	private final List<String> recentLogs = Collections.synchronizedList(new LinkedList<>());
	private final AtomicBoolean emergencyStopped = new AtomicBoolean(false);

	private ServerSocket serverSocket;
	private Thread acceptThread;
	private volatile boolean running;
	private volatile int port = -1;
	private volatile UIActionListener uiActionListener;

	private StudioBridgeServer(Context context) {
		this.appContext = context.getApplicationContext();
		StageManager.ensureStudioDirectories(this.appContext);
	}

	public static synchronized StudioBridgeServer getInstance(Context context) {
		if (instance == null) {
			instance = new StudioBridgeServer(context);
		}
		return instance;
	}

	public static synchronized int ensureStarted(Context context) {
		StudioBridgeServer server = getInstance(context);
		StageManager.ensureStudioDirectories(context);
		if (!StudioPreferences.isBridgeEnabled(context)) {
			return -1;
		}
		if (!server.running) {
			server.start();
		}
		return server.port;
	}

	public void setUiActionListener(UIActionListener listener) {
		this.uiActionListener = listener;
	}

	public synchronized void start() {
		if (running) {
			return;
		}
		StageManager.ensureStudioDirectories(appContext);
		try {
			try {
				serverSocket = new ServerSocket(PREFERRED_PORT, 32, InetAddress.getByName("127.0.0.1"));
			} catch (IOException busy) {
				serverSocket = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
			}
			port = serverSocket.getLocalPort();
			running = true;
			acceptThread = new Thread(this::acceptLoop, "StudioBridgeAccept");
			acceptThread.setDaemon(true);
			acceptThread.start();
			appendLog("Bridge listening on 127.0.0.1:" + port);
		} catch (Exception e) {
			Log.e(TAG, "Failed starting StudioBridgeServer", e);
		}
	}

	public synchronized void stop() {
		running = false;
		if (serverSocket != null) {
			try {
				serverSocket.close();
			} catch (IOException ignored) {
			}
		}
		port = -1;
	}

	public int getPort() {
		return port;
	}

	public boolean isEmergencyStopped() {
		return emergencyStopped.get();
	}

	public void triggerEmergencyStop() {
		emergencyStopped.set(true);
		appendLog("EMERGENCY STOP triggered!");
		try {
			forwardToMidlet("POST", "/ram/unfreeze", "{\"id\":\"*\"}");
		} catch (Exception ignored) {
		}
		StudioCoordinator.getInstance(appContext).addNotice("ERROR", "Da kich hoat DUNG TAT CA tu dong.");
		StudioBackgroundService.stopService(appContext);
	}

	public void triggerEmergencyStopIfOverloaded() {
		if (!emergencyStopped.getAndSet(true)) {
			appendLog("Auto Emergency STOP: RAM > 80%");
			try {
				forwardToMidlet("POST", "/ram/unfreeze", "{\"id\":\"*\"}");
			} catch (Exception ignored) {
			}
		}
	}

	public void clearEmergencyStop() {
		emergencyStopped.set(false);
		appendLog("Emergency stop cleared.");
		StudioCoordinator.getInstance(appContext).addNotice("DONE", "Da bat lai che do tu dong.");
	}

	public void stopActiveMidletInternal() {
		File stateFile = StageManager.getActiveMidletStateFile(appContext);
		if (!stateFile.exists()) {
			return;
		}
		try {
			forwardToMidlet("POST", "/stop", "{}");
			Thread.sleep(300);
		} catch (Exception ignored) {
		}
		if (stateFile.exists()) {
			//noinspection ResultOfMethodCallIgnored
			stateFile.delete();
		}
	}

	public List<String> getRecentLogs() {
		synchronized (recentLogs) {
			return new LinkedList<>(recentLogs);
		}
	}

	private void appendLog(String msg) {
		synchronized (recentLogs) {
			recentLogs.add(0, msg);
			while (recentLogs.size() > 40) {
				recentLogs.remove(recentLogs.size() - 1);
			}
		}
	}

	private void acceptLoop() {
		while (running && serverSocket != null && !serverSocket.isClosed()) {
			try {
				Socket client = serverSocket.accept();
				workers.execute(() -> handleHttp(client));
			} catch (IOException e) {
				if (running) {
					Log.w(TAG, "Bridge accept error", e);
				}
			}
		}
	}

	private void handleHttp(Socket socket) {
		try (Socket s = socket) {
			s.setSoTimeout(10000);
			LoopbackHttp.HttpRequest req = LoopbackHttp.readRequest(s.getInputStream());
			if (req == null) {
				return;
			}
			if ("OPTIONS".equals(req.method)) {
				LoopbackHttp.writeJsonResponse(s.getOutputStream(), 204, "");
				return;
			}
			String token = StudioPreferences.getOrCreateToken(appContext);
			String provided = req.header("x-studio-token");
			if (provided == null || provided.isEmpty()) {
				provided = req.query.get("token");
			}
			if (!token.equals(provided)) {
				LoopbackHttp.writeJsonResponse(s.getOutputStream(), 401, errorJson("Unauthorized: missing or invalid X-Studio-Token"));
				return;
			}
			String agentHeader = req.header("x-agent-id");
			if (agentHeader == null || agentHeader.trim().isEmpty()) {
				agentHeader = req.query.get("agentId");
			}
			String callerId = (agentHeader == null || agentHeader.trim().isEmpty()) ? "http_peer" : agentHeader.trim();
			String body = req.bodyString();
			String path = req.path;
			if (!req.rawQuery.isEmpty() && body.trim().isEmpty()) {
				JSONObject qObj = new JSONObject();
				for (String k : req.query.keySet()) {
					if (!"token".equals(k) && !"agentId".equals(k)) {
						qObj.put(k, req.query.get(k));
					}
				}
				body = qObj.toString();
			}
			String result = executeCommand(path, body, true, callerId);
			int code = result.contains("\"ok\":false") ? 400 : 200;
			LoopbackHttp.writeJsonResponse(s.getOutputStream(), code, result);
		} catch (Exception e) {
			Log.w(TAG, "Bridge request failed: " + e.getMessage());
		}
	}

	public String executeCommand(String path, String jsonBody) {
		return executeCommand(path, jsonBody, true, "local");
	}

	public String executeLocalCommand(String path, String jsonBody) {
		return executeCommand(path, jsonBody, false, "local");
	}

	public String executeCommand(String path, String jsonBody, boolean enforcePermissions) {
		return executeCommand(path, jsonBody, enforcePermissions, "local");
	}

	public String executeCommand(String path, String jsonBody, boolean enforcePermissions, String agentId) {
		String callerId = (agentId == null || agentId.trim().isEmpty()) ? "local" : agentId.trim();
		StudioCoordinator coord = StudioCoordinator.getInstance(appContext);
		try {
			boolean bridgeAlwaysReadable = "/status".equals(path) || "/schema".equals(path)
					|| "/ping".equals(path) || "/system/info".equals(path);
			if (enforcePermissions && !StudioPreferences.isBridgeEnabled(appContext) && !bridgeAlwaysReadable) {
				return errorJson("Studio Bridge is turned OFF in settings.");
			}
			boolean allowedDuringStop = bridgeAlwaysReadable || "/help".equals(path) || "/actions".equals(path)
					|| "/resume_auto".equals(path) || "/emergency_stop".equals(path)
					|| "/team/roster".equals(path) || "/goal/get".equals(path) || "/approvals/list".equals(path)
					|| "/team/poll".equals(path) || "/team/board/get".equals(path) || "/directive/get".equals(path);
			if (emergencyStopped.get() && !allowedDuringStop) {
				return errorJson("Execution paused by Emergency STOP. Tap Resume inside J2ME Forge.");
			}
			if (enforcePermissions) {
				String denied = checkPermission(path);
				if (denied != null) {
					return errorJson(denied);
				}
			}

			JSONObject body = (jsonBody == null || jsonBody.trim().isEmpty())
					? new JSONObject()
					: new JSONObject(jsonBody);
			appendLog("[" + callerId + "] " + path);

			boolean isRemote = !"local".equals(callerId);
			if (isRemote && !"/team/heartbeat".equals(path)) {
				coord.heartbeat(callerId, path);
			}

			// Tier-1 Lock: Exclusive Controller Lease for control / mutation actions
			if (isRemote && isControllerRequiredPath(path)) {
				JSONObject leaseErr = coord.checkAndRenewController(callerId);
				if (leaseErr != null) {
					return leaseErr.toString();
				}
			}

			// Tier-2 Lock: Per-file / per-tool lock to avoid peer collisions
			String tempLockResource = null;
			if (isRemote) {
				String lockRes = resolveResourceLockKey(path, body);
				if (lockRes != null) {
					boolean alreadyHeld = isResourceHeldByAgent(coord, callerId, lockRes);
					JSONObject resErr = coord.acquireResourceLock(callerId, lockRes, 45000L);
					if (resErr != null) {
						return resErr.toString();
					}
					if (!alreadyHeld) {
						tempLockResource = lockRes;
					}
				}
			}

			try {
				switch (path) {
					case "/ping":
						return handlePing(callerId, coord).toString();
					case "/status":
						return handleStatus().toString();
					case "/system/info":
						return handleSystemInfo(coord).toString();
					case "/schema":
						return handleSchema().toString();
					case "/help":
						return handleHelp(body).toString();
					case "/actions":
						return handleActions().toString();
					case "/ui/action":
						return handleUiAction(body, callerId).toString();
					case "/emergency_stop":
						triggerEmergencyStop();
						return okMessage("Emergency stop active").toString();
					case "/resume_auto":
						clearEmergencyStop();
						return okMessage("Auto execution resumed").toString();

					// Multi-AI coordination, Messaging Bus, Blackboard & Mission Board
					case "/team/roster":
						return coord.getRosterSnapshot().toString();
					case "/team/heartbeat":
						coord.heartbeat(callerId, body.optString("task", "working"));
						return coord.getRosterSnapshot().toString();
					case "/team/claim":
						return coord.claimController(callerId, body.optBoolean("force", false)).toString();
					case "/team/lock": {
						String resource = body.optString("resource", "").trim();
						if (resource.isEmpty()) {
							return coord.claimController(callerId, false).toString();
						}
						JSONObject err = coord.acquireResourceLock(callerId, resource, body.optLong("ttlMs", 45000L));
						if (err != null) {
							return err.toString();
						}
						JSONObject ok = okMessage("Locked resource " + resource);
						ok.put("resource", resource);
						ok.put("owner", callerId);
						return ok.toString();
					}
					case "/team/unlock": {
						String resource = body.optString("resource", "").trim();
						if (resource.isEmpty()) {
							coord.releaseAllForAgent(callerId);
							return okMessage("Released all resource locks for " + callerId).toString();
						}
						coord.releaseResourceLock(callerId, resource);
						return okMessage("Unlocked resource " + resource).toString();
					}
					case "/team/handoff":
						return coord.handoff(callerId, body.optString("toAgentId", ""), body.optString("summary", "")).toString();
					case "/team/tell":
						return delegateUiAction("team.tell", body, callerId).toString();
					case "/team/spawn":
						return delegateUiAction("team.spawn", body, callerId).toString();
					case "/team/send":
						return coord.sendTeamMessage(
								callerId,
								body.optString("to", body.optString("toAgentId", "all")),
								body.optString("channel", "general"),
								body.optString("type", "chat"),
								body.optString("replyTo", ""),
								body.optString("text", body.optString("message", "")),
								body.optJSONObject("payload"),
								body.optBoolean("deliverToChat", false)).toString();
					case "/team/poll":
						return coord.pollTeamMessages(
								body.optString("agentId", callerId),
								body.optString("channel", ""),
								body.optInt("sinceSeq", 0),
								body.optBoolean("unreadOnly", false),
								body.optInt("limit", 50)).toString();
					case "/team/ack":
						return coord.ackTeamMessages(callerId, body.optInt("upToSeq", body.optInt("seq", 0))).toString();
					case "/team/board/get":
						return coord.getBlackboard(body.optString("prefix", "")).toString();
					case "/team/board/set":
						return coord.setBlackboard(
								callerId,
								body.optString("key", ""),
								body.has("value") ? body.opt("value") : null,
								body.optLong("ttlSec", 0L)).toString();

					case "/goal/get":
						return coord.getMissionBoard().toString();
					case "/goal/set":
						return coord.setMissionGoal(body.has("goal") ? body.optString("goal") : null, body.optJSONArray("checklist")).toString();
					case "/goal/task":
						return coord.updateTask(
								body.optString("id", ""),
								body.optString("title", ""),
								body.optString("status", ""),
								body.optString("owner", callerId),
								body.has("note") ? body.optString("note") : null).toString();
					case "/goal/finding":
						return coord.addFinding(callerId, body.optString("text", "")).toString();
					case "/directive/get":
						return coord.getGoalDirectiveStatus().toString();
					case "/directive/set":
						if (isRemote) {
							return errorJson("Only user UI can change Goal Directive settings.");
						}
						return coord.setGoalDirectiveConfig(
								body.optBoolean("enabled", false),
								body.has("text") ? body.optString("text") : null,
								body.optInt("intervalSec", 0),
								body.optString("targetMode", "")).toString();
					case "/directive/send_now":
						if (isRemote) {
							return errorJson("Only user UI can send Goal Directive manually.");
						}
						return coord.triggerGoalDirectiveNow(body.optString("reason", "local_cmd")).toString();

					// Native APK Automations / Wake Scheduler & Approvals
					case "/schedule/list":
						return coord.listAutomations().toString();
					case "/schedule/create":
						return coord.createAutomationRequest(callerId, body).toString();
					case "/schedule/delete": {
						String id = body.optString("id", "");
						boolean deleted = coord.deleteAutomation(id);
						if (!deleted) {
							return errorJson("Automation not found or builtin: " + id);
						}
						return okMessage("Deleted automation " + id).toString();
					}
					case "/schedule/wake_test":
						return delegateUiAction("schedule.wake_test", body, callerId).toString();
					case "/approvals/list": {
						JSONObject res = new JSONObject();
						res.put("ok", true);
						res.put("approvals", new JSONArray(coord.getPendingApprovals()));
						res.put("notices", new JSONArray(coord.getNotices()));
						return res.toString();
					}
					case "/approvals/resolve":
						if (isRemote) {
							return errorJson("Only user UI can approve or reject pending items.");
						}
						return coord.resolveApproval(body.optString("id", ""), body.optBoolean("approve", false)).toString();

					// Step 2: Standardized Storage, Sessions, Checkpoints, Installer, Chunking, SHA-256 & Dual Reset
					case "/goc/list":
						return StudioWorkspaceManager.listGocJars(appContext).toString();
					case "/session/create":
						return StudioWorkspaceManager.createSession(
								appContext,
								body.optString("sourceJar", body.optString("jarPath", "")),
								body.optString("name", "")).toString();
					case "/session/list":
						return StudioWorkspaceManager.listSessions(appContext).toString();
					case "/session/get":
						return StudioWorkspaceManager.getSession(appContext, body.optString("sessionId", "")).toString();
					case "/session/export":
						return StudioWorkspaceManager.exportSessionToXuat(
								appContext,
								body.optString("sessionId", ""),
								body.optString("name", body.optString("exportName", ""))).toString();
					case "/checkpoint/save":
						return StudioWorkspaceManager.checkpointSave(
								appContext,
								body.optString("sessionId", ""),
								body.optString("label", ""),
								body.optString("appDirName", "")).toString();
					case "/checkpoint/list":
						return StudioWorkspaceManager.checkpointList(appContext, body.optString("sessionId", "")).toString();
					case "/checkpoint/restore":
						return StudioWorkspaceManager.checkpointRestore(
								appContext,
								body.optString("sessionId", ""),
								body.optString("cpId", ""),
								body.optString("appDirName", "")).toString();
					case "/install_game":
						return StudioWorkspaceManager.installGameFromJar(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("appDirName", ""),
								body.optBoolean("overwrite", true)).toString();
					case "/files/read_chunk":
						return StudioWorkspaceManager.readChunk(
								appContext,
								body.optString("path", ""),
								body.optLong("offset", 0L),
								body.optInt("length", 65536),
								body.optString("encoding", "utf8")).toString();
					case "/files/write_chunk":
						return StudioWorkspaceManager.writeChunk(
								appContext,
								body.optString("path", ""),
								body.optLong("offset", 0L),
								body.optString("data", body.optString("content", "")),
								body.optString("encoding", "utf8"),
								body.optBoolean("truncate", false)).toString();
					case "/files/sha256":
						return StudioWorkspaceManager.fileSha256(appContext, body.optString("path", "")).toString();
					case "/files/trash/list":
						return StudioWorkspaceManager.listTrash(appContext).toString();
					case "/reset/tools":
						if (isRemote) {
							return errorJson("Only user UI can trigger tools reset.");
						}
						return StudioWorkspaceManager.resetToolsAndSettingsOnly(appContext).toString();
					case "/reset/wipe":
						if (isRemote) {
							return errorJson("UI_CONFIRMATION_REQUIRED: Wipe all game & save data requires 2 user UI confirmations.");
						}
						return StudioWorkspaceManager.wipeAllGameAndStudioData(appContext).toString();

					// Step 3: Advanced Midlet Control, Wait & Multi-step Scripts
					case "/midlet/state":
						return forwardToMidlet("GET", "/state", null);
					case "/midlet/describe":
						return forwardToMidlet("GET", "/describe", null);
					case "/snapshot":
						return handleSnapshot(body).toString();
					case "/midlet/type_text":
						return forwardToMidlet("POST", "/type_text", body.toString(), 30000);
					case "/wait":
						return StudioScriptEngine.getInstance(appContext).waitForCondition(this, body).toString();
					case "/script/list":
						return StudioScriptEngine.getInstance(appContext).listScripts().toString();
					case "/script/get":
						return StudioScriptEngine.getInstance(appContext).getScript(
								body.optString("id", body.optString("scriptId", ""))).toString();
					case "/script/save":
						return StudioScriptEngine.getInstance(appContext).saveScript(callerId, body).toString();
					case "/script/run":
						return StudioScriptEngine.getInstance(appContext).runScript(
								this,
								body.optString("id", body.optString("scriptId", "")),
								body.optJSONArray("steps"),
								body.optJSONObject("variables"),
								callerId).toString();
					case "/script/delete":
						return StudioScriptEngine.getInstance(appContext).deleteScript(
								body.optString("id", body.optString("scriptId", ""))).toString();

					// Step 4: Resource Modding, Hex, Search/Diff, ASM Bytecode, Speed, Hold Overlay & Recording
					case "/jar/images":
						return StudioModToolkit.listJarImages(appContext, body.optString("jarPath", body.optString("path", ""))).toString();
					case "/jar/image/get":
						return StudioModToolkit.extractJarEntryBase64(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("entry", "")).toString();
					case "/jar/image/replace":
						return StudioModToolkit.replaceJarPng(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("entry", ""),
								body.optString("base64", ""),
								body.optInt("width", 0),
								body.optInt("height", 0),
								body.optInt("quantizeColors", 0)).toString();
					case "/jar/text/replace":
						return StudioModToolkit.replaceJarText(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("find", ""),
								body.optString("replace", ""),
								body.optBoolean("includeClassPool", true),
								body.optBoolean("caseSensitive", true)).toString();
					case "/jar/audio":
						return StudioModToolkit.inspectJarAudio(appContext, body.optString("jarPath", body.optString("path", ""))).toString();
					case "/jar/audio/convert":
						return StudioModToolkit.convertAndReplaceAudio(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("entry", ""),
								body.optString("base64", ""),
								body.optString("format", ""),
								body.optInt("bitrateKbps", 0)).toString();
					case "/rms/list":
						return StudioModToolkit.rmsList(appContext, body.optString("appDirName", "")).toString();
					case "/rms/read":
						return StudioModToolkit.rmsRead(
								appContext,
								body.optString("appDirName", ""),
								body.optString("storeName", "")).toString();
					case "/rms/write":
						return StudioModToolkit.rmsWriteRecord(
								appContext,
								body.optString("appDirName", ""),
								body.optString("storeName", ""),
								body.optInt("recordId", 0),
								body.optString("base64", ""),
								body.has("text") ? body.optString("text", "") : null,
								body.optBoolean("createIfMissing", true)).toString();
					case "/rms/delete":
						return StudioModToolkit.rmsDeleteRecord(
								appContext,
								body.optString("appDirName", ""),
								body.optString("storeName", ""),
								body.optInt("recordId", 0)).toString();
					case "/rms/backup":
						return StudioModToolkit.rmsBackup(
								appContext,
								body.optString("appDirName", ""),
								body.optString("targetPath", "")).toString();
					case "/hex/view":
						return StudioModToolkit.hexView(
								appContext,
								body.optString("path", ""),
								body.optLong("offset", 0L),
								body.optInt("length", 512)).toString();
					case "/hex/patch":
						return StudioModToolkit.hexPatch(
								appContext,
								body.optString("path", ""),
								body.optLong("offset", 0L),
								body.optString("hexBytes", body.optString("hex", "")),
								body.optBoolean("backup", true)).toString();
					case "/jar/search":
						return StudioModToolkit.jarSearch(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("query", ""),
								body.optString("mode", "text"),
								body.optInt("maxHits", 50)).toString();
					case "/jar/diff":
						return StudioModToolkit.jarDiff(
								appContext,
								body.optString("jarA", ""),
								body.optString("jarB", "")).toString();
					case "/asm/inspect":
						return StudioModToolkit.asmInspect(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("className", "")).toString();
					case "/asm/patch":
						return StudioModToolkit.asmPatch(
								appContext,
								body.optString("jarPath", body.optString("path", "")),
								body.optString("className", ""),
								body.optString("methodName", ""),
								body.optString("methodDesc", ""),
								body.optString("patchType", ""),
								body.optString("oldVal", ""),
								body.optString("newVal", "")).toString();
					case "/midlet/speed":
						return forwardToMidlet("POST", "/speed", body.toString());
					case "/midlet/hold_buttons":
						return forwardToMidlet("POST", "/hold_buttons", body.toString());
					case "/midlet/record/start":
						return forwardToMidlet("POST", "/record/start", body.toString());
					case "/midlet/record/stop":
						return forwardToMidlet("POST", "/record/stop", "{}", 45000);
					case "/midlet/record/status":
						return forwardToMidlet("GET", "/record/status", null);

					// Step 5: Isolated :compiler Process (CFR + ECJ + Dex + 2-strike Auto-Rollback)
					case "/compiler/decompile":
						return StudioCompilerClient.getInstance(appContext).decompile(
								body.optString("sessionId", ""),
								body.optString("jarPath", ""),
								body.optString("className", ""),
								body.optInt("maxClasses", 40)).toString();
					case "/compiler/compile":
						return StudioCompilerClient.getInstance(appContext).compileSession(
								body.optString("sessionId", ""),
								body.optString("appDirName", ""),
								body.optJSONArray("files")).toString();
					case "/compiler/rollback":
						return StudioCompilerClient.getInstance(appContext).rollback(
								body.optString("sessionId", ""),
								body.optString("appDirName", ""),
								body.optString("reason", "Manual rollback")).toString();

					// Step 6: Controlled Internet Firewall (Zero-Exfiltration GET/HEAD Allowlist)
					case "/net/fetch":
						return StudioFirewallClient.netFetch(
								appContext,
								body.optString("url", ""),
								body.optString("method", "GET"),
								body.optInt("maxBytes", 0),
								callerId).toString();
					case "/net/download":
						return StudioFirewallClient.netDownload(
								appContext,
								body.optString("url", ""),
								body.optString("path", body.optString("targetPath", "")),
								body.optString("sha256", ""),
								body.optBoolean("resume", true),
								callerId).toString();
					case "/net/status":
						return StudioFirewallClient.getDownloadProgress(body.optString("downloadId", "")).toString();

					// Existing Game, Files, RAM & Bridge commands
					case "/apps":
						return handleListApps().toString();
					case "/launch":
						return handleLaunch(body).toString();
					case "/apps/redex":
					case "/midlet/redex":
						return handleRedex(body).toString();
					case "/files/list":
						return handleFilesList(body).toString();
					case "/files/read":
						return handleFilesRead(body).toString();
					case "/files/write":
						return handleFilesWrite(body).toString();
					case "/files/restore":
						return handleFilesRestore(body).toString();
					case "/files/delete":
						return handleFilesDelete(body, callerId).toString();
					case "/autopilot/run":
						return executeAutoPilotCommand(body.optString("cmd", ""), body.optString("args", "{}"), callerId);
					case "/term": {
						boolean full = body.optBoolean("full", false) || body.optBoolean("shell", false);
						String termCmd = body.optString("cmd", body.optString("command", ""));
						return (full ? ForgeTerminal.runFull(appContext, termCmd)
								: ForgeTerminal.run(appContext, termCmd)).toString();
					}
					case "/autopilot/macro":
						return handleMacro(body, callerId).toString();
					case "/studio/download":
						return handleStudioDownload(body).toString();
					case "/midlet/logs":
						return handleMidletLogs(body).toString();
					case "/crash/last":
						return handleCrashLast();
					case "/midlet/ping":
						return handleMidletPing();
					case "/midlet/status":
						return forwardToMidlet("GET", "/status", null);
					case "/midlet/screenshot":
						return forwardToMidlet("GET", "/screenshot", null);
					case "/midlet/frame":
						return forwardToMidlet("POST", "/frame", body.toString(), 4000);
					case "/midlet/user_touch":
						return forwardToMidlet("POST", "/user_touch", body.toString(), 4000);
					case "/midlet/key":
						return forwardToMidlet("POST", "/key", body.toString(), 15000);
					case "/midlet/touch":
						return forwardToMidlet("POST", "/touch", body.toString());
					case "/midlet/swipe":
						return forwardToMidlet("POST", "/swipe", body.toString());
					case "/midlet/fps":
						return forwardToMidlet("POST", "/fps", body.toString());
					case "/midlet/ram/scan":
						return forwardToMidlet("POST", "/ram/scan", body.toString());
					case "/midlet/ram/filter":
						return forwardToMidlet("POST", "/ram/filter", body.toString());
					case "/midlet/ram/write":
						return forwardToMidlet("POST", "/ram/write", body.toString());
					case "/midlet/ram/unfreeze":
						return forwardToMidlet("POST", "/ram/unfreeze", body.toString());
					case "/midlet/ram/list":
						return forwardToMidlet("GET", "/ram/list", null);
					case "/midlet/cache/clear":
						StageManager.clearRuntimeCaches(appContext, body.optString("appDirName", ""));
						try {
							return forwardToMidlet("POST", "/cache/clear", body.toString());
						} catch (Exception offline) {
							return okMessage("Cleared main process & dex_opt caches").toString();
						}
					case "/midlet/sync_save":
						return forwardToMidlet("POST", "/sync_save", body.toString());
					case "/midlet/restart":
						return forwardToMidlet("POST", "/restart", body.toString());
					case "/midlet/stop":
						return forwardToMidlet("POST", "/stop", body.toString());
					default:
						return errorJson("Unknown bridge command: " + path);
				}
			} finally {
				if (tempLockResource != null) {
					coord.releaseResourceLock(callerId, tempLockResource);
				}
			}
		} catch (Exception e) {
			return errorJson(e.getMessage() == null ? e.toString() : e.getMessage());
		}
	}

	private static boolean isControllerRequiredPath(String path) {
		switch (path) {
			case "/launch":
			case "/apps/redex":
			case "/midlet/redex":
			case "/files/write":
			case "/files/write_chunk":
			case "/files/restore":
			case "/files/delete":
			case "/term":
			case "/studio/download":
			case "/session/create":
			case "/session/export":
			case "/checkpoint/save":
			case "/checkpoint/restore":
			case "/install_game":
			case "/jar/image/replace":
			case "/jar/text/replace":
			case "/jar/audio/convert":
			case "/rms/write":
			case "/rms/delete":
			case "/hex/patch":
			case "/asm/patch":
			case "/compiler/decompile":
			case "/compiler/compile":
			case "/compiler/rollback":
			case "/net/download":
			case "/script/save":
			case "/script/run":
			case "/script/delete":
			case "/autopilot/macro":
			case "/midlet/key":
			case "/midlet/type_text":
			case "/midlet/touch":
			case "/midlet/swipe":
			case "/midlet/fps":
			case "/midlet/speed":
			case "/midlet/hold_buttons":
			case "/midlet/record/start":
			case "/midlet/record/stop":
			case "/midlet/ram/scan":
			case "/midlet/ram/filter":
			case "/midlet/ram/write":
			case "/midlet/ram/unfreeze":
			case "/midlet/cache/clear":
			case "/midlet/sync_save":
			case "/midlet/restart":
			case "/midlet/stop":
			case "/goal/set":
			case "/goal/task":
			case "/schedule/create":
			case "/schedule/delete":
				return true;
			default:
				return false;
		}
	}

	private static String resolveResourceLockKey(String path, JSONObject body) {
		if ("/files/write".equals(path) || "/files/write_chunk".equals(path)
				|| "/files/restore".equals(path) || "/files/delete".equals(path)
				|| "/hex/patch".equals(path)) {
			String rel = body.optString("path", "").trim();
			while (rel.startsWith("/")) {
				rel = rel.substring(1);
			}
			return rel.isEmpty() ? null : ("file:" + rel);
		}
		if (path.startsWith("/session/") || path.startsWith("/checkpoint/") || "/compiler/decompile".equals(path)) {
			String sid = body.optString("sessionId", "").trim();
			if (!sid.isEmpty()) return "session:" + sid;
		}
		if ("/jar/image/replace".equals(path) || "/jar/text/replace".equals(path)
				|| "/jar/audio/convert".equals(path) || "/asm/patch".equals(path)) {
			String jp = body.optString("jarPath", body.optString("path", "")).trim();
			if (!jp.isEmpty()) return "jar:" + jp;
		}
		if ("/rms/write".equals(path) || "/rms/delete".equals(path)) {
			String app = body.optString("appDirName", "").trim();
			if (!app.isEmpty()) return "rms:" + app;
		}
		if ("/compiler/compile".equals(path) || "/compiler/rollback".equals(path)) {
			return "tool:compiler";
		}
		if ("/apps/redex".equals(path) || "/midlet/redex".equals(path) || "/install_game".equals(path)) {
			return "tool:redex";
		}
		if ("/autopilot/macro".equals(path) || "/script/run".equals(path)) {
			return "tool:script";
		}
		if ("/midlet/ram/scan".equals(path) || "/midlet/ram/filter".equals(path)
				|| "/midlet/ram/write".equals(path) || "/midlet/ram/unfreeze".equals(path)) {
			return "tool:ram";
		}
		return null;
	}

	private static boolean isResourceHeldByAgent(StudioCoordinator coord, String agentId, String resourceKey) {
		try {
			JSONArray locks = coord.getRosterSnapshot().optJSONArray("locks");
			if (locks != null) {
				for (int i = 0; i < locks.length(); i++) {
					JSONObject lo = locks.optJSONObject(i);
					if (lo != null && resourceKey.equals(lo.optString("resource"))
							&& agentId.equals(lo.optString("owner"))) {
						return true;
					}
				}
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	private String checkPermission(String path) {
		switch (path) {
			case "/files/list":
			case "/files/read":
			case "/files/read_chunk":
			case "/files/sha256":
			case "/files/trash/list":
			case "/goc/list":
			case "/session/list":
			case "/session/get":
			case "/checkpoint/list":
			case "/jar/images":
			case "/jar/image/get":
			case "/jar/audio":
			case "/hex/view":
			case "/jar/search":
			case "/jar/diff":
			case "/asm/inspect":
			case "/rms/list":
			case "/rms/read":
			case "/script/list":
			case "/script/get":
				if (!StudioPreferences.isPermFilesReadEnabled(appContext)) {
					return "Permission denied: File Read is disabled in J2ME Forge Settings.";
				}
				return null;
			case "/files/write":
			case "/files/write_chunk":
			case "/files/restore":
			case "/files/delete":
			case "/term":
			case "/studio/download":
			case "/session/create":
			case "/session/export":
			case "/checkpoint/save":
			case "/checkpoint/restore":
			case "/jar/image/replace":
			case "/jar/text/replace":
			case "/jar/audio/convert":
			case "/rms/write":
			case "/rms/delete":
			case "/rms/backup":
			case "/hex/patch":
			case "/asm/patch":
			case "/script/save":
			case "/script/delete":
			case "/net/download":
				if (!StudioPreferences.isPermFilesWriteEnabled(appContext)) {
					return "Permission denied: File Write/Delete is disabled in J2ME Forge Settings.";
				}
				return null;
			case "/midlet/ram/scan":
			case "/midlet/ram/filter":
			case "/midlet/ram/write":
			case "/midlet/ram/unfreeze":
			case "/midlet/ram/list":
			case "/midlet/cache/clear":
			case "/midlet/sync_save":
				if (!StudioPreferences.isPermRamCacheEnabled(appContext)) {
					return "Permission denied: RAM & Cache Control is disabled in J2ME Forge Settings.";
				}
				return null;
			case "/midlet/screenshot":
			case "/midlet/frame":
			case "/midlet/user_touch":
			case "/midlet/key":
			case "/midlet/type_text":
			case "/midlet/touch":
			case "/midlet/swipe":
			case "/midlet/fps":
			case "/midlet/speed":
			case "/midlet/hold_buttons":
			case "/midlet/record/start":
			case "/midlet/record/stop":
			case "/midlet/record/status":
			case "/launch":
			case "/midlet/restart":
			case "/midlet/stop":
				if (!StudioPreferences.isPermInputScreenEnabled(appContext)) {
					return "Permission denied: Screen, Key & Launch Control is disabled in J2ME Forge Settings.";
				}
				return null;
			case "/apps/redex":
			case "/midlet/redex":
			case "/install_game":
			case "/compiler/decompile":
			case "/compiler/compile":
			case "/compiler/rollback":
			case "/autopilot/macro":
			case "/script/run":
				if (!StudioPreferences.isPermRebuildMacroEnabled(appContext)) {
					return "Permission denied: Rebuild, Compiler & Macro Execution is disabled in J2ME Forge Settings.";
				}
				return null;
			default:
				return null;
		}
	}

	public String executeAutoPilotCommand(String rawCmd, String argsJson) {
		return executeAutoPilotCommand(rawCmd, argsJson, "local");
	}

	public String executeAutoPilotCommand(String rawCmd, String argsJson, String agentId) {
		String cmd = rawCmd == null ? "" : rawCmd.trim().toLowerCase(Locale.US);
		String payload = (argsJson == null || argsJson.trim().isEmpty()) ? "{}" : argsJson;
		switch (cmd) {
			case "ping":
				return executeCommand("/ping", payload, true, agentId);
			case "midlet_ping":
				return executeCommand("/midlet/ping", payload, true, agentId);
			case "status":
				return executeCommand("/status", payload, true, agentId);
			case "state":
			case "midlet_state":
				return executeCommand("/midlet/state", payload, true, agentId);
			case "describe":
			case "midlet_describe":
				return executeCommand("/midlet/describe", payload, true, agentId);
			case "snapshot":
				return executeCommand("/snapshot", payload, true, agentId);
			case "sys_info":
			case "system_info":
			case "systeminfo":
				return executeCommand("/system/info", payload, true, agentId);
			case "schema":
				return executeCommand("/schema", payload, true, agentId);
			case "help":
				return executeCommand("/help", payload, true, agentId);
			case "actions":
				return executeCommand("/actions", payload, true, agentId);
			case "ui_action":
				return executeCommand("/ui/action", payload, true, agentId);
			case "roster":
				return executeCommand("/team/roster", payload, true, agentId);
			case "heartbeat":
				return executeCommand("/team/heartbeat", payload, true, agentId);
			case "claim_lock":
				return executeCommand(payload.contains("\"resource\"") ? "/team/lock" : "/team/claim", payload, true, agentId);
			case "release_lock":
				return executeCommand("/team/unlock", payload, true, agentId);
			case "handoff":
				return executeCommand("/team/handoff", payload, true, agentId);
			case "tell":
				return executeCommand("/team/tell", payload, true, agentId);
			case "spawn_tab":
				return executeCommand("/team/spawn", payload, true, agentId);
			case "team_send":
				return executeCommand("/team/send", payload, true, agentId);
			case "team_poll":
				return executeCommand("/team/poll", payload, true, agentId);
			case "team_ack":
				return executeCommand("/team/ack", payload, true, agentId);
			case "board_get":
				return executeCommand("/team/board/get", payload, true, agentId);
			case "board_set":
				return executeCommand("/team/board/set", payload, true, agentId);
			case "goal":
				return executeCommand("/goal/get", payload, true, agentId);
			case "set_goal":
				return executeCommand("/goal/set", payload, true, agentId);
			case "update_task":
				return executeCommand("/goal/task", payload, true, agentId);
			case "add_finding":
				return executeCommand("/goal/finding", payload, true, agentId);
			case "directive":
				return executeCommand("/directive/get", payload, true, agentId);
			case "schedule_list":
				return executeCommand("/schedule/list", payload, true, agentId);
			case "schedule_create":
				return executeCommand("/schedule/create", payload, true, agentId);
			case "schedule_delete":
				return executeCommand("/schedule/delete", payload, true, agentId);
			case "wake_test":
				return executeCommand("/schedule/wake_test", payload, true, agentId);
			case "goc_list":
				return executeCommand("/goc/list", payload, true, agentId);
			case "session_create":
				return executeCommand("/session/create", payload, true, agentId);
			case "session_list":
				return executeCommand("/session/list", payload, true, agentId);
			case "session_get":
				return executeCommand("/session/get", payload, true, agentId);
			case "session_export":
				return executeCommand("/session/export", payload, true, agentId);
			case "checkpoint_save":
				return executeCommand("/checkpoint/save", payload, true, agentId);
			case "checkpoint_list":
				return executeCommand("/checkpoint/list", payload, true, agentId);
			case "checkpoint_restore":
				return executeCommand("/checkpoint/restore", payload, true, agentId);
			case "install_game":
				return executeCommand("/install_game", payload, true, agentId);
			case "read_chunk":
				return executeCommand("/files/read_chunk", payload, true, agentId);
			case "write_chunk":
				return executeCommand("/files/write_chunk", payload, true, agentId);
			case "sha256":
				return executeCommand("/files/sha256", payload, true, agentId);
			case "trash_list":
				return executeCommand("/files/trash/list", payload, true, agentId);
			case "midlet_status":
				return executeCommand("/midlet/status", payload, true, agentId);
			case "logs":
			case "game_logs":
			case "midlet_logs":
				return executeCommand("/midlet/logs", payload, true, agentId);
			case "save_download":
			case "download":
				return executeCommand("/studio/download", payload, true, agentId);
			case "apps":
				return executeCommand("/apps", payload, true, agentId);
			case "launch":
				return executeCommand("/launch", payload, true, agentId);
			case "redex":
				return executeCommand("/apps/redex", payload, true, agentId);
			case "macro":
				return executeCommand("/autopilot/macro", payload, true, agentId);
			case "wait":
				return executeCommand("/wait", payload, true, agentId);
			case "script_list":
				return executeCommand("/script/list", payload, true, agentId);
			case "script_get":
				return executeCommand("/script/get", payload, true, agentId);
			case "script_save":
				return executeCommand("/script/save", payload, true, agentId);
			case "script_run":
				return executeCommand("/script/run", payload, true, agentId);
			case "script_delete":
				return executeCommand("/script/delete", payload, true, agentId);
			case "screenshot":
			case "shot":
				return executeCommand("/midlet/screenshot", payload, true, agentId);
			case "key":
				return executeCommand("/midlet/key", payload, true, agentId);
			case "type_text":
			case "typetext":
				return executeCommand("/midlet/type_text", payload, true, agentId);
			case "touch":
			case "tap":
				return executeCommand("/midlet/touch", payload, true, agentId);
			case "swipe":
				return executeCommand("/midlet/swipe", payload, true, agentId);
			case "fps":
				return executeCommand("/midlet/fps", payload, true, agentId);
			case "speed":
				return executeCommand("/midlet/speed", payload, true, agentId);
			case "hold_buttons":
				return executeCommand("/midlet/hold_buttons", payload, true, agentId);
			case "record_start":
				return executeCommand("/midlet/record/start", payload, true, agentId);
			case "record_stop":
				return executeCommand("/midlet/record/stop", payload, true, agentId);
			case "record_status":
				return executeCommand("/midlet/record/status", payload, true, agentId);
			case "jar_images":
				return executeCommand("/jar/images", payload, true, agentId);
			case "jar_image_get":
				return executeCommand("/jar/image/get", payload, true, agentId);
			case "jar_image_replace":
				return executeCommand("/jar/image/replace", payload, true, agentId);
			case "jar_text_replace":
				return executeCommand("/jar/text/replace", payload, true, agentId);
			case "jar_audio":
				return executeCommand("/jar/audio", payload, true, agentId);
			case "jar_audio_convert":
				return executeCommand("/jar/audio/convert", payload, true, agentId);
			case "rms_list":
				return executeCommand("/rms/list", payload, true, agentId);
			case "rms_read":
				return executeCommand("/rms/read", payload, true, agentId);
			case "rms_write":
				return executeCommand("/rms/write", payload, true, agentId);
			case "rms_delete":
				return executeCommand("/rms/delete", payload, true, agentId);
			case "rms_backup":
				return executeCommand("/rms/backup", payload, true, agentId);
			case "hex_view":
				return executeCommand("/hex/view", payload, true, agentId);
			case "hex_patch":
				return executeCommand("/hex/patch", payload, true, agentId);
			case "jar_search":
				return executeCommand("/jar/search", payload, true, agentId);
			case "jar_diff":
				return executeCommand("/jar/diff", payload, true, agentId);
			case "asm_inspect":
				return executeCommand("/asm/inspect", payload, true, agentId);
			case "asm_patch":
				return executeCommand("/asm/patch", payload, true, agentId);
			case "decompile":
				return executeCommand("/compiler/decompile", payload, true, agentId);
			case "compile":
				return executeCommand("/compiler/compile", payload, true, agentId);
			case "rollback":
				return executeCommand("/compiler/rollback", payload, true, agentId);
			case "net_fetch":
				return executeCommand("/net/fetch", payload, true, agentId);
			case "net_download":
				return executeCommand("/net/download", payload, true, agentId);
			case "net_status":
				return executeCommand("/net/status", payload, true, agentId);
			case "ram_scan":
				return executeCommand("/midlet/ram/scan", payload, true, agentId);
			case "ram_filter":
				return executeCommand("/midlet/ram/filter", payload, true, agentId);
			case "ram_write":
				return executeCommand("/midlet/ram/write", payload, true, agentId);
			case "ram_unfreeze":
				return executeCommand("/midlet/ram/unfreeze", payload, true, agentId);
			case "ram_list":
				return executeCommand("/midlet/ram/list", payload, true, agentId);
			case "files_list":
				return executeCommand("/files/list", payload, true, agentId);
			case "files_read":
				return executeCommand("/files/read", payload, true, agentId);
			case "files_write":
				return executeCommand("/files/write", payload, true, agentId);
			case "files_restore":
				return executeCommand("/files/restore", payload, true, agentId);
			case "files_delete":
				return executeCommand("/files/delete", payload, true, agentId);
			case "term":
			case "terminal":
				return executeCommand("/term", payload, true, agentId);
			case "term_full":
				try {
					JSONObject fullArgs = new JSONObject(payload);
					fullArgs.put("full", true);
					return executeCommand("/term", fullArgs.toString(), true, agentId);
				} catch (Exception e) {
					return errorJson("invalid term_full args: " + e.getMessage());
				}
			case "cache_clear":
				return executeCommand("/midlet/cache/clear", payload, true, agentId);
			case "sync_save":
				return executeCommand("/midlet/sync_save", payload, true, agentId);
			case "restart":
				return executeCommand("/midlet/restart", payload, true, agentId);
			case "stop":
				return executeCommand("/midlet/stop", payload, true, agentId);
			default:
				if (cmd.startsWith("/")) {
					return executeCommand(cmd, payload, true, agentId);
				}
				return errorJson("Unknown Auto-Pilot command: " + rawCmd);
		}
	}

	private JSONObject handlePing(String callerId, StudioCoordinator coord) throws JSONException {
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("pong", true);
		res.put("agentId", callerId);
		res.put("controllerOwner", coord.getControllerOwner());
		res.put("port", port);
		res.put("virtualOrigin", StudioPreferences.VIRTUAL_BRIDGE_ORIGIN);
		res.put("ts", System.currentTimeMillis());
		return res;
	}

	private String handleMidletPing() {
		File stateFile = StageManager.getActiveMidletStateFile(appContext);
		if (!stateFile.exists()) {
			try {
				return new JSONObject()
						.put("ok", true)
						.put("midletConnected", false)
						.put("message", "No game (:midlet) running")
						.toString();
			} catch (JSONException e) {
				return "{\"ok\":true,\"midletConnected\":false}";
			}
		}
		try {
			return forwardToMidlet("GET", "/ping", null);
		} catch (Exception e) {
			return errorJson("Midlet ping failed: " + e.getMessage());
		}
	}

	private JSONObject handleSystemInfo(StudioCoordinator coord) throws JSONException {
		JSONObject res = StudioSystemMonitor.snapshot(appContext);
		res.put("port", port);
		res.put("emergencyStopped", emergencyStopped.get());
		res.put("controllerOwner", coord.getControllerOwner());
		res.put("studioRoot", StageManager.getStudioRootDir().getAbsolutePath());
		return res;
	}

	private JSONObject handleSnapshot(JSONObject body) throws JSONException {
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("status", handleStatus());
		res.put("systemInfo", StudioSystemMonitor.snapshot(appContext));
		res.put("logs", handleMidletLogs(body));
		res.put("directive", StudioCoordinator.getInstance(appContext).getGoalDirectiveStatus());
		File stateFile = StageManager.getActiveMidletStateFile(appContext);
		if (stateFile.exists()) {
			try {
				res.put("midletState", new JSONObject(forwardToMidlet("GET", "/state", null)));
			} catch (Exception e) {
				res.put("midletState", errorObj(e.getMessage()));
			}
			if (body.optBoolean("includeScreenshot", false)) {
				try {
					res.put("screenshot", new JSONObject(forwardToMidlet("GET", "/screenshot", null)));
				} catch (Exception e) {
					res.put("screenshot", errorObj(e.getMessage()));
				}
			}
		} else {
			res.put("midletState", new JSONObject().put("ok", false).put("running", false));
		}
		return res;
	}

	private JSONObject handleHelp(JSONObject body) throws JSONException {
		String topic = body.optString("topic", "").trim().toLowerCase(Locale.US);
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("topic", topic.isEmpty() ? "overview" : topic);

		if ("team".equals(topic)) {
			res.put("summary", "Co che da-tab AI chong xung dot + Bus tin nhan & Blackboard dung chung.");
			res.put("commands", new JSONArray()
					.put("roster() / heartbeat(task) / claimLock(resource?) / releaseLock(resource?) / handoff(toId, summary)")
					.put("teamSend({to, channel, type, text, deliverToChat}) / teamPoll({sinceSeq, unreadOnly, channel}) / teamAck(upToSeq)")
					.put("boardGet(prefix?) / boardSet(key, value, ttlSec?)")
					.put("spawnTab({role, url, task}) / tell(toId, message) / goal() / directive() / updateTask() / addFinding()"));
			return res;
		}
		if ("game".equals(topic)) {
			res.put("summary", "Dieu khien game :midlet (khong dung OCR thu vien — dung screenshot() hoac state()/snapshot()).");
			res.put("commands", new JSONArray()
					.put("apps() / launch({appDirName, stayInBrowser:true}) / state() / snapshot({lines, includeScreenshot})")
					.put("key(k, holdMs, action:'tap'|'press'|'release'|'hold') / typeText(text, {append, submit})")
					.put("tap(rx, ry) / swipe(rx1, ry1, rx2, ry2) / waitFor({ms|logRegex|stateChange|displayableClass})")
					.put("speed(multiplier, fpsLimit) / holdButtons(visible, buttons) / recordStart/Stop/Status"));
			return res;
		}
		if ("files".equals(topic) || "workspace".equals(topic)) {
			res.put("summary", "Bo nho Studio 5 thu muc: goc/ (CHI DOC), phien/ (dang mod), xuat/ (da xong), congcu/ (script/toolchain), rac/ (thung rac).");
			res.put("commands", new JSONArray()
					.put("gocList() / sessionCreate(sourceJar, name) / sessionList() / sessionGet(id) / sessionExport(id, name)")
					.put("checkpointSave(sessionId, label, appDirName) / checkpointList(sessionId) / checkpointRestore(sessionId, cpId)")
					.put("installGame(jarPath, appDirName, overwrite) / trashList() / restore(trashIdOrPath) / delete(path -> rac/)")
					.put("readChunk(path, offset, length) / writeChunk(path, offset, data, encoding, truncate) / sha256(path)"));
			return res;
		}
		if ("mod".equals(topic) || "compiler".equals(topic)) {
			res.put("summary", "Mod tai nguyen (zip4j/pngj/ffmpeg), Hex, ASM bytecode, va Bien dich/Dich nguoc doc lap tren :compiler (tu rollback khi loi 2 lan).");
			res.put("commands", new JSONArray()
					.put("jarImages(jarPath) / jarImageGet(jarPath, entry) / jarImageReplace(jarPath, entry, base64, w, h, quantizeColors)")
					.put("jarReplaceText(jarPath, find, replace, includeClassPool) / jarAudio(jarPath) / jarConvertAudio(jarPath, entry, base64, format)")
					.put("rmsList(appDirName) / rmsRead / rmsWrite / rmsDelete / rmsBackup")
					.put("hexView(path, off, len) / hexPatch(path, off, hex) / jarSearch(jarPath, q, mode) / jarDiff(jarA, jarB)")
					.put("asmInspect(jarPath, className?) / asmPatch(jarPath, className, method, desc, patchType, oldVal, newVal)")
					.put("decompile({sessionId, className?, maxClasses}) / compile({sessionId, appDirName}) / rollback({sessionId, appDirName})"));
			return res;
		}
		if ("net".equals(topic) || "schedule".equals(topic)) {
			res.put("summary", "Tuong lua mang (GET/HEAD allowlist + Tin/Duyet domain), Script nhieu buoc & Lich tu dong.");
			res.put("commands", new JSONArray()
					.put("netFetch({url, method:'GET'|'HEAD', maxBytes}) / netDownload({url, path, sha256, resume}) / netStatus(dlId)")
					.put("scriptList() / scriptGet(id) / scriptSave({id, name, steps, variables}) -> Tin/Duyet / scriptRun({id}) / scriptDelete(id)")
					.put("scheduleList() / scheduleCreate(...) / scheduleDelete(id) / wakeSelfTest()"));
			return res;
		}
		if ("ram".equals(topic)) {
			res.put("summary", "Quet & dong bang RAM game (:midlet) + theo doi tai nguyen may.");
			res.put("commands", new JSONArray()
					.put("systemInfo() -> RAM %, App PSS, CPU %, Studio MB / 2048 MB")
					.put("ramScan(query, type) / ramFilter(query) / ramWrite(id, value, freeze) / ramUnfreeze(id) / ramList()"));
			return res;
		}
		if ("actions".equals(topic)) {
			return handleActions();
		}

		res.put("summary", "J2ME Forge Full Studio Bridge v3.0. Goi ping(), snapshot(), goal(), roster(), help(topic).");
		res.put("topics", new JSONArray().put("team").put("game").put("files").put("mod").put("ram").put("net").put("actions"));
		res.put("userViewportRule", "Goc nhin nguoi dung (active tab) la bat kha xam pham.");
		return res;
	}

	private JSONObject handleActions() throws JSONException {
		JSONArray ui = new JSONArray();
		ui.put(actionDesc("chat.toggle", "Mo/dong hop chat & ban phim dieu khien game", false));
		ui.put(actionDesc("chat.prime", "Gui prompt huong dan J2MEBridge cho tab AI hien tai", false));
		ui.put(actionDesc("team.spawn", "Mo them tab Perchance goi dong doi AI (args: {role, url, task})", false));
		ui.put(actionDesc("team.tell", "Nhan tin sang tab AI khac (args: {toAgentId, message})", false));
		ui.put(actionDesc("schedule.wake_test", "Chay thu nghiem mo/danh thuc tab dong doi ai_2 ngay lap tuc", false));
		ui.put(actionDesc("ui.goal", "Mo bang Muc Tieu Chung & Chi thi dinh ky", false));
		ui.put(actionDesc("ui.team", "Mo bang Quan ly Doi AI, Khoa & Lich tu dong", false));
		ui.put(actionDesc("ui.team_chat", "Mo Hop thu nhom AI & Blackboard dung chung", false));
		ui.put(actionDesc("ui.notices", "Mo hop Thong bao & Hang cho Nguoi dung duyet", false));
		ui.put(actionDesc("ui.control", "Mo Bang dieu khien Studio, Bo nho, Reset & Quet RAM", false));
		ui.put(actionDesc("ui.blackout", "Bat che do Man hinh den ngom (an 3 lan nhanh de bat lai)", false));
		ui.put(actionDesc("ui.grab_image", "Trich xuat anh tu trang web vao studio_inbox", false));
		ui.put(actionDesc("ui.grab_text", "Luu van ban da chon/clipboard vao studio_inbox", false));
		ui.put(actionDesc("ui.stop_all", "Nut khan cap DUNG TAT CA tu dong & unfreeze RAM", false));
		ui.put(actionDesc("game.switch", "Chuyen ra cua so game (:midlet) (chi nguoi dung)", true));

		JSONArray cmds = new JSONArray()
				.put("ping").put("status").put("state").put("snapshot").put("systemInfo").put("schema").put("help").put("actions").put("uiAction")
				.put("roster").put("heartbeat").put("claimLock").put("releaseLock").put("handoff").put("tell").put("spawnTab")
				.put("teamSend").put("teamPoll").put("teamAck").put("boardGet").put("boardSet").put("directive")
				.put("goal").put("setGoal").put("updateTask").put("addFinding")
				.put("scheduleList").put("scheduleCreate").put("scheduleDelete").put("wakeSelfTest")
				.put("gocList").put("sessionCreate").put("sessionList").put("sessionGet").put("sessionExport")
				.put("checkpointSave").put("checkpointList").put("checkpointRestore").put("installGame")
				.put("readChunk").put("writeChunk").put("sha256").put("trashList")
				.put("apps").put("launch").put("logs").put("midlet_ping").put("screenshot").put("tap").put("swipe").put("key").put("typeText").put("waitFor").put("fps").put("speed").put("holdButtons")
				.put("recordStart").put("recordStop").put("recordStatus")
				.put("scriptList").put("scriptGet").put("scriptSave").put("scriptRun").put("scriptDelete")
				.put("jarImages").put("jarImageGet").put("jarImageReplace").put("jarReplaceText").put("jarAudio").put("jarConvertAudio")
				.put("rmsList").put("rmsRead").put("rmsWrite").put("rmsDelete").put("rmsBackup")
				.put("hexView").put("hexPatch").put("jarSearch").put("jarDiff").put("asmInspect").put("asmPatch")
				.put("decompile").put("compile").put("rollback")
				.put("netFetch").put("netDownload").put("netStatus")
				.put("list").put("read").put("write").put("restore").put("delete").put("saveDownload")
				.put("ramScan").put("ramFilter").put("ramWrite").put("ramUnfreeze").put("ramList")
				.put("cacheClear").put("syncSave").put("redex").put("restart").put("stop").put("macro");

		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("uiActions", ui);
		res.put("bridgeCommands", cmds);
		return res;
	}

	private static JSONObject actionDesc(String id, String desc, boolean userOnly) throws JSONException {
		JSONObject o = new JSONObject();
		o.put("actionId", id);
		o.put("description", desc);
		o.put("userOnly", userOnly);
		return o;
	}

	private JSONObject handleUiAction(JSONObject body, String callerId) throws JSONException {
		String actionId = body.optString("actionId", body.optString("action", "")).trim();
		if (actionId.isEmpty()) {
			return errorObj("Missing actionId");
		}
		if (("ui.switchTab".equalsIgnoreCase(actionId) || "switch_tab".equalsIgnoreCase(actionId)
				|| "game.switch".equalsIgnoreCase(actionId)) && !"local".equals(callerId)) {
			return errorObj("UI_PRIVATE_VIEWPORT_LOCKED: AI cannot switch user's active tab or hijack screen.");
		}
		JSONObject args = body.optJSONObject("args");
		if (args == null) {
			args = body;
		}
		return delegateUiAction(actionId, args, callerId);
	}

	private JSONObject delegateUiAction(String actionId, JSONObject args, String callerId) {
		UIActionListener listener = this.uiActionListener;
		if (listener == null) {
			return errorObj("Studio Browser UI is not active right now to run action: " + actionId);
		}
		JSONObject out = listener.onUiAction(actionId, args != null ? args : new JSONObject(), callerId);
		return out != null ? out : errorObj("Action returned empty response: " + actionId);
	}

	private JSONObject handleStatus() throws JSONException {
		StudioCoordinator coord = StudioCoordinator.getInstance(appContext);
		JSONObject sys = StudioSystemMonitor.snapshot(appContext);
		JSONObject obj = new JSONObject();
		obj.put("ok", true);
		obj.put("appName", "J2ME Forge");
		obj.put("bridgeVersion", "3.0");
		obj.put("bridgeEnabled", StudioPreferences.isBridgeEnabled(appContext));
		obj.put("port", port);
		obj.put("virtualOrigin", StudioPreferences.VIRTUAL_BRIDGE_ORIGIN);
		obj.put("emulatorDir", Config.getEmulatorDir());
		obj.put("hasAllFilesAccess", FileUtils.hasAllFilesAccess());
		obj.put("fullAuto", StudioPreferences.isFullAutoEnabled(appContext));
		obj.put("stayInBrowserDefault", StudioPreferences.isStayInBrowserEnabled(appContext));
		obj.put("emergencyStopped", emergencyStopped.get());
		obj.put("controllerOwner", coord.getControllerOwner());
		obj.put("ramUsedPercent", sys.optInt("ramUsedPercent", 0));
		obj.put("studioUsedMb", sys.optLong("studioUsedMb", 0));
		obj.put("studioQuotaMb", sys.optLong("studioQuotaMb", 2048));
		obj.put("bgServiceActive", sys.optBoolean("bgServiceActive", false));

		JSONObject health = StudioRuntimeLog.readHealth(appContext);
		if (health.length() > 0) {
			obj.put("midletHealth", health);
			obj.put("lastMidletState", health.optString("state", ""));
			if (!health.optString("lastError", "").isEmpty()) {
				obj.put("lastMidletError", health.optString("lastError", ""));
			}
		}
		File stateFile = StageManager.getActiveMidletStateFile(appContext);
		if (stateFile.exists()) {
			try {
				JSONObject mid = new JSONObject(FileUtils.getText(stateFile.getAbsolutePath()));
				obj.put("activeMidlet", mid.optString("appName", ""));
				obj.put("activeAppDir", mid.optString("appDirName", ""));
				obj.put("midletConnected", true);
			} catch (Exception e) {
				obj.put("midletConnected", false);
			}
		} else {
			obj.put("midletConnected", false);
		}
		return obj;
	}

	private JSONObject handleSchema() throws JSONException {
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("appName", "J2ME Forge");
		res.put("bridgeVersion", "3.0");
		res.put("virtualOrigin", StudioPreferences.VIRTUAL_BRIDGE_ORIGIN);
		res.put("status", handleStatus());
		res.put("systemInfo", StudioSystemMonitor.snapshot(appContext));

		JSONObject perms = new JSONObject();
		perms.put("bridgeEnabled", StudioPreferences.isBridgeEnabled(appContext));
		perms.put("allowPerchance", StudioPreferences.isAllowPerchanceEnabled(appContext));
		perms.put("filesRead", StudioPreferences.isPermFilesReadEnabled(appContext));
		perms.put("filesWrite", StudioPreferences.isPermFilesWriteEnabled(appContext));
		perms.put("ramCache", StudioPreferences.isPermRamCacheEnabled(appContext));
		perms.put("inputScreen", StudioPreferences.isPermInputScreenEnabled(appContext));
		perms.put("rebuildMacro", StudioPreferences.isPermRebuildMacroEnabled(appContext));
		perms.put("stayInBrowserDefault", StudioPreferences.isStayInBrowserEnabled(appContext));
		perms.put("bgServiceEnabled", StudioPreferences.isBgServiceEnabled(appContext));
		res.put("permissions", perms);

		JSONObject paths = new JSONObject();
		paths.put("workspaceRoot", Config.getEmulatorDir());
		paths.put("configsPattern", "configs/<appDirName>/config.json");
		paths.put("convertedPattern", "converted/<appDirName>/res.jar");
		paths.put("dexPattern", "converted/<appDirName>/converted.dex");
		paths.put("dataPattern", "data/<appDirName>/");
		paths.put("shadersDir", "shaders/");
		paths.put("studioRoot", "studio/");
		paths.put("studioGocReadOnly", "studio/goc/");
		paths.put("studioPhien", "studio/phien/");
		paths.put("studioXuat", "studio/xuat/");
		paths.put("studioVideos", "studio/xuat/videos/");
		paths.put("studioCongcu", "studio/congcu/");
		paths.put("studioScripts", "studio/congcu/scripts/");
		paths.put("studioRac", "studio/rac/");
		paths.put("studioInbox", "studio_inbox/");
		paths.put("studioDownloads", "studio_inbox/downloads/");
		paths.put("terminalCwd", Config.getEmulatorDir());
		res.put("paths", paths);

		res.put("apps", handleListApps().optJSONArray("apps"));
		res.put("jsBridgeMethods", handleActions().optJSONArray("bridgeCommands"));
		res.put("note", "Full Studio & Multi-AI Bridge v3.0 active (Perchance Forge X terminal /term). goc/ is read-only; deletes go to rac/.");
		return res;
	}

	private JSONObject handleListApps() throws JSONException {
		File convertedDir = new File(Config.getAppDir());
		JSONArray arr = new JSONArray();
		File[] dirs = convertedDir.listFiles();
		if (dirs != null) {
			for (File d : dirs) {
				if (d.isDirectory() && !d.getName().startsWith(".")) {
					JSONObject item = new JSONObject();
					item.put("dirName", d.getName());
					item.put("path", d.getAbsolutePath());
					File dex = new File(d, "converted.dex");
					File res = new File(d, "res.jar");
					item.put("hasDex", dex.exists());
					item.put("hasRes", res.exists());
					arr.put(item);
				}
			}
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("apps", arr);
		return res;
	}

	private JSONObject handleLaunch(JSONObject body) throws Exception {
		String appDirName = body.optString("appDirName", "").trim();
		String explicitPath = body.optString("path", "").trim();
		File target;
		if (!explicitPath.isEmpty()) {
			target = resolveWorkspaceFile(explicitPath);
		} else if (!appDirName.isEmpty()) {
			target = new File(Config.getAppDir(), appDirName);
		} else {
			throw new IllegalArgumentException("Missing appDirName or path");
		}
		if (!target.exists()) {
			throw new IllegalArgumentException("App not found: " + target.getName());
		}

		boolean stayInBrowser = body.has("foreground")
				? !body.optBoolean("foreground", false)
				: body.optBoolean("stayInBrowser", StudioPreferences.isStayInBrowserEnabled(appContext));
		boolean force = body.optBoolean("force", false);

		File stateFile = StageManager.getActiveMidletStateFile(appContext);
		if (!force && stateFile.exists()) {
			try {
				JSONObject active = new JSONObject(FileUtils.getText(stateFile.getAbsolutePath()));
				String runningDir = active.optString("appDirName", "");
				String runningExt = active.optString("externalAppPath", "");
				if (target.getName().equals(runningDir) || target.getAbsolutePath().equals(runningExt)) {
					String ping = forwardToMidlet("GET", "/status", null);
					JSONObject pingObj = new JSONObject(ping);
					if (pingObj.optBoolean("ok", false)) {
						JSONObject res = okMessage("Game already running: " + target.getName());
						res.put("alreadyRunning", true);
						res.put("appDirName", target.getName());
						res.put("stayInBrowser", stayInBrowser);
						res.put("midletStatus", pingObj);
						return res;
					}
				}
			} catch (Exception ignored) {
			}
		}

		String name = body.optString("name", target.getName());
		Config.startApp(appContext, name, target.getAbsolutePath(), false, null, stayInBrowser);
		JSONObject res = okMessage("Launched " + target.getName());
		res.put("launched", true);
		res.put("appDirName", target.getName());
		res.put("stayInBrowser", stayInBrowser);
		return res;
	}

	private String handleCrashLast() {
		String text = StudioCrashReporter.readLastCrash(appContext);
		JSONObject res = new JSONObject();
		try {
			res.put("ok", true);
			res.put("hasCrash", !text.isEmpty());
			res.put("text", text.length() > 16000 ? text.substring(0, 16000) : text);
		} catch (Exception ignored) {
		}
		return res.toString();
	}

	private JSONObject handleMidletLogs(JSONObject body) throws JSONException {
		int maxLines = Math.max(10, Math.min(400, body.optInt("lines", 120)));
		JSONObject health = StudioRuntimeLog.readHealth(appContext);
		JSONArray lines = StudioRuntimeLog.readTailLines(appContext, maxLines);
		JSONArray logcat = new JSONArray();
		boolean midletConnected = false;

		File stateFile = StageManager.getActiveMidletStateFile(appContext);
		if (stateFile.exists()) {
			try {
				String raw = forwardToMidlet("POST", "/logs", new JSONObject().put("lines", maxLines).toString());
				JSONObject live = new JSONObject(raw);
				if (live.optBoolean("ok", false)) {
					midletConnected = true;
					if (live.has("logcat")) {
						logcat = live.optJSONArray("logcat");
					}
					if (live.has("lines") && live.optJSONArray("lines") != null && live.optJSONArray("lines").length() > 0) {
						lines = live.optJSONArray("lines");
					}
					if (live.has("health")) {
						health = live.optJSONObject("health");
					}
				}
			} catch (Exception ignored) {
			}
		}

		StringBuilder joined = new StringBuilder();
		for (int i = 0; i < lines.length(); i++) {
			if (i > 0) {
				joined.append('\n');
			}
			joined.append(lines.optString(i, ""));
		}

		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("midletConnected", midletConnected);
		res.put("health", health);
		res.put("count", lines.length());
		res.put("lines", lines);
		res.put("logText", joined.toString());
		if (logcat != null && logcat.length() > 0) {
			res.put("logcat", logcat);
		}
		return res;
	}

	private JSONObject handleStudioDownload(JSONObject body) throws Exception {
		String fileName = body.optString("fileName", body.optString("name", "")).trim();
		if (fileName.isEmpty()) {
			String mime = body.optString("mimeType", body.optString("mime", "")).toLowerCase(Locale.US);
			String ext = mime.contains("json") ? "json"
					: (mime.contains("html") ? "html"
					: (mime.contains("markdown") ? "md" : "txt"));
			fileName = "ai_doc_" + System.currentTimeMillis() + "." + ext;
		}
		fileName = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
		if (fileName.isEmpty() || ".".equals(fileName) || "..".equals(fileName)) {
			fileName = "ai_doc_" + System.currentTimeMillis() + ".txt";
		}

		String content = body.optString("content", "");
		String encoding = body.optString("encoding", "utf8").toLowerCase(Locale.US);
		byte[] bytes;
		if ("data".equals(encoding) || content.startsWith("data:")) {
			int comma = content.indexOf(',');
			if (comma < 0) {
				throw new IllegalArgumentException("Malformed data URI");
			}
			String meta = content.substring(5, comma).toLowerCase(Locale.US);
			String payload = content.substring(comma + 1);
			if (meta.contains(";base64")) {
				bytes = Base64.decode(payload, Base64.DEFAULT);
			} else {
				String decoded = android.net.Uri.decode(payload);
				bytes = (decoded == null ? "" : decoded).getBytes(StandardCharsets.UTF_8);
			}
		} else if ("base64".equals(encoding)) {
			bytes = Base64.decode(content, Base64.DEFAULT);
		} else {
			bytes = content.getBytes(StandardCharsets.UTF_8);
		}

		String quotaErr = StudioSystemMonitor.checkWriteQuota(bytes.length);
		if (quotaErr != null) {
			throw new IllegalStateException(quotaErr);
		}

		String lower = fileName.toLowerCase(Locale.US);
		boolean isJarOrJad = lower.endsWith(".jar") || lower.endsWith(".jad") || lower.endsWith(".kjx");
		File destDir = isJarOrJad
				? new File(Config.getDownloadsDir())
				: new File(Config.getStudioInboxDir(), "downloads");
		//noinspection ResultOfMethodCallIgnored
		destDir.mkdirs();
		File outFile = new File(destDir, fileName);
		try (FileOutputStream fos = new FileOutputStream(outFile)) {
			fos.write(bytes);
		}
		StudioSystemMonitor.invalidateSizeCache();
		JSONObject res = okMessage("Saved download " + fileName);
		res.put("path", outFile.getAbsolutePath());
		res.put("size", bytes.length);
		res.put("isJarOrJad", isJarOrJad);
		return res;
	}

	private JSONObject handleRedex(JSONObject body) throws Exception {
		String appDirName = body.optString("appDirName", "").trim();
		if (appDirName.isEmpty()) {
			File stateFile = StageManager.getActiveMidletStateFile(appContext);
			if (stateFile.exists()) {
				JSONObject mid = new JSONObject(FileUtils.getText(stateFile.getAbsolutePath()));
				appDirName = mid.optString("appDirName", "").trim();
			}
		}
		if (appDirName.isEmpty() || appDirName.contains("/") || appDirName.contains("\\") || "..".equals(appDirName)) {
			throw new IllegalArgumentException("Missing or invalid appDirName");
		}
		File appDir = new File(Config.getAppDir(), appDirName);
		if (!appDir.isDirectory()) {
			throw new IllegalArgumentException("App directory not found: " + appDirName);
		}
		File resJar = new File(appDir, Config.MIDLET_RES_FILE.substring(1));
		if (!resJar.isFile()) {
			throw new IllegalArgumentException("res.jar not found for app: " + appDirName);
		}
		File targetDex = new File(appDir, Config.MIDLET_DEX_FILE.substring(1));
		File tmpDir = new File(appDir, ".redex_tmp");
		if (tmpDir.exists()) {
			FileUtils.deleteDirectory(tmpDir);
		}
		if (!tmpDir.mkdirs()) {
			throw new IOException("Cannot create temp dex dir: " + tmpDir);
		}
		File tmpDex = new File(tmpDir, "converted.dex");
		try {
			synchronized (DEX_LOCK) {
				Main.main(new String[]{
						"--no-optimize",
						"--core-library",
						"--output=" + tmpDex.getAbsolutePath(),
						resJar.getAbsolutePath()
				});
			}
			if (!tmpDex.isFile() || tmpDex.length() == 0) {
				throw new IOException("Dexer produced empty output for " + resJar.getName());
			}
			createBackupIfNeeded(targetDex, "converted/" + appDirName + "/converted.dex");
			FileUtils.copyFileUsingChannel(tmpDex, targetDex);
		} finally {
			FileUtils.deleteDirectory(tmpDir);
		}
		StageManager.clearRuntimeCaches(appContext, appDirName);
		StudioSystemMonitor.invalidateSizeCache();
		JSONObject res = okMessage("Re-dexed res.jar -> converted.dex for " + appDirName);
		res.put("appDirName", appDirName);
		res.put("dexPath", targetDex.getAbsolutePath());
		res.put("dexSize", targetDex.length());
		res.put("cacheCleared", true);
		return res;
	}

	private JSONObject handleMacro(JSONObject body, String callerId) throws Exception {
		JSONObject sys = StudioSystemMonitor.snapshot(appContext);
		if (sys.optBoolean("ramOver80", false)) {
			StudioCoordinator.getInstance(appContext).addNotice("STORAGE_RAM", "Tu choi chay macro vi RAM >= 80%");
			throw new IllegalStateException("RAM over 80% (" + sys.optInt("ramUsedPercent") + "%). Macro stopped for device stability.");
		}
		JSONArray steps = body.optJSONArray("steps");
		if (steps == null || steps.length() == 0) {
			throw new IllegalArgumentException("Missing non-empty 'steps' array");
		}
		int maxSteps = Math.min(25, steps.length());
		JSONArray results = new JSONArray();
		boolean allOk = true;
		for (int i = 0; i < maxSteps; i++) {
			if (emergencyStopped.get()) {
				allOk = false;
				JSONObject aborted = new JSONObject();
				aborted.put("step", i);
				aborted.put("ok", false);
				aborted.put("error", "Aborted by Emergency STOP");
				results.put(aborted);
				break;
			}
			JSONObject step = steps.optJSONObject(i);
			if (step == null) {
				continue;
			}
			int delayMs = Math.max(0, Math.min(5000, step.optInt("delayMs", 0)));
			if (delayMs > 0) {
				Thread.sleep(delayMs);
			}
			String cmd = step.optString("cmd", "").trim();
			Object argsObj = step.opt("args");
			String argsJson = argsObj == null ? "{}" : String.valueOf(argsObj);
			String rawOut = executeAutoPilotCommand(cmd, argsJson, callerId);
			JSONObject parsedOut;
			try {
				parsedOut = new JSONObject(rawOut);
			} catch (Exception e) {
				parsedOut = new JSONObject().put("ok", false).put("raw", rawOut);
			}
			boolean stepOk = parsedOut.optBoolean("ok", false);
			if (!stepOk) {
				allOk = false;
			}
			if (parsedOut.has("base64")) {
				String b64 = parsedOut.optString("base64", "");
				parsedOut.put("base64Length", b64.length());
				if (steps.length() > 1) {
					parsedOut.remove("base64");
				}
			}
			JSONObject entry = new JSONObject();
			entry.put("step", i);
			entry.put("cmd", cmd);
			entry.put("ok", stepOk);
			entry.put("result", parsedOut);
			results.put(entry);
		}
		JSONObject res = new JSONObject();
		res.put("ok", allOk);
		res.put("executed", results.length());
		res.put("results", results);
		return res;
	}

	private JSONObject handleFilesList(JSONObject body) throws Exception {
		String rel = body.optString("path", "");
		File dir = resolveWorkspaceFile(rel);
		if (!dir.exists() || !dir.isDirectory()) {
			throw new IllegalArgumentException("Directory not found: " + rel);
		}
		File root = new File(Config.getEmulatorDir()).getCanonicalFile();
		String rootPath = root.getAbsolutePath();
		JSONArray entries = new JSONArray();
		File[] list = dir.listFiles();
		if (list != null) {
			for (File f : list) {
				JSONObject row = new JSONObject();
				String canon = f.getCanonicalPath();
				String relative = canon.startsWith(rootPath) ? canon.substring(rootPath.length()) : f.getName();
				if (relative.startsWith("/")) {
					relative = relative.substring(1);
				}
				row.put("name", f.getName());
				row.put("path", relative);
				row.put("isDir", f.isDirectory());
				row.put("size", f.isFile() ? f.length() : 0);
				row.put("lastModified", f.lastModified());
				entries.put(row);
			}
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("baseDir", rootPath);
		res.put("entries", entries);
		return res;
	}

	private JSONObject handleFilesRead(JSONObject body) throws Exception {
		String rel = body.getString("path");
		String encoding = body.optString("encoding", "utf8").toLowerCase(Locale.US);
		File file = resolveWorkspaceFile(rel);
		if (!file.isFile()) {
			throw new IllegalArgumentException("File not found: " + rel);
		}
		if (file.length() > 4 * 1024 * 1024) {
			throw new IllegalArgumentException("File exceeds 4MB bridge read limit");
		}
		byte[] bytes;
		try (FileInputStream fis = new FileInputStream(file)) {
			bytes = IOUtils.toByteArray(fis);
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("path", rel);
		res.put("size", bytes.length);
		if ("base64".equals(encoding)) {
			res.put("encoding", "base64");
			res.put("content", Base64.encodeToString(bytes, Base64.NO_WRAP));
		} else {
			res.put("encoding", "utf8");
			res.put("content", new String(bytes, StandardCharsets.UTF_8));
		}
		return res;
	}

	private JSONObject handleFilesWrite(JSONObject body) throws Exception {
		String rel = body.getString("path");
		String content = body.optString("content", "");
		String encoding = body.optString("encoding", "utf8").toLowerCase(Locale.US);
		byte[] data = "base64".equals(encoding)
				? Base64.decode(content, Base64.DEFAULT)
				: content.getBytes(StandardCharsets.UTF_8);

		String quotaErr = StudioSystemMonitor.checkWriteQuota(data.length);
		if (quotaErr != null) {
			throw new IllegalStateException(quotaErr);
		}

		File file = resolveWorkspaceFile(rel);
		StudioWorkspaceManager.assertWritableTarget(file);
		createBackupIfNeeded(file, rel);
		File parent = file.getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs()) {
			throw new IOException("Cannot create parent dir: " + parent);
		}
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(data);
		}
		StudioSystemMonitor.invalidateSizeCache();
		JSONObject res = okMessage("Wrote " + data.length + " bytes");
		res.put("path", file.getAbsolutePath());
		return res;
	}

	private JSONObject handleFilesRestore(JSONObject body) throws Exception {
		String trashId = body.optString("trashId", "").trim();
		String rel = body.optString("path", "").trim();
		if (!trashId.isEmpty() || body.optBoolean("fromTrash", false)) {
			return StudioWorkspaceManager.restoreFromTrash(appContext, trashId.isEmpty() ? rel : trashId);
		}
		if (rel.isEmpty()) {
			throw new IllegalArgumentException("Missing path or trashId");
		}
		File target = resolveWorkspaceFile(rel);
		StudioWorkspaceManager.assertWritableTarget(target);
		File backup = getBackupFile(rel);
		if (!backup.isFile()) {
			// Fallback to trash bin lookup if no .studio_backups entry exists
			JSONObject trashTry = StudioWorkspaceManager.restoreFromTrash(appContext, rel);
			if (trashTry.optBoolean("ok", false)) {
				return trashTry;
			}
			throw new IllegalArgumentException("No backup or trash entry found for: " + rel);
		}
		File parent = target.getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs()) {
			throw new IOException("Cannot create parent dir: " + parent);
		}
		FileUtils.copyFileUsingChannel(backup, target);
		StudioSystemMonitor.invalidateSizeCache();
		JSONObject res = okMessage("Restored checkpoint for " + rel);
		res.put("path", target.getAbsolutePath());
		return res;
	}

	private JSONObject handleFilesDelete(JSONObject body, String callerId) throws Exception {
		String rel = body.getString("path");
		File target = resolveWorkspaceFile(rel);
		StudioWorkspaceManager.assertWritableTarget(target);
		File root = new File(Config.getEmulatorDir()).getCanonicalFile();
		if (target.getCanonicalFile().equals(root)) {
			throw new SecurityException("Cannot delete emulator root directory");
		}
		boolean permanent = "local".equals(callerId) && body.optBoolean("permanent", false);
		if (!permanent) {
			JSONObject trashed = StudioWorkspaceManager.moveToTrash(appContext, rel);
			StudioSystemMonitor.invalidateSizeCache();
			return trashed;
		}
		if (target.isFile()) {
			createBackupIfNeeded(target, rel);
		}
		boolean ok = target.isDirectory() ? FileUtils.deleteDirectory(target) : (!target.exists() || target.delete());
		if (!ok) {
			throw new IOException("Failed deleting: " + rel);
		}
		StudioSystemMonitor.invalidateSizeCache();
		return okMessage("Permanently deleted " + rel);
	}

	private void createBackupIfNeeded(File file, String relPath) {
		try {
			if (!file.isFile()) {
				return;
			}
			String clean = relPath == null ? "" : relPath.trim();
			while (clean.startsWith("/")) {
				clean = clean.substring(1);
			}
			if (clean.isEmpty() || clean.startsWith(".studio_backups")) {
				return;
			}
			File backup = getBackupFile(clean);
			File parent = backup.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			FileUtils.copyFileUsingChannel(file, backup);
		} catch (Exception ignored) {
		}
	}

	private File getBackupFile(String relPath) throws IOException {
		String clean = relPath == null ? "" : relPath.trim();
		while (clean.startsWith("/")) {
			clean = clean.substring(1);
		}
		return resolveWorkspaceFile(".studio_backups/" + clean + ".bak");
	}

	private File resolveWorkspaceFile(String relPath) throws IOException {
		if (relPath == null || relPath.trim().isEmpty()) {
			StageManager.ensureStudioDirectories(appContext);
			return new File(Config.getEmulatorDir()).getCanonicalFile();
		}
		return StudioWorkspaceManager.resolveWorkspacePath(appContext, relPath);
	}

	public String forwardToMidlet(String method, String path, String jsonBody) throws Exception {
		return forwardToMidlet(method, path, jsonBody, 8000);
	}

	public String forwardToMidlet(String method, String path, String jsonBody, int timeoutMs) throws Exception {
		File stateFile = StageManager.getActiveMidletStateFile(appContext);
		if (!stateFile.exists()) {
			throw new IllegalStateException("No running J2ME game (:midlet) right now");
		}
		JSONObject state = new JSONObject(FileUtils.getText(stateFile.getAbsolutePath()));
		int midletPort = state.getInt("port");
		String secret = state.getString("ipcSecret");
		return LoopbackHttp.callLoopback(midletPort, method, path, "X-IPC-Secret", secret, jsonBody, timeoutMs);
	}

	private static JSONObject okMessage(String msg) throws JSONException {
		JSONObject obj = new JSONObject();
		obj.put("ok", true);
		obj.put("message", msg);
		return obj;
	}

	private static JSONObject errorObj(String message) {
		JSONObject obj = new JSONObject();
		try {
			obj.put("ok", false);
			obj.put("error", message == null ? "Error" : message);
		} catch (JSONException ignored) {
		}
		return obj;
	}

	private static String errorJson(String message) {
		return errorObj(message).toString();
	}
}
