# Quy hoạch nâng cấp v0.2.0

## 0. Mục tiêu và quyết định đã chốt

1. **Push token** lưu tại `family_directory`, ứng dụng Android cập nhật qua API. Khi có cuộc gọi, `voip_server` hỏi `family_directory` token của máy đích rồi gửi Push.
2. **Presence:** 4 trạng thái `busy`, `online`, `push_ready`, `offline`. `voip_server` xuất trạng thái đăng ký và `DEVICE_STATE`; `family_directory` kết hợp với nhịp tim của ứng dụng và Push token.
3. **Android** có đúng 3 tab dưới: Gia đình, Bàn phím số, Lịch sử. Chat và Cài đặt lên Top App Bar.

### Phiên bản

"v0.2.0" là tên đợt phát hành. `family_directory` hiện đã là `0.2.0` nên phải tăng tiếp.

| Phân hệ | Hiện tại | Đích |
|---|---|---|
| `voip_server` | 0.1.0-alpha.18 | 0.2.0 |
| `family_directory` | 0.2.0 | 0.3.0 |
| Android | 0.1.0-alpha.27 (27) | 0.2.0 (28) |

## 1. Hiện trạng ảnh hưởng đến thiết kế

| # | Hiện trạng trong mã | Hệ quả |
|---|---|---|
| H1 | `render()` quyết định máy nào dùng push **lúc khởi động** (`push_route`) | Token động thì dialplan phải quyết định **lúc gọi** |
| H2 | Cổng 8100 được đưa ra Internet qua Cloudflare Tunnel (`family_directory/DOCS.md`) | API nội bộ **không được** đặt trên 8100 |
| H3 | API 8100 giới hạn thân yêu cầu 1024 byte; token FCM cho phép tới 4096 ký tự | Phải nâng giới hạn (8 KB) |
| H4 | `voip_server` dùng `host_network`, `family_directory` ở mạng Supervisor | Đường gọi giữa hai add-on phải kiểm chứng trên HAOS thật |
| H5 | Ứng dụng chỉ đăng ký SIP khi có cuộc gọi (`AnswerActivity`, `SipIndicator`) | Điện thoại thường là `push_ready`, hiếm khi `online` |
| H6 | `WakeService` chưa xử lý `onNewToken` | FCM đổi token thì mất cuộc gọi mà không ai biết |
| H7 | Core SIP nằm trong `AnswerActivity` | Muốn giữ cuộc gọi bền khi chạy nền phải chuyển vào service |
| H8 | `cdr.conf` tắt; các module CDR bị `noload` | Lịch sử cuộc gọi phía máy chủ phải bật mới |
| H9 | Máy lẻ cấu hình trong tùy chọn add-on (`/data/options.json`) | Web quản trị phải ghi qua Supervisor API, không sửa tệp trực tiếp |
| H10 | `test-startup.sh` bấm nhãn "Chat", "Danh bạ" và ghi thẳng vào SQLite | Đổi giao diện phải cập nhật script cùng lúc |

## 2. Kiến trúc đích

```
Android ──HTTPS 8100 (mã máy lẻ)──▶ family_directory ──8200 (mã nội bộ)──▶ voip_server
   ▲                                       ▲                                   │
   │                                       └──────8101 (mã nội bộ)─────────────┘
   └──────────────── FCM ◀──────────── push.py ───── SIP/TLS + SRTP ───────────▶ Android
```

| Cổng | Dịch vụ | Ai được gọi | Công bố ra host |
|---|---|---|---|
| 8099 | Web danh bạ | Ingress | Không |
| 8100 | API thiết bị | Android (LAN, Tunnel) | Có |
| 8101 | API nội bộ danh bạ | `voip_server` | **Không** |
| 8098 | Web quản trị tổng đài | Ingress | Không |
| 8200 | API nội bộ tổng đài | `family_directory`; chỉ bind giao diện mạng Supervisor | Không |

## 3. Hợp đồng API (phiên bản 1)

Quy ước chung:

- JSON UTF-8. Thời gian là mili giây Unix. Số máy lẻ là chuỗi `[1-9][0-9]{2,5}`.
- Lỗi của các endpoint mới: `{"error": {"code": "invalid_token", "message": "Mã không hợp lệ."}}`.
- Bên nhận bỏ qua trường lạ. Thêm trường không đổi phiên bản; đổi nghĩa hoặc xóa trường thì dùng `/v2`.
- API nội bộ: `Authorization: Bearer <internal_secret>`, so sánh bằng `hmac.compare_digest`. `internal_secret` là tùy chọn mới ở **cả hai** add-on, tối thiểu 32 ký tự. Để trống thì tắt tính năng liên thông.
- API thiết bị: `Authorization: Bearer <mã máy lẻ>` và `X-Family-Extension: <số>` cho mọi endpoint mới; không khớp thì 403.
- Không ghi token hay mã bí mật ra log.

### 3.1. Android → `family_directory` (8100)

