
package ru.playsoftware.j2meloader.studio;

import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.microedition.lcdui.Alert;
import javax.microedition.lcdui.Canvas;
import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Displayable;
import javax.microedition.lcdui.Form;
import javax.microedition.lcdui.List;
import javax.microedition.lcdui.TextBox;
import javax.microedition.lcdui.ChoiceGroup;
import javax.microedition.lcdui.Command;
import javax.microedition.lcdui.DateField;
import javax.microedition.lcdui.Graphics;
import javax.microedition.lcdui.Item;
import javax.microedition.lcdui.StringItem;
import javax.microedition.lcdui.TextField;
import javax.microedition.lcdui.event.CanvasEvent;
import javax.microedition.midlet.MIDlet;
import javax.microedition.shell.AppClassLoader;
import javax.microedition.shell.MicroActivity;
import javax.microedition.shell.MidletThread;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.ReturnCode;

import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;

public final class MidletRuntimeAgent {
	private static final String TAG = "MidletRuntimeAgent";
	private static final SecureRandom RANDOM = new SecureRandom();

	private static MidletRuntimeAgent activeInstance;

	private final MicroActivity activity;
	private final String appName;
	private final String internalAppPath;
	private final String externalAppPath;
	private final String appDirName;
	private final String ipcSecret;

	private final ExecutorService workers = Executors.newCachedThreadPool();
	private final Map<String, RamTarget> scanTargets = new ConcurrentHashMap<>();
	private final Map<String, FrozenEntry> frozenTargets = new ConcurrentHashMap<>();
	private final AtomicInteger idSeq = new AtomicInteger(1);

	private ServerSocket serverSocket;
	private volatile boolean running;
	private Thread acceptThread;
	private Thread freezeThread;

	// Screen video recorder state
	private volatile boolean recording;
	private Thread recordThread;
	private File recordTempDir;
	private File recordOutputFile;
	private int recordFps = 10;
	private final AtomicInteger recordFrameCount = new AtomicInteger(0);
	private String lastRecordingError = "";
	private String lastRecordedVideoPath = "";

	private static final class RamTarget {
		final String id;
		final Object owner;
		final Field field;
		final Object arrayObj;
		final int arrayIndex;
		final String path;
		final String typeName;

		RamTarget(String id, Object owner, Field field, Object arrayObj, int arrayIndex, String path, String typeName) {
			this.id = id;
			this.owner = owner;
			this.field = field;
			this.arrayObj = arrayObj;
			this.arrayIndex = arrayIndex;
			this.path = path;
			this.typeName = typeName;
		}

		Object readValue() throws IllegalAccessException {
			if (arrayObj != null) {
				return Array.get(arrayObj, arrayIndex);
			}
			field.setAccessible(true);
			return field.get(owner);
		}

		void writeValue(String rawValue) throws IllegalAccessException {
			Object converted = parseTypedValue(typeName, rawValue);
			if (arrayObj != null) {
				Array.set(arrayObj, arrayIndex, converted);
			} else {
				field.setAccessible(true);
				field.set(owner, converted);
			}
		}
	}

	private static final class FrozenEntry {
		final RamTarget target;
		final String rawValue;

		FrozenEntry(RamTarget target, String rawValue) {
			this.target = target;
			this.rawValue = rawValue;
		}
	}

	private MidletRuntimeAgent(MicroActivity activity, String appName, String internalAppPath, String externalAppPath) {
		this.activity = activity;
		this.appName = appName == null ? "" : appName;
		this.internalAppPath = internalAppPath == null ? "" : internalAppPath;
		this.externalAppPath = externalAppPath == null ? this.internalAppPath : externalAppPath;
		this.appDirName = new File(this.internalAppPath).getName();
		byte[] bytes = new byte[16];
		RANDOM.nextBytes(bytes);
		StringBuilder sb = new StringBuilder();
		for (byte b : bytes) {
			sb.append(String.format(Locale.US, "%02x", b));
		}
		this.ipcSecret = sb.toString();
	}

	public static synchronized void start(MicroActivity activity, String appName, String internalAppPath, String externalAppPath) {
		stop();
		MidletRuntimeAgent agent = new MidletRuntimeAgent(activity, appName, internalAppPath, externalAppPath);
		agent.begin();
		activeInstance = agent;
	}

	public static synchronized void stop() {
		if (activeInstance != null) {
			activeInstance.shutdown();
			activeInstance = null;
		}
	}

	private void begin() {
		try {
			serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
			running = true;
			writeStateFile(serverSocket.getLocalPort());
			acceptThread = new Thread(this::acceptLoop, "MidletAgentAccept");
			acceptThread.setDaemon(true);
			acceptThread.start();
			freezeThread = new Thread(this::freezeLoop, "MidletRamFreeze");
			freezeThread.setDaemon(true);
			freezeThread.start();
		} catch (Exception e) {
			Log.e(TAG, "Failed starting MidletRuntimeAgent", e);
		}
	}

	private void shutdown() {
		running = false;
		recording = false;
		frozenTargets.clear();
		scanTargets.clear();
		try {
			File stateFile = StageManager.getActiveMidletStateFile(activity);
			if (stateFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				stateFile.delete();
			}
		} catch (Exception ignored) {
		}
		if (serverSocket != null) {
			try {
				serverSocket.close();
			} catch (IOException ignored) {
			}
		}
		workers.shutdownNow();
	}

	private void writeStateFile(int port) {
		try {
			JSONObject obj = new JSONObject();
			obj.put("port", port);
			obj.put("ipcSecret", ipcSecret);
			obj.put("appName", appName);
			obj.put("appDirName", appDirName);
			obj.put("internalAppPath", internalAppPath);
			obj.put("externalAppPath", externalAppPath);
			obj.put("pid", Process.myPid());
			FileUtils.writeText(StageManager.getActiveMidletStateFile(activity), obj.toString());
		} catch (Exception e) {
			Log.w(TAG, "Unable to write active_midlet state file", e);
		}
	}

	private void acceptLoop() {
		while (running && serverSocket != null && !serverSocket.isClosed()) {
			try {
				Socket client = serverSocket.accept();
				workers.execute(() -> handleClient(client));
			} catch (IOException e) {
				if (running) {
					Log.w(TAG, "Agent accept error", e);
				}
			}
		}
	}

	private void freezeLoop() {
		while (running) {
			try {
				if (!frozenTargets.isEmpty()) {
					for (FrozenEntry entry : frozenTargets.values()) {
						try {
							entry.target.writeValue(entry.rawValue);
						} catch (Throwable ignored) {
						}
					}
				}
				Thread.sleep(150);
			} catch (InterruptedException e) {
				break;
			}
		}
	}

	private void handleClient(Socket socket) {
		try (Socket s = socket) {
			s.setSoTimeout(8000);
			LoopbackHttp.HttpRequest req = LoopbackHttp.readRequest(s.getInputStream());
			if (req == null) {
				return;
			}
			if ("OPTIONS".equals(req.method)) {
				LoopbackHttp.writeJsonResponse(s.getOutputStream(), 204, "");
				return;
			}
			String provided = req.header("x-ipc-secret");
			if (!ipcSecret.equals(provided)) {
				LoopbackHttp.writeJsonResponse(s.getOutputStream(), 401, errorJson("Invalid IPC secret"));
				return;
			}
			ResponseData resp = route(req);
			LoopbackHttp.writeJsonResponse(s.getOutputStream(), resp.code, resp.body);
		} catch (Exception e) {
			Log.w(TAG, "handleClient error: " + e.getMessage());
		}
	}

	private static final class ResponseData {
		final int code;
		final String body;

		ResponseData(int code, String body) {
			this.code = code;
			this.body = body;
		}
	}

