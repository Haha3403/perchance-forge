package ru.playsoftware.j2meloader.studio;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.playsoftware.j2meloader.R;
import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;

public final class StudioControlDialog {
	private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
	private static final String[] RAM_TYPES = {"any", "int", "String", "boolean", "long", "short", "byte", "float", "double"};

	private StudioControlDialog() {
	}

	public static void show(Activity activity, Runnable onStateChanged) {
		show(activity, onStateChanged, null, null);
	}

	public static void show(Activity activity, Runnable onStateChanged, Runnable onDismiss) {
		show(activity, onStateChanged, onDismiss, null);
	}

	public static void show(Activity activity, Runnable onStateChanged, Runnable onDismiss, Runnable onImportGocJar) {
		View root = LayoutInflater.from(activity).inflate(R.layout.dialog_studio_control, null);
		TextView tvStatus = root.findViewById(R.id.tv_bridge_status);
		Button btnStopToggle = root.findViewById(R.id.btn_ctrl_stop_toggle);
		Button btnClearCache = root.findViewById(R.id.btn_ctrl_clear_cache);
		Button btnSyncSave = root.findViewById(R.id.btn_ctrl_sync_save);
		Button btnScreenshot = root.findViewById(R.id.btn_ctrl_screenshot);
		SwitchCompat swBridgeEnabled = root.findViewById(R.id.switch_bridge_enabled);
		SwitchCompat swAllowPerchance = root.findViewById(R.id.switch_allow_perchance);
		SwitchCompat swAutoPilot = root.findViewById(R.id.switch_autopilot);
		SwitchCompat swFullAuto = root.findViewById(R.id.switch_full_auto);
		SwitchCompat swKeepAlive = root.findViewById(R.id.switch_keep_alive);
		SwitchCompat swStayInBrowser = root.findViewById(R.id.switch_stay_in_browser);
		SwitchCompat swBgService = root.findViewById(R.id.switch_bg_service);
		SwitchCompat swPermFilesRead = root.findViewById(R.id.switch_perm_files_read);
		SwitchCompat swPermFilesWrite = root.findViewById(R.id.switch_perm_files_write);
		SwitchCompat swPermRamCache = root.findViewById(R.id.switch_perm_ram_cache);
		SwitchCompat swPermInputScreen = root.findViewById(R.id.switch_perm_input_screen);
		SwitchCompat swPermRebuildMacro = root.findViewById(R.id.switch_perm_rebuild_macro);
		TextView tvToken = root.findViewById(R.id.tv_token_value);
		Button btnCopyPack = root.findViewById(R.id.btn_ctrl_copy_pack);
		Button btnRegenToken = root.findViewById(R.id.btn_ctrl_regen_token);
		Button btnCopyTemplate = root.findViewById(R.id.btn_ctrl_copy_template);
		EditText etRamQuery = root.findViewById(R.id.et_ram_query);
		Spinner spRamType = root.findViewById(R.id.sp_ram_type);
		Button btnRamScan = root.findViewById(R.id.btn_ram_scan);
		Button btnRamFilter = root.findViewById(R.id.btn_ram_filter);
		Button btnRamUnfreeze = root.findViewById(R.id.btn_ram_unfreeze_all);
		LinearLayout llRamResults = root.findViewById(R.id.ll_ram_results);
		TextView tvStorageInfo = root.findViewById(R.id.tv_studio_storage_info);
		Button btnImportGoc = root.findViewById(R.id.btn_ctrl_import_goc);
		Button btnInstallFromStudio = root.findViewById(R.id.btn_ctrl_install_from_studio);
		Button btnFirewallDomains = root.findViewById(R.id.btn_ctrl_firewall_domains);
		Button btnResetTools = root.findViewById(R.id.btn_ctrl_reset_tools);
		Button btnWipeAll = root.findViewById(R.id.btn_ctrl_wipe_all);
		TextView tvLogs = root.findViewById(R.id.tv_bridge_logs);

		ArrayAdapter<String> typeAdapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, RAM_TYPES);
		typeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		spRamType.setAdapter(typeAdapter);