`PUT /v1/device/push-token`

```json
{"push_token": "fcm-token", "platform": "android", "app_version": "0.2.0", "version_code": 28}
```

Trả `200`:

```json
{"version": 1, "number": "101", "updated_at": 1798000000000}
```

- `push_token` khớp `[A-Za-z0-9_:-]{20,4096}`.
- Một token chỉ thuộc một máy lẻ: đăng ký cho máy mới thì gỡ khỏi máy cũ.
- Lỗi: 400, 401, 403, 413, 429 (quá 10 lần/phút cho một máy lẻ).

`DELETE /v1/device/push-token` → `204`. Gọi trước khi đổi máy lẻ hoặc đăng xuất.

`GET /v1/presence` (JSON không khoảng trắng)

```json
{"version":1,"account":"101","max_age_seconds":15,"statuses":{"102":"online","103":"push_ready","104":"offline"}}
```

Trường `"stale":true` chỉ xuất hiện khi không lấy được trạng thái từ tổng đài. Thân trả lời dưới 500 byte với tối đa 19–22 liên hệ (tùy độ dài số).

| Điều kiện (xét theo thứ tự) | `status` | Đèn |
|---|---|---|
| `device_state` là `inuse` hoặc `ringing` | `busy` | đỏ, "Đang bận" |
| Đang đăng ký SIP, hoặc nhịp tim `foreground` trong 75 giây | `online` | xanh lá, "Đang hoạt động" |
| Có Push token và nhịp tim bất kỳ trong 45 phút | `push_ready` | xanh lá, "Sẵn sàng nhận cuộc gọi" |
| Còn lại | `offline` | xám, "Không khả dụng" |

- Chỉ trả các liên hệ mà máy đang gọi API được thấy (cùng quy tắc nhóm với `/v1/directory`).
- `max_age_seconds` là 15; cache trạng thái từ tổng đài vẫn là 5 giây.
- Không lấy được trạng thái từ tổng đài: vẫn trả 200, `"stale":true`, tính như không máy nào đăng ký hay bận.
- Điện thoại đang ngủ bị mất mạng chỉ chuyển sang `offline` sau tối đa 45 phút, vì Android chỉ cho chạy nền định kỳ 15 phút và có thể hoãn thêm.

`POST /v1/device/heartbeat` → `204`

```json
{"app_state": "foreground"}
```

`app_state` là `foreground` hoặc `background`. Ứng dụng gửi `foreground` mỗi 30 giây khi đang mở, gửi `background` một lần khi rời ứng dụng và định kỳ 15 phút bằng WorkManager (chỉ khi có mạng).

`GET /v1/directory` giữ nguyên cấu trúc để alpha.27 tiếp tục chạy. `GET /v1/avatar/<digest>` trả JPEG tối đa 160x160 (chất lượng 75), `ETag: "<digest>"`, `Cache-Control: private, max-age=31536000, immutable`, hỗ trợ 304. Presence tách riêng để không làm mất ETag của danh bạ.

### 3.2. `voip_server` → `family_directory` (8101)

`GET /internal/v1/push-targets/{number}`

```json
{"version": 1, "number": "102", "push_token": "fcm-token", "managed": true, "updated_at": 1798000000000}
```

`managed` là `true` khi ứng dụng đã từng đăng ký token cho máy lẻ này (vẫn `true` sau khi token bị xóa).

Chưa có token: `200` với `"push_token": null, "updated_at": null`. Không có thành viên: `404`.

`POST /internal/v1/push-targets/{number}/invalidate` khi FCM trả `UNREGISTERED`:

```json
{"token_sha256": "hex 64 ký tự"}
```

Trả `204`. Chỉ xóa nếu mã băm khớp token hiện tại, để không xóa nhầm token vừa đăng ký.

### 3.3. `family_directory` → `voip_server` (8200)

`GET /internal/v1/registrations`

```json
{
  "version": 1,
  "generated_at": 1798000000000,
  "registrations": [
    {"number": "101", "registered": true, "device_state": "inuse"},
    {"number": "102", "registered": false, "device_state": "unavailable"}
  ]
}
```

`device_state` lấy từ `DEVICE_STATE` của Asterisk (hint), là một trong `idle`, `inuse`, `ringing`, `unavailable`. Cuộc gọi đang chờ đánh thức máy nhận cũng phải tính là `ringing` cho cả hai máy (dùng trạng thái `Custom:` đặt khi giữ đường và gỡ khi nhả).

`GET /internal/v1/health` → `{"version": 1, "asterisk": "up"}`.

### 3.4. Cách `voip_server` chọn token

1. Gọi 3.2, thời gian chờ 800 ms. Có token thì dùng và lưu cache `/data/push-cache.json` (quyền 0600).
2. API không trả lời: dùng cache.
3. Danh bạ trả token `null` với `managed: true`: xóa cache, không push, không dùng fallback.
4. Danh bạ trả `managed: false` hoặc 404, hoặc không trả lời và không có cache: dùng `extensions[].push_token` (fallback tối thiểu, bỏ ở v0.3).
5. Không có gì: gọi SIP trực tiếp, không push.

