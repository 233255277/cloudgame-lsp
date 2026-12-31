package com.dsh.cloudgame.lsp;

import android.content.Context;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.Map;

import de.robv.android.xposed.XSharedPreferences;

/**
 * 目标进程（云游戏客户端 / 米游社）里读取模块配置。
 *
 * 读取链路：
 *  1) LSPosed New XSharedPreferences（manifest 已声明 xposedsharedprefs=true、xposedminversion=93；
 *     模块 App 用 MODE_WORLD_READABLE 写配置）。用户首次打开模块设置页时 {@link ModulePrefs#ensureDefaults}
 *     会立即写入 enabled + 33 个 scoped key 并落盘，之后本链路即可读到；
 *  2) 只有 XSharedPreferences 尚不可读（prefs 文件未创建/New XSP 未生效）时才尝试只读 ContentProvider 兜底。
 *     Android 11+ 受包可见性限制，目标进程通常看不到模块包 → 先做可见性检查，看不到就跳过，
 *     不调用 ContentResolver（避免系统日志刷 "Failed to find provider info"）；可见才尝试，失败后退避 30s。
 *
 * 本类只在 legacy 源集编译，模块 App 进程不会加载它（那里没有 Xposed 运行时）。
 * Hook 里优先用 {@link #cached()}；配置刚在设置页改完、需要立刻生效时用 {@link #load()}。
 */
final class TargetPrefs {

    private static final long CACHE_TTL_MS = 2000L;

    /** Provider 兜底失败后的退避时间，避免热点路径反复跨进程查询。 */
    private static final long PROVIDER_RETRY_MS = 30_000L;

    private static volatile ModulePrefs.Snapshot sCached;
    private static volatile long sCachedAt;
    private static volatile boolean sWarnedNotReadable;

    /** 本轮 XSharedPreferences 是否可读（文件存在且可读）；可读但内容为空时不再尝试 Provider。 */
    private static volatile boolean sXspReadable;

    /** Provider 兜底可见性检查结果（每进程只检查一次）。 */
    private static volatile boolean sProviderChecked;
    private static volatile boolean sProviderVisible;
    private static volatile long sProviderRetryAt;
    private static volatile boolean sWarnedProviderUnavailable;

    private TargetPrefs() {
    }

    /** 强制重新读取（每次都 reload XSharedPreferences / 仅在 XSP 不可读时尝试 Provider）。 */
    static ModulePrefs.Snapshot load() {
        final String packageName = HookUtil.currentPackageName();
        ModulePrefs.Snapshot snapshot = readXSharedPreferences();
        if (!snapshot.isEmpty()) {
            snapshot = snapshot.withPackage(packageName);
            cache(snapshot);
            return snapshot;
        }
        // XSharedPreferences 已可读但快照为空：以代码默认值为准，不再查询 Provider（XSP 正常时不重复尝试）。
        if (sXspReadable) {
            ModulePrefs.Snapshot bound = snapshot.withPackage(packageName);
            cache(bound);
            return bound;
        }
        // XSharedPreferences 尚不可读（prefs 文件未创建或 New XSP 未生效）→ 尝试只读 Provider 兜底。
        if (canTryProvider()) {
            ModulePrefs.Snapshot fallback = ModulePrefs.loadViaProvider(currentApplication());
            if (!fallback.isEmpty()) {
                fallback = fallback.withPackage(packageName);
                cache(fallback);
                return fallback;
            }
            // 失败后退避，避免热点路径每 2 秒跨进程查询/刷日志。
            sProviderRetryAt = SystemClock.elapsedRealtime() + PROVIDER_RETRY_MS;
        }
        ModulePrefs.Snapshot bound = snapshot.withPackage(packageName);
        cache(bound);
        return bound;
    }

    /**
     * Provider 兜底门控：
     *  - 目标进程看不到模块包（Android 11+ 包可见性）→ 跳过 ContentResolver 调用，只记一次提示；
     *  - 可见 → 允许尝试，失败后由调用方设置 30s 退避；
     *  - XSharedPreferences 正常时根本不会走到这里。
     */
    private static boolean canTryProvider() {
        Context context = currentApplication();
        if (context == null) {
            // 应用尚未创建，本次不判断也不缓存，等下一次再检查
            return false;
        }
        if (!sProviderChecked) {
            sProviderChecked = true;
            sProviderVisible = ModulePrefs.isModuleVisibleToTarget(context);
            if (!sProviderVisible && !sWarnedProviderUnavailable) {
                sWarnedProviderUnavailable = true;
                ModuleLog.i("Provider 兜底不可用：目标进程看不到模块包（Android 11+ 包可见性），已跳过；"
                        + "以 New XSharedPreferences 为准，请打开一次「云游戏优化模块」设置页创建配置");
            }
        }
        if (!sProviderVisible) {
            return false;
        }
        return SystemClock.elapsedRealtime() >= sProviderRetryAt;
    }

    /** 热点路径用：2 秒内复用上一次快照，避免频繁读文件/跨进程查询。 */
    static ModulePrefs.Snapshot cached() {
        ModulePrefs.Snapshot snapshot = sCached;
        long now = SystemClock.elapsedRealtime();
        if (snapshot != null && now - sCachedAt < CACHE_TTL_MS) {
            return snapshot;
        }
        return load();
    }

    static void invalidate() {
        sCached = null;
        sCachedAt = 0L;
    }

    private static void cache(ModulePrefs.Snapshot snapshot) {
        sCached = snapshot;
        sCachedAt = SystemClock.elapsedRealtime();
    }

    private static ModulePrefs.Snapshot readXSharedPreferences() {
        try {
            XSharedPreferences prefs = new XSharedPreferences(ModuleInfo.MODULE_PACKAGE, ModuleInfo.PREFS_NAME);
            // New XSharedPreferences 的推荐检查：文件不存在/不可读时说明配置尚未落盘（用户还没打开过设置页）
            // 或 New XSharedPreferences 未生效；此时先按默认值处理，并由 Provider 门控决定是否兜底。
            if (prefs.getFile() == null || !prefs.getFile().canRead()) {
                sXspReadable = false;
                if (!sWarnedNotReadable) {
                    sWarnedNotReadable = true;
                    ModuleLog.w("模块配置暂不可读（prefs 文件尚未创建或 New XSharedPreferences 未生效），"
                            + "当前按默认值（全部关闭）；请打开一次「云游戏优化模块」设置页创建配置");
                }
                return ModulePrefs.Snapshot.EMPTY;
            }
            sXspReadable = true;
            prefs.reload();
            Map<String, ?> all = prefs.getAll();
            return ModulePrefs.Snapshot.of(all);
        } catch (Throwable error) {
            // XSharedPreferences 在本进程不可用（非 LSPosed 环境等）时静默失败，交给 Provider 门控兜底
            sXspReadable = false;
            return ModulePrefs.Snapshot.EMPTY;
        }
    }

    private static Context currentApplication() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getMethod("currentApplication");
            Object application = currentApplication.invoke(null);
            return application instanceof Context ? (Context) application : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
