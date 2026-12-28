package ru.playsoftware.j2meloader.studio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import ru.playsoftware.j2meloader.R;

public class StudioBackgroundService extends Service {
	private static final String CHANNEL_ID = "j2me_forge_studio_bg";
	private static final int NOTIFICATION_ID = 38921;
	public static final String ACTION_START = "ru.playsoftware.j2meloader.studio.BG_START";
	public static final String ACTION_STOP = "ru.playsoftware.j2meloader.studio.BG_STOP";
	public static final String ACTION_EMERGENCY_STOP = "ru.playsoftware.j2meloader.studio.BG_EMERGENCY_STOP";

	private PowerManager.WakeLock wakeLock;
	private static volatile boolean running;

	public static boolean isRunning() {
		return running;
	}

	public static void startIfEnabled(Context context) {
		if (context == null || !StudioPreferences.isBgServiceEnabled(context)) {
			return;
		}
		Intent intent = new Intent(context, StudioBackgroundService.class);
		intent.setAction(ACTION_START);
		try {
			ContextCompat.startForegroundService(context, intent);
		} catch (Exception ignored) {
		}
	}

	public static void stopService(Context context) {
		if (context == null) {
			return;
		}
		Intent intent = new Intent(context, StudioBackgroundService.class);
		intent.setAction(ACTION_STOP);
		try {
			context.stopService(intent);
		} catch (Exception ignored) {
		}
	}

	@Override
	public void onCreate() {
		super.onCreate();
		running = true;
		ensureChannel();
		acquireWakeLock();
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		String action = intent != null ? intent.getAction() : ACTION_START;
		if (ACTION_STOP.equals(action)) {
			stopSelf();
			return START_NOT_STICKY;
		}
		if (ACTION_EMERGENCY_STOP.equals(action)) {
			StudioBridgeServer.getInstance(this).triggerEmergencyStop();
			StudioCoordinator.getInstance(this).addNotice("ERROR",
					getString(R.string.studio_stopped_toast));
			stopSelf();
			return START_NOT_STICKY;
		}
		Notification notification = buildNotification();
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
		} else {
			startForeground(NOTIFICATION_ID, notification);
		}
		return START_STICKY;
	}

	@Override
	public void onDestroy() {
		running = false;
		releaseWakeLock();
		super.onDestroy();
	}

	@Nullable
	@Override
	public IBinder onBind(Intent intent) {
		return null;
	}

	private void ensureChannel() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			NotificationManager nm = getSystemService(NotificationManager.class);
			if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
				NotificationChannel channel = new NotificationChannel(
						CHANNEL_ID,
						getString(R.string.studio_bg_channel_name),
						NotificationManager.IMPORTANCE_LOW);
				channel.setDescription(getString(R.string.studio_bg_channel_desc));
				nm.createNotificationChannel(channel);
			}
		}
	}

	private Notification buildNotification() {
		Intent openIntent = new Intent(this, StudioBrowserActivity.class);
		openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
		int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
				? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
				: PendingIntent.FLAG_UPDATE_CURRENT;
		PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent, piFlags);

		Intent stopIntent = new Intent(this, StudioBackgroundService.class);
		stopIntent.setAction(ACTION_EMERGENCY_STOP);
		PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent, piFlags);

		return new NotificationCompat.Builder(this, CHANNEL_ID)
				.setSmallIcon(R.mipmap.ic_launcher)
				.setContentTitle(getString(R.string.studio_bg_notif_title))
				.setContentText(getString(R.string.studio_bg_notif_text))
				.setOngoing(true)
				.setOnlyAlertOnce(true)
				.setContentIntent(openPi)
				.addAction(0, getString(R.string.studio_stop_all_short), stopPi)
				.build();
	}

	private void acquireWakeLock() {
		try {
			PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
			if (pm != null && wakeLock == null) {
				wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "J2MEForge:StudioBgLock");
				wakeLock.setReferenceCounted(false);
				wakeLock.acquire(10 * 60 * 60 * 1000L);
			}
		} catch (Exception ignored) {
		}
	}

	private void releaseWakeLock() {
		try {
			if (wakeLock != null && wakeLock.isHeld()) {
				wakeLock.release();
			}
		} catch (Exception ignored) {
		}
		wakeLock = null;
	}
}
