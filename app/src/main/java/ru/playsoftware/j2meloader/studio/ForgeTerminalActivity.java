package ru.playsoftware.j2meloader.studio;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

/** Full interactive Termux-like terminal (PTY + TerminalView) for Perchance Forge X. */
public class ForgeTerminalActivity extends Activity implements TerminalSessionClient, TerminalViewClient {
	private LinearLayout root;
	private TerminalView terminalView;
	private LinearLayout installOverlay;
	private TextView statusText;
	private ProgressBar progressBar;
	private TerminalSession session;
	private final Handler ui = new Handler(Looper.getMainLooper());

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		float d = getResources().getDisplayMetrics().density;
		int pad = (int) (8 * d);

		root = new LinearLayout(this);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setBackgroundColor(0xFF0B0F14);

		LinearLayout bar = new LinearLayout(this);
		bar.setOrientation(LinearLayout.HORIZONTAL);
		bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
		bar.setPadding(pad, pad, pad, pad);
		bar.setBackgroundColor(0xFF151B24);

		statusText = new TextView(this);
		statusText.setText("Perchance Forge X — Terminal");
		statusText.setTextColor(0xFF80CBC4);
		statusText.setTextSize(12);
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		bar.addView(statusText, lp);

		Button restartBtn = new Button(this);
		restartBtn.setText("⟳");
		restartBtn.setMinWidth(0);
		restartBtn.setOnClickListener(v -> startSession(true));
		bar.addView(restartBtn);

		Button closeBtn = new Button(this);
		closeBtn.setText("✕");
		closeBtn.setMinWidth(0);
		closeBtn.setOnClickListener(v -> finish());
		bar.addView(closeBtn);
		root.addView(bar);

