package ru.playsoftware.j2meloader.studio;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import ru.playsoftware.j2meloader.config.Config;

/**
 * Lightweight shell for Perchance Forge X. Confined to the emulator workspace,
 * no root / no Termux / no proot. Backed by /system/bin/sh (toybox) plus
 * pure-Java unzip/zip so archive commands work on every Android version.
 */
public final class ForgeTerminal {
	private static final int MAX_CMD_LEN = 4096;
	private static final int MAX_OUTPUT_BYTES = 64 * 1024;
	private static final int MAX_SCRIPT_BYTES = 256 * 1024;
	private static final long TIMEOUT_MS = 15000L;

	private static final Set<String> ALLOWED = new HashSet<>(Arrays.asList(
			"pwd", "ls", "cat", "mkdir", "cp", "mv", "rm", "unzip", "zip",
			"grep", "head", "tail", "sh", "echo", "clear", "help",
			"find", "wc", "touch", "stat", "sort", "uniq", "cut", "tr"
	));

	private static final String HELP_TEXT =
			"Perchance Forge X terminal (cwd = emulator workspace)\n"
			+ "Commands: pwd, ls, cat, mkdir, cp, mv, rm, unzip, zip, grep, head, tail,\n"
			+ "          sh <script>, echo, clear, help, find, wc, touch, stat, sort, uniq, cut, tr\n"
			+ "Examples:\n"
			+ "  ls\n"
			+ "  unzip studio_inbox/downloads/game.zip -d converted/my_game\n"
			+ "  sh studio/congcu/scripts/setup.sh\n"
			+ "Limits: no absolute paths, no '..', 15s timeout, 64 KiB output.\n";

	private ForgeTerminal() {
	}

	public static JSONObject run(Context context, String rawCommand) {
		File root = new File(Config.getEmulatorDir());
		String cmd = rawCommand == null ? "" : rawCommand.trim();
		JSONObject res = new JSONObject();
		try {
			res.put("cmd", cmd);
			res.put("cwd", root.getAbsolutePath());
		} catch (Exception ignored) {
		}
		try {
			if (!root.exists() && !root.mkdirs()) {
				return fail(res, "workspace unavailable: " + root.getAbsolutePath());
			}
			File canonicalRoot = root.getCanonicalFile();
			if (cmd.isEmpty()) {
				return fail(res, "empty command");
			}
			if (cmd.length() > MAX_CMD_LEN) {
				return fail(res, "command too long (max " + MAX_CMD_LEN + " chars)");
			}
			if (containsShellMetachars(cmd)) {
				return fail(res, "shell metacharacters are disabled (; & | $ ` < > \\ newline)");
			}
			if (containsBlockedWords(cmd)) {
				return fail(res, "blocked command (su / pm / am / system paths)");
			}

			List<String> tokens = tokenize(cmd);
			if (tokens.isEmpty()) {
				return fail(res, "empty command");
			}
			String base = tokens.get(0).toLowerCase(Locale.US);
			if (!ALLOWED.contains(base)) {
				return fail(res, "command not allowed: " + base + " (type 'help')");
			}
			if ("help".equals(base)) {
				return done(res, HELP_TEXT, "", 0, false);
			}
			if ("pwd".equals(base)) {
				return done(res, canonicalRoot.getAbsolutePath() + "\n", "", 0, false);
			}
			if ("clear".equals(base)) {
				return done(res, "", "", 0, false);
			}

			// Rewrite path-like tokens into canonical absolute paths inside the workspace.
			List<String> safe = new ArrayList<>();
			safe.add(base);
			int patternIndex = -1;
			if ("echo".equals(base)) {
				patternIndex = 1;
			} else if ("grep".equals(base)) {
				for (int i = 1; i < tokens.size(); i++) {
					if (!tokens.get(i).startsWith("-")) {
						patternIndex = i;
						break;
					}
				}
			}
			for (int i = 1; i < tokens.size(); i++) {
				String tok = tokens.get(i);
				boolean isPattern = (i == patternIndex);
				if (!isPattern && (tok.contains("/") || tok.startsWith("."))) {
					File resolved = resolveInside(canonicalRoot, tok);
					if (resolved == null) {
						return fail(res, "path escapes workspace or is absolute: " + tok);
					}
					safe.add(quote(resolved.getAbsolutePath()));
				} else {
					safe.add(quote(tok));
				}
			}

			if ("unzip".equals(base)) {
				return runUnzip(res, canonicalRoot, safe);
			}
			if ("zip".equals(base)) {
				return runZip(res, canonicalRoot, safe);
			}
			if ("sh".equals(base)) {
				return runScript(res, canonicalRoot, safe);
			}
			if ("mkdir".equals(base)) {
				// toybox mkdir accepts -p; nothing else special
			}
			return runShell(res, canonicalRoot, join(safe));
		} catch (Exception e) {
			return fail(res, "terminal error: " + e.getMessage());
		}
	}

