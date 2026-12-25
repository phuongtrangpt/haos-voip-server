# Tài liệu bảo trì

Ghi ngày 25/12/2026, khi đóng đợt gọi video. Đọc tệp này trước khi sửa lỗi. Kiến trúc và lệnh kiểm thử nằm trong [CLAUDE.md](../CLAUDE.md), hợp đồng API và lịch sử quyết định trong [PLAN-V0.2.md](../PLAN-V0.2.md), truy cập từ Internet trong [internet.md](internet.md).

## Phiên bản đang dùng

| Phần | Phiên bản | Ghi chú |
|---|---|---|
| Tổng đài `voip_server` | 0.2.7 | Asterisk 22.9.0 với `res_rtp_asterisk.so` dựng lại từ bản vá |
| Danh bạ `family_directory` | 0.3.0 | Không đổi trong đợt này |
| Ứng dụng Android | 0.2.0 (1193) | Linphone SDK 5.4.100, Android 12 trở lên |

Mọi máy nên cùng dùng 1193 trở lên. Bản 1175 và 1179 có lỗi sập. Bản cũ dùng VP8, bản mới chỉ H.264, nên gọi video lẫn hai loại có thể không có hình.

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
| Báo bận dù máy rảnh | Log `VoIP Busy` nêu khóa đang bị giữ | `voip-claim` và `rtp_timeout` trong `run.py` |
| Chuông Redmi chỉ kêu một hồi hoặc ra loa trong | `RING_STATE` | `CallSession`, `CallAlerts` |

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

- Bản sau 1178, cần thử trên máy thật: khung xem trước, cửa sổ thu nhỏ khi bên kia xoay máy (cả hai chiều, và sau khi tắt rồi mở màn hình), chữ trên nút nguồn tiếng, tắt màn hình khi đang gọi rồi cúp máy từ bên kia.
- Đứng hình sau khi máy gửi đổi camera hoặc xoay (đo trên bản 1178, tổng đài 0.2.6, có mã hóa): camera và luồng gửi vẫn chạy, nhưng máy nhận mất 3–8% gói hình, không dựng được khung khóa và có lần đứng khoảng 33 giây. Tiếng không mất gói. **Nguyên nhân:** khung khóa 720p phát dồn (upload vọt 4,7–5,8 Mbps) làm tràn bộ đệm nhận UDP của tổng đài; xem `RcvbufErrors` trong `/proc/net/snmp`. Tổng đài 0.2.7 tăng bộ đệm lên 2 MB (Home Assistant OS cho tối đa 4 MB). Cần xác nhận trên máy thật: dòng log `RTP: bộ đệm nhận UDP` và `lossChain` gần 0 khi đổi camera.
- Đứng hình KHÔNG mất gói (bản 1184, tổng đài 0.2.6): khi đổi mức, máy gửi phát hai re-INVITE cách khoảng 0,25 giây (`recvonly` rồi `sendrecv`) nhưng máy kia chỉ nhận lệnh đầu, nên ở `SendOnly` và bỏ hình tới hết cuộc. Dấu hiệu: `VIDEO_NET` có `rx=0x0`, `downKbps` vẫn cao, `lossMine=0`. Ứng dụng sau bản 1187 giãn hai lệnh 0,7 giây và tự đề nghị nhận lại (`VIDEO_RX_REOFFER`). Thử với tổng đài có SRTP cho thấy giãn 0,7 giây không đủ, nên bản sau 1188 đổi mức bằng một re-INVITE (`VIDEO_LEVEL_ONESTEP`); trong container đạt 5/5 lần đổi khóa liên tiếp, hai chiều đủ gói. Cần đo lại trên máy thật.
- Cách đọc log để tìm chỗ mất gói: dòng `VIDEO_NET` (mỗi 5 giây) có `lossMine` là mất gói máy này đo trên luồng nhận, `lossChain` là mất gói tổng đài báo về luồng máy này gửi (chặng máy tới tổng đài). Dòng `SDK_VIDEO` cho biết yêu cầu khung khóa có tới bộ mã hóa không (`FIR_RX`, `ENC_REQ`, `ENC_IFRAME`).
- Android 10 và 11: Bluetooth hỏng thì về loa ngay, không thử lại nhiều lần như Android 12 trở lên.
- Lịch sử cuộc gọi: cuộc bị máy gọi hủy trong lúc chờ đánh thức có lúc ghi "Chưa kết nối", có lúc "Không trả lời". Chưa xác định nguyên nhân.
- Đổi mạng giữa cuộc gọi: đã thử Wi-Fi → 4G → Wi-Fi hai lượt trên máy thật (1192), nối lại sau 4,5–6 giây. Linphone tự gửi re-INVITE sau khi đăng ký Ok; ứng dụng không được gửi re-INVITE trước lúc đó, nếu không cuộc gọi kẹt ở Updating (lỗi của 1191). Xem log `NET_SWITCH`, `NET_RECOVER`, `NET_RECOVERED`, `NET_RECOVER_GIVEUP`. Chưa gặp trường hợp phải bỏ cuộc trên máy thật.
- **Cần sửa tiếp: mất mạng hẳn giữa cuộc gọi** (đo 26/12/2026, ứng dụng 1193, tổng đài 0.2.7; 101 tắt cả Wi-Fi lẫn 4G lúc 06:48:22).
  - Tổng đài kết thúc máy 102 sau khoảng 2 giây (06:48:24, `CALL_ENDED protocolCode=16 byMe=false`), dù `rtp_timeout=60`. Chưa rõ nguyên nhân; xem log add-on VoIP Server quanh giờ này. Hệ quả: mất mạng vài giây cũng rớt cuộc gọi.
  - Máy 101 có mạng lại lúc 06:48:29 nhưng giữ màn hình cuộc gọi tới 06:48:52 mới nhận `481 Call/Transaction Does Not Exist`. `NET_RECOVERED` ghi lúc 06:48:33 là sai: ứng dụng coi StreamsRunning là đã nối lại mà không kiểm tra có gói tiếng về hay không.
  - Đề xuất: chỉ báo đã nối lại khi có tiếng về; cuộc gọi không còn trên tổng đài thì báo ngay "Mất kết nối, hãy gọi lại". Đã chốt cách xử lý: mất mạng thì hiện "Đang kết nối lại…" khoảng 15 giây; có mạng lại trong lúc đó thì nói tiếp, quá 15 giây thì kết thúc. Muốn vậy tổng đài phải giữ máy kia ít nhất 15 giây, và `NetRecovery` (đang chờ 30–40 giây) phải rút xuống theo mốc này.
  - Yêu cầu đồng bộ ba bên (máy mất mạng, tổng đài, máy còn mạng), không bên nào giữ lâu hơn hay ngắt sớm hơn. Máy mất mạng không nhận được lệnh nào nên mỗi bên phải tự đếm. Dự kiến, chưa làm:
    - Máy mất mạng: đếm 15 giây từ lúc mất mạng, hết giờ thì tự kết thúc. Có mạng lại thì phải hỏi tổng đài; cuộc gọi không còn (481) thì kết thúc ngay.
    - Tổng đài: là bên quyết định cuối. Không ngắt khi kết nối TLS vừa đứt; đếm từ gói tiếng cuối cùng và ngắt cả hai phía khi hết hạn.
    - Máy còn mạng: hiện "Đang kết nối lại…" khi hết tiếng về, kết thúc theo lệnh của tổng đài, có mốc tự kết thúc dự phòng nếu lệnh đó không tới.
    - Nối lại sau khi có mạng mất khoảng 4–6 giây, nên tổng đài cần thêm khoảng 5 giây dự phòng (tổng 20 giây) cho máy có mạng lại ở giây 14.
    - Cần thử: mất mạng 5, 14 và trên 20 giây; tắt mic; giữ máy; mất mạng ở từng máy và cả hai máy.
