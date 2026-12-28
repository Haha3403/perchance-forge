package ru.playsoftware.j2meloader.studio;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Process;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class CrashReportActivity extends Activity {
	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		String text = getIntent().getStringExtra("crash_text");
		if (text == null || text.isEmpty()) {
			text = StudioCrashReporter.readLastCrash(this);
		}
		if (text == null || text.isEmpty()) {
			text = "Chưa có lỗi crash nào được ghi lại.";
		}
		final String reportText = text;
		LinearLayout root = new LinearLayout(this);
		root.setOrientation(LinearLayout.VERTICAL);
		root.setBackgroundColor(0xFF16181F);
		root.setPadding(24, 24, 24, 24);

		TextView title = new TextView(this);
		title.setText("Forge VN bị lỗi (crash)");
		title.setTextColor(0xFFFF6E6E);
		title.setTextSize(18);
		root.addView(title);

		TextView hint = new TextView(this);
		hint.setText("Chạm 'Sao chép lỗi' rồi gửi cho AI để sửa. File: /sdcard/J2ME-Studio/crash-last.txt");
		hint.setTextColor(0xFFB0BEC5);
		hint.setTextSize(12);
		root.addView(hint);

		ScrollView scroll = new ScrollView(this);
		TextView details = new TextView(this);
		details.setText(text);
		details.setTextColor(0xFFECEFF1);
		details.setTextSize(11);
		scroll.addView(details);
		root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

		LinearLayout buttons = new LinearLayout(this);
		Button copyBtn = new Button(this);
		copyBtn.setText("Sao chép lỗi");
		copyBtn.setOnClickListener(v -> {
			try {
				ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
				if (cm != null) {
					cm.setPrimaryClip(ClipData.newPlainText("forge-vn-crash", reportText));
				}
				Toast.makeText(this, "Đã sao chép lỗi", Toast.LENGTH_SHORT).show();
			} catch (Exception ignored) {
			}
		});
		Button closeBtn = new Button(this);
		closeBtn.setText("Đóng Forge VN");
		closeBtn.setOnClickListener(v -> {
			finish();
			Process.killProcess(Process.myPid());
		});
		buttons.addView(copyBtn, new LinearLayout.LayoutParams(0, -1, 1f));
		buttons.addView(closeBtn, new LinearLayout.LayoutParams(0, -1, 1f));
		root.addView(buttons);
		setContentView(root);
	}
}
