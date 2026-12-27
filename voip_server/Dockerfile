ARG BUILD_FROM=alpine:3.24

# Biên dịch lại hai mô-đun Opus. Asterisk không có cấu hình nào cho fmtp Opus: bản gốc luôn
# trả lời không FEC, không DTX, không giới hạn bitrate. Mã nguồn được ghim bằng SHA-256.
FROM ${BUILD_FROM} AS opus
RUN apk add --no-cache asterisk-dev gcc musl-dev opus-dev util-linux-dev
WORKDIR /src
# Tải có thử lại và kiểm SHA-256 ghim (xem fetch-verified.sh); nguồn dự phòng là tarball đúng tag/commit.
COPY --chmod=755 fetch-verified.sh /usr/local/bin/fetch-verified
RUN sed -i 's/\r$//' /usr/local/bin/fetch-verified
RUN set -eu; \
    ast=https://raw.githubusercontent.com/asterisk/asterisk/22.9.0; \
    traud=https://raw.githubusercontent.com/traud/asterisk-opus/a959f072d3f364be983dd27e6e250b038aaef747/codecs; \
    fa=https://codeload.github.com/asterisk/asterisk/tar.gz/refs/tags/22.9.0; \
    fb=https://codeload.github.com/traud/asterisk-opus/tar.gz/a959f072d3f364be983dd27e6e250b038aaef747; \
    fetch-verified res_format_attr_opus.c 1a9b13f3c181e9409faa21592cf9be5858a9aee1cd3369c448ae9aff8cce24f3 \
        "$ast/res/res_format_attr_opus.c" "$fa#asterisk-22.9.0/res/res_format_attr_opus.c"; \
    fetch-verified codec_opus_open_source.c b35e8917fb42cb371e8ef37a45a46aca3988130ebc38b7b8c0ff533d65756bba \
        "$traud/codec_opus_open_source.c" "$fb#asterisk-opus-a959f072d3f364be983dd27e6e250b038aaef747/codecs/codec_opus_open_source.c"; \
    fetch-verified ex_opus.h 4cfd088a445233ae0c9b7d823d7918dd2561cbaf7e2f458d5f4c552fe8f504f3 \
        "$traud/ex_opus.h" "$fb#asterisk-opus-a959f072d3f364be983dd27e6e250b038aaef747/codecs/ex_opus.h"; \
    sed -i -e 's/\.maxbitrate = CODEC_OPUS_DEFAULT_BITRATE,/.maxbitrate = 24000,/' \
        -e 's/\.fec = CODEC_OPUS_DEFAULT_FEC,/.fec = 1,/' \
        -e 's/\.dtx = CODEC_OPUS_DEFAULT_DTX,/.dtx = 1,/' res_format_attr_opus.c; \
    sed -i '/OPUS_SET_INBAND_FEC(fec)/a\	status = opus_encoder_ctl(opvt->opus, OPUS_SET_PACKET_LOSS_PERC(fec ? 10 : 0));' \
        codec_opus_open_source.c; \
    grep -q 'maxbitrate = 24000,' res_format_attr_opus.c; \
    grep -q 'fec = 1,' res_format_attr_opus.c; \
    grep -q 'dtx = 1,' res_format_attr_opus.c; \
    grep -q OPUS_SET_PACKET_LOSS_PERC codec_opus_open_source.c; \
    for module in res_format_attr_opus codec_opus_open_source; do \
        gcc -shared -fPIC -O2 -pthread -I/usr/include/opus -DAST_MODULE="\"$module\"" \
            -DAST_MODULE_SELF_SYM="__internal_${module}_self" -o "$module.so" "$module.c" \
            $(test "$module" = codec_opus_open_source && echo -lopus); \
    done

