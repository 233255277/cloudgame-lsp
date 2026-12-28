# 构建历史 / Build history

本仓库只归档仍能找到源码或 APK 的模块版本。更早的开发骨架和部分中间构建没有保留二进制；下表如实记录已知的构建号和 sha256，便于追溯。

## 已归档的 APK

| 版本 | 日期（Asia/Shanghai） | APK 文件 | 大小 | sha256 | 源码 |
|---|---|---|---|---|---|
| build11 | 2026-12-27 22:12 | [releases/cloudgame-lsp-build11.apk](releases/cloudgame-lsp-build11.apk) | 80K | `d3be1f944b9b56328ddef0f55990eb6fb3b88f3a9126c650c707d014fe0a767e` | [releases/cloudgame-lsp-build11-source.zip](releases/cloudgame-lsp-build11-source.zip) |
| build12 | 2026-12-27 23:00 | [releases/cloudgame-lsp-build12.apk](releases/cloudgame-lsp-build12.apk) | 81K | `2e2dff5c36b37413f03de7e0f0281f2e420fde967c8dc28e7820a9b94a6262fe` | 未归档 |
| build14 | 2026-12-27 23:15 | [releases/cloudgame-lsp-build14.apk](releases/cloudgame-lsp-build14.apk) | 80K | `cebc2de630855561079a4adbef4492c8c05bdd8b90260fc77efb09e8c9dfea07` | 未归档 |
| build21 | 2026-12-28 00:49 | [releases/cloudgame-lsp-build21.apk](releases/cloudgame-lsp-build21.apk) | 91K | `064f181cbd988e54467df58f4bc564bd3da180798115ebe65a6b1ee1967193b5` | 当前仓库（main / `releases/` 中也有 APK） |

对应的 GitHub Releases 标签为 `build-11`、`build-12`、`build-14`、`build-21`。

### 版本说明

- **build11**：旧名「云游戏LSP增强」；两级设置页第一版；34 个 scoped key（云·终末地当时 8 项）；修复云·星穹铁道极速启动闪退；默认全开；首页含配置读取说明卡片；无实验性标签。源码快照单独归档，移除了 README/逆向资料/签名密钥。
- **build12**：旧名；文案精简、实验性标签；其余同 build11；默认全开。
- **build14**：首次改名「云游戏优化模块」；云·终末地 7 项 / 共 33 keys；应用页移除了“实现：…”说明；云·绝区零排队项加实验性标签；默认全开；首页仍含配置读取说明；这是 build21 之前的上一正式版本。
- **build21**：当前最终版；默认全部关闭（含总开关）；首页移除配置读取说明；画质增强 6/7 重做并加入设备/管线不支持提示；移除了全部 test-only 实验代码；共 33 keys；`verify-apk` 56 项。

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

- build21：本仓库 `main` 分支（与 `build-21` Release 的自动源码压缩包一致）。
- build11：`releases/cloudgame-lsp-build11-source.zip`，历史源码快照，已去除私有 README、逆向文档、keystore 和本地路径；仅保留历史代码/构建文件，不再维护。
- build12/build14：APK 保留，但对应的完整源码快照未归档。

本仓库不包含旧版云游戏 APK、第三方 SDK/插件、逆向调研报告或证据包；这些材料不在发布范围。
