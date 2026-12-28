package ru.playsoftware.j2meloader.studio;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.util.Log;

import com.android.dx.command.dexer.Main;

import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.io.inputstream.ZipInputStream;
import net.lingala.zip4j.model.FileHeader;
import net.lingala.zip4j.model.ZipParameters;

import org.benf.cfr.reader.api.CfrDriver;
import org.benf.cfr.reader.api.OutputSinkFactory;
import org.benf.cfr.reader.api.SinkReturns;
import org.eclipse.jdt.core.compiler.CompilationProgress;
import org.eclipse.jdt.core.compiler.batch.BatchCompiler;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;
import ru.playsoftware.j2meloader.util.IOUtils;

public class StudioCompilerService extends Service {
	private static final String TAG = "StudioCompilerService";
	public static final int MSG_RUN_JOB = 1;
	public static final String KEY_JOB_FILE = "job_file";
	public static final String KEY_RESULT_FILE = "result_file";

	private static final int STUB_VERSION = 2;

	private HandlerThread workerThread;
	private Messenger serviceMessenger;

	@Override
	public void onCreate() {
		super.onCreate();
		workerThread = new HandlerThread("StudioCompilerWorker");
		workerThread.start();
		serviceMessenger = new Messenger(new IncomingHandler(workerThread.getLooper()));
	}

	@Override
	public IBinder onBind(Intent intent) {
		return serviceMessenger.getBinder();
	}

	@Override
	public void onDestroy() {
		if (workerThread != null) {
			workerThread.quitSafely();
		}
		super.onDestroy();
	}

	private final class IncomingHandler extends Handler {
		IncomingHandler(Looper looper) {
			super(looper);
		}

		@Override
		public void handleMessage(Message msg) {
			if (msg.what != MSG_RUN_JOB) {
				super.handleMessage(msg);
				return;
			}
			Bundle data = msg.getData();
			String jobPath = data != null ? data.getString(KEY_JOB_FILE, "") : "";
			String resultPath = data != null ? data.getString(KEY_RESULT_FILE, "") : "";
			JSONObject result = processJobFile(jobPath);
			if (!resultPath.isEmpty()) {
				try {
					FileUtils.writeText(new File(resultPath), result.toString(2));
				} catch (Exception e) {
					Log.e(TAG, "Failed writing compiler result file", e);
				}
			}
			if (msg.replyTo != null) {
				try {
					Message reply = Message.obtain(null, MSG_RUN_JOB);
					Bundle rb = new Bundle();
					rb.putString(KEY_RESULT_FILE, resultPath);
					reply.setData(rb);
					msg.replyTo.send(reply);
				} catch (Exception e) {
					Log.w(TAG, "Failed replying to compiler client: " + e.getMessage());
				}
			}
		}
	}

	private JSONObject processJobFile(String jobPath) {
		try {
			if (jobPath == null || jobPath.isEmpty()) {
				return errorObj("Missing compiler job file");
			}
			JSONObject job = new JSONObject(FileUtils.getText(jobPath));
			String action = job.optString("action", "");
			if ("decompile".equals(action)) {
				return runDecompile(job);
			}
			if ("compile_session".equals(action)) {
				return runCompileSession(job);
			}
			return errorObj("Unknown compiler action: " + action);
		} catch (Throwable t) {
			Log.e(TAG, "Compiler job crashed", t);
			return errorObj(t.getMessage() == null ? t.toString() : t.getMessage());
		}
	}

