package ru.playsoftware.j2meloader.studio;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.os.Environment;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

import ru.playsoftware.j2meloader.config.Config;

/** Trinh duyet file: xem theo tung cap, sua file chu, kho tai nguyen. */
class StudioFilePanel extends LinearLayout {
	interface Installer {
		void accept(File f);
	}

	private static final int MAX_EDIT = 256 * 1024;
	private final LinearLayout list;
	private final TextView path;
	private final Installer installer;
	private File root;
	private File dir;

	StudioFilePanel(Context c, Installer installer, Runnable importer) {
		super(c);
		this.installer = installer;
		setOrientation(VERTICAL);
		setBackgroundColor(Color.parseColor("#FF12141A"));
		setClickable(true);

		LinearLayout roots = new LinearLayout(c);
		button(roots, "Dự án", () -> openRoot(new File(Config.getEmulatorDir())));
		button(roots, "Tài nguyên", () -> openRoot(resourceDir()));
		button(roots, "App", () -> openRoot(c.getExternalFilesDir(null)));
		button(roots, "Bộ nhớ máy", () -> openRoot(Environment.getExternalStorageDirectory()));
		HorizontalScrollView hs = new HorizontalScrollView(c);
		hs.addView(roots);
		addView(hs);

		path = new TextView(c);
		path.setTextColor(Color.parseColor("#B0BEC5"));
		path.setPadding(24, 8, 24, 8);
		addView(path);

		ScrollView sv = new ScrollView(c);
		list = new LinearLayout(c);
		list.setOrientation(VERTICAL);
		sv.addView(list);
		addView(sv, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

		LinearLayout actions = new LinearLayout(c);
		button(actions, "Nhập file", importer);
		button(actions, "Tạo file", this::newFile);
		button(actions, "Làm mới", this::refresh);
		addView(actions);
		root = dir = resourceDir();
	}

	static File resourceDir() {
		File d = new File(StageManager.getStudioRootDir(), "tai-nguyen");
		d.mkdirs();
		return d;
	}

	File currentDir() {
		return dir;
	}

	private void button(LinearLayout parent, String text, Runnable action) {
		Button b = new Button(getContext());
		b.setText(text);
		b.setAllCaps(false);
		b.setOnClickListener(v -> action.run());
		parent.addView(b);
	}

	private void openRoot(File f) {
		if (f == null) return;
		root = dir = f;
		refresh();
	}

	private void row(String text, Runnable action) {
		TextView t = new TextView(getContext());
		t.setText(text);
		t.setTextSize(15);
		t.setTextColor(Color.WHITE);
		t.setGravity(Gravity.CENTER_VERTICAL);
		t.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
		t.setPadding(24, 8, 24, 8);
		t.setOnClickListener(v -> action.run());
		list.addView(t);
	}

	void refresh() {
		path.setText(dir.getAbsolutePath());
		list.removeAllViews();
		if (!dir.equals(root)) row("⬆  Lên thư mục trên", () -> {
			dir = dir.getParentFile();
			refresh();
		});
		File[] files = dir.listFiles();
		if (files == null) {
			row("Không đọc được. Hãy cấp quyền bộ nhớ cho app.", this::refresh);
			return;
		}
		if (files.length == 0) row("Thư mục trống", this::refresh);
		Arrays.sort(files, (a, b) -> a.isDirectory() != b.isDirectory()
				? (a.isDirectory() ? -1 : 1) : a.getName().compareToIgnoreCase(b.getName()));
		for (File f : files) {
			row((f.isDirectory() ? "📁  " : "📄  ") + f.getName(), () -> open(f));
		}
	}

	private void open(File f) {
		if (f.isDirectory()) {
			dir = f;
			refresh();
			return;
		}
		String n = f.getName().toLowerCase(Locale.US);
		if (n.endsWith(".jar") || n.endsWith(".kjx")) {
			new AlertDialog.Builder(getContext()).setTitle(f.getName())
					.setPositiveButton("Cài game", (d, w) -> installer.accept(f))
					.setNegativeButton("Đóng", null).show();
			return;
		}
		if (f.length() > MAX_EDIT) {
			toast("File lớn hơn 256 KB, không sửa trong app");
			return;
		}
		try (InputStream in = new FileInputStream(f)) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buf = new byte[8192];
			for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
			String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
			// File nhi phan hoac khong phai UTF-8: khong cho sua de tranh lam hong
			if (text.indexOf(0) >= 0 || text.indexOf('\uFFFD') >= 0) {
				toast("Không phải file chữ UTF-8");
				return;
			}
			edit(f, text);
		} catch (IOException e) {
			toast("Không mở được: " + e.getMessage());
		}
	}

	private void edit(File f, String text) {
		EditText e = new EditText(getContext());
		e.setText(text);
		e.setTextSize(13);
		e.setGravity(Gravity.TOP);
		e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
				| InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
		new AlertDialog.Builder(getContext()).setTitle(f.getName()).setView(e)
				.setCancelable(false)
				.setPositiveButton("Lưu", (d, w) -> {
					try (FileOutputStream out = new FileOutputStream(f)) {
						out.write(e.getText().toString().getBytes(StandardCharsets.UTF_8));
						toast("Đã lưu");
					} catch (IOException ex) {
						toast("Không lưu được: " + ex.getMessage());
					}
				})
				.setNegativeButton("Đóng", null).show();
	}

	private void newFile() {
		EditText e = new EditText(getContext());
		e.setHint("ten-file.txt");
		new AlertDialog.Builder(getContext()).setTitle("Tạo file").setView(e)
				.setPositiveButton("Tạo", (d, w) -> {
					String n = new File(e.getText().toString().trim()).getName();
					if (n.isEmpty()) return;
					try {
						if (!new File(dir, n).createNewFile()) toast("Không tạo được (đã có?)");
					} catch (IOException ex) {
						toast(ex.getMessage());
					}
					refresh();
				})
				.setNegativeButton("Đóng", null).show();
	}

	private void toast(String s) {
		Toast.makeText(getContext(), s, Toast.LENGTH_SHORT).show();
	}
}
