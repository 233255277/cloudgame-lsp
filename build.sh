#!/usr/bin/env bash
# 构建 legacy release APK（= ./gradlew --no-daemon :app:assembleRelease）
# 透传额外参数：bash build.sh -PmodVersionCode=2 -PmodVersionName=1.0.1
set -euo pipefail
cd "$(dirname "$0")"

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"

# 本机默认 java 可能指向只有 JRE、没有 javac 的 JDK，AGP 会报
# "Toolchain installation ... does not provide required capabilities: [JAVA_COMPILER]"。
# 这里自动挑一个带 javac 的 JDK 17+：优先已设置的 JAVA_HOME，其次 PATH 上的 javac，再扫 /usr/lib/jvm。
pick_jdk() {
  local candidate javac_home version
  javac_home=""
  if command -v javac >/dev/null 2>&1; then
    javac_home="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
  fi
  for candidate in \
    "${JAVA_HOME:-}" \
    "$javac_home" \
    /usr/lib/jvm/java-17-openjdk-* \
    /usr/lib/jvm/java-17* \
    /usr/lib/jvm/java-21-openjdk-* \
    /usr/lib/jvm/java-21*; do
    [ -n "$candidate" ] || continue
    [ -x "$candidate/bin/javac" ] || continue
    version="$("$candidate/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n 1 || true)"
    if [ -n "$version" ] && [ "$version" -ge 17 ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  done
  return 1
}

if JDK_HOME="$(pick_jdk)"; then
  export JAVA_HOME="$JDK_HOME"
  export PATH="$JAVA_HOME/bin:$PATH"
else
  echo "警告: 没找到带 javac 的 JDK 17+，请手动 export JAVA_HOME=<jdk17>（例如 /usr/lib/jvm/java-17-openjdk-arm64）" >&2
fi
echo "JAVA_HOME: ${JAVA_HOME:-<未设置>}"
echo "JAVA: $(java -version 2>&1 | sed -n '1p')"
echo "ANDROID_HOME: $ANDROID_HOME"

if [ ! -f local.properties ] && [ -d "$ANDROID_HOME" ]; then
  printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
fi

[ -f ./gradlew ] || { echo "找不到 gradlew，请先运行: bash scripts/bootstrap.sh" >&2; exit 1; }
[ -d "$ANDROID_HOME" ] || { echo "找不到 Android SDK: $ANDROID_HOME（先运行 scripts/bootstrap.sh）" >&2; exit 1; }

GRADLE_CMD=(./gradlew)
if [ ! -x ./gradlew ]; then
  echo "gradlew 没有可执行权限，改用 bash ./gradlew" >&2
  GRADLE_CMD=(bash ./gradlew)
fi

echo "构建: :app:assembleRelease"
echo

"${GRADLE_CMD[@]}" --no-daemon --console=plain :app:assembleRelease "$@"

echo
echo "构建完成，release 产物："
shopt -s nullglob
found=0
for f in app/build/outputs/apk/*/release/*.apk app/build/outputs/apk/release/*.apk; do
  found=1
  printf '  %s  (%s)\n' "$f" "$(du -h "$f" | cut -f1)"
done
shopt -u nullglob
if [ "$found" = "0" ]; then
  echo "  （没找到 APK，请检查上方 Gradle 输出）" >&2
  exit 1
fi
echo
echo "下一步校验: bash scripts/verify-apk.sh"
