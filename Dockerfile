# syntax=docker/dockerfile:1.7

# =============================================================================
# Stage 1 — Frontend Vue 3 + TypeScript + Tailwind 4 build
# =============================================================================
FROM node:24-slim AS frontend-builder
WORKDIR /src/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

# =============================================================================
# Stage 2 — Backend Java 25 / Spring Boot 4 / Flyway / jOOQ Fat JAR build
# =============================================================================
FROM maven:3.9-eclipse-temurin-25 AS backend-builder
WORKDIR /src/backend
COPY backend/pom.xml ./
RUN mvn -B -DskipTests dependency:go-offline || true
COPY backend/src ./src
COPY --from=frontend-builder /src/frontend/dist ./src/main/resources/static/
RUN mvn -B package -DskipTests

# =============================================================================
# Stage 3 — Unified Runtime Image (JRE 25 Noble + Calibre CLI + FFmpeg + Kepubify)
# =============================================================================
FROM eclipse-temurin:25-jre-noble AS runtime

ARG TARGETARCH
ARG KEPUBIFY_VERSION=v4.0.4
ARG KEPUBIFY_SHA256_AMD64=37d7628d26c5c906f607f24b36f781f306075e7073a6fe7820a751bb60431fc5
ARG KEPUBIFY_SHA256_ARM64=5a15b8f6f6a96216c69330601bca29638cfee50f7bf48712795cff88ae2d03a3

LABEL org.opencontainers.image.title="Yolk" \
      org.opencontainers.image.description="Unified self-hosted ebooks, comics, audiobooks and podcasts platform" \
      org.opencontainers.image.licenses="Apache-2.0"

ENV DEBIAN_FRONTEND=noninteractive \
    PUID=1000 \
    PGID=1000 \
    TZ=UTC \
    YOLK_PORT=8080 \
    YOLK_CONFIG_DIR=/config \
    YOLK_LIBRARIES_DIR=/libraries \
    YOLK_INGEST_DIR=/ingest \
    YOLK_DOWNLOADS_DIR=/downloads \
    CALIBRE_CONFIG_DIR=/config/calibre \
    QT_QPA_PLATFORM=offscreen

# 1. Runtime media, archive and Calibre CLI system libraries
RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates \
      curl \
      gosu \
      tzdata \
      binutils \
      ffmpeg \
      libarchive-tools \
      7zip \
      xz-utils \
      xdg-utils \
      libgl1 \
      libegl1 \
      libopengl0 \
      libfontconfig1 \
      libfreetype6 \
      libxcb-cursor0 \
      libxcb-xinerama0 \
      libxkbcommon0 \
      libnss3 \
      libdbus-1-3 \
      libxcomposite1 \
      libxdamage1 \
      libxrandr2 \
      libxtst6 \
      libasound2t64 \
    && rm -rf /var/lib/apt/lists/*

# 2. Install Kepubify v4.0.4 (MIT, multi-arch, SHA-256 verified)
RUN set -eux; \
    case "${TARGETARCH:-amd64}" in \
      amd64) KEP_BIN="kepubify-linux-64bit"; KEP_SHA="${KEPUBIFY_SHA256_AMD64}" ;; \
      arm64) KEP_BIN="kepubify-linux-arm64"; KEP_SHA="${KEPUBIFY_SHA256_ARM64}" ;; \
      *) echo "Unsupported TARGETARCH: ${TARGETARCH}"; exit 1 ;; \
    esac; \
    curl -fsSL "https://github.com/pgaskin/kepubify/releases/download/${KEPUBIFY_VERSION}/${KEP_BIN}" -o /usr/local/bin/kepubify; \
    echo "${KEP_SHA}  /usr/local/bin/kepubify" | sha256sum -c -; \
    chmod 0755 /usr/local/bin/kepubify; \
    kepubify --version

# 3. Install official Calibre CLI into /opt/calibre (ADR-01: always bundled, zero host Python required)
ARG CALIBRE_VERSION=""
RUN set -eux; \
    ARCH="${TARGETARCH:-$(dpkg --print-architecture)}"; \
    case "${ARCH}" in \
      amd64) CAL_ARCH="x86_64" ;; \
      arm64) CAL_ARCH="arm64" ;; \
      *) echo "Unsupported architecture: ${ARCH}"; exit 1 ;; \
    esac; \
    if [ -n "${CALIBRE_VERSION}" ]; then \
      CAL_VER="${CALIBRE_VERSION}"; \
    else \
      CAL_TAG="$(curl -fsSLI -o /dev/null -w '%{url_effective}' https://github.com/kovidgoyal/calibre/releases/latest | sed 's#.*/tag/##')"; \
      CAL_VER="${CAL_TAG#v}"; \
    fi; \
    mkdir -p /opt/calibre; \
    curl -fsSL "https://github.com/kovidgoyal/calibre/releases/download/v${CAL_VER}/calibre-${CAL_VER}-${CAL_ARCH}.txz" -o /tmp/calibre.txz; \
    tar -xJf /tmp/calibre.txz -C /opt/calibre; \
    rm -f /tmp/calibre.txz; \
    for bin in ebook-convert ebook-polish ebook-meta calibredb; do \
      ln -sf "/opt/calibre/${bin}" "/usr/local/bin/${bin}"; \
    done; \
    ebook-convert --version; \
    ebook-polish --version

# 4. Application artifacts & notices
WORKDIR /app
COPY --from=backend-builder /src/backend/target/yolk.jar /app/yolk.jar
COPY docker/entrypoint.sh /app/entrypoint.sh
COPY LICENSE THIRD_PARTY_NOTICES.md /app/
RUN chmod 0755 /app/entrypoint.sh \
    && if [ ! -x /usr/bin/7zz ] && [ -x /usr/bin/7z ]; then ln -sf /usr/bin/7z /usr/local/bin/7zz; fi \
    && mkdir -p /config /libraries /ingest /downloads

EXPOSE 8080
VOLUME ["/config", "/libraries", "/ingest", "/downloads"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=25s --retries=3 \
  CMD ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/yolk.jar", "healthcheck"]

ENTRYPOINT ["/app/entrypoint.sh"]
