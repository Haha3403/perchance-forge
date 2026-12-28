package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

import ru.playsoftware.j2meloader.util.FileUtils;

public final class StudioRuntimeLog {
	private static final String TAG = "StudioRuntimeLog";
	public static final String ACTION_MIDLET_EVENT = "ru.playsoftware.j2meloader.studio.MIDLET_EVENT";
	public static final String EXTRA_EVENT_JSON = "event_json";
	private static final long MAX_LOG_BYTES = 256 * 1024L;
	private static final Object FILE_LOCK = new Object();

	private static volatile boolean hooksInstalled = false;
	private static volatile PrintStream originalOut;
	private static volatile PrintStream originalErr;

	private StudioRuntimeLog() {
	}

	public static void resetSession(Context context, String appName, String appDirName) {
		if (context == null) {
			return;
		}
		Context appCtx = context.getApplicationContext();
		synchronized (FILE_LOCK) {
			try {
				File logFile = StageManager.getMidletLogFile(appCtx);
				File parent = logFile.getParentFile();
				if (parent != null && !parent.exists()) {
					//noinspection ResultOfMethodCallIgnored
					parent.mkdirs();
				}
				String header = "=== SESSION START " + nowStr() + " | app=" + safe(appName)
						+ " (" + safe(appDirName) + ") | pid=" + Process.myPid() + " ===\n";
				try (FileOutputStream fos = new FileOutputStream(logFile, false)) {
					fos.write(header.getBytes(StandardCharsets.UTF_8));
				}
			} catch (Throwable ignored) {
			}
		}
		updateHealth(appCtx, "LOADING", appName, appDirName, "", "");
		broadcastEvent(appCtx, "LOADING", appName + " (" + appDirName + ")", "");
	}

