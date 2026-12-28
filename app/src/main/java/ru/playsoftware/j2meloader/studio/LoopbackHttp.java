package ru.playsoftware.j2meloader.studio;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class LoopbackHttp {
	private LoopbackHttp() {
	}

	public static final class HttpRequest {
		public final String method;
		public final String path;
		public final String rawQuery;
		public final Map<String, String> query = new HashMap<>();
		public final Map<String, String> headers = new HashMap<>();
		public final byte[] bodyBytes;

		HttpRequest(String method, String path, String rawQuery, Map<String, String> headers, byte[] bodyBytes) {
			this.method = method;
			this.path = path;
			this.rawQuery = rawQuery;
			this.headers.putAll(headers);
			this.bodyBytes = bodyBytes;
			parseQuery(rawQuery, this.query);
		}

		public String bodyString() {
			return bodyBytes.length == 0 ? "" : new String(bodyBytes, StandardCharsets.UTF_8);
		}

		public String header(String lowerKey) {
			return headers.get(lowerKey.toLowerCase(Locale.US));
		}
	}

	public static HttpRequest readRequest(InputStream rawIn) throws IOException {
		BufferedInputStream in = new BufferedInputStream(rawIn, 8192);
		String requestLine = readLine(in);
		if (requestLine == null || requestLine.isEmpty()) {
			return null;
		}
		String[] parts = requestLine.split(" ");
		if (parts.length < 2) {
			return null;
		}
		String method = parts[0].trim().toUpperCase(Locale.US);
		String fullTarget = parts[1].trim();
		String path = fullTarget;
		String rawQuery = "";
		int qIdx = fullTarget.indexOf('?');
		if (qIdx >= 0) {
			path = fullTarget.substring(0, qIdx);
			rawQuery = fullTarget.substring(qIdx + 1);
		}

		Map<String, String> headers = new HashMap<>();
		int contentLength = 0;
		String line;
		while ((line = readLine(in)) != null && !line.isEmpty()) {
			int colon = line.indexOf(':');
			if (colon > 0) {
				String key = line.substring(0, colon).trim().toLowerCase(Locale.US);
				String val = line.substring(colon + 1).trim();
				headers.put(key, val);
				if ("content-length".equals(key)) {
					try {
						contentLength = Math.max(0, Math.min(8 * 1024 * 1024, Integer.parseInt(val)));
					} catch (NumberFormatException ignored) {
					}
				}
			}
		}

		byte[] body = new byte[contentLength];
		int read = 0;
		while (read < contentLength) {
			int n = in.read(body, read, contentLength - read);
			if (n < 0) {
				break;
			}
			read += n;
		}
		if (read < contentLength) {
			byte[] truncated = new byte[read];
			System.arraycopy(body, 0, truncated, 0, read);
			body = truncated;
		}
		return new HttpRequest(method, path, rawQuery, headers, body);
	}

	public static void writeJsonResponse(OutputStream out, int statusCode, String jsonBody) throws IOException {
		byte[] bytes = (jsonBody == null ? "{}" : jsonBody).getBytes(StandardCharsets.UTF_8);
		String statusText;
		switch (statusCode) {
			case 200:
				statusText = "OK";
				break;
			case 204:
				statusText = "No Content";
				break;
			case 400:
				statusText = "Bad Request";
				break;
			case 401:
				statusText = "Unauthorized";
				break;
			case 403:
				statusText = "Forbidden";
				break;
			case 404:
				statusText = "Not Found";
				break;
			default:
				statusText = "Internal Server Error";
				break;
		}
		StringBuilder header = new StringBuilder();
		header.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n");
		header.append("Content-Type: application/json; charset=utf-8\r\n");
		header.append("Content-Length: ").append(bytes.length).append("\r\n");
		header.append("Access-Control-Allow-Origin: *\r\n");
		header.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
		header.append("Access-Control-Allow-Headers: Content-Type, X-Studio-Token, X-IPC-Secret\r\n");
		header.append("Access-Control-Allow-Private-Network: true\r\n");
		header.append("Cache-Control: no-store\r\n");
		header.append("Connection: close\r\n\r\n");
		out.write(header.toString().getBytes(StandardCharsets.UTF_8));
		if (statusCode != 204 && bytes.length > 0) {
			out.write(bytes);
		}
		out.flush();
	}

	public static String callLoopback(int port, String method, String path, String secretHeaderName,
									  String secretValue, String jsonBody, int timeoutMs) throws IOException {
		HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
		conn.setRequestMethod(method);
		conn.setConnectTimeout(timeoutMs);
		conn.setReadTimeout(timeoutMs);
		if (secretHeaderName != null && secretValue != null) {
			conn.setRequestProperty(secretHeaderName, secretValue);
		}
		if (jsonBody != null && ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method))) {
			conn.setDoOutput(true);
			conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
			byte[] data = jsonBody.getBytes(StandardCharsets.UTF_8);
			conn.setFixedLengthStreamingMode(data.length);
			try (OutputStream os = conn.getOutputStream()) {
				os.write(data);
			}
		}
		int code = conn.getResponseCode();
		InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		if (is != null) {
			byte[] buf = new byte[4096];
			int len;
			while ((len = is.read(buf)) > 0) {
				baos.write(buf, 0, len);
			}
			is.close();
		}
		conn.disconnect();
		return baos.toString(StandardCharsets.UTF_8.name());
	}

	private static String readLine(InputStream in) throws IOException {
		ByteArrayOutputStream buf = new ByteArrayOutputStream();
		int b;
		while ((b = in.read()) != -1) {
			if (b == '\n') {
				break;
			}
			if (b != '\r') {
				buf.write(b);
			}
		}
		if (b == -1 && buf.size() == 0) {
			return null;
		}
		return buf.toString(StandardCharsets.UTF_8.name());
	}

	private static void parseQuery(String rawQuery, Map<String, String> out) {
		if (rawQuery == null || rawQuery.isEmpty()) {
			return;
		}
		String[] pairs = rawQuery.split("&");
		for (String pair : pairs) {
			int eq = pair.indexOf('=');
			try {
				if (eq > 0) {
					String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
					String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
					out.put(k, v);
				} else if (!pair.isEmpty()) {
					out.put(URLDecoder.decode(pair, "UTF-8"), "");
				}
			} catch (Exception ignored) {
			}
		}
	}
}
