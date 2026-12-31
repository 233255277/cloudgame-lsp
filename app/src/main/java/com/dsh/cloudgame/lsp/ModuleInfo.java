package com.dsh.cloudgame.lsp;

/** 模块的固定标识：包名、作用域、配置文件名与配置 key 常量。 */
public final class ModuleInfo {

    /** 模块自身包名（= applicationId = namespace）。 */
    public static final String MODULE_PACKAGE = "com.dsh.cloudgame.lsp";

    /** 作用域 1：云·原神（米哈游云游戏，由 MiHoYoCloudHooks 处理）。 */
    public static final String MIHOYO_CLOUD_YS_PACKAGE = "com.miHoYo.cloudgames.ys";

    /** 作用域 2：云·星穹铁道（米哈游云游戏，由 MiHoYoCloudHooks 处理）。 */
    public static final String MIHOYO_CLOUD_HKRPG_PACKAGE = "com.miHoYo.cloudgames.hkrpg";

    /** 作用域 3：云·绝区零（米哈游云游戏，由 MiHoYoCloudHooks 处理）。 */
    public static final String MIHOYO_CLOUD_NAP_PACKAGE = "com.miHoYo.cloudgames.Nap";

    /** 作用域 4：云·终末地（鹰角，由 EndfieldHooks 处理）。 */
    public static final String ENDFIELD_PACKAGE = "com.hypergryph.cloud.endfield";

    /** 作用域 5：米游社（由 MiyousheHooks 处理）。 */
    public static final String MIYOUSHE_PACKAGE = "com.mihoyo.hyperion";

    /** 3 个米哈游云游戏包（MiHoYoCloudHooks 的适用包）。 */
    public static final String[] MIHOYO_CLOUD_PACKAGES = {
            MIHOYO_CLOUD_YS_PACKAGE,
            MIHOYO_CLOUD_HKRPG_PACKAGE,
            MIHOYO_CLOUD_NAP_PACKAGE
    };

    /** 4 个云游戏客户端包（云游戏类功能开关的适用包）。 */
    public static final String[] CLOUD_GAME_PACKAGES = {
            MIHOYO_CLOUD_YS_PACKAGE,
            MIHOYO_CLOUD_HKRPG_PACKAGE,
            MIHOYO_CLOUD_NAP_PACKAGE,
            ENDFIELD_PACKAGE
    };

    /** 本模块的全部作用域包（必须与 app/src/legacy/res/values/arrays.xml 的 xposed_scope 一致）。 */
    public static final String[] SCOPE_PACKAGES = {
            MIHOYO_CLOUD_YS_PACKAGE,
            MIHOYO_CLOUD_HKRPG_PACKAGE,
            MIHOYO_CLOUD_NAP_PACKAGE,
            ENDFIELD_PACKAGE,
            MIYOUSHE_PACKAGE
    };

    /** 模块 App 的 SharedPreferences 文件名（Hook 进程用同名读取）。 */
    public static final String PREFS_NAME = "cloudgame_lsp_prefs";

    /** 只读配置 ContentProvider 的 authority（兜底读取用）。 */
    public static final String PREFS_AUTHORITY = "com.dsh.cloudgame.lsp.prefs";

    /** 配置 key：模块总开关（boolean，默认 false = 关闭；用户需在首页开启）。 */
    public static final String KEY_ENABLED = "enabled";

    // ---- 11 个功能开关（全部默认 false = 关闭：用户按需在对应应用页开启；每个独立） ----

    /** 启动时移动网络检测改为仅 Toast（原生为弹窗阻塞）；云游戏客户端 4 包。 */
    public static final String KEY_MOBILE_NETWORK_TOAST = "mobile_network_toast";

    /** 闪电启动：打开云游戏后自动进入；云游戏客户端 4 包。 */
    public static final String KEY_INSTANT_LAUNCH = "instant_launch";

    /** 移除启动时的网络检测，避免网络延迟大时无法使用；云游戏客户端 4 包。 */
    public static final String KEY_REMOVE_NETWORK_CHECK = "remove_network_check";

    /** 移除设备 / 浏览器性能不足、网络状态不佳等提示；云游戏客户端 4 包。 */
    public static final String KEY_REMOVE_PERF_WARNINGS = "remove_perf_warnings";

    /** 移除强制更新（跳过启动 / 进入时的强制更新检查与升级弹窗）；云游戏客户端 4 包。 */
    public static final String KEY_REMOVE_FORCE_UPDATE = "remove_force_update";

