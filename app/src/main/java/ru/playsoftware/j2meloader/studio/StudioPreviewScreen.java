package ru.playsoftware.j2meloader.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Hien hinh game (tien trinh :midlet) ngay trong tab Xem truoc va chuyen cham tay sang game. */
@SuppressLint("ViewConstructor")
class StudioPreviewScreen extends FrameLayout {
	private final ImageView image;
	private final TextView empty;
	private final ExecutorService frames = Executors.newSingleThreadExecutor();
	private final ExecutorService touches = Executors.newSingleThreadExecutor();
	private boolean busy;
	private long lastMove;

	private final Runnable tick = new Runnable() {
		@Override
		public void run() {
			if (isShown() && getWindowVisibility() == VISIBLE && !busy) {
				busy = true;
				frames.execute(StudioPreviewScreen.this::fetch);
			}
			postDelayed(this, 120);
		}
	};

	@SuppressLint("ClickableViewAccessibility")
	StudioPreviewScreen(Context c) {
		super(c);
		setBackgroundColor(Color.BLACK);
		image = new ImageView(c);
		image.setScaleType(ImageView.ScaleType.FIT_CENTER);
		addView(image, new LayoutParams(-1, -1));
		empty = new TextView(c);
		empty.setText("Chưa có hình game. Vào Thư mục → default_game.jar để cài, rồi AI bấm launch() là game hiện ngay ở đây.");
		empty.setTextColor(Color.WHITE);
		empty.setGravity(Gravity.CENTER);
		empty.setPadding(32, 32, 32, 32);
		addView(empty, new LayoutParams(-1, -1));
		image.setOnTouchListener((v, e) -> {
			touch(e);
			return true;
		});
	}

	@Override
	protected void onAttachedToWindow() {
		super.onAttachedToWindow();
		post(tick);
	}

	@Override
	protected void onDetachedFromWindow() {
		removeCallbacks(tick);
		super.onDetachedFromWindow();
	}

	private void fetch() {
		Bitmap bmp = null;
		try {
			JSONObject res = new JSONObject(StudioBridgeServer.getInstance(getContext())
					.forwardToMidlet("POST", "/frame", "{}", 2000));
			if (res.optBoolean("ok")) {
				byte[] data = Base64.decode(res.getString("jpeg"), Base64.DEFAULT);
				bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
			}
		} catch (Exception ignored) {
			// chua co game dang chay
		}
		final Bitmap frame = bmp;
		post(() -> {
			busy = false;
			empty.setVisibility(frame == null ? VISIBLE : GONE);
			if (frame == null) {
				image.setImageDrawable(null);
			} else {
				BitmapDrawable d = new BitmapDrawable(getResources(), frame);
				d.setFilterBitmap(false);
				image.setImageDrawable(d);
			}
		});
	}

	private void touch(MotionEvent e) {
		if (image.getDrawable() == null) return;
		String action;
		switch (e.getActionMasked()) {
			case MotionEvent.ACTION_DOWN:
				action = "down";
				break;
			case MotionEvent.ACTION_MOVE:
				if (e.getEventTime() - lastMove < 50) return;
				lastMove = e.getEventTime();
				action = "move";
				break;
			case MotionEvent.ACTION_UP:
			case MotionEvent.ACTION_CANCEL:
				action = "up";
				break;
			default:
				return;
		}
		float[] p = {e.getX(), e.getY()};
		android.graphics.Matrix inverse = new android.graphics.Matrix();
		image.getImageMatrix().invert(inverse);
		inverse.mapPoints(p);
		float rx = Math.max(0, Math.min(1, p[0] / image.getDrawable().getIntrinsicWidth()));
		float ry = Math.max(0, Math.min(1, p[1] / image.getDrawable().getIntrinsicHeight()));
		String body = "{\"action\":\"" + action + "\",\"rx\":" + rx + ",\"ry\":" + ry + "}";
		touches.execute(() -> {
			try {
				StudioBridgeServer.getInstance(getContext()).forwardToMidlet("POST", "/user_touch", body, 2000);
			} catch (Exception ignored) {
			}
		});
	}
}
