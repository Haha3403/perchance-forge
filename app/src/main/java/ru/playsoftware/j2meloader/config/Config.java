/*
 * Copyright 2018-2019 Nikita Shakarun
 * Copyright 2020-2023 Yury Kharchenko
 * Copyright 2022 Arman Jussupgaliyev
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ru.playsoftware.j2meloader.config;

import static ru.playsoftware.j2meloader.util.Constants.ACTION_EDIT;
import static ru.playsoftware.j2meloader.util.Constants.KEY_MIDLET_NAME;
import static ru.playsoftware.j2meloader.util.Constants.PREF_EMULATOR_DIR;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;

import androidx.annotation.Keep;
import androidx.preference.PreferenceManager;

import java.io.File;

import javax.microedition.shell.MicroActivity;
import javax.microedition.util.ContextHolder;

import ru.playsoftware.j2meloader.BuildConfig;
import ru.playsoftware.j2meloader.R;
import ru.playsoftware.j2meloader.studio.StageManager;

import static ru.playsoftware.j2meloader.util.Constants.*;

import ru.playsoftware.j2meloader.util.FileUtils;

public class Config {
	public static final String DEX_OPT_CACHE_DIR = "dex_opt";
	public static final String DOWNLOADS_DIR = "/downloads/";
	public static final String FS_DIR = "/fs/";
	public static final String MIDLET_CONFIG_FILE = "/config.json";
	public static final String MIDLET_CONFIGS_DIR = "/configs/";
	public static final String MIDLET_DATA_DIR = "/data/";
	public static final String MIDLET_DEX_FILE = "/converted.dex";
	public static final String MIDLET_ICON_FILE = "/icon.png";
	public static final String MIDLET_KEY_LAYOUT_FILE = "/VirtualKeyboardLayout";
	public static final String MIDLET_MANIFEST_FILE = MIDLET_DEX_FILE + ".conf";
	public static final String MIDLET_RES_DIR = "/res";
	public static final String MIDLET_RES_FILE = "/res.jar";
	public static final String SCREENSHOTS_DIR;
	public static final String SHADERS_DIR = "/shaders/";
	public static final String SOUNDBANKS_DIR = "/soundbanks/";
	public static final String STUDIO_INBOX_DIR = "/studio_inbox/";
	public static final String APPS_DB_NAME = "/J2ME-apps.db";

	private static String emulatorDir;
	private static String dataDir;
	private static String configsDir;
	private static String profilesDir;
	private static String appDir;

	@Keep
	private static final SharedPreferences.OnSharedPreferenceChangeListener sPrefListener =
			(sharedPreferences, key) -> {
				if (PREF_EMULATOR_DIR.equals(key)) {
					initDirs(sharedPreferences.getString(key, emulatorDir));
				}
			};

	static {
		Context context = ContextHolder.getAppContext();
		String appName = StageManager.DEFAULT_EXTERNAL_FOLDER_NAME;
		if (!BuildConfig.FULL_EMULATOR) {
			appName = context.getString(R.string.app_name);
		}
		SCREENSHOTS_DIR = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
				+ "/" + appName;
		SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
		String scopedFallback = context.getExternalFilesDir(null).getPath();
		String path;
		if (FileUtils.isExternalStorageLegacy()) {
			String saved = preferences.getString(PREF_EMULATOR_DIR, null);
			path = (saved != null && !saved.equals(scopedFallback))
					? saved
					: Environment.getExternalStorageDirectory() + "/" + appName;
		} else {
			path = scopedFallback;
		}
		initDirs(path);
		preferences.registerOnSharedPreferenceChangeListener(sPrefListener);
	}

	public static synchronized void refreshWorkDir(Context context) {
		if (!FileUtils.hasAllFilesAccess()) {
			return;
		}
		SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
		File extFilesDir = context.getExternalFilesDir(null);
		String scopedFallback = extFilesDir != null ? extFilesDir.getPath() : "";
		String saved = preferences.getString(PREF_EMULATOR_DIR, null);
		String target = (saved == null || saved.equals(scopedFallback))
				? StageManager.getDefaultExternalDir().getAbsolutePath()
				: saved;
		File targetDir = new File(target);
		if (FileUtils.initWorkDir(targetDir)) {
			initDirs(target);
			if (!target.equals(saved)) {
				preferences.edit().putString(PREF_EMULATOR_DIR, target).apply();
			}
		}
	}

	public static String getEmulatorDir() {
		return emulatorDir;
	}

	public static String getDataDir() {
		return dataDir;
	}

	public static String getConfigsDir() {
		return configsDir;
	}

	public static String getProfilesDir() {
		return profilesDir;
	}

	public static String getAppDir() {
		return appDir;
	}

	public static String getShadersDir() {
		return emulatorDir + SHADERS_DIR;
	}

	public static String getSoundbanksDir() {
		return emulatorDir + SOUNDBANKS_DIR;
	}

	public static String getDownloadsDir() {
		return emulatorDir + DOWNLOADS_DIR;
	}

	public static String getStudioInboxDir() {
		return emulatorDir + STUDIO_INBOX_DIR;
	}

	public static String getFsInternalDir() {
		return emulatorDir + FS_DIR + "c/";
	}

	public static String getFsExternalDir() {
		if (FileUtils.isExternalStorageLegacy()) {
			return Environment.getExternalStorageDirectory().getPath() + "/";
		} else {
			return emulatorDir + FS_DIR + "e/";
		}
	}

	public static void startApp(Context context, String name, String path, boolean showSettings) {
		startApp(context, name, path, showSettings, null, false);
	}

	public static void startApp(Context context, String name, String path, boolean showSettings, String arguments) {
		startApp(context, name, path, showSettings, arguments, false);
	}

	public static void startApp(Context context, String name, String path, boolean showSettings,
								String arguments, boolean stayInBrowser) {
		File appDir = new File(path);
		String workDir = appDir.getParentFile().getParent();
		File file = new File(workDir + Config.MIDLET_CONFIGS_DIR + appDir.getName());
		if (showSettings || !file.exists()) {
			Intent intent = new Intent(ACTION_EDIT, Uri.parse(path),
					context, ConfigActivity.class);
			if (!(context instanceof android.app.Activity)) {
				intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
			}
			intent.putExtra(KEY_MIDLET_NAME, name);
			intent.putExtra(KEY_START_ARGUMENTS, arguments);
			context.startActivity(intent);
		} else {
			String runtimePath = BuildConfig.FULL_EMULATOR
					? StageManager.prepareRuntimeStage(context, path)
					: path;
			Intent intent = new Intent(Intent.ACTION_DEFAULT, Uri.parse(runtimePath),
					context, MicroActivity.class);
			if (!(context instanceof android.app.Activity)) {
				intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
			}
			intent.putExtra(KEY_MIDLET_NAME, name);
			intent.putExtra(KEY_EXTERNAL_APP_PATH, path);
			intent.putExtra(KEY_START_ARGUMENTS, arguments);
			intent.putExtra(EXTRA_STAY_IN_BROWSER, stayInBrowser);
			intent.putExtra(EXTRA_VN_FORGE_MODE, true);
			intent.putExtra(EXTRA_VN_TAB, 1);
			context.startActivity(intent);
		}
	}

	private static void initDirs(String path) {
		emulatorDir = path;
		dataDir = emulatorDir + MIDLET_DATA_DIR;
		configsDir = emulatorDir + MIDLET_CONFIGS_DIR;
		profilesDir = emulatorDir + "/templates/";
		appDir = emulatorDir + "/converted/";
	}
}
