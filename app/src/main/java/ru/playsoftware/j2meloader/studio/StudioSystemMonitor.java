package ru.playsoftware.j2meloader.studio;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Debug;
import android.os.Process;
import android.os.StatFs;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

import ru.playsoftware.j2meloader.config.Config;

public final class StudioSystemMonitor {
	public static final long STUDIO_MAX_BYTES = 2L * 1024L * 1024L * 1024L; // 2 GB
	public static final long STUDIO_QUOTA_BYTES = STUDIO_MAX_BYTES;
	public static final long STUDIO_WARN_BYTES = (long) (STUDIO_MAX_BYTES * 0.85d);
	public static final int RAM_ALERT_PERCENT = 80;
	public static final int RAM_TRIM_PERCENT = 70;

	private static long lastCpuTotal = -1;
	private static long lastCpuIdle = -1;
	private static long lastProcCpuMs = -1;
	private static long lastWallMs = -1;
	private static int lastCpuPercent = 0;

	private static long cachedStudioBytes = -1;
	private static long cachedStudioAtMs = 0;

	private StudioSystemMonitor() {
	}

	public static JSONObject snapshot(Context context) {
		JSONObject res = new JSONObject();
		try {
			ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
			ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
			if (am != null) {
				am.getMemoryInfo(mi);
			}
			long totalRam = Math.max(1L, mi.totalMem);
			long availRam = Math.max(0L, mi.availMem);
			long usedRam = Math.max(0L, totalRam - availRam);
			int ramPercent = (int) Math.min(100, Math.round((usedRam * 100.0d) / totalRam));

			Debug.MemoryInfo dmi = new Debug.MemoryInfo();
			Debug.getMemoryInfo(dmi);
			long appPssKb = Math.max(0L, dmi.getTotalPss());

			Runtime rt = Runtime.getRuntime();
			long heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
			long heapMaxMb = rt.maxMemory() / (1024L * 1024L);

			int cpuPercent = sampleCpuPercent();

			File root = new File(Config.getEmulatorDir());
			//noinspection ResultOfMethodCallIgnored
			root.mkdirs();
			StatFs statFs = new StatFs(root.getAbsolutePath());
			long freeDisk = statFs.getAvailableBytes();
			long totalDisk = statFs.getTotalBytes();

			long studioBytes = getStudioUsedBytes(false);

			res.put("ok", true);
			res.put("ramTotalMb", totalRam / (1024L * 1024L));
			res.put("ramAvailMb", availRam / (1024L * 1024L));
			res.put("ramUsedPercent", ramPercent);
			res.put("ramLowMemory", mi.lowMemory);
			res.put("ramOver80", ramPercent >= RAM_ALERT_PERCENT || mi.lowMemory);
			res.put("ramOver70", ramPercent >= RAM_TRIM_PERCENT);
			res.put("appPssMb", appPssKb / 1024L);
			res.put("heapUsedMb", heapUsedMb);
			res.put("heapMaxMb", heapMaxMb);
			res.put("cpuPercent", cpuPercent);
			res.put("diskFreeMb", freeDisk / (1024L * 1024L));
			res.put("diskTotalMb", totalDisk / (1024L * 1024L));
			res.put("studioUsedBytes", studioBytes);
			res.put("studioUsedMb", studioBytes / (1024L * 1024L));
			res.put("studioQuotaMb", STUDIO_MAX_BYTES / (1024L * 1024L));
			res.put("studioNearFull", studioBytes >= STUDIO_WARN_BYTES || freeDisk < (300L * 1024L * 1024L));
			res.put("studioOverQuota", studioBytes >= STUDIO_MAX_BYTES);
			res.put("bgServiceActive", StudioBackgroundService.isRunning());
		} catch (Exception e) {
			try {
				res.put("ok", false);
				res.put("error", e.getMessage());
			} catch (Exception ignored) {
			}
		}
		return res;
	}

	public static synchronized long getStudioUsedBytes() {
		return getStudioUsedBytes(false);
	}

	public static synchronized long getStudioUsedBytes(boolean forceRefresh) {
		long now = System.currentTimeMillis();
		if (!forceRefresh && cachedStudioBytes >= 0 && (now - cachedStudioAtMs) < 15000L) {
			return cachedStudioBytes;
		}
		File studioDir = StageManager.getStudioRootDir();
		File inboxDir = new File(Config.getStudioInboxDir());
		long total = dirSize(studioDir) + dirSize(inboxDir);
		cachedStudioBytes = total;
		cachedStudioAtMs = now;
		return total;
	}

	public static void invalidateSizeCache() {
		cachedStudioBytes = -1;
	}

	public static String checkWriteQuota(long extraBytes) {
		long used = getStudioUsedBytes(false);
		if (used + Math.max(0L, extraBytes) > STUDIO_MAX_BYTES) {
			long usedMb = used / (1024L * 1024L);
			return "Studio quota exceeded (" + usedMb + " MB / 2048 MB max). Clean unused files or rac/ before saving.";
		}
		File root = new File(Config.getEmulatorDir());
		if (root.exists()) {
			try {
				StatFs stat = new StatFs(root.getAbsolutePath());
				if (stat.getAvailableBytes() < Math.max(extraBytes, 20L * 1024L * 1024L)) {
					return "Device storage almost full (<20 MB free).";
				}
			} catch (Exception ignored) {
			}
		}
		return null;
	}

	public static long dirSizeBytes(File f) {
		return dirSize(f);
	}

	private static long dirSize(File f) {
		if (f == null || !f.exists()) {
			return 0L;
		}
		if (f.isFile()) {
			return f.length();
		}
		long sum = 0L;
		File[] children = f.listFiles();
		if (children != null) {
			for (File c : children) {
				sum += dirSize(c);
			}
		}
		return sum;
	}

	private static synchronized int sampleCpuPercent() {
		// Try /proc/stat first; fall back to Process.getElapsedCpuTime on Android 8+ where /proc/stat is restricted
		try (BufferedReader br = new BufferedReader(new FileReader("/proc/stat"))) {
			String line = br.readLine();
			if (line != null && line.startsWith("cpu ")) {
				String[] toks = line.trim().split("\\s+");
				if (toks.length >= 5) {
					long total = 0;
					for (int i = 1; i < Math.min(toks.length, 9); i++) {
						total += Long.parseLong(toks[i]);
					}
					long idle = Long.parseLong(toks[4]) + (toks.length > 5 ? Long.parseLong(toks[5]) : 0);
					if (lastCpuTotal >= 0 && total > lastCpuTotal) {
						long dt = total - lastCpuTotal;
						long di = Math.max(0L, idle - lastCpuIdle);
						lastCpuPercent = (int) Math.max(0, Math.min(100, Math.round(((dt - di) * 100.0d) / dt)));
					}
					lastCpuTotal = total;
					lastCpuIdle = idle;
					return lastCpuPercent;
				}
			}
		} catch (Throwable ignored) {
		}
		long nowWall = System.currentTimeMillis();
		long nowCpu = Process.getElapsedCpuTime();
		if (lastWallMs > 0 && nowWall > lastWallMs) {
			long dw = nowWall - lastWallMs;
			long dc = Math.max(0L, nowCpu - lastProcCpuMs);
			int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
			lastCpuPercent = (int) Math.max(0, Math.min(100, Math.round((dc * 100.0d) / (dw * cores))));
		}
		lastWallMs = nowWall;
		lastProcCpuMs = nowCpu;
		return lastCpuPercent;
	}
}
