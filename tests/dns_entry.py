"""Điểm vào thay /run.py trong kiểm thử DNS (VOIP_TEST_DNS=1, xem test-container.sh).

Chạy đúng run.py của sản phẩm. Chỉ một thay đổi, chỉ có trong kiểm thử:
- VOIP_TEST_DNS_INTERVAL: chu kỳ hẹn giờ của dnsmgr. Kiểm thử đặt 0 để luồng nền của Asterisk
  không làm mới gì, chỉ còn nhịp "dnsmgr refresh" của add-on (services.py) làm việc.
  Sản phẩm là 60 (unittest kiểm giá trị này trong test_config.py).
"""

import os
import sys

# Image tổng đài đặt run.py ở thư mục gốc; thư mục chứa script này là /tests.
sys.path.insert(0, "/")

import run  # noqa: E402

_render = run.render


def render(options, tls_dir=None):
    configs = _render(options, tls_dir)
    interval = os.environ.get("VOIP_TEST_DNS_INTERVAL")
    if interval is not None:
        if not interval.isdigit():
            raise SystemExit("VOIP_TEST_DNS_INTERVAL phải là số giây.")
        configs["dnsmgr.conf"] = configs["dnsmgr.conf"].replace(
            "refreshinterval=60", f"refreshinterval={interval}")
    return configs


# main() gọi render() qua biến toàn cục của run, nên thay ở đây là đủ.
run.render = render
run.main()