	private ResponseData route(LoopbackHttp.HttpRequest req) {
		try {
			JSONObject body = req.bodyString().trim().isEmpty() ? new JSONObject() : new JSONObject(req.bodyString());
			switch (req.path) {
				case "/ping":
					return new ResponseData(200, handlePing().toString());
				case "/status":
					return new ResponseData(200, handleStatus().toString());
				case "/state":
					return new ResponseData(200, handleState().toString());
				case "/describe":
					return new ResponseData(200, handleDescribe().toString());
				case "/logs":
					return new ResponseData(200, handleLogs(body).toString());
				case "/frame":
					return new ResponseData(200, handleFrame().toString());
				case "/user_touch":
					return new ResponseData(200, handleTouch(body).toString());
				case "/screenshot":
					return new ResponseData(200, handleScreenshot().toString());
				case "/key":
					gateAiInput(body);
					return new ResponseData(200, handleKey(body).toString());
				case "/type_text":
					gateAiInput(body);
					return new ResponseData(200, handleTypeText(body).toString());
				case "/touch":
					gateAiInput(body);
					return new ResponseData(200, handleTouch(body).toString());
				case "/swipe":
					gateAiInput(body);
					return new ResponseData(200, handleSwipe(body).toString());
				case "/fps":
					return new ResponseData(200, handleFps(body).toString());
				case "/speed":
					return new ResponseData(200, handleSpeed(body).toString());
				case "/hold_buttons":
					gateAiInput(body);
					return new ResponseData(200, handleHoldButtons(body).toString());
				case "/record/start":
					return new ResponseData(200, handleRecordStart(body).toString());
				case "/record/stop":
					return new ResponseData(200, handleRecordStop().toString());
				case "/record/status":
					return new ResponseData(200, handleRecordStatus().toString());
				case "/ram/scan":
					return new ResponseData(200, handleRamScan(body).toString());
				case "/ram/filter":
					return new ResponseData(200, handleRamFilter(body).toString());
				case "/ram/write":
					return new ResponseData(200, handleRamWrite(body).toString());
				case "/ram/unfreeze":
					return new ResponseData(200, handleRamUnfreeze(body).toString());
				case "/ram/list":
					return new ResponseData(200, handleRamList().toString());
				case "/cache/clear":
					StageManager.clearRuntimeCaches(activity, appDirName);
					return new ResponseData(200, okJson("Cleared runtime & dex_opt caches").toString());
				case "/sync_save":
					StageManager.syncDataBackToExternal(activity, externalAppPath, internalAppPath);
					return new ResponseData(200, okJson("Synced save data to external dir").toString());
				case "/restart":
					return new ResponseData(200, handleRestart().toString());
				case "/stop":
					return new ResponseData(200, handleStop().toString());
				default:
					return new ResponseData(404, errorJson("Unknown runtime endpoint: " + req.path));
			}
		} catch (Exception e) {
			return new ResponseData(500, errorJson(e.getMessage() == null ? e.toString() : e.getMessage()));
		}
	}

	private JSONObject handlePing() throws JSONException {
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("pong", true);
		res.put("pid", Process.myPid());
		res.put("appName", appName);
		res.put("appDirName", appDirName);
		res.put("ts", System.currentTimeMillis());
		return res;
	}

	private JSONObject handleStatus() throws JSONException {
		Displayable current = activity.getCurrent();
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("running", true);
		res.put("pid", Process.myPid());
		res.put("appName", appName);
		res.put("appDirName", appDirName);
		res.put("internalAppPath", internalAppPath);
		res.put("externalAppPath", externalAppPath);
		res.put("visible", activity.isVisible());
		res.put("midletState", MidletThread.getMidletState());
		res.put("isCanvas", current instanceof Canvas);
		if (current instanceof Canvas) {
			Canvas c = (Canvas) current;
			res.put("canvasWidth", c.getWidth());
			res.put("canvasHeight", c.getHeight());
		}
		res.put("currentClass", current != null ? current.getClass().getName() : "");
		res.put("currentTitle", current != null && current.getTitle() != null ? current.getTitle() : "");
		res.put("speedMultiplier", Canvas.getSpeedMultiplier());
		res.put("fpsLimit", Canvas.getFpsLimit());
		res.put("recording", recording);
		res.put("loadedClasses", AppClassLoader.getLoadedClassNames().size());
		res.put("ramScanHits", scanTargets.size());
		res.put("ramFrozenCount", frozenTargets.size());
		res.put("health", StudioRuntimeLog.readHealth(activity));
		return res;
	}

	private JSONObject handleState() throws JSONException {
		Displayable current = activity.getCurrent();
		MIDlet midlet = MidletThread.getMidlet();
		String dispType = "None";
		String summary = "";
		int w = 0;
		int h = 0;
		if (current instanceof Canvas) {
			dispType = "Canvas";
			w = ((Canvas) current).getWidth();
			h = ((Canvas) current).getHeight();
		} else if (current instanceof TextBox) {
			dispType = "TextBox";
			summary = ((TextBox) current).getString();
		} else if (current instanceof Form) {
			dispType = "Form";
			summary = ((Form) current).studioGetSummary();
		} else if (current instanceof Alert) {
			dispType = "Alert";
			summary = ((Alert) current).getString();
		} else if (current instanceof List) {
			dispType = "List";
			List lst = (List) current;
			StringBuilder lsb = new StringBuilder();
			for (int i = 0; i < Math.min(10, lst.size()); i++) {
				if (i > 0) lsb.append(" | ");
				lsb.append(i == lst.getSelectedIndex() ? "*" : "").append(lst.getString(i));
			}
			summary = lsb.toString();
		} else if (current != null) {
			dispType = current.getClass().getSimpleName();
		}

		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("running", true);
		res.put("pid", Process.myPid());
		res.put("appName", appName);
		res.put("appDirName", appDirName);
		res.put("visible", activity.isVisible());
		res.put("midletState", MidletThread.getMidletState());
		res.put("midletClass", midlet != null ? midlet.getClass().getName() : "");
		res.put("displayableType", dispType);
		res.put("displayableClass", current != null ? current.getClass().getName() : "");
		res.put("title", current != null && current.getTitle() != null ? current.getTitle() : "");
		res.put("summary", summary == null ? "" : summary);
		res.put("screenWidth", w);
		res.put("screenHeight", h);
		res.put("fpsLimit", Canvas.getFpsLimit());
		res.put("speedMultiplier", Canvas.getSpeedMultiplier());
		res.put("holdOverlayVisible", activity.binding != null && activity.binding.studioHoldOverlay.getVisibility() == android.view.View.VISIBLE);
		res.put("recording", recording);
		res.put("recordingFrames", recordFrameCount.get());
		res.put("lastRecordedVideo", lastRecordedVideoPath);
		res.put("ramScanHits", scanTargets.size());
		res.put("ramFrozenCount", frozenTargets.size());
		res.put("health", StudioRuntimeLog.readHealth(activity));
		return res;
	}

