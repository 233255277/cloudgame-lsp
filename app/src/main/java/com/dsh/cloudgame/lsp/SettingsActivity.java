package com.dsh.cloudgame.lsp;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 模块设置页（两级页面）：
 *  - 首页：标题「选择对应的应用」+ 5 个作用域应用的图标与名称（点击进入对应应用的开关页）；
 *    下方是模块总开关（全局）、使用说明、New XSharedPreferences 警告；
 *  - 应用开关页：顶部「‹ 选择应用」返回 + 应用图标 / 名称 / 包名·开关数（不显示实现说明）+ 该应用适用开关
 *    （云·原神 8、云·星穹铁道 8、云·绝区零 9 含排队、云·终末地 7、米游社 1）；
 *    每个开关只写该应用的 scoped key（featureKey@packageName），即时 commit()，互不影响；
 *    总开关关闭时开关置灰并提示；底部有「返回选择应用」；系统返回键从应用页回首页。
 *
 * 首次打开设置页（onCreate）调用 {@link ModulePrefs#ensureDefaults(android.content.Context)}：
 * 立即写入 enabled + 33 个 scoped key 的默认值（总开关与全部功能开关均为 false = 关闭）并迁移旧版全局 key，
 * 保证 LSPosed New XSharedPreferences 能读到配置。
 *
 * 首页应用图标 / 名称优先从 PackageManager 读取已安装应用（manifest 已用 &lt;queries&gt; 声明包可见性）；
 * 未安装时用模块内置图标与内置名称，并标注“未安装”。纯平台控件（不依赖 AndroidX/AppCompat）；
 * Android 15（targetSdk 35）强制 edge-to-edge，这里按真实 insets 补 padding。
 * 本页不包含任何账号 / 密码 / 验证码输入。
 */
public final class SettingsActivity extends Activity {

    private static final String STATE_SCOPE = "current_scope";

    private final List<Switch> mFeatureSwitches = new ArrayList<>();
    private Switch mMaster;
    private SharedPreferences mPrefs;
    private ScrollView mScroll;
    private LinearLayout mContent;
    /** null = 首页（选择应用）；非 null = 该应用的开关页。 */
    private String mCurrentScope;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPrefs = ModulePrefs.ui(this);
        // 首次打开即落盘：写入 enabled + 33 个作用域开关的默认值（均为 false = 关闭；commit），并迁移旧版全局 key。
        // 否则 LSPosed New XSharedPreferences 读不到配置文件，目标进程只能按默认值处理。
        ModulePrefs.ensureDefaults(this);
        buildRoot();
        if (savedInstanceState != null) {
            mCurrentScope = savedInstanceState.getString(STATE_SCOPE);
        }
        if (BuildConfig.LINKS_ONLY && !ModuleInfo.MIYOUSHE_PACKAGE.equals(mCurrentScope)) {
            mCurrentScope = null;
        }
        if (mCurrentScope != null) {
            showScopePage(mCurrentScope);
        } else {
            showHomePage();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mCurrentScope != null) {
            outState.putString(STATE_SCOPE, mCurrentScope);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (mCurrentScope != null) {
            showHomePage();
        } else {
            super.onBackPressed();
        }
    }

    // ------------------------------------------------------------------
    // 根容器
    // ------------------------------------------------------------------

    private void buildRoot() {
        final int padH = dp(18);
        final int padTop = dp(18);
        final int padBottom = dp(28);

        mScroll = new ScrollView(this);
        mScroll.setBackgroundResource(R.color.bg);
        mScroll.setFillViewport(true);
        mScroll.setClipToPadding(false);
        mScroll.setPadding(padH, padTop, padH, padBottom);
        mScroll.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            @SuppressWarnings("deprecation")
            public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                int top = insets.getSystemWindowInsetTop();
                int bottom = insets.getSystemWindowInsetBottom();
                view.setPadding(padH, padTop + top, padH, padBottom + bottom);
                return insets;
            }
        });

        mContent = new LinearLayout(this);
        mContent.setOrientation(LinearLayout.VERTICAL);
        mScroll.addView(mContent, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(mScroll);
    }

    private void resetContent() {
        mFeatureSwitches.clear();
        mMaster = null;
        if (mContent != null) {
            mContent.removeAllViews();
        }
    }

    private void scrollToTop() {
        if (mScroll != null) {
            mScroll.post(new Runnable() {
                @Override
                public void run() {
                    mScroll.scrollTo(0, 0);
                }
            });
        }
    }

    // ------------------------------------------------------------------
    // 首页：选择对应的应用（标题 + 5 行扁平列表）
    // ------------------------------------------------------------------

    private void showHomePage() {
        mCurrentScope = null;
        resetContent();

        // 草图样式：居中大标题「选择对应的应用」→ 5 行扁平应用列表（图标 + 应用名 + ›，行间 1dp 分隔线）
        TextView title = new TextView(this);
        title.setText(R.string.settings_pick_title);
        title.setTextSize(25f);
        title.setTextColor(getColor(R.color.text_primary));
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        title.setPadding(0, dp(10), 0, dp(18));
        mContent.addView(title);

        String[] scopes = BuildConfig.LINKS_ONLY
                ? new String[]{ModuleInfo.MIYOUSHE_PACKAGE} : ModuleInfo.SCOPE_PACKAGES;
        for (int i = 0; i < scopes.length; i++) {
            mContent.addView(buildAppRow(scopes[i]));
            if (i < scopes.length - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(getColor(R.color.divider));
                mContent.addView(divider, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.8f))));
            }
        }

        // 列表下方保留总开关（全局）与说明卡片（不在草图首屏内）
        LinearLayout masterCard = addCard(mContent, dp(22));
        LinearLayout masterRow = new LinearLayout(this);
        masterRow.setOrientation(LinearLayout.HORIZONTAL);
        masterRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout masterText = new LinearLayout(this);
        masterText.setOrientation(LinearLayout.VERTICAL);
        masterRow.addView(masterText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView masterTitle = new TextView(this);
        masterTitle.setText(R.string.settings_master_title);
        masterTitle.setTextSize(16.5f);
        masterTitle.setTextColor(getColor(R.color.text_primary));
        masterTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        masterText.addView(masterTitle);

        TextView masterDesc = new TextView(this);
        masterDesc.setText(R.string.settings_master_desc);
        masterDesc.setTextSize(12.5f);
        masterDesc.setTextColor(getColor(R.color.text_secondary));
        masterDesc.setLineSpacing(dp(2), 1f);
        masterDesc.setPadding(0, dp(4), dp(10), 0);
        masterText.addView(masterDesc);

        mMaster = newSwitch(R.string.settings_master_title);
        mMaster.setChecked(mPrefs.getBoolean(ModuleInfo.KEY_ENABLED, false));
        masterRow.addView(mMaster);
        masterCard.addView(masterRow);

        mMaster.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                mPrefs.edit().putBoolean(ModuleInfo.KEY_ENABLED, isChecked).commit();
            }
        });

        addInfoCard(dp(12), R.string.settings_usage_title, R.string.settings_usage_text, 13f);
        // 「配置读取说明」卡片已按用户要求从首页移除（相关技术说明保留在 README）

        // New XSharedPreferences 未生效警告
        if (!ModulePrefs.supportsWorldReadablePrefs(this)) {
            LinearLayout warnCard = addCard(mContent, dp(12));
            TextView warn = new TextView(this);
            warn.setText(R.string.settings_no_xsp_warning);
            warn.setTextSize(12.5f);
            warn.setTextColor(getColor(R.color.warn));
            warn.setLineSpacing(dp(2), 1f);
            warnCard.addView(warn);
        }

        scrollToTop();
    }

    /**
     * 首页的一行应用（草图样式）：扁平行 + 水波纹 + 图标 + 大号应用名 + 右箭头 ›；
     * 不显示包名/开关数/圆角卡片；未安装时在应用名下方用小块灰字标「未安装」。
     * 点击进入该应用的开关页。
     */
    private View buildAppRow(final String scopePackage) {
        final ScopeDisplay display = resolveScopeDisplay(scopePackage);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.list_item_bg);
        row.setPadding(dp(2), dp(15), dp(2), dp(15));
        row.setClickable(true);
        row.setFocusable(true);
        row.setContentDescription(getString(R.string.settings_app_open_desc, display.name));

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(display.icon);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        row.addView(icon, new LinearLayout.LayoutParams(dp(48), dp(48)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textParams.leftMargin = dp(14);
        row.addView(texts, textParams);

        TextView name = new TextView(this);
        name.setText(display.name);
        name.setTextSize(21f);
        name.setTextColor(getColor(R.color.text_primary));
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);

        if (!display.installed) {
            TextView notInstalled = new TextView(this);
            notInstalled.setText(R.string.settings_app_not_installed);
            notInstalled.setTextSize(11.5f);
            notInstalled.setTextColor(getColor(R.color.text_secondary));
            notInstalled.setPadding(0, dp(2), 0, 0);
            texts.addView(notInstalled);
        }

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(26f);
        arrow.setTextColor(getColor(R.color.text_secondary));
        arrow.setPadding(dp(8), 0, 0, 0);
        row.addView(arrow);

        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showScopePage(scopePackage);
            }
        });
        return row;
    }

    // ------------------------------------------------------------------
    // 应用开关页：该应用的适用开关
    // ------------------------------------------------------------------

    private void showScopePage(String scopePackage) {
        if (scopePackage == null) {
            showHomePage();
            return;
        }
        mCurrentScope = scopePackage;
        resetContent();

        final ScopeDisplay display = resolveScopeDisplay(scopePackage);

        // 顶部返回
        TextView backTop = new TextView(this);
        backTop.setText(R.string.settings_back_to_apps);
        backTop.setTextSize(14f);
        backTop.setTextColor(getColor(R.color.accent));
        backTop.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        backTop.setPadding(0, dp(2), dp(12), dp(10));
        backTop.setClickable(true);
        backTop.setFocusable(true);
        backTop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showHomePage();
            }
        });
        mContent.addView(backTop);

        // 应用头部：图标 + 名称 + 包名/开关数/未安装 + 实现说明
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(display.icon);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        header.addView(icon, new LinearLayout.LayoutParams(dp(52), dp(52)));

        LinearLayout headerText = new LinearLayout(this);
        headerText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams headerTextParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        headerTextParams.leftMargin = dp(12);
        header.addView(headerText, headerTextParams);

        TextView nameView = new TextView(this);
        nameView.setText(display.name);
        nameView.setTextSize(22f);
        nameView.setTextColor(getColor(R.color.text_primary));
        nameView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        headerText.addView(nameView);

        TextView pkgView = new TextView(this);
        pkgView.setText(display.subtitle);
        pkgView.setTextSize(12f);
        pkgView.setTextColor(getColor(R.color.text_secondary));
        pkgView.setPadding(0, dp(2), 0, 0);
        headerText.addView(pkgView);

        // 不显示「实现：…」说明（按用户批注移除；头部只保留图标 + 名称 + 包名 · 开关数）
        mContent.addView(header, rowParams(dp(2)));

        // 总开关关闭提示
        if (!mPrefs.getBoolean(ModuleInfo.KEY_ENABLED, false)) {
            LinearLayout warnCard = addCard(mContent, dp(12));
            TextView warn = new TextView(this);
            warn.setText(R.string.settings_scope_master_off);
            warn.setTextSize(12.5f);
            warn.setTextColor(getColor(R.color.warn));
            warn.setLineSpacing(dp(2), 1f);
            warnCard.addView(warn);
        }

        // 该应用的适用开关（只写当前作用域的 scoped key）
        LinearLayout featureCard = addCard(mContent, dp(12));
        addCardTitle(featureCard, getString(R.string.settings_scope_current_group, display.name));
        String[] keys = ModuleInfo.featureKeysForScope(scopePackage);
        for (int i = 0; i < keys.length; i++) {
            String key = keys[i];
            addFeature(featureCard, key, featureTitleRes(key), featureDescRes(key),
                    i == keys.length - 1, scopePackage);
        }
        syncFeatureEnabled();

        // 底部返回
        TextView backBottom = new TextView(this);
        backBottom.setText(R.string.settings_back_to_apps_bottom);
        backBottom.setTextSize(14f);
        backBottom.setTextColor(getColor(R.color.accent));
        backBottom.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        backBottom.setGravity(Gravity.CENTER);
        backBottom.setBackgroundResource(R.drawable.app_row_bg);
        backBottom.setPadding(dp(12), dp(12), dp(12), dp(12));
        backBottom.setClickable(true);
        backBottom.setFocusable(true);
        backBottom.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showHomePage();
            }
        });
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backParams.topMargin = dp(16);
        mContent.addView(backBottom, backParams);

        scrollToTop();
    }

    // ------------------------------------------------------------------
    // 应用显示信息（图标 / 名称 / 包名等）
    // ------------------------------------------------------------------

    /** 首页/应用页展示用信息：优先系统已安装应用的图标与名称，未安装时用内置兜底。 */
    private static final class ScopeDisplay {
        String name;
        String subtitle;
        Drawable icon;
        boolean installed;
    }

    private ScopeDisplay resolveScopeDisplay(String scopePackage) {
        ScopeDisplay display = new ScopeDisplay();
        display.name = scopeAppName(scopePackage);
        display.installed = false;
        display.icon = null;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(scopePackage, 0);
            if (info != null) {
                display.installed = true;
                CharSequence label = pm.getApplicationLabel(info);
                if (label != null) {
                    String text = label.toString().trim();
                    if (text.length() > 0) {
                        display.name = text;
                    }
                }
                Drawable icon = pm.getApplicationIcon(info);
                if (icon != null) {
                    display.icon = icon;
                }
            }
        } catch (Throwable ignored) {
            // 未安装或包不可见（manifest 已声明 <queries>；未安装时走兜底）
        }
        if (display.icon == null) {
            try {
                display.icon = getResources().getDrawable(R.mipmap.ic_launcher, getTheme());
            } catch (Throwable ignored) {
                // 极端情况下无图标，仍显示文字
            }
        }
        String subtitle = getString(R.string.settings_app_row_subtitle, scopePackage,
                ModuleInfo.featureKeysForScope(scopePackage).length);
        if (!display.installed) {
            subtitle = subtitle + " · " + getString(R.string.settings_app_not_installed);
        }
        display.subtitle = subtitle;
        return display;
    }

    // ------------------------------------------------------------------
    // 开关行与通用视图
    // ------------------------------------------------------------------

    private void syncFeatureEnabled() {
        boolean enabled = mPrefs.getBoolean(ModuleInfo.KEY_ENABLED, false);
        for (Switch sw : mFeatureSwitches) {
            sw.setEnabled(enabled);
            sw.setAlpha(enabled ? 1f : 0.45f);
        }
    }

    private void addFeature(LinearLayout card, final String key, int titleRes, int descRes,
                            boolean last, final String scopePackage) {
        final boolean experimental = isExperimentalFeature(key);
        final boolean hasDesc = descRes != 0;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(hasDesc ? 12 : 14), 0, dp(hasDesc ? 10 : 14));

        LinearLayout textBlock = new LinearLayout(this);
        textBlock.setOrientation(LinearLayout.VERTICAL);
        row.addView(textBlock, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 标题行：标题（可换行）+ 可选「实验性」小标签（靠右、贴近开关）
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        textBlock.addView(titleRow);

        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextSize(15f);
        title.setTextColor(getColor(R.color.text_primary));
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (experimental) {
            TextView tag = new TextView(this);
            tag.setText(R.string.settings_experimental_tag);
            tag.setTextSize(10.5f);
            tag.setTextColor(getColor(R.color.warn));
            tag.setBackgroundResource(R.drawable.experimental_tag_bg);
            tag.setPadding(dp(6), dp(1), dp(6), dp(1));
            tag.setSingleLine(true);
            LinearLayout.LayoutParams tagParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tagParams.leftMargin = dp(6);
            tagParams.rightMargin = dp(2);
            titleRow.addView(tag, tagParams);
        }

        if (hasDesc) {
            TextView desc = new TextView(this);
            desc.setText(descRes);
            desc.setTextSize(12.5f);
            desc.setTextColor(getColor(R.color.text_secondary));
            desc.setLineSpacing(dp(2), 1f);
            desc.setPadding(0, dp(4), dp(10), 0);
            textBlock.addView(desc);
        }

        // 按作用域存储：featureKey@packageName；修改只影响当前应用，互不影响。
        final String scopedKey = ModuleInfo.scopedFeatureKey(key, scopePackage);
        Switch sw = newSwitch(titleRes);
        if (experimental) {
            sw.setContentDescription(getString(titleRes) + "（"
                    + getString(R.string.settings_experimental_tag) + "）");
        }
        sw.setChecked(isFeatureChecked(key, scopePackage));
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                mPrefs.edit().putBoolean(scopedKey, isChecked).commit();
            }
        });
        row.addView(sw);
        mFeatureSwitches.add(sw);
        card.addView(row);

        if (!last) {
            View divider = new View(this);
            divider.setBackgroundColor(getColor(R.color.divider));
            card.addView(divider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.7f))));
        }
    }

    /**
     * 标题旁带「实验性」标签的功能：移除强制更新 / 后台保活 / 卡顿时保持画质增强 /
     * 强制显示画质增强开关 / 恢复云·绝区零排队通道选择。
     */
    private boolean isExperimentalFeature(String key) {
        return ModuleInfo.KEY_REMOVE_FORCE_UPDATE.equals(key)
                || ModuleInfo.KEY_BACKGROUND_KEEPALIVE.equals(key)
                || ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT.equals(key)
                || ModuleInfo.KEY_VIDEO_ENHANCE_KEEP.equals(key)
                || ModuleInfo.KEY_VIDEO_ENHANCE_SHOW.equals(key)
                || ModuleInfo.KEY_ZZZ_QUEUE_CHOICE.equals(key);
    }

    /** 读取当前作用域的开关值：优先 scoped key；首次打开已由 ensureDefaults 落盘，这里保留旧全局 key 兜底。 */
    private boolean isFeatureChecked(String key, String scopePackage) {
        String scoped = ModuleInfo.scopedFeatureKey(key, scopePackage);
        if (mPrefs.contains(scoped)) {
            return mPrefs.getBoolean(scoped, false);
        }
        if (mPrefs.contains(key)) {
            return mPrefs.getBoolean(key, false);
        }
        // 默认全部关闭（false）；总开关同理
        return false;
    }

    private void addInfoCard(int topMargin, int titleRes, int bodyRes, float bodySize) {
        LinearLayout card = addCard(mContent, topMargin);
        addCardTitle(card, getString(titleRes));
        TextView body = new TextView(this);
        body.setText(bodyRes);
        body.setTextSize(bodySize);
        body.setTextColor(getColor(R.color.text_secondary));
        body.setLineSpacing(dp(2), 1f);
        body.setPadding(0, dp(10), 0, 0);
        card.addView(body);
    }

    private String scopeAppName(String scopePackage) {
        if (ModuleInfo.MIHOYO_CLOUD_YS_PACKAGE.equals(scopePackage)) {
            return getString(R.string.scope_label_ys);
        }
        if (ModuleInfo.MIHOYO_CLOUD_HKRPG_PACKAGE.equals(scopePackage)) {
            return getString(R.string.scope_label_hkrpg);
        }
        if (ModuleInfo.MIHOYO_CLOUD_NAP_PACKAGE.equals(scopePackage)) {
            return getString(R.string.scope_label_nap);
        }
        if (ModuleInfo.ENDFIELD_PACKAGE.equals(scopePackage)) {
            return getString(R.string.scope_label_endfield);
        }
        if (ModuleInfo.MIYOUSHE_PACKAGE.equals(scopePackage)) {
            return getString(R.string.scope_label_miyoushe);
        }
        return scopePackage;
    }

    private int featureTitleRes(String key) {
        if (ModuleInfo.KEY_MOBILE_NETWORK_TOAST.equals(key)) {
            return R.string.settings_feature_mobile_network_toast_title;
        }
        if (ModuleInfo.KEY_INSTANT_LAUNCH.equals(key)) {
            return R.string.settings_feature_instant_launch_title;
        }
        if (ModuleInfo.KEY_REMOVE_NETWORK_CHECK.equals(key)) {
            return R.string.settings_feature_remove_network_check_title;
        }
        if (ModuleInfo.KEY_REMOVE_PERF_WARNINGS.equals(key)) {
            return R.string.settings_feature_remove_perf_warnings_title;
        }
        if (ModuleInfo.KEY_REMOVE_FORCE_UPDATE.equals(key)) {
            return R.string.settings_feature_remove_force_update_title;
        }
        if (ModuleInfo.KEY_BACKGROUND_KEEPALIVE.equals(key)) {
            return R.string.settings_feature_background_keepalive_title;
        }
        if (ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT.equals(key)) {
            return R.string.settings_feature_remove_idle_disconnect_title;
        }
        if (ModuleInfo.KEY_VIDEO_ENHANCE_KEEP.equals(key)) {
            return R.string.settings_feature_video_enhance_keep_title;
        }
        if (ModuleInfo.KEY_VIDEO_ENHANCE_SHOW.equals(key)) {
            return R.string.settings_feature_video_enhance_show_title;
        }
        if (ModuleInfo.KEY_ZZZ_QUEUE_CHOICE.equals(key)) {
            return R.string.settings_feature_zzz_queue_choice_title;
        }
        if (ModuleInfo.KEY_MIYOUSHE_ALLOW_CLOUD_LINKS.equals(key)) {
            return R.string.settings_feature_miyoushe_allow_cloud_links_title;
        }
        return R.string.app_name;
    }

    private int featureDescRes(String key) {
        if (ModuleInfo.KEY_MOBILE_NETWORK_TOAST.equals(key)) {
            // 精简文案：该功能不显示描述行（按用户批注移除）
            return 0;
        }
        if (ModuleInfo.KEY_INSTANT_LAUNCH.equals(key)) {
            return R.string.settings_feature_instant_launch_desc;
        }
        if (ModuleInfo.KEY_REMOVE_NETWORK_CHECK.equals(key)) {
            return R.string.settings_feature_remove_network_check_desc;
        }
        if (ModuleInfo.KEY_REMOVE_PERF_WARNINGS.equals(key)) {
            return R.string.settings_feature_remove_perf_warnings_desc;
        }
        if (ModuleInfo.KEY_REMOVE_FORCE_UPDATE.equals(key)) {
            return R.string.settings_feature_remove_force_update_desc;
        }
        if (ModuleInfo.KEY_BACKGROUND_KEEPALIVE.equals(key)) {
            return R.string.settings_feature_background_keepalive_desc;
        }
        if (ModuleInfo.KEY_REMOVE_IDLE_DISCONNECT.equals(key)) {
            return R.string.settings_feature_remove_idle_disconnect_desc;
        }
        if (ModuleInfo.KEY_VIDEO_ENHANCE_KEEP.equals(key)) {
            return R.string.settings_feature_video_enhance_keep_desc;
        }
        if (ModuleInfo.KEY_VIDEO_ENHANCE_SHOW.equals(key)) {
            return R.string.settings_feature_video_enhance_show_desc;
        }
        if (ModuleInfo.KEY_ZZZ_QUEUE_CHOICE.equals(key)) {
            return R.string.settings_feature_zzz_queue_choice_desc;
        }
        if (ModuleInfo.KEY_MIYOUSHE_ALLOW_CLOUD_LINKS.equals(key)) {
            return R.string.settings_feature_miyoushe_allow_cloud_links_desc;
        }
        return 0;
    }

    private Switch newSwitch(int contentDescriptionRes) {
        Switch sw = new Switch(this);
        sw.setShowText(false);
        sw.setContentDescription(getString(contentDescriptionRes));
        return sw;
    }

    private LinearLayout addCard(LinearLayout parent, int topMargin) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.card_bg);
        int pad = dp(16);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        parent.addView(card, lp);
        return card;
    }

    private void addCardTitle(LinearLayout card, String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(15f);
        view.setTextColor(getColor(R.color.text_primary));
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        card.addView(view);
    }

    private LinearLayout.LayoutParams rowParams(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        return lp;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
