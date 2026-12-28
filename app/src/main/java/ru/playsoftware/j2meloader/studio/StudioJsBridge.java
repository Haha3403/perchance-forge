package ru.playsoftware.j2meloader.studio;

import android.app.Activity;
import android.net.Uri;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import ru.playsoftware.j2meloader.R;
import ru.playsoftware.j2meloader.config.Config;

public class StudioJsBridge {
	public interface BridgeListener {
		void onAutoCommandExecuted(String agentId, String cmd, String argsJson, String resultJson);
		void onAiReplyObserved(String agentId, String previewText);
		default void onFileDownloaded(String savedPath, boolean isJarOrJad, long sizeBytes) {
		}
	}

	private final Activity activity;
	private final String agentId;
	private volatile String currentUrl = "";
	private volatile BridgeListener listener;

	public StudioJsBridge(Activity activity) {
		this(activity, "ai_1");
	}

	public StudioJsBridge(Activity activity, String agentId) {
		this.activity = activity;
		this.agentId = (agentId == null || agentId.trim().isEmpty()) ? "ai_1" : agentId.trim();
	}

	public String getBoundAgentId() {
		return agentId;
	}

	public void setListener(BridgeListener listener) {
		this.listener = listener;
	}

	public void setCurrentUrl(String url) {
		this.currentUrl = url == null ? "" : url;
	}

	public String getCurrentUrl() {
		return currentUrl;
	}

	public boolean isAuthorized() {
		return StudioPreferences.isBridgeEnabled(activity)
				&& StudioPreferences.isUrlAllowed(activity, currentUrl);
	}

	@JavascriptInterface
	public String getAgentId() {
		return agentId;
	}

	@JavascriptInterface
	public boolean authorized() {
		return isAuthorized();
	}

	@JavascriptInterface
	public boolean isAutoPilotActive() {
		return isAuthorized()
				&& StudioPreferences.isAutoPilotEnabled(activity)
				&& !StudioBridgeServer.getInstance(activity).isEmergencyStopped();
	}

	@JavascriptInterface
	public String getSystemPrompt() {
		int port = StudioBridgeServer.ensureStarted(activity);
		return StudioPreferences.buildPerchancePrompt(activity, port, agentId);
	}

	@JavascriptInterface
	public int getPort() {
		if (!isAuthorized()) {
			return -1;
		}
		return StudioBridgeServer.ensureStarted(activity);
	}

	@JavascriptInterface
	public String getSchema() {
		if (!isAuthorized()) {
			return "{\"ok\":false,\"error\":\"Site not authorized in J2ME Forge Browser.\"}";
		}
		StudioBridgeServer.ensureStarted(activity);
		return StudioBridgeServer.getInstance(activity).executeCommand("/schema", "{}", true, agentId);
	}

	@JavascriptInterface
	public String getMidletLogs(int maxLines) {
		if (!isAuthorized()) {
			return "{\"ok\":false,\"error\":\"Site not authorized in J2ME Forge Browser.\"}";
		}
		StudioBridgeServer.ensureStarted(activity);
		int cap = maxLines <= 0 ? 120 : maxLines;
		return StudioBridgeServer.getInstance(activity).executeCommand("/midlet/logs", "{\"lines\":" + cap + "}", true, agentId);
	}

	@JavascriptInterface
	public String call(String path, String jsonBody) {
		if (!isAuthorized()) {
			return "{\"ok\":false,\"error\":\"Site not authorized in J2ME Forge Browser. Enable site permission or use callWithToken().\"}";
		}
		StudioBridgeServer.ensureStarted(activity);
		String res = StudioBridgeServer.getInstance(activity).executeCommand(path, jsonBody, true, agentId);
		notifyCommand(path, jsonBody, res);
		return res;
	}

	@JavascriptInterface
	public String runAutoCommand(String cmd, String argsJson) {
		if (!isAuthorized()) {
			return "{\"ok\":false,\"error\":\"Site not authorized. Tap 'Trang: Dang khoa' to unlock.\"}";
		}
		StudioBridgeServer.ensureStarted(activity);
		String res = StudioBridgeServer.getInstance(activity).executeAutoPilotCommand(cmd, argsJson, agentId);
		notifyCommand(cmd, argsJson, res);
		return res;
	}

	@JavascriptInterface
	public void reportAiReply(String previewText) {
		StudioCoordinator.getInstance(activity).heartbeat(agentId, "replied");
		BridgeListener l = listener;
		if (l != null && previewText != null && !previewText.trim().isEmpty()) {
			activity.runOnUiThread(() -> l.onAiReplyObserved(agentId, previewText.trim()));
		}
	}

