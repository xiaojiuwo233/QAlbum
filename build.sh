#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$PROJECT_DIR"

ANDROID_STUDIO_JBR="${ANDROID_STUDIO_JBR:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"

usage() {
  cat <<'EOF'
Usage:
  ./build.sh [command] [gradle args...]

Commands:
  debug      Build debug APK. This is the default.
  release    Build release APK with the current Gradle signing config.
  install    Build and install debug APK to a connected device.
  rebuild    Clean, then build debug APK.
  clean      Run Gradle clean.
  lint       Run Android lint for the app module.
  test       Run debug unit tests.
  help       Show this help.

Examples:
  ./build.sh
  ./build.sh rebuild
  ./build.sh install
  ./build.sh debug --info
EOF
}

COMMAND="${1:-debug}"
if [[ $# -gt 0 ]]; then
  shift
fi

case "$COMMAND" in
  debug)
    TASKS=(assembleDebug)
    ;;
  release)
    TASKS=(assembleRelease)
    ;;
  install)
    TASKS=(installDebug)
    ;;
  rebuild)
    TASKS=(clean assembleDebug)
    ;;
  clean)
    TASKS=(clean)
    ;;
  lint)
    TASKS=(:app:lint)
    ;;
  test)
    TASKS=(testDebugUnitTest)
    ;;
  help|-h|--help)
    usage
    exit 0
    ;;
  *)
    TASKS=("$COMMAND")
    ;;
esac

# 没有指定 JAVA_HOME 时用 Android Studio 自带的
if [[ -z "${JAVA_HOME:-}" && -x "$ANDROID_STUDIO_JBR/bin/java" ]]; then
  export JAVA_HOME="$ANDROID_STUDIO_JBR"
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  echo "[build] JAVA_HOME=$JAVA_HOME"
fi

echo "[build] Running: ./gradlew ${TASKS[*]} $*"
./gradlew "${TASKS[@]}" "$@"

DEBUG_APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
RELEASE_APK="$PROJECT_DIR/app/build/outputs/apk/release/app-release.apk"

if [[ " ${TASKS[*]} " == *" assembleDebug "* && -f "$DEBUG_APK" ]]; then
  echo "[build] Debug APK: $DEBUG_APK"
fi

if [[ " ${TASKS[*]} " == *" assembleRelease "* && -f "$RELEASE_APK" ]]; then
  echo "[build] Release APK: $RELEASE_APK"
  commit_time="$(git -C "$PROJECT_DIR" log -1 --format=%ct 2>/dev/null || true)"
  base_version="$(sed -n 's/^val baseVersionName = "\(.*\)".*/\1/p' "$PROJECT_DIR/app/build.gradle.kts" | tr -d '\r')"
  if [[ -n "$commit_time" && -n "$base_version" ]]; then
    echo "[build] Release tag: $((commit_time / 60))-$base_version"
  fi
fi
