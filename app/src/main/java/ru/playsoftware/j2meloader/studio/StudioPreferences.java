package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.preference.PreferenceManager;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import ru.playsoftware.j2meloader.util.Constants;

public final class StudioPreferences {
	public static final String DEFAULT_PERCHANCE_URL = "https://perchance.org";
	public static final String VIRTUAL_BRIDGE_HOST = "j2me-studio.local";
	public static final String VIRTUAL_BRIDGE_ORIGIN = "https://" + VIRTUAL_BRIDGE_HOST;
	private static final SecureRandom RANDOM = new SecureRandom();

	private StudioPreferences() {
	}

	private static SharedPreferences prefs(Context context) {
		return PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
	}

	public static synchronized String getOrCreateToken(Context context) {
		SharedPreferences sp = prefs(context);
		String token = sp.getString(Constants.PREF_STUDIO_BRIDGE_TOKEN, null);
		if (token == null || token.trim().isEmpty()) {
			token = generateNewToken();
			sp.edit().putString(Constants.PREF_STUDIO_BRIDGE_TOKEN, token).apply();
		}
		return token;
	}

	public static synchronized String regenerateToken(Context context) {
		String token = generateNewToken();
		prefs(context).edit().putString(Constants.PREF_STUDIO_BRIDGE_TOKEN, token).apply();
		return token;
	}

	private static String generateNewToken() {
		byte[] bytes = new byte[12];
		RANDOM.nextBytes(bytes);
		StringBuilder sb = new StringBuilder("j2me_st_");
		for (byte b : bytes) {
			sb.append(String.format(Locale.US, "%02x", b));
		}
		return sb.toString();
	}

