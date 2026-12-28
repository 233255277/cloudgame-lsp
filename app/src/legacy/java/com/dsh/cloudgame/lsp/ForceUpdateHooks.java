package com.dsh.cloudgame.lsp;

import android.content.Context;

import java.util.LinkedHashMap;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * remove_force_update：移除强制更新（4 个云游戏客户端共用）。
 *
 * 两套完全不同的更新框架，由 packageName 分流：
 *
 * 1) 米哈游云游戏（云·原神 / 云·星穹铁道 / 云·绝区零）：
 *    服务端 ptolemaois_api/api/getLatestRelease 返回 LatestReleaseData：
 *      - has_update：是否有新版本；
 *      - update_type：1 = 普通可选更新（更新弹窗有“下次再说”）；2 = 强制更新
 *        （com.mihoyo.cloudgame.upgrade.ui.a 在 updateType==2 时隐藏“下次再说”按钮，
 *        且弹窗 setCancelable(false) / setCanceledOnTouchOutside(false)）。
 *    Hook 点：
 *      a) com.mihoyo.cloudgame.upgrade.entities.LatestReleaseData#getHasUpdate()：
 *         读取原始字段 updateType，只有 update_type==2（强制更新）时把 has_update 改成 false，
 *         UpgradeManager 直接走“无更新 → callback.a() → 继续启动”，不弹窗、不需要点“下次再说”
 *         （满足“闪电启动”自动进入）；普通可选更新（原始 update_type==1）的 has_update 原样返回，
 *         仍弹带“下次再说”的可选更新窗。字段读不到时不动 has_update，退回 b) 的可选弹窗兜底。
 *      b) com.mihoyo.cloudgame.upgrade.entities.LatestReleaseData#getUpdateType()：
 *         2 → 1 作为兜底（即使 getHasUpdate Hook 失效，强制弹窗也只是变可选而不是不可取消）。
 *    资源包补丁更新（getPatch / ExecutingCloudSdkPatchDialogUpdateType）完全不受影响。
 *    注意：三个包的类名/方法名已逐一核对一致；jadx 里的 p043mihoyo / p049mihoyo /
 *    p046mihoyo 是 jadx 为避免与 com.miHoYo 大小写冲突加的前缀，不是真实运行包名，
 *    真实包名是 com.mihoyo.cloudgame...（代码里的 com.mihoyo.cloudgame.* 字面量与
 *    SMAP 源码路径均可佐证）。这里把 jadx 别名也列为候选，仅作兜底。
 *
 * 2) 云·终末地（com.hypergryph.cloud.endfield）：
 *    另一套框架 com.hypergryph.cloud.endfield.update.VersionUpdateService 把服务端
 *    action=1 映射为 VersionUpdateAction.FORCE_UPDATE、action=2 映射为
 *    NOT_FORCE_UPDATE；SplashActivity / HomeActivity / EnterGame 都用
 *    VersionCheckResult.getAction() 分流：FORCE_UPDATE 走单按钮强制弹窗
 *    （DialogUtils.showForceUpdateDialog，只能点“立即更新”）。
 *    Hook 点：com.hypergryph.cloud.core.model.VersionCheckResult#getAction()。
 *    把 FORCE_UPDATE 改成 IS_LATEST_VERSION：Splash/Home/EnterGame 都按“已是最新版本”继续，
 *    不弹强制窗、不阻塞“开始游戏/自动进入”；服务端 action=2 映射的普通可选更新仍是
 *    NOT_FORCE_UPDATE，保持带“下次再说”的可选弹窗；资源下载/安装（PackageUpdateManager）
 *    不经过这里。
 *
 * 边界：终末地还有服务端错误码 12107（CLIENT_VERSION_TOO_LOW）的硬门槛弹窗
 * “当前App版本过低，请前往官网进行更新”（dialog_message_version_too_low），
 * 出现在 exchange / node_list / dispatch / 钱包 / 商城等接口。服务端检测旧版本的依据是
 * 客户端主动上报的版本号：
 *   - 米哈游：所有 cloudgame REST 请求的公共头 x-rpc-app_version（以及 x-rpc-cover-session），
 *     由 com.mihoyo.cloudgame.commonlib.utils.a.q0() 生成，值来自硬编码 A()（7.3.0/4.8.0/3.4.0）；
 *     新版本号来自 getLatestRelease 响应的 LatestReleaseData.packageVersion。
 *   - 终末地：所有云 API 的 x-client-app-version 头 + 排队/调度 body 的 version（都来自
 *     AppUtils.getAppVersionName()）；更新检查请求另有 game_basic_infos[].version / client_version
 *     （来自 PackageUtils，独立于 AppUtils）。新版本号来自 mget_latest_game_info 响应的
 *     LatestGameUpdateInfo.version / VersionCheckResult.version。
 * 因此本 Hook 在“抓到新版本号后”，把【除更新检查请求之外】的云 API 上报版本改为新版本号：
 *   - 关闭服务端“旧版本过低/12107”这类功能门槛（能否完全绕过取决于服务端是否只看这些字段）；
 *   - 更新检查请求本身仍用真实旧版本上报（米哈游在进程内首次请求时尚未捕获新版本，
 *     终末地的更新检查走 gameupdate 库、不经过 AppUtils），所以每进程仍能拿到最新目标版本；
 *     强制更新已被抑制（不弹窗、直接继续启动），普通可选更新仍会弹可选提示，不会把“可选更新”一并抹掉。
 * 若服务端还校验其它字段（包签名、token、渠道、设备指纹等）或要求真实版本，仍可能失败；
 * 版本伪装有账号/合规风险，详见 内部研究记录（未随仓库分发）。
 *
 * 约定：安装时不受开关影响（回调里动态判断 HookUtil.feature）；回调内自行 try/catch，
 * 异常只记日志、绝不抛给目标 App。
 */
