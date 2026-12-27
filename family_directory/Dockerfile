ARG BUILD_FROM=alpine:3.24
FROM ${BUILD_FROM}
# py3-zxing-cpp chỉ dùng cho kiểm thử giải mã QR (test_server.py); add-on không gọi tới nó.
RUN apk add --no-cache python3 py3-flask py3-pillow py3-waitress py3-qrcode py3-zxing-cpp
WORKDIR /app
COPY server.py live.py /app/
COPY templates /app/templates
ENTRYPOINT ["python3", "/app/server.py"]
