package com.dsh.cloudgame.lsp;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * background_keepalive：切后台保持云游戏连接，5 分钟无操作后自动走正常退出流程。
 *
 * 覆盖 4 个云游戏客户端（按 packageName 分流；两套不同实现）：
 *
 * 1) 米哈游云游戏（云·原神 / 云·星穹铁道 / 云·绝区零）：
 *    - 切后台：playcenter.main.MainActivity 注册 commonlib.utils.c 的应用级前后台监听
 *      → MihoyoSdkHolder.onBackground()（super 里 voxPause 只关语音，不动）；
 *      MainActivity.onPause → MihoyoSdkHolder.onPause → cgsdk.ClientCore.pauseGame()（native 暂停 + 放 WiFi 锁）。
 *    - 保活：MihoyoSdkHolder.keepAliveForGame() → cgsdk.ClientCore.keepPlaying()（native），
 *      原生页面（公告/商城）保活就是 60s 一次、最多 5 次（BaseSdkHolder.mMaxKeepAliveCount = 5）。
 *    - 本 Hook：
 *        a) ClientCore.pauseGame() 直接返回 false（后台不暂停 native 连接/不放 WiFi 锁）；
 *        b) MihoyoSdkHolder.onBackground 后启动 5 分钟窗口：立即 + 每 60s 调一次
 *           holder.keepAliveForGame()，最多 5 次；窗口期间网络连接保持；
 *        c) 窗口到期：对 holder.getActivity()（即 playcenter 的 MainActivity）调 finish()，
 *           走 App 自己的正常退出（MainActivity.finish → SdkHolderService.exitGame →
 *           keepAlive/keepGameAlive 取消、cloudSdkExitGame、clientCore.stopGame、服务端释放）；
 *        d) MihoyoSdkHolder.onForeground / MainActivity.onResume 立即取消窗口并停止 ping，
 *           切回前台继续原连接（onResume 仍照常走 ClientCore.resumeGame()）；
 *           exitGame/cloudSdkExitGame 后也取消窗口（手动/异常/服务端结束）；
 *           每次 ping 前与到期时用 utils.a.Z() 复核是否已回前台，防止漏回调误杀。
 *    - 手动退出（离开游戏、关 App）不经过后台窗口或由 isFinishing/isDestroyed 兜底；
 *      前台“长时间未操作”仍完全由原有 -1021/-1022 与服务端/游戏逻辑处理，不修改。
 *    - 类名说明：运行时包名是 com.mihoyo.*（BuildConfig.LIBRARY_PACKAGE_NAME / SMAP 可证），
 *      jadx 为规避与 com.miHoYo 大小写冲突输出成 com.p043mihoyo / p046 / p049；
 *      这里运行时名优先，jadx 别名仅兜底。
 *
 * 2) 云·终末地（com.hypergryph.cloud.endfield）：
 *    - 切后台：PlayGameActivity.onPause → HGCloudGameSdk.onPause → WLCloudSdkHolder.onPause
 *      → WLCGConfig.onPause（WeLink native 暂停）；应用级前后台由 AppForegroundManager
 *      （ActivityLifecycleCallbacks，onActivityStarted/Stopped 计数）提供。
 *    - 保活：HGCloudGameSdk.keepAliveForGame() → WLCGConfig.keepAliveForGame()；
 *      PlayGameViewModel.startKeepAlive() 就是 10s 一次；native 常量 KEEP_ALIVE_MAX_COUNT = 30
 *      （30 × 10s = 5 分钟）。
 *    - 本 Hook：
 *        a) HGCloudGameSdk.onPause() 直接跳过（保留 onResume 照常执行）；
 *        b) AppForegroundManager 检测到应用级后台且当前有 PlayGameActivity 时启动 5 分钟窗口：
 *           立即 + 每 10s 调 HGCloudGameSdk.keepAliveForGame()，最多 30 次；
 *        c) 窗口到期：PlayGameActivity.finish() → onDestroy → HGCloudGameSdk.exitGame()
 *           正常释放；
 *        d) 应用回到前台 / PlayGameActivity.onResume / onDestroy / HGCloudGameSdk.exitGame 立即取消窗口，
 *           并用 AppForegroundManager.isForeground() 复核，防止漏回调误杀；
 *        e) 若 AppForegroundManager 不存在（版本差异）退化为 PlayGameActivity.onStop 启动窗口
 *           （回前台由已安装的 PlayGameActivity.onResume 取消；该 Activity 未声明 onStart，不再 hook onStart）。
 *    - 前台“长时间未操作”由 WeLink 的 LONG_TIME_NO_OPTION / USER_LONG_TIME_NO_OPTION 原逻辑处理，不修改。
 *
 * 约定：安装时不判断开关（回调内动态判断 KEY_BACKGROUND_KEEPALIVE）；所有回调 try/catch，
 * 异常只记日志、不向目标 App 抛出；本文件不修改任何既有类。
 */