	// =====================================================================
	// 1. CFR DECOMPILE TO studio/phien/<sessionId>/src/
	// =====================================================================
	private JSONObject runDecompile(JSONObject job) throws Exception {
		String jarPath = job.optString("jarPath", "");
		String outSrcDirPath = job.optString("outSrcDir", "");
		String classFilter = job.optString("className", "").trim();
		int maxClasses = Math.max(1, Math.min(200, job.optInt("maxClasses", 40)));

		File jar = new File(jarPath);
		if (!jar.isFile()) {
			return errorObj("Khong tim thay file JAR de dich nguoc: " + jarPath);
		}
		File outDir = new File(outSrcDirPath);
		//noinspection ResultOfMethodCallIgnored
		outDir.mkdirs();

		File workJar = jar;
		File tempSubJar = null;
		final List<String> targetClasses = new ArrayList<>();
		try {
			if (!classFilter.isEmpty()) {
				String normFilter = classFilter.replace('.', '/');
				if (normFilter.endsWith(".class")) {
					normFilter = normFilter.substring(0, normFilter.length() - 6);
				}
				tempSubJar = new File(getCacheDir(), "cfr_sub_" + System.currentTimeMillis() + ".jar");
				try (ZipFile srcZip = new ZipFile(jar);
					 ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tempSubJar))) {
					for (FileHeader fh : srcZip.getFileHeaders()) {
						if (fh.isDirectory()) continue;
						String fn = fh.getFileName();
						if (!fn.endsWith(".class")) continue;
						String cn = fn.substring(0, fn.length() - 6);
						if (cn.equals(normFilter) || cn.startsWith(normFilter + "$") || cn.startsWith(normFilter)) {
							if (targetClasses.size() >= maxClasses) break;
							targetClasses.add(fn);
							zos.putNextEntry(new ZipEntry(fn));
							try (ZipInputStream zis = srcZip.getInputStream(fh)) {
								byte[] b = IOUtils.toByteArray(zis);
								zos.write(b);
							}
							zos.closeEntry();
						}
					}
				}
				if (targetClasses.isEmpty()) {
					return errorObj("Khong tim thay class khop voi '" + classFilter + "' trong JAR.");
				}
				workJar = tempSubJar;
			}

			final JSONArray writtenFiles = new JSONArray();
			final JSONArray errors = new JSONArray();
			final Map<String, String> cfrOpts = new HashMap<>();
			cfrOpts.put("showversion", "false");
			cfrOpts.put("comments", "false");

			OutputSinkFactory sinkFactory = new OutputSinkFactory() {
				@Override
				public List<SinkClass> getSupportedSinks(SinkType sinkType, Collection<SinkClass> available) {
					if (sinkType == SinkType.JAVA && available.contains(SinkClass.DECOMPILED)) {
						return Collections.singletonList(SinkClass.DECOMPILED);
					}
					if (sinkType == SinkType.EXCEPTION && available.contains(SinkClass.EXCEPTION_MESSAGE)) {
						return Collections.singletonList(SinkClass.EXCEPTION_MESSAGE);
					}
					return Collections.emptyList();
				}

				@Override
				@SuppressWarnings("unchecked")
				public <T> Sink<T> getSink(SinkType sinkType, SinkClass sinkClass) {
					if (sinkType == SinkType.JAVA && sinkClass == SinkClass.DECOMPILED) {
						return (Sink<T>) (Sink<SinkReturns.Decompiled>) d -> {
							if (writtenFiles.length() >= maxClasses) return;
							try {
								String pkg = d.getPackageName();
								String cls = d.getClassName();
								String rel = (pkg == null || pkg.isEmpty())
										? (cls + ".java")
										: (pkg.replace('.', '/') + "/" + cls + ".java");
								File dst = new File(outDir, rel);
								FileUtils.writeText(dst, d.getJava());
								writtenFiles.put(rel);
							} catch (Exception e) {
								errors.put(e.getMessage());
							}
						};
					}
					if (sinkType == SinkType.EXCEPTION && sinkClass == SinkClass.EXCEPTION_MESSAGE) {
						return (Sink<T>) (Sink<SinkReturns.ExceptionMessage>) em -> {
							if (errors.length() < 20) {
								errors.put(em.getMessage());
							}
						};
					}
					return ignored -> {
					};
				}
			};

			CfrDriver driver = new CfrDriver.Builder()
					.withOptions(cfrOpts)
					.withOutputSink(sinkFactory)
					.build();
			driver.analyse(Collections.singletonList(workJar.getAbsolutePath()));

