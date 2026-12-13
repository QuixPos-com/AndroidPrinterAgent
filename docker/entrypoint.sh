#!/usr/bin/env bash
set -euo pipefail

CACHE_DIRS=(
  /cache
  /cache/gradle
  /cache/npm
  /cache/home
  /workspace/node_modules
)

# If invoked as root with HOST_UID/HOST_GID, ensure cache volumes and passwd
# entry match the host user so build outputs on the bind mount are host-owned
# and Java's `user.home` resolves to a writable directory.
if [ "$(id -u)" = "0" ] && [ -n "${HOST_UID:-}" ] && [ -n "${HOST_GID:-}" ] && [ "${HOST_UID}" != "0" ]; then
  for dir in "${CACHE_DIRS[@]}"; do
    mkdir -p "$dir"
    owner="$(stat -c '%u:%g' "$dir")"
    if [ "$owner" != "${HOST_UID}:${HOST_GID}" ]; then
      chown -R "${HOST_UID}:${HOST_GID}" "$dir"
    fi
  done

  existing_user="$(getent passwd "${HOST_UID}" | cut -d: -f1 || true)"
  if [ -n "$existing_user" ]; then
    usermod -d /cache/home "$existing_user" >/dev/null 2>&1 || true
    target_user="$existing_user"
  else
    if ! getent group "${HOST_GID}" >/dev/null 2>&1; then
      groupadd -g "${HOST_GID}" -o builder >/dev/null 2>&1 || true
    fi
    useradd -u "${HOST_UID}" -g "${HOST_GID}" -o -d /cache/home -M -s /bin/bash builder >/dev/null 2>&1 || true
    target_user="builder"
  fi

  export HOME=/cache/home
  export USER="$target_user"
  exec setpriv --reuid="${HOST_UID}" --regid="${HOST_GID}" --clear-groups "$0" "$@"
fi

export HOME="${HOME:-/cache/home}"
mkdir -p "${GRADLE_USER_HOME:-/cache/gradle}" "${npm_config_cache:-/cache/npm}" "$HOME"

# Keep Linux node_modules inside the container's named volume in sync with
# package.json, package-lock.json, and optional patches/.
compute_deps_hash() {
  {
    sha256sum /workspace/package.json /workspace/package-lock.json
    if [ -d /workspace/patches ]; then
      find /workspace/patches -type f | LC_ALL=C sort | xargs -r sha256sum
    fi
  } | sha256sum | awk '{print $1}'
}

DEPS_HASH_FILE="/workspace/node_modules/.docker-deps-hash"
CURRENT_HASH="$(compute_deps_hash)"
STORED_HASH=""
if [ -f "$DEPS_HASH_FILE" ]; then
  STORED_HASH="$(cat "$DEPS_HASH_FILE" 2>/dev/null || true)"
fi

if [ "$CURRENT_HASH" != "$STORED_HASH" ] || [ ! -d /workspace/node_modules/.bin ]; then
  echo "[docker-build] Installing Linux node_modules (npm ci --prefer-offline)..."
  npm ci --prefer-offline
  echo "$CURRENT_HASH" > "$DEPS_HASH_FILE"
else
  echo "[docker-build] Linux node_modules up to date (cached)."
fi

if [ -f /workspace/android/gradlew ] && [ ! -x /workspace/android/gradlew ]; then
  chmod +x /workspace/android/gradlew || true
fi

exec "$@"