final class KeepAliveHooks {

    private static final String PREFIX = "[后台保活]";

    /** 后台等待时长：5 分钟无操作后自动断开（走正常退出）。 */
    private static final long BACKGROUND_TIMEOUT_MS = 5L * 60L * 1000L;

    /** 米哈游：保活 ping 间隔 60s、最多 5 次（对齐 BaseSdkHolder.keepAlive 的 60s × 5）。 */
    private static final long MIHOYO_PING_INTERVAL_MS = 60L * 1000L;
    private static final int MIHOYO_MAX_PINGS = 5;

    /** 终末地：保活 ping 间隔 10s、最多 30 次（对齐 KEEP_ALIVE_MAX_COUNT = 30，共 5 分钟）。 */
    private static final long ENDFIELD_PING_INTERVAL_MS = 10L * 1000L;
    private static final int ENDFIELD_MAX_PINGS = 30;

    private static final AtomicBoolean MIHOYO_PAUSE_SKIP_LOGGED = new AtomicBoolean(false);
    private static final AtomicBoolean ENDFIELD_PAUSE_SKIP_LOGGED = new AtomicBoolean(false);

    /** 当前后台保活窗口；同一进程只可能有一个。 */
    private static final Object WINDOW_LOCK = new Object();
    private static BackgroundWindow sWindow;

    /** 终末地：当前 PlayGameActivity（应用级后台时用来判断是否在游戏局内）。 */
    private static WeakReference<Activity> sEndfieldGameActivity = new WeakReference<Activity>(null);

    /** 终末地：反射得到的类（install 时缓存；缺省为 null）。 */
    private static volatile Class<?> sEndfieldSdkClass;
    private static volatile Class<?> sEndfieldWlcgClass;

    /** 兜底判断应用是否已回到前台（防止前台事件漏回调时误在到期时结束游戏）。 */
    private static volatile Class<?> sMiHoYoForegroundUtilsClass;
    private static volatile Object sEndfieldForegroundManager;

    private KeepAliveHooks() {
    }

    /**
     * 安装入口（lead 约定）：static install(ClassLoader, String packageName)。
     * 由 MiHoYoCloudHooks / EndfieldHooks 反射调用；内部按 packageName 分流。
     */
    static void install(ClassLoader classLoader, String packageName) {
        if (classLoader == null || packageName == null) {
            ModuleLog.w(PREFIX + " classLoader/packageName 为空，跳过");
            return;
        }
        try {
            if (ModuleInfo.ENDFIELD_PACKAGE.equals(packageName)) {
                installEndfield(classLoader);
            } else if (ModuleInfo.isMiHoYoCloudPackage(packageName)) {
                installMiHoYo(classLoader, packageName);
            } else {
                ModuleLog.w(PREFIX + " 非云游戏客户端，跳过: " + packageName);
            }
        } catch (Throwable error) {
            ModuleLog.e(PREFIX + " 安装失败（已吞掉异常，目标应用继续运行）: " + packageName, error);
        }
    }

    // =========================================================================
    // 米哈游云游戏（ys / hkrpg / Nap）
    // =========================================================================

