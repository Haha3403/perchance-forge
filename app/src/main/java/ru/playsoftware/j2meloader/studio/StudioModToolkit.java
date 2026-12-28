package ru.playsoftware.j2meloader.studio;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.FFprobeKit;
import com.arthenica.ffmpegkit.MediaInformation;
import com.arthenica.ffmpegkit.MediaInformationSession;
import com.arthenica.ffmpegkit.ReturnCode;
import com.arthenica.ffmpegkit.StreamInformation;

import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.io.inputstream.ZipInputStream;
import net.lingala.zip4j.model.FileHeader;
import net.lingala.zip4j.model.ZipParameters;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

import ar.com.hjg.pngj.ImageInfo;
import ar.com.hjg.pngj.PngReaderInt;
import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;
import ru.playsoftware.j2meloader.util.IOUtils;
import ru.playsoftware.j2meloader.util.PNGUtils;

public final class StudioModToolkit {
	private static final byte[] MIDRMS_MAGIC = "MIDRMS".getBytes(StandardCharsets.US_ASCII);

	private StudioModToolkit() {
	}

	// =====================================================================
	// 1. JAR IMAGES (list, extract, resize & indexed PNG quantizer)
	// =====================================================================
	public static JSONObject listJarImages(Context context, String jarPath) {
		try {
			File jar = resolveExistingFile(context, jarPath);
			JSONArray items = new JSONArray();
			try (ZipFile zip = new ZipFile(jar)) {
				for (FileHeader fh : zip.getFileHeaders()) {
					if (fh.isDirectory()) continue;
					String name = fh.getFileName();
					String lower = name.toLowerCase(Locale.US);
					if (!isImageName(lower)) continue;

					JSONObject item = new JSONObject();
					item.put("entry", name);
					item.put("size", fh.getUncompressedSize());
					item.put("crc", fh.getCrc());
					try (ZipInputStream zis = zip.getInputStream(fh)) {
						byte[] bytes = IOUtils.toByteArray(zis);
						if (lower.endsWith(".png")) {
							try {
								PngReaderInt reader = new PngReaderInt(new ByteArrayInputStream(bytes));
								ImageInfo info = reader.imgInfo;
								item.put("width", info.cols);
								item.put("height", info.rows);
								item.put("bitDepth", info.bitDepth);
								item.put("indexed", info.indexed);
								item.put("alpha", info.alpha);
								reader.end();
							} catch (Throwable t) {
								probeBitmapBounds(bytes, item);
							}
						} else {
							probeBitmapBounds(bytes, item);
						}
					} catch (Throwable ignored) {
					}
					items.put(item);
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
			res.put("count", items.length());
			res.put("images", items);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject extractJarEntryBase64(Context context, String jarPath, String entryName) {
		try {
			File jar = resolveExistingFile(context, jarPath);
			String cleanEntry = normalizeEntryName(entryName);
			try (ZipFile zip = new ZipFile(jar)) {
				FileHeader fh = zip.getFileHeader(cleanEntry);
				if (fh == null) {
					return errorObj("Khong tim thay entry trong JAR: " + cleanEntry);
				}
				byte[] data;
				try (ZipInputStream zis = zip.getInputStream(fh)) {
					data = IOUtils.toByteArray(zis);
				}
				JSONObject res = new JSONObject();
				res.put("ok", true);
				res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
				res.put("entry", cleanEntry);
				res.put("size", data.length);
				res.put("crc", fh.getCrc());
				res.put("base64", Base64.encodeToString(data, Base64.NO_WRAP));
				if (isImageName(cleanEntry.toLowerCase(Locale.US))) {
					probeBitmapBounds(data, res);
				}
				return res;
			}
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject replaceJarPng(Context context, String jarPath, String entryName,
										   String pngBase64, int targetW, int targetH, int quantizeColors) {
		try {
			File jar = resolveExistingFile(context, jarPath);
			StudioWorkspaceManager.assertWritableTarget(jar);
			String quotaErr = StudioSystemMonitor.checkWriteQuota(2L * 1024L * 1024L);
			if (quotaErr != null) {
				return errorObj(quotaErr);
			}
			String cleanEntry = normalizeEntryName(entryName);
			byte[] rawIn = decodeBase64Payload(pngBase64);
			if (rawIn.length == 0) {
				return errorObj("Thieu du lieu anh base64.");
			}
			Bitmap bmp = PNGUtils.getFixedBitmap(rawIn, 0, rawIn.length);
			if (bmp == null) {
				bmp = BitmapFactory.decodeByteArray(rawIn, 0, rawIn.length);
			}
			if (bmp == null) {
				return errorObj("Khong giai ma duoc anh PNG/JPG dau vao.");
			}
			Bitmap processed = bmp;
			if (targetW > 0 && targetH > 0 && (bmp.getWidth() != targetW || bmp.getHeight() != targetH)) {
				processed = Bitmap.createScaledBitmap(bmp, targetW, targetH, true);
			}
			byte[] outPng;
			boolean indexed = quantizeColors > 0 && quantizeColors <= 256;
			if (indexed) {
				outPng = encodeIndexedPng(processed, Math.max(2, Math.min(256, quantizeColors)));
			} else {
				ByteArrayOutputStream bos = new ByteArrayOutputStream();
				processed.compress(Bitmap.CompressFormat.PNG, 100, bos);
				outPng = bos.toByteArray();
			}
			int finalW = processed.getWidth();
			int finalH = processed.getHeight();
			if (processed != bmp) processed.recycle();
			bmp.recycle();

			replaceZipEntries(jar, Collections.singletonMap(cleanEntry, outPng));

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
			res.put("entry", cleanEntry);
			res.put("width", finalW);
			res.put("height", finalH);
			res.put("indexed", indexed);
			res.put("bytes", outPng.length);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// =====================================================================
	// 2. RESOURCE TEXT & .CLASS CONSTANT POOL STRING REPLACEMENT
	// =====================================================================
	public static JSONObject replaceJarText(Context context, String jarPath, String findText,
											String replaceText, boolean includeClassPool, boolean caseSensitive) {
		try {
			if (findText == null || findText.isEmpty()) {
				return errorObj("Thieu chuoi find.");
			}
			String replacement = replaceText == null ? "" : replaceText;
			File jar = resolveExistingFile(context, jarPath);
			StudioWorkspaceManager.assertWritableTarget(jar);

			Map<String, byte[]> updates = new LinkedHashMap<>();
			JSONArray touchedEntries = new JSONArray();
			int textReplacements = 0;
			int classReplacements = 0;

			try (ZipFile zip = new ZipFile(jar)) {
				for (FileHeader fh : zip.getFileHeaders()) {
					if (fh.isDirectory()) continue;
					String name = fh.getFileName();
					String lower = name.toLowerCase(Locale.US);
					if (lower.startsWith("meta-inf/")) continue;

					byte[] data;
					try (ZipInputStream zis = zip.getInputStream(fh)) {
						data = IOUtils.toByteArray(zis);
					}
					if (includeClassPool && lower.endsWith(".class")) {
						int[] hits = {0};
						byte[] patched = patchClassStringConstants(data, findText, replacement, caseSensitive, hits);
						if (hits[0] > 0) {
							updates.put(name, patched);
							classReplacements += hits[0];
							touchedEntries.put(name);
						}
					} else if (isTextResource(lower)) {
						String content = new String(data, StandardCharsets.UTF_8);
						String updated = replaceSubstring(content, findText, replacement, caseSensitive);
						if (!updated.equals(content)) {
							updates.put(name, updated.getBytes(StandardCharsets.UTF_8));
							textReplacements++;
							touchedEntries.put(name);
						}
					}
				}
			}

			if (!updates.isEmpty()) {
				replaceZipEntries(jar, updates);
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
			res.put("updatedEntries", touchedEntries.length());
			res.put("textFilesModified", textReplacements);
			res.put("classConstantsReplaced", classReplacements);
			res.put("entries", touchedEntries);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// =====================================================================
	// 3. AUDIO INSPECT & CONVERT VIA FFMPEGKIT
	// =====================================================================
	public static JSONObject inspectJarAudio(Context context, String jarPath) {
		try {
			File jar = resolveExistingFile(context, jarPath);
			JSONArray items = new JSONArray();
			File tmpDir = new File(context.getCacheDir(), "studio_audio_probe_" + System.currentTimeMillis());
			//noinspection ResultOfMethodCallIgnored
			tmpDir.mkdirs();
			try (ZipFile zip = new ZipFile(jar)) {
				for (FileHeader fh : zip.getFileHeaders()) {
					if (fh.isDirectory()) continue;
					String name = fh.getFileName();
					String lower = name.toLowerCase(Locale.US);
					if (!isAudioName(lower)) continue;

					JSONObject item = new JSONObject();
					item.put("entry", name);
					item.put("size", fh.getUncompressedSize());
					try (ZipInputStream zis = zip.getInputStream(fh)) {
						byte[] bytes = IOUtils.toByteArray(zis);
						File tmp = new File(tmpDir, "probe_" + items.length() + "_" + new File(name).getName());
						try (FileOutputStream fos = new FileOutputStream(tmp)) {
							fos.write(bytes);
						}
						MediaInformationSession mis = FFprobeKit.getMediaInformation(tmp.getAbsolutePath());
						MediaInformation mi = mis != null ? mis.getMediaInformation() : null;
						if (mi != null) {
							item.put("format", safe(mi.getFormat()));
							item.put("duration", safe(mi.getDuration()));
							if (mi.getStreams() != null && !mi.getStreams().isEmpty()) {
								StreamInformation si = mi.getStreams().get(0);
								item.put("codec", safe(si.getCodec()));
								item.put("sampleRate", safe(si.getSampleRate()));
							}
						}
					} catch (Throwable ignored) {
					}
					items.put(item);
				}
			} finally {
				FileUtils.deleteDirectory(tmpDir);
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
			res.put("count", items.length());
			res.put("audio", items);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject convertAndReplaceAudio(Context context, String jarPath, String entryName,
													String audioBase64, String targetFormat, int bitrateKbps) {
		try {
			File jar = resolveExistingFile(context, jarPath);
			StudioWorkspaceManager.assertWritableTarget(jar);
			String cleanEntry = normalizeEntryName(entryName);
			byte[] raw = decodeBase64Payload(audioBase64);
			if (raw.length == 0) {
				return errorObj("Thieu du lieu audio base64.");
			}
			String fmt = (targetFormat == null || targetFormat.trim().isEmpty())
					? guessExtension(cleanEntry, "wav")
					: targetFormat.trim().toLowerCase(Locale.US);
			if (fmt.startsWith(".")) fmt = fmt.substring(1);

			File tmpDir = new File(context.getCacheDir(), "studio_audio_conv_" + System.currentTimeMillis());
			//noinspection ResultOfMethodCallIgnored
			tmpDir.mkdirs();
			try {
				File inFile = new File(tmpDir, "input.bin");
				try (FileOutputStream fos = new FileOutputStream(inFile)) {
					fos.write(raw);
				}
				File outFile = new File(tmpDir, "output." + fmt);
				List<String> args = new ArrayList<>();
				args.add("-y");
				args.add("-i");
				args.add(inFile.getAbsolutePath());
				if ("amr".equals(fmt)) {
					args.add("-ar"); args.add("8000");
					args.add("-ac"); args.add("1");
					args.add("-c:a"); args.add("libopencore_amrnb");
					args.add("-b:a"); args.add("12.2k");
				} else if ("wav".equals(fmt)) {
					args.add("-acodec"); args.add("pcm_s16le");
					args.add("-ar"); args.add("22050");
				} else {
					if (bitrateKbps > 0) {
						args.add("-b:a");
						args.add(bitrateKbps + "k");
					}
				}
				args.add(outFile.getAbsolutePath());

				FFmpegSession session = FFmpegKit.executeWithArguments(args.toArray(new String[0]));
				ReturnCode rc = session.getReturnCode();
				byte[] finalBytes;
				if (rc != null && rc.isValueSuccess() && outFile.isFile()) {
					finalBytes = FileUtils.getBytes(outFile);
				} else {
					return errorObj("FFmpeg chuyen doi audio that bai: " + safe(session.getOutput()));
				}
				replaceZipEntries(jar, Collections.singletonMap(cleanEntry, finalBytes));
				JSONObject res = new JSONObject();
				res.put("ok", true);
				res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
				res.put("entry", cleanEntry);
				res.put("format", fmt);
				res.put("bytes", finalBytes.length);
				return res;
			} finally {
				FileUtils.deleteDirectory(tmpDir);
			}
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// =====================================================================
	// 4. RMS (.rsh / .rsr) SAVE MODDING (matches RecordStoreImpl format)
	// =====================================================================
	private static final class RmsHeader {
		byte major = 0x03;
		byte minor = 0x00;
		byte encrypted = 0;
		String name = "";
		long lastModified = 0L;
		int version = 0;
		int authMode = 0;
		byte writable = 0;
		int numRecords = 0;
		int lastRecordId = 0;
	}

	public static JSONObject rmsList(Context context, String appDirName) {
		try {
			File dataDir = resolveAppDataDir(context, appDirName, false);
			JSONArray stores = new JSONArray();
			if (dataDir.isDirectory()) {
				File[] files = dataDir.listFiles();
				if (files != null) {
					Arrays.sort(files);
					for (File f : files) {
						if (f.isFile() && f.getName().endsWith(".rsh")) {
							String storeFileBase = f.getName().substring(0, f.getName().length() - 4);
							JSONObject item = new JSONObject();
							item.put("storeFileName", storeFileBase);
							try {
								RmsHeader h = readRmsHeader(f);
								item.put("name", h.name);
								item.put("version", h.version);
								item.put("numRecords", h.numRecords);
								item.put("lastRecordId", h.lastRecordId);
								item.put("lastModified", h.lastModified);
							} catch (Exception e) {
								item.put("parseError", e.getMessage());
							}
							stores.put(item);
						}
					}
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("appDirName", appDirName);
			res.put("dataDir", dataDir.getAbsolutePath());
			res.put("stores", stores);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject rmsRead(Context context, String appDirName, String storeName) {
		try {
			File dataDir = resolveAppDataDir(context, appDirName, false);
			String safeStore = sanitizeRmsName(storeName);
			File headerFile = new File(dataDir, safeStore + ".rsh");
			if (!headerFile.isFile()) {
				return errorObj("Khong tim thay RMS store: " + safeStore + " trong " + appDirName);
			}
			RmsHeader h = readRmsHeader(headerFile);
			JSONArray recs = new JSONArray();
			String prefix = safeStore + ".";
			File[] files = dataDir.listFiles();
			if (files != null) {
				Arrays.sort(files);
				for (File f : files) {
					String fn = f.getName();
					if (fn.startsWith(prefix) && fn.endsWith(".rsr")) {
						try (DataInputStream dis = new DataInputStream(new FileInputStream(f))) {
							int recId = dis.readInt();
							int tag = dis.readInt();
							int len = Math.max(0, dis.readInt());
							byte[] data = new byte[len];
							if (len > 0) {
								dis.readFully(data);
							}
							JSONObject r = new JSONObject();
							r.put("recordId", recId);
							r.put("tag", tag);
							r.put("size", data.length);
							r.put("base64", Base64.encodeToString(data, Base64.NO_WRAP));
							r.put("hex", bytesToHex(data, 512));
							r.put("utf8Preview", asciiPreview(data, 160));
							if (data.length == 4) {
								int val = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16)
										| ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
								r.put("int32BE", val);
							} else if (data.length == 2) {
								int val = ((data[0] & 0xFF) << 8) | (data[1] & 0xFF);
								r.put("int16BE", val);
							}
							recs.put(r);
						} catch (Exception e) {
							JSONObject errRec = new JSONObject();
							errRec.put("file", fn);
							errRec.put("error", e.getMessage());
							recs.put(errRec);
						}
					}
				}
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("appDirName", appDirName);
			res.put("storeName", h.name);
			res.put("storeFileName", safeStore);
			res.put("version", h.version);
			res.put("lastRecordId", h.lastRecordId);
			res.put("lastModified", h.lastModified);
			res.put("records", recs);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject rmsWriteRecord(Context context, String appDirName, String storeName,
											int recordId, String dataBase64, String textUtf8, boolean createIfMissing) {
		try {
			File dataDir = resolveAppDataDir(context, appDirName, createIfMissing);
			String safeStore = sanitizeRmsName(storeName);
			File headerFile = new File(dataDir, safeStore + ".rsh");
			RmsHeader h;
			if (headerFile.isFile()) {
				h = readRmsHeader(headerFile);
			} else if (createIfMissing) {
				h = new RmsHeader();
				h.name = storeName.length() > 32 ? storeName.substring(0, 32) : storeName;
			} else {
				return errorObj("RMS store khong ton tai: " + safeStore);
			}

			byte[] data;
			if (dataBase64 != null && !dataBase64.trim().isEmpty()) {
				data = decodeBase64Payload(dataBase64);
			} else if (textUtf8 != null) {
				data = textUtf8.getBytes(StandardCharsets.UTF_8);
			} else {
				return errorObj("Can cung cap dataBase64 hoac textUtf8.");
			}

			int targetId = recordId > 0 ? recordId : Math.max(1, h.lastRecordId + 1);
			if (targetId > h.lastRecordId) {
				h.lastRecordId = targetId;
			}
			File recFile = new File(dataDir, safeStore + "." + targetId + ".rsr");
			try (DataOutputStream dos = new DataOutputStream(new FileOutputStream(recFile))) {
				dos.writeInt(targetId);
				dos.writeInt(0);
				dos.writeInt(data.length);
				if (data.length > 0) {
					dos.write(data);
				}
			}
			h.numRecords = countRsrFiles(dataDir, safeStore);
			h.version++;
			h.lastModified = System.currentTimeMillis();
			writeRmsHeader(headerFile, h);
			syncDataToInternalRuntimeIfExists(context, appDirName, dataDir);
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("appDirName", appDirName);
			res.put("storeName", safeStore);
			res.put("recordId", targetId);
			res.put("size", data.length);
			res.put("numRecords", h.numRecords);
			res.put("version", h.version);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject rmsDeleteRecord(Context context, String appDirName, String storeName, int recordId) {
		try {
			File dataDir = resolveAppDataDir(context, appDirName, false);
			String safeStore = sanitizeRmsName(storeName);
			File headerFile = new File(dataDir, safeStore + ".rsh");
			if (!headerFile.isFile()) {
				return errorObj("Khong tim thay RMS store: " + safeStore);
			}
			RmsHeader h = readRmsHeader(headerFile);
			File recFile = new File(dataDir, safeStore + "." + recordId + ".rsr");
			if (!recFile.isFile()) {
				return errorObj("Khong tim thay recordId=" + recordId);
			}
			//noinspection ResultOfMethodCallIgnored
			recFile.delete();
			h.numRecords = countRsrFiles(dataDir, safeStore);
			h.version++;
			h.lastModified = System.currentTimeMillis();
			writeRmsHeader(headerFile, h);
			syncDataToInternalRuntimeIfExists(context, appDirName, dataDir);
			StudioSystemMonitor.invalidateSizeCache();

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("appDirName", appDirName);
			res.put("storeName", safeStore);
			res.put("deletedRecordId", recordId);
			res.put("numRecords", h.numRecords);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject rmsBackup(Context context, String appDirName, String targetPath) {
		try {
			File dataDir = resolveAppDataDir(context, appDirName, false);
			if (!dataDir.isDirectory()) {
				return errorObj("Chua co thu muc save RMS cho " + appDirName);
			}
			StageManager.ensureStudioDirectories(context);
			File outFile;
			if (targetPath == null || targetPath.trim().isEmpty()) {
				File bDir = new File(StageManager.getStudioToolsDir(), "rms_backups");
				//noinspection ResultOfMethodCallIgnored
				bDir.mkdirs();
				String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
				outFile = new File(bDir, appDirName + "_rms_" + ts + ".zip");
			} else {
				outFile = StudioWorkspaceManager.resolveWorkspacePath(context, targetPath);
				StudioWorkspaceManager.assertWritableTarget(outFile);
				File p = outFile.getParentFile();
				if (p != null && !p.exists()) {
					//noinspection ResultOfMethodCallIgnored
					p.mkdirs();
				}
			}
			if (outFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				outFile.delete();
			}
			try (ZipFile zf = new ZipFile(outFile)) {
				File[] files = dataDir.listFiles();
				if (files != null) {
					for (File f : files) {
						if (f.isFile()) {
							zf.addFile(f);
						}
					}
				}
			}
			StudioSystemMonitor.invalidateSizeCache();
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("appDirName", appDirName);
			res.put("backupPath", StudioWorkspaceManager.toRelativeToStudio(outFile));
			res.put("size", outFile.length());
			res.put("sha256", StudioWorkspaceManager.sha256File(outFile));
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// =====================================================================
	// 5. HEX VIEW / PATCH, JAR SEARCH & JAR DIFF
	// =====================================================================
	public static JSONObject hexView(Context context, String rawPath, long offset, int length) {
		try {
			File f = resolveExistingFile(context, rawPath);
			long total = f.length();
			long safeOff = Math.max(0L, Math.min(total, offset));
			int len = length <= 0 ? 512 : Math.min(4096, length);
			int toRead = (int) Math.min(len, Math.max(0L, total - safeOff));
			byte[] buf = new byte[toRead];
			if (toRead > 0) {
				try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
					raf.seek(safeOff);
					raf.readFully(buf);
				}
			}
			StringBuilder dump = new StringBuilder();
			for (int i = 0; i < buf.length; i += 16) {
				dump.append(String.format(Locale.US, "%08X  ", safeOff + i));
				StringBuilder ascii = new StringBuilder();
				for (int j = 0; j < 16; j++) {
					if (i + j < buf.length) {
						int b = buf[i + j] & 0xFF;
						dump.append(String.format(Locale.US, "%02X ", b));
						ascii.append((b >= 32 && b < 127) ? (char) b : '.');
					} else {
						dump.append("   ");
					}
					if (j == 7) dump.append(' ');
				}
				dump.append(" |").append(ascii).append("|\n");
			}
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", StudioWorkspaceManager.toRelativeToStudio(f));
			res.put("offset", safeOff);
			res.put("bytesRead", toRead);
			res.put("totalSize", total);
			res.put("hex", bytesToHex(buf, toRead));
			res.put("dump", dump.toString());
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject hexPatch(Context context, String rawPath, long offset, String hexBytes, boolean createBackup) {
		try {
			File f = resolveExistingFile(context, rawPath);
			StudioWorkspaceManager.assertWritableTarget(f);
			byte[] patch = parseHexBytes(hexBytes);
			if (patch.length == 0) {
				return errorObj("Thieu chuoi hexBytes hop le.");
			}
			if (offset < 0 || offset > f.length()) {
				return errorObj("Offset nam ngoai kich thuoc file (" + f.length() + ").");
			}
			String backupPath = "";
			if (createBackup) {
				File bDir = new File(StageManager.getStudioToolsDir(), "hex_backups");
				//noinspection ResultOfMethodCallIgnored
				bDir.mkdirs();
				File bak = new File(bDir, f.getName() + "." + System.currentTimeMillis() + ".bak");
				FileUtils.copyFileUsingChannel(f, bak);
				backupPath = StudioWorkspaceManager.toRelativeToStudio(bak);
			}
			byte[] oldBytes = new byte[(int) Math.min(patch.length, Math.max(0L, f.length() - offset))];
			try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
				if (oldBytes.length > 0) {
					raf.seek(offset);
					raf.readFully(oldBytes);
				}
				raf.seek(offset);
				raf.write(patch);
			}
			StudioSystemMonitor.invalidateSizeCache();
			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("path", StudioWorkspaceManager.toRelativeToStudio(f));
			res.put("offset", offset);
			res.put("bytesPatched", patch.length);
			res.put("previousHex", bytesToHex(oldBytes, oldBytes.length));
			res.put("newHex", bytesToHex(patch, patch.length));
			res.put("backupPath", backupPath);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject jarSearch(Context context, String jarPath, String query, String mode, int maxHits) {
		try {
			if (query == null || query.trim().isEmpty()) {
				return errorObj("Thieu tu khoa tim kiem query.");
			}
			File jar = resolveExistingFile(context, jarPath);
			String searchMode = (mode == null || mode.trim().isEmpty()) ? "text" : mode.trim().toLowerCase(Locale.US);
			int limit = Math.max(1, Math.min(200, maxHits <= 0 ? 50 : maxHits));
			byte[] hexPattern = "hex".equals(searchMode) ? parseHexBytes(query) : null;
			String lowerQuery = query.toLowerCase(Locale.US);

			JSONArray hits = new JSONArray();
			try (ZipFile zip = new ZipFile(jar)) {
				for (FileHeader fh : zip.getFileHeaders()) {
					if (hits.length() >= limit) break;
					if (fh.isDirectory()) continue;
					String entry = fh.getFileName();

					if ("name".equals(searchMode)) {
						if (entry.toLowerCase(Locale.US).contains(lowerQuery)) {
							JSONObject h = new JSONObject();
							h.put("entry", entry);
							h.put("size", fh.getUncompressedSize());
							hits.put(h);
						}
						continue;
					}

					byte[] data;
					try (ZipInputStream zis = zip.getInputStream(fh)) {
						data = IOUtils.toByteArray(zis);
					}
					if ("hex".equals(searchMode) && hexPattern != null && hexPattern.length > 0) {
						int idx = indexOfBytes(data, hexPattern);
						if (idx >= 0) {
							JSONObject h = new JSONObject();
							h.put("entry", entry);
							h.put("offset", idx);
							hits.put(h);
						}
					} else if (entry.toLowerCase(Locale.US).endsWith(".class")) {
						List<String> matches = findClassStringConstants(data, query);
						if (!matches.isEmpty()) {
							JSONObject h = new JSONObject();
							h.put("entry", entry);
							h.put("kind", "class_constant_pool");
							h.put("samples", new JSONArray(matches.subList(0, Math.min(5, matches.size()))));
							hits.put(h);
						}
					} else if (isTextResource(entry.toLowerCase(Locale.US)) || data.length < 256 * 1024) {
						String txt = new String(data, StandardCharsets.UTF_8);
						int idx = txt.toLowerCase(Locale.US).indexOf(lowerQuery);
						if (idx >= 0) {
							int start = Math.max(0, idx - 40);
							int end = Math.min(txt.length(), idx + query.length() + 60);
							JSONObject h = new JSONObject();
							h.put("entry", entry);
							h.put("kind", "text");
							h.put("offset", idx);
							h.put("snippet", txt.substring(start, end).replace('\n', ' '));
							hits.put(h);
						}
					}
				}
			}

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
			res.put("mode", searchMode);
			res.put("count", hits.length());
			res.put("hits", hits);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject jarDiff(Context context, String jarPathA, String jarPathB) {
		try {
			File jarA = resolveExistingFile(context, jarPathA);
			File jarB = resolveExistingFile(context, jarPathB);
			Map<String, FileHeader> mapA = readHeaderMap(jarA);
			Map<String, FileHeader> mapB = readHeaderMap(jarB);

			JSONArray added = new JSONArray();
			JSONArray removed = new JSONArray();
			JSONArray modified = new JSONArray();
			int unchanged = 0;

			for (Map.Entry<String, FileHeader> e : mapA.entrySet()) {
				String k = e.getKey();
				FileHeader a = e.getValue();
				FileHeader b = mapB.get(k);
				if (b == null) {
					removed.put(new JSONObject().put("entry", k).put("sizeA", a.getUncompressedSize()));
				} else if (a.getCrc() != b.getCrc() || a.getUncompressedSize() != b.getUncompressedSize()) {
					modified.put(new JSONObject()
							.put("entry", k)
							.put("sizeA", a.getUncompressedSize())
							.put("sizeB", b.getUncompressedSize())
							.put("crcA", a.getCrc())
							.put("crcB", b.getCrc()));
				} else {
					unchanged++;
				}
			}
			for (Map.Entry<String, FileHeader> e : mapB.entrySet()) {
				if (!mapA.containsKey(e.getKey())) {
					added.put(new JSONObject().put("entry", e.getKey()).put("sizeB", e.getValue().getUncompressedSize()));
				}
			}

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("jarA", StudioWorkspaceManager.toRelativeToStudio(jarA));
			res.put("jarB", StudioWorkspaceManager.toRelativeToStudio(jarB));
			res.put("added", added);
			res.put("removed", removed);
			res.put("modified", modified);
			res.put("unchangedCount", unchanged);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// =====================================================================
	// 6. ASM BYTECODE INSPECT & PATCH (org.objectweb.asm 9.11)
	// =====================================================================
	public static JSONObject asmInspect(Context context, String jarPath, String className) {
		try {
			File jar = resolveExistingFile(context, jarPath);
			if (className == null || className.trim().isEmpty()) {
				JSONArray classes = new JSONArray();
				try (ZipFile zip = new ZipFile(jar)) {
					for (FileHeader fh : zip.getFileHeaders()) {
						if (!fh.isDirectory() && fh.getFileName().endsWith(".class")) {
							String cn = fh.getFileName().substring(0, fh.getFileName().length() - 6).replace('/', '.');
							classes.put(cn);
						}
					}
				}
				JSONObject res = new JSONObject();
				res.put("ok", true);
				res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
				res.put("count", classes.length());
				res.put("classes", classes);
				return res;
			}

			String entry = classNameToEntry(className);
			byte[] bytecode = readZipEntryBytes(jar, entry);
			if (bytecode == null) {
				return errorObj("Khong tim thay class: " + className + " (" + entry + ")");
			}

			JSONObject info = new JSONObject();
			JSONArray fields = new JSONArray();
			JSONArray methods = new JSONArray();
			ClassReader cr = new ClassReader(bytecode);
			cr.accept(new ClassVisitor(Opcodes.ASM9) {
				@Override
				public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
					try {
						info.put("className", name.replace('/', '.'));
						info.put("classVersion", version);
						info.put("superName", superName != null ? superName.replace('/', '.') : "");
						info.put("access", access);
						JSONArray ifArr = new JSONArray();
						if (interfaces != null) {
							for (String iface : interfaces) ifArr.put(iface.replace('/', '.'));
						}
						info.put("interfaces", ifArr);
					} catch (JSONException ignored) {
					}
				}

				@Override
				public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
					try {
						JSONObject f = new JSONObject();
						f.put("name", name);
						f.put("descriptor", descriptor);
						f.put("access", access);
						if (value != null) f.put("value", String.valueOf(value));
						fields.put(f);
					} catch (JSONException ignored) {
					}
					return null;
				}

				@Override
				public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
					JSONArray constants = new JSONArray();
					JSONArray calls = new JSONArray();
					return new MethodVisitor(Opcodes.ASM9) {
						@Override
						public void visitLdcInsn(Object value) {
							if (constants.length() < 40 && value != null) {
								constants.put(String.valueOf(value));
							}
						}

						@Override
						public void visitIntInsn(int opcode, int operand) {
							if (constants.length() < 40 && opcode != Opcodes.NEWARRAY) {
								constants.put(operand);
							}
						}

						@Override
						public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isInterface) {
							if (calls.length() < 40) {
								calls.put(owner.replace('/', '.') + "." + mName + mDesc);
							}
						}

						@Override
						public void visitEnd() {
							try {
								JSONObject m = new JSONObject();
								m.put("name", name);
								m.put("descriptor", descriptor);
								m.put("access", access);
								m.put("constants", constants);
								m.put("calls", calls);
								methods.put(m);
							} catch (JSONException ignored) {
							}
						}
					};
				}
			}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

			info.put("ok", true);
			info.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
			info.put("fields", fields);
			info.put("methods", methods);
			return info;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	public static JSONObject asmPatch(Context context, String jarPath, String className,
									  String methodName, String methodDesc, String patchType,
									  String oldVal, String newVal) {
		try {
			File jar = resolveExistingFile(context, jarPath);
			StudioWorkspaceManager.assertWritableTarget(jar);
			String entry = classNameToEntry(className);
			byte[] bytecode = readZipEntryBytes(jar, entry);
			if (bytecode == null) {
				return errorObj("Khong tim thay class: " + className);
			}
			String type = (patchType == null ? "" : patchType.trim().toLowerCase(Locale.US));
			if (type.isEmpty()) {
				return errorObj("Thieu patchType (replace_ldc | replace_int | force_return_int | force_return_bool | nop_call).");
			}
			final boolean isForceReturn = "force_return_int".equals(type) || "force_return_bool".equals(type);
			final boolean isReplaceInt = "replace_int".equals(type);
			final int parsedForceRet;
			final int parsedIntTarget;
			final int parsedIntReplacement;
			try {
				if ("force_return_bool".equals(type)) {
					parsedForceRet = ("true".equalsIgnoreCase(newVal) || "1".equals(newVal == null ? "" : newVal.trim())) ? 1 : 0;
					parsedIntTarget = 0;
					parsedIntReplacement = 0;
				} else if ("force_return_int".equals(type)) {
					parsedForceRet = Integer.parseInt(newVal == null || newVal.trim().isEmpty() ? "0" : newVal.trim());
					parsedIntTarget = 0;
					parsedIntReplacement = 0;
				} else if (isReplaceInt) {
					parsedForceRet = 0;
					if (oldVal == null || oldVal.trim().isEmpty() || newVal == null || newVal.trim().isEmpty()) {
						return errorObj("replace_int can co oldVal va newVal la so nguyen.");
					}
					parsedIntTarget = Integer.parseInt(oldVal.trim());
					parsedIntReplacement = Integer.parseInt(newVal.trim());
				} else {
					parsedForceRet = 0;
					parsedIntTarget = 0;
					parsedIntReplacement = 0;
				}
			} catch (NumberFormatException nfe) {
				return errorObj("Gia tri so nguyen khong hop le cho " + type + ": " + nfe.getMessage());
			}

			ClassReader cr = new ClassReader(bytecode);
			ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
			int[] patchCount = {0};
			int[] incompatibleReturn = {0};

			cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
				@Override
				public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
					MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
					boolean matchName = methodName == null || methodName.isEmpty() || methodName.equals(name);
					boolean matchDesc = methodDesc == null || methodDesc.isEmpty() || methodDesc.equals(desc);
					if (!matchName || !matchDesc) {
						return mv;
					}

					if (isForceReturn) {
						if ("<init>".equals(name) || "<clinit>".equals(name)
								|| (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
							incompatibleReturn[0]++;
							return mv;
						}
						int sort = Type.getReturnType(desc).getSort();
						if (sort != Type.BOOLEAN && sort != Type.BYTE && sort != Type.CHAR
								&& sort != Type.SHORT && sort != Type.INT) {
							incompatibleReturn[0]++;
							return mv;
						}
						patchCount[0]++;
						int paramSlots = computeParamSlots(access, desc);
						return new MethodVisitor(Opcodes.ASM9) {
							@Override
							public void visitCode() {
								mv.visitCode();
								pushIntInsn(mv, parsedForceRet);
								mv.visitInsn(Opcodes.IRETURN);
								mv.visitMaxs(2, Math.max(1, paramSlots));
								mv.visitEnd();
							}
						};
					}

					return new MethodVisitor(Opcodes.ASM9, mv) {
						@Override
						public void visitLdcInsn(Object value) {
							if ("replace_ldc".equals(type) && value != null && safe(oldVal).equals(String.valueOf(value))) {
								Object replacement = convertLike(value, newVal);
								patchCount[0]++;
								super.visitLdcInsn(replacement);
								return;
							}
							if (isReplaceInt && value instanceof Integer && ((Integer) value) == parsedIntTarget) {
								patchCount[0]++;
								pushIntInsn(mv, parsedIntReplacement);
								return;
							}
							super.visitLdcInsn(value);
						}

						@Override
						public void visitIntInsn(int opcode, int operand) {
							if (isReplaceInt && opcode != Opcodes.NEWARRAY && operand == parsedIntTarget) {
								patchCount[0]++;
								pushIntInsn(mv, parsedIntReplacement);
								return;
							}
							super.visitIntInsn(opcode, operand);
						}

						@Override
						public void visitInsn(int opcode) {
							if (isReplaceInt && opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) {
								int val = opcode - Opcodes.ICONST_0;
								if (val == parsedIntTarget) {
									patchCount[0]++;
									pushIntInsn(mv, parsedIntReplacement);
									return;
								}
							}
							super.visitInsn(opcode);
						}

						@Override
						public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isIface) {
							if ("nop_call".equals(type)) {
								String full = owner.replace('/', '.') + "." + mName;
								if (safe(oldVal).equals(mName) || safe(oldVal).equals(full) || safe(oldVal).equals(full + mDesc)) {
									Type retType = Type.getReturnType(mDesc);
									if (retType.getSort() == Type.VOID) {
										Type[] args = Type.getArgumentTypes(mDesc);
										for (int i = args.length - 1; i >= 0; i--) {
											super.visitInsn(args[i].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP);
										}
										if (opcode != Opcodes.INVOKESTATIC) {
											super.visitInsn(Opcodes.POP); // pop receiver
										}
										patchCount[0]++;
										return;
									}
								}
							}
							super.visitMethodInsn(opcode, owner, mName, mDesc, isIface);
						}
					};
				}
			}, ClassReader.SKIP_DEBUG);

			if (patchCount[0] == 0) {
				if (incompatibleReturn[0] > 0) {
					return errorObj("Method khong phu hop voi " + type + " (chi ap dung cho method tra ve int/boolean, khong phai <init>/abstract/native).");
				}
				return errorObj("Khong tim thay diem khop de patch trong " + className);
			}
			byte[] outBytes = cw.toByteArray();
			replaceZipEntries(jar, Collections.singletonMap(entry, outBytes));

			JSONObject res = new JSONObject();
			res.put("ok", true);
			res.put("jar", StudioWorkspaceManager.toRelativeToStudio(jar));
			res.put("className", className);
			res.put("patchType", type);
			res.put("patchesApplied", patchCount[0]);
			res.put("classBytes", outBytes.length);
			return res;
		} catch (Exception e) {
			return errorObj(e.getMessage());
		}
	}

	// =====================================================================
	// INTERNAL HELPERS
	// =====================================================================
	private static byte[] patchClassStringConstants(byte[] data, String find, String replace, boolean caseSensitive, int[] hits) {
		ClassReader cr = new ClassReader(data);
		ClassWriter cw = new ClassWriter(cr, 0);
		cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
			@Override
			public FieldVisitor visitField(int access, String name, String desc, String sig, Object val) {
				if (val instanceof String) {
					String rep = replaceSubstring((String) val, find, replace, caseSensitive);
					if (!rep.equals(val)) {
						hits[0]++;
						val = rep;
					}
				}
				return super.visitField(access, name, desc, sig, val);
			}

			@Override
			public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
				return wrapAnnotationVisitor(super.visitAnnotation(descriptor, visible), find, replace, caseSensitive, hits);
			}

			@Override
			public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
				MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
				return new MethodVisitor(Opcodes.ASM9, mv) {
					@Override
					public void visitLdcInsn(Object value) {
						if (value instanceof String) {
							String rep = replaceSubstring((String) value, find, replace, caseSensitive);
							if (!rep.equals(value)) {
								hits[0]++;
								super.visitLdcInsn(rep);
								return;
							}
						}
						super.visitLdcInsn(value);
					}
				};
			}
		}, 0);
		return cw.toByteArray();
	}

	private static AnnotationVisitor wrapAnnotationVisitor(AnnotationVisitor av, String find, String replace,
														   boolean caseSensitive, int[] hits) {
		if (av == null) return null;
		return new AnnotationVisitor(Opcodes.ASM9, av) {
			@Override
			public void visit(String name, Object value) {
				if (value instanceof String) {
					String rep = replaceSubstring((String) value, find, replace, caseSensitive);
					if (!rep.equals(value)) {
						hits[0]++;
						value = rep;
					}
				}
				super.visit(name, value);
			}

			@Override
			public AnnotationVisitor visitArray(String name) {
				return wrapAnnotationVisitor(super.visitArray(name), find, replace, caseSensitive, hits);
			}
		};
	}

	private static List<String> findClassStringConstants(byte[] data, String query) {
		List<String> out = new ArrayList<>();
		String lq = query.toLowerCase(Locale.US);
		try {
			ClassReader cr = new ClassReader(data);
			cr.accept(new ClassVisitor(Opcodes.ASM9) {
				@Override
				public FieldVisitor visitField(int access, String name, String desc, String sig, Object val) {
					if (val instanceof String && ((String) val).toLowerCase(Locale.US).contains(lq)) {
						out.add((String) val);
					}
					return null;
				}

				@Override
				public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
					return new MethodVisitor(Opcodes.ASM9) {
						@Override
						public void visitLdcInsn(Object value) {
							if (value instanceof String && ((String) value).toLowerCase(Locale.US).contains(lq)) {
								out.add(name + ": " + value);
							}
						}
					};
				}
			}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		} catch (Throwable ignored) {
		}
		return out;
	}

	private static void replaceZipEntries(File jar, Map<String, byte[]> entries) throws IOException {
		try (ZipFile zip = new ZipFile(jar)) {
			for (Map.Entry<String, byte[]> e : entries.entrySet()) {
				String name = e.getKey();
				if (zip.getFileHeader(name) != null) {
					zip.removeFile(name);
				}
				ZipParameters params = new ZipParameters();
				params.setFileNameInZip(name);
				zip.addStream(new ByteArrayInputStream(e.getValue()), params);
			}
		}
		StudioSystemMonitor.invalidateSizeCache();
	}

	private static byte[] readZipEntryBytes(File jar, String entry) throws IOException {
		try (ZipFile zip = new ZipFile(jar)) {
			FileHeader fh = zip.getFileHeader(entry);
			if (fh == null) return null;
			try (ZipInputStream zis = zip.getInputStream(fh)) {
				return IOUtils.toByteArray(zis);
			}
		}
	}

	private static Map<String, FileHeader> readHeaderMap(File jar) throws IOException {
		Map<String, FileHeader> map = new LinkedHashMap<>();
		try (ZipFile zip = new ZipFile(jar)) {
			for (FileHeader fh : zip.getFileHeaders()) {
				if (!fh.isDirectory()) {
					map.put(fh.getFileName(), fh);
				}
			}
		}
		return map;
	}

	// Self-contained 8-bit indexed PNG writer with uniform/popularity palette + optional tRNS alpha
	private static byte[] encodeIndexedPng(Bitmap bmp, int maxColors) throws IOException {
		int w = bmp.getWidth();
		int h = bmp.getHeight();
		int[] pixels = new int[w * h];
		bmp.getPixels(pixels, 0, w, 0, 0, w, h);

		// Count quantized 5-5-5-2 buckets to pick top <= maxColors palette entries
		Map<Integer, Integer> freq = new HashMap<>();
		for (int argb : pixels) {
			int a = (argb >>> 24) & 0xFF;
			int r = (argb >>> 16) & 0xF8;
			int g = (argb >>> 8) & 0xF8;
			int b = argb & 0xF8;
			int bucket = a < 128 ? 0 : ((0xFF << 24) | (r << 16) | (g << 8) | b);
			Integer c = freq.get(bucket);
			freq.put(bucket, c == null ? 1 : c + 1);
		}
		List<Map.Entry<Integer, Integer>> sorted = new ArrayList<>(freq.entrySet());
		Collections.sort(sorted, (x, y) -> Integer.compare(y.getValue(), x.getValue()));

		int nColors = Math.min(maxColors, Math.max(1, sorted.size()));
		int[] palette = new int[nColors];
		boolean hasTransparent = false;
		for (int i = 0; i < nColors; i++) {
			palette[i] = sorted.get(i).getKey();
			if (((palette[i] >>> 24) & 0xFF) < 128) hasTransparent = true;
		}
		Map<Integer, Integer> exactLookup = new HashMap<>();
		for (int i = 0; i < nColors; i++) exactLookup.put(palette[i], i);

		byte[] scanlines = new byte[h * (1 + w)];
		for (int y = 0; y < h; y++) {
			int rowStart = y * (1 + w);
			scanlines[rowStart] = 0; // filter None
			for (int x = 0; x < w; x++) {
				int argb = pixels[y * w + x];
				int a = (argb >>> 24) & 0xFF;
				int key = a < 128 ? 0 : ((0xFF << 24) | ((argb >>> 16 & 0xF8) << 16)
						| ((argb >>> 8 & 0xF8) << 8) | (argb & 0xF8));
				Integer idx = exactLookup.get(key);
				if (idx == null) {
					idx = nearestPaletteIndex(palette, argb);
					exactLookup.put(key, idx);
				}
				scanlines[rowStart + 1 + x] = (byte) (idx & 0xFF);
			}
		}

		ByteArrayOutputStream idatStream = new ByteArrayOutputStream();
		Deflater def = new Deflater(Deflater.BEST_COMPRESSION);
		try (DeflaterOutputStream dos = new DeflaterOutputStream(idatStream, def)) {
			dos.write(scanlines);
		} finally {
			def.end();
		}

		ByteArrayOutputStream png = new ByteArrayOutputStream();
		png.write(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
		ByteArrayOutputStream ihdr = new ByteArrayOutputStream(13);
		DataOutputStream ihdrDos = new DataOutputStream(ihdr);
		ihdrDos.writeInt(w);
		ihdrDos.writeInt(h);
		ihdrDos.writeByte(8); // 8-bit palette index
		ihdrDos.writeByte(3); // color type 3 = indexed
		ihdrDos.writeByte(0);
		ihdrDos.writeByte(0);
		ihdrDos.writeByte(0);
		writePngChunk(png, "IHDR", ihdr.toByteArray());

		byte[] plte = new byte[nColors * 3];
		byte[] trns = new byte[nColors];
		for (int i = 0; i < nColors; i++) {
			int c = palette[i];
			plte[i * 3] = (byte) ((c >>> 16) & 0xFF);
			plte[i * 3 + 1] = (byte) ((c >>> 8) & 0xFF);
			plte[i * 3 + 2] = (byte) (c & 0xFF);
			trns[i] = (byte) (((c >>> 24) & 0xFF) < 128 ? 0 : 255);
		}
		writePngChunk(png, "PLTE", plte);
		if (hasTransparent) {
			writePngChunk(png, "tRNS", trns);
		}
		writePngChunk(png, "IDAT", idatStream.toByteArray());
		writePngChunk(png, "IEND", new byte[0]);
		return png.toByteArray();
	}

	private static int nearestPaletteIndex(int[] palette, int argb) {
		int a = (argb >>> 24) & 0xFF;
		int r = (argb >>> 16) & 0xFF;
		int g = (argb >>> 8) & 0xFF;
		int b = argb & 0xFF;
		int bestIdx = 0;
		long bestDist = Long.MAX_VALUE;
		for (int i = 0; i < palette.length; i++) {
			int p = palette[i];
			int pa = (p >>> 24) & 0xFF;
			if (a < 128 && pa < 128) return i;
			int pr = (p >>> 16) & 0xFF;
			int pg = (p >>> 8) & 0xFF;
			int pb = p & 0xFF;
			long d = (long) (r - pr) * (r - pr) + (long) (g - pg) * (g - pg)
					+ (long) (b - pb) * (b - pb) + (long) (a - pa) * (a - pa) * 4L;
			if (d < bestDist) {
				bestDist = d;
				bestIdx = i;
			}
		}
		return bestIdx;
	}

	private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
		byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
		DataOutputStream dos = new DataOutputStream(out);
		dos.writeInt(data.length);
		dos.write(typeBytes);
		dos.write(data);
		CRC32 crc = new CRC32();
		crc.update(typeBytes);
		crc.update(data);
		dos.writeInt((int) crc.getValue());
	}

	private static void probeBitmapBounds(byte[] bytes, JSONObject target) throws JSONException {
		BitmapFactory.Options opts = new BitmapFactory.Options();
		opts.inJustDecodeBounds = true;
		BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
		if (opts.outWidth > 0 && opts.outHeight > 0) {
			target.put("width", opts.outWidth);
			target.put("height", opts.outHeight);
		}
	}

	private static RmsHeader readRmsHeader(File f) throws IOException {
		RmsHeader h = new RmsHeader();
		try (DataInputStream dis = new DataInputStream(new FileInputStream(f))) {
			for (byte b : MIDRMS_MAGIC) {
				if (dis.read() != (b & 0xFF)) {
					throw new IOException("Header khong dung dinh dang MIDRMS.");
				}
			}
			h.major = dis.readByte();
			h.minor = dis.readByte();
			h.encrypted = dis.readByte();
			h.name = dis.readUTF();
			h.lastModified = dis.readLong();
			h.version = dis.readInt();
			h.authMode = dis.readInt();
			h.writable = dis.readByte();
			h.numRecords = dis.readInt();
			if (dis.available() >= 4) {
				h.lastRecordId = dis.readInt();
			}
		}
		return h;
	}

	private static void writeRmsHeader(File f, RmsHeader h) throws IOException {
		try (DataOutputStream dos = new DataOutputStream(new FileOutputStream(f))) {
			dos.write(MIDRMS_MAGIC);
			dos.writeByte(h.major);
			dos.writeByte(h.minor);
			dos.writeByte(h.encrypted);
			dos.writeUTF(h.name == null ? "" : h.name);
			dos.writeLong(h.lastModified);
			dos.writeInt(h.version);
			dos.writeInt(h.authMode);
			dos.writeByte(h.writable);
			dos.writeInt(h.numRecords);
			dos.writeInt(h.lastRecordId);
		}
	}

	private static File resolveAppDataDir(Context context, String appDirName, boolean createIfMissing) throws IOException {
		if (appDirName == null || appDirName.trim().isEmpty()) {
			throw new IllegalArgumentException("Thieu appDirName.");
		}
		String clean = appDirName.trim().replaceAll("[\\\\/]", "");
		File extData = new File(Config.getDataDir(), clean);
		File intData = new File(StageManager.getInternalRuntimeRoot(context).getPath()
				+ Config.MIDLET_DATA_DIR, clean);
		if (intData.isDirectory()) {
			File[] intFiles = intData.listFiles();
			if (intFiles != null && intFiles.length > 0) {
				FileUtils.syncDirectoryIncremental(intData, extData);
			}
		}
		if (createIfMissing && !extData.exists()) {
			//noinspection ResultOfMethodCallIgnored
			extData.mkdirs();
		}
		return extData;
	}

	private static void syncDataToInternalRuntimeIfExists(Context context, String appDirName, File extData) {
		try {
			File intData = new File(StageManager.getInternalRuntimeRoot(context).getPath()
					+ Config.MIDLET_DATA_DIR, appDirName.trim());
			if (intData.getParentFile() != null && (intData.exists() || StageManager.getInternalRuntimeRoot(context).exists())) {
				FileUtils.syncDirectoryIncremental(extData, intData);
			}
		} catch (Exception ignored) {
		}
	}

	private static int countRsrFiles(File dataDir, String storePrefix) {
		String prefix = storePrefix + ".";
		File[] list = dataDir.listFiles();
		int c = 0;
		if (list != null) {
			for (File f : list) {
				String n = f.getName();
				if (f.isFile() && n.startsWith(prefix) && n.endsWith(".rsr")) c++;
			}
		}
		return c;
	}

	private static String sanitizeRmsName(String storeName) {
		if (storeName == null || storeName.trim().isEmpty()) {
			throw new IllegalArgumentException("Thieu storeName.");
		}
		return storeName.trim().replaceAll(FileUtils.ILLEGAL_FILENAME_CHARS, "");
	}

	private static File resolveExistingFile(Context context, String rawPath) throws IOException {
		File f = StudioWorkspaceManager.resolveWorkspacePath(context, rawPath);
		if (!f.isFile()) {
			throw new IOException("Khong tim thay file: " + rawPath);
		}
		return f;
	}

	private static String normalizeEntryName(String entry) {
		if (entry == null || entry.trim().isEmpty()) {
			throw new IllegalArgumentException("Thieu entry name trong JAR.");
		}
		String clean = entry.trim().replace('\\', '/');
		while (clean.startsWith("/")) clean = clean.substring(1);
		return clean;
	}

	private static String classNameToEntry(String className) {
		String clean = className.trim();
		if (clean.endsWith(".class")) return normalizeEntryName(clean);
		return clean.replace('.', '/') + ".class";
	}

	private static int computeParamSlots(int access, String desc) {
		int slots = ((access & Opcodes.ACC_STATIC) != 0) ? 0 : 1;
		for (Type t : Type.getArgumentTypes(desc)) {
			slots += t.getSize();
		}
		return slots;
	}

	private static void pushIntInsn(MethodVisitor mv, int v) {
		if (v >= -1 && v <= 5) {
			mv.visitInsn(Opcodes.ICONST_0 + v);
		} else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
			mv.visitIntInsn(Opcodes.BIPUSH, v);
		} else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) {
			mv.visitIntInsn(Opcodes.SIPUSH, v);
		} else {
			mv.visitLdcInsn(v);
		}
	}

	private static Object convertLike(Object orig, String rawNew) {
		String s = rawNew == null ? "" : rawNew;
		if (orig instanceof Integer) return Integer.parseInt(s.trim());
		if (orig instanceof Long) return Long.parseLong(s.trim());
		if (orig instanceof Float) return Float.parseFloat(s.trim());
		if (orig instanceof Double) return Double.parseDouble(s.trim());
		return s;
	}

	private static String replaceSubstring(String src, String find, String rep, boolean caseSensitive) {
		if (caseSensitive) {
			return src.replace(find, rep);
		}
		String lowerSrc = src.toLowerCase(Locale.US);
		String lowerFind = find.toLowerCase(Locale.US);
		StringBuilder sb = new StringBuilder(src.length());
		int idx = 0;
		int pos;
		while ((pos = lowerSrc.indexOf(lowerFind, idx)) >= 0) {
			sb.append(src, idx, pos).append(rep);
			idx = pos + find.length();
		}
		sb.append(src, idx, src.length());
		return sb.toString();
	}

	private static byte[] decodeBase64Payload(String b64) {
		if (b64 == null) return new byte[0];
		String s = b64.trim();
		int comma = s.indexOf(',');
		if (s.startsWith("data:") && comma > 0) {
			s = s.substring(comma + 1);
		}
		return Base64.decode(s, Base64.DEFAULT);
	}

	private static byte[] parseHexBytes(String hex) {
		if (hex == null) return new byte[0];
		String clean = hex.replaceAll("0[xX]", "").replaceAll("[^0-9a-fA-F]", "");
		if (clean.length() < 2 || (clean.length() % 2) != 0) {
			return new byte[0];
		}
		byte[] out = new byte[clean.length() / 2];
		for (int i = 0; i < out.length; i++) {
			out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
		}
		return out;
	}

	private static String bytesToHex(byte[] data, int maxBytes) {
		int n = Math.min(data.length, maxBytes);
		StringBuilder sb = new StringBuilder(n * 3);
		for (int i = 0; i < n; i++) {
			if (i > 0) sb.append(' ');
			sb.append(String.format(Locale.US, "%02X", data[i] & 0xFF));
		}
		return sb.toString();
	}

	private static String asciiPreview(byte[] data, int maxLen) {
		int n = Math.min(data.length, maxLen);
		StringBuilder sb = new StringBuilder(n);
		for (int i = 0; i < n; i++) {
			int b = data[i] & 0xFF;
			sb.append(b >= 32 && b < 127 ? (char) b : '.');
		}
		return sb.toString();
	}

	private static int indexOfBytes(byte[] haystack, byte[] needle) {
		outer:
		for (int i = 0; i <= haystack.length - needle.length; i++) {
			for (int j = 0; j < needle.length; j++) {
				if (haystack[i + j] != needle[j]) continue outer;
			}
			return i;
		}
		return -1;
	}

	private static boolean isImageName(String lower) {
		return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
				|| lower.endsWith(".gif") || lower.endsWith(".bmp");
	}

	private static boolean isAudioName(String lower) {
		return lower.endsWith(".mid") || lower.endsWith(".midi") || lower.endsWith(".wav")
				|| lower.endsWith(".mp3") || lower.endsWith(".amr") || lower.endsWith(".aac")
				|| lower.endsWith(".ogg") || lower.endsWith(".mmf") || lower.endsWith(".3gp");
	}

	private static boolean isTextResource(String lower) {
		return lower.endsWith(".txt") || lower.endsWith(".lang") || lower.endsWith(".lng")
				|| lower.endsWith(".properties") || lower.endsWith(".ini") || lower.endsWith(".xml")
				|| lower.endsWith(".json") || lower.endsWith(".csv") || lower.endsWith(".str");
	}

	private static String guessExtension(String name, String def) {
		int dot = name.lastIndexOf('.');
		return dot >= 0 && dot + 1 < name.length() ? name.substring(dot + 1).toLowerCase(Locale.US) : def;
	}

	private static String safe(String s) {
		return s == null ? "" : s;
	}

	private static JSONObject errorObj(String msg) {
		JSONObject o = new JSONObject();
		try {
			o.put("ok", false);
			o.put("error", msg == null ? "Mod toolkit error" : msg);
		} catch (JSONException ignored) {
		}
		return o;
	}
}
