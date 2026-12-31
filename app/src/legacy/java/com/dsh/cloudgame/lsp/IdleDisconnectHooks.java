package com.dsh.cloudgame.lsp;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * remove_idle_disconnect：移除 5 分钟无操作自动断开（实验性）。云游戏客户端 4 包。
 *
 * 设计目标：不伪造输入、不影响用户正常操作，只拦截“长时间未操作”这条自动断开链路。
 * 关闭开关（或总开关）时完全退化：直接执行原生方法。
 *
 * 一、云·终末地（com.hypergryph.cloud.endfield，WeLink/蔚领 SDK，1.7.0 逆向量化证据）
 *   1) 空闲计时在 WeLink native（assets/wl_game.apk 的 libwlcgcore.so）：用户在 5 分钟内未触屏/按键，
 *      native 通过插件 MsgFromCpp("NoInputNotify", noInputTime, noInputTotal) 通知 Java 插件
 *      com.welink.mobile（混淆类 pcgwqv.pcgcoq.pcghqb），插件再回调宿主
 *      CloudBridge.startGameInfo(6066, JSON)；宿主 processLongTimeNoOption 解析
 *      {active,noInputTime,noInputTotal} 并派发 GameUIEvent(LongTimeNoOption)，
 *      PlayGameActivity$observerUIEvent$5 → ReminderViewHelper.handleLongTimeNoOptionNotice
 *      只负责显示 “N 秒后断开” 的倒计时提醒（Java 层不发送任何断开请求）。
 *   2) 倒计时结束/native 判定超时后，native 通过 WLCG 回调错误码 1020
 *      （WLGameErrorCode.USER_LONG_TIME_NO_OPTION）→ CloudBridge.startGameError(1020, msg, detail)
 *      → PlayGameActivity$observerGameError$1.onChanged 弹「长时间未操作」对话框，
 *      确定回调 = finish() → onDestroy() → HGCloudGameSdk.exitGame() → WLCloudSdkHolder.exitGame()
 *      → WLCGConfig.exitGame()（向服务端发送退出请求）。全工程仅手动退出（GameSettingFragment）与
 *      PlayGameActivity.onDestroy 两处调用 exitGame，因此拦截这两条宿主流程即可阻止自动退出请求。
 *   Hook 点（宿主类，稳定、非混淆）：
 *      - CloudBridge.processLongTimeNoOption(String)：空闲通知进入宿主的唯一入口（直接跳过）。
 *      - CloudBridge.startGameInfo(int, String)：消息码 6066 时跳过（不显示倒计时提醒）。
 *      - CloudBridge.startGameError(int, String, String)：错误码 1020 时跳过（不弹退出对话框、不 finish）。
 *   局限：native 侧如果自行关闭视频流（不走宿主 exitGame），宿主层拦截只能保住页面不被结束；
 *   需在真机上以 5 分钟无操作实测确认（模拟器已用云·终末地 1.7.0 验证，见 README）。
 *
 * 二、米哈游云游戏（云·原神 7.3.0 / 云·星穹铁道 4.8.0 / 云·绝区零 3.4.0，三包同构，已按 APK 逆向校正）
 *   SDK 回调（native → Java）落在 com.mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder（classes4.dex）：
 *   1) onGameInfo(int code, String json)：
 *        -1041 → ugc 通知并埋点；-1039 → parseGameControlMode；-1025 → onGameStopInternal(code,json,false)；
 *        -1021 → json{kickout_timeout, count_down}（毫秒）→ noOperationTip(count_down/1000, (kickout_timeout-count_down)/1000)。
 *      BaseSdkHolder.noOperationTip(int, int)（classes5.dex）：首次进入时记录 PLAYER_NO_ACTION_START 与
 *        mNoOperationTimekeepingStartTime，mNoOperationTimekeeping=true，读 remote config
 *        time_of_no_operation_tip（默认 20s，夹在 10..61）→ 若 countdown > 该阈值则通过
 *        mMainViewModel.W().d(Pair(TRUE, countdown)) 让界面显示“N 秒后退出”倒计时提醒。
 *   2) onGameStop(int code, String json)：直接 onGameStopInternal(code, json, true)；
 *      onGameStopInternal 中 code == -1022 → handleLongTimeNoOperation(code, z)（$default 把 z 补成 true）
 *        → mNoOperationTimekeeping=false + 埋点 PLAYER_NO_ACTION_END + dialogCloseGameClick(?, 8, $j)
 *        → 弹「时间到」确认框（m4.e，确认回调 BaseSdkHolder$h）→ onConfirmClickBlock.invoke()（$j 只埋点）
 *        → MainActivity.j2(p1)/g2(p2) → dialog.dismiss() → MainActivity.finish()；
 *        返回后 onGameStopInternal 末尾还会调用 BaseSdkHolder.comboExit() → MHYCombo.accountModule().exitGame(cb)。
 *      其他 code：-1025 → cloudSdkExitGame()；-1017 → showKickOffDialog / showUnknownDialog；
 *        其余未知码 → dialogCloseGameClick(...)（通用“关闭游戏”弹窗）。
 *   Hook 点（精确签名，仅命中无操作码时跳过；其它码/关闭开关时完全透传）：
 *      - MihoyoSdkHolder.onGameInfo(int, String)：code == -1021 跳过（不显示无操作倒计时提醒）。
 *      - MihoyoSdkHolder.onGameStop(int, String)：code == -1022 跳过（不弹窗、不 finish、不 comboExit）。
 *      - BaseSdkHolder.noOperationTip(int, int)：兜底跳过倒计时提醒。
 *      - BaseSdkHolder.handleLongTimeNoOperation(int, boolean)：兜底跳过退出流程（不弹窗）。
 *   局限：-1022 是否同时伴随服务端停流需真机实测；若停流发生在服务端，拦截后可能只剩页面。
 */