		StudioBridgeServer server = StudioBridgeServer.getInstance(activity);
		int port = StudioBridgeServer.ensureStarted(activity);

		Runnable refreshUi = () -> {
			tvToken.setText(StudioPreferences.getOrCreateToken(activity));
			swBridgeEnabled.setChecked(StudioPreferences.isBridgeEnabled(activity));
			swAllowPerchance.setChecked(StudioPreferences.isAllowPerchanceEnabled(activity));
			swAutoPilot.setChecked(StudioPreferences.isAutoPilotEnabled(activity));
			swFullAuto.setChecked(StudioPreferences.isFullAutoEnabled(activity));
			swKeepAlive.setChecked(StudioPreferences.isKeepAliveBrowserEnabled(activity));
			swStayInBrowser.setChecked(StudioPreferences.isStayInBrowserEnabled(activity));
			swBgService.setChecked(StudioPreferences.isBgServiceEnabled(activity));
			swPermFilesRead.setChecked(StudioPreferences.isPermFilesReadEnabled(activity));
			swPermFilesWrite.setChecked(StudioPreferences.isPermFilesWriteEnabled(activity));
			swPermRamCache.setChecked(StudioPreferences.isPermRamCacheEnabled(activity));
			swPermInputScreen.setChecked(StudioPreferences.isPermInputScreenEnabled(activity));
			swPermRebuildMacro.setChecked(StudioPreferences.isPermRebuildMacroEnabled(activity));

			boolean stopped = server.isEmergencyStopped();
			btnStopToggle.setText(stopped ? R.string.studio_resume_auto : R.string.studio_stop_auto);
			btnStopToggle.setBackgroundColor(stopped ? 0xFF2E7D32 : 0xFFD32F2F);

			int currentPort = server.getPort();
			String statusRaw = server.executeLocalCommand("/status", "{}");
			try {
				JSONObject st = new JSONObject(statusRaw);
				String midlet = st.optBoolean("midletConnected", false)
						? st.optString("activeMidlet", "") + " (" + st.optString("activeAppDir", "") + ")"
						: activity.getString(R.string.studio_no_midlet);
				tvStatus.setText(activity.getString(
						R.string.studio_status_format,
						currentPort > 0 ? "127.0.0.1:" + currentPort : "OFF",
						Config.getEmulatorDir(),
						midlet
				));
			} catch (Exception e) {
				tvStatus.setText("Bridge port: " + port);
			}

			List<String> logs = server.getRecentLogs();
			if (logs.isEmpty()) {
				tvLogs.setText("—");
			} else {
				StringBuilder sb = new StringBuilder();
				int max = Math.min(12, logs.size());
				for (int i = 0; i < max; i++) {
					sb.append("• ").append(logs.get(i)).append('\n');
				}
				tvLogs.setText(sb.toString().trim());
			}
			refreshStorageInfo(activity, tvStorageInfo);
		};

		refreshUi.run();

		swBridgeEnabled.setOnCheckedChangeListener((btn, checked) -> {
			StudioPreferences.setBridgeEnabled(activity, checked);
			if (checked) {
				StudioBridgeServer.ensureStarted(activity);
			} else {
				server.stop();
			}
			refreshUi.run();
			if (onStateChanged != null) onStateChanged.run();
		});
		swAllowPerchance.setOnCheckedChangeListener((btn, checked) -> {
			StudioPreferences.setAllowPerchanceEnabled(activity, checked);
			if (onStateChanged != null) onStateChanged.run();
		});
		swAutoPilot.setOnCheckedChangeListener((btn, checked) -> {
			StudioPreferences.setAutoPilotEnabled(activity, checked);
			if (onStateChanged != null) onStateChanged.run();
		});
		swFullAuto.setOnCheckedChangeListener((btn, checked) -> {
			StudioPreferences.setFullAutoEnabled(activity, checked);
			if (onStateChanged != null) onStateChanged.run();
		});
		swKeepAlive.setOnCheckedChangeListener((btn, checked) ->
				StudioPreferences.setKeepAliveBrowserEnabled(activity, checked));
		swStayInBrowser.setOnCheckedChangeListener((btn, checked) ->
				StudioPreferences.setStayInBrowserEnabled(activity, checked));
		swBgService.setOnCheckedChangeListener((btn, checked) -> {
			StudioPreferences.setBgServiceEnabled(activity, checked);
			if (checked) {
				StudioBackgroundService.startIfEnabled(activity);
			} else {
				StudioBackgroundService.stopService(activity);
			}
		});
		swPermFilesRead.setOnCheckedChangeListener((btn, checked) ->
				StudioPreferences.setPermFilesReadEnabled(activity, checked));
		swPermFilesWrite.setOnCheckedChangeListener((btn, checked) ->
				StudioPreferences.setPermFilesWriteEnabled(activity, checked));
		swPermRamCache.setOnCheckedChangeListener((btn, checked) ->
				StudioPreferences.setPermRamCacheEnabled(activity, checked));
		swPermInputScreen.setOnCheckedChangeListener((btn, checked) ->
				StudioPreferences.setPermInputScreenEnabled(activity, checked));
		swPermRebuildMacro.setOnCheckedChangeListener((btn, checked) ->
				StudioPreferences.setPermRebuildMacroEnabled(activity, checked));

