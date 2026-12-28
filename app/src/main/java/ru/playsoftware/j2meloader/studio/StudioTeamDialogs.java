package ru.playsoftware.j2meloader.studio;

import android.app.Activity;
import android.text.InputType;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.playsoftware.j2meloader.R;

public final class StudioTeamDialogs {
	public interface TeamHostActions {
		void onRunWakeSelfTest();
		void onSpawnPeerManual();
		void onRefreshUi();
	}

	private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

	private StudioTeamDialogs() {
	}

	public static void showMissionBoardDialog(Activity activity, TeamHostActions host) {
		StudioCoordinator coord = StudioCoordinator.getInstance(activity);
		JSONObject board = coord.getMissionBoard();
		JSONObject dirStatus = coord.getGoalDirectiveStatus();

		float d = activity.getResources().getDisplayMetrics().density;
		int pad = (int) (14 * d);

		ScrollView sv = new ScrollView(activity);
		LinearLayout root = new LinearLayout(activity);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setPadding(pad, pad, pad, pad);
		sv.addView(root);

		TextView tvGoalLabel = new TextView(activity);
		tvGoalLabel.setText(R.string.studio_goal_label);
		tvGoalLabel.setTextSize(13);
		root.addView(tvGoalLabel);

		EditText etGoal = new EditText(activity);
		etGoal.setText(board.optString("goal", ""));
		etGoal.setMinLines(2);
		root.addView(etGoal);

		// --- Periodic Goal Directive Re-injector ---
		TextView tvDirHeader = new TextView(activity);
		tvDirHeader.setText("Chi thi muc tieu dinh ky cho AI (tu dong gui lai):");
		tvDirHeader.setTextSize(13);
		tvDirHeader.setPadding(0, (int) (12 * d), 0, (int) (4 * d));
		root.addView(tvDirHeader);

		SwitchCompat swDirEnabled = new SwitchCompat(activity);
		swDirEnabled.setText("Bat gui lai chi thi dinh ky");
		swDirEnabled.setChecked(dirStatus.optBoolean("enabled", false));
		root.addView(swDirEnabled);

		EditText etDirective = new EditText(activity);
		etDirective.setHint("Dan chi thi chi tiet o day (vd: Kiem tra RAM, tiep tuc tim gold offset, ghi finding...)");
		etDirective.setText(dirStatus.optString("text", ""));
		etDirective.setMinLines(3);
		etDirective.setMaxLines(6);
		etDirective.setVerticalScrollBarEnabled(true);
		root.addView(etDirective);

		LinearLayout dirConfigRow = new LinearLayout(activity);
		dirConfigRow.setOrientation(LinearLayout.HORIZONTAL);
		dirConfigRow.setPadding(0, (int) (4 * d), 0, (int) (4 * d));

		Spinner spInterval = new Spinner(activity);
		final String[] presetLabels = {"30 giay", "1 phut", "2 phut", "5 phut", "10 phut", "Tuy chinh (s)"};
		final int[] presetSecs = {30, 60, 120, 300, 600, -1};
		ArrayAdapter<String> intervalAdapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, presetLabels);
		intervalAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		spInterval.setAdapter(intervalAdapter);

