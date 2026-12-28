# Tài liệu bảo trì

Ghi ngày 25/12/2026, khi đóng đợt gọi video; cập nhật ngày 27/12/2026, khi đóng dự án. Đọc tệp này trước khi sửa lỗi. Kiến trúc và lệnh kiểm thử nằm trong [CLAUDE.md](../CLAUDE.md), hợp đồng API và lịch sử quyết định trong [PLAN-V0.2.md](../PLAN-V0.2.md), truy cập từ Internet trong [internet.md](internet.md).

## Phiên bản đang dùng

| Phần | Phiên bản | Ghi chú |
|---|---|---|
| Tổng đài `voip_server` | 0.3.1 | Asterisk 22.9.0 với `res_rtp_asterisk.so` dựng lại từ bản vá |
| Danh bạ `family_directory` | 0.4.0 | Cập nhật cùng tổng đài: bản 0.3.0 chưa biết ghép với tổng đài 0.3.x |
| Ứng dụng Android | 0.3.0 (1197) | Linphone SDK 5.4.100, Android 12 trở lên |

Mọi máy nên cùng dùng 1197 trở lên. Bản 1175 và 1179 có lỗi sập. Bản cũ dùng VP8, bản mới chỉ H.264, nên gọi video lẫn hai loại có thể không có hình.

## Gặp lỗi thì xem ở đâu

| Triệu chứng | Kiểm tra trước | Nơi sửa |
|---|---|---|
| Đen hình khi chỉ một máy bật camera | Tổng đài đúng 0.2.4 chưa; `VIDEO_STATE` ở máy nhận có `rxFps` lớn hơn 0 không | `voip_server/patches/res_rtp_stun_nat.patch` |
| Đen hình cả hai chiều | `codec=` hai máy có cùng H264; hai máy có cùng bản ứng dụng | `CallSession`, `allow=` trong `run.py` |
| Hình mờ hoặc giật | Dòng `VIDEO_QUALITY`: `lossVideo`, `recvCap`, `remoteCap`, `net` | `VideoQuality.java` |
| Ứng dụng tự đóng khi đang gọi | `adb logcat -b crash -d` | Tìm khung `CallSession` trong dấu vết |
| Nghe máy nhưng kẹt "Đang kết nối cuộc gọi…" | `CALL_STATE_IGNORED`, `CALL_STATE_RECOVERED` | `CallRecovery.java`, `CallSession.java` |
| Máy gọi báo "Đang kết nối tới máy kia…" mãi | Log tổng đài: có `FCM_ACCEPTED` nhưng thiếu `REGISTRATION_SEEN` là điện thoại không thức dậy | Cài đặt pin, tự khởi động trên điện thoại đó |
| "Bắt tay TLS thất bại" khi dùng 4G | 4G có ra Internet không: `logcat` có `validation failed`, trình duyệt cũng không mở được trang. Thông báo này dễ gây hiểu nhầm là lỗi chứng chỉ | SIM, gói dữ liệu; câu chữ ở `ConnectionCheck.java` |
| "Không khả dụng" | Quá 45 phút không có nhịp tim, hoặc mất Push token | Mở ứng dụng trên máy đó; `DeviceWorker`, `family_directory` |
| Đứng hình sau khi đổi mạng | `VIDEO_REVIVE`, `VIDEO_REOFFER`, `upKbps` trong `VIDEO_STATE` | `VideoRecovery.java`, `CallSession.tuneVideo()` |
| Hiện "Mất kết nối, đang chờ mạng…" sai lúc | `MEDIA_LOST`, `MEDIA_BACK`; tổng đài gửi gói giữ kết nối mỗi 2 giây nên phải xét tốc độ gói | `MediaFlow.java` |
| Nghe máy được nhưng không có tiếng, khoảng 20 giây sau thì ngắt; log có `lack of audio RTP activity` ở cả hai kênh | IP WAN có đổi sau khi add-on khởi động không (tổng đài dưới 0.3.3 giữ IP cũ tới khi khởi động lại); khởi động lại vẫn mất tiếng thì xem luật NAT UDP 10000–10100 | `dnsmgr.conf` trong `run.py`, `dnsmgr_loop` trong `services.py` |
| Báo bận dù máy rảnh | Log `VoIP Busy` nêu khóa đang bị giữ | `voip-claim` và `rtp_timeout` trong `run.py` |
| Chuông Redmi chỉ kêu một hồi hoặc ra loa trong | `RING_STATE` | `CallSession`, `CallAlerts` |
| Đèn trạng thái mờ ở mọi người | Trang danh bạ, mục "Ghép với tổng đài"; danh bạ trả `stale` khi không hỏi được cổng 8200 của tổng đài | Cập nhật danh bạ lên 0.4.0 trở lên; khởi động lại VoIP Server để ghép lại |
| Tin nhắn đến không làm sáng màn hình | Log `CHAT_ALERT`: `wake=0` có `reason`; `wake=1` rồi `screen_on=0` là hệ thống từ chối. Quyền `TURN_SCREEN_ON` là appop, không tự cấp khi cài: `adb shell cmd appops get vn.vietphuong.voip TURN_SCREEN_ON` | Cài đặt → Quyền ứng dụng trong ứng dụng; `ChatInbox`, `ChatAlertRules` |
| Tin nhắn chậm | Log `CHAT`: `live_sent` là đi thẳng; `live_miss` rồi `sip_sent` là đi qua tổng đài và FCM (máy kia không mở ứng dụng, hoặc danh bạ dưới 0.5.0) | `LiveChannel`, `ChatSender`, `family_directory/live.py` |
| Tin báo "đã gửi" nhưng máy kia không có | Log tổng đài `VoIP chat push failed`; tổng đài dưới 0.3.2 làm mất tin có `)` rồi `:` hoặc dài hơn 767 byte | Cập nhật tổng đài |
| Ảnh, tệp không chuyển được | Chữ trên bong bóng; log `FILE` ở hai máy; danh bạ từ 0.5.0 chưa; hai máy cùng có mạng không | `FileTransferWorker`; hợp đồng [chat-truc-tiep.md](chat-truc-tiep.md) |
| Trang danh bạ báo "Tùy chọn public_url không hợp lệ" hoặc không tạo được mã QR | Tùy chọn `public_url` của add-on Danh bạ phải là `https://tên-miền`, không phải `http://`, không kèm đường dẫn | Sửa tùy chọn rồi khởi động lại add-on |

