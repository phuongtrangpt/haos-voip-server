ARG BUILD_FROM=alpine:3.24
FROM ${BUILD_FROM}
RUN apk add --no-cache asterisk python3 \
    && test -f /usr/lib/asterisk/modules/chan_pjsip.so \
    && test -f /usr/lib/asterisk/modules/res_pjsip_registrar.so
HEALTHCHECK --interval=30s --timeout=5s CMD asterisk -C /run/voip-server/asterisk.conf -rx "core waitfullybooted" || exit 1
COPY run.py /run.py
ENTRYPOINT ["python3", "/run.py"]
