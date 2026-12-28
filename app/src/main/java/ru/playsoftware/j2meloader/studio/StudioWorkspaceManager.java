package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import com.android.dx.command.dexer.Main;

import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.io.inputstream.ZipInputStream;
import net.lingala.zip4j.model.FileHeader;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import java.util.jar.JarFile;

import ru.playsoftware.j2meloader.applist.AppItem;
import ru.playsoftware.j2meloader.appsdb.AppDatabase;
import ru.playsoftware.j2meloader.appsdb.AppItemDao;
import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.config.ProfileModel;
import ru.playsoftware.j2meloader.config.ProfilesManager;
import ru.playsoftware.j2meloader.util.FileUtils;
import ru.playsoftware.j2meloader.util.IOUtils;
import ru.playsoftware.j2meloader.util.ZipUtils;
import ru.woesss.j2me.jar.Descriptor;

public final class StudioWorkspaceManager {
	private static final String TAG = "StudioWorkspace";
	private static final int MAX_CHUNK_BYTES = 256 * 1024;

	private StudioWorkspaceManager() {
	}

	public static File resolveWorkspacePath(Context context, String rawPath) throws IOException {
		StageManager.ensureStudioDirectories(context);
		String emuPath = Config.getEmulatorDir();
		File emuRoot = new File(emuPath).getCanonicalFile();
		File studioRoot = StageManager.getStudioRootDir().getCanonicalFile();

		if (rawPath == null || rawPath.trim().isEmpty()) {
			return studioRoot;
		}
		String p = rawPath.trim().replace('\\', '/');
		while (p.startsWith("./")) {
			p = p.substring(2);
		}
		File candidate;
		if (p.startsWith("/")) {
			File abs = new File(p).getCanonicalFile();
			if (isSameOrChild(emuRoot, abs)) {
				candidate = abs;
			} else {
				String trimmed = p.substring(1);
				candidate = new File(studioRoot, trimmed).getCanonicalFile();
			}
		} else if (p.equals("studio") || p.startsWith("studio/")) {
			candidate = new File(emuRoot, p).getCanonicalFile();
		} else if (p.startsWith("converted/") || p.startsWith("data/") || p.startsWith("configs/")
				|| p.startsWith("downloads/") || p.startsWith("studio_inbox/")) {
			candidate = new File(emuRoot, p).getCanonicalFile();
		} else {
			candidate = new File(studioRoot, p).getCanonicalFile();
		}

		if (!isSameOrChild(emuRoot, candidate)) {
			throw new SecurityException("PATH_OUTSIDE_WORKSPACE: " + rawPath);
		}
		return candidate;
	}

	public static boolean isSameOrChild(File parent, File child) {
		try {
			String p = parent.getCanonicalPath();
			String c = child.getCanonicalPath();
			return c.equals(p) || c.startsWith(p + File.separator);
		} catch (IOException e) {
			return false;
		}
	}

	public static boolean isInsideGoc(File file) {
		try {
			File goc = StageManager.getStudioGocDir().getCanonicalFile();
			File target = file.getCanonicalFile();
			return isSameOrChild(goc, target);
		} catch (IOException e) {
			return true;
		}
	}

	public static void assertWritableTarget(File file) throws IOException {
		if (isInsideGoc(file)) {
			throw new SecurityException("GOC_READ_ONLY: Thu muc studio/goc/ chi doc, khong duoc sua/xoa.");
		}
	}

	public static String toRelativeToStudio(File file) {
		try {
			String studio = StageManager.getStudioRootDir().getCanonicalPath();
			String emu = new File(Config.getEmulatorDir()).getCanonicalPath();
			String c = file.getCanonicalPath();
			if (c.equals(studio)) return "";
			if (c.startsWith(studio + File.separator)) {
				return "studio/" + c.substring(studio.length() + 1).replace('\\', '/');
			}
			if (c.startsWith(emu + File.separator)) {
				return c.substring(emu.length() + 1).replace('\\', '/');
			}
			return c;
		} catch (IOException e) {
			return file.getAbsolutePath();
		}
	}

