package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import org.json.JSONArray;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Displayable;
import javax.microedition.shell.MicroActivity;

public class StudioHoldOverlay extends LinearLayout {
	private static final String[] DEFAULT_KEYS = {
			"UP", "DOWN", "LEFT", "RIGHT", "FIRE", "SOFT_LEFT", "SOFT_RIGHT", "1", "3", "5", "7", "9", "0"
	};

	private final Map<Integer, Boolean> latchedStates = new LinkedHashMap<>();
	private final Map<Integer, Button> buttonViews = new LinkedHashMap<>();
	private LinearLayout rowLayout;
	private MicroActivity hostActivity;
	private String[] configuredKeys = DEFAULT_KEYS;

	public StudioHoldOverlay(Context context) {
		super(context);
		init(context);
	}

	public StudioHoldOverlay(Context context, AttributeSet attrs) {
		super(context, attrs);
		init(context);
	}

	private void init(Context context) {
		setOrientation(HORIZONTAL);
		setGravity(Gravity.CENTER_VERTICAL);
		float d = context.getResources().getDisplayMetrics().density;
		setPadding((int) (6 * d), (int) (4 * d), (int) (6 * d), (int) (4 * d));
		setBackgroundColor(0x8810141B);

		Button btnReleaseAll = new Button(context);
		btnReleaseAll.setText("Nha het");
		btnReleaseAll.setAllCaps(false);
		btnReleaseAll.setTextSize(10f);
		btnReleaseAll.setTextColor(Color.WHITE);
		stylePill(btnReleaseAll, 0xFFB71C1C, d);
		LayoutParams rlp = new LayoutParams(LayoutParams.WRAP_CONTENT, (int) (32 * d));
		rlp.setMargins(0, 0, (int) (6 * d), 0);
		btnReleaseAll.setLayoutParams(rlp);
		btnReleaseAll.setPadding((int) (8 * d), 0, (int) (8 * d), 0);
		btnReleaseAll.setMinWidth(0);
		btnReleaseAll.setMinimumWidth(0);
		btnReleaseAll.setOnClickListener(v -> releaseAll());
		addView(btnReleaseAll);

		HorizontalScrollView hsv = new HorizontalScrollView(context);
		hsv.setHorizontalScrollBarEnabled(false);
		hsv.setLayoutParams(new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
		rowLayout = new LinearLayout(context);
		rowLayout.setOrientation(HORIZONTAL);
		hsv.addView(rowLayout);
		addView(hsv);

		rebuildButtons();
	}

	public void bindActivity(MicroActivity activity) {
		this.hostActivity = activity;
	}

	public void setVisibleAndButtons(boolean visible, JSONArray buttons) {
		if (buttons != null && buttons.length() > 0) {
			String[] next = new String[buttons.length()];
			for (int i = 0; i < buttons.length(); i++) {
				next[i] = buttons.optString(i, "").trim().toUpperCase(Locale.US);
			}
			configuredKeys = next;
			rebuildButtons();
		}
		if (!visible) {
			releaseAll();
		}
		setVisibility(visible ? View.VISIBLE : View.GONE);
	}

	public void toggleVisibility() {
		boolean show = getVisibility() != View.VISIBLE;
		setVisibleAndButtons(show, null);
	}

	public void releaseAll() {
		Displayable current = hostActivity != null ? hostActivity.getCurrent() : null;
		for (Map.Entry<Integer, Boolean> e : latchedStates.entrySet()) {
			if (Boolean.TRUE.equals(e.getValue())) {
				e.setValue(false);
				if (current instanceof Canvas) {
					((Canvas) current).postKeyReleased(e.getKey());
				}
			}
		}
		refreshAllStyles();
	}

	public JSONArray getLatchedNames() {
		JSONArray arr = new JSONArray();
		for (Map.Entry<Integer, Button> e : buttonViews.entrySet()) {
			if (Boolean.TRUE.equals(latchedStates.get(e.getKey()))) {
				arr.put(e.getValue().getText().toString());
			}
		}
		return arr;
	}

	private void rebuildButtons() {
		if (rowLayout == null) return;
		releaseAll();
		rowLayout.removeAllViews();
		buttonViews.clear();
		latchedStates.clear();

		float d = getResources().getDisplayMetrics().density;
		for (String keyLabel : configuredKeys) {
			if (keyLabel == null || keyLabel.isEmpty()) continue;
			int keyCode = mapKeyName(keyLabel);
			if (keyCode == Integer.MIN_VALUE) continue;
			Button b = new Button(getContext());
			b.setText(shortLabel(keyLabel));
			b.setAllCaps(false);
			b.setTextSize(10f);
			b.setTextColor(Color.WHITE);
			b.setMinWidth((int) (36 * d));
			b.setMinimumWidth((int) (36 * d));
			b.setPadding((int) (7 * d), 0, (int) (7 * d), 0);
			LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, (int) (32 * d));
			lp.setMargins(0, 0, (int) (5 * d), 0);
			b.setLayoutParams(lp);
			latchedStates.put(keyCode, false);
			buttonViews.put(keyCode, b);
			styleButton(b, false, d);

			b.setOnClickListener(v -> toggleKey(keyCode));
			rowLayout.addView(b);
		}
	}