final class IdleDisconnectHooks {

    private static final String PREFIX = "[无操作断开] ";

    /** 云·终末地宿主桥接类（1.7.0：com.hypergryph.cloud.cloudgame.bridge.CloudBridge）。 */
    private static final String ENDFIELD_BRIDGE_CLASS =
            "com.hypergryph.cloud.cloudgame.bridge.CloudBridge";
    /** WLMessageCode.LONG_TIME_NO_OPTION = 6066。 */
    private static final int ENDFIELD_MSG_LONG_TIME_NO_OPTION = 6066;
    /** WLGameErrorCode.USER_LONG_TIME_NO_OPTION = 1020。 */
    private static final int ENDFIELD_ERR_USER_LONG_TIME_NO_OPTION = 1020;

    /** 米哈游云游戏 SDK 回调持有者（三包一致：com.mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder）。 */
    private static final String MIHOYO_SDK_HOLDER_CLASS =
            "com.mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder";
    /** 米哈游云游戏 SDK 基类（三包一致：com.mihoyo.gamecloud.playcenter.third.BaseSdkHolder）。 */
    private static final String MIHOYO_BASE_SDK_HOLDER_CLASS =
            "com.mihoyo.gamecloud.playcenter.third.BaseSdkHolder";

    /** MihoyoSdkHolder.onGameInfo 的 code：-1021 = 长时间未操作提醒（json 带 kickout_timeout / count_down）。 */
    private static final int MIHOYO_INFO_NO_OPERATION = -1021;
    /** MihoyoSdkHolder.onGameStop 的 code：-1022 = 长时间未操作最终踢出（弹窗 → finish → 退出）。 */
    private static final int MIHOYO_STOP_NO_OPERATION = -1022;

    private static final AtomicBoolean sEndfieldInfoLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sEndfieldErrorLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sEndfieldNotifyLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sMiHoYoInfoLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sMiHoYoStopLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sMiHoYoBaseTipLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sMiHoYoBaseLongTimeLogged = new AtomicBoolean(false);

    private IdleDisconnectHooks() {
    }

