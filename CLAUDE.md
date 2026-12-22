# CLAUDE.md

Tệp này hướng dẫn Claude Code (claude.ai/code) khi làm việc với mã nguồn trong kho này.

Hệ thống liên lạc gia đình trên Home Assistant OS: add-on Asterisk, add-on danh bạ và ứng dụng Android "Call Gia đình".

## Luật điều phối chung

### Ngôn ngữ

Toàn bộ phản hồi, kế hoạch và chú thích (comment) trong mã phải dùng **tiếng Việt**. Văn bản hiển thị cho người dùng (giao diện, thông báo lỗi, tài liệu, tùy chọn add-on) cũng là tiếng Việt.

### Vai trò của Agent chính (Orchestrator)

Mục này chỉ áp dụng cho Agent chính, không áp dụng cho subagent.

- Chỉ điều phối, lập kế hoạch, kiểm tra tính tương thích API/SIP giữa các phân hệ và cập nhật tiến độ.
- Không tự sửa mã chi tiết thay phần việc của subagent. Giao việc theo bảng dưới.
- Chỉ đọc báo cáo tóm tắt của subagent để tiết kiệm context window.
- Chốt hợp đồng giữa các phân hệ (xem bên dưới) **trước** khi giao việc, và ghi rõ hợp đồng đó trong yêu cầu giao cho từng subagent.

| Subagent | Phạm vi |
|---|---|
| `core-asterisk` | `voip_server/`, `tests/` |
| `directory-sync` | `family_directory/` |
| `android-client` | `android/` |

Orchestrator được toàn quyền tự cập nhật `tools/`, `docs/`, `.github/` và `repository.yaml` bất cứ khi nào cần để đồng bộ với mã nguồn, không hỏi lại người dùng; `README.md` và `CHANGELOG.md` được cập nhật theo việc 7.3. Các chi tiết kỹ thuật nhỏ thì tự quyết định và làm đến kết quả cuối cùng.

### Quy tắc bảo mật

**Không mở cổng SIP 5060 hay RTP thuần ra WAN khi chưa bật TLS/SRTP.** Truy cập từ Internet chỉ được dùng SIP TLS 5061 với SRTP bắt buộc.

## Lệnh thường dùng

```bash
# Unittest của tổng đài và tools/ (Linux/WSL: push.py cần fcntl)
python3 -m unittest discover -s tests
python -m unittest discover -s tests -p test_config.py      # phần này chạy được trên Windows
python -m unittest tests.test_config.ConfigurationTest.test_exact_internal_extensions_and_lan_acl

# Kiểm thử SIP/RTP đầu-cuối với Asterisk thật (Docker, bash)
docker build -t voip-server-test voip_server
bash tests/test-container.sh
VOIP_TEST_PUSH=1 bash tests/test-container.sh    # đánh thức qua push, chat, hủy và gọi nhỡ

# Kiểm thử add-on danh bạ (chạy trong image của nó)
docker build -t voip-directory-test family_directory
docker run --rm --entrypoint python3 -v "$PWD/family_directory/test_server.py:/app/test_server.py:ro" voip-directory-test /app/test_server.py

# Android (JDK 17, Gradle 8.11.1, SDK 35; không có Gradle wrapper)
gradle -p android :app:assembleDebug
bash android/test-startup.sh    # kiểm thử giao diện trên emulator/thiết bị, sau khi build

# Đối chiếu log máy chủ với logcat hai máy để đo độ trễ thiết lập cuộc gọi
python3 tools/merge_call_timeline.py --server asterisk.log --caller caller.log --callee callee.log
```

Muốn push hoạt động trong APK thì phải đặt `VOIP_FIREBASE_API_KEY` khi build.

## Kiến trúc

### `voip_server/`: add-on Asterisk

- `run.py` đọc `/data/options.json`; `render()` sinh toàn bộ tệp cấu hình Asterisk vào `/run/voip-server` rồi exec Asterisk. Không có tệp `.conf` tĩnh: đổi PJSIP hay dialplan thì sửa `render()` / `push_route()`.
- `push.py` được cài thành `/push.py`, dialplan gọi nó như một AGI (cuộc gọi đến, `cancel`, `missed`, `chat`). Nó gọi FCM và import `configured_push_tokens` từ `run.py`. Việc gửi chậm được tách sang tiến trình con để không chặn dialplan. Google auth chỉ được import khi cache token hết hạn, để thiết lập cuộc gọi nhanh (`test_push_cache.py` bảo vệ điều này).
- `targets.py` chọn Push token (danh bạ → cache → `extensions[].push_token`); `services.py` là API 8200 (đăng ký và `DEVICE_STATE`); `admin.py` là web Ingress 8098. Đổi các phần này phải giữ hợp đồng trong `PLAN-V0.2.md` mục 3.
- `tests/fake_push.py` thay `/push.py` trong kiểm thử container, nên đổi tham số AGI thì phải sửa cả hai.

