package ru.playsoftware.j2meloader.studio;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;

public final class StudioCompilerClient {
	private static StudioCompilerClient instance;

	private final Context appContext;
	private final Map<String, Integer> strikeCounts = new ConcurrentHashMap<>();
	private final Set<String> unverifiedCompiles = Collections.synchronizedSet(new HashSet<>());

	private HandlerThread replyThread;
	private Messenger replyMessenger;
	private final Map<String, PendingJob> pendingJobs = new ConcurrentHashMap<>();

	private final Object bindLock = new Object();
	private Messenger serviceMessenger;
	private boolean bindingInProgress = false;

	private static final class PendingJob {
		final CountDownLatch latch = new CountDownLatch(1);
		volatile boolean crashed = false;
	}

	private StudioCompilerClient(Context context) {
		this.appContext = context.getApplicationContext();
		this.replyThread = new HandlerThread("CompilerClientReply");
		this.replyThread.start();
		this.replyMessenger = new Messenger(new Handler(this.replyThread.getLooper(), msg -> {
			Bundle b = msg.getData();
			String resPath = b != null ? b.getString(StudioCompilerService.KEY_RESULT_FILE, "") : "";
			PendingJob job = pendingJobs.get(resPath);
			if (job != null) {
				job.latch.countDown();
			}
			return true;
		}));
	}

	public static synchronized StudioCompilerClient getInstance(Context context) {
		if (instance == null) {
			instance = new StudioCompilerClient(context);
		}
		return instance;
	}

