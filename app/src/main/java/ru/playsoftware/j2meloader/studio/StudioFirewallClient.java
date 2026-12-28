package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class StudioFirewallClient {
	private static final int MAX_FETCH_BYTES = 512 * 1024;
	private static final Map<String, JSONObject> downloads = new ConcurrentHashMap<>();

	private StudioFirewallClient() {
	}

	public static JSONObject netFetch(Context context, String urlStr, String method, int maxBytes, String requestedBy) {
		try {
			String m = (method == null || method.trim().isEmpty())
					? "GET"
					: method.trim().toUpperCase(Locale.US);
			if (!"GET".equals(m) && !"HEAD".equals(m)) {
				return errorObj("EXFILTRATION_BLOCKED: Chi cho phep GET/HEAD.");
			}
			JSONObject gate = validateUrlAccess(context, urlStr, requestedBy);
			if (gate != null) {
				return gate;
			}
			int limit = maxBytes <= 0 ? MAX_FETCH_BYTES : Math.min(MAX_FETCH_BYTES, maxBytes);
			HttpURLConnection conn = openSafeConnection(context, urlStr, m);
			try {
				int code = conn.getResponseCode();
				long contentLen = conn.getContentLength();
				byte[] data = new byte[0];
				if (!"HEAD".equals(m)) {
					InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
					if (is != null) {
						try (InputStream in = is; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
							byte[] buf = new byte[8192];
							int total = 0;
							int n;
							while ((n = in.read(buf)) > 0) {
								int take = Math.min(n, limit - total);
								if (take > 0) {
									bos.write(buf, 0, take);
									total += take;
								}
								if (total >= limit) break;
							}
							data = bos.toByteArray();
						}
					}
				}
				String ct = conn.getContentType();
				boolean isBinary = ct != null && !ct.contains("text") && !ct.contains("json")
						&& !ct.contains("xml") && !ct.contains("javascript");
				JSONObject res = new JSONObject();
				res.put("ok", code >= 200 && code < 400);
				res.put("statusCode", code);
				res.put("contentType", ct == null ? "" : ct);
				res.put("contentLength", contentLen);
				res.put("bytesRead", data.length);
				res.put("truncated", contentLen > limit || data.length >= limit);
				res.put("encoding", isBinary ? "base64" : "utf8");
				res.put("body", isBinary
						? Base64.encodeToString(data, Base64.NO_WRAP)
						: new String(data, StandardCharsets.UTF_8));
				return res;
			} finally {
				conn.disconnect();
			}
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject netDownload(Context context, String urlStr, String targetPath,
										 String expectedSha256, boolean resume, String requestedBy) {
		String dlId = "dl_" + System.currentTimeMillis();
		try {
			JSONObject gate = validateUrlAccess(context, urlStr, requestedBy);
			if (gate != null) {
				return gate;
			}
			File dst = StudioWorkspaceManager.resolveWorkspacePath(context, targetPath);
			StudioWorkspaceManager.assertWritableTarget(dst);
			File parent = dst.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			File partFile = new File(parent, dst.getName() + ".part");
			long existingBytes = (resume && partFile.isFile()) ? partFile.length() : 0L;
			if (!resume && partFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				partFile.delete();
			}

			final String rangeHeader = existingBytes > 0L ? ("bytes=" + existingBytes + "-") : null;
			HttpURLConnection conn = (HttpURLConnection) new URL(urlStr.trim()).openConnection();
			conn.setInstanceFollowRedirects(false);
			conn.setConnectTimeout(15000);
			conn.setReadTimeout(30000);
			conn.setRequestMethod("GET");
			if (rangeHeader != null) {
				conn.setRequestProperty("Range", rangeHeader);
			}
			conn = followSafeRedirects(context, conn, "GET", rangeHeader, requestedBy);

			try {
				int code = conn.getResponseCode();
				if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
					return errorObj("HTTP " + code);
				}
				long remainingLen = conn.getContentLength();
				if (code == HttpURLConnection.HTTP_OK && existingBytes > 0L) {
					existingBytes = 0L;
					if (partFile.exists()) {
						//noinspection ResultOfMethodCallIgnored
						partFile.delete();
					}
				}
				final long baselineUsed = StudioSystemMonitor.getStudioUsedBytes();
				long totalExpected = remainingLen > 0 ? existingBytes + remainingLen : -1L;
				if (remainingLen > 0 && baselineUsed + remainingLen > StudioSystemMonitor.STUDIO_QUOTA_BYTES) {
					return errorObj("Tai xuong se vuot han muc Studio 2 GB.");
				}

				updateProgress(dlId, urlStr, dst, existingBytes, totalExpected, "DOWNLOADING");
				long written = existingBytes;
				try (InputStream in = conn.getInputStream();
					 RandomAccessFile raf = new RandomAccessFile(partFile, "rw")) {
					if (existingBytes == 0L) {
						raf.setLength(0L);
					}
					raf.seek(existingBytes);
					byte[] buf = new byte[16384];
					int n;
					while ((n = in.read(buf)) > 0) {
						raf.write(buf, 0, n);
						written += n;
						long added = Math.max(0L, written - existingBytes);
						if (baselineUsed + added > StudioSystemMonitor.STUDIO_QUOTA_BYTES) {
							updateProgress(dlId, urlStr, dst, written, totalExpected, "QUOTA_EXCEEDED");
							return errorObj("Vuot han muc dung luong Studio 2 GB khi dang tai.");
						}
						updateProgress(dlId, urlStr, dst, written, totalExpected, "DOWNLOADING");
					}
				}
				if (dst.exists()) {
					//noinspection ResultOfMethodCallIgnored
					dst.delete();
				}
				if (!partFile.renameTo(dst)) {
					return errorObj("Khong the luu file tai ve: " + dst.getName());
				}
				String actualSha = StudioWorkspaceManager.sha256File(dst);
				if (expectedSha256 != null && !expectedSha256.trim().isEmpty()
						&& !actualSha.equalsIgnoreCase(expectedSha256.trim())) {
					//noinspection ResultOfMethodCallIgnored
					dst.delete();
					updateProgress(dlId, urlStr, dst, written, totalExpected, "SHA256_MISMATCH");
					return errorObj("SHA-256 khong khop (expected=" + expectedSha256 + ", actual=" + actualSha + ")");
				}
				updateProgress(dlId, urlStr, dst, dst.length(), dst.length(), "DONE");
				JSONObject res = new JSONObject();
				res.put("ok", true);
				res.put("downloadId", dlId);
				res.put("path", StudioWorkspaceManager.toRelativeToStudio(dst));
				res.put("size", dst.length());
				res.put("sha256", actualSha);
				return res;
			} finally {
				conn.disconnect();
				StudioSystemMonitor.invalidateSizeCache();
			}
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject getDownloadProgress(String downloadId) {
		try {
			if (downloadId != null && !downloadId.isEmpty() && downloads.containsKey(downloadId)) {
				JSONObject o = new JSONObject(downloads.get(downloadId).toString());
				o.put("ok", true);
				return o;
			}
			JSONObject dlMap = new JSONObject();
			for (Map.Entry<String, JSONObject> e : downloads.entrySet()) {
				dlMap.put(e.getKey(), e.getValue());
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("downloads", dlMap);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	private static JSONObject validateUrlAccess(Context context, String urlStr, String requestedBy) throws JSONException {
		if (urlStr == null || urlStr.trim().isEmpty()) {
			return errorObj("Thieu URL.");
		}
		Uri uri = Uri.parse(urlStr.trim());
		String scheme = uri.getScheme();
		if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
			return errorObj("Chi ho tro HTTP/HTTPS.");
		}
		String host = uri.getHost();
		if (host == null || host.trim().isEmpty()) {
			return errorObj("URL khong hop le.");
		}
		String lowerUrl = urlStr.toLowerCase(Locale.US);
		if (lowerUrl.length() > 2048 || lowerUrl.contains("j2me-studio")
				|| lowerUrl.contains("/studio/phien/") || lowerUrl.contains(".rsh")
				|| lowerUrl.contains("data/data/")) {
			return errorObj("EXFILTRATION_BLOCKED: URL nghi van chua du lieu cuc bo.");
		}
		if (!StudioPreferences.isNetDomainApproved(context, host)) {
			String normalizedHost = host.toLowerCase(Locale.US);
			JSONObject payload = new JSONObject();
			payload.put("domain", normalizedHost);
			payload.put("url", urlStr);
			JSONObject apr = StudioCoordinator.getInstance(context).submitApproval(
					"domain",
					"Mo quyen mang: " + normalizedHost,
					"AI yeu cau truy cap " + urlStr,
					requestedBy == null ? "ai" : requestedBy,
					payload);
			JSONObject err = new JSONObject();
			err.put("ok", false);
			err.put("error", "DOMAIN_NOT_APPROVED");
			err.put("domain", normalizedHost);
			err.put("approvalId", apr.optString("id"));
			err.put("message", "Ten mien chua duoc duyet. Da gui vao Tin/Duyet.");
			return err;
		}
		return null;
	}

	private static HttpURLConnection openSafeConnection(Context context, String urlStr, String method) throws Exception {
		HttpURLConnection conn = (HttpURLConnection) new URL(urlStr.trim()).openConnection();
		conn.setInstanceFollowRedirects(false);
		conn.setConnectTimeout(15000);
		conn.setReadTimeout(20000);
		conn.setRequestMethod(method);
		return followSafeRedirects(context, conn, method, null, "redirect");
	}

	private static HttpURLConnection followSafeRedirects(Context context, HttpURLConnection conn,
														 String method, String rangeHeader, String requestedBy) throws Exception {
		for (int i = 0; i < 4; i++) {
			int code = conn.getResponseCode();
			if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP
					|| code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308) {
				String loc = conn.getHeaderField("Location");
				URL baseUrl = conn.getURL();
				conn.disconnect();
				if (loc == null || loc.trim().isEmpty()) {
					throw new IllegalStateException("Redirect missing Location");
				}
				String resolvedLoc = new URL(baseUrl, loc.trim()).toString();
				JSONObject gate = validateUrlAccess(context, resolvedLoc, requestedBy);
				if (gate != null) {
					throw new SecurityException(gate.optString("error", "REDIRECT_BLOCKED"));
				}
				conn = (HttpURLConnection) new URL(resolvedLoc).openConnection();
				conn.setInstanceFollowRedirects(false);
				conn.setConnectTimeout(15000);
				conn.setReadTimeout(25000);
				conn.setRequestMethod(method);
				if (rangeHeader != null && !rangeHeader.isEmpty()) {
					conn.setRequestProperty("Range", rangeHeader);
				}
			} else {
				return conn;
			}
		}
		conn.disconnect();
		throw new IllegalStateException("Too many redirects");
	}

	private static void updateProgress(String dlId, String url, File dst, long bytes, long total, String status) {
		try {
			JSONObject o = new JSONObject();
			o.put("downloadId", dlId);
			o.put("url", url);
			o.put("target", dst.getName());
			o.put("bytes", bytes);
			o.put("totalBytes", total);
			o.put("status", status);
			o.put("updatedAtMs", System.currentTimeMillis());
			downloads.put(dlId, o);
		} catch (Exception ignored) {
		}
	}

	private static JSONObject errorObj(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Network error" : msg);
		} catch (JSONException ignored) {
		}
		return o;
	}
}
