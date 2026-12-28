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
| **Termux `terminal-emulator` + `terminal-view` + `/system/bin/sh` (PTY)** | ~2–3 MiB, pure Java/Kotlin, không root, dùng `sh`/`toybox` có sẵn trên Android → **chọn** |

Phạm vi terminal Phase 2: `ls`, `cat`, `cp`, `mv`, `rm`, `mkdir`, `unzip`, `zip`, `grep`, `sh <script>`, `help`, `pwd`, `clear`, `term` (gọi từ AI Bridge). CWD = `<filesDir>/workspace`, không thoát ra ngoài thư mục app.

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

## 7. Chi tiết Phase 2 — Terminal nhẹ (sau khi Phase 1 test xong)
- **Thư viện**: `com.termux.terminal:terminal-emulator` + `com.termux.terminal:terminal-view` (JITPack), bỏ `termux-app`, `termux-packages`, `proot-distro`.
- **PTY**: `android.system.Os.openpty()` (API 26+) hoặc `ProcessBuilder("/system/bin/sh")` với stdin/stdout/stderr nối tới `TerminalSession`; CWD = `context.getFilesDir()/workspace`.
- **Lệnh cho phép**: `pwd`, `ls`, `cat`, `mkdir`, `cp`, `mv`, `rm`, `unzip`, `zip`, `grep`, `head`, `tail`, `sh <file>`, `clear`, `help` — chặn `..` vượt workspace, chặn `su`/`pm install`/`am` tránh xung đột app đang cài.
- **Bridge**: thêm `cmd.type = "term"` nhận `{cmd}` → trả `{stdout, stderr, exitCode}`; giới hạn 64 KiB/output và 15 s/lệnh.
- **UI**: tab `Terminal` trong `StudioBrowserActivity` (không chiếm góc nhìn người dùng khi AI gõ lệnh).
- **Nghiệm thu**: `term{cmd:"ls"}` thấy `converted/`, `studio/`; `term{cmd:"unzip ..."}` giải nén được zip game; không tăng RAM heap quá 10 MiB.