# Dựng lại res_rtp_asterisk.so với bản vá NAT STUN (patches/res_rtp_stun_nat.patch).
# Bản gốc chỉ học địa chỉ trả lại từ STUN khi địa chỉ đích còn trống, nên máy nhận sau NAT
# quảng bá IP riêng sẽ không nhận được hình. Mã nguồn 22.9.0 được ghim SHA-256; bản vá phải
# khớp hoàn toàn (fuzz 0) và phiên bản gói phải là đúng 22.9.0, nếu không thì build lỗi.
FROM ${BUILD_FROM} AS rtp
RUN apk add --no-cache asterisk~22.9.0 asterisk-dev~22.9.0 pjproject-dev openssl-dev gcc musl-dev patch binutils
WORKDIR /src
COPY patches/res_rtp_stun_nat.patch /src/
# Phụ thuộc vào tầng opus để buộc BuildKit đợi: hai tầng không cùng gửi yêu cầu tới GitHub.
COPY --from=opus /src/codec_opus_open_source.so /tmp/thu-tu-sau-tang-opus
COPY --chmod=755 fetch-verified.sh /usr/local/bin/fetch-verified
RUN sed -i 's/\r$//' /usr/local/bin/fetch-verified
RUN set -eu; \
    apk list -I asterisk asterisk-dev | grep -Eq '^asterisk-22\.9\.0-r[0-9]+ ' \
        && apk list -I asterisk-dev | grep -Eq '^asterisk-dev-22\.9\.0-r[0-9]+ ' \
        || { echo "Gói asterisk/asterisk-dev không phải 22.9.0: $(apk list -I asterisk asterisk-dev)" >&2; exit 1; }; \
    ast=https://raw.githubusercontent.com/asterisk/asterisk/22.9.0; \
    fetch-verified res_rtp_asterisk.c c6326f68f80d3f66f22635ceb85da4b6ba4f13f41f4eff4647b541e7f3b7b461 \
        "$ast/res/res_rtp_asterisk.c" "https://codeload.github.com/asterisk/asterisk/tar.gz/refs/tags/22.9.0#asterisk-22.9.0/res/res_rtp_asterisk.c"; \
    patch -p1 --forward --fuzz=0 res_rtp_asterisk.c < res_rtp_stun_nat.patch; \
    if gcc -dM -E -x c /dev/null | grep -q '#define __BYTE_ORDER__ __ORDER_LITTLE_ENDIAN__'; then \
        endian='-DPJ_IS_LITTLE_ENDIAN=1 -DPJ_IS_BIG_ENDIAN=0'; else endian='-DPJ_IS_LITTLE_ENDIAN=0 -DPJ_IS_BIG_ENDIAN=1'; fi; \
    gcc -shared -fPIC -O2 -pthread $endian -DAST_MODULE="\"res_rtp_asterisk\"" \
        -DAST_MODULE_SELF_SYM="__internal_res_rtp_asterisk_self" \
        -o res_rtp_asterisk.so res_rtp_asterisk.c -lpjnath -lpjlib-util -lpj -lssl -lcrypto -l:libstdc++.so.6 -lm; \
    nm -D --undefined-only /usr/lib/asterisk/modules/res_rtp_asterisk.so | awk '{print $2}' | sort -u > pkg.syms; \
    nm -D --undefined-only res_rtp_asterisk.so | awk '{print $2}' | sort -u > new.syms; \
    # getsockopt là hàm libc đã có sẵn (bản vá 0.2.7 đọc lại SO_RCVBUF), không phải phụ thuộc mới.
    if comm -13 pkg.syms new.syms | grep -vx getsockopt | grep -q .; then echo "Mô-đun mới có ký hiệu không có trong gói:" >&2; comm -13 pkg.syms new.syms | grep -vx getsockopt >&2; exit 1; fi; \
    readelf -d /usr/lib/asterisk/modules/res_rtp_asterisk.so | grep NEEDED | sort > pkg.needed; \
    readelf -d res_rtp_asterisk.so | grep NEEDED | sort > new.needed; \
    diff pkg.needed new.needed