Cấu hình thừa `push_extension` và `push_device_token` bị **xóa** ngay ở v0.2.0. Người còn dùng hai tùy chọn này phải cập nhật ứng dụng Android và đồng bộ danh bạ, hoặc chuyển token sang `extensions[].push_token`; ghi rõ trong `CHANGELOG.md`.

Danh bạ hỏng không được làm hỏng cuộc gọi nội bộ.

### 3.5. FCM và SIP: giữ nguyên

Khóa FCM (`event`, `extension`, `call`, `caller`, `deadline`, `id`, `sender`, `body`), header `X-VoIP-Call` và các dòng log `VoIP Timing` / `VoIP Push` không đổi.

## 4. Các Phase

Ký hiệu: **CA** = `core-asterisk`, **DS** = `directory-sync`, **AC** = `android-client`, **OR** = Orchestrator.

```
P0 ──▶ P1 (DS) ─┐
   └─▶ P2 (CA) ─┴─▶ P3 (AC) ──▶ P5 (AC) ──┐
P4 (AC, giao diện) ─────────────┘           ├──▶ P7
P6 (CA, web quản trị) ──────────────────────┘
```

### Phase 0: Kiểm chứng và nền móng

| ID | Ai | Việc | Đạt khi |
|---|---|---|---|
| 0.1 | CA | Kiểm chứng trên HAOS: `voip_server` gọi được 8101 bằng địa chỉ nào (hostname add-on hay IP); 8200 bind được vào địa chỉ mạng Supervisor (dự kiến `172.30.32.1`) và không thấy từ LAN | Có địa chỉ mặc định cho `directory_url`, `voip_url` |
| 0.2 | CA | Kiểm chứng: đọc đăng ký bằng `asterisk -rx`; module CDR nào có trong gói Alpine; Ingress với `host_network`; ghi tùy chọn qua Supervisor API | Ghi kết luận cho P2, P6 |
| 0.3 | CA | Sửa `tests/tests/test_call_timeline.py` (chuyển lên `tests/`, đúng đường dẫn `tools/`) | CI chạy được bài này |
| 0.4 | DS | Đo RAM hiện tại của add-on danh bạ | Có số nền để so sánh |
| 0.5 | OR | Người dùng kiểm tra giúp phần cần thiết bị HAOS thật; chốt hợp đồng mục 3 | Hợp đồng được duyệt |

0.1 và 0.2 cần HAOS thật. Không tự coi là đạt nếu chỉ thử trên Docker. Nếu 0.1 không đạt, quay lại người dùng trước khi làm P2 (phương án dự phòng: danh bạ đẩy token sang tổng đài qua 8200).

### Phase 1: API danh bạ (DS)

| ID | Việc |
|---|---|
| 1.1 | Bảng `devices(number PK → contacts ON DELETE CASCADE, push_token UNIQUE, app_version, version_code, updated_at, app_state, last_seen)`; nâng cấp giữ dữ liệu cũ |
| 1.2 | `PUT` / `DELETE /v1/device/push-token`, `POST /v1/device/heartbeat`; nâng giới hạn thân yêu cầu lên 8 KB; giới hạn tần suất |
| 1.3 | Cổng 8101 (ứng dụng Flask riêng): push-targets và invalidate |
| 1.4 | `GET /v1/presence`; cache trạng thái từ 8200 trong 5 giây, chờ tối đa 1 giây |
| 1.5 | Tùy chọn `internal_secret`, `voip_url` trong `config.yaml`; đổi mã máy lẻ thì xóa push token của máy đó |
| 1.6 | Web danh bạ hiển thị máy nào đã đăng ký push (không hiện token) |
| 1.7 | Kiểm thử trong `test_server.py`; phiên bản 0.3.0; cập nhật `DOCS.md` |

**Đạt khi:** bài cũ vẫn qua; 8100 trả 404 cho mọi đường dẫn `/internal/`; token không xuất hiện trong log; RAM tăng không quá 10 MB so với 0.4.

### Phase 2: Push động và presence trên tổng đài (CA)

| ID | Việc |
|---|---|
| 2.1 | Module chọn token theo mục 3.4; `push.py` dùng cho cả cuộc gọi, hủy, gọi nhỡ, chat |
| 2.2 | Dialplan đồng nhất cho mọi máy lẻ: AGI trả `VOIP_PUSH_TARGET`; `0` thì `Dial` thẳng, `1` thì đi luồng chờ đăng ký mới. Luôn sinh `voip-push-header` |
| 2.3 | Khi FCM trả `UNREGISTERED`: gọi invalidate và xóa cache |
| 2.4 | API 8200 (registrations kèm `device_state`, health), hint và trạng thái `Custom:` cho bận, chạy tiến trình riêng do `run.py` khởi động |
| 2.5 | Tùy chọn `internal_secret`, `directory_url`; xóa `push_extension`, `push_device_token` |
| 2.6 | Cập nhật `test_config.py`, `fake_push.py`; thêm bài cho các nhánh của 3.4 và danh bạ giả trong `test-container.sh` |

