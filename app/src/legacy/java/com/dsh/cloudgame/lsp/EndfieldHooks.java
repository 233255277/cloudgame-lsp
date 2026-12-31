package com.dsh.cloudgame.lsp;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Toast;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 云·终末地（com.hypergryph.cloud.endfield）业务 Hook 安装入口（按 App 分组）。
 *
 * 依据 re-cloud/FINDINGS-endfield.md 的逆向结论实现以下终末地原生 Hook：
 *   - mobile_network_toast：NetworkUtils.getNetworkState() 的 MOBILE 改为“仅 Toast + 放行”；
 *   - instant_launch：HomeActivity 自动点“开始游戏（R.id.start_game）”；Splash WaitStage 自动继续；
 *     跳过排队通道选择弹窗、强制使用推荐节点；
 *   - remove_network_check：跳过 EnterGameViewModel.getNodeList() 的原生测速（优先用缓存节点 /
 *     空 node_list 直接请求服务端 /api/v1/game/node_list）；服务端仍失败时回退一次原生测速；
 *     本地 NONE 门禁放行；
 *   - remove_perf_warnings：屏蔽局内 SDK 弱网 Toast（CloudBridge.onSdkNetInfo）并把网络状态浮层
 *     默认设为“关闭”（GameSettingHelper.readNetworkStateMode() 返回 0）。终末地没有“设备性能不足”
 *     弹窗（DeviceScoreHelper 仅埋点），故无对应 Hook；
 *   - video_enhance_keep：屏蔽卡顿自动关闭画质增强（PlayGameViewModel.onFrameDropped() 等）。
 *
 * 注意：video_enhance_show（强制显示画质增强开关）已按产品要求从终末地移除：
 * 终末地设置页只保留到“卡顿时保持画质增强”（共 7 项）。本类不再安装 isSuperResolutionSupported Hook，
 * 画质增强开关恢复原生可见性逻辑；模块设置页也已撤掉该 key（HookUtil 对终末地返回 false 作为双保险）。
 *
 * remove_force_update / background_keepalive 由 update-re / queue-keepalive-re 提供的
 * ForceUpdateHooks / KeepAliveHooks 负责；本类通过反射自动接入（见 delegateToHooks），不产生编译期依赖。
 *
 * 约定：
 *   1) 所有 Hook 都只做“按开关决定是否改行为”，关闭时直接放行原生逻辑；
 *   2) 回调内先判断 HookUtil.feature(ModuleInfo.KEY_XXX)（总开关 + 功能开关，默认 true）；
 *   3) 回调异常自行 try/catch，绝不抛给目标 App；
 *   4) 具体类名/方法签名来自 1.7.0 的 jadx 输出与 dex 校验；找不到类时只记日志，不影响其它功能。
 */
final class EndfieldHooks {

    private static final String PREFIX = "[终末地] ";

    /** Home 的“开始游戏”按钮 id（1.7.0 = 0x7f090446）；运行时优先按资源名解析，失败才用该兜底值。 */
    private static final String START_GAME_ID_NAME = "start_game";
    private static final int START_GAME_FALLBACK_ID = 0x7f090446;

    private static final long AUTO_ENTER_INITIAL_DELAY_MS = 1200L;
    private static final long AUTO_ENTER_RETRY_DELAY_MS = 500L;
    private static final int AUTO_ENTER_MAX_ATTEMPTS = 6;
    private static final long MOBILE_TOAST_INTERVAL_MS = 60_000L;
    private static final long SPLASH_AUTO_CLICK_MIN_INTERVAL_MS = 2000L;
    private static final int SPLASH_AUTO_CLICK_MAX = 2;

    /** HomeActivity 实例 → 是否已经排过自动进入（每个 Activity 只自动点一次，回 Home 不会重复进游戏）。 */
    private static final Map<Activity, Boolean> sAutoEnterScheduled = new WeakHashMap<>();

    /** 移动网络 Toast 限流，避免 getNetworkState 被多处调用时刷屏。 */
    private static final AtomicLong sLastMobileToastAt = new AtomicLong(0L);

    /** Splash 异常态自动点击限流（WaitStage 可能因网络失败反复出现）。 */
    private static final AtomicLong sLastSplashAutoClickAt = new AtomicLong(0L);
    private static final AtomicInteger sSplashAutoClickCount = new AtomicInteger(0);

    /** 最近一次成功测速得到的 WLNodeBean 列表（同进程缓存）；用于跳过原生测速。 */
    private static volatile List<Object> sCachedNodeList = Collections.<Object>emptyList();

    /** EnterGameViewModel → 是否已经做过“服务端失败后回退原生测速”的兜底（防止无限循环）。 */
    private static final Map<Object, Boolean> sNodeFallbackAttempted = new WeakHashMap<>();

    /** 仅在 showGetNodeListErrorDialog 主动回退原生测速时，放行一次 getNodeList() 原实现。 */
    private static final ThreadLocal<Boolean> sAllowOriginalGetNodeList = new ThreadLocal<>();

