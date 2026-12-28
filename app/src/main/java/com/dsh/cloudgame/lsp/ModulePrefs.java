package com.dsh.cloudgame.lsp;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 模块配置读取/写入的公共入口（主源集，模块 App 与 Hook 进程共用常量与快照类型）。
 *
 * 本类不引用任何 Xposed 类，模块 App 进程加载它不会触发 NoClassDefFoundError；
 * 目标进程里读 New XSharedPreferences 的逻辑在 legacy 源集的 {@code TargetPrefs} 里。
 *
 * 配置存放：SharedPreferences 文件 {@link ModuleInfo#PREFS_NAME}。
 *  - 模块 App 写：{@link #ui(Context)}，必须用 MODE_WORLD_READABLE（LSPosed New XSharedPreferences
 *    会接管 checkMode 与 prefs 目录），否则目标进程里的 XSharedPreferences 读不到。
 *  - 功能开关按作用域存储：key = {@link ModuleInfo#scopedFeatureKey(String, String)}（feature@packageName，共 33 个）；
 *    设置页首次打开时调用 {@link #ensureDefaults(Context)} 落盘默认值并迁移旧版全局 key。
 *  - Hook 读：TargetPrefs（XSharedPreferences）优先；读不到时才回退到 {@link #loadViaProvider(Context)}
 *    的只读 ContentProvider（Android 11+ 受包可见性限制，通常不可用，仅作兜底）。
 */
public final class ModulePrefs {

    private ModulePrefs() {
    }

    /** 设置页用的 SharedPreferences；New XSharedPreferences 未启用时退回私有模式（写入仍可用，但 Hook 可能读不到）。 */
    public static SharedPreferences ui(Context context) {
        try {
            //noinspection deprecation
            return context.getSharedPreferences(ModuleInfo.PREFS_NAME, Context.MODE_WORLD_READABLE);
        } catch (SecurityException e) {
            return context.getSharedPreferences(ModuleInfo.PREFS_NAME, Context.MODE_PRIVATE);
        }
    }

    /** 当前进程是否被 LSPosed 的 New XSharedPreferences 接管（MODE_WORLD_READABLE 是否被允许）。 */
    public static boolean supportsWorldReadablePrefs(Context context) {
        try {
            //noinspection deprecation
            context.getSharedPreferences(ModuleInfo.PREFS_NAME, Context.MODE_WORLD_READABLE);
            return true;
        } catch (SecurityException e) {
            return false;
        }
    }

    /**
     * 确保配置已落盘（设置页首次打开时调用，一次性 commit）：
     *  1) 旧版模块级全局功能 key（build9 及以前）迁移为各作用域的 scoped key（已存在的 scoped 值不覆盖）；
     *  2) 补齐总开关 enabled 与 5 个作用域 × 各自适用开关的默认值 false（全部关闭；共 33 个 scoped key）；
     *  3) 清理已不适用的旧 scoped key（如云·终末地的 video_enhance_show）；
     *  4) 迁移完成后移除旧全局功能 key，避免各作用域继续读到旧值。
     *
     * 背景：LSPosed New XSharedPreferences 需要模块 App 侧的 prefs 文件真实存在；用户只启用模块、
     * 未打开过设置页时文件不存在，目标进程只能按默认值处理。首次打开设置页即落盘后即可读到。
     *
     * @return 是否发生了写入
     */
    public static boolean ensureDefaults(Context context) {
        if (context == null) {
            return false;
        }
        SharedPreferences prefs = ui(context);
        Map<String, ?> all = prefs.getAll();
        SharedPreferences.Editor editor = prefs.edit();
        boolean changed = false;
        for (String scope : ModuleInfo.SCOPE_PACKAGES) {
            for (String feature : ModuleInfo.featureKeysForScope(scope)) {
                String scoped = ModuleInfo.scopedFeatureKey(feature, scope);
                if (all.containsKey(scoped)) {
                    continue;
                }
                if (all.containsKey(feature)) {
                    // 旧全局 key 迁移：保留用户之前关掉/打开的值
                    editor.putBoolean(scoped, prefs.getBoolean(feature, false));
                } else {
                    editor.putBoolean(scoped, false);
                }
                changed = true;
            }
        }
        // 清理已不适用于该作用域的旧 scoped key（例如云·终末地不再提供 video_enhance_show）
        for (String scope : ModuleInfo.SCOPE_PACKAGES) {
            for (String feature : ModuleInfo.ALL_FEATURE_KEYS) {
                if (ModuleInfo.isFeatureForScope(feature, scope)) {
                    continue;
                }
                String scoped = ModuleInfo.scopedFeatureKey(feature, scope);
                if (all.containsKey(scoped)) {
                    editor.remove(scoped);
                    changed = true;
                }
            }
        }
        for (String feature : ModuleInfo.ALL_FEATURE_KEYS) {
            if (all.containsKey(feature)) {
                editor.remove(feature);
                changed = true;
            }
        }
        if (!all.containsKey(ModuleInfo.KEY_ENABLED)) {
            editor.putBoolean(ModuleInfo.KEY_ENABLED, false);
            changed = true;
        }
        if (changed) {
            editor.commit();
        }
        return changed;
    }

    /**
     * 目标进程能否看到模块包（Android 11+ 包可见性）。
     * 看不到时无法访问模块的只读 Provider，直接调用 ContentResolver 只会在系统日志刷
     * "Failed to find provider info for com.dsh.cloudgame.lsp.prefs"；Hook 侧据此跳过 Provider 兜底。
     */
    public static boolean isModuleVisibleToTarget(Context context) {
        if (context == null) {
            return false;
        }
        try {
            context.getPackageManager().getPackageInfo(ModuleInfo.MODULE_PACKAGE, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 经模块 App 的只读 ContentProvider 读取配置（模块 App 不在前台/未启动也可用）。
     * 仅作 XSharedPreferences 的兜底；失败返回空快照（调用方用默认值）。
     * Android 11+ 受包可见性限制：目标进程看不到本模块时直接返回空，避免无意义的跨进程查询。
     */
    public static Snapshot loadViaProvider(Context context) {
        if (context == null || !isModuleVisibleToTarget(context)) {
            return Snapshot.EMPTY;
        }
        try {
            Bundle result = context.getContentResolver().call(
                    Uri.parse("content://" + ModuleInfo.PREFS_AUTHORITY),
                    PrefsProvider.METHOD_GET_ALL, null, null);
            if (result == null) {
                return Snapshot.EMPTY;
            }
            Map<String, Object> values = new HashMap<>();
            for (String key : result.keySet()) {
                Object value = result.get(key);
                if (value == null || key == null) {
                    continue;
                }
                if (value instanceof ArrayList) {
                    Set<String> set = new HashSet<>();
                    for (Object item : (ArrayList<?>) value) {
                        set.add(String.valueOf(item));
                    }
                    values.put(key, set);
                } else {
                    values.put(key, value);
                }
            }
            return Snapshot.of(values);
        } catch (Throwable ignored) {
            return Snapshot.EMPTY;
        }
    }

    /** 配置只读快照：一次读出，之后调用方随意 getXxx(key, default)。 */
    public static final class Snapshot {
        public static final Snapshot EMPTY = new Snapshot(Collections.<String, Object>emptyMap(), null);

        private final Map<String, Object> mValues;

        /**
         * 快照绑定的目标进程包名（可为 null = 模块 App 侧/未绑定）。
         * 绑定后 {@link #getBoolean(String, boolean)} 等读取功能 key 时会优先取该作用域的 scoped key，
         * 因此现有 Hook 安装日志里的 prefs.getBoolean(ModuleInfo.KEY_XXX, true) 也能显示当前应用已保存的值；
         * 未写入的功能 key 统一按 false（默认关闭）处理，不会因调用方传 true 而误显示已开启。
         */
        private final String mPackageName;

        private Snapshot(Map<String, Object> values, String packageName) {
            mValues = Collections.unmodifiableMap(new HashMap<>(values));
            mPackageName = packageName;
        }

        public static Snapshot of(Map<String, ?> values) {
            Map<String, Object> copy = new HashMap<>();
            if (values != null) {
                for (Map.Entry<String, ?> entry : values.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        copy.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            return copy.isEmpty() ? EMPTY : new Snapshot(copy, null);
        }

        /** 绑定目标进程包名后的快照（由 TargetPrefs 在目标进程读取配置时调用）。 */
        public Snapshot withPackage(String packageName) {
            if (packageName == null || packageName.length() == 0
                    || packageName.equals(mPackageName)) {
                return this;
            }
            return new Snapshot(mValues, packageName);
        }

        /** 模块总开关，默认关闭（false；用户需在首页手动开启）。 */
        public boolean isEnabled() {
            return getBoolean(ModuleInfo.KEY_ENABLED, false);
        }

        /** 总开关 + 指定功能开关都为开；未写入的功能 key 默认关闭（false）。 */
        public boolean isFeatureEnabled(String key) {
            return isEnabled() && getBoolean(key, false);
        }

        /**
         * 按作用域读取功能开关：优先 scoped key（feature@packageName），
         * 其次回退旧版全局 key（迁移兜底），都没有则用调用方默认值（HookUtil 传 false = 默认关闭）。
         */
        public boolean getFeatureBoolean(String featureKey, String packageName, boolean defaultValue) {
            // 功能不适用于该作用域时一律视为关闭（不写默认 true，也不回退旧全局 key）。
            // 例：云·终末地不提供 video_enhance_show；EndfieldHooks 里的运行时判断会得到 false。
            if (packageName != null && packageName.length() > 0
                    && ModuleInfo.isFeatureKey(featureKey)
                    && !ModuleInfo.isFeatureForScope(featureKey, packageName)) {
                return false;
            }
            String scoped = ModuleInfo.scopedFeatureKey(featureKey, packageName);
            if (scoped != null && mValues.containsKey(scoped)) {
                return toBoolean(mValues.get(scoped), defaultValue);
            }
            if (featureKey != null && mValues.containsKey(featureKey)) {
                return toBoolean(mValues.get(featureKey), defaultValue);
            }
            return defaultValue;
        }

        /**
         * 读取 boolean：若快照已绑定目标进程包名，优先取该作用域的 scoped key（feature@包名），
         * 不存在再回退原 key（旧全局 key / enabled 等全局键）。未绑定时等价于直接读原 key。
         */
        public boolean getBoolean(String key, boolean defaultValue) {
            Object value = lookup(key);
            // 功能开关未写入时统一按关闭（false）解读——即使调用方（如 Hook 安装日志）传了 true。
            if (value == null && ModuleInfo.isFeatureKey(key)) {
                return false;
            }
            return toBoolean(value, defaultValue);
        }

        private Object lookup(String key) {
            if (key != null && mPackageName != null && mPackageName.length() > 0) {
                // 功能不适用于当前作用域 → 读取结果固定为 false（日志里的“已保存值”也如实显示 false）。
                if (ModuleInfo.isFeatureKey(key) && !ModuleInfo.isFeatureForScope(key, mPackageName)) {
                    return Boolean.FALSE;
                }
                String scoped = ModuleInfo.scopedFeatureKey(key, mPackageName);
                if (scoped != null && mValues.containsKey(scoped)) {
                    return mValues.get(scoped);
                }
            }
            return key == null ? null : mValues.get(key);
        }

        private static boolean toBoolean(Object value, boolean defaultValue) {
            if (value instanceof Boolean) {
                return (Boolean) value;
            }
            if (value instanceof Number) {
                return ((Number) value).intValue() != 0;
            }
            if (value instanceof String) {
                return Boolean.parseBoolean((String) value);
            }
            return defaultValue;
        }

        public int getInt(String key, int defaultValue) {
            Object value = mValues.get(key);
            if (value instanceof Number) {
                return ((Number) value).intValue();
            }
            if (value instanceof String) {
                try {
                    return Integer.parseInt((String) value);
                } catch (NumberFormatException ignored) {
                }
            }
            return defaultValue;
        }

        public long getLong(String key, long defaultValue) {
            Object value = mValues.get(key);
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
            if (value instanceof String) {
                try {
                    return Long.parseLong((String) value);
                } catch (NumberFormatException ignored) {
                }
            }
            return defaultValue;
        }

        public float getFloat(String key, float defaultValue) {
            Object value = mValues.get(key);
            if (value instanceof Number) {
                return ((Number) value).floatValue();
            }
            if (value instanceof String) {
                try {
                    return Float.parseFloat((String) value);
                } catch (NumberFormatException ignored) {
                }
            }
            return defaultValue;
        }

        public String getString(String key, String defaultValue) {
            Object value = mValues.get(key);
            return value == null ? defaultValue : String.valueOf(value);
        }

        public Set<String> getStringSet(String key, Set<String> defaultValue) {
            Object value = mValues.get(key);
            if (value instanceof Collection) {
                Set<String> result = new HashSet<>();
                for (Object item : (Collection<?>) value) {
                    result.add(String.valueOf(item));
                }
                return Collections.unmodifiableSet(result);
            }
            return defaultValue;
        }

        public boolean contains(String key) {
            return mValues.containsKey(key);
        }

        public boolean isEmpty() {
            return mValues.isEmpty();
        }

        public Map<String, Object> asMap() {
            return mValues;
        }

        /** 设置页展示用：按 key 排序的 "key = value" 文本。 */
        public String dump() {
            if (mValues.isEmpty()) {
                return "（暂无已保存配置）";
            }
            StringBuilder builder = new StringBuilder();
            for (Map.Entry<String, Object> entry : new TreeMap<>(mValues).entrySet()) {
                builder.append(entry.getKey()).append(" = ").append(entry.getValue()).append('\n');
            }
            return builder.toString().trim();
        }
    }
}
