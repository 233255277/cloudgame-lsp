package com.dsh.cloudgame.lsp;

import android.view.View;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 云·绝区零（com.miHoYo.cloudgames.Nap）—— 第 9 项：恢复畅玩卡生效时的排队通道选择。
 *
 * 背景（详见 内部研究记录（未随仓库分发））：
 *  - 未开通畅玩卡时，启动会弹出「请选择排队队列」V2 弹窗（SelectQueueTypeDialogV2），列出
 *    邦邦点队列（PC 画质）/ 邦邦点队列（手机画质）/ 免费时长队列 / 畅玩卡队列。
 *  - Nap 3.4.0 把 V2 队列流程默认打开（QueueSelectHelper.e() 返回 true）。preDispatchVerifyV2
 *    成功后，DualQueueDispatchHelper 用
 *      needQueue = 有邦邦点可用 && !realCardAvailable && !trialPlayCardAvailable && (...)
 *    计算是否需要排队，并在「钱包里有生效中的畅玩卡/体验卡」时直接走直发分支
 *    （日志 "preDispatchVerifyV2 poll: wallet has play card, dispatch directly"），
 *    于是跳过选择弹窗，直接进入「畅玩卡队列/优先排队」，用户无法再选手机画质队列。
 *  - 之后 PaasDispatchTask 根据弹窗回调的 needQueue / queueTypeV2 组装请求：
 *      needQueue=false → queue_type=""、coin_queue_type_list=null（服务端按钱包顺序，即畅玩卡优先）
 *      needQueue=true  → queue_type="coin"、coin_queue_type_list=[coin / coin_mobile]
 *    因此只要让客户端仍走选择弹窗，并把用户选择原样传给 PaasDispatchTask，就能真正进入所选队列。
 *
 * 本类只做 4 个 Hook（全部只影响「有生效中畅玩卡/体验卡」的用户；其他用户 0 影响）：
 *  1) W4.e$b#c(boolean,List,long)：preDispatchVerifyV2 首次回调。把 needQueue 由 false 改成 true，
 *     让原生 SelectQueueTypeDialogV2 弹窗照常出现（列表里至少要有 COIN/COIN_MOBILE 队列）。
 *  2) W4.e$b$a$b#a(boolean,List,long)：选择弹窗的 10s 轮询回调。原生在此时又会走「有畅玩卡→直发」，
 *     这里改为按原生逻辑刷新弹窗选项（QueueSelectHelper.c + h0.a + p0.i0），保留弹窗等待用户选择。
 *  3) U4.p0#b0()：弹窗可见性刷新。畅玩卡生效时，把「畅玩卡队列」行的动作文案从
 *     「开通，立刻开玩」改为「使用畅玩卡」，并隐藏「低至2元/天/购买赠送」的购买说明，
 *     避免已开通用户误以为是重新购买。
 *  4) U4.p0$f#invoke2()：点击「畅玩卡队列」行。原生会进入 PayService 购买流程；
 *     畅玩卡已生效时改为复用原生「支付成功」分支（p0.q0() + selector.invoke(5, dialog)），
 *     即 queueType 为空、按畅玩卡优先队列直发，保留用户选择畅玩卡队列的能力。
 *
 * 服务端约束：本方案依赖 preDispatchVerifyV2 的 queue_infos 在畅玩卡生效时仍返回
 * 邦邦点（COIN/COIN_MOBILE）队列，且下发时接受 wallet 有畅玩卡 + coin_queue_type_list=[coin_mobile]
 * 的请求。若服务端不返回或不接受，仅靠客户端 Hook 无法恢复「手机画质队列」；
 * 此时退化为原生畅玩卡队列（Hook 1 的列表守卫会放行原生直发），不会产生错误请求。
 *
 * 说明：这些类名/字段名是 Nap 3.4.0（versionName 3.4.0）R8 混淆后的名字；Nap 后续版本若改名，
 * 安装时会记录缺失日志，需要按 FINDINGS 中的原始 Kotlin 类名（SelectQueueTypeDialogV2、
 * DualQueueDispatchHelper、QueueSelectHelper）重新定位。回调内全部 try/catch，
 * 任何异常都只记录日志、放行原生逻辑。
 */
