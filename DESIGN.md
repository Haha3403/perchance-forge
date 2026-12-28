# Perchance Forge X — Bản thiết kế môi trường (v1, Phase 1)

## 1. Mục tiêu
Môi trường Android mới, **độc lập hoàn toàn** với `com.perchanceshell.app` (Perchance Shell đang cài) và `io.github.j2meloader.studio.vn` (J2ME Forge VN đang cài), dùng lõi **J2ME-Loader 1.9.1 + Studio Bridge** (nhánh `modern` của `Haha3403/j2me-loader-bridge`) thay cho CheerpJ / engine tự viết trước đó.

- Chạy được game J2ME **online** (HttpConnection / HttpsConnection / Socket của J2ME-Loader), không phụ thuộc CheerpJ.
- Điều khiển từ AI Perchance qua **Bridge Relay** (Cloudflare Worker) với mật khẩu phòng, hoặc bridge WebView nội bộ.
- Có **Terminal nhẹ** để tự cài / sửa file trong workspace mà không cần root, không kéo Termux + proot + termux-packages vào APK.

## 2. Nguyên tắc thiết kế (bắt buộc)
1. **Không đụng chữ ký cũ**: sinh keystore PKCS12 mới hoàn toàn, lưu dưới dạng GitHub Secrets (không commit file `.p12` hay mật khẩu vào mã nguồn công khai).
2. **Đổi danh tính & thư mục**: không dùng `cubgx`, `com.perchanceshell.app`, `io.github.j2meloader.studio.vn`, `J2ME-Studio-VN`, `shell.p12`.
   | Hạng mục | Cũ | Mới |
   |---|---|---|
   | Repo / thư mục gốc | `cubgx` / `j2me-loader-bridge` | `perchance-forge` |
   | applicationId | `com.perchanceshell.app` / `io.github.j2meloader.studio.vn` | `io.github.haha3403.perchanceforge` |
   | Tên app | Perchance Shell / J2ME Forge VN | `Perchance Forge X` |
   | Keystore | `shell.p12` (alias `shell`) | `FORGE_KEYSTORE_B64` (alias `forge`, sinh trong CI) |
   | versionCode | 18 / 118 | 1 (bắt đầu lại) |
3. **Chia nhỏ từng phase**, mỗi phase: thiết kế → sửa mã → soát lỗi → build APK trên GitHub Actions → test → quay lại thiết kế.
4. **Không lưu secret trong mã nguồn**: mật khẩu relay, mật khẩu keystore, token GitHub chỉ nằm ở GitHub Secrets / cấu hình thiết bị.
5. **Giữ nguyên lõi upstream**: chỉ vá tối thiểu ở lớp danh tính, bridge và terminal; không sửa hàng loạt class `javax.microedition.*`.

## 3. Chọn lõi Terminal (nhẹ, chống lỗi tùm lum)
| Lựa chọn | Đánh giá |
|---|---|
| Termux đầy đủ (`termux-app` + `termux-packages` + proot-distro) | Quá đồ sộ (~1000 gói, NDK, rootfs), dễ lỗi trên APK đang chạy song song → **loại** |
| CheerpJ / v86 trong WebView | Không chạy online game J2ME ổn định, hay hỏng cầu nối → **loại** |
| **Termux userland + PTY (`terminal-emulator`/`terminal-view` vendor) + `ForgeTerminal` làm fallback** | User cho phép nặng như Termux → **chọn**: tải bootstrap Termux 36,7 MB một lần (SHA-256 pinned), giải nén vào `<filesDir>/usr`, dùng `libtermux-exec-ld-preload.so` + patch shebang để chạy bash/apt/curl/python không root, không xung đột app cũ. `ForgeTerminal` giữ lại làm sandbox nhanh cho bridge mặc định. |

Phạm vi terminal Phase 2: `ls`, `cat`, `cp`, `mv`, `rm`, `mkdir`, `unzip`, `zip`, `grep`, `head`, `tail`, `sh <script>`, `help`, `pwd`, `clear`, `echo`, `find`, `wc`, `touch`, `stat`, `sort`, `uniq`, `cut`, `tr`, `term` (gọi từ AI Bridge).

