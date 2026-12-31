package com.dsh.cloudgame.lsp;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** 链接回归包不加载任何云游戏客户端代码，即使框架保留了以前的作用域。 */
public final class LinksEntry implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || !ModuleInfo.MIYOUSHE_PACKAGE.equals(lp.packageName)) return;
        HookUtil.setPackageName(lp.packageName);
        MiyousheHooks.install(lp);
    }
}
