ARG BUILD_FROM=alpine:3.24

# Biên dịch lại hai mô-đun Opus. Asterisk không có cấu hình nào cho fmtp Opus: bản gốc luôn
# trả lời không FEC, không DTX, không giới hạn bitrate. Mã nguồn được ghim bằng SHA-256.
FROM ${BUILD_FROM} AS opus
RUN apk add --no-cache asterisk-dev gcc musl-dev opus-dev util-linux-dev
WORKDIR /src
RUN set -eu; \
    ast=https://raw.githubusercontent.com/asterisk/asterisk/22.9.0; \
    traud=https://raw.githubusercontent.com/traud/asterisk-opus/a959f072d3f364be983dd27e6e250b038aaef747/codecs; \
    wget -q "$ast/res/res_format_attr_opus.c" "$traud/codec_opus_open_source.c" "$traud/ex_opus.h"; \
    printf '%s  %s\n' \
        1a9b13f3c181e9409faa21592cf9be5858a9aee1cd3369c448ae9aff8cce24f3 res_format_attr_opus.c \
        b35e8917fb42cb371e8ef37a45a46aca3988130ebc38b7b8c0ff533d65756bba codec_opus_open_source.c \
        4cfd088a445233ae0c9b7d823d7918dd2561cbaf7e2f458d5f4c552fe8f504f3 ex_opus.h | sha256sum -c -; \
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

FROM ${BUILD_FROM}
ENV TZ=Asia/Ho_Chi_Minh
RUN apk add --no-cache asterisk asterisk-srtp asterisk-opus python3 py3-google-auth py3-requests tzdata \
    && ln -sf "/usr/share/zoneinfo/$TZ" /etc/localtime
COPY --from=opus /src/res_format_attr_opus.so /src/codec_opus_open_source.so /usr/lib/asterisk/modules/
RUN test -f /usr/lib/asterisk/modules/chan_pjsip.so \
    && test -f /usr/lib/asterisk/modules/res_pjsip_registrar.so \
    && test -f /usr/lib/asterisk/modules/res_srtp.so \
    && test -f /usr/lib/asterisk/modules/func_devstate.so \
    && test -f /usr/lib/asterisk/modules/func_jitterbuffer.so \
    && test -f /usr/lib/asterisk/modules/cdr_sqlite3_custom.so \
    && python3 -c "import sqlite3"
HEALTHCHECK --interval=30s --timeout=5s CMD asterisk -C /run/voip-server/asterisk.conf -rx "core waitfullybooted" || exit 1
COPY run.py targets.py services.py admin.py /
COPY --chmod=755 push.py /push.py
# /push.py chạy trực tiếp bằng shebang: bản sao chép từ Windows (CRLF) sẽ làm AGI hỏng.
RUN sed -i 's/\r$//' /push.py
ENTRYPOINT ["python3", "/run.py"]