	private JSONObject handleDescribe() throws JSONException {
		JSONObject res = handleState();
		Displayable current = activity.getCurrent();
		StringBuilder text = new StringBuilder();
		JSONArray elements = new JSONArray();
		JSONArray commands = new JSONArray();
		JSONArray suggestions = new JSONArray();
		String title = current != null && current.getTitle() != null ? current.getTitle() : "";
		if (current != null) {
			try {
				Command[] cmds = current.getCommands();
				if (cmds != null) {
					for (Command c : cmds) {
						JSONObject co = new JSONObject();
						co.put("label", c.getLabel() == null ? "" : c.getLabel());
						co.put("type", c.getCommandType());
						commands.put(co);
					}
				}
			} catch (Throwable ignored) {
			}
		}
		if (current instanceof List) {
			List lst = (List) current;
			int sel = -1;
			try { sel = lst.getSelectedIndex(); } catch (Throwable ignored) { }
			text.append("Danh sach").append(title.isEmpty() ? "" : (" [" + title + "]")).append(":\n");
			for (int i = 0; i < lst.size(); i++) {
				String lab = lst.getString(i) == null ? "" : lst.getString(i);
				boolean isSel = i == sel;
				text.append(isSel ? ">> " : "   ").append(i).append(". ").append(lab).append("\n");
				JSONObject el = new JSONObject();
				el.put("kind", "listItem");
				el.put("index", i);
				el.put("label", lab);
				el.put("selected", isSel);
				elements.put(el);
			}
			text.append("Dang chon o muc: ").append(sel).append("\n");
			suggestions.put("key DOWN/UP de di chuyen trong danh sach");
			suggestions.put("key RIGHT hoac FIRE de chon muc dang chon");
			suggestions.put("touch rx,ry 0..1 theo he canvas logic de cham truc tiep");
		} else if (current instanceof Form) {
			Form form = (Form) current;
			text.append("Form").append(title.isEmpty() ? "" : (" [" + title + "]")).append(":\n");
			for (int i = 0; i < form.size(); i++) {
				Item item = form.get(i);
				String kind = item.getClass().getSimpleName();
				String label = item.getLabel() == null ? "" : item.getLabel();
				String value = "";
				try {
					if (item instanceof StringItem) {
						StringItem si = (StringItem) item;
						value = si.getText() == null ? "" : si.getText();
					} else if (item instanceof TextField) {
						value = ((TextField) item).getString();
					} else if (item instanceof ChoiceGroup) {
						ChoiceGroup cg = (ChoiceGroup) item;
						StringBuilder cb = new StringBuilder();
						for (int j = 0; j < cg.size(); j++) {
							if (cg.isSelected(j)) {
								if (cb.length() > 0) cb.append(", ");
								cb.append(cg.getString(j));
							}
						}
						value = cb.toString();
					} else if (item instanceof DateField) {
						Date d = ((DateField) item).getDate();
						value = d == null ? "" : String.valueOf(d.getTime());
					}
				} catch (Throwable ignored) {
					value = "";
				}
				if (value == null) value = "";
				text.append("- ").append(kind).append(" ").append(label);
				if (!value.isEmpty()) text.append(" = ").append(value);
				text.append("\n");
				JSONObject el = new JSONObject();
				el.put("kind", kind);
				el.put("index", i);
				el.put("label", label);
				el.put("value", value);
				elements.put(el);
			}
			suggestions.put("type_text de go vao truong dang focus");
			suggestions.put("key DOWN/UP de doi truong");
			suggestions.put("key RIGHT/FIRE de xac nhan theo lenh tren man hinh");
		} else if (current instanceof TextBox) {
			TextBox tb = (TextBox) current;
			String content = tb.getString() == null ? "" : tb.getString();
			if (content.length() > 2000) content = content.substring(0, 2000);
			text.append("TextBox").append(title.isEmpty() ? "" : (" [" + title + "]")).append(":\n").append(content);
			JSONObject el = new JSONObject();
			el.put("kind", "TextBox");
			el.put("label", title);
			el.put("value", content);
			elements.put(el);
			suggestions.put("key LEFT/RIGHT de cuon, FIRE de xac nhan");
		} else if (current instanceof Alert) {
			Alert al = (Alert) current;
			String content = al.getString() == null ? "" : al.getString();
			text.append("Alert").append(title.isEmpty() ? "" : (" [" + title + "]")).append(":\n").append(content);
			suggestions.put("key FIRE de dong, hoac doi het timeout");
		} else if (current instanceof Canvas) {
			Canvas cv = (Canvas) current;
			text.append("Man hinh game Canvas ").append(cv.getWidth()).append("x").append(cv.getHeight()).append(".\n");
			text.append("Chu dang hien tren man hinh:\n");
			java.util.LinkedHashMap<String, Graphics.TextDraw> dedup = new java.util.LinkedHashMap<>();
			for (Graphics.TextDraw d : Graphics.getRecentTextDraws(3500)) {
				if (!dedup.containsKey(d.text)) dedup.put(d.text, d);
			}
			int shown = 0;
			for (Graphics.TextDraw d : dedup.values()) {
				if (shown >= 40) break;
				text.append("- \"").append(d.text).append("\" @").append(d.x).append(",").append(d.y).append("\n");
				JSONObject el = new JSONObject();
				el.put("kind", "canvasText");
				el.put("label", d.text);
				el.put("x", d.x);
				el.put("y", d.y);
				elements.put(el);
				shown++;
			}
			if (shown == 0) text.append("- (khong thu duoc chu nao; game co the ve bang hinh)\n");
			suggestions.put("key UP/DOWN/LEFT/RIGHT/FIRE de dieu khien");
			suggestions.put("touch rx,ry 0..1 theo he canvas logic de cham vao nut");
			suggestions.put("screenshot de xem anh man hinh");
		} else if (current != null) {
			text.append("Man hinh khac: ").append(current.getClass().getSimpleName());
			if (!title.isEmpty()) text.append(" [").append(title).append("]");
		} else {
			text.append("Khong co man hinh nao dang hien.");
		}
		if (commands.length() > 0) {
			text.append("Lenh tren man hinh (softkey): ");
			for (int i = 0; i < commands.length(); i++) {
				if (i > 0) text.append(", ");
				text.append(commands.optJSONObject(i).optString("label"));
			}
			text.append("\n");
		}
		res.put("description", text.toString());
		res.put("elements", elements);
		res.put("commands", commands);
		res.put("suggestedActions", suggestions);
		return res;
	}

	private JSONObject handleLogs(JSONObject body) throws JSONException {
		int maxLines = Math.max(10, Math.min(400, body.optInt("lines", 120)));
		JSONArray fileLines = StudioRuntimeLog.readTailLines(activity, maxLines);
		JSONArray logcatLines = new JSONArray();
		java.lang.Process proc = null;
		try {
			proc = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-t", "50", "--pid=" + Process.myPid()});
			try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
				String line;
				while ((line = br.readLine()) != null) {
					logcatLines.put(line);
				}
			}
		} catch (Throwable ignored) {
		} finally {
			if (proc != null) {
				proc.destroy();
			}
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("pid", Process.myPid());
		res.put("appName", appName);
		res.put("appDirName", appDirName);
		res.put("health", StudioRuntimeLog.readHealth(activity));
		res.put("lines", fileLines);
		res.put("logcat", logcatLines);
		return res;
	}

	private JSONObject handleFrame() throws Exception {
		Displayable current = activity.getCurrent();
		android.graphics.Bitmap bmp = null;
		if (current instanceof Canvas) {
			bmp = ((Canvas) current).copyFrame();
		} else if (activity.binding != null && activity.binding.displayableContainer != null) {
			final android.graphics.Bitmap[] captured = new android.graphics.Bitmap[1];
			final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
			activity.runOnUiThread(() -> {
				try {
					View v = activity.binding.displayableContainer;
					if (v.getWidth() > 0 && v.getHeight() > 0) {
						android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(
								v.getWidth(), v.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
						v.draw(new android.graphics.Canvas(b));
						captured[0] = b;
					}
				} catch (Throwable ignored) {
				} finally {
					latch.countDown();
				}
			});
			latch.await(1, TimeUnit.SECONDS);
			bmp = captured[0];
		}
		JSONObject res = new JSONObject();
		res.put("ok", bmp != null);
		if (bmp != null) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out);
			res.put("jpeg", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
		}
		return res;
	}

	private JSONObject handleScreenshot() throws Exception {
		Displayable current = activity.getCurrent();
		if (!(current instanceof Canvas)) {
			throw new IllegalStateException("Current screen is not a Canvas");
		}
		Canvas canvas = (Canvas) current;
		android.graphics.Bitmap bmp = canvas.getScreenShot()
				.timeout(3, TimeUnit.SECONDS)
				.blockingGet();
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
		bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, baos);
		byte[] png = baos.toByteArray();