		btnStopToggle.setOnClickListener(v -> {
			if (server.isEmergencyStopped()) {
				server.clearEmergencyStop();
			} else {
				server.triggerEmergencyStop();
			}
			refreshUi.run();
			if (onStateChanged != null) onStateChanged.run();
		});

		btnCopyPack.setOnClickListener(v -> {
			int currentPort = StudioBridgeServer.ensureStarted(activity);
			String pack = StudioPreferences.buildConnectionPack(activity, currentPort);
			ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
			if (cm != null) {
				cm.setPrimaryClip(ClipData.newPlainText("J2ME Forge Bridge Pack", pack));
				Toast.makeText(activity, R.string.studio_copied_pack, Toast.LENGTH_SHORT).show();
			}
		});

		btnRegenToken.setOnClickListener(v -> {
			StudioPreferences.regenerateToken(activity);
			refreshUi.run();
			Toast.makeText(activity, R.string.studio_token_regenerated, Toast.LENGTH_SHORT).show();
		});

		btnCopyTemplate.setOnClickListener(v -> {
			int currentPort = StudioBridgeServer.ensureStarted(activity);
			String tpl = StudioPreferences.buildPerchanceGeneratorTemplate(activity, currentPort);
			ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
			if (cm != null) {
				cm.setPrimaryClip(ClipData.newPlainText("J2ME Forge Perchance Template", tpl));
				Toast.makeText(activity, R.string.studio_copied_template, Toast.LENGTH_LONG).show();
			}
		});

		btnClearCache.setOnClickListener(v -> EXEC.execute(() -> {
			String res = server.executeLocalCommand("/midlet/cache/clear", "{}");
			activity.runOnUiThread(() -> {
				refreshUi.run();
				Toast.makeText(activity, parseMsg(res), Toast.LENGTH_SHORT).show();
			});
		}));

		btnSyncSave.setOnClickListener(v -> EXEC.execute(() -> {
			String res = server.executeLocalCommand("/midlet/sync_save", "{}");
			activity.runOnUiThread(() -> {
				refreshUi.run();
				Toast.makeText(activity, parseMsg(res), Toast.LENGTH_SHORT).show();
			});
		}));

		btnScreenshot.setOnClickListener(v -> EXEC.execute(() -> {
			String res = server.executeLocalCommand("/midlet/screenshot", "{}");
			activity.runOnUiThread(() -> {
				refreshUi.run();
				Toast.makeText(activity, parseMsg(res), Toast.LENGTH_LONG).show();
			});
		}));