**Đạt khi:** hai chế độ của `test-container.sh` qua; tắt danh bạ thì máy lẻ SIP thường vẫn gọi nhau được; tra token làm đoạn `B` trong `merge_call_timeline.py` tăng không quá 100 ms (trung vị).

### Phase 3: Android đăng ký token và presence (AC)

| ID | Việc |
|---|---|
| 3.1 | `onNewToken` và đăng ký token sau khi lưu tài khoản hoặc đồng bộ; lỗi mạng thì thử lại |
| 3.2 | `DELETE` token trước khi đổi máy lẻ hoặc mã đồng bộ |
| 3.3 | Lấy `/v1/presence` khi màn hình Gia đình hiển thị, theo `max_age_seconds`; dừng khi ẩn; gửi nhịp tim foreground 30 giây và WorkManager 15 phút |
| 3.4 | Bỏ yêu cầu dán token thủ công khi đã cấu hình đồng bộ danh bạ |
| 3.5 | Máy chủ cũ trả 404: ẩn trạng thái, mọi chức năng khác chạy bình thường |

**Đạt khi:** cài mới chỉ cần nhập tài khoản và mã đồng bộ là nhận được cuộc gọi.

### Phase 4: Giao diện Material 3 (AC)

| ID | Việc |
|---|---|
| 4.1 | Theme Material 3 DayNight, `AppCompatActivity`, gom màu vào tài nguyên, bo góc 16–24dp |
| 4.2 | Bottom Navigation 3 tab; Top App Bar có nút Chat (kèm số chưa đọc nếu làm được) và Cài đặt |
| 4.3 | Gia đình: thẻ lớn gồm avatar, tên, chấm trạng thái, nút gọi; gộp màn hình "Danh bạ" vào đây; giữ chọn bố cục 4/6/8/12 |
| 4.4 | Bàn phím số phím lớn, hiện tên khi số khớp danh bạ |
| 4.5 | Lịch sử phân biệt gọi nhỡ / đi / đến bằng biểu tượng và màu |
| 4.6 | Cập nhật `test-startup.sh` theo giao diện mới |

Đèn trạng thái theo bảng ở mục 3.1: `busy` đỏ, `online` xanh lá, `push_ready` xanh lá, `offline` xám. Luôn kèm chữ. Nút gọi vẫn bấm được khi `offline`. `stale: true` thì làm mờ đèn.

**Đạt khi:** `test-startup.sh` qua ở cả sáng và tối; chữ đạt tương phản 4,5:1; vùng chạm tối thiểu 48dp.

### Phase 5: Cuộc gọi và chạy nền (AC)

| ID | Việc |
|---|---|
| 5.1 | Chuyển Core SIP từ `AnswerActivity` vào foreground service; Activity chỉ hiển thị |
| 5.2 | Màn hình cuộc gọi: avatar lớn, hiệu ứng sóng khi đổ chuông, Tắt mic, Loa ngoài, Giữ máy, Kết thúc màu đỏ, thời gian gọi |
| 5.3 | Chỉ báo mạng (Wi-Fi / 4G/5G) và chất lượng từ thống kê RTP |
| 5.4 | Chuyển Wi-Fi ↔ di động giữa cuộc gọi (chế độ Internet) |
| 5.5 | Hướng dẫn cấp quyền toàn màn hình (Android 14+), tự khởi động và pin (Xiaomi) |

**Đạt khi:** giữ đủ các mốc logcat `CallGiaDinh`; thử trên máy Xiaomi thật khóa màn hình sau 5 phút, 30 phút, 2 giờ, qua đêm; đổi mạng giữa cuộc gọi có tiếng lại trong 10 giây.

### Phase 6: Web quản trị tổng đài (CA)

Phụ thuộc kết quả 0.2.

| ID | Việc |
|---|---|
| 6.1 | Web Ingress (cổng 8098), chỉ nhận từ IP Ingress, có CSRF |
| 6.2 | Danh sách máy lẻ kèm trạng thái đăng ký |
| 6.3 | Thêm / sửa / xóa máy lẻ qua Supervisor API; kiểm tra bằng `render()` trước khi lưu; nạp lại cấu hình không làm rớt cuộc gọi |
| 6.4 | Bật CDR (cả cuộc không trả lời), giới hạn thời gian lưu, trang lịch sử |
| 6.5 | Kiểm thử trong `tests/`; phiên bản 0.2.0 |

**Đạt khi:** mật khẩu SIP không bao giờ hiện lại trên web; truy cập cổng 8098 từ LAN bị từ chối.

### Phase 7: Tích hợp và phát hành