# Dựng lại res_pjsip_sdp_rtp.so với bản vá hẹn giờ RTP chỉ cho luồng tiếng (patches/res_pjsip_rtp_timeout_audio.patch).
# Bản gốc đặt timer cho mọi luồng: hình im quá rtp_timeout cúp cả cuộc gọi dù tiếng vẫn chạy.
# Ghim SHA-256 mã nguồn 22.9.0; bản vá phải khớp hoàn toàn (fuzz 0), gói phải đúng 22.9.0, nếu không build lỗi.
# Phụ thuộc vào tầng rtp để buộc BuildKit đợi, tránh hai tầng cùng tải GitHub.
FROM ${BUILD_FROM} AS sdp
RUN apk add --no-cache asterisk~22.9.0 asterisk-dev~22.9.0 pjproject-dev openssl-dev gcc musl-dev patch binutils
WORKDIR /src
COPY patches/res_pjsip_rtp_timeout_audio.patch /src/
COPY --from=rtp /src/res_rtp_asterisk.so /tmp/thu-tu-sau-tang-rtp
COPY --chmod=755 fetch-verified.sh /usr/local/bin/fetch-verified
RUN sed -i 's/\r$//' /usr/local/bin/fetch-verified
RUN set -eu; \
    apk list -I asterisk asterisk-dev | grep -Eq '^asterisk-22\.9\.0-r[0-9]+ ' \
        && apk list -I asterisk-dev | grep -Eq '^asterisk-dev-22\.9\.0-r[0-9]+ ' \
        || { echo "Gói asterisk/asterisk-dev không phải 22.9.0: $(apk list -I asterisk asterisk-dev)" >&2; exit 1; }; \
    ast=https://raw.githubusercontent.com/asterisk/asterisk/22.9.0; \
    fetch-verified res_pjsip_sdp_rtp.c 8d29b696ef5897db56b4a043aed54e9eca7e932cde1c24404442cee931c2d805 \
        "$ast/res/res_pjsip_sdp_rtp.c" "https://codeload.github.com/asterisk/asterisk/tar.gz/refs/tags/22.9.0#asterisk-22.9.0/res/res_pjsip_sdp_rtp.c"; \
    patch -p1 --forward --fuzz=0 res_pjsip_sdp_rtp.c < res_pjsip_rtp_timeout_audio.patch; \
    if gcc -dM -E -x c /dev/null | grep -q '#define __BYTE_ORDER__ __ORDER_LITTLE_ENDIAN__'; then \
        endian='-DPJ_IS_LITTLE_ENDIAN=1 -DPJ_IS_BIG_ENDIAN=0'; else endian='-DPJ_IS_LITTLE_ENDIAN=0 -DPJ_IS_BIG_ENDIAN=1'; fi; \
    gcc -shared -fPIC -O2 -pthread $endian -DAST_MODULE="\"res_pjsip_sdp_rtp\"" \
        -DAST_MODULE_SELF_SYM="__internal_res_pjsip_sdp_rtp_self" \
        -o res_pjsip_sdp_rtp.so res_pjsip_sdp_rtp.c -lpjsip -lpjmedia -lpj; \
    nm -D --undefined-only /usr/lib/asterisk/modules/res_pjsip_sdp_rtp.so | awk '{print $2}' | sort -u > pkg.syms; \
    nm -D --undefined-only res_pjsip_sdp_rtp.so | awk '{print $2}' | sort -u > new.syms; \
    if comm -13 pkg.syms new.syms | grep -q .; then echo "Mô-đun mới có ký hiệu không có trong gói:" >&2; comm -13 pkg.syms new.syms >&2; exit 1; fi; \
    readelf -d /usr/lib/asterisk/modules/res_pjsip_sdp_rtp.so | grep NEEDED | sort > pkg.needed; \
    readelf -d res_pjsip_sdp_rtp.so | grep NEEDED | sort > new.needed; \
    diff pkg.needed new.needed