    private static void installMiHoYo(final ClassLoader classLoader, final String packageName) {
        // 0) 缓存前台判定类：commonlib.utils.a.Z() → 应用是否在前台（见 utils/a.java:931-934）。
        sMiHoYoForegroundUtilsClass = findMiHoYoClass(classLoader, "cloudgame.commonlib.utils.a");

        // 1) 跳过切后台时的 native 暂停：ClientCore.pauseGame() 直接返回 false。
        //    （MihoyoSdkHolder.onPause → clientCore.pauseGame()；pauseGame 里还会 tryReleaseWifiLock，
        //     跳过它也就不会在后台释放 WiFi 锁，连接可继续保活。）
        final Class<?> clientCoreClass = findMiHoYoClass(classLoader, "cgsdk.ClientCore");
        if (clientCoreClass != null) {
            HookUtil.safeRun("后台保活: ClientCore.pauseGame", new Runnable() {
                @Override
                public void run() {
                    XposedHelpers.findAndHookMethod(clientCoreClass, "pauseGame", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)) {
                                    return; // 功能关闭：保留原生暂停
                                }
                                param.setResult(Boolean.FALSE);
                                if (MIHOYO_PAUSE_SKIP_LOGGED.compareAndSet(false, true)) {
                                    ModuleLog.i(PREFIX + "[云游戏] 已跳过 ClientCore.pauseGame（切后台不再暂停/释放连接）: "
                                            + packageName);
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "[云游戏] ClientCore.pauseGame 回调异常", error);
                            }
                        }
                    });
                    ModuleLog.i(PREFIX + "[云游戏] 已安装 ClientCore.pauseGame Hook: " + packageName);
                }
            });
        } else {
            ModuleLog.w(PREFIX + "[云游戏] 未找到 ClientCore（版本差异？），后台暂停无法跳过: " + packageName);
        }

        // 2) 应用级前后台：MihoyoSdkHolder.onBackground / onForeground。
        //    仅 game activity 的 MainActivity 注册了 commonlib.utils.c 的应用级监听，
        //    因此 onBackground 触发时基本可以确定处于“云游戏客户端界面”。
        final Class<?> sdkHolderClass = findMiHoYoClass(
                classLoader, "cloudgame.sdkholder.mihoyo.MihoyoSdkHolder");
        if (sdkHolderClass != null) {
            HookUtil.safeRun("后台保活: MihoyoSdkHolder.onBackground/onForeground", new Runnable() {
                @Override
                public void run() {
                    XposedHelpers.findAndHookMethod(sdkHolderClass, "onBackground", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)) {
                                    return;
                                }
                                startBackgroundWindow(BackgroundWindow.FAMILY_MIHOYO, param.thisObject);
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "[云游戏] onBackground 回调异常", error);
                            }
                        }
                    });
                    XposedHelpers.findAndHookMethod(sdkHolderClass, "onForeground", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            // 无论开关状态如何，回前台都要清理窗口，避免残留定时器。
                            stopBackgroundWindow("MihoyoSdkHolder.onForeground");
                        }
                    });
                    // 正常退出/服务端结束（手动退出、异常退出、其他设备登录等）后清理窗口。
                    XposedHelpers.findAndHookMethod(sdkHolderClass, "exitGame",
                            int.class, int.class, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    stopBackgroundWindow("MihoyoSdkHolder.exitGame");
                                }
                            });
                    XposedHelpers.findAndHookMethod(sdkHolderClass, "cloudSdkExitGame",
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    stopBackgroundWindow("MihoyoSdkHolder.cloudSdkExitGame");
                                }
                            });
                    ModuleLog.i(PREFIX + "[云游戏] 已安装 MihoyoSdkHolder.onBackground/onForeground/exit Hook: "
                            + packageName);
                }
            });
        } else {
            ModuleLog.w(PREFIX + "[云游戏] 未找到 MihoyoSdkHolder（版本差异？）: " + packageName);
        }

        // 3) 兜底：MainActivity.onResume 也取消窗口（个别机型/版本 onForeground 可能不回调）。
        //    注意：三包的 MainActivity 都只声明了 onResume，没有声明 onStart（onStart 继承自父类）。
        //    此前同时 hook onStart 时，findAndHookMethod 在 hkrpg 上因找不到声明方法抛错，
        //    导致整组 safeRun 中断、onResume 也没装上（真机日志 2026-12-27）。这里只 hook 声明的 onResume。
        final Class<?> mainActivityClass = findMiHoYoClass(
                classLoader, "gamecloud.playcenter.main.MainActivity");
        if (mainActivityClass != null) {
            HookUtil.safeRun("后台保活: MainActivity.onResume", new Runnable() {
                @Override
                public void run() {
                    XposedHelpers.findAndHookMethod(mainActivityClass, "onResume", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            stopBackgroundWindow("MainActivity.onResume");
                        }
                    });
                    ModuleLog.i(PREFIX + "[云游戏] 已安装 MainActivity.onResume 兜底 Hook: " + packageName);
                }
            });
        } else {
            ModuleLog.w(PREFIX + "[云游戏] 未找到 MainActivity（版本差异？），仅依赖 onForeground 取消: " + packageName);
        }
    }

    /** 运行时的 com.mihoyo.* 优先，jadx 的 com.p0XXmihoyo.* 别名兜底。 */
    private static Class<?> findMiHoYoClass(ClassLoader classLoader, String suffix) {
        return HookUtil.findClass(classLoader,
                "com.mihoyo." + suffix,
                "com.p043mihoyo." + suffix,
                "com.p046mihoyo." + suffix,
                "com.p049mihoyo." + suffix);
    }

    // =========================================================================
    // 云·终末地
    // =========================================================================

    private static void installEndfield(final ClassLoader classLoader) {
        final Class<?> sdkClass = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.cloudgame.HGCloudGameSdk");
        sEndfieldSdkClass = sdkClass;
        sEndfieldWlcgClass = HookUtil.findClass(classLoader,
                "com.welinkpaas.gamesdk.WLCGConfig");

        // 1) 跳过切后台时的 SDK 暂停：HGCloudGameSdk.onPause()。
        //    onResume() 保持原样（如 native 未真正暂停，resume 为幂等调用；真机需验证）。
        if (sdkClass != null) {
            HookUtil.safeRun("后台保活: HGCloudGameSdk.onPause", new Runnable() {
                @Override
                public void run() {
                    XposedHelpers.findAndHookMethod(sdkClass, "onPause", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)) {
                                    return;
                                }
                                param.setResult(null);
                                if (ENDFIELD_PAUSE_SKIP_LOGGED.compareAndSet(false, true)) {
                                    ModuleLog.i(PREFIX + "[终末地] 已跳过 HGCloudGameSdk.onPause（切后台不再暂停连接）");
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "[终末地] HGCloudGameSdk.onPause 回调异常", error);
                            }
                        }
                    });
                    // 正常退出/服务端结束（手动退出、异常退出等）后清理窗口。
                    XposedHelpers.findAndHookMethod(sdkClass, "exitGame", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            stopBackgroundWindow("HGCloudGameSdk.exitGame");
                        }
                    });
                    ModuleLog.i(PREFIX + "[终末地] 已安装 HGCloudGameSdk.onPause/exitGame Hook");
                }
            });
        } else {
            ModuleLog.w(PREFIX + "[终末地] 未找到 HGCloudGameSdk（版本差异？）");
        }

        // 2) 记录当前 PlayGameActivity；onResume/onDestroy 时取消窗口。
        final Class<?> playActivityClass = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.cloudgame.view.PlayGameActivity");
        if (playActivityClass != null) {
            HookUtil.safeRun("后台保活: PlayGameActivity 生命周期", new Runnable() {
                @Override
                public void run() {
                    XposedHelpers.findAndHookMethod(playActivityClass, "onPause", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.thisObject instanceof Activity) {
                                    sEndfieldGameActivity =
                                            new WeakReference<>((Activity) param.thisObject);
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "[终末地] PlayGameActivity.onPause 回调异常", error);
                            }
                        }
                    });
                    XposedHelpers.findAndHookMethod(playActivityClass, "onResume", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.thisObject instanceof Activity) {
                                    sEndfieldGameActivity =
                                            new WeakReference<>((Activity) param.thisObject);
                                }
                                stopBackgroundWindow("PlayGameActivity.onResume");
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "[终末地] PlayGameActivity.onResume 回调异常", error);
                            }
                        }
                    });
                    XposedHelpers.findAndHookMethod(playActivityClass, "onDestroy", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Activity current = currentEndfieldActivity();
                                if (current == null || current == param.thisObject) {
                                    sEndfieldGameActivity = new WeakReference<Activity>(null);
                                }
                                // 只结束指向本实例的窗口（折叠屏重建等场景下，避免旧实例 onDestroy 误取消新实例的窗口）。
                                stopBackgroundWindowIfTarget(param.thisObject, "PlayGameActivity.onDestroy");
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "[终末地] PlayGameActivity.onDestroy 回调异常", error);
                            }
                        }
                    });
                    ModuleLog.i(PREFIX + "[终末地] 已安装 PlayGameActivity 生命周期 Hook");
                }
            });
        } else {
            ModuleLog.w(PREFIX + "[终末地] 未找到 PlayGameActivity（版本差异？）");
        }

        // 3) 应用级前后台：AppForegroundManager.onActivityStarted/Stopped。
        final Class<?> fgClass = HookUtil.findClass(classLoader,
                "com.hypergryph.cloud.core.tools.AppForegroundManager");
        if (fgClass != null) {
            HookUtil.safeRun("后台保活: AppForegroundManager", new Runnable() {
                @Override
                public void run() {
                    XposedHelpers.findAndHookMethod(fgClass, "onActivityStarted",
                            Activity.class, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    sEndfieldForegroundManager = param.thisObject;
                                    try {
                                        Object foreground = XposedHelpers.callMethod(
                                                param.thisObject, "isForeground");
                                        if (Boolean.TRUE.equals(foreground)) {
                                            stopBackgroundWindow("AppForegroundManager 回到前台");
                                        }
                                    } catch (Throwable error) {
                                        // 判定失败时保守取消窗口，回到前台优先保证不断开残留定时器。
                                        stopBackgroundWindow("AppForegroundManager onActivityStarted");
                                    }
                                }
                            });
                    XposedHelpers.findAndHookMethod(fgClass, "onActivityStopped",
                            Activity.class, new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    try {
                                        sEndfieldForegroundManager = param.thisObject;
                                        if (!HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)) {
                                            return;
                                        }
                                        Object foreground = XposedHelpers.callMethod(
                                                param.thisObject, "isForeground");
                                        if (!Boolean.FALSE.equals(foreground)) {
                                            return; // 还有前台 Activity（如局内 webview/商店），不算切后台
                                        }
                                        Activity game = currentEndfieldActivity();
                                        if (game == null || game.isFinishing() || game.isDestroyed()) {
                                            return;
                                        }
                                        startBackgroundWindow(BackgroundWindow.FAMILY_ENDFIELD, game);
                                    } catch (Throwable error) {
                                        ModuleLog.e(PREFIX + "[终末地] onActivityStopped 回调异常", error);
                                    }
                                }
                            });
                    ModuleLog.i(PREFIX + "[终末地] 已安装 AppForegroundManager Hook");
                }
            });
        } else if (playActivityClass != null) {
            // 退化方案：没有 AppForegroundManager 时用 PlayGameActivity.onStop 近似判定后台。
            // 回前台由第 2 节的 onResume hook（已单独安装）取消；onStart 未声明，不再 hook（避免继承方法抛错）。
            HookUtil.safeRun("后台保活: PlayGameActivity.onStop 兜底", new Runnable() {
                @Override
                public void run() {
                    XposedHelpers.findAndHookMethod(playActivityClass, "onStop", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)) {
                                    return;
                                }
                                if (param.thisObject instanceof Activity) {
                                    Activity activity = (Activity) param.thisObject;
                                    if (!activity.isFinishing()) {
                                        startBackgroundWindow(BackgroundWindow.FAMILY_ENDFIELD, activity);
                                    }
                                }
                            } catch (Throwable error) {
                                ModuleLog.e(PREFIX + "[终末地] PlayGameActivity.onStop 回调异常", error);
                            }
                        }
                    });
                    ModuleLog.w(PREFIX + "[终末地] 未找到 AppForegroundManager，使用 PlayGameActivity.onStop 兜底（回前台由 onResume 取消）");
                }
            });
        }
    }

    private static Activity currentEndfieldActivity() {
        WeakReference<Activity> ref = sEndfieldGameActivity;
        return ref == null ? null : ref.get();
    }

    /**
     * 查询应用是否在前台；无法判断时返回 null。
     * 米哈游：commonlib.utils.a.Z()（→ c.g()，activity 栈计数）；终末地：AppForegroundManager.isForeground()。
     * 仅作兜底，正常路径靠 onForeground / onActivityStarted 取消窗口。
     */
    private static Boolean queryAppForeground(String family) {
        try {
            if (BackgroundWindow.FAMILY_MIHOYO.equals(family)) {
                Class<?> utilsClass = sMiHoYoForegroundUtilsClass;
                if (utilsClass == null) {
                    return null;
                }
                Object result = XposedHelpers.callStaticMethod(utilsClass, "Z");
                return result instanceof Boolean ? (Boolean) result : null;
            }
            Object manager = sEndfieldForegroundManager;
            if (manager == null) {
                return null;
            }
            Object result = XposedHelpers.callMethod(manager, "isForeground");
            return result instanceof Boolean ? (Boolean) result : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // =========================================================================
    // 5 分钟后台保活窗口（两套 App 共用）
    // =========================================================================

    private static void startBackgroundWindow(String family, Object target) {
        if (target == null) {
            return;
        }
        final BackgroundWindow window;
        synchronized (WINDOW_LOCK) {
            if (sWindow != null) {
                // 已有窗口（重复 onBackground 等）：不重置计时，也不重复 ping。
                ModuleLog.i(PREFIX + " 后台窗口已存在（" + sWindow.family + "），忽略重复启动: " + family);
                return;
            }
            window = new BackgroundWindow(family, target);
            sWindow = window;
        }
        window.start();
        ModuleLog.i(PREFIX + " 切后台：开始 " + (BACKGROUND_TIMEOUT_MS / 60000L)
                + " 分钟保活窗口（" + family + "），期间跳过 pause 并周期保活；到期走正常退出");
    }

    private static void stopBackgroundWindow(String reason) {
        final BackgroundWindow window;
        synchronized (WINDOW_LOCK) {
            window = sWindow;
            sWindow = null;
        }
        if (window != null) {
            window.cancel();
            ModuleLog.i(PREFIX + " 结束后台窗口（" + reason + "），已 ping " + window.pings + " 次");
        }
    }

    /** 仅当当前窗口的 target 就是给定对象时才取消（用于实例销毁等场景）。 */
    private static void stopBackgroundWindowIfTarget(Object target, String reason) {
        final BackgroundWindow window;
        synchronized (WINDOW_LOCK) {
            if (sWindow == null || sWindow.target != target) {
                return;
            }
            window = sWindow;
            sWindow = null;
        }
        window.cancel();
        ModuleLog.i(PREFIX + " 结束后台窗口（" + reason + "），已 ping " + window.pings + " 次");
    }

    private static void clearWindowIfCurrent(BackgroundWindow window) {
        synchronized (WINDOW_LOCK) {
            if (sWindow == window) {
                sWindow = null;
            }
        }
    }

    /**
     * 一次后台保活窗口：立即 + 周期 ping，5 分钟后走正常退出。
     * 所有方法都在主线程 Handler 上执行（生命周期回调也都在主线程）。
     */
    private static final class BackgroundWindow {

        static final String FAMILY_MIHOYO = "mihoyo";
        static final String FAMILY_ENDFIELD = "endfield";

        final String family;
        final Object target;
        final Handler handler = new Handler(Looper.getMainLooper());
        volatile int pings;
        volatile boolean cancelled;

        final Runnable pingTask = new Runnable() {
            @Override
            public void run() {
                if (cancelled) {
                    return;
                }
                if (!HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)) {
                    stopBackgroundWindow("功能已关闭");
                    return;
                }
                // 兜底：若前台事件漏回调、但应用其实已经回到前台，就不要再 ping。
                if (Boolean.TRUE.equals(queryAppForeground(family))) {
                    stopBackgroundWindow("保活期间检测到已回到前台");
                    return;
                }
                int maxPings = maxPings();
                if (pings >= maxPings) {
                    return;
                }
                pings++;
                try {
                    if (FAMILY_MIHOYO.equals(family)) {
                        pingMiHoYo();
                    } else {
                        pingEndfield();
                    }
                } catch (Throwable error) {
                    ModuleLog.e(PREFIX + " 保活 ping 失败（" + family + "，第 " + pings + " 次）", error);
                }
                if (pings < maxPings && !cancelled) {
                    handler.postDelayed(this, pingIntervalMs());
                }
            }
        };

        final Runnable expireTask = new Runnable() {
            @Override
            public void run() {
                if (cancelled) {
                    return;
                }
                cancel();
                try {
                    if (!HookUtil.feature(ModuleInfo.KEY_BACKGROUND_KEEPALIVE)) {
                        clearWindowIfCurrent(BackgroundWindow.this);
                        return;
                    }
                    // 兜底：到期时若应用实际已在前台（前台事件漏回调），宁可取消也不要在用户面前结束游戏。
                    if (Boolean.TRUE.equals(queryAppForeground(family))) {
                        ModuleLog.i(PREFIX + " 到期时应用已在前台，取消退出（" + family + "）");
                        clearWindowIfCurrent(BackgroundWindow.this);
                        return;
                    }
                    ModuleLog.i(PREFIX + " 后台已满 " + (BACKGROUND_TIMEOUT_MS / 60000L)
                            + " 分钟无操作，开始正常退出（" + family + "，共 ping " + pings + " 次）");
                    finishGameNormally();
                } catch (Throwable error) {
                    ModuleLog.e(PREFIX + " 到期退出失败（" + family + "）", error);
                } finally {
                    clearWindowIfCurrent(BackgroundWindow.this);
                }
            }
        };

        BackgroundWindow(String family, Object target) {
            this.family = family;
            this.target = target;
        }

        long pingIntervalMs() {
            return FAMILY_MIHOYO.equals(family) ? MIHOYO_PING_INTERVAL_MS : ENDFIELD_PING_INTERVAL_MS;
        }

        int maxPings() {
            return FAMILY_MIHOYO.equals(family) ? MIHOYO_MAX_PINGS : ENDFIELD_MAX_PINGS;
        }

        void start() {
            handler.post(pingTask);
            handler.postDelayed(expireTask, BACKGROUND_TIMEOUT_MS);
        }

        void cancel() {
            cancelled = true;
            handler.removeCallbacks(pingTask);
            handler.removeCallbacks(expireTask);
        }

        void pingMiHoYo() {
            // 即使首帧尚未到达（loading 中切后台）也保持 ping，避免 loading 期间连接被释放。
            XposedHelpers.callMethod(target, "keepAliveForGame");
            ModuleLog.i(PREFIX + " 米哈游保活 ping 第 " + pings + " 次（keepAliveForGame）");
        }

        void pingEndfield() {
            Object sdk = null;
            Class<?> sdkClass = sEndfieldSdkClass;
            if (sdkClass != null) {
                try {
                    sdk = XposedHelpers.callStaticMethod(sdkClass, "getINSTANCE");
                } catch (Throwable ignored) {
                    sdk = null;
                }
            }
            if (sdk != null) {
                XposedHelpers.callMethod(sdk, "keepAliveForGame");
            } else {
                Class<?> wlcgClass = sEndfieldWlcgClass;
                if (wlcgClass == null) {
                    throw new IllegalStateException("HGCloudGameSdk 与 WLCGConfig 均不可用");
                }
                XposedHelpers.callStaticMethod(wlcgClass, "keepAliveForGame");
            }
            ModuleLog.i(PREFIX + " 终末地保活 ping 第 " + pings + " 次（keepAliveForGame）");
        }

        void finishGameNormally() {
            if (FAMILY_MIHOYO.equals(family)) {
                finishMiHoYo();
            } else {
                finishEndfield();
            }
        }

        void finishMiHoYo() {
            Object activity;
            try {
                activity = XposedHelpers.callMethod(target, "getActivity");
            } catch (Throwable error) {
                ModuleLog.w(PREFIX + " 取当前游戏 Activity 失败，无法主动退出");
                return;
            }
            if (!(activity instanceof Activity)) {
                ModuleLog.w(PREFIX + " 当前游戏 Activity 为空，跳过退出");
                return;
            }
            Activity game = (Activity) activity;
            if (game.isFinishing() || game.isDestroyed()) {
                ModuleLog.i(PREFIX + " 游戏 Activity 已结束，无需再退出");
                return;
            }
            // MainActivity.finish() 是 App 的正常退出路径：
            // SdkHolderService.exitGame → keepAlive(true)/keepGameAlive(true) → cloudSdkExitGame
            // → clientCore.stopGame → 服务端释放；同时关闭悬浮窗、退订前后台监听。
            game.finish();
            ModuleLog.i(PREFIX + " 米哈游云游戏已按正常退出流程结束: " + game.getClass().getName());
        }

        void finishEndfield() {
            if (!(target instanceof Activity)) {
                return;
            }
            Activity game = (Activity) target;
            if (game.isFinishing() || game.isDestroyed()) {
                ModuleLog.i(PREFIX + " 终末地游戏 Activity 已结束，无需再退出");
                return;
            }
            // PlayGameActivity.finish() → onDestroy → HGCloudGameSdk.exitGame() 正常释放。
            game.finish();
            ModuleLog.i(PREFIX + " 终末地云游戏已按正常退出流程结束: " + game.getClass().getName());
        }
    }

}