	private static JSONObject fail(JSONObject res, String message) {
		try {
			res.put("ok", false);
			res.put("stdout", "");
			res.put("stderr", message + "\n");
			res.put("exitCode", 2);
			res.put("truncated", false);
			res.put("error", message);
		} catch (Exception ignored) {
		}
		return res;
	}

	private static JSONObject done(JSONObject res, String stdout, String stderr, int exitCode, boolean truncated) {
		try {
			res.put("ok", exitCode == 0);
			res.put("stdout", stdout);
			res.put("stderr", stderr);
			res.put("exitCode", exitCode);
			res.put("truncated", truncated);
		} catch (Exception ignored) {
		}
		return res;
	}

	private static boolean containsShellMetachars(String s) {
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == ';' || c == '&' || c == '|' || c == '$' || c == '`'
					|| c == '<' || c == '>' || c == '\\' || c == '\n' || c == '\r') {
				return true;
			}
		}
		return false;
	}

	private static boolean containsBlockedWords(String s) {
		String lower = s.toLowerCase(Locale.US);
		String[] blocked = {
				" su ", " pm ", " am ", " app_process ", " reboot ", " shutdown ",
				" mount ", " chmod ", " chown ", " dd ", " wget ", " curl ", " nc ",
				"/system/", "/data/", "/sdcard/", "/storage/", "/proc/", "/dev/",
				"/sbin/", "/vendor/", "/apex/", "/root/"
		};
		for (String b : blocked) {
			if (lower.contains(b) || lower.startsWith(b.trim())) {
				return true;
			}
		}
		return false;
	}

	private static List<String> tokenize(String s) throws IOException {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		char quote = 0;
		boolean hasToken = false;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (quote != 0) {
				if (c == quote) {
					quote = 0;
				} else {
					cur.append(c);
				}
			} else if (c == '\'' || c == '"') {
				quote = c;
				hasToken = true;
			} else if (Character.isWhitespace(c)) {
				if (hasToken) {
					out.add(cur.toString());
					cur.setLength(0);
					hasToken = false;
				}
			} else {
				cur.append(c);
				hasToken = true;
			}
		}
		if (quote != 0) {
			throw new IOException("unterminated quote");
		}
		if (hasToken) {
			out.add(cur.toString());
		}
		return out;
	}

	private static String quote(String s) {
		return "'" + s.replace("'", "'\\''") + "'";
	}

	private static String join(List<String> tokens) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < tokens.size(); i++) {
			if (i > 0) sb.append(' ');
			sb.append(tokens.get(i));
		}
		return sb.toString();
	}

	private static File resolveInside(File canonicalRoot, String raw) throws IOException {
		if (raw.startsWith("/") || raw.contains("..")) {
			return null;
		}
		File f = new File(canonicalRoot, raw).getCanonicalFile();
		return inside(canonicalRoot, f) ? f : null;
	}

	private static boolean inside(File canonicalRoot, File candidate) throws IOException {
		String rootPath = canonicalRoot.getCanonicalPath();
		String path = candidate.getCanonicalPath();
		return path.equals(rootPath) || path.startsWith(rootPath + File.separator);
	}

	private static JSONObject runShell(JSONObject res, File canonicalRoot, String command) {
		return runShell(res, canonicalRoot, command, null);
	}

	/** Full Termux-userland shell for bridge commands with full=true. Still blocks su/pm/am. */
	public static JSONObject runFull(Context context, String rawCommand) {
		File home = ForgeUserland.getHome(context);
		String cmd = rawCommand == null ? "" : rawCommand.trim();
		JSONObject res = new JSONObject();
		try {
			res.put("cmd", cmd);
			res.put("cwd", home.getAbsolutePath());
			res.put("userland", ForgeUserland.isInstalled(context));
		} catch (Exception ignored) {
		}
		if (cmd.isEmpty()) return fail(res, "empty command");
		if (cmd.length() > MAX_CMD_LEN) return fail(res, "command too long (max 4096 chars)");
		if (containsBlockedWords(cmd)) return fail(res, "blocked command (su / pm / am / system paths)");
		if (!ForgeUserland.isInstalled(context)) return fail(res, "Termux userland not installed yet — open TERM in the app");
		File bash = new File(ForgeUserland.getPrefix(context), "bin/bash");
		try {
			return runShell(res, home, "'" + bash.getAbsolutePath() + "' -lc " + quote(cmd),
					ForgeUserland.buildEnv(context));
		} catch (Exception e) {
			return fail(res, "shell launch failed: " + e.getMessage());
		}
	}

	private static JSONObject runShell(JSONObject res, File canonicalRoot, String command, String[] env) {
		ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", command);
		pb.directory(canonicalRoot);
		pb.environment().clear();
		if (env != null) {
			for (String e : env) {
				int eq = e.indexOf('=');
				if (eq > 0) pb.environment().put(e.substring(0, eq), e.substring(eq + 1));
			}
		} else {
			pb.environment().put("PATH", "/system/bin:/vendor/bin");
			pb.environment().put("HOME", canonicalRoot.getAbsolutePath());
			pb.environment().put("TMPDIR", canonicalRoot.getAbsolutePath());
		}
		Process p = null;
		try {
			p = pb.start();
			StreamReader out = new StreamReader(p.getInputStream());
			StreamReader err = new StreamReader(p.getErrorStream());
			Thread t1 = new Thread(out, "ForgeTermOut");
			Thread t2 = new Thread(err, "ForgeTermErr");
			t1.setDaemon(true);
			t2.setDaemon(true);
			t1.start();
			t2.start();
			boolean finished = p.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS);
			if (!finished) {
				p.destroyForcibly();
				p.waitFor(1000, TimeUnit.MILLISECONDS);
				return done(res, out.text(), err.text() + "\ntimeout after 15s\n", 124, true);
			}
			t1.join(2000);
			t2.join(2000);
			boolean truncated = out.truncated || err.truncated;
			return done(res, out.text(), err.text(), p.exitValue(), truncated);
		} catch (Exception e) {
			if (p != null) p.destroyForcibly();
			return fail(res, "shell launch failed: " + e.getMessage());
		}
	}

	private static JSONObject runScript(JSONObject res, File canonicalRoot, List<String> safe) {
		if (safe.size() < 2) {
			return fail(res, "usage: sh <script>");
		}
		File script;
		try {
			script = new File(unquote(safe.get(1))).getCanonicalFile();
			if (!inside(canonicalRoot, script)) {
				return fail(res, "script not found inside workspace");
			}
		} catch (IOException e) {
			return fail(res, "invalid script path");
		}
		if (script == null || !script.isFile()) {
			return fail(res, "script not found inside workspace");
		}
		if (script.length() > MAX_SCRIPT_BYTES) {
			return fail(res, "script too large (max 256 KiB)");
		}
		try {
			String content = readAll(script, MAX_SCRIPT_BYTES);
			String[] lines = content.split("\n");
			for (String line : lines) {
				String t = line.trim();
				if (t.isEmpty() || t.startsWith("#")) continue;
				if (containsShellMetachars(t) || containsBlockedWords(t)) {
					return fail(res, "script contains blocked syntax on line: " + t);
				}
				List<String> toks = tokenize(t);
				if (!toks.isEmpty() && !ALLOWED.contains(toks.get(0).toLowerCase(Locale.US))) {
					return fail(res, "script contains blocked command: " + toks.get(0));
				}
				if (t.contains("..")) {
					return fail(res, "script contains path traversal: " + t);
				}
				for (String tok : toks) {
					if (tok.startsWith("/")) {
						return fail(res, "script contains absolute path: " + tok);
					}
				}
			}
		} catch (Exception e) {
			return fail(res, "cannot read script: " + e.getMessage());
		}
		return runShell(res, canonicalRoot, "'/system/bin/sh' " + quote(script.getAbsolutePath()));
	}

	private static String unquote(String s) {
		if (s.length() >= 2 && s.charAt(0) == '\'' && s.charAt(s.length() - 1) == '\'') {
			return s.substring(1, s.length() - 1).replace("'\\''", "'");
		}
		return s;
	}

	private static JSONObject runUnzip(JSONObject res, File canonicalRoot, List<String> safe) {
		File zipFile = null;
		File dest = canonicalRoot;
		for (int i = 1; i < safe.size(); i++) {
			String tok = safe.get(i);
			if ("-d".equals(tok) && i + 1 < safe.size()) {
				try {
					File d = new File(unquote(safe.get(++i))).getCanonicalFile();
					if (!inside(canonicalRoot, d)) {
						return fail(res, "invalid -d directory");
					}
					dest = d;
				} catch (IOException e) {
					return fail(res, "invalid -d directory");
				}
			} else if (!tok.startsWith("-") && zipFile == null) {
				try {
					File zf = new File(unquote(tok)).getCanonicalFile();
					if (!inside(canonicalRoot, zf)) {
						return fail(res, "archive escapes workspace");
					}
					zipFile = zf;
				} catch (IOException e) {
					return fail(res, "invalid archive path");
				}
			}
		}
		if (zipFile == null || !zipFile.isFile()) {
			return fail(res, "usage: unzip <archive.zip> [-d <dir>]");
		}
		if (!dest.exists() && !dest.mkdirs()) {
			return fail(res, "cannot create destination: " + dest);
		}
		StringBuilder log = new StringBuilder();
		boolean truncated = false;
		try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
			ZipEntry entry;
			int count = 0;
			while ((entry = zis.getNextEntry()) != null) {
				File out = new File(dest, entry.getName());
				File canonicalOut = out.getCanonicalFile();
				String rootPath = dest.getCanonicalPath();
				if (!canonicalOut.getCanonicalPath().startsWith(rootPath + File.separator)
						&& !canonicalOut.getCanonicalPath().equals(rootPath)) {
					return fail(res, "zip slip detected: " + entry.getName());
				}
				if (entry.isDirectory()) {
					//noinspection ResultOfMethodCallIgnored
					canonicalOut.mkdirs();
				} else {
					File parent = canonicalOut.getParentFile();
					if (parent != null && !parent.exists() && !parent.mkdirs()) {
						return fail(res, "cannot create directory: " + parent);
					}
					try (OutputStream os = new BufferedOutputStream(new FileOutputStream(canonicalOut))) {
						byte[] buf = new byte[8192];
						int n;
						while ((n = zis.read(buf)) > 0) {
							os.write(buf, 0, n);
						}
					}
				}
				zis.closeEntry();
				if (count++ < 200 && log.length() < MAX_OUTPUT_BYTES) {
					log.append(entry.isDirectory() ? "creating: " : "inflating: ").append(entry.getName()).append('\n');
				} else {
					truncated = true;
				}
			}
		} catch (Exception e) {
			return done(res, log.toString(), "unzip failed: " + e.getMessage() + "\n", 1, truncated);
		}
		return done(res, log.toString(), "", 0, truncated);
	}

	private static JSONObject runZip(JSONObject res, File canonicalRoot, List<String> safe) {
		if (safe.size() < 3) {
			return fail(res, "usage: zip <out.zip> <file|dir> ...");
		}
		File outFile;
		try {
			outFile = new File(unquote(safe.get(1))).getCanonicalFile();
			if (!inside(canonicalRoot, outFile)) {
				return fail(res, "output escapes workspace");
			}
		} catch (IOException e) {
			return fail(res, "invalid output path");
		}
		if (!outFile.getName().endsWith(".zip")) {
			return fail(res, "output must end with .zip");
		}
		File parent = outFile.getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs()) {
			return fail(res, "cannot create output directory");
		}
		StringBuilder log = new StringBuilder();
		try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outFile)))) {
			for (int i = 2; i < safe.size(); i++) {
				File source = new File(unquote(safe.get(i))).getCanonicalFile();
				if (!inside(canonicalRoot, source)) {
					return fail(res, "source escapes workspace");
				}
				if (!source.exists()) {
					return done(res, log.toString(), "not found: " + source + "\n", 1, false);
				}
				addToZip(zos, source, source.getName(), log);
			}
		} catch (Exception e) {
			return done(res, log.toString(), "zip failed: " + e.getMessage() + "\n", 1, false);
		}
		return done(res, log.toString(), "", 0, log.length() >= MAX_OUTPUT_BYTES);
	}

	private static void addToZip(ZipOutputStream zos, File file, String entryName, StringBuilder log) throws IOException {
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children != null) {
				for (File child : children) {
					addToZip(zos, child, entryName + "/" + child.getName(), log);
				}
			}
			return;
		}
		zos.putNextEntry(new ZipEntry(entryName));
		try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
			byte[] buf = new byte[8192];
			int n;
			while ((n = is.read(buf)) > 0) {
				zos.write(buf, 0, n);
			}
		}
		zos.closeEntry();
		if (log.length() < MAX_OUTPUT_BYTES) {
			log.append("adding: ").append(entryName).append('\n');
		}
	}

	private static String readAll(File file, int max) throws IOException {
		try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
			byte[] buf = new byte[Math.min(max, (int) file.length() + 1)];
			int off = 0;
			while (off < buf.length) {
				int n = is.read(buf, off, buf.length - off);
				if (n < 0) break;
				off += n;
			}
			return new String(buf, 0, off, java.nio.charset.StandardCharsets.UTF_8);
		}
	}

	private static final class StreamReader implements Runnable {
		private final InputStream in;
		private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
		private volatile boolean truncated;

		StreamReader(InputStream in) {
			this.in = in;
		}

		@Override
		public void run() {
			byte[] buf = new byte[4096];
			try {
				int n;
				while ((n = in.read(buf)) > 0) {
					if (bytes.size() < MAX_OUTPUT_BYTES) {
						bytes.write(buf, 0, Math.min(n, MAX_OUTPUT_BYTES - bytes.size()));
					}
					if (bytes.size() >= MAX_OUTPUT_BYTES) {
						truncated = true;
					}
				}
			} catch (IOException ignored) {
			}
		}

		String text() {
			String s = new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
			return truncated ? s + "\n[output truncated at 64 KiB]\n" : s;
		}

		boolean isTruncated() {
			return truncated;
		}
	}
}