    /** 后台保活并 5 分钟无操作断开：切后台不因网络超时断开；云游戏客户端 4 包。 */
    public static final String KEY_BACKGROUND_KEEPALIVE = "background_keepalive";

    /** 移除 5 分钟无操作自动断开（实验性）：拦截云游戏客户端长时间未操作后的自动断开；云游戏客户端 4 包。 */
    public static final String KEY_REMOVE_IDLE_DISCONNECT = "remove_idle_disconnect";

    /** 卡顿时保持画质增强，不自动关闭；云游戏客户端 4 包。 */
    public static final String KEY_VIDEO_ENHANCE_KEEP = "video_enhance_keep";

    /** 强制显示画质增强开关入口；云·原神 / 云·星穹铁道 / 云·绝区零（云·终末地不提供该开关）。 */
    public static final String KEY_VIDEO_ENHANCE_SHOW = "video_enhance_show";

    /** 恢复云·绝区零排队通道选择（开通畅玩卡后仍可选移动端画质 / 其它排队通道）；仅云·绝区零。 */
    public static final String KEY_ZZZ_QUEUE_CHOICE = "zzz_queue_choice";

    /** 允许在米游社内直接打开官方云游戏链接；仅米游社。 */
    public static final String KEY_MIYOUSHE_ALLOW_CLOUD_LINKS = "miyoushe_allow_cloud_links";

    /** 云·原神 / 云·星穹铁道共用的 8 个功能开关 key（顺序与设置页展示顺序一致；云·终末地见 ENDFIELD_FEATURE_KEYS）。 */
    public static final String[] CLOUD_GAME_FEATURE_KEYS = {
            KEY_MOBILE_NETWORK_TOAST,
            KEY_INSTANT_LAUNCH,
            KEY_REMOVE_NETWORK_CHECK,
            KEY_REMOVE_PERF_WARNINGS,
            KEY_REMOVE_FORCE_UPDATE,
            KEY_BACKGROUND_KEEPALIVE,
            KEY_REMOVE_IDLE_DISCONNECT,
            KEY_VIDEO_ENHANCE_KEEP,
            KEY_VIDEO_ENHANCE_SHOW
    };

    /** 仅云·绝区零的功能开关 key（1 个）。 */
    public static final String[] ZZZ_FEATURE_KEYS = {
            KEY_ZZZ_QUEUE_CHOICE
    };

    /** 仅米游社的功能开关 key（1 个）。 */
    public static final String[] MIYOUSHE_FEATURE_KEYS = {
            KEY_MIYOUSHE_ALLOW_CLOUD_LINKS
    };

    /** 云·绝区零的全部适用功能：云游戏共用 8 个 + zzz_queue_choice，共 9 个（顺序与设置页一致）。 */
    public static final String[] NAP_FEATURE_KEYS = {
            KEY_MOBILE_NETWORK_TOAST,
            KEY_INSTANT_LAUNCH,
            KEY_REMOVE_NETWORK_CHECK,
            KEY_REMOVE_PERF_WARNINGS,
            KEY_REMOVE_FORCE_UPDATE,
            KEY_BACKGROUND_KEEPALIVE,
            KEY_REMOVE_IDLE_DISCONNECT,
            KEY_VIDEO_ENHANCE_KEEP,
            KEY_VIDEO_ENHANCE_SHOW,
            KEY_ZZZ_QUEUE_CHOICE
    };

    /**
     * 云·终末地的全部适用功能：云游戏共用开关中去掉 video_enhance_show，共 7 个
     * （按用户确认：终末地不提供“强制显示画质增强开关”行；该功能在终末地视为不适用 / 关闭）。
     */
    public static final String[] ENDFIELD_FEATURE_KEYS = {
            KEY_MOBILE_NETWORK_TOAST,
            KEY_INSTANT_LAUNCH,
            KEY_REMOVE_NETWORK_CHECK,
            KEY_REMOVE_PERF_WARNINGS,
            KEY_REMOVE_FORCE_UPDATE,
            KEY_BACKGROUND_KEEPALIVE,
            KEY_REMOVE_IDLE_DISCONNECT,
            KEY_VIDEO_ENHANCE_KEEP
    };

    /** 不在作用域内的包没有适用开关。 */
    private static final String[] NO_FEATURE_KEYS = new String[0];

