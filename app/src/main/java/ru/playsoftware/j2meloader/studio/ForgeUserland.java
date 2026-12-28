package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Installs and manages a relocatable Termux userland inside this app's private filesDir.
 * Bootstrap is downloaded once from the pinned Termux release and verified by SHA-256.
 * No root, no proot, no conflict with any other installed app.
 */
public final class ForgeUserland {
	private static final String TAG = "ForgeUserland";
	public static final String BOOTSTRAP_URL =
			"https://github.com/termux/termux-packages/releases/download/bootstrap-2026.12.27-r1%2Bapt.android-7/bootstrap-aarch64.zip";
	public static final String BOOTSTRAP_SHA256 =
			"92cdf1e22687cf116b5d8faac6748c47afc3ebd29ec3d7e8c7502a107aa46554";
	public static final long BOOTSTRAP_BYTES = 36723296L;
	public static final String LEGACY_PREFIX = "/data/data/com.termux/files/usr";

	public interface ProgressListener {
		void onProgress(String stage, int percent);
	}

	private ForgeUserland() {
	}

	public static File getRoot(Context context) {
		return context.getFilesDir();
	}

	public static File getPrefix(Context context) {
		return new File(context.getFilesDir(), "usr");
	}

	public static File getHome(Context context) {
		return new File(context.getFilesDir(), "home");
	}

	public static boolean isInstalled(Context context) {
		return new File(getPrefix(context), "bin/bash").isFile()
				&& new File(getPrefix(context), "bin/apt").isFile()
				&& new File(getPrefix(context), ".forge-installed").isFile();
	}

	public static String[] buildEnv(Context context) {
		File root = getRoot(context);
		File prefix = getPrefix(context);
		File home = getHome(context);
		String p = prefix.getAbsolutePath();
		String ldPreload = p + "/lib/libtermux-exec-ld-preload.so";
		List<String> env = new ArrayList<>();
		env.add("PREFIX=" + p);
		env.add("TERMUX__PREFIX=" + p);
		env.add("TERMUX__ROOTFS=" + root.getAbsolutePath());
		env.add("TERMUX_APP__DATA_DIR=" + root.getAbsolutePath());
		env.add("TERMUX_EXEC__PROC_SELF_EXE=" + p + "/bin/sh");
		env.add("ANDROID__BUILD_VERSION_SDK=" + Build.VERSION.SDK_INT);
		env.add("PATH=" + p + "/bin:" + p + "/bin/applets:/system/bin:/vendor/bin");
		env.add("LD_LIBRARY_PATH=" + p + "/lib");
		if (new File(ldPreload).isFile()) {
			env.add("LD_PRELOAD=" + ldPreload);
		}
		env.add("HOME=" + home.getAbsolutePath());
		env.add("TMPDIR=" + p + "/tmp");
		env.add("TERM=xterm-256color");
		env.add("LANG=C.UTF-8");
		env.add("TERMUX_VERSION=1.0-forge");
		return env.toArray(new String[0]);
	}

	/** Downloads and installs the bootstrap; safe to call repeatedly (idempotent). */
	public static synchronized void install(Context context, ProgressListener listener) throws Exception {
		if (isInstalled(context)) {
			notify(listener, "ready", 100);
			return;
		}
		File root = getRoot(context);
		File prefix = getPrefix(context);
		File zipFile = new File(root, "bootstrap-aarch64.zip");
		if (!zipFile.isFile() || zipFile.length() != BOOTSTRAP_BYTES || !sha256Matches(zipFile)) {
			download(zipFile, listener);
		}
		notify(listener, "extracting", 60);
		extractBootstrap(zipFile, prefix, listener);
		patchShebangs(prefix);
		File home = getHome(context);
		if (!home.exists()) {
			//noinspection ResultOfMethodCallIgnored
			home.mkdirs();
		}
		writeProfile(prefix);
		writeUtf8(new File(prefix, ".forge-installed"), "bootstrap-2026.12.27-r1+apt.android-7\n");
		notify(listener, "ready", 100);
	}

