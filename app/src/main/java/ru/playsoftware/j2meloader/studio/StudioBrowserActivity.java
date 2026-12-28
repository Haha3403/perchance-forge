
package ru.playsoftware.j2meloader.studio;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.microedition.shell.MicroActivity;

import ru.playsoftware.j2meloader.MainActivity;
import ru.playsoftware.j2meloader.R;
import ru.playsoftware.j2meloader.base.BaseActivity;
import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.Constants;
import ru.playsoftware.j2meloader.util.FileUtils;

public class StudioBrowserActivity extends BaseActivity implements StudioCoordinator.CoordinatorListener {
	private static final String TAG = "StudioBrowserActivity";
	public static final String EXTRA_URL = "extra_url";

	// ==== VN2: single-screen bottom tabs (Chat=Perchance frame / Preview / Files / Notes) ====
	private FrameLayout vn2Panels;
	private LinearLayout vn2PreviewPanel;
	private StudioFilePanel vn2FilesPanel;
	private LinearLayout vn2ChatBar;
	private LinearLayout vn2ChatButtons;
	private Button vn2AiButton;
	private LinearLayout vn2NotesPanel;
	private LinearLayout vn2NotesList;
	private TextView vn2NotesProgress;
	private TextView vn2NotesPath;
	private EditText vn2NoteTitle;
	private EditText vn2NoteBody;
	private final java.util.List<View> vn2TabViews = new ArrayList<>();
	private final java.util.List<TextView> vn2TabIcons = new ArrayList<>();
	private final java.util.List<TextView> vn2TabLabels = new ArrayList<>();

	private static final class TabSession {
		final String agentId;
		final String role;
		final WebView webView;
		final StudioJsBridge jsBridge;
		String currentUrl = "";
		int progress = 100;
		String pendingPrompt;
		int pendingRetries = 0;

		TabSession(String agentId, String role, WebView webView, StudioJsBridge jsBridge) {
			this.agentId = agentId;
			this.role = role;
			this.webView = webView;
			this.jsBridge = jsBridge;
		}
	}

	private final ExecutorService bgExecutor = Executors.newCachedThreadPool();
	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	private final Map<String, TabSession> tabs = new LinkedHashMap<>();

	private FrameLayout webTabContainer;
	private LinearLayout llTabChips;
	private EditText etUrl;
	private ProgressBar progressBar;
	private Button btnSiteAuth;
	private Button btnEmergencyStop;
	private Button btnSwitchGame;
	private Button btnToggleChat;
	private Button btnChatAutoPilot;
	private Button btnHudGoal;
	private Button btnHudTeam;
	private Button btnHudNotices;
	private TextView tvHudRam;
	private View layoutChatDrawer;
	private View layoutMiniPad;
	private View layoutBlackoutCurtain;
	private TextView tvBlackoutStatus;
	private ScrollView svChatMessages;
	private LinearLayout llChatMessages;
	private EditText etChatInput;

	private String userFocusedTabId = "ai_1";
	private ValueCallback<Uri[]> fileUploadCallback;
	private boolean midletEventReceiverRegistered;

	private boolean blackoutActive = false;
	private long lastBlackoutTapMs = 0L;
	private int blackoutTapCount = 0;

	private final Runnable watchdogRunnable = new Runnable() {
		@Override
		public void run() {
			if (isFinishing() || isDestroyed()) {
				return;
			}
			bgExecutor.execute(() -> {
				StudioCoordinator.getInstance(StudioBrowserActivity.this).tickWatchdog();
				mainHandler.post(() -> {
					if (!isFinishing() && !isDestroyed()) {
						refreshHudBadges();
					}
				});
			});
			mainHandler.postDelayed(this, 2500L);
		}
	};

	private final BroadcastReceiver midletEventReceiver = new BroadcastReceiver() {
		@Override
		public void onReceive(Context context, Intent intent) {
			if (intent == null || !StudioRuntimeLog.ACTION_MIDLET_EVENT.equals(intent.getAction())) {
				return;
			}
			String eventJson = intent.getStringExtra(StudioRuntimeLog.EXTRA_EVENT_JSON);
			if (TextUtils.isEmpty(eventJson)) {
				return;
			}
			handleMidletEvent(eventJson);
		}
	};

	private final ActivityResultLauncher<String[]> fileChooserLauncher = registerForActivityResult(
			new ActivityResultContracts.OpenMultipleDocuments(),
			uris -> {
				if (fileUploadCallback != null) {
					Uri[] result = (uris == null || uris.isEmpty()) ? null : uris.toArray(new Uri[0]);
					fileUploadCallback.onReceiveValue(result);
					fileUploadCallback = null;
				}
			});

	private final ActivityResultLauncher<String[]> importGocJarLauncher = registerForActivityResult(
			new ActivityResultContracts.OpenDocument(),
			uri -> {
				if (uri == null) {
					return;
				}
				bgExecutor.execute(() -> {
					JSONObject res = StudioWorkspaceManager.importJarToGocFromUri(this, uri);
					runOnUiThread(() -> {
						if (res.optBoolean("ok", false)) {
							String name = res.optString("name", "game.jar");
							String sha = res.optString("sha256", "");
							String shortSha = sha.length() > 8 ? sha.substring(0, 8) : sha;
							Toast.makeText(this, "Da nhap goc/: " + name + " (" + shortSha + ")", Toast.LENGTH_LONG).show();
							appendChatBubble("Workspace", "Imported original JAR into studio/goc/: " + name + " (sha256=" + shortSha + ")", null);
						} else {
							Toast.makeText(this, res.optString("error", "Import failed"), Toast.LENGTH_LONG).show();
						}
						refreshUiState();
					});
				});
			});

	private void launchImportGocPicker() {
		try {
			importGocJarLauncher.launch(new String[]{"application/java-archive", "application/octet-stream", "*/*"});
		} catch (Exception e) {
			Toast.makeText(this, e.getMessage(), Toast.LENGTH_SHORT).show();
		}
	}

	private final StudioTeamDialogs.TeamHostActions teamHostActions = new StudioTeamDialogs.TeamHostActions() {
		@Override
		public void onRunWakeSelfTest() {
			runWakeSelfTest();
		}

		@Override
		public void onSpawnPeerManual() {
			String url = StudioPreferences.DEFAULT_PERCHANCE_URL;
			String task = "Ho tro va canh thuc dong doi";
			String prompt = StudioCoordinator.getInstance(StudioBrowserActivity.this)
					.buildOnboardingPrompt(nextAgentIdPreview(), "worker", task);
			TabSession created = createAndAddTab(url, "worker", prompt, false);
			if (created != null) {
				appendChatBubble("Forge", getString(R.string.studio_spawned_peer, created.agentId), null);
				Toast.makeText(StudioBrowserActivity.this,
						getString(R.string.studio_spawned_peer, created.agentId), Toast.LENGTH_SHORT).show();
			}
		}

		@Override
		public void onRefreshUi() {
			refreshUiState();
		}
	};

	// ==== VN2 tabs implementation (added: Chat=Perchance frame / Preview / Files / Notes) ====
	private int vn2dp(int dp) {
		return Math.round(dp * getResources().getDisplayMetrics().density);
	}

	private File vn2NotesFile() {
		File dir = getExternalFilesDir(null);
		if (dir == null) dir = getFilesDir();
		return new File(dir, "j2me-forge-vn-notes.txt");
	}

	// VN2.1: default game (assets/default_game.jar = DragonBoy237 237x3v5_new) seeded once into
	// downloads/ + studio/goc/ so it shows in Thu muc and can be installed as the default game.
	private void vn2SeedDefaultGame() {
		try {
			new Thread(() -> {
				try {
					File dlDir = new File(Config.getDownloadsDir());
					File gocDir = StageManager.getStudioGocDir();
					File dst = new File(dlDir, "default_game.jar");
					File dst2 = new File(gocDir, "default_game.jar");
					if (dst.isFile() && dst.length() > 0 && dst2.isFile() && dst2.length() > 0) return;
					if (!dlDir.exists()) dlDir.mkdirs();
					if (!gocDir.exists()) gocDir.mkdirs();
					if (!(dst.isFile() && dst.length() > 0)) {
						try (InputStream in = getAssets().open("default_game.jar");
							 FileOutputStream out = new FileOutputStream(dst)) {
							byte[] buf = new byte[65536];
							int n;
							while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
						}
					}
					if (!(dst2.isFile() && dst2.length() > 0)) {
						try (InputStream in = getAssets().open("default_game.jar");
							 FileOutputStream out = new FileOutputStream(dst2)) {
							byte[] buf = new byte[65536];
							int n;
							while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
						}
					}
				} catch (Exception e) {
					Log.e(TAG, "vn2SeedDefaultGame failed", e);
				}
			}).start();
		} catch (Exception ignored) {
		}
	}