		View.OnClickListener runScan = v -> {
			String endpoint = v.getId() == R.id.btn_ram_filter ? "/midlet/ram/filter" : "/midlet/ram/scan";
			String query = etRamQuery.getText().toString().trim();
			String type = String.valueOf(spRamType.getSelectedItem());
			EXEC.execute(() -> {
				try {
					JSONObject req = new JSONObject();
					req.put("query", query);
					req.put("type", type);
					req.put("maxResults", 40);
					String raw = server.executeLocalCommand(endpoint, req.toString());
					JSONObject obj = new JSONObject(raw);
					activity.runOnUiThread(() -> {
						refreshUi.run();
						renderRamRows(activity, server, llRamResults, obj);
					});
				} catch (Exception e) {
					activity.runOnUiThread(() ->
							Toast.makeText(activity, e.getMessage(), Toast.LENGTH_SHORT).show());
				}
			});
		};
		btnRamScan.setOnClickListener(runScan);
		btnRamFilter.setOnClickListener(runScan);
		btnRamUnfreeze.setOnClickListener(v -> EXEC.execute(() -> {
			String raw = server.executeLocalCommand("/midlet/ram/unfreeze", "{\"id\":\"*\"}");
			activity.runOnUiThread(() -> {
				refreshUi.run();
				Toast.makeText(activity, parseMsg(raw), Toast.LENGTH_SHORT).show();
			});
		}));

		btnImportGoc.setOnClickListener(v -> {
			if (onImportGocJar != null) {
				onImportGocJar.run();
			} else {
				showInboxJarImportPicker(activity, refreshUi);
			}
		});

		btnInstallFromStudio.setOnClickListener(v -> showStudioInstallPicker(activity, refreshUi));

		btnFirewallDomains.setOnClickListener(v -> showFirewallDomainsDialog(activity, refreshUi));

		btnResetTools.setOnClickListener(v -> new AlertDialog.Builder(activity)
				.setTitle("Khoi phuc cong cu & cai dat?")
				.setMessage("Thao tac nay dat lai studio/congcu/, script, lich tu dong, cache & cai dat Bridge.\nTUYET DOI GIU NGUYEN: studio/goc/, phien mod, ban xuat & save game.")
				.setPositiveButton("Khoi phuc cong cu", (d, w) -> EXEC.execute(() -> {
					JSONObject res = StudioWorkspaceManager.resetToolsAndSettingsOnly(activity);
					activity.runOnUiThread(() -> {
						refreshUi.run();
						if (onStateChanged != null) onStateChanged.run();
						Toast.makeText(activity,
								res.optBoolean("ok", false)
										? activity.getString(R.string.studio_reset_tools_done)
										: res.optString("error", "Error"),
								Toast.LENGTH_LONG).show();
					});
				}))
				.setNegativeButton(R.string.CANCEL_CMD, null)
				.show());

		btnWipeAll.setOnClickListener(v -> new AlertDialog.Builder(activity)
				.setTitle("CANH BAO (Lan 1/2): Xoa du lieu game?")
				.setMessage("Thao tac nay se XOA SACH tat ca game da cai, file goc trong studio/goc/, phien mod trong phien/, ban xuat xuat/ va toan bo save RMS!\nBan co muon tiep tuc khong?")
				.setPositiveButton("Tiep tuc...", (d1, w1) -> new AlertDialog.Builder(activity)
						.setTitle("XAC NHAN LAN CUOI (Lan 2/2)")
						.setMessage("Du lieu game & save da xoa se KHONG THE khoi phuc (ke ca thung rac studio/rac/). Bam XOA SACH de thuc hien.")
						.setPositiveButton("XOA SACH TAT CA", (d2, w2) -> EXEC.execute(() -> {
							JSONObject res = StudioWorkspaceManager.wipeAllGameAndStudioData(activity);
							activity.runOnUiThread(() -> {
								refreshUi.run();
								if (onStateChanged != null) onStateChanged.run();
								Toast.makeText(activity,
										res.optBoolean("ok", false)
												? "Da xoa sach du lieu game, phien mod, xuat & save."
												: res.optString("error", "Error"),
										Toast.LENGTH_LONG).show();
							});
						}))
						.setNegativeButton(R.string.CANCEL_CMD, null)
						.show())
				.setNegativeButton(R.string.CANCEL_CMD, null)
				.show());

