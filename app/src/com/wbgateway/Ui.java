package com.wbgateway;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.animation.AnimationUtils;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 视觉设计系统：色彩、surface、字体层级、图标、按钮、微组件。
 *
 * <h3>为什么全部手写</h3>
 *
 * 这个 APK 走「SDK 工具链直编」（不用 Gradle），任何第三方依赖（Material
 * Components）都要手工凑 AAR，得不偿失。纯 framework 的 Drawable + Canvas
 * 已经够做出成体系、有质感的界面 —— 关键不在库，而在**规则是否统一**。
 *
 * <h3>质感从哪来（这一版的核心）</h3>
 *
 * 深色界面「高级」与「廉价」的差别几乎只在四件事上，这里逐条落成规则：
 *
 * <ol>
 *   <li><b>表面要有光的方向感</b>：卡片不是一块平色，而是自上而下微渐变的
 *       surface（{@link #SURFACE_TOP} → {@link #SURFACE_BOT}），顶部再压一条
 *       1px 的高光丝（{@link Surface}）。所有光源默认在上方，任何反转都会
 *       让界面「一眼假」。</li>
 *   <li><b>层级靠明度差，不靠描边</b>：背景 {@link #BG} &lt; 凹陷面
 *       {@link #SUNKEN} &lt; 卡片 {@link #SURFACE_TOP}。原来所有区块都靠
 *       1px 描边区分，结果是一堆同样重要的框，眼睛不知道先看哪。</li>
 *   <li><b>字号对比要拉开</b>：指标数字用 26–30sp 细体（{@link #metric}），
 *       卡片标题 15sp，说明 11.5sp。中间档位越少，层级越清楚 ——
 *       原来 12/13/14/15/18 五档挤在一起，等于没有层级。</li>
 *   <li><b>颜色只做语义</b>：强调色只出现在「可操作」与「状态」上，
 *       装饰一概不用彩色。彩色一多，深色界面立刻变成工具仪表盘。</li>
 * </ol>
 *
 * <h3>用法</h3>
 *
 * 页面只做**组合**：{@link #card} / {@link #inset} / {@link #tile} 是容器，
 * {@link #display} / {@link #title} / {@link #body} / {@link #caption} /
 * {@link #metric} 是字，{@link #button} / {@link #linkButton} / {@link #pill}
 * 是控件。不要在页面里自己 new LinearLayout 再设背景 —— 那正是「这张卡看起来
 * 比旁边那张圆一点」的来源。
 */
public final class Ui {

    // -----------------------------------------------------------------------
    // 色彩
    // -----------------------------------------------------------------------

    /** 页面最底色（近黑，带一点冷调）。 */
    public static final int BG = 0xFF070A0F;
    /** 页面顶部（给根视图做微渐变，避免整屏死黑）。 */
    public static final int BG_TOP = 0xFF0C1219;

    /** 卡片表面的渐变上端（受光面）。 */
    public static final int SURFACE_TOP = 0xFF171E29;
    /** 卡片表面的渐变下端（背光面）。 */
    public static final int SURFACE_BOT = 0xFF10161E;
    /** 卡片平色（对话框、导航条等不需要渐变的表面）。 */
    public static final int CARD = 0xFF131A23;
    /** 凹陷面：卡片内部的次级区块（比卡片**更暗**，不是更亮）。 */
    public static final int SUNKEN = 0xFF0B1017;
    /** 内嵌面板的兼容别名（旧代码仍在使用）。 */
    public static final int CARD_ALT = SUNKEN;

    /** 描边（极低对比，只负责「切一下」，不负责「区分」）。 */
    public static final int BORDER = 0xFF212B38;
    /** 更淡的分隔线。 */
    public static final int HAIRLINE = 0x14FFFFFF;

    /** 主文字。 */
    public static final int TEXT = 0xFFF2F6FA;
    /** 次要文字。 */
    public static final int MUTED = 0xFF98A6B6;
    /** 三级文字 / 占位。 */
    public static final int DIM = 0xFF5E6C7C;

    /** 主强调：靛蓝，用于「可操作」。 */
    public static final int BLUE = 0xFF6E8BFF;
    /** 次强调：青，用于「防护 / 信息」。 */
    public static final int CYAN = 0xFF35E0C5;
    /** 成功 / 运行中。 */
    public static final int GREEN = 0xFF3DDC84;
    /** 警告 / 冷却 / 待处理。 */
    public static final int YELLOW = 0xFFF5B441;
    /** 危险 / 停止 / 风控。 */
    public static final int RED = 0xFFFF6B7A;
    /** 辅助强调（渠道、档位徽标）。 */
    public static final int PURPLE = 0xFFB08CFF;

    /** 防护强调的浅色底。 */
    public static final int CYAN_SOFT = 0x2235E0C5;

    /** 主按钮渐变（青绿 → 青）。深色字压在上面，对比度 9:1。 */
    private static final int[] GRAD_PRIMARY = {0xFF22D3A8, 0xFF12BFD6};
    /** 品牌标识渐变（靛蓝 → 青）。 */
    private static final int[] GRAD_BRAND = {0xFF6E8BFF, 0xFF35E0C5};

    // -----------------------------------------------------------------------
    // 图标
    // -----------------------------------------------------------------------

    public static final int ICON_HOME = 1;
    public static final int ICON_USER = 2;
    public static final int ICON_LAYERS = 3;
    public static final int ICON_SHIELD = 4;
    public static final int ICON_GEAR = 5;
    public static final int ICON_COPY = 6;
    public static final int ICON_CHECK = 7;
    public static final int ICON_CHEVRON = 8;
    public static final int ICON_PLUS = 9;
    public static final int ICON_REFRESH = 10;
    public static final int ICON_BOLT = 11;
    public static final int ICON_LOCK = 12;
    public static final int ICON_INFO = 13;
    public static final int ICON_WARN = 14;
    /** 终端 / 日志。 */
    public static final int ICON_TERMINAL = 15;
    /** 波形 / 活跃度。 */
    public static final int ICON_PULSE = 16;
    /** 地表 / 网络。 */
    public static final int ICON_GLOBE = 17;
    /** 时钟。 */
    public static final int ICON_CLOCK = 18;
    /** 播放（启动）。 */
    public static final int ICON_PLAY = 19;
    /** 方块（停止）。 */
    public static final int ICON_STOP = 20;
    /** 拖拽把手（六点阵列）。 */
    public static final int ICON_GRIP = 21;

    private Ui() {
    }

    /** dp → px。 */
    public static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 半透明底：把颜色压到指定 alpha（0x00–0xFF）。 */
    public static int alpha(int color, int a) {
        return (color & 0x00FFFFFF) | (a << 24);
    }

    /** 按比例混合两个颜色（t=0 取 a，t=1 取 b）。 */
    public static int mix(int a, int b, float t) {
        float u = 1f - t;
        int r = (int) (((a >> 16) & 0xFF) * u + ((b >> 16) & 0xFF) * t);
        int g = (int) (((a >> 8) & 0xFF) * u + ((b >> 8) & 0xFF) * t);
        int bl = (int) ((a & 0xFF) * u + (b & 0xFF) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    // -----------------------------------------------------------------------
    // 表面（surface）
    // -----------------------------------------------------------------------

    /**
     * 圆角矩形表面：自上而下的微渐变 + 顶部高光丝 + 极淡描边。
     *
     * <p>这是整个界面的「材质」。{@link #card} / {@link #inset} / {@link #tile}
     * 都是它的不同参数组合，所以它们看起来才像同一个产品。
     */
    public static Drawable surface(Context c, int top, int bottom, int strokeColor,
                                   int radiusDp, int glowColor) {
        return new Surface(top, bottom, strokeColor,
                dp(c, radiusDp), dp(c, 1), dp(c, 0.8f), glowColor);
    }

    /** 纯平色圆角矩形（可带描边）。 */
    public static GradientDrawable roundRect(int fill, float radiusPx, int strokeColor, float strokeWidthPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0) d.setStroke((int) strokeWidthPx, strokeColor);
        return d;
    }

    /** 线性渐变圆角矩形（可选描边）。 */
    public static GradientDrawable roundRectGrad(int colorA, int colorB, float radiusPx,
                                                 int strokeColor, float strokeWidthPx) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{colorA, colorB});
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0) d.setStroke((int) strokeWidthPx, strokeColor);
        return d;
    }

    /** 圆形背景（状态点 / 字母徽标用）。 */
    public static GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    /** 根视图背景：从上方一点点冷光过渡到近黑，避免整屏死黑。 */
    public static Drawable pageBackground(Context c) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG});
        return d;
    }

    /**
     * 给控件加点击涟漪（有反馈才「像 App」）。
     *
     * <p>只对**已有背景**的视图调用；掩码用同圆角矩形，涟漪不会溢出圆角。
     */
    public static void tap(View v, float radiusDp) {
        Drawable bg = v.getBackground();
        Context c = v.getContext();
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setCornerRadius(dp(c, radiusDp));
        mask.setColor(0xFFFFFFFF);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1AFFFFFF), bg, mask));
    }

    /**
     * 卡片容器：圆角 20dp、自上而下微渐变、顶部高光、底部间距 12dp。
     *
     * <p>圆角从这个版本的 14 提到 20：深色界面上圆角越大越「软」，
     * 14 会让卡片显得像早期的工具面板。
     */
    public static LinearLayout card(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(c, 18);
        box.setPadding(pad, pad, pad, pad);
        box.setBackground(surface(c, SURFACE_TOP, SURFACE_BOT, BORDER, 20, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 12);
        box.setLayoutParams(lp);
        return box;
    }

    /** 卡片内的凹陷面板（比卡片暗一档，用于清单 / 控制台 / 输入区）。 */
    public static LinearLayout inset(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(c, 14);
        box.setPadding(pad, dp(c, 12), pad, dp(c, 12));
        box.setBackground(surface(c, 0xFF0C121A, 0xFF090D14, BORDER, 14, 0));
        return box;
    }

    /** 指标小格（在卡片里并排三个）：更暗的底 + 大数字，读起来像仪表盘。 */
    public static LinearLayout tile(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(c, 12);
        box.setPadding(pad, dp(c, 11), pad, dp(c, 11));
        box.setBackground(surface(c, 0xFF141B25, 0xFF0E141B, alpha(0xFFFFFFFF, 0x0A), 14, 0));
        return box;
    }

    // -----------------------------------------------------------------------
    // 字体层级
    // -----------------------------------------------------------------------

    private static Typeface regular(Context c) {
        return Typeface.create("sans-serif", Typeface.NORMAL);
    }

    private static Typeface medium(Context c) {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    private static Typeface light(Context c) {
        return Typeface.create("sans-serif-light", Typeface.NORMAL);
    }

    /** 页面大标题：30sp 细体、负字距 —— 大而轻，是「高级感」最便宜的一招。 */
    public static TextView display(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(TEXT);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        v.setTypeface(light(c));
        v.setLetterSpacing(-0.02f);
        v.setIncludeFontPadding(false);
        v.setGravity(Gravity.START);
        return v;
    }

    /** 指标数字：26sp 细体、负字距。数字跳动时基线不抖。 */
    public static TextView metric(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(TEXT);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        v.setTypeface(light(c));
        v.setLetterSpacing(-0.02f);
        v.setIncludeFontPadding(false);
        return v;
    }

    /** 卡片内的区块小标题：11sp、宽字距、全淡色（视觉上「不抢话」）。 */
    public static TextView sectionLabel(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(DIM);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        v.setLetterSpacing(0.14f);
        v.setTypeface(medium(c));
        v.setIncludeFontPadding(false);
        return v;
    }



    /** 正文：14sp。 */
    public static TextView body(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(TEXT);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        v.setTypeface(regular(c));
        v.setLineSpacing(dp(c, 3), 1f);
        return v;
    }

    /** 强调正文（行标题）：15sp medium。 */
    public static TextView strong(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(TEXT);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        v.setTypeface(medium(c));
        v.setLineSpacing(dp(c, 2), 1f);
        return v;
    }

    /** 次要说明：12sp。 */
    public static TextView caption(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(MUTED);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        v.setTypeface(regular(c));
        v.setLineSpacing(dp(c, 3), 1f);
        return v;
    }

    /** 更小的辅助文字：10.5sp。 */
    public static TextView micro(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(DIM);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        v.setTypeface(regular(c));
        v.setLineSpacing(dp(c, 2), 1f);
        return v;
    }

    /** 等宽文本（URL / Key / 日志这类要逐字看清的内容）。 */
    public static TextView mono(Context c, String text) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(TEXT);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        v.setTypeface(Typeface.MONOSPACE);
        v.setTextIsSelectable(true);
        v.setLineSpacing(dp(c, 4), 1f);
        return v;
    }

    /**
     * 单行等宽文本，**自动缩字号直到放得下**（绝不省略、绝不裁切）。
     *
     * <h3>为什么不用 setAutoSizeTextTypeUniformWithConfiguration</h3>
     *
     * 试过了，不可靠：它依赖父容器在第一次测量前就给出确定宽度，而在
     * 手写的 `LinearLayout + weight=1` 组合里，第一次测量的可用宽度往往是
     * 不确定的 —— 结果是一级都不缩，最后靠父容器把尾巴裁掉。
     * 表现极具迷惑性：截图里 Key 看起来就是「短了 2 位」，像是复制不全，
     * 实际是被裁的（这个 bug 在本项目出现过两次）。
     *
     * <p>所以自己测量：{@link #onMeasure} 里从大字号往小试，取第一个能放下的。
     * 这样无论 Key 多长、屏幕多窄，都能完整显示。
     */
    public static TextView monoFit(Context c, String text, float maxSp, float minSp) {
        TextView v = new FitMonoText(c, maxSp, minSp);
        v.setText(text);
        v.setTextColor(TEXT);
        v.setTypeface(Typeface.MONOSPACE);
        v.setTextIsSelectable(false);
        v.setSingleLine(true);
        return v;
    }

    private static final class FitMonoText extends TextView {
        private final float maxSp;
        private final float minSp;

        FitMonoText(Context c, float maxSp, float minSp) {
            super(c);
            this.maxSp = maxSp;
            this.minSp = minSp;
            setTextSize(TypedValue.COMPLEX_UNIT_SP, maxSp);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int avail = MeasureSpec.getSize(widthMeasureSpec)
                    - getPaddingLeft() - getPaddingRight();
            String text = getText() == null ? "" : getText().toString();
            if (avail > 0 && !text.isEmpty()) {
                Paint p = getPaint();
                // 从大往小试：先试一次最大字号，放得下就什么都不做（避免每次测量都循环）
                p.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, maxSp,
                        getResources().getDisplayMetrics()));
                if (p.measureText(text) > avail) {
                    float lo = minSp;
                    float hi = maxSp;
                    for (int i = 0; i < 16; i += 1) {
                        float mid = (lo + hi) / 2f;
                        p.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, mid,
                                getResources().getDisplayMetrics()));
                        if (p.measureText(text) <= avail) {
                            lo = mid;
                        } else {
                            hi = mid;
                        }
                    }
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, lo);
                } else {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, maxSp);
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    // -----------------------------------------------------------------------
    // 按钮
    // -----------------------------------------------------------------------

    /**
     * 主按钮。
     *
     * @param color 传 0 表示描边按钮（透明底 + 描边）；传 {@link #GREEN} 这类
     *              语义色会得到「语义色 → 略偏青」的渐变实心按钮
     */
    public static Button button(Context c, String text, int color) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(medium(c));
        b.setLetterSpacing(0.01f);
        b.setPadding(dp(c, 18), dp(c, 10), dp(c, 18), dp(c, 10));
        b.setMinHeight(dp(c, 46));
        b.setMinimumHeight(dp(c, 46));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        if (color == 0) {
            b.setTextColor(TEXT);
            b.setBackground(surface(c, 0xFF1A212C, 0xFF121820, BORDER, 14, 0));
        } else {
            // 深色字压在亮底上：对比度比白字更高，也更「高级」
            b.setTextColor(0xFF04140F);
            int end = mix(color, CYAN, 0.55f);
            int[] grad = color == GREEN ? GRAD_PRIMARY : new int[]{color, end};
            GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, grad);
            d.setCornerRadius(dp(c, 14));
            d.setStroke(dp(c, 1), alpha(0xFFFFFFFF, 0x33));
            b.setBackground(d);
        }
        tap(b, 14);
        return b;
    }

    /** 小号胶囊按钮（行内操作，如「复制」「管理」）。 */
    public static Button linkButton(Context c, String text, int color) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTypeface(medium(c));
        b.setTextColor(color);
        b.setPadding(dp(c, 13), dp(c, 5), dp(c, 13), dp(c, 5));
        b.setMinHeight(dp(c, 34));
        b.setMinimumHeight(dp(c, 34));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        b.setBackground(roundRect(alpha(color, 0x14), dp(c, 11), alpha(color, 0x3D), dp(c, 1)));
        tap(b, 11);
        return b;
    }

    /** 纯文字按钮（无边框，低权重操作）。 */
    public static Button textButton(Context c, String text, int color) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTypeface(medium(c));
        b.setTextColor(color);
        b.setPadding(dp(c, 8), dp(c, 2), dp(c, 8), dp(c, 2));
        b.setMinHeight(dp(c, 30));
        b.setMinimumHeight(dp(c, 30));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        b.setBackgroundColor(0x00000000);
        return b;
    }

    // -----------------------------------------------------------------------
    // 图标与徽标
    // -----------------------------------------------------------------------

    /** 绘制一个小图标（矢量、随文字色）。 */
    public static View icon(Context c, int kind, int sizeDp, int color) {
        Glyph g = new Glyph(c, kind, color);
        int size = dp(c, sizeDp);
        g.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return g;
    }

    /** 换图标颜色（导航选中态用）。 */
    public static void tintIcon(View v, int color) {
        if (v instanceof Glyph) {
            ((Glyph) v).setColor(color);
            v.invalidate();
        }
    }

    /** 图标 + 浅色底的圆角徽章（卡片标题左侧用）。 */
    public static LinearLayout iconBadge(Context c, int kind, int color) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER);
        int size = dp(c, 34);
        box.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        box.setBackground(surface(c, alpha(color, 0x24), alpha(color, 0x10),
                alpha(color, 0x3D), 11, 0));
        box.addView(icon(c, kind, 17, color));
        return box;
    }

    /** 渐变品牌标识（顶部栏左侧）：靛蓝→青的实心方块 + 深色图标。 */
    public static LinearLayout brandMark(Context c, int kind, int sizeDp) {
        LinearLayout box = new LinearLayout(c);
        box.setGravity(Gravity.CENTER);
        int size = dp(c, sizeDp);
        box.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, GRAD_BRAND);
        d.setCornerRadius(dp(c, sizeDp * 0.34f));
        box.setBackground(d);
        box.addView(icon(c, kind, (int) (sizeDp * 0.55f), 0xFF06121A));
        return box;
    }

    /** 方形字母徽标（渠道列表用，如 WB / Q / ZC）。 */
    public static TextView avatar(Context c, String text, int color) {
        TextView v = new TextView(c);
        v.setText(text);
        v.setTextColor(color);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        v.setTypeface(medium(c));
        v.setGravity(Gravity.CENTER);
        int size = dp(c, 38);
        v.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        v.setBackground(surface(c, alpha(color, 0x26), alpha(color, 0x0E),
                alpha(color, 0x4A), 12, 0));
        return v;
    }

    /**
     * 标准卡片标题行：徽章 + 标题 + 副标题 + 右侧操作。
     *
     * <p>所有页面的卡片标题都走它 —— 不要在页面里自己拼标题行。
     */
    public static LinearLayout headerRow(Context c, int iconKind, int iconColor,
                                         String title, String subtitle, View action) {
        LinearLayout row = row(c);
        row.addView(iconBadge(c, iconKind, iconColor));

        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = weight1();
        tlp.leftMargin = dp(c, 12);
        texts.setLayoutParams(tlp);
        texts.addView(strong(c, title));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = micro(c, subtitle);
            sub.setPadding(0, dp(c, 3), 0, 0);
            texts.addView(sub);
        }
        row.addView(texts);
        if (action != null) {
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            alp.leftMargin = dp(c, 8);
            row.addView(action, alp);
        }
        return row;
    }

    // -----------------------------------------------------------------------
    // 布局小件
    // -----------------------------------------------------------------------

    /** 状态点（7dp 圆点）。 */
    public static View dot(Context c, int color) {
        View v = new View(c);
        int size = dp(c, 7);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.rightMargin = dp(c, 8);
        lp.gravity = Gravity.CENTER_VERTICAL;
        v.setLayoutParams(lp);
        v.setBackground(circle(color));
        return v;
    }

    /** 小徽标（胶囊），如「运行中」「国内版」。 */
    public static TextView pill(Context c, String text, int color) {
        TextView v = new TextView(c);
        stylePill(c, v, text, color);
        return v;
    }

    /** 重新设置一个胶囊的文字与颜色（状态变化时复用同一个 View）。 */
    public static void stylePill(Context c, TextView v, String text, int color) {
        v.setText(text);
        v.setTextColor(color);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        v.setTypeface(medium(c));
        v.setLetterSpacing(0.02f);
        v.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        v.setBackground(roundRect(alpha(color, 0x1C), dp(c, 20), alpha(color, 0x4A), dp(c, 1)));
        // 胶囊是「短标签」：超长时截断而不是把行高撑成两行 ——
        // 撑高会把同一行里的按钮挤到看不见（窄屏上真出现过）。
        v.setMaxLines(1);
        v.setEllipsize(android.text.TextUtils.TruncateAt.END);
    }

    /** 分隔线（粗一点、有上下留白，用于卡片内区块切分）。 */
    public static View divider(Context c) {
        View v = new View(c);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 1));
        lp.topMargin = dp(c, 10);
        lp.bottomMargin = dp(c, 10);
        v.setLayoutParams(lp);
        v.setBackgroundColor(HAIRLINE);
        return v;
    }

    /**
     * 极淡的渐变分隔线：中间实、两端淡出。
     *
     * <p>比 1px 实线「高级」的原因很朴素 —— 实线在深色底上永远是硬的，
     * 而真实界面的分隔是逐渐消失的。
     */
    public static View hairline(Context c) {
        View v = new View(c);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 1));
        v.setLayoutParams(lp);
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x00FFFFFF, 0x26FFFFFF, 0x00FFFFFF});
        v.setBackground(d);
        return v;
    }

    /** 水平排列容器（主内容 + 右侧操作）。 */
    public static LinearLayout row(Context c) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    /** 纵向排列容器。 */
    public static LinearLayout column(Context c) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.VERTICAL);
        return r;
    }

    /** 占满剩余宽度的布局参数。 */
    public static LinearLayout.LayoutParams weight1() {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }


    /** 给按钮加左边距（行内操作之间统一 8dp）。 */
    public static void marginLeft(Context c, View v, int dpValue) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(c, dpValue);
        v.setLayoutParams(lp);
    }


    /** 让视图像「一整行可点」：加涟漪并设置可点。 */
    public static void clickableRow(Context c, View v, float radiusDp) {
        v.setClickable(true);
        tap(v, radiusDp);
    }

    // -----------------------------------------------------------------------
    // 表面绘制
    // -----------------------------------------------------------------------

    /**
     * 卡片材质：微渐变 + 顶部高光丝 + 极淡描边（可选角落辉光）。
     *
     * <p>为什么自己画而不用 {@link GradientDrawable}：高光丝需要一个**水平
     * 方向**的渐变，而 GradientDrawable 只能给整个图形一个方向的渐变。
     * 叠两层 View 又会破坏「卡片是一个 LinearLayout、内容直接往里加」的用法，
     * 所以做成一个 Drawable。
     */
    public static final class Surface extends Drawable {
        private final int topColor;
        private final int bottomColor;
        private final int strokeColor;
        private final int glowColor;
        private final float radius;
        private final float strokeWidth;
        private final float shineHeight;

        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Path clip = new Path();

        private int cachedW = -1;
        private int cachedH = -1;

        Surface(int topColor, int bottomColor, int strokeColor,
                float radius, float strokeWidth, float shineHeight, int glowColor) {
            this.topColor = topColor;
            this.bottomColor = bottomColor;
            this.strokeColor = strokeColor;
            this.radius = radius;
            this.strokeWidth = strokeWidth;
            this.shineHeight = shineHeight;
            this.glowColor = glowColor;
            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(strokeWidth);
            shinePaint.setStyle(Paint.Style.FILL);
            glowPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float inset = strokeWidth * 0.5f;
            rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
            if (rect.width() <= 0 || rect.height() <= 0) return;

            if (b.width() != cachedW || b.height() != cachedH) {
                cachedW = b.width();
                cachedH = b.height();
                fillPaint.setShader(new LinearGradient(rect.left, rect.top, rect.left, rect.bottom,
                        topColor, bottomColor, Shader.TileMode.CLAMP));
                float cx = rect.right - rect.width() * 0.18f;
                float cy = rect.top + rect.height() * 0.06f;
                float rr = Math.max(rect.width(), rect.height()) * 0.62f;
                shinePaint.setShader(new LinearGradient(rect.left, 0, rect.right, 0,
                        new int[]{0x00FFFFFF, 0x2EFFFFFF, 0x00FFFFFF}, null,
                        Shader.TileMode.CLAMP));
                if (glowColor != 0) {
                    // 辉光压得很淡（0x2E 起手）：深色界面上，强辉光会直接
                    // 盖住白色正文的对比度，看起来像「卡片脏了」。
                    glowPaint.setShader(new RadialGradient(cx, cy, rr,
                            new int[]{alpha(glowColor, 0x2E), alpha(glowColor, 0x08), 0x00000000},
                            new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
                }
            }

            clip.reset();
            clip.addRoundRect(rect, radius, radius, Path.Direction.CW);
            int save = canvas.save();
            canvas.clipPath(clip);

            canvas.drawRoundRect(rect, radius, radius, fillPaint);

            // 角落辉光：让 hero 卡「亮」起来，但只在叠加层面，不影响文字对比度
            if (glowColor != 0) {
                canvas.drawRect(rect, glowPaint);
            }

            // 顶部高光丝：光源在上方的唯一证据
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + shineHeight, shinePaint);
            canvas.restoreToCount(save);

            if (strokeWidth > 0) {
                strokePaint.setColor(strokeColor);
                canvas.drawRoundRect(rect, radius, radius, strokePaint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            fillPaint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    // -----------------------------------------------------------------------
    // 矢量图标
    // -----------------------------------------------------------------------

    /**
     * 用 Canvas 画的小图标。
     *
     * <p>为什么不引 SVG / vector drawable：res 里加一个 xml 就要动 aapt2 的
     * 资源表，还要维护 5 套密度；而这十几个图标都只是几条线，直接画更省事，
     * 也避免不同 Android 版本对 vector 的兼容差异（minSdk 24）。
     *
     * <p>线宽统一取边长的 8.5% 并加圆头圆角：细线 + 圆头是小尺寸下
     * 「精致」与「模糊」的分水岭。
     */
    private static final class Glyph extends View {
        private final int kind;
        private int color;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Glyph(Context c, int kind, int color) {
            super(c);
            this.kind = kind;
            this.color = color;
        }

        void setColor(int color) {
            this.color = color;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float size = Math.min(w, h) - Math.min(w, h) * 0.16f;
            float ox = (w - size) / 2f;
            float oy = (h - size) / 2f;

            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1.5f, size * 0.085f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setAntiAlias(true);

            if (kind == ICON_HOME) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.16f), y(oy, size, 0.47f));
                p.lineTo(x(ox, size, 0.5f), y(oy, size, 0.16f));
                p.lineTo(x(ox, size, 0.84f), y(oy, size, 0.47f));
                canvas.drawPath(p, paint);
                Path body = new Path();
                body.moveTo(x(ox, size, 0.24f), y(oy, size, 0.44f));
                body.lineTo(x(ox, size, 0.24f), y(oy, size, 0.84f));
                body.lineTo(x(ox, size, 0.76f), y(oy, size, 0.84f));
                body.lineTo(x(ox, size, 0.76f), y(oy, size, 0.44f));
                canvas.drawPath(body, paint);
            } else if (kind == ICON_USER) {
                canvas.drawCircle(x(ox, size, 0.5f), y(oy, size, 0.34f), size * 0.165f, paint);
                Path p = new Path();
                p.moveTo(x(ox, size, 0.19f), y(oy, size, 0.85f));
                p.quadTo(x(ox, size, 0.5f), y(oy, size, 0.56f),
                        x(ox, size, 0.81f), y(oy, size, 0.85f));
                canvas.drawPath(p, paint);
            } else if (kind == ICON_LAYERS) {
                Path top = new Path();
                top.moveTo(x(ox, size, 0.5f), y(oy, size, 0.13f));
                top.lineTo(x(ox, size, 0.85f), y(oy, size, 0.32f));
                top.lineTo(x(ox, size, 0.5f), y(oy, size, 0.51f));
                top.lineTo(x(ox, size, 0.15f), y(oy, size, 0.32f));
                top.close();
                canvas.drawPath(top, paint);
                Path mid = new Path();
                mid.moveTo(x(ox, size, 0.15f), y(oy, size, 0.5f));
                mid.lineTo(x(ox, size, 0.5f), y(oy, size, 0.69f));
                mid.lineTo(x(ox, size, 0.85f), y(oy, size, 0.5f));
                canvas.drawPath(mid, paint);
                Path bottom = new Path();
                bottom.moveTo(x(ox, size, 0.15f), y(oy, size, 0.68f));
                bottom.lineTo(x(ox, size, 0.5f), y(oy, size, 0.87f));
                bottom.lineTo(x(ox, size, 0.85f), y(oy, size, 0.68f));
                canvas.drawPath(bottom, paint);
            } else if (kind == ICON_SHIELD) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.5f), y(oy, size, 0.12f));
                p.lineTo(x(ox, size, 0.82f), y(oy, size, 0.25f));
                p.lineTo(x(ox, size, 0.8f), y(oy, size, 0.56f));
                p.lineTo(x(ox, size, 0.5f), y(oy, size, 0.88f));
                p.lineTo(x(ox, size, 0.2f), y(oy, size, 0.56f));
                p.lineTo(x(ox, size, 0.18f), y(oy, size, 0.25f));
                p.close();
                canvas.drawPath(p, paint);
                Path ok = new Path();
                ok.moveTo(x(ox, size, 0.37f), y(oy, size, 0.47f));
                ok.lineTo(x(ox, size, 0.47f), y(oy, size, 0.58f));
                ok.lineTo(x(ox, size, 0.65f), y(oy, size, 0.36f));
                canvas.drawPath(ok, paint);
            } else if (kind == ICON_GEAR) {
                // 用「三条滑杆」而不是齿轮：齿轮在小尺寸下齿数看不清，
                // 容易被看成太阳/星号；滑杆在任何字号下都一眼是「设置」。
                float knobR = size * 0.07f;
                float[] ys = {0.27f, 0.5f, 0.73f};
                float[] knobs = {0.66f, 0.34f, 0.58f};
                for (int i = 0; i < ys.length; i += 1) {
                    float ly = y(oy, size, ys[i]);
                    canvas.drawLine(x(ox, size, 0.16f), ly, x(ox, size, 0.84f), ly, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(x(ox, size, knobs[i]), ly, knobR * 1.9f, paint);
                    paint.setStyle(Paint.Style.STROKE);
                    canvas.drawCircle(x(ox, size, knobs[i]), ly, knobR, paint);
                }
            } else if (kind == ICON_COPY) {
                RectF back = new RectF(x(ox, size, 0.17f), y(oy, size, 0.17f),
                        x(ox, size, 0.61f), y(oy, size, 0.61f));
                RectF front = new RectF(x(ox, size, 0.39f), y(oy, size, 0.39f),
                        x(ox, size, 0.83f), y(oy, size, 0.83f));
                canvas.drawRoundRect(back, size * 0.07f, size * 0.07f, paint);
                canvas.drawRoundRect(front, size * 0.07f, size * 0.07f, paint);
            } else if (kind == ICON_CHECK) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.17f), y(oy, size, 0.53f));
                p.lineTo(x(ox, size, 0.41f), y(oy, size, 0.77f));
                p.lineTo(x(ox, size, 0.84f), y(oy, size, 0.24f));
                canvas.drawPath(p, paint);
            } else if (kind == ICON_CHEVRON) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.4f), y(oy, size, 0.22f));
                p.lineTo(x(ox, size, 0.62f), y(oy, size, 0.5f));
                p.lineTo(x(ox, size, 0.4f), y(oy, size, 0.78f));
                canvas.drawPath(p, paint);
            } else if (kind == ICON_PLUS) {
                canvas.drawLine(x(ox, size, 0.5f), y(oy, size, 0.17f),
                        x(ox, size, 0.5f), y(oy, size, 0.83f), paint);
                canvas.drawLine(x(ox, size, 0.17f), y(oy, size, 0.5f),
                        x(ox, size, 0.83f), y(oy, size, 0.5f), paint);
            } else if (kind == ICON_REFRESH) {
                RectF oval = new RectF(x(ox, size, 0.19f), y(oy, size, 0.19f),
                        x(ox, size, 0.81f), y(oy, size, 0.81f));
                canvas.drawArc(oval, 40f, 280f, false, paint);
                Path arrow = new Path();
                arrow.moveTo(x(ox, size, 0.51f), y(oy, size, 0.09f));
                arrow.lineTo(x(ox, size, 0.78f), y(oy, size, 0.15f));
                arrow.lineTo(x(ox, size, 0.59f), y(oy, size, 0.33f));
                arrow.close();
                paint.setStyle(Paint.Style.FILL);
                canvas.drawPath(arrow, paint);
            } else if (kind == ICON_BOLT) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.56f), y(oy, size, 0.1f));
                p.lineTo(x(ox, size, 0.25f), y(oy, size, 0.55f));
                p.lineTo(x(ox, size, 0.47f), y(oy, size, 0.55f));
                p.lineTo(x(ox, size, 0.42f), y(oy, size, 0.9f));
                p.lineTo(x(ox, size, 0.76f), y(oy, size, 0.43f));
                p.lineTo(x(ox, size, 0.53f), y(oy, size, 0.43f));
                p.close();
                paint.setStyle(Paint.Style.FILL);
                canvas.drawPath(p, paint);
            } else if (kind == ICON_LOCK) {
                RectF body = new RectF(x(ox, size, 0.2f), y(oy, size, 0.45f),
                        x(ox, size, 0.8f), y(oy, size, 0.85f));
                canvas.drawRoundRect(body, size * 0.12f, size * 0.12f, paint);
                RectF shackle = new RectF(x(ox, size, 0.32f), y(oy, size, 0.2f),
                        x(ox, size, 0.68f), y(oy, size, 0.57f));
                canvas.drawArc(shackle, 180f, 180f, false, paint);
            } else if (kind == ICON_INFO) {
                canvas.drawCircle(x(ox, size, 0.5f), y(oy, size, 0.5f), size * 0.35f, paint);
                canvas.drawLine(x(ox, size, 0.5f), y(oy, size, 0.46f),
                        x(ox, size, 0.5f), y(oy, size, 0.7f), paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(x(ox, size, 0.5f), y(oy, size, 0.33f),
                        paint.getStrokeWidth() * 0.62f, paint);
            } else if (kind == ICON_WARN) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.5f), y(oy, size, 0.13f));
                p.lineTo(x(ox, size, 0.89f), y(oy, size, 0.84f));
                p.lineTo(x(ox, size, 0.11f), y(oy, size, 0.84f));
                p.close();
                canvas.drawPath(p, paint);
                canvas.drawLine(x(ox, size, 0.5f), y(oy, size, 0.4f),
                        x(ox, size, 0.5f), y(oy, size, 0.6f), paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(x(ox, size, 0.5f), y(oy, size, 0.71f),
                        paint.getStrokeWidth() * 0.55f, paint);
            } else if (kind == ICON_TERMINAL) {
                RectF frame = new RectF(x(ox, size, 0.13f), y(oy, size, 0.18f),
                        x(ox, size, 0.87f), y(oy, size, 0.82f));
                canvas.drawRoundRect(frame, size * 0.12f, size * 0.12f, paint);
                Path caret = new Path();
                caret.moveTo(x(ox, size, 0.32f), y(oy, size, 0.4f));
                caret.lineTo(x(ox, size, 0.44f), y(oy, size, 0.5f));
                caret.lineTo(x(ox, size, 0.32f), y(oy, size, 0.6f));
                canvas.drawPath(caret, paint);
                canvas.drawLine(x(ox, size, 0.55f), y(oy, size, 0.61f),
                        x(ox, size, 0.7f), y(oy, size, 0.61f), paint);
            } else if (kind == ICON_PULSE) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.1f), y(oy, size, 0.52f));
                p.lineTo(x(ox, size, 0.3f), y(oy, size, 0.52f));
                p.lineTo(x(ox, size, 0.41f), y(oy, size, 0.24f));
                p.lineTo(x(ox, size, 0.57f), y(oy, size, 0.78f));
                p.lineTo(x(ox, size, 0.68f), y(oy, size, 0.52f));
                p.lineTo(x(ox, size, 0.9f), y(oy, size, 0.52f));
                canvas.drawPath(p, paint);
            } else if (kind == ICON_GLOBE) {
                canvas.drawCircle(x(ox, size, 0.5f), y(oy, size, 0.5f), size * 0.36f, paint);
                RectF meridian = new RectF(x(ox, size, 0.32f), y(oy, size, 0.14f),
                        x(ox, size, 0.68f), y(oy, size, 0.86f));
                canvas.drawOval(meridian, paint);
                canvas.drawLine(x(ox, size, 0.14f), y(oy, size, 0.5f),
                        x(ox, size, 0.86f), y(oy, size, 0.5f), paint);
            } else if (kind == ICON_CLOCK) {
                canvas.drawCircle(x(ox, size, 0.5f), y(oy, size, 0.5f), size * 0.36f, paint);
                canvas.drawLine(x(ox, size, 0.5f), y(oy, size, 0.3f),
                        x(ox, size, 0.5f), y(oy, size, 0.52f), paint);
                canvas.drawLine(x(ox, size, 0.5f), y(oy, size, 0.52f),
                        x(ox, size, 0.65f), y(oy, size, 0.62f), paint);
            } else if (kind == ICON_PLAY) {
                Path p = new Path();
                p.moveTo(x(ox, size, 0.34f), y(oy, size, 0.18f));
                p.lineTo(x(ox, size, 0.82f), y(oy, size, 0.5f));
                p.lineTo(x(ox, size, 0.34f), y(oy, size, 0.82f));
                p.close();
                paint.setStyle(Paint.Style.FILL);
                canvas.drawPath(p, paint);
            } else if (kind == ICON_STOP) {
                RectF sq = new RectF(x(ox, size, 0.28f), y(oy, size, 0.28f),
                        x(ox, size, 0.72f), y(oy, size, 0.72f));
                canvas.drawRoundRect(sq, size * 0.08f, size * 0.08f, paint);
            } else if (kind == ICON_GRIP) {
                // 2 列 × 3 行的圆点阵列：这是「可以拖」最通用的符号，
                // 比三条横线更不容易被误认成菜单。
                paint.setStyle(Paint.Style.FILL);
                float dotR = Math.max(1.4f, size * 0.055f);
                float[] cols = {0.38f, 0.62f};
                float[] rows = {0.28f, 0.5f, 0.72f};
                for (float col : cols) {
                    for (float row : rows) {
                        canvas.drawCircle(x(ox, size, col), y(oy, size, row), dotR, paint);
                    }
                }
            }
            paint.setStyle(Paint.Style.STROKE);
        }

        private static float x(float ox, float size, float t) {
            return ox + size * t;
        }

        private static float y(float oy, float size, float t) {
            return oy + size * t;
        }
    }
}