public final class ZzzQueueHooks {

    private static final String FEATURE_KEY = ModuleInfo.KEY_ZZZ_QUEUE_CHOICE;
    private static final String PACKAGE = ModuleInfo.MIHOYO_CLOUD_NAP_PACKAGE;

    // ---- Nap 3.4.0 混淆类名（与 内部资料 对应） ----
    /** DualQueueDispatchHelper：preDispatchVerifyV2 成功回调（$b 实现 q<Boolean,List,Long>）。 */
    private static final String CLS_PRE_VERIFY_FIRST = "W4.e$b";
    /** DualQueueDispatchHelper$dispatchV2$1$4$2：选择弹窗的轮询回调（$b$a 内的 $b）。 */
    private static final String CLS_PRE_VERIFY_POLL = "W4.e$b$a$b";
    /** SelectQueueTypeDialogV2（队列选择弹窗）。 */
    private static final String CLS_SELECT_DIALOG_V2 = "U4.p0";
    /** SelectQueueTypeDialogV2 内「畅玩卡队列」行点击回调（Kotlin lambda）。 */
    private static final String CLS_PLAY_CARD_CLICK = "U4.p0$f";
    /** QueueSelectHelper（队列业务类型与 QueueType 映射、移动端画质队列功能开关）。 */
    private static final String CLS_QUEUE_SELECT_HELPER = "U4.j0";
    /** h0：弹窗单个队列选项模型；静态字段 f11852g 是其工厂。 */
    private static final String CLS_QUEUE_OPTION = "U4.h0";
    /** WalletInfo 单例持有者；静态字段 f4557a，方法 y() 返回当前钱包。 */
    private static final String CLS_WALLET_HOLDER = "O4.j";

    // ---- 协议枚举值（QueueBusinessTypes.getValue()，云端协议，不随混淆变化） ----
    private static final String BT_FREE_TIME = "QUEUE_BUSINESS_TYPE_FREE_TIME";
    private static final String BT_COIN = "QUEUE_BUSINESS_TYPE_COIN";
    private static final String BT_COIN_MOBILE = "QUEUE_BUSINESS_TYPE_COIN_MOBILE";

    /** 已开通畅玩卡时「畅玩卡队列」行的动作文案。原生气泡是「开通，立刻开玩」。 */
    private static final String PLAY_CARD_ACTION_TEXT = "使用畅玩卡";

    /**
     * 最近一次刷新的队列选择弹窗。点击回调 lambda 的外层实例字段在反编译结果里是隐藏的
     * （JADX 只显示 p0.this），因此这里额外缓存一份，供 Hook 4 兜底获取弹窗实例。
     */
    private static volatile WeakReference<Object> sLastDialog;

    private ZzzQueueHooks() {
    }