**Điều chỉnh thiết kế (Phase 2)**: CWD = `Config.getEmulatorDir()` (nơi có `converted/`, `studio/`, `studio_inbox/`), KHÔNG phải `<filesDir>/workspace` — nếu không `term{cmd:"ls"}` sẽ không thấy `converted/` và `studio/`. Mọi path tương đối được chuẩn hóa và kiểm tra canonical nằm trong CWD; chặn path tuyệt đối, `..`, ký tự điều khiển shell (`; & | $ \` < > \`), lệnh `su`/`pm`/`am`; giới hạn 15 s / 64 KiB output. Không kéo `terminal-emulator`/`terminal-view` để tránh phụ thuộc JITPack và giữ APK gọn.

## 4. Kiến trúc
```
[Perchance AI] ──► Cloudflare Bridge Relay (room+sha256(pass)) ──► StudioBridgeServer (HTTP :38921)
                                                                      │
                    ┌─────────────────────────────────────────────────┼───────────────────────┐
                    ▼                                                 ▼                       ▼
         :midlet (game J2ME)                              StudioBrowserActivity        TerminalSession (sh PTY)
         J2ME-Loader 1.9.1                                 (WebView AI)                 Phase 2
    (converted.dex + res.jar)
```

## 5. Lộ trình phase nhỏ
- **Phase 1 (hiện tại)**: tạo repo mới + đổi danh tính + sinh chữ ký mới + CI build APK → tải về cài thử (không ghi đè app cũ).
- **Phase 2**: nhúng terminal nhẹ (`terminal-emulator` + `terminal-view` + `sh` PTY) + lệnh Bridge `term{cmd}`, test `ls/unzip/sh`.
- **Phase 3**: nối thử board `perchance.org` → relay → game online (`NRO x5` / `nro237v5x3_new.jar` bản `converted.dex + res.jar`), kiểm tra `screenshot`, `key`, `tap`, `typeText`.
- **Phase 4**: rà soát lỗi phát sinh, tối ưu RAM/APK, cập nhật `DESIGN.md` và phát hành bản ổn định.

## 6. Tiêu chí nghiệm thu Phase 1
1. `applicationId` mới khác biệt; APK cài cạnh app cũ không bị `INSTALL_FAILED_CONFLICTING_PROVIDER` / chữ ký.
2. Chữ ký APK có SHA-256 fingerprint mới (khớp keystore sinh trong CI, khác `shell.p12`).
3. Workflow `build-apk` chạy xanh, đính kèm APK tải được tại GitHub Releases.
4. Không có `cubgx`, mật khẩu hay token nào xuất hiện trong mã nguồn repo.

## 7. Chi tiết Phase 2 — Terminal nhẹ (đã build xong, chờ test máy)
- **Build**: run `52283791940` xanh, APK `Perchance-Forge-X-Phase2.apk` (versionCode 2 / `1.1.0-forge-open`), cùng chứng thư ký Phase 1.
- **Lớp mới**: `ForgeTerminal.java` (chạy lệnh, sandbox path, `unzip`/`zip` Java đề phòng thiết bị thiếu toybox unzip) + `ForgeTerminalDialog.java` (hộp thoại TERM trên máy).
- **Tích hợp**: `StudioBridgeServer` thêm `/term` (cùng nhóm quyền File Write & Controller Lease) và alias autopilot `term`/`terminal`; `StudioBrowserActivity` thêm nút `TERM` trên HUD và mục "Terminal" trong menu popup; `bridge-relay/API.md` + `worker.js` cập nhật `cmd.type = "term"`.
- **Giao thức**: `cmd.type = "term"` với `{cmd}` → `{ok, cmd, cwd, stdout, stderr, exitCode, truncated}`; giới hạn 64 KiB/output và 15 s/lệnh.
- **Nghiệm thu**: `term{cmd:"ls"}` thấy `converted/`, `studio/`; `term{cmd:"unzip ..."}` giải nén được zip game; `term{cmd:"sh studio/.../x.sh"}` chạy script.

## 8. Phase 2b — Môi trường Termux-like thật (user cho phép nặng như Termux)
- **Build**: run `52288152075` xanh, APK `Perchance-Forge-X-Phase2b-Termux.apk` (versionCode 3 / `1.2.0-forge-open`), `libtermux.so` 4 ABI, cùng chứng thư ký Phase 1/2.
- **Nguồn**: vendor `terminal-emulator` + `terminal-view` từ `termux/termux-app` (chỉ phụ thuộc `androidx.annotation` có sẵn) + `jni/termux.c` build thành `libtermux.so` qua ndkBuild hiện có. Không dùng JITPack.
- **Userland**: `ForgeUserland.java` tải `bootstrap-aarch64.zip` (36.723.296 bytes, SHA-256 `92cdf1e2...aa46554`) từ release pinned của `termux/termux-packages`, xác thực, giải nén vào `context.getFilesDir()/usr`, tạo 1218 symlink từ `SYMLINKS.txt`, chmod 0700 cho `bin/`+`libexec/`, patch shebang `/data/data/com.termux/files/usr` → prefix riêng, ghi `etc/profile.d/forge-userland.sh`.
- **Env**: `PREFIX`, `TERMUX__PREFIX`, `TERMUX__ROOTFS`, `TERMUX_APP__DATA_DIR`, `LD_PRELOAD=<prefix>/lib/libtermux-exec-ld-preload.so`, `LD_LIBRARY_PATH`, `PATH`, `HOME`, `TMPDIR`, `ANDROID__BUILD_VERSION_SDK`.
- **UI**: `ForgeTerminalActivity` (nút `TERM` trên HUD) — PTY tương tác thật: `bash -l`, history, Ctrl+C, tab-complete, resize, clipboard, progress cài bootstrap lần đầu; fallback `/system/bin/sh` nếu bootstrap lỗi.
- **Bridge**: `term{cmd, full:true}` (hoặc `cmd.type="term_full"`) chạy `bash -lc` trong userland → `apt install python`, `python3`, `curl`, `git`…; vẫn chặn `su`/`pm`/`am` để không đụng app đang cài.
- **versionCode 3 / 1.2.0-forge-open**.
