/*
 * Copyright 2015-2016 Nickolay Savchenko
 * Copyright 2017-2021 Nikita Shakarun
 * Copyright 2019-2023 Yury Kharchenko
 * Copyright 2022-2024 Arman Jussupgaliyev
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

package javax.microedition.shell;

import static ru.playsoftware.j2meloader.util.Constants.*;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.DigitsKeyListener;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.SystemBarStyle;
import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.widget.AppCompatCheckBox;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.preference.PreferenceManager;

import org.acra.ACRA;
import org.acra.ErrorReporter;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;

import javax.microedition.lcdui.Alert;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Displayable;
import javax.microedition.lcdui.Form;
import javax.microedition.lcdui.ViewHandler;
import javax.microedition.lcdui.event.SimpleEvent;
import javax.microedition.lcdui.keyboard.VirtualKeyboard;
import javax.microedition.location.LocationProviderImpl;
import javax.microedition.util.ContextHolder;

import io.reactivex.SingleObserver;
import io.reactivex.disposables.Disposable;
import ru.playsoftware.j2meloader.BuildConfig;
import ru.playsoftware.j2meloader.R;
import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.databinding.ActivityMicroBinding;
import ru.playsoftware.j2meloader.studio.MidletRuntimeAgent;
import ru.playsoftware.j2meloader.studio.ObserverLock;
import ru.playsoftware.j2meloader.studio.StageManager;
import ru.playsoftware.j2meloader.studio.StudioBrowserActivity;
import ru.playsoftware.j2meloader.studio.StudioControlActivity;
import ru.playsoftware.j2meloader.studio.StudioPreferences;
import ru.playsoftware.j2meloader.studio.StudioRuntimeLog;
import ru.playsoftware.j2meloader.util.Constants;
import ru.playsoftware.j2meloader.util.LogUtils;

public class MicroActivity extends AppCompatActivity {
	private static final int ORIENTATION_DEFAULT = 0;
	private static final int ORIENTATION_AUTO = 1;
	private static final int ORIENTATION_PORTRAIT = 2;
	private static final int ORIENTATION_LANDSCAPE = 3;

	private Displayable current;
	private boolean visible;
	private boolean pauseSuppressed;
	private boolean pauseDisabled;
	private boolean actionBarEnabled;
	private boolean statusBarEnabled;
	private boolean cutoutsEnabled;
	private MicroLoader microLoader;
	private String appName;
	private InputMethodManager inputMethodManager;
	private int statusBarInset;
	private int toolbarHeight;
	private int menuKey;
	private boolean keyphone;
	private String appPath;
	private String externalAppPath;
	private boolean switchingToStudio;
	private boolean pendingReturnToBrowser;
	private boolean vnForgeMode;
	private int pendingReturnToBrowserTab = 1;

	public ActivityMicroBinding binding;

	@Override
	public void onCreate(Bundle savedInstanceState) {
		SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(getApplicationContext());
		keyphone = sp.getBoolean(PREF_KEYPHONE, false);
		if (sp.getBoolean(PREF_BLACK_BACKGROUND, false)) {
			getTheme().applyStyle(R.style.ThemeOverlay_App_Dark, true);
		}
		lockNightMode();

		super.onCreate(savedInstanceState);
		ContextHolder.setCurrentActivity(this);

		binding = ActivityMicroBinding.inflate(getLayoutInflater());
		View view = binding.getRoot();
		setContentView(view);
		observerLock = new ObserverLock(this);
		setSupportActionBar(binding.toolbar);

		actionBarEnabled = sp.getBoolean(PREF_TOOLBAR, false);
		statusBarEnabled = sp.getBoolean(PREF_STATUSBAR, false);
		cutoutsEnabled = sp.getBoolean(PREF_ADD_CUTOUT_AREA, false) &&
				Build.VERSION.SDK_INT >= Build.VERSION_CODES.P;
		setupInsets();
		if (sp.getBoolean(PREF_KEEP_SCREEN, false)) {
			getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
		}
		ContextHolder.setVibration(sp.getBoolean(PREF_VIBRATION, true));
		Canvas.setScreenshotRawMode(sp.getBoolean(PREF_SCREENSHOT_SWITCH, false));
		Intent intent = getIntent();
		if (BuildConfig.FULL_EMULATOR) {
			appName = intent.getStringExtra(KEY_MIDLET_NAME);
			Uri data = intent.getData();
			if (data == null) {
				showErrorDialog("Invalid intent: app path is null");
				return;
			}
			appPath = data.toString();
			String ext = intent.getStringExtra(KEY_EXTERNAL_APP_PATH);
			externalAppPath = TextUtils.isEmpty(ext) ? appPath : ext;
		} else {
			appName = getTitle().toString();
			appPath = getApplicationInfo().dataDir + "/files/converted/midlet";
			externalAppPath = appPath;
			File dir = new File(appPath);
			if (!dir.exists() && !dir.mkdirs()) {
				throw new RuntimeException("Can't access file system");
			}
		}
		pendingReturnToBrowser = intent.getBooleanExtra(EXTRA_STAY_IN_BROWSER, false);
		pendingReturnToBrowserTab = intent.getIntExtra(EXTRA_VN_TAB, 1);
		vnForgeMode = intent.getBooleanExtra(EXTRA_VN_FORGE_MODE, false) || pendingReturnToBrowser;
		if (pendingReturnToBrowser) {
			pauseSuppressed = true;
		}
		if (vnForgeMode) {
			pauseSuppressed = true;
			visible = true;
			buildVnForgeBar();
		}
		String logAppDir = new File(appPath).getName();
		StudioRuntimeLog.resetSession(this, appName, logAppDir);
		StudioRuntimeLog.installProcessHooks(this);

		String arguments = intent.getStringExtra(KEY_START_ARGUMENTS);
		if (arguments != null) {
			MidletSystem.setProperty("com.nokia.mid.cmdline", arguments);
			String[] arr = arguments.split(";");
			for (String s: arr) {
				if (s.length() == 0) {
					continue;
				}
				if (s.contains("=")) {
					int i = s.indexOf('=');
					String k = s.substring(0, i);
					String v = s.substring(i + 1);
					MidletSystem.setProperty(k, v);
				} else {
					MidletSystem.setProperty(s, "");
				}
			}
		}
		MidletSystem.setProperty("com.nokia.mid.cmdline.instance", "1");
		microLoader = new MicroLoader(this, appPath);
		if (!microLoader.init()) {
			StudioRuntimeLog.log(this, "WARN", "MicroActivity", "Missing config.json, opening ConfigActivity");
			Config.startApp(this, appName, appPath, true, arguments);
			finish();
			return;
		}
		microLoader.applyConfiguration();
		VirtualKeyboard vk = ContextHolder.getVk();
		int orientation = microLoader.getOrientation();
		if (vk != null) {
			vk.setView(binding.overlayView);
			binding.overlayView.addLayer(vk);
			if (vk.isPhone()) {
				orientation = ORIENTATION_PORTRAIT;
			}
		}
		setOrientation(orientation);
		pauseDisabled = microLoader.isPauseDisabled();
		menuKey = microLoader.getMenuKeyCode();
		inputMethodManager = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);

		binding.studioHoldOverlay.bindActivity(this);
		binding.btnMicroStudioBrowser.setOnClickListener(v -> openStudioBrowser());
		binding.btnMicroStudioBrowser.setOnLongClickListener(v -> {
			openStudioControl();
			return true;
		});
		MidletRuntimeAgent.start(this, appName, appPath, externalAppPath);

		try {
			loadMIDlet();
		} catch (Exception e) {
			e.printStackTrace();
			StudioRuntimeLog.logError(this, "MicroActivity/loadMIDlet", "Failed launching MIDlet", e);
			showErrorDialog(e.toString());
		}
	}

	@Override
	protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		if (intent == null) {
			return;
		}
		Uri data = intent.getData();
		String newPath = data != null ? data.toString() : null;
		boolean stay = intent.getBooleanExtra(EXTRA_STAY_IN_BROWSER, false);
		if (!TextUtils.isEmpty(newPath) && !newPath.equals(appPath)) {
			String nextName = intent.getStringExtra(KEY_MIDLET_NAME);
			String nextExt = intent.getStringExtra(KEY_EXTERNAL_APP_PATH);
			String nextArgs = intent.getStringExtra(KEY_START_ARGUMENTS);
			MidletThread.startAfterDestroy = new String[]{
					nextName != null ? nextName : appName,
					!TextUtils.isEmpty(nextExt) ? nextExt : newPath,
					nextArgs,
					stay ? "1" : "0"
			};
			MidletThread.triggerDestroyApp();
		} else if (stay) {
			pauseSuppressed = true;
			openStudioBrowser();
		}
	}

	public void lockNightMode() {
		int current = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
		if (current == Configuration.UI_MODE_NIGHT_YES) {
			AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES);
		} else {
			AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO);
		}
	}

	@Override
	public void onResume() {
		super.onResume();
		visible = true;
		if (switchingToStudio) {
			switchingToStudio = false;
			pauseSuppressed = vnForgeMode || StudioPreferences.isKeepAliveBrowserEnabled(this);
		}
		if (!pauseSuppressed || pendingReturnToBrowser) {
			MidletThread.resumeApp();
		}
		if (pendingReturnToBrowser) {
			pendingReturnToBrowser = false;
			final int returnTab = pendingReturnToBrowserTab;
			new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
				if (!isFinishing() && !isDestroyed()) {
					openStudioBrowser(returnTab);
				}
			}, 450);
		}
	}

	@Override
	public void onPause() {
		hideSoftInput();
		StageManager.syncDataBackToExternal(this, externalAppPath, appPath);
		if (!pauseSuppressed && !pauseDisabled) {
			visible = false;
			MidletThread.pauseApp();
		}
		super.onPause();
	}

	private void hideSoftInput() {
		if (inputMethodManager != null) {
			IBinder windowToken = binding.displayableContainer.getWindowToken();
			inputMethodManager.hideSoftInputFromWindow(windowToken, 0);
		}
	}

	@Override
	public void onWindowFocusChanged(boolean hasFocus) {
		super.onWindowFocusChanged(hasFocus);
		if (hasFocus && current instanceof Canvas) {
			hideSystemUI();
		}
	}

	@SuppressLint("SourceLockedOrientationActivity")
	private void setOrientation(int orientation) {
		switch (orientation) {
			case ORIENTATION_AUTO:
				setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
				break;
			case ORIENTATION_PORTRAIT:
				setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
				break;
			case ORIENTATION_LANDSCAPE:
				setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
				break;
			case ORIENTATION_DEFAULT:
			default:
				setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
				break;
		}
	}

	private void loadMIDlet() throws Exception {
		LinkedHashMap<String, String> midlets = microLoader.loadMIDletList();
		int size = midlets.size();
		String[] midletsNameArray = midlets.values().toArray(new String[0]);
		String[] midletsClassArray = midlets.keySet().toArray(new String[0]);
		if (size == 0) {
			throw new Exception("No MIDlets found");
		} else if (size == 1) {
			MidletThread.create(microLoader, midletsClassArray[0]);
		} else {
			showMidletDialog(midletsNameArray, midletsClassArray);
		}
	}

	private void showMidletDialog(String[] names, final String[] classes) {
		AlertDialog.Builder builder = new AlertDialog.Builder(this)
				.setTitle(R.string.select_dialog_title)
				.setItems(names, (d, n) -> {
					String clazz = classes[n];
					ErrorReporter errorReporter = ACRA.getErrorReporter();
					String report = errorReporter.getCustomData(Constants.KEY_APPCENTER_ATTACHMENT);
					StringBuilder sb = new StringBuilder();
					if (report != null) {
						sb.append(report).append("\n");
					}
					sb.append("Begin app: ").append(names[n]).append(", ").append(clazz);
					errorReporter.putCustomData(Constants.KEY_APPCENTER_ATTACHMENT, sb.toString());
					MidletThread.create(microLoader, clazz);
					MidletThread.resumeApp();
				})
				.setOnCancelListener(d -> {
					d.dismiss();
					MidletThread.notifyDestroyed();
				});
		builder.show();
	}

	void showErrorDialog(String message) {
		AlertDialog.Builder builder = new AlertDialog.Builder(this)
				.setIcon(android.R.drawable.ic_dialog_alert)
				.setTitle(R.string.error)
				.setMessage(message)
				.setPositiveButton(android.R.string.ok, (d, w) -> MidletThread.notifyDestroyed());
		builder.setOnCancelListener(dialogInterface -> MidletThread.notifyDestroyed());
		builder.show();
	}

	private int getToolBarHeight() {
		int[] attrs = new int[]{androidx.appcompat.R.attr.actionBarSize};
		TypedArray ta = obtainStyledAttributes(attrs);
		int toolBarHeight = ta.getDimensionPixelSize(0, -1);
		ta.recycle();
		return toolBarHeight;
	}

	private void setupInsets() {
		EdgeToEdge.enable(
				this,
				SystemBarStyle.dark(ContextCompat.getColor(this, R.color.primary)),
				SystemBarStyle.dark(Color.BLACK)
		);

		ViewCompat.setOnApplyWindowInsetsListener(binding.midletFrame, (v, windowInsets) -> {
			try {
			boolean canvas = current instanceof Canvas;
			int typeMask = 0;
			if (statusBarEnabled || !canvas) {
				typeMask |= WindowInsetsCompat.Type.statusBars();
			}
			if (!canvas) {
				typeMask |= WindowInsetsCompat.Type.navigationBars();
			}
			if (!cutoutsEnabled) {
				typeMask |= WindowInsetsCompat.Type.displayCutout();
			}
			Insets insets = windowInsets.getInsets(typeMask);
			statusBarInset = insets.top;

			ViewGroup.LayoutParams params = binding.statusbarView.getLayoutParams();
			params.height = insets.top;
			binding.statusbarView.setLayoutParams(params);

			ViewGroup.MarginLayoutParams btnParams = (ViewGroup.MarginLayoutParams) binding.btnMicroStudioBrowser.getLayoutParams();
			btnParams.topMargin = insets.top + (int) (8 * getResources().getDisplayMetrics().density);
			binding.btnMicroStudioBrowser.setLayoutParams(btnParams);

			v.setPadding(insets.left, 0, insets.right, insets.bottom);
			updateOverlayLocation();
			return WindowInsetsCompat.CONSUMED;
			} catch (Throwable ignored) {
				return WindowInsetsCompat.CONSUMED;
			}
		});
	}

	private void updateOverlayLocation() {
		binding.overlayView.setLocation(0, statusBarInset + toolbarHeight);
	}

	private WindowInsetsControllerCompat getWindowInsetsController() {
		Window window = getWindow();
		return WindowCompat.getInsetsController(window, window.getDecorView());
	}

	private void hideSystemUI() {
		if (vnForgeMode) {
			showSystemUI();
			return;
		}
		int typeMask = WindowInsetsCompat.Type.navigationBars();
		if (!statusBarEnabled) {
			typeMask |= WindowInsetsCompat.Type.statusBars();
		}

		WindowInsetsControllerCompat windowInsetsController = getWindowInsetsController();
		windowInsetsController.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
		windowInsetsController.hide(typeMask);
		// For API < 30
		ViewCompat.requestApplyInsets(binding.midletFrame);
	}

	private void showSystemUI() {
		try {
			WindowInsetsControllerCompat windowInsetsController = getWindowInsetsController();
			windowInsetsController.show(WindowInsetsCompat.Type.systemBars());
			// For API < 30
			ViewCompat.requestApplyInsets(binding.midletFrame);
		} catch (Throwable ignored) {
		}
	}

	public void setCurrent(Displayable displayable) {
		ViewHandler.postEvent(new SetCurrentEvent(current, displayable));
		current = displayable;
	}

	public Displayable getCurrent() {
		return current;
	}

	public boolean isVisible() {
		return visible;
	}

	public void setPauseSuppressed(boolean pauseSuppressed) {
		this.pauseSuppressed = pauseSuppressed;
	}

	public void syncRuntimeSavesNow() {
		StageManager.syncDataBackToExternal(this, externalAppPath, appPath);
		MidletRuntimeAgent.stop();
	}

	private void openStudioBrowser() {
		openStudioBrowser(0);
	}

	private void openStudioBrowser(int tab) {
		if (vnForgeMode || StudioPreferences.isKeepAliveBrowserEnabled(this)) {
			pauseSuppressed = true;
			switchingToStudio = true;
		}
		Intent intent = new Intent(this, StudioBrowserActivity.class);
		intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NO_ANIMATION);
		intent.putExtra(EXTRA_VN_TAB, tab);
		startActivity(intent);
	}

	/** Thanh task bar Forge VN luon hien thi trong man hinh game de chuyen qua lai AI khong nhay. */
	private void buildVnForgeBar() {
		try {
			LinearLayout bar = new LinearLayout(this);
			bar.setOrientation(LinearLayout.HORIZONTAL);
			bar.setBackgroundColor(Color.parseColor("#1C1C1C"));
			int h = (int) (56 * getResources().getDisplayMetrics().density);
			binding.virtualDisplay.addView(bar, new LinearLayout.LayoutParams(-1, h));
			int pad = (int) (32 * getResources().getDisplayMetrics().density);
			bar.setLayoutParams(new LinearLayout.LayoutParams(-1, h + pad));
			bar.setPadding(0, 0, 0, pad);
			String[] icons = {"\uD83D\uDCAC", "\uD83D\uDC41", "\uD83D\uDCC1", "\u25CE"};
			String[] labels = {"Chat", "Xem trước", "Thư mục", "Ghi chú"};
			for (int i = 0; i < 4; i++) {
				final int ti = i;
				LinearLayout tab = new LinearLayout(this);
				tab.setOrientation(LinearLayout.VERTICAL);
				tab.setGravity(Gravity.CENTER);
				tab.setClickable(true);
				LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, -1, 1f);
				TextView ic = new TextView(this);
				ic.setText(icons[i]);
				ic.setTextSize(18);
				ic.setGravity(Gravity.CENTER);
				TextView lb = new TextView(this);
				lb.setText(labels[i]);
				lb.setTextSize(10);
				lb.setGravity(Gravity.CENTER);
				tab.addView(ic);
				tab.addView(lb);
				boolean active = (i == 1);
				tab.setBackgroundColor(active ? Color.parseColor("#263238") : Color.TRANSPARENT);
				int col = active ? Color.parseColor("#4DA3FF") : Color.parseColor("#B0BEC5");
				ic.setTextColor(col);
				lb.setTextColor(col);
				tab.setOnClickListener(v -> openStudioBrowser(ti));
				bar.addView(tab, tp);
			}
			binding.toolbar.setBackgroundColor(Color.parseColor("#1C1C1C"));
		} catch (Exception e) {
			StudioRuntimeLog.logError(this, "MicroActivity/vnForgeBar", "Failed building Forge VN bar", e);
		}
	}

	private void openStudioControl() {
		if (StudioPreferences.isKeepAliveBrowserEnabled(this)) {
			pauseSuppressed = true;
			switchingToStudio = true;
		}
		Intent intent = new Intent(this, StudioControlActivity.class);
		startActivity(intent);
	}

	public void showExitConfirmation() {
		AlertDialog.Builder alertBuilder = new AlertDialog.Builder(this);
		alertBuilder.setTitle(R.string.CONFIRMATION_REQUIRED)
				.setMessage(R.string.FORCE_CLOSE_CONFIRMATION)
				.setPositiveButton(android.R.string.ok, (d, w) -> {
					hideSoftInput();
					syncRuntimeSavesNow();
					MidletThread.destroyApp();
				})
				.setNeutralButton(R.string.action_settings, (d, w) -> {
					hideSoftInput();
					syncRuntimeSavesNow();
					String settingsTarget = !TextUtils.isEmpty(externalAppPath) ? externalAppPath : appPath;
					Config.startApp(this, appName, settingsTarget, true);
					MidletThread.destroyApp();
				})
				.setNegativeButton(android.R.string.cancel, null);
		alertBuilder.create().show();
	}

	private ObserverLock observerLock;

	public ObserverLock getObserverLock() {
		return observerLock;
	}

	@Override
	public boolean dispatchTouchEvent(MotionEvent event) {
		if (observerLock != null && observerLock.blocksTouch(event)) {
			return true;
		}
		return super.dispatchTouchEvent(event);
	}

	@Override
	public boolean dispatchGenericMotionEvent(MotionEvent event) {
		if (observerLock != null && observerLock.blocksTouch(event)) {
			return true;
		}
		return super.dispatchGenericMotionEvent(event);
	}

	@Override
	public boolean dispatchKeyEvent(KeyEvent event) {
		if (observerLock != null && observerLock.blocksKey(event)) {
			return true;
		}
		if (keyphone) {
			if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
				return super.dispatchKeyEvent(remapEvent(event, KeyEvent.KEYCODE_SOFT_LEFT));
			} else if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
				return super.dispatchKeyEvent(remapEvent(event, KeyEvent.KEYCODE_SOFT_RIGHT));
			}
		} else if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
			if (current instanceof Canvas && binding.displayableContainer.dispatchKeyEvent(event)) {
				return true;
			} else if (event.getAction() == KeyEvent.ACTION_DOWN) {
				if (event.getRepeatCount() == 0) {
					event.startTracking();
					return true;
				} else if (event.isLongPress()) {
					return onKeyLongPress(event.getKeyCode(), event);
				}
			} else if (event.getAction() == KeyEvent.ACTION_UP) {
				return onKeyUp(event.getKeyCode(), event);
			}
		}
		return super.dispatchKeyEvent(event);
	}

	private KeyEvent remapEvent(KeyEvent event, int newKeyCode) {
		return new KeyEvent(
				event.getDownTime(), event.getEventTime(), event.getAction(),
				newKeyCode,
				event.getRepeatCount(), event.getMetaState(), event.getDeviceId(),
				event.getScanCode(), event.getFlags(), event.getSource());
	}

	@Override
	public void openOptionsMenu() {
		if (!actionBarEnabled && current instanceof Canvas) {
			showSystemUI();
		}
		super.openOptionsMenu();
	}

	@Override
	public boolean onKeyLongPress(int keyCode, KeyEvent event) {
		if (keyphone) {
			if (keyCode == KeyEvent.KEYCODE_BACK) {
				showExitConfirmation();
				return true;
			}
			if (keyCode == menuKey || keyCode == KeyEvent.KEYCODE_MENU) {
				openOptionsMenu();
				return true;
			}
		} else if (keyCode == menuKey || keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
			showExitConfirmation();
			return true;
		}
		return super.onKeyLongPress(keyCode, event);
	}

	@Override
	public boolean onKeyDown(int keyCode, KeyEvent event) {
		if (keyCode == KeyEvent.KEYCODE_MENU) {
			return false;
		}
		return super.onKeyDown(keyCode, event);
	}

	@Override
	public boolean onKeyUp(int keyCode, KeyEvent event) {
		if (!keyphone && (keyCode == menuKey || keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU)
				&& (event.getFlags() & (KeyEvent.FLAG_LONG_PRESS | KeyEvent.FLAG_CANCELED)) == 0) {
			openOptionsMenu();
			return true;
		}
		return super.onKeyUp(keyCode, event);
	}

	@Override
	public void onBackPressed() {
		// Intentionally overridden by empty due to support for back-key remapping.
	}

	@Override
	public boolean onCreateOptionsMenu(Menu menu) {
		MenuInflater inflater = getMenuInflater();
		inflater.inflate(R.menu.midlet_displayable, menu);
		menu.findItem(R.id.action_lock_orientation).setVisible(true);
		if (actionBarEnabled) {
			menu.findItem(R.id.action_studio_browser).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
			menu.findItem(R.id.action_ime_keyboard).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
			menu.findItem(R.id.action_take_screenshot).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
		}
		if (inputMethodManager == null) {
			menu.findItem(R.id.action_ime_keyboard).setVisible(false);
		}
		if (ContextHolder.getVk() == null) {
			menu.findItem(R.id.action_submenu_vk).setVisible(false);
		}
		return true;
	}

	@Override
	public boolean onPrepareOptionsMenu(Menu menu) {
		if (current instanceof Canvas) {
			menu.setGroupVisible(R.id.action_group_canvas, true);
			VirtualKeyboard vk = ContextHolder.getVk();
			if (vk != null) {
				boolean visible = vk.getLayoutEditMode() != VirtualKeyboard.LAYOUT_EOF;
				menu.findItem(R.id.action_layout_edit_finish).setVisible(visible);
			}
			MenuItem recItem = menu.findItem(R.id.action_record_video);
			if (recItem != null) {
				recItem.setTitle(MidletRuntimeAgent.isRecordingActive()
						? R.string.studio_stop_video_menu
						: R.string.studio_record_video_menu);
			}
		} else {
			menu.setGroupVisible(R.id.action_group_canvas, false);
		}
		return true;
	}

	@Override
	public boolean onOptionsItemSelected(@NonNull MenuItem item) {
		int id = item.getItemId();
		if (id == R.id.action_studio_browser) {
			openStudioBrowser();
		} else if (id == R.id.action_studio_control) {
			openStudioControl();
		} else if (id == R.id.action_exit_midlet) {
			showExitConfirmation();
		} else if (id == R.id.action_save_log) {
			saveLog();
		} else if (id == R.id.action_lock_orientation) {
			if (item.isChecked()) {
				VirtualKeyboard vk = ContextHolder.getVk();
				int orientation = vk != null && vk.isPhone() ? ORIENTATION_PORTRAIT : microLoader.getOrientation();
				setOrientation(orientation);
				item.setChecked(false);
			} else {
				item.setChecked(true);
				setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LOCKED);
			}
		} else if (id == R.id.action_ime_keyboard) {
			inputMethodManager.toggleSoftInputFromWindow(binding.displayableContainer.getWindowToken(),
					InputMethodManager.SHOW_FORCED, 0);
		} else if (id == R.id.action_take_screenshot) {
			takeScreenshot();
		} else if (id == R.id.action_limit_fps) {
			showLimitFpsDialog();
		} else if (id == R.id.action_game_speed) {
			showGameSpeedDialog();
		} else if (id == R.id.action_hold_overlay) {
			if (binding != null) {
				binding.studioHoldOverlay.toggleVisibility();
			}
		} else if (id == R.id.action_record_video) {
			String msg = MidletRuntimeAgent.toggleRecordingFromUi(this);
			Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
		} else if (ContextHolder.getVk() != null) {
			// Handled only when virtual keyboard is enabled
			handleVkOptions(id);
		}
		return true;
	}

	private void handleVkOptions(int id) {
		VirtualKeyboard vk = ContextHolder.getVk();
		if (id == R.id.action_layout_edit_mode) {
			vk.setLayoutEditMode(VirtualKeyboard.LAYOUT_KEYS);
			Toast.makeText(this, R.string.layout_edit_mode, Toast.LENGTH_SHORT).show();
		} else if (id == R.id.action_layout_scale_mode) {
			vk.setLayoutEditMode(VirtualKeyboard.LAYOUT_SCALES);
			Toast.makeText(this, R.string.layout_scale_mode, Toast.LENGTH_SHORT).show();
		} else if (id == R.id.action_layout_edit_finish) {
			vk.setLayoutEditMode(VirtualKeyboard.LAYOUT_EOF);
			Toast.makeText(this, R.string.layout_edit_finished, Toast.LENGTH_SHORT).show();
			showSaveVkAlert(false);
		} else if (id == R.id.action_layout_switch) {
			showSetLayoutDialog();
		} else if (id == R.id.action_hide_buttons) {
			showHideButtonDialog();
		}
	}

	@SuppressLint("CheckResult")
	private void takeScreenshot() {
		microLoader.takeScreenshot((Canvas) current, new SingleObserver<String>() {
			@Override
			public void onSubscribe(@NonNull Disposable d) {
			}

			@Override
			public void onSuccess(@NonNull String s) {
				Toast.makeText(MicroActivity.this, getString(R.string.screenshot_saved)
						+ " " + s, Toast.LENGTH_LONG).show();
				MediaScannerConnection.scanFile(MicroActivity.this, new String[]{s}, null, null);
			}

			@Override
			public void onError(@NonNull Throwable e) {
				e.printStackTrace();
				Toast.makeText(MicroActivity.this, R.string.error, Toast.LENGTH_SHORT).show();
			}
		});
	}

	private void saveLog() {
		try {
			LogUtils.writeLog();
			Toast.makeText(this, R.string.log_saved, Toast.LENGTH_SHORT).show();
		} catch (IOException e) {
			e.printStackTrace();
			Toast.makeText(this, R.string.error, Toast.LENGTH_SHORT).show();
		}
	}

	private void showHideButtonDialog() {
		final VirtualKeyboard vk = ContextHolder.getVk();
		boolean[] states = vk.getKeysVisibility();
		boolean[] changed = states.clone();
		new AlertDialog.Builder(this)
				.setTitle(R.string.hide_buttons)
				.setMultiChoiceItems(vk.getKeyNames(), changed, (dialog, which, isChecked) -> {})
				.setPositiveButton(android.R.string.ok, (dialog, which) -> {
					if (!Arrays.equals(states, changed)) {
						vk.setKeysVisibility(changed);
						showSaveVkAlert(true);
					}
				}).show();
	}

	private void showSaveVkAlert(boolean keepScreenPreferred) {
		AlertDialog.Builder builder = new AlertDialog.Builder(this);
		builder.setTitle(R.string.CONFIRMATION_REQUIRED);
		builder.setMessage(R.string.pref_vk_save_alert);
		builder.setNegativeButton(android.R.string.no, null);
		AlertDialog dialog = builder.create();

		final VirtualKeyboard vk = ContextHolder.getVk();
		if (vk.isPhone()) {
			AppCompatCheckBox cb = new AppCompatCheckBox(this);
			cb.setText(R.string.opt_save_screen_params);
			cb.setChecked(keepScreenPreferred);

			TypedValue out = new TypedValue();
			getTheme().resolveAttribute(androidx.appcompat.R.attr.dialogPreferredPadding, out, true);
			int paddingH = getResources().getDimensionPixelOffset(out.resourceId);
			int paddingT = getResources().getDimensionPixelOffset(androidx.appcompat.R.dimen.abc_dialog_padding_top_material);
			dialog.setView(cb, paddingH, paddingT, paddingH, 0);

			dialog.setButton(dialog.BUTTON_POSITIVE, getText(android.R.string.yes), (d, w) -> {
				if (cb.isChecked()) {
					vk.saveScreenParams();
				}
				vk.onLayoutChanged(VirtualKeyboard.TYPE_CUSTOM);
			});
		} else {
			dialog.setButton(dialog.BUTTON_POSITIVE, getText(android.R.string.yes), (d, w) ->
					ContextHolder.getVk().onLayoutChanged(VirtualKeyboard.TYPE_CUSTOM));
		}
		dialog.show();
	}

	private void showSetLayoutDialog() {
		final VirtualKeyboard vk = ContextHolder.getVk();
		AlertDialog.Builder builder = new AlertDialog.Builder(this)
				.setTitle(R.string.layout_switch)
				.setSingleChoiceItems(R.array.PREF_VK_TYPE_ENTRIES, vk.getLayout(), null)
				.setPositiveButton(android.R.string.ok, (d, w) -> {
					vk.setLayout(((AlertDialog) d).getListView().getCheckedItemPosition());
					if (vk.isPhone()) {
						setOrientation(ORIENTATION_PORTRAIT);
					} else {
						setOrientation(microLoader.getOrientation());
					}
				});
		builder.show();
	}

	private void showLimitFpsDialog() {
		EditText editText = new EditText(this);
		editText.setHint(R.string.unlimited);
		editText.setInputType(InputType.TYPE_CLASS_NUMBER);
		editText.setKeyListener(DigitsKeyListener.getInstance("0123456789"));
		editText.setMaxLines(1);
		editText.setSingleLine(true);
		float density = getResources().getDisplayMetrics().density;
		LinearLayout linearLayout = new LinearLayout(this);
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
				ViewGroup.LayoutParams.WRAP_CONTENT);
		int margin = (int) (density * 20);
		params.setMargins(margin, 0, margin, 0);
		linearLayout.addView(editText, params);
		int paddingVertical = (int) (density * 16);
		int paddingHorizontal = (int) (density * 8);
		editText.setPadding(paddingHorizontal, paddingVertical, paddingHorizontal, paddingVertical);
		new AlertDialog.Builder(this)
				.setTitle(R.string.PREF_LIMIT_FPS)
				.setView(linearLayout)
				.setPositiveButton(android.R.string.ok, (d, w) -> {
					Editable text = editText.getText();
					int fps = 0;
					try {
						fps = TextUtils.isEmpty(text) ? 0 : Integer.parseInt(text.toString().trim());
					} catch (NumberFormatException ignored) {
					}
					microLoader.setLimitFps(fps);
				})
				.setNegativeButton(android.R.string.cancel, null)
				.setNeutralButton(R.string.reset, ((d, which) -> microLoader.setLimitFps(-1)))
				.show();
	}

	private void showGameSpeedDialog() {
		final String[] labels = {"0.5x (Cham)", "1.0x (Mac dinh)", "1.5x", "2.0x", "3.0x", "5.0x (Nhanh)"};
		final float[] vals = {0.5f, 1.0f, 1.5f, 2.0f, 3.0f, 5.0f};
		int checked = 1;
		float cur = Canvas.getSpeedMultiplier();
		for (int i = 0; i < vals.length; i++) {
			if (Math.abs(cur - vals[i]) < 0.1f) {
				checked = i;
				break;
			}
		}
		new AlertDialog.Builder(this)
				.setTitle(R.string.studio_game_speed_menu)
				.setSingleChoiceItems(labels, checked, (d, which) -> {
					Canvas.setSpeedMultiplier(vals[which]);
					Toast.makeText(this, "Toc do game: " + labels[which], Toast.LENGTH_SHORT).show();
					d.dismiss();
				})
				.setNegativeButton(android.R.string.cancel, null)
				.show();
	}

	@Override
	public boolean onContextItemSelected(@NonNull MenuItem item) {
		if (current instanceof Form) {
			((Form) current).contextMenuItemSelected(item);
		}

		return super.onContextItemSelected(item);
	}

	public void onActivityResult(int requestCode, int resultCode, Intent data) {
		super.onActivityResult(requestCode, resultCode, data);
		ContextHolder.notifyOnActivityResult(requestCode, resultCode, data);
	}

	public String getAppName() {
		return appName;
	}

	public void toast(@StringRes int message) {
		runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
	}

	private class SetCurrentEvent extends SimpleEvent {
		private final Displayable current;
		private final Displayable next;

		private SetCurrentEvent(Displayable current, Displayable next) {
			this.current = current;
			this.next = next;
		}

		@Override
		public void process() {
			closeOptionsMenu();
			if (current != null) {
				current.clearDisplayableView();
			}
			if (next instanceof Alert) {
				return;
			}
			binding.displayableContainer.removeAllViews();
			ActionBar actionBar = Objects.requireNonNull(getSupportActionBar());
			LinearLayout.LayoutParams layoutParams = (LinearLayout.LayoutParams) binding.toolbar.getLayoutParams();
			int toolbarPadding = binding.toolbar.getPaddingTop();
			toolbarHeight = 0;
			if (next instanceof Canvas) {
				if (vnForgeMode) {
					showSystemUI();
					actionBar.show();
					final String title = next.getTitle();
					actionBar.setTitle(title == null ? appName : title);
					toolbarHeight = getToolBarHeight();
					layoutParams.height = toolbarHeight;
					binding.btnMicroStudioBrowser.setVisibility(View.GONE);
				} else {
					hideSystemUI();
					if (!actionBarEnabled) {
						actionBar.hide();
						binding.btnMicroStudioBrowser.setVisibility(View.VISIBLE);
					} else {
						binding.btnMicroStudioBrowser.setVisibility(View.GONE);
						final String title = next.getTitle();
						actionBar.setTitle(title == null ? appName : title);
						toolbarHeight = (int) (getToolBarHeight() / 1.5);
						layoutParams.height = toolbarHeight;
					}
				}
			} else {
				binding.btnMicroStudioBrowser.setVisibility(View.GONE);
				showSystemUI();
				actionBar.show();
				final String title = next != null ? next.getTitle() : null;
				actionBar.setTitle(title == null ? appName : title);
				toolbarHeight = getToolBarHeight();
				layoutParams.height = toolbarHeight;
			}
			updateOverlayLocation();
			binding.toolbar.setLayoutParams(layoutParams);
			binding.toolbar.setPadding(0, toolbarPadding, 0, 0);
			invalidateOptionsMenu();
			if (next != null) {
				binding.displayableContainer.addView(next.getDisplayableView());
				StudioRuntimeLog.setState(
						MicroActivity.this,
						(next instanceof Canvas) ? "CANVAS_SHOWN" : "DISPLAYABLE_SHOWN",
						next.getClass().getName() + (next.getTitle() != null ? " (" + next.getTitle() + ")" : ""));
			}
		}
	}

	@Override
	protected void onDestroy() {
		if (binding != null) {
			binding.studioHoldOverlay.releaseAll();
		}
		syncRuntimeSavesNow();
		// Stop the MIDlet thread explicitly (fixes stuck audio)
		MidletThread.destroyApp();
		binding = null;
		super.onDestroy();
	}

	@Override
	public void onPanelClosed(int featureId, Menu menu) {
		if (menu == null) {
			// Some HyperOS devices send null menu when closing the options menu
			return;
		}
		super.onPanelClosed(featureId, menu);
	}

	@Override
	public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults);
		if (requestCode == 1) {
			synchronized (LocationProviderImpl.permissionLock) {
				LocationProviderImpl.permissionLock.notify();
			}
			LocationProviderImpl.permissionResult = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
		}
	}
}
