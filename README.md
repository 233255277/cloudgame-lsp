# 云游戏优化模块（cloudgame-lsp）

一个面向云游戏玩家的 LSPosed / Xposed 模块，为 **云·原神、云·星穹铁道、云·绝区零、云·终末地** 以及 **米游社** 提供按应用独立开关的增强功能。

> 本项目仅用于个人学习与技术研究，与米哈游、鹰角网络及任何云游戏服务商无关。请遵守目标应用的服务条款和当地法律；不得用于绕过付费、盗用账号、商业分发或其他侵权用途。
>
> 本仓库只包含模块自身的源码与构建产物，**不包含**任何云游戏客户端 APK、旧版安装包、第三方 SDK 插件、逆向报告、抓取数据或签名私钥。

## 功能

模块采用「总开关 + 按应用独立开关」：每个功能对每个应用单独保存（`feature@package`），互不影响。**新装或清除 App 数据后所有开关默认关闭**（包括总开关），已有配置覆盖安装后保留。



| # | 功能 | 说明 | 云原神 | 云星铁 | 云绝区零 | 云终末地 | 米游社 |
|---|---|---|---|---|---|---|---|
| 1 | 移除移动网络提示 | 移动网络检测改为仅 Toast，弹窗拦截改为提示 | ✓ | ✓ | ✓ | ✓ | — |
| 2 | 极速启动 | 模仿绝区零的极速启动特权，打开 App 后自动进入云游戏 | 实测可用 | 实测可用 | 已有官方实现 | 实测可用 | — |
| 3 | 移除网络检测 | 跳过启动时的网络检测与弱网门槛 | 实测可用 | 实测可用 | 实测可用 | 实测不可用 | — |
| 4 | 移除性能与网络警告 | 移除设备性能不足、网络状态不佳等提示 / 拦截 | 实测可用 | 实测可用 | 实测可用 | 实测可用 | — |
| 5 | 移除强制更新 **［实验性］** | 强制更新不再弹窗、直接继续；可选更新保留 | 未实测 | 未实测 | 未实测 | 未实测 | — |
| 6 | 后台保活并 5 分钟无操作断开 **［实验性］** | 切后台保持连接，5 分钟无操作后走正常退出 | 实测可用 | 实测可用 | 实测可用 | 实测可用 | — |
| 7 | 移除 5 分钟无操作断开 **［实验性］** | 拦截客户端长时间未操作后的自动断开流程，保持连接 | 未实测 | 未实测 | 实测不可用 | 实测可用 | — |
| 8 | 卡顿时保持画质增强 **［实验性］** | 卡顿时不自动关闭画质增强 | — | — | — | 实测可用 | — |
| 9 | 强制显示画质增强开关 **［实验性］** | 官方的画质增强，仅支持三个型号的CPU，放弃实现该功能 | — | — | — | — | — |
| 10 | 恢复云·绝区零排队通道选择 **［实验性］** | 开通畅玩卡后仍可选移动端画质 / 其它排队通道 | — | — | 实测不可用 | — | — |
| 11 | 在米游社内登录云游戏 **［实验性］** | 修改UA | — | — | — | — | ✓ |

## 适配版本

| 应用 | 包名 | 适配版本 |
|---|---|---|
| 云·原神 | `com.miHoYo.cloudgames.ys` | 7.3.0 |
| 云·星穹铁道 | `com.miHoYo.cloudgames.hkrpg` | 4.8.0 |
| 云·绝区零 | `com.miHoYo.cloudgames.Nap` | 3.4.0 |
| 云·终末地 | `com.hypergryph.cloud.endfield` | 1.7.0 |
| 米游社 | `com.mihoyo.hyperion` | 2.121.0 |
- 目标应用或服务端更新后，Hook 点可能失效；功能是否生效取决于目标 App、设备与服务端状态。

## 安装与使用

1. 在 LSPosed 中启用「云游戏优化模块」，作用域勾选云·原神、云·星穹铁道、云·绝区零、云·终末地、米游社（可按需只选部分）。
2. 安装并打开一次本模块 App：首次打开会写入总开关与 37 个应用级开关的默认值（均为关闭）
3. 先打开「启用模块（总开关）」，再进入对应应用页打开需要的功能。
4. 强制停止并重新打开目标 App，Hook 在目标进程启动时生效；修改开关后需重新进入对应应用 / 页面。

