# 云游戏优化模块（cloudgame-lsp）

一个 LSPosed/Xposed 模块，为 4 个云游戏客户端和米游社提供**按应用独立开关**的增强功能。源码基于 legacy Xposed API 82（编译期）与 LSPosed New XSharedPreferences，版本号 `1.0.0`，当前 `main` 最新为 `build43`（实验版，未打 Release 标签）；上一正式构建为 `build21`。

> 本项目仅用于个人学习与技术研究，与米哈游、鹰角网络及任何云游戏服务商无关。请遵守目标应用的服务条款和当地法律；不得用于绕过付费、盗用账号、商业分发或其他侵权用途。
>
> 本仓库只包含模块自身的源码和构建产物，**不包含**任何云游戏客户端 APK、旧版云游戏安装包、第三方 SDK 插件、逆向报告、抓取数据或签名私钥。

## 功能

每个功能对每个应用独立存储（`feature@package`），另有总开关 `enabled`；**新装/清数据后所有开关默认关闭**（包括总开关），已有配置覆盖安装后保留。5 个作用域共 37 个开关：云·原神 9、云·星穹铁道 9、云·绝区零 10、云·终末地 8、米游社 1。

| # | 功能 | 云·原神 | 云·星穹铁道 | 云·绝区零 | 云·终末地 | 米游社 |
|---|---|---|---|---|---|---|
| 1 | 移除移动网络提示（仅 Toast） | ✓ | ✓ | ✓ | ✓ | — |
| 2 | 极速启动（打开 App 后自动进入云游戏） | ✓ | ✓ | ✓ | ✓ | — |
| 3 | 移除网络检测 / 弱网门槛 | ✓ | ✓ | ✓ | ✓ | — |
| 4 | 移除设备性能 / 网络状态警告 | ✓ | ✓ | ✓ | ✓ | — |
| 5 | 移除强制更新（可选更新保留） | ✓ | ✓ | ✓ | ✓ | — |
| 6 | 后台保活并 5 分钟无操作断开 | ✓ | ✓ | ✓ | ✓ | — |
| 7 | 卡顿时保持画质增强 | ✓ | ✓ | ✓ | ✓ | — |
| 8 | 强制显示画质增强开关 | ✓ | ✓ | ✓ | — | — |
| 9 | 恢复云·绝区零排队通道选择（畅玩卡下可选移动端画质 / 其它通道） | — | — | ✓ | — | — |
| 10 | 防止云游戏链接重复打开（仅防同一次路由重入，不接管登录） | — | — | — | — | ✓ |
| 11 | 移除 5 分钟无操作自动断开 **［实验性］** | ✓ | ✓ | ✓ | ✓ | — |

设置页为两级结构：首页「选择对应的应用」→ 5 个应用列表 → 每个应用自己的开关页。应用页中功能 5–9、11 带“实验性”标签（功能 10 不带）；总开关关闭时各应用开关置灰但保留保存值。

## 适配版本

- 云·原神 `7.3.0`
- 云·星穹铁道 `4.8.0`
- 云·绝区零 `3.4.0`
- 云·终末地 `1.7.0`
- 米游社 `2.121.0`
- 运行环境：LSPosed 2.0.2；模块 Xposed API 82 / `xposedminversion=93`；Android 15（测试环境）

目标应用或服务端更新后，Hook 点可能失效；功能是否生效取决于目标 App、设备与服务端状态。

## 已知限制

- 画质增强（功能 7/8）当前是基于 GLES/Vulkan shader 的实现。若设备/当前会话只走 Surface 渲染管线（`isSuperResolutionCapable=false`），即使开关显示开启也不会真正增强画面；注入行下会显示“当前设备/管线不支持，开启可能无效果”。不能用旧版云游戏的 WeLink/QNN 方案替代（该方案不可迁移，也未包含在本仓库）。
- 功能 5–9 为“实验性”，部分目标触发条件（强制更新弹窗、后台 5 分钟到期、云·绝区零排队、弱网提示、画质增强等）在不同账号/设备/服务端状态下可能无法稳定复现。
- 功能 11「移除 5 分钟无操作自动断开」为实验性，默认关闭。当前实现只在宿主 Java 层拦截“长时间未操作”的提醒/退出流程：云·原神、云·星穹铁道、云·绝区零 Hook `MihoyoSdkHolder.onGameInfo(-1021)` 与 `onGameStop(-1022)`（`BaseSdkHolder` 保留同类错误码兜底）；云·终末地 Hook `CloudBridge.processLongTimeNoOption`、`startGameInfo(6066)`、`startGameError(1020)`。不伪造输入、不影响正常操作；但若客户端 native/服务端在拦截后仍自行停流或结束会话，可能只剩页面未退出。**四款游戏的 5 分钟无操作场景均未完成真机验证，不保证生效**，请按需测试。
- 功能 10 只在米游社 `MihoyoRouter.openNativePage` 路由层做同线程重入保护，避免同一次跳转被重复处理；不接管登录、不注入 Cookie、不创建网页、不改写跳转目标。网页加载、登录授权、外部浏览器跳转与返回由米游社自身处理，是否免登录取决于米游社与目标网页的行为。
- 模块执行的是用户明确打开的开关；不负责修改云游戏服务端或绕过账号/付费限制。