## Lấy log

```bash
adb devices
adb -s <serial> logcat -d -v time -s CallGiaDinh      # diễn biến cuộc gọi
adb -s <serial> logcat -b crash -d                    # dấu vết khi ứng dụng sập
adb -s <serial> shell dumpsys package vn.vietphuong.voip | grep -m1 versionCode
```

Log tổng đài nằm ở tab Nhật ký của add-on; tìm `VoIP Timing`, `VoIP Push`, `VoIP Busy`, `VoIP Dial`. Ghép log hai phía bằng `tools/merge_call_timeline.py`. Log chứa số máy lẻ và địa chỉ mạng: che lại trước khi gửi ra ngoài.

Trình tự bình thường ở máy nhận: `PUSH_RECEIVED` → `SIP_REGISTERED` → `SIP_INVITE_RECEIVED` → `SIP_ACCEPT_CALLED` → `SIP_CONNECTED` → `BYE_RELEASED`.

## Những điều dễ sai

**Linphone 5.4.100**
- `getRemoteParams()` giải phóng đối tượng đã trả ở lần gọi trước. Chỉ đọc qua `RemoteVideo`; giữ lại đối tượng sẽ làm sập ứng dụng (bản 1175).
- Đối tượng `Call` trong Java không có `equals`: so bằng `CallSession.sameCall()`.
- `Call.isCameraEnabled()` mặc định là bật, không cho biết ý người dùng. Dùng `wantCamera`.
- Kích thước, khung hình và bitrate chỉ được đọc khi luồng khởi động. Đổi mức giữa cuộc gọi: đặt cấu hình mới, đổi `video/main_display_mode` (`Hybrid` ↔ `BlackBars`) rồi gửi một re-INVITE giữ nguyên chiều; SDK thấy kiểu hiển thị đổi thì khởi động lại luồng. Không được thì mới dùng hai re-INVITE. Phải đặt `setUploadBandwidth` trước khi gửi.
- VP8 trên máy thật gửi 1400–2100 kbps dù đặt 600; H.264 giữ đúng mức hơn. Đó là lý do ứng dụng chỉ dùng H.264.
- `getSentFramerate()` giữ giá trị cũ khi bộ mã hóa đã dừng. Muốn biết còn gửi hình không thì xem upload đo được (`VideoRecovery.SendWatch`).
- `update()` trả lỗi ngay khi re-INVITE trước chưa xong, thường gặp sau khi đổi mạng. Chỉ ngắt preview sau khi `update()` được chấp nhận.
- Hai máy cùng đổi mức có thể tạo SDP `inactive` tạm thời; đừng coi đó là bên kia tắt camera.
- Bitrate đặt không giữ được trên 4G: đo 1050–1280 kbps khi đặt 400. Log `VIDEO_PRESET` cho biết preset đang dùng.
- Content-Type lạ bị từ chối 415 nếu chưa gọi `addContentTypeSupport`.
- Trạng thái `End` chưa phải là tắt máy xong; chờ `Released`.

