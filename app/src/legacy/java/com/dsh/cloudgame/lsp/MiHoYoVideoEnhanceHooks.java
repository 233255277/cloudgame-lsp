package com.dsh.cloudgame.lsp;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 画质增强（当前 shader 超分）Hook：
 *   - feature 7 (video_enhance_show)：在当前 V2/V3 浮动面板（ys/Nap view.b、hkrpg view.c）底部注入
 *     「画质增强」开关，绕过 FunctionShield / 兼容模式 / 启动任务门的静态限制，调用当前
 *     MihoyoSdkHolder.enableSuperResolution / openSuperResolution → ClientCore shader SR 路径。
 *   - feature 6 (video_enhance_keep)：防御性阻止非用户手动的 openSuperResolution(false) /
 *     setMEnableSuperResolution(false) / enableSuperResolution(false)，并跳过 checkBadPerformance。
 *
 * 重要事实（见 内部研究记录（未随仓库分发） 与 内部研究记录（未随仓库分发））：
 *   - 当前三包没有 WeLink/QNN；CloudConfig.j() 仅老代码用于 WeLink 键组，本模块不改它、不用 WeLink 字段。
 *   - 当前 SR 偏好 key（mihoyo 分支）= "key_super_resolution_mihoyo"（真值表 = SharedPreferences "global"；
 *     不读旧 WeLink 的 "key_super_resolution"）。cloud_comm 作为兼容写的副本。
 *   - CheckCgSuperResolutionTask（Q4.m/C5.m/V4.m）在启动时读 key_super_resolution_compatible + FunctionShield，
 *     会写 SR 偏好 false 并 enableSuperResolution(false)；本模块用自有镜像 + 强制 enableSuperResolution(true) 绕过。
 *   - SdkHolderService.c.j() 在 probe 里是 pipeline==OPENGL||VULKAN，不是 SR 能力；真正能力由 native
 *     ClientCore.isSuperResolutionCapable() 决定。native 不支持的机型即使强开也可能无效，这里只做 Java 层尽力而为。
 *
 * 子模块约定：install(ClassLoader, String packageName)，由 MiHoYoCloudHooks.installExternalHooks 反射调用。
 */
final class MiHoYoVideoEnhanceHooks {

    private static final String TAG = "[VideoEnhance] ";

    /** 自有镜像偏好（不改 app 的 key 语义；同时写 app 原生 key 以保持状态一致）。 */
    private static final String MIRROR_PREFS = "cloudgame_lsp_sr_state";
    private static final String MIRROR_KEY = "enabled";
    /**
     * app 默认 SharedPreferences 文件名（SPUtils.SpName.SP_TABLE_DEFAULT.innerName = "global"）。
     * 证据：Q4.m/C5.m/V4.m 写 SR 偏好用 SPUtils.b(spUtils, null, 1, null)（默认表=global），
     * view.a 读取同样是默认表；cloud_comm 是 key_super_resolution_compatible 所在的表。
     * 为兼容其它版本写法，读时 global 优先、cloud_comm 兜底；写时两处都写。
     */
    private static final String APP_PREFS = "global";
    private static final String APP_PREFS_COMMON = "cloud_comm";
    private static final String KEY_SR_MIHOYO = "key_super_resolution_mihoyo";

    /** 当前捕获到的 MihoyoSdkHolder 实例（MihoyoSdkHolder 构造 / init / onRenderPipelineCreated 时捕获）。 */
    private static volatile Object sSdkHolder;
    private static volatile Context sAppContext;
    private static volatile boolean sSrDesired;
    private static volatile boolean sStateLoaded;

    /** 我们自己调用 openSuperResolution 时置 true（用于区分用户手动关闭 / 原生自动关闭）。 */
    private static volatile boolean sSelfCall;

    /** native 渲染管线是否已创建（onRenderPipelineCreated 已回调）；之后不再调用 enableSuperResolution(true)（应在建管线前）。 */
    private static volatile boolean sPipelineCreated;

    /** applySrState 防重入（observer / onRenderPipelineCreated / 用户切换可能重入）。 */
    private static volatile boolean sInApply;

    /** 最近一次已对 native 下发的 openSuperResolution 状态（null=未知）；用于幂等，避免重复 open 与 observer 循环。 */
    private static volatile Boolean sLastOpenApplied;

    // ---- 可验证诊断（只读记录，不影响流程） ----
    /** 最近一次 ClientCore.setSuperResolution(int) 的入参与 native 返回值（null=本次未调用）。 */
    private static volatile Integer sLastClientCoreArg;
    private static volatile Boolean sLastClientCoreResult;
    /** 最近一次 ClientCore.enableSuperResolutionPipeline(int) 入参（void，无返回）。 */
    private static volatile Integer sLastPipelineEnableArg;
    /** 最近一次 ClientCore.isSuperResolutionCapable() 返回值。 */
    private static volatile Boolean sLastCapable;
    /** 最近一次 probePipeline 的 supportSrFlag（Java 侧 = pipeline==OPENGL||VULKAN）；用于判定“不在 GL/VK 管线”。 */
    private static volatile Boolean sLastPipelineSrFlag;

    /** 已注入 SR 行的宿主（view.b/view.c），避免重复注入。 */
    private static final WeakHashMap<View, Boolean> sInjectedHosts = new WeakHashMap<View, Boolean>();

    /** 当前存活的面板开关（ToggleViewV2 / ToggleView / Switch 的弱引用，用于同步真实原生状态）。 */
    private static final List<WeakReference<View>> sSwitches = new ArrayList<WeakReference<View>>();

    /** 注入行的状态小字（方案 A：只做提示，不阻止开关；弱引用，随面板回收）。 */
    private static final List<WeakReference<TextView>> sStatusViews = new ArrayList<WeakReference<TextView>>();
    private static final String STATUS_TAG = "dsh_video_enhance_status";

    /** 每个面板行的 g0 LiveData 观察者（attach 挂、detach 摘）。 */
    private static final WeakHashMap<View, G0Watch> sG0Watches = new WeakHashMap<View, G0Watch>();

    private static final class G0Watch {
        final Object liveData;
        final Object observer;

        G0Watch(Object liveData, Object observer) {
            this.liveData = liveData;
            this.observer = observer;
        }
    }

    private static final String ROW_TAG = "dsh_video_enhance_row";

    /** 程序化 setChecked 时抑制监听回调。 */
    private static volatile boolean sSuppressSwitchCallback;

    private static final AtomicBoolean sShieldBypassLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sEnableForcedLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sKeepBlockedLogged = new AtomicBoolean(false);
    private static final AtomicBoolean sInjectedLogged = new AtomicBoolean(false);

    private static final int MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT;

    private MiHoYoVideoEnhanceHooks() {
    }

