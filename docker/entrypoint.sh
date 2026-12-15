#!/usr/bin/env bash
set -euo pipefail

PUID="${PUID:-1000}"
PGID="${PGID:-1000}"
YOLK_CONFIG_DIR="${YOLK_CONFIG_DIR:-/config}"
CALIBRE_CONFIG_DIR="${CALIBRE_CONFIG_DIR:-${YOLK_CONFIG_DIR}/calibre}"
export CALIBRE_CONFIG_DIR

# Fast-path embedded CLI subcommands
if [[ "${1:-}" =~ ^(healthcheck|db-check|db-repair|backup)$ ]]; then
  exec java --enable-native-access=ALL-UNNAMED -jar /app/yolk.jar "$@"
fi

# Strip Qt6 .note.ABI-tag if running on Linux kernel < 6.0 (ADR-01 / CWA pattern)
patch_qt6_if_needed() {
  local sentinel="/opt/calibre/.qt6_patched"
  if [[ -f "$sentinel" ]] || [[ ! -d /opt/calibre/lib ]]; then
    return 0
  fi
  local kver major
  kver="$(uname -r)"
  major="${kver%%.*}"
  if [[ "$major" =~ ^[0-9]+$ ]] && (( major < 6 )); then
    echo "[yolk] Linux kernel ${kver} (< 6.0) detected — stripping Qt6 .note.ABI-tag for Calibre CLI compatibility"
    for so in /opt/calibre/lib/libQt6*.so*; do
      if [[ -f "$so" && ! -L "$so" ]]; then
        strip --remove-section=.note.ABI-tag "$so" 2>/dev/null || true
      fi
    done
    touch "$sentinel" 2>/dev/null || true
  fi
}

# Prepare runtime directories inside /config (never chown -R large media libraries)
mkdir -p \
  "${YOLK_CONFIG_DIR}/backups" \
  "${YOLK_CONFIG_DIR}/cache" \
  "${CALIBRE_CONFIG_DIR}/plugins" \
  "${YOLK_CONFIG_DIR}/covers" \
  "${YOLK_CONFIG_DIR}/fonts" \
  "${YOLK_CONFIG_DIR}/icons" \
  "${YOLK_CONFIG_DIR}/logs"

JVM_FLAGS=(
  "-XX:+UseShenandoahGC"
  "-XX:ShenandoahGCHeuristics=compact"
  "-XX:+UseCompactObjectHeaders"
  "-XX:+UseStringDeduplication"
  "--enable-native-access=ALL-UNNAMED"
  "-XX:MaxRAMPercentage=${YOLK_MAX_RAM_PERCENTAGE:-70.0}"
  "-Djava.security.egd=file:/dev/./urandom"
)

# Append optional user-defined JAVA_OPTS
if [[ -n "${JAVA_OPTS:-}" ]]; then
  # shellcheck disable=SC2206
  EXTRA_OPTS=(${JAVA_OPTS})
  JVM_FLAGS+=("${EXTRA_OPTS[@]}")
fi

if [[ "$(id -u)" -eq 0 ]]; then
  patch_qt6_if_needed

  # Ensure group exists for PGID
  if ! getent group "${PGID}" >/dev/null 2>&1; then
    groupadd --gid "${PGID}" yolk
  fi

  # Ensure user exists for PUID (Ubuntu 24.04 Noble ships uid 1000 as 'ubuntu')
  if ! getent passwd "${PUID}" >/dev/null 2>&1; then
    useradd --uid "${PUID}" --gid "${PGID}" --no-create-home --home-dir "${YOLK_CONFIG_DIR}" --shell /usr/sbin/nologin yolk
  fi

  chown -R "${PUID}:${PGID}" "${YOLK_CONFIG_DIR}"
  for dir in "${YOLK_LIBRARIES_DIR:-/libraries}" "${YOLK_INGEST_DIR:-/ingest}" "${YOLK_DOWNLOADS_DIR:-/downloads}"; do
    if [[ ! -d "$dir" ]]; then
      mkdir -p "$dir"
      chown "${PUID}:${PGID}" "$dir"
    fi
  done

  export HOME="${YOLK_CONFIG_DIR}"
  export XDG_CACHE_HOME="${YOLK_CONFIG_DIR}/cache"
  export XDG_CONFIG_HOME="${YOLK_CONFIG_DIR}"
  exec gosu "${PUID}:${PGID}" java "${JVM_FLAGS[@]}" -jar /app/yolk.jar "$@"
else
  export HOME="${YOLK_CONFIG_DIR}"
  export XDG_CACHE_HOME="${YOLK_CONFIG_DIR}/cache"
  export XDG_CONFIG_HOME="${YOLK_CONFIG_DIR}"
  exec java "${JVM_FLAGS[@]}" -jar /app/yolk.jar "$@"
fi