		File dir = new File(Config.getStudioInboxDir(), "screenshots");
		//noinspection ResultOfMethodCallIgnored
		dir.mkdirs();
		String name = "shot_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".png";
		File outFile = new File(dir, name);
		try (FileOutputStream fos = new FileOutputStream(outFile)) {
			fos.write(png);
		}

		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("mime", "image/png");
		res.put("width", bmp.getWidth());
		res.put("height", bmp.getHeight());
		res.put("path", outFile.getAbsolutePath());
		res.put("base64", Base64.encodeToString(png, Base64.NO_WRAP));
		return res;
	}

	/** Khoa tay nguoi dung; lenh nha phim luon duoc cho qua de tranh ket phim. */
	private void gateAiInput(JSONObject body) {
		String action = body.optString("action", body.optString("mode", "")).toLowerCase(Locale.US);
		if (!"up".equals(action) && !"release".equals(action) && !body.optBoolean("releaseAll", false)) {
			activity.getObserverLock().onAiInput();
		}
	}

	private static int toAndroidKeyCode(int j2meCode) {
		// VN2.2: J2ME Canvas key codes (negative / char codes) must be translated before
		// dispatching as Android KeyEvents to non-Canvas screens (List/Form/TextBox),
		// otherwise Android silently drops them and AI cannot navigate menus.
		switch (j2meCode) {
			case Canvas.KEY_UP: return KeyEvent.KEYCODE_DPAD_UP;
			case Canvas.KEY_DOWN: return KeyEvent.KEYCODE_DPAD_DOWN;
			case Canvas.KEY_LEFT: return KeyEvent.KEYCODE_DPAD_LEFT;
			case Canvas.KEY_RIGHT: return KeyEvent.KEYCODE_DPAD_RIGHT;
			case Canvas.KEY_FIRE: return KeyEvent.KEYCODE_DPAD_CENTER;
			case Canvas.KEY_SOFT_LEFT: return KeyEvent.KEYCODE_SOFT_LEFT;
			case Canvas.KEY_SOFT_RIGHT: return KeyEvent.KEYCODE_SOFT_RIGHT;
			case Canvas.KEY_CLEAR: return KeyEvent.KEYCODE_DEL;
			case Canvas.KEY_SEND: return KeyEvent.KEYCODE_CALL;
			case Canvas.KEY_END: return KeyEvent.KEYCODE_ENDCALL;
			case Canvas.KEY_STAR: return KeyEvent.KEYCODE_STAR;
			case Canvas.KEY_POUND: return KeyEvent.KEYCODE_POUND;
			default:
				if (j2meCode >= Canvas.KEY_NUM0 && j2meCode <= Canvas.KEY_NUM9) {
					return KeyEvent.KEYCODE_0 + (j2meCode - Canvas.KEY_NUM0);
				}
				return j2meCode;
		}
	}

	private JSONObject handleKey(JSONObject body) throws Exception {
		int keyCode = resolveKeyCode(body);
		String action = body.optString("action", body.optString("mode", "tap")).toLowerCase(Locale.US);
		long holdMs = Math.max(20, Math.min(10000, body.optLong("holdMs", 80)));

		Displayable current = activity.getCurrent();
		// VN2.2: LCdui List screens are Android ListViews; synthetic Android key events do not
		// reliably reach them (focus/source), so drive selection through the List API directly.
		if (current instanceof javax.microedition.lcdui.List
				&& !"up".equals(action) && !"release".equals(action)) {
			javax.microedition.lcdui.List list = (javax.microedition.lcdui.List) current;
			final int kc = keyCode;
			final String act = action;
			final java.util.concurrent.atomic.AtomicReference<String> result =
					new java.util.concurrent.atomic.AtomicReference<>("");
			final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
			activity.runOnUiThread(() -> {
				try {
					int idx = list.getSelectedIndex();
					int size = list.size();
					if (kc == Canvas.KEY_DOWN && idx >= 0 && size > 0) {
						int next = Math.min(idx + 1, size - 1);
						list.setSelectedIndex(next, true);
						result.set("List DOWN -> selected " + next + "/" + size);
					} else if (kc == Canvas.KEY_UP && idx >= 0 && size > 0) {
						int next = Math.max(idx - 1, 0);
						list.setSelectedIndex(next, true);
						result.set("List UP -> selected " + next + "/" + size);
					} else if (kc == Canvas.KEY_FIRE) {
						javax.microedition.lcdui.Command cmd = javax.microedition.lcdui.List.SELECT_COMMAND;
						try {
							javax.microedition.lcdui.Command[] cmds = list.getCommands();
							if (cmds != null) {
								for (javax.microedition.lcdui.Command c : cmds) {
									if (c != null && c.getCommandType() == javax.microedition.lcdui.Command.SCREEN) {
										cmd = c;
										break;
									}
								}
							}
						} catch (Exception ignored) {
						}
						list.fireCommandAction(cmd);
						result.set("List FIRE -> fired select command at index " + idx);
					} else {
						result.set("List key " + kc + " ignored (use UP/DOWN/OK on List)");
					}
				} catch (Exception e) {
					result.set("List key error: " + e.getMessage());
				} finally {
					latch.countDown();
				}
			});
			latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
			JSONObject res = okJson(result.get());
			res.put("target", "List");
			res.put("keyCode", keyCode);
			res.put("action", act);
			return res;
		}
		if (current instanceof Canvas) {
			Canvas canvas = (Canvas) current;
			switch (action) {
				case "down":
				case "press":
					canvas.postKeyPressed(keyCode);
					break;
				case "up":
				case "release":
					canvas.postKeyReleased(keyCode);
					break;
				case "hold":
				default:
					canvas.postKeyPressed(keyCode);
					Thread.sleep(holdMs);
					canvas.postKeyReleased(keyCode);
					break;
			}
		} else {
			final int androidKeyCode = toAndroidKeyCode(keyCode);
			activity.runOnUiThread(() -> {
				long now = SystemClock.uptimeMillis();
				if ("up".equals(action) || "release".equals(action)) {
					activity.getObserverLock().injectKey(new KeyEvent(now, now, KeyEvent.ACTION_UP, androidKeyCode, 0));
				} else if ("down".equals(action) || "press".equals(action)) {
					activity.getObserverLock().injectKey(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, androidKeyCode, 0));
				} else {
					activity.getObserverLock().injectKey(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, androidKeyCode, 0));
					activity.getObserverLock().injectKey(new KeyEvent(now, now + 30, KeyEvent.ACTION_UP, androidKeyCode, 0));
				}
			});
		}
		return okJson("Dispatched key " + keyCode + " (" + action + ")");
	}

	private JSONObject handleTypeText(JSONObject body) throws Exception {
		String text = body.optString("text", "");
		boolean append = body.optBoolean("append", false);
		boolean submit = body.optBoolean("submit", false);
		long tapDelayMs = Math.max(40, Math.min(500, body.optLong("tapDelayMs", 110)));
		long charCommitMs = Math.max(200, Math.min(1600, body.optLong("charCommitMs", 650)));

		Displayable current = activity.getCurrent();
		if (current instanceof TextBox) {
			TextBox tb = (TextBox) current;
			activity.runOnUiThread(() -> {
				String next = append ? (tb.getString() + text) : text;
				tb.setString(next);
			});
			JSONObject res = okJson("Injected text into TextBox");
			res.put("target", "TextBox");
			res.put("length", text.length());
			return res;
		}
		if (current instanceof Form) {
			Form form = (Form) current;
			final boolean[] ok = {false};
			java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
			activity.runOnUiThread(() -> {
				ok[0] = form.studioSetFirstTextField(text, append);
				latch.countDown();
			});
			latch.await(2, TimeUnit.SECONDS);
			if (!ok[0]) {
				throw new IllegalStateException("Form has no editable TextField");
			}
			JSONObject res = okJson("Injected text into Form TextField");
			res.put("target", "Form");
			res.put("length", text.length());
			return res;
		}
		if (current instanceof Canvas) {
			Canvas canvas = (Canvas) current;
			int prevKey = Integer.MIN_VALUE;
			for (int i = 0; i < text.length(); i++) {
				char ch = text.charAt(i);
				int[] tap = t9Lookup(ch);
				if (tap == null) continue;
				activity.getObserverLock().onAiInput();
				int kc = tap[0];
				int count = tap[1];
				if (kc == prevKey) {
					Thread.sleep(charCommitMs);
				}
				for (int t = 0; t < count; t++) {
					canvas.postKeyPressed(kc);
					Thread.sleep(45);
					canvas.postKeyReleased(kc);
					if (t + 1 < count) {
						Thread.sleep(tapDelayMs);
					}
				}
				prevKey = kc;
				Thread.sleep(90);
			}
			if (submit) {
				Thread.sleep(160);
				canvas.postKeyPressed(Canvas.KEY_FIRE);
				Thread.sleep(60);
				canvas.postKeyReleased(Canvas.KEY_FIRE);
			}
			JSONObject res = okJson("Sent T9 multi-tap text to Canvas");
			res.put("target", "Canvas_T9");
			res.put("length", text.length());
			return res;
		}
		throw new IllegalStateException("No compatible TextBox, Form, or Canvas for typeText");
	}

	private static int[] t9Lookup(char c) {
		if (c >= '0' && c <= '9') {
			return new int[]{Canvas.KEY_NUM0 + (c - '0'), 1};
		}
		char lower = Character.toLowerCase(c);
		switch (lower) {
			case ' ': return new int[]{Canvas.KEY_NUM0, 1};
			case '.': return new int[]{Canvas.KEY_NUM1, 1};
			case ',': return new int[]{Canvas.KEY_NUM1, 2};
			case '?': return new int[]{Canvas.KEY_NUM1, 3};
			case '!': return new int[]{Canvas.KEY_NUM1, 4};
			case 'a': return new int[]{Canvas.KEY_NUM2, 1};
			case 'b': return new int[]{Canvas.KEY_NUM2, 2};
			case 'c': return new int[]{Canvas.KEY_NUM2, 3};
			case 'd': return new int[]{Canvas.KEY_NUM3, 1};
			case 'e': return new int[]{Canvas.KEY_NUM3, 2};
			case 'f': return new int[]{Canvas.KEY_NUM3, 3};
			case 'g': return new int[]{Canvas.KEY_NUM4, 1};
			case 'h': return new int[]{Canvas.KEY_NUM4, 2};
			case 'i': return new int[]{Canvas.KEY_NUM4, 3};
			case 'j': return new int[]{Canvas.KEY_NUM5, 1};
			case 'k': return new int[]{Canvas.KEY_NUM5, 2};
			case 'l': return new int[]{Canvas.KEY_NUM5, 3};
			case 'm': return new int[]{Canvas.KEY_NUM6, 1};
			case 'n': return new int[]{Canvas.KEY_NUM6, 2};
			case 'o': return new int[]{Canvas.KEY_NUM6, 3};
			case 'p': return new int[]{Canvas.KEY_NUM7, 1};
			case 'q': return new int[]{Canvas.KEY_NUM7, 2};
			case 'r': return new int[]{Canvas.KEY_NUM7, 3};
			case 's': return new int[]{Canvas.KEY_NUM7, 4};
			case 't': return new int[]{Canvas.KEY_NUM8, 1};
			case 'u': return new int[]{Canvas.KEY_NUM8, 2};
			case 'v': return new int[]{Canvas.KEY_NUM8, 3};
			case 'w': return new int[]{Canvas.KEY_NUM9, 1};
			case 'x': return new int[]{Canvas.KEY_NUM9, 2};
			case 'y': return new int[]{Canvas.KEY_NUM9, 3};
			case 'z': return new int[]{Canvas.KEY_NUM9, 4};
			case '*': return new int[]{Canvas.KEY_STAR, 1};
			case '#': return new int[]{Canvas.KEY_POUND, 1};
			default: return new int[]{Canvas.KEY_NUM1, 1};
		}
	}

	private static int resolveKeyCode(JSONObject body) throws JSONException {
		if (body.has("keyCode")) {
			return body.getInt("keyCode");
		}
		String name = body.optString("key", "").trim().toUpperCase(Locale.US);
		switch (name) {
			case "UP":
			case "KEY_UP":
				return Canvas.KEY_UP;
			case "DOWN":
			case "KEY_DOWN":
				return Canvas.KEY_DOWN;
			case "LEFT":
			case "KEY_LEFT":
				return Canvas.KEY_LEFT;
			case "RIGHT":
			case "KEY_RIGHT":
				return Canvas.KEY_RIGHT;
			case "FIRE":
			case "OK":
			case "ENTER":
			case "CENTER":
			case "KEY_FIRE":
				return Canvas.KEY_FIRE;
			case "SOFT_LEFT":
			case "L":
			case "LSK":
			case "MENU":
				return Canvas.KEY_SOFT_LEFT;
			case "SOFT_RIGHT":
			case "R":
			case "RSK":
			case "BACK":
				return Canvas.KEY_SOFT_RIGHT;
			case "CLEAR":
				return Canvas.KEY_CLEAR;
			case "SEND":
			case "CALL":
				return Canvas.KEY_SEND;
			case "END":
				return Canvas.KEY_END;
			case "*":
			case "STAR":
				return Canvas.KEY_STAR;
			case "#":
			case "POUND":
			case "HASH":
				return Canvas.KEY_POUND;
			case "0":
			case "NUM0":
				return Canvas.KEY_NUM0;
			case "1":
			case "NUM1":
				return Canvas.KEY_NUM1;
			case "2":
			case "NUM2":
				return Canvas.KEY_NUM2;
			case "3":
			case "NUM3":
				return Canvas.KEY_NUM3;
			case "4":
			case "NUM4":
				return Canvas.KEY_NUM4;
			case "5":
			case "NUM5":
				return Canvas.KEY_NUM5;
			case "6":
			case "NUM6":
				return Canvas.KEY_NUM6;
			case "7":
			case "NUM7":
				return Canvas.KEY_NUM7;
			case "8":
			case "NUM8":
				return Canvas.KEY_NUM8;
			case "9":
			case "NUM9":
				return Canvas.KEY_NUM9;
			default:
				if (!name.isEmpty()) {
					try {
						return Integer.parseInt(name);
					} catch (NumberFormatException ignored) {
					}
				}
				throw new IllegalArgumentException("Missing keyCode or valid key name");
		}
	}

	private JSONObject handleTouch(JSONObject body) throws Exception {
		Displayable current = activity.getCurrent();
		if (!(current instanceof Canvas)) {
			final View v = activity.binding != null ? activity.binding.displayableContainer : null;
			if (v == null) {
				throw new IllegalStateException("No displayable view available");
			}
			final float x = (float) (body.has("rx") ? body.getDouble("rx") * v.getWidth() : body.optDouble("x", v.getWidth() / 2.0));
			final float y = (float) (body.has("ry") ? body.getDouble("ry") * v.getHeight() : body.optDouble("y", v.getHeight() / 2.0));
			final String action = body.optString("action", "tap").toLowerCase(java.util.Locale.US);
			activity.runOnUiThread(() -> {
				long now = android.os.SystemClock.uptimeMillis();
				if ("tap".equals(action)) {
					MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
					v.dispatchTouchEvent(down);
					down.recycle();
					MotionEvent up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, x, y, 0);
					v.dispatchTouchEvent(up);
					up.recycle();
				} else {
					int code = "down".equals(action) ? MotionEvent.ACTION_DOWN
							: ("move".equals(action) ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_UP);
					MotionEvent ev = MotionEvent.obtain(now, now, code, x, y, 0);
					v.dispatchTouchEvent(ev);
					ev.recycle();
				}
			});
			return okJson("Dispatched view touch (" + Math.round(x) + ", " + Math.round(y) + ") " + action);
		}
		Canvas canvas = (Canvas) current;
		int cw = Math.max(1, canvas.getWidth());
		int ch = Math.max(1, canvas.getHeight());
		float x = body.has("rx") ? (float) (body.getDouble("rx") * cw) : (float) body.optDouble("x", cw / 2.0);
		float y = body.has("ry") ? (float) (body.getDouble("ry") * ch) : (float) body.optDouble("y", ch / 2.0);
		String action = body.optString("action", "tap").toLowerCase(Locale.US);
		long holdMs = Math.max(20, Math.min(3000, body.optLong("holdMs", 70)));

		switch (action) {
			case "down":
				Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_PRESSED, 0, x, y));
				break;
			case "move":
				Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_DRAGGED, 0, x, y));
				break;
			case "up":
				Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_RELEASED, 0, x, y));
				break;
			default:
				Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_PRESSED, 0, x, y));
				Thread.sleep(holdMs);
				Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_RELEASED, 0, x, y));
				break;
		}
		JSONObject res = okJson("Dispatched touch (" + Math.round(x) + ", " + Math.round(y) + ") " + action);
		res.put("canvasWidth", cw);
		res.put("canvasHeight", ch);
		return res;
	}

	private JSONObject handleSwipe(JSONObject body) throws Exception {
		Displayable current = activity.getCurrent();
		if (!(current instanceof Canvas)) {
			throw new IllegalStateException("Swipe injection requires Canvas screen");
		}
		Canvas canvas = (Canvas) current;
		int cw = Math.max(1, canvas.getWidth());
		int ch = Math.max(1, canvas.getHeight());
		float x1 = body.has("rx1") ? (float) (body.getDouble("rx1") * cw) : (float) body.optDouble("x1", cw * 0.25);
		float y1 = body.has("ry1") ? (float) (body.getDouble("ry1") * ch) : (float) body.optDouble("y1", ch * 0.5);
		float x2 = body.has("rx2") ? (float) (body.getDouble("rx2") * cw) : (float) body.optDouble("x2", cw * 0.75);
		float y2 = body.has("ry2") ? (float) (body.getDouble("ry2") * ch) : (float) body.optDouble("y2", ch * 0.5);
		long durationMs = Math.max(80, Math.min(3000, body.optLong("durationMs", 280)));
		int steps = Math.max(3, Math.min(30, body.optInt("steps", 8)));
		long stepSleep = durationMs / steps;

		Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_PRESSED, 0, x1, y1));
		for (int i = 1; i <= steps; i++) {
			float t = (float) i / (float) steps;
			float xi = x1 + (x2 - x1) * t;
			float yi = y1 + (y2 - y1) * t;
			Thread.sleep(Math.max(10L, stepSleep));
			Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_DRAGGED, 0, xi, yi));
		}
		Display.postEvent(CanvasEvent.getInstance(canvas, CanvasEvent.POINTER_RELEASED, 0, x2, y2));

		JSONObject res = okJson("Dispatched swipe (" + Math.round(x1) + "," + Math.round(y1)
				+ ") -> (" + Math.round(x2) + "," + Math.round(y2) + ")");
		res.put("canvasWidth", cw);
		res.put("canvasHeight", ch);
		res.put("steps", steps);
		return res;
	}

	private JSONObject handleFps(JSONObject body) throws JSONException {
		int limit = body.optInt("limit", 0);
		Canvas.setLimitFps(limit);
		return okJson("FPS limit updated to " + limit);
	}

	private JSONObject handleSpeed(JSONObject body) throws JSONException {
		float mult = (float) body.optDouble("multiplier", body.optDouble("speed", 1.0));
		Canvas.setSpeedMultiplier(mult);
		if (body.has("fpsLimit")) {
			Canvas.setLimitFps(body.optInt("fpsLimit", 0));
		}
		JSONObject res = okJson("Game speed set to " + Canvas.getSpeedMultiplier() + "x");
		res.put("speedMultiplier", Canvas.getSpeedMultiplier());
		res.put("fpsLimit", Canvas.getFpsLimit());
		return res;
	}

	private JSONObject handleHoldButtons(JSONObject body) throws JSONException {
		boolean visible = body.optBoolean("visible", true);
		boolean releaseAll = body.optBoolean("releaseAll", false);
		JSONArray buttons = body.optJSONArray("buttons");
		java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
		final JSONArray[] latchedOut = {new JSONArray()};
		activity.runOnUiThread(() -> {
			if (activity.binding != null) {
				if (releaseAll) {
					activity.binding.studioHoldOverlay.releaseAll();
				}
				if (body.has("visible") || buttons != null) {
					activity.binding.studioHoldOverlay.setVisibleAndButtons(visible, buttons);
				}
				latchedOut[0] = activity.binding.studioHoldOverlay.getLatchedNames();
			}
			latch.countDown();
		});
		try {
			latch.await(2, TimeUnit.SECONDS);
		} catch (InterruptedException ignored) {
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("visible", activity.binding != null && activity.binding.studioHoldOverlay.getVisibility() == android.view.View.VISIBLE);
		res.put("latched", latchedOut[0]);
		return res;
	}

	public static boolean isRecordingActive() {
		return activeInstance != null && activeInstance.recording;
	}

	public static String toggleRecordingFromUi(MicroActivity act) {
		if (activeInstance == null) {
			return "Runtime agent chua san sang.";
		}
		try {
			if (activeInstance.recording) {
				JSONObject stopRes = activeInstance.handleRecordStop();
				return stopRes.optBoolean("ok")
						? ("Da luu video: " + stopRes.optString("path"))
						: ("Loi luu video: " + stopRes.optString("error"));
			} else {
				JSONObject startRes = activeInstance.handleRecordStart(new JSONObject());
				return startRes.optBoolean("ok")
						? ("Dang quay man hinh -> " + startRes.optString("outputPath"))
						: ("Loi quay: " + startRes.optString("error"));
			}
		} catch (Exception e) {
			return "Loi: " + e.getMessage();
		}
	}

	private synchronized JSONObject handleRecordStart(JSONObject body) throws JSONException {
		if (recording) {
			return handleRecordStatus();
		}
		Displayable current = activity.getCurrent();
		if (!(current instanceof Canvas)) {
			throw new IllegalStateException("Can mo man hinh game (Canvas) de quay video.");
		}
		recordFps = Math.max(4, Math.min(20, body.optInt("fps", 10)));
		int maxSec = Math.max(5, Math.min(180, body.optInt("maxSec", 90)));

		StageManager.ensureStudioDirectories(activity);
		File outDir = StageManager.getStudioVideosDir();
		//noinspection ResultOfMethodCallIgnored
		outDir.mkdirs();
		String name = (body.optString("name", "").trim().isEmpty())
				? (appDirName + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4")
				: body.optString("name").trim();
		if (!name.toLowerCase(Locale.US).endsWith(".mp4")) name += ".mp4";
		name = name.replaceAll(FileUtils.ILLEGAL_FILENAME_CHARS, "_");

		recordOutputFile = new File(outDir, name);
		recordTempDir = new File(activity.getCacheDir(), "studio_rec_" + System.currentTimeMillis());
		if (recordTempDir.exists()) FileUtils.deleteDirectory(recordTempDir);
		//noinspection ResultOfMethodCallIgnored
		recordTempDir.mkdirs();

		recordFrameCount.set(0);
		lastRecordingError = "";
		recording = true;
		final int maxFrames = recordFps * maxSec;

		recordThread = new Thread(() -> captureLoop(maxFrames), "MidletRecorder");
		recordThread.setDaemon(true);
		recordThread.start();

		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("recording", true);
		res.put("fps", recordFps);
		res.put("outputPath", recordOutputFile.getAbsolutePath());
		return res;
	}

	private void captureLoop(int maxFrames) {
		long frameIntervalMs = 1000L / Math.max(1, recordFps);
		while (running && recording && recordFrameCount.get() < maxFrames) {
			long t0 = System.currentTimeMillis();
			try {
				Displayable cur = activity.getCurrent();
				if (cur instanceof Canvas) {
					android.graphics.Bitmap bmp = ((Canvas) cur).getScreenShot()
							.timeout(2, TimeUnit.SECONDS)
							.blockingGet();
					int idx = recordFrameCount.incrementAndGet();
					File frame = new File(recordTempDir, String.format(Locale.US, "frame_%05d.png", idx));
					try (FileOutputStream fos = new FileOutputStream(frame)) {
						bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, fos);
					}
					bmp.recycle();
				}
			} catch (Throwable ignored) {
			}
			long sleep = frameIntervalMs - (System.currentTimeMillis() - t0);
			if (sleep > 5) {
				try {
					Thread.sleep(sleep);
				} catch (InterruptedException e) {
					break;
				}
			}
		}
		if (recording && recordFrameCount.get() >= maxFrames) {
			recording = false;
			try {
				encodeRecordedFrames();
			} catch (JSONException e) {
				lastRecordingError = String.valueOf(e.getMessage());
			}
		}
	}

	private synchronized JSONObject handleRecordStop() throws JSONException {
		boolean wasRecording = recording;
		recording = false;
		if (recordThread != null && recordThread.isAlive()) {
			try {
				recordThread.join(1500);
			} catch (InterruptedException ignored) {
			}
		}
		if (wasRecording || (recordTempDir != null && recordTempDir.exists())) {
			return encodeRecordedFrames();
		}
		return handleRecordStatus();
	}

	private JSONObject encodeRecordedFrames() throws JSONException {
		JSONObject res = new JSONObject();
		int count = recordFrameCount.get();
		if (count <= 0 || recordTempDir == null || !recordTempDir.exists()) {
			res.put("ok", false);
			res.put("error", "Khong co khung hinh nao duoc ghi.");
			return res;
		}
		try {
			String pattern = new File(recordTempDir, "frame_%05d.png").getAbsolutePath();
			String outPath = recordOutputFile.getAbsolutePath();
			String[] argsH264 = new String[]{
					"-y", "-framerate", String.valueOf(recordFps),
					"-i", pattern,
					"-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2",
					"-c:v", "libx264", "-pix_fmt", "yuv420p",
					outPath
			};
			FFmpegSession session = FFmpegKit.executeWithArguments(argsH264);
			ReturnCode rc = session.getReturnCode();
			if (rc == null || !rc.isValueSuccess()) {
				// Fallback to mpeg4 if libx264 unavailable in build
				String[] argsMpeg4 = new String[]{
						"-y", "-framerate", String.valueOf(recordFps),
						"-i", pattern,
						"-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2",
						"-c:v", "mpeg4", "-q:v", "4",
						outPath
				};
				session = FFmpegKit.executeWithArguments(argsMpeg4);
				rc = session.getReturnCode();
			}
			boolean ok = rc != null && rc.isValueSuccess() && recordOutputFile.isFile();
			if (ok) {
				lastRecordedVideoPath = outPath;
				lastRecordingError = "";
			} else {
				lastRecordingError = session.getOutput();
			}
			res.put("ok", ok);
			res.put("frames", count);
			res.put("path", outPath);
			res.put("size", recordOutputFile.isFile() ? recordOutputFile.length() : 0L);
			if (!ok) {
				res.put("error", "FFmpeg encode that bai (rc=" + (rc != null ? rc.getValue() : -1) + ")");
			}
			return res;
		} finally {
			FileUtils.deleteDirectory(recordTempDir);
		}
	}

	private JSONObject handleRecordStatus() throws JSONException {
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("recording", recording);
		res.put("frames", recordFrameCount.get());
		res.put("fps", recordFps);
		res.put("outputPath", recordOutputFile != null ? recordOutputFile.getAbsolutePath() : "");
		res.put("lastRecordedVideo", lastRecordedVideoPath);
		res.put("lastError", lastRecordingError);
		return res;
	}

	private JSONObject handleRamScan(JSONObject body) throws JSONException {
		String query = body.optString("query", "").trim();
		String typeFilter = body.optString("type", "any").toLowerCase(Locale.US);
		int maxResults = Math.max(1, Math.min(500, body.optInt("maxResults", 120)));

		scanTargets.clear();
		JSONArray items = new JSONArray();
		AppClassLoader loader = AppClassLoader.getInstance();
		Set<String> loadedClasses = AppClassLoader.getLoadedClassNames();

		// 1. Scan static fields of every loaded MIDlet class
		for (String clsName : loadedClasses) {
			if (items.length() >= maxResults) {
				break;
			}
			try {
				Class<?> cls = loader.loadClass(clsName);
				for (Field f : cls.getDeclaredFields()) {
					if (items.length() >= maxResults) {
						break;
					}
					if (!Modifier.isStatic(f.getModifiers())) {
						continue;
					}
					inspectFieldTarget(null, clsName, f, clsName + "." + f.getName(), query, typeFilter, maxResults, items);
				}
			} catch (Throwable ignored) {
			}
		}

		// 2. BFS object graph starting from MIDlet instance and active Displayable
		IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
		ArrayDeque<GraphNode> queue = new ArrayDeque<>();
		MIDlet midlet = MidletThread.getMidlet();
		if (midlet != null) {
			queue.add(new GraphNode(midlet, "MIDlet", 0));
			visited.put(midlet, Boolean.TRUE);
		}
		Displayable current = activity.getCurrent();
		if (current != null && !visited.containsKey(current)) {
			queue.add(new GraphNode(current, "Screen", 0));
			visited.put(current, Boolean.TRUE);
		}

		int objLimit = 2000;
		while (!queue.isEmpty() && visited.size() < objLimit && items.length() < maxResults) {
			GraphNode node = queue.poll();
			if (node == null || node.obj == null || node.depth > 5) {
				continue;
			}
			Class<?> cls = node.obj.getClass();
			while (cls != null && cls != Object.class && !isFrameworkClass(cls.getName())) {
				for (Field f : cls.getDeclaredFields()) {
					if (items.length() >= maxResults) {
						break;
					}
					if (Modifier.isStatic(f.getModifiers())) {
						continue;
					}
					String path = node.path + "." + f.getName();
					inspectFieldTarget(node.obj, cls.getName(), f, path, query, typeFilter, maxResults, items);
					try {
						f.setAccessible(true);
						Object child = f.get(node.obj);
						if (child != null && !f.getType().isPrimitive() && !(child instanceof String)
								&& !visited.containsKey(child) && !isFrameworkClass(child.getClass().getName())) {
							if (child.getClass().isArray() && !child.getClass().getComponentType().isPrimitive()) {
								int arrLen = Math.min(32, Array.getLength(child));
								for (int i = 0; i < arrLen && visited.size() < objLimit; i++) {
									Object elem = Array.get(child, i);
									if (elem != null && !visited.containsKey(elem)
											&& !isFrameworkClass(elem.getClass().getName())) {
										visited.put(elem, Boolean.TRUE);
										queue.add(new GraphNode(elem, path + "[" + i + "]", node.depth + 1));
									}
								}
							} else {
								visited.put(child, Boolean.TRUE);
								queue.add(new GraphNode(child, path, node.depth + 1));
							}
						}
					} catch (Throwable ignored) {
					}
				}
				cls = cls.getSuperclass();
			}
		}

		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("count", items.length());
		res.put("items", items);
		return res;
	}

	private JSONObject handleRamFilter(JSONObject body) throws JSONException {
		String query = body.optString("query", "").trim();
		String typeFilter = body.optString("type", "any").toLowerCase(Locale.US);
		JSONArray items = new JSONArray();
		for (String id : scanTargets.keySet().toArray(new String[0])) {
			RamTarget target = scanTargets.get(id);
			if (target == null) {
				continue;
			}
			try {
				Object val = target.readValue();
				if (matchesQuery(target.path, target.typeName, val, query, typeFilter)) {
					items.put(targetToJson(target, val));
				} else {
					scanTargets.remove(id);
				}
			} catch (Throwable e) {
				scanTargets.remove(id);
			}
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("count", items.length());
		res.put("items", items);
		return res;
	}

	private JSONObject handleRamWrite(JSONObject body) throws Exception {
		String id = body.has("id") ? body.getString("id") : body.getString("handleId");
		String value = body.getString("value");
		boolean freeze = body.optBoolean("freeze", false);
		RamTarget target = scanTargets.get(id);
		if (target == null) {
			FrozenEntry fe = frozenTargets.get(id);
			if (fe != null) {
				target = fe.target;
			}
		}
		if (target == null) {
			throw new IllegalArgumentException("Unknown RAM id: " + id + " (run /ram/scan first)");
		}
		target.writeValue(value);
		if (freeze) {
			frozenTargets.put(id, new FrozenEntry(target, value));
		} else {
			frozenTargets.remove(id);
		}
		Object readBack = target.readValue();
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("item", targetToJson(target, readBack));
		return res;
	}

	private JSONObject handleRamUnfreeze(JSONObject body) throws JSONException {
		String id = body.has("id") ? body.optString("id", "*") : body.optString("handleId", "*");
		if (id.isEmpty() || "*".equals(id)) {
			frozenTargets.clear();
		} else {
			frozenTargets.remove(id);
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("frozenCount", frozenTargets.size());
		return res;
	}

	private JSONObject handleRamList() throws JSONException {
		JSONArray hits = new JSONArray();
		for (RamTarget t : scanTargets.values()) {
			try {
				hits.put(targetToJson(t, t.readValue()));
			} catch (Throwable ignored) {
			}
			if (hits.length() >= 120) {
				break;
			}
		}
		JSONArray frozen = new JSONArray();
		for (FrozenEntry f : frozenTargets.values()) {
			try {
				frozen.put(targetToJson(f.target, f.target.readValue()));
			} catch (Throwable ignored) {
			}
		}
		JSONObject res = new JSONObject();
		res.put("ok", true);
		res.put("scanCount", scanTargets.size());
		res.put("frozenCount", frozenTargets.size());
		res.put("hits", hits);
		res.put("frozen", frozen);
		return res;
	}

	private JSONObject handleRestart() throws JSONException {
		frozenTargets.clear();
		StageManager.syncDataBackToExternal(activity, externalAppPath, internalAppPath);
		boolean stay = StudioPreferences.isStayInBrowserEnabled(activity);
		MidletThread.startAfterDestroy = new String[]{appName, externalAppPath, null, stay ? "1" : "0"};
		activity.runOnUiThread(MidletThread::triggerDestroyApp);
		return okJson("Restarting MIDlet cleanly from external stage");
	}

	private JSONObject handleStop() throws JSONException {
		frozenTargets.clear();
		StageManager.syncDataBackToExternal(activity, externalAppPath, internalAppPath);
		MidletThread.startAfterDestroy = null;
		activity.runOnUiThread(MidletThread::triggerDestroyApp);
		return okJson("Stopping MIDlet");
	}

	private static final class GraphNode {
		final Object obj;
		final String path;
		final int depth;

		GraphNode(Object obj, String path, int depth) {
			this.obj = obj;
			this.path = path;
			this.depth = depth;
		}
	}

	private void inspectFieldTarget(Object owner, String clsName, Field f, String path,
									String query, String typeFilter, int maxResults, JSONArray items) {
		try {
			Class<?> ft = f.getType();
			f.setAccessible(true);
			Object raw = f.get(owner);
			if (ft.isArray() && ft.getComponentType() != null && ft.getComponentType().isPrimitive() && raw != null) {
				String compName = ft.getComponentType().getSimpleName();
				int len = Math.min(64, Array.getLength(raw));
				for (int i = 0; i < len && items.length() < maxResults; i++) {
					Object val = Array.get(raw, i);
					String elemPath = path + "[" + i + "]";
					if (matchesQuery(elemPath, compName, val, query, typeFilter)) {
						String id = "r" + idSeq.getAndIncrement();
						RamTarget t = new RamTarget(id, owner, f, raw, i, elemPath, compName);
						scanTargets.put(id, t);
						items.put(targetToJson(t, val));
					}
				}
				return;
			}
			if (ft.isPrimitive() || ft == String.class) {
				String typeName = ft == String.class ? "String" : ft.getSimpleName();
				if (matchesQuery(path, typeName, raw, query, typeFilter)) {
					String id = "r" + idSeq.getAndIncrement();
					RamTarget t = new RamTarget(id, owner, f, null, -1, path, typeName);
					scanTargets.put(id, t);
					items.put(targetToJson(t, raw));
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private static boolean isFrameworkClass(String name) {
		return name.startsWith("java.")
				|| name.startsWith("javax.microedition.lcdui.")
				|| name.startsWith("javax.microedition.shell.")
				|| name.startsWith("javax.microedition.media.")
				|| name.startsWith("javax.microedition.m3g.")
				|| name.startsWith("android.")
				|| name.startsWith("androidx.")
				|| name.startsWith("dalvik.")
				|| name.startsWith("sun.");
	}

	private static boolean matchesQuery(String path, String typeName, Object val, String query, String typeFilter) {
		if (!"any".equals(typeFilter) && !typeName.equalsIgnoreCase(typeFilter)) {
			return false;
		}
		if (query == null || query.isEmpty()) {
			return true;
		}
		String strVal = val == null ? "null" : String.valueOf(val);
		if (strVal.equalsIgnoreCase(query) || strVal.toLowerCase(Locale.US).contains(query.toLowerCase(Locale.US))) {
			return true;
		}
		return path.toLowerCase(Locale.US).contains(query.toLowerCase(Locale.US));
	}

	private JSONObject targetToJson(RamTarget target, Object val) throws JSONException {
		JSONObject obj = new JSONObject();
		obj.put("id", target.id);
		obj.put("path", target.path);
		obj.put("type", target.typeName);
		obj.put("value", val == null ? JSONObject.NULL : String.valueOf(val));
		obj.put("frozen", frozenTargets.containsKey(target.id));
		return obj;
	}

	private static Object parseTypedValue(String typeName, String rawValue) {
		switch (typeName.toLowerCase(Locale.US)) {
			case "int":
				return Integer.parseInt(rawValue.trim());
			case "long":
				return Long.parseLong(rawValue.trim());
			case "short":
				return Short.parseShort(rawValue.trim());
			case "byte":
				return Byte.parseByte(rawValue.trim());
			case "float":
				return Float.parseFloat(rawValue.trim());
			case "double":
				return Double.parseDouble(rawValue.trim());
			case "boolean":
				return Boolean.parseBoolean(rawValue.trim());
			case "char":
				return rawValue.isEmpty() ? '\0' : rawValue.charAt(0);
			default:
				return rawValue;
		}
	}

	private static JSONObject okJson(String message) throws JSONException {
		JSONObject obj = new JSONObject();
		obj.put("ok", true);
		obj.put("message", message);
		return obj;
	}

	private static String errorJson(String message) {
		try {
			JSONObject obj = new JSONObject();
			obj.put("ok", false);
			obj.put("error", message == null ? "Error" : message);
			return obj.toString();
		} catch (JSONException e) {
			return "{\"ok\":false,\"error\":\"Error\"}";
		}
	}
}