	public static void installProcessHooks(Context context) {
		if (context == null || hooksInstalled) {
			return;
		}
		final Context appCtx = context.getApplicationContext();
		synchronized (StudioRuntimeLog.class) {
			if (hooksInstalled) {
				return;
			}
			hooksInstalled = true;
			try {
				originalOut = System.out;
				originalErr = System.err;
				System.setOut(new TeePrintStream(originalOut, appCtx, "INFO", "System.out"));
				System.setErr(new TeePrintStream(originalErr, appCtx, "WARN", "System.err"));
			} catch (Throwable t) {
				Log.w(TAG, "Failed teeing stdio", t);
			}
			final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
				logError(appCtx, "Crash/" + (t != null ? t.getName() : "unknown"),
						"Uncaught exception in :midlet", e);
				if (prev != null) {
					prev.uncaughtException(t, e);
				}
			});
		}
	}

	public static void setState(Context context, String state, String detail) {
		if (context == null) {
			return;
		}
		Context appCtx = context.getApplicationContext();
		log(appCtx, "INFO", "State", state + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
		JSONObject current = readHealth(appCtx);
		String appName = current.optString("appName", "");
		String appDir = current.optString("appDirName", "");
		String screen = "CANVAS_SHOWN".equals(state) || "DISPLAYABLE_SHOWN".equals(state)
				? safe(detail)
				: current.optString("lastScreen", "");
		String lastErr = "CRASHED".equals(state) ? safe(detail) : current.optString("lastError", "");
		updateHealth(appCtx, state, appName, appDir, screen, lastErr);
		broadcastEvent(appCtx, state, safe(detail), lastErr);
	}

	public static void log(Context context, String level, String tag, String msg) {
		if (context == null) {
			return;
		}
		Context appCtx = context.getApplicationContext();
		String line = nowStr() + " [" + safe(level) + "/" + safe(tag) + "] " + safe(msg) + "\n";
		synchronized (FILE_LOCK) {
			try {
				File logFile = StageManager.getMidletLogFile(appCtx);
				File parent = logFile.getParentFile();
				if (parent != null && !parent.exists()) {
					//noinspection ResultOfMethodCallIgnored
					parent.mkdirs();
				}
				if (logFile.exists() && logFile.length() > MAX_LOG_BYTES) {
					trimLogFile(logFile);
				}
				try (FileOutputStream fos = new FileOutputStream(logFile, true)) {
					fos.write(line.getBytes(StandardCharsets.UTF_8));
				}
			} catch (Throwable ignored) {
			}
		}
	}

	public static void logError(Context context, String tag, String msg, Throwable t) {
		if (context == null) {
			return;
		}
		Context appCtx = context.getApplicationContext();
		String stack = t != null ? Log.getStackTraceString(t) : "";
		String full = safe(msg) + (t != null ? " -> " + t : "");
		log(appCtx, "ERROR", tag, stack.isEmpty() ? full : full + "\n" + stack);
		JSONObject current = readHealth(appCtx);
		String summary = (t != null && t.toString() != null) ? t.toString() : full;
		if (!stack.isEmpty()) {
			String clipped = stack.length() > 1200 ? stack.substring(0, 1200) + "..." : stack;
			summary = full + "\n" + clipped;
		}
		updateHealth(appCtx, "CRASHED",
				current.optString("appName", ""),
				current.optString("appDirName", ""),
				current.optString("lastScreen", ""),
				summary);
		broadcastEvent(appCtx, "CRASHED", full, summary);
	}

	public static JSONObject readHealth(Context context) {
		JSONObject fallback = new JSONObject();
		if (context == null) {
			return fallback;
		}
		try {
			File f = StageManager.getMidletHealthFile(context.getApplicationContext());
			if (!f.exists()) {
				return fallback;
			}
			return new JSONObject(FileUtils.getText(f.getAbsolutePath()));
		} catch (Throwable e) {
			return fallback;
		}
	}

	public static JSONArray readTailLines(Context context, int maxLines) {
		JSONArray arr = new JSONArray();
		if (context == null) {
			return arr;
		}
		int cap = Math.max(10, Math.min(500, maxLines));
		File f = StageManager.getMidletLogFile(context.getApplicationContext());
		if (!f.isFile()) {
			return arr;
		}
		ArrayDeque<String> deque = new ArrayDeque<>(cap);
		synchronized (FILE_LOCK) {
			try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
				String line;
				while ((line = br.readLine()) != null) {
					if (deque.size() >= cap) {
						deque.removeFirst();
					}
					deque.addLast(line);
				}
			} catch (Throwable ignored) {
			}
		}
		for (String l : deque) {
			arr.put(l);
		}
		return arr;
	}

	private static void updateHealth(Context appCtx, String state, String appName, String appDir,
									 String lastScreen, String lastError) {
		synchronized (FILE_LOCK) {
			try {
				JSONObject obj = new JSONObject();
				obj.put("state", safe(state));
				obj.put("appName", safe(appName));
				obj.put("appDirName", safe(appDir));
				obj.put("lastScreen", safe(lastScreen));
				obj.put("lastError", safe(lastError));
				obj.put("pid", Process.myPid());
				obj.put("updatedAt", nowStr());
				obj.put("updatedMs", System.currentTimeMillis());
				File f = StageManager.getMidletHealthFile(appCtx);
				File parent = f.getParentFile();
				if (parent != null && !parent.exists()) {
					//noinspection ResultOfMethodCallIgnored
					parent.mkdirs();
				}
				FileUtils.writeText(f, obj.toString());
			} catch (Throwable ignored) {
			}
		}
	}

	private static void broadcastEvent(Context appCtx, String state, String detail, String error) {
		try {
			JSONObject obj = new JSONObject();
			obj.put("state", safe(state));
			obj.put("detail", safe(detail));
			obj.put("error", safe(error));
			obj.put("ts", nowStr());
			Intent intent = new Intent(ACTION_MIDLET_EVENT);
			intent.setPackage(appCtx.getPackageName());
			intent.putExtra(EXTRA_EVENT_JSON, obj.toString());
			appCtx.sendBroadcast(intent);
		} catch (Throwable ignored) {
		}
	}

	private static void trimLogFile(File logFile) {
		try {
			ArrayDeque<String> keep = new ArrayDeque<>(300);
			try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(logFile), StandardCharsets.UTF_8))) {
				String line;
				while ((line = br.readLine()) != null) {
					if (keep.size() >= 300) {
						keep.removeFirst();
					}
					keep.addLast(line);
				}
			}
			StringBuilder sb = new StringBuilder();
			for (String s : keep) {
				sb.append(s).append('\n');
			}
			try (FileOutputStream fos = new FileOutputStream(logFile, false)) {
				fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
			}
		} catch (Throwable ignored) {
		}
	}

	private static String nowStr() {
		return new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
	}

	private static String safe(String s) {
		return s == null ? "" : s;
	}

	private static final class TeePrintStream extends PrintStream {
		private final PrintStream upstream;
		private final Context appCtx;
		private final String level;
		private final String tag;
		private final StringBuilder lineBuf = new StringBuilder();

		TeePrintStream(PrintStream upstream, Context appCtx, String level, String tag) {
			super(new NullOutputStream(), true);
			this.upstream = upstream;
			this.appCtx = appCtx;
			this.level = level;
			this.tag = tag;
		}

		@Override
		public void write(int b) {
			if (upstream != null) {
				upstream.write(b);
			}
			captureBytes(new byte[]{(byte) b}, 0, 1);
		}

		@Override
		public void write(byte[] buf, int off, int len) {
			if (upstream != null) {
				upstream.write(buf, off, len);
			}
			captureBytes(buf, off, len);
		}

		@Override
		public void flush() {
			if (upstream != null) {
				upstream.flush();
			}
			flushLine();
		}

		private synchronized void captureBytes(byte[] buf, int off, int len) {
			if (buf == null || len <= 0) {
				return;
			}
			String s = new String(buf, off, len, StandardCharsets.UTF_8);
			for (int i = 0; i < s.length(); i++) {
				char c = s.charAt(i);
				if (c == '\n') {
					flushLine();
				} else if (c != '\r') {
					lineBuf.append(c);
					if (lineBuf.length() >= 1024) {
						flushLine();
					}
				}
			}
		}

		private synchronized void flushLine() {
			if (lineBuf.length() > 0) {
				String msg = lineBuf.toString();
				lineBuf.setLength(0);
				log(appCtx, level, tag, msg);
			}
		}
	}

	private static final class NullOutputStream extends OutputStream {
		@Override
		public void write(int b) {
		}
	}
}
