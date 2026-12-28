package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.IOException;

import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;

public final class StageManager {
	private static final String TAG = "StageManager";
	public static final String DEFAULT_EXTERNAL_FOLDER_NAME = "J2ME-Studio";
	private static final String RUNTIME_STAGE_DIR = "runtime_stage";
	private static final String ACTIVE_MIDLET_FILE = "active_midlet.json";
	private static final String MIDLET_LOG_FILE = "midlet_runtime.log";
	private static final String MIDLET_HEALTH_FILE = "midlet_health.json";

	private StageManager() {
	}

	public static File getDefaultExternalDir() {
		return new File(Environment.getExternalStorageDirectory(), DEFAULT_EXTERNAL_FOLDER_NAME);
	}

	public static File getInternalRuntimeRoot(Context context) {
		return new File(context.getFilesDir(), RUNTIME_STAGE_DIR);
	}

	public static File getActiveMidletStateFile(Context context) {
		return new File(getInternalRuntimeRoot(context), ACTIVE_MIDLET_FILE);
	}

	public static File getMidletLogFile(Context context) {
		return new File(getInternalRuntimeRoot(context), MIDLET_LOG_FILE);
	}

	public static File getMidletHealthFile(Context context) {
		return new File(getInternalRuntimeRoot(context), MIDLET_HEALTH_FILE);
	}

	public static File getStudioRootDir() {
		return new File(Config.getEmulatorDir(), "studio");
	}

	public static File getStudioGocDir() {
		return new File(getStudioRootDir(), "goc");
	}

	public static File getStudioPhienDir() {
		return new File(getStudioRootDir(), "phien");
	}

	public static File getStudioXuatDir() {
		return new File(getStudioRootDir(), "xuat");
	}

	public static File getStudioToolsDir() {
		return new File(getStudioRootDir(), "congcu");
	}

	public static File getStudioTrashDir() {
		return new File(getStudioRootDir(), "rac");
	}

	public static File getStudioScriptsDir() {
		return new File(getStudioToolsDir(), "scripts");
	}

	public static File getStudioToolchainDir() {
		return new File(getStudioToolsDir(), "toolchain");
	}

	public static File getStudioVideosDir() {
		return new File(getStudioXuatDir(), "videos");
	}

	public static File getCompilerIpcDir(Context context) {
		File dir = new File(context.getFilesDir(), "compiler_ipc");
		if (!dir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
		}
		return dir;
	}

	public static File getMissionBoardFile() {
		return new File(getStudioRootDir(), "mission_board.json");
	}

	public static File getAutomationsFile() {
		return new File(getStudioToolsDir(), "automations.json");
	}

	public static void ensureStudioDirectories(Context context) {
		File[] dirs = new File[]{
				getStudioRootDir(),
				getStudioGocDir(),
				getStudioPhienDir(),
				getStudioXuatDir(),
				getStudioToolsDir(),
				getStudioTrashDir(),
				getStudioScriptsDir(),
				getStudioToolchainDir(),
				getStudioVideosDir()
		};
		for (File d : dirs) {
			if (!d.exists()) {
				//noinspection ResultOfMethodCallIgnored
				d.mkdirs();
			}
		}
		if (context != null) {
			copyToolchainAssetsIfMissing(context);
		}
	}

	public static void copyToolchainAssetsIfMissing(Context context) {
		try {
			File tcDir = getStudioToolchainDir();
			if (!tcDir.exists()) {
				//noinspection ResultOfMethodCallIgnored
				tcDir.mkdirs();
			}
			File manifestOut = new File(tcDir, "toolchain_manifest.json");
			if (!manifestOut.exists()) {
				try (java.io.InputStream in = context.getAssets().open("studio_toolchain/toolchain_manifest.json");
					 java.io.FileOutputStream out = new java.io.FileOutputStream(manifestOut)) {
					byte[] buf = new byte[4096];
					int n;
					while ((n = in.read(buf)) > 0) {
						out.write(buf, 0, n);
					}
				}
			}
		} catch (Exception e) {
			Log.w(TAG, "copyToolchainAssetsIfMissing: " + e.getMessage());
		}
	}

	public static void enforceDexReadOnly(File dexFile) {
		if (dexFile != null && dexFile.isFile()) {
			//noinspection ResultOfMethodCallIgnored
			dexFile.setReadable(true, false);
			//noinspection ResultOfMethodCallIgnored
			dexFile.setReadOnly();
		}
	}