    /**
     * 安装入口（由 MiHoYoCloudHooks 通过反射调用，仅双参版本；故意不提供单参重载，
     * 避免调用方按 (ClassLoader) 签名反射时绕开包名守卫装到云·原神/云·星穹铁道里）。
     *
     * @param classLoader 目标 App 的 ClassLoader
     * @param packageName 目标包名；**仅** com.miHoYo.cloudgames.Nap 生效
     */
    public static void install(ClassLoader classLoader, String packageName) {
        // 包名守卫必须放在最前面：MiHoYoCloudHooks 会对 ys/hkrpg/Nap 三个包都尝试反射调用本类，
        // 本 Hook 只适用于 Nap；其他包直接返回，不安装任何 Hook、不打印「未找到 W4.e$b」噪音。
        if (!ModuleInfo.MIHOYO_CLOUD_NAP_PACKAGE.equals(packageName)) {
            return;
        }
        if (classLoader == null) {
            ModuleLog.w("[ZZZ排队] classLoader 为空，跳过安装");
            return;
        }
        ModuleLog.i("[ZZZ排队] 安装排队通道选择 Hook 开始（开关=" + HookUtil.feature(FEATURE_KEY) + "）");

        HookUtil.safeRun("云·绝区零排队通道选择/首次校验", new Runnable() {
            @Override
            public void run() {
                hookFirstPreVerify(classLoader);
            }
        });
        HookUtil.safeRun("云·绝区零排队通道选择/轮询保持弹窗", new Runnable() {
            @Override
            public void run() {
                hookPollPreVerify(classLoader);
            }
        });
        HookUtil.safeRun("云·绝区零排队通道选择/畅玩卡行文案", new Runnable() {
            @Override
            public void run() {
                hookDialogVisibility(classLoader);
            }
        });
        HookUtil.safeRun("云·绝区零排队通道选择/畅玩卡行点击", new Runnable() {
            @Override
            public void run() {
                hookPlayCardRowClick(classLoader);
            }
        });

        ModuleLog.i("[ZZZ排队] 安装流程结束");
    }

    // ---------------------------------------------------------------------------------------------
    // Hook 1：preDispatchVerifyV2 首次成功回调 —— 畅玩卡生效时把 needQueue 强制为 true
    // ---------------------------------------------------------------------------------------------

