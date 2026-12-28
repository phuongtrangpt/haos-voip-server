"""Điểm vào thay /run.py trong kiểm thử DNS (VOIP_TEST_DNS=1, xem test-container.sh).

Chạy đúng run.py của sản phẩm, chỉ thêm hai thay đổi chỉ có trong kiểm thử:
- VOIP_TEST_DNS_INTERVAL: rút ngắn chu kỳ làm mới dnsmgr (sản phẩm là 60 giây; unittest đã kiểm 60).
- VOIP_TEST_DNS_NO_CONF=1: bỏ hẳn dnsmgr.conf, để chứng minh kiểm thử thất bại khi thiếu tệp này.
"""

import os
import sys

# Image tổng đài đặt run.py ở thư mục gốc; thư mục chứa script này là /tests.
sys.path.insert(0, "/")

import run  # noqa: E402

_render = run.render


def render(options, tls_dir=None):
    configs = _render(options, tls_dir)
    if os.environ.get("VOIP_TEST_DNS_NO_CONF") == "1":
        configs.pop("dnsmgr.conf")
    elif os.environ.get("VOIP_TEST_DNS_INTERVAL"):
        interval = os.environ["VOIP_TEST_DNS_INTERVAL"]
        if not interval.isdigit():
            raise SystemExit("VOIP_TEST_DNS_INTERVAL phải là số giây.")
        configs["dnsmgr.conf"] = configs["dnsmgr.conf"].replace(
            "refreshinterval=60", f"refreshinterval={interval}")
    return configs


# main() gọi render() qua biến toàn cục của run, nên thay ở đây là đủ.
run.render = render
run.main()