		AlertDialog dialog = new AlertDialog.Builder(activity)
				.setTitle(R.string.studio_control_title)
				.setView(root)
				.setPositiveButton(R.string.close, null)
				.create();
		if (onDismiss != null) {
			dialog.setOnDismissListener(d -> onDismiss.run());
		}
		dialog.show();
	}

	private static void refreshStorageInfo(Activity activity, TextView tvStorageInfo) {
		EXEC.execute(() -> {
			try {
				StageManager.ensureStudioDirectories(activity);
				long usedMb = StudioSystemMonitor.getStudioUsedBytes() / (1024L * 1024L);
				long quotaMb = StudioSystemMonitor.STUDIO_QUOTA_BYTES / (1024L * 1024L);
				JSONObject gocRes = StudioWorkspaceManager.listGocJars(activity);
				JSONObject sessRes = StudioWorkspaceManager.listSessions(activity);
				int gocCount = gocRes.optJSONArray("items") != null ? gocRes.optJSONArray("items").length() : 0;
				int sessCount = sessRes.optJSONArray("sessions") != null ? sessRes.optJSONArray("sessions").length() : 0;
				File[] xuatFiles = StageManager.getStudioXuatDir().listFiles((d, n) -> n.toLowerCase(Locale.US).endsWith(".jar"));
				int xuatCount = xuatFiles != null ? xuatFiles.length : 0;
				int domainsCount = StudioPreferences.getNetAllowedDomains(activity).size();
				String summary = String.format(Locale.US,
						"Studio: %d MB / %d MB (Max 2 GB)\ngoc/: %d .jar | phien/: %d | xuat/: %d .jar | Firewall: %d domains",
						usedMb, quotaMb, gocCount, sessCount, xuatCount, domainsCount);
				activity.runOnUiThread(() -> tvStorageInfo.setText(summary));
			} catch (Exception ignored) {
			}
		});
	}

	private static void showInboxJarImportPicker(Activity activity, Runnable refreshUi) {
		List<File> candidates = new ArrayList<>();
		collectJarFiles(new File(Config.getDownloadsDir()), candidates);
		collectJarFiles(new File(Config.getStudioInboxDir()), candidates);
		if (candidates.isEmpty()) {
			Toast.makeText(activity, "Khong co file .jar trong downloads/ hoac studio_inbox/. Hay mo Tu Trinh duyet AI hoac tai .jar vao thu muc downloads.", Toast.LENGTH_LONG).show();
			return;
		}
		String[] labels = new String[candidates.size()];
		for (int i = 0; i < candidates.size(); i++) {
			File f = candidates.get(i);
			labels[i] = f.getName() + " (" + Math.max(1L, f.length() / 1024L) + " KB)";
		}
		new AlertDialog.Builder(activity)
				.setTitle("Chon .jar chep vao studio/goc/ (chi doc)")
				.setItems(labels, (d, which) -> EXEC.execute(() -> {
					try {
						StageManager.ensureStudioDirectories(activity);
						File src = candidates.get(which);
						File dst = new File(StageManager.getStudioGocDir(), src.getName());
						if (dst.exists()) {
							String base = src.getName().endsWith(".jar")
									? src.getName().substring(0, src.getName().length() - 4)
									: src.getName();
							dst = new File(StageManager.getStudioGocDir(), base + "_" + (System.currentTimeMillis() % 10000) + ".jar");
						}
						FileUtils.copyFileUsingChannel(src, dst);
						String hash = StudioWorkspaceManager.sha256File(dst);
						String fileName = dst.getName();
						activity.runOnUiThread(() -> {
							refreshUi.run();
							Toast.makeText(activity, "Da nhap goc/: " + fileName + " (" + hash.substring(0, 8) + ")", Toast.LENGTH_LONG).show();
						});
					} catch (Exception e) {
						activity.runOnUiThread(() -> Toast.makeText(activity, e.getMessage(), Toast.LENGTH_LONG).show());
					}
				}))
				.setNegativeButton(R.string.CANCEL_CMD, null)
				.show();
	}

	private static void showStudioInstallPicker(Activity activity, Runnable refreshUi) {
		EXEC.execute(() -> {
			StageManager.ensureStudioDirectories(activity);
			List<File> jars = new ArrayList<>();
			List<String> labels = new ArrayList<>();
			collectJarFiles(StageManager.getStudioXuatDir(), jars);
			for (File f : jars) {
				labels.add("[xuat/] " + f.getName());
			}
			File[] sessionDirs = StageManager.getStudioPhienDir().listFiles();
			if (sessionDirs != null) {
				for (File sd : sessionDirs) {
					if (!sd.isDirectory()) continue;
					File modJar = new File(sd, "mod.jar");
					if (modJar.isFile()) {
						jars.add(modJar);
						labels.add("[phien/" + sd.getName() + "] mod.jar");
					}
				}
			}
			int gocStart = jars.size();
			collectJarFiles(StageManager.getStudioGocDir(), jars);
			for (int i = gocStart; i < jars.size(); i++) {
				labels.add("[goc/] " + jars.get(i).getName());
			}
			activity.runOnUiThread(() -> {
				if (jars.isEmpty()) {
					Toast.makeText(activity, "Chua co .jar trong goc/, phien/ hoac xuat/.", Toast.LENGTH_SHORT).show();
					return;
				}
				new AlertDialog.Builder(activity)
						.setTitle("Cai dat game tu Studio (.jar -> J2ME)")
						.setItems(labels.toArray(new String[0]), (d, which) -> EXEC.execute(() -> {
							File chosen = jars.get(which);
							JSONObject res = StudioWorkspaceManager.installGameFromJar(
									activity, StudioWorkspaceManager.toRelativeToStudio(chosen), "", true);
							activity.runOnUiThread(() -> {
								refreshUi.run();
								if (res.optBoolean("ok", false)) {
									Toast.makeText(activity,
											"Da cai game: " + res.optString("name", chosen.getName())
													+ " (" + res.optString("appDirName", "") + ")",
											Toast.LENGTH_LONG).show();
								} else {
									Toast.makeText(activity, res.optString("error", "Install error"), Toast.LENGTH_LONG).show();
								}
							});
						}))
						.setNegativeButton(R.string.CANCEL_CMD, null)
						.show();
			});
		});
	}

	private static void showFirewallDomainsDialog(Activity activity, Runnable refreshUi) {
		Set<String> domainSet = StudioPreferences.getNetAllowedDomains(activity);
		List<String> domains = new ArrayList<>(domainSet);
		StringBuilder msg = new StringBuilder("Cac domain AI duoc phep goi qua net.fetch / net.download (chi GET/HEAD, chan upload du lieu):\n\n");
		for (String d : domains) {
			msg.append("• ").append(d).append("perchance.org".equals(d) ? " (mac dinh)\n" : "\n");
		}
		List<String> removable = new ArrayList<>();
		for (String d : domains) {
			if (!"perchance.org".equals(d)) {
				removable.add(d);
			}
		}
		AlertDialog.Builder b = new AlertDialog.Builder(activity)
				.setTitle("Tuong lua Internet Studio")
				.setMessage(msg.toString().trim())
				.setPositiveButton(R.string.close, null)
				.setNeutralButton("+ Them domain", (dlg, w) -> {
					EditText et = new EditText(activity);
					et.setHint("vi du: github.com");
					new AlertDialog.Builder(activity)
							.setTitle("Cho phep domain tai tai lieu")
							.setView(et)
							.setPositiveButton(R.string.save, (d2, w2) -> {
								String dom = et.getText().toString().trim();
								if (!dom.isEmpty()) {
									StudioPreferences.approveNetDomain(activity, dom);
									refreshUi.run();
									Toast.makeText(activity, "Da duyet domain: " + dom, Toast.LENGTH_SHORT).show();
								}
							})
							.setNegativeButton(R.string.CANCEL_CMD, null)
							.show();
				});
		if (!removable.isEmpty()) {
			b.setNegativeButton("Go bo domain", (dlg, w) -> new AlertDialog.Builder(activity)
					.setTitle("Chon domain can chan lai")
					.setItems(removable.toArray(new String[0]), (d2, which) -> {
						String dom = removable.get(which);
						StudioPreferences.removeNetDomain(activity, dom);
						refreshUi.run();
						Toast.makeText(activity, "Da chan domain: " + dom, Toast.LENGTH_SHORT).show();
					})
					.setNegativeButton(R.string.CANCEL_CMD, null)
					.show());
		}
		b.show();
	}

	private static void collectJarFiles(File dir, List<File> out) {
		if (dir == null || !dir.isDirectory()) return;
		File[] list = dir.listFiles();
		if (list == null) return;
		for (File f : list) {
			if (f.isFile() && f.getName().toLowerCase(Locale.US).endsWith(".jar")) {
				out.add(f);
			}
		}
	}

	private static void renderRamRows(Activity activity, StudioBridgeServer server, LinearLayout container, JSONObject res) {
		container.removeAllViews();
		if (!res.optBoolean("ok", false)) {
			TextView err = new TextView(activity);
			err.setText(res.optString("error", "RAM scan error"));
			err.setTextColor(0xFFD32F2F);
			container.addView(err);
			return;
		}
		JSONArray items = res.optJSONArray("items");
		if (items == null || items.length() == 0) {
			TextView empty = new TextView(activity);
			empty.setText(R.string.no_data_for_display);
			container.addView(empty);
			return;
		}
		int max = Math.min(30, items.length());
		for (int i = 0; i < max; i++) {
			JSONObject row = items.optJSONObject(i);
			if (row == null) continue;
			String id = row.optString("id");
			String path = row.optString("path");
			String type = row.optString("type");
			String val = row.optString("value");
			boolean frozen = row.optBoolean("frozen", false);

			Button itemBtn = new Button(activity);
			itemBtn.setAllCaps(false);
			itemBtn.setTextSize(11);
			itemBtn.setText((frozen ? "[LOCK] " : "") + "[" + type + "] " + path + " = " + val);
			itemBtn.setOnClickListener(v -> showEditRamDialog(activity, server, id, path, type, val, frozen));
			container.addView(itemBtn);
		}
	}

	private static void showEditRamDialog(Activity activity, StudioBridgeServer server,
										  String id, String path, String type, String currentVal, boolean currentFrozen) {
		LinearLayout box = new LinearLayout(activity);
		box.setOrientation(LinearLayout.VERTICAL);
		int pad = (int) (activity.getResources().getDisplayMetrics().density * 16);
		box.setPadding(pad, pad / 2, pad, 0);

		EditText input = new EditText(activity);
		input.setText(currentVal);
		if ("int".equals(type) || "long".equals(type) || "short".equals(type) || "byte".equals(type)) {
			input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
		}
		box.addView(input);

		androidx.appcompat.widget.AppCompatCheckBox cbFreeze = new androidx.appcompat.widget.AppCompatCheckBox(activity);
		cbFreeze.setText(R.string.studio_ram_freeze_label);
		cbFreeze.setChecked(currentFrozen);
		box.addView(cbFreeze);

		new AlertDialog.Builder(activity)
				.setTitle(path + " (" + type + ")")
				.setView(box)
				.setPositiveButton(R.string.save, (d, w) -> EXEC.execute(() -> {
					try {
						JSONObject req = new JSONObject();
						req.put("id", id);
						req.put("value", input.getText().toString());
						req.put("freeze", cbFreeze.isChecked());
						String res = server.executeLocalCommand("/midlet/ram/write", req.toString());
						activity.runOnUiThread(() -> Toast.makeText(activity, parseMsg(res), Toast.LENGTH_SHORT).show());
					} catch (Exception e) {
						activity.runOnUiThread(() -> Toast.makeText(activity, e.getMessage(), Toast.LENGTH_SHORT).show());
					}
				}))
				.setNegativeButton(R.string.CANCEL_CMD, null)
				.show();
	}

	private static String parseMsg(String rawJson) {
		try {
			JSONObject obj = new JSONObject(rawJson);
			if (obj.optBoolean("ok", false)) {
				JSONObject item = obj.optJSONObject("item");
				if (item != null) {
					return item.optString("path", "RAM") + " = " + item.optString("value", "");
				}
				return obj.optString("path", obj.optString("message", "OK"));
			}
			return obj.optString("error", rawJson);
		} catch (Exception e) {
			return rawJson;
		}
	}
}