| ID | Ai | Việc |
|---|---|---|
| 7.1 | OR | Thử đầu-cuối trên HAOS và điện thoại thật: đăng ký token → presence → gọi → hủy → gọi nhỡ → chat |
| 7.2 | CA, DS, AC | Sửa lỗi trong phạm vi của mình |
| 7.3 | OR | Đồng bộ `.github/workflows/`, `repository.yaml`, `tools/`, `docs/`, `README.md`, `CHANGELOG.md` (đã được duyệt trước) |

## 5. Phân công tổng hợp

| Subagent | Phạm vi | Việc |
|---|---|---|
| `core-asterisk` | `voip_server/`, `tests/` | 0.1–0.3, Phase 2, Phase 6 |
| `directory-sync` | `family_directory/` | 0.4, Phase 1 |
| `android-client` | `android/` | Phase 3, 4, 5 |

P4 có thể làm song song với P1/P2 (chưa có presence thì ẩn chấm trạng thái).

## 6. Nâng cấp và quay lui

Thứ tự cập nhật: **danh bạ → tổng đài → ứng dụng**.

- Danh bạ 0.3.0 chỉ thêm, nên alpha.27 và tổng đài cũ vẫn chạy.
- Tổng đài 0.2.0 vẫn đọc `push_token` cấu hình thủ công; giữ nguyên trong suốt v0.2.
- Quay lui: để trống `internal_secret` để tắt liên thông, hoặc cài lại phiên bản cũ. Sao lưu add-on danh bạ trước khi nâng cấp.

## 7. Quyết định bổ sung

- Không giữ đăng ký SIP thường trực; "online" khi mở ứng dụng dựa vào nhịp tim để không ảnh hưởng luồng đánh thức (chờ đăng ký mới).
- `family_directory` là nguồn token chính; chỉ còn fallback `extensions[].push_token`.

## 8. Tiến độ

| Phase | Trạng thái |
|---|---|
| 0 | Xong phần làm được trên Docker. **Chưa kiểm chứng trên HAOS** (0.1, 0.2, 0.5) |
| 1 | Xong, `test_server.py` 10/10 |
| 2 | Xong, unittest và hai chế độ `test-container.sh` qua |
| 3, 4 | Xong, build, lint và `test-startup.sh` qua trên giả lập |
| 5 | Đã cài đặt. **Chưa đạt tiêu chí**: chưa thử Xiaomi thật và đổi mạng giữa cuộc gọi |
| 6 | Xong, thử với Supervisor giả. Chưa thử Ingress thật |
| 7 | 7.2, 7.3 xong; đã ghép thật danh bạ ↔ tổng đài trên Docker. **7.1 chờ HAOS và điện thoại thật** |

## 9. Đợt tối ưu cho mạng yếu (thuộc v0.2.0)

Hợp đồng âm thanh: thứ tự `opus`, `g722`, `alaw`, `ulaw`; Opus `useinbandfec=1;usedtx=1;maxaveragebitrate=24000`, mono, ptime 20. Ứng dụng đăng ký SIP ngay khi nhận push, trả 180 và chỉ trả 200 khi bấm Nghe; không thu micro trước đó.

| Việc | Trạng thái |
|---|---|
| Codec, fmtp Opus, jitter buffer, luồng push (CA) | Xong, CI xanh trên amd64 và arm64. Chưa thử HAOS |
| Ảnh 160x160 có cache, presence gọn (DS) | Xong, `test_server.py` 14/14 |
| Opus, khử vọng, kết nối sẵn, chuyển mạng (AC) | Xong, CI xanh trên Android 10/11/15, cài đè trên máy thật. Chưa thử cuộc gọi thật |
| Gộp alpha.29–34, cập nhật OTA, phát hành tự động | Xong. Bản 0.2.0 (1165). Đã thử phát hiện bản mới, chưa thử tải và cài qua OTA |

Giới hạn: ICE chưa bật (`ice_support=no`); tổng đài không tự hạ bitrate Opus khi chuyển thẳng; jitter buffer phía tổng đài không áp dụng cho chân Opus.


## Ghi chú kiểm thử thực tế 23/12

- **Đạt:** cả 3 máy (101, 102, 103) đều hiện đèn xanh và gọi 2 chiều thành công khi kết nối qua cục phát Wi-Fi phụ nằm sau modem.
- **Chưa đạt:** khi bắt Wi-Fi 6 trực tiếp từ modem FPT (dù đã tắt SIP ALG), hoặc dùng 4G/5G và bật chế độ TLS trên cả 2 máy thì vẫn chưa gọi được (báo hết thời gian chờ, tổng đài không có log).
- **Cần làm:** giảm độ trễ 1–2 giây sau khi bấm bắt máy trên 4G/Wi-Fi.

## 10. Xử lý lỗi kiểm thử 23/12

