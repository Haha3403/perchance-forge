# J2ME Bridge Relay — API cho trang/phiên Perchance

Trạm relay chạy trên Cloudflare (code: `cloudflare/worker.js`, deploy tự động bằng
GitHub Actions — xem `.github/workflows/deploy-relay.yml`). Giao thức y hệt relay Node cũ
(`relay.mjs`) để app và trang Perchance cũ dùng chung không phải sửa.

**Hướng dẫn máy-đọc được:** mở `GET /help` trên trạm là được JSON đầy đủ các endpoint
và lệnh — không cần dò lệnh.

## Cách nối
1. Điện thoại trong lúc app chạy tự khóa 1 phòng ở heartbeat đầu tiên: `POST /heartbeat`
   với `{room, pass}` (pass ≥ 8 ký tự). Relay chỉ lưu sha256(pass).
2. Mọi request sau kèm pass: header `X-Bridge-Pass` (ưu tiên), hoặc `body.pass`, hoặc `?pass=`.
   Sai pass → 403; phòng chưa khóa → 409.
3. Mã cặp nối dạng: `J2MEBRIDGE1|<relayUrl>|<room>|<pass>`
   (trang web đọc từ `?code=...` trên URL hoặc ô dán mã; **không nhét pass vào code trang**).

## Các đầu mối (endpoint)
| Đầu mối | Việc |
|---|---|
| `POST /heartbeat` | body `{room, pass, info}` → `{ok:true}`; lần đầu khóa phòng |
| `GET /poll?room=&wait=25` | điện thoại long-poll (tối đa 30s) → `{cmd}` hoặc `{cmd:null}` |
| `POST /cmd` | trang gửi lệnh: body `{room, cmd:{id?, type, ...}}` → `{id}` |
| `POST /result` | điện thoại trả kết quả: body `{room, id, ok, result?, error?}` → `{ok:true}` |
| `GET /result?room=&id=` | trang lấy kết quả → `{pending}` hoặc `{pending:false, ok, result, error}` |
| `GET /status?room=` | → `{online, lastSeen, info, pendingCmds}` |
| `GET /help` | JSON hướng dẫn giao thức + lệnh |

## Lệnh điều khiển game (trường `cmd.type`)
| Lệnh | Trường cần | Kết quả chính |
|---|---|---|
| `ping` / `status` | — | `{emuDir, running, runningGame, games[], sdk}` |
| `screenshot` | `quality` tùy chọn 10–95 | `{mime, dataBase64, dataUrl}` — hiện `dataUrl` thẳng làm ảnh |
| `tap` | `x`, `y` (tỉ lệ 0–1 hoặc pixel) | `{tapped:true}` |
| `swipe` | `x1,y1,x2,y2`, `durationMs` tùy chọn | `{swiped:true}` |
| `key` | `key`: UP/DOWN/LEFT/RIGHT/OK/SELECT/FIRE/ENTER/BACK/MENU/VOL_UP/VOL_DOWN/CLEAR/DEL/SOFT_LEFT/SOFT_RIGHT hoặc 0–9, `*`, `#` | `{key, keycode}` |
| `list` | `path` tùy chọn | `{path, entries:[{name,dir,size,modified}]}` |
| `read` | `path`, `encoding` text/base64 | `{path,size,encoding,content}` |
| `write` | `path`, `content`, `encoding` | `{path,size}` — chỉ thư mục whitelist; dex của game đang chạy bị khóa |
| `delete` | `path` | `{path,deleted}` — chỉ thư mục whitelist |
| `launch` | `game` (tên thư mục trong `converted/`) | `{launched}` |
| `stop` | — | `{stopped:true}` |
| `term` / `terminal` | `cmd` (lệnh shell trong workspace, ví dụ `"ls"`); `full: true` để chạy bằng bash của Termux userland (`apt install python`, `python3`, `curl`, `git`…) | `{ok, cmd, cwd, stdout, stderr, exitCode, truncated}` — mặc định CWD = thư mục emulator, tối đa 15 s / 64 KiB, chặn `su`/`pm`/`am`; `full: true` cần bootstrap đã cài (mở nút `TERM` trong app lần đầu) |