**Asterisk**
- Bản vá RTP gắn chặt với 22.9.0 (SHA-256 của nguồn, bản vá phải khớp hoàn toàn). Khi Alpine đổi phiên bản Asterisk, build **dừng có chủ ý**. Lúc đó cập nhật phiên bản, SHA-256 và bản vá trong `Dockerfile`, rồi chạy `verify_nat_stun` trong `tests/sip_lan.py`.
- Đừng thêm lại `Ringing()` trong `push_route()`: máy gọi sẽ nghe chuông dù máy kia chưa thức dậy.
- Chú thích trong tệp cấu hình sinh ra dùng `;`, không dùng `#`.
- Tổng đài không chuyển RTCP về băng thông (REMB, TMMBR) giữa hai máy, nên chất lượng video dựa vào tin "trần" do máy nhận gửi (PLAN mục "Chất lượng hình tự điều chỉnh").
- Yêu cầu khung khóa thì có đi qua: SIP INFO `picture_fast_update`, PLI và FIR từ một máy đều thành RTCP FIR tới máy kia. Từ 0.2.6 giới hạn một FIR mỗi giây cho mỗi luồng. Gói RTCP gửi khi kiểm thử phải bắt đầu bằng SR hoặc RR, nếu không Asterisk bỏ cả gói.
- Từ 0.2.5, bản vá cho học lại nguồn RTP khi không có RTP hợp lệ trong 2 giây. Bước này chạy trước khi giải mã SRTP, nên lúc một máy im tiếng quá 2 giây, gói giả gửi đúng cổng có thể làm gián đoạn luồng. Chế độ Internet: không nghe được, không chèn được vì có SRTP. Chế độ LAN không mã hóa: thiết bị trong LAN có thể chiếm luồng lúc đó. Chấp nhận có chủ ý; muốn siết thì chuyển bước học lại sau khi giải mã.
- Từ 0.3.3, chế độ Internet bật `dnsmgr` để phân giải lại `internet_host` mỗi 60 giây. Trước đó Asterisk chỉ phân giải lúc nạp transport (sự cố ngày 28/12/2026: ba máy mất tiếng, khởi động lại add-on thì có lại; IP đã đổi là suy luận, chưa xem được log router). DNS lỗi tạm thời thì giữ IP cũ. Riêng `dnsmgr` là chưa đủ: luồng làm mới của Asterisk có thể ngủ khoảng 71 phút khi lần tra đầu trùng lúc khởi động xong (`ast_sched_wait` trả -1; CI trên ARM đã gặp ngừng làm mới), nên `services.py` gọi `dnsmgr refresh` mỗi 60 giây. **Không để hai nhịp cùng chạy** (lỗi của 0.3.3, sửa ở 0.3.4): khi chúng va nhau, log có `Negative time interval -1` và luồng dnsmgr quay liên tục (đo trong Docker: container 9% CPU so với 0,5%). Vì vậy `refreshinterval=0`, và add-on đợi tổng đài chạy được một chu kỳ rồi mới gọi lần đầu. Nếu add-on khởi động khi chưa có DNS, SDP mang địa chỉ `(null)` tới lần phân giải kế tiếp, nên cuộc gọi trong khoảng 60 giây sau khi DNS có lại có thể mất tiếng. Máy có địa chỉ nguồn thuộc `lan_subnet` nhận IP LAN trong SDP, không nhận IP WAN. Kiểm thử: `VOIP_TEST_DNS=1 bash tests/test-container.sh`.
- Hạn chế đã biết của bản vá: với máy chỉ xem hình, gói STUN giả gửi đúng cổng có thể làm luồng chuyển hướng. Nội dung vẫn được SRTP mã hóa khi dùng chế độ Internet.

