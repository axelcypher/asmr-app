# Erwartet die fertige Distribution aus `./gradlew :server:installDist` (siehe .github/workflows/server.yml).
FROM denoland/deno:bin-2.9.7 AS deno

FROM eclipse-temurin:21-jre-noble

ARG YTDLP_VERSION=2026.12.12
# Zeile yt-dlp_linux aus SHA2-256SUMS des Releases, mit jeder neuen Version anzupassen.
ARG YTDLP_SHA256=57fb976d662123be366065e364f0f4a8924007c2988c7b1ca3b309201333cc7a
ARG GALLERYDL_VERSION=1.32.23

# ffmpeg: Audio extrahieren und Thumbnails konvertieren; deno: JS-Runtime, die yt-dlp für YouTube braucht.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg curl ca-certificates python3-venv \
 && rm -rf /var/lib/apt/lists/*
RUN curl -fsSL -o /usr/local/bin/yt-dlp \
      "https://github.com/yt-dlp/yt-dlp/releases/download/${YTDLP_VERSION}/yt-dlp_linux" \
 && echo "${YTDLP_SHA256}  /usr/local/bin/yt-dlp" | sha256sum -c - \
 && chmod 755 /usr/local/bin/yt-dlp
# gallery-dl: Beiträge von Patreon und Fansly. Lädt Streams über das Python-Modul von yt-dlp.
RUN python3 -m venv /opt/gallery-dl \
 && /opt/gallery-dl/bin/pip install --no-cache-dir "gallery-dl==${GALLERYDL_VERSION}" "yt-dlp==${YTDLP_VERSION}" \
 && ln -s /opt/gallery-dl/bin/gallery-dl /usr/local/bin/gallery-dl
COPY --from=deno /deno /usr/local/bin/deno

RUN install -d -o 1000 -g 1000 /data /media
COPY build/install/asmr-server /opt/asmr-server

# Die Hälfte des Container-Limits für Java, der Rest für ffmpeg, yt-dlp und gallery-dl.
ENV ASMR_PORT=8080 \
    ASMR_DATA_DIR=/data \
    ASMR_MEDIA_DIR=/media \
    XDG_CACHE_HOME=/data/.cache \
    JAVA_OPTS="-XX:MaxRAMPercentage=50 --enable-native-access=ALL-UNNAMED"

USER 1000:1000
EXPOSE 8080
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD curl -fs http://127.0.0.1:8080/health || exit 1

ENTRYPOINT ["/opt/asmr-server/bin/asmr-server"]
