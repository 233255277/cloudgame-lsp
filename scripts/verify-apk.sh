#!/usr/bin/env bash
# 校验 legacy release APK：
#   1) 签名：apksigner verify 通过、v2 签名生效、证书 CN=CG LSP（本工程独立 key）
#   2) badging：包名 / versionName / versionCode / minSdk 26 / targetSdk 35 / 应用名 / 启动 Activity
#   3) assets/xposed_init -> com.dsh.cloudgame.lsp.XposedEntry
#   4) manifest meta-data：xposedmodule / xposeddescription / xposedminversion=93 / xposedscope / xposedsharedprefs
#   5) 编译后的 xposed_scope 资源含 5 个作用域包（4 个云游戏客户端 + 米游社）
#   6) APK 未打包 Xposed API；只读 Provider（PrefsProvider / authority / exported）；assets/xposed_init 存在；
#      dex 内含 3 个分组 Hook 类、11 个功能开关 key（功能 ID + 迁移回退）、5 个作用域常量、
#      per-scope 配置/判定方法（含 isFeatureForScope）与云·终末地专用功能数组 ENDFIELD_FEATURE_KEYS
#   7) 文件大小与 sha256
#
# 版本号从根工程 gradle.properties 的 modVersionCode / modVersionName 读取（改版本只需改 gradle.properties）。
# 工具探测顺序：ARM64 静态工具（默认 ARM64_BUILD_TOOLS 为空，可用环境变量指定）→ SDK build-tools → PATH，
# 每个候选都用 `version`/`--version`/`-v`/`help` 探针确认真能执行（aarch64 主机上 SDK build-tools 的
# aapt/aapt2 是 x86_64，直接执行会 exec format error / Syntax error，不能只看 -x 权限）。
# 可用环境变量覆盖：APKSIGNER=... AAPT=... AAPT2=... bash scripts/verify-apk.sh
set -euo pipefail
cd "$(dirname "$0")/.."

EXPECTED_PACKAGE="com.dsh.cloudgame.lsp"
EXPECTED_LABEL="云游戏优化模块"
EXPECTED_INIT="${EXPECTED_PACKAGE}.XposedEntry"
EXPECTED_SCOPES=(
  "com.miHoYo.cloudgames.ys"
  "com.miHoYo.cloudgames.hkrpg"
  "com.miHoYo.cloudgames.Nap"
  "com.hypergryph.cloud.endfield"
  "com.mihoyo.hyperion"
)

# 版本号：以 gradle.properties 为准（app/build.gradle 同样读取它）
EXPECTED_VERSION_CODE="$(sed -n 's/^modVersionCode=//p' gradle.properties 2>/dev/null | tail -n 1 || true)"
EXPECTED_VERSION_NAME="$(sed -n 's/^modVersionName=//p' gradle.properties 2>/dev/null | tail -n 1 || true)"
EXPECTED_VERSION_CODE="${EXPECTED_VERSION_CODE:-1}"
EXPECTED_VERSION_NAME="${EXPECTED_VERSION_NAME:-1.0.0}"

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
ARM64_BUILD_TOOLS="${ARM64_BUILD_TOOLS:-}"
BT=""
if [ -d "$SDK_ROOT/build-tools" ]; then
  BT="$(ls -d "$SDK_ROOT"/build-tools/*/ 2>/dev/null | sort -V | tail -n 1 || true)"
  BT="${BT%/}"
fi

# 能否真正执行：x86_64 二进制在 aarch64 上探针会失败；aapt/aapt2/apksigner 都支持 version（或 --version/-v/help）
runnable() {
  local bin="$1"
  [ -n "$bin" ] && [ -x "$bin" ] || return 1
  local probe
  for probe in version --version -v help; do
    if "$bin" "$probe" >/dev/null 2>&1; then
      return 0
    fi
  done
  return 1
}

