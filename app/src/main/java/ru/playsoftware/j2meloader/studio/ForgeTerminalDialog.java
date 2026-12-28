package ru.playsoftware.j2meloader.studio;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal on-device terminal dialog backed by ForgeTerminal (no external deps). */
public final class ForgeTerminalDialog {
	private static final ExecutorService WORKERS = Executors.newCachedThreadPool();

	private ForgeTerminalDialog() {
	}

	public static void show(Context context) {
		float density = context.getResources().getDisplayMetrics().density;
		int pad = (int) (12 * density);

		LinearLayout root = new LinearLayout(context);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setPadding(pad, pad, pad, pad);
		root.setBackgroundColor(Color.parseColor("#10141B"));

		TextView header = new TextView(context);
		header.setText("Perchance Forge X — Terminal\nCWD = emulator workspace · gõ 'help'");
		header.setTextColor(Color.parseColor("#80CBC4"));
		header.setTextSize(12);
		root.addView(header);

		ScrollView scroll = new ScrollView(context);
		TextView output = new TextView(context);
		output.setTextColor(Color.parseColor("#ECEFF1"));
		output.setTextSize(12);
		output.setTypeface(android.graphics.Typeface.MONOSPACE);
		output.setTextIsSelectable(true);
		scroll.addView(output);
		LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
				LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
		scrollParams.topMargin = pad;
		scrollParams.bottomMargin = pad;
		root.addView(scroll, scrollParams);

		LinearLayout row = new LinearLayout(context);
		row.setOrientation(LinearLayout.HORIZONTAL);
		row.setGravity(Gravity.CENTER_VERTICAL);

		EditText input = new EditText(context);
		input.setHint("ls");
		input.setSingleLine(true);
		input.setTextColor(Color.WHITE);
		input.setTextSize(13);
		LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
				0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
		row.addView(input, inputParams);

		Button runBtn = new Button(context);
		runBtn.setText("Run");
		runBtn.setTextAllCaps(false);
		row.addView(runBtn);

		Button closeBtn = new Button(context);
		closeBtn.setText("✕");
		closeBtn.setMinWidth(0);
		row.addView(closeBtn);
		root.addView(row);

		AlertDialog dialog = new AlertDialog.Builder(context)
				.setTitle("Terminal")
				.setView(root)
				.create();

		Runnable execute = () -> {
			String cmd = input.getText().toString().trim();
			if (TextUtils.isEmpty(cmd)) return;
			append(output, scroll, "$ " + cmd + "\n");
			input.setText("");
			runBtn.setEnabled(false);
			WORKERS.execute(() -> {
				JSONObject res = ForgeTerminal.run(context, cmd);
				String stdout = res.optString("stdout", "");
				String stderr = res.optString("stderr", "");
				int code = res.optInt("exitCode", 0);
				String text = stdout + (stderr.isEmpty() ? "" : stderr)
						+ (code == 0 ? "" : "[exit " + code + "]\n");
				if (dialog.isShowing()) {
					new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
						append(output, scroll, text);
						runBtn.setEnabled(true);
					});
				}
			});
		};

		runBtn.setOnClickListener(v -> execute.run());
		input.setOnEditorActionListener((v, actionId, event) -> {
			execute.run();
			return true;
		});
		closeBtn.setOnClickListener(v -> dialog.dismiss());

		append(output, scroll, ForgeTerminal.run(context, "help").optString("stdout", ""));
		dialog.show();
	}

	private static void append(TextView output, ScrollView scroll, String text) {
		String current = output.getText().toString();
		if (current.length() > 24000) {
			current = current.substring(current.length() - 16000);
		}
		output.setText(current + text);
		scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
	}
}
