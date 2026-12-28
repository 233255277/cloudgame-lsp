package com.dsh.cloudgame.lsp;

import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 传统 Xposed API 入口，类名必须与 assets/xposed_init 一致。
 * LSPosed 声明（xposedmodule / xposedminversion=93 / xposedsharedprefs / xposedscope）在
 * legacy 的 AndroidManifest.xml 里。
 *
 * 职责：作用域过滤（4 个云游戏客户端 + 米游社）+ 日志桥接（XposedBridge.log）+ 按包名把安装工作
 * 分派给三个按 App 分组的 Hook 入口：
 *  - MiHoYoCloudHooks：云·原神 / 云·星穹铁道 / 云·绝区零
 *  - EndfieldHooks  ：云·终末地
 *  - MiyousheHooks  ：米游社
 * 其他包直接 return，不安装任何 Hook。
 */
public final class XposedEntry implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpParam) {
        if (lpParam == null || lpParam.packageName == null) {
            return;
        }
        final String packageName = lpParam.packageName;
        // 只处理 5 个作用域包；其他包直接放行，不安装任何 Hook。
        if (!ModuleInfo.isScopePackage(packageName)) {
            return;
        }

        // 必须在任何 Hook 安装 / 配置读取 / 回调之前注入包名：HookUtil.feature() 依赖它解析按作用域存储的开关。
        HookUtil.setPackageName(packageName);
        attachLogSink();
        ModuleLog.i("XposedEntry 已加载: package=" + packageName
                + ", process=" + lpParam.processName
                + ", api=" + XposedBridge.getXposedVersion());

        try {
            if (ModuleInfo.isMiHoYoCloudPackage(packageName)) {
                ModuleLog.i("当前包为米哈游云游戏（" + packageName + "），安装 MiHoYoCloudHooks");
                MiHoYoCloudHooks.install(lpParam);
            } else if (ModuleInfo.ENDFIELD_PACKAGE.equals(packageName)) {
                ModuleLog.i("当前包为云·终末地，安装 EndfieldHooks");
                EndfieldHooks.install(lpParam);
            } else if (ModuleInfo.MIYOUSHE_PACKAGE.equals(packageName)) {
                ModuleLog.i("当前包为米游社，安装 MiyousheHooks");
                MiyousheHooks.install(lpParam);
            } else {
                // isScopePackage 已过滤；这里显式兜底，避免以后新增作用域但漏掉分派分支。
                ModuleLog.w("不在分派表中的作用域包，跳过: " + packageName);
            }
        } catch (Throwable error) {
            // 模块初始化失败不能影响目标应用本身
            ModuleLog.e("模块初始化失败（已吞掉异常，目标应用继续运行）", error);
        }
    }

    /** 把 ModuleLog 接到 XposedBridge.log（LSPosed 日志过滤 tag CGLsp）。 */
    private static void attachLogSink() {
        ModuleLog.attach(new ModuleLog.Sink() {
            @Override
            public void log(int priority, String message, Throwable error) {
                StringBuilder line = new StringBuilder();
                line.append('[').append(ModuleLog.TAG).append("] ").append(message);
                if (error != null) {
                    line.append('\n').append(Log.getStackTraceString(error));
                }
                XposedBridge.log(line.toString());
            }
        });
    }
}