## 安装与使用

1. 在 LSPosed 中启用「云游戏优化模块」，作用域勾选云·原神、云·星穹铁道、云·绝区零、云·终末地、米游社（可按需只选部分）。
2. 安装并打开一次本模块 App，进入设置页。若为新装或清除了 App 数据，所有开关默认关闭；先打开「启用模块（总开关）」，再进入对应应用页打开需要的功能。
3. 强制停止并重新打开目标 App，Hook 在目标进程启动时生效。
4. 修改设置后重启目标 App 生效；配置写入 LSPosed 重定向的 prefs 路径。

> 已有旧配置时覆盖安装会保留原值（旧版本默认全开，因此从旧版升级后可能仍为开）。要验证“默认全关”，请清除「云游戏优化模块」App 数据或卸载重装。

## 从源码构建

依赖：
- JDK 17+（带 `javac`）
- Android SDK：Platform 35、Build-Tools 35.0.0；设置 `ANDROID_HOME`
- Gradle Wrapper 8.13 与 `app/libs/xposed-api-82.jar` 已随仓库提供，无需额外下载参考工程

```bash
export ANDROID_HOME="$HOME/Android/Sdk"     # 改成你的 SDK 路径
export JAVA_HOME=/path/to/jdk-17

# 可选：使用自己的发布签名。没有 keystore.properties 时，release 构建回退到 debug 签名。
cp keystore.properties.example keystore.properties
keytool -genkeypair -v -keystore keystore/release.jks -storetype PKCS12 \
  -alias cloudgame-lsp -keyalg RSA -keysize 2048 -validity 10000
# 编辑 keystore.properties 填入 storeFile / storePassword / keyAlias / keyPassword

bash build.sh
# 产物：app/build/outputs/apk/legacy/release/app-legacy-release.apk
```

- 公开仓库不包含维护者的发布签名私钥；Release 中的正式 APK 由维护者私钥签名。使用自己的密钥或 debug 签名构建出的 APK 无法覆盖安装维护者的正式包（签名不同）。
- 当前仓库面向 x86_64/aarch64 开发机；ARM64 主机若 SDK 自带的 `aapt2` 是 x86_64，可在 `gradle.properties` 中设置自己的 `android.aapt2FromMavenOverride`。
- `scripts/verify-apk.sh` 是维护者的打包校验脚本；它要求签名证书 CN 为 `CG LSP`，使用 debug/自签名构建时会不通过签名项，这是预期行为。
- 米游社链接功能可用独立回归包验证：`./gradlew --no-daemon :app:assembleRelease -PlinksOnly=true`，产物在 `app/build/linksOnly/outputs/apk/legacy/release/app-legacy-release.apk`；该包只含米游社作用域与链接防重入，与完整包同包名、同签名，仅供测试，会覆盖安装完整模块。

## 历史版本

- 发布页：<https://github.com/233255277/cloudgame-lsp/releases>
- 构建与归档记录：[HISTORY.md](HISTORY.md)
- `releases/` 目录保留模块历史 APK、build11 源码快照与 build43 实验包；不包含未归档的早期构建。

仓库只保留仍有源码/产物的版本。旧版云游戏 APK 与逆向调研资料不在本仓库中，也不会随 Release 分发。

## 目录结构

```
app/
  src/main/            模块 App 设置页与 prefs/provider
  src/legacy/          Xposed 入口与 Hook 实现
  src/linksOnly/       仅米游社链接防重入的回归包入口与资源
  libs/                Xposed API 82（compileOnly）
scripts/               verify-apk.sh、CloudLinkGuardTest.java、check_signing.py 等
gradle/ gradlew        Gradle Wrapper
releases/              本模块历史 APK / build11 源码快照
HISTORY.md             构建与版本记录
keystore.properties.example
LICENSE
```

主要类：
- `XposedEntry`：按作用域包名分派 Hook
- `ModuleInfo` / `ModulePrefs` / `TargetPrefs` / `HookUtil`：37 个按应用开关与配置读取
- `MiHoYoCloudHooks`、`EndfieldHooks`、`ForceUpdateHooks`、`ZzzQueueHooks`、`KeepAliveHooks`、`MiyousheHooks`、`MiHoYoVideoEnhanceHooks`、`IdleDisconnectHooks`（功能 11）、`CloudLinkGuard`（功能 10 路由重入保护）
- `SettingsActivity`：两级设置页

## 隐私

本模块自身不收集账号凭据、不发送遥测、不包含统计 SDK，也不申请联网权限。它把设置保存在本机 SharedPreferences 中；云游戏客户端自身的联网与数据处理由其自身隐私政策约束。米游社链接功能只在米游社进程内做路由重入判断，不读取或写入 Cookie/账号凭据，不接管登录。

## 许可证与免责声明

MIT License，见 [LICENSE](LICENSE)。

本项目按“现状”提供，不附带任何明示或暗示担保。使用本模块可能触发目标应用更新、账号风控、服务端策略或法律/合规风险，使用者自行承担。若你是权利人或认为内容不当，请通过仓库 Issues 联系处理。