    private static void hookFirstPreVerify(final ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(CLS_PRE_VERIFY_FIRST, cl), "c",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(FEATURE_KEY)) {
                                    return;
                                }
                                if (param.args == null || param.args.length < 2) {
                                    return;
                                }
                                // 原生已决定需要排队时无需干预
                                if (Boolean.TRUE.equals(param.args[0])) {
                                    return;
                                }
                                List<?> queueInfos = asList(param.args[1]);
                                if (!containsCoinQueue(queueInfos)) {
                                    // 服务端没给邦邦点队列时不动，保持原生直发，避免出现只有畅玩卡行的空选择
                                    return;
                                }
                                if (!isPlayCardActive(cl)) {
                                    return;
                                }
                                // 与原生 needQueue 的 zE 条件保持一致：钱包里要有足够邦邦点（否则弹窗里的
                                // 邦邦点选项不可用，强制弹窗会误导消费）。原生判定见 W4.e.k(WalletInfo)。
                                if (!hasEnoughCoinForQueue(cl, param.thisObject)) {
                                    return;
                                }
                                param.args[0] = Boolean.TRUE;
                                ModuleLog.i("[ZZZ排队] 畅玩卡生效且存在邦邦点队列：needQueue false→true，展示排队通道选择");
                            } catch (Throwable error) {
                                ModuleLog.e("[ZZZ排队] 首次校验 Hook 异常（放行原生逻辑）", error);
                            }
                        }
                    });
            ModuleLog.i("[ZZZ排队] 已安装 Hook 1: " + CLS_PRE_VERIFY_FIRST + "#c");
        } catch (Throwable error) {
            ModuleLog.w("[ZZZ排队] 未找到 " + CLS_PRE_VERIFY_FIRST + "#c（Nap 版本可能已变化）: " + error);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Hook 2：选择弹窗轮询 —— 畅玩卡生效时不再直发，改为原地刷新弹窗里的队列选项
    // ---------------------------------------------------------------------------------------------

    private static void hookPollPreVerify(final ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(CLS_PRE_VERIFY_POLL, cl), "a",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(FEATURE_KEY)) {
                                    return;
                                }
                                if (param.args == null || param.args.length < 3) {
                                    return;
                                }
                                Object dialog = XposedHelpers.getObjectField(param.thisObject, "f13133b");
                                if (dialog == null || !isShowing(dialog)) {
                                    return;
                                }
                                if (!isPlayCardActive(cl)) {
                                    return;
                                }
                                List<?> queueInfos = asList(param.args[1]);
                                long interval = ((Number) param.args[2]).longValue();
                                try {
                                    refreshDialogOptions(cl, param.thisObject, dialog, queueInfos, interval);
                                    ModuleLog.i("[ZZZ排队] 轮询保持选择弹窗并刷新队列选项（不直发畅玩卡）");
                                } catch (Throwable error) {
                                    // 刷新失败也绝不能让原生直发分支执行：保留弹窗、恢复计时器
                                    ModuleLog.e("[ZZZ排队] 轮询刷新弹窗失败，保留弹窗等待用户选择", error);
                                    try {
                                        XposedHelpers.callMethod(dialog, "k0", interval);
                                    } catch (Throwable ignored) {
                                        // 最坏情况：弹窗不再自动刷新，但用户仍可手动选择
                                    }
                                }
                                // 跳过原生方法（原生会：钱包有畅玩卡 → 关闭弹窗直发；或刷新后可能再次触发直发）
                                param.setResult(null);
                            } catch (Throwable error) {
                                ModuleLog.e("[ZZZ排队] 轮询 Hook 异常（放行原生逻辑）", error);
                            }
                        }
                    });
            ModuleLog.i("[ZZZ排队] 已安装 Hook 2: " + CLS_PRE_VERIFY_POLL + "#a");
        } catch (Throwable error) {
            ModuleLog.w("[ZZZ排队] 未找到 " + CLS_PRE_VERIFY_POLL + "#a（Nap 版本可能已变化）: " + error);
        }
    }

    /**
     * 复刻原生 DualQueueDispatchHelper 在「无畅玩卡」时的弹窗刷新逻辑：
     * 按队列业务类型从 preDispatchVerifyV2 的 queue_infos 里取出 FREE_TIME/COIN/COIN_MOBILE，
     * 转成 h0 选项模型后调用 p0.i0(...) 更新弹窗并重新计时。
     */
    private static void refreshDialogOptions(ClassLoader cl, Object pollCallback, Object dialog,
                                             List<?> queueInfos, long interval) {
        Object context = XposedHelpers.getObjectField(pollCallback, "f13137f");
        Object holderFree = XposedHelpers.getObjectField(pollCallback, "f13134c");
        Object holderCoin = XposedHelpers.getObjectField(pollCallback, "f13135d");
        Object holderMobile = XposedHelpers.getObjectField(pollCallback, "f13136e");

        Class<?> helperClass = XposedHelpers.findClass(CLS_QUEUE_SELECT_HELPER, cl);
        Object queueSelectHelper = XposedHelpers.getStaticObjectField(helperClass, "f11967a");

        Object freeInfo = XposedHelpers.callMethod(queueSelectHelper, "c", queueInfos, BT_FREE_TIME);
        Object coinInfo = XposedHelpers.callMethod(queueSelectHelper, "c", queueInfos, BT_COIN);
        Object mobileInfo = XposedHelpers.callMethod(queueSelectHelper, "c", queueInfos, BT_COIN_MOBILE);

        Object optionFactory = XposedHelpers.getStaticObjectField(
                XposedHelpers.findClass(CLS_QUEUE_OPTION, cl), "f11852g");
        Object freeOption = toOption(optionFactory, freeInfo);
        // 复刻原生 h()：只有钱包里有免费时长才显示免费时长队列
        if (freeOption != null) {
            Object hasFreeTime = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass(CLS_PRE_VERIFY_FIRST, cl), "h");
            if (!Boolean.TRUE.equals(hasFreeTime)) {
                freeOption = null;
            }
        }
        Object coinOption = toOption(optionFactory, coinInfo);
        Object mobileOption = toOption(optionFactory, mobileInfo);
        // 复刻原生 j0.d(context)：移动端画质队列功能被 FunctionShield 屏蔽时不显示
        if (mobileOption != null) {
            Object shielded = XposedHelpers.callMethod(queueSelectHelper, "d", context);
            if (Boolean.TRUE.equals(shielded)) {
                mobileOption = null;
            }
        }

        // 同步 tracking 用的 l0.h 持有者，弹窗内回调仍按这些信息上报
        if (holderFree != null) {
            XposedHelpers.setObjectField(holderFree, "f24749a", freeInfo);
        }
        if (holderCoin != null) {
            XposedHelpers.setObjectField(holderCoin, "f24749a", coinInfo);
        }
        if (holderMobile != null) {
            XposedHelpers.setObjectField(holderMobile, "f24749a", mobileInfo);
        }

        // 更新弹窗：i0(free, coinPc, coinMobile, interval) 内部会 b0() 刷新可见性并 k0(interval) 重新计时
        XposedHelpers.callMethod(dialog, "i0", freeOption, coinOption, mobileOption, interval);
    }

    private static Object toOption(Object optionFactory, Object queueInfo) {
        if (queueInfo == null) {
            return null;
        }
        return XposedHelpers.callMethod(optionFactory, "a", queueInfo);
    }

    // ---------------------------------------------------------------------------------------------
    // Hook 3：弹窗刷新可见性后，修正「畅玩卡队列」行的文案（已开通用户不应看到「开通/购买」）
    // ---------------------------------------------------------------------------------------------

    private static void hookDialogVisibility(final ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(CLS_SELECT_DIALOG_V2, cl), "b0",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(FEATURE_KEY)) {
                                    return;
                                }
                                Object dialog = param.thisObject;
                                // f12004j=true 是「排队中追加/切换队列」弹窗（只有邦邦点选项），不处理
                                if (Boolean.TRUE.equals(XposedHelpers.getObjectField(dialog, "f12004j"))) {
                                    return;
                                }
                                // 记录当前初始选择弹窗，供点击回调兜底使用
                                sLastDialog = new WeakReference<Object>(dialog);
                                if (!isPlayCardActive(cl)) {
                                    return;
                                }
                                Object binding = XposedHelpers.getObjectField(dialog, "f12007m");
                                if (binding == null) {
                                    return;
                                }
                                Object actionView = XposedHelpers.getObjectField(binding, "f33550K");
                                if (actionView instanceof TextView) {
                                    ((TextView) actionView).setText(cardActionText(cl));
                                }
                                Object descView = XposedHelpers.getObjectField(binding, "f33577y");
                                if (descView instanceof View) {
                                    ((View) descView).setVisibility(View.GONE);
                                }
                            } catch (Throwable error) {
                                ModuleLog.e("[ZZZ排队] 畅玩卡行文案 Hook 异常（忽略）", error);
                            }
                        }
                    });
            ModuleLog.i("[ZZZ排队] 已安装 Hook 3: " + CLS_SELECT_DIALOG_V2 + "#b0");
        } catch (Throwable error) {
            ModuleLog.w("[ZZZ排队] 未找到 " + CLS_SELECT_DIALOG_V2 + "#b0（Nap 版本可能已变化）: " + error);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Hook 4：点击「畅玩卡队列」行 —— 已开通畅玩卡时复用原生「支付成功」分支，改为畅玩卡优先直发
    // ---------------------------------------------------------------------------------------------

    private static void hookPlayCardRowClick(final ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(CLS_PLAY_CARD_CLICK, cl), "invoke2",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!HookUtil.feature(FEATURE_KEY)) {
                                    return;
                                }
                                Object dialog = findDialogFromLambda(param.thisObject);
                                if (dialog == null) {
                                    WeakReference<Object> cached = sLastDialog;
                                    dialog = cached != null ? cached.get() : null;
                                }
                                if (dialog == null || !isShowing(dialog)) {
                                    return;
                                }
                                if (Boolean.TRUE.equals(XposedHelpers.getObjectField(dialog, "f12004j"))) {
                                    return;
                                }
                                if (!isPlayCardActive(cl)) {
                                    // 没有生效中的畅玩卡：保留原生「开通，立刻开玩」支付流程
                                    return;
                                }
                                Object selector = XposedHelpers.getObjectField(dialog, "f12006l");
                                if (selector == null) {
                                    return;
                                }
                                // 复刻原生支付成功回调里的 p0.T(this) + p0.Q(this).invoke(5, this)：
                                // 停止轮询计时 → 通知 DualQueueDispatchHelper 结果为 5（用户选择畅玩卡队列），
                                // 后者会以 needQueue=false 进入 PaasDispatchTask.p，queue_type=""，
                                // 服务端按钱包优先顺序（畅玩卡）直发。
                                XposedHelpers.callMethod(dialog, "q0");
                                if (invokeSelector(selector, dialog)) {
                                    param.setResult(null);
                                    ModuleLog.i("[ZZZ排队] 已开通畅玩卡：点击畅玩卡队列行 → 走原生畅玩卡优先队列直发");
                                }
                            } catch (Throwable error) {
                                ModuleLog.e("[ZZZ排队] 畅玩卡行点击 Hook 异常（放行原生支付流程）", error);
                            }
                        }
                    });
            ModuleLog.i("[ZZZ排队] 已安装 Hook 4: " + CLS_PLAY_CARD_CLICK + "#invoke2");
        } catch (Throwable error) {
            ModuleLog.w("[ZZZ排队] 未找到 " + CLS_PLAY_CARD_CLICK + "#invoke2（Nap 版本可能已变化）: " + error);
        }
    }

    /** 从点击 lambda 中取外层 SelectQueueTypeDialogV2（字段 this$0，兜底按字段类型匹配）。 */
    private static Object findDialogFromLambda(Object lambda) {
        if (lambda == null) {
            return null;
        }
        try {
            return XposedHelpers.getObjectField(lambda, "this$0");
        } catch (Throwable ignored) {
            // 继续用类型兜底
        }
        try {
            for (Class<?> type = lambda.getClass(); type != null; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (CLS_SELECT_DIALOG_V2.equals(field.getType().getName())) {
                        field.setAccessible(true);
                        return field.get(lambda);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        return null;
    }

    /** 调用弹窗回调 selector.invoke(Integer, Dialog)（Kotlin 接口桥接方法）。 */
    private static boolean invokeSelector(Object selector, Object dialog) {
        if (selector == null || dialog == null) {
            return false;
        }
        try {
            for (Method method : selector.getClass().getMethods()) {
                if (!"invoke".equals(method.getName()) || method.getParameterCount() != 2) {
                    continue;
                }
                Class<?>[] types = method.getParameterTypes();
                boolean firstOk = types[0] == int.class || types[0].isAssignableFrom(Integer.class);
                if (!firstOk || !types[1].isInstance(dialog)) {
                    continue;
                }
                method.setAccessible(true);
                method.invoke(selector, Integer.valueOf(5), dialog);
                return true;
            }
        } catch (Throwable error) {
            ModuleLog.e("[ZZZ排队] 调用弹窗 selector 失败", error);
        }
        return false;
    }

    // ---------------------------------------------------------------------------------------------
    // 通用反射 / 钱包 / 队列列表工具
    // ---------------------------------------------------------------------------------------------

    /** 取出当前钱包（O4.j.f4557a.y()）。 */
    private static Object currentWallet(ClassLoader cl) {
        try {
            Class<?> holderClass = XposedHelpers.findClass(CLS_WALLET_HOLDER, cl);
            Object holder = XposedHelpers.getStaticObjectField(holderClass, "f4557a");
            return XposedHelpers.callMethod(holder, "y");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 当前钱包是否持有生效中的畅玩卡或体验卡（与原生 realCardAvailable || trialPlayCardAvailable 一致）。 */
    private static boolean isPlayCardActive(ClassLoader cl) {
        try {
            Object wallet = currentWallet(cl);
            if (wallet == null) {
                return false;
            }
            if (Boolean.TRUE.equals(XposedHelpers.callMethod(wallet, "realCardAvailable"))) {
                return true;
            }
            return Boolean.TRUE.equals(XposedHelpers.callMethod(wallet, "trialPlayCardAvailable"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 钱包是否有足够的邦邦点（复刻 W4.e.k(WalletInfo)：coinNum > 0 且 >= exchange）。 */
    private static boolean hasEnoughCoinForQueue(ClassLoader cl, Object preVerifyCallback) {
        try {
            Object wallet = currentWallet(cl);
            if (wallet == null) {
                return false;
            }
            Object helper = null;
            try {
                helper = XposedHelpers.getObjectField(preVerifyCallback, "f13113b");
            } catch (Throwable ignored) {
                // 继续用钱包字段直接判断
            }
            if (helper != null) {
                try {
                    // W4.e.k(WalletInfo) 是原生直发/needQueue 的 zE 判定
                    Object enough = XposedHelpers.callMethod(helper, "k", wallet);
                    if (enough instanceof Boolean) {
                        return (Boolean) enough;
                    }
                } catch (Throwable ignored) {
                    // 兜底直接算
                }
            }
            Object coin = XposedHelpers.callMethod(wallet, "getCoin");
            if (coin == null) {
                return false;
            }
            Object coinNum = XposedHelpers.callMethod(coin, "getCoinNum");
            Object exchange = XposedHelpers.callMethod(coin, "getExchange");
            long num = coinNum instanceof Number ? ((Number) coinNum).longValue() : 0L;
            long ex = exchange instanceof Number ? ((Number) exchange).longValue() : 0L;
            return num > 0 && num >= ex;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 畅玩卡行列文案：真卡显示畅玩卡，体验卡显示体验卡（原生气泡是「开通，立刻开玩」）。 */
    private static String cardActionText(ClassLoader cl) {
        try {
            Object wallet = currentWallet(cl);
            if (wallet != null
                    && Boolean.TRUE.equals(XposedHelpers.callMethod(wallet, "realCardAvailable"))) {
                return "使用畅玩卡";
            }
            if (wallet != null
                    && Boolean.TRUE.equals(XposedHelpers.callMethod(wallet, "trialPlayCardAvailable"))) {
                return "使用体验卡";
            }
        } catch (Throwable ignored) {
            // 忽略，退回默认文案
        }
        return PLAY_CARD_ACTION_TEXT;
    }

    /** preDispatchVerifyV2 的 queue_infos 里是否存在邦邦点队列（PC 或手机画质）。 */
    private static boolean containsCoinQueue(List<?> queueInfos) {
        if (queueInfos == null || queueInfos.isEmpty()) {
            return false;
        }
        for (Object info : queueInfos) {
            String businessType = queueBusinessType(info);
            if (BT_COIN.equals(businessType) || BT_COIN_MOBILE.equals(businessType)) {
                return true;
            }
        }
        return false;
    }

    private static String queueBusinessType(Object queueInfo) {
        if (queueInfo == null) {
            return null;
        }
        try {
            Object value = XposedHelpers.callMethod(queueInfo, "getQueue_business_type");
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            // 兜底读字段
        }
        try {
            Object value = XposedHelpers.getObjectField(queueInfo, "queue_business_type");
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<?> asList(Object value) {
        return value instanceof List ? (List<?>) value : null;
    }

    private static boolean isShowing(Object dialog) {
        try {
            Object showing = XposedHelpers.callMethod(dialog, "isShowing");
            return Boolean.TRUE.equals(showing);
        } catch (Throwable ignored) {
            return false;
        }
    }
}