# Dựng lại chan_pjsip.so với bản vá tin trong hội thoại (patches/chan_pjsip_message_outside_dialog.patch).
# MESSAGE chuyển trong cuộc gọi được gửi như giao dịch riêng: máy nhận đã đứt mạng không làm 408 của
# hộp thoại kết thúc cuộc gọi. Dây SIP giữ nguyên; 481 thật vẫn kết thúc cuộc gọi. Mô-đun gồm ba tệp
# nguồn như Asterisk; ghim SHA-256 từng tệp, bản vá phải khớp hoàn toàn (fuzz 0).
# Phụ thuộc vào tầng sdp để buộc BuildKit đợi, tránh hai tầng cùng tải GitHub.
FROM ${BUILD_FROM} AS chan
RUN apk add --no-cache asterisk~22.9.0 asterisk-dev~22.9.0 pjproject-dev openssl-dev gcc musl-dev patch binutils
WORKDIR /src
COPY patches/chan_pjsip_message_outside_dialog.patch /src/
COPY --from=sdp /src/res_pjsip_sdp_rtp.so /tmp/thu-tu-sau-tang-sdp
COPY --chmod=755 fetch-verified.sh /usr/local/bin/fetch-verified
RUN sed -i 's/\r$//' /usr/local/bin/fetch-verified
RUN set -eu; \
    apk list -I asterisk asterisk-dev | grep -Eq '^asterisk-22\.9\.0-r[0-9]+ ' \
        && apk list -I asterisk-dev | grep -Eq '^asterisk-dev-22\.9\.0-r[0-9]+ ' \
        || { echo "Gói asterisk/asterisk-dev không phải 22.9.0: $(apk list -I asterisk asterisk-dev)" >&2; exit 1; }; \
    ast=https://raw.githubusercontent.com/asterisk/asterisk/22.9.0; \
    fa=https://codeload.github.com/asterisk/asterisk/tar.gz/refs/tags/22.9.0; \
    mkdir -p pjsip/include; \
    fetch-verified chan_pjsip.c 4ed124e6e088f9dfeabd06887a4693d7d53b2121d0cc6bac8e6821e0cf2945ea \
        "$ast/channels/chan_pjsip.c" "$fa#asterisk-22.9.0/channels/chan_pjsip.c"; \
    fetch-verified pjsip/include/chan_pjsip.h 59d439f5096f3bac556a2c7aee5f8b36a368fc51fc478385898743c0f5e32a74 \
        "$ast/channels/pjsip/include/chan_pjsip.h" "$fa#asterisk-22.9.0/channels/pjsip/include/chan_pjsip.h"; \
    fetch-verified pjsip/include/dialplan_functions.h ecc5a2284f4a471f26caa823b48fef2218509cf62944a5d759a0d478b20be44d \
        "$ast/channels/pjsip/include/dialplan_functions.h" "$fa#asterisk-22.9.0/channels/pjsip/include/dialplan_functions.h"; \
    fetch-verified pjsip/include/cli_functions.h 9a350a4ef369de6d99eaf742e063ce384dc2c45a1a07e3b275f8f21ee3b7dc5f \
        "$ast/channels/pjsip/include/cli_functions.h" "$fa#asterisk-22.9.0/channels/pjsip/include/cli_functions.h"; \
    fetch-verified pjsip/dialplan_functions.c c163470ae19a8b56599656729f96da1153ce20b35dd5174dcba31b7cbbae0a6a \
        "$ast/channels/pjsip/dialplan_functions.c" "$fa#asterisk-22.9.0/channels/pjsip/dialplan_functions.c"; \
    fetch-verified pjsip/cli_commands.c 941cf503d205b22f38945276f601469f679c2cde4a21acefb3dbb5e9a65771af \
        "$ast/channels/pjsip/cli_commands.c" "$fa#asterisk-22.9.0/channels/pjsip/cli_commands.c"; \
    patch -p1 --forward --fuzz=0 chan_pjsip.c < chan_pjsip_message_outside_dialog.patch; \
    if gcc -dM -E -x c /dev/null | grep -q '#define __BYTE_ORDER__ __ORDER_LITTLE_ENDIAN__'; then \
        endian='-DPJ_IS_LITTLE_ENDIAN=1 -DPJ_IS_BIG_ENDIAN=0'; else endian='-DPJ_IS_LITTLE_ENDIAN=0 -DPJ_IS_BIG_ENDIAN=1'; fi; \
    gcc -shared -fPIC -O2 -pthread $endian -DAST_MODULE="\"chan_pjsip\"" \
        -DAST_MODULE_SELF_SYM="__internal_chan_pjsip_self" \
        -o chan_pjsip.so chan_pjsip.c pjsip/dialplan_functions.c pjsip/cli_commands.c \
        -lpjsip-ua -lpjsip-simple -lpjsip -lpjmedia -lpj; \
    nm -D --undefined-only /usr/lib/asterisk/modules/chan_pjsip.so | awk '{print $2}' | sort -u > pkg.syms; \
    nm -D --undefined-only chan_pjsip.so | awk '{print $2}' | sort -u > new.syms; \
    # Ký hiệu mới chỉ được phép lấy từ libpjsip (pjsip_endpt_send_request, pjsip_tx_data_set_transport).
    nm -D --defined-only /usr/lib/libpjsip.so.2 | awk '{print $3}' | sort -u > libpjsip.syms; \
    if comm -13 pkg.syms new.syms | comm -23 - libpjsip.syms | grep -q .; then \
        echo "Mô-đun mới có ký hiệu không có trong gói hoặc libpjsip:" >&2; \
        comm -13 pkg.syms new.syms | comm -23 - libpjsip.syms >&2; exit 1; \
    fi; \
    readelf -d /usr/lib/asterisk/modules/chan_pjsip.so | grep NEEDED | sort > pkg.needed; \
    readelf -d chan_pjsip.so | grep NEEDED | sort > new.needed; \
    diff pkg.needed new.needed

