package ru.playsoftware.j2meloader.studio;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;

/** Khoa thao tac tay khi AI dang choi. Trang thai nam trong tien trinh :midlet. */
public final class ObserverLock {
	private static final long IDLE_UNLOCK_MS = 12000;

	private final Activity activity;
	private final Handler handler = new Handler(Looper.getMainLooper());
	private final Button banner;
	private final Runnable refresh = this::update;
	private volatile boolean userTookOver;
	private long lockedUntil;
	private boolean injecting;

	public ObserverLock(Activity activity) {
		this.activity = activity;
		banner = new Button(activity);
		banner.setAllCaps(false);
		banner.setBackgroundColor(0xCC000000);
		banner.setTextColor(Color.WHITE);
		banner.setFocusable(false);
		banner.setVisibility(View.GONE);
		banner.setOnClickListener(v -> {
			userTookOver = !userTookOver;
			lockedUntil = 0;
			update();
		});
		FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
				Gravity.TOP | Gravity.CENTER_HORIZONTAL);
		lp.topMargin = (int) (48 * activity.getResources().getDisplayMetrics().density);
		activity.addContentView(banner, lp);
	}

	/** Goi tu luong agent truoc va sau moi lenh dieu khien cua AI. */
	public void onAiInput() {
		if (userTookOver) {
			throw new IllegalStateException("Nguoi dung da gianh lai quyen. Khong thu lai; hay cho.");
		}
		handler.post(() -> {
			if (userTookOver) {
				return;
			}
			boolean wasLocked = isLocked();
			lockedUntil = SystemClock.uptimeMillis() + IDLE_UNLOCK_MS;
			if (!wasLocked) {
				// huy cu chi nguoi dung dang giu do
				long now = SystemClock.uptimeMillis();
				MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
				activity.getWindow().superDispatchTouchEvent(cancel);
				cancel.recycle();
			}
			update();
		});
	}

	/** Chi goi tren luong UI: cho phim do AI bom di qua khoa. */
	public void injectKey(KeyEvent event) {
		injecting = true;
		try {
			activity.dispatchKeyEvent(event);
		} finally {
			injecting = false;
		}
	}

	private boolean isLocked() {
		return !userTookOver && SystemClock.uptimeMillis() < lockedUntil;
	}

	public boolean blocksKey(KeyEvent event) {
		int code = event.getKeyCode();
		return !injecting && isLocked()
				&& code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN;
	}

	public boolean blocksTouch(MotionEvent event) {
		if (!isLocked()) {
			return false;
		}
		int[] pos = new int[2];
		banner.getLocationOnScreen(pos);
		Rect r = new Rect(pos[0], pos[1], pos[0] + banner.getWidth(), pos[1] + banner.getHeight());
		return !r.contains((int) event.getRawX(), (int) event.getRawY());
	}

	private void update() {
		handler.removeCallbacks(refresh);
		if (userTookOver) {
			banner.setText("Bạn đang điều khiển · Chạm để cho AI chơi lại");
			banner.setVisibility(View.VISIBLE);
		} else if (isLocked()) {
			banner.setText("AI đang điều khiển · Chạm để giành lại quyền");
			banner.setVisibility(View.VISIBLE);
			handler.postAtTime(refresh, lockedUntil + 50);
		} else {
			banner.setVisibility(View.GONE);
		}
	}
}
