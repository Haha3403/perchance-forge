package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import ru.playsoftware.j2meloader.EmulatorApplication;

public final class StudioCrashReporter {
	private static final String TAG = "StudioCrashReporter";
	private static volatile boolean installed = false;

	private StudioCrashReporter() {
	}

	public static File getCrashFile(Context context) {
		File base = new File("/sdcard/J2ME-Studio");
		if (!base.exists() && !base.mkdirs()) {
			base = context.getApplicationContext().getExternalFilesDir(null);
		}
		return new File(base, "crash-last.txt");
	}

	public static String readLastCrash(Context context) {
		File file = getCrashFile(context);
		if (!file.exists()) {
			return "";
		}
		try {
			int len = (int) Math.min(file.length(), 32768L);
			byte[] buf = new byte[len];
			try (FileInputStream fis = new FileInputStream(file)) {
				int n = fis.read(buf);
				return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
			}
		} catch (Exception e) {
			return "";
		}
	}

	public static void install(Context context) {
		if (installed || context == null) {
			return;
		}
		final Context appCtx = context.getApplicationContext();
		synchronized (StudioCrashReporter.class) {
			if (installed) {
				return;
			}
			installed = true;
			final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
				try {
					StringWriter sw = new StringWriter();
					error.printStackTrace(new PrintWriter(sw));
					String stack = sw.toString();
					String text = "=== CRASH " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
							+ " | process=" + EmulatorApplication.getProcessName()
							+ " | pid=" + Process.myPid()
							+ " | thread=" + (thread != null ? thread.getName() : "?")
							+ " | " + Build.MANUFACTURER + " " + Build.MODEL
							+ " Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") ===\n"
							+ stack;
					File file = getCrashFile(appCtx);
					File parent = file.getParentFile();
					if (parent != null && !parent.exists()) {
						parent.mkdirs();
					}
					try (FileOutputStream fos = new FileOutputStream(file, false)) {
						fos.write(text.getBytes(StandardCharsets.UTF_8));
					}
					Log.e(TAG, "Uncaught exception", error);
					StudioRuntimeLog.log(appCtx, "ERROR", "Crash", text);
					if (!(error instanceof OutOfMemoryError)
							&& !stack.contains("CrashReportActivity")
							&& !stack.contains("StackOverflowError")) {
						Intent report = new Intent(appCtx, CrashReportActivity.class);
						report.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
						report.putExtra("crash_text", text.length() > 12000 ? text.substring(0, 12000) : text);
						appCtx.startActivity(report);
						return;
					}
				} catch (Throwable ignored) {
				}
				if (prev != null) {
					prev.uncaughtException(thread, error);
				} else {
					Process.killProcess(Process.myPid());
				}
			});
		}
	}
}