final class ForceUpdateHooks {

    /** 米哈游 LatestReleaseData.update_type：1 = 普通可选更新，2 = 强制更新。 */
    private static final int MIHOYO_UPDATE_TYPE_OPTIONAL = 1;
    private static final int MIHOYO_UPDATE_TYPE_FORCE = 2;

    /** 终末地 VersionUpdateAction 枚举常量名（Kotlin enum 名称保留，可直接按名字比较）。 */
    private static final String ENDFIELD_ACTION_FORCE = "FORCE_UPDATE";
    private static final String ENDFIELD_ACTION_LATEST = "IS_LATEST_VERSION";

    /** 米哈游 cloudgame 公共请求头里的版本字段（q0() 生成）。 */
    private static final String MIHOYO_HEADER_APP_VERSION = "x-rpc-app_version";
    private static final String MIHOYO_HEADER_COVER_SESSION = "x-rpc-cover-session";

    /**
     * 从更新检查响应中捕获到的“新版本号”。捕获后在当前进程内把上报给服务端的版本号改写为该值。
     * 只存放在内存里、不落盘：每个新进程都会先让更新检查用真实旧版本请求一次，从而刷新目标版本。
     */
    private static volatile String sSpoofVersion = "";

    /** 去重日志用。 */
    private static volatile String sLastSpoofLog = "";

    private ForceUpdateHooks() {
    }

    /**
     * 安装“移除强制更新”Hook。
     *
     * @param classLoader 目标 App 的 ClassLoader（Xposed 传入）
     * @param packageName 目标包名（用于区分米哈游云游戏 / 终末地两套框架与日志）
     */
    static void install(ClassLoader classLoader, String packageName) {
        if (classLoader == null) {
            ModuleLog.w("[移除强制更新] classLoader 为空，跳过: " + packageName);
            return;
        }
        try {
            if (ModuleInfo.ENDFIELD_PACKAGE.equals(packageName)) {
                installEndfield(classLoader);
            } else {
                installMiHoYo(classLoader, packageName);
            }
        } catch (Throwable error) {
            ModuleLog.e("[移除强制更新] 安装失败（已吞掉异常，目标应用继续运行）: " + packageName, error);
        }
    }