- `update()` trả `-1` (log `VIDEO_LEVEL_UPDATE_REJECTED`, `VIDEO_UPDATE_REJECTED`): Linphone từ chối ngay, nhiều khả năng vì còn re-INVITE bị 491 đang chờ gửi lại. Ứng dụng thử lại sau 0,7 giây; phần thử lại chưa gặp dịp chạy trên máy thật.
- Ca `sip_lan.py` "A tắt gửi (recvonly)" từng hỏng một lần trên CI (23/40 gói), chạy lại thì đạt. Chưa rõ nguyên nhân.
- Wi-Fi sang 4G giữa cuộc gọi với tổng đài 0.2.5 trở lên: đạt trong kiểm thử tự động, chưa thử trên máy thật.
- Yêu cầu khung khóa với cuộc gọi mã hóa SRTP, với máy sau NAT chỉ gửi STUN, và trên điện thoại thật: chưa đo.
- Mức data 4G thực tế sau khi tự hạ xuống 320x240.
- Từ chối rồi gọi lại ngay.
- Máy lẻ 106 (Redmi Note 8 Pro, MIUI) hay "Không khả dụng": Push được chấp nhận nhưng không thấy máy đăng ký. Nghi MIUI chặn chạy nền. Cần cầm máy để bật Tự khởi động, bỏ giới hạn pin rồi xem log.
- Kẹt "Đang kết nối cuộc gọi…" từng gặp một lần ở 1174. Bản 1175 có cơ chế tự phục hồi, nhưng chưa tìm được nguyên nhân gốc.
- Camera máy tính bảng ở 720p có lúc chỉ đạt khoảng 10 hình/giây; ngày khác đo được 17–20.
- Kiểm thử tự động chưa có trường hợp NAT kèm SRTP.
- Khi viết máy khách SRTP giả: số thứ tự RTP phải liên tục theo từng SSRC (nhảy ngẫu nhiên bị SRTP coi là phát lại và bỏ), và re-INVITE phải giữ số payload đã thương lượng. Sai một trong hai sẽ trông như tổng đài ngừng gửi hình.