    /** 安装入口：由 EndfieldHooks / MiHoYoCloudHooks 在各自进程里调用。 */
    static void install(ClassLoader classLoader, String packageName) {
        if (classLoader == null || packageName == null) {
            ModuleLog.w(PREFIX + "classLoader/packageName 为空，跳过");
            return;
        }
        try {
            if (ModuleInfo.ENDFIELD_PACKAGE.equals(packageName)) {
                installEndfield(classLoader);
            } else if (ModuleInfo.isMiHoYoCloudPackage(packageName)) {
                installMiHoYo(classLoader);
            } else {
                ModuleLog.w(PREFIX + "非云游戏客户端，跳过: " + packageName);
            }
        } catch (Throwable error) {
            ModuleLog.e(PREFIX + "安装失败（已吞掉异常，目标应用继续运行）: " + packageName, error);
        }
    }

    // =========================================================================
    // 云·终末地
    // =========================================================================

    private static void installEndfield(final ClassLoader classLoader) {
        final Class<?> bridge = HookUtil.findClass(classLoader, ENDFIELD_BRIDGE_CLASS);
        if (bridge == null) {
            ModuleLog.w(PREFIX + "[终末地] 未找到 CloudBridge（版本差异？），无法安装空闲断开 Hook");
            return;
        }
        int hooked = 0;

        // 1) processLongTimeNoOption(String)：空闲通知解析/派发入口，直接跳过（不显示倒计时提醒）。
        final XC_MethodHook notifyHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT)) {
                        return;
                    }
                    param.setResult(null);
                    if (sEndfieldNotifyLogged.compareAndSet(false, true)) {
                        ModuleLog.i(PREFIX + "[终末地] 已拦截 processLongTimeNoOption（关闭无操作倒计时提醒）");
                    }
                } catch (Throwable error) {
                    ModuleLog.e(PREFIX + "[终末地] processLongTimeNoOption 回调异常", error);
                }
            }
        };
        for (Method method : HookUtil.findMethods(bridge, "processLongTimeNoOption")) {
            try {
                XposedBridge.hookMethod(method, notifyHook);
                hooked++;
            } catch (Throwable error) {
                ModuleLog.e(PREFIX + "[终末地] Hook processLongTimeNoOption 失败", error);
            }
        }

        // 2) startGameInfo(int, String)：消息码 6066（LONG_TIME_NO_OPTION）跳过。
        final XC_MethodHook infoHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT)) {
                        return;
                    }
                    if (!hasIntArg(param.args, ENDFIELD_MSG_LONG_TIME_NO_OPTION)) {
                        return;
                    }
                    param.setResult(defaultReturnValue(param.method));
                    if (sEndfieldInfoLogged.compareAndSet(false, true)) {
                        ModuleLog.i(PREFIX + "[终末地] 已拦截 startGameInfo(6066) 长时间未操作消息（无操作提醒/倒计时不再触发）");
                    }
                } catch (Throwable error) {
                    ModuleLog.e(PREFIX + "[终末地] startGameInfo 回调异常", error);
                }
            }
        };
        for (Method method : HookUtil.findMethods(bridge, "startGameInfo")) {
            if (!hasIntegerParam(method)) {
                continue;
            }
            try {
                XposedBridge.hookMethod(method, infoHook);
                hooked++;
            } catch (Throwable error) {
                ModuleLog.e(PREFIX + "[终末地] Hook startGameInfo 失败", error);
            }
        }

        // 3) startGameError(int, String, String)：错误码 1020（USER_LONG_TIME_NO_OPTION）跳过，
        //    不弹「长时间未操作」退出对话框 → 不 finish → onDestroy 不触发 exitGame 请求。
        final XC_MethodHook errorHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT)) {
                        return;
                    }
                    if (!hasIntArg(param.args, ENDFIELD_ERR_USER_LONG_TIME_NO_OPTION)) {
                        return;
                    }
                    param.setResult(defaultReturnValue(param.method));
                    if (sEndfieldErrorLogged.compareAndSet(false, true)) {
                        ModuleLog.i(PREFIX + "[终末地] 已拦截 startGameError(1020) USER_LONG_TIME_NO_OPTION（不再弹窗/退出，连接保持）");
                    }
                } catch (Throwable error) {
                    ModuleLog.e(PREFIX + "[终末地] startGameError 回调异常", error);
                }
            }
        };
        for (Method method : HookUtil.findMethods(bridge, "startGameError")) {
            if (!hasIntegerParam(method)) {
                continue;
            }
            try {
                XposedBridge.hookMethod(method, errorHook);
                hooked++;
            } catch (Throwable error) {
                ModuleLog.e(PREFIX + "[终末地] Hook startGameError 失败", error);
            }
        }

        if (hooked == 0) {
            ModuleLog.w(PREFIX + "[终末地] CloudBridge 上未安装任何空闲断开 Hook（方法签名不匹配？）");
        } else {
            ModuleLog.i(PREFIX + "[终末地] 空闲断开 Hook 安装完成，共 " + hooked + " 个（CloudBridge.startGameInfo/startGameError/processLongTimeNoOption）");
        }
    }

    // =========================================================================
    // 米哈游云游戏（云·原神 / 云·星穹铁道 / 云·绝区零）
    // =========================================================================

    private static void installMiHoYo(final ClassLoader classLoader) {
        int hooked = 0;
        final Class<?> sdkHolder = HookUtil.findClass(classLoader, MIHOYO_SDK_HOLDER_CLASS);
        if (sdkHolder == null) {
            ModuleLog.w(PREFIX + "[云游戏] 未找到 " + MIHOYO_SDK_HOLDER_CLASS
                    + "（版本差异？），无法安装空闲断开 Hook");
            return;
        }
        // 1) onGameInfo(int, String)：code == -1021 时跳过（不显示无操作倒计时提醒）。
        hooked += hookMiHoYoExact(sdkHolder, "onGameInfo",
                new Class<?>[]{int.class, String.class}, MIHOYO_INFO_NO_OPERATION,
                "[云游戏] 已拦截 MihoyoSdkHolder.onGameInfo(-1021) 长时间未操作提醒（不再显示退出倒计时）",
                sMiHoYoInfoLogged);
        // 2) onGameStop(int, String)：code == -1022 时跳过（不弹窗、不 finish、不 comboExit，连接保持）。
        hooked += hookMiHoYoExact(sdkHolder, "onGameStop",
                new Class<?>[]{int.class, String.class}, MIHOYO_STOP_NO_OPERATION,
                "[云游戏] 已拦截 MihoyoSdkHolder.onGameStop(-1022) 长时间未操作踢出（不再弹窗/finish/退出）",
                sMiHoYoStopLogged);

        // 3) 兜底：BaseSdkHolder 的两个下游方法（只在无操作链路中被调用，跳过不影响其它错误码）。
        final Class<?> baseHolder = HookUtil.findClass(classLoader, MIHOYO_BASE_SDK_HOLDER_CLASS);
        if (baseHolder == null) {
            ModuleLog.w(PREFIX + "[云游戏] 未找到 " + MIHOYO_BASE_SDK_HOLDER_CLASS + "（兜底 Hook 跳过）");
        } else {
            hooked += hookMiHoYoExact(baseHolder, "noOperationTip",
                    new Class<?>[]{int.class, int.class}, null,
                    "[云游戏] 已拦截 BaseSdkHolder.noOperationTip（无操作提醒倒计时）",
                    sMiHoYoBaseTipLogged);
            hooked += hookMiHoYoExact(baseHolder, "handleLongTimeNoOperation",
                    new Class<?>[]{int.class, boolean.class}, null,
                    "[云游戏] 已拦截 BaseSdkHolder.handleLongTimeNoOperation（无操作退出流程）",
                    sMiHoYoBaseLongTimeLogged);
        }

        if (hooked == 0) {
            ModuleLog.w(PREFIX + "[云游戏] MihoyoSdkHolder/BaseSdkHolder 上未安装任何空闲断开 Hook（方法签名不匹配？）");
        } else {
            ModuleLog.i(PREFIX + "[云游戏] 空闲断开 Hook 安装完成，共 " + hooked
                    + " 个（MihoyoSdkHolder.onGameInfo/onGameStop + BaseSdkHolder.noOperationTip/handleLongTimeNoOperation）");
        }
    }

    /**
     * 给指定类的精确签名方法装 before Hook：功能开启且（codeFilter == null 或第 1 个实参等于 codeFilter）时跳过原方法。
     * 找不到方法只记日志、返回 0。
     */
    private static int hookMiHoYoExact(final Class<?> type, final String name, final Class<?>[] params,
                                       final Integer codeFilter, final String logMessage,
                                       final AtomicBoolean logged) {
        final Method method = HookUtil.findMethod(type, name, params);
        if (method == null) {
            ModuleLog.w(PREFIX + "[云游戏] 未找到方法 " + type.getSimpleName() + "#" + name + "（签名不匹配，跳过）");
            return 0;
        }
        try {
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT)) {
                            return;
                        }
                        if (codeFilter != null) {
                            if (param.args == null || param.args.length < 1
                                    || !(param.args[0] instanceof Integer)
                                    || ((Integer) param.args[0]).intValue() != codeFilter.intValue()) {
                                return;
                            }
                        }
                        param.setResult(defaultReturnValue(param.method));
                        if (logged.compareAndSet(false, true)) {
                            ModuleLog.i(PREFIX + logMessage);
                        }
                    } catch (Throwable error) {
                        ModuleLog.e(PREFIX + "[云游戏] 空闲断开回调异常: " + name, error);
                    }
                }
            });
            return 1;
        } catch (Throwable error) {
            ModuleLog.e(PREFIX + "[云游戏] Hook " + type.getSimpleName() + "#" + name + " 失败", error);
            return 0;
        }
    }

    // =========================================================================
    // 工具方法
    // =========================================================================

    /** 实参里是否有 int/Integer/Short/Byte（或其包装）等于给定值。 */
    private static boolean hasIntArg(Object[] args, int expected) {
        if (args == null) {
            return false;
        }
        for (Object arg : args) {
            if (arg instanceof Integer && ((Integer) arg).intValue() == expected) {
                return true;
            }
            if (arg instanceof Short && ((Short) arg).shortValue() == expected) {
                return true;
            }
            if (arg instanceof Byte && ((Byte) arg).byteValue() == expected) {
                return true;
            }
        }
        return false;
    }

    /** 方法参数里是否含 int/Integer 等整数类型（用于筛选可能携带错误码的方法）。 */
    private static boolean hasIntegerParam(Method method) {
        Class<?>[] params;
        try {
            params = method.getParameterTypes();
        } catch (Throwable ignored) {
            return false;
        }
        if (params == null) {
            return false;
        }
        for (Class<?> param : params) {
            if (param == int.class || param == Integer.class
                    || param == short.class || param == Short.class
                    || param == byte.class || param == Byte.class
                    || param == long.class || param == Long.class) {
                return true;
            }
        }
        return false;
    }

    /** 跳过原方法时应设置的返回值：void → null；boolean → false；int → 0；其余引用返回 null。 */
    private static Object defaultReturnValue(Object methodObj) {
        try {
            if (methodObj instanceof Method) {
                Class<?> returnType = ((Method) methodObj).getReturnType();
                if (returnType == void.class) {
                    return null;
                }
                if (returnType == boolean.class || returnType == Boolean.class) {
                    return Boolean.FALSE;
                }
                if (returnType == int.class || returnType == Integer.class) {
                    return Integer.valueOf(0);
                }
                if (returnType == long.class || returnType == Long.class) {
                    return Long.valueOf(0L);
                }
            }
        } catch (Throwable ignored) {
            // 反射失败按 null 处理
        }
        return null;
    }
}
