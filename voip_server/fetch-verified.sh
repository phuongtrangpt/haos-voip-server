#!/bin/sh
# Tải một tệp mã nguồn cố định rồi kiểm SHA-256 ghim. Không bao giờ nới kiểm tra:
# nguồn nào không khớp hash thì bị bỏ qua. Thử lại tối đa 6 lần, giãn cách 1, 2, 4, 8, 16 giây
# (tổng chờ khoảng 31 giây; mỗi lần đọc bị treo quá 10 giây thì coi là lỗi).
#
# Cách dùng: fetch-verified ĐÍCH SHA256 NGUỒN [NGUỒN...]
#   NGUỒN là URL tệp đơn, hoặc URL_tarball#đường/dẫn/trong/tarball (tải tarball đúng tag/commit rồi lấy một tệp).
# Lỗi cuối cùng được báo rõ và thoát mã 1; tệp dở luôn bị xóa trước mỗi lượt.
set -u

dest=$1
sha=$2
shift 2

attempts=6
delay=1
attempt=1
part="$dest.part"
archive="$dest.archive"

while [ "$attempt" -le "$attempts" ]; do
    for src in "$@"; do
        rm -f "$part" "$archive"
        case $src in
            *'#'*)
                url=${src%%#*}
                member=${src#*#}
                if wget -q -T 10 -O "$archive" "$url" && tar -xzOf "$archive" "$member" > "$part"; then
                    :
                else
                    echo "fetch-verified: $url lỗi (lượt $attempt)" >&2
                    continue
                fi
                ;;
            *)
                if ! wget -q -T 10 -O "$part" "$src"; then
                    echo "fetch-verified: $src lỗi (lượt $attempt)" >&2
                    continue
                fi
                ;;
        esac
        if printf '%s  %s\n' "$sha" "$part" | sha256sum -c - >/dev/null 2>&1; then
            rm -f "$archive"
            mv "$part" "$dest"
            echo "fetch-verified: $dest đúng SHA-256 (lượt $attempt)" >&2
            exit 0
        fi
        echo "fetch-verified: $src không khớp SHA-256 đã ghim, bỏ qua" >&2
    done
    rm -f "$part" "$archive"
    if [ "$attempt" -lt "$attempts" ]; then
        echo "fetch-verified: chưa tải được $dest, thử lại sau ${delay}s" >&2
        sleep "$delay"
        delay=$((delay * 2))
    fi
    attempt=$((attempt + 1))
done

echo "fetch-verified: LỖI: không tải được $dest sau $attempts lượt; build dừng" >&2
exit 1