## Mức chất lượng video

| Mức | Kích thước | Khung hình/giây | kbps |
|---|---|---|---|
| Thấp | 320x240 | 12 | 200 |
| Vừa thấp | 480x360 | 15 | 300 |
| Vừa | 640x480 | 15 | 600 (di động 400) |
| Cao | 1280x720 | 24 | 1800 |

Mức cao chỉ dùng khi cả hai máy ở Wi-Fi hoặc Ethernet không tính phí. Máy nhận tự quyết định trần theo chất lượng thực tế. Các ngưỡng nằm trong `VideoQuality.java`.

## Sửa và phát hành

1. Sửa mã, chạy kiểm thử theo `CLAUDE.md`. Ghi thay đổi vào `CHANGELOG.md`.
2. **Ứng dụng:** đẩy `android/**` lên `main` là GitHub tự build, ký và phát hành (khoảng 6 phút). Không có bước thử bản đã ký trước khi phát hành, nên cài lên một máy và gọi thử trước khi cập nhật các máy khác.
3. **Tổng đài:** tăng `version` trong `voip_server/config.yaml`, đẩy `main`, chờ CI đạt, rồi cập nhật add-on trong Home Assistant khi không ai gọi.
4. Cập nhật tổng đài trước, ứng dụng sau.
5. Khóa ký APK là cố định. Mất khóa thì không cài đè được lên bản cũ.

Quay lại bản ứng dụng cũ: Android không cho cài đè phiên bản thấp hơn, nên hãy hoàn tác commit rồi phát hành bản mới.

Khi thử tự động qua adb, kiểm tra trước rằng hai máy không có cuộc gọi (`dumpsys activity services vn.vietphuong.voip` không có `ActiveCallService`).

## Đã kiểm chứng trên máy thật (24–25/12/2026)

- Video hai chiều 720p, bật và tắt camera nhiều lần, tự hạ 480p rồi lên lại 720p.
- Máy chỉ xem hình ở sau NAT nhận 720p, 26–33 hình/giây (trước đây 0).
- Gọi thoại và video hai chiều 480p qua 4G, 19–31 hình/giây.
- Máy đang gửi hình không còn sập khi máy kia bật camera.
- Máy kia không tới được thì máy gọi không báo đổ chuông giả: đã xem log một cuộc 102 gọi 101 lúc 101 mất Internet.

## Phát hành ứng dụng

- Đẩy `android/**` lên `main` thì GitHub build, kiểm thử, ký và tạo bản thử (pre-release). Ứng dụng chỉ đọc bản "latest" nên các máy chưa được mời cập nhật.
- Tải APK của bản thử, cài lên điện thoại thật, gọi thử. Đạt thì mở cho mọi máy: `gh release edit <tag> --prerelease=false --latest`.
- Thu hồi bản lỗi: `gh release edit <tag lỗi> --prerelease --latest=false`, rồi `gh release edit <tag tốt> --latest`. Máy đã cài bản lỗi không tự lùi được, phải chờ bản có số cao hơn.
- Không gọi lớp của Linphone (kể cả `CaptureTextureView.setAspectRatio`) trước khi Core được tạo: thư viện native chưa nạp sẽ làm ứng dụng văng (`UnsatisfiedLinkError`, bản 1179).