	public static boolean isBridgeEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_BRIDGE_ENABLED, true);
	}

	public static void setBridgeEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_BRIDGE_ENABLED, enabled).apply();
	}

	public static boolean isAllowPerchanceEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_ALLOW_PERCHANCE, true);
	}

	public static void setAllowPerchanceEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_ALLOW_PERCHANCE, enabled).apply();
	}

	public static boolean isPermFilesReadEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_PERM_FILES_READ, true);
	}

	public static void setPermFilesReadEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_PERM_FILES_READ, enabled).apply();
	}

	public static boolean isPermFilesWriteEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_PERM_FILES_WRITE, true);
	}

	public static void setPermFilesWriteEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_PERM_FILES_WRITE, enabled).apply();
	}

	public static boolean isPermRamCacheEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_PERM_RAM_CACHE, true);
	}

	public static void setPermRamCacheEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_PERM_RAM_CACHE, enabled).apply();
	}

	public static boolean isPermInputScreenEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_PERM_INPUT_SCREEN, true);
	}

	public static void setPermInputScreenEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_PERM_INPUT_SCREEN, enabled).apply();
	}

	public static boolean isPermRebuildMacroEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_PERM_REBUILD_MACRO, true);
	}

	public static void setPermRebuildMacroEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_PERM_REBUILD_MACRO, enabled).apply();
	}

	public static boolean isFullAutoEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_FULL_AUTO, true);
	}

	public static void setFullAutoEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_FULL_AUTO, enabled).apply();
	}

	public static boolean isKeepAliveBrowserEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_KEEP_ALIVE_BROWSER, true);
	}

	public static void setKeepAliveBrowserEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_KEEP_ALIVE_BROWSER, enabled).apply();
	}

	public static boolean isStayInBrowserEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_STAY_IN_BROWSER, true);
	}

	public static void setStayInBrowserEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_STAY_IN_BROWSER, enabled).apply();
	}

	public static boolean isBgServiceEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_BG_SERVICE, true);
	}

	public static void setBgServiceEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_BG_SERVICE, enabled).apply();
	}

	public static int getLeaseTimeoutSec(Context context) {
		return Math.max(20, Math.min(300, prefs(context).getInt(Constants.PREF_STUDIO_LEASE_SEC, 60)));
	}

	public static void setLeaseTimeoutSec(Context context, int sec) {
		prefs(context).edit().putInt(Constants.PREF_STUDIO_LEASE_SEC, Math.max(20, Math.min(300, sec))).apply();
	}

	public static int getMaxAiTabs(Context context) {
		return Math.max(2, Math.min(6, prefs(context).getInt(Constants.PREF_STUDIO_MAX_TABS, 3)));
	}

	public static void setMaxAiTabs(Context context, int count) {
		prefs(context).edit().putInt(Constants.PREF_STUDIO_MAX_TABS, Math.max(2, Math.min(6, count))).apply();
	}

	public static boolean isGoalDirectiveEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_GOAL_DIRECTIVE_ENABLED, false);
	}

	public static void setGoalDirectiveEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_GOAL_DIRECTIVE_ENABLED, enabled).apply();
	}

	public static String getGoalDirectiveText(Context context) {
		return prefs(context).getString(Constants.PREF_STUDIO_GOAL_DIRECTIVE_TEXT, "");
	}

	public static void setGoalDirectiveText(Context context, String text) {
		prefs(context).edit().putString(Constants.PREF_STUDIO_GOAL_DIRECTIVE_TEXT, text == null ? "" : text).apply();
	}

	public static int getGoalDirectiveIntervalSec(Context context) {
		return Math.max(15, Math.min(3600, prefs(context).getInt(Constants.PREF_STUDIO_GOAL_DIRECTIVE_INTERVAL_SEC, 120)));
	}

	public static void setGoalDirectiveIntervalSec(Context context, int sec) {
		prefs(context).edit().putInt(Constants.PREF_STUDIO_GOAL_DIRECTIVE_INTERVAL_SEC, Math.max(15, Math.min(3600, sec))).apply();
	}

	public static String getGoalDirectiveTarget(Context context) {
		String val = prefs(context).getString(Constants.PREF_STUDIO_GOAL_DIRECTIVE_TARGET, "controller");
		if (!"controller".equals(val) && !"all_live".equals(val) && !"focused".equals(val)) {
			return "controller";
		}
		return val;
	}

	public static void setGoalDirectiveTarget(Context context, String target) {
		if (!"controller".equals(target) && !"all_live".equals(target) && !"focused".equals(target)) {
			target = "controller";
		}
		prefs(context).edit().putString(Constants.PREF_STUDIO_GOAL_DIRECTIVE_TARGET, target).apply();
	}

	public static Set<String> getNetAllowedDomains(Context context) {
		Set<String> stored = prefs(context).getStringSet(Constants.PREF_STUDIO_NET_ALLOWED_DOMAINS, null);
		Set<String> result = new HashSet<>();
		result.add("perchance.org");
		if (stored != null) {
			for (String s : stored) {
				if (s != null && !s.trim().isEmpty()) {
					result.add(s.trim().toLowerCase(Locale.US));
				}
			}
		}
		return result;
	}

	public static boolean isNetDomainApproved(Context context, String host) {
		if (host == null || host.trim().isEmpty()) {
			return false;
		}
		String lower = host.trim().toLowerCase(Locale.US);
		if ("127.0.0.1".equals(lower) || "localhost".equals(lower) || VIRTUAL_BRIDGE_HOST.equals(lower)) {
			return true;
		}
		for (String allowed : getNetAllowedDomains(context)) {
			if (lower.equals(allowed) || lower.endsWith("." + allowed)) {
				return true;
			}
		}
		return false;
	}

	public static void approveNetDomain(Context context, String domain) {
		if (domain == null || domain.trim().isEmpty()) {
			return;
		}
		Set<String> next = getNetAllowedDomains(context);
		next.add(domain.trim().toLowerCase(Locale.US));
		prefs(context).edit().putStringSet(Constants.PREF_STUDIO_NET_ALLOWED_DOMAINS, next).apply();
	}

	public static void removeNetDomain(Context context, String domain) {
		if (domain == null) {
			return;
		}
		String lower = domain.trim().toLowerCase(Locale.US);
		if ("perchance.org".equals(lower)) {
			return;
		}
		Set<String> next = getNetAllowedDomains(context);
		next.remove(lower);
		prefs(context).edit().putStringSet(Constants.PREF_STUDIO_NET_ALLOWED_DOMAINS, next).apply();
	}

	public static void resetToolsPrefsOnly(Context context) {
		prefs(context).edit()
				.remove(Constants.PREF_STUDIO_ALLOWED_HOSTS)
				.remove(Constants.PREF_STUDIO_NET_ALLOWED_DOMAINS)
				.remove(Constants.PREF_STUDIO_GOAL_DIRECTIVE_ENABLED)
				.remove(Constants.PREF_STUDIO_GOAL_DIRECTIVE_TEXT)
				.remove(Constants.PREF_STUDIO_GOAL_DIRECTIVE_INTERVAL_SEC)
				.remove(Constants.PREF_STUDIO_GOAL_DIRECTIVE_TARGET)
				.remove(Constants.PREF_STUDIO_LAST_URL)
				.apply();
	}

	public static String getLastBrowserUrl(Context context) {
		return prefs(context).getString(Constants.PREF_STUDIO_LAST_URL, DEFAULT_PERCHANCE_URL);
	}

	public static void setLastBrowserUrl(Context context, String url) {
		if (url != null && !url.trim().isEmpty()) {
			prefs(context).edit().putString(Constants.PREF_STUDIO_LAST_URL, url).apply();
		}
	}

	public static boolean isAutoPilotEnabled(Context context) {
		return prefs(context).getBoolean(Constants.PREF_STUDIO_AUTOPILOT, true);
	}

	public static void setAutoPilotEnabled(Context context, boolean enabled) {
		prefs(context).edit().putBoolean(Constants.PREF_STUDIO_AUTOPILOT, enabled).apply();
	}

	public static Set<String> getAllowedHosts(Context context) {
		Set<String> stored = prefs(context).getStringSet(Constants.PREF_STUDIO_ALLOWED_HOSTS, null);
		Set<String> result = new HashSet<>();
		if (stored != null) {
			result.addAll(stored);
		}
		return result;
	}

	public static String extractHost(String url) {
		if (url == null || url.trim().isEmpty()) {
			return "";
		}
		try {
			Uri uri = Uri.parse(url.trim());
			String host = uri.getHost();
			return host == null ? "" : host.toLowerCase(Locale.US);
		} catch (Exception e) {
			return "";
		}
	}

	public static boolean isPerchanceHost(String host) {
		if (host == null || host.isEmpty()) {
			return false;
		}
		String lower = host.toLowerCase(Locale.US);
		return "perchance.org".equals(lower) || lower.endsWith(".perchance.org");
	}

	public static boolean isUrlAllowed(Context context, String url) {
		String host = extractHost(url);
		if (host.isEmpty()) {
			return false;
		}
		if ("127.0.0.1".equals(host) || "localhost".equals(host) || VIRTUAL_BRIDGE_HOST.equals(host)) {
			return true;
		}
		if (isPerchanceHost(host) && isAllowPerchanceEnabled(context)) {
			return true;
		}
		Set<String> allowed = getAllowedHosts(context);
		if (allowed.contains("*")) {
			return true;
		}
		for (String entry : allowed) {
			String normalized = entry.toLowerCase(Locale.US);
			if (host.equals(normalized) || host.endsWith("." + normalized)) {
				return true;
			}
		}
		return false;
	}

	public static boolean toggleHostAllowed(Context context, String url) {
		String host = extractHost(url);
		if (host.isEmpty()) {
			return false;
		}
		Set<String> next = getAllowedHosts(context);
		boolean currentlyAllowed = isUrlAllowed(context, url);
		if (isPerchanceHost(host)) {
			if (currentlyAllowed) {
				setAllowPerchanceEnabled(context, false);
				next.remove(host);
				next.remove("perchance.org");
				prefs(context).edit().putStringSet(Constants.PREF_STUDIO_ALLOWED_HOSTS, next).apply();
				return false;
			} else {
				setAllowPerchanceEnabled(context, true);
				next.add(host);
				prefs(context).edit().putStringSet(Constants.PREF_STUDIO_ALLOWED_HOSTS, next).apply();
				return true;
			}
		}
		boolean nowAllowed;
		if (next.contains(host)) {
			next.remove(host);
			nowAllowed = false;
		} else {
			next.add(host);
			nowAllowed = true;
		}
		prefs(context).edit().putStringSet(Constants.PREF_STUDIO_ALLOWED_HOSTS, next).apply();
		return nowAllowed;
	}

	public static String buildConnectionPack(Context context, int port) {
		String token = getOrCreateToken(context);
		return "=== J2ME FORGE BRIDGE v3.0 (FULL STUDIO + MULTI-AI) ===\n"
				+ "JS Bridge (moi tab/iframe): window.J2MEBridge (async) | window.J2MEStudio (native)\n"
				+ "Virtual HTTPS: " + VIRTUAL_BRIDGE_ORIGIN + "/api/...\n"
				+ "Loopback HTTP: http://127.0.0.1:" + port + "\n"
				+ "Header: X-Studio-Token: " + token + "\n\n"
				+ "J2MEBridge JS API:\n"
				+ "- Core: help(topic), actions(), agentId(), ping(), status(), state(), snapshot(), systemInfo(), schema()\n"
				+ "- Team & Messaging: roster(), heartbeat(task), claimLock(res), releaseLock(res), spawnTab({role,url,task}), tell(toId,msg), teamSend(o), teamPoll(o), teamAck(seq), boardGet(p), boardSet(k,v), handoff(toId,sum), goal(), directive(), updateTask(), addFinding()\n"
				+ "- Workspace (goc=READ ONLY): sessionCreate(o), sessionList(), sessionExport(id), checkpointSave(id,label), checkpointList(id), checkpointRestore(id,cpId), installGame(path,overwrite), readChunk(p,off,len), writeChunk(p,off,b64,trunc), sha256(p), trashList(), restore(p), delete(p)\n"
				+ "- Game Control & Media: apps(), launch(), restart(), stop(), logs(), screenshot(), tap(), swipe(), key(k,mode,holdMs), typeText(txt,opts), waitFor(o), speed(mult,fps), holdButtons(show,btns), recordStart(o), recordStop(), scriptList/Save/Run/Delete\n"
				+ "- Mod & Compiler (:compiler): jarImages/ReplacePng, jarReplaceText, jarAudio/ConvertAudio, rmsList/Read/Write, hexView/Patch, jarSearch, jarDiff, asmInspect/Patch, decompile(o), compile(o), rollback(appDir)\n"
				+ "- Network (GET/HEAD allowlist): netFetch(url), netDownload(url,path,sha256)\n";
	}

	public static String buildPerchancePrompt(Context context, int port) {
		return buildPerchancePrompt(context, port, "ai_1");
	}

	public static String buildPerchancePrompt(Context context, int port, String agentId) {
		String token = getOrCreateToken(context);
		return "Ban la thanh vien ID `" + agentId + "` dang ket noi voi J2ME Forge v3.0 (Multi-AI + Mod Studio) tren Android.\n"
				+ "Cach 1 (execute_js): goi truc tiep `await window.J2MEBridge.*` (da nhung san vao moi tab/iframe):\n"
				+ "  - Khoi dau: ping(), help(), actions(), goal(), roster(), systemInfo(), snapshot(), state()\n"
				+ "  - Phoi hop nhom & Tin nhan: teamSend({to,channel,type,text,deliverToChat}), teamPoll(), teamAck(seq), boardGet(), boardSet(k,v), spawnTab(), tell(), handoff()\n"
				+ "  - Phien & Khoi phuc: sessionCreate(), sessionExport(), checkpointSave/Restore(), installGame(), readChunk(), writeChunk(), sha256()\n"
				+ "  - Game, Mod & :compiler: screenshot(), key(k,mode,holdMs), typeText(), waitFor(), speed(), holdButtons(), recordStart/Stop(), scriptSave/Run(), jarImages/ReplacePng/ReplaceText/ConvertAudio(), rmsList/Read/Write(), hexView/Patch(), jarSearch/Diff(), asmInspect/Patch(), decompile(), compile(), netFetch/Download()\n"
				+ "  Hoac HTTPS ao: " + VIRTUAL_BRIDGE_ORIGIN + "/sdk.js | Loopback: http://127.0.0.1:" + port + " | Token: " + token + "\n\n"
				+ "Cach 2 (tra loi van ban): kem 1 block `<j2me_cmd>{\"cmd\":\"TEN_LENH\",\"args\":{...}}</j2me_cmd>`.\n"
				+ "Quy tac an toan bat buoc: `studio/goc/` chi doc; chi CHI HUY moi sua file/dieu khien game; khong dung file bi khoa (`LOCKED_BY_PEER`); script/domain moi phai cho nguoi dung duyet.\n"
				+ "Hay bat dau bang `ping()`, `goal()`, `snapshot()` va `help()`.";
	}

	public static String buildPerchanceGeneratorTemplate(Context context, int port) {
		String token = getOrCreateToken(context);
		return "// === DAN VAO PERCHANCE GENERATOR (PERCHANCE.ORG/NEW) ===\n"
				+ "// Khung Perchance Script (ben trai):\n"
				+ "ai = {import:ai-text-plugin}\n"
				+ "title = J2ME Forge AI Controller\n\n"
				+ "// Khung HTML (ben phai):\n"
				+ "$output =\n"
				+ "  <div style=\"font-family:sans-serif;padding:12px;background:#16181d;color:#eee;min-height:100vh\">\n"
				+ "    <h3 style=\"margin:0 0 8px\">J2ME Forge Controller</h3>\n"
				+ "    <div id=\"st\" style=\"font-size:12px;color:#9fd;margin-bottom:8px\">Dang kiem tra J2MEBridge...</div>\n"
				+ "    <div style=\"display:flex;gap:6px;flex-wrap:wrap;margin-bottom:8px\">\n"
				+ "      <button onclick=\"run('status',()=>J2MEBridge.status())\">Status</button>\n"
				+ "      <button onclick=\"shot()\">Chup Game</button>\n"
				+ "      <button onclick=\"run('UP',()=>J2MEBridge.key('UP'))\">Up</button>\n"
				+ "      <button onclick=\"run('DOWN',()=>J2MEBridge.key('DOWN'))\">Down</button>\n"
				+ "      <button onclick=\"run('LEFT',()=>J2MEBridge.key('LEFT'))\">Left</button>\n"
				+ "      <button onclick=\"run('RIGHT',()=>J2MEBridge.key('RIGHT'))\">Right</button>\n"
				+ "      <button onclick=\"run('FIRE',()=>J2MEBridge.key('FIRE'))\">FIRE</button>\n"
				+ "      <button onclick=\"run('SOFT_LEFT',()=>J2MEBridge.key('SOFT_LEFT'))\">Soft L</button>\n"
				+ "      <button onclick=\"run('SOFT_RIGHT',()=>J2MEBridge.key('SOFT_RIGHT'))\">Soft R</button>\n"
				+ "      <button onclick=\"run('restart',()=>J2MEBridge.restart())\">Restart</button>\n"
				+ "    </div>\n"
				+ "    <img id=\"scr\" style=\"max-width:100%;border:1px solid #333;display:none;margin-bottom:8px\"/>\n"
				+ "    <textarea id=\"prompt\" rows=\"3\" style=\"width:100%\" placeholder=\"Ra lenh cho AI (VD: quet RAM mau 100 roi sua thanh 9999)...\"></textarea>\n"
				+ "    <button onclick=\"askAi()\" style=\"margin-top:6px;padding:8px 14px;background:#e91e63;color:#fff;border:0\">Gui AI & Tu chay</button>\n"
				+ "    <pre id=\"log\" style=\"background:#0d0e12;padding:8px;font-size:11px;white-space:pre-wrap;margin-top:8px\"></pre>\n"
				+ "  </div>\n"
				+ "  <script>\n"
				+ "    const TOKEN = " + org.json.JSONObject.quote(token) + ";\n"
				+ "    const PORT = " + port + ";\n"
				+ "    async function run(name, fn){ const r = await fn(); log(name, r); return r; }\n"
				+ "    async function shot(){\n"
				+ "      const dataUrl = await J2MEBridge.screenshot();\n"
				+ "      if(typeof dataUrl === 'string' && dataUrl.startsWith('data:image')){\n"
				+ "        const img=document.getElementById('scr'); img.src=dataUrl; img.style.display='block';\n"
				+ "        log('screenshot', 'OK ('+dataUrl.length+' chars)');\n"
				+ "      } else { log('screenshot', dataUrl); }\n"
				+ "    }\n"
				+ "    async function askAi(){\n"
				+ "      const q = document.getElementById('prompt').value.trim(); if(!q) return;\n"
				+ "      log('USER', q);\n"
				+ "      if(typeof ai === 'function'){\n"
				+ "        const sys = (window.J2MEStudio && window.J2MEStudio.getSystemPrompt) ? window.J2MEStudio.getSystemPrompt() : '';\n"
				+ "        const out = await ai({instruction: sys + '\\nYeu cau: ' + q});\n"
				+ "        const txt = String((out && (out.generatedText||out)) || '');\n"
				+ "        log('AI', txt);\n"
				+ "        const m = txt.match(/<j2me_cmd>([\\s\\S]*?)<\\/j2me_cmd>/i);\n"
				+ "        if(m && window.J2MEStudio && window.J2MEStudio.runAutoCommand){\n"
				+ "          const parsed = JSON.parse(m[1]);\n"
				+ "          const res = JSON.parse(window.J2MEStudio.runAutoCommand(parsed.cmd, JSON.stringify(parsed.args||{})));\n"
				+ "          log('RUN:'+parsed.cmd, res);\n"
				+ "        }\n"
				+ "      } else {\n"
				+ "        log('INFO', 'Hay dung AI Editor hoac nut Chat trong app J2ME Forge.');\n"
				+ "      }\n"
				+ "    }\n"
				+ "    function log(t, o){ const el=document.getElementById('log'); el.textContent = '['+t+'] '+(typeof o==='string'?o:JSON.stringify(o,null,2)).slice(0,1200)+'\\n'+el.textContent.slice(0,3000); }\n"
				+ "    (window.J2MEBridge ? J2MEBridge.status() : fetch('" + VIRTUAL_BRIDGE_ORIGIN + "/api/status',{headers:{'X-Studio-Token':TOKEN}}).then(r=>r.json()))\n"
				+ "      .then(r=>{ document.getElementById('st').textContent = r.ok ? ('Da ket noi J2MEBridge: '+(r.activeMidlet||'San sang')) : (r.error||'Chua mo quyen trang'); });\n"
				+ "  </script>\n";
	}
}
