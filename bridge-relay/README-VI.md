# Bridge Relay (máy chủ chuyển tiếp) — Cài & bảo mật

Relay là một file Node thuần (`relay.mjs`, không cần `npm install`) chạy trên máy tính, Termux
hoặc server thuê. Điện thoại **chỉ gọi ra ngoài** tới relay (long-poll), không mở cổng vào —
chạy sau WiFi/NAT nào cũng được.

## 1. Chạy relay

Trên máy tính/Termux có Node:

```bash
BRIDGE_PASS='<mat-khau-dai-cua-ban>' node relay.mjs        # khuyến nghị mạnh mẽ
# hoặc:  node relay.mjs                                     # chỉ nên dùng thử trong LAN
```

Đặt `BRIDGE_PASS` thì điện thoại bắt buộc gửi đúng mật khẩu đó ngay từ heartbeat đầu tiên
mới khóa được phòng (room). Không đặt thì ai gửi heartbeat trước sẽ khóa phòng bằng mật khẩu
của người đó — chỉ chơi thử trong LAN, **đừng** phơi ra internet kiểu đó.

Triển khai server thuê: dùng `Dockerfile` kèm theo (Render/Railway/Fly/VPS), nhớ đặt env
`BRIDGE_PASS`.

## 2. Ra internet bằng HTTPS (bắt buộc để Perchance gọi được)

Trang Perchance là HTTPS nên không gọi được `http://` LAN (mixed-content). Cách nhẹ nhất:

```bash
cloudflared tunnel --url http://localhost:8787
# -> https://xxxx.trycloudflare.com   (đây là Relay URL)
```

## 3. Cấu hình điện thoại

Tạo file `/sdcard/J2ME-Loader/bridge.json`:

```json
{
  "relay": "https://xxxx.trycloudflare.com",
  "room": "j2me-bridge",
  "pass": "doi-mat-khau-dai-o-day"
}
```

- `room`: tên phòng bất kỳ, nên để ngẫu nhiên dài nếu relay công khai không đặt `BRIDGE_PASS`.
- `pass`: mật khẩu cầu nối, tối thiểu 8 ký tự. **Thiếu/quá ngắn thì bridge trên điện thoại
  tự tắt** (không nhận lệnh nào cả).
- Sửa `bridge.json` (đổi relay/mật khẩu) không cần khởi động lại app: bridge tự nạp lại
  khi file thay đổi.

## 4. Mở Bridge Console trên Perchance

Nhập Relay URL + Room + mật khẩu (giống hệt `bridge.json`), bấm **Kết nối / Kiểm tra**.
AI/devkit gọi qua `window.J2MEBridge` như `page_eval` của môi trường editor này.

## 5. Mô hình bảo mật tóm tắt

- Relay chỉ lưu `sha256(pass)` theo room, so sánh hằng số thời gian; sai mật khẩu → 403 và
  khóa IP tạm thời sau nhiều lần sai.
- Điện thoại từ chối mọi lệnh nếu chưa có/không đúng mật khẩu hợp lệ trong `bridge.json`.
- Bridge trên điện thoại: không shell/exec, file chỉ trong `emulatorDir`, ghi chỉ vào
  whitelist thư mục dữ liệu, không ghi đè `converted.dex` của game đang chạy.
- Ai có mật khẩu = điều khiển được game của bạn (chụp màn hình, sửa file dữ liệu). Coi mật
  khẩu như chìa khóa nhà: không đăng công khai, đổi ngay khi lỡ lộ. Đổi mật khẩu = sửa cả
  `bridge.json`, env `BRIDGE_PASS` của relay (nếu dùng) và ô nhập trên Console.