    /**
     * 全部 11 个功能开关的 key（功能 ID；设置页按作用域用 {@link #scopedFeatureKey} 拼成 scoped key）。
     * 顺序 = 旧版设置页展示顺序；同时用于旧全局 key 的迁移/清理，旧的 10 个 key 必须保留。
     */
    public static final String[] ALL_FEATURE_KEYS = {
            KEY_MOBILE_NETWORK_TOAST,
            KEY_INSTANT_LAUNCH,
            KEY_REMOVE_NETWORK_CHECK,
            KEY_REMOVE_PERF_WARNINGS,
            KEY_REMOVE_FORCE_UPDATE,
            KEY_BACKGROUND_KEEPALIVE,
            KEY_REMOVE_IDLE_DISCONNECT,
            KEY_VIDEO_ENHANCE_KEEP,
            KEY_VIDEO_ENHANCE_SHOW,
            KEY_ZZZ_QUEUE_CHOICE,
            KEY_MIYOUSHE_ALLOW_CLOUD_LINKS
    };

    private ModuleInfo() {
    }

    /**
     * 某作用域（包名）适用的功能开关 key，顺序 = 设置页展示顺序：
     * 云·原神 / 云·星穹铁道各 9 个；云·绝区零 10 个（多 zzz_queue_choice）；
     * 云·终末地 8 个（不含 video_enhance_show）；米游社 1 个。
     * 5 个作用域合计 37 个 scoped key。
     */
    public static String[] featureKeysForScope(String packageName) {
        if (MIYOUSHE_PACKAGE.equals(packageName)) {
            return MIYOUSHE_FEATURE_KEYS;
        }
        if (MIHOYO_CLOUD_NAP_PACKAGE.equals(packageName)) {
            return NAP_FEATURE_KEYS;
        }
        if (ENDFIELD_PACKAGE.equals(packageName)) {
            return ENDFIELD_FEATURE_KEYS;
        }
        if (MIHOYO_CLOUD_YS_PACKAGE.equals(packageName)
                || MIHOYO_CLOUD_HKRPG_PACKAGE.equals(packageName)) {
            return CLOUD_GAME_FEATURE_KEYS;
        }
        return NO_FEATURE_KEYS;
    }

    /** 是否为已知功能开关 key（11 个功能 ID 之一；不含 enabled 等全局键）。 */
    public static boolean isFeatureKey(String featureKey) {
        if (featureKey == null) {
            return false;
        }
        for (String key : ALL_FEATURE_KEYS) {
            if (key.equals(featureKey)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该功能是否适用于指定作用域。不适用 = 该作用域下视为关闭：
     * 用于 Hook 读取（HookUtil.feature → Snapshot.getFeatureBoolean）与日志读取（Snapshot.getBoolean），
     * 避免“功能已从某应用移除、但仍按旧配置/默认值生效”的隐式开启。
     */
    public static boolean isFeatureForScope(String featureKey, String packageName) {
        if (featureKey == null) {
            return false;
        }
        for (String key : featureKeysForScope(packageName)) {
            if (key.equals(featureKey)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 功能开关按作用域存储的 SharedPreferences key：featureKey + "@" + packageName。
     * 例：mobile_network_toast@com.miHoYo.cloudgames.ys（33 个作用域开关）。
     * 旧版模块级全局 key（featureKey 本身）保留作迁移回退：首次打开设置页时迁移并移除。
     */
    public static String scopedFeatureKey(String featureKey, String packageName) {
        if (featureKey == null) {
            return null;
        }
        if (packageName == null || packageName.length() == 0) {
            return featureKey;
        }
        return featureKey + "@" + packageName;
    }

    /** 当前包名是否属于本模块的作用域（4 个云游戏客户端 + 米游社）。 */
    public static boolean isScopePackage(String packageName) {
        return isCloudGamePackage(packageName) || MIYOUSHE_PACKAGE.equals(packageName);
    }

    /** 是否为 3 个米哈游云游戏包（分派给 MiHoYoCloudHooks）。 */
    public static boolean isMiHoYoCloudPackage(String packageName) {
        return MIHOYO_CLOUD_YS_PACKAGE.equals(packageName)
                || MIHOYO_CLOUD_HKRPG_PACKAGE.equals(packageName)
                || MIHOYO_CLOUD_NAP_PACKAGE.equals(packageName);
    }

    /** 是否为 4 个云游戏客户端包（分派给 MiHoYoCloudHooks / EndfieldHooks）。 */
    public static boolean isCloudGamePackage(String packageName) {
        return isMiHoYoCloudPackage(packageName) || ENDFIELD_PACKAGE.equals(packageName);
    }
}