- **Nguyên nhân đã xác minh:** tên miền tổng đài có cả A và AAAA, tổng đài chỉ nghe IPv4. Máy có IPv6 bị treo khi đăng ký (đo được ~18 giây). Máy không có IPv6 chạy bình thường.
- Sửa: app tắt IPv6 cho SIP; chẩn đoán TLS chỉ thử địa chỉ IPv4.
- Đã thêm: app chẩn đoán khi hết thời gian chờ; tổng đài 0.2.1 ghi chế độ mạng khi khởi động.

### Kết quả đo trên 2 thiết bị thật (24/12, bản 1167)

| Máy nhận (đang ở màn hình chính) | Push → đăng ký SIP | Bấm Nghe → nhận âm thanh |
|---|---|---|
| Redmi Note 13 Pro (Wi-Fi có IPv6) | 3,3 giây (bản 1165: 18 giây) | 0,53 giây |
| POCO Pad M1 (Wi-Fi không có IPv6) | 1,3 giây | 0,59 giây |

Gọi được cả hai chiều, RTP đi và về. **Chưa thử:** 4G/5G, máy Samsung, màn hình khóa lâu.
Còn lại: Redmi đăng ký chậm hơn (chưa rõ nguyên nhân); thông báo cuộc gọi đến hiện số máy thay vì tên; cuộc gọi không ai nghe báo "Máy lẻ đang bận".

## Kế hoạch nâng cấp v0.2.3 - Gọi Video

Trạng thái: **đã viết mã và kiểm thử tự động, chưa thử trên thiết bị thật** (24/12). Số 0.2.3 là phiên bản add-on tổng đài.

### Kết quả khảo sát Linphone SDK 5.4.100

`android/app/build.gradle` dùng `org.linphone:linphone-sdk-android:5.4.100`, ABI `arm64-v8a` và `x86_64`. Đã kiểm tra thư viện native arm64 trong APK 0.2.0 (1168):

- VP8 mã hóa và giải mã: có (`libmediastreamer2.so`).
- H.264 và H.265: có, qua MediaCodec của Android nên tùy phần cứng từng máy.
- Camera: có `libmsandroidcamera2.so`; hiển thị: có `AndroidTextureDisplay`.
- Mới xác nhận thành phần có trong thư viện, **chưa chạy thử video**.

Hiện trạng mã trước khi làm: `CallSession.java` đang tắt `setVideoCaptureEnabled` và `setVideoDisplayEnabled`; manifest chưa có quyền `CAMERA`; `run.py` chỉ cho phép codec âm thanh. Ảnh Docker tổng đài đã có `res_format_attr_vp8.so`, `res_format_attr_h264.so` và `format_h264.so`.

### Hợp đồng giữa hai phân hệ

- Cuộc gọi luôn bắt đầu bằng thoại. Nâng cấp video bằng re-INVITE trong cùng cuộc gọi; không đổi payload FCM hay header `X-VoIP-Call`.
- Codec video: ứng dụng chỉ dùng H.264; một luồng video mỗi cuộc. Tổng đài không chuyển mã và có thể chọn codec khác nhau cho hai chân khi được đề nghị cả VP8 lẫn H.264. Đo trên Asterisk thật: chỉ đề nghị H.264 thì hai chân khớp, gói tới đủ cả hai chiều khởi xướng. Trên máy thật VP8 gửi 1400–2100 kbps khi mức đặt là 600, H.264 giữ khoảng 500–630.
- Đường Internet vẫn bắt buộc TLS 5061 và SRTP cho cả video.
- Máy nhận không hỗ trợ video (bản app cũ) thì cuộc gọi giữ nguyên thoại, không rớt.

### Đầu việc `core-asterisk` (`voip_server/`, `tests/`)

- [x] `run.py`: `allow=opus,g722,alaw,ulaw,vp8,h264` và `max_video_streams=1` cho endpoint.
- [x] Kiểm tra dialplan và `JITTERBUFFER(adaptive)` không làm hỏng luồng video.
- [x] `voip_server/config.yaml`: phiên bản `0.2.3`; cập nhật `CHANGELOG.md`.
- [x] Unit test trong `tests/test_config.py`: có `vp8`, `h264`, VP8 đứng trước, có `max_video_streams=1`, codec âm thanh giữ nguyên thứ tự.
- [x] Kiểm thử container: nâng cấp thoại lên video bằng re-INVITE, RTP video đi hai chiều, hạ về thoại; hai lượt `test-container.sh` vẫn đạt.

### Đầu việc `android-client` (`android/`)