Luồng gọi: dialplan giữ cả hai đường (khóa `voip-claim`, dùng để báo bận) → AGI tra token → không có token thì `Dial` thẳng; có token thì gửi FCM ưu tiên cao, chờ contact SIP **mới** đăng ký, rồi `Dial` kèm header `X-VoIP-Call` → ứng dụng chỉ trả lời INVITE có header khớp mã trong push. Khi không bật liên thông và máy không có token dự phòng, dialplan gọi thẳng, không qua AGI.

Hai chế độ mạng, chọn bằng `internet_host`: để trống là SIP/UDP 5060 với ACL chỉ cho LAN; có giá trị là TLS 5061, bắt buộc SRTP, mật khẩu chặt hơn, chứng chỉ lấy từ `/ssl` (xem `docs/internet.md`). Cả hai dùng RTP UDP 10000–10100.

Chat văn bản: SIP MESSAGE → context `family-chat-N` riêng cho từng máy lẻ → AGI → FCM data message.

### `family_directory/`: add-on danh bạ

Một tệp Flask phục vụ ba ứng dụng tách biệt: giao diện quản trị 8099 (chỉ IP Ingress, có CSRF), API thiết bị 8100 (bearer token riêng từng máy lẻ; lộ ra Internet nên không bao giờ đặt đường `/internal/` ở đây) và API nội bộ 8101 cho tổng đài (`internal_secret`, không khai báo trong `ports`). Dữ liệu là SQLite trong `/data`. Hiển thị theo nhóm chung; nhóm id 1 (`Admin`) thấy tất cả. Số máy lẻ khớp thủ công với add-on VoIP.

### `android/`: ứng dụng Java (Android 12+)

- `WakeService` nhận FCM data message (`incoming_call`, `cancel_call`, `chat_message`, `busy_missed`) → thông báo `CallAlerts` → `AnswerActivity` (chỉ hiển thị). Core Linphone và cuộc gọi nằm trong `CallSession`, do foreground service `ActiveCallService` giữ.
- `DeviceSync` / `DeviceWorker` đăng ký Push token, gửi nhịp tim và lấy presence.
- `MainActivity` có 3 tab; Chat và Cài đặt trên thanh trên. `PhoneBook` là kho SQLite cục bộ; `DirectorySync` kéo danh bạ.

## Hợp đồng giữa các phân hệ

- Khóa trong payload FCM do `push.py` tạo và `WakeService` đọc.
- `tools/merge_call_timeline.py` phân tích các dòng `VoIP Timing` / `VoIP Push` trong dialplan và tên sự kiện logcat `CallGiaDinh` của ứng dụng. `test-container.sh` cũng grep các mốc này.
- `android/test-startup.sh` tìm phần tử giao diện theo nhãn tiếng Việt và ghi thẳng vào bảng SQLite của ứng dụng, nên đổi nhãn hoặc schema có thể làm hỏng CI.
- Quy hoạch v0.2.0 và hợp đồng JSON API nằm trong `PLAN-V0.2.md`; cập nhật tiến độ tại đó.
- **Presence** có bốn trạng thái `busy` (đỏ), `online` (xanh lá), `push_ready` (xanh dương), `offline` (xám): `voip_server` cung cấp đăng ký và `DEVICE_STATE`, `family_directory` tổng hợp cùng nhịp tim của ứng dụng. Không coi "chưa đăng ký" là "không gọi được".
- **Cấu hình token:** `family_directory` là nguồn chính; chỉ giữ fallback `extensions[].push_token`; `push_extension` / `push_device_token` bị bỏ ở v0.2.0.

## Phát hành

- Mỗi phân hệ đánh phiên bản riêng: `voip_server/config.yaml`, `family_directory/config.yaml`, và `versionCode`/`versionName` trong `android/app/build.gradle`. Đây là nguồn chuẩn; phiên bản ghi trong README và `CHANGELOG.md` đã cũ.
- APK build trên `main` được ký lại bằng khóa cố định (`android/sign-apk.sh` kiểm tra fingerprint chứng chỉ); cập nhật đè phụ thuộc vào khóa này.
- Giấy phép: add-on là GPL-2.0-only; phần Android là GPL-3.0-only do dùng Linphone SDK.