	@JavascriptInterface
	public String callWithToken(String token, String path, String jsonBody) {
		if (!StudioPreferences.isBridgeEnabled(activity)) {
			return "{\"ok\":false,\"error\":\"Studio Bridge is disabled in settings.\"}";
		}
		String expected = StudioPreferences.getOrCreateToken(activity);
		if (token == null || !expected.equals(token.trim())) {
			return "{\"ok\":false,\"error\":\"Invalid Studio Bridge Token.\"}";
		}
		StudioBridgeServer.ensureStarted(activity);
		String res = StudioBridgeServer.getInstance(activity).executeCommand(path, jsonBody, true, agentId);
		notifyCommand(path, jsonBody, res);
		return res;
	}

	private void notifyCommand(String cmd, String argsJson, String resultJson) {
		BridgeListener l = listener;
		if (l != null) {
			activity.runOnUiThread(() -> l.onAutoCommandExecuted(agentId, cmd, argsJson, resultJson));
		}
	}

	@JavascriptInterface
	public String saveGrabbedImage(String dataUriOrBase64, String suggestedName) {
		return saveGrabbedAsset("images", dataUriOrBase64, suggestedName, "png");
	}

	@JavascriptInterface
	public String saveDownloadedBlob(String dataUriOrBase64, String suggestedName, String mimeType) {
		try {
			if (dataUriOrBase64 == null || dataUriOrBase64.trim().isEmpty()) {
				return "{\"ok\":false,\"error\":\"Empty download payload\"}";
			}
			String raw = dataUriOrBase64.trim();
			String resolvedMime = mimeType == null ? "" : mimeType.trim().toLowerCase(Locale.US);
			byte[] bytes;

			if (raw.startsWith("data:")) {
				int comma = raw.indexOf(',');
				if (comma < 0) {
					return "{\"ok\":false,\"error\":\"Malformed data URI\"}";
				}
				String meta = raw.substring(5, comma).toLowerCase(Locale.US);
				String payload = raw.substring(comma + 1);
				boolean isBase64 = meta.endsWith(";base64") || meta.contains(";base64;");
				String metaMime = meta.split(";")[0].trim();
				if (resolvedMime.isEmpty() && !metaMime.isEmpty()) {
					resolvedMime = metaMime;
				}
				if (isBase64) {
					bytes = Base64.decode(payload, Base64.DEFAULT);
				} else {
					String decoded = Uri.decode(payload);
					bytes = (decoded == null ? "" : decoded).getBytes(StandardCharsets.UTF_8);
				}
			} else {
				try {
					bytes = Base64.decode(raw, Base64.DEFAULT);
				} catch (IllegalArgumentException e) {
					bytes = raw.getBytes(StandardCharsets.UTF_8);
				}
			}

			String quotaErr = StudioSystemMonitor.checkWriteQuota(bytes.length);
			if (quotaErr != null) {
				return "{\"ok\":false,\"error\":\"" + escapeJson(quotaErr) + "\"}";
			}

			String ext = inferExtension(suggestedName, resolvedMime);
			String fallback = "download_" + timestamp() + "." + ext;
			String clean = sanitizeName(suggestedName, fallback);
			if (!clean.contains(".") && !ext.isEmpty()) {
				clean = clean + "." + ext;
			}
			String lowerClean = clean.toLowerCase(Locale.US);
			boolean isJarOrJad = lowerClean.endsWith(".jar") || lowerClean.endsWith(".jad") || lowerClean.endsWith(".kjx");

			File destDir = isJarOrJad
					? new File(Config.getDownloadsDir())
					: new File(Config.getStudioInboxDir(), "downloads");
			//noinspection ResultOfMethodCallIgnored
			destDir.mkdirs();
			File outFile = new File(destDir, clean);
			try (FileOutputStream fos = new FileOutputStream(outFile)) {
				fos.write(bytes);
			}
			StudioSystemMonitor.invalidateSizeCache();
			final String savedPath = outFile.getAbsolutePath();
			final long totalBytes = bytes.length;
			BridgeListener l = listener;
			activity.runOnUiThread(() -> {
				if (l != null) {
					l.onFileDownloaded(savedPath, isJarOrJad, totalBytes);
				} else {
					Toast.makeText(activity, activity.getString(R.string.studio_saved_to, savedPath), Toast.LENGTH_LONG).show();
				}
			});
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", savedPath);
			res.put("size", totalBytes);
			res.put("isJarOrJad", isJarOrJad);
			return res.toString();
		} catch (Exception e) {
			return "{\"ok\":false,\"error\":\"" + escapeJson(e.getMessage()) + "\"}";
		}
	}