## Chưa kiểm chứng hoặc còn mở

- **Chat trực tiếp và gửi tệp (28/12/2026, danh bạ 0.5.0, tổng đài 0.3.2, ứng dụng sau 1197):** đạt trong `tools/chat_e2e.py` (Android 15 ảo, danh bạ thật, chạy ở job `chat` của CI). Chưa thử trên điện thoại thật: độ trễ qua Internet và Cloudflare, nhận tệp khi ứng dụng đang tắt trên Xiaomi, đổi mạng giữa lúc chuyển, tạm dừng khi có cuộc gọi, và việc làm ấm SIP bằng tin tới `giu-am`. Số đo để so sánh, bản 1197 trên hai máy thật: tin đầu hoặc sau 15 giây nghỉ 1,1–5,1 giây, tin liền nhau 0,8–2,0 giây.

- Bản sau 1178, cần thử trên máy thật: khung xem trước, cửa sổ thu nhỏ khi bên kia xoay máy (cả hai chiều, và sau khi tắt rồi mở màn hình), chữ trên nút nguồn tiếng, tắt màn hình khi đang gọi rồi cúp máy từ bên kia.
- Đứng hình sau khi máy gửi đổi camera hoặc xoay (đo trên bản 1178, tổng đài 0.2.6, có mã hóa): camera và luồng gửi vẫn chạy, nhưng máy nhận mất 3–8% gói hình, không dựng được khung khóa và có lần đứng khoảng 33 giây. Tiếng không mất gói. **Nguyên nhân:** khung khóa 720p phát dồn (upload vọt 4,7–5,8 Mbps) làm tràn bộ đệm nhận UDP của tổng đài; xem `RcvbufErrors` trong `/proc/net/snmp`. Tổng đài 0.2.7 tăng bộ đệm lên 2 MB (Home Assistant OS cho tối đa 4 MB). Cần xác nhận trên máy thật: dòng log `RTP: bộ đệm nhận UDP` và `lossChain` gần 0 khi đổi camera.
- Đứng hình KHÔNG mất gói (bản 1184, tổng đài 0.2.6): khi đổi mức, máy gửi phát hai re-INVITE cách khoảng 0,25 giây (`recvonly` rồi `sendrecv`) nhưng máy kia chỉ nhận lệnh đầu, nên ở `SendOnly` và bỏ hình tới hết cuộc. Dấu hiệu: `VIDEO_NET` có `rx=0x0`, `downKbps` vẫn cao, `lossMine=0`. Ứng dụng sau bản 1187 giãn hai lệnh 0,7 giây và tự đề nghị nhận lại (`VIDEO_RX_REOFFER`). Thử với tổng đài có SRTP cho thấy giãn 0,7 giây không đủ, nên bản sau 1188 đổi mức bằng một re-INVITE (`VIDEO_LEVEL_ONESTEP`); trong container đạt 5/5 lần đổi khóa liên tiếp, hai chiều đủ gói. Cần đo lại trên máy thật.
- Cách đọc log để tìm chỗ mất gói: dòng `VIDEO_NET` (mỗi 5 giây) có `lossMine` là mất gói máy này đo trên luồng nhận, `lossChain` là mất gói tổng đài báo về luồng máy này gửi (chặng máy tới tổng đài). Dòng `SDK_VIDEO` cho biết yêu cầu khung khóa có tới bộ mã hóa không (`FIR_RX`, `ENC_REQ`, `ENC_IFRAME`).
- Android 10 và 11: Bluetooth hỏng thì về loa ngay, không thử lại nhiều lần như Android 12 trở lên.
- Lịch sử cuộc gọi: cuộc bị máy gọi hủy trong lúc chờ đánh thức có lúc ghi "Chưa kết nối", có lúc "Không trả lời". Chưa xác định nguyên nhân.
- **Đổi mạng và mất mạng giữa cuộc gọi** (đo 27/12/2026 trên máy thật, bản thử sau 1196, tổng đài 0.2.7; bên kia là 1193). Đã phát hành ở bản 1197.
  - Kết quả: Wi-Fi ↔ 4G đăng ký lại sau 4–5 giây, hình về sau khoảng 11 giây; mất mạng 11,6 giây rồi có lại thì có tiếng sau 1,4 giây; mất hẳn 24 giây thì máy đó tự kết thúc ở giây 15,1.
  - Lỗi kẹt ở Updating (bản 1196 trở về trước): ứng dụng gửi tin trong hộp thoại trước khi đăng ký xong trên mạng mới. SDK mở TLS tới địa chỉ IP trong Contact, chứng chỉ không khớp tên miền, SDK báo IO error rồi khôi phục nhầm trạng thái Updating. `DialogGate` giữ mọi tin tới khi có `SIP_REGISTERED` mới; `NetRepairPlan` tắt `repair_broken_calls` của SDK và tự gửi một re-INVITE.
  - Mốc thời gian nằm ở `NetOutage`: mất mạng hẳn 15 giây; có mạng lại thì tối đa 20 giây từ lúc mất; còn mạng mà hết tiếng thì 25 giây. Chỉ gói tiếng tới **sau** lúc có mạng lại mới tính là đã nối lại; cửa sổ đo vắt qua lúc mất từng làm hủy mốc 15 giây.
  - Tại `onLost`, Android có thể vẫn báo còn mạng nên `NetLossCheck` kiểm lại sau 500 ms.
  - Xem log `NET_LOSS`, `NET_LOSS_BACK`, `NET_LOSS_END`, `NET_RECOVERED` (đã có tiếng), `NET_REAPPLY` (mới đăng ký xong), `NET_REPAIR`, `DIALOG_GATE`, `PEER_QUIET`.
