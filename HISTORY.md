# 构建历史 / Build history

本仓库只归档仍能找到源码或 APK 的模块版本。更早的开发骨架和部分中间构建没有保留二进制；下表如实记录已知的构建号和 sha256，便于追溯。

## Build43 · 2026-12-31 · 实验版（未打 Release 标签）

本构建从本地 Build42 工作副本继续整理而来，源码已更新到 `main`；Android 显示版本号仍为 `1.0.0`，不要只凭版本号归属测试结果。

| 项目 | 记录 |
|---|---|
| 包名 | `com.dsh.cloudgame.lsp` |
| 大小 | 95,024 字节 |
| SHA-256 | `62cdf1f06912bb02060b050c6d7205e214cdcd6add647ce536df9ac9dfe90f32` |
| 构建与打包 | Release 构建通过；`verify-apk.sh` 静态校验 57 项通过、0 项失败；`CloudLinkGuardTest` 29 条断言通过；`scripts/test_check_signing.py` 5 项通过。静态检查不覆盖业务效果。 |
| 签名与权限复查 | `apksigner verify` 通过，v2 签名有效，证书 CN=CG LSP（与 build21 同一签名证书）；`aapt dump permissions` 未列出联网权限。该结果只描述模块 APK，不代表宿主内的网页不联网。 |
| 环境 | MuMu 0，Android 15，x86_64。 |

### 变更摘要

- 新增第 11 个功能开关 `remove_idle_disconnect`（移除 5 分钟无操作自动断开，实验性），适用于 4 个云游戏客户端；5 个作用域共 37 个 scoped key：云·原神 9 / 云·星穹铁道 9 / 云·绝区零 10 / 云·终末地 8 / 米游社 1。
- 云·终末地：Hook `CloudBridge.processLongTimeNoOption`、`CloudBridge.startGameInfo(6066)`、`CloudBridge.startGameError(1020)`。
- 米哈游三包：Hook `MihoyoSdkHolder.onGameInfo(-1021)`、`MihoyoSdkHolder.onGameStop(-1022)`；`BaseSdkHolder` 上保留同类错误码的兜底。
- 米游社开关改为「防止云游戏链接重复打开」：仅在 `MihoyoRouter.openNativePage` 做同线程重入保护；不接管登录、不注入 cookie、不创建网页、不改写跳转。新增 `-PlinksOnly` 构建变体用于只编译米游社链接回归包。
- 移除旧实验代码与临时诊断；`TargetPrefs` 默认值日志改为“全部关闭”。

### 验证进展

- 早先 98,812 字节 build43 包（sha256 `c151f4d1…`）在 MuMu 0 上安装后，重启前后已安装包、Gradle 输出与本地产物一致；模块设置首页冷启动 2,875 ms（单次），页面获得焦点；观察期内未见模块崩溃或 ANR。该包已不在本仓库。
- 包管理器确认米游社 2.121.0、云·原神 7.3.0、云·星穹铁道 4.8.0、云·绝区零 3.4.0、云·终末地 1.7.0 均已安装；安装不等于已授权、已加载或已登录。
- **无结论项**：四款云游戏五分钟无操作后是否仍能收流与正常操作、米游社登录/外部浏览器回跳是否成功，均未完成真机验证；功能 11 与功能 10 不标记为通过。
- 本次重打包（95,024 字节）仅修正 `strings.xml` 中的旧文案并重新静态校验/签名检查，未再安装到模拟器或真机。

### 发布状态

- 本仓库的 build43 提交基于远端 `main` 克隆后的干净树；不包含旧源码 ZIP、本地 Git 历史、签名文件或明文签名参数。
- 旧本地源码 ZIP 含明文签名参数、旧本地提交含签名文件，均不适合公开，也不要强推本地历史。
- 未更换签名。`releases/cloudgame-lsp-build43.apk` 为与 build21 同证书签名的实验包，未创建 GitHub Release 标签。

## 已归档的 APK