    /** 一次性日志标记，避免高频回调刷日志。 */
    private static final AtomicBoolean sMobileLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sInstantLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sPayTypeSkipLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sRecommendNodeLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sSplashLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sNetworkGateLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sNodeBypassLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sNodeFallbackLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sNetToastLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sNetworkModeLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sEnhanceKeepLogged = new AtomicBoolean(false);

    private EndfieldHooks() {
    }

    /** 安装入口：按功能逐项登记（每项用 safeRun 隔离）。 */
    static void install(XC_LoadPackage.LoadPackageParam lpParam) {
        final String packageName = lpParam.packageName;
        final ClassLoader classLoader = lpParam.classLoader;

        ModulePrefs.Snapshot prefs = TargetPrefs.load();
        if (prefs.isEmpty()) {
            ModuleLog.i(PREFIX + "未读到已保存配置，使用默认值（全部关闭）");
        }
        // 用 HookUtil.feature(...) 读“当前作用域”的开关（module-dev 已改为按包名 scoped key，
        // 且对终末地不适用的 video_enhance_show 会自动返回 false）；仅用于启动日志展示。
        ModuleLog.i(PREFIX + "安装业务 Hook: package=" + packageName
                + ", process=" + lpParam.processName
                + ", master=" + prefs.isEnabled()
                + ", mobileNetworkToast=" + HookUtil.feature(ModuleInfo.KEY_MOBILE_NETWORK_TOAST)
                + ", instantLaunch=" + HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)
                + ", removeNetworkCheck=" + HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK)
                + ", removePerfWarnings=" + HookUtil.feature(ModuleInfo.KEY_REMOVE_PERF_WARNINGS)
                + ", removeForceUpdate=" + HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)
                + ", backgroundKeepalive=" + HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)
                + ", removeIdleDisconnect=" + HookUtil.feature(ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT)
                + ", videoEnhanceKeep=" + HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP));

        // 即使总开关当前关闭也安装 Hook：回调里会检查总开关并直接放行。
        HookUtil.safeRun("移动网络提示改为仅 Toast", new Runnable() {
            @Override
            public void run() {
                installMobileNetworkToast(classLoader);
            }
        });
        HookUtil.safeRun("闪电启动", new Runnable() {
            @Override
            public void run() {
                installInstantLaunch(classLoader);
            }
        });
        HookUtil.safeRun("移除网络检测", new Runnable() {
            @Override
            public void run() {
                installRemoveNetworkCheck(classLoader);
            }
        });
        HookUtil.safeRun("移除性能与网络警告", new Runnable() {
            @Override
            public void run() {
                installRemovePerfWarnings(classLoader);
            }
        });
        HookUtil.safeRun("移除强制更新", new Runnable() {
            @Override
            public void run() {
                installRemoveForceUpdate(classLoader);
            }
        });
        HookUtil.safeRun("后台保活并 5 分钟无操作断开", new Runnable() {
            @Override
            public void run() {
                installBackgroundKeepalive(classLoader);
            }
        });
        HookUtil.safeRun("卡顿时保持画质增强", new Runnable() {
            @Override
            public void run() {
                installVideoEnhanceKeep(classLoader);
            }
        });
        HookUtil.safeRun("移除 5 分钟无操作断开", new Runnable() {
            @Override
            public void run() {
                IdleDisconnectHooks.install(classLoader, packageName);
            }
        });
        // video_enhance_show：按产品要求不适用于终末地（设置页仅保留到“卡顿时保持画质增强”），不再安装 Hook。

        ModuleLog.i(PREFIX + "业务 Hook 安装流程结束: " + packageName);
    }

    // ---------------------------------------------------------------------------------------------
    // 1) mobile_network_toast：启动时移动网络检测改为仅 Toast
    // ---------------------------------------------------------------------------------------------

    /**
     * 终末地原生：EnterGameFragment$initObserver$5.onChanged() 在 mStartCheckNetState=true 时读
     * NetworkUtils.getNetworkState()；MOBILE 分支会弹“流量消耗提示”双按钮对话框阻塞进入流程。
     * 这里在 NetworkUtils.getNetworkState() 返回后把 MOBILE 改成 WIFI（并补一条 Toast），
     * Observer 自然走 WIFI 分支 scheduleState(SwitchNode)，不弹窗、不阻塞。
     *
     * 选择 Hook NetworkUtils 而不是匿名 Observer 的原因：无需反射匿名类/this$0/枚举，
     * 类名稳定；副作用仅是让 isNetConnected()/isMobile() 在移动网络下也按“可用网”处理。
     */
    static void installMobileNetworkToast(final ClassLoader classLoader) {
        final Class<?> networkUtils = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.core.tools.NetworkUtils");
        if (networkUtils == null) {
            ModuleLog.w(PREFIX + "未找到 NetworkUtils，跳过移动网络 Toast Hook");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(networkUtils, "getNetworkState", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_MOBILE_NETWORK_TOAST)) {
                            return;
                        }
                        Object result = param.getResult();
                        if (result == null || !"MOBILE".equals(result.toString())) {
                            return;
                        }
                        Object wifi = enumConstant(result, "WIFI");
                        if (wifi == null) {
                            return;
                        }
                        maybeShowMobileToast();
                        param.setResult(wifi);
                        if (sMobileLogged.compareAndSet(false, true)) {
                            ModuleLog.i(PREFIX + "移动网络检测：改为仅 Toast 并继续进入流程（不弹流量消耗对话框）");
                        }
                    } catch (Throwable error) {
                        ModuleLog.e(PREFIX + "移动网络 Hook 异常（已放行原逻辑）", error);
                    }
                }
            });
        } catch (Throwable error) {
            ModuleLog.e(PREFIX + "安装移动网络 Toast Hook 失败", error);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 2) instant_launch：打开即自动进入（终末地没有“闪电启动”开关，自动点 Home 的“开始游戏”）
    // ---------------------------------------------------------------------------------------------

    static void installInstantLaunch(final ClassLoader classLoader) {
        hookHomeAutoEnter(classLoader);
        hookSplashWaitStage(classLoader);
        hookPayTypeDialogSkip(classLoader);
        hookRecommendNode(classLoader);
    }

    /**
     * HomeActivity.initListener 把开始按钮（id/start_game = 0x7f090446）的点击绑定到
     * initListener$lambda$0 → checkIsNeedUpdate → showEnterGameFragment。这里在 HomeActivity.onCreate
     * 之后延迟点击该按钮一次，等价于用户点“开始游戏”。
     *
     * 只 Hook onCreate（不 Hook onResume）：从 PlayGameActivity 退出回到 Home 时只会 onResume，
     * 不会重复自动进入。按钮尚未 inflate 时最多重试 6 次（500ms 间隔）。
     */
    private static void hookHomeAutoEnter(final ClassLoader classLoader) {
        final Class<?> homeActivity = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.home.HomeActivity");
        if (homeActivity == null) {
            ModuleLog.w(PREFIX + "未找到 HomeActivity，跳过闪电启动");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(homeActivity, "onCreate", Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
                                    return;
                                }
                                if (!(param.thisObject instanceof Activity)) {
                                    return;
                                }
                                final Activity activity = (Activity) param.thisObject;
                                synchronized (sAutoEnterScheduled) {
                                    if (sAutoEnterScheduled.containsKey(activity)) {
                                        return;
                                    }
                                    sAutoEnterScheduled.put(activity, Boolean.TRUE);
                                }
                                scheduleStartGameClick(activity, 0);
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "闪电启动 Hook 异常", error);
                            }
                        }
                    });
        } catch (Throwable error) {
            ModuleLog.e(PREFIX + "安装 HomeActivity.onCreate Hook 失败", error);
        }
    }

    private static void scheduleStartGameClick(final Activity activity, final int attempt) {
        final long delay = attempt == 0 ? AUTO_ENTER_INITIAL_DELAY_MS : AUTO_ENTER_RETRY_DELAY_MS;
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
                        return;
                    }
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    final View startButton = activity.findViewById(resolveStartGameId(activity));
                    if (startButton == null || !startButton.isEnabled()) {
                        if (attempt < AUTO_ENTER_MAX_ATTEMPTS) {
                            scheduleStartGameClick(activity, attempt + 1);
                        } else {
                            ModuleLog.w(PREFIX + "闪电启动：未找到可点击的开始游戏按钮（id=start_game）");
                        }
                        return;
                    }
                    if (sInstantLogged.compareAndSet(false, true)) {
                        ModuleLog.i(PREFIX + "闪电启动：自动点击“开始游戏”（attempt=" + attempt + "）");
                    }
                    startButton.performClick();
                } catch (Throwable error) {
                    ModuleLog.e(PREFIX + "闪电启动：自动点击失败", error);
                }
            }
        }, delay);
    }

    private static int resolveStartGameId(final Activity activity) {
        try {
            int id = activity.getResources().getIdentifier(
                    START_GAME_ID_NAME, "id", activity.getPackageName());
            if (id != 0) {
                return id;
            }
        } catch (Throwable ignored) {
            // 回退到 1.7.0 的固定 id
        }
        return START_GAME_FALLBACK_ID;
    }

    /**
     * Splash 的“点击任意处开始游戏”只在 LaunchStep.WaitStage 有效（正常流程会自动推进；
     * WaitStage 出现于远端配置/登录/授权失败后的重试态）。若用户打开 App 后停在等待点击，
     * 这里自动调用一次 SplashViewModel.onStartGameClick()，最多 2 次、间隔 2 秒，避免失败时死循环。
     */
    private static void hookSplashWaitStage(final ClassLoader classLoader) {
        final Class<?> splashActivity = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.endfield.splash.SplashActivity");
        final Class<?> launchStep = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.endfield.splash.LaunchStep");
        if (splashActivity == null || launchStep == null) {
            ModuleLog.w(PREFIX + "未找到 SplashActivity/LaunchStep，跳过 Splash 自动点击");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(splashActivity, "schedule$lambda$0",
                    splashActivity, launchStep, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
                                    return;
                                }
                                Object step = param.args.length > 1 ? param.args[1] : null;
                                if (step == null || !"WaitStage".equals(step.toString())) {
                                    return;
                                }
                                long now = SystemClock.elapsedRealtime();
                                if (now - sLastSplashAutoClickAt.get() < SPLASH_AUTO_CLICK_MIN_INTERVAL_MS) {
                                    return;
                                }
                                if (sSplashAutoClickCount.incrementAndGet() > SPLASH_AUTO_CLICK_MAX) {
                                    return;
                                }
                                sLastSplashAutoClickAt.set(now);
                                Object activity = param.args.length > 0 ? param.args[0] : null;
                                if (activity == null) {
                                    return;
                                }
                                // SplashActivity.getViewModel() 是 private final；XposedHelpers 可反射调用。
                                Object viewModel = XposedHelpers.callMethod(activity, "getViewModel");
                                XposedHelpers.callMethod(viewModel, "onStartGameClick");
                                if (sSplashLogged.compareAndSet(false, true)) {
                                    ModuleLog.i(PREFIX + "闪电启动：Splash WaitStage 自动继续启动流程");
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "Splash WaitStage 自动点击异常", error);
                            }
                        }
                    });
        } catch (Throwable error) {
            // 方法名/签名不符时不影响 Home 自动进入
            ModuleLog.w(PREFIX + "未安装 Splash WaitStage Hook（" + error + "）");
        }
    }

    /**
     * 排队通道选择弹窗：QueuePayTypeDialogPolicy.shouldShowQueuePayTypeDialog() 为 true 时会弹
     * QueuePayTypeDialog 阻塞自动进入。闪电启动下强制返回 false，让 EnterGameViewModel 走
     * mPayType=FreeType 自动 DispatchServer（默认不替用户消费付费时长；用户可关闭本开关恢复弹窗）。
     */
    private static void hookPayTypeDialogSkip(final ClassLoader classLoader) {
        final Class<?> policy = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.home.enter.queue.QueuePayTypeDialogPolicy");
        final Class<?> cloudNode = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.core.retrofit.response.CloudNode");
        final Class<?> walletEntry = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.core.retrofit.response.WalletEntry");
        if (policy == null || cloudNode == null || walletEntry == null) {
            ModuleLog.w(PREFIX + "未找到 QueuePayTypeDialogPolicy 依赖类，跳过通道选择自动处理");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(policy, "shouldShowQueuePayTypeDialog",
                    cloudNode, walletEntry, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
                                    return;
                                }
                                if (!Boolean.TRUE.equals(param.getResult())) {
                                    return;
                                }
                                param.setResult(Boolean.FALSE);
                                if (sPayTypeSkipLogged.compareAndSet(false, true)) {
                                    ModuleLog.i(PREFIX + "闪电启动：跳过排队通道选择弹窗，默认走免费/试用队列");
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "排队通道选择 Hook 异常", error);
                            }
                        }
                    });
        } catch (Throwable error) {
            ModuleLog.w(PREFIX + "未安装排队通道选择 Hook（" + error + "）");
        }
    }

    /**
     * 若用户关闭了“使用推荐节点”（Hawk: use_recommended_node），getCloudNodeList() 会弹节点选择框，
     * 阻塞自动进入。闪电启动下强制 getMUseRecommendNode()=true，让 App 自动选第 0 个推荐节点；
     * 关闭本功能即可恢复原生节点选择弹窗。
     */
    private static void hookRecommendNode(final ClassLoader classLoader) {
        final Class<?> enterViewModel = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.home.enter.EnterGameViewModel");
        if (enterViewModel == null) {
            ModuleLog.w(PREFIX + "未找到 EnterGameViewModel，跳过推荐节点自动选择");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(enterViewModel, "getMUseRecommendNode",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_INSTANT_LAUNCH)) {
                                    return;
                                }
                                if (!Boolean.FALSE.equals(param.getResult())) {
                                    return;
                                }
                                param.setResult(Boolean.TRUE);
                                if (sRecommendNodeLogged.compareAndSet(false, true)) {
                                    ModuleLog.i(PREFIX + "闪电启动：强制使用推荐节点（跳过节点选择弹窗）");
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "推荐节点 Hook 异常", error);
                            }
                        }
                    });
        } catch (Throwable error) {
            ModuleLog.w(PREFIX + "未安装推荐节点 Hook（" + error + "）");
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3) remove_network_check：移除网络检测（避免延迟大时无法使用）
    // ---------------------------------------------------------------------------------------------

    static void installRemoveNetworkCheck(final ClassLoader classLoader) {
        hookNetworkGateBypass(classLoader);
        hookNodeListCache(classLoader);

        final Class<?> enterViewModel = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.home.enter.EnterGameViewModel");
        if (enterViewModel == null) {
            ModuleLog.w(PREFIX + "未找到 EnterGameViewModel，跳过网络检测 Hook");
            return;
        }
        try {
            // 原生测速入口：替换为直接请求服务端 node_list（缓存节点 / 空 node_list）。
            XposedHelpers.findAndHookMethod(enterViewModel, "getNodeList",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK)) {
                                    return;
                                }
                                if (Boolean.TRUE.equals(sAllowOriginalGetNodeList.get())) {
                                    return; // showGetNodeListErrorDialog 主动回退原生测速
                                }
                                List<Object> nodes = new ArrayList<>(sCachedNodeList);
                                XposedHelpers.callMethod(param.thisObject, "getCloudNodeList", nodes);
                                param.setResult(null);
                                if (sNodeBypassLogged.compareAndSet(false, true)) {
                                    ModuleLog.i(PREFIX + "移除网络检测：跳过原生测速，直接请求服务端节点列表"
                                            + "（缓存节点 n=" + nodes.size() + "）");
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "移除网络检测 getNodeList Hook 异常（放行原逻辑）", error);
                            }
                        }
                    });
        } catch (Throwable error) {
            ModuleLog.w(PREFIX + "未安装 getNodeList Hook（" + error + "）");
        }

        try {
            // 服务端空 node_list 被拒 / 节点列表异常时，回退一次原生测速，避免把入口彻底堵死。
            // 当 showGetNodeListErrorDialog 因账号类错误（12007/12010）弹出时不回退（保持原账号错误弹窗）。
            XposedHelpers.findAndHookMethod(enterViewModel, "showGetNodeListErrorDialog", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK)) {
                                    return;
                                }
                                int code = 0;
                                if (param.args.length > 0 && param.args[0] instanceof Integer) {
                                    code = ((Integer) param.args[0]).intValue();
                                }
                                if (code == 12007 || code == 12010) {
                                    return; // 云账号错误，走原生弹窗
                                }
                                boolean first;
                                synchronized (sNodeFallbackAttempted) {
                                    first = !sNodeFallbackAttempted.containsKey(param.thisObject);
                                    if (first) {
                                        sNodeFallbackAttempted.put(param.thisObject, Boolean.TRUE);
                                    }
                                }
                                if (!first) {
                                    return; // 已回退过一次，仍失败则显示原生错误弹窗
                                }
                                sAllowOriginalGetNodeList.set(Boolean.TRUE);
                                try {
                                    XposedHelpers.callMethod(param.thisObject, "getNodeList");
                                } finally {
                                    sAllowOriginalGetNodeList.remove();
                                }
                                param.setResult(null);
                                if (sNodeFallbackLogged.compareAndSet(false, true)) {
                                    ModuleLog.w(PREFIX + "移除网络检测：服务端节点请求失败(code=" + code
                                            + ")，回退一次原生测速");
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "移除网络检测错误弹窗 Hook 异常（放行原逻辑）", error);
                            }
                        }
                    });
        } catch (Throwable error) {
            ModuleLog.w(PREFIX + "未安装 showGetNodeListErrorDialog Hook（" + error + "）");
        }

        try {
            // 每次新的进入流程重置“已回退”标记（EnterGameViewModel 是 activity 级复用的）。
            XposedHelpers.findAndHookMethod(enterViewModel, "startEnterGame$home_release",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                synchronized (sNodeFallbackAttempted) {
                                    sNodeFallbackAttempted.remove(param.thisObject);
                                }
                            } catch (Throwable ignored) {
                                // 忽略
                            }
                        }
                    });
        } catch (Throwable error) {
            ModuleLog.w(PREFIX + "未安装 startEnterGame Hook（" + error + "）");
        }
    }

    /**
     * 本地网络类型门禁：
     *  - NONE 在原生会弹“当前网络异常”并结束流程；移动网络在 remove_network_check 打开时直接放行。
     *  - 若 mobile_network_toast 同时打开，移动网络仍会补 Toast（与 installMobileNetworkToast 共用限流，
     *    无论两个 after Hook 谁先执行都只会弹一次）。
     */
    private static void hookNetworkGateBypass(final ClassLoader classLoader) {
        final Class<?> networkUtils = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.core.tools.NetworkUtils");
        if (networkUtils == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(networkUtils, "getNetworkState", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_NETWORK_CHECK)) {
                            return;
                        }
                        Object result = param.getResult();
                        if (result == null) {
                            return;
                        }
                        String state = result.toString();
                        if (!"MOBILE".equals(state) && !"NONE".equals(state)) {
                            return;
                        }
                        Object wifi = enumConstant(result, "WIFI");
                        if (wifi == null) {
                            return;
                        }
                        if ("MOBILE".equals(state)
                                && HookUtil.feature(ModuleInfo.KEY_MOBILE_NETWORK_TOAST)) {
                            maybeShowMobileToast();
                        }
                        param.setResult(wifi);
                        if (sNetworkGateLogged.compareAndSet(false, true)) {
                            ModuleLog.i(PREFIX + "移除网络检测：本地网络类型门禁放行（" + state + " → 继续流程）");
                        }
                    } catch (Throwable error) {
                        ModuleLog.e(PREFIX + "移除网络检测 getNetworkState Hook 异常", error);
                    }
                }
            });
        } catch (Throwable error) {
            ModuleLog.w(PREFIX + "未安装 NetworkUtils 门禁 Hook（" + error + "）");
        }
    }

    /**
     * 缓存原生测速结果：CloudQueueHelper.buildGetNodeListBody(List<WLNodeBean>) 在每次真正提交
     * node_list 到服务端前都会被调用；成功测速后这里拿到节点名/节点 id/延迟，供后续跳过测速复用。
     */
    private static void hookNodeListCache(final ClassLoader classLoader) {
        final Class<?> helper = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.home.enter.queue.CloudQueueHelper");
        if (helper == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(helper, "buildGetNodeListBody", List.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args.length == 0 || !(param.args[0] instanceof List)) {
                                    return;
                                }
                                List<?> nodes = (List<?>) param.args[0];
                                if (nodes.isEmpty()) {
                                    return;
                                }
                                List<Object> copy = new ArrayList<>();
                                for (Object node : nodes) {
                                    if (node != null) {
                                        copy.add(node);
                                    }
                                }
                                if (!copy.isEmpty()) {
                                    sCachedNodeList = Collections.unmodifiableList(copy);
                                    ModuleLog.i(PREFIX + "移除网络检测：缓存测速节点 n=" + copy.size());
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "节点缓存 Hook 异常", error);
                            }
                        }
                    });
        } catch (Throwable error) {
            ModuleLog.w(PREFIX + "未安装节点缓存 Hook（" + error + "）");
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4) remove_perf_warnings：移除性能/网络提示
    // ---------------------------------------------------------------------------------------------

    /**
     * 终末地没有“设备/浏览器性能不足”弹窗：DeviceScoreHelper.computeDeviceScore() 只在
     * SplashViewModel.reportExchangeResult() 作为事件埋点 TARGET_SCORE 上报（无 UI 行为）。
     * 这里处理两个真实存在的网络类提示：
     *  - CloudBridge.onSdkNetInfo(String)：SDK 弱网(REPORT_NETWORK_COLLECT_INFO) value=1 时
     *    一次性 Toast“当前网络不稳定，您可在悬浮球中调整画质以流畅游戏”(net_not_stable) → 直接屏蔽；
     *  - GameSettingHelper.readNetworkStateMode()：默认返回 SIMPLE(1)，局内会显示“网络差/不稳定”浮层；
     *    返回 CLOSE(0) 让浮层默认隐藏（用户在悬浮球里仍可手动打开，原生设置项保留）。
     */
    static void installRemovePerfWarnings(final ClassLoader classLoader) {
        final Class<?> bridge = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.cloudgame.bridge.CloudBridge");
        if (bridge != null) {
            try {
                XposedHelpers.findAndHookMethod(bridge, "onSdkNetInfo", String.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_PERF_WARNINGS)) {
                                        return;
                                    }
                                    param.setResult(null);
                                    if (sNetToastLogged.compareAndSet(false, true)) {
                                        ModuleLog.i(PREFIX + "移除性能与网络警告：屏蔽弱网 Toast(net_not_stable)");
                                    }
                                } catch (Throwable error) {
                                    ModuleLog.e(PREFIX + "弱网 Toast Hook 异常", error);
                                }
                            }
                        });
            } catch (Throwable error) {
                ModuleLog.w(PREFIX + "未安装 onSdkNetInfo Hook（" + error + "）");
            }
        } else {
            ModuleLog.w(PREFIX + "未找到 CloudBridge，跳过弱网 Toast 屏蔽");
        }

        final Class<?> settingHelper = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.cloudgame.GameSettingHelper");
        if (settingHelper != null) {
            try {
                XposedHelpers.findAndHookMethod(settingHelper, "readNetworkStateMode",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    if (!HookUtil.feature(ModuleInfo.KEY_REMOVE_PERF_WARNINGS)) {
                                        return;
                                    }
                                    Object result = param.getResult();
                                    if (result instanceof Integer && ((Integer) result) == 0) {
                                        return;
                                    }
                                    param.setResult(Integer.valueOf(0));
                                    if (sNetworkModeLogged.compareAndSet(false, true)) {
                                        ModuleLog.i(PREFIX + "移除性能与网络警告：网络状态浮层默认关闭(CLOSE)");
                                    }
                                } catch (Throwable error) {
                                    ModuleLog.e(PREFIX + "网络状态模式 Hook 异常", error);
                                }
                            }
                        });
            } catch (Throwable error) {
                ModuleLog.w(PREFIX + "未安装 readNetworkStateMode Hook（" + error + "）");
            }
        } else {
            ModuleLog.w(PREFIX + "未找到 GameSettingHelper，跳过网络状态浮层处理");
        }

        ModuleLog.i(PREFIX + "性能提示说明：终末地无设备/浏览器性能不足弹窗"
                + "（DeviceScoreHelper 仅埋点），本功能只处理网络类提示");
    }

    // ---------------------------------------------------------------------------------------------
    // 5) video_enhance_keep：卡顿时保持画质增强
    // ---------------------------------------------------------------------------------------------

    static void installVideoEnhanceKeep(final ClassLoader classLoader) {
        // 终末地“检测到画面卡顿，已为您关闭画质增强功能”的落点：
        //   SDK ON_FRAME_DROP(6200) / ENABLE_SUPER_RESOLUTION(6449, enableSuperResolution=-1)
        //   → CloudBridge.onFrameDropped()/enableSuperResolution()
        //   → GameUIEventKey.SuperResolution
        //   → PlayGameViewModel.onSuperResolutionEvent() → state==-1 → onFrameDropped()
        //   → Toast(enable_resolution_close) + mHasDisableSuperResolution=true + setQualityEnhance(false)。
        // Hook ViewModel.onFrameDropped() 一次挡住 Toast 与自动关闭；再 hook CloudBridge 上游兜底。
        final Class<?> playGameViewModel = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.cloudgame.model.PlayGameViewModel");
        if (playGameViewModel != null) {
            try {
                XposedHelpers.findAndHookMethod(playGameViewModel, "onFrameDropped",
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                                        return;
                                    }
                                    param.setResult(null);
                                    if (sEnhanceKeepLogged.compareAndSet(false, true)) {
                                        ModuleLog.i(PREFIX + "画质增强保持：屏蔽卡顿自动关闭"
                                                + "（enable_resolution_close Toast + setQualityEnhance(false)）");
                                    }
                                } catch (Throwable error) {
                                    ModuleLog.e(PREFIX + "画质增强保持 Hook 异常", error);
                                }
                            }
                        });
            } catch (Throwable error) {
                ModuleLog.w(PREFIX + "未安装 PlayGameViewModel.onFrameDropped Hook（" + error + "）");
            }
        }

        final Class<?> bridge = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.cloudgame.bridge.CloudBridge");
        if (bridge != null) {
            try {
                // 上游：ON_FRAME_DROP(6200) → CloudBridge.onFrameDropped() 直接吞掉，不再 dispatch -1。
                XposedHelpers.findAndHookMethod(bridge, "onFrameDropped", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                                return;
                            }
                            param.setResult(null);
                        } catch (Throwable error) {
                            ModuleLog.e(PREFIX + "CloudBridge.onFrameDropped Hook 异常", error);
                        }
                    }
                });
            } catch (Throwable error) {
                ModuleLog.w(PREFIX + "未安装 CloudBridge.onFrameDropped Hook（" + error + "）");
            }
            try {
                // 上游：ENABLE_SUPER_RESOLUTION(6449) 的 JSON 若为 enableSuperResolution=-1，
                // 同样表示卡顿关闭；拦住该消息（非 -1 的支持状态消息仍正常下发）。
                XposedHelpers.findAndHookMethod(bridge, "enableSuperResolution", String.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                                        return;
                                    }
                                    if (param.args.length == 0 || param.args[0] == null) {
                                        return;
                                    }
                                    JSONObject json = new JSONObject(String.valueOf(param.args[0]));
                                    if (json.optInt("enableSuperResolution", Integer.MIN_VALUE) == -1) {
                                        param.setResult(null);
                                    }
                                } catch (Throwable ignored) {
                                    // JSON 解析失败：放行原逻辑（原方法自己会处理异常）
                                }
                            }
                        });
            } catch (Throwable error) {
                ModuleLog.w(PREFIX + "未安装 CloudBridge.enableSuperResolution Hook（" + error + "）");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 6) 外部 Hook 类接入：remove_force_update / background_keepalive
    // ---------------------------------------------------------------------------------------------

    /**
     * remove_force_update：终末地强制更新检查 / 升级弹窗由 update-re 提供的 ForceUpdateHooks 实现。
     * 同包反射调用，避免在 ForceUpdateHooks 落地前破坏编译；支持以下入口（任选其一）：
     *   - static void installEndfield(ClassLoader)
     *   - static void install(ClassLoader)
     *   - static void installEndfield(ClassLoader, String packageName)
     *   - static void install(ClassLoader, String packageName)
     * 被调用方需在回调内自行判断 HookUtil.feature(ModuleInfo.KEY_REMOVE_FORCE_UPDATE)。
     */
    static void installRemoveForceUpdate(final ClassLoader classLoader) {
        delegateToHooks("移除强制更新", "com.dsh.cloudgame.lsp.ForceUpdateHooks",
                classLoader, ModuleInfo.KEY_REMOVE_FORCE_UPDATE);
    }

    /**
     * background_keepalive：后台保活并 5 分钟无操作断开由 queue-keepalive-re 提供的 KeepAliveHooks 实现。
     * 接入方式与 ForceUpdateHooks 相同（installEndfield/install + ClassLoader[/String]），
     * 被调用方需在回调内自行判断 HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)。
     */
    static void installBackgroundKeepalive(final ClassLoader classLoader) {
        delegateToHooks("后台保活并 5 分钟无操作断开", "com.dsh.cloudgame.lsp.KeepAliveHooks",
                classLoader, ModuleInfo.KEY_BACKGROUND_KEEPALIVE);
    }

    private static void delegateToHooks(final String label, final String className,
                                        final ClassLoader targetClassLoader, final String featureKey) {
        final Class<?> hooksClass;
        try {
            hooksClass = Class.forName(className, true, EndfieldHooks.class.getClassLoader());
        } catch (Throwable missing) {
            ModuleLog.w(PREFIX + label + " 尚未接入：未找到 " + className
                    + "（TODO: 提供 installEndfield(ClassLoader) 或 install(ClassLoader) 后自动生效）");
            return;
        }
        // 统一约定（lead 2026-12-27）：static install(ClassLoader, String packageName)；
        // 同时兼容只提供 ClassLoader 的单参入口，便于后续类按自身习惯落地。
        final Class<?>[] classLoaderAndPackage = new Class<?>[]{ClassLoader.class, String.class};
        final Object[] classLoaderAndPackageArgs = new Object[]{targetClassLoader,
                ModuleInfo.ENDFIELD_PACKAGE};
        if (invokeStaticIfPresent(hooksClass, "install",
                classLoaderAndPackage, classLoaderAndPackageArgs)) {
            return;
        }
        if (invokeStaticIfPresent(hooksClass, "installEndfield",
                classLoaderAndPackage, classLoaderAndPackageArgs)) {
            return;
        }
        final Class<?>[] classLoaderOnly = new Class<?>[]{ClassLoader.class};
        final Object[] classLoaderArgs = new Object[]{targetClassLoader};
        if (invokeStaticIfPresent(hooksClass, "install", classLoaderOnly, classLoaderArgs)) {
            return;
        }
        if (invokeStaticIfPresent(hooksClass, "installEndfield", classLoaderOnly, classLoaderArgs)) {
            return;
        }
        ModuleLog.w(PREFIX + label + " Hook 类存在但缺少兼容入口: " + className
                + "（期望 static install(ClassLoader, String) 或 static install(ClassLoader)）");
    }

    private static boolean invokeStaticIfPresent(final Class<?> type, final String name,
                                                 final Class<?>[] parameterTypes,
                                                 final Object[] args) {
        final Method method;
        try {
            method = type.getDeclaredMethod(name, parameterTypes);
        } catch (NoSuchMethodException missing) {
            return false;
        } catch (Throwable error) {
            return false;
        }
        try {
            method.setAccessible(true);
            method.invoke(null, args);
            ModuleLog.i(PREFIX + "已接入 " + type.getSimpleName() + "." + name);
        } catch (Throwable error) {
            ModuleLog.e(PREFIX + "调用 " + type.getSimpleName() + "." + name + " 失败（已吞掉）", error);
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // 小工具
    // ---------------------------------------------------------------------------------------------

    /** 取枚举常量（不编译期依赖目标 App 的枚举类）；失败返回 null。 */
    private static Object enumConstant(final Object enumValue, final String name) {
        if (enumValue == null) {
            return null;
        }
        try {
            return enumValue.getClass().getField(name).get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 移动网络 Toast：由两个 getNetworkState Hook 共用，限流保证只弹一次。 */
    private static void maybeShowMobileToast() {
        final long now = SystemClock.elapsedRealtime();
        final long last = sLastMobileToastAt.get();
        if (now - last < MOBILE_TOAST_INTERVAL_MS) {
            return;
        }
        if (!sLastMobileToastAt.compareAndSet(last, now)) {
            return;
        }
        showToast("当前使用的是移动网络，将消耗较多流量");
    }

    private static void showToast(final String text) {
        try {
            final Context context = applicationContext();
            if (context == null) {
                ModuleLog.w(PREFIX + "移动网络 Toast 未弹出：应用 Context 暂不可用");
                return;
            }
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(context.getApplicationContext(), text, Toast.LENGTH_LONG).show();
                    } catch (Throwable error) {
                        ModuleLog.e(PREFIX + "Toast 失败", error);
                    }
                }
            });
        } catch (Throwable error) {
            ModuleLog.e(PREFIX + "Toast 调度失败", error);
        }
    }

    /** 不依赖 Xposed/AndroidX 获取当前 Application（与 TargetPrefs 相同思路）。 */
    private static Context applicationContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object application = activityThread.getMethod("currentApplication").invoke(null);
            if (application instanceof Context) {
                return (Context) application;
            }
        } catch (Throwable ignored) {
            // 回退到目标 App 的 ContextHolder
        }
        try {
            Class<?> holder = Class.forName("com.hypergryph.cloud.core.ContextHolder");
            Object application = holder.getMethod("getApplication").invoke(null);
            if (application instanceof Context) {
                return (Context) application;
            }
        } catch (Throwable ignored) {
            // 无可用 Context
        }
        return null;
    }
}
