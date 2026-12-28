package com.dsh.cloudgame.lsp;

import android.content.Context;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 业务 Hook 共用的开关与反射工具（只在目标进程里使用）。
 *
 * 开关约定：总开关（模块级全局）+ 功能开关（按作用域独立）都在回调内判断（{@link #feature(String)}）。
 * 功能开关的 prefs key 形如 {@code featureKey@packageName}：{@code feature(key)} 会按当前目标进程的
 * 包名解析对应的 scoped key；本地没有该 scoped key 时回退旧版全局 key，都没有则默认 false（关闭）。
 * 当前包名由 XposedEntry 在分派任何 Hook 之前通过 {@link #setPackageName(String)} 注入；反射懒解析兜底。
 * Hooks 本身不依赖当前开关状态，改设置后重启目标 App 即可生效。
 *
 * 填充 Hook 时建议：
 *  - 用 {@link #safeRun(String, Runnable)} 包裹每个功能的安装，异常只记日志；
 *  - 回调里先 {@code if (!HookUtil.feature(ModuleInfo.KEY_XXX)) return;} 再改参数/结果；
 *  - 回调内自行 try/catch，绝不把异常抛给目标 App。
 */
final class HookUtil {

    /** 当前目标进程包名（由 XposedEntry 在分派前注入；用于解析 scoped key）。 */
    private static volatile String sPackageName;

    private HookUtil() {
    }

    /**
     * XposedEntry 进入目标进程时调用（必须在任何 Hook 安装/配置读取/回调之前）：
     * 为 {@link #feature(String)} 提供当前进程包名，以读取该作用域独立的开关。
     */
    static void setPackageName(String packageName) {
        if (packageName != null && packageName.length() > 0) {
            sPackageName = packageName;
        }
    }

    /** 当前进程包名；正常情况下由 XposedEntry 注入，异常时反射兜底（仍失败返回 null → 旧全局 key/默认值）。 */
    static String currentPackageName() {
        String name = sPackageName;
        if (name != null && name.length() > 0) {
            return name;
        }
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object value = activityThread.getMethod("currentPackageName").invoke(null);
            if (value instanceof String && ((String) value).length() > 0) {
                sPackageName = (String) value;
                return sPackageName;
            }
            Object application = activityThread.getMethod("currentApplication").invoke(null);
            if (application instanceof Context) {
                String packageName = ((Context) application).getPackageName();
                if (packageName != null && packageName.length() > 0) {
                    sPackageName = packageName;
                    return packageName;
                }
            }
        } catch (Throwable ignored) {
            // 反射不可用时返回 null：feature() 回退旧全局 key/默认值
        }
        return null;
    }

    /** 模块总开关（默认关闭 false，模块级全局）。 */
    static boolean enabled() {
        return TargetPrefs.cached().isEnabled();
    }

    /**
     * 总开关与“当前作用域”的对应功能开关都为开；未写入的 scoped key 默认 false（关闭）。
     * 按当前进程包名解析 featureKey@packageName；该 scoped key 不存在时回退旧版全局 key（迁移兜底）。
     * 现有所有 Hook 都只调用 HookUtil.feature(ModuleInfo.KEY_*)，由此自动获得按作用域独立的效果。
     */
    static boolean feature(String key) {
        ModulePrefs.Snapshot snapshot = TargetPrefs.cached();
        if (!snapshot.isEnabled()) {
            return false;
        }
        String packageName = currentPackageName();
        if (packageName != null && packageName.length() > 0) {
            // 防线：功能不适用于当前作用域 → 直接 false（不退回默认 true / 旧全局 key）。
            // 例：云·终末地已移除 video_enhance_show；即使仍有 Hook 调用 feature()，也得到 false。
            if (!ModuleInfo.isFeatureForScope(key, packageName)) {
                return false;
            }
            return snapshot.getFeatureBoolean(key, packageName, false);
        }
        return snapshot.getBoolean(key, false);
    }

    /** 隔离某个功能的安装异常：失败只记日志，不影响其他功能与目标 App。 */
    static void safeRun(String featureName, Runnable action) {
        try {
            if (action != null) {
                action.run();
            }
        } catch (Throwable error) {
            ModuleLog.e("安装失败: " + featureName + "（已吞掉异常，目标应用继续运行）", error);
        }
    }

    /** 按顺序尝试若干类名，返回第一个存在的类；都不存在返回 null。 */
    static Class<?> findClass(ClassLoader classLoader, String... names) {
        if (classLoader == null || names == null) {
            return null;
        }
        for (String name : names) {
            try {
                return Class.forName(name, false, classLoader);
            } catch (Throwable ignored) {
                // 尝试下一个候选名
            }
        }
        return null;
    }

    /** 沿类继承链查找字段（兼容被混淆后的字段名列表）。 */
    static Field findField(Class<?> type, String... names) {
        if (type == null || names == null) {
            return null;
        }
        Class<?> current = type;
        while (current != null) {
            for (String name : names) {
                try {
                    Field field = current.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {
                    // 继续尝试下一个名字
                } catch (Throwable ignored) {
                    return null;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    /** 读取对象字段值；找不到字段或读取失败返回 null。 */
    static Object getFieldValue(Object target, String... names) {
        if (target == null) {
            return null;
        }
        try {
            Field field = findField(target.getClass(), names);
            return field == null ? null : field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 写入对象字段值；成功返回 true。 */
    static boolean setFieldValue(Object target, Object value, String... names) {
        if (target == null) {
            return false;
        }
        try {
            Field field = findField(target.getClass(), names);
            if (field == null) {
                return false;
            }
            field.set(target, value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 沿类继承链按「方法名 + 参数类型」查找方法；找不到返回 null。 */
    static Method findMethod(Class<?> type, String name, Class<?>... parameterTypes) {
        if (type == null || name == null) {
            return null;
        }
        Class<?> current = type;
        while (current != null) {
            try {
                Method method = current.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // 继续沿父类查找
            } catch (Throwable ignored) {
                return null;
            }
            current = current.getSuperclass();
        }
        return null;
    }

    /** 沿类继承链找出所有指定名字的方法（混淆后常有多重载，由调用方按参数/返回类型筛选）。 */
    static List<Method> findMethods(Class<?> type, String name) {
        List<Method> result = new ArrayList<>();
        if (type == null || name == null) {
            return result;
        }
        Class<?> current = type;
        while (current != null) {
            try {
                for (Method method : current.getDeclaredMethods()) {
                    if (method.getName().equals(name)) {
                        method.setAccessible(true);
                        result.add(method);
                    }
                }
            } catch (Throwable ignored) {
                // 返回已收集的结果
            }
            current = current.getSuperclass();
        }
        return result;
    }

    /** 日志用：对象的运行时类名（null 安全）。 */
    static String nameOf(Object object) {
        return object == null ? "null" : object.getClass().getName();
    }
}