	@JavascriptInterface
	public String saveGrabbedText(String text, String suggestedName) {
		try {
			byte[] bytes = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
			String quotaErr = StudioSystemMonitor.checkWriteQuota(bytes.length);
			if (quotaErr != null) {
				return "{\"ok\":false,\"error\":\"" + escapeJson(quotaErr) + "\"}";
			}
			File dir = new File(Config.getStudioInboxDir(), "texts");
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
			String clean = sanitizeName(suggestedName, "note_" + timestamp() + ".txt");
			File out = new File(dir, clean);
			try (FileOutputStream fos = new FileOutputStream(out)) {
				fos.write(bytes);
			}
			StudioSystemMonitor.invalidateSizeCache();
			final String savedPath = out.getAbsolutePath();
			activity.runOnUiThread(() ->
					Toast.makeText(activity, activity.getString(R.string.studio_saved_to, savedPath), Toast.LENGTH_LONG).show());
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", savedPath);
			return res.toString();
		} catch (Exception e) {
			return "{\"ok\":false,\"error\":\"" + escapeJson(e.getMessage()) + "\"}";
		}
	}

	private String saveGrabbedAsset(String subDir, String dataUriOrBase64, String suggestedName, String defaultExt) {
		try {
			if (dataUriOrBase64 == null || dataUriOrBase64.trim().isEmpty()) {
				return "{\"ok\":false,\"error\":\"Empty image data\"}";
			}
			String raw = dataUriOrBase64.trim();
			String ext = defaultExt;
			String base64 = raw;
			int comma = raw.indexOf(',');
			if (raw.startsWith("data:") && comma > 0) {
				String meta = raw.substring(5, comma).toLowerCase(Locale.US);
				if (meta.contains("jpeg") || meta.contains("jpg")) {
					ext = "jpg";
				} else if (meta.contains("webp")) {
					ext = "webp";
				} else if (meta.contains("gif")) {
					ext = "gif";
				}
				base64 = raw.substring(comma + 1);
			}
			byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
			String quotaErr = StudioSystemMonitor.checkWriteQuota(bytes.length);
			if (quotaErr != null) {
				return "{\"ok\":false,\"error\":\"" + escapeJson(quotaErr) + "\"}";
			}
			File dir = new File(Config.getStudioInboxDir(), subDir);
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
			String fallback = "asset_" + timestamp() + "." + ext;
			String clean = sanitizeName(suggestedName, fallback);
			if (!clean.contains(".")) {
				clean = clean + "." + ext;
			}
			File out = new File(dir, clean);
			try (FileOutputStream fos = new FileOutputStream(out)) {
				fos.write(bytes);
			}
			StudioSystemMonitor.invalidateSizeCache();
			final String savedPath = out.getAbsolutePath();
			activity.runOnUiThread(() ->
					Toast.makeText(activity, activity.getString(R.string.studio_saved_to, savedPath), Toast.LENGTH_LONG).show());
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", savedPath);
			res.put("size", bytes.length);
			return res.toString();
		} catch (Exception e) {
			return "{\"ok\":false,\"error\":\"" + escapeJson(e.getMessage()) + "\"}";
		}
	}

	private static String inferExtension(String suggestedName, String mimeType) {
		if (suggestedName != null) {
			int dot = suggestedName.lastIndexOf('.');
			if (dot >= 0 && dot < suggestedName.length() - 1) {
				String ext = suggestedName.substring(dot + 1).replaceAll("[^a-zA-Z0-9]", "");
				if (!ext.isEmpty() && ext.length() <= 8) {
					return ext.toLowerCase(Locale.US);
				}
			}
		}
		if (mimeType != null && !mimeType.isEmpty()) {
			if (mimeType.contains("java-archive") || mimeType.contains("x-jar")) {
				return "jar";
			}
			if (mimeType.contains("app-descriptor")) {
				return "jad";
			}
			if (mimeType.contains("markdown")) {
				return "md";
			}
			if (mimeType.contains("json")) {
				return "json";
			}
			if (mimeType.contains("html")) {
				return "html";
			}
			if (mimeType.contains("text/plain")) {
				return "txt";
			}
			String mapped = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
			if (mapped != null && !mapped.isEmpty()) {
				return mapped;
			}
		}
		return "bin";
	}

	private static String sanitizeName(String input, String fallback) {
		if (input == null || input.trim().isEmpty()) {
			return fallback;
		}
		String cleaned = input.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
		return cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned) ? fallback : cleaned;
	}

	private static String timestamp() {
		return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
	}

	private static String escapeJson(String s) {
		return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
	}
}