resolve_tool() { # <env-value> <name>
  local envval="$1" name="$2" cand
  if [ -n "$envval" ]; then
    if runnable "$envval"; then
      printf '%s\n' "$envval"
      return 0
    fi
    echo "警告: 环境变量指定的 $name 不可执行: $envval，改为自动探测" >&2
  fi
  for cand in \
    "$ARM64_BUILD_TOOLS/$name" \
    "${BT:+$BT/$name}" \
    "$(command -v "$name" 2>/dev/null || true)"; do
    if runnable "$cand"; then
      printf '%s\n' "$cand"
      return 0
    fi
  done
  return 1
}

APKSIGNER="$(resolve_tool "${APKSIGNER:-}" apksigner || true)"
AAPT="$(resolve_tool "${AAPT:-}" aapt || true)"
AAPT2="$(resolve_tool "${AAPT2:-}" aapt2 || true)"

if [ -z "$APKSIGNER" ]; then
  echo "找不到可执行的 apksigner（SDK build-tools / PATH）" >&2
  exit 1
fi
if [ -z "$AAPT" ]; then
  echo "找不到可执行的 aapt。aarch64 主机请先运行 bash scripts/bootstrap.sh 下载 arm64 工具，或手动指定：" >&2
  echo "  AAPT=$ARM64_BUILD_TOOLS/aapt AAPT2=$ARM64_BUILD_TOOLS/aapt2 bash scripts/verify-apk.sh" >&2
  exit 1
fi
command -v unzip >/dev/null 2>&1 || { echo "找不到 unzip" >&2; exit 1; }

APK="$(ls app/build/outputs/apk/legacy/release/*.apk 2>/dev/null | head -n 1 || true)"
if [ -z "$APK" ]; then
  APK="$(ls app/build/outputs/apk/release/*.apk 2>/dev/null | head -n 1 || true)"
fi
[ -n "$APK" ] || { echo "找不到 release APK，请先运行 bash build.sh" >&2; exit 1; }

PASS=0
FAIL=0
ok() { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }
contains() { # <label> <text> <needle>
  if printf '%s\n' "$2" | grep -qF -- "$3"; then
    ok "$1"
  else
    bad "$1（未找到: $3）"
  fi
}

echo "APK: $APK"
echo "期望版本: versionCode=$EXPECTED_VERSION_CODE versionName=$EXPECTED_VERSION_NAME（来自 gradle.properties）"
echo "apksigner: $APKSIGNER"
echo "aapt:      $AAPT"
echo "aapt2:     ${AAPT2:-（不可用，作用域检查回退到 aapt dump resources）}"
echo

# ---------------------------------------------------------------- 1) 签名
echo "[1/7] 签名（apksigner verify / v2 / 证书 CN）"
if SIGN_INFO="$("$APKSIGNER" verify --verbose --print-certs "$APK" 2>&1)"; then
  printf '%s\n' "$SIGN_INFO" | grep -E "Verifies|Verified using|Signer #1 certificate DN|Signer #1 certificate SHA-256" || true
  ok "apksigner verify 通过"
  contains "APK Signature Scheme v2 生效" "$SIGN_INFO" "Verified using v2 scheme (APK Signature Scheme v2): true"
  contains "签名证书是工程独立 key（CN=CG LSP）" "$SIGN_INFO" "CN=CG LSP"
else
  printf '%s\n' "$SIGN_INFO"
  bad "apksigner verify 失败"
fi