	private void setupVn2Tabs() {
		try {
			if (btnToggleChat != null) btnToggleChat.setVisibility(View.GONE);
			ViewGroup content = findViewById(android.R.id.content);
			if (content == null || content.getChildCount() == 0) return;
			ViewGroup root = (ViewGroup) content.getChildAt(0);
			vn2Panels = new FrameLayout(this);
			ViewGroup stage = (ViewGroup) webTabContainer.getParent();
			((FrameLayout.LayoutParams) webTabContainer.getLayoutParams()).topMargin = vn2dp(48);
			vn2ChatBar = new LinearLayout(this);
			vn2ChatBar.setBackgroundColor(Color.parseColor("#16181F"));
			vn2ChatBar.setPadding(vn2dp(4), 0, vn2dp(96), 0);
			HorizontalScrollView chatScroll = new HorizontalScrollView(this);
			chatScroll.setFillViewport(true);
			vn2ChatButtons = new LinearLayout(this);
			chatScroll.addView(vn2ChatButtons, new LinearLayout.LayoutParams(-1, -1));
			vn2ChatBar.addView(chatScroll, new LinearLayout.LayoutParams(-1, -1));
			stage.addView(vn2ChatBar, new FrameLayout.LayoutParams(-1, vn2dp(48)));
			FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(-1, -1);
			panelLp.topMargin = vn2dp(48);
			stage.addView(vn2Panels, panelLp);
			vn2ChatBar.bringToFront();
			((View) btnEmergencyStop.getParent()).bringToFront();
			vn2PreviewPanel = buildVn2PreviewPanel();
			vn2FilesPanel = new StudioFilePanel(this, this::vn2Install, () -> vn2ImportLauncher.launch(new String[]{"*/*"}));
			vn2NotesPanel = buildVn2NotesPanel();
			vn2Panels.addView(vn2PreviewPanel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
			vn2Panels.addView(vn2FilesPanel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
			vn2Panels.addView(vn2NotesPanel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
			vn2PreviewPanel.setVisibility(View.GONE);
			vn2FilesPanel.setVisibility(View.GONE);
			vn2NotesPanel.setVisibility(View.GONE);
			LinearLayout bar = new LinearLayout(this);
			bar.setOrientation(LinearLayout.HORIZONTAL);
			bar.setBackgroundColor(Color.parseColor("#1C1C1C"));
			LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, vn2dp(56));
			ViewGroup linear = (ViewGroup) root.getChildAt(0);
			linear.addView(bar, bp);
			vn2BuildHeader((LinearLayout) linear);
			String[] icons = {"\uD83D\uDCAC", "\uD83D\uDC41", "\uD83D\uDCC1", "\u25CE"};
			String[] labels = {"Chat", "Xem trước", "Thư mục", "Ghi chú"};
			for (int i = 0; i < 4; i++) {
				final int ti = i;
				LinearLayout tab = new LinearLayout(this);
				tab.setOrientation(LinearLayout.VERTICAL);
				tab.setGravity(Gravity.CENTER);
				tab.setClickable(true);
				LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
				TextView iconTv = new TextView(this);
				iconTv.setText(icons[i]);
				iconTv.setTextSize(18);
				iconTv.setGravity(Gravity.CENTER);
				TextView labelTv = new TextView(this);
				labelTv.setText(labels[i]);
				labelTv.setTextSize(10);
				labelTv.setGravity(Gravity.CENTER);
				tab.addView(iconTv);
				tab.addView(labelTv);
				tab.setOnClickListener(v -> showVn2Tab(ti));
				bar.addView(tab, tp);
				vn2TabViews.add(tab);
				vn2TabIcons.add(iconTv);
				vn2TabLabels.add(labelTv);
			}
			showVn2Tab(0);
			vn2SeedDefaultGame();
		} catch (Exception e) {
			Log.e(TAG, "setupVn2Tabs failed", e);
		}
	}

	private void showVn2Tab(int idx) {
		if (webTabContainer != null) webTabContainer.setVisibility(idx == 0 ? View.VISIBLE : View.INVISIBLE);
		if (vn2PreviewPanel != null) vn2PreviewPanel.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
		if (vn2FilesPanel != null) vn2FilesPanel.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
		if (vn2NotesPanel != null) vn2NotesPanel.setVisibility(idx == 3 ? View.VISIBLE : View.GONE);
		for (int j = 0; j < vn2TabViews.size(); j++) {
			boolean active = (j == idx);
			vn2TabViews.get(j).setBackgroundColor(active ? Color.parseColor("#263238") : Color.TRANSPARENT);
			int col = active ? Color.parseColor("#4DA3FF") : Color.parseColor("#B0BEC5");
			if (j < vn2TabIcons.size()) vn2TabIcons.get(j).setTextColor(col);
			if (j < vn2TabLabels.size()) vn2TabLabels.get(j).setTextColor(col);
		}
		if (idx == 2) vn2FilesPanel.refresh();
		if (idx == 3) refreshVn2Notes();
	}

	private TextView vn2Text(String text, int sizeSp, int color) {
		TextView tv = new TextView(this);
		tv.setText(text);
		tv.setTextSize(sizeSp);
		tv.setTextColor(color);
		return tv;
	}

	private LinearLayout buildVn2PreviewPanel() {
		LinearLayout p = new LinearLayout(this);
		p.setOrientation(LinearLayout.VERTICAL);
		p.setBackgroundColor(Color.parseColor("#FF12141A"));
		p.setClickable(true);
		FrameLayout previewWrap = new FrameLayout(this);
		previewWrap.addView(new StudioPreviewScreen(this), new FrameLayout.LayoutParams(-1, -1));
		Button openFull = new Button(this);
		openFull.setText("\u26F6 M\u1EDF game");
		openFull.setTextColor(Color.WHITE);
		openFull.setBackgroundColor(Color.parseColor("#CC1C1C1C"));
		openFull.setTextSize(12);
		FrameLayout.LayoutParams openLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
		openLp.topMargin = vn2dp(8);
		openLp.rightMargin = vn2dp(8);
		openFull.setOnClickListener(v -> switchBackToGame());
		previewWrap.addView(openFull, openLp);
		p.addView(previewWrap, new LinearLayout.LayoutParams(-1, 0, 1f));
		if (layoutMiniPad != null) {
			ViewParent parent = layoutMiniPad.getParent();
			if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(layoutMiniPad);
			p.addView(layoutMiniPad, new LinearLayout.LayoutParams(-1, vn2dp(52)));
			layoutMiniPad.setVisibility(View.VISIBLE);
		}
		return p;
	}

	private final ActivityResultLauncher<String[]> vn2ImportLauncher = registerForActivityResult(
			new ActivityResultContracts.OpenMultipleDocuments(),
			uris -> {
				if (uris == null || vn2FilesPanel == null) return;
				File target = vn2FilesPanel.currentDir();
				bgExecutor.execute(() -> {
					int ok = 0;
					for (Uri uri : uris) {
						if (vn2Import(uri, target)) ok++;
					}
					final int count = ok;
					runOnUiThread(() -> {
						Toast.makeText(this, "Đã nhập " + count + "/" + uris.size() + " file", Toast.LENGTH_SHORT).show();
						vn2FilesPanel.refresh();
					});
				});
			});

	private boolean vn2Import(Uri uri, File target) {
		String name = null;
		try (android.database.Cursor c = getContentResolver().query(uri,
				new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
			if (c != null && c.moveToFirst()) name = c.getString(0);
		} catch (Exception ignored) {
		}
		if (name == null) name = "file-" + System.currentTimeMillis();
		File out = new File(target, new File(name).getName());
		for (int i = 1; out.exists(); i++) out = new File(target, i + "-" + new File(name).getName());
		try (InputStream in = getContentResolver().openInputStream(uri);
			 FileOutputStream os = new FileOutputStream(out)) {
			byte[] buf = new byte[65536];
			for (int n; (n = in.read(buf)) > 0; ) os.write(buf, 0, n);
			return true;
		} catch (Exception e) {
			Log.e(TAG, "vn2Import failed", e);
			return false;
		}
	}

	private void vn2Install(File f) {
		Intent i = new Intent(this, MainActivity.class);
		i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
		i.putExtra("studio_install_path", f.getAbsolutePath());
		startActivity(i);
	}

	// Thanh tren gon: ten app, cong tac AI, menu. Nut Dung noi san co duoc giu nguyen.
	private void vn2BuildHeader(LinearLayout main) {
		for (int i = 0; i < 2; i++) main.getChildAt(i).setVisibility(View.GONE);
		LinearLayout head = new LinearLayout(this);
		head.setGravity(Gravity.CENTER_VERTICAL);
		head.setBackgroundColor(Color.parseColor("#1C1C1C"));
		head.setPadding(vn2dp(12), 0, vn2dp(4), 0);
		head.addView(vn2Text("Forge VN", 17, Color.WHITE), new LinearLayout.LayoutParams(0, -2, 1f));
		vn2AiButton = new Button(this);
		vn2AiButton.setAllCaps(false);
		vn2AiButton.setTextColor(Color.WHITE);
		vn2AiButton.setOnClickListener(v -> btnChatAutoPilot.performClick());
		head.addView(vn2AiButton);
		Button more = new Button(this);
		more.setText("⋯");
		more.setTextColor(Color.WHITE);
		more.setBackgroundColor(0xFF455A64);
		more.setMinWidth(0);
		more.setOnClickListener(this::vn2ShowMenu);
		head.addView(more, new LinearLayout.LayoutParams(vn2dp(52), -2));
		main.addView(head, 0, new LinearLayout.LayoutParams(-1, vn2dp(50)));
		vn2SyncHeader();
	}

	private void vn2SyncHeader() {
		if (vn2AiButton != null) {
			boolean on = StudioPreferences.isAutoPilotEnabled(this);
			vn2AiButton.setText(on ? "AI đang bật" : "AI đang tắt");
			vn2AiButton.setBackgroundColor(on ? 0xFF2E7D32 : 0xFF455A64);
		}
	}

	private void vn2ShowMenu(View anchor) {
		android.widget.PopupMenu m = new android.widget.PopupMenu(this, anchor);
		String[] names = {"Tải lại trang", "Chuyển sang game", "Cấp quyền cho trang", "Bảng điều khiển",
				"Mục tiêu", "Nhóm AI", "Thông báo & phê duyệt: " + btnHudNotices.getText(), "Màn đen",
				"Terminal", "RAM / hệ thống", "Hiện/ẩn thanh địa chỉ", "Xem lỗi crash"};
		int[] ids = {R.id.btn_web_reload, R.id.btn_switch_game, R.id.btn_site_auth, R.id.btn_studio_panel,
				R.id.btn_hud_goal, R.id.btn_hud_team, R.id.btn_hud_notices, R.id.btn_hud_blackout,
				R.id.btn_hud_term, -1, 0, -2};
		for (int i = 0; i < names.length; i++) m.getMenu().add(0, i, i, names[i]);
		m.setOnMenuItemClickListener(item -> {
			int id = ids[item.getItemId()];
			if (id == -1) {
				showSystemInfoPopup();
			} else if (id == -2) {
				startActivity(new android.content.Intent(this, CrashReportActivity.class));
			} else if (id != 0) {
				findViewById(id).performClick();
			} else {
				View bar = (View) etUrl.getParent();
				bar.setVisibility(bar.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
			}
			return true;
		});
		m.show();
	}

	private void vn2RenderChatBar() {
		if (vn2ChatBar == null) return;
		vn2ChatButtons.removeAllViews();
		String ctrl = StudioCoordinator.getInstance(this).getControllerOwner();
		int n = 0;
		for (TabSession s : tabs.values()) {
			Button b = new Button(this);
			b.setAllCaps(false);
			b.setText("Chat " + (++n) + (s.agentId.equals(ctrl) ? " ★" : ""));
			b.setTextSize(11);
			b.setMinWidth(vn2dp(72));
			b.setPadding(vn2dp(6), vn2dp(2), vn2dp(6), vn2dp(2));
			boolean on = s.agentId.equals(userFocusedTabId);
			b.setTextColor(Color.parseColor(on ? "#4DA3FF" : "#B0BEC5"));
			b.setOnClickListener(v -> focusUserTab(s.agentId));
			b.setOnLongClickListener(v -> {
				new AlertDialog.Builder(this).setTitle("Đóng cuộc chat này?")
						.setPositiveButton("Đóng chat", (d, w) -> closeTab(s.agentId))
						.setNegativeButton("Giữ lại", null).show();
				return true;
			});
			vn2ChatButtons.addView(b);
		}
		if (n < StudioPreferences.getMaxAiTabs(this)) {
			Button add = new Button(this);
			add.setAllCaps(false);
			add.setText("+ Thêm AI");
			add.setTextSize(11);
			add.setTextColor(Color.parseColor("#B0BEC5"));
			add.setBackgroundColor(0xFF263238);
			add.setPadding(vn2dp(6), vn2dp(2), vn2dp(6), vn2dp(2));
			add.setOnClickListener(v -> findViewById(R.id.btn_add_ai_tab).performClick());
			vn2ChatButtons.addView(add);
		}
	}

	private File vn2NotesFilePath() {
		return vn2NotesFile();
	}

	private java.util.List<String[]> loadVn2Notes() {
		java.util.List<String[]> rows = new ArrayList<>();
		File f = vn2NotesFilePath();
		try {
			if (f.exists()) {
				BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
				String line;
				while ((line = br.readLine()) != null) {
					if (line.trim().isEmpty()) continue;
					String[] parts = line.split("\\t", 3);
					if (parts.length >= 3) rows.add(parts);
				}
				br.close();
			}
		} catch (Exception ignored) {
		}
		if (rows.isEmpty()) {
			rows.add(new String[]{"0", "MỤC TIÊU: Chạy game JAR trong khung Perchance", "Mở tab Chat (khung Perchance), tải file game về bằng nút tải trên trang, rồi kiểm tra file xuất hiện ở tab Thư mục, mục AI ĐÃ TẢI VỀ."});
			rows.add(new String[]{"0", "TIẾN ĐỘ: Bản VN2", "Đã xong tab Chat + Thư mục + Ghi chú. Tiếp theo: gắn màn hình game thật vào tab Xem trước."});
			saveVn2Notes(rows);
		}
		return rows;
	}

	private void saveVn2Notes(java.util.List<String[]> rows) {
		try {
			File f = vn2NotesFilePath();
			File parent = f.getParentFile();
			if (parent != null && !parent.exists()) parent.mkdirs();
			FileOutputStream fos = new FileOutputStream(f);
			for (String[] r : rows) {
				String d = ("1".equals(r[0]) ? "1" : "0");
				String t = r[1].replace("\t", " ").replace("\n", " ").trim();
				String b = r[2].replace("\t", " ").replace("\n", " ").trim();
				fos.write((d + "\t" + t + "\t" + b + "\n").getBytes(StandardCharsets.UTF_8));
			}
			fos.close();
		} catch (Exception ignored) {
		}
	}

	private LinearLayout buildVn2NotesPanel() {
		LinearLayout p = new LinearLayout(this);
		p.setOrientation(LinearLayout.VERTICAL);
		p.setBackgroundColor(Color.parseColor("#FF12141A"));
		p.setPadding(vn2dp(12), vn2dp(12), vn2dp(12), vn2dp(12));
		TextView banner = vn2Text("AI mới sẽ tự đọc file ghi chú này — không cần dán lại vào mỗi chat.", 12, Color.WHITE);
		banner.setBackgroundColor(Color.parseColor("#1B5E20"));
		banner.setPadding(vn2dp(10), vn2dp(8), vn2dp(10), vn2dp(8));
		p.addView(banner);
		vn2NotesPath = vn2Text("", 10, Color.parseColor("#78909C"));
		LinearLayout.LayoutParams npp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		npp.topMargin = vn2dp(6);
		p.addView(vn2NotesPath, npp);
		vn2NoteTitle = new EditText(this);
		vn2NoteTitle.setHint("Tiêu đề ghi chú / mục tiêu");
		vn2NoteTitle.setTextSize(13);
		LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		tlp.topMargin = vn2dp(10);
		p.addView(vn2NoteTitle, tlp);
		vn2NoteBody = new EditText(this);
		vn2NoteBody.setHint("Nội dung ghi chú…");
		vn2NoteBody.setTextSize(13);
		p.addView(vn2NoteBody, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		Button add = new Button(this);
		add.setText("+ Thả ghi chú mới vào đây");
		add.setAllCaps(false);
		LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		alp.topMargin = vn2dp(6);
		p.addView(add, alp);
		add.setOnClickListener(v -> {
			String t = vn2NoteTitle.getText().toString().trim();
			String b = vn2NoteBody.getText().toString().trim();
			if (t.isEmpty()) {
				Toast.makeText(this, "Nhập tiêu đề ghi chú trước", Toast.LENGTH_SHORT).show();
				return;
			}
			java.util.List<String[]> rows = loadVn2Notes();
			rows.add(new String[]{"0", t, b});
			saveVn2Notes(rows);
			vn2NoteTitle.setText("");
			vn2NoteBody.setText("");
			refreshVn2Notes();
			Toast.makeText(this, "Đã lưu — AI mới sẽ tự đọc", Toast.LENGTH_SHORT).show();
		});
		vn2NotesProgress = vn2Text("Tiến độ", 13, Color.parseColor("#80CBC4"));
		vn2NotesProgress.setTypeface(Typeface.DEFAULT_BOLD);
		LinearLayout.LayoutParams prp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		prp.topMargin = vn2dp(10);
		p.addView(vn2NotesProgress, prp);
		ScrollView sv = new ScrollView(this);
		LinearLayout.LayoutParams svp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
		svp.topMargin = vn2dp(8);
		p.addView(sv, svp);
		vn2NotesList = new LinearLayout(this);
		vn2NotesList.setOrientation(LinearLayout.VERTICAL);
		sv.addView(vn2NotesList);
		return p;
	}

	private void refreshVn2Notes() {
		if (vn2NotesList == null) return;
		if (vn2NotesPath != null) vn2NotesPath.setText("File: " + vn2NotesFilePath().getAbsolutePath());
		java.util.List<String[]> rows = loadVn2Notes();
		vn2NotesList.removeAllViews();
		int done = 0;
		for (int i = 0; i < rows.size(); i++) {
			final int idx = i;
			final String[] row = rows.get(i);
			boolean isDone = "1".equals(row[0]);
			if (isDone) done++;
			LinearLayout card = new LinearLayout(this);
			card.setOrientation(LinearLayout.VERTICAL);
			card.setBackgroundColor(Color.parseColor("#FF1E222D"));
			card.setPadding(vn2dp(10), vn2dp(8), vn2dp(10), vn2dp(8));
			LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
			cp.bottomMargin = vn2dp(8);
			CheckBox cb = new CheckBox(this);
			cb.setText(row[1]);
			cb.setChecked(isDone);
			cb.setTextColor(Color.WHITE);
			cb.setTextSize(13);
			cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
				row[0] = isChecked ? "1" : "0";
				saveVn2Notes(rows);
				refreshVn2Notes();
			});
			card.addView(cb);
			if (!row[2].isEmpty()) {
				TextView body = vn2Text(row[2], 12, Color.parseColor("#ECEFF1"));
				card.addView(body);
			}
			TextView foot = vn2Text("AI mới sẽ tự đọc", 10, Color.parseColor("#78909C"));
			foot.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.ITALIC));
			card.addView(foot);
			vn2NotesList.addView(card, cp);
		}
		if (vn2NotesProgress != null) {
			if (rows.isEmpty()) {
				vn2NotesProgress.setText("Chưa có ghi chú nào");
			} else {
				int pct = Math.round(done * 100f / rows.size());
				vn2NotesProgress.setText("Tiến độ: " + done + "/" + rows.size() + " xong · " + pct + "% hoàn thành");
			}
		}
	}

	@SuppressLint("SetJavaScriptEnabled")
	@Override
	protected void onCreate(@Nullable Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		setContentView(R.layout.activity_studio_browser);

		StudioBridgeServer server = StudioBridgeServer.getInstance(this);
		StudioBridgeServer.ensureStarted(this);
		server.setUiActionListener(this::handleBridgeUiAction);

		webTabContainer = findViewById(R.id.web_tab_container);
		llTabChips = findViewById(R.id.ll_tab_chips);
		etUrl = findViewById(R.id.et_url);
		progressBar = findViewById(R.id.progress_bar);
		btnSiteAuth = findViewById(R.id.btn_site_auth);
		btnEmergencyStop = findViewById(R.id.btn_emergency_stop);
		btnSwitchGame = findViewById(R.id.btn_switch_game);
		btnToggleChat = findViewById(R.id.btn_toggle_chat);
		btnChatAutoPilot = findViewById(R.id.btn_chat_autopilot);
		btnHudGoal = findViewById(R.id.btn_hud_goal);
		btnHudTeam = findViewById(R.id.btn_hud_team);
		btnHudNotices = findViewById(R.id.btn_hud_notices);
		tvHudRam = findViewById(R.id.tv_hud_ram);
		layoutChatDrawer = findViewById(R.id.layout_chat_drawer);
		layoutMiniPad = findViewById(R.id.layout_mini_pad);
		layoutBlackoutCurtain = findViewById(R.id.layout_blackout_curtain);
		tvBlackoutStatus = findViewById(R.id.tv_blackout_status);
		svChatMessages = findViewById(R.id.sv_chat_messages);
		llChatMessages = findViewById(R.id.ll_chat_messages);
		etChatInput = findViewById(R.id.et_chat_input);

		registerMidletEventReceiver();
		StudioCoordinator.getInstance(this).addListener(this);
		setupControls();
		setupBlackoutCurtain();
		setupVn2Tabs();
		int initialTab = getIntent() != null ? getIntent().getIntExtra(Constants.EXTRA_VN_TAB, -1) : -1;
		if (initialTab >= 0 && initialTab <= 3) showVn2Tab(initialTab);
		appendChatBubble("Forge", getString(R.string.studio_chat_welcome), null);

		String initialUrl = getIntent().getStringExtra(EXTRA_URL);
		if (TextUtils.isEmpty(initialUrl)) {
			initialUrl = StudioPreferences.getLastBrowserUrl(this);
		}
		createAndAddTab(normalizeUrl(initialUrl), "lead", null, true);

		if (StudioPreferences.isBgServiceEnabled(this)) {
			StudioBackgroundService.startIfEnabled(this);
		}
		mainHandler.postDelayed(watchdogRunnable, 2000L);

		getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
			@Override
			public void handleOnBackPressed() {
				if (blackoutActive) {
					Toast.makeText(StudioBrowserActivity.this, R.string.studio_blackout_hint, Toast.LENGTH_SHORT).show();
					return;
				}
				WebView active = getFocusedWebView();
				if (active != null && active.canGoBack()) {
					active.goBack();
				} else {
					finish();
				}
			}
		});
	}

	@Override
	protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		String nextUrl = intent != null ? intent.getStringExtra(EXTRA_URL) : null;
		if (!TextUtils.isEmpty(nextUrl)) {
			loadNormalizedUrl(nextUrl);
		}
		if (intent != null && intent.hasExtra(Constants.EXTRA_VN_TAB)) {
			final int idx = Math.max(0, Math.min(3, intent.getIntExtra(Constants.EXTRA_VN_TAB, 0)));
			runOnUiThread(() -> showVn2Tab(idx));
		}
	}

	@Override
	protected void onResume() {
		super.onResume();
		for (TabSession s : tabs.values()) {
			s.webView.onResume();
		}
		refreshUiState();
	}

	@Override
	protected void onPause() {
		if (!StudioPreferences.isKeepAliveBrowserEnabled(this) && !StudioBackgroundService.isRunning()) {
			for (TabSession s : tabs.values()) {
				s.webView.onPause();
			}
		}
		super.onPause();
	}

	@Override
	protected void onDestroy() {
		mainHandler.removeCallbacks(watchdogRunnable);
		StudioCoordinator coord = StudioCoordinator.getInstance(this);
		coord.removeListener(this);
		StudioBridgeServer.getInstance(this).setUiActionListener(null);
		if (midletEventReceiverRegistered) {
			try {
				unregisterReceiver(midletEventReceiver);
			} catch (Exception ignored) {
			}
			midletEventReceiverRegistered = false;
		}
		for (TabSession s : new ArrayList<>(tabs.values())) {
			coord.markAgentClosed(s.agentId);
			webTabContainer.removeView(s.webView);
			s.webView.destroy();
		}
		tabs.clear();
		bgExecutor.shutdownNow();
		super.onDestroy();
	}

	private String nextAgentIdPreview() {
		int n = 1;
		while (tabs.containsKey("ai_" + n)) {
			n++;
		}
		return "ai_" + n;
	}

	@Nullable
	private TabSession getFocusedTab() {
		TabSession focused = tabs.get(userFocusedTabId);
		if (focused == null && !tabs.isEmpty()) {
			focused = tabs.values().iterator().next();
			userFocusedTabId = focused.agentId;
		}
		return focused;
	}

	@Nullable
	private WebView getFocusedWebView() {
		TabSession s = getFocusedTab();
		return s != null ? s.webView : null;
	}

	@SuppressLint({"SetJavaScriptEnabled", "ClickableViewAccessibility"})
	@Nullable
	private TabSession createAndAddTab(String url, String role, @Nullable String initialPrompt, boolean switchFocus) {
		int maxTabs = StudioPreferences.getMaxAiTabs(this);
		if (tabs.size() >= maxTabs) {
			Toast.makeText(this, getString(R.string.studio_max_tabs_reached, maxTabs), Toast.LENGTH_SHORT).show();
			return null;
		}
		String agentId = nextAgentIdPreview();
		WebView wv = new WebView(this);
		wv.setBackgroundColor(0xFF12141A);
		wv.setLayoutParams(new FrameLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT,
				ViewGroup.LayoutParams.MATCH_PARENT));

		StudioJsBridge bridge = new StudioJsBridge(this, agentId);
		bridge.setListener(new StudioJsBridge.BridgeListener() {
			@Override
			public void onAutoCommandExecuted(String srcAgentId, String cmd, String argsJson, String resultJson) {
				appendCommandResultToChat(srcAgentId + ":" + cmd, resultJson);
			}

			@Override
			public void onAiReplyObserved(String srcAgentId, String previewText) {
				appendChatBubble("AI [" + srcAgentId + "]", previewText, null);
			}

			@Override
			public void onFileDownloaded(String savedPath, boolean isJarOrJad, long sizeBytes) {
				handleSavedDownload(savedPath, isJarOrJad);
			}
		});

		TabSession session = new TabSession(agentId, role == null || role.isEmpty() ? "worker" : role, wv, bridge);
		session.pendingPrompt = initialPrompt;
		tabs.put(agentId, session);
		webTabContainer.addView(wv);

		configureTabWebView(session);
		StudioCoordinator.getInstance(this).registerAgent(agentId, session.role, url);

		if (tabs.size() > 1 && StudioPreferences.isBgServiceEnabled(this)) {
			StudioBackgroundService.startIfEnabled(this);
		}

		if (switchFocus || tabs.size() == 1) {
			userFocusedTabId = agentId;
		}
		applyTabViewportIsolation();
		rebuildTabChips();

		String targetUrl = normalizeUrl(url);
		session.currentUrl = targetUrl;
		bridge.setCurrentUrl(targetUrl);
		wv.loadUrl(targetUrl);
		refreshUiState();
		return session;
	}

	private void closeTab(String agentId) {
		if (tabs.size() <= 1 || !tabs.containsKey(agentId)) {
			Toast.makeText(this, R.string.studio_cannot_close_last_tab, Toast.LENGTH_SHORT).show();
			return;
		}
		TabSession removed = tabs.remove(agentId);
		if (removed != null) {
			StudioCoordinator.getInstance(this).markAgentClosed(agentId);
			webTabContainer.removeView(removed.webView);
			removed.webView.destroy();
		}
		if (agentId.equals(userFocusedTabId) && !tabs.isEmpty()) {
			userFocusedTabId = tabs.keySet().iterator().next();
		}
		applyTabViewportIsolation();
		rebuildTabChips();
		refreshUiState();
	}

	private void focusUserTab(String agentId) {
		if (!tabs.containsKey(agentId)) {
			return;
		}
		userFocusedTabId = agentId;
		applyTabViewportIsolation();
		rebuildTabChips();
		refreshUiState();
	}

	/**
	 * Keeps ALL WebView tabs alive (View.VISIBLE, never paused) while keeping the
	 * user's chosen tab strictly on top with exclusive touch/focus.
	 */
	private void applyTabViewportIsolation() {
		TabSession focused = getFocusedTab();
		for (TabSession s : tabs.values()) {
			boolean isFocused = focused != null && s.agentId.equals(focused.agentId);
			s.webView.setVisibility(View.VISIBLE);
			if (!isFocused) {
				s.webView.setClickable(false);
				s.webView.setFocusable(false);
				s.webView.setFocusableInTouchMode(false);
				s.webView.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
				s.webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
			}
		}
		if (focused != null) {
			focused.webView.setClickable(true);
			focused.webView.setFocusable(true);
			focused.webView.setFocusableInTouchMode(true);
			focused.webView.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
			focused.webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
			focused.webView.bringToFront();
			if (!etUrl.hasFocus() && !TextUtils.isEmpty(focused.currentUrl)) {
				etUrl.setText(focused.currentUrl);
			}
			if (focused.progress >= 100) {
				progressBar.setVisibility(View.GONE);
			} else {
				progressBar.setVisibility(View.VISIBLE);
				progressBar.setProgress(focused.progress);
			}
		}
	}

	private void rebuildTabChips() {
		vn2RenderChatBar();
		if (llTabChips == null) {
			return;
		}
		llTabChips.removeAllViews();
		String controller = StudioCoordinator.getInstance(this).getControllerOwner();
		float d = getResources().getDisplayMetrics().density;
		for (TabSession s : tabs.values()) {
			boolean isFocused = s.agentId.equals(userFocusedTabId);
			boolean isCtrl = s.agentId.equals(controller);
			Button chip = new Button(this);
			chip.setAllCaps(false);
			chip.setMinWidth(0);
			chip.setMinimumWidth(0);
			chip.setTextSize(10.5f);
			chip.setText((isCtrl ? "★ " : "") + s.agentId);
			chip.setTextColor(0xFFFFFFFF);
			chip.setBackgroundColor(isFocused ? 0xFF1976D2 : 0xFF263238);
			int hPad = (int) (8 * d);
			chip.setPadding(hPad, 0, hPad, 0);
			LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
					ViewGroup.LayoutParams.WRAP_CONTENT, (int) (28 * d));
			lp.setMarginEnd((int) (4 * d));
			chip.setLayoutParams(lp);
			chip.setOnClickListener(v -> focusUserTab(s.agentId));
			chip.setOnLongClickListener(v -> {
				if (tabs.size() > 1) {
					new AlertDialog.Builder(this)
							.setTitle(s.agentId + " (" + s.role + ")")
							.setMessage(R.string.studio_close_tab_confirm)
							.setPositiveButton(R.string.studio_close_tab_btn, (dlg, w) -> closeTab(s.agentId))
							.setNegativeButton(R.string.CANCEL_CMD, null)
							.show();
				}
				return true;
			});
			llTabChips.addView(chip);
		}
	}

	@SuppressLint({"SetJavaScriptEnabled", "ClickableViewAccessibility"})
	private void configureTabWebView(TabSession session) {
		WebView wv = session.webView;
		wv.setOnTouchListener((v, event) -> {
			if (!session.agentId.equals(userFocusedTabId)) {
				return true;
			}
			if ((event.getAction() == MotionEvent.ACTION_DOWN || event.getAction() == MotionEvent.ACTION_UP) && !v.hasFocus()) {
				v.requestFocus();
			}
			return false;
		});

		WebSettings settings = wv.getSettings();
		settings.setJavaScriptEnabled(true);
		settings.setDomStorageEnabled(true);
		settings.setDatabaseEnabled(true);
		settings.setAllowFileAccess(true);
		settings.setAllowContentAccess(true);
		settings.setJavaScriptCanOpenWindowsAutomatically(true);
		settings.setSupportMultipleWindows(true);
		settings.setMediaPlaybackRequiresUserGesture(false);
		settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
		settings.setUseWideViewPort(true);
		settings.setLoadWithOverviewMode(true);
		settings.setBuiltInZoomControls(true);
		settings.setDisplayZoomControls(false);

		CookieManager cookieManager = CookieManager.getInstance();
		cookieManager.setAcceptCookie(true);
		cookieManager.setAcceptThirdPartyCookies(wv, true);

		wv.addJavascriptInterface(session.jsBridge, "J2MEStudio");
		if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
			try {
				WebViewCompat.addDocumentStartJavaScript(
						wv,
						StudioAutoPilotScript.buildDocumentStartBridgeJs(session.agentId),
						Collections.singleton("*"));
			} catch (Exception e) {
				Log.w(TAG, "addDocumentStartJavaScript failed", e);
			}
		}

		wv.setWebViewClient(new WebViewClient() {
			@Nullable
			@Override
			public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
				WebResourceResponse virtualResp = handleVirtualBridgeRequest(session, request);
				if (virtualResp != null) {
					return virtualResp;
				}
				return super.shouldInterceptRequest(view, request);
			}

			@Override
			public void onPageStarted(WebView view, String url, Bitmap favicon) {
				super.onPageStarted(view, url, favicon);
				onTabUrlChanged(session, url);
			}

			@Override
			public void onPageFinished(WebView view, String url) {
				super.onPageFinished(view, url);
				onTabUrlChanged(session, url);
				injectHelperIfAuthorized(session, url);
				schedulePendingPromptIfAny(session);
			}

			@Override
			public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
				Uri uri = request.getUrl();
				String scheme = uri.getScheme();
				return !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme) || "about".equalsIgnoreCase(scheme));
			}
		});

		wv.setWebChromeClient(new WebChromeClient() {
			@Override
			public void onProgressChanged(WebView view, int newProgress) {
				session.progress = newProgress;
				if (session.agentId.equals(userFocusedTabId)) {
					if (newProgress >= 100) {
						progressBar.setVisibility(View.GONE);
					} else {
						progressBar.setVisibility(View.VISIBLE);
						progressBar.setProgress(newProgress);
					}
				}
			}

			@Override
			public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
				WebView transportWebView = new WebView(view.getContext());
				transportWebView.setWebViewClient(new WebViewClient() {
					@Override
					public boolean shouldOverrideUrlLoading(WebView popupView, WebResourceRequest request) {
						session.webView.loadUrl(request.getUrl().toString());
						return true;
					}
				});
				WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
				transport.setWebView(transportWebView);
				resultMsg.sendToTarget();
				return true;
			}

			@Override
			public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback,
											 FileChooserParams fileChooserParams) {
				if (fileUploadCallback != null) {
					fileUploadCallback.onReceiveValue(null);
				}
				fileUploadCallback = filePathCallback;
				fileChooserLauncher.launch(new String[]{"*/*"});
				return true;
			}
		});

		wv.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) ->
				downloadToStudio(session, url, userAgent, contentDisposition, mimetype));
	}

	private void schedulePendingPromptIfAny(TabSession session) {
		if (TextUtils.isEmpty(session.pendingPrompt)) {
			return;
		}
		final String prompt = session.pendingPrompt;
		mainHandler.postDelayed(() -> tryDeliverPendingPrompt(session, prompt), 1400L);
	}

	private void tryDeliverPendingPrompt(TabSession session, String prompt) {
		if (!tabs.containsKey(session.agentId) || TextUtils.isEmpty(session.pendingPrompt)) {
			return;
		}
		injectHelperIfAuthorized(session, session.currentUrl);
		sendTextIntoTab(session, prompt, false, ok -> {
			if (ok) {
				session.pendingPrompt = null;
				session.pendingRetries = 0;
				StudioCoordinator.getInstance(this).heartbeat(session.agentId, "prompt_delivered");
			} else if (session.pendingRetries < 3) {
				session.pendingRetries++;
				mainHandler.postDelayed(() -> tryDeliverPendingPrompt(session, prompt), 1800L);
			}
		});
	}

	@Nullable
	private WebResourceResponse handleVirtualBridgeRequest(TabSession session, WebResourceRequest request) {
		if (request == null || request.getUrl() == null) {
			return null;
		}
		Uri uri = request.getUrl();
		if (!StudioPreferences.VIRTUAL_BRIDGE_HOST.equalsIgnoreCase(uri.getHost())) {
			return null;
		}
		String method = request.getMethod() == null ? "GET" : request.getMethod().toUpperCase(Locale.US);
		if ("OPTIONS".equals(method)) {
			return buildCorsResponse(204, "No Content", "text/plain", new byte[0]);
		}

		String path = uri.getPath();
		if (path == null || path.isEmpty()) {
			path = "/";
		}

		if ("/sdk.js".equals(path)) {
			byte[] js = StudioAutoPilotScript.buildDocumentStartBridgeJs(session.agentId).getBytes(StandardCharsets.UTF_8);
			return buildCorsResponse(200, "OK", "application/javascript", js);
		}

		if ("/bridge.html".equals(path) || "/".equals(path)) {
			String html = "<!doctype html><html><head><meta charset='utf-8'></head><body>"
					+ "<script>"
					+ StudioAutoPilotScript.buildDocumentStartBridgeJs(session.agentId)
					+ "window.addEventListener('message', async function(ev){"
					+ "var d=ev.data; if(!d||!d.j2meReqId) return;"
					+ "try{ var res=await window.J2MEBridge.call(d.path||'/status', d.args||{});"
					+ "ev.source&&ev.source.postMessage({j2meResId:d.j2meReqId, ok:true, data:res}, '*'); }"
					+ "catch(e){ ev.source&&ev.source.postMessage({j2meResId:d.j2meReqId, ok:false, error:String(e)}, '*'); }"
					+ "});"
					+ "</script>J2ME Forge Virtual Bridge Ready (" + session.agentId + ")</body></html>";
			return buildCorsResponse(200, "OK", "text/html", html.getBytes(StandardCharsets.UTF_8));
		}

		Map<String, String> reqHeaders = request.getRequestHeaders();
		String providedToken = null;
		if (reqHeaders != null) {
			for (Map.Entry<String, String> entry : reqHeaders.entrySet()) {
				if ("x-studio-token".equalsIgnoreCase(entry.getKey())) {
					providedToken = entry.getValue();
					break;
				}
			}
		}
		if (TextUtils.isEmpty(providedToken)) {
			providedToken = uri.getQueryParameter("token");
		}
		boolean tokenValid = StudioPreferences.isBridgeEnabled(this)
				&& StudioPreferences.getOrCreateToken(this).equals(providedToken);
		if (!session.jsBridge.isAuthorized() && !tokenValid) {
			byte[] err = "{\"ok\":false,\"error\":\"Site not authorized for https://j2me-studio.local. Enable site permission or pass token.\"}".getBytes(StandardCharsets.UTF_8);
			return buildCorsResponse(401, "Unauthorized", "application/json", err);
		}

		String cmdPath = path.startsWith("/api/") ? path.substring(4) : (path.equals("/api") ? "/status" : path);
		JSONObject queryJson = new JSONObject();
		try {
			for (String paramName : uri.getQueryParameterNames()) {
				if (!"token".equals(paramName)) {
					queryJson.put(paramName, uri.getQueryParameter(paramName));
				}
			}
		} catch (Exception ignored) {
		}
		StudioBridgeServer.ensureStarted(this);
		String jsonOut = StudioBridgeServer.getInstance(this).executeCommand(cmdPath, queryJson.toString(), true, session.agentId);
		int code = jsonOut.contains("\"ok\":false") ? 400 : 200;
		String reason = code == 200 ? "OK" : "Bad Request";
		return buildCorsResponse(code, reason, "application/json", jsonOut.getBytes(StandardCharsets.UTF_8));
	}

	private WebResourceResponse buildCorsResponse(int statusCode, String reason, String mimeType, byte[] data) {
		Map<String, String> headers = new HashMap<>();
		headers.put("Access-Control-Allow-Origin", "*");
		headers.put("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
		headers.put("Access-Control-Allow-Headers", "Content-Type, X-Studio-Token, Authorization");
		headers.put("Cache-Control", "no-store");
		return new WebResourceResponse(
				mimeType,
				"UTF-8",
				statusCode,
				reason,
				headers,
				new ByteArrayInputStream(data));
	}

	private void setupControls() {
		findViewById(R.id.btn_web_back).setOnClickListener(v -> {
			WebView active = getFocusedWebView();
			if (active != null && active.canGoBack()) {
				active.goBack();
			} else {
				finish();
			}
		});

		findViewById(R.id.btn_web_reload).setOnClickListener(v -> {
			WebView active = getFocusedWebView();
			if (active != null) {
				active.reload();
			}
		});

		etUrl.setOnEditorActionListener((v, actionId, event) -> {
			if (actionId == EditorInfo.IME_ACTION_GO
					|| (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
				loadNormalizedUrl(etUrl.getText().toString());
				return true;
			}
			return false;
		});

		btnSiteAuth.setOnClickListener(v -> {
			TabSession focused = getFocusedTab();
			String url = focused != null ? focused.webView.getUrl() : "";
			if (TextUtils.isEmpty(url)) {
				return;
			}
			boolean nowAllowed = StudioPreferences.toggleHostAllowed(this, url);
			refreshUiState();
			if (nowAllowed) {
				injectHelperIfAuthorized(focused, url);
				Toast.makeText(this, R.string.studio_site_unlocked_toast, Toast.LENGTH_SHORT).show();
			} else {
				Toast.makeText(this, R.string.studio_site_locked_toast, Toast.LENGTH_SHORT).show();
			}
		});

		findViewById(R.id.btn_studio_panel).setOnClickListener(v ->
				StudioControlDialog.show(this, this::refreshUiState, null, this::launchImportGocPicker));

		findViewById(R.id.btn_add_ai_tab).setOnClickListener(v -> {
			String prompt = StudioCoordinator.getInstance(this)
					.buildOnboardingPrompt(nextAgentIdPreview(), "worker", "Ho tro dong doi & kiem tra game");
			TabSession created = createAndAddTab(StudioPreferences.DEFAULT_PERCHANCE_URL, "worker", prompt, true);
			if (created != null) {
				appendChatBubble("Forge", getString(R.string.studio_spawned_peer, created.agentId), null);
			}
		});

		tvHudRam.setOnClickListener(v -> showSystemInfoPopup());
		btnHudGoal.setOnClickListener(v -> StudioTeamDialogs.showMissionBoardDialog(this, teamHostActions));
		btnHudTeam.setOnClickListener(v -> StudioTeamDialogs.showTeamAndLocksDialog(this, teamHostActions));
		btnHudNotices.setOnClickListener(v -> StudioTeamDialogs.showNoticesAndApprovalsDialog(this, teamHostActions));
		findViewById(R.id.btn_hud_blackout).setOnClickListener(v -> enterBlackout());
		findViewById(R.id.btn_hud_term).setOnClickListener(v ->
				startActivity(new android.content.Intent(this, ForgeTerminalActivity.class)));

		btnEmergencyStop.setOnClickListener(v -> {
			StudioBridgeServer server = StudioBridgeServer.getInstance(this);
			if (server.isEmergencyStopped()) {
				server.clearEmergencyStop();
				if (StudioPreferences.isBgServiceEnabled(this)) {
					StudioBackgroundService.startIfEnabled(this);
				}
				Toast.makeText(this, R.string.studio_resumed_toast, Toast.LENGTH_SHORT).show();
			} else {
				server.triggerEmergencyStop();
				Toast.makeText(this, R.string.studio_stopped_toast, Toast.LENGTH_SHORT).show();
			}
			refreshUiState();
		});

		findViewById(R.id.btn_home_perchance).setOnClickListener(v ->
				loadNormalizedUrl(StudioPreferences.DEFAULT_PERCHANCE_URL));

		findViewById(R.id.btn_grab_image).setOnClickListener(v -> grabImagesFromPage());
		findViewById(R.id.btn_grab_text).setOnClickListener(v -> grabTextFromPage());

		findViewById(R.id.btn_copy_token).setOnClickListener(v -> {
			int port = StudioBridgeServer.ensureStarted(this);
			String pack = StudioPreferences.buildConnectionPack(this, port);
			ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
			if (cm != null) {
				cm.setPrimaryClip(ClipData.newPlainText("J2ME Forge Bridge Pack", pack));
				Toast.makeText(this, R.string.studio_copied_pack, Toast.LENGTH_LONG).show();
			}
		});

		btnSwitchGame.setOnClickListener(v -> switchBackToGame());

		setupChatDrawer();
	}

	private void setupBlackoutCurtain() {
		layoutBlackoutCurtain.setOnClickListener(v -> {
			long now = System.currentTimeMillis();
			if (now - lastBlackoutTapMs > 650L) {
				blackoutTapCount = 1;
			} else {
				blackoutTapCount++;
			}
			lastBlackoutTapMs = now;
			if (blackoutTapCount >= 3) {
				exitBlackout();
			} else {
				tvBlackoutStatus.setText(getString(R.string.studio_blackout_tap_more, 3 - blackoutTapCount));
			}
		});
	}

	private void enterBlackout() {
		blackoutActive = true;
		blackoutTapCount = 0;
		hideSoftKeyboard();
		layoutBlackoutCurtain.setVisibility(View.VISIBLE);
		layoutBlackoutCurtain.bringToFront();

		WindowManager.LayoutParams lp = getWindow().getAttributes();
		lp.screenBrightness = 0.01f;
		getWindow().setAttributes(lp);
		getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

		StudioBackgroundService.startIfEnabled(this);
		updateBlackoutStatusText();
	}

	private void exitBlackout() {
		blackoutActive = false;
		blackoutTapCount = 0;
		layoutBlackoutCurtain.setVisibility(View.GONE);

		WindowManager.LayoutParams lp = getWindow().getAttributes();
		lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
		getWindow().setAttributes(lp);
		getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
		refreshUiState();
	}

	private void updateBlackoutStatusText() {
		if (!blackoutActive || tvBlackoutStatus == null) {
			return;
		}
		String ctrl = StudioCoordinator.getInstance(this).getControllerOwner();
		tvBlackoutStatus.setText(getString(R.string.studio_blackout_status_format,
				tabs.size(), ctrl.isEmpty() ? "—" : ctrl));
	}

	private void showSystemInfoPopup() {
		bgExecutor.execute(() -> {
			JSONObject sys = StudioSystemMonitor.snapshot(this);
			runOnUiThread(() -> {
				String msg = String.format(Locale.US,
						"RAM may: %d%% (%d / %d MB)\nApp PSS: %d MB | Java Heap: %d / %d MB\nCPU: %d%% | Trong bo nho: %d MB\nStudio da dung: %d MB / %d MB (Toi da 2 GB)\nChay ngam Service: %s",
						sys.optInt("ramUsedPercent"), sys.optLong("ramTotalMb") - sys.optLong("ramAvailMb"), sys.optLong("ramTotalMb"),
						sys.optLong("appPssMb"), sys.optLong("heapUsedMb"), sys.optLong("heapMaxMb"),
						sys.optInt("cpuPercent"), sys.optLong("diskFreeMb"),
						sys.optLong("studioUsedMb"), sys.optLong("studioQuotaMb"),
						sys.optBoolean("bgServiceActive") ? "DANG BAT" : "TAT");
				new AlertDialog.Builder(this)
						.setTitle(R.string.studio_sysinfo_title)
						.setMessage(msg)
						.setPositiveButton(R.string.close, null)
						.show();
			});
		});
	}

	private void setupChatDrawer() {
		btnToggleChat.setOnClickListener(v -> setChatDrawerVisible(layoutChatDrawer.getVisibility() != View.VISIBLE));
		findViewById(R.id.btn_chat_hide).setOnClickListener(v -> setChatDrawerVisible(false));

		btnChatAutoPilot.setOnClickListener(v -> {
			boolean next = !StudioPreferences.isAutoPilotEnabled(this);
			StudioPreferences.setAutoPilotEnabled(this, next);
			if (next) {
				ensureFocusedSiteUnlocked();
			}
			refreshUiState();
		});

		findViewById(R.id.btn_chat_prime).setOnClickListener(v -> primeFocusedAi());
		findViewById(R.id.btn_chat_shot).setOnClickListener(v -> runChatSlashCommand("/shot"));
		findViewById(R.id.btn_chat_pad).setOnClickListener(v ->
				layoutMiniPad.setVisibility(layoutMiniPad.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));

		findViewById(R.id.btn_chat_template).setOnClickListener(v -> {
			int port = StudioBridgeServer.ensureStarted(this);
			String tpl = StudioPreferences.buildPerchanceGeneratorTemplate(this, port);
			ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
			if (cm != null) {
				cm.setPrimaryClip(ClipData.newPlainText("J2ME Forge Perchance Template", tpl));
			}
			appendChatBubble("Forge", getString(R.string.studio_copied_template), null);
			Toast.makeText(this, R.string.studio_copied_template, Toast.LENGTH_LONG).show();
		});

		findViewById(R.id.btn_pad_left).setOnClickListener(v -> runKeyQuick("LEFT"));
		findViewById(R.id.btn_pad_up).setOnClickListener(v -> runKeyQuick("UP"));
		findViewById(R.id.btn_pad_down).setOnClickListener(v -> runKeyQuick("DOWN"));
		findViewById(R.id.btn_pad_right).setOnClickListener(v -> runKeyQuick("RIGHT"));
		findViewById(R.id.btn_pad_fire).setOnClickListener(v -> runKeyQuick("FIRE"));
		findViewById(R.id.btn_pad_soft_l).setOnClickListener(v -> runKeyQuick("SOFT_LEFT"));
		findViewById(R.id.btn_pad_soft_r).setOnClickListener(v -> runKeyQuick("SOFT_RIGHT"));
		findViewById(R.id.btn_pad_restart).setOnClickListener(v -> runChatSlashCommand("/restart"));

		findViewById(R.id.btn_chat_send).setOnClickListener(v -> handleChatSubmit());
		etChatInput.setOnClickListener(v -> showSoftKeyboard(etChatInput));
		etChatInput.setOnEditorActionListener((v, actionId, event) -> {
			if (actionId == EditorInfo.IME_ACTION_SEND
					|| (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
				handleChatSubmit();
				return true;
			}
			return false;
		});
	}

	private void setChatDrawerVisible(boolean visible) {
		layoutChatDrawer.setVisibility(visible ? View.VISIBLE : View.GONE);
		if (!visible) {
			hideSoftKeyboard();
		}
		refreshUiState();
	}

	private void showSoftKeyboard(View target) {
		if (target == null) {
			return;
		}
		target.requestFocus();
		target.post(() -> {
			InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
			if (imm != null) {
				imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT);
			}
		});
	}

	private void hideSoftKeyboard() {
		View focused = getCurrentFocus();
		if (focused != null) {
			InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
			if (imm != null) {
				imm.hideSoftInputFromWindow(focused.getWindowToken(), 0);
			}
			focused.clearFocus();
		}
	}

	private void ensureFocusedSiteUnlocked() {
		TabSession focused = getFocusedTab();
		if (focused == null) {
			return;
		}
		String url = focused.webView.getUrl();
		if (!TextUtils.isEmpty(url) && !StudioPreferences.isUrlAllowed(this, url)) {
			StudioPreferences.toggleHostAllowed(this, url);
		}
		injectHelperIfAuthorized(focused, url);
	}

	private void primeFocusedAi() {
		TabSession focused = getFocusedTab();
		if (focused == null) {
			return;
		}
		ensureFocusedSiteUnlocked();
		refreshUiState();
		int port = StudioBridgeServer.ensureStarted(this);
		String prompt = StudioPreferences.buildPerchancePrompt(this, port, focused.agentId);
		sendTextIntoTab(focused, prompt, true, null);
	}

	private void handleChatSubmit() {
		String text = etChatInput.getText().toString().trim();
		if (text.isEmpty()) {
			return;
		}
		etChatInput.setText("");
		if (text.startsWith("/")) {
			runChatSlashCommand(text);
		} else {
			TabSession focused = getFocusedTab();
			appendChatBubble("Bạn -> " + (focused != null ? focused.agentId : "AI"), text, null);
			ensureFocusedSiteUnlocked();
			refreshUiState();
			if (focused != null) {
				sendTextIntoTab(focused, text, false, null);
			}
		}
	}

	private interface DeliveryCallback {
		void onResult(boolean sent);
	}

	private void sendTextIntoTab(TabSession session, String text, boolean isPrime, @Nullable DeliveryCallback cb) {
		if (session == null || session.webView == null) {
			if (cb != null) cb.onResult(false);
			return;
		}
		String js = StudioAutoPilotScript.buildSendToPageJs(text);
		session.webView.evaluateJavascript(js, raw -> {
			String decoded = decodeJsStringResult(raw);
			boolean sent = false;
			try {
				sent = new JSONObject(decoded).optBoolean("ok", false);
			} catch (Exception ignored) {
			}
			if (sent) {
				if (isPrime) {
					appendChatBubble("Forge", getString(R.string.studio_prime_sent) + " (" + session.agentId + ")", null);
				}
			} else if (isPrime || cb == null) {
				ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
				if (cm != null) {
					cm.setPrimaryClip(ClipData.newPlainText("Perchance Prompt", text));
				}
				appendChatBubble("Forge", getString(R.string.studio_prime_copied_fallback), null);
			}
			if (cb != null) {
				cb.onResult(sent);
			}
		});
	}

	private void runKeyQuick(String keyName) {
		runBridgeAsync("key:" + keyName, "{\"key\":\"" + keyName + "\"}", "key");
	}

	private void runChatSlashCommand(String rawCmd) {
		String trimmed = rawCmd.trim();
		appendChatBubble("Lệnh", trimmed, null);
		String[] parts = trimmed.split("\\s+", 3);
		String head = parts[0].toLowerCase(Locale.US);
		String arg1 = parts.length > 1 ? parts[1] : "";
		String arg2 = parts.length > 2 ? parts[2] : "";
		switch (head) {
			case "/ping":
				runBridgeAsync("ping", "{}", "ping");
				break;
			case "/sys":
			case "/system":
				runBridgeAsync("system_info", "{}", "system_info");
				break;
			case "/help":
				runBridgeAsync("help", "{\"topic\":" + JSONObject.quote(arg1) + "}", "help");
				break;
			case "/roster":
			case "/team":
				runBridgeAsync("roster", "{}", "roster");
				break;
			case "/goal":
				runBridgeAsync("goal", "{}", "goal");
				break;
			case "/waketest":
				runWakeSelfTest();
				break;
			case "/shot":
			case "/screenshot":
				runBridgeAsync("screenshot", "{}", "screenshot");
				break;
			case "/key":
				if (arg1.isEmpty()) {
					appendChatBubble("Forge", "Dùng: /key UP|DOWN|LEFT|RIGHT|FIRE|L|R|0..9", null);
				} else {
					runBridgeAsync("key", "{\"key\":" + JSONObject.quote(arg1) + "}", "key:" + arg1);
				}
				break;
			case "/tap":
			case "/touch":
				try {
					double rx = arg1.isEmpty() ? 0.5 : Double.parseDouble(arg1);
					double ry = arg2.isEmpty() ? 0.5 : Double.parseDouble(arg2);
					runBridgeAsync("touch", "{\"rx\":" + rx + ",\"ry\":" + ry + "}", "touch");
				} catch (Exception e) {
					appendChatBubble("Forge", "Dùng: /tap 0.5 0.5", null);
				}
				break;
			case "/ram":
				runBridgeAsync("ram_scan", "{\"query\":" + JSONObject.quote(arg1) + ",\"maxResults\":25}", "ram_scan");
				break;
			case "/apps":
				runBridgeAsync("apps", "{}", "apps");
				break;
			case "/files":
				runBridgeAsync("files_list", "{\"path\":" + JSONObject.quote(arg1) + "}", "files_list");
				break;
			case "/cache":
				runBridgeAsync("cache_clear", "{}", "cache_clear");
				break;
			case "/sync":
				runBridgeAsync("sync_save", "{}", "sync_save");
				break;
			case "/redex":
				runBridgeAsync("redex", arg1.isEmpty() ? "{}" : "{\"appDirName\":" + JSONObject.quote(arg1) + "}", "redex");
				break;
			case "/schema":
				runBridgeAsync("schema", "{}", "schema");
				break;
			case "/restart":
				runBridgeAsync("restart", "{}", "restart");
				break;
			case "/logs":
				runBridgeAsync("logs", arg1.isEmpty() ? "{\"lines\":80}" : "{\"lines\":" + parseIntSafe(arg1, 80) + "}", "logs");
				break;
			case "/stop":
				runBridgeAsync("stop", "{}", "stop");
				break;
			default:
				appendChatBubble("Forge",
						"Lệnh nhanh: /ping, /sys, /help, /roster, /goal, /waketest, /shot, /logs, /key FIRE, /tap 0.5 0.5, /ram 100, /apps, /files, /redex, /cache, /sync, /restart, /stop",
						null);
				break;
		}
	}

	private static int parseIntSafe(String raw, int fallback) {
		try {
			return Integer.parseInt(raw.trim());
		} catch (Exception e) {
			return fallback;
		}
	}

	private void runBridgeAsync(String autoCmd, String argsJson, String label) {
		bgExecutor.execute(() -> {
			String cmdName = autoCmd.startsWith("key:") ? "key" : autoCmd;
			String res = StudioBridgeServer.getInstance(this).executeAutoPilotCommand(cmdName, argsJson, "local");
			runOnUiThread(() -> appendCommandResultToChat(label, res));
		});
	}

	private void appendCommandResultToChat(String label, String resultJson) {
		Bitmap thumb = null;
		String summary = resultJson;
		try {
			JSONObject obj = new JSONObject(resultJson);
			String b64 = obj.optString("base64", "");
			if (!b64.isEmpty()) {
				byte[] raw = Base64.decode(b64, Base64.DEFAULT);
				thumb = BitmapFactory.decodeByteArray(raw, 0, raw.length);
				obj.remove("base64");
			}
			summary = obj.toString(2);
			if (summary.length() > 900) {
				summary = summary.substring(0, 900) + "…";
			}
		} catch (Exception ignored) {
		}
		appendChatBubble("Bridge [" + label + "]", summary, thumb);
	}

	private void appendChatBubble(String sender, String message, @Nullable Bitmap image) {
		if (llChatMessages == null) {
			return;
		}
		LinearLayout card = new LinearLayout(this);
		card.setOrientation(LinearLayout.VERTICAL);
		card.setBackgroundColor(0xFF1E222D);
		float d = getResources().getDisplayMetrics().density;
		int pad = (int) (8 * d);
		card.setPadding(pad, (int) (6 * d), pad, (int) (6 * d));
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
				LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
		lp.bottomMargin = (int) (6 * d);
		card.setLayoutParams(lp);

		TextView tvHead = new TextView(this);
		tvHead.setText(sender);
		tvHead.setTextColor(0xFF80CBC4);
		tvHead.setTextSize(11);
		card.addView(tvHead);

		if (message != null && !message.isEmpty()) {
			TextView tvBody = new TextView(this);
			tvBody.setText(message);
			tvBody.setTextColor(0xFFECEFF1);
			tvBody.setTextSize(12);
			tvBody.setTextIsSelectable(true);
			card.addView(tvBody);
		}

		if (image != null) {
			ImageView iv = new ImageView(this);
			iv.setImageBitmap(image);
			iv.setAdjustViewBounds(true);
			LinearLayout.LayoutParams imgLp = new LinearLayout.LayoutParams(
					LinearLayout.LayoutParams.WRAP_CONTENT, (int) (140 * d));
			imgLp.topMargin = (int) (4 * d);
			iv.setLayoutParams(imgLp);
			card.addView(iv);
		}

		llChatMessages.addView(card);
		while (llChatMessages.getChildCount() > 35) {
			llChatMessages.removeViewAt(0);
		}
		if (svChatMessages != null) {
			svChatMessages.post(() -> svChatMessages.fullScroll(View.FOCUS_DOWN));
		}
	}

	private void onTabUrlChanged(TabSession session, String url) {
		if (TextUtils.isEmpty(url)) {
			return;
		}
		session.currentUrl = url;
		session.jsBridge.setCurrentUrl(url);
		StudioCoordinator.getInstance(this).registerAgent(session.agentId, session.role, url);
		if (session.agentId.equals(userFocusedTabId)) {
			if (!etUrl.hasFocus()) {
				etUrl.setText(url);
			}
			if (url.startsWith("http://") || url.startsWith("https://")) {
				StudioPreferences.setLastBrowserUrl(this, url);
			}
			refreshUiState();
		}
	}

	private void refreshUiState() {
		vn2SyncHeader();
		TabSession focused = getFocusedTab();
		String url = focused != null ? focused.webView.getUrl() : "";
		boolean siteAllowed = StudioPreferences.isBridgeEnabled(this) && StudioPreferences.isUrlAllowed(this, url);
		btnSiteAuth.setText(siteAllowed ? R.string.studio_site_unlocked : R.string.studio_site_locked);
		btnSiteAuth.setBackgroundColor(siteAllowed ? 0xFF00796B : 0xFF455A64);

		boolean stopped = StudioBridgeServer.getInstance(this).isEmergencyStopped();
		btnEmergencyStop.setText(stopped ? R.string.studio_resume_short : R.string.studio_stop_short);
		btnEmergencyStop.setBackgroundColor(stopped ? 0xFF2E7D32 : 0xFFD32F2F);

		boolean hasActiveGame = hasRunningMidlet();
		btnSwitchGame.setText(hasActiveGame ? R.string.studio_back_to_game : R.string.studio_back_to_apps);

		if (btnChatAutoPilot != null) {
			boolean ap = StudioPreferences.isAutoPilotEnabled(this);
			btnChatAutoPilot.setText(ap ? R.string.studio_autopilot_on : R.string.studio_autopilot_off);
			btnChatAutoPilot.setBackgroundColor(ap ? 0xFF2E7D32 : 0xFF546E7A);
		}
		if (btnToggleChat != null && layoutChatDrawer != null) {
			boolean open = layoutChatDrawer.getVisibility() == View.VISIBLE;
			btnToggleChat.setText(open ? getString(R.string.studio_chat_btn) + " ▾" : getString(R.string.studio_chat_btn) + " ▴");
		}
		rebuildTabChips();
		refreshHudBadges();
	}

	private void refreshHudBadges() {
		StudioCoordinator coord = StudioCoordinator.getInstance(this);
		int pending = coord.getPendingApprovals().size();
		if (btnHudNotices != null) {
			if (pending > 0) {
				btnHudNotices.setText(getString(R.string.studio_hud_notices_badge, pending));
				btnHudNotices.setBackgroundColor(0xFFE65100);
			} else {
				btnHudNotices.setText(R.string.studio_hud_notices);
				btnHudNotices.setBackgroundColor(0xFF455A64);
			}
		}
		if (btnHudTeam != null) {
			String ctrl = coord.getControllerOwner();
			btnHudTeam.setText(ctrl.isEmpty()
					? getString(R.string.studio_hud_team)
					: (tabs.size() + " AI:" + ctrl));
		}
		bgExecutor.execute(() -> {
			JSONObject sys = StudioSystemMonitor.snapshot(this);
			int ramPct = sys.optInt("ramUsedPercent", 0);
			boolean hot = sys.optBoolean("ramOver80", false);
			boolean warm = sys.optBoolean("ramOver70", false);
			mainHandler.post(() -> {
				if (tvHudRam != null && !isFinishing() && !isDestroyed()) {
					tvHudRam.setText("RAM " + ramPct + "%");
					tvHudRam.setBackgroundColor(hot ? 0xFFC62828 : (warm ? 0xFFEF6C00 : 0xFF263238));
				}
				updateBlackoutStatusText();
			});
		});
	}

	private void injectHelperIfAuthorized(@Nullable TabSession session, String url) {
		if (session == null || session.webView == null
				|| !StudioPreferences.isBridgeEnabled(this)
				|| !StudioPreferences.isUrlAllowed(this, url)) {
			return;
		}
		int port = StudioBridgeServer.ensureStarted(this);
		String token = StudioPreferences.getOrCreateToken(this);
		session.webView.evaluateJavascript(StudioAutoPilotScript.buildAttachJs(port, token, session.agentId), null);
	}

	private boolean hasRunningMidlet() {
		return StageManager.getActiveMidletStateFile(this).exists();
	}

	private void switchBackToGame() {
		File stateFile = StageManager.getActiveMidletStateFile(this);
		if (stateFile.exists()) {
			try {
				JSONObject state = new JSONObject(FileUtils.getText(stateFile.getAbsolutePath()));
				String runtimePath = state.optString("internalAppPath", "");
				String externalPath = state.optString("externalAppPath", runtimePath);
				String appName = state.optString("appName", "");
				if (!runtimePath.isEmpty()) {
					Intent intent = new Intent(Intent.ACTION_DEFAULT, Uri.parse(runtimePath), this, MicroActivity.class);
					intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
					intent.putExtra(Constants.KEY_MIDLET_NAME, appName);
					intent.putExtra(Constants.KEY_EXTERNAL_APP_PATH, externalPath);
					intent.putExtra(Constants.EXTRA_STAY_IN_BROWSER, false);
					intent.putExtra(Constants.EXTRA_VN_FORGE_MODE, true);
					intent.putExtra(Constants.EXTRA_VN_TAB, 1);
					startActivity(intent);
					return;
				}
			} catch (Exception e) {
				Log.w(TAG, "switchBackToGame error", e);
			}
		}
		Intent home = new Intent(this, MainActivity.class);
		home.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
		startActivity(home);
	}

	private String normalizeUrl(String input) {
		String raw = input == null ? "" : input.trim();
		if (raw.isEmpty()) {
			raw = StudioPreferences.DEFAULT_PERCHANCE_URL;
		}
		if (!raw.startsWith("http://") && !raw.startsWith("https://") && !raw.startsWith("about:")) {
			if (raw.contains(".") && !raw.contains(" ")) {
				raw = "https://" + raw;
			} else {
				raw = "https://perchance.org/" + Uri.encode(raw);
			}
		}
		return raw;
	}

	private void loadNormalizedUrl(String input) {
		String raw = normalizeUrl(input);
		etUrl.setText(raw);
		WebView active = getFocusedWebView();
		if (active != null) {
			active.loadUrl(raw);
		}
	}

	// --- Coordinator & UI Action Integration ---
	private void runWakeSelfTest() {
		runOnUiThread(() -> {
			StudioCoordinator coord = StudioCoordinator.getInstance(this);
			TabSession target = null;
			for (TabSession s : tabs.values()) {
				if (!s.agentId.equals(userFocusedTabId)) {
					target = s;
					break;
				}
			}
			if (target == null && tabs.size() >= 2) {
				for (TabSession s : tabs.values()) {
					target = s;
				}
			}
			if (target == null) {
				String nextId = nextAgentIdPreview();
				String wakeMsg = coord.buildWakeMessage(nextId, "Thu nghiem tu mo tab & goi dong doi day");
				target = createAndAddTab(StudioPreferences.DEFAULT_PERCHANCE_URL, "backup", wakeMsg, false);
				if (target != null) {
					coord.addNotice("DONE", "Da mo tab " + target.agentId + " va gui tin hieu danh thuc (giu nguyen goc nhin).");
					appendChatBubble("Forge", getString(R.string.studio_wake_test_ran, target.agentId), null);
				}
			} else {
				final TabSession sendTarget = target;
				String wakeMsg = coord.buildWakeMessage(sendTarget.agentId, "Thu nghiem goi dong doi day");
				sendTextIntoTab(sendTarget, wakeMsg, false, ok -> {
					if (!ok) {
						sendTarget.pendingPrompt = wakeMsg;
					}
				});
				coord.addNotice("DONE", "Da gui tin hieu danh thuc sang tab " + sendTarget.agentId);
				appendChatBubble("Forge", getString(R.string.studio_wake_test_ran, sendTarget.agentId), null);
			}
			refreshUiState();
		});
	}

	@Override
	public void onWakeAgentRequested(String targetAgentId, String message, String reason) {
		runOnUiThread(() -> {
			TabSession target = tabs.get(targetAgentId);
			if (target != null) {
				sendTextIntoTab(target, message, false, ok -> {
					if (!ok) {
						target.pendingPrompt = message;
					}
				});
				appendChatBubble("Wake -> " + targetAgentId, reason, null);
			}
		});
	}

	@Override
	public void onSpawnPeerRequested(String reason, String suggestedRole, String initialTask) {
		runOnUiThread(() -> {
			if (tabs.size() >= StudioPreferences.getMaxAiTabs(this)) {
				return;
			}
			String nextId = nextAgentIdPreview();
			String prompt = StudioCoordinator.getInstance(this)
					.buildOnboardingPrompt(nextId, suggestedRole, initialTask);
			TabSession created = createAndAddTab(StudioPreferences.DEFAULT_PERCHANCE_URL, suggestedRole, prompt, false);
			if (created != null) {
				StudioCoordinator.getInstance(this).addNotice("DONE",
						"Tu dong mo tab " + created.agentId + " (" + reason + ")");
				appendChatBubble("Auto-Spawn", created.agentId + ": " + reason, null);
			}
		});
	}

	@Override
	public void onTellAgentRequested(String fromAgentId, String toAgentId, String message) {
		runOnUiThread(() -> {
			TabSession target = tabs.get(toAgentId);
			if (target != null) {
				String formatted = "[" + fromAgentId + " -> " + toAgentId + "] " + message;
				sendTextIntoTab(target, formatted, false, null);
				appendChatBubble(fromAgentId + " -> " + toAgentId, message, null);
			}
		});
	}

	@Override
	public void onTrimExcessTabsRequested(int minKeepCount) {
		runOnUiThread(() -> {
			int keep = Math.max(StudioCoordinator.MIN_LIVE_AGENTS, minKeepCount);
			String ctrl = StudioCoordinator.getInstance(this).getControllerOwner();
			while (tabs.size() > keep) {
				String victim = null;
				for (TabSession s : tabs.values()) {
					if (!s.agentId.equals(userFocusedTabId) && !s.agentId.equals(ctrl)) {
						victim = s.agentId;
						break;
					}
				}
				if (victim == null) {
					for (TabSession s : tabs.values()) {
						if (!s.agentId.equals(userFocusedTabId)) {
							victim = s.agentId;
							break;
						}
					}
				}
				if (victim == null) {
					break;
				}
				closeTab(victim);
			}
		});
	}

	@Override
	public void onTeamMessagePosted(JSONObject message, boolean deliverToChat) {
		runOnUiThread(() -> {
			if (message == null || isFinishing() || isDestroyed()) {
				return;
			}
			String from = message.optString("from", "");
			String to = message.optString("to", "all");
			String channel = message.optString("channel", "team");
			String text = message.optString("text", "");
			boolean isBroadcast = to.isEmpty() || "all".equalsIgnoreCase(to) || "*".equals(to);
			String js = StudioAutoPilotScript.buildDispatchTeamMessageJs(message);
			String formatted = "[TEAM " + from + " -> " + to + " (" + channel + ")] " + text;

			for (TabSession s : tabs.values()) {
				if (isBroadcast || s.agentId.equals(to) || s.agentId.equals(from)) {
					s.webView.evaluateJavascript(js, null);
				}
				if (deliverToChat && !s.agentId.equals(from) && (isBroadcast || s.agentId.equals(to))) {
					sendTextIntoTab(s, formatted, false, null);
				}
			}
			appendChatBubble("Team [" + from + " -> " + to + "]", "(" + channel + ") " + text, null);
		});
	}

	@Override
	public void onGoalDirectivePushRequested(String targetMode, String directiveText) {
		runOnUiThread(() -> {
			if (TextUtils.isEmpty(directiveText) || tabs.isEmpty() || isFinishing() || isDestroyed()) {
				return;
			}
			List<TabSession> targets = new ArrayList<>();
			if ("all_live".equalsIgnoreCase(targetMode)) {
				targets.addAll(tabs.values());
			} else if ("focused".equalsIgnoreCase(targetMode)) {
				TabSession focused = getFocusedTab();
				if (focused != null) {
					targets.add(focused);
				}
			} else {
				String ctrl = StudioCoordinator.getInstance(this).getControllerOwner();
				TabSession t = !ctrl.isEmpty() ? tabs.get(ctrl) : null;
				if (t == null) {
					t = getFocusedTab();
				}
				if (t != null) {
					targets.add(t);
				}
			}
			for (TabSession t : targets) {
				if (t != null) {
					sendTextIntoTab(t, directiveText, false, null);
				}
			}
			String preview = directiveText.length() > 140 ? directiveText.substring(0, 140) + "..." : directiveText;
			appendChatBubble("Chi thi [" + targetMode + "]", preview, null);
		});
	}

	@Override
	public void onStateUpdated() {
		mainHandler.post(this::refreshUiState);
	}

	private JSONObject handleBridgeUiAction(String actionId, JSONObject args, String callerAgentId) {
		JSONObject res = new JSONObject();
		try {
			final Object lock = new Object();
			final JSONObject[] holder = new JSONObject[1];

			runOnUiThread(() -> {
				try {
					JSONObject out = new JSONObject();
					out.put("ok", true);
					out.put("actionId", actionId);
					switch (actionId) {
						case "team.spawn": {
							String url = args.optString("url", StudioPreferences.DEFAULT_PERCHANCE_URL);
							String role = args.optString("role", "worker");
							String task = args.optString("task", "Ho tro & theo doi muc tieu chung");
							String nextId = nextAgentIdPreview();
							String prompt = StudioCoordinator.getInstance(this).buildOnboardingPrompt(nextId, role, task);
							TabSession spawned = createAndAddTab(url, role, prompt, false);
							if (spawned == null) {
								out.put("ok", false);
								out.put("error", "Max AI tabs limit reached");
							} else {
								out.put("agentId", spawned.agentId);
								out.put("url", spawned.currentUrl);
								out.put("userFocusedTabId", userFocusedTabId);
							}
							break;
						}
						case "team.tell": {
							String toId = args.optString("toAgentId", "").trim();
							String msg = args.optString("message", "");
							if (toId.isEmpty() || !tabs.containsKey(toId)) {
								out.put("ok", false);
								out.put("error", "Target tab not found: " + toId);
							} else {
								String line = "[" + callerAgentId + " -> " + toId + "] " + msg;
								TabSession target = tabs.get(toId);
								sendTextIntoTab(target, line, false, null);
								appendChatBubble(callerAgentId + " -> " + toId, msg, null);
								out.put("toAgentId", toId);
								out.put("sent", true);
							}
							break;
						}
						case "schedule.wake_test":
							runWakeSelfTest();
							out.put("message", "Wake self-test dispatched without switching user viewport");
							break;
						case "chat.toggle":
							setChatDrawerVisible(layoutChatDrawer.getVisibility() != View.VISIBLE);
							break;
						case "chat.prime":
							primeFocusedAi();
							break;
						case "ui.goal":
						case "ui.directive":
							StudioTeamDialogs.showMissionBoardDialog(this, teamHostActions);
							break;
						case "ui.team":
							StudioTeamDialogs.showTeamAndLocksDialog(this, teamHostActions);
							break;
						case "ui.team_chat":
							StudioTeamDialogs.showTeamMessagesDialog(this, teamHostActions);
							break;
						case "ui.notices":
							StudioTeamDialogs.showNoticesAndApprovalsDialog(this, teamHostActions);
							break;
						case "ui.control":
							StudioControlDialog.show(this, this::refreshUiState, null, this::launchImportGocPicker);
							break;
						case "ui.blackout":
							enterBlackout();
							break;
						case "ui.grab_image":
							grabImagesFromPage();
							break;
						case "ui.grab_text":
							grabTextFromPage();
							break;
						case "ui.stop_all":
							StudioBridgeServer.getInstance(this).triggerEmergencyStop();
							refreshUiState();
							break;
						default:
							out.put("ok", false);
							out.put("error", "Unsupported uiAction: " + actionId);
							break;
					}
					holder[0] = out;
				} catch (Exception e) {
					holder[0] = makeError(e.getMessage());
				} finally {
					synchronized (lock) {
						lock.notifyAll();
					}
				}
			});

			synchronized (lock) {
				long deadline = System.currentTimeMillis() + 3000L;
				while (holder[0] == null && System.currentTimeMillis() < deadline) {
					lock.wait(500L);
				}
			}
			return holder[0] != null ? holder[0] : makeError("UI thread timeout for " + actionId);
		} catch (Exception e) {
			return makeError(e.getMessage());
		}
	}

	private static JSONObject makeError(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Error" : msg);
		} catch (Exception ignored) {
		}
		return o;
	}

	private void grabTextFromPage() {
		TabSession focused = getFocusedTab();
		if (focused == null) {
			return;
		}
		String js = "(function(){return window.getSelection ? String(window.getSelection().toString()||'') : '';})();";
		focused.webView.evaluateJavascript(js, value -> {
			String selected = decodeJsStringResult(value);
			if (TextUtils.isEmpty(selected)) {
				ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
				if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
					CharSequence clipText = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
					selected = clipText != null ? clipText.toString() : "";
				}
			}
			if (TextUtils.isEmpty(selected)) {
				Toast.makeText(this, R.string.studio_no_text_to_grab, Toast.LENGTH_SHORT).show();
				return;
			}
			final String finalText = selected;
			EditText nameInput = new EditText(this);
			String defName = "text_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".txt";
			nameInput.setText(defName);
			new AlertDialog.Builder(this)
					.setTitle(R.string.studio_save_text_title)
					.setMessage(finalText.length() > 260 ? finalText.substring(0, 260) + "…" : finalText)
					.setView(nameInput)
					.setPositiveButton(R.string.save, (d, w) -> {
						String outJson = focused.jsBridge.saveGrabbedText(finalText, nameInput.getText().toString());
						if (outJson.contains("\"ok\":false")) {
							Toast.makeText(this, outJson, Toast.LENGTH_LONG).show();
						}
					})
					.setNegativeButton(R.string.CANCEL_CMD, null)
					.show();
		});
	}

	private void grabImagesFromPage() {
		TabSession focused = getFocusedTab();
		if (focused == null) {
			return;
		}
		String js = "(function(){"
				+ "var list=[];"
				+ "function scanDoc(doc){try{"
				+ "doc.querySelectorAll('img').forEach(function(img){"
				+ "var w=img.naturalWidth||img.width||0,h=img.naturalHeight||img.height||0;"
				+ "if(w>=64&&h>=64&&img.src){"
				+ "var data='';"
				+ "try{if(img.src.indexOf('data:')===0){data=img.src;}else{"
				+ "var c=doc.createElement('canvas');c.width=w;c.height=h;"
				+ "c.getContext('2d').drawImage(img,0,0);data=c.toDataURL('image/png');}}catch(e){data='';}"
				+ "list.push({src:img.src,data:data,w:w,h:h,alt:img.alt||''});"
				+ "}});"
				+ "doc.querySelectorAll('canvas').forEach(function(c){"
				+ "if(c.width>=64&&c.height>=64){try{list.push({src:'',data:c.toDataURL('image/png'),w:c.width,h:c.height,alt:'canvas'});}catch(e){}}"
				+ "});"
				+ "}catch(e){}}"
				+ "scanDoc(document);"
				+ "document.querySelectorAll('iframe').forEach(function(f){try{if(f.contentDocument)scanDoc(f.contentDocument);}catch(e){}});"
				+ "return JSON.stringify(list.slice(0,20));"
				+ "})();";
		focused.webView.evaluateJavascript(js, value -> {
			String raw = decodeJsStringResult(value);
			try {
				JSONArray arr = new JSONArray(raw);
				if (arr.length() == 0) {
					Toast.makeText(this, R.string.studio_no_image_to_grab, Toast.LENGTH_SHORT).show();
					return;
				}
				List<JSONObject> items = new ArrayList<>();
				String[] labels = new String[arr.length()];
				for (int i = 0; i < arr.length(); i++) {
					JSONObject obj = arr.getJSONObject(i);
					items.add(obj);
					String alt = obj.optString("alt", "");
					labels[i] = "#" + (i + 1) + " (" + obj.optInt("w") + "x" + obj.optInt("h") + ")"
							+ (alt.isEmpty() ? "" : " " + alt);
				}
				if (items.size() == 1) {
					saveExtractedImage(focused, items.get(0));
				} else {
					new AlertDialog.Builder(this)
							.setTitle(R.string.studio_pick_image_title)
							.setItems(labels, (d, which) -> saveExtractedImage(focused, items.get(which)))
							.show();
				}
			} catch (Exception e) {
				Toast.makeText(this, R.string.studio_no_image_to_grab, Toast.LENGTH_SHORT).show();
			}
		});
	}

	private void saveExtractedImage(TabSession session, JSONObject imgObj) {
		String data = imgObj.optString("data", "");
		String src = imgObj.optString("src", "");
		if (!data.isEmpty()) {
			session.jsBridge.saveGrabbedImage(data, "");
			return;
		}
		if (src.startsWith("http://") || src.startsWith("https://")) {
			downloadToStudio(session, src, null, null, "image/png");
		} else {
			Toast.makeText(this, R.string.studio_no_image_to_grab, Toast.LENGTH_SHORT).show();
		}
	}

	private void registerMidletEventReceiver() {
		if (midletEventReceiverRegistered) {
			return;
		}
		IntentFilter filter = new IntentFilter(StudioRuntimeLog.ACTION_MIDLET_EVENT);
		ContextCompat.registerReceiver(this, midletEventReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
		midletEventReceiverRegistered = true;
	}

	private void handleMidletEvent(String eventJson) {
		refreshUiState();
		try {
			JSONObject ev = new JSONObject(eventJson);
			String state = ev.optString("state", "");
			String detail = ev.optString("detail", "");
			String error = ev.optString("error", "");
			String appDirName = ev.optString("appDirName", "");
			if (appDirName.isEmpty()) {
				appDirName = resolveActiveAppDirName();
			}
			if (!appDirName.isEmpty()) {
				if ("STARTED".equals(state) || "CANVAS_SHOWN".equals(state)) {
					StudioCompilerClient.getInstance(this).reportMidletHealthy(appDirName);
				} else if ("CRASHED".equals(state)) {
					StudioCompilerClient.getInstance(this).reportMidletCrash(appDirName, !error.isEmpty() ? error : detail);
				}
			}
			if ("STARTED".equals(state) || "CANVAS_SHOWN".equals(state)
					|| "CRASHED".equals(state) || "DESTROYED".equals(state)) {
				StringBuilder msg = new StringBuilder(state);
				if (!detail.isEmpty()) {
					msg.append(": ").append(detail);
				}
				if (!error.isEmpty()) {
					String clipped = error.length() > 300 ? error.substring(0, 300) + "..." : error;
					msg.append("\n").append(clipped);
				}
				appendChatBubble("Game Event", msg.toString(), null);
			}
			String js = "(function(){try{"
					+ "var d=" + ev.toString() + ";"
					+ "window.dispatchEvent(new CustomEvent('j2me-midlet-event',{detail:d}));"
					+ "document.querySelectorAll('iframe').forEach(function(f){try{if(f.contentWindow){f.contentWindow.dispatchEvent(new f.contentWindow.CustomEvent('j2me-midlet-event',{detail:d}));}}catch(e){}});"
					+ "}catch(e){}})();";
			for (TabSession s : tabs.values()) {
				s.webView.evaluateJavascript(js, null);
			}
		} catch (Exception e) {
			Log.w(TAG, "handleMidletEvent failed", e);
		}
	}

	private void downloadToStudio(TabSession session, String url, String userAgent, String contentDisposition, String mimetype) {
		if (url == null || url.trim().isEmpty()) {
			return;
		}
		String fileName = guessDownloadName(url, contentDisposition, mimetype);
		if (url.startsWith("blob:")) {
			Toast.makeText(this, getString(R.string.studio_downloading, fileName), Toast.LENGTH_SHORT).show();
			String js = "(function(){"
					+ "var u=" + JSONObject.quote(url) + ";"
					+ "var name=" + JSONObject.quote(fileName) + ";"
					+ "var mime=" + JSONObject.quote(mimetype == null ? "" : mimetype) + ";"
					+ "function saveBlob(b){"
					+ "  var r=new FileReader();"
					+ "  r.onloadend=function(){if(window.J2MEStudio&&r.result){window.J2MEStudio.saveDownloadedBlob(String(r.result), name, mime||(b&&b.type)||'');}};"
					+ "  r.readAsDataURL(b);"
					+ "}"
					+ "fetch(u).then(function(resp){if(!resp.ok)throw new Error('HTTP '+resp.status);return resp.blob();})"
					+ ".then(saveBlob)"
					+ ".catch(function(){"
					+ "  var frames=document.querySelectorAll('iframe');"
					+ "  for(var i=0;i<frames.length;i++){try{var fw=frames[i].contentWindow;if(fw&&fw.fetch){fw.fetch(u).then(function(r){return r.blob();}).then(saveBlob).catch(function(){});}}catch(e){}}"
					+ "});"
					+ "})();";
			session.webView.evaluateJavascript(js, null);
			return;
		}
		if (url.startsWith("data:")) {
			Toast.makeText(this, getString(R.string.studio_downloading, fileName), Toast.LENGTH_SHORT).show();
			bgExecutor.execute(() -> {
				String res = session.jsBridge.saveDownloadedBlob(url, fileName, mimetype);
				if (res.contains("\"ok\":false")) {
					runOnUiThread(() -> Toast.makeText(this, res, Toast.LENGTH_LONG).show());
				}
			});
			return;
		}

		boolean isJarOrJad = isArchiveFileName(fileName);
		File destDir = isJarOrJad
				? new File(Config.getDownloadsDir())
				: new File(Config.getStudioInboxDir(), "downloads");
		//noinspection ResultOfMethodCallIgnored
		destDir.mkdirs();
		File outFile = new File(destDir, fileName);
		final String referer = session.webView.getUrl();

		Toast.makeText(this, getString(R.string.studio_downloading, fileName), Toast.LENGTH_SHORT).show();
		bgExecutor.execute(() -> {
			String quotaErr = StudioSystemMonitor.checkWriteQuota(0);
			if (quotaErr != null) {
				runOnUiThread(() -> Toast.makeText(this, quotaErr, Toast.LENGTH_LONG).show());
				return;
			}
			HttpURLConnection conn = null;
			try {
				conn = (HttpURLConnection) new URL(url).openConnection();
				conn.setInstanceFollowRedirects(true);
				conn.setConnectTimeout(15000);
				conn.setReadTimeout(30000);
				if (userAgent != null) {
					conn.setRequestProperty("User-Agent", userAgent);
				}
				if (!TextUtils.isEmpty(referer)) {
					conn.setRequestProperty("Referer", referer);
				}
				String cookie = CookieManager.getInstance().getCookie(url);
				if (cookie != null) {
					conn.setRequestProperty("Cookie", cookie);
				}
				try (InputStream is = conn.getInputStream();
					 FileOutputStream fos = new FileOutputStream(outFile)) {
					byte[] buf = new byte[4096];
					int n;
					while ((n = is.read(buf)) > 0) {
						fos.write(buf, 0, n);
					}
				}
				StudioSystemMonitor.invalidateSizeCache();
				runOnUiThread(() -> handleSavedDownload(outFile.getAbsolutePath(), isJarOrJad));
			} catch (Exception e) {
				runOnUiThread(() ->
						Toast.makeText(this, getString(R.string.error) + ": " + e.getMessage(), Toast.LENGTH_LONG).show());
			} finally {
				if (conn != null) {
					conn.disconnect();
				}
			}
		});
	}

	private void handleSavedDownload(String savedPath, boolean isJarOrJad) {
		appendChatBubble("Download", getString(R.string.studio_saved_to, savedPath), null);
		if (isJarOrJad) {
			new AlertDialog.Builder(this)
					.setTitle(R.string.studio_install_downloaded_title)
					.setMessage(getString(R.string.studio_saved_to, savedPath))
					.setPositiveButton(R.string.install, (d, w) -> {
						Intent installIntent = new Intent(this, MainActivity.class);
						installIntent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
						installIntent.putExtra(Constants.EXTRA_INSTALL_PATH, savedPath);
						startActivity(installIntent);
					})
					.setNegativeButton(R.string.close, null)
					.show();
		} else {
			Toast.makeText(this, getString(R.string.studio_saved_to, savedPath), Toast.LENGTH_LONG).show();
		}
	}

	private static boolean isArchiveFileName(String fileName) {
		String lower = fileName == null ? "" : fileName.toLowerCase(Locale.US);
		return lower.endsWith(".jar") || lower.endsWith(".jad") || lower.endsWith(".kjx");
	}

	private static String guessDownloadName(String url, String contentDisposition, String mimetype) {
		if (url != null && url.startsWith("data:")) {
			String ext = "txt";
			int semi = url.indexOf(';');
			int comma = url.indexOf(',');
			int end = semi > 5 && (comma < 0 || semi < comma) ? semi : comma;
			if (end > 5) {
				String dataMime = url.substring(5, end).trim().toLowerCase(Locale.US);
				String mapped = MimeTypeMap.getSingleton().getExtensionFromMimeType(dataMime);
				if (mapped != null && !mapped.isEmpty()) {
					ext = mapped;
				}
			}
			return "ai_doc_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + "." + ext;
		}
		String guessed = URLUtil.guessFileName(url, contentDisposition, mimetype);
		if (url != null && url.startsWith("blob:") && (guessed == null || guessed.endsWith(".bin"))) {
			String ext = null;
			if (mimetype != null && !mimetype.isEmpty()) {
				ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimetype.toLowerCase(Locale.US));
			}
			if (ext == null || ext.isEmpty()) {
				ext = "txt";
			}
			return "ai_file_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + "." + ext;
		}
		return guessed;
	}

	private String resolveActiveAppDirName() {
		try {
			File stateFile = StageManager.getActiveMidletStateFile(this);
			if (stateFile.isFile()) {
				JSONObject st = new JSONObject(FileUtils.getText(stateFile.getAbsolutePath()));
				String appDir = st.optString("appDirName", "");
				if (!appDir.isEmpty()) {
					return appDir;
				}
			}
			JSONObject health = StudioRuntimeLog.readHealth(this);
			return health.optString("appDirName", "");
		} catch (Exception ignored) {
			return "";
		}
	}

	private static String decodeJsStringResult(String value) {
		if (value == null || "null".equals(value)) {
			return "";
		}
		try {
			return new org.json.JSONTokener(value).nextValue().toString();
		} catch (Exception e) {
			return value;
		}
	}
}