	public JSONObject decompile(String sessionId, String jarPathOverride, String className, int maxClasses) {
		try {
			StageManager.ensureStudioDirectories(appContext);
			File jarFile;
			File srcDir;
			String resolvedSessionId = sessionId == null ? "" : sessionId.trim();
			if (!resolvedSessionId.isEmpty()) {
				File sessionDir = StudioWorkspaceManager.resolveSessionDir(appContext, resolvedSessionId);
				jarFile = (jarPathOverride != null && !jarPathOverride.trim().isEmpty())
						? StudioWorkspaceManager.resolveWorkspacePath(appContext, jarPathOverride)
						: new File(sessionDir, "mod.jar");
				srcDir = new File(sessionDir, "src");
			} else if (jarPathOverride != null && !jarPathOverride.trim().isEmpty()) {
				jarFile = StudioWorkspaceManager.resolveWorkspacePath(appContext, jarPathOverride);
				srcDir = new File(StageManager.getStudioToolsDir(), "decompiled_src");
			} else {
				return errorObj("Thieu sessionId hoac jarPath de dich nguoc.");
			}
			if (!jarFile.isFile()) {
				return errorObj("Khong tim thay file JAR: " + jarFile.getName());
			}
			String quotaErr = StudioSystemMonitor.checkWriteQuota(5L * 1024L * 1024L);
			if (quotaErr != null) {
				return errorObj(quotaErr);
			}

			JSONObject job = new JSONObject();
			job.put("action", "decompile");
			job.put("jarPath", jarFile.getAbsolutePath());
			job.put("outSrcDir", srcDir.getAbsolutePath());
			job.put("className", className == null ? "" : className.trim());
			job.put("maxClasses", maxClasses <= 0 ? 40 : maxClasses);

			JSONObject result = runInIsolatedProcess(job, 90000L);
			if (result.optBoolean("ok", false)) {
				StudioSystemMonitor.invalidateSizeCache();
				result.put("sessionId", resolvedSessionId);
				result.put("srcRelativeDir", StudioWorkspaceManager.toRelativeToStudio(srcDir));
			}
			return result;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public JSONObject compileSession(String sessionId, String appDirName, JSONArray onlyFiles) {
		String strikeKey = buildStrikeKey(sessionId, appDirName);
		try {
			StageManager.ensureStudioDirectories(appContext);
			File sessionDir = StudioWorkspaceManager.resolveSessionDir(appContext, sessionId);
			File modJar = new File(sessionDir, "mod.jar");
			File srcDir = new File(sessionDir, "src");
			if (!modJar.isFile()) {
				return errorObj("Phien mod khong co mod.jar: " + sessionId);
			}
			String quotaErr = StudioSystemMonitor.checkWriteQuota(4L * 1024L * 1024L);
			if (quotaErr != null) {
				return errorObj(quotaErr);
			}

			String cleanApp = appDirName == null ? "" : appDirName.trim();
			// Ensure known-good snapshot exists before attempting compile
			ensureLastGoodSnapshot(sessionId, cleanApp, false);

			JSONObject job = new JSONObject();
			job.put("action", "compile_session");
			job.put("modJarPath", modJar.getAbsolutePath());
			job.put("srcDir", srcDir.getAbsolutePath());
			job.put("appDirName", cleanApp);
			job.put("toolchainDir", StageManager.getStudioToolchainDir().getAbsolutePath());
			if (onlyFiles != null) {
				job.put("files", onlyFiles);
			}

			JSONObject result = runInIsolatedProcess(job, 120000L);
			StudioSystemMonitor.invalidateSizeCache();
			if (result.optBoolean("ok", false)) {
				strikeCounts.put(strikeKey, 0);
				if (!cleanApp.isEmpty()) {
					unverifiedCompiles.add(cleanApp);
				} else {
					ensureLastGoodSnapshot(sessionId, cleanApp, true);
				}
				result.put("sessionId", sessionId);
				result.put("strikes", 0);
				return result;
			}

			int strikes = strikeCounts.containsKey(strikeKey) ? strikeCounts.get(strikeKey) + 1 : 1;
			strikeCounts.put(strikeKey, strikes);
			result.put("strikes", strikes);
			if (strikes >= 2) {
				JSONObject rb = rollback(sessionId, cleanApp, "Bien dich that bai 2 lan lien tiep");
				strikeCounts.put(strikeKey, 0);
				result.put("autoRolledBack", rb.optBoolean("ok", false));
				result.put("rollback", rb);
			}
			return result;
		} catch (Exception e) {
			int strikes = strikeCounts.containsKey(strikeKey) ? strikeCounts.get(strikeKey) + 1 : 1;
			strikeCounts.put(strikeKey, strikes);
			JSONObject err = errorObj(e.getMessage());
			try {
				err.put("strikes", strikes);
				if (strikes >= 2) {
					JSONObject rb = rollback(sessionId, appDirName, "Loi :compiler 2 lan lien tiep");
					strikeCounts.put(strikeKey, 0);
					err.put("autoRolledBack", rb.optBoolean("ok", false));
					err.put("rollback", rb);
				}
			} catch (JSONException ignored) {
			}
			return err;
		}
	}

	public JSONObject rollback(String sessionId, String appDirName, String reason) {
		try {
			StageManager.ensureStudioDirectories(appContext);
			String cleanSession = sessionId == null ? "" : sessionId.trim();
			String cleanApp = appDirName == null ? "" : appDirName.trim();
			File snapDir = resolveLastGoodDir(cleanSession, cleanApp);
			if (snapDir == null || !snapDir.isDirectory()) {
				return errorObj("Chua co ban du phong on dinh gan nhat (last_good) de khoi phuc.");
			}

			boolean restoredJar = false;
			boolean restoredDex = false;

			File snapJar = new File(snapDir, "mod.jar");
			if (snapJar.isFile() && !cleanSession.isEmpty()) {
				File sessionDir = StudioWorkspaceManager.resolveSessionDir(appContext, cleanSession);
				FileUtils.copyFileUsingChannel(snapJar, new File(sessionDir, "mod.jar"));
				restoredJar = true;
			}

			if (!cleanApp.isEmpty()) {
				File extAppDir = new File(Config.getAppDir(), cleanApp);
				if (extAppDir.isDirectory()) {
					File snapRes = new File(snapDir, "res.jar");
					if (snapRes.isFile()) {
						FileUtils.copyFileUsingChannel(snapRes, new File(extAppDir, "res.jar"));
						restoredJar = true;
					} else if (snapJar.isFile()) {
						FileUtils.copyFileUsingChannel(snapJar, new File(extAppDir, "res.jar"));
						restoredJar = true;
					}
					File snapDex = new File(snapDir, "converted.dex");
					if (snapDex.isFile()) {
						File dstDex = new File(extAppDir, "converted.dex");
						if (dstDex.exists() && !dstDex.canWrite()) {
							//noinspection ResultOfMethodCallIgnored
							dstDex.setWritable(true);
						}
						FileUtils.copyFileUsingChannel(snapDex, dstDex);
						StageManager.enforceDexReadOnly(dstDex);
						restoredDex = true;
					}
					StageManager.clearRuntimeCaches(appContext, cleanApp);
				}
			}

			unverifiedCompiles.remove(cleanApp);
			strikeCounts.remove(buildStrikeKey(cleanSession, cleanApp));
			StudioSystemMonitor.invalidateSizeCache();
			if (!cleanApp.isEmpty()) strikeCounts.remove(cleanApp);

			String why = (reason == null || reason.isEmpty()) ? "Khoi phuc thu cong" : reason;
			StudioCoordinator.getInstance(appContext).addNotice("ERROR",
					"Auto-Rollback [" + (cleanApp.isEmpty() ? cleanSession : cleanApp) + "]: " + why);

			JSONObject res = new JSONObject();
			res.put("ok", restoredJar || restoredDex);
			res.put("restoredJar", restoredJar);
			res.put("restoredDex", restoredDex);
			res.put("reason", why);
			res.put("snapshotDir", StudioWorkspaceManager.toRelativeToStudio(snapDir));
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public synchronized void reportMidletHealthy(String appDirName) {
		if (appDirName == null || appDirName.trim().isEmpty()) return;
		String clean = appDirName.trim();
		strikeCounts.put(clean, 0);
		if (unverifiedCompiles.remove(clean)) {
			ensureLastGoodSnapshot("", clean, true);
		} else {
			ensureLastGoodSnapshot("", clean, false);
		}
	}

	public synchronized void reportMidletCrash(String appDirName, String detail) {
		if (appDirName == null || appDirName.trim().isEmpty()) return;
		String clean = appDirName.trim();
		int strikes = strikeCounts.containsKey(clean) ? strikeCounts.get(clean) + 1 : 1;
		strikeCounts.put(clean, strikes);
		if (strikes >= 2) {
			rollback("", clean, "Game bi crash/treo 2 lan sau khi build (" + safeShort(detail) + ")");
		}
	}

	private void ensureLastGoodSnapshot(String sessionId, String appDirName, boolean overwrite) {
		try {
			String cleanSession = sessionId == null ? "" : sessionId.trim();
			String cleanApp = appDirName == null ? "" : appDirName.trim();
			String folderKey = !cleanApp.isEmpty() ? ("app_" + cleanApp) : ("ses_" + cleanSession);
			if ("app_".equals(folderKey) || "ses_".equals(folderKey)) return;

			File snapRoot = new File(StageManager.getStudioToolsDir(), "last_good");
			File snapDir = new File(snapRoot, folderKey.replaceAll("[^a-zA-Z0-9._-]", "_"));
			if (snapDir.isDirectory() && !overwrite) {
				return;
			}
			//noinspection ResultOfMethodCallIgnored
			snapDir.mkdirs();

			if (!cleanSession.isEmpty()) {
				File sDir = StudioWorkspaceManager.resolveSessionDir(appContext, cleanSession);
				File modJar = new File(sDir, "mod.jar");
				if (modJar.isFile()) {
					FileUtils.copyFileUsingChannel(modJar, new File(snapDir, "mod.jar"));
				}
			}
			if (!cleanApp.isEmpty()) {
				File extApp = new File(Config.getAppDir(), cleanApp);
				File resJar = new File(extApp, "res.jar");
				File dex = new File(extApp, "converted.dex");
				if (resJar.isFile()) {
					FileUtils.copyFileUsingChannel(resJar, new File(snapDir, "res.jar"));
				}
				if (dex.isFile()) {
					FileUtils.copyFileUsingChannel(dex, new File(snapDir, "converted.dex"));
				}
			}
			JSONObject meta = new JSONObject();
			meta.put("sessionId", cleanSession);
			meta.put("appDirName", cleanApp);
			meta.put("savedAt", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
			FileUtils.writeText(new File(snapDir, "meta.json"), meta.toString(2));
		} catch (Exception ignored) {
		}
	}

	private File resolveLastGoodDir(String sessionId, String appDirName) {
		File snapRoot = new File(StageManager.getStudioToolsDir(), "last_good");
		if (appDirName != null && !appDirName.isEmpty()) {
			File appSnap = new File(snapRoot, ("app_" + appDirName).replaceAll("[^a-zA-Z0-9._-]", "_"));
			if (appSnap.isDirectory()) return appSnap;
		}
		if (sessionId != null && !sessionId.isEmpty()) {
			File sesSnap = new File(snapRoot, ("ses_" + sessionId).replaceAll("[^a-zA-Z0-9._-]", "_"));
			if (sesSnap.isDirectory()) return sesSnap;
		}
		return null;
	}

	private JSONObject runInIsolatedProcess(JSONObject job, long timeoutMs) throws Exception {
		File ipcDir = StageManager.getCompilerIpcDir(appContext);
		String id = UUID.randomUUID().toString().substring(0, 8);
		File jobFile = new File(ipcDir, "job_" + id + ".json");
		File resultFile = new File(ipcDir, "res_" + id + ".json");
		FileUtils.writeText(jobFile, job.toString(2));

		Messenger service = ensureBoundService(12000L);
		if (service == null) {
			return errorObj("Khong ket noi duoc tien trinh :compiler.");
		}

		PendingJob pj = new PendingJob();
		pendingJobs.put(resultFile.getAbsolutePath(), pj);
		try {
			Message msg = Message.obtain(null, StudioCompilerService.MSG_RUN_JOB);
			msg.replyTo = replyMessenger;
			Bundle b = new Bundle();
			b.putString(StudioCompilerService.KEY_JOB_FILE, jobFile.getAbsolutePath());
			b.putString(StudioCompilerService.KEY_RESULT_FILE, resultFile.getAbsolutePath());
			msg.setData(b);
			service.send(msg);

			boolean finished = pj.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
			if (pj.crashed) {
				return errorObj("Tien trinh :compiler bi crash (da co lap an toan, UI van song).");
			}
			if (!finished || !resultFile.isFile()) {
				return errorObj("Het thoi gian cho tien trinh :compiler (" + (timeoutMs / 1000L) + "s).");
			}
			return new JSONObject(FileUtils.getText(resultFile.getAbsolutePath()));
		} finally {
			pendingJobs.remove(resultFile.getAbsolutePath());
			//noinspection ResultOfMethodCallIgnored
			jobFile.delete();
			//noinspection ResultOfMethodCallIgnored
			resultFile.delete();
		}
	}

	private Messenger ensureBoundService(long timeoutMs) throws InterruptedException {
		synchronized (bindLock) {
			if (serviceMessenger != null && serviceMessenger.getBinder().isBinderAlive()) {
				return serviceMessenger;
			}
			serviceMessenger = null;
			if (!bindingInProgress) {
				bindingInProgress = true;
				Intent intent = new Intent(appContext, StudioCompilerService.class);
				appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE);
			}
			long deadline = System.currentTimeMillis() + timeoutMs;
			while (serviceMessenger == null && System.currentTimeMillis() < deadline) {
				bindLock.wait(250);
			}
			if (serviceMessenger == null) {
				bindingInProgress = false;
			}
			return serviceMessenger;
		}
	}

	private final ServiceConnection connection = new ServiceConnection() {
		@Override
		public void onServiceConnected(ComponentName name, IBinder service) {
			synchronized (bindLock) {
				serviceMessenger = new Messenger(service);
				bindingInProgress = false;
				bindLock.notifyAll();
			}
		}

		@Override
		public void onServiceDisconnected(ComponentName name) {
			synchronized (bindLock) {
				serviceMessenger = null;
				bindingInProgress = false;
				bindLock.notifyAll();
			}
			for (PendingJob pj : pendingJobs.values()) {
				pj.crashed = true;
				pj.latch.countDown();
			}
		}
	};

	private static String buildStrikeKey(String sessionId, String appDirName) {
		if (appDirName != null && !appDirName.trim().isEmpty()) {
			return appDirName.trim();
		}
		return sessionId == null ? "default" : sessionId.trim();
	}

	private static String safeShort(String s) {
		if (s == null) return "";
		String oneLine = s.replace('\n', ' ').trim();
		return oneLine.length() > 80 ? oneLine.substring(0, 80) : oneLine;
	}

	private static JSONObject errorObj(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Compiler client error" : msg);
		} catch (JSONException ignored) {
		}
		return o;
	}
}
