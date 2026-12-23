/*
 * SettingsEnhance — 作业帮设置增强（LSPosed 模块）
 * Copyright (C) 2026 SettingsEnhance authors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.zyb.padtoolbox;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 应用抽屉。
 *
 * <p><b>视觉与交互对齐 AOSP Launcher3 的 All Apps：</b>全屏铺满、没有外边距和圆角、
 * 没有标题栏和「完成」按钮，顶部一条搜索栏，内容靠 {@code translationY} 从屏幕底部
 * 推上来——和 AOSP {@code AllAppsTransitionController.setProgress()} 一致：
 * <pre>
 * public void setProgress(float progress) {
 *     mProgress = progress;
 *     mAppsView.setTranslationY(mShiftRange * progress);  // mShiftRange = 屏高
 * }
 * </pre>
 * 关闭方式也和 AOSP 一样：返回键，或在列表滚到顶时继续下拉。
 *
 * <p><b>现在只是兜底：</b>作业帮删掉的那些原生 AllApps 代码已经由
 * {@code LauncherHook#hookNativeAllApps} 逐处补回（解除 {@code setVisibility}
 * 写死的 GONE、补 {@code onFinishInflate} 里的 {@code rebindAdapters}、
 * 补 {@code setupHeader}、补 {@code AllAppsTransitionController} 的
 * {@code setTranslationY}/{@code setAlphas}/动画，并把 controller 加回状态处理器），
 * 日常打开抽屉走的是原生 {@code LauncherState.ALL_APPS}，支持原生长按拖拽到桌面。
 * 只有原生入口失败时（比如类找不到）才回退到这里自绘的抽屉。
 *
 * <p>只用 framework 控件（{@code GridView}），不碰 launcher 的类加载器。
 */
public final class AppDrawer {

    private static final Map<Activity, FrameLayout> SHOWN = new WeakHashMap<>();

    /** 格子目标宽度（dp），用来算列数；AOSP 走 DeviceProfile，这里按屏宽自适应。 */
    private static final int CELL_TARGET_DP = 124;
    private static final int CELL_HEIGHT_DP = 116;
    private static final int ICON_DP = 52;
    private static final int SEARCH_HEIGHT_DP = 46;

    private static final List<AppEntry> ALL = new ArrayList<>();
    private static boolean sLoaded;

    private AppDrawer() {
    }

    // ------------------------------------------------------------------ 数据

    static final class AppEntry {
        final String label;
        final String pkg;
        final String cls;
        final Drawable icon;

        AppEntry(String label, String pkg, String cls, Drawable icon) {
            this.label = label;
            this.pkg = pkg;
            this.cls = cls;
            this.icon = icon;
        }
    }