# ---------------------------------------------------------------- 2) badging
echo
echo "[2/7] badging（包名 / 版本 / SDK / 应用名 / 启动 Activity）"
BADGING="$("$AAPT" dump badging "$APK" 2>/dev/null)"
printf '%s\n' "$BADGING" | grep -E "^(package:|sdkVersion:|targetSdkVersion:|application-label:|launchable-activity:)" || true
contains "包名 ${EXPECTED_PACKAGE}" "$BADGING" "package: name='${EXPECTED_PACKAGE}'"
contains "版本 ${EXPECTED_VERSION_NAME}（versionCode ${EXPECTED_VERSION_CODE}）" "$BADGING" "versionCode='${EXPECTED_VERSION_CODE}' versionName='${EXPECTED_VERSION_NAME}'"
contains "minSdk 26" "$BADGING" "sdkVersion:'26'"
contains "targetSdk 35" "$BADGING" "targetSdkVersion:'35'"
contains "应用名 ${EXPECTED_LABEL}" "$BADGING" "application-label:'${EXPECTED_LABEL}'"
contains "可启动 Activity ${EXPECTED_PACKAGE}.SettingsActivity" "$BADGING" "launchable-activity: name='${EXPECTED_PACKAGE}.SettingsActivity'"

# ---------------------------------------------------------------- 3) xposed_init
echo
echo "[3/7] assets/xposed_init"
INIT="$(unzip -p "$APK" assets/xposed_init 2>/dev/null | tr -d '\r\n' || true)"
if [ "$INIT" = "$EXPECTED_INIT" ]; then
  ok "assets/xposed_init -> $EXPECTED_INIT"
else
  bad "assets/xposed_init 内容异常: '$INIT'（应为 $EXPECTED_INIT）"
fi

# ---------------------------------------------------------------- 4) manifest meta-data
echo
echo "[4/7] AndroidManifest meta-data（xposed*）"
TREE="$("$AAPT" dump xmltree "$APK" AndroidManifest.xml 2>/dev/null)"
for name in xposedmodule xposeddescription xposedminversion xposedscope xposedsharedprefs; do
  contains "meta-data $name 存在" "$TREE" "\"$name\""
done

# aapt xmltree 会把 meta-data 的 android:value 显示成带类型的值，不能直接 grep 十进制/布尔字面量：
#   字符串: "true" / "93"
#   整数:   (type 0x10)0x5d        （0x5d = 93；0x10 = INT_DEC，0x11 = INT_HEX）
#   布尔:   (type 0x12)0xffffffff  （true；false 为 (type 0x12)0x0）
# 所以这里按 type + hex 解析：整数用 printf '%x' 得到十六进制再匹配，布尔匹配 0xffffffff/0x0。
meta_block() { # <name>：取该 meta-data 的 name 行及其后 2 行（name / value|resource 各占一行）
  printf '%s\n' "$TREE" | grep -A2 -F "\"$1\"" | head -n 3 || true
}

meta_int() { # <name> <expected>
  local block hex
  block="$(meta_block "$1")"
  hex="$(printf '%x' "$2")"
  if printf '%s\n' "$block" | grep -Eq "\(type 0x1[01]\)0x${hex}([^0-9a-fA-F]|$)|\"$2\""; then
    ok "meta-data $1 = $2（接受 (type 0x10)0x${hex} / 字符串 \"$2\"）"
  else
    bad "meta-data $1 应为 $2（实际片段: $(printf '%s' "$block" | tr '\n' ' ')）"
  fi
}

meta_bool() { # <name> <true|false>
  local block
  block="$(meta_block "$1")"
  if [ "$2" = "true" ]; then
    if printf '%s\n' "$block" | grep -Eq '\(type 0x12\)0xffffffff|"true"'; then
      ok "meta-data $1 = true（接受 (type 0x12)0xffffffff / 字符串 \"true\"）"
    else
      bad "meta-data $1 应为 true（实际片段: $(printf '%s' "$block" | tr '\n' ' ')）"
    fi
  else
    if printf '%s\n' "$block" | grep -Eq '\(type 0x12\)0x0([^0-9a-fA-F]|$)|"false"'; then
      ok "meta-data $1 = false"
    else
      bad "meta-data $1 应为 false（实际片段: $(printf '%s' "$block" | tr '\n' ' ')）"
    fi
  fi
}

meta_int xposedminversion 93
meta_bool xposedsharedprefs true
meta_bool xposedmodule true