| 版本 | 日期（Asia/Shanghai） | APK 文件 | 大小 | sha256 | 源码 |
|---|---|---|---|---|---|
| build11 | 2026-12-27 22:12 | [releases/cloudgame-lsp-build11.apk](releases/cloudgame-lsp-build11.apk) | 80K | `d3be1f944b9b56328ddef0f55990eb6fb3b88f3a9126c650c707d014fe0a767e` | [releases/cloudgame-lsp-build11-source.zip](releases/cloudgame-lsp-build11-source.zip) |
| build12 | 2026-12-27 23:00 | [releases/cloudgame-lsp-build12.apk](releases/cloudgame-lsp-build12.apk) | 81K | `2e2dff5c36b37413f03de7e0f0281f2e420fde967c8dc28e7820a9b94a6262fe` | 未归档 |
| build14 | 2026-12-27 23:15 | [releases/cloudgame-lsp-build14.apk](releases/cloudgame-lsp-build14.apk) | 80K | `cebc2de630855561079a4adbef4492c8c05bdd8b90260fc77efb09e8c9dfea07` | 未归档 |
| build21 | 2026-12-28 00:49 | [releases/cloudgame-lsp-build21.apk](releases/cloudgame-lsp-build21.apk) | 91K | `064f181cbd988e54467df58f4bc564bd3da180798115ebe65a6b1ee1967193b5` | 当前仓库（main / `releases/` 中也有 APK） |
| build43 | 2026-12-31 | [releases/cloudgame-lsp-build43.apk](releases/cloudgame-lsp-build43.apk) | 93K | `62cdf1f06912bb02060b050c6d7205e214cdcd6add647ce536df9ac9dfe90f32` | 当前 `main`（实验版，未打 Release 标签） |

对应的 GitHub Releases 标签为 `build-11`、`build-12`、`build-14`、`build-21`。

### 版本说明

- **build11**：旧名「云游戏LSP增强」；两级设置页第一版；34 个 scoped key（云·终末地当时 8 项）；修复云·星穹铁道极速启动闪退；默认全开；首页含配置读取说明卡片；无实验性标签。源码快照单独归档，移除了 README/逆向资料/签名密钥。
- **build12**：旧名；文案精简、实验性标签；其余同 build11；默认全开。
- **build14**：首次改名「云游戏优化模块」；云·终末地 7 项 / 共 33 keys；应用页移除了“实现：…”说明；云·绝区零排队项加实验性标签；默认全开；首页仍含配置读取说明；这是 build21 之前的上一正式版本。
- **build21**：默认全部关闭（含总开关）；首页移除配置读取说明；画质增强 6/7 重做并加入设备/管线不支持提示；移除了全部 test-only 实验代码；共 33 keys；`verify-apk` 56 项。
- **build43**：实验版；新增功能 11「移除 5 分钟无操作自动断开」与功能 10「防止云游戏链接重复打开」；共 37 keys；`verify-apk` 57 项。

> 旧版默认全部开启（build11/12/14），所以从旧版覆盖升级后已保存的配置会保留为开；要体验默认关闭请清除模块 App 数据或重装。build21 的默认全关为代码/静态确认；默认全关的清数据真机验证、A 状态提示截图在发布时仍记为待确认项。

## 开发构建记录（未归档二进制）

以下版本用于开发/实验，未保留 APK；如有需要请从源码历史或上游重新构建：

| 阶段 | 结果/说明 | sha256 或大小 |
|---|---|---|
| 初始骨架 build1–build8 | 7/10 开关配置层、Hook 接入；早期迭代 | 无归档 |
| build9（21:41） | 全局 10 开关 UI + UA 伪装；旧设置页 | 76K，`399f3bc6ccd23e69406b89e3bfa0ffe2fb5e3e5485ce1722e43401941e6ff9ba` |
| build10（22:02） | 旧 Spinner 设置页；per-scope / 首开落盘 / Provider 门控 | 79K，`15f252aaa0b5aa55dc1e47e507aea8aa161b86cb5b259dc5c92bc2aaf609d305` |
| build13（23:04） | 改名 + 米游社文案；未安装的中间包 | 81K，`0ea52ae67655cb720f7693658b58bfa800ba1d88ec7fa568f1a7dfe7f17370a9` |
| build15–build19 | 画质增强 6/7 重做迭代（88K→92K）；build18 加入面板注入与 ClientCore 只读诊断 | `356ebee…`、`bb3b1b56…`、`5be875ec…`、`53f7b1e8…`、`3d42db47…` |
| build20-test / test2 / test3 / test3b | render_mode 盒配置实验，**test-only**，实验后全部移除 | 96K，`77f2ad84…`、`24336673…`、`574b6ffd…` |

## 源码快照

- build21：`build-21` Release 的自动源码压缩包；当前 `main` 已前进到 build43。
- build43：当前 `main` 分支源码与 `releases/cloudgame-lsp-build43.apk`。
- build11：`releases/cloudgame-lsp-build11-source.zip`，历史源码快照，已去除私有 README、逆向文档、keystore 和本地路径；仅保留历史代码/构建文件，不再维护。
- build12/build14：APK 保留，但对应的完整源码快照未归档。

本仓库不包含旧版云游戏 APK、第三方 SDK/插件、逆向调研报告或证据包；这些材料不在发布范围。