    /** 枚举所有可从桌面启动的应用，按中文拼音排序（AOSP 用 AlphabeticalAppsList）。 */
    private static void ensureLoaded(Context ctx) {
        if (sLoaded) {
            return;
        }
        sLoaded = true;
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
            List<AppEntry> out = new ArrayList<>(list.size());
            for (ResolveInfo ri : list) {
                if (ri.activityInfo == null) {
                    continue;
                }
                CharSequence lbl = ri.loadLabel(pm);
                Drawable icon;
                try {
                    icon = ri.loadIcon(pm);
                } catch (Throwable t) {
                    icon = pm.getDefaultActivityIcon();
                }
                out.add(new AppEntry(
                        lbl == null ? ri.activityInfo.packageName : lbl.toString(),
                        ri.activityInfo.packageName,
                        ri.activityInfo.name,
                        icon));
            }
            final Collator collator = Collator.getInstance(Locale.CHINA);
            Collections.sort(out, new Comparator<AppEntry>() {
                @Override
                public int compare(AppEntry a, AppEntry b) {
                    return collator.compare(a.label, b.label);
                }
            });
            ALL.clear();
            ALL.addAll(out);
        } catch (Throwable t) {
            SafeHook.log("枚举应用失败: " + t);
        }
    }

    // ------------------------------------------------------------------ 状态

    public static boolean isShowing(Activity activity) {
        FrameLayout v = SHOWN.get(activity);
        return v != null && v.getParent() != null;
    }

    public static boolean dismiss(Activity activity) {
        final FrameLayout root = SHOWN.remove(activity);
        if (root == null) {
            return false;
        }
        int h = activity.getResources().getDisplayMetrics().heightPixels;
        root.animate().translationY(h).setDuration(200)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        ViewGroup parent = (ViewGroup) root.getParent();
                        if (parent != null) {
                            parent.removeView(root);
                        }
                    }
                }).start();
        return true;
    }

    /** 立刻移除，不做动画（Activity 销毁等场景）。 */
    public static void dismissNow(Activity activity) {
        FrameLayout root = SHOWN.remove(activity);
        if (root == null) {
            return;
        }
        ViewGroup parent = (ViewGroup) root.getParent();
        if (parent != null) {
            parent.removeView(root);
        }
    }

    // ------------------------------------------------------------------ 显示

    public static void show(final Activity activity) {
        if (activity == null || isShowing(activity)) {
            return;
        }
        ensureLoaded(activity);
        final boolean night = isNight(activity);
        final float d = activity.getResources().getDisplayMetrics().density;
        final int screenH = activity.getResources().getDisplayMetrics().heightPixels;

        // 根容器就是抽屉本体：全屏，从屏幕底部推上来。
        final FrameLayout root = new FrameLayout(activity);
        root.setClickable(true);

        // 背景分层（从底到顶）：系统壁纸 → 纯色遮罩（alpha 跟随不透明度滑块）→ 搜索栏/网格。
        // 抽屉自己画系统壁纸，而不是靠 root 透明去露 decorView 下层，避免把桌面图标、
        // 通知横幅等「后面所有东西」一起透出来。滑块 0% 只露清晰壁纸，100% 纯色。
        final int base = night ? 0xFF1B1C1E : 0xFFF2F3F5;
        final boolean transparent = Config.sysBool(activity, "se_scrim_transparent", true);
        boolean hasWallpaper = false;
        if (transparent) {
            try {
                Drawable wp = android.app.WallpaperManager.getInstance(activity).getDrawable();
                if (wp != null) {
                    ImageView bg = new ImageView(activity);
                    bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    bg.setImageDrawable(wp);
                    root.addView(bg, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
                    View scrim = new View(activity);
                    scrim.setBackgroundColor(base);
                    scrim.setAlpha(opacityFraction(activity));
                    root.addView(scrim, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
                    hasWallpaper = true;
                }
            } catch (Throwable t) {
                SafeHook.log("读取系统壁纸失败: " + t);
            }
        }
        if (!hasWallpaper) {
            // 开关关闭或取不到系统壁纸：不透明纯色。
            root.setBackgroundColor(base);
        }

        final LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int[] insets = systemInsets(activity);
        panel.setPadding(0, insets[0], 0, insets[1]);

        // ---------------- 顶部搜索栏（AOSP 的 search_container_all_apps）
        FrameLayout searchWrap = new FrameLayout(activity);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (SEARCH_HEIGHT_DP * d));
        int side = (int) (10 * d);
        wlp.setMargins(side, (int) (8 * d), side, (int) (6 * d));
        panel.addView(searchWrap, wlp);

        final EditText search = new EditText(activity);
        search.setSingleLine(true);
        search.setTextSize(15);
        search.setHint("搜索应用");
        search.setGravity(Gravity.CENTER_VERTICAL);
        search.setHintTextColor(night ? 0xFF9AA0A6 : 0xFF80868B);
        search.setTextColor(night ? 0xFFF1F3F4 : 0xFF202124);
        search.setBackground(roundRect(night ? 0xFF303134 : 0xFFE6E8EB, SEARCH_HEIGHT_DP * d / 2));
        search.setPadding((int) (18 * d), 0, (int) (18 * d), 0);
        search.setIncludeFontPadding(false);
        searchWrap.addView(search, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------------- 应用网格
        final DrawerGrid grid = new DrawerGrid(activity);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth((int) (CELL_TARGET_DP * d));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setVerticalSpacing((int) (4 * d));
        grid.setHorizontalSpacing(0);
        grid.setPadding((int) (8 * d), (int) (2 * d), (int) (8 * d), (int) (16 * d));
        grid.setClipToPadding(false);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(0x00000000));
        grid.setFastScrollEnabled(true);
        grid.setVerticalScrollBarEnabled(false);
        panel.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final AppAdapter adapter = new AppAdapter(activity, night, d);
        grid.setAdapter(adapter);
        grid.setOnSwipeDownListener(new DrawerGrid.OnSwipeDownListener() {
            @Override
            public void onSwipeDown() {
                dismiss(activity);
            }
        });

        grid.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                launch(activity, (AppEntry) adapter.getItem(position));
            }
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                SafeHook.log("搜索框变化: \"" + s + "\"");
                adapter.filter(s == null ? "" : s.toString());
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        SafeHook.log("搜索监听已挂上");

        ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
        decor.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        SHOWN.put(activity, root);

        // 进场：和 AOSP 一样从屏幕底部推上来（translationY: 屏高 -> 0），
        // 桌面同时淡出，形成 AOSP 那种「抽屉盖住桌面」的观感。
        // 进场：和 AOSP 一样从屏幕底部推上来（translationY: 屏高 -> 0）。
        // 抽屉本身是全屏不透明的，推上来之后自然盖住桌面，所以不去改桌面的 alpha——
        // 实测动 Workspace/Hotseat 的透明度会连带触发作业帮通知监听线程的
        // SecurityException（launcher-loader 崩），没必要为了一点视差付这个代价。
        root.setTranslationY(screenH);
        root.animate().translationY(0f).setDuration(260)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        SafeHook.log("应用抽屉已打开，共 " + ALL.size() + " 个应用");
    }

    // ------------------------------------------------------------------ 工具

    private static void launch(Activity activity, AppEntry e) {
        try {
            Intent it = new Intent(Intent.ACTION_MAIN);
            it.addCategory(Intent.CATEGORY_LAUNCHER);
            it.setComponent(new ComponentName(e.pkg, e.cls));
            it.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            dismiss(activity);
            activity.startActivity(it);
        } catch (Throwable t) {
            SafeHook.log("启动 " + e.pkg + " 失败: " + t);
        }
    }

    /**
     * 抽屉壁纸之上纯色遮罩的不透明度（0 = 完全透明只露壁纸，1 = 纯色全盖住），
     * 跟随模块里「背景不透明度」滑块（{@code se_scrim_opacity}，0~100）。
     */
    private static float opacityFraction(Activity activity) {
        int op = Config.sysInt(activity, "se_scrim_opacity", 0);
        if (op < 0) {
            op = 0;
        } else if (op > 100) {
            op = 100;
        }
        return op / 100f;
    }

    private static GradientDrawable roundRect(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(radius);
        g.setColor(color);
        return g;
    }

    /** 返回 {top, bottom} 系统栏高度，用来给全屏内容留出安全区。 */
    private static int[] systemInsets(Activity activity) {
        int top = 0;
        int bottom = 0;
        try {
            WindowInsets in = activity.getWindow().getDecorView().getRootWindowInsets();
            if (in != null) {
                top = in.getSystemWindowInsetTop();
                bottom = in.getSystemWindowInsetBottom();
            }
        } catch (Throwable ignored) {
        }
        if (top == 0) {
            int id = activity.getResources().getIdentifier(
                    "status_bar_height", "dimen", "android");
            if (id > 0) {
                top = activity.getResources().getDimensionPixelSize(id);
            }
        }
        return new int[]{top, bottom};
    }

    private static boolean isNight(Context ctx) {
        try {
            int mode = android.content.res.Resources.getSystem().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            return mode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 下拉关闭

    /**
     * AOSP 的关闭手势：列表已经滚到顶时继续下拉就收起抽屉
     * （{@code AllAppsSwipeController} 里那段 {@code canInterceptScroll}）。
     *
     * <p>判定放在 {@code dispatchTouchEvent} 而不是 {@code onInterceptTouchEvent}：
     * GridView 的 DOWN 没有子视图接手时会落到自己的 {@code onTouchEvent}，
     * 此后 {@code ViewGroup} 认为「没有 child touch target」，
     * <b>后续 MOVE 不再回调 {@code onInterceptTouchEvent}</b>，判定永远等不到 MOVE。
     */
    private static final class DrawerGrid extends GridView {
        interface OnSwipeDownListener {
            void onSwipeDown();
        }

        private OnSwipeDownListener listener;
        private float downY;
        private boolean swiping;

        DrawerGrid(Context ctx) {
            super(ctx);
        }

        void setOnSwipeDownListener(OnSwipeDownListener l) {
            this.listener = l;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY = ev.getY();
                    swiping = true;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (swiping && listener != null && atTop()
                            && ev.getY() - downY > 90 * getDensity()) {
                        swiping = false;
                        listener.onSwipeDown();
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    swiping = false;
                    break;
                default:
                    break;
            }
            return super.dispatchTouchEvent(ev);
        }

        private boolean atTop() {
            if (getChildCount() == 0) {
                return true;
            }
            return getFirstVisiblePosition() == 0
                    && getChildAt(0).getTop() >= getPaddingTop();
        }

        private float getDensity() {
            return getResources().getDisplayMetrics().density;
        }
    }

    // ------------------------------------------------------------------ 适配器

    private static final class AppAdapter extends BaseAdapter {
        private final Context ctx;
        private final boolean night;
        private final float d;
        private final List<AppEntry> items = new ArrayList<>();

        AppAdapter(Context ctx, boolean night, float d) {
            this.ctx = ctx;
            this.night = night;
            this.d = d;
            filter("");
        }

        void filter(String q) {
            String query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
            items.clear();
            if (TextUtils.isEmpty(query)) {
                items.addAll(ALL);
            } else {
                for (AppEntry e : ALL) {
                    if (e.label.toLowerCase(Locale.ROOT).contains(query)
                            || e.pkg.toLowerCase(Locale.ROOT).contains(query)) {
                        items.add(e);
                    }
                }
            }
            SafeHook.log("应用抽屉过滤 q=\"" + query + "\" -> " + items.size() + "/" + ALL.size());
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            if (convertView instanceof LinearLayout) {
                cell = (LinearLayout) convertView;
            } else {
                cell = new LinearLayout(ctx);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(0, (int) (10 * d), 0, (int) (8 * d));
                cell.setLayoutParams(new AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, (int) (CELL_HEIGHT_DP * d)));

                ImageView icon = new ImageView(ctx);
                cell.addView(icon, new LinearLayout.LayoutParams(
                        (int) (ICON_DP * d), (int) (ICON_DP * d)));

                TextView label = new TextView(ctx);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setTextSize(12);
                label.setGravity(Gravity.CENTER);
                label.setIncludeFontPadding(false);
                label.setTextColor(night ? 0xFFE8EAED : 0xFF3C4043);
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                llp.topMargin = (int) (8 * d);
                llp.leftMargin = (int) (2 * d);
                llp.rightMargin = (int) (2 * d);
                cell.addView(label, llp);
            }
            AppEntry e = items.get(position);
            ((ImageView) cell.getChildAt(0)).setImageDrawable(e.icon);
            ((TextView) cell.getChildAt(1)).setText(e.label);
            return cell;
        }
    }
}