	public static String prepareRuntimeStage(Context context, String externalAppPath) {
		if (context == null || externalAppPath == null || externalAppPath.isEmpty()) {
			return externalAppPath;
		}
		File srcAppDir = new File(externalAppPath);
		File srcConverted = srcAppDir.getParentFile();
		if (srcConverted == null) {
			return externalAppPath;
		}
		File srcRoot = srcConverted.getParentFile();
		if (srcRoot == null) {
			return externalAppPath;
		}
		File runtimeRoot = getInternalRuntimeRoot(context);
		try {
			if (srcAppDir.getCanonicalPath().startsWith(runtimeRoot.getCanonicalPath())) {
				return externalAppPath;
			}
		} catch (IOException ignored) {
		}

		String appDirName = srcAppDir.getName();
		File dstConverted = new File(runtimeRoot, "converted");
		File dstAppDir = new File(dstConverted, appDirName);
		File srcConfigDir = new File(srcRoot.getPath() + Config.MIDLET_CONFIGS_DIR, appDirName);
		File dstConfigDir = new File(runtimeRoot.getPath() + Config.MIDLET_CONFIGS_DIR, appDirName);
		File srcDataDir = new File(srcRoot.getPath() + Config.MIDLET_DATA_DIR, appDirName);
		File dstDataDir = new File(runtimeRoot.getPath() + Config.MIDLET_DATA_DIR, appDirName);
		File srcShaders = new File(srcRoot.getPath() + Config.SHADERS_DIR);
		File dstShaders = new File(runtimeRoot.getPath() + Config.SHADERS_DIR);
		File srcSoundbanks = new File(srcRoot.getPath() + Config.SOUNDBANKS_DIR);
		File dstSoundbanks = new File(runtimeRoot.getPath() + Config.SOUNDBANKS_DIR);

		try {
			//noinspection ResultOfMethodCallIgnored
			runtimeRoot.mkdirs();
			File dexFile = new File(dstAppDir, "converted.dex");
			if (dexFile.exists() && !dexFile.canWrite()) {
				//noinspection ResultOfMethodCallIgnored
				dexFile.setWritable(true);
			}
			FileUtils.syncDirectoryIncremental(srcAppDir, dstAppDir);
			FileUtils.syncDirectoryIncremental(srcConfigDir, dstConfigDir);
			if (srcDataDir.exists()) {
				FileUtils.syncDirectoryIncremental(srcDataDir, dstDataDir);
			} else {
				//noinspection ResultOfMethodCallIgnored
				dstDataDir.mkdirs();
			}
			if (srcShaders.exists()) {
				FileUtils.syncDirectoryIncremental(srcShaders, dstShaders);
			}
			if (srcSoundbanks.exists()) {
				FileUtils.syncDirectoryIncremental(srcSoundbanks, dstSoundbanks);
			}
			enforceDexReadOnly(dexFile);
			return dstAppDir.getAbsolutePath();
		} catch (Exception e) {
			Log.e(TAG, "Failed staging into internal runtime, falling back to source path", e);
			return externalAppPath;
		}
	}

	public static void syncDataBackToExternal(Context context, String externalAppPath, String internalAppPath) {
		if (context == null || externalAppPath == null || internalAppPath == null
				|| externalAppPath.equals(internalAppPath)) {
			return;
		}
		try {
			File extAppDir = new File(externalAppPath);
			File extRoot = extAppDir.getParentFile() != null ? extAppDir.getParentFile().getParentFile() : null;
			File intAppDir = new File(internalAppPath);
			File intRoot = intAppDir.getParentFile() != null ? intAppDir.getParentFile().getParentFile() : null;
			if (extRoot == null || intRoot == null) {
				return;
			}
			String appDirName = intAppDir.getName();
			File intDataDir = new File(intRoot.getPath() + Config.MIDLET_DATA_DIR, appDirName);
			File extDataDir = new File(extRoot.getPath() + Config.MIDLET_DATA_DIR, appDirName);
			if (intDataDir.exists()) {
				FileUtils.syncDirectoryIncremental(intDataDir, extDataDir);
			}
		} catch (Exception e) {
			Log.w(TAG, "syncDataBackToExternal failed: " + e.getMessage());
		}
	}

	public static void clearRuntimeCaches(Context context, String appDirName) {
		try {
			File codeCache = ContextCompat.getCodeCacheDir(context);
			File dexOpt = new File(codeCache, Config.DEX_OPT_CACHE_DIR);
			if (dexOpt.exists()) {
				FileUtils.clearDirectory(dexOpt);
			}
			File appCache = context.getCacheDir();
			if (appCache != null && appCache.exists()) {
				FileUtils.clearDirectory(appCache);
			}
			File emuCache = new File(Config.getEmulatorDir(), "cache");
			if (emuCache.exists()) {
				FileUtils.clearDirectory(emuCache);
			}
			if (appDirName != null && !appDirName.isEmpty()) {
				File runtimeCache = new File(getInternalRuntimeRoot(context).getPath()
						+ Config.MIDLET_DATA_DIR + appDirName, "cache");
				if (runtimeCache.exists()) {
					FileUtils.clearDirectory(runtimeCache);
				}
				File extCache = new File(Config.getDataDir() + appDirName, "cache");
				if (extCache.exists()) {
					FileUtils.clearDirectory(extCache);
				}
			}
		} catch (Exception e) {
			Log.w(TAG, "clearRuntimeCaches failed: " + e.getMessage());
		}
	}
}
