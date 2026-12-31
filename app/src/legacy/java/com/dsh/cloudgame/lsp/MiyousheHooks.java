package com.dsh.cloudgame.lsp;

import android.content.Context;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** 只防止同一次原生路由同步重入，不创建网页，不接管登录或浏览器回跳。 */
final class MiyousheHooks {
    private static final String ROUTER = "com.mihoyo.hyperion.manager.MihoyoRouter";
    private static final String OWNER = "com.dsh.cloudgame.lsp.miyoushe.routeOwner";
    private static final CloudLinkGuard GUARD = new CloudLinkGuard();

    private MiyousheHooks() {}

    static void install(XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || !ModuleInfo.MIYOUSHE_PACKAGE.equals(lp.packageName)) return;
        TargetPrefs.load();
        HookUtil.safeRun("米游社链接防重入", () -> {
            Class<?> router = HookUtil.findClass(lp.classLoader, ROUTER);
            Method open = HookUtil.findMethod(router, "openNativePage",
                    Context.class, String.class, boolean.class, boolean.class);
            if (open == null || open.getDeclaringClass() != router
                    || open.getReturnType() != boolean.class || Modifier.isAbstract(open.getModifiers())) {
                ModuleLog.w("[米游社] 路由版本不匹配，保留原生导航");
                return;
            }
            XposedBridge.hookMethod(open, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length != 4 || !(param.args[1] instanceof String)) return;
                    String entry = CloudLinkGuard.entry((String) param.args[1]);
                    if (entry == null || !HookUtil.feature(ModuleInfo.KEY_MIYOUSHE_ALLOW_CLOUD_LINKS)) return;
                    if (!GUARD.enter(entry)) {
                        // 只有外层调用执行原方法；内层不能释放外层持有的标记。
                        param.setResult(Boolean.TRUE);
                        return;
                    }
                    try {
                        param.setObjectExtra(OWNER, entry);
                    } catch (Throwable ignored) {
                        GUARD.leave(entry);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    // 原方法抛异常、返回 false 或运行中开关改变时也必须释放。
                    Object entry = param.getObjectExtra(OWNER);
                    if (entry instanceof String) GUARD.leave((String) entry);
                }
            });
            ModuleLog.i("[米游社] 已启用原生路由防重入检查");
        });
    }
}
