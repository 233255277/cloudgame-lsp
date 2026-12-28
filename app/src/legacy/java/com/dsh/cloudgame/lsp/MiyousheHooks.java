package com.dsh.cloudgame.lsp;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.webkit.WebView;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 米游社（com.mihoyo.hyperion）业务 Hook 安装入口（按 App 分组）。
 *
 * 当前实现的功能开关：miyoushe_allow_cloud_links —— 允许在米游社内直接打开官方云游戏链接。
 *
 * 背景与证据（详见 内部研究记录（未随仓库分发））：
 *  - 帖子/正文里的 https 链接点击后，米游社用 {@code com.mihoyo.hyperion.web2.MiHoYoWebActivity}
 *    作为应用内 WebView 容器；其初始化方法 {@code C4()} 会调用 {@code t6()}：
 *      * {@code t6()} 用 {@code Ns.c.a(url)} 判断是否属于米哈游域名（HyperionDomainFilter）；
 *      * 不是米哈游域名时，向 URL 安全检查器派发 {@code game.login.b.a(url)}；
 *      * 检查结果回调 {@code C(url, UrlResultBean.Status)}：DEFAULT 弹「确认访问该链接？」，
 *        ALLOW 正常加载，BLOCK 弹「不支持的链接」；
 *      * 云游戏链接（ys/sr/zzz.mihoyo.com）本身是米哈游域名，会跳过检查；但链接在进入
 *        MiHoYoWebActivity 之前还可能被链接路由/外部浏览器逻辑拦截，因此这里同时做两层放行：
 *        1) 若链接最终仍被送进 MiHoYoWebActivity 的检查流程，强制按 ALLOW 处理；
 *        2) 若链接被送进系统浏览器（ACTION_VIEW Intent），改成用应用内 MiHoYoWebActivity 打开。
 *
 * Hook 点（按当前 2.121.0 的类名/方法名；混淆名变化时用方法签名扫描兜底）：
 *  - Cj.d$a#i(Cj.d, Context, String, boolean, boolean, int, Object)Z（默认参数合成桥）
 *  - Lp.o#F0(Context, String, boolean, boolean)Z（HyperCommonService 实现；接口 Cj.d#F0）
 *  - com.mihoyo.hyperion.manager.MihoyoRouter#openNativePage(Context, String, boolean, boolean)Z
 *  - com.mihoyo.hyperion.utils.RichTextHelper$Companion#clickDefaultImpl（ClickEvent.Link 兜底）
 *  - Os.C0388g0#r（openSystemBrowser JS bridge，避免 H5 弹「即将离开米游社」）
 *  - com.mihoyo.hyperion.web2.MiHoYoWebActivity#t6()Z
 *  - com.mihoyo.hyperion.web2.MiHoYoWebActivity#C(String, UrlResultBean$Status)V
 *  - com.mihoyo.hyperion.web2.MiHoYoWebActivity#shouldOverrideUrlLoading(String)Z
 *  - android.app.Activity#startActivity / startActivityForResult（仅拦截 ACTION_VIEW 的云游戏 URL）
 *  - android.content.ContextWrapper#startActivity（同上，覆盖 Application context 场景）
 *  - com.mihoyo.sora.web.core.sys.CommWebView#init(Context)（云游戏 WebView 创建后）
 *  - com.mihoyo.sora.web.core.CommWebActivity#d5(String)（loadUrl 前）
 *  - android.webkit.WebView#loadUrl / loadDataWithBaseURL（兜底，仅云游戏 URL）
 *
 * 注：帖子正文链接的 Java 链路已确认是
 *   Cj.d$a.i -> Cj.d.F0 -> Lp.o.F0 -> MihoyoRouter.openNativePage；
 * 而 openNativePage 对 http(s) 云游戏链接本来就会走 MiHoYoWebActivity（t6 也按 mihoyo 域名放行），
 * 用户复现也确认 H5 已加载出来，但页面显示「复制该链接至外部浏览器中打开即可游玩网页版《云·原神》」
 * （H5 的 web_open_error_message / copy_link_btn）。因此本类除保证“链接在米游社内打开”外，
 * 还对云游戏 WebView 做 UA 伪装：把米游社追加的 "miHoYoBBS/2.121.0" 以及 WebView 的 "; wv)"、
 * "Version/4.0" 去掉，改成干净移动 Chrome UA；其它 H5 保持原始 UA，避免破坏 JS bridge / 登录态。
 * 若 UA 伪装后 H5 仍拒绝，下一步再考虑 onPageStarted 注入 JS 覆盖 navigator.userAgent/能力探测。
 *
 * 所有回调先判断 {@link HookUtil#feature(String)}，关闭开关时完全退化为原生行为；
 * 回调内自行 try/catch，绝不影响目标应用。
 */
final class MiyousheHooks {

    private static final String TAG = "[米游社]";
    private static final String CLOUD_LINK_KEY = ModuleInfo.KEY_MIYOUSHE_ALLOW_CLOUD_LINKS;

    /** 应用内 WebView 容器 Activity。 */
    private static final String WEB_ACTIVITY = "com.mihoyo.hyperion.web2.MiHoYoWebActivity";
    /** 该 Activity 的 Companion 实例字段（Kotlin companion object 被压成静态字段 U）。 */
    private static final String WEB_ACTIVITY_COMPANION_FIELD = "U";
    /** Companion 上打开 WebView 的方法：c(Context, String)。 */
    private static final String WEB_ACTIVITY_START_METHOD = "c";
    /** 当前 URL 的 getter（定义在父类 CommWebActivity）。 */
    private static final String CURRENT_URL_METHOD = "U4";

    /**
     * 帖子/正文链接的统一入口（classes15 的 Cj.d 接口）：
     * 富文本点击 -> Cj.d$a.i(Cj.d, Context, String, boolean, boolean, int, Object)（默认参数合成桥）
     *           -> Cj.d.F0(Context, String, boolean, boolean)（真实接口方法，abstract）
     *           -> Lp.o.F0(...)（HyperCommonService 实现）-> MihoyoRouter.openNativePage(...)
     * 因此这里同时 hook 桥接方法的 7 参 i 与实际实现 Lp.o.F0；在桥这层命中云游戏 URL 就直接走
     * 应用内 WebView，跳过后续任何“打开/拦截”逻辑。
     */
    private static final String[] LINK_ENTRY_BRIDGE_CLASSES = {
            "Cj.d$a",
            "Cj$d$a"
    };
    /** 真正执行“打开链接”的 F0 方法：优先实现类 Lp.o，其次接口 Cj.d。 */
    private static final String[] LINK_ENTRY_F0_CLASSES = {
            "Lp.o",
            "Cj.d",
            "Cj$d"
    };
    /** 原生 URL 路由入口。 */
    private static final String ROUTER_CLASS = "com.mihoyo.hyperion.manager.MihoyoRouter";
    /** Sora WebView 与容器 Activity（UA 伪装 Hook 用）。 */
    private static final String COMM_WEB_VIEW_CLASS = "com.mihoyo.sora.web.core.sys.CommWebView";
    private static final String COMM_WEB_ACTIVITY_CLASS = "com.mihoyo.sora.web.core.CommWebActivity";
    /** 启动 WebView 的 Intent extra（CommWebActivity.f）。 */
    private static final String WEB_URL_EXTRA = "activity_web_view_url";
    /** 每个被伪装 WebView 的原始 UA（恢复用；WeakHashMap 避免泄漏）。 */
    private static final WeakHashMap<WebView, String> sOriginalUa = new WeakHashMap<WebView, String>();
    /**
     * H5 的 openSystemBrowser JS bridge 处理器（2.121.0 混淆类名 Os.C0388g0）：
     * 会弹「即将离开米游社 / 进入系统浏览器打开网页，是否同步当前登录的米游社账号？」并跳 ACTION_VIEW。
     * 若 H5 以云游戏 URL 调它，直接改走应用内 WebView（不弹窗、不创建 crossToken）。
     */
    private static final String JS_OPEN_BROWSER_HANDLER = "Os.C0388g0";

    /**
     * 官方云游戏入口域名。命中规则：host == 域名 或 host 以 "."+域名 结尾。
     * 米哈游：云·原神 / 云·星穹铁道 / 云·绝区零 / 云游戏总站；鹰角：云·终末地。
     */
    private static final String[] CLOUD_HOSTS = {
            "ys.mihoyo.com",
            "sr.mihoyo.com",
            "zzz.mihoyo.com",
            "mhyy.mihoyo.com",
            "cloud.mihoyo.com",
            "endfield.hypergryph.com",
            "cloud.endfield.hypergryph.com",
            "cloud.hypergryph.com"
    };

    private MiyousheHooks() {
    }

    /** 安装入口：按功能登记占位方法（用 safeRun 隔离）。 */
    static void install(XC_LoadPackage.LoadPackageParam lpParam) {
        final String packageName = lpParam.packageName;
        final ClassLoader classLoader = lpParam.classLoader;

        ModulePrefs.Snapshot prefs = TargetPrefs.load();
        if (prefs.isEmpty()) {
            ModuleLog.i(TAG + "未读到已保存配置，使用默认值（全部开启）");
        }
        ModuleLog.i(TAG + "安装业务 Hook: package=" + packageName
                + ", process=" + lpParam.processName
                + ", master=" + prefs.isEnabled()
                + ", miyousheAllowCloudLinks="
                + prefs.getBoolean(ModuleInfo.KEY_MIYOUSHE_ALLOW_CLOUD_LINKS, true));

        // 即使总开关当前关闭也安装 Hook：回调里会检查总开关并直接放行。
        HookUtil.safeRun("允许米游社打开云游戏链接", new Runnable() {
            @Override
            public void run() {
                installAllowCloudLinks(classLoader);
            }
        });

        ModuleLog.i(TAG + "业务 Hook 安装流程结束: " + packageName);
    }

    /** miyoushe_allow_cloud_links：允许在米游社内直接打开官方云游戏链接。 */
    static void installAllowCloudLinks(final ClassLoader classLoader) {
        if (classLoader == null) {
            ModuleLog.w(TAG + "classLoader 为空，跳过云游戏链接放行 Hook");
            return;
        }
        // 第一层：MiHoYoWebActivity 内部的 URL 检查/加载流程放行。
        HookUtil.safeRun("米游社 WebView URL 检查放行", new Runnable() {
            @Override
            public void run() {
                installWebActivityHooks(classLoader);
            }
        });
        // 第二层：把所有“去系统浏览器打开云游戏链接”的跳转改成应用内 WebView。
        HookUtil.safeRun("米游社外部浏览器跳转改应用内打开", new Runnable() {
            @Override
            public void run() {
                installExternalBrowserRedirect(classLoader);
            }
        });
        // 第三层（主入口）：帖子/正文链接点击 -> Cj.d.a.i / Cj.d.i，云游戏 URL 直接走应用内 WebView。
        HookUtil.safeRun("米游社帖子链接入口放行", new Runnable() {
            @Override
            public void run() {
                installLinkEntryHooks(classLoader);
            }
        });
        // 第四层（兜底）：原生 URL 路由 MihoyoRouter.openNativePage，云游戏 URL 直接走应用内 WebView。
        HookUtil.safeRun("米游社原生 URL 路由放行", new Runnable() {
            @Override
            public void run() {
                installRouterHooks(classLoader);
            }
        });
        // 第五层：云游戏页面 UA 伪装（H5 的 web_open_error_message 兜底：去掉 wv / miHoYoBBS）。
        HookUtil.safeRun("米游社云游戏 WebView UA 伪装", new Runnable() {
            @Override
            public void run() {
                installCloudUaHooks(classLoader);
            }
        });
    }

    // ---------------------------------------------------------------------
    // 第三层：帖子/正文链接入口（Cj.d.a.i 默认参数桥 / Cj.d.i）
    // ---------------------------------------------------------------------

    private static void installLinkEntryHooks(final ClassLoader classLoader) {
        // 1) 统一处理 Cj.d$a.i（默认参数合成桥，7 参）与 Cj.d.i（4 参）。
        //    参数布局可能因 Kotlin 编译方式不同，这里在参数里找 (Context, String) 相邻对，不写死下标。
        XC_MethodHook linkEntryHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                    return;
                }
                try {
                    if (!(param.method instanceof Method)) {
                        return;
                    }
                    Class<?> returnType = ((Method) param.method).getReturnType();
                    if (returnType != void.class && returnType != boolean.class) {
                        return;
                    }
                    if (param.args == null || param.args.length < 2) {
                        return;
                    }
                    Context context = null;
                    String url = null;
                    for (int i = 0; i + 1 < param.args.length; i++) {
                        if (param.args[i] instanceof Context && param.args[i + 1] instanceof String) {
                            context = (Context) param.args[i];
                            url = (String) param.args[i + 1];
                            break;
                        }
                    }
                    if (context == null || !isCloudGameUrl(url)) {
                        return;
                    }
                    if (openInAppWebView(classLoader, context, url)) {
                        ModuleLog.i(TAG + param.method.getName() + " 链接入口拦截 -> 应用内 WebView: " + url);
                        param.setResult(returnType == boolean.class ? Boolean.TRUE : null);
                    }
                } catch (Throwable t) {
                    ModuleLog.e(TAG + "链接入口 hook 异常", t);
                }
            }
        };

        int installed = 0;
        for (String name : LINK_ENTRY_BRIDGE_CLASSES) {
            installed += hookLinkEntryClass(name, classLoader, linkEntryHook, "默认参数桥");
        }
        // F0 是实际“打开链接”的方法（Cj.d 接口 abstract，Lp.o 为实现）；返回 boolean（是否已处理）。
        XC_MethodHook f0Hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                    return;
                }
                try {
                    if (!(param.method instanceof Method)) {
                        return;
                    }
                    if (param.args == null || param.args.length < 2) {
                        return;
                    }
                    if (!(param.args[0] instanceof Context) || !(param.args[1] instanceof String)) {
                        return;
                    }
                    String url = (String) param.args[1];
                    if (!isCloudGameUrl(url)) {
                        return;
                    }
                    if (openInAppWebView(classLoader, (Context) param.args[0], url)) {
                        ModuleLog.i(TAG + param.method.getName() + "(Context,String,...) 拦截 -> 应用内 WebView: " + url);
                        if (((Method) param.method).getReturnType() == boolean.class) {
                            param.setResult(Boolean.TRUE);
                        } else {
                            param.setResult(null);
                        }
                    }
                } catch (Throwable t) {
                    ModuleLog.e(TAG + "F0 hook 异常", t);
                }
            }
        };
        for (String name : LINK_ENTRY_F0_CLASSES) {
            installed += hookF0Class(name, classLoader, f0Hook);
        }
        if (installed == 0) {
            ModuleLog.w(TAG + "未找到 Cj.d$a.i / Lp.o.F0 链接入口（版本变化？），仍保留 WebView 层兜底");
        }

        // 2) 备选：新富文本/评论的点击分发 RichTextHelper$Companion.clickDefaultImpl(Context, ClickEvent, String, String)，
        //    ClickEvent.Link 时会调用 Cj.d.a.i。若 Cj.d 桥接类名变化，这里仍能兜住。
        try {
            Class<?> helperCompanion = XposedHelpers.findClassIfExists(
                    "com.mihoyo.hyperion.utils.RichTextHelper$Companion", classLoader);
            if (helperCompanion != null) {
                XposedBridge.hookAllMethods(helperCompanion, "clickDefaultImpl", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                            return;
                        }
                        try {
                            if (param.args == null || param.args.length < 2) {
                                return;
                            }
                            if (!(param.args[0] instanceof Context)) {
                                return;
                            }
                            Object event = param.args[1];
                            if (event == null || !event.getClass().getName().contains("Link")) {
                                return;
                            }
                            Object value = XposedHelpers.callMethod(event, "getUrl");
                            String url = value instanceof String ? (String) value : null;
                            if (!isCloudGameUrl(url)) {
                                return;
                            }
                            if (openInAppWebView(classLoader, (Context) param.args[0], url)) {
                                ModuleLog.i(TAG + "RichTextHelper.clickDefaultImpl 拦截 -> 应用内 WebView: " + url);
                                param.setResult(null);
                            }
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "RichTextHelper.clickDefaultImpl hook 异常", t);
                        }
                    }
                });
                ModuleLog.i(TAG + "已 hook RichTextHelper$Companion.clickDefaultImpl");
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook RichTextHelper$Companion.clickDefaultImpl 失败", t);
        }

        // 3) H5 的 openSystemBrowser JS bridge（Os.C0388g0.r）：若 H5 要打开的正是云游戏 URL，
        //    不要弹「即将离开米游社」/创建 crossToken/跳系统浏览器，直接走应用内 WebView。
        try {
            Class<?> bridge = XposedHelpers.findClassIfExists(JS_OPEN_BROWSER_HANDLER, classLoader);
            if (bridge != null) {
                XposedBridge.hookAllMethods(bridge, "r", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                            return;
                        }
                        try {
                            if (!(param.method instanceof Method)
                                    || ((Method) param.method).getReturnType() != void.class) {
                                return;
                            }
                            if (param.args == null || param.args.length < 3 || param.args[2] == null) {
                                return;
                            }
                            Object payload = XposedHelpers.callMethod(param.args[2], "getOptPayload");
                            if (payload == null) {
                                return;
                            }
                            Object openUrl = XposedHelpers.callMethod(payload, "getOpen_url");
                            String url = openUrl instanceof String ? (String) openUrl : null;
                            if (!isCloudGameUrl(url)) {
                                return;
                            }
                            Object host = param.args[1];
                            Object activity = host == null ? null : XposedHelpers.callMethod(host, "hostActivity");
                            if (!(activity instanceof Context)) {
                                return;
                            }
                            if (openInAppWebView(classLoader, (Context) activity, url)) {
                                ModuleLog.i(TAG + "openSystemBrowser bridge 拦截 -> 应用内 WebView: " + url);
                                param.setResult(null);
                            }
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "openSystemBrowser bridge hook 异常", t);
                        }
                    }
                });
                ModuleLog.i(TAG + "已 hook openSystemBrowser JS bridge(" + JS_OPEN_BROWSER_HANDLER + ".r)");
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook openSystemBrowser JS bridge 失败", t);
        }
    }

    /** 在指定类上 hook 所有名为 i 的方法；成功返回 1。 */
    private static int hookLinkEntryClass(String className, ClassLoader classLoader,
                                          XC_MethodHook hook, String label) {
        Class<?> type = XposedHelpers.findClassIfExists(className, classLoader);
        if (type == null) {
            return 0;
        }
        try {
            Set<XC_MethodHook.Unhook> unhooks = XposedBridge.hookAllMethods(type, "i", hook);
            if (unhooks == null || unhooks.isEmpty()) {
                ModuleLog.w(TAG + "类 " + className + " 没有名为 i 的方法（" + label + "）");
                return 0;
            }
            ModuleLog.i(TAG + "已 hook 链接入口(" + label + ") " + className + ".i");
            return 1;
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook " + className + ".i 失败", t);
            return 0;
        }
    }

    /** 在指定类上 hook F0（打开链接的真实方法）；成功返回 1。 */
    private static int hookF0Class(String className, ClassLoader classLoader, XC_MethodHook hook) {
        Class<?> type = XposedHelpers.findClassIfExists(className, classLoader);
        if (type == null) {
            return 0;
        }
        try {
            Set<XC_MethodHook.Unhook> unhooks = XposedBridge.hookAllMethods(type, "F0", hook);
            if (unhooks == null || unhooks.isEmpty()) {
                ModuleLog.w(TAG + "类 " + className + " 没有名为 F0 的方法");
                return 0;
            }
            ModuleLog.i(TAG + "已 hook 链接入口 " + className + ".F0");
            return 1;
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook " + className + ".F0 失败", t);
            return 0;
        }
    }

    // ---------------------------------------------------------------------
    // 第五层：云游戏 H5 的 UA 伪装
    // ---------------------------------------------------------------------
    //
    // 背景：米游社 CommWebView 默认 UA 末尾带 "miHoYoBBS/2.121.0"，且 Android WebView 默认 UA
    // 含 "; wv)" 和 "Version/4.0"。云游戏 H5（ys/sr/zzz/mhyy.mihoyo.com、endfield.hypergryph.com）
    // 在米游社 WebView 内会显示「复制该链接至外部浏览器中打开即可游玩网页版…」（web_open_error_message）。
    // 这里仅对云游戏 URL 的 WebView 改成干净移动 Chrome UA（保留登录 cookie 与 JS bridge，不动其它 H5）。
    //
    // 三个时机：
    //  1) CommWebView.init 之后：新建 WebView 且所属 Activity 当前 URL 为云游戏 → 立刻伪装，保证首个请求；
    //  2) CommWebActivity.d5(String)（真正的 loadUrl 入口）之前：按实际 URL 设置/恢复；
    //  3) android.webkit.WebView.loadUrl / loadDataWithBaseURL 之前：兜底（只对云游戏 URL 生效）。

    private static void installCloudUaHooks(final ClassLoader classLoader) {
        // 1) CommWebView.init(Context) 之后
        try {
            Class<?> commWebView = XposedHelpers.findClassIfExists(COMM_WEB_VIEW_CLASS, classLoader);
            if (commWebView != null) {
                XposedHelpers.findAndHookMethod(commWebView, "init", Context.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                            return;
                        }
                        try {
                            if (!(param.thisObject instanceof WebView)) {
                                return;
                            }
                            Context context = param.args != null && param.args.length > 0
                                    && param.args[0] instanceof Context ? (Context) param.args[0] : null;
                            if (context == null) {
                                context = ((WebView) param.thisObject).getContext();
                            }
                            Activity activity = findActivity(context);
                            String url = currentActivityUrl(activity);
                            if (isCloudGameUrl(url)) {
                                applyCloudUa((WebView) param.thisObject, "CommWebView.init");
                            }
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "CommWebView.init UA hook 异常", t);
                        }
                    }
                });
                ModuleLog.i(TAG + "已 hook CommWebView.init（云游戏 UA 伪装时机 1）");
            } else {
                ModuleLog.w(TAG + "未找到 " + COMM_WEB_VIEW_CLASS + "，UA 伪装时机 1 跳过");
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook CommWebView.init 失败", t);
        }

        // 2) CommWebActivity.d5(String) 之前：按实际加载的 URL 设置/恢复 UA
        try {
            Class<?> commWebActivity = XposedHelpers.findClassIfExists(COMM_WEB_ACTIVITY_CLASS, classLoader);
            if (commWebActivity != null) {
                XposedHelpers.findAndHookMethod(commWebActivity, "d5", String.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                            return;
                        }
                        try {
                            String url = param.args != null && param.args.length > 0
                                    && param.args[0] instanceof String ? (String) param.args[0] : null;
                            WebView webView = webViewOfActivity(param.thisObject);
                            if (webView == null) {
                                return;
                            }
                            if (isCloudGameUrl(url)) {
                                applyCloudUa(webView, "CommWebActivity.d5");
                            } else {
                                restoreCloudUa(webView);
                            }
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "CommWebActivity.d5 UA hook 异常", t);
                        }
                    }
                });
                ModuleLog.i(TAG + "已 hook CommWebActivity.d5（云游戏 UA 伪装时机 2）");
            } else {
                ModuleLog.w(TAG + "未找到 " + COMM_WEB_ACTIVITY_CLASS + "，UA 伪装时机 2 跳过");
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook CommWebActivity.d5 失败", t);
        }

        // 3) WebView.loadUrl / loadDataWithBaseURL 之前兜底（只对云游戏 URL 生效）
        try {
            XC_MethodHook loadHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                        return;
                    }
                    try {
                        if (!(param.thisObject instanceof WebView) || param.args == null || param.args.length == 0) {
                            return;
                        }
                        if (param.args[0] instanceof String && isCloudGameUrl((String) param.args[0])) {
                            applyCloudUa((WebView) param.thisObject, "WebView.loadUrl");
                        }
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "WebView.loadUrl UA hook 异常", t);
                    }
                }
            };
            XposedBridge.hookAllMethods(WebView.class, "loadUrl", loadHook);
            XposedBridge.hookAllMethods(WebView.class, "loadDataWithBaseURL", loadHook);
            ModuleLog.i(TAG + "已 hook WebView.loadUrl / loadDataWithBaseURL（云游戏 UA 伪装时机 3）");
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook WebView.loadUrl 失败", t);
        }
    }

    /** 找到 Context 所属 Activity（沿 ContextWrapper 链）。 */
    private static Activity findActivity(Context context) {
        Context current = context;
        while (current != null) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            if (current instanceof ContextWrapper) {
                Context base = ((ContextWrapper) current).getBaseContext();
                if (base == current) {
                    break;
                }
                current = base;
            } else {
                break;
            }
        }
        return null;
    }

    /** 读取 Activity 当前 URL：U4()，兜底读取 Intent extra activity_web_view_url。 */
    private static String currentActivityUrl(Activity activity) {
        if (activity == null) {
            return null;
        }
        try {
            Object value = XposedHelpers.callMethod(activity, CURRENT_URL_METHOD);
            if (value instanceof String && ((String) value).length() > 0) {
                return (String) value;
            }
        } catch (Throwable ignored) {
            // 试 Intent extra
        }
        try {
            Intent intent = activity.getIntent();
            return intent == null ? null : intent.getStringExtra(WEB_URL_EXTRA);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 从 CommWebActivity 取当前 WebView（V4() → WebViewContainer.getWebViewImpl() → getHost()）。 */
    private static WebView webViewOfActivity(Object activity) {
        if (activity == null) {
            return null;
        }
        try {
            Object container = XposedHelpers.callMethod(activity, "V4");
            if (container == null) {
                return null;
            }
            Object impl = XposedHelpers.callMethod(container, "getWebViewImpl");
            if (impl == null) {
                return null;
            }
            Object host = XposedHelpers.callMethod(impl, "getHost");
            return host instanceof WebView ? (WebView) host : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 云游戏页面 UA 伪装：去掉 " miHoYoBBS/..."、"; wv)"、" Version/4.0"，保留设备信息。 */
    private static void applyCloudUa(WebView webView, String reason) {
        if (webView == null) {
            return;
        }
        try {
            String current = webView.getSettings().getUserAgentString();
            if (current == null || current.length() == 0) {
                return;
            }
            String clean = buildCleanChromeUa(current);
            if (clean == null || clean.equals(current)) {
                return;
            }
            synchronized (sOriginalUa) {
                if (!sOriginalUa.containsKey(webView)) {
                    sOriginalUa.put(webView, current);
                }
            }
            webView.getSettings().setUserAgentString(clean);
            ModuleLog.i(TAG + "云游戏 WebView UA 伪装(" + reason + "): " + clean);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "applyCloudUa 失败", t);
        }
    }

    /** 同一 WebView 再次加载非云游戏 URL 时恢复原始 UA。 */
    private static void restoreCloudUa(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            String original;
            synchronized (sOriginalUa) {
                original = sOriginalUa.remove(webView);
            }
            if (original == null || original.length() == 0) {
                return;
            }
            webView.getSettings().setUserAgentString(original);
            ModuleLog.i(TAG + "非云游戏 URL，恢复原始 WebView UA");
        } catch (Throwable t) {
            ModuleLog.e(TAG + "restoreCloudUa 失败", t);
        }
    }

    /** 把米游社 WebView UA 改为干净移动 Chrome UA（只改云游戏页面）。 */
    static String buildCleanChromeUa(String ua) {
        if (ua == null || ua.length() == 0) {
            return null;
        }
        String result = ua;
        int appIndex = result.indexOf("miHoYoBBS");
        if (appIndex >= 0) {
            int start = appIndex;
            if (start > 0 && result.charAt(start - 1) == ' ') {
                start--;
            }
            result = result.substring(0, start);
        }
        result = result.replace("; wv)", ")");
        result = result.replace(" Version/4.0", "");
        result = result.trim();
        return result.length() == 0 ? null : result;
    }

    // ---------------------------------------------------------------------
    // 第四层：MihoyoRouter.openNativePage 兜底
    // ---------------------------------------------------------------------

    private static void installRouterHooks(final ClassLoader classLoader) {
        final Class<?> router = XposedHelpers.findClassIfExists(ROUTER_CLASS, classLoader);
        if (router == null) {
            ModuleLog.w(TAG + "未找到 " + ROUTER_CLASS + "，跳过 URL 路由放行 Hook");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(router, "openNativePage",
                    Context.class, String.class, boolean.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                                return;
                            }
                            try {
                                if (param.args == null || param.args.length < 2) {
                                    return;
                                }
                                if (!(param.args[0] instanceof Context) || !(param.args[1] instanceof String)) {
                                    return;
                                }
                                String url = (String) param.args[1];
                                if (!isCloudGameUrl(url)) {
                                    return;
                                }
                                if (openInAppWebView(classLoader, (Context) param.args[0], url)) {
                                    ModuleLog.i(TAG + "MihoyoRouter.openNativePage 拦截 -> 应用内 WebView: " + url);
                                    param.setResult(Boolean.TRUE);
                                }
                            } catch (Throwable t) {
                                ModuleLog.e(TAG + "openNativePage hook 异常", t);
                            }
                        }
                    });
            ModuleLog.i(TAG + "已 hook MihoyoRouter.openNativePage");
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook MihoyoRouter.openNativePage 失败", t);
        }
    }

    // ---------------------------------------------------------------------
    // 第一层：MiHoYoWebActivity（URL 检查、WebView 加载）
    // ---------------------------------------------------------------------

    private static void installWebActivityHooks(ClassLoader classLoader) {
        final Class<?> webActivity = XposedHelpers.findClassIfExists(WEB_ACTIVITY, classLoader);
        if (webActivity == null) {
            ModuleLog.w(TAG + "未找到 " + WEB_ACTIVITY + "，跳过 WebView 放行 Hook（版本变化？）");
            return;
        }

        // 1) t6()：isMihoyoHost 判断。云游戏链接直接返回 true，跳过 URL 安全检查派发。
        try {
            XposedHelpers.findAndHookMethod(webActivity, "t6", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                        return;
                    }
                    try {
                        String url = currentUrl(param.thisObject);
                        if (isCloudGameUrl(url)) {
                            ModuleLog.i(TAG + "t6: 云游戏链接按米哈游域名处理，跳过 URL 检查: " + url);
                            param.setResult(Boolean.TRUE);
                        }
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "t6 hook 异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook t6 失败", t);
        }

        // 2) C(String, UrlResultBean$Status)：URL 检查结果回调。
        //    DEFAULT（弹确认框）/ BLOCK（“不支持的链接”）都改成 ALLOW，让云游戏链接直接加载。
        try {
            Method callback = findTwoArgStringFirstMethod(webActivity, "C");
            if (callback == null) {
                ModuleLog.w(TAG + "未找到 URL 检查回调 C(String, Status)，跳过");
            } else {
                XposedBridge.hookMethod(callback, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                            return;
                        }
                        try {
                            if (param.args == null || param.args.length < 2) {
                                return;
                            }
                            String url = param.args[0] instanceof String ? (String) param.args[0] : null;
                            if (!isCloudGameUrl(url)) {
                                return;
                            }
                            Object status = param.args[1];
                            Object allow = findEnumConstant(status, "ALLOW");
                            if (allow != null) {
                                if (!allow.equals(status)) {
                                    ModuleLog.i(TAG + "URL 检查结果 " + status + " -> ALLOW（云游戏链接）: " + url);
                                    param.args[1] = allow;
                                }
                                return;
                            }
                            // 找不到 ALLOW 枚举时兜底：跳过原回调（避免弹“不支持的链接”），直接加载页面。
                            ModuleLog.w(TAG + "URL 检查状态不可改写(" + status + ")，直接加载: " + url);
                            XposedHelpers.callMethod(param.thisObject, "o7");
                            param.setResult(null);
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "C hook 异常", t);
                        }
                    }
                });
                ModuleLog.i(TAG + "已 hook URL 检查回调 C(String, Status)");
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook C 失败", t);
        }

        // 3) shouldOverrideUrlLoading(String)：若云游戏 http(s) 链接被决定“不交给 WebView”（返回 true，
        //    通常意味着跳外部/自行处理），改为返回 false，交给应用内 WebView 继续加载。
        try {
            XposedHelpers.findAndHookMethod(webActivity, "shouldOverrideUrlLoading", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                                return;
                            }
                            try {
                                String url = param.args != null && param.args.length > 0
                                        && param.args[0] instanceof String ? (String) param.args[0] : null;
                                if (!isCloudGameUrl(url)) {
                                    return;
                                }
                                Object result = param.getResult();
                                if (Boolean.TRUE.equals(result)) {
                                    ModuleLog.i(TAG + "shouldOverrideUrlLoading 结果 true -> false，放行到应用内 WebView: " + url);
                                    param.setResult(Boolean.FALSE);
                                }
                            } catch (Throwable t) {
                                ModuleLog.e(TAG + "shouldOverrideUrlLoading hook 异常", t);
                            }
                        }
                    });
            ModuleLog.i(TAG + "已 hook MiHoYoWebActivity.t6 / C / shouldOverrideUrlLoading");
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook shouldOverrideUrlLoading 失败", t);
        }
    }

    // ---------------------------------------------------------------------
    // 第二层：外部浏览器跳转改应用内打开
    // ---------------------------------------------------------------------

    private static void installExternalBrowserRedirect(final ClassLoader classLoader) {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!HookUtil.feature(CLOUD_LINK_KEY)) {
                    return;
                }
                try {
                    if (param.args == null || param.args.length == 0 || !(param.args[0] instanceof Intent)) {
                        return;
                    }
                    Intent intent = (Intent) param.args[0];
                    if (!"android.intent.action.VIEW".equals(intent.getAction())) {
                        return;
                    }
                    Uri data = intent.getData();
                    if (data == null) {
                        return;
                    }
                    String url = data.toString();
                    if (!isCloudGameUrl(url)) {
                        return;
                    }
                    if (!(param.thisObject instanceof Context)) {
                        return;
                    }
                    if (openInAppWebView(classLoader, (Context) param.thisObject, url)) {
                        ModuleLog.i(TAG + "外部浏览器跳转已改为应用内 WebView: " + url);
                        param.setResult(null);
                    }
                } catch (Throwable t) {
                    ModuleLog.e(TAG + "外部浏览器跳转 hook 异常", t);
                }
            }
        };
        // Activity 的入口（提交帖子、富文本点击、JS bridge openSystemBrowser 等大多走这里）。
        try {
            XposedBridge.hookAllMethods(Activity.class, "startActivity", hook);
            XposedBridge.hookAllMethods(Activity.class, "startActivityForResult", hook);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook Activity.startActivity 失败", t);
        }
        // Application context 等非 Activity 场景。
        try {
            XposedBridge.hookAllMethods(ContextWrapper.class, "startActivity", hook);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "hook ContextWrapper.startActivity 失败", t);
        }
        ModuleLog.i(TAG + "已 hook 外部浏览器跳转（ACTION_VIEW 云游戏链接 -> 应用内 WebView）");
    }

    /**
     * 用米游社自己的 MiHoYoWebActivity.Companion.c(Context, String) 打开链接。
     * 该方法内部会完成 WebView 页面的初始化（登录 cookie、埋点等），比直接拼 Intent 更贴近原生。
     */
    private static boolean openInAppWebView(ClassLoader classLoader, Context context, String url) {
        try {
            Class<?> webActivity = XposedHelpers.findClassIfExists(WEB_ACTIVITY, classLoader);
            if (webActivity == null) {
                return false;
            }
            Object companion = XposedHelpers.getStaticObjectField(webActivity, WEB_ACTIVITY_COMPANION_FIELD);
            if (companion == null) {
                return false;
            }
            Method start = XposedHelpers.findMethodExactIfExists(
                    companion.getClass(), WEB_ACTIVITY_START_METHOD, Context.class, String.class);
            if (start == null) {
                return false;
            }
            start.setAccessible(true);
            start.invoke(companion, context, url);
            return true;
        } catch (Throwable t) {
            ModuleLog.e(TAG + "openInAppWebView 失败", t);
            return false;
        }
    }

    // ---------------------------------------------------------------------
    // 工具方法
    // ---------------------------------------------------------------------

    /** 取 MiHoYoWebActivity / CommWebActivity 当前 URL（U4()）。 */
    private static String currentUrl(Object activity) {
        if (activity == null) {
            return null;
        }
        try {
            Object value = XposedHelpers.callMethod(activity, CURRENT_URL_METHOD);
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 在类（含父类）里找名字为 name、首参 String、共两个参数的方法（URL 检查回调）。 */
    private static Method findTwoArgStringFirstMethod(Class<?> type, String name) {
        Class<?> current = type;
        while (current != null) {
            try {
                for (Method method : current.getDeclaredMethods()) {
                    Class<?>[] params = method.getParameterTypes();
                    if (name.equals(method.getName())
                            && params.length == 2
                            && params[0] == String.class) {
                        method.setAccessible(true);
                        return method;
                    }
                }
            } catch (Throwable ignored) {
                // 继续沿父类找
            }
            current = current.getSuperclass();
        }
        return null;
    }

    /** 取枚举常量（按名字）；不是枚举或没有该常量返回 null。 */
    private static Object findEnumConstant(Object value, String name) {
        if (value == null || name == null) {
            return null;
        }
        try {
            Class<?> type = value.getClass();
            if (!type.isEnum()) {
                return null;
            }
            Object[] constants = type.getEnumConstants();
            if (constants == null) {
                return null;
            }
            for (Object constant : constants) {
                if (constant instanceof Enum && name.equals(((Enum<?>) constant).name())) {
                    return constant;
                }
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return null;
    }

    /**
     * 是否官方云游戏链接。
     * 覆盖：云·原神 https://ys.mihoyo.com/cloud/（含 ?autobegin=1#/）、
     * 云·星穹铁道 https://sr.mihoyo.com/cloud/、云·绝区零 https://zzz.mihoyo.com/cloud-feat/、
     * 云游戏总站 https://mhyy.mihoyo.com/、云·终末地 https://endfield.hypergryph.com/cloud。
     * 仅处理 http/https；自定义 scheme 不在此处改写（交给系统/原生路由）。
     */
    static boolean isCloudGameUrl(String url) {
        if (url == null || url.length() == 0) {
            return false;
        }
        String trimmed = url.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        String host;
        try {
            Uri uri = Uri.parse(trimmed);
            host = uri.getHost();
        } catch (Throwable t) {
            return false;
        }
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        for (String suffix : CLOUD_HOSTS) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) {
                return true;
            }
        }
        return false;
    }
}