    // ---------------------------------------------------------------------
    // 米哈游云游戏：getHasUpdate() 对强制更新返回 false（不弹窗）；getUpdateType() 2 -> 1 兜底
    // ---------------------------------------------------------------------

    private static void installMiHoYo(ClassLoader classLoader, String packageName) {
        // 真实类名是 com.mihoyo.cloudgame...；其余是同名类的 jadx 别名，仅作兜底。
        Class<?> dataClass = HookUtil.findClass(classLoader,
                "com.mihoyo.cloudgame.upgrade.entities.LatestReleaseData",
                "com.p043mihoyo.cloudgame.upgrade.entities.LatestReleaseData",
                "com.p046mihoyo.cloudgame.upgrade.entities.LatestReleaseData",
                "com.p049mihoyo.cloudgame.upgrade.entities.LatestReleaseData");
        if (dataClass == null) {
            ModuleLog.w("[移除强制更新][云游戏] 未找到 LatestReleaseData，跳过（可能是版本差异）: " + packageName);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(dataClass, "getUpdateType", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                            return; // 功能关闭：原样返回
                        }
                        Object result = param.getResult();
                        if (!(result instanceof Integer)) {
                            return;
                        }
                        int updateType = ((Integer) result).intValue();
                        if (updateType == MIHOYO_UPDATE_TYPE_FORCE) {
                            // 强制更新 -> 可选更新：弹窗会出现“下次再说”，可继续启动。
                            param.setResult(MIHOYO_UPDATE_TYPE_OPTIONAL);
                            ModuleLog.i("[移除强制更新][云游戏] " + packageName
                                    + ": LatestReleaseData.update_type 2(强制) -> 1(可选)");
                        }
                    } catch (Throwable error) {
                        ModuleLog.e("[移除强制更新][云游戏] getUpdateType 回调异常", error);
                    }
                }
            });
            ModuleLog.i("[移除强制更新][云游戏] 已安装 LatestReleaseData.getUpdateType Hook: " + packageName);
        } catch (Throwable error) {
            ModuleLog.e("[移除强制更新][云游戏] 安装 LatestReleaseData.getUpdateType Hook 失败: " + packageName, error);
        }

        // 强力模式（闪电启动要求）：原始 update_type==2（强制更新）时，让 getHasUpdate() 返回 false，
        // 这样 UpgradeManager 直接走“无更新 → callback.a() → 继续启动”，不弹任何更新窗、不需要点“下次再说”；
        // 普通可选更新（原始 update_type==1）的 getHasUpdate() 原样返回，仍弹带“下次再说”的可选窗。
        // 必须读原始字段 updateType（getUpdateType() 已被上面的 Hook 改成 1，不能拿它判断）；
        // 读不到原始字段时宁可不改（退回 getUpdateType 2→1 的可选弹窗兜底），避免误藏可选更新。
        try {
            XposedHelpers.findAndHookMethod(dataClass, "getHasUpdate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                            return; // 功能关闭：原样返回
                        }
                        Object result = param.getResult();
                        if (!(result instanceof Boolean) || !((Boolean) result).booleanValue()) {
                            return; // 本来就没有更新
                        }
                        Object rawUpdateType = HookUtil.getFieldValue(param.thisObject, "updateType");
                        if (rawUpdateType instanceof Integer
                                && ((Integer) rawUpdateType).intValue() == MIHOYO_UPDATE_TYPE_FORCE) {
                            // 强制更新 -> 当作“无更新”：不弹窗、直接继续启动/自动进入
                            param.setResult(Boolean.FALSE);
                            ModuleLog.i("[移除强制更新][云游戏] " + packageName
                                    + ": 强制更新 has_update -> false（不弹窗，继续启动）");
                        }
                        // 原始 updateType==1（可选更新）：保持 has_update 原值，保留可选更新提示
                    } catch (Throwable error) {
                        ModuleLog.e("[移除强制更新][云游戏] getHasUpdate 回调异常", error);
                    }
                }
            });
            ModuleLog.i("[移除强制更新][云游戏] 已安装 LatestReleaseData.getHasUpdate Hook: " + packageName
                    + "（强制更新不弹窗，可选更新保留）");
        } catch (Throwable error) {
            ModuleLog.w("[移除强制更新][云游戏] 安装 LatestReleaseData.getHasUpdate Hook 失败（将退回 2→1 可选弹窗兜底）: "
                    + packageName + " " + error);
        }

        // 版本号伪装（用户建议）：抓到服务端下发的新版本号后，把后续云 API 上报的
        // x-rpc-app_version 改为新版本号，避免服务端按旧版本拒绝（若服务端有此类门槛）。
        installMiHoYoVersionCapture(classLoader, dataClass);
        installMiHoYoVersionSpoof(classLoader);
    }

    /**
     * 米哈游：捕获更新检查响应里的新版本号 LatestReleaseData.packageVersion。
     *
     * 抓 LatestReleaseBean.getData() 是因为 UpgradeManager.setLatestRelease 一进来就调用它
     * （即使更新弹窗因 dialog_num 次数限制被跳过，也能在继续启动前拿到新版本号）；
     * getPackageVersion() 再兜底一次（弹窗构造时也会读）。
     */
    private static void installMiHoYoVersionCapture(ClassLoader classLoader, Class<?> dataClass) {
        Class<?> beanClass = HookUtil.findClass(classLoader,
                "com.mihoyo.cloudgame.upgrade.entities.LatestReleaseBean",
                "com.p043mihoyo.cloudgame.upgrade.entities.LatestReleaseBean",
                "com.p046mihoyo.cloudgame.upgrade.entities.LatestReleaseBean",
                "com.p049mihoyo.cloudgame.upgrade.entities.LatestReleaseBean");
        if (beanClass != null) {
            try {
                XposedHelpers.findAndHookMethod(beanClass, "getData", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                                return;
                            }
                            Object data = param.getResult();
                            if (data == null) {
                                return;
                            }
                            Object version = HookUtil.getFieldValue(data, "packageVersion");
                            if (version instanceof String) {
                                rememberSpoofVersion((String) version, "LatestReleaseData.packageVersion");
                            }
                        } catch (Throwable error) {
                            ModuleLog.e("[移除强制更新][云游戏] LatestReleaseBean.getData 回调异常", error);
                        }
                    }
                });
            } catch (Throwable error) {
                ModuleLog.w("[移除强制更新][云游戏] 安装 LatestReleaseBean.getData 捕获 Hook 失败: " + error);
            }
        }
        if (dataClass != null) {
            try {
                XposedHelpers.findAndHookMethod(dataClass, "getPackageVersion", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                                return;
                            }
                            Object version = param.getResult();
                            if (version instanceof String) {
                                rememberSpoofVersion((String) version, "LatestReleaseData.getPackageVersion");
                            }
                        } catch (Throwable error) {
                            ModuleLog.e("[移除强制更新][云游戏] getPackageVersion 回调异常", error);
                        }
                    }
                });
            } catch (Throwable error) {
                ModuleLog.w("[移除强制更新][云游戏] 安装 getPackageVersion 捕获 Hook 失败: " + error);
            }
        }
    }

    /**
     * 米哈游：改写 cloudgame 公共请求头里的 x-rpc-app_version（及含版本号的 x-rpc-cover-session）。
     *
     * 所有 cloudgame REST 请求（含 getLatestRelease、登录/调度/排队/支付等）都会经过
     * LoginStatusInterceptor，由 commonlib.utils.a.q0() 生成公共头 Map。
     * 这里在 q0() 返回后复制并改写 Map，只动上报版本，不改 A()（避免影响关于页/埋点等本地逻辑）。
     * 若未来 q0() 改名/不存在，则回退为 Hook A()（静态返回版本号）。
     */
    private static void installMiHoYoVersionSpoof(ClassLoader classLoader) {
        Class<?> utilClass = HookUtil.findClass(classLoader,
                "com.mihoyo.cloudgame.commonlib.utils.a",
                "com.p043mihoyo.cloudgame.commonlib.utils.a",
                "com.p046mihoyo.cloudgame.commonlib.utils.a",
                "com.p049mihoyo.cloudgame.commonlib.utils.a");
        if (utilClass == null) {
            ModuleLog.w("[移除强制更新][云游戏] 未找到 commonlib.utils.a，无法改写上报版本号");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(utilClass, "q0", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        rewriteMiHoYoCommonHeaders(param);
                    } catch (Throwable error) {
                        ModuleLog.e("[移除强制更新][云游戏] q0 版本改回调异常", error);
                    }
                }
            });
            ModuleLog.i("[移除强制更新][云游戏] 已安装公共请求头版本改写 Hook: commonlib.utils.a.q0()");
            return;
        } catch (Throwable error) {
            ModuleLog.w("[移除强制更新][云游戏] 安装 q0() 版本改写 Hook 失败，回退 A(): " + error);
        }
        // 回退：q0() 不可用时直接改 A() 的返回值（会影响所有 A() 调用方，包括本地展示/埋点）。
        try {
            XposedHelpers.findAndHookMethod(utilClass, "A", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                            return;
                        }
                        String target = sSpoofVersion;
                        if (target == null || target.isEmpty()) {
                            return;
                        }
                        Object old = param.getResult();
                        if (old instanceof String && target.equals(old)) {
                            return;
                        }
                        param.setResult(target);
                        logSpoofOnce("[移除强制更新][云游戏]", String.valueOf(old), target);
                    } catch (Throwable error) {
                        ModuleLog.e("[移除强制更新][云游戏] A() 版本改回调异常", error);
                    }
                }
            });
            ModuleLog.i("[移除强制更新][云游戏] 已安装 A() 版本改写回退 Hook");
        } catch (Throwable error) {
            ModuleLog.w("[移除强制更新][云游戏] 回退 A() 版本改写 Hook 也失败: " + error);
        }
    }

    /** 复制 q0() 返回的公共头 Map，把 x-rpc-app_version 替换为捕获到的新版本号。 */
    private static void rewriteMiHoYoCommonHeaders(XC_MethodHook.MethodHookParam param) {
        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
            return;
        }
        String target = sSpoofVersion;
        if (target == null || target.isEmpty()) {
            return; // 尚未从更新检查响应中拿到新版本号：保持真实版本上报
        }
        Object result = param.getResult();
        if (!(result instanceof Map)) {
            return;
        }
        Map<?, ?> headers = (Map<?, ?>) result;
        Object oldVersion = headers.get(MIHOYO_HEADER_APP_VERSION);
        if (!(oldVersion instanceof String)) {
            return;
        }
        String old = (String) oldVersion;
        if (target.equals(old)) {
            return; // 已经是新版本号（如更新检查后同一进程内的再次请求），无需改写
        }
        Map<String, String> rewritten = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : headers.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();
            String text = value == null ? "" : String.valueOf(value);
            if (MIHOYO_HEADER_APP_VERSION.equals(key)) {
                rewritten.put(key, target);
            } else if (MIHOYO_HEADER_COVER_SESSION.equals(key) && !text.isEmpty()) {
                // 原值形如 CloudGame_Android_7.3.0_hk4e_cn，同步替换其中的版本号，避免头字段自相矛盾
                rewritten.put(key, text.replace(old, target));
            } else {
                rewritten.put(key, text);
            }
        }
        param.setResult(rewritten);
        logSpoofOnce("[移除强制更新][云游戏]", old, target);
    }

    // ---------------------------------------------------------------------
    // 终末地：VersionCheckResult.getAction() FORCE_UPDATE -> IS_LATEST_VERSION（可选更新仍 NOT_FORCE_UPDATE）
    // ---------------------------------------------------------------------

    private static void installEndfield(ClassLoader classLoader) {
        Class<?> resultClass = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.core.model.VersionCheckResult");
        if (resultClass == null) {
            ModuleLog.w("[移除强制更新][终末地] 未找到 VersionCheckResult，跳过（可能是版本差异）");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(resultClass, "getAction", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                            return; // 功能关闭：原样返回
                        }
                        Object result = param.getResult();
                        if (result == null || !(result instanceof Enum)) {
                            return;
                        }
                        if (!ENDFIELD_ACTION_FORCE.equals(((Enum<?>) result).name())) {
                            return; // IS_LATEST_VERSION / NOT_FORCE_UPDATE / ERROR 放行
                        }
                        Object latest = enumConstant(result.getClass(), ENDFIELD_ACTION_LATEST);
                        if (latest == null) {
                            ModuleLog.w("[移除强制更新][终末地] 找不到 IS_LATEST_VERSION 枚举常量，保持原值");
                            return;
                        }
                        // 强制更新 -> 当作“已是最新版本”：Splash/Home/EnterGame 都不弹强制窗、不阻塞“开始游戏”；
                        // 普通可选更新（action=2 → NOT_FORCE_UPDATE）保持原样，仍走带“下次再说”的可选弹窗。
                        param.setResult(latest);
                        ModuleLog.i("[移除强制更新][终末地] VersionCheckResult.action FORCE_UPDATE -> IS_LATEST_VERSION");
                    } catch (Throwable error) {
                        ModuleLog.e("[移除强制更新][终末地] getAction 回调异常", error);
                    }
                }
            });
            ModuleLog.i("[移除强制更新][终末地] 已安装 VersionCheckResult.getAction Hook");
        } catch (Throwable error) {
            ModuleLog.e("[移除强制更新][终末地] 安装 VersionCheckResult.getAction Hook 失败", error);
        }

        // 版本号伪装（用户建议）：抓到服务端下发的新版本号后，把云 API 上报的版本号改为新版本号。
        installEndfieldVersionCapture(classLoader, resultClass);
        installEndfieldVersionSpoof(classLoader);
    }

    /**
     * 终末地：捕获更新检查响应里的新版本号。
     *
     * 优先抓 com.hypergryph.gameupdate.model.LatestGameUpdateInfo.getVersion()：VersionUpdateService
     * 在映射 action 之前就会调用它（L50），无论强制/可选/最新，只要服务端返回了版本就能拿到；
     * 再用 VersionCheckResult.getVersion() 兜底。
     */
    private static void installEndfieldVersionCapture(ClassLoader classLoader, Class<?> resultClass) {
        Class<?> updateInfoClass = HookUtil.findClass(classLoader,
                "com.hypergryph.gameupdate.model.LatestGameUpdateInfo");
        if (updateInfoClass != null) {
            try {
                XposedHelpers.findAndHookMethod(updateInfoClass, "getVersion", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                                return;
                            }
                            Object version = param.getResult();
                            if (version instanceof String) {
                                rememberSpoofVersion((String) version, "LatestGameUpdateInfo.getVersion");
                            }
                        } catch (Throwable error) {
                            ModuleLog.e("[移除强制更新][终末地] LatestGameUpdateInfo.getVersion 回调异常", error);
                        }
                    }
                });
            } catch (Throwable error) {
                ModuleLog.w("[移除强制更新][终末地] 安装 LatestGameUpdateInfo.getVersion 捕获 Hook 失败: " + error);
            }
        }
        if (resultClass != null) {
            try {
                XposedHelpers.findAndHookMethod(resultClass, "getVersion", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                                return;
                            }
                            Object version = param.getResult();
                            if (version instanceof String) {
                                rememberSpoofVersion((String) version, "VersionCheckResult.getVersion");
                            }
                        } catch (Throwable error) {
                            ModuleLog.e("[移除强制更新][终末地] VersionCheckResult.getVersion 回调异常", error);
                        }
                    }
                });
            } catch (Throwable error) {
                ModuleLog.w("[移除强制更新][终末地] 安装 VersionCheckResult.getVersion 捕获 Hook 失败: " + error);
            }
        }
    }

    /**
     * 终末地：改写云 API 上报的版本号。
     *
     * 服务端看到的版本来自：
     *   - HeaderInterceptor 的 x-client-app-version 头（所有云 REST 请求）；
     *   - CloudQueueHelper.buildQueueBody 的 QueueDispatchBody.version（排队/调度 body）；
     *   - UserCenterFragment 的 H5 链接 version 参数；
     * 三者都调用 AppUtils.getAppVersionName(Context)。Hook 它即可统一改为新版本号。
     * 更新检查（gameupdate 库）走 PackageUtils.getLocalVersion()/getSystemLocalVersion()，不经过
     * AppUtils，因此仍用真实旧版本上报，能继续拿到最新目标版本与可选/强制更新信息。
     */
    private static void installEndfieldVersionSpoof(ClassLoader classLoader) {
        Class<?> appUtilsClass = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.core.tools.AppUtils");
        if (appUtilsClass == null) {
            ModuleLog.w("[移除强制更新][终末地] 未找到 AppUtils，无法改写上报版本号");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(appUtilsClass, "getAppVersionName", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)) {
                                    return;
                                }
                                String target = sSpoofVersion;
                                if (target == null || target.isEmpty()) {
                                    return;
                                }
                                Object old = param.getResult();
                                if (old instanceof String && target.equals(old)) {
                                    return;
                                }
                                param.setResult(target);
                                logSpoofOnce("[移除强制更新][终末地]", String.valueOf(old), target);
                            } catch (Throwable error) {
                                ModuleLog.e("[移除强制更新][终末地] getAppVersionName 回调异常", error);
                            }
                        }
                    });
            ModuleLog.i("[移除强制更新][终末地] 已安装 AppUtils.getAppVersionName 版本改写 Hook");
        } catch (Throwable error) {
            ModuleLog.e("[移除强制更新][终末地] 安装 AppUtils.getAppVersionName Hook 失败", error);
        }
    }

    /** 记录从更新检查响应里拿到的新版本号（非空、形如版本号）；变化时打一条日志。 */
    private static void rememberSpoofVersion(String rawVersion, String source) {
        try {
            if (rawVersion == null) {
                return;
            }
            String version = rawVersion.trim();
            if (!isPlausibleVersion(version)) {
                return;
            }
            String previous = sSpoofVersion;
            if (version.equals(previous)) {
                return;
            }
            sSpoofVersion = version;
            ModuleLog.i("[移除强制更新] 记录服务端新版本号: " + version + "（来源 " + source + "）"
                    + (previous.isEmpty() ? "" : "，旧值 " + previous));
        } catch (Throwable error) {
            ModuleLog.e("[移除强制更新] 记录新版本号异常", error);
        }
    }

    /** 只接受“像版本号”的字符串（1~32 位，由数字/字母/._- 组成且至少含一个数字），避免误抓普通字符串。 */
    private static boolean isPlausibleVersion(String version) {
        if (version == null || version.isEmpty() || version.length() > 32) {
            return false;
        }
        boolean hasDigit = false;
        for (int i = 0; i < version.length(); i++) {
            char c = version.charAt(i);
            if (c >= '0' && c <= '9') {
                hasDigit = true;
            } else if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '.' || c == '_' || c == '-')) {
                return false;
            }
        }
        return hasDigit;
    }

    /** 上报版本号被改写时打一条去重日志（避免每个请求都刷日志）。 */
    private static void logSpoofOnce(String prefix, String oldVersion, String newVersion) {
        String signature = prefix + "|" + oldVersion + "->" + newVersion;
        if (signature.equals(sLastSpoofLog)) {
            return;
        }
        sLastSpoofLog = signature;
        ModuleLog.i(prefix + " 上报版本号改写: " + oldVersion + " -> " + newVersion);
    }

    /** 按枚举常量名取枚举值；失败返回 null。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumConstant(Class<?> enumClass, String name) {
        if (enumClass == null || name == null || !enumClass.isEnum()) {
            return null;
        }
        try {
            return Enum.valueOf((Class<? extends Enum>) enumClass, name);
        } catch (Throwable ignored) {
            // 退回遍历常量
        }
        try {
            Object[] constants = enumClass.getEnumConstants();
            if (constants != null) {
                for (Object constant : constants) {
                    if (constant instanceof Enum && name.equals(((Enum<?>) constant).name())) {
                        return constant;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 取不到枚举常量
        }
        return null;
    }
}