		terminalView = new TerminalView(this, null);
		terminalView.setTerminalViewClient(this);
		terminalView.setTextSize(13);
		root.addView(terminalView, new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

		installOverlay = new LinearLayout(this);
		installOverlay.setOrientation(LinearLayout.VERTICAL);
		installOverlay.setGravity(android.view.Gravity.CENTER);
		installOverlay.setBackgroundColor(0xE610141B);
		installOverlay.setPadding(pad * 3, pad * 3, pad * 3, pad * 3);
		TextView installLabel = new TextView(this);
		installLabel.setText("Installing Termux userland (bash, apt, coreutils, curl…)\n"
				+ "Download ~37 MB once, verify SHA-256, extract into app-private storage.");
		installLabel.setTextColor(0xFFECEFF1);
		installLabel.setTextSize(13);
		installLabel.setGravity(android.view.Gravity.CENTER);
		installOverlay.addView(installLabel);
		progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
		progressBar.setMax(100);
		LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		pbLp.topMargin = pad * 2;
		installOverlay.addView(progressBar, pbLp);
		root.addView(installOverlay, new LinearLayout.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

		setContentView(root);
		boot();
	}

	private void boot() {
		if (ForgeUserland.isInstalled(this)) {
			installOverlay.setVisibility(View.GONE);
			startSession(false);
			return;
		}
		installOverlay.setVisibility(View.VISIBLE);
		progressBar.setProgress(0);
		new Thread(() -> {
			try {
				ForgeUserland.install(this, (stage, percent) -> ui.post(() -> {
					progressBar.setProgress(percent);
					statusText.setText("Bootstrap: " + stage + " " + percent + "%");
				}));
				ui.post(() -> {
					installOverlay.setVisibility(View.GONE);
					Toast.makeText(this, "Termux userland ready", Toast.LENGTH_SHORT).show();
					startSession(false);
				});
			} catch (Exception e) {
				ui.post(() -> {
					statusText.setText("Bootstrap failed: " + e.getMessage());
					Toast.makeText(this, "Bootstrap failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
					startSession(false);
				});
			}
		}, "ForgeBootstrap").start();
	}

	private void startSession(boolean forceRestart) {
		if (session != null && !forceRestart) {
			terminalView.attachSession(session);
			return;
		}
		if (session != null) {
			session.finishIfRunning();
		}
		boolean full = ForgeUserland.isInstalled(this);
		String shell = full
				? new java.io.File(ForgeUserland.getPrefix(this), "bin/bash").getAbsolutePath()
				: "/system/bin/sh";
		String[] args = full ? new String[]{"-l"} : new String[0];
		String cwd = full ? ForgeUserland.getHome(this).getAbsolutePath()
				: ForgeUserland.getRoot(this).getAbsolutePath();
		String[] env = ForgeUserland.buildEnv(this);
		session = new TerminalSession(shell, cwd, args, env, null, this);
		terminalView.attachSession(session);
		statusText.setText(full ? "ForgeX Termux · " + ForgeUserland.getPrefix(this).getAbsolutePath()
				: "Fallback sh · install bootstrap for bash/apt/python");
	}

	@Override
	protected void onResume() {
		super.onResume();
		if (terminalView != null) terminalView.setTerminalCursorBlinkerState(true, true);
	}

	@Override
	protected void onPause() {
		if (terminalView != null) terminalView.setTerminalCursorBlinkerState(false, false);
		super.onPause();
	}

	@Override
	protected void onDestroy() {
		if (session != null) session.finishIfRunning();
		super.onDestroy();
	}

	// ---- TerminalSessionClient ----
	@Override public void onTextChanged(@NonNull TerminalSession s) { terminalView.invalidate(); }
	@Override public void onTitleChanged(@NonNull TerminalSession s) {}
	@Override public void onSessionFinished(@NonNull TerminalSession s) {
		ui.post(() -> statusText.setText("Session exited (" + s.getExitStatus() + ") — ⟳ to restart"));
	}
	@Override public void onCopyTextToClipboard(@NonNull TerminalSession s, String text) {
		ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
		if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("terminal", text));
	}
	@Override public void onPasteTextFromClipboard(@Nullable TerminalSession s) {
		ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
		if (cm == null || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return;
		CharSequence text = cm.getPrimaryClip().getItemAt(0).getText();
		if (text != null && session != null) {
			byte[] bytes = text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
			session.write(bytes, 0, bytes.length);
		}
	}
	@Override public void onBell(@NonNull TerminalSession s) {}
	@Override public void onColorsChanged(@NonNull TerminalSession s) {}
	@Override public void onTerminalCursorStateChange(boolean state) {}
	@Override public void setTerminalShellPid(@NonNull TerminalSession s, int pid) {}
	@Override public Integer getTerminalCursorStyle() { return 0; }
	@Override public boolean hasLogLevelDebug() { return false; }
	@Override public boolean hasLogLevelVerbose() { return false; }

	// ---- TerminalViewClient ----
	@Override public float onScale(float scale) { return scale; }
	@Override public void onSingleTapUp(MotionEvent e) {}
	@Override public boolean shouldBackButtonBeMappedToEscape() { return true; }
	@Override public boolean shouldEnforceCharBasedInput() { return false; }
	@Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
	@Override public boolean isTerminalViewSelected() { return true; }
	@Override public void copyModeChanged(boolean copyMode) {}
	@Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) { return false; }
	@Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
	@Override public boolean onLongPress(MotionEvent event) { return false; }
	@Override public boolean readControlKey() { return false; }
	@Override public boolean readAltKey() { return false; }
	@Override public boolean readShiftKey() { return false; }
	@Override public boolean readFnKey() { return false; }
	@Override public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) { return false; }
	@Override public void onEmulatorSet() {
		terminalView.setTerminalCursorBlinkerState(true, true);
	}

	@Override public void logError(String tag, String message) { android.util.Log.e(tag, message); }
	@Override public void logWarn(String tag, String message) { android.util.Log.w(tag, message); }
	@Override public void logInfo(String tag, String message) { android.util.Log.i(tag, message); }
	@Override public void logDebug(String tag, String message) {}
	@Override public void logVerbose(String tag, String message) {}
	@Override public void logStackTraceWithMessage(String tag, String message, Exception e) { android.util.Log.e(tag, message, e); }
	@Override public void logStackTrace(String tag, Exception e) { android.util.Log.e(tag, "", e); }
}