# xposeddescription / xposedscope 是资源引用，确认 android:resource 存在即可（内容分别在 strings.xml / arrays.xml）
if printf '%s\n' "$(meta_block xposeddescription)" | grep -q 'android:resource'; then
  ok "xposeddescription 指向资源（@string/app_desc）"
else
  bad "xposeddescription 不是资源引用"
fi
if printf '%s\n' "$(meta_block xposedscope)" | grep -q 'android:resource'; then
  ok "xposedscope 指向资源（@array/xposed_scope）"
else
  bad "xposedscope 不是资源引用"
fi

# 打印关键项供人工核对（含 aapt 的原始类型化值）
printf '%s\n' "$TREE" | grep -A2 -E '"xposed(module|description|minversion|scope|sharedprefs)"' \
  | grep -E 'android:name|android:value|android:resource' | head -n 24 || true
echo "  说明: (type 0x10)0x5d = 93；(type 0x12)0xffffffff = true；@0x7f... 是资源引用"

# ---------------------------------------------------------------- 5) scope
echo
echo "[5/7] 作用域 xposed_scope 数组（应同时包含 4 个云游戏客户端与米游社）"
RES=""
if [ -n "$AAPT2" ] && [ -x "$AAPT2" ]; then
  RES="$("$AAPT2" dump resources "$APK" 2>/dev/null || true)"
fi
if [ -z "$RES" ]; then
  RES="$("$AAPT" dump resources "$APK" 2>/dev/null || true)"
fi
if printf '%s\n' "$RES" | grep -qF 'xposed_scope'; then
  ok "编译后的资源中存在 xposed_scope 数组"
else
  bad "编译后的资源中找不到 xposed_scope 数组（请核对 arrays.xml 与 manifest 的 xposedscope）"
fi
for scope in "${EXPECTED_SCOPES[@]}"; do
  if printf '%s\n' "$RES" | grep -qF -- "$scope"; then
    ok "编译后的 xposed_scope 资源含 $scope"
  else
    bad "资源 dump 里没找到 $scope（请人工核对 arrays.xml）"
  fi
done

# ---------------------------------------------------------------- 6) 打包内容
echo
echo "[6/7] 打包内容（Xposed API 不应进包 / 只读 Provider / xposed_init）"
ENTRIES="$(unzip -Z1 "$APK" 2>/dev/null || true)"
if printf '%s\n' "$ENTRIES" | grep -qE 'de/robv/android/xposed|io/github/libxposed'; then
  bad "APK 内打进了 Xposed API 类（必须 compileOnly）"
else
  ok "未打包 Xposed API 类（compileOnly 生效）"
fi

# 只读配置 Provider：类名、authority、exported=true（供目标进程在 XSharedPreferences 读不到时兜底）
PROVIDER_BLOCK="$(printf '%s\n' "$TREE" | awk '
  /E: provider / { inblock = 1; print; next }
  inblock && /E: / { inblock = 0 }
  inblock { print }
')"
if [ -n "$PROVIDER_BLOCK" ]; then
  ok "manifest 中存在 <provider> 节点"
  contains "只读配置 Provider 类为 PrefsProvider" "$PROVIDER_BLOCK" "${EXPECTED_PACKAGE}.PrefsProvider"
  contains "只读配置 Provider authority 存在" "$PROVIDER_BLOCK" "${EXPECTED_PACKAGE}.prefs"
  if printf '%s\n' "$PROVIDER_BLOCK" | grep -Eq 'android:exported.*(0xffffffff|"true")'; then
    ok "Provider exported=true（供目标进程兜底读取）"
  else
    bad "Provider 未设置 exported=true（实际片段: $(printf '%s' "$PROVIDER_BLOCK" | tr '\n' ' ')）"
  fi
else
  bad "manifest 中找不到 <provider> 节点"
fi

if printf '%s\n' "$ENTRIES" | grep -q '^assets/xposed_init$'; then
  ok "APK 内存在 assets/xposed_init"
else
  bad "APK 内没有 assets/xposed_init"
fi