	private void toggleKey(int keyCode) {
		Displayable current = hostActivity != null ? hostActivity.getCurrent() : null;
		boolean wasLatched = Boolean.TRUE.equals(latchedStates.get(keyCode));
		boolean next = !wasLatched;
		latchedStates.put(keyCode, next);
		if (current instanceof Canvas) {
			Canvas c = (Canvas) current;
			if (next) {
				c.postKeyPressed(keyCode);
			} else {
				c.postKeyReleased(keyCode);
			}
		}
		Button b = buttonViews.get(keyCode);
		if (b != null) {
			styleButton(b, next, getResources().getDisplayMetrics().density);
		}
	}

	private void refreshAllStyles() {
		float d = getResources().getDisplayMetrics().density;
		for (Map.Entry<Integer, Button> e : buttonViews.entrySet()) {
			boolean latched = Boolean.TRUE.equals(latchedStates.get(e.getKey()));
			styleButton(e.getValue(), latched, d);
		}
	}

	private static void styleButton(Button b, boolean latched, float d) {
		stylePill(b, latched ? 0xFF00897B : 0xFF2B3240, d);
	}

	private static void stylePill(Button b, int color, float d) {
		GradientDrawable gd = new GradientDrawable();
		gd.setColor(color);
		gd.setCornerRadius(6 * d);
		gd.setStroke((int) (1 * d), 0x66FFFFFF);
		b.setBackground(gd);
	}

	private static String shortLabel(String k) {
		if ("SOFT_LEFT".equals(k)) return "SL";
		if ("SOFT_RIGHT".equals(k)) return "SR";
		return k;
	}

	private static int mapKeyName(String name) {
		switch (name) {
			case "UP": return Canvas.KEY_UP;
			case "DOWN": return Canvas.KEY_DOWN;
			case "LEFT": return Canvas.KEY_LEFT;
			case "RIGHT": return Canvas.KEY_RIGHT;
			case "FIRE":
			case "OK": return Canvas.KEY_FIRE;
			case "SOFT_LEFT":
			case "SL": return Canvas.KEY_SOFT_LEFT;
			case "SOFT_RIGHT":
			case "SR": return Canvas.KEY_SOFT_RIGHT;
			case "*": return Canvas.KEY_STAR;
			case "#": return Canvas.KEY_POUND;
			case "0": return Canvas.KEY_NUM0;
			case "1": return Canvas.KEY_NUM1;
			case "2": return Canvas.KEY_NUM2;
			case "3": return Canvas.KEY_NUM3;
			case "4": return Canvas.KEY_NUM4;
			case "5": return Canvas.KEY_NUM5;
			case "6": return Canvas.KEY_NUM6;
			case "7": return Canvas.KEY_NUM7;
			case "8": return Canvas.KEY_NUM8;
			case "9": return Canvas.KEY_NUM9;
			default: return Integer.MIN_VALUE;
		}
	}
}
