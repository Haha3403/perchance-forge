package ru.playsoftware.j2meloader.studio;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import ru.playsoftware.j2meloader.util.FileUtils;

public final class StudioScriptEngine {
	private static final int MAX_DEPTH = 4;
	private static final int MAX_TOTAL_STEPS = 250;
	private static final int MAX_REPEAT = 50;

	private static StudioScriptEngine instance;
	private final Context appContext;

	private StudioScriptEngine(Context context) {
		this.appContext = context.getApplicationContext();
		StageManager.ensureStudioDirectories(this.appContext);
	}

	public static synchronized StudioScriptEngine getInstance(Context context) {
		if (instance == null) {
			instance = new StudioScriptEngine(context);
		}
		return instance;
	}

	public synchronized void reload() {
		StageManager.ensureStudioDirectories(appContext);
	}

	public synchronized JSONObject listScripts() {
		try {
			StageManager.ensureStudioDirectories(appContext);
			File dir = StageManager.getStudioScriptsDir();
			File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
			JSONArray arr = new JSONArray();
			if (files != null) {
				Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
				for (File f : files) {
					try {
						JSONObject s = new JSONObject(FileUtils.getText(f.getAbsolutePath()));
						JSONObject summary = new JSONObject();
						summary.put("id", s.optString("id"));
						summary.put("name", s.optString("name"));
						summary.put("description", s.optString("description", ""));
						summary.put("createdBy", s.optString("createdBy", ""));
						summary.put("approved", s.optBoolean("approved", false));
						summary.put("enabled", s.optBoolean("enabled", false));
						summary.put("consecutiveFailures", s.optInt("consecutiveFailures", 0));
						JSONArray steps = s.optJSONArray("steps");
						summary.put("stepCount", steps != null ? steps.length() : 0);
						summary.put("updatedAt", s.optString("updatedAt", ""));
						arr.put(summary);
					} catch (Exception ignored) {
					}
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("scripts", arr);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject getScript(String scriptId) {
		try {
			File f = resolveScriptFile(scriptId);
			if (!f.isFile()) {
				return errorObj("Khong tim thay script: " + scriptId);
			}
			JSONObject s = new JSONObject(FileUtils.getText(f.getAbsolutePath()));
			s.put("ok", true);
			return s;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized JSONObject saveScript(String callerId, JSONObject body) {
		try {
			StageManager.ensureStudioDirectories(appContext);
			String quotaErr = StudioSystemMonitor.checkWriteQuota(64 * 1024L);
			if (quotaErr != null) {
				return errorObj(quotaErr);
			}
			String rawId = body.optString("id", "").trim();
			String name = body.optString("name", "").trim();
			if (name.isEmpty()) name = rawId.isEmpty() ? ("Script " + System.currentTimeMillis() % 10000) : rawId;
			String scriptId = rawId.isEmpty()
					? name.toLowerCase(Locale.US).replaceAll("[^a-z0-9._-]", "_")
					: rawId.replaceAll("[^a-zA-Z0-9._-]", "_");
			if (scriptId.isEmpty()) scriptId = "scr_" + System.currentTimeMillis();

			JSONArray steps = body.optJSONArray("steps");
			if (steps == null || steps.length() == 0) {
				return errorObj("Script phai co it nhat 1 buoc (steps array).");
			}

			boolean isAi = callerId != null && !callerId.trim().isEmpty() && !"local".equals(callerId.trim());
			boolean approved = !isAi && body.optBoolean("approved", true);

			JSONObject doc = new JSONObject();
			doc.put("id", scriptId);
			doc.put("name", name);
			doc.put("description", body.optString("description", ""));
			doc.put("createdBy", isAi ? callerId : "user");
			doc.put("approved", approved);
			doc.put("enabled", approved);
			doc.put("consecutiveFailures", 0);
			doc.put("variables", body.optJSONObject("variables") != null ? body.optJSONObject("variables") : new JSONObject());
			doc.put("steps", steps);
			doc.put("updatedAt", nowStr());

			FileUtils.writeText(resolveScriptFile(scriptId), doc.toString(2));

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("scriptId", scriptId);
			res.put("approved", approved);
			if (!approved) {
				JSONObject aprPayload = new JSONObject();
				aprPayload.put("scriptId", scriptId);
				JSONObject apr = StudioCoordinator.getInstance(appContext).submitApproval(
						"script",
						name,
						steps.length() + " buoc — " + doc.optString("description", ""),
						callerId,
						aprPayload);
				res.put("status", "PENDING_APPROVAL");
				res.put("approvalId", apr.optString("id"));
				res.put("message", "Script da luu vao studio/congcu/scripts/ va cho nguoi dung duyet trong Tin/Duyet.");
			} else {
				res.put("status", "APPROVED");
			}
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized void setScriptApproved(String scriptId, boolean approved) {
		try {
			File f = resolveScriptFile(scriptId);
			if (!f.isFile()) return;
			JSONObject doc = new JSONObject(FileUtils.getText(f.getAbsolutePath()));
			doc.put("approved", approved);
			doc.put("enabled", approved);
			if (approved) doc.put("consecutiveFailures", 0);
			doc.put("updatedAt", nowStr());
			FileUtils.writeText(f, doc.toString(2));
		} catch (Exception ignored) {
		}
	}

	public synchronized JSONObject deleteScript(String scriptId) {
		try {
			File f = resolveScriptFile(scriptId);
			if (!f.isFile()) {
				return errorObj("Khong tim thay script: " + scriptId);
			}
			return StudioWorkspaceManager.moveToTrash(appContext, StudioWorkspaceManager.toRelativeToStudio(f));
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public JSONObject runScript(StudioBridgeServer bridge, String scriptId, JSONArray inlineSteps,
								JSONObject varsInput, String callerId) {
		JSONObject savedDoc = null;
		File savedFile = null;
		try {
			boolean isAi = callerId != null && !callerId.trim().isEmpty() && !"local".equals(callerId.trim());
			JSONArray steps = inlineSteps;
			Map<String, String> vars = new HashMap<>();

			if (scriptId != null && !scriptId.trim().isEmpty()) {
				savedFile = resolveScriptFile(scriptId);
				if (!savedFile.isFile()) {
					return errorObj("Khong tim thay script: " + scriptId);
				}
				savedDoc = new JSONObject(FileUtils.getText(savedFile.getAbsolutePath()));
				if (!savedDoc.optBoolean("approved", false)) {
					return errorObj("SCRIPT_NOT_APPROVED: Script '" + scriptId + "' chua duoc nguoi dung duyet trong Tin/Duyet.");
				}
				if (!savedDoc.optBoolean("enabled", true)) {
					return errorObj("SCRIPT_DISABLED: Script '" + scriptId + "' da tu tat sau 2 lan loi.");
				}
				steps = savedDoc.optJSONArray("steps");
				JSONObject defVars = savedDoc.optJSONObject("variables");
				if (defVars != null) copyJsonVars(defVars, vars);
			} else if (isAi) {
				return errorObj("AI phai luu script bang scriptSave va duoc duyet truoc khi chay (hoac dung batch/macro ngan cho lenh don gian).");
			}

			if (varsInput != null) copyJsonVars(varsInput, vars);
			if (steps == null || steps.length() == 0) {
				return errorObj("Khong co buoc nao de chay.");
			}

			JSONArray stepLog = new JSONArray();
			int[] counter = {0};
			execSteps(bridge, steps, vars, stepLog, counter, 0, callerId);

			if (savedDoc != null && savedFile != null) {
				savedDoc.put("consecutiveFailures", 0);
				savedDoc.put("lastRunAt", nowStr());
				FileUtils.writeText(savedFile, savedDoc.toString(2));
			}

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("scriptId", scriptId == null ? "" : scriptId);
			res.put("stepsExecuted", counter[0]);
			res.put("results", stepLog);
			res.put("variables", new JSONObject(vars));
			return res;
		} catch (Exception e) {
			if (savedDoc != null && savedFile != null) {
				try {
					int fails = savedDoc.optInt("consecutiveFailures", 0) + 1;
					savedDoc.put("consecutiveFailures", fails);
					if (fails >= 2) {
						savedDoc.put("enabled", false);
						StudioCoordinator.getInstance(appContext).addNotice("ERROR",
								"Script '" + savedDoc.optString("name", savedDoc.optString("id")) + "' loi 2 lan -> tu tat.");
					}
					FileUtils.writeText(savedFile, savedDoc.toString(2));
				} catch (Exception ignored) {
				}
			}
			return errorObj(e.getMessage());
		}
	}

	private void execSteps(StudioBridgeServer bridge, JSONArray steps, Map<String, String> vars,
						   JSONArray outLog, int[] counter, int depth, String callerId) throws Exception {
		if (depth > MAX_DEPTH) {
			throw new IllegalStateException("Vuot qua do sau long nhau toi da (" + MAX_DEPTH + ").");
		}
		for (int i = 0; i < steps.length(); i++) {
			if (bridge.isEmergencyStopped()) {
				throw new IllegalStateException("Da dung boi nut DUNG TAT CA (Emergency STOP).");
			}
			JSONObject sys = StudioSystemMonitor.snapshot(appContext);
			if (sys.optBoolean("ramOver80", false)) {
				bridge.triggerEmergencyStopIfOverloaded();
				throw new IllegalStateException("RAM > 80% — tu dong dung script de bao ve may.");
			}
			if (counter[0] >= MAX_TOTAL_STEPS) {
				throw new IllegalStateException("Vuot gioi han " + MAX_TOTAL_STEPS + " buoc/lan chay.");
			}

			JSONObject step = steps.optJSONObject(i);
			if (step == null) continue;
			String cmd = step.optString("cmd", step.optString("op", "")).trim().toLowerCase(Locale.US);
			if (cmd.isEmpty()) continue;

			JSONObject rawArgs = step.optJSONObject("args");
			if (rawArgs == null) rawArgs = step;
			JSONObject args = substituteVars(rawArgs, vars);

			counter[0]++;

			if ("repeat".equals(cmd) || "loop".equals(cmd)) {
				int count = Math.max(1, Math.min(MAX_REPEAT, args.optInt("count", 1)));
				JSONArray bodySteps = step.optJSONArray("steps");
				if (bodySteps == null) continue;
				String idxVar = args.optString("indexVar", "i");
				for (int r = 0; r < count; r++) {
					vars.put(idxVar, String.valueOf(r));
					execSteps(bridge, bodySteps, vars, outLog, counter, depth + 1, callerId);
				}
				continue;
			}
			if ("if".equals(cmd)) {
				boolean cond = evalCondition(args, vars);
				JSONArray branch = cond ? step.optJSONArray("then") : step.optJSONArray("else");
				if (branch != null) {
					execSteps(bridge, branch, vars, outLog, counter, depth + 1, callerId);
				}
				continue;
			}
			if ("setvar".equals(cmd) || "set_var".equals(cmd)) {
				String varName = args.optString("name", "").trim();
				if (!varName.isEmpty()) {
					vars.put(varName, args.optString("value", ""));
				}
				continue;
			}
			if ("log".equals(cmd)) {
				String msg = args.optString("message", "");
				if (outLog.length() < 80) {
					outLog.put(new JSONObject().put("step", counter[0]).put("cmd", "log").put("message", msg));
				}
				continue;
			}
			if ("wait".equals(cmd) || "sleep".equals(cmd)) {
				JSONObject w = waitForCondition(bridge, args);
				if (outLog.length() < 80) {
					outLog.put(new JSONObject().put("step", counter[0]).put("cmd", "wait").put("ok", w.optBoolean("ok")));
				}
				if (!w.optBoolean("ok") && step.optBoolean("stopOnError", false)) {
					throw new IllegalStateException("Wait failed: " + w.optString("error"));
				}
				continue;
			}
			if ("teamsend".equals(cmd) || "team_send".equals(cmd)) {
				StudioCoordinator.getInstance(appContext).sendTeamMessage(
						callerId,
						args.optString("to", "all"),
						args.optString("channel", "general"),
						"script",
						"",
						args.optString("text", ""),
						null,
						args.optBoolean("deliverToChat", false));
				continue;
			}
			if ("blackboardset".equals(cmd) || "board_set".equals(cmd)) {
				StudioCoordinator.getInstance(appContext).setBlackboard(
						callerId,
						args.optString("key", ""),
						args.opt("value"),
						args.optLong("ttlSec", 0L));
				continue;
			}

			// Dispatch supported bridge command as local-approved script step
			String routePath = mapScriptCmdToRoute(cmd);
			if (routePath == null) {
				throw new IllegalArgumentException("Lenh script khong ho tro: " + cmd);
			}
			String outStr = bridge.executeCommand(routePath, args.toString(), true, callerId);
			JSONObject outJson = new JSONObject(outStr);
			String saveAs = step.optString("saveAs", "").trim();
			if (!saveAs.isEmpty()) {
				vars.put(saveAs, outJson.optString("value", outJson.optString("summary", outStr)));
				if (outJson.has("displayableClass")) vars.put(saveAs + ".screen", outJson.optString("displayableClass"));
				if (outJson.has("count")) vars.put(saveAs + ".count", String.valueOf(outJson.optInt("count")));
			}
			if (outLog.length() < 80) {
				JSONObject entry = new JSONObject();
				entry.put("step", counter[0]);
				entry.put("cmd", cmd);
				entry.put("ok", outJson.optBoolean("ok", true));
				if (!outJson.optBoolean("ok", true)) entry.put("error", outJson.optString("error", ""));
				outLog.put(entry);
			}
			if (!outJson.optBoolean("ok", true) && step.optBoolean("stopOnError", true)) {
				throw new IllegalStateException("Buoc #" + counter[0] + " (" + cmd + ") that bai: " + outJson.optString("error"));
			}
		}
	}

	// Step 3 `wait` condition helper: supports ms, logRegex, stateChange (or displayableClass)
	public JSONObject waitForCondition(StudioBridgeServer bridge, JSONObject body) {
		try {
			long ms = body.optLong("ms", 0L);
			String logRegex = body.optString("logRegex", "").trim();
			boolean waitStateChange = body.optBoolean("stateChange", false);
			String targetClass = body.optString("displayableClass", "").trim();
			long timeoutMs = Math.max(200L, Math.min(20000L, body.optLong("timeoutMs", ms > 0 ? ms : 8000L)));

			if (logRegex.isEmpty() && !waitStateChange && targetClass.isEmpty()) {
				long sleepMs = Math.max(0L, Math.min(20000L, ms > 0 ? ms : 500L));
				long end = System.currentTimeMillis() + sleepMs;
				while (System.currentTimeMillis() < end) {
					if (bridge.isEmergencyStopped()) {
						return errorObj("Da dung boi Emergency STOP.");
					}
					Thread.sleep(Math.min(150L, Math.max(10L, end - System.currentTimeMillis())));
				}
				return new JSONObject().put("ok", true).put("waitedMs", sleepMs);
			}

			Pattern pattern = logRegex.isEmpty() ? null : Pattern.compile(logRegex);
			String baselineClass = "";
			String baselineScreen = "";
			if (waitStateChange) {
				JSONObject st0 = new JSONObject(bridge.executeCommand("/midlet/state", "{}", false, "local"));
				baselineClass = st0.optString("displayableClass", "");
				baselineScreen = st0.optString("summary", "");
			}

			long start = System.currentTimeMillis();
			long deadline = start + timeoutMs;
			while (System.currentTimeMillis() < deadline) {
				if (bridge.isEmergencyStopped()) {
					return errorObj("Da dung boi Emergency STOP.");
				}
				if (pattern != null) {
					JSONArray tail = StudioRuntimeLog.readTailLines(appContext, 60);
					for (int i = 0; i < tail.length(); i++) {
						String line = tail.optString(i, "");
						if (pattern.matcher(line).find()) {
							return new JSONObject()
									.put("ok", true)
									.put("matched", "logRegex")
									.put("line", line)
									.put("waitedMs", System.currentTimeMillis() - start);
						}
					}
				}
				if (waitStateChange || !targetClass.isEmpty()) {
					JSONObject st = new JSONObject(bridge.executeCommand("/midlet/state", "{}", false, "local"));
					String curCls = st.optString("displayableClass", "");
					String curSum = st.optString("summary", "");
					if (!targetClass.isEmpty() && curCls.contains(targetClass)) {
						return new JSONObject()
								.put("ok", true)
								.put("matched", "displayableClass")
								.put("state", st)
								.put("waitedMs", System.currentTimeMillis() - start);
					}
					if (waitStateChange && (!curCls.equals(baselineClass) || !curSum.equals(baselineScreen))) {
						return new JSONObject()
								.put("ok", true)
								.put("matched", "stateChange")
								.put("state", st)
								.put("waitedMs", System.currentTimeMillis() - start);
					}
				}
				Thread.sleep(220);
			}
			return errorObj("Timeout cho dieu kien (" + timeoutMs + " ms).");
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	private static String mapScriptCmdToRoute(String cmd) {
		switch (cmd) {
			case "tap":
			case "touch":
				return "/midlet/touch";
			case "swipe":
				return "/midlet/swipe";
			case "key":
				return "/midlet/key";
			case "typetext":
			case "type_text":
				return "/midlet/type_text";
			case "screenshot":
			case "shot":
				return "/midlet/screenshot";
			case "state":
				return "/midlet/state";
			case "snapshot":
				return "/snapshot";
			case "logs":
				return "/midlet/logs";
			case "speed":
				return "/midlet/speed";
			case "holdbuttons":
			case "hold_buttons":
				return "/midlet/hold_buttons";
			case "ramscan":
			case "ram_scan":
				return "/midlet/ram/scan";
			case "ramfilter":
			case "ram_filter":
				return "/midlet/ram/filter";
			case "ramwrite":
			case "ram_write":
				return "/midlet/ram/write";
			case "ramunfreeze":
			case "ram_unfreeze":
				return "/midlet/ram/unfreeze";
			default:
				return null;
		}
	}

	private static boolean evalCondition(JSONObject args, Map<String, String> vars) {
		String left = args.has("var") ? safe(vars.get(args.optString("var", ""))) : args.optString("left", "");
		if (args.has("equals")) return left.equals(args.optString("equals", ""));
		if (args.has("notEquals")) return !left.equals(args.optString("notEquals", ""));
		if (args.has("contains")) return left.contains(args.optString("contains", ""));
		if (args.has("gt")) {
			try {
				return Double.parseDouble(left) > args.getDouble("gt");
			} catch (Exception e) {
				return false;
			}
		}
		if (args.has("lt")) {
			try {
				return Double.parseDouble(left) < args.getDouble("lt");
			} catch (Exception e) {
				return false;
			}
		}
		return !left.isEmpty() && !"false".equalsIgnoreCase(left) && !"0".equals(left);
	}

	private static JSONObject substituteVars(JSONObject src, Map<String, String> vars) throws JSONException {
		JSONObject out = new JSONObject();
		Iterator<String> keys = src.keys();
		while (keys.hasNext()) {
			String k = keys.next();
			Object v = src.get(k);
			if (v instanceof String) {
				String s = (String) v;
				for (Map.Entry<String, String> e : vars.entrySet()) {
					s = s.replace("${" + e.getKey() + "}", e.getValue());
				}
				out.put(k, s);
			} else {
				out.put(k, v);
			}
		}
		return out;
	}

	private static void copyJsonVars(JSONObject src, Map<String, String> dst) {
		Iterator<String> it = src.keys();
		while (it.hasNext()) {
			String k = it.next();
			dst.put(k, String.valueOf(src.opt(k)));
		}
	}

	private File resolveScriptFile(String scriptId) {
		String clean = scriptId.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
		if (clean.endsWith(".json")) clean = clean.substring(0, clean.length() - 5);
		return new File(StageManager.getStudioScriptsDir(), clean + ".json");
	}

	private static String nowStr() {
		return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
	}

	private static String safe(String s) {
		return s == null ? "" : s;
	}

	private static JSONObject errorObj(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Script error" : msg);
		} catch (JSONException ignored) {
		}
		return o;
	}
}