# 按包名分派的三个 Hook 分组类应已打进 dex（类名出现在 dex 的类型描述符中）。
# 注意：这里不用 `grep -q`，避免上游 unzip 被 SIGPIPE 后在 pipefail 下误判。
if printf '%s\n' "$ENTRIES" | grep -E '^classes[0-9]*\.dex$' >/dev/null; then
  for group in MiHoYoCloudHooks EndfieldHooks MiyousheHooks; do
    if unzip -p "$APK" 'classes*.dex' 2>/dev/null | grep -a -F "$group" >/dev/null; then
      ok "dex 中存在分组 Hook 类 $group"
    else
      bad "dex 中找不到分组 Hook 类 $group"
    fi
  done

  # 11 个功能开关 key 必须出现在 dex 中：它们现在作为功能 ID（按作用域拼成 feature@package 存储），
  # 同时保留作旧版全局 key 的迁移回退；防止设置页漏接某个开关或 key 拼写不一致。
  for key in \
    mobile_network_toast instant_launch remove_network_check remove_perf_warnings \
    remove_force_update background_keepalive remove_idle_disconnect video_enhance_keep video_enhance_show \
    zzz_queue_choice miyoushe_allow_cloud_links; do
    if unzip -p "$APK" 'classes*.dex' 2>/dev/null | grep -a -F "$key" >/dev/null; then
      ok "dex 中存在功能开关 key $key"
    else
      bad "dex 中缺少功能开关 key $key（SettingsActivity / ModuleInfo 是否漏接）"
    fi
  done

  # 按作用域独立设置（per-scope）：5 个作用域包常量 + 相关配置/判定方法必须编入 dex。
  # 37 个 scoped key 是运行时用 featureKey + "@" + packageName 拼出的（云·原神 9 / 云·星穹铁道 9 / 云·绝区零 10 /
  # 云·终末地 8 / 米游社 1），dex 里只有 11 个功能 ID、5 个包名、这些方法名与终末地专用功能数组。
  for scope in "${EXPECTED_SCOPES[@]}"; do
    if unzip -p "$APK" 'classes*.dex' 2>/dev/null | grep -a -F "$scope" >/dev/null; then
      ok "dex 中存在作用域常量 $scope"
    else
      bad "dex 中缺少作用域常量 $scope（ModuleInfo.SCOPE_PACKAGES 是否漏接）"
    fi
  done
  for methodName in scopedFeatureKey featureKeysForScope ensureDefaults getFeatureBoolean isFeatureForScope; do
    if unzip -p "$APK" 'classes*.dex' 2>/dev/null | grep -a -F "$methodName" >/dev/null; then
      ok "dex 中存在 per-scope 配置/判定方法 $methodName"
    else
      bad "dex 中缺少 per-scope 配置/判定方法 $methodName（ModuleInfo / ModulePrefs / HookUtil 是否漏接）"
    fi
  done
  # 云·终末地专用功能数组（8 项，不含 video_enhance_show）：防止 9/9/10/8/1 的适用范围被改回 9/9/10/9/1。
  if unzip -p "$APK" 'classes*.dex' 2>/dev/null | grep -a -F "ENDFIELD_FEATURE_KEYS" >/dev/null; then
    ok "dex 中存在云·终末地专用功能数组 ENDFIELD_FEATURE_KEYS（8 项，不含 video_enhance_show）"
  else
    bad "dex 中缺少 ENDFIELD_FEATURE_KEYS（云·终末地 8 项适用范围是否漏接）"
  fi
else
  bad "APK 内没有 classes*.dex"
fi

# ---------------------------------------------------------------- 7) 文件信息
echo
echo "[7/7] 文件信息"
ls -lh "$APK"
if command -v sha256sum >/dev/null 2>&1; then
  sha256sum "$APK"
fi

echo
echo "结果: PASS=$PASS FAIL=$FAIL"
if [ "$FAIL" -ne 0 ]; then
  echo "校验未通过" >&2
  exit 1
fi
echo "校验全部通过"