> 

## 验证状态与已知限制

- **当前 `main` 最新为 build43（2026-12-31，实验版，未打 Release 标签）**；上一正式构建为 build21。构建产物、校验结果与历史记录见 [HISTORY.md](HISTORY.md)。静态校验不覆盖业务效果。
- **功能 7「移除 5 分钟无操作断开」为实验版、默认关闭**：当前只在宿主 Java 层拦截「长时间未操作」的提醒 / 退出流程——云·原神、云·星穹铁道、云·绝区零 Hook `MihoyoSdkHolder.onGameInfo(-1021)` 与 `onGameStop(-1022)`（`BaseSdkHolder` 保留同类错误码兜底）；云·终末地 Hook `CloudBridge.processLongTimeNoOption`、`startGameInfo(6066)`、`startGameError(1020)`。不伪造输入、不影响正常操作；若客户端 native 或服务端仍自行停流 / 结束会话，可能只剩页面未退出。**四款游戏的 5 分钟无操作场景均未完成真机验证，不保证生效。**

- **画质增强（功能 8 / 9）** 基于 GLES / Vulkan shader 实现。若设备或当前会话只走 Surface 渲染管线（`isSuperResolutionCapable=false`），即使开关显示开启也不会真正增强画面；注入行下会显示“当前设备 / 管线不支持，开启可能无效果”。不能用旧版云游戏的 WeLink / QNN 方案替代。
- 功能 5–10 为“实验性”，部分触发条件（强制更新弹窗、后台 5 分钟到期、空闲断开、云·绝区零排队、弱网提示、画质增强等）在不同账号 / 设备 / 服务端状态下可能无法稳定复现。
- 模块只执行用户明确打开的开关；不负责修改云游戏服务端或绕过账号 / 付费限制。

## 
- 当前仓库面向 x86_64 / aarch64 开发机；ARM64 主机若 SDK 自带的 `aapt2` 是 x86_64，可在 `gradle.properties` 中设置自己的 `android.aapt2FromMavenOverride`。

## 目录结构

```
app/
  src/main/            模块 App：设置页、prefs / provider、基础信息
  src/legacy/          Xposed 入口与 Hook 实现
  src/linksOnly/       仅米游社回归包入口与资源
  libs/                Xposed API 82（compileOnly）
scripts/               verify-apk.sh、CloudLinkGuardTest.java、check_signing.py 等
gradle/ gradlew        Gradle Wrapper 8.13
releases/              历史 APK、build11 源码快照、build43 实验包
HISTORY.md             构建与验证记录
keystore.properties.example
LICENSE
```

主要类：

- `XposedEntry`：按作用域包名分派 Hook
- `ModuleInfo` / `ModulePrefs` / `TargetPrefs` / `HookUtil`：37 个应用级开关与配置读取
- `MiHoYoCloudHooks`、`EndfieldHooks`、`ForceUpdateHooks`、`ZzzQueueHooks`、`KeepAliveHooks`、`MiHoYoVideoEnhanceHooks`、`MiyousheHooks`
- `IdleDisconnectHooks`：功能 7「移除 5 分钟无操作断开」
- `CloudLinkGuard`：功能 11 的米游社路由重入保护
- `SettingsActivity`：两级设置页

## 历史版本

- 发布页：<https://github.com/233255277/cloudgame-lsp/releases>
- 构建与验证记录：[HISTORY.md](HISTORY.md)
- `releases/` 目录保留模块历史 APK、build11 源码快照与 build43 实验包；不包含未归档的早期构建。

## 隐私

本模块不收集账号凭据、不发送遥测、不包含统计 SDK，也不申请联网权限

## 许可证与免责声明

MIT License，见 [LICENSE](LICENSE)。

本项目按“现状”提供，不附带任何明示或暗示担保。使用本模块可能触发目标应用更新、账号风控、服务端策略或法律 / 合规风险，使用者自行承担。若你是权利人或认为内容不当，请通过仓库 Issues 联系处理。