- [x] Quyền `CAMERA` trong manifest; xin quyền runtime khi bấm bật camera. Từ chối thì giữ cuộc thoại.
- [x] Thêm quyền `FOREGROUND_SERVICE_CAMERA` và kiểu `camera` cho `ActiveCallService` khi đang bật camera.
- [x] `CallSession`: bật `enableVideoCapture` / `enableVideoDisplay` trên Core; không tự bật camera hay tự gửi video khi cuộc gọi mới bắt đầu.
- [x] Nút **"Bật/Tắt Camera"**: cập nhật `CallParams` và gửi re-INVITE (giống Zalo).
- [x] Xử lý re-INVITE từ máy kia (`UpdatedByRemote`): nhận hình nhưng chỉ gửi hình của mình khi người dùng bấm bật camera.
- [x] Giới hạn 480p (tối đa 720p), khoảng 512–800 kbps.
- [x] Giao diện: video đối phương toàn màn hình (`TextureView`), camera của mình ở góc nhỏ, nút **Bật/Tắt Camera** và **Đổi Camera** trước/sau.
- [x] Khi có video: tắt cảm biến tiệm cận làm tối màn hình, giữ màn hình sáng, mặc định ra loa ngoài nếu không có tai nghe.
- [x] Kiểm thử đơn vị, lint và build.
- [ ] Thử trên thiết bị thật qua Wi-Fi và 4G.

### Tiêu chí đạt và lưu ý

- Gọi thoại vẫn bắt máy nhanh như hiện tại; bật video thấy hình hai chiều; tắt camera trở lại thoại không rớt cuộc.
- Video tốn băng thông hơn thoại nhiều lần và đi qua tổng đài. Mỗi cuộc video dùng gấp đôi cổng RTP, nên giới hạn đồng thời giảm từ khoảng 25 (đã đo với thoại) còn khoảng 12 (ước tính, chưa đo).
- Tổng đài chỉ chuyển tiếp video, không chuyển mã: hai máy phải có chung codec.

### Kết quả đo qua Asterisk thật (hai máy giả lập)

- Hướng `sendonly`, `recvonly`, `sendrecv` và tắt video bằng port 0 đều được chuyển đúng sang máy kia; RTP video 40/40 gói mỗi chiều; thoại hai chiều vẫn chạy sau từng bước.
- Khi máy nhận từ chối `m=video` (port 0), Asterisk vẫn trả cho máy gọi port khác 0 và không gửi re-INVITE sửa lại. Ứng dụng vì vậy không thể khẳng định bên kia có xem được hình.

### Thử trên thiết bị thật, bản 1170 (24/12)

- Máy bảng gửi hình và đổi camera trước/sau được; cuộc thoại không rớt.
- Lỗi: máy chỉ nhận hình vẫn hiện "Tắt camera" và không tắt được. `Call.isCameraEnabled()` của Linphone mặc định là bật nên không dùng để biết người dùng có bật camera. Đã đổi sang ý muốn của người dùng (`wantCamera`), đồng thời tắt capture của Core khi chưa bấm bật. Camera máy nhận không bị mở trong lần thử này.
- [ ] Thử lại bản sửa; đọc log `VIDEO_STATE` để xác nhận hình tới máy kia.

### Sửa lỗi báo bận sai (kèm trong v0.2.3)

- Nguyên nhân (suy ra từ lịch sử hai phía, chưa bắt được gói tin): một máy kết thúc cuộc gọi nhưng BYE không tới tổng đài, cuộc gọi phía tổng đài treo hơn 20 phút và giữ khóa `voip-line`, nên cuộc gọi sau bị trả 486.
- [x] Tổng đài: `rtp_timeout=60`, `rtp_timeout_hold=600`; log `VoIP Busy` nêu khóa đang bị giữ; kiểm thử `VOIP_TEST_STALE=1`.
- [x] Ứng dụng: giữ Core tới khi cuộc gọi `Released` (tối đa 10 giây), log `BYE_CONFIRMED` / `BYE_UNCONFIRMED`. `End` không phải là xác nhận vì Linphone đặt ngay khi gửi BYE.
- [ ] Đọc log trên máy thật để biết mã SIP khi BYE thành công và khi TLS đã đứt.

### Chất lượng hình tự điều chỉnh (sau bản 1171)

Hợp đồng giữa hai máy: SIP MESSAGE **trong hội thoại** của cuộc gọi, `Content-Type: application/vnd.callgiadinh.video+json`, thân `{"v":1,"max_kbps":<100–4000>,"max_height":<180–1080>}`, nghĩa là "tôi chỉ muốn nhận tối đa chừng này". Máy nhận tự quyết định, không phụ thuộc ai là người gọi; hai chiều độc lập. Không có tin hoặc app cũ thì giữ 480p.

