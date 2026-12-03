ARG BUILD_FROM=alpine:3.24
FROM ${BUILD_FROM}
RUN apk add --no-cache python3 py3-flask py3-pillow py3-waitress
WORKDIR /app
COPY server.py /app/
COPY templates /app/templates
ENTRYPOINT ["python3", "/app/server.py"]