	// --- User-only Import Original JAR into goc/ (not called by AI file-write endpoints) ---
	public static JSONObject importJarToGocFromUri(Context context, Uri uri) {
		try {
			StageManager.ensureStudioDirectories(context);
			String name = FileUtils.getDisplayName(context, uri);
			if (name.isEmpty() || !name.toLowerCase(Locale.US).endsWith(".jar")) {
				name = "game_" + System.currentTimeMillis() + ".jar";
			}
			name = name.replaceAll(FileUtils.ILLEGAL_FILENAME_CHARS, "_");
			File dst = new File(StageManager.getStudioGocDir(), name);
			if (dst.exists()) {
				String base = name.substring(0, name.length() - 4);
				dst = new File(StageManager.getStudioGocDir(), base + "_" + (System.currentTimeMillis() % 10000) + ".jar");
			}
			FileUtils.copyFileFromUri(context, uri, dst);
			StudioSystemMonitor.invalidateSizeCache();
			String hash = sha256File(dst);
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("name", dst.getName());
			res.put("path", toRelativeToStudio(dst));
			res.put("size", dst.length());
			res.put("sha256", hash);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject listGocJars(Context context) {
		try {
			StageManager.ensureStudioDirectories(context);
			File goc = StageManager.getStudioGocDir();
			File[] files = goc.listFiles();
			JSONArray arr = new JSONArray();
			if (files != null) {
				Arrays.sort(files, Comparator.comparing(File::getName));
				for (File f : files) {
					if (f.isFile() && f.getName().toLowerCase(Locale.US).endsWith(".jar")) {
						JSONObject item = new JSONObject();
						item.put("name", f.getName());
						item.put("path", toRelativeToStudio(f));
						item.put("size", f.length());
						item.put("modifiedMs", f.lastModified());
						arr.put(item);
					}
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("items", arr);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Safe Trash Bin (studio/rac/) ---
	public static JSONObject moveToTrash(Context context, String rawPath) {
		try {
			StageManager.ensureStudioDirectories(context);
			File target = resolveWorkspacePath(context, rawPath);
			assertWritableTarget(target);
			File studioRoot = StageManager.getStudioRootDir().getCanonicalFile();
			File trashRoot = StageManager.getStudioTrashDir().getCanonicalFile();
			if (target.equals(studioRoot) || target.equals(trashRoot) || isSameOrChild(trashRoot, target)) {
				return errorObj("Khong the dua thu muc he thong vao thung rac.");
			}
			if (!target.exists()) {
				return errorObj("Khong tim thay: " + rawPath);
			}
			String id = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
					+ "_" + UUID.randomUUID().toString().substring(0, 6);
			File binItem = new File(trashRoot, id + "__" + target.getName());
			moveRecursive(target, binItem);

			JSONObject meta = new JSONObject();
			meta.put("id", id);
			meta.put("trashItem", binItem.getName());
			meta.put("originalPath", toRelativeToStudio(target));
			meta.put("deletedAtMs", System.currentTimeMillis());
			meta.put("isDirectory", binItem.isDirectory());
			meta.put("size", StudioSystemMonitor.dirSizeBytes(binItem));
			FileUtils.writeText(new File(trashRoot, id + ".meta.json"), meta.toString(2));
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("trashId", id);
			res.put("originalPath", meta.optString("originalPath"));
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject listTrash(Context context) {
		try {
			StageManager.ensureStudioDirectories(context);
			File trash = StageManager.getStudioTrashDir();
			File[] files = trash.listFiles();
			JSONArray arr = new JSONArray();
			if (files != null) {
				Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
				for (File f : files) {
					if (f.isFile() && f.getName().endsWith(".meta.json")) {
						try {
							JSONObject meta = new JSONObject(FileUtils.getText(f.getAbsolutePath()));
							arr.put(meta);
						} catch (Exception ignored) {
						}
					}
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("items", arr);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject restoreFromTrash(Context context, String idOrOriginalPath) {
		try {
			StageManager.ensureStudioDirectories(context);
			if (idOrOriginalPath == null || idOrOriginalPath.trim().isEmpty()) {
				return errorObj("Thieu trashId hoac duong dan goc can khoi phuc.");
			}
			String q = idOrOriginalPath.trim();
			File trash = StageManager.getStudioTrashDir();
			File[] metas = trash.listFiles((dir, name) -> name.endsWith(".meta.json"));
			File matchedMetaFile = null;
			JSONObject matchedMeta = null;
			if (metas != null) {
				Arrays.sort(metas, Comparator.comparingLong(File::lastModified).reversed());
				for (File mf : metas) {
					try {
						JSONObject m = new JSONObject(FileUtils.getText(mf.getAbsolutePath()));
						if (q.equals(m.optString("id")) || q.equals(m.optString("originalPath"))
								|| q.equals(m.optString("trashItem"))) {
							matchedMetaFile = mf;
							matchedMeta = m;
							break;
						}
					} catch (Exception ignored) {
					}
				}
			}
			if (matchedMeta == null) {
				return errorObj("Khong tim thay muc trong studio/rac/: " + q);
			}
			File trashPayload = new File(trash, matchedMeta.optString("trashItem"));
			if (!trashPayload.exists()) {
				return errorObj("Du lieu thung rac khong ton tai.");
			}
			String origRel = matchedMeta.optString("originalPath");
			File dst = resolveWorkspacePath(context, origRel);
			assertWritableTarget(dst);
			if (dst.exists()) {
				File parent = dst.getParentFile();
				dst = new File(parent, "restored_" + dst.getName());
			}
			moveRecursive(trashPayload, dst);
			//noinspection ResultOfMethodCallIgnored
			matchedMetaFile.delete();
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("restoredPath", toRelativeToStudio(dst));
			res.put("id", matchedMeta.optString("id"));
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Mod Sessions (studio/phien/<sessionId>/) & Export (studio/xuat/) ---
	public static JSONObject createSession(Context context, String sourceJarPath, String sessionName) {
		try {
			StageManager.ensureStudioDirectories(context);
			File srcJar = resolveWorkspacePath(context, sourceJarPath);
			if (!srcJar.isFile()) {
				return errorObj("Khong tim thay file JAR nguon: " + sourceJarPath);
			}
			Descriptor desc = readJarDescriptor(srcJar);
			String safeBase = (sessionName != null && !sessionName.trim().isEmpty())
					? sessionName.trim()
					: (desc != null ? desc.getName() : srcJar.getName().replace(".jar", ""));
			safeBase = safeBase.replaceAll("[^a-zA-Z0-9._-]", "_");
			if (safeBase.isEmpty()) safeBase = "session";
			String sessionId = safeBase + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());

			File sessionDir = new File(StageManager.getStudioPhienDir(), sessionId);
			while (sessionDir.exists()) {
				sessionId = safeBase + "_" + System.currentTimeMillis();
				sessionDir = new File(StageManager.getStudioPhienDir(), sessionId);
			}
			//noinspection ResultOfMethodCallIgnored
			sessionDir.mkdirs();
			//noinspection ResultOfMethodCallIgnored
			new File(sessionDir, "checkpoints").mkdirs();
			//noinspection ResultOfMethodCallIgnored
			new File(sessionDir, "src").mkdirs();

			File modJar = new File(sessionDir, "mod.jar");
			FileUtils.copyFileUsingChannel(srcJar, modJar);

			String srcSha = sha256File(srcJar);
			JSONObject meta = new JSONObject();
			meta.put("sessionId", sessionId);
			meta.put("name", sessionName != null && !sessionName.trim().isEmpty() ? sessionName.trim() : safeBase);
			meta.put("sourceJar", toRelativeToStudio(srcJar));
			meta.put("sourceSha256", srcSha);
			meta.put("modJar", toRelativeToStudio(modJar));
			meta.put("midletName", desc != null ? desc.getName() : "");
			meta.put("vendor", desc != null ? desc.getVendor() : "");
			meta.put("version", desc != null ? desc.getVersion() : "");
			meta.put("createdAtMs", System.currentTimeMillis());
			meta.put("createdAt", nowIso());
			meta.put("checkpoints", new JSONArray());
			FileUtils.writeText(new File(sessionDir, "session.json"), meta.toString(2));
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject(meta.toString());
			res.put("ok", true);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject listSessions(Context context) {
		try {
			StageManager.ensureStudioDirectories(context);
			File phien = StageManager.getStudioPhienDir();
			File[] dirs = phien.listFiles();
			JSONArray arr = new JSONArray();
			if (dirs != null) {
				Arrays.sort(dirs, Comparator.comparingLong(File::lastModified).reversed());
				for (File d : dirs) {
					if (!d.isDirectory()) continue;
					File metaFile = new File(d, "session.json");
					JSONObject meta;
					if (metaFile.isFile()) {
						meta = new JSONObject(FileUtils.getText(metaFile.getAbsolutePath()));
					} else {
						meta = new JSONObject();
						meta.put("sessionId", d.getName());
						meta.put("modJar", toRelativeToStudio(new File(d, "mod.jar")));
					}
					File modJar = new File(d, "mod.jar");
					meta.put("modJarExists", modJar.isFile());
					meta.put("modJarSize", modJar.isFile() ? modJar.length() : 0L);
					arr.put(meta);
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("sessions", arr);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject getSession(Context context, String sessionId) {
		try {
			File sessionDir = resolveSessionDir(context, sessionId);
			File metaFile = new File(sessionDir, "session.json");
			JSONObject meta = metaFile.isFile()
					? new JSONObject(FileUtils.getText(metaFile.getAbsolutePath()))
					: new JSONObject().put("sessionId", sessionDir.getName());
			meta.put("ok", true);
			meta.put("sessionDir", toRelativeToStudio(sessionDir));
			meta.put("modJar", toRelativeToStudio(new File(sessionDir, "mod.jar")));
			return meta;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject exportSessionToXuat(Context context, String sessionId, String exportName) {
		try {
			StageManager.ensureStudioDirectories(context);
			File sessionDir = resolveSessionDir(context, sessionId);
			File modJar = new File(sessionDir, "mod.jar");
			if (!modJar.isFile()) {
				return errorObj("Phien chua co mod.jar: " + sessionId);
			}
			Descriptor desc = readJarDescriptor(modJar);
			String base = (exportName != null && !exportName.trim().isEmpty())
					? exportName.trim()
					: (sessionId + "_mod");
			if (!base.toLowerCase(Locale.US).endsWith(".jar")) {
				base += ".jar";
			}
			base = base.replaceAll(FileUtils.ILLEGAL_FILENAME_CHARS, "_");
			File outJar = new File(StageManager.getStudioXuatDir(), base);
			FileUtils.copyFileUsingChannel(modJar, outJar);

			JSONObject meta = new JSONObject();
			meta.put("exportFile", outJar.getName());
			meta.put("path", toRelativeToStudio(outJar));
			meta.put("sessionId", sessionDir.getName());
			meta.put("sha256", sha256File(outJar));
			meta.put("size", outJar.length());
			meta.put("midletName", desc != null ? desc.getName() : "");
			meta.put("vendor", desc != null ? desc.getVendor() : "");
			meta.put("version", desc != null ? desc.getVersion() : "");
			meta.put("exportedAt", nowIso());
			FileUtils.writeText(new File(StageManager.getStudioXuatDir(), outJar.getName() + ".meta.json"), meta.toString(2));
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject(meta.toString());
			res.put("ok", true);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Checkpoints (mod.jar + RMS saves + config) ---
	public static JSONObject checkpointSave(Context context, String sessionId, String label, String appDirName) {
		try {
			StageManager.ensureStudioDirectories(context);
			File sessionDir = resolveSessionDir(context, sessionId);
			File cpRoot = new File(sessionDir, "checkpoints");
			//noinspection ResultOfMethodCallIgnored
			cpRoot.mkdirs();

			String cpId = "cp_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
					+ "_" + (System.currentTimeMillis() % 1000);
			File cpDir = new File(cpRoot, cpId);
			//noinspection ResultOfMethodCallIgnored
			cpDir.mkdirs();

			File modJar = new File(sessionDir, "mod.jar");
			String jarSha = "";
			if (modJar.isFile()) {
				File cpJar = new File(cpDir, "mod.jar");
				FileUtils.copyFileUsingChannel(modJar, cpJar);
				jarSha = sha256File(cpJar);
			}
			File srcDir = new File(sessionDir, "src");
			if (srcDir.isDirectory() && hasFiles(srcDir)) {
				FileUtils.copyFiles(srcDir, new File(cpDir, "src"), null);
			}
			boolean hasSave = false;
			if (appDirName != null && !appDirName.trim().isEmpty()) {
				String cleanApp = appDirName.trim();
				// If live internal stage has newer RMS save, sync it back first
				File runtimeData = new File(StageManager.getInternalRuntimeRoot(context).getPath()
						+ Config.MIDLET_DATA_DIR, cleanApp);
				File extData = new File(Config.getDataDir(), cleanApp);
				if (runtimeData.isDirectory() && hasFiles(runtimeData)) {
					FileUtils.syncDirectoryIncremental(runtimeData, extData);
				}
				if (extData.isDirectory() && hasFiles(extData)) {
					FileUtils.copyFiles(extData, new File(cpDir, "rms_data"), null);
					hasSave = true;
				}
				File extCfg = new File(Config.getConfigsDir(), cleanApp);
				if (extCfg.isDirectory() && hasFiles(extCfg)) {
					FileUtils.copyFiles(extCfg, new File(cpDir, "config"), null);
				}
			}

			JSONObject meta = new JSONObject();
			meta.put("cpId", cpId);
			meta.put("label", label == null ? "" : label.trim());
			meta.put("sessionId", sessionDir.getName());
			meta.put("appDirName", appDirName == null ? "" : appDirName.trim());
			meta.put("hasSave", hasSave);
			meta.put("jarSha256", jarSha);
			meta.put("createdAtMs", System.currentTimeMillis());
			meta.put("createdAt", nowIso());
			FileUtils.writeText(new File(cpDir, "checkpoint.json"), meta.toString(2));

			// Append to session.json history
			File sessionMetaFile = new File(sessionDir, "session.json");
			if (sessionMetaFile.isFile()) {
				try {
					JSONObject sm = new JSONObject(FileUtils.getText(sessionMetaFile.getAbsolutePath()));
					JSONArray cps = sm.optJSONArray("checkpoints");
					if (cps == null) cps = new JSONArray();
					cps.put(meta);
					sm.put("checkpoints", cps);
					FileUtils.writeText(sessionMetaFile, sm.toString(2));
				} catch (Exception ignored) {
				}
			}
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject(meta.toString());
			res.put("ok", true);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject checkpointList(Context context, String sessionId) {
		try {
			File sessionDir = resolveSessionDir(context, sessionId);
			File cpRoot = new File(sessionDir, "checkpoints");
			File[] dirs = cpRoot.listFiles();
			JSONArray arr = new JSONArray();
			if (dirs != null) {
				Arrays.sort(dirs, Comparator.comparingLong(File::lastModified).reversed());
				for (File d : dirs) {
					if (!d.isDirectory()) continue;
					File mf = new File(d, "checkpoint.json");
					if (mf.isFile()) {
						arr.put(new JSONObject(FileUtils.getText(mf.getAbsolutePath())));
					} else {
						arr.put(new JSONObject().put("cpId", d.getName()));
					}
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("sessionId", sessionDir.getName());
			res.put("checkpoints", arr);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject checkpointRestore(Context context, String sessionId, String cpId, String appDirNameOverride) {
		try {
			File sessionDir = resolveSessionDir(context, sessionId);
			File cpDir = new File(new File(sessionDir, "checkpoints"), cpId);
			if (!cpDir.isDirectory()) {
				return errorObj("Khong tim thay checkpoint: " + cpId);
			}
			File cpMetaFile = new File(cpDir, "checkpoint.json");
			JSONObject cpMeta = cpMetaFile.isFile()
					? new JSONObject(FileUtils.getText(cpMetaFile.getAbsolutePath()))
					: new JSONObject();

			File cpJar = new File(cpDir, "mod.jar");
			File modJar = new File(sessionDir, "mod.jar");
			if (cpJar.isFile()) {
				FileUtils.copyFileUsingChannel(cpJar, modJar);
			}
			File cpSrc = new File(cpDir, "src");
			if (cpSrc.isDirectory()) {
				File dstSrc = new File(sessionDir, "src");
				FileUtils.deleteDirectory(dstSrc);
				FileUtils.copyFiles(cpSrc, dstSrc, null);
			}

			String targetApp = (appDirNameOverride != null && !appDirNameOverride.trim().isEmpty())
					? appDirNameOverride.trim()
					: cpMeta.optString("appDirName", "");
			boolean restoredSave = false;
			if (!targetApp.isEmpty()) {
				File cpSave = new File(cpDir, "rms_data");
				if (cpSave.isDirectory()) {
					File extData = new File(Config.getDataDir(), targetApp);
					FileUtils.deleteDirectory(extData);
					FileUtils.copyFiles(cpSave, extData, null);
					File runtimeData = new File(StageManager.getInternalRuntimeRoot(context).getPath()
							+ Config.MIDLET_DATA_DIR, targetApp);
					if (runtimeData.getParentFile() != null) {
						FileUtils.syncDirectoryIncremental(extData, runtimeData);
					}
					restoredSave = true;
				}
				File cpCfg = new File(cpDir, "config");
				if (cpCfg.isDirectory()) {
					File extCfg = new File(Config.getConfigsDir(), targetApp);
					FileUtils.copyFiles(cpCfg, extCfg, null);
				}
			}
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("sessionId", sessionDir.getName());
			res.put("cpId", cpId);
			res.put("restoredJar", cpJar.isFile());
			res.put("restoredSave", restoredSave);
			res.put("appDirName", targetApp);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Headless Game Installer from studio/goc or studio/xuat or studio/phien ---
	public static JSONObject installGameFromJar(Context context, String jarPath, String preferredAppDirName, boolean overwrite) {
		try {
			StageManager.ensureStudioDirectories(context);
			File srcJar = resolveWorkspacePath(context, jarPath);
			if (!srcJar.isFile()) {
				return errorObj("Khong tim thay file JAR: " + jarPath);
			}
			Descriptor desc = readJarDescriptor(srcJar);
			if (desc == null) {
				return errorObj("JAR thieu META-INF/MANIFEST.MF hop le.");
			}

			String dbPath = Config.getEmulatorDir() + Config.APPS_DB_NAME;
			AppDatabase db = AppDatabase.open(dbPath);
			try {
				AppItemDao dao = db.appItemDao();
				String name = desc.getName();
				String vendor = desc.getVendor();
				AppItem existing = (preferredAppDirName != null && !preferredAppDirName.trim().isEmpty())
						? null
						: dao.get(name, vendor);

				String appDirName;
				if (preferredAppDirName != null && !preferredAppDirName.trim().isEmpty()) {
					appDirName = preferredAppDirName.trim().replaceAll(FileUtils.ILLEGAL_FILENAME_CHARS, "_");
				} else if (existing != null) {
					appDirName = existing.getPath();
				} else {
					String clean = name.replaceAll(FileUtils.ILLEGAL_FILENAME_CHARS, "").trim();
					if (clean.isEmpty()) clean = "Game";
					String appsDir = Config.getAppDir();
					File dir = new File(appsDir, clean);
					for (int i = 1; dir.exists(); i++) {
						dir = new File(appsDir, clean + "_" + i);
					}
					appDirName = dir.getName();
				}

				File targetDir = new File(Config.getAppDir(), appDirName);
				if (targetDir.exists() && !overwrite && existing == null && (preferredAppDirName == null || preferredAppDirName.isEmpty())) {
					return errorObj("Game da ton tai trong " + appDirName + " (dat overwrite=true de ghi de).");
				}

				File parent = new File(Config.getAppDir());
				if (!parent.exists()) {
					//noinspection ResultOfMethodCallIgnored
					parent.mkdirs();
				}
				File tmpDir = new File(parent, ".studio_inst_" + System.currentTimeMillis());
				if (!tmpDir.mkdirs()) {
					return errorObj("Khong tao duoc thu muc tam cai game.");
				}

				try {
					File tmpDex = new File(tmpDir, "converted.dex");
					synchronized (StudioBridgeServer.DEX_LOCK) {
						Main.main(new String[]{
								"--no-optimize",
								"--core-library",
								"--output=" + tmpDex.getAbsolutePath(),
								srcJar.getAbsolutePath()
						});
					}
					StageManager.enforceDexReadOnly(tmpDex);

					File resJar = new File(tmpDir, "res.jar");
					FileUtils.copyFileUsingChannel(srcJar, resJar);
					String icon = desc.getIcon();
					File iconFile = new File(tmpDir, "icon.png");
					if (icon != null && !icon.isEmpty()) {
						try {
							ZipUtils.unzipEntry(resJar, icon, iconFile);
						} catch (IOException e) {
							icon = null;
							//noinspection ResultOfMethodCallIgnored
							iconFile.delete();
						}
					}
					desc.writeTo(new File(tmpDir, "converted.dex.conf"));

					if (targetDir.exists()) {
						FileUtils.deleteDirectory(targetDir);
					}
					if (!tmpDir.renameTo(targetDir)) {
						FileUtils.copyFiles(tmpDir, targetDir, null);
						FileUtils.deleteDirectory(tmpDir);
					}
					StageManager.enforceDexReadOnly(new File(targetDir, "converted.dex"));

					// Ensure default profile config exists (preserve existing config/saves on update!)
					File cfgDir = new File(Config.getConfigsDir(), appDirName);
					if (!cfgDir.exists()) {
						//noinspection ResultOfMethodCallIgnored
						cfgDir.mkdirs();
					}
					File cfgFile = new File(cfgDir, "config.json");
					if (!cfgFile.exists()) {
						ProfileModel model = new ProfileModel(cfgDir);
						ProfilesManager.saveConfig(model);
					}
					File dataDir = new File(Config.getDataDir(), appDirName);
					if (!dataDir.exists()) {
						//noinspection ResultOfMethodCallIgnored
						dataDir.mkdirs();
					}

					AppItem app = new AppItem(appDirName, name, vendor, desc.getVersion());
					if (icon != null) {
						app.setImagePathExt(Config.MIDLET_ICON_FILE);
					}
					if (existing != null) {
						app.setId(existing.getId());
						app.setTitle(existing.getTitle());
						app.setFolderId(existing.getFolderId());
					}
					dao.insert(app).blockingAwait();
					StageManager.clearRuntimeCaches(context, appDirName);
					StudioSystemMonitor.invalidateSizeCache();

					JSONObject res = new JSONObject();
					res.put("ok", true);
					res.put("appDirName", appDirName);
					res.put("name", name);
					res.put("vendor", vendor);
					res.put("version", desc.getVersion());
					res.put("updatedExisting", existing != null);
					res.put("dexReadOnly", !new File(targetDir, "converted.dex").canWrite());
					return res;
				} catch (Throwable t) {
					FileUtils.deleteDirectory(tmpDir);
					return errorObj("Loi dex/cai game: " + t.getMessage());
				}
			} finally {
				db.close();
			}
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Chunked Read/Write & SHA-256 ---
	public static JSONObject readChunk(Context context, String rawPath, long offset, int length, String encoding) {
		try {
			File f = resolveWorkspacePath(context, rawPath);
			if (!f.isFile()) {
				return errorObj("Khong tim thay file: " + rawPath);
			}
			long totalSize = f.length();
			long safeOff = Math.max(0L, Math.min(totalSize, offset));
			int safeLen = length <= 0 ? (64 * 1024) : Math.min(MAX_CHUNK_BYTES, length);
			int toRead = (int) Math.min(safeLen, Math.max(0L, totalSize - safeOff));
			byte[] buf = new byte[toRead];
			if (toRead > 0) {
				try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
					raf.seek(safeOff);
					raf.readFully(buf);
				}
			}
			boolean base64 = "base64".equalsIgnoreCase(encoding);
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", toRelativeToStudio(f));
			res.put("offset", safeOff);
			res.put("bytesRead", toRead);
			res.put("totalSize", totalSize);
			res.put("eof", safeOff + toRead >= totalSize);
			res.put("encoding", base64 ? "base64" : "utf8");
			res.put("data", base64
					? Base64.encodeToString(buf, Base64.NO_WRAP)
					: new String(buf, StandardCharsets.UTF_8));
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject writeChunk(Context context, String rawPath, long offset, String data, String encoding, boolean truncate) {
		try {
			File f = resolveWorkspacePath(context, rawPath);
			assertWritableTarget(f);
			byte[] bytes = "base64".equalsIgnoreCase(encoding)
					? Base64.decode(data == null ? "" : data, Base64.DEFAULT)
					: (data == null ? "" : data).getBytes(StandardCharsets.UTF_8);
			if (bytes.length > MAX_CHUNK_BYTES) {
				return errorObj("Chunk vuot qua gioi han " + MAX_CHUNK_BYTES + " bytes.");
			}
			long safeOff = Math.max(0L, offset);
			long existingLen = f.isFile() ? f.length() : 0L;
			long targetLen = truncate ? (safeOff + bytes.length) : Math.max(existingLen, safeOff + bytes.length);
			long growth = Math.max(0L, targetLen - existingLen);
			if (growth > 0L) {
				long projectedStudio = StudioSystemMonitor.getStudioUsedBytes() + growth;
				if (projectedStudio > StudioSystemMonitor.STUDIO_QUOTA_BYTES) {
					return errorObj("Vuot han muc dung luong Studio 2 GB.");
				}
			}
			File parent = f.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
				if (truncate && safeOff == 0L) {
					raf.setLength(0L);
				}
				raf.seek(safeOff);
				raf.write(bytes);
				if (truncate && safeOff > 0L) {
					raf.setLength(safeOff + bytes.length);
				}
			}
			StudioSystemMonitor.invalidateSizeCache();
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", toRelativeToStudio(f));
			res.put("offset", safeOff);
			res.put("bytesWritten", bytes.length);
			res.put("totalSize", f.length());
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject fileSha256(Context context, String rawPath) {
		try {
			File f = resolveWorkspacePath(context, rawPath);
			if (!f.isFile()) {
				return errorObj("Khong tim thay file: " + rawPath);
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", toRelativeToStudio(f));
			res.put("size", f.length());
			res.put("sha256", sha256File(f));
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Dual Reset (Two Distinct Safe vs. Destructive Actions) ---
	public static JSONObject resetToolsAndSettingsOnly(Context context) {
		try {
			StageManager.ensureStudioDirectories(context);
			File congcu = StageManager.getStudioToolsDir();
			if (congcu.isDirectory()) {
				FileUtils.clearDirectory(congcu);
			}
			StageManager.ensureStudioDirectories(context); // restores scripts/ + toolchain/
			StageManager.clearRuntimeCaches(context, null);
			StudioCoordinator.getInstance(context).resetToolsAndScriptsOnly();
			StudioScriptEngine.getInstance(context).reload();
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("mode", "tools_and_settings_only");
			res.put("preserved", "goc, phien, xuat, converted, data (saves), configs, J2ME-apps.db");
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject wipeAllGameAndStudioData(Context context) {
		try {
			// Stop midlet first cleanly
			StudioBridgeServer.getInstance(context).stopActiveMidletInternal();
			File[] targets = new File[]{
					StageManager.getStudioGocDir(),
					StageManager.getStudioPhienDir(),
					StageManager.getStudioXuatDir(),
					StageManager.getStudioTrashDir(),
					new File(Config.getStudioInboxDir()),
					new File(Config.getAppDir()),
					new File(Config.getDataDir()),
					new File(Config.getConfigsDir()),
					StageManager.getInternalRuntimeRoot(context)
			};
			for (File d : targets) {
				if (d.exists()) {
					FileUtils.deleteDirectory(d);
				}
			}
			// Clear installed games DB table cleanly
			try {
				AppDatabase db = AppDatabase.open(Config.getEmulatorDir() + Config.APPS_DB_NAME);
				try {
					db.appItemDao().deleteAll().blockingAwait();
				} finally {
					db.close();
				}
			} catch (Exception dbErr) {
				Log.w(TAG, "DB clear during wipe: " + dbErr.getMessage());
			}
			File boardFile = StageManager.getMissionBoardFile();
			if (boardFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				boardFile.delete();
			}
			File bbFile = new File(StageManager.getStudioRootDir(), "blackboard.json");
			if (bbFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				bbFile.delete();
			}
			StageManager.clearRuntimeCaches(context, null);
			StageManager.ensureStudioDirectories(context);
			StudioCoordinator.getInstance(context).clearAfterFullWipe();
			StudioCoordinator.getInstance(context).addNotice("DONE", "Da xoa sach du lieu game, phien mod & save.");
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("mode", "wipe_all_game_data");
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// --- Shared Helpers ---
	public static File resolveSessionDir(Context context, String sessionId) throws IOException {
		StageManager.ensureStudioDirectories(context);
		if (sessionId == null || sessionId.trim().isEmpty()) {
			throw new IllegalArgumentException("Thieu sessionId");
		}
		String clean = sessionId.trim().replaceAll("[\\\\/]", "");
		File dir = new File(StageManager.getStudioPhienDir(), clean);
		if (!dir.isDirectory()) {
			throw new IOException("Khong tim thay phien mod: " + clean);
		}
		return dir;
	}

	public static Descriptor readJarDescriptor(File jar) throws IOException {
		try (ZipFile zip = new ZipFile(jar)) {
			FileHeader manifest = zip.getFileHeader(JarFile.MANIFEST_NAME);
			if (manifest == null) {
				return null;
			}
			try (ZipInputStream is = zip.getInputStream(manifest)) {
				String text = new String(IOUtils.toByteArray(is), StandardCharsets.UTF_8);
				return new Descriptor(text, false);
			}
		}
	}

	public static String sha256File(File file) throws Exception {
		MessageDigest md = MessageDigest.getInstance("SHA-256");
		byte[] buf = new byte[16384];
		try (FileInputStream in = new FileInputStream(file)) {
			int n;
			while ((n = in.read(buf)) > 0) {
				md.update(buf, 0, n);
			}
		}
		byte[] digest = md.digest();
		StringBuilder sb = new StringBuilder(digest.length * 2);
		for (byte b : digest) {
			sb.append(String.format(Locale.US, "%02x", b & 0xff));
		}
		return sb.toString();
	}

	private static void moveRecursive(File src, File dst) throws IOException {
		if (src.renameTo(dst)) {
			return;
		}
		if (src.isDirectory()) {
			FileUtils.copyFiles(src, dst, null);
			FileUtils.deleteDirectory(src);
		} else {
			File parent = dst.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			FileUtils.copyFileUsingChannel(src, dst);
			//noinspection ResultOfMethodCallIgnored
			src.delete();
		}
	}

	private static boolean hasFiles(File dir) {
		File[] list = dir.listFiles();
		return list != null && list.length > 0;
	}

	private static String nowIso() {
		return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date());
	}

	private static JSONObject errorObj(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Workspace error" : msg);
		} catch (JSONException ignored) {
		}
		return o;
	}
}