- Mức: 320x240/200 kbps, 640x480/600 kbps (di động 400), 1280x720/1800 kbps. 720p chỉ khi cả hai đầu dùng Wi-Fi/Ethernet không tính phí.
- Đo trên Asterisk 22 thật: tin đi nguyên vẹn hai chiều, không cần đổi cấu hình; gửi ngoài hội thoại bị từ chối 415 nên không thành tin chat (`tests/sip_lan.py`).
- Đo trên máy giả lập: tổng đài không chuyển RTCP phản hồi (REMB, TMMBR, NACK) giữa hai máy, nên máy gửi không tự biết hình tới nơi ra sao. Đính chính 25/12: PLI và FIR **có** được chuyển thành FIR; lần đo đầu gửi RTCP trần, thiếu RR đứng đầu nên bị Asterisk bỏ.
- Linphone chỉ đọc kích thước, khung hình và bitrate khi luồng khởi động, nên đổi mức giữa cuộc gọi cần hai re-INVITE (`recvonly` rồi trở lại gửi).
- Linphone tự từ chối 415 mọi Content-Type chưa khai báo, nên Core của cuộc gọi phải gọi `addContentTypeSupport` (thiếu ở bản 1172).
- Gốc lỗi đen hình khi chỉ một máy gửi (các bản 1172 đến 1174): máy chỉ nhận ở sau NAT không gửi RTP video, chỉ gửi STUN; Asterisk chỉ học địa chỉ từ RTP nên gửi hình tới IP nội bộ trong SDP. Hai máy cùng gửi thì có hình. Sửa ở tổng đài, không sửa được bằng cách đổi codec.
- Tổng đài 0.2.4 sửa gốc trên bằng `voip_server/patches/res_rtp_stun_nat.patch`. Đo trong container: máy nhận quảng bá IP không tới được nhận 0/40 gói khi chưa vá, 40/40 khi đã vá, kể cả sau khi bật rồi tắt camera. CI đạt trên amd64 và arm64. Chưa phủ: NAT kèm SRTP trong kiểm thử tự động.
- Sập SIGSEGV ở bản 1175 (Redmi đang gửi hình, máy kia bật camera): mỗi lần gọi `getRemoteParams()`, Linphone 5.4.100 giải phóng đối tượng đã trả ở lần trước, còn mã giữ đối tượng cũ. Nay chỉ đọc qua ảnh chụp `RemoteVideo`; `RemoteVideoTest` chặn mẫu lỗi này.

### Đóng đợt gọi video (25/12/2026)

Người dùng xác nhận đạt với tổng đài 0.2.4 và ứng dụng 1176. Máy chỉ xem hình sau NAT nhận 720p trên máy thật. Việc còn mở và cách xử lý lỗi nằm trong `docs/bao-tri.md`; các ô chưa đánh dấu ở trên là chưa kiểm chứng, không phải đang làm.

## Tạm dừng 2026-12-25: tổng đài 0.2.5, mất tiếng khi chuyển Wi-Fi → 4G

Đo trên máy thật với ứng dụng 1177: 4G → Wi-Fi đạt, hình không đứng, camera không tự tắt, upload 4G giảm từ khoảng 1200 xuống 210–265 kbps. Wi-Fi → 4G thì mất tiếng và hình cả hai chiều, dù REGISTER và re-INVITE thành công và máy vẫn gửi RTP ra mạng di động.

- Nguyên nhân theo mã nguồn: Linphone giữ `mediaLocalIp` cũ nên SDP không đổi; `ast_rtp_remote_address_set()` thấy địa chỉ không đổi nên strict RTP ở lại CLOSED và bỏ gói từ IP mới.
- Hướng sửa: cho học lại nguồn khi không có RTP hợp lệ từ 2 giây, giữ strict RTP và SRTP. Sửa trong `voip_server/patches/res_rtp_stun_nat.patch`.
- Đang dở, **chưa commit, chưa rà**: bản vá, `tests/sip_lan.py`, phiên bản 0.2.5. Kiểm thử thoại báo phục hồi 0,10 giây và chặn được nguồn giả; kiểm thử video còn hỏng vì SIP timeout ở re-INVITE đổi nguồn (re-INVITE có SDP không đổi được tổng đài tự trả lời, không tới máy B).
- Đã xong, **chưa commit**: `voip_server/fetch-verified.sh`, Dockerfile và `test_config.py` (tải mã nguồn tự thử lại khi GitHub trả 503; CI ARM đã hỏng hai lần vì lỗi này).

**Cập nhật 25/12 tối:** kiểm thử đổi nguồn thoại và video đều đạt (phục hồi 0,10 giây); bỏ khối học lại thì kiểm thử thoại hỏng đúng chỗ. Lỗi SIP timeout cũ không tái hiện. Hai lần thiếu gói ngẫu nhiên được đo lặp lại: 42/42 lượt video và 28/28 lượt thoại đạt. Còn lại: thử trên máy thật.

**Tổng đài 0.2.6:** giới hạn một FIR mỗi giây cho mỗi luồng; kiểm thử khung khóa nay có khẳng định (INFO, PLI, FIR, dồn dập). Người dùng sẽ cập nhật add-on thẳng lên 0.2.6.

Kế hoạch lúc tạm dừng: sửa kiểm thử video, chạy lại kiểm thử NAT STUN, unittest, `test-container.sh` (mặc định, PUSH, STALE), rà diff, commit và đẩy. Sau khi người dùng cập nhật add-on thì thử lại Wi-Fi → 4G trên máy thật.