    /** 入口：由 MiHoYoCloudHooks 反射调用（只对米哈游三包）。 */
    static void install(ClassLoader classLoader, String packageName) {
        if (classLoader == null) {
            ModuleLog.w(TAG + "classLoader 为空，跳过: " + packageName);
            return;
        }
        ModuleLog.i(TAG + "安装画质增强 Hooks: package=" + packageName
                + ", show=" + HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)
                + ", keep=" + HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP));
        try {
            installSdkHolderHooks(classLoader);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "installSdkHolderHooks 失败", t);
        }
        try {
            installClientCoreDiagnostics(classLoader);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "installClientCoreDiagnostics 失败", t);
        }
        try {
            installShieldBypass(classLoader);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "installShieldBypass 失败", t);
        }
        try {
            installKeepHooks(classLoader);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "installKeepHooks 失败", t);
        }
        try {
            installUiInjectionHooks(classLoader);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "installUiInjectionHooks 失败", t);
        }
    }

    // =========================================================================
    // MihoyoSdkHolder：捕获实例 + 强制 pipeline 启用 + 状态同步
    // =========================================================================

    private static void installSdkHolderHooks(ClassLoader cl) {
        Class<?> holderClass = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder",
                "com.p043mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder",
                "com.p046mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder",
                "com.p049mihoyo.cloudgame.sdkholder.mihoyo.MihoyoSdkHolder");
        if (holderClass == null) {
            ModuleLog.w(TAG + "未找到 MihoyoSdkHolder，画质增强无法生效");
            return;
        }

        // 1) 捕获实例（构造 / init / onRenderPipelineCreated）
        try {
            XposedBridge.hookAllConstructors(holderClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    captureHolder(param.thisObject);
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook MihoyoSdkHolder 构造失败", t);
        }
        try {
            XposedBridge.hookAllMethods(holderClass, "init", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length != 3) {
                            return;
                        }
                        captureHolder(param.thisObject);
                        if (HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)
                                || HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                            Context ctx = contextFromHolder(param.thisObject);
                            ensureDesiredLoaded(ctx);
                            if (sSrDesired) {
                                forceEnableFlag(param.thisObject, true);
                            }
                        }
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "init after 异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook MihoyoSdkHolder.init 失败", t);
        }

        // 2) enableSuperResolution(boolean)：feature 7/6 时强制 pipeline 启用（绕过启动任务/兼容/Shield 的 false）
        try {
            XposedBridge.hookAllMethods(holderClass, "enableSuperResolution", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)
                                && !HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                            return;
                        }
                        if (param.args != null && param.args.length == 1
                                && Boolean.FALSE.equals(param.args[0])) {
                            param.args[0] = Boolean.TRUE;
                            if (sEnableForcedLogged.compareAndSet(false, true)) {
                                ModuleLog.i(TAG + "enableSuperResolution(false) -> true（feature 7/6 强制启用 shader SR pipeline）");
                            }
                        }
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "enableSuperResolution Hook 异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook enableSuperResolution 失败", t);
        }

        // 3) openSuperResolution(boolean)：feature 6 防御 + 状态反向同步
        try {
            XposedBridge.hookAllMethods(holderClass, "openSuperResolution", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        sLastClientCoreArg = null;
                        sLastClientCoreResult = null;
                        if (param.args == null || param.args.length != 1
                                || !Boolean.FALSE.equals(param.args[0])) {
                            return;
                        }
                        if (sSelfCall) {
                            return; // 用户在我们自己的开关上手动关闭：允许
                        }
                        if (isFromFloatUiCall()) {
                            // 旧 V1 view.a / FloatViewAbove13 等悬浮球 UI 也可能被热更激活；用户手动关必须允许
                            ModuleLog.i(TAG + "feature 6：openSuperResolution(false) 来自悬浮球 UI（视为用户手动关闭，允许）");
                            return;
                        }
                        boolean keep = HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP);
                        if (!keep) {
                            return; // feature 6 关：保持原生行为（允许自动关闭）
                        }
                        ensureDesiredLoaded(contextFromHolder(param.thisObject));
                        if (sSrDesired) {
                            param.args[0] = Boolean.TRUE;
                            forceEnableFlag(param.thisObject, true);
                            if (sKeepBlockedLogged.compareAndSet(false, true)) {
                                ModuleLog.i(TAG + "feature 6：已阻止非用户手动的 openSuperResolution(false)（保持画质增强）");
                            }
                        }
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "openSuperResolution before 异常", t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        captureHolder(param.thisObject);
                        boolean state = true;
                        if (param.args != null && param.args.length == 1 && param.args[0] instanceof Boolean) {
                            state = ((Boolean) param.args[0]).booleanValue();
                        }
                        sLastOpenApplied = Boolean.valueOf(state);
                        if (!sSelfCall) {
                            ensureDesiredLoaded(contextFromHolder(param.thisObject));
                            if (sStateLoaded && state != sSrDesired) {
                                sSrDesired = state;
                                saveState(state);
                                ModuleLog.i(TAG + "原生 openSuperResolution(" + state + ") 变化，已同步期望/镜像状态");
                            }
                        }
                        syncSwitches(state);
                        if (HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)
                                || HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                            logState("开关 openSuperResolution(" + state + ") 后");
                        }
                        refreshEnhanceStatus();
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "openSuperResolution after 异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook openSuperResolution 失败", t);
        }

        // 4) onRenderPipelineCreated()：native 能力不足时它会把 g0 设 false 并 setMEnable(false)；
        //    feature 7/6 且期望开时在 after 里覆盖回 true 并重放 openSuperResolution(true)。
        try {
            XposedBridge.hookAllMethods(holderClass, "onRenderPipelineCreated", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        sPipelineCreated = true;
                        captureHolder(param.thisObject);
                        boolean show = HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW);
                        boolean keep = HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP);
                        if (!show && !keep) {
                            return;
                        }
                        Context ctx = contextFromHolder(param.thisObject);
                        ensureDesiredLoaded(ctx);
                        if (sSrDesired) {
                            forceEnableFlag(param.thisObject, true);
                            ModuleLog.i(TAG + "onRenderPipelineCreated：期望开启 → 强置 mEnableSuperResolution=true / g0=true，并按需重放 openSuperResolution(true)");
                            pushG0(param.thisObject, true);
                            replayOpenForReady();
                        } else {
                            // 期望关闭：保持 pipeline 启用（以后开开关可直接生效），但不强行开 SR
                            forceEnableFlag(param.thisObject, true);
                        }
                        logState("onRenderPipelineCreated 后");
                        refreshEnhanceStatus();
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "onRenderPipelineCreated after 异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook onRenderPipelineCreated 失败", t);
        }

        // 5) 只读诊断：probePipeline 结果（pipeline 是否支持、串流尺寸、GL/VK 旗标、H264）
        try {
            XposedBridge.hookAllMethods(holderClass, "probePipeline", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    // 确保 setInternalConfiguration hook 运行时能通过 holder 取到 context（device_id）
                    captureHolder(param.thisObject);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (r == null) {
                            ModuleLog.i(TAG + "probePipeline -> null");
                            return;
                        }
                        Object srFlag = invokeNoArg(r, "j");
                        if (srFlag instanceof Boolean) {
                            sLastPipelineSrFlag = (Boolean) srFlag;
                        }
                        ModuleLog.i(TAG + "probePipeline -> isSupported=" + invokeNoArg(r, "l")
                                + ", streaming=" + invokeNoArg(r, "i") + "x" + invokeNoArg(r, "h")
                                + ", supportSrFlag(GL/VK)=" + srFlag
                                + ", isH264=" + invokeNoArg(r, "k"));
                        refreshEnhanceStatus();
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "probePipeline 诊断日志异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook probePipeline 失败", t);
        }

        ModuleLog.i(TAG + "MihoyoSdkHolder Hooks 已安装");
    }

    private static void captureHolder(Object holder) {
        if (holder != null) {
            sSdkHolder = holder;
        }
    }

    // =========================================================================
    // ClientCore 可验证诊断（只读：记录参数/返回值；不改流程）
    // =========================================================================

    private static void installClientCoreDiagnostics(ClassLoader cl) {
        Class<?> clientCore = HookUtil.findClass(cl,
                "com.mihoyo.cgsdk.ClientCore",
                "com.p043mihoyo.cgsdk.ClientCore",
                "com.p046mihoyo.cgsdk.ClientCore",
                "com.p049mihoyo.cgsdk.ClientCore");
        if (clientCore == null) {
            ModuleLog.w(TAG + "未找到 ClientCore，ClientCore 返回值诊断未安装");
            return;
        }
        // setSuperResolution(int) 返回 boolean：native 是否接受本次超分开关
        try {
            XposedBridge.hookAllMethods(clientCore, "setSuperResolution", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        int arg = -1;
                        if (param.args != null && param.args.length == 1 && param.args[0] instanceof Integer) {
                            arg = ((Integer) param.args[0]).intValue();
                        }
                        Object result = param.getResult();
                        Boolean ret = result instanceof Boolean ? (Boolean) result : null;
                        sLastClientCoreArg = Integer.valueOf(arg);
                        sLastClientCoreResult = ret;
                        ModuleLog.i(TAG + "ClientCore.setSuperResolution(arg=" + arg + ", on=" + (arg == 1)
                                + ") -> " + result + "（native 返回；true=已接受）");
                        refreshEnhanceStatus();
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "setSuperResolution 诊断日志异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook ClientCore.setSuperResolution 失败", t);
        }
        // enableSuperResolutionPipeline(int) 是 static void：只记录入参
        try {
            XposedBridge.hookAllMethods(clientCore, "enableSuperResolutionPipeline", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        int arg = -1;
                        if (param.args != null && param.args.length == 1 && param.args[0] instanceof Integer) {
                            arg = ((Integer) param.args[0]).intValue();
                        }
                        sLastPipelineEnableArg = Integer.valueOf(arg);
                        ModuleLog.i(TAG + "ClientCore.enableSuperResolutionPipeline(arg=" + arg + ", on=" + (arg == 1)
                                + ") 已调用（void，无返回值；1=建管线时启用 SR）");
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "enableSuperResolutionPipeline 诊断日志异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook ClientCore.enableSuperResolutionPipeline 失败", t);
        }
        // isSuperResolutionCapable() 返回 boolean：设备/native 能力
        try {
            XposedBridge.hookAllMethods(clientCore, "isSuperResolutionCapable", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object result = param.getResult();
                        Boolean ret = result instanceof Boolean ? (Boolean) result : null;
                        sLastCapable = ret;
                        ModuleLog.i(TAG + "ClientCore.isSuperResolutionCapable() -> " + result);
                        refreshEnhanceStatus();
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "isSuperResolutionCapable 诊断日志异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook ClientCore.isSuperResolutionCapable 失败", t);
        }
        // probeVideoPipeline(int,int)：native 选出的 pipeline（SURFACE/OPENGL/VULKAN/NO_PIPELINE）与串流尺寸
        try {
            XposedBridge.hookAllMethods(clientCore, "probeVideoPipeline", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (r == null) {
                            ModuleLog.i(TAG + "ClientCore.probeVideoPipeline -> null");
                            return;
                        }
                        ModuleLog.i(TAG + "ClientCore.probeVideoPipeline(" + (param.args != null && param.args.length > 0 ? param.args[0] : "?")
                                + "x" + (param.args != null && param.args.length > 1 ? param.args[1] : "?")
                                + ") -> isSupported=" + invokeNoArg(r, "isSupported")
                                + ", pipeline=" + invokeNoArg(r, "getPipeline")
                                + ", stream=" + invokeNoArg(r, "getStreamWidth") + "x" + invokeNoArg(r, "getStreamHeight")
                                + ", isH264=" + invokeNoArg(r, "getIsH264"));
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "probeVideoPipeline 诊断日志异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook ClientCore.probeVideoPipeline 失败", t);
        }
        // setABTestConfiguration(String) / setInternalConfiguration(String)：native feature 配置（可能含 feature.render_mode / feature.disable_super_resolution）
        try {
            XposedBridge.hookAllMethods(clientCore, "setABTestConfiguration", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        ModuleLog.i(TAG + "ClientCore.setABTestConfiguration -> " + param.getResult()
                                + ", config=" + truncate(param.args != null && param.args.length > 0 ? String.valueOf(param.args[0]) : "null", 2000));
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "setABTestConfiguration 诊断日志异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook ClientCore.setABTestConfiguration 失败", t);
        }
        try {
            XposedBridge.hookAllMethods(clientCore, "setInternalConfiguration", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        ModuleLog.i(TAG + "ClientCore.setInternalConfiguration -> " + param.getResult()
                                + ", config=" + truncate(param.args != null && param.args.length > 0 ? String.valueOf(param.args[0]) : "null", 2000));
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "setInternalConfiguration 诊断日志异常", t);
                    }
                }
            });
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook ClientCore.setInternalConfiguration 失败", t);
        }
        ModuleLog.i(TAG + "ClientCore 诊断 Hooks 已安装（setSuperResolution/enableSuperResolutionPipeline/isSuperResolutionCapable/probeVideoPipeline/AB 配置）");
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "null";
        }
        // 单行化，避免 logcat 按换行截断（build19 只看到 "schema: android" 首行）
        String oneLine = s.replace("\r", "\\r").replace("\n", "\\n");
        return oneLine.length() <= max ? oneLine : (oneLine.substring(0, max) + "...(len=" + oneLine.length() + ")");
    }

    /** 汇总一条“开关/管线”状态日志，便于用户开/关一次即可判断是否真正下发成功。 */
    private static void logState(String where) {
        try {
            Object holder = sSdkHolder;
            Object mEnable = holder == null ? null : invokeNoArg(holder, "getMEnableSuperResolution");
            Object g0 = null;
            Object liveData = getG0(holder);
            if (liveData != null) {
                g0 = invokeNoArg(liveData, "getValue");
            }
            Boolean capable = null;
            if (holder != null) {
                Object client = readField(holder, "mClientCore");
                if (client != null) {
                    Object r = invokeNoArg(client, "isSuperResolutionCapable");
                    if (r instanceof Boolean) {
                        capable = (Boolean) r;
                    }
                }
            }
            if (capable == null) {
                capable = sLastCapable;
            }
            String ccPart;
            if (sLastClientCoreArg == null) {
                ccPart = "未调用（ClientCore 未收到调用：可能 mClientCore=null 或被热更拦截）";
            } else {
                ccPart = "arg=" + sLastClientCoreArg + " -> " + sLastClientCoreResult;
            }
            ModuleLog.i(TAG + where + " 状态: mEnableSuperResolution=" + mEnable
                    + ", g0=" + g0
                    + ", isSuperResolutionCapable=" + capable
                    + ", probePipelineSupportSrFlag=" + sLastPipelineSrFlag
                    + ", lastPipelineEnableArg=" + sLastPipelineEnableArg
                    + ", ClientCore.setSuperResolution[" + ccPart + "]"
                    + ", desired=" + sSrDesired
                    + ", lastOpen=" + sLastOpenApplied
                    + ", pipelineCreated=" + sPipelineCreated);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "logState 异常", t);
        }
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Method m = HookUtil.findMethod(target.getClass(), name);
            return m == null ? null : m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object readField(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Field f = HookUtil.findField(target.getClass(), name);
            if (f == null) {
                return null;
            }
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // =========================================================================
    // FunctionShield 放行 + 兼容/期望状态
    // =========================================================================

    private static void installShieldBypass(ClassLoader cl) {
        Class<?> cloudConfig = HookUtil.findClass(cl,
                "com.mihoyo.cloudgame.commonlib.config.CloudConfig",
                "com.p043mihoyo.cloudgame.commonlib.config.CloudConfig",
                "com.p046mihoyo.cloudgame.commonlib.config.CloudConfig",
                "com.p049mihoyo.cloudgame.commonlib.config.CloudConfig");
        if (cloudConfig == null) {
            ModuleLog.w(TAG + "未找到 CloudConfig，FunctionShield 放行未安装");
            return;
        }
        try {
            XposedBridge.hookAllMethods(cloudConfig, "h", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)
                                && !HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                            return;
                        }
                        if (param.args == null || param.args.length != 2 || !(param.args[1] instanceof String)) {
                            return;
                        }
                        String key = ((String) param.args[1]).toLowerCase();
                        if (key.contains("super_resolution") || key.contains("video_enhance")) {
                            param.setResult(Boolean.FALSE);
                            if (sShieldBypassLogged.compareAndSet(false, true)) {
                                ModuleLog.i(TAG + "FunctionShield 放行: CloudConfig.h(" + param.args[1] + ") -> false");
                            }
                        }
                    } catch (Throwable t) {
                        ModuleLog.e(TAG + "CloudConfig.h Hook 异常", t);
                    }
                }
            });
            ModuleLog.i(TAG + "已 Hook CloudConfig.h（super_resolution 功能屏蔽放行）");
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook CloudConfig.h 失败", t);
        }
    }

    // =========================================================================
    // feature 6：防御性保持画质增强
    // =========================================================================

    private static void installKeepHooks(ClassLoader cl) {
        Class<?> baseHolder = HookUtil.findClass(cl,
                "com.mihoyo.gamecloud.playcenter.third.BaseSdkHolder",
                "com.p043mihoyo.gamecloud.playcenter.third.BaseSdkHolder",
                "com.p046mihoyo.gamecloud.playcenter.third.BaseSdkHolder",
                "com.p049mihoyo.gamecloud.playcenter.third.BaseSdkHolder");
        if (baseHolder == null) {
            ModuleLog.w(TAG + "未找到 BaseSdkHolder，feature 6 部分防线未安装");
            return;
        }

        // 6.1 setMEnableSuperResolution(false)：期望开时阻止
        try {
            for (Method method : HookUtil.findMethods(baseHolder, "setMEnableSuperResolution")) {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (!(HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)
                                    || HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW))) {
                                return;
                            }
                            if (param.args != null && param.args.length == 1
                                    && Boolean.FALSE.equals(param.args[0]) && sStateLoaded && sSrDesired) {
                                param.args[0] = Boolean.TRUE;
                            }
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "setMEnableSuperResolution Hook 异常", t);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook setMEnableSuperResolution 失败", t);
        }

        // 6.2 checkBadPerformance：当前 base 只投递提示；feature 6 开时跳过（无害防线，防未来/热更变成触发点）
        try {
            for (Method method : HookUtil.findMethods(baseHolder, "checkBadPerformance")) {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_KEEP)) {
                                param.setResult(null);
                            }
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "checkBadPerformance Hook 异常", t);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "Hook checkBadPerformance 失败", t);
        }
        ModuleLog.i(TAG + "feature 6 防御 Hook 已安装（openSuperResolution/setMEnable/enable/checkBadPerformance）");
    }

    // =========================================================================
    // feature 7：V2/V3 浮动面板注入 SR 开关
    // =========================================================================

    private static void installUiInjectionHooks(ClassLoader cl) {
        String[] classes = {"b", "c"}; // ys/Nap V2=view.b；hkrpg V3=view.c；两包都同时存在
        for (String simple : classes) {
            Class<?> viewClass = HookUtil.findClass(cl,
                    "com.mihoyo.gamecloud.playcenter.view." + simple,
                    "com.p043mihoyo.gamecloud.playcenter.view." + simple,
                    "com.p046mihoyo.gamecloud.playcenter.view." + simple,
                    "com.p049mihoyo.gamecloud.playcenter.view." + simple);
            if (viewClass == null) {
                ModuleLog.w(TAG + "未找到浮动面板类 view." + simple);
                continue;
            }
            try {
                final boolean isV3 = "c".equals(simple);
                XposedBridge.hookAllConstructors(viewClass, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)) {
                                return;
                            }
                            if (param.thisObject instanceof View) {
                                injectSrRow((View) param.thisObject, isV3);
                            }
                        } catch (Throwable t) {
                            ModuleLog.e(TAG + "面板构造后注入异常", t);
                        }
                    }
                });
                ModuleLog.i(TAG + "已 Hook 浮动面板 view." + simple + " 构造（注入 SR 开关）");
            } catch (Throwable t) {
                ModuleLog.e(TAG + "Hook view." + simple + " 构造失败", t);
            }
        }
    }

    private static void injectSrRow(View host, boolean v3) {
        if (host == null || !HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)) {
            return;
        }
        try {
            final Context ctx = host.getContext();
            if (ctx == null) {
                return;
            }
            sAppContext = ctx.getApplicationContext();
            ensureDesiredLoaded(ctx);
            if (host.findViewWithTag(ROW_TAG) != null) {
                return;
            }
            synchronized (sInjectedHosts) {
                if (sInjectedHosts.containsKey(host)) {
                    return;
                }
                sInjectedHosts.put(host, Boolean.TRUE);
            }

            int scrollId = resolveId(ctx, "innerScrollView");
            View scroll = scrollId != 0 ? host.findViewById(scrollId) : null;
            if (!(scroll instanceof ViewGroup)) {
                ModuleLog.w(TAG + "面板内未找到 innerScrollView（id=" + scrollId + "），跳过 SR 开关注入");
                return;
            }
            ViewGroup scrollGroup = (ViewGroup) scroll;
            if (scrollGroup.getChildCount() != 1) {
                ModuleLog.w(TAG + "innerScrollView 子节点数=" + scrollGroup.getChildCount() + "，跳过 SR 开关注入");
                return;
            }
            View content = scrollGroup.getChildAt(0);
            int left = 0;
            int right = 0;
            ViewGroup.LayoutParams oldLp = content.getLayoutParams();
            if (oldLp instanceof ViewGroup.MarginLayoutParams) {
                left = ((ViewGroup.MarginLayoutParams) oldLp).leftMargin;
                right = ((ViewGroup.MarginLayoutParams) oldLp).rightMargin;
            }

            // 注入行模板：从当前版本布局 inflate 一次，取原生 cl_net_state 行（自带背景/字号/间距/对应 Switch 类型）
            String layoutName = v3 ? "float_click_layout_v3" : "float_click_layout_v2";
            int layoutId = resolveResource(ctx, layoutName, "layout");
            if (layoutId == 0) {
                layoutName = v3 ? "float_click_layout_v2" : "float_click_layout_v3";
                layoutId = resolveResource(ctx, layoutName, "layout");
            }
            if (layoutId == 0) {
                ModuleLog.w(TAG + "未找到浮动面板布局资源（v2/v3），跳过 SR 开关注入");
                return;
            }
            View inflated = LayoutInflater.from(ctx).inflate(layoutId, null);
            int rowId = resolveId(ctx, "cl_net_state");
            View template = rowId != 0 ? inflated.findViewById(rowId) : null;
            int swId = resolveId(ctx, "sw_net_state");
            View sw = (template != null && swId != 0) ? template.findViewById(swId) : null;
            int tipId = resolveId(ctx, "tvNetStateTip");
            TextView tip = (template != null && tipId != 0) ? (TextView) template.findViewById(tipId) : null;
            if (template == null || sw == null) {
                ModuleLog.w(TAG + "模板布局 " + layoutName + " 内未找到 cl_net_state/sw_net_state，跳过 SR 开关注入");
                return;
            }
            ViewParent templateParent = template.getParent();
            if (templateParent instanceof ViewGroup) {
                ((ViewGroup) templateParent).removeView(template);
            }
            template.setTag(ROW_TAG);
            if (tip != null) {
                // 注意：cg_label_video_enhance 的资源原始值就是 key "label_video_enhance"（真译文由 multiLanguage 运行时替换），
                // 直接 getString 会显示 "label_video_enhance"；这里写死中文「画质增强」，并在 attach 后再覆盖一次，
                // 防止模板行的 multiText 在 attach 时把文案改回「网络状态」或 key。
                final TextView titleView = tip;
                titleView.setText("画质增强");
                titleView.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            titleView.setText("画质增强");
                        } catch (Throwable ignored) {
                            // ignore
                        }
                    }
                });
            }
            bindToggleListener(sw);

            scrollGroup.removeAllViews();
            LinearLayout wrapper = new LinearLayout(ctx);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams contentLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            contentLp.leftMargin = left;
            contentLp.rightMargin = right;
            wrapper.addView(content, contentLp);

            int hMargin = dp(ctx, v3 ? 15 : 16);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            rowLp.leftMargin = left > 0 ? left : hMargin;
            rowLp.rightMargin = right > 0 ? right : hMargin;
            rowLp.topMargin = dp(ctx, 10);
            rowLp.bottomMargin = dp(ctx, 6);
            wrapper.addView(template, rowLp);

            // 方案 A：状态小字（放在开关行下方，不修改模板 cl_net_state 的 ConstraintLayout 约束/TextView 属性；
            // 模块无 constraintlayout 编译依赖，V2 标题还是 0dp+maxLines=1+autoSize，直接塞副标题风险高）
            TextView status = new TextView(ctx);
            status.setTag(STATUS_TAG);
            status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            status.setTextColor(tip != null ? tip.getCurrentTextColor()
                    : getColor(ctx, "text_floatball_quality_title", 0xFF333333));
            status.setAlpha(0.8f);
            status.setText(computeEnhanceStatusText());
            LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            int baseMargin = left > 0 ? left : hMargin;
            int textIndent = dp(ctx, v3 ? 15 : 16);
            statusLp.leftMargin = baseMargin + textIndent;
            statusLp.rightMargin = (right > 0 ? right : hMargin) + textIndent;
            statusLp.topMargin = 0;
            statusLp.bottomMargin = dp(ctx, 8);
            wrapper.addView(status, statusLp);
            synchronized (sStatusViews) {
                sStatusViews.add(new WeakReference<TextView>(status));
            }
            scrollGroup.addView(wrapper, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

            synchronized (sSwitches) {
                sSwitches.add(new WeakReference<View>(sw));
            }
            setToggleChecked(sw, sSrDesired);

            // 当前 V2/V3 没有任何地方应用 pref：若 g0 已可用且期望开，立即重放 openSuperResolution(true)
            if (sSrDesired && isG0True()) {
                ModuleLog.i(TAG + "注入时 g0()==true 且期望开 → 立即重放 openSuperResolution(true)");
                applySrState(true, false);
            }
            // g0 变 true 后重放（attach 挂观察、detach 摘）
            template.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    ensureG0Watch(v);
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    removeG0Watch(v);
                }
            });
            if (template.isAttachedToWindow()) {
                ensureG0Watch(template);
            }
            refreshEnhanceStatus();
            ModuleLog.i(TAG + "已向浮动面板(" + (v3 ? "V3" : "V2") + ")注入画质增强开关（初始=" + sSrDesired
                    + "，g0=" + isG0True() + "，switch=" + sw.getClass().getSimpleName() + "）");
        } catch (Throwable t) {
            ModuleLog.e(TAG + "注入画质增强开关失败", t);
        }
    }

    /** 方案 A：状态小字文案（只做提示，不改变开关/pref 语义，也不阻止切换）。 */
    private static String computeEnhanceStatusText() {
        try {
            Boolean capable = sLastCapable;
            Boolean srFlag = sLastPipelineSrFlag;
            if ((capable != null && !capable.booleanValue())
                    || (srFlag != null && !srFlag.booleanValue())) {
                return "当前设备/管线不支持，开启可能无效果";
            }
            if (!sStateLoaded) {
                return "检测中…";
            }
            if (!sSrDesired) {
                return "已关闭";
            }
            if (capable == null || srFlag == null) {
                return "检测中…";
            }
            if (sLastClientCoreArg != null && sLastClientCoreArg.intValue() == 1 && sLastClientCoreResult != null) {
                return sLastClientCoreResult.booleanValue() ? "已开启（更锐利）" : "native 拒绝";
            }
            return "检测中…";
        } catch (Throwable t) {
            return "检测中…";
        }
    }

    /** 方案 A：刷新所有注入行的状态小字（弱引用，已回收的自动清理；主线程 post）。 */
    private static void refreshEnhanceStatus() {
        try {
            final String text = computeEnhanceStatusText();
            synchronized (sStatusViews) {
                Iterator<WeakReference<TextView>> it = sStatusViews.iterator();
                while (it.hasNext()) {
                    final TextView v = it.next().get();
                    if (v == null) {
                        it.remove();
                        continue;
                    }
                    try {
                        v.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    v.setText(text);
                                } catch (Throwable ignored) {
                                    // ignore
                                }
                            }
                        });
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "刷新画质增强状态失败", t);
        }
    }

    /** 给原生开关绑定监听：V2 ToggleViewV2 的 `b.a(view, old, new)`；V3 ToggleView 的 `p.invoke(view, new)`。 */
    private static void bindToggleListener(final View sw) {
        try {
            Method setter = null;
            for (Method m : sw.getClass().getMethods()) {
                if ("setOnCheckedChangeListener".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    setter = m;
                    break;
                }
            }
            if (setter == null) {
                ModuleLog.w(TAG + "开关 " + sw.getClass().getName() + " 没有 setOnCheckedChangeListener，无法绑定");
                return;
            }
            Class<?> iface = setter.getParameterTypes()[0];
            Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            try {
                                String name = method.getName();
                                if ("toString".equals(name)) {
                                    return "CGLspSrToggleListener";
                                }
                                if ("hashCode".equals(name)) {
                                    return Integer.valueOf(System.identityHashCode(proxy));
                                }
                                if ("equals".equals(name)) {
                                    return Boolean.valueOf(args != null && args.length > 0 && proxy == args[0]);
                                }
                                if ("invoke".equals(name) || "a".equals(name)) {
                                    Boolean state = lastBoolean(args);
                                    if (state != null) {
                                        onUserToggle(state.booleanValue());
                                    }
                                    return defaultValue(method.getReturnType());
                                }
                                return defaultValue(method.getReturnType());
                            } catch (Throwable t) {
                                ModuleLog.e(TAG + "开关监听回调异常", t);
                                return defaultValue(method.getReturnType());
                            }
                        }
                    });
            setter.invoke(sw, proxy);
            ModuleLog.i(TAG + "已绑定画质增强开关监听: " + sw.getClass().getName() + " / " + iface.getName());
        } catch (Throwable t) {
            ModuleLog.e(TAG + "绑定画质增强开关监听失败", t);
        }
    }

    private static Boolean lastBoolean(Object[] args) {
        if (args != null) {
            for (int i = args.length - 1; i >= 0; i--) {
                if (args[i] instanceof Boolean) {
                    return (Boolean) args[i];
                }
            }
        }
        return null;
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return Integer.valueOf(0);
        }
        if (type == long.class) {
            return Long.valueOf(0L);
        }
        return null;
    }

    /** 设置原生开关状态（不触发监听）：V2 ToggleViewV2.j(checked,false,false)；V3 ToggleView.setChecked。 */
    private static void setToggleChecked(View sw, boolean checked) {
        if (sw == null) {
            return;
        }
        try {
            if (sw.getClass().getName().endsWith("ToggleViewV2")) {
                Method j = HookUtil.findMethod(sw.getClass(), "j", boolean.class, boolean.class, boolean.class);
                if (j != null) {
                    j.invoke(sw, Boolean.valueOf(checked), Boolean.FALSE, Boolean.FALSE);
                    return;
                }
            }
            Method setChecked = HookUtil.findMethod(sw.getClass(), "setChecked", boolean.class);
            if (setChecked != null) {
                setChecked.invoke(sw, Boolean.valueOf(checked));
                return;
            }
            if (sw instanceof CompoundButton) {
                ((CompoundButton) sw).setChecked(checked);
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "设置开关状态失败", t);
        }
    }

    private static void syncSwitches(boolean state) {
        synchronized (sSwitches) {
            Iterator<WeakReference<View>> it = sSwitches.iterator();
            while (it.hasNext()) {
                View sw = it.next().get();
                if (sw == null) {
                    it.remove();
                    continue;
                }
                setToggleChecked(sw, state);
            }
        }
    }

    private static void onUserToggle(boolean enabled) {
        try {
            if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW)) {
                syncSwitches(sSrDesired);
                return;
            }
            sSrDesired = enabled;
            saveState(enabled);
            applySrState(enabled, true);
            refreshEnhanceStatus();
        } catch (Throwable t) {
            ModuleLog.e(TAG + "用户切换画质增强失败", t);
        }
    }

    /** 调用栈是否来自悬浮球 UI（旧 V1 view.a / FloatViewAbove13 / 新 V2/V3 面板）——用户手动操作，feature 6 不应拦截。 */
    private static boolean isFromFloatUiCall() {
        try {
            for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
                String cn = e.getClassName();
                if (cn == null) {
                    continue;
                }
                if (cn.startsWith("com.mihoyo.gamecloud.playcenter.view.")
                        || cn.startsWith("com.p043mihoyo.gamecloud.playcenter.view.")
                        || cn.startsWith("com.p046mihoyo.gamecloud.playcenter.view.")
                        || cn.startsWith("com.p049mihoyo.gamecloud.playcenter.view.")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 判不出来时返回 false（不视为用户手动，保持画质增强）
        }
        return false;
    }

    /** 取 MainViewModel.g0()（能力/管线可用 LiveData；不是开关状态）。 */
    private static Object getG0(Object holder) {
        if (holder == null) {
            return null;
        }
        try {
            Method getVm = HookUtil.findMethod(holder.getClass(), "getMMainViewModel");
            if (getVm == null) {
                return null;
            }
            Object vm = getVm.invoke(holder);
            if (vm == null) {
                return null;
            }
            Method g0 = HookUtil.findMethod(vm.getClass(), "g0");
            return g0 == null ? null : g0.invoke(vm);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isG0True() {
        try {
            Object live = getG0(sSdkHolder);
            if (live == null) {
                return false;
            }
            Method getValue = HookUtil.findMethod(live.getClass(), "getValue");
            if (getValue == null) {
                return false;
            }
            return Boolean.TRUE.equals(getValue.invoke(live));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** g0() 变 true 后重放 openSuperResolution(true)（attach 时挂 observeForever，detach 时摘）。 */
    private static void ensureG0Watch(final View anchor) {
        if (anchor == null) {
            return;
        }
        Object holder = sSdkHolder;
        Object live = getG0(holder);
        if (live == null) {
            return;
        }
        synchronized (sG0Watches) {
            if (sG0Watches.containsKey(anchor)) {
                return;
            }
        }
        try {
            Method observe = null;
            for (Method m : live.getClass().getMethods()) {
                if ("observeForever".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    observe = m;
                    break;
                }
            }
            if (observe == null) {
                return;
            }
            Class<?> iface = observe.getParameterTypes()[0];
            Object observer = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            try {
                                if ("onChanged".equals(method.getName()) && args != null && args.length == 1
                                        && Boolean.TRUE.equals(args[0])) {
                                    if (HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW) && sSrDesired
                                            && !sInApply && !sSelfCall) {
                                        ModuleLog.i(TAG + "g0() 变为 true 且期望开 → 重放 openSuperResolution(true)（仅一次，不 pushG0）");
                                        replayOpenForReady();
                                    }
                                }
                            } catch (Throwable t) {
                                ModuleLog.e(TAG + "g0 观察回调异常", t);
                            }
                            return defaultValue(method.getReturnType());
                        }
                    });
            observe.invoke(live, observer);
            synchronized (sG0Watches) {
                sG0Watches.put(anchor, new G0Watch(live, observer));
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "监听 g0 失败", t);
        }
    }

    private static void removeG0Watch(View anchor) {
        if (anchor == null) {
            return;
        }
        G0Watch watch;
        synchronized (sG0Watches) {
            watch = sG0Watches.remove(anchor);
        }
        if (watch == null) {
            return;
        }
        try {
            for (Method m : watch.liveData.getClass().getMethods()) {
                if ("removeObserver".equals(m.getName()) && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0].isInstance(watch.observer)) {
                    m.invoke(watch.liveData, watch.observer);
                    break;
                }
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "取消 g0 监听失败", t);
        }
    }

    /** 应用期望状态到当前 shader SR：enable 时确保 pipeline 启用 / mEnable / g0 并 open；关闭时 open(false)。 */
    private static void applySrState(boolean enabled, boolean fromUser) {
        if (sInApply) {
            ModuleLog.i(TAG + "applySrState 重入，跳过（enabled=" + enabled + "）");
            return;
        }
        Object holder = sSdkHolder;
        if (holder == null) {
            ModuleLog.w(TAG + "MihoyoSdkHolder 尚未创建，画质增强状态已保存，将在 onRenderPipelineCreated/下次打开时重放（enabled=" + enabled + "）");
            refreshEnhanceStatus();
            return;
        }
        boolean prev = sSelfCall;
        sInApply = true;
        sSelfCall = true;
        try {
            if (enabled) {
                forceEnableFlag(holder, true);
                if (!sPipelineCreated) {
                    // 必须在 native 管线创建前调用；启动任务 CheckCgSuperResolutionTask 已调用过 enableSuperResolution，
                    // 我们的 hook 已强制 true；管线创建后不再重复调用，只做 open + 状态同步。
                    callEnable(holder, true);
                }
                pushG0(holder, true);
            }
            boolean ok = callOpen(holder, enabled);
            if (enabled) {
                forceEnableFlag(holder, true);
            }
            ModuleLog.i(TAG + (fromUser ? "用户切换" : "自动应用") + " openSuperResolution(" + enabled + ") -> "
                    + (ok ? "已调用/已是目标状态" : "调用失败/方法不存在") + ", sSrDesired=" + sSrDesired);
        } catch (Throwable t) {
            ModuleLog.e(TAG + "applySrState 异常", t);
        } finally {
            sInApply = false;
            sSelfCall = prev;
        }
    }

    /**
     * g0 就绪后的轻量重放：只调用一次 openSuperResolution(true)，不再 pushG0/forceEnable/走 apply 全流程，
     * 避免 observer → pushG0 → observer 的循环。callOpen 内部幂等，已是 true 时不会再下发。
     */
    private static void replayOpenForReady() {
        if (!HookUtil.feature(ModuleInfo.KEY_VIDEO_ENHANCE_SHOW) || !sSrDesired) {
            return;
        }
        if (sInApply || sSelfCall) {
            return; // 正在 apply 中：由 apply 负责 open，避免重入
        }
        Object holder = sSdkHolder;
        if (holder == null) {
            return;
        }
        if (sLastOpenApplied != null && sLastOpenApplied.booleanValue()) {
            return; // 已经处于开启状态，无需重放
        }
        boolean prev = sSelfCall;
        sSelfCall = true;
        try {
            boolean ok = callOpen(holder, true);
            ModuleLog.i(TAG + "g0 就绪 → 重放 openSuperResolution(true) -> " + (ok ? "已调用" : "调用失败"));
        } catch (Throwable t) {
            ModuleLog.e(TAG + "replayOpenForReady 异常", t);
        } finally {
            sSelfCall = prev;
        }
    }

    private static void forceEnableFlag(Object holder, boolean value) {
        if (holder == null) {
            return;
        }
        try {
            Method setter = HookUtil.findMethod(holder.getClass(), "setMEnableSuperResolution", boolean.class);
            if (setter != null) {
                setter.invoke(holder, Boolean.valueOf(value));
                return;
            }
        } catch (Throwable ignored) {
            // 继续尝试字段
        }
        try {
            Field field = HookUtil.findField(holder.getClass(), "mEnableSuperResolution");
            if (field != null) {
                field.setAccessible(true);
                field.setBoolean(holder, value);
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static boolean callEnable(Object holder, boolean value) {
        try {
            Method m = HookUtil.findMethod(holder.getClass(), "enableSuperResolution", boolean.class);
            if (m != null) {
                m.invoke(holder, Boolean.valueOf(value));
                return true;
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "调用 enableSuperResolution 失败", t);
        }
        return false;
    }

    private static boolean callOpen(Object holder, boolean value) {
        try {
            if (sLastOpenApplied != null && sLastOpenApplied.booleanValue() == value) {
                ModuleLog.i(TAG + "openSuperResolution(" + value + ") 已是目标状态，跳过重复调用（幂等）");
                return true;
            }
            Method m = HookUtil.findMethod(holder.getClass(), "openSuperResolution", boolean.class);
            if (m != null) {
                m.invoke(holder, Boolean.valueOf(value));
                sLastOpenApplied = Boolean.valueOf(value);
                return true;
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "调用 openSuperResolution 失败", t);
        }
        return false;
    }

    /** 把 MainViewModel.g0() 的 LiveData 置为 value（覆盖 native 能力不足时 onRenderPipelineCreated 写入的 false）。 */
    private static void pushG0(Object holder, boolean value) {
        try {
            Object liveData = getG0(holder);
            if (liveData == null) {
                return;
            }
            // 值相等则不再 postValue：LiveData.setValue 即使值相同也会通知 observer，必须自己判等
            try {
                Method getValue = HookUtil.findMethod(liveData.getClass(), "getValue");
                if (getValue != null) {
                    Object current = getValue.invoke(liveData);
                    if (Boolean.valueOf(value).equals(current)) {
                        ModuleLog.i(TAG + "g0() 已是 " + value + "，跳过重复 postValue");
                        return;
                    }
                }
            } catch (Throwable ignored) {
                // 读不到当前值则继续 post
            }
            Method post = HookUtil.findMethod(liveData.getClass(), "postValue", Object.class);
            if (post != null) {
                post.invoke(liveData, Boolean.valueOf(value));
                return;
            }
            Method setValue = HookUtil.findMethod(liveData.getClass(), "setValue", Object.class);
            if (setValue != null) {
                setValue.invoke(liveData, Boolean.valueOf(value));
            }
        } catch (Throwable t) {
            ModuleLog.e(TAG + "pushG0 失败", t);
        }
    }

    private static Context contextFromHolder(Object holder) {
        if (holder == null) {
            return null;
        }
        try {
            Method getActivity = HookUtil.findMethod(holder.getClass(), "getActivity");
            if (getActivity != null) {
                Object activity = getActivity.invoke(holder);
                if (activity instanceof Context) {
                    return (Context) activity;
                }
            }
        } catch (Throwable ignored) {
            // 继续尝试 viewModel
        }
        try {
            Method getVm = HookUtil.findMethod(holder.getClass(), "getMMainViewModel");
            if (getVm != null) {
                Object vm = getVm.invoke(holder);
                if (vm != null) {
                    Method e = HookUtil.findMethod(vm.getClass(), "E");
                    if (e != null) {
                        Object activity = e.invoke(vm);
                        if (activity instanceof Context) {
                            return (Context) activity;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return sAppContext;
    }

    // =========================================================================
    // 状态持久化
    // =========================================================================

    private static void ensureDesiredLoaded(Context ctx) {
        if (sStateLoaded) {
            return;
        }
        synchronized (MiHoYoVideoEnhanceHooks.class) {
            if (sStateLoaded) {
                return;
            }
            if (ctx == null) {
                return;
            }
            boolean desired = false;
            try {
                SharedPreferences mirror = ctx.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE);
                if (mirror.contains(MIRROR_KEY)) {
                    desired = mirror.getBoolean(MIRROR_KEY, false);
                } else {
                    // 只读当前 mihoyo 分支的真值 key（不读旧 key_super_resolution，避免旧 WeLink 值误开）
                    SharedPreferences global = ctx.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
                    if (global.contains(KEY_SR_MIHOYO)) {
                        desired = global.getBoolean(KEY_SR_MIHOYO, false);
                    } else {
                        SharedPreferences common = ctx.getSharedPreferences(APP_PREFS_COMMON, Context.MODE_PRIVATE);
                        if (common.contains(KEY_SR_MIHOYO)) {
                            desired = common.getBoolean(KEY_SR_MIHOYO, false);
                        }
                    }
                    // 首次读到原生偏好后落镜像，避免 CheckCgSuperResolutionTask 启动时把原生 key 写 false 导致丢失
                    mirror.edit().putBoolean(MIRROR_KEY, desired).apply();
                }
            } catch (Throwable t) {
                ModuleLog.e(TAG + "读取画质增强偏好失败", t);
            }
            sSrDesired = desired;
            sStateLoaded = true;
            ModuleLog.i(TAG + "画质增强期望状态=" + desired + "（来源：镜像/原生偏好）");
            refreshEnhanceStatus();
        }
    }

    private static void saveState(boolean enabled) {
        Context ctx = sAppContext;
        if (ctx == null) {
            return;
        }
        try {
            ctx.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(MIRROR_KEY, enabled).apply();
            // 真值写 app 原生 key（默认表 global；cloud_comm 同时写一份兼容其它版本）
            ctx.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_SR_MIHOYO, enabled).apply();
            ctx.getSharedPreferences(APP_PREFS_COMMON, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_SR_MIHOYO, enabled).apply();
            ModuleLog.i(TAG + "已保存画质增强状态: " + enabled + "（镜像 + 原生 " + KEY_SR_MIHOYO + " @global/cloud_comm）");
        } catch (Throwable t) {
            ModuleLog.e(TAG + "保存画质增强状态失败", t);
        }
    }

    // =========================================================================
    // 资源 / dp 小工具
    // =========================================================================

    private static int dp(Context ctx, int value) {
        try {
            return (int) (value * ctx.getResources().getDisplayMetrics().density + 0.5f);
        } catch (Throwable ignored) {
            return value;
        }
    }

    private static String getString(Context ctx, String name, String fallback) {
        try {
            int id = ctx.getResources().getIdentifier(name, "string", ctx.getPackageName());
            if (id != 0) {
                String s = ctx.getString(id);
                if (!TextUtils.isEmpty(s)) {
                    return s;
                }
            }
        } catch (Throwable ignored) {
            // fallback
        }
        return fallback;
    }

    private static int getColor(Context ctx, String name, int fallback) {
        try {
            int id = ctx.getResources().getIdentifier(name, "color", ctx.getPackageName());
            if (id != 0) {
                return ctx.getColor(id);
            }
        } catch (Throwable ignored) {
            // fallback
        }
        return fallback;
    }

    private static int resolveId(Context ctx, String name) {
        return resolveResource(ctx, name, "id");
    }

    private static int resolveResource(Context ctx, String name, String type) {
        try {
            return ctx.getResources().getIdentifier(name, type, ctx.getPackageName());
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
