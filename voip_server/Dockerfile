ARG BUILD_FROM=alpine:3.24
FROM ${BUILD_FROM}
ENV TZ=Asia/Ho_Chi_Minh
RUN apk add --no-cache asterisk asterisk-srtp python3 py3-google-auth py3-requests tzdata \
    && ln -sf "/usr/share/zoneinfo/$TZ" /etc/localtime \
    && test -f /usr/lib/asterisk/modules/chan_pjsip.so \
    && test -f /usr/lib/asterisk/modules/res_pjsip_registrar.so \
    && test -f /usr/lib/asterisk/modules/res_srtp.so
HEALTHCHECK --interval=30s --timeout=5s CMD asterisk -C /run/voip-server/asterisk.conf -rx "core waitfullybooted" || exit 1
COPY run.py /run.py
COPY --chmod=755 push.py /push.py
ENTRYPOINT ["python3", "/run.py"]
