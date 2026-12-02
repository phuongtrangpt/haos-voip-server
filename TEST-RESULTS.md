# Kết quả kiểm thử 0.1.0-alpha.1

| Hạng mục | Kết quả |
| --- | --- |
| Trình tạo PJSIP, danh sách máy lẻ và ACL | 4 bài unittest đạt |
| SIP Digest, sai mật khẩu và đăng ký 101/102 | Đạt 3 lượt |
| Thiết lập, nhận và kết thúc cuộc gọi hai chiều | 6 cuộc gọi mô phỏng đạt |
| RTP PCMU | Đối chiếu tải RTP nhận được ở hai đầu thành công trong cả 6 cuộc gọi |
| Hủy đăng ký | Đạt cho cả hai máy lẻ trong 3 lượt |
| Docker build, healthcheck, CI đa kiến trúc và cài trên HAOS | Chưa chạy. Workspace không có Docker, chặn socket UNIX và chưa có repo để chạy GitHub Actions |
| Raspberry Pi, RB3011, Xiaomi, Linphone, TLS/SRTP, WAN và độ bền | Chưa kiểm thử trên hệ thống thực tế |

Kiểm thử SIP/RTP chạy trên Asterisk 22.9.0 thật, dùng gói Alpine 3.24 AMD64 và hai thuê bao SIP mô phỏng. Cấu hình chạy thử thay địa chỉ LAN bằng loopback để phù hợp với môi trường. Bài thử Docker kèm theo sử dụng một mạng riêng chứa hai container và giữ nguyên kiểm tra địa chỉ LAN. Kết quả mô phỏng chưa xác nhận độ ổn định, chất lượng thoại hay khả năng nhận cuộc gọi khi Android khóa màn hình.