	private static void download(File dest, ProgressListener listener) throws Exception {
		File parent = dest.getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs()) {
			throw new IOException("cannot create " + parent);
		}
		HttpURLConnection conn = (HttpURLConnection) new URL(BOOTSTRAP_URL).openConnection();
		conn.setInstanceFollowRedirects(true);
		conn.setConnectTimeout(20000);
		conn.setReadTimeout(60000);
		try {
			int code = conn.getResponseCode();
			if (code < 200 || code >= 300) {
				throw new IOException("bootstrap download HTTP " + code);
			}
			long total = conn.getContentLengthLong();
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			try (InputStream in = new BufferedInputStream(conn.getInputStream());
					FileOutputStream out = new FileOutputStream(dest)) {
				byte[] buf = new byte[65536];
				long done = 0;
				int n;
				while ((n = in.read(buf)) > 0) {
					out.write(buf, 0, n);
					digest.update(buf, 0, n);
					done += n;
					int pct = total > 0 ? (int) (done * 50 / total) : 0;
					notify(listener, "downloading", Math.min(55, pct));
				}
			}
			String hex = hex(digest.digest());
			if (!BOOTSTRAP_SHA256.equalsIgnoreCase(hex)) {
				//noinspection ResultOfMethodCallIgnored
				dest.delete();
				throw new IOException("bootstrap SHA-256 mismatch: " + hex);
			}
		} finally {
			conn.disconnect();
		}
	}

	private static boolean sha256Matches(File f) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
				byte[] buf = new byte[65536];
				int n;
				while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
			}
			return BOOTSTRAP_SHA256.equalsIgnoreCase(hex(md.digest()));
		} catch (Exception e) {
			return false;
		}
	}

	private static String hex(byte[] bytes) {
		char[] chars = "0123456789abcdef".toCharArray();
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) {
			sb.append(chars[(b >> 4) & 15]).append(chars[b & 15]);
		}
		return sb.toString();
	}

	private static void extractBootstrap(File zipFile, File prefix, ProgressListener listener) throws Exception {
		if (prefix.exists()) {
			deleteRecursive(prefix);
		}
		if (!prefix.mkdirs()) {
			throw new IOException("cannot create prefix " + prefix);
		}
		List<String[]> symlinks = new ArrayList<>();
		try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
			ZipEntry entry;
			while ((entry = zis.getNextEntry()) != null) {
				String name = entry.getName();
				if ("SYMLINKS.txt".equals(name)) {
					java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(zis));
					String line;
					while ((line = reader.readLine()) != null) {
						String[] parts = line.split("←", 2);
						if (parts.length == 2) {
							symlinks.add(new String[]{parts[0], parts[1].trim()});
						}
					}
					continue;
				}
				File target = new File(prefix, name);
				if (!target.getCanonicalPath().startsWith(prefix.getCanonicalPath() + File.separator)) {
					throw new IOException("zip entry escapes prefix: " + name);
				}
				if (entry.isDirectory()) {
					//noinspection ResultOfMethodCallIgnored
					target.mkdirs();
				} else {
					File parent = target.getParentFile();
					if (parent != null && !parent.exists() && !parent.mkdirs()) {
						throw new IOException("cannot create " + parent);
					}
					try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target))) {
						byte[] buf = new byte[16384];
						int n;
						while ((n = zis.read(buf)) > 0) out.write(buf, 0, n);
					}
					if (name.startsWith("bin/") || name.startsWith("libexec/")
							|| name.startsWith("lib/apt/apt-helper") || name.startsWith("lib/apt/methods")) {
						Os.chmod(target.getAbsolutePath(), 0700);
					}
				}
				zis.closeEntry();
			}
		}
		if (symlinks.isEmpty()) {
			throw new IOException("SYMLINKS.txt missing from bootstrap");
		}
		for (String[] link : symlinks) {
			File target = new File(prefix, link[1]);
			File parent = target.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			if (!target.exists()) {
				try {
					Os.symlink(link[0], target.getAbsolutePath());
				} catch (Exception e) {
					Log.w(TAG, "symlink failed: " + link[0] + " -> " + target + " (" + e.getMessage() + ")");
				}
			}
		}
		notify(listener, "configuring", 85);
	}

	private static void patchShebangs(File prefix) {
		String p = prefix.getAbsolutePath();
		File[] dirs = {new File(prefix, "bin"), new File(prefix, "etc"), new File(prefix, "libexec")};
		for (File dir : dirs) {
			File[] files = dir.listFiles();
			if (files == null) continue;
			for (File f : files) {
				if (f.isDirectory() || f.length() > 2 * 1024 * 1024) continue;
				try {
					byte[] data = new byte[(int) f.length()];
					try (InputStream in = new FileInputStream(f)) {
						int off = 0;
						while (off < data.length) {
							int n = in.read(data, off, data.length - off);
							if (n < 0) break;
							off += n;
						}
					}
					String s = new String(data, java.nio.charset.StandardCharsets.UTF_8);
					if (!s.startsWith("#!") || !s.startsWith("#!" + LEGACY_PREFIX)) continue;
					int nl = s.indexOf('\n');
					String firstLine = nl < 0 ? s : s.substring(0, nl);
					String patched = "#!" + p + firstLine.substring(LEGACY_PREFIX.length() + 2);
					String rest = nl < 0 ? "" : s.substring(nl);
					writeUtf8(f, patched + rest);
					Os.chmod(f.getAbsolutePath(), 0700);
				} catch (Exception ignored) {
				}
			}
		}
	}

	private static void writeProfile(File prefix) throws IOException {
		File dir = new File(prefix, "etc/profile.d");
		if (!dir.exists() && !dir.mkdirs()) {
			throw new IOException("cannot create " + dir);
		}
		File f = new File(dir, "forge-userland.sh");
		String p = prefix.getAbsolutePath();
		writeUtf8(f, "export PREFIX='" + p + "'\n"
				+ "export TERMUX__PREFIX=\"$PREFIX\"\n"
				+ "export PATH=\"$PREFIX/bin:$PREFIX/bin/applets:/system/bin:/vendor/bin\"\n"
				+ "export LD_LIBRARY_PATH=\"$PREFIX/lib\"\n"
				+ "export LANG=C.UTF-8\n"
				+ "export TERM=xterm-256color\n"
				+ "alias ll='ls -la'\n"
				+ "alias la='ls -A'\n");
	}

	private static void writeUtf8(File file, String text) throws IOException {
		try (OutputStream out = new BufferedOutputStream(new FileOutputStream(file))) {
			out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		}
	}

	private static void deleteRecursive(File f) {
		File[] children = f.listFiles();
		if (children != null) {
			for (File c : children) deleteRecursive(c);
		}
		//noinspection ResultOfMethodCallIgnored
		f.delete();
	}

	private static void notify(ProgressListener l, String stage, int percent) {
		if (l != null) {
			try {
				l.onProgress(stage, percent);
			} catch (Exception ignored) {
			}
		}
	}
}