		EditText etCustomSec = new EditText(activity);
		etCustomSec.setInputType(InputType.TYPE_CLASS_NUMBER);
		etCustomSec.setHint("Giay");
		int currentSec = dirStatus.optInt("intervalSec", 120);
		etCustomSec.setText(String.valueOf(currentSec));
		int matchedIdx = 5;
		for (int i = 0; i < presetSecs.length - 1; i++) {
			if (presetSecs[i] == currentSec) {
				matchedIdx = i;
				break;
			}
		}
		spInterval.setSelection(matchedIdx);
		etCustomSec.setEnabled(matchedIdx == 5);
		spInterval.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
			@Override
			public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
				if (presetSecs[pos] > 0) {
					etCustomSec.setText(String.valueOf(presetSecs[pos]));
					etCustomSec.setEnabled(false);
				} else {
					etCustomSec.setEnabled(true);
				}
			}

			@Override
			public void onNothingSelected(AdapterView<?> parent) {
			}
		});
		spInterval.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f));
		etCustomSec.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f));
		dirConfigRow.addView(spInterval);
		dirConfigRow.addView(etCustomSec);
		root.addView(dirConfigRow);

		LinearLayout targetRow = new LinearLayout(activity);
		targetRow.setOrientation(LinearLayout.HORIZONTAL);
		Spinner spTarget = new Spinner(activity);
		final String[] targetCodes = {"controller", "all_live", "focused"};
		final String[] targetLabels = {"Gui AI Chi huy", "Tat ca tab song", "Tab dang xem"};
		ArrayAdapter<String> targetAdapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, targetLabels);
		targetAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		spTarget.setAdapter(targetAdapter);
		String curTarget = dirStatus.optString("targetMode", "controller");
		for (int i = 0; i < targetCodes.length; i++) {
			if (targetCodes[i].equals(curTarget)) {
				spTarget.setSelection(i);
				break;
			}
		}
		spTarget.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
		targetRow.addView(spTarget);

		Button btnSendNow = new Button(activity);
		btnSendNow.setAllCaps(false);
		btnSendNow.setText("Gui ngay cho AI");
		targetRow.addView(btnSendNow);
		root.addView(targetRow);

		TextView tvDirStatus = new TextView(activity);
		tvDirStatus.setTextSize(11);
		tvDirStatus.setText(formatDirectiveStatus(dirStatus));
		root.addView(tvDirStatus);

		// --- Checklist & Summary ---
		TextView tvNewTask = new TextView(activity);
		tvNewTask.setText(R.string.studio_add_task_label);
		tvNewTask.setTextSize(12);
		tvNewTask.setPadding(0, (int) (10 * d), 0, 0);
		root.addView(tvNewTask);

		LinearLayout addRow = new LinearLayout(activity);
		addRow.setOrientation(LinearLayout.HORIZONTAL);
		EditText etTask = new EditText(activity);
		etTask.setHint(R.string.studio_add_task_hint);
		etTask.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
		addRow.addView(etTask);

		Button btnAddTask = new Button(activity);
		btnAddTask.setText("+");
		addRow.addView(btnAddTask);
		root.addView(addRow);

		TextView tvSummary = new TextView(activity);
		tvSummary.setTextSize(12);
		tvSummary.setPadding(0, (int) (10 * d), 0, 0);
		tvSummary.setText(formatBoardSummary(board));
		root.addView(tvSummary);

		btnSendNow.setOnClickListener(v -> {
			coord.setMissionGoal(etGoal.getText().toString(), null);
			int sec = parseSafeInt(etCustomSec.getText().toString(), 120);
			String mode = targetCodes[Math.max(0, Math.min(targetCodes.length - 1, spTarget.getSelectedItemPosition()))];
			coord.setGoalDirectiveConfig(swDirEnabled.isChecked(), etDirective.getText().toString(), sec, mode);
			JSONObject after = coord.triggerGoalDirectiveNow("manual_button");
			if (!after.optBoolean("ok", true)) {
				Toast.makeText(activity, after.optString("error", "Loi"), Toast.LENGTH_SHORT).show();
			} else {
				tvDirStatus.setText(formatDirectiveStatus(after));
				Toast.makeText(activity, "Da gui chi thi cho AI", Toast.LENGTH_SHORT).show();
			}
			if (host != null) host.onRefreshUi();
		});

		btnAddTask.setOnClickListener(v -> {
			String t = etTask.getText().toString().trim();
			if (t.isEmpty()) {
				return;
			}
			etTask.setText("");
			JSONObject updated = coord.updateTask("", t, "TODO", "user", "");
			tvSummary.setText(formatBoardSummary(updated));
			if (host != null) host.onRefreshUi();
		});

		new AlertDialog.Builder(activity)
				.setTitle(R.string.studio_mission_board_title)
				.setView(sv)
				.setPositiveButton(R.string.save, (d1, w) -> {
					coord.setMissionGoal(etGoal.getText().toString(), null);
					int sec = parseSafeInt(etCustomSec.getText().toString(), 120);
					String mode = targetCodes[Math.max(0, Math.min(targetCodes.length - 1, spTarget.getSelectedItemPosition()))];
					coord.setGoalDirectiveConfig(swDirEnabled.isChecked(), etDirective.getText().toString(), sec, mode);
					Toast.makeText(activity, R.string.studio_goal_saved, Toast.LENGTH_SHORT).show();
					if (host != null) host.onRefreshUi();
				})
				.setNegativeButton(R.string.close, null)
				.show();
	}

	private static String formatDirectiveStatus(JSONObject s) {
		if (!s.optBoolean("enabled", false)) {
			return "Trang thai dinh ky: TAT | Da gui: " + s.optInt("sentCount", 0) + " lan";
		}
		return "Trang thai: BAT (moi " + s.optInt("intervalSec", 120) + "s -> "
				+ s.optString("targetMode", "controller") + ") | Con "
				+ s.optLong("nextDueSec", 0L) + "s | Da gui: " + s.optInt("sentCount", 0);
	}

	private static int parseSafeInt(String raw, int fallback) {
		try {
			return Integer.parseInt(raw.trim());
		} catch (Exception e) {
			return fallback;
		}
	}

	private static String formatBoardSummary(JSONObject board) {
		StringBuilder sb = new StringBuilder();
		JSONArray tasks = board.optJSONArray("checklist");
		sb.append("Danh sach viec (").append(tasks == null ? 0 : tasks.length()).append("):\n");
		if (tasks != null && tasks.length() > 0) {
			for (int i = 0; i < tasks.length(); i++) {
				JSONObject t = tasks.optJSONObject(i);
				if (t == null) continue;
				sb.append("• [").append(t.optString("status", "TODO")).append("] ")
						.append(t.optString("title", ""))
						.append(t.optString("owner", "").isEmpty() ? "" : (" (" + t.optString("owner") + ")"))
						.append('\n');
			}
		} else {
			sb.append("— Chua co muc nao —\n");
		}
		JSONArray findings = board.optJSONArray("findings");
		if (findings != null && findings.length() > 0) {
			sb.append("\nKet qua chia se gan nhat:\n");
			int start = Math.max(0, findings.length() - 6);
			for (int i = start; i < findings.length(); i++) {
				sb.append("• ").append(findings.optString(i)).append('\n');
			}
		}
		JSONArray handoffs = board.optJSONArray("handoffNotes");
		if (handoffs != null && handoffs.length() > 0) {
			sb.append("\nNhat ky ban giao quyen:\n");
			int start = Math.max(0, handoffs.length() - 5);
			for (int i = start; i < handoffs.length(); i++) {
				sb.append("• ").append(handoffs.optString(i)).append('\n');
			}
		}
		return sb.toString().trim();
	}

	public static void showTeamMessagesDialog(Activity activity, TeamHostActions host) {
		StudioCoordinator coord = StudioCoordinator.getInstance(activity);
		JSONObject roster = coord.getRosterSnapshot();
		JSONObject poll = coord.pollTeamMessages("", "", 0, false, 60);
		JSONObject board = coord.getBlackboard("");

		float d = activity.getResources().getDisplayMetrics().density;
		int pad = (int) (14 * d);

		ScrollView sv = new ScrollView(activity);
		LinearLayout root = new LinearLayout(activity);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setPadding(pad, pad, pad, pad);
		sv.addView(root);

		TextView tvCompose = new TextView(activity);
		tvCompose.setText("Gui tin nhan qua Bus noi bo / chat AI:");
		tvCompose.setTextSize(13);
		root.addView(tvCompose);

		List<String> targets = new ArrayList<>();
		targets.add("all");
		JSONArray agents = roster.optJSONArray("agents");
		if (agents != null) {
			for (int i = 0; i < agents.length(); i++) {
				JSONObject a = agents.optJSONObject(i);
				if (a != null) {
					String id = a.optString("agentId");
					if (!id.isEmpty() && !targets.contains(id)) {
						targets.add(id);
					}
				}
			}
		}
		Spinner spTo = new Spinner(activity);
		ArrayAdapter<String> toAdapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, targets);
		toAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		spTo.setAdapter(toAdapter);

		Spinner spChannel = new Spinner(activity);
		final String[] channels = {"general", "code", "ram", "debug", "handoff"};
		ArrayAdapter<String> chAdapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, channels);
		chAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
		spChannel.setAdapter(chAdapter);

		LinearLayout rowPick = new LinearLayout(activity);
		rowPick.setOrientation(LinearLayout.HORIZONTAL);
		spTo.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
		spChannel.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
		rowPick.addView(spTo);
		rowPick.addView(spChannel);
		root.addView(rowPick);

		EditText etMsg = new EditText(activity);
		etMsg.setHint("Nhap tin nhan gui nhom AI...");
		etMsg.setMinLines(2);
		root.addView(etMsg);

		LinearLayout sendRow = new LinearLayout(activity);
		sendRow.setOrientation(LinearLayout.HORIZONTAL);
		CheckBox cbDeliver = new CheckBox(activity);
		cbDeliver.setText("Day vao chat tab");
		cbDeliver.setChecked(true);
		cbDeliver.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
		sendRow.addView(cbDeliver);

		Button btnSend = new Button(activity);
		btnSend.setAllCaps(false);
		btnSend.setText("Gui tin");
		sendRow.addView(btnSend);
		root.addView(sendRow);

		TextView tvFeed = new TextView(activity);
		tvFeed.setTextSize(11);
		tvFeed.setPadding(0, (int) (10 * d), 0, (int) (6 * d));
		tvFeed.setTextIsSelectable(true);
		tvFeed.setText(formatTeamFeed(poll, board));
		root.addView(tvFeed);

		btnSend.setOnClickListener(v -> {
			String txt = etMsg.getText().toString().trim();
			if (txt.isEmpty()) return;
			String to = targets.get(Math.max(0, spTo.getSelectedItemPosition()));
			String ch = channels[Math.max(0, spChannel.getSelectedItemPosition())];
			coord.sendTeamMessage("user", to, ch, "chat", "", txt, null, cbDeliver.isChecked());
			etMsg.setText("");
			JSONObject nextPoll = coord.pollTeamMessages("", "", 0, false, 60);
			JSONObject nextBoard = coord.getBlackboard("");
			tvFeed.setText(formatTeamFeed(nextPoll, nextBoard));
			if (host != null) host.onRefreshUi();
		});

		new AlertDialog.Builder(activity)
				.setTitle("Tin nhan nhom AI & Bang chung")
				.setView(sv)
				.setPositiveButton(R.string.close, null)
				.show();
	}

	private static String formatTeamFeed(JSONObject poll, JSONObject board) {
		StringBuilder sb = new StringBuilder();
		JSONArray msgs = poll.optJSONArray("messages");
		sb.append("=== Luong tin AI (").append(msgs == null ? 0 : msgs.length()).append(") ===\n");
		if (msgs != null && msgs.length() > 0) {
			for (int i = msgs.length() - 1; i >= 0; i--) {
				JSONObject m = msgs.optJSONObject(i);
				if (m == null) continue;
				sb.append("#").append(m.optInt("seq")).append(" [").append(m.optString("ts")).append("] ")
						.append(m.optString("from")).append(" -> ").append(m.optString("to"))
						.append(" (").append(m.optString("channel")).append('/').append(m.optString("type")).append("):\n")
						.append("  ").append(m.optString("text")).append('\n');
			}
		} else {
			sb.append("— Chua co tin nhan nao —\n");
		}
		JSONObject entries = board.optJSONObject("entries");
		sb.append("\n=== Bang trang thai chung / Blackboard (").append(entries == null ? 0 : entries.length()).append(") ===\n");
		if (entries != null && entries.length() > 0) {
			Iterator<String> keys = entries.keys();
			while (keys.hasNext()) {
				String k = keys.next();
				JSONObject e = entries.optJSONObject(k);
				if (e == null) continue;
				sb.append("• ").append(k).append(" = ").append(e.opt("value"))
						.append(" (").append(e.optString("owner")).append(")\n");
			}
		} else {
			sb.append("— Trong —");
		}
		return sb.toString().trim();
	}

	public static void showTeamAndLocksDialog(Activity activity, TeamHostActions host) {
		StudioCoordinator coord = StudioCoordinator.getInstance(activity);
		JSONObject roster = coord.getRosterSnapshot();
		JSONObject sys = StudioSystemMonitor.snapshot(activity);
		JSONObject sched = coord.listAutomations();

		float d = activity.getResources().getDisplayMetrics().density;
		int pad = (int) (14 * d);

		ScrollView sv = new ScrollView(activity);
		LinearLayout root = new LinearLayout(activity);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setPadding(pad, pad, pad, pad);
		sv.addView(root);

		TextView tvSys = new TextView(activity);
		tvSys.setTextSize(12);
		tvSys.setText(String.format(
				java.util.Locale.US,
				"RAM may: %d%% (Con %d MB / %d MB) | App PSS: %d MB\nCPU: %d%% | Trong: %d MB | Studio: %d / %d MB\nChay ngam (FG Service): %s",
				sys.optInt("ramUsedPercent"), sys.optLong("ramAvailMb"), sys.optLong("ramTotalMb"),
				sys.optLong("appPssMb"), sys.optInt("cpuPercent"), sys.optLong("diskFreeMb"),
				sys.optLong("studioUsedMb"), sys.optLong("studioQuotaMb"),
				sys.optBoolean("bgServiceActive") ? "DANG BAT" : "TAT"));
		root.addView(tvSys);

		LinearLayout actionRow = new LinearLayout(activity);
		actionRow.setOrientation(LinearLayout.HORIZONTAL);
		actionRow.setPadding(0, (int) (8 * d), 0, (int) (4 * d));

		Button btnWakeTest = new Button(activity);
		btnWakeTest.setAllCaps(false);
		btnWakeTest.setText(R.string.studio_wake_test_btn);
		btnWakeTest.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
		actionRow.addView(btnWakeTest);

		Button btnSpawn = new Button(activity);
		btnSpawn.setAllCaps(false);
		btnSpawn.setText(R.string.studio_add_ai_tab);
		actionRow.addView(btnSpawn);
		root.addView(actionRow);

		Button btnTeamBus = new Button(activity);
		btnTeamBus.setAllCaps(false);
		btnTeamBus.setText("Hop thu nhom AI & Blackboard");
		root.addView(btnTeamBus);

		TextView tvRoster = new TextView(activity);
		tvRoster.setTextSize(12);
		tvRoster.setText("Chi huy hien tai: " + roster.optString("controllerOwner", "—")
				+ " (con " + roster.optLong("controllerLeaseRemainingSec") + "s)\n"
				+ "Giu toi thieu: " + roster.optInt("minKeepTabs", 2) + " tab AI song");
		tvRoster.setPadding(0, (int) (6 * d), 0, (int) (4 * d));
		root.addView(tvRoster);

		JSONArray agents = roster.optJSONArray("agents");
		if (agents != null) {
			for (int i = 0; i < agents.length(); i++) {
				JSONObject a = agents.optJSONObject(i);
				if (a == null) continue;
				String id = a.optString("agentId");
				boolean isCtrl = a.optBoolean("isController", false);
				String line = (isCtrl ? "👑 " : "🤖 ") + id + " [" + a.optString("role") + "] - "
						+ a.optString("status") + " (im " + a.optLong("idleSec") + "s)"
						+ (a.optString("task").isEmpty() ? "" : "\n   Viec: " + a.optString("task"));
				Button agentBtn = new Button(activity);
				agentBtn.setAllCaps(false);
				agentBtn.setTextSize(11);
				agentBtn.setText(line + (isCtrl ? "" : "\n   -> Bam de trao quyen CHI HUY"));
				agentBtn.setOnClickListener(v -> {
					coord.forceSwitchController(id, "Nguoi dung trao quyen thu cong");
					Toast.makeText(activity, activity.getString(R.string.studio_switched_controller, id), Toast.LENGTH_SHORT).show();
					if (host != null) host.onRefreshUi();
				});
				root.addView(agentBtn);
			}
		}

		JSONArray locks = roster.optJSONArray("locks");
		TextView tvLocks = new TextView(activity);
		tvLocks.setTextSize(12);
		tvLocks.setPadding(0, (int) (8 * d), 0, (int) (4 * d));
		StringBuilder lsb = new StringBuilder("Khoa tai nguyen dang giu (").append(locks == null ? 0 : locks.length()).append("):\n");
		if (locks != null && locks.length() > 0) {
			for (int i = 0; i < locks.length(); i++) {
				JSONObject lo = locks.optJSONObject(i);
				if (lo == null) continue;
				lsb.append("• ").append(lo.optString("resource")).append(" -> ").append(lo.optString("owner"))
						.append(" (").append(lo.optLong("expiresInSec")).append("s)\n");
			}
		} else {
			lsb.append("— Khong co khoa file/cong cu nao —");
		}
		tvLocks.setText(lsb.toString().trim());
		root.addView(tvLocks);

		JSONArray autos = sched.optJSONArray("automations");
		TextView tvAuto = new TextView(activity);
		tvAuto.setTextSize(12);
		tvAuto.setPadding(0, (int) (8 * d), 0, (int) (4 * d));
		StringBuilder asb = new StringBuilder("Lich tu dong trong APK (").append(autos == null ? 0 : autos.length()).append("):\n");
		if (autos != null) {
			for (int i = 0; i < autos.length(); i++) {
				JSONObject r = autos.optJSONObject(i);
				if (r == null) continue;
				asb.append("• [").append(r.optBoolean("enabled") ? "BAT" : "TAT").append("] ")
						.append(r.optString("name")).append(" (moi ").append(r.optLong("intervalMs") / 1000L).append("s)\n");
			}
		}
		tvAuto.setText(asb.toString().trim());
		root.addView(tvAuto);

		Button btnResetTools = new Button(activity);
		btnResetTools.setAllCaps(false);
		btnResetTools.setText(R.string.studio_reset_tools_btn);
		root.addView(btnResetTools);

		AlertDialog dlg = new AlertDialog.Builder(activity)
				.setTitle(R.string.studio_team_dialog_title)
				.setView(sv)
				.setPositiveButton(R.string.close, null)
				.create();

		btnWakeTest.setOnClickListener(v -> {
			dlg.dismiss();
			if (host != null) host.onRunWakeSelfTest();
		});
		btnSpawn.setOnClickListener(v -> {
			dlg.dismiss();
			if (host != null) host.onSpawnPeerManual();
		});
		btnTeamBus.setOnClickListener(v -> {
			dlg.dismiss();
			showTeamMessagesDialog(activity, host);
		});
		btnResetTools.setOnClickListener(v -> new AlertDialog.Builder(activity)
				.setTitle("Khoi phuc cong cu & cai dat?")
				.setMessage("Thao tac nay dat lai studio/congcu/, script, lich tu dong, cache & cai dat Bridge.\nTUYET DOI GIU NGUYEN: studio/goc/, phien mod, ban xuat & save game.")
				.setPositiveButton("Khoi phuc cong cu", (dlgConfirm, which) -> EXEC.execute(() -> {
					JSONObject res = StudioWorkspaceManager.resetToolsAndSettingsOnly(activity);
					activity.runOnUiThread(() -> {
						Toast.makeText(activity,
								res.optBoolean("ok", false)
										? activity.getString(R.string.studio_reset_tools_done)
										: res.optString("error", "Error"),
								Toast.LENGTH_SHORT).show();
						dlg.dismiss();
						if (host != null) host.onRefreshUi();
					});
				}))
				.setNegativeButton(R.string.CANCEL_CMD, null)
				.show());

		dlg.show();
	}

	public static void showNoticesAndApprovalsDialog(Activity activity, TeamHostActions host) {
		StudioCoordinator coord = StudioCoordinator.getInstance(activity);
		List<JSONObject> approvals = coord.getPendingApprovals();
		List<JSONObject> notices = coord.getNotices();

		float d = activity.getResources().getDisplayMetrics().density;
		int pad = (int) (14 * d);

		ScrollView sv = new ScrollView(activity);
		LinearLayout root = new LinearLayout(activity);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setPadding(pad, pad, pad, pad);
		sv.addView(root);

		TextView tvAprHead = new TextView(activity);
		tvAprHead.setText(activity.getString(R.string.studio_approvals_header, approvals.size()));
		tvAprHead.setTextSize(13);
		root.addView(tvAprHead);

		if (approvals.isEmpty()) {
			TextView empty = new TextView(activity);
			empty.setText(R.string.studio_no_pending_approvals);
			empty.setTextSize(12);
			empty.setPadding(0, (int) (4 * d), 0, (int) (8 * d));
			root.addView(empty);
		} else {
			for (JSONObject apr : approvals) {
				String id = apr.optString("id");
				TextView card = new TextView(activity);
				card.setTextSize(12);
				card.setPadding(0, (int) (6 * d), 0, (int) (4 * d));
				card.setText("• [" + apr.optString("type", "item") + "] "
						+ apr.optString("title") + " (tu " + apr.optString("requestedBy") + ")\n  "
						+ apr.optString("summary"));
				root.addView(card);

				LinearLayout btns = new LinearLayout(activity);
				btns.setOrientation(LinearLayout.HORIZONTAL);
				Button bOk = new Button(activity);
				bOk.setText(R.string.studio_approve_btn);
				bOk.setAllCaps(false);
				Button bNo = new Button(activity);
				bNo.setText(R.string.studio_reject_btn);
				bNo.setAllCaps(false);
				btns.addView(bOk);
				btns.addView(bNo);
				root.addView(btns);

				bOk.setOnClickListener(v -> {
					coord.resolveApproval(id, true);
					bOk.setEnabled(false);
					bNo.setEnabled(false);
					Toast.makeText(activity, R.string.studio_approved_toast, Toast.LENGTH_SHORT).show();
					if (host != null) host.onRefreshUi();
				});
				bNo.setOnClickListener(v -> {
					coord.resolveApproval(id, false);
					bOk.setEnabled(false);
					bNo.setEnabled(false);
					if (host != null) host.onRefreshUi();
				});
			}
		}

		TextView tvNotHead = new TextView(activity);
		tvNotHead.setText(R.string.studio_notices_header);
		tvNotHead.setTextSize(13);
		tvNotHead.setPadding(0, (int) (10 * d), 0, (int) (4 * d));
		root.addView(tvNotHead);

		if (notices.isEmpty()) {
			TextView emptyN = new TextView(activity);
			emptyN.setText("—");
			root.addView(emptyN);
		} else {
			StringBuilder nsb = new StringBuilder();
			int max = Math.min(20, notices.size());
			for (int i = 0; i < max; i++) {
				JSONObject n = notices.get(i);
				nsb.append("[").append(n.optString("ts")).append("] [")
						.append(n.optString("level")).append("] ")
						.append(n.optString("message")).append('\n');
			}
			TextView tvList = new TextView(activity);
			tvList.setTextSize(11);
			tvList.setText(nsb.toString().trim());
			tvList.setTextIsSelectable(true);
			root.addView(tvList);
		}

		new AlertDialog.Builder(activity)
				.setTitle(R.string.studio_notices_title)
				.setView(sv)
				.setPositiveButton(R.string.close, null)
				.show();
	}
}