			JSONObject res = new JSONObject();
			res.put("ok", writtenFiles.length() > 0 || errors.length() == 0);
			res.put("decompiledCount", writtenFiles.length());
			res.put("files", writtenFiles);
			res.put("errors", errors);
			res.put("srcDir", outDir.getAbsolutePath());
			return res;
		} finally {
			if (tempSubJar != null && tempSubJar.exists()) {
				//noinspection ResultOfMethodCallIgnored
				tempSubJar.delete();
			}
		}
	}

	// =====================================================================
	// 2. ECJ COMPILE + ZIP4J REPACK + DX -> converted.dex (read-only)
	// =====================================================================
	private JSONObject runCompileSession(JSONObject job) throws Exception {
		String modJarPath = job.optString("modJarPath", "");
		String srcDirPath = job.optString("srcDir", "");
		String appDirName = job.optString("appDirName", "").trim();
		String toolchainDirPath = job.optString("toolchainDir", "");
		JSONArray onlyFiles = job.optJSONArray("files");

		File modJar = new File(modJarPath);
		File srcDir = new File(srcDirPath);
		if (!modJar.isFile()) {
			return errorObj("Khong tim thay mod.jar: " + modJarPath);
		}
		if (!srcDir.isDirectory()) {
			return errorObj("Khong tim thay thu muc ma nguon: " + srcDirPath);
		}

		List<File> javaFiles = new ArrayList<>();
		if (onlyFiles != null && onlyFiles.length() > 0) {
			for (int i = 0; i < onlyFiles.length(); i++) {
				String rel = onlyFiles.optString(i, "").trim();
				if (!rel.isEmpty()) {
					File jf = new File(srcDir, rel);
					if (jf.isFile()) javaFiles.add(jf);
				}
			}
		} else {
			collectJavaFiles(srcDir, javaFiles);
		}

		File stubsJar = ensureJ2meStubsJar(this, new File(toolchainDirPath));
		File classesOutDir = new File(getCacheDir(), "ecj_classes_" + System.currentTimeMillis());
		if (classesOutDir.exists()) FileUtils.deleteDirectory(classesOutDir);
		//noinspection ResultOfMethodCallIgnored
		classesOutDir.mkdirs();

		try {
			int compiledJavaCount = 0;
			String ecjDiagnostics = "";

			if (!javaFiles.isEmpty()) {
				List<String> args = new ArrayList<>();
				args.add("-1.8");
				args.add("-source");
				args.add("1.8");
				args.add("-target");
				args.add("1.8");
				args.add("-proc:none");
				args.add("-encoding");
				args.add("UTF-8");
				args.add("-nowarn");
				args.add("-bootclasspath");
				args.add(stubsJar.getAbsolutePath());
				args.add("-classpath");
				args.add(modJar.getAbsolutePath());
				args.add("-d");
				args.add(classesOutDir.getAbsolutePath());
				for (File jf : javaFiles) {
					args.add(jf.getAbsolutePath());
				}

				StringWriter outSw = new StringWriter();
				StringWriter errSw = new StringWriter();
				boolean ok = BatchCompiler.compile(
						args.toArray(new String[0]),
						new PrintWriter(outSw),
						new PrintWriter(errSw),
						(CompilationProgress) null);
				ecjDiagnostics = (errSw.toString() + "\n" + outSw.toString()).trim();
				if (!ok) {
					return errorObj("Loi bien dich ECJ:\n" + clip(ecjDiagnostics, 2000));
				}

				// Repack all compiled .class files into mod.jar
				List<File> compiledClasses = new ArrayList<>();
				collectClassFiles(classesOutDir, compiledClasses);
				try (ZipFile zip = new ZipFile(modJar)) {
					String rootPrefix = classesOutDir.getAbsolutePath() + File.separator;
					for (File cf : compiledClasses) {
						String rel = cf.getAbsolutePath().substring(rootPrefix.length()).replace('\\', '/');
						if (zip.getFileHeader(rel) != null) {
							zip.removeFile(rel);
						}
						ZipParameters params = new ZipParameters();
						params.setFileNameInZip(rel);
						try (ByteArrayInputStream bais = new ByteArrayInputStream(FileUtils.getBytes(cf))) {
							zip.addStream(bais, params);
						}
					}
				}
				compiledJavaCount = javaFiles.size();
			}

			boolean dexed = false;
			String dexPath = "";
			if (!appDirName.isEmpty()) {
				File extAppDir = new File(Config.getAppDir(), appDirName);
				if (!extAppDir.isDirectory()) {
					return errorObj("Khong tim thay game da cai: " + appDirName);
				}
				File tmpDex = new File(extAppDir, "converted.dex.tmp");
				if (tmpDex.exists()) {
					//noinspection ResultOfMethodCallIgnored
					tmpDex.delete();
				}
				Main.main(new String[]{
						"--no-optimize",
						"--core-library",
						"--output=" + tmpDex.getAbsolutePath(),
						modJar.getAbsolutePath()
				});
				File dstDex = new File(extAppDir, "converted.dex");
				if (dstDex.exists() && !dstDex.canWrite()) {
					//noinspection ResultOfMethodCallIgnored
					dstDex.setWritable(true);
				}
				if (dstDex.exists()) {
					//noinspection ResultOfMethodCallIgnored
					dstDex.delete();
				}
				if (!tmpDex.renameTo(dstDex)) {
					FileUtils.copyFileUsingChannel(tmpDex, dstDex);
					//noinspection ResultOfMethodCallIgnored
					tmpDex.delete();
				}
				StageManager.enforceDexReadOnly(dstDex);

				File resJar = new File(extAppDir, "res.jar");
				FileUtils.copyFileUsingChannel(modJar, resJar);
				StageManager.clearRuntimeCaches(this, appDirName);
				StudioSystemMonitor.invalidateSizeCache();
				dexed = true;
				dexPath = dstDex.getAbsolutePath();
			}

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("compiledJavaFiles", compiledJavaCount);
			res.put("dexed", dexed);
			res.put("appDirName", appDirName);
			res.put("dexPath", dexPath);
			res.put("diagnostics", clip(ecjDiagnostics, 800));
			return res;
		} finally {
			FileUtils.deleteDirectory(classesOutDir);
		}
	}

	// =====================================================================
	// 3. ASM-SYNTHESIZED J2ME + JAVA BOOTCLASSPATH STUBS FOR ECJ
	// =====================================================================
	private static synchronized File ensureJ2meStubsJar(Context context, File toolchainDir) throws IOException {
		if (toolchainDir == null || toolchainDir.getPath().isEmpty()) {
			toolchainDir = StageManager.getStudioToolchainDir();
		}
		if (!toolchainDir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			toolchainDir.mkdirs();
		}
		File stubsJar = new File(toolchainDir, "j2me-stubs.jar");
		File stamp = new File(toolchainDir, "j2me-stubs.ver");
		if (stubsJar.isFile() && stubsJar.length() > 8192 && stamp.isFile()
				&& String.valueOf(STUB_VERSION).equals(FileUtils.getText(stamp.getAbsolutePath()).trim())) {
			return stubsJar;
		}

		Set<String> seedClasses = new HashSet<>(Arrays.asList(
				"java.lang.Object", "java.lang.Class", "java.lang.String", "java.lang.StringBuffer",
				"java.lang.StringBuilder", "java.lang.CharSequence", "java.lang.Comparable", "java.lang.Cloneable",
				"java.lang.Throwable", "java.lang.Exception", "java.lang.RuntimeException", "java.lang.Error",
				"java.lang.NullPointerException", "java.lang.IllegalArgumentException",
				"java.lang.IndexOutOfBoundsException", "java.lang.ArrayIndexOutOfBoundsException",
				"java.lang.ClassCastException", "java.lang.NumberFormatException",
				"java.lang.InterruptedException", "java.lang.ArithmeticException",
				"java.lang.IllegalStateException", "java.lang.SecurityException",
				"java.lang.System", "java.lang.Runtime", "java.lang.Math", "java.lang.Thread", "java.lang.Runnable",
				"java.lang.Boolean", "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
				"java.lang.Long", "java.lang.Float", "java.lang.Double", "java.lang.Character",
				"java.lang.Number", "java.lang.Enum", "java.lang.Void", "java.lang.ClassLoader",
				"java.lang.Override", "java.lang.SuppressWarnings", "java.lang.Deprecated",
				"java.lang.Iterable", "java.lang.AutoCloseable", "java.lang.ThreadLocal", "java.lang.StrictMath",
				"java.lang.ref.WeakReference", "java.lang.annotation.Annotation",
				"java.lang.annotation.Retention", "java.lang.annotation.Target",
				"java.lang.reflect.Array",
				"java.io.InputStream", "java.io.OutputStream", "java.io.ByteArrayInputStream",
				"java.io.ByteArrayOutputStream", "java.io.DataInput", "java.io.DataOutput",
				"java.io.DataInputStream", "java.io.DataOutputStream", "java.io.EOFException",
				"java.io.IOException", "java.io.InputStreamReader", "java.io.OutputStreamWriter",
				"java.io.PrintStream", "java.io.Reader", "java.io.Writer",
				"java.io.UnsupportedEncodingException", "java.io.Serializable",
				"java.util.Vector", "java.util.Hashtable", "java.util.Enumeration",
				"java.util.Random", "java.util.Date", "java.util.Calendar", "java.util.TimeZone",
				"java.util.Timer", "java.util.TimerTask", "java.util.Stack",
				"java.util.EmptyStackException", "java.util.NoSuchElementException",
				"java.util.List", "java.util.ArrayList", "java.util.Map", "java.util.HashMap",
				"java.util.Collection", "java.util.Iterator", "java.util.Set", "java.util.HashSet",
				"javax.microedition.midlet.MIDlet", "javax.microedition.midlet.MIDletStateChangeException",
				"javax.microedition.lcdui.Display", "javax.microedition.lcdui.Displayable",
				"javax.microedition.lcdui.Canvas", "javax.microedition.lcdui.Graphics",
				"javax.microedition.lcdui.Image", "javax.microedition.lcdui.Font",
				"javax.microedition.lcdui.Command", "javax.microedition.lcdui.CommandListener",
				"javax.microedition.lcdui.ItemCommandListener", "javax.microedition.lcdui.ItemStateListener",
				"javax.microedition.lcdui.Screen", "javax.microedition.lcdui.Form",
				"javax.microedition.lcdui.List", "javax.microedition.lcdui.Alert",
				"javax.microedition.lcdui.AlertType", "javax.microedition.lcdui.TextBox",
				"javax.microedition.lcdui.TextField", "javax.microedition.lcdui.StringItem",
				"javax.microedition.lcdui.ImageItem", "javax.microedition.lcdui.Choice",
				"javax.microedition.lcdui.ChoiceGroup", "javax.microedition.lcdui.Gauge",
				"javax.microedition.lcdui.Ticker", "javax.microedition.lcdui.CustomItem",
				"javax.microedition.lcdui.DateField", "javax.microedition.lcdui.Spacer",
				"javax.microedition.lcdui.game.GameCanvas", "javax.microedition.lcdui.game.Layer",
				"javax.microedition.lcdui.game.LayerManager", "javax.microedition.lcdui.game.Sprite",
				"javax.microedition.lcdui.game.TiledLayer",
				"javax.microedition.rms.RecordStore", "javax.microedition.rms.RecordStoreException",
				"javax.microedition.rms.RecordStoreFullException", "javax.microedition.rms.RecordStoreNotFoundException",
				"javax.microedition.rms.RecordStoreNotOpenException", "javax.microedition.rms.InvalidRecordIDException",
				"javax.microedition.rms.RecordEnumeration", "javax.microedition.rms.RecordComparator",
				"javax.microedition.rms.RecordFilter", "javax.microedition.rms.RecordListener",
				"javax.microedition.io.Connector", "javax.microedition.io.Connection",
				"javax.microedition.io.InputConnection", "javax.microedition.io.OutputConnection",
				"javax.microedition.io.StreamConnection", "javax.microedition.io.HttpConnection",
				"javax.microedition.io.SocketConnection", "javax.microedition.io.ConnectionNotFoundException",
				"javax.microedition.media.Manager", "javax.microedition.media.Player",
				"javax.microedition.media.PlayerListener", "javax.microedition.media.Control",
				"javax.microedition.media.MediaException", "javax.microedition.media.control.VolumeControl",
				"javax.microedition.m3g.Graphics3D", "javax.microedition.m3g.World",
				"javax.microedition.m3g.Node", "javax.microedition.m3g.Group",
				"javax.microedition.m3g.Camera", "javax.microedition.m3g.Mesh",
				"javax.microedition.m3g.Transform", "javax.microedition.m3g.Image2D",
				"com.nokia.mid.ui.FullCanvas", "com.nokia.mid.ui.DirectGraphics",
				"com.nokia.mid.ui.DirectUtils", "com.nokia.mid.ui.DeviceControl",
				"com.nokia.mid.sound.Sound", "com.nokia.mid.sound.SoundListener"
		));

		ArrayDeque<Class<?>> queue = new ArrayDeque<>();
		Set<String> seen = new HashSet<>();
		ClassLoader cl = context.getClassLoader();
		for (String name : seedClasses) {
			try {
				Class<?> c = Class.forName(name, false, cl);
				if (seen.add(c.getName())) {
					queue.add(c);
				}
			} catch (Throwable ignored) {
			}
		}

		File tmpJar = new File(toolchainDir, "j2me-stubs.tmp.jar");
		try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmpJar))) {
			while (!queue.isEmpty()) {
				Class<?> c = queue.poll();
				if (c == null || c.isArray() || c.isPrimitive() || c.isAnonymousClass() || c.isSynthetic()) continue;
				if (!isStubCandidatePackage(c.getName())) continue;

				enqueueRelated(c, queue, seen);
				byte[] bytes = generateStubBytecode(c);
				if (bytes != null) {
					zos.putNextEntry(new ZipEntry(c.getName().replace('.', '/') + ".class"));
					zos.write(bytes);
					zos.closeEntry();
				}
			}
		}
		if (stubsJar.exists()) {
			//noinspection ResultOfMethodCallIgnored
			stubsJar.delete();
		}
		if (!tmpJar.renameTo(stubsJar)) {
			FileUtils.copyFileUsingChannel(tmpJar, stubsJar);
			//noinspection ResultOfMethodCallIgnored
			tmpJar.delete();
		}
		FileUtils.writeText(stamp, String.valueOf(STUB_VERSION));
		return stubsJar;
	}

	private static void enqueueRelated(Class<?> c, ArrayDeque<Class<?>> queue, Set<String> seen) {
		try {
			Class<?> sup = c.getSuperclass();
			if (sup != null) enqueueOne(sup, queue, seen);
			for (Class<?> iface : c.getInterfaces()) enqueueOne(iface, queue, seen);
			for (Field f : c.getDeclaredFields()) {
				if (Modifier.isPublic(f.getModifiers()) || Modifier.isProtected(f.getModifiers())) {
					enqueueType(f.getType(), queue, seen);
				}
			}
			for (Constructor<?> ctor : c.getDeclaredConstructors()) {
				if (Modifier.isPublic(ctor.getModifiers()) || Modifier.isProtected(ctor.getModifiers())) {
					for (Class<?> pt : ctor.getParameterTypes()) enqueueType(pt, queue, seen);
					for (Class<?> et : ctor.getExceptionTypes()) enqueueType(et, queue, seen);
				}
			}
			for (Method m : c.getDeclaredMethods()) {
				if (Modifier.isPublic(m.getModifiers()) || Modifier.isProtected(m.getModifiers())) {
					enqueueType(m.getReturnType(), queue, seen);
					for (Class<?> pt : m.getParameterTypes()) enqueueType(pt, queue, seen);
					for (Class<?> et : m.getExceptionTypes()) enqueueType(et, queue, seen);
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private static void enqueueType(Class<?> t, ArrayDeque<Class<?>> queue, Set<String> seen) {
		while (t != null && t.isArray()) {
			t = t.getComponentType();
		}
		if (t != null) enqueueOne(t, queue, seen);
	}

	private static void enqueueOne(Class<?> c, ArrayDeque<Class<?>> queue, Set<String> seen) {
		if (c != null && !c.isPrimitive() && !c.isArray() && !c.isAnonymousClass()
				&& !c.isSynthetic() && isStubCandidatePackage(c.getName()) && seen.add(c.getName())) {
			queue.add(c);
		}
	}

	private static boolean isStubCandidatePackage(String name) {
		return name.startsWith("java.lang.") || name.startsWith("java.io.") || name.startsWith("java.util.")
				|| name.startsWith("javax.microedition.")
				|| name.startsWith("com.nokia.") || name.startsWith("com.siemens.")
				|| name.startsWith("com.samsung.") || name.startsWith("com.mascotcapsule.")
				|| name.startsWith("com.sonyericsson.") || name.startsWith("com.sprintpcs.")
				|| name.startsWith("com.motorola.") || name.startsWith("com.vodafone.")
				|| name.startsWith("com.j_phone.") || name.startsWith("com.jblend.")
				|| name.startsWith("com.kddi.") || name.startsWith("com.mot.")
				|| name.startsWith("com.mexa.") || name.startsWith("com.sun.midp.");
	}

	private static byte[] generateStubBytecode(Class<?> c) {
		try {
			ClassWriter cw = new ClassWriter(0);
			String internalName = Type.getInternalName(c);
			Class<?> sup = c.getSuperclass();
			String superInternal = sup != null ? Type.getInternalName(sup) : "java/lang/Object";
			if ("java/lang/Object".equals(internalName)) {
				superInternal = null;
			} else if (c.isInterface()) {
				superInternal = "java/lang/Object";
			}
			Class<?>[] ifaces = c.getInterfaces();
			String[] ifaceNames = new String[ifaces.length];
			for (int i = 0; i < ifaces.length; i++) {
				ifaceNames[i] = Type.getInternalName(ifaces[i]);
			}
			int classAccess = c.getModifiers() & (Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_INTERFACE
					| Opcodes.ACC_ABSTRACT | Opcodes.ACC_ENUM | Opcodes.ACC_ANNOTATION);
			if ((classAccess & Opcodes.ACC_INTERFACE) == 0) {
				classAccess |= Opcodes.ACC_SUPER;
			}
			cw.visit(Opcodes.V1_8, classAccess, internalName, null, superInternal, ifaceNames);

			for (Field f : c.getDeclaredFields()) {
				int mod = f.getModifiers();
				if (!Modifier.isPublic(mod) && !Modifier.isProtected(mod)) continue;
				int fAccess = mod & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_STATIC
						| Opcodes.ACC_FINAL | Opcodes.ACC_TRANSIENT | Opcodes.ACC_VOLATILE);
				Object constVal = null;
				if (Modifier.isStatic(mod) && Modifier.isFinal(mod)) {
					try {
						Class<?> ft = f.getType();
						if (ft.isPrimitive() || ft == String.class) {
							f.setAccessible(true);
							constVal = f.get(null);
						}
					} catch (Throwable ignored) {
					}
				}
				FieldVisitor fv = cw.visitField(fAccess, f.getName(), Type.getDescriptor(f.getType()), null, constVal);
				if (fv != null) fv.visitEnd();
			}

			for (Constructor<?> ctor : c.getDeclaredConstructors()) {
				int mod = ctor.getModifiers();
				if (!Modifier.isPublic(mod) && !Modifier.isProtected(mod)) continue;
				int mAccess = mod & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_VARARGS);
				String desc = Type.getConstructorDescriptor(ctor);
				Class<?>[] exTypes = ctor.getExceptionTypes();
				String[] exNames = toInternalArray(exTypes);
				MethodVisitor mv = cw.visitMethod(mAccess, "<init>", desc, null, exNames);
				mv.visitCode();
				if (superInternal != null) {
					mv.visitVarInsn(Opcodes.ALOAD, 0);
					mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superInternal, "<init>", "()V", false);
				}
				mv.visitInsn(Opcodes.RETURN);
				mv.visitMaxs(1, Math.max(1, Type.getArgumentsAndReturnSizes(desc) >> 2));
				mv.visitEnd();
			}

			for (Method m : c.getDeclaredMethods()) {
				int mod = m.getModifiers();
				if (!Modifier.isPublic(mod) && !Modifier.isProtected(mod)) continue;
				if (m.isBridge() || m.isSynthetic()) continue;
				int mAccess = mod & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_STATIC
						| Opcodes.ACC_FINAL | Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_ABSTRACT | Opcodes.ACC_VARARGS);
				String desc = Type.getMethodDescriptor(m);
				String[] exNames = toInternalArray(m.getExceptionTypes());
				MethodVisitor mv = cw.visitMethod(mAccess, m.getName(), desc, null, exNames);
				if (!Modifier.isAbstract(mAccess) && !c.isInterface()) {
					mv.visitCode();
					emitDefaultReturn(mv, Type.getReturnType(m));
					mv.visitMaxs(2, Math.max(1, Type.getArgumentsAndReturnSizes(desc) >> 2));
				}
				mv.visitEnd();
			}
			cw.visitEnd();
			return cw.toByteArray();
		} catch (Throwable t) {
			return null;
		}
	}

	private static String[] toInternalArray(Class<?>[] classes) {
		if (classes == null || classes.length == 0) return null;
		String[] out = new String[classes.length];
		for (int i = 0; i < classes.length; i++) {
			out[i] = Type.getInternalName(classes[i]);
		}
		return out;
	}

	private static void emitDefaultReturn(MethodVisitor mv, Type ret) {
		switch (ret.getSort()) {
			case Type.VOID:
				mv.visitInsn(Opcodes.RETURN);
				break;
			case Type.BOOLEAN:
			case Type.BYTE:
			case Type.CHAR:
			case Type.SHORT:
			case Type.INT:
				mv.visitInsn(Opcodes.ICONST_0);
				mv.visitInsn(Opcodes.IRETURN);
				break;
			case Type.LONG:
				mv.visitInsn(Opcodes.LCONST_0);
				mv.visitInsn(Opcodes.LRETURN);
				break;
			case Type.FLOAT:
				mv.visitInsn(Opcodes.FCONST_0);
				mv.visitInsn(Opcodes.FRETURN);
				break;
			case Type.DOUBLE:
				mv.visitInsn(Opcodes.DCONST_0);
				mv.visitInsn(Opcodes.DRETURN);
				break;
			default:
				mv.visitInsn(Opcodes.ACONST_NULL);
				mv.visitInsn(Opcodes.ARETURN);
				break;
		}
	}

	private static void collectJavaFiles(File dir, List<File> out) {
		File[] list = dir.listFiles();
		if (list == null) return;
		Arrays.sort(list);
		for (File f : list) {
			if (f.isDirectory()) collectJavaFiles(f, out);
			else if (f.isFile() && f.getName().endsWith(".java")) out.add(f);
		}
	}

	private static void collectClassFiles(File dir, List<File> out) {
		File[] list = dir.listFiles();
		if (list == null) return;
		for (File f : list) {
			if (f.isDirectory()) collectClassFiles(f, out);
			else if (f.isFile() && f.getName().endsWith(".class")) out.add(f);
		}
	}

	private static String clip(String s, int max) {
		if (s == null) return "";
		return s.length() <= max ? s : (s.substring(0, max) + "\n...(truncated)");
	}

	private static JSONObject errorObj(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Compiler service error" : msg);
		} catch (JSONException ignored) {
		}
		return o;
	}
}
