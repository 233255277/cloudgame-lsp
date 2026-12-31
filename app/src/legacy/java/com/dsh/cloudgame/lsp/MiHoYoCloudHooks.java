package com.dsh.cloudgame.lsp;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 米哈游云游戏业务 Hook 安装入口（云·原神 / 云·星穹铁道 / 云·绝区零）。
 *
 * 本类负责开关 1-4（移动网络提示改 Toast、闪电启动、移除网络检测、移除性能/网络提示）与
 * 安装器接线；开关 6/7（画质增强）由 {@code MiHoYoVideoEnhanceHooks} 提供，
 * 强制更新由 {@code ForceUpdateHooks}，绝区零排队/保活由 {@code ZzzQueueHooks} / {@code KeepAliveHooks}
 * 提供，若这些类存在则由 {@link #installExternalHooks} 反射调用，不存在也不影响编译。
 *
 * 运行时类名说明：JADX 输出里的 {@code com.p043mihoyo.*} 在 APK 运行时的真实包名是
 * {@code com.mihoyo.*}（AndroidManifest 与 ARouter 字符串均可证明）；因此本文件同时尝试
 * {@code com.mihoyo.*} 与 {@code com.p043mihoyo.*} 两种候选类名。
 *
 * 已确认的 ys 7.3.0 证据见内部研究记录（未随仓库分发）。
 */
final class MiHoYoCloudHooks {

    private static final String[] CLOUD_PREFIXES = {"com.mihoyo.", "com.p043mihoyo."};

    /** 弹窗/页面 provider 自动点击确认后等待的时间，确保 dialog 已完成 show()。 */
    private static final long DIALOG_AUTO_CONFIRM_DELAY_MS = 150L;

    /** 弹窗自动确认去重（同一个 Dialog 只处理一次）。 */
    private static final WeakHashMap<Object, Boolean> sAutoConfirmedDialogs = new WeakHashMap<Object, Boolean>();

    /** 闪电启动自动触发去重（同一个首页 View 只处理一次）。 */
    private static final WeakHashMap<Object, Boolean> sAutoLaunchTriggered = new WeakHashMap<Object, Boolean>();

    /** 闪启动兜底（直接 U0(4) 拉起）去重。 */
    private static final WeakHashMap<Object, Boolean> sFallbackLaunchTriggered = new WeakHashMap<Object, Boolean>();

    /** module_instantLaunch 字段是否写入成功（用于决定是否需要 U0(4) 兜底）。 */
    private static volatile boolean sInstantLaunchFlagSet = false;

    /** 是否已观察到启动链开始（MainGameHomePage.U0(int) 被调用）；用于避免重复点击/重复兜底。 */
    private static volatile boolean sLaunchStarted = false;

    private static volatile int sConfirmTvId = -1;
    private static volatile int sCancelTvId = -1;
    private static volatile String sResolvedPackage = null;

    private MiHoYoCloudHooks() {
    }

    /** 安装入口：按功能逐项登记（每项用 safeRun 隔离，避免单点失败拖垮其他功能）。 */
    static void install(final XC_LoadPackage.LoadPackageParam lpParam) {
        final String packageName = lpParam.packageName;

        ModulePrefs.Snapshot prefs = TargetPrefs.load();
        if (prefs.isEmpty()) {
            ModuleLog.i("[云游戏] 未读到已保存配置，使用默认值（全部关闭）");
        }
        ModuleLog.i("[云游戏] 安装业务 Hook: package=" + packageName
                + ", process=" + lpParam.processName
                + ", master=" + prefs.isEnabled()
                + ", mobileNetworkToast=" + prefs.getBoolean(ModuleInfo.KEY_MOBILE_NETWORK_TOAST, false)
                + ", instantLaunch=" + prefs.getBoolean(ModuleInfo.KEY_INSTANT_LAUNCH, false)
                + ", removeNetworkCheck=" + prefs.getBoolean(ModuleInfo.KEY_REMOVE_NETWORK_CHECK, false)
                + ", removePerfWarnings=" + prefs.getBoolean(ModuleInfo.KEY_REMOVE_PERF_WARNINGS, false)
                + ", videoEnhanceKeep=" + prefs.getBoolean(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP, false)
                + ", videoEnhanceShow=" + prefs.getBoolean(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW, false));

        // 开关 1/3/4 由专项子模块 MiHoYoPromptHooks 负责（若已合入）；未合入时用本类内的兜底实现。
        final boolean promptHooksPresent = externalClassPresent(lpParam,
                "com.dsh.cloudgame.lsp.MiHoYoPromptHooks");

        // 即使总开关当前关闭也安装 Hook：回调里会检查总开关并直接放行，
        // 这样用户在设置页重新开启后不用再杀进程/重启设备。
        if (promptHooksPresent) {
            ModuleLog.i("检测到 MiHoYoPromptHooks，开关 1/3/4 交给它处理（本类兜底实现不安装）");
        } else {
            HookUtil.safeRun("移动网络提示改为仅 Toast（兜底）", new Runnable() {
                @Override
                public void run() {
                    installMobileNetworkToast(lpParam);
                }
            });
            HookUtil.safeRun("移除网络检测（兜底）", new Runnable() {
                @Override
                public void run() {
                    installRemoveNetworkCheck(lpParam);
                }
            });
            HookUtil.safeRun("移除性能与网络警告（兜底）", new Runnable() {
                @Override
                public void run() {
                    installRemovePerfWarnings(lpParam);
                }
            });
        }
        HookUtil.safeRun("闪电启动", new Runnable() {
            @Override
            public void run() {
                installInstantLaunch(lpParam);
            }
        });
        // 开关 6/7 统一由 MiHoYoVideoEnhanceHooks 负责（在 installExternalHooks 中反射接线）。
        // 旧的 View.setVisibility(clSuperResolution/swSuperResolution) 与旧 openSuperResolution 兜底已停用（不再调用），
        // 避免与新模块双重 Hook；下方 installVideoEnhanceKeep/Show 仅为历史遗留的死代码（不安装）。
        HookUtil.safeRun("接入子模块（强制更新/绝区零排队/保活/画质增强）", new Runnable() {
            @Override
            public void run() {
                installExternalHooks(lpParam);
            }
        });
        HookUtil.safeRun("移除 5 分钟无操作断开", new Runnable() {
            @Override
            public void run() {
                IdleDisconnectHooks.install(lpParam.classLoader, lpParam.packageName);
            }
        });

        ModuleLog.i("[云游戏] 业务 Hook 安装流程结束: " + packageName);
    }

    // =========================================================================
    // 1) mobile_network_toast：启动时移动网络检测由弹窗阻塞改为仅 Toast
    // =========================================================================

    /**
     * 证据（ys 7.3.0，见 FINDINGS-mihoyo.md）：
     *  - com.mihoyo.cloudgame.main.startup.task.CheckNetworkTypeTask.a(Context, LaunchInfo)：
     *    非 WiFi 且 !skipCheckNetworkType 时弹 CheckNetworkTypeDialog（确认=继续，取消=返回主界面并报
     *    LauncherError.NOT_ALLOW_USE_MOBILE）；确认回调会 setSkipCheckNetworkType(true) 后继续。
     *    这里在进入方法前直接 setSkipCheckNetworkType(true) 并 Toast，方法自身就会走 f(info) 继续。
     *  - com.mihoyo.cloudgame.view.InstantLaunchCheckNetworkDialog（闪电启动时非 WiFi 的网络提示）：
     *    在 onStart 之后自动点击“继续使用移动网络”（confirmTv）并 Toast；若找不到确认按钮则调用
     *    onConfirm(Boolean.TRUE) 回调。
     *  - CommonAlertPageProvider 的 snapshot 网络提示（若走 l10nKey 分支）：同样 Toast + 自动确认。
     */
    static void installMobileNetworkToast(final XC_LoadPackage.LoadPackageParam lpParam) {
        final ClassLoader cl = lpParam.classLoader;
        final String pkg = lpParam.packageName;

        // 1.1 启动链路的移动网络检查任务（类名未混淆，三包应一致）
        Class<?> checkTask = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.main.startup.task.CheckNetworkTypeTask",
                "com.p043mihoyo.cloudgame.main.startup.task.CheckNetworkTypeTask");
        if (checkTask != null) {
            try {
                XposedBridge.hookAllMethods(checkTask, "a", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args == null || param.args.length != 2 || !(param.args[0] instanceof Context)) {
                                return;
                            }
                            boolean toast = HookUtil.feature(ModuleInfo.KEY_MOBILE_NETWORK_TOAST);
                            boolean silent = HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK);
                            if (!toast && !silent) {
                                return;
                            }
                            Object info = param.args[1];
                            if (info == null || !info.getClass().getName().endsWith(".LaunchInfo")) {
                                return;
                            }
                            // 原逻辑在 WiFi 下本来就不弹窗（NetworkUtils.g() 为 true），此时不要误弹 Toast。
                            if (isOnWifi((Context) param.args[0])) {
                                return;
                            }
                            if (!setSkipCheckNetworkType(info)) {
                                ModuleLog.w("CheckNetworkTypeTask: 无法写入 skipCheckNetworkType，保持原逻辑");
                                return;
                            }
                            if (toast) {
                                showToast((Context) param.args[0], "cg_ingame_cellular_toast_content",
                                        "当前为非 Wi-Fi 环境，请注意流量消耗");
                            }
                            ModuleLog.i("CheckNetworkTypeTask: 跳过移动网络弹窗" + (toast ? "，改为 Toast" : "（静默跳过）"));
                        } catch (Throwable t) {
                            ModuleLog.e("CheckNetworkTypeTask Hook 异常", t);
                        }
                    }
                });
                ModuleLog.i("已 Hook CheckNetworkTypeTask.a(Context, LaunchInfo)");
            } catch (Throwable t) {
                ModuleLog.e("Hook CheckNetworkTypeTask 失败", t);
            }
        } else {
            ModuleLog.w("未找到 CheckNetworkTypeTask（类名候选均不存在）");
        }

        // 1.2 闪电启动 / snapshot 的移动网络提示弹窗：Toast + 自动确认
        Class<?> netDialog = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.view.InstantLaunchCheckNetworkDialog",
                "com.p043mihoyo.cloudgame.view.InstantLaunchCheckNetworkDialog");
        if (netDialog != null) {
            try {
                XposedBridge.hookAllMethods(netDialog, "onStart", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            boolean toast = HookUtil.feature(ModuleInfo.KEY_MOBILE_NETWORK_TOAST);
                            boolean silent = HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK);
                            if (!toast && !silent) {
                                return;
                            }
                            Object obj = param.thisObject;
                            if (!(obj instanceof Dialog)) {
                                return;
                            }
                            Dialog dialog = (Dialog) obj;
                            if (toast && !isOnWifi(dialog.getContext())) {
                                showToast(dialog.getContext(), "cg_ingame_cellular_toast_content",
                                        "当前为非 Wi-Fi 环境，请注意流量消耗");
                            }
                            autoConfirmDialog(dialog, false);
                            ModuleLog.i("InstantLaunchCheckNetworkDialog: 已自动确认" + (toast ? "并 Toast" : ""));
                        } catch (Throwable t) {
                            ModuleLog.e("InstantLaunchCheckNetworkDialog Hook 异常", t);
                        }
                    }
                });
                ModuleLog.i("已 Hook InstantLaunchCheckNetworkDialog.onStart()");
            } catch (Throwable t) {
                ModuleLog.e("Hook InstantLaunchCheckNetworkDialog 失败", t);
            }
        } else {
            ModuleLog.w("未找到 InstantLaunchCheckNetworkDialog（类名候选均不存在）");
        }

        // 1.3 snapshot 通用弹窗里若出现移动网络相关 l10nKey：Toast + 自动确认
        Class<?> commonAlert = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.provider.snapshot.CommonAlertPageProvider",
                "com.p043mihoyo.cloudgame.provider.snapshot.CommonAlertPageProvider");
        if (commonAlert != null) {
            try {
                XposedBridge.hookAllMethods(commonAlert, "openPage", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_MOBILE_NETWORK_TOAST)) {
                                return;
                            }
                            String key = extractPageKey(param.args);
                            if (!isCellularNetworkKey(key)) {
                                return;
                            }
                            Context ctx = contextOf(param.args);
                            if (ctx != null && !isOnWifi(ctx)) {
                                showToast(ctx, "cg_ingame_cellular_toast_content",
                                        "当前为非 Wi-Fi 环境，请注意流量消耗");
                            }
                            ModuleLog.i("CommonAlertPageProvider: 移动网络提示 " + key + " → Toast + 自动确认");
                        } catch (Throwable t) {
                            ModuleLog.e("CommonAlertPageProvider 网络提示 Hook 异常", t);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_MOBILE_NETWORK_TOAST)) {
                                return;
                            }
                            if (!isCellularNetworkKey(extractPageKey(param.args))) {
                                return;
                            }
                            Dialog dialog = findProviderDialog(param.thisObject);
                            if (dialog != null) {
                                autoConfirmDialog(dialog, false);
                            }
                        } catch (Throwable t) {
                            ModuleLog.e("CommonAlertPageProvider 网络提示自动确认异常", t);
                        }
                    }
                });
                ModuleLog.i("已 Hook CommonAlertPageProvider.openPage()（移动网络 snapshot 分支）");
            } catch (Throwable t) {
                ModuleLog.e("Hook CommonAlertPageProvider 失败", t);
            }
        }
    }

    // =========================================================================
    // 2) instant_launch：打开云游戏后自动进入 （闪电启动）
    // =========================================================================

    /**
     * 证据（ys 7.3.0）：
     *  - p010a5.a.f14239t0（module_instantLaunch）静态 Boolean 默认 false；开启后
     *    MainGameHomePage 会显示 flInstantLaunch 覆盖层（“点击任意处开始游戏”）、
     *    SplashActivity 走秒进分支，登录成功后自动触发启动链。
     *  - 覆盖层只会在 MainGameHomePage 里对触摸 ACTION_UP 调 X0()（拉起 SDK 登录→启动链）。
     *    这里在首页构造后延迟检查 flInstantLaunch：可见就派发一次触摸；不可见则反射调用 X0()。
     *
     * 备注：静态开关在每个进程启动时设置一次；修改设置后重启目标 App 生效。
     */
    static void installInstantLaunch(final XC_LoadPackage.LoadPackageParam lpParam) {
        final ClassLoader cl = lpParam.classLoader;

        // 2.1 **不写 module_instantLaunch**（2026-12-27 build10 真机闪退后的决定）
        //
        // 真机证据：hkrpg 写入 M5.a.t0=true 后，MainGameHomePage.I1() 会走原生 instantLaunch 分支：
        //   Glide.with(...).load(J3.a.h.animation_loading_bangbu_run).into(new X())
        // 而 X.onResourceReady 强转 (z0.m) LottieDrawable，实际拿到 BitmapDrawable →
        //   java.lang.ClassCastException: android.graphics.drawable.BitmapDrawable cannot be cast to z0.m
        //   at MainGameHomePage$X.onResourceReady
        // 该原生分支不在当前生产包启用范围内（ys/Nap 默认 false；hkrpg 仅 speedUpStart 默认 true、instantLaunch false），
        // 因此三包一律不写该字段，只做只读识别/诊断日志：
        //   ys 7.3.0  : 类 p010a5.a（运行时可能为 010a5.a），运行时字段 t0（JADX f14239t0）
        //   hkrpg 4.8 : 类 M5.a，运行时字段 t0（JADX f7847t0）
        //   Nap 3.4   : 类 p082f5.a（运行时可能为 082f5.a），运行时字段 s0（JADX f22494s0）
        // 自动进入改走已验证的兜底路径：flInstantLaunch 合成点击（可见时）+ X0(callSdkLogin) +
        // 登录成功 q0 Hook 后 800ms U0(4) + 4.5s U0(4) 超时兜底。
        // 注意：JADX 的 f14239t0/f7847t0/f22494s0 是显示名（renamed from: t0），dex 运行时真实字段名是 t0/s0。
        final boolean writeFeatureFlag = false; // 仅诊断/不启用：真机证明 hkrpg 原生 instantLaunch 会闪退
        if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
            ModuleLog.i("instant_launch 关闭：跳过开关识别与自动进入");
        } else {
            String pkg = lpParam.packageName;
            String[] classCandidates;
            String[] flagFields;
            if (ModuleInfo.MIHOYO_CLOUD_HKRPG_PACKAGE.equals(pkg)) {
                classCandidates = new String[]{"M5.a"};
                flagFields = new String[]{"t0", "f7847t0", "module_instantLaunch"};
            } else if (ModuleInfo.MIHOYO_CLOUD_NAP_PACKAGE.equals(pkg)) {
                classCandidates = new String[]{"p082f5.a", "082f5.a"};
                flagFields = new String[]{"s0", "f22494s0", "module_instantLaunch"};
            } else {
                classCandidates = new String[]{"p010a5.a", "010a5.a"};
                flagFields = new String[]{"t0", "f14239t0", "module_instantLaunch"};
            }
            Class<?> cloudFlags = HookUtil.findClass(cl, classCandidates);
            if (cloudFlags != null) {
                boolean found = false;
                boolean set = false;
                for (String flagName : flagFields) {
                    Field instant = HookUtil.findField(cloudFlags, flagName);
                    if (instant == null || instant.getType() != Boolean.class) {
                        continue;
                    }
                    found = true;
                    try {
                        instant.setAccessible(true);
                        Object old = instant.get(null);
                        if (writeFeatureFlag) {
                            Throwable firstError = null;
                            try {
                                instant.set(null, Boolean.TRUE);
                            } catch (Throwable t) {
                                // 某些 ROM/ART 上 Field.set 对 static final 会拒绝，再试 XposedHelpers。
                                firstError = t;
                                XposedHelpers.setStaticObjectField(cloudFlags, flagName, Boolean.TRUE);
                            }
                            Object now = instant.get(null);
                            ModuleLog.i("instantLaunch 特性开关写入(仅调试): " + cloudFlags.getName() + "." + flagName
                                    + " " + old + " -> " + now
                                    + (firstError == null ? "" : "（XposedHelpers 兜底，首次异常: " + firstError + "）"));
                            set = Boolean.TRUE.equals(now);
                        } else {
                            ModuleLog.i("跳过写 module_instantLaunch（" + cloudFlags.getName() + "." + flagName
                                    + "=" + old + "）：改用 flInstantLaunch 合成点击 + 登录成功 q0/U0(4) 兜底自动进入，"
                                    + "避免 hkrpg 原生 instantLaunch 的 Glide ClassCastException");
                        }
                    } catch (Throwable t) {
                        ModuleLog.e("读取/写入 module_instantLaunch(" + flagName + ") 异常", t);
                    }
                    break;
                }
                if (!found) {
                    ModuleLog.w("在 " + cloudFlags.getName() + " 未找到 module_instantLaunch 字段（候选："
                            + java.util.Arrays.toString(flagFields) + "），仅作诊断：");
                    logStaticBooleanFields(cloudFlags);
                }
                sInstantLaunchFlagSet = set;
            } else {
                ModuleLog.w("未找到云配置特性开关类（" + java.util.Arrays.toString(classCandidates)
                        + "），跳过开关写入；使用 X0()/U0(4) 兜底自动进入");
            }
        }

        // 2.2 首页出现后自动触发“点击任意处开始游戏”
        Class<?> homePage = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.main.page.MainGameHomePage",
                "com.p043mihoyo.cloudgame.main.page.MainGameHomePage");
        if (homePage == null) {
            ModuleLog.w("未找到 MainGameHomePage，无法安装自动进入 Hook");
            return;
        }
        try {
            XposedBridge.hookAllConstructors(homePage, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
                            return;
                        }
                        final Object page = param.thisObject;
                        if (!(page instanceof View)) {
                            return;
                        }
                        synchronized (sAutoLaunchTriggered) {
                            if (sAutoLaunchTriggered.containsKey(page)) {
                                return;
                            }
                            sAutoLaunchTriggered.put(page, Boolean.TRUE);
                        }
                        final View view = (View) page;
                        // 给 SDK 登录态/首页数据留出建立时间，再模拟“点击任意处”
                        view.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                tryAutoLaunch(view);
                            }
                        }, 1500L);
                    } catch (Throwable t) {
                        ModuleLog.e("MainGameHomePage 构造 Hook 异常", t);
                    }
                }
            });
            ModuleLog.i("已 Hook MainGameHomePage 构造（1500ms 后自动触发进入）");
        } catch (Throwable t) {
            ModuleLog.e("Hook MainGameHomePage 构造失败", t);
        }

        // 2.3 登录成功兜底：登录成功回调 d 会调用静态 q0(MainGameHomePage, A9.a) → L1 → c；
        // 若 module_instantLaunch 没写成功，c 里 `if (instantLaunch && k.h())` 为假不会启动。
        // 这里在 q0 之后（登录已成功）直接安排 U0(4)，不依赖登录耗时猜测。
        try {
            XposedBridge.hookAllMethods(homePage, "q0", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH) || sInstantLaunchFlagSet) {
                            return;
                        }
                        if (param.args == null || param.args.length != 2 || !(param.args[0] instanceof View)) {
                            return;
                        }
                        final View page = (View) param.args[0];
                        ModuleLog.i("闪电启动: 检测到登录成功(q0)，且 module_instantLaunch 未写成功，安排 U0(4) 兜底");
                        scheduleDirectLaunchFallback(page, 800L, "登录成功(q0)且 module_instantLaunch 未写成功");
                    } catch (Throwable t) {
                        ModuleLog.e("q0 兜底 Hook 异常", t);
                    }
                }
            });
            ModuleLog.i("已 Hook MainGameHomePage.q0（登录成功兜底 U0(4)）");
        } catch (Throwable t) {
            ModuleLog.e("Hook MainGameHomePage.q0 失败", t);
        }

        // 2.4 观察启动链是否已开始（U0(int) 被调用 = 启动/进入游戏已触发），避免重复点击/重复兜底。
        try {
            XposedBridge.hookAllMethods(homePage, "U0", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args != null && param.args.length == 1 && param.args[0] instanceof Integer) {
                            sLaunchStarted = true;
                            ModuleLog.i("闪电启动: 检测到 MainGameHomePage.U0(" + param.args[0]
                                    + ") 已调用，启动链已开始");
                        }
                    } catch (Throwable t) {
                        ModuleLog.e("U0 观察 Hook 异常", t);
                    }
                }
            });
            ModuleLog.i("已 Hook MainGameHomePage.U0(int)（观察启动链开始）");
        } catch (Throwable t) {
            ModuleLog.e("Hook MainGameHomePage.U0 失败", t);
        }
    }

    // =========================================================================
    // 3) remove_network_check：移除启动时的网络检测，避免延迟大时无法使用
    // =========================================================================

    /**
     * 证据（ys 7.3.0）：
     *  - Q4.s（WeakNetworkTask，启动链任务）在 DispatchFinishResult.is_weak_network() 或
     *    IPLocation.checkUnstableNetwork() 为真时弹弱网提示（ImageTipsDialog/CountDownMessageDialog）；
     *  - LauncherError.NOT_ALLOW_USE_MOBILE/BAD_NETWORK 会直接中止启动；
     *  - BadNetworkAlertPageProvider（snapshot）展示测速/切换大区提示。
     * 处理：把弱网标志与不稳定网络判断固定为 false，弱网任务会直接 f(info) 继续；
     * 网络提示的 snapshot 页由 installRemovePerfWarnings 的自动确认兜底。
     */
    static void installRemoveNetworkCheck(final XC_LoadPackage.LoadPackageParam lpParam) {
        final ClassLoader cl = lpParam.classLoader;

        // 3.1 DispatchFinishResult.is_weak_network() -> false
        Class<?> finishResult = HookUtil.findClass(cl,
                "com.mihoyo.gamecloud.playcenter.bean.DispatchFinishResult",
                "com.p043mihoyo.gamecloud.playcenter.bean.DispatchFinishResult");
        if (finishResult != null) {
            int hooked = 0;
            String[] names = {"is_weak_network", "getIs_weak_network", "isWeakNetwork", "getIsWeakNetwork"};
            for (String name : names) {
                for (Method method : HookUtil.findMethods(finishResult, name)) {
                    if (method.getParameterTypes().length != 0) {
                        continue;
                    }
                    try {
                        XposedBridge.hookMethod(method, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK)) {
                                        param.setResult(Boolean.FALSE);
                                    }
                                } catch (Throwable t) {
                                    ModuleLog.e("is_weak_network Hook 异常", t);
                                }
                            }
                        });
                        hooked++;
                    } catch (Throwable t) {
                        ModuleLog.e("Hook is_weak_network 失败", t);
                    }
                }
            }
            ModuleLog.i("DispatchFinishResult 弱网标志 Hook 数: " + hooked);
        } else {
            ModuleLog.w("未找到 DispatchFinishResult");
        }

        // 3.2 IPLocation.checkUnstableNetwork() -> false
        Class<?> ipLocation = HookUtil.findClass(cl,
                "com.mihoyo.gamecloud.playcenter.bean.IPLocation",
                "com.p043mihoyo.gamecloud.playcenter.bean.IPLocation");
        if (ipLocation != null) {
            int hooked = 0;
            for (Method method : HookUtil.findMethods(ipLocation, "checkUnstableNetwork")) {
                if (method.getParameterTypes().length != 0) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK)) {
                                    param.setResult(Boolean.FALSE);
                                }
                            } catch (Throwable t) {
                                ModuleLog.e("checkUnstableNetwork Hook 异常", t);
                            }
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    ModuleLog.e("Hook checkUnstableNetwork 失败", t);
                }
            }
            ModuleLog.i("IPLocation.checkUnstableNetwork Hook 数: " + hooked);
        } else {
            ModuleLog.w("未找到 IPLocation");
        }
    }

    // =========================================================================
    // 4) remove_perf_warnings：移除设备/浏览器性能不足、网络状态不佳等提示
    // =========================================================================

    /**
     * 证据（ys 7.3.0）：
     *  - snapshot 页面（ARouter provider）：ExpectationAlertPageProvider（routeKey/l10nKey 包含
     *    performance_issue_tips_dialog、high_resolution_issue_tips_dialog、weak_network_entrance_game_dialog、
     *    expectationAlertWeakNetwork 等）、BadNetworkAlertPageProvider、CommonAlertPageProvider、ToastPageProvider。
     *  - 游戏内 BaseSdkHolder.checkBadNetwork / checkBadNetworkV2 / checkBadPerformance 会投递
     *    “网络差 / 设备性能不足 / 低设备兼容模式” 提示条。
     * 处理：snapshot 页不直接吞掉（避免打断页面结果回调），而是等弹窗出现后自动点“确认/知道了”；
     * Toast 类直接跳过；BaseSdkHolder 的三个检测方法直接跳过。
     */
    static void installRemovePerfWarnings(final XC_LoadPackage.LoadPackageParam lpParam) {
        final ClassLoader cl = lpParam.classLoader;

        // 4.1 自动确认的 snapshot 页面 provider
        hookAlertProvider(lpParam, "ExpectationAlertPageProvider");
        hookAlertProvider(lpParam, "BadNetworkAlertPageProvider");
        hookAlertProvider(lpParam, "CommonAlertPageProvider");
        // 子类（期望管理路由）继承父类 openPage；父类 hook 已经覆盖，这里只是显式兜底
        hookAlertProvider(lpParam, "ExpectationAlertWeakNetworkPageProvider");

        // 4.2 Toast 页面按 key 过滤
        Class<?> toastProvider = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.provider.snapshot.ToastPageProvider",
                "com.p043mihoyo.cloudgame.provider.snapshot.ToastPageProvider");
        if (toastProvider != null) {
            try {
                XposedBridge.hookAllMethods(toastProvider, "openPage", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_PERF_WARNINGS)) {
                                return;
                            }
                            String key = extractPageKey(param.args);
                            if (isPerfWarningKey(key)) {
                                param.setResult(null);
                                ModuleLog.i("ToastPageProvider: 已拦截提示 " + key);
                            }
                        } catch (Throwable t) {
                            ModuleLog.e("ToastPageProvider Hook 异常", t);
                        }
                    }
                });
                ModuleLog.i("已 Hook ToastPageProvider.openPage()");
            } catch (Throwable t) {
                ModuleLog.e("Hook ToastPageProvider 失败", t);
            }
        } else {
            ModuleLog.w("未找到 ToastPageProvider");
        }

        // 4.3 游戏内网络/性能检测：直接跳过，不投递提示条
        Class<?> baseSdkHolder = HookUtil.findClass(cl,
                "com.mihoyo.gamecloud.playcenter.third.BaseSdkHolder",
                "com.p043mihoyo.gamecloud.playcenter.third.BaseSdkHolder");
        if (baseSdkHolder != null) {
            String[] checks = {"checkBadPerformance", "checkBadNetwork", "checkBadNetworkV2"};
            int hooked = 0;
            for (String name : checks) {
                for (Method method : HookUtil.findMethods(baseSdkHolder, name)) {
                    try {
                        XposedBridge.hookMethod(method, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (HookUtil.feature(ModuleInfo.KEY_REMOVE_PERF_WARNINGS)) {
                                        param.setResult(null);
                                    }
                                } catch (Throwable t) {
                                    ModuleLog.e("BaseSdkHolder 检测 Hook 异常", t);
                                }
                            }
                        });
                        hooked++;
                    } catch (Throwable t) {
                        ModuleLog.e("Hook BaseSdkHolder." + name + " 失败", t);
                    }
                }
            }
            ModuleLog.i("BaseSdkHolder 网络/性能提示检测 Hook 数: " + hooked);
        } else {
            ModuleLog.w("未找到 BaseSdkHolder（hkrpg/Nap 需按反编译核对类名）");
        }
    }

    // =========================================================================
    // 6/7) 画质增强：由 MiHoYoVideoEnhanceHooks 提供（这里只负责接线与日志）
    // =========================================================================

    /**
     * 开关 6 兜底：卡顿时保持画质增强，不自动关闭。
     *
     * 已确认（ys 7.3.0）：
     *  - base Java 里没有“卡顿 → openSuperResolution(false)”的直接调用；`openSuperResolution(false)` 只出现在
     *    悬浮球开关手动关闭、以及 showSuperResolution 功能屏蔽分支（`FloatClickExpandView.o`）。
     *  - 卡顿检测是 `BaseSdkHolder.checkBadPerformance`（投递 `tip_render_performence_insufficient` 提示条）；
     *    真正的自动关闭可能在 native client / 热更 / 服务端。
     * 兜底策略：跳过 checkBadPerformance；对 `MihoyoSdkHolder.openSuperResolution(false)`，若调用栈不在悬浮球
     * view 包（即不是用户手动关/功能屏蔽）则强制保持 true。若专项子模块 `MiHoYoVideoEnhanceHooks` 已合入，本兜底不安装。
     */
    static void installVideoEnhanceKeep(final XC_LoadPackage.LoadPackageParam lpParam) {
        final ClassLoader cl = lpParam.classLoader;

        // 6.1 跳过卡顿检测（避免投递“设备性能不足，建议暂停使用画质增强”及后续自动处理）
        Class<?> baseSdkHolder = HookUtil.findClass(cl,
                "com.mihoyo.gamecloud.playcenter.third.BaseSdkHolder",
                "com.p043mihoyo.gamecloud.playcenter.third.BaseSdkHolder",
                "com.p049mihoyo.gamecloud.playcenter.third.BaseSdkHolder",
                "com.p046mihoyo.gamecloud.playcenter.third.BaseSdkHolder");
        if (baseSdkHolder != null) {
            int hooked = 0;
            for (Method method : HookUtil.findMethods(baseSdkHolder, "checkBadPerformance")) {
                try {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                                    param.setResult(null);
                                }
                            } catch (Throwable t) {
                                ModuleLog.e("画质增强 checkBadPerformance Hook 异常", t);
                            }
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    ModuleLog.e("Hook checkBadPerformance(video keep) 失败", t);
                }
            }
            ModuleLog.i("画质增强兜底: BaseSdkHolder.checkBadPerformance Hook 数=" + hooked);
        } else {
            ModuleLog.w("画质增强兜底: 未找到 BaseSdkHolder");
        }

        // 6.2 非用户手动关闭时，拦截 openSuperResolution(false)
        Class<?> holder = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder",
                "com.p043mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder",
                "com.p049mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder",
                "com.p046mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder");
        if (holder != null) {
            int hooked = 0;
            for (Method method : HookUtil.findMethods(holder, "openSuperResolution")) {
                Class<?>[] types = method.getParameterTypes();
                if (types.length != 1 || types[0] != boolean.class) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                                    return;
                                }
                                if (param.args.length != 1 || !(param.args[0] instanceof Boolean)
                                        || ((Boolean) param.args[0]).booleanValue()) {
                                    return;
                                }
                                if (isUserFloatViewCall()) {
                                    return; // 用户在悬浮球/面板里手动关闭，允许
                                }
                                param.args[0] = Boolean.TRUE;
                                ModuleLog.i("画质增强兜底: openSuperResolution(false) 来自非手动路径，已改为 true");
                            } catch (Throwable t) {
                                ModuleLog.e("画质增强 openSuperResolution Hook 异常", t);
                            }
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    ModuleLog.e("Hook openSuperResolution(false) 失败", t);
                }
            }
            ModuleLog.i("画质增强兜底: MihoyoSdkHolder.openSuperResolution Hook 数=" + hooked);
        } else {
            ModuleLog.w("画质增强兜底: 未找到 MihoyoSdkHolder");
        }
    }

    /** 调用栈里是否来自悬浮球/设置面板（用户手动操作或功能屏蔽，允许关闭画质增强）。 */
    private static boolean isUserFloatViewCall() {
        try {
            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            for (StackTraceElement element : stack) {
                String name = element.getClassName();
                if (name == null) {
                    continue;
                }
                if (name.startsWith("com.mihoyo.gamecloud.playcenter.view.")
                        || name.startsWith("com.p043mihoyo.gamecloud.playcenter.view.")
                        || name.startsWith("com.p049mihoyo.gamecloud.playcenter.view.")
                        || name.startsWith("com.p046mihoyo.gamecloud.playcenter.view.")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 判不出来时保守返回 false（继续保持画质增强）
        }
        return false;
    }

    /**
     * 开关 7 兜底：强制显示画质增强开关。
     *
     * 已确认（ys 7.3.0）：开关行 `clSuperResolution`（内含 `swSuperResolution`，文案 cg_label_video_enhance）在
     * `FloatClickExpandView.o(boolean)` 里因功能屏蔽或分辨率阈值（默认 2073600）被 `View.setVisibility(GONE)` 隐藏；
     * 布局 `float_click_layout.xml:36-42`。这里 Hook `View.setVisibility(int)`，仅对这两个 id 的 GONE/INVISIBLE
     * 改为 VISIBLE（id 用 getIdentifier 动态取，三包各自 R id 不同）。不依赖混淆后的 view 类名。
     */
    static void installVideoEnhanceShow(final XC_LoadPackage.LoadPackageParam lpParam) {
        try {
            XposedBridge.hookAllMethods(View.class, "setVisibility", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)) {
                            return;
                        }
                        if (!(param.thisObject instanceof View) || param.args == null || param.args.length != 1
                                || !(param.args[0] instanceof Integer)) {
                            return;
                        }
                        View view = (View) param.thisObject;
                        int target = ((Integer) param.args[0]).intValue();
                        if (target == View.VISIBLE) {
                            return;
                        }
                        int id = view.getId();
                        if (id == 0) {
                            return;
                        }
                        int[] ids = videoEnhanceIds(view.getContext());
                        if (ids[0] != 0 && id == ids[0]) {
                            param.args[0] = View.VISIBLE;
                            logVideoEnhanceShowOnce("clSuperResolution");
                        } else if (ids[1] != 0 && id == ids[1]) {
                            param.args[0] = View.VISIBLE;
                            logVideoEnhanceShowOnce("swSuperResolution");
                        }
                    } catch (Throwable t) {
                        ModuleLog.e("画质增强 setVisibility Hook 异常", t);
                    }
                }
            });
            ModuleLog.i("画质增强兜底: 已 Hook View.setVisibility（强制显示 clSuperResolution/swSuperResolution）");
        } catch (Throwable t) {
            ModuleLog.e("画质增强兜底: Hook View.setVisibility 失败", t);
        }
    }

    private static volatile int sClSuperId = 0;
    private static volatile int sSwSuperId = 0;
    private static volatile String sVideoIdsPackage = null;
    private static volatile boolean sVideoShowLogged = false;

    private static int[] videoEnhanceIds(Context context) {
        try {
            if (context == null) {
                return new int[]{0, 0};
            }
            String pkg = context.getPackageName();
            if (pkg.equals(sVideoIdsPackage)) {
                return new int[]{sClSuperId, sSwSuperId};
            }
            int cl = resolveId(context, "clSuperResolution");
            int sw = resolveId(context, "swSuperResolution");
            if (cl != 0 || sw != 0) {
                sClSuperId = cl;
                sSwSuperId = sw;
                sVideoIdsPackage = pkg;
                ModuleLog.i("画质增强资源 id: clSuperResolution=" + cl + ", swSuperResolution=" + sw + " (pkg=" + pkg + ")");
            }
            return new int[]{cl, sw};
        } catch (Throwable ignored) {
            return new int[]{0, 0};
        }
    }

    private static void logVideoEnhanceShowOnce(String widget) {
        if (!sVideoShowLogged) {
            sVideoShowLogged = true;
            ModuleLog.i("画质增强兜底: 已强制显示 " + widget + "（后续同类调用不再重复日志）");
        }
    }

    // =========================================================================
    // 子模块接线：反射调用其它 *Hooks.install(lpParam)，避免编译期互相依赖
    // =========================================================================

    /** 子模块安装入口的约定：任意名为 install、参数为 (LoadPackageParam) / (ClassLoader) / (String) / (ClassLoader,String)。 */
    private static void installExternalHooks(XC_LoadPackage.LoadPackageParam lpParam) {
        String[] modules = {
                "com.dsh.cloudgame.lsp.MiHoYoPromptHooks",
                "com.dsh.cloudgame.lsp.MiHoYoVideoEnhanceHooks",
                "com.dsh.cloudgame.lsp.ForceUpdateHooks",
                "com.dsh.cloudgame.lsp.ZzzQueueHooks",
                "com.dsh.cloudgame.lsp.KeepAliveHooks"
        };
        final boolean isNap = ModuleInfo.MIHOYO_CLOUD_NAP_PACKAGE.equals(lpParam.packageName);
        for (String name : modules) {
            try {
                // 排队通道选择只属于云·绝区零，其它两个包不要调用 ZzzQueueHooks（否则会打印大量 ClassNotFound 无用日志）。
                if ("com.dsh.cloudgame.lsp.ZzzQueueHooks".equals(name) && !isNap) {
                    ModuleLog.i("ZzzQueueHooks 仅适用于云·绝区零，当前包跳过: " + lpParam.packageName);
                    continue;
                }
                Class<?> clazz = findModuleClass(name, lpParam);
                if (clazz == null) {
                    ModuleLog.i("子模块尚未提供，跳过: " + name);
                    continue;
                }
                if (invokeModuleInstall(clazz, lpParam)) {
                    ModuleLog.i("已接入子模块: " + name + "（loader="
                            + (clazz.getClassLoader() == MiHoYoCloudHooks.class.getClassLoader()
                            ? "module" : "target") + "）");
                } else {
                    ModuleLog.w("子模块 " + name + " 存在但没有可调用的 install 方法");
                }
            } catch (Throwable t) {
                ModuleLog.e("子模块安装失败: " + name, t);
            }
        }
    }

    /**
     * 查找模块内类：LSPosed 可能把模块类放在与目标 App 不同的 ClassLoader，
     * 因此先试 MiHoYoCloudHooks 自己的 ClassLoader，再试目标 App 的 ClassLoader（lpParam.classLoader）。
     */
    private static Class<?> findModuleClass(String className, XC_LoadPackage.LoadPackageParam lpParam) {
        ClassLoader moduleLoader = MiHoYoCloudHooks.class.getClassLoader();
        ClassLoader targetLoader = lpParam != null ? lpParam.classLoader : null;
        if (moduleLoader != null) {
            try {
                return Class.forName(className, false, moduleLoader);
            } catch (Throwable ignored) {
                // 继续尝试目标 App 的 ClassLoader
            }
        }
        if (targetLoader != null && targetLoader != moduleLoader) {
            try {
                return Class.forName(className, false, targetLoader);
            } catch (Throwable ignored) {
                // 两边都没有，视为子模块未提供
            }
        }
        return null;
    }

    private static boolean externalClassPresent(XC_LoadPackage.LoadPackageParam lpParam, String className) {
        return findModuleClass(className, lpParam) != null;
    }

    private static boolean invokeModuleInstall(Class<?> clazz, XC_LoadPackage.LoadPackageParam lpParam) {
        for (Method method : clazz.getDeclaredMethods()) {
            if (!"install".equals(method.getName())) {
                continue;
            }
            Class<?>[] types = method.getParameterTypes();
            Object[] args;
            if (types.length == 1 && types[0].isAssignableFrom(XC_LoadPackage.LoadPackageParam.class)) {
                args = new Object[]{lpParam};
            } else if (types.length == 1 && types[0] == ClassLoader.class) {
                args = new Object[]{lpParam.classLoader};
            } else if (types.length == 1 && types[0] == String.class) {
                args = new Object[]{lpParam.packageName};
            } else if (types.length == 2 && types[0] == ClassLoader.class && types[1] == String.class) {
                args = new Object[]{lpParam.classLoader, lpParam.packageName};
            } else if (types.length == 2 && types[0].isAssignableFrom(XC_LoadPackage.LoadPackageParam.class)
                    && types[1] == String.class) {
                args = new Object[]{lpParam, lpParam.packageName};
            } else {
                continue;
            }
            try {
                method.setAccessible(true);
                method.invoke(null, args);
                return true;
            } catch (Throwable t) {
                ModuleLog.e("调用 " + clazz.getName() + ".install 失败", t);
                return false;
            }
        }
        return false;
    }

    // =========================================================================
    // 公共工具
    // =========================================================================

    private static String[] prefixed(String suffix) {
        String[] names = new String[CLOUD_PREFIXES.length];
        for (int i = 0; i < CLOUD_PREFIXES.length; i++) {
            names[i] = CLOUD_PREFIXES[i] + suffix;
        }
        return names;
    }

    /** 写 LaunchInfo.skipCheckNetworkType=true（@Keep 类，setter/字段名在 ys 已确认）。 */
    private static boolean setSkipCheckNetworkType(Object launchInfo) {
        if (launchInfo == null) {
            return false;
        }
        try {
            Method setter = HookUtil.findMethod(launchInfo.getClass(), "setSkipCheckNetworkType", boolean.class);
            if (setter != null) {
                setter.invoke(launchInfo, Boolean.TRUE);
                return true;
            }
        } catch (Throwable ignored) {
            // 继续尝试字段
        }
        try {
            if (HookUtil.setFieldValue(launchInfo, Boolean.TRUE, "skipCheckNetworkType")) {
                return true;
            }
        } catch (Throwable ignored) {
            // 继续尝试其它别名
        }
        try {
            for (Field field : launchInfo.getClass().getDeclaredFields()) {
                if (field.getType() == boolean.class && field.getName().toLowerCase().contains("skipchecknetwork")) {
                    field.setAccessible(true);
                    field.setBoolean(launchInfo, true);
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 放弃
        }
        return false;
    }

    /** 当前是否 WiFi 连接（用于只在移动网络下 Toast，避免 WiFi 下误弹）。 */
    private static boolean isOnWifi(Context context) {
        if (context == null) {
            return false;
        }
        try {
            Object service = context.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (!(service instanceof ConnectivityManager)) {
                return false;
            }
            ConnectivityManager cm = (ConnectivityManager) service;
            Network active = cm.getActiveNetwork();
            if (active == null) {
                return false;
            }
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void showToast(Context context, String resName, String fallback) {
        final Context app = context != null ? context.getApplicationContext() : null;
        if (app == null) {
            return;
        }
        String text = fallback;
        try {
            int id = app.getResources().getIdentifier(resName, "string", app.getPackageName());
            if (id != 0) {
                text = app.getString(id);
            }
        } catch (Throwable ignored) {
            // 用 fallback 文案
        }
        final String message = text;
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Toast.makeText(app, message, Toast.LENGTH_SHORT).show();
            } else {
                new android.os.Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Toast.makeText(app, message, Toast.LENGTH_SHORT).show();
                        } catch (Throwable ignored) {
                            // ignore
                        }
                    }
                });
            }
        } catch (Throwable t) {
            ModuleLog.e("Toast 显示失败", t);
        }
    }

    private static int resolveId(Context context, String name) {
        try {
            Context app = context;
            while (app instanceof ContextWrapper && !(app instanceof android.app.Application)) {
                Context base = ((ContextWrapper) app).getBaseContext();
                if (base == null) {
                    break;
                }
                app = base;
            }
            return app.getResources().getIdentifier(name, "id", app.getPackageName());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * 自动点弹窗的确认按钮；找不到确认按钮时尝试调用确认回调；再不行（dismissFallback=true）直接关闭。
     * dismissFallback=false 用于移动网络弹窗：绝不能静默关闭（否则不继续流程）。
     */
    private static void autoConfirmDialog(final Dialog dialog, final boolean dismissFallback) {
        if (dialog == null) {
            return;
        }
        synchronized (sAutoConfirmedDialogs) {
            if (sAutoConfirmedDialogs.containsKey(dialog)) {
                return;
            }
            sAutoConfirmedDialogs.put(dialog, Boolean.TRUE);
        }
        final Context ctx = dialog.getContext();
        final View decor = dialog.getWindow() != null ? dialog.getWindow().getDecorView() : null;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    View confirm = null;
                    int confirmId = resolveId(ctx, "confirmTv");
                    if (decor != null && confirmId != 0) {
                        confirm = decor.findViewById(confirmId);
                    }
                    if (confirm != null) {
                        confirm.performClick();
                        ModuleLog.i("弹窗自动点击确认按钮: " + dialog.getClass().getName());
                        scheduleDismiss(dialog);
                        return;
                    }
                    if (invokeConfirmListenerFallback(dialog)) {
                        ModuleLog.i("弹窗自动调用确认回调: " + dialog.getClass().getName());
                        scheduleDismiss(dialog);
                        return;
                    }
                    if (dismissFallback) {
                        dialog.dismiss();
                        ModuleLog.i("弹窗已直接关闭: " + dialog.getClass().getName());
                    } else {
                        ModuleLog.w("弹窗未找到确认按钮/回调，保持原样: " + dialog.getClass().getName());
                    }
                } catch (Throwable t) {
                    ModuleLog.e("弹窗自动确认异常", t);
                }
            }
        };
        if (decor != null) {
            decor.postDelayed(task, DIALOG_AUTO_CONFIRM_DELAY_MS);
        } else {
            task.run();
        }
    }

    private static void scheduleDismiss(final Dialog dialog) {
        try {
            View decor = dialog.getWindow() != null ? dialog.getWindow().getDecorView() : null;
            Runnable r = new Runnable() {
                @Override
                public void run() {
                    try {
                        if (dialog.isShowing()) {
                            dialog.dismiss();
                        }
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            };
            if (decor != null) {
                decor.postDelayed(r, 200L);
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    /** 通过字段回调自动确认：InstantLaunchCheckNetworkDialog 的确认回调字段类型为 A9.l / Function1。 */
    private static boolean invokeConfirmListenerFallback(Dialog dialog) {
        try {
            Class<?> current = dialog.getClass();
            while (current != null && current != Dialog.class) {
                Field[] fields = current.getDeclaredFields();
                for (Field field : fields) {
                    String typeName = field.getType().getName();
                    boolean isFunction1 = "A9.l".equals(typeName)
                            || typeName.endsWith(".Function1")
                            || typeName.contains("kotlin.jvm.functions.Function1");
                    if (!isFunction1) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object listener = field.get(dialog);
                    if (listener == null) {
                        continue;
                    }
                    Method invoke = HookUtil.findMethod(listener.getClass(), "invoke", Object.class);
                    if (invoke != null) {
                        invoke.invoke(listener, Boolean.TRUE);
                        return true;
                    }
                }
                current = current.getSuperclass();
            }
        } catch (Throwable t) {
            ModuleLog.e("调用确认回调失败", t);
        }
        return false;
    }

    /** 从 provider 实例里找出它刚创建的 Dialog（字段名 dialog 或任意 Dialog 类型字段）。 */
    private static Dialog findProviderDialog(Object provider) {
        if (provider == null) {
            return null;
        }
        try {
            Field named = HookUtil.findField(provider.getClass(), "dialog");
            if (named != null) {
                named.setAccessible(true);
                Object value = named.get(provider);
                if (value instanceof Dialog) {
                    return (Dialog) value;
                }
            }
            Class<?> current = provider.getClass();
            while (current != null && current != Object.class) {
                for (Field field : current.getDeclaredFields()) {
                    if (Dialog.class.isAssignableFrom(field.getType())) {
                        field.setAccessible(true);
                        Object value = field.get(provider);
                        if (value instanceof Dialog) {
                            return (Dialog) value;
                        }
                    }
                }
                current = current.getSuperclass();
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    /** hook 一个 provider 的 openPage(Activity, Map)：性能/网络提示弹窗出现后自动确认。 */
    private static void hookAlertProvider(XC_LoadPackage.LoadPackageParam lpParam, String simpleClassName) {
        Class<?> provider = HookUtil.findClass(lpParam.classLoader,
                prefixed("cloudgame.provider.snapshot." + simpleClassName));
        if (provider == null) {
            ModuleLog.w("未找到 snapshot provider: " + simpleClassName);
            return;
        }
        try {
            XposedBridge.hookAllMethods(provider, "openPage", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_PERF_WARNINGS)) {
                            return;
                        }
                        String key = extractPageKey(param.args);
                        if (!isProviderWidePerfKey(key)) {
                            return;
                        }
                        Dialog dialog = findProviderDialog(param.thisObject);
                        if (dialog != null) {
                            autoConfirmDialog(dialog, true);
                            ModuleLog.i(simpleClassName + ": 自动确认性能/网络提示 " + key);
                        } else {
                            ModuleLog.i(simpleClassName + ": 未找到弹窗对象（key=" + key + "）");
                        }
                    } catch (Throwable t) {
                        ModuleLog.e(simpleClassName + " 自动确认 Hook 异常", t);
                    }
                }
            });
            ModuleLog.i("已 Hook " + simpleClassName + ".openPage()");
        } catch (Throwable t) {
            ModuleLog.e("Hook " + simpleClassName + " 失败", t);
        }
    }

    private static String extractPageKey(Object[] args) {
        if (args == null || args.length < 2 || !(args[1] instanceof Map)) {
            return "";
        }
        try {
            Map<?, ?> map = (Map<?, ?>) args[1];
            Object routeKey = map.get("routeKey");
            Object l10nKey = map.get("l10nKey");
            String a = routeKey instanceof String ? (String) routeKey : "";
            String b = l10nKey instanceof String ? (String) l10nKey : "";
            return a + "|" + b;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean containsAny(String lower, String... needles) {
        for (String needle : needles) {
            if (lower.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** 性能/网络提示 l10n/route key 判断（CommonAlert/Toast 用）。 */
    private static boolean isPerfWarningKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String lower = key.toLowerCase();
        return containsAny(lower,
                "weak_network", "weaknetwork",
                "performance_issue", "performance_check", "performance",
                "high_resolution_issue",
                "low_device", "device_performance", "render_performence",
                "bad_network", "badnetwork",
                "compatible_mode", "video_enhance",
                "expectationalertweaknetwork", "expectationalertnon_", "expectationalertnon");
    }

    /** 只对“提示类” provider 使用，避免把 BadNetworkAlert 之外的业务弹窗误点。 */
    private static boolean isProviderWidePerfKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String lower = key.toLowerCase();
        return containsAny(lower,
                "weak_network", "weaknetwork",
                "performance_issue", "performance_check", "high_resolution_issue",
                "low_device", "device_performance", "render_performence",
                "bad_network", "badnetwork",
                "expectationalertweaknetwork", "expectationalertnon");
    }

    private static boolean isCellularNetworkKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String lower = key.toLowerCase();
        return containsAny(lower, "cellular", "check_network", "instant_launch_check_network");
    }

    private static Context contextOf(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg instanceof Context) {
                return (Context) arg;
            }
        }
        return null;
    }

    // =========================================================================
    // 闪电启动自动进入
    // =========================================================================

    private static void tryAutoLaunch(final View page) {
        try {
            if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH) || sLaunchStarted) {
                return;
            }
            Context ctx = page.getContext();
            int overlayId = resolveId(ctx, "flInstantLaunch");
            final View overlay = overlayId != 0 ? page.findViewById(overlayId) : null;
            if (overlay != null && overlay.getVisibility() == View.VISIBLE) {
                dispatchTap(overlay);
                ModuleLog.i("闪电启动: 已模拟点击 flInstantLaunch 覆盖层（等同用户点“点击任意处开始游戏”）");
                // 兜底：若 2.5s 后覆盖层仍可见说明合成触摸没触发，直接调用 X0()（callSdkLogin）。
                page.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH) || sLaunchStarted) {
                                return;
                            }
                            if (overlay.getVisibility() == View.VISIBLE) {
                                invokeNoArg(page, "X0");
                                ModuleLog.i("闪电启动: 覆盖层仍可见，已直接调用 X0() 兜底");
                            }
                        } catch (Throwable t) {
                            ModuleLog.e("闪电启动触摸兜底异常", t);
                        }
                    }
                }, 2500L);
                // 关键兜底：hkrpg/Nap 的 module_speedUpStart 默认 true，覆盖层即使 instantLaunch 没写成功也会显示
                // （hkrpg 首轮真机就是这种情况：点了覆盖层但登录回调的 `instantLaunch && k.h()` 为假，不自动进）。
                // 因此覆盖层可见分支也必须安排 U0(4) 兜底。
                if (!sInstantLaunchFlagSet) {
                    scheduleDirectLaunchFallback(page, 4500L, "覆盖层可见但 module_instantLaunch 未写成功");
                }
                return;
            }
            // 覆盖层不可见（特性开关类名不同/未生效）时，尝试直接调首页的点击拉起方法（三包均为 X0）。
            Method launch = HookUtil.findMethod(page.getClass(), "X0");
            if (launch != null) {
                launch.setAccessible(true);
                launch.invoke(page);
                ModuleLog.i("闪电启动: flInstantLaunch 不可见，已直接调用 MainGameHomePage.X0()（callSdkLogin）");
            } else {
                ModuleLog.w("闪电启动: 未找到 flInstantLaunch 覆盖层，也没有 X0() 入口（该按钮名可能需要按版本映射）");
            }
            // 如果 module_instantLaunch 未写成功，登录成功回调里 `if (instantLaunch && k.h())` 不会自动进游戏，
            // 这里在登录完成后直接 U0(4) 拉起启动链兜底（U0(int) 三包同名）。日志会打印“已安排/已兜底调用 U0(4)”。
            if (!sInstantLaunchFlagSet) {
                scheduleDirectLaunchFallback(page, 4500L, "flInstantLaunch 不可见且 module_instantLaunch 未写成功");
            }
        } catch (Throwable t) {
            ModuleLog.e("闪电启动自动触发异常", t);
        }
    }

    /** 诊断：打印类的全部 static Boolean 字段名与当前值（用于核对运行时字段名/开关状态）。 */
    private static void logStaticBooleanFields(Class<?> type) {
        try {
            StringBuilder sb = new StringBuilder();
            for (Field field : type.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (field.getType() != Boolean.class && field.getType() != boolean.class) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(null);
                    if (sb.length() > 0) {
                        sb.append(", ");
                    }
                    sb.append(field.getName()).append('=').append(value);
                } catch (Throwable ignored) {
                    // 单个字段读失败不影响其它字段
                }
            }
            ModuleLog.w(type.getName() + " 的 static Boolean 字段: " + sb);
        } catch (Throwable t) {
            ModuleLog.e("枚举 static Boolean 字段失败", t);
        }
    }

    /** 登录成功后（或超时）直接调用 U0(4) 拉起启动链的兜底；同一首页只执行一次。 */
    private static void scheduleDirectLaunchFallback(final View page, long delayMs, final String reason) {
        try {
            if (page == null) {
                return;
            }
            ModuleLog.i("闪电启动: 已安排 U0(4) 兜底（" + delayMs + "ms 后，原因：" + reason + "）");
            page.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
                            return;
                        }
                        if (sLaunchStarted) {
                            // 启动链已经开始（U0 已被调用），不再兜底，避免重复启动。
                            return;
                        }
                        if (sInstantLaunchFlagSet) {
                            // 开关已写成功时，正常登录回调会自己 T(page,4)，不走兜底，避免重复启动。
                            return;
                        }
                        synchronized (sFallbackLaunchTriggered) {
                            if (sFallbackLaunchTriggered.containsKey(page)) {
                                return;
                            }
                            sFallbackLaunchTriggered.put(page, Boolean.TRUE);
                        }
                        Method u0 = HookUtil.findMethod(page.getClass(), "U0", int.class);
                        if (u0 == null) {
                            ModuleLog.w("闪电启动: U0(4) 兜底失败，未找到 U0(int)");
                            return;
                        }
                        u0.setAccessible(true);
                        u0.invoke(page, Integer.valueOf(4));
                        ModuleLog.i("闪电启动: 已兜底调用 MainGameHomePage.U0(4) 拉起启动链（原因：" + reason + "）");
                    } catch (Throwable t) {
                        ModuleLog.e("闪电启动 U0(4) 兜底异常", t);
                    }
                }
            }, delayMs);
        } catch (Throwable t) {
            ModuleLog.e("安排 U0(4) 兜底失败", t);
        }
    }

    private static boolean invokeNoArg(Object target, String methodName) {
        try {
            Method method = HookUtil.findMethod(target.getClass(), methodName);
            if (method == null) {
                return false;
            }
            method.setAccessible(true);
            method.invoke(target);
            return true;
        } catch (Throwable t) {
            ModuleLog.e("反射调用 " + methodName + " 失败", t);
            return false;
        }
    }

    private static void dispatchTap(View view) {
        try {
            int width = view.getWidth();
            int height = view.getHeight();
            float x = width > 0 ? width / 2.0f : 1.0f;
            float y = height > 0 ? height / 2.0f : 1.0f;
            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
            view.dispatchTouchEvent(down);
            down.recycle();
            MotionEvent up = MotionEvent.obtain(now, now + 30L, MotionEvent.ACTION_UP, x, y, 0);
            view.dispatchTouchEvent(up);
            up.recycle();
        } catch (Throwable t) {
            ModuleLog.e("模拟点击覆盖层失败", t);
        }
    }
}