FROM ${BUILD_FROM}
ENV TZ=Asia/Ho_Chi_Minh
RUN apk add --no-cache asterisk asterisk-srtp asterisk-opus python3 py3-google-auth py3-requests py3-cryptography tzdata \
    && ln -sf "/usr/share/zoneinfo/$TZ" /etc/localtime
COPY --from=opus /src/res_format_attr_opus.so /src/codec_opus_open_source.so /usr/lib/asterisk/modules/
COPY --from=rtp /src/res_rtp_asterisk.so /usr/lib/asterisk/modules/res_rtp_asterisk.so
COPY --from=sdp /src/res_pjsip_sdp_rtp.so /usr/lib/asterisk/modules/res_pjsip_sdp_rtp.so
COPY --from=chan /src/chan_pjsip.so /usr/lib/asterisk/modules/chan_pjsip.so
RUN grep -q 'RTP NAT STUN' /usr/lib/asterisk/modules/res_rtp_asterisk.so \
 && grep -q 'RTP NAT relearn' /usr/lib/asterisk/modules/res_rtp_asterisk.so \
 && grep -q 'bộ đệm nhận UDP' /usr/lib/asterisk/modules/res_rtp_asterisk.so
RUN grep -q 'Tin trong hội thoại không được máy nhận xác nhận' /usr/lib/asterisk/modules/chan_pjsip.so
RUN test -f /usr/lib/asterisk/modules/chan_pjsip.so \
    && test -f /usr/lib/asterisk/modules/res_pjsip_registrar.so \
    && test -f /usr/lib/asterisk/modules/res_srtp.so \
    && test -f /usr/lib/asterisk/modules/func_devstate.so \
    && test -f /usr/lib/asterisk/modules/func_jitterbuffer.so \
    && test -f /usr/lib/asterisk/modules/cdr_sqlite3_custom.so \
    && python3 -c "import sqlite3"
HEALTHCHECK --interval=30s --timeout=5s CMD asterisk -C /run/voip-server/asterisk.conf -rx "core waitfullybooted" || exit 1
COPY run.py targets.py services.py admin.py autoconf.py tls.py /
COPY --chmod=755 push.py /push.py
# /push.py chạy trực tiếp bằng shebang: bản sao chép từ Windows (CRLF) sẽ làm AGI hỏng.
RUN sed -i 's/\r$//' /push.py
ENTRYPOINT ["python3", "/run.py"]