- **Cuộc gọi bị ngắt với mã 408 khoảng 33 giây sau khi đổi mạng** (gặp hai lần trên máy thật ngày 27/12/2026, tổng đài 0.2.7): máy không đổi mạng gửi tin trần hình trong cuộc gọi, tổng đài chuyển tới địa chỉ cũ của máy kia, hết Timer F thì PJSIP coi hộp thoại đã chết và gửi BYE. Đã tái hiện bằng `tests/sip_outage.py` và sửa ở 0.3.1 (`patches/chan_pjsip_message_outside_dialog.patch`): tin gửi bằng giao dịch riêng, 408 chỉ mất tin; 481 thật vẫn kết thúc cuộc gọi. Tổng đài không chuyển INFO giữa hai máy nên INFO không gây lỗi này. Kiểm thử container chỉ chạy UDP; chưa đo lại qua TLS trên máy thật. Ứng dụng cũng tự tránh lỗi này khi tổng đài còn bản cũ: máy đổi mạng gửi re-INVITE sửa hộp thoại trước mọi yêu cầu khác (`NetRepairPlan`, `DialogGate`), máy đứng yên giữ tin trần hình tới khi nhận re-INVITE đó hoặc 8 giây sau khi tiếng ổn định (`PeerGate`). Tiếng về lại chưa có nghĩa hộp thoại đã sửa, đừng thả tin theo tiếng. Đo với hai máy cùng bản mới và tổng đài 0.2.7: 5 lần đổi mạng liên tiếp, mỗi lần theo dõi 38 giây, không lần nào bị ngắt.
- **Đồng bộ thời gian kết thúc:** máy mất mạng tự kết thúc ở giây 15; máy còn mạng ở giây 25 không có tiếng (đo được 25,3 giây; trước khi sửa là 51 giây); tổng đài 0.3.1 cắt ở giây 20, chỉ tính luồng tiếng (0.2.7 là 60 giây). "Có tiếng" trong `NetOutage.AudioRate` là ít nhất 6 gói trong 4 giây, ở ít nhất 3 mẫu, mỗi mẫu tính tối đa 2 gói: gói giữ kết nối của tổng đài (0,5 gói/giây) không đạt, Opus DTX khi bên kia im lặng (2,5 gói/giây) đạt. Đừng siết ngưỡng này mà không chạy `NetDtxReplayTest`, vì sẽ ngắt nhầm cuộc gọi khi bên kia im lặng.
- Mức hình `MID_LOW`: đến bản 1196 đặt 480x360, cỡ này không có trong danh sách của SDK nên bị bỏ qua im lặng, máy giữ cỡ cũ và có lúc gửi 720p khoảng 2,5 Mbps dù đặt 300 kbps. Đã đổi sang 352x288 (đo được khoảng 370 kbps). Khi thêm mức mới, chỉ dùng cỡ trong `VideoQuality.SDK_SIZES`.
- Bản thử 1000010, cùng ngày, cũng đạt: cuộc gọi không hình, tắt mic, giữ máy rồi đổi Wi-Fi ↔ 4G và bỏ giữ (nối lại sau 2–5 giây). Trên 4G, camera đang bật tự trở lại khoảng 15 giây sau khi bỏ giữ. Nút Kết thúc nằm cố định ở đáy (`call_actions` ngoài vùng cuộn, `AvatarFit` co ảnh đại diện); trước đó nút bị đẩy ra ngoài màn hình 1080x2400 khi chỉ máy này bật camera.
- Giữ máy, đổi 4G về Wi-Fi rồi bấm Tiếp tục khi chưa đăng ký xong: lệnh được xếp hàng, chạy ngay khi có `SIP_REGISTERED`, có tiếng lại sau khoảng 5 giây.
- Chưa thử với bản mới: màn hình thấp hoặc xoay ngang với hàng nút cố định. Sau khi cả hai máy cùng mất mạng, hình một chiều có lần mất khoảng 8 giây rồi tự về.
- `update()` trả `-1` (log `VIDEO_LEVEL_UPDATE_REJECTED`, `VIDEO_UPDATE_REJECTED`): Linphone từ chối ngay, nhiều khả năng vì còn re-INVITE bị 491 đang chờ gửi lại. Ứng dụng thử lại sau 0,7 giây; phần thử lại chưa gặp dịp chạy trên máy thật.
- Ca `sip_lan.py` "A tắt gửi (recvonly)" từng hỏng một lần trên CI (23/40 gói), chạy lại thì đạt. Chưa rõ nguyên nhân.
- Tổng đài 0.3.1 trên máy Home Assistant thật: đã thử đăng nhập, trạng thái và đổ chuông. Đàm thoại hai chiều và đổi mạng giữa cuộc gọi chưa thử với bản này; đổi mạng đã đạt trên hai máy thật với 0.2.7, và đạt trong kiểm thử tự động với 0.3.1.
- Yêu cầu khung khóa với cuộc gọi mã hóa SRTP, với máy sau NAT chỉ gửi STUN, và trên điện thoại thật: chưa đo.
- Mức data 4G thực tế sau khi tự hạ xuống 320x240.
- Từ chối rồi gọi lại ngay.
- Máy lẻ 106 (Redmi Note 8 Pro, MIUI) hay "Không khả dụng": Push được chấp nhận nhưng không thấy máy đăng ký. Nghi MIUI chặn chạy nền. Cần cầm máy để bật Tự khởi động, bỏ giới hạn pin rồi xem log.
- Kẹt "Đang kết nối cuộc gọi…" từng gặp một lần ở 1174. Bản 1175 có cơ chế tự phục hồi, nhưng chưa tìm được nguyên nhân gốc.
- Camera máy tính bảng ở 720p có lúc chỉ đạt khoảng 10 hình/giây; ngày khác đo được 17–20.
- Kiểm thử tự động chưa có trường hợp NAT kèm SRTP.
- Khi viết máy khách SRTP giả: số thứ tự RTP phải liên tục theo từng SSRC (nhảy ngẫu nhiên bị SRTP coi là phát lại và bỏ), và re-INVITE phải giữ số payload đã thương lượng. Sai một trong hai sẽ trông như tổng đài ngừng gửi hình.
