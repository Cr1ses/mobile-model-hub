package com.wbgateway;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 主界面（卡片式深色 UI）。
 *
 * 结构：
 *   ① 状态卡 —— 运行状态 + 启动/停止 + Base URL / API Key（可复制）
 *   ② 登录平台账号卡 —— 六个平台，扫码登录或粘贴 token
 *   ③ 已配置渠道卡 —— 模型清单、状态、管理入口
 *   ④ 设置卡 —— 端口 / 局域网
 *   ⑤ 日志卡 —— 可折叠
 *
 * ⚠ 全文件**没有任何匿名内部类**：build-tools 34 的 d8 处理匿名类时会崩
 * （`NullPointerException: String.length()`）。所有监听器 / Runnable 都是
 * 具名静态类 + WeakReference。
 */
public class MainActivity extends Activity {

    private Config config;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // 需要随状态刷新的视图
    private View statusDot;
    private TextView statusTitle;
    private TextView statusSub;
    private Button startBtn;
    private Button stopBtn;
    /** 局域网地址行（随开关与网络变化重建）。 */
    private View lanRow;
    private LinearLayout loginContainer;
    private LinearLayout channelContainer;
    /** 渠道页的顺序说明（拖完要立刻从「默认顺序」改成「自定义顺序」）。 */
    private TextView channelOrderHint;
    private TextView logText;
    private LinearLayout logContainer;
    private TextView portValue;
    private TextView lanValue;
    /** 首页三个指标（今日请求 / 冷却中 / 渠道数）。 */
    private TextView statRequests;
    private TextView statCooling;
    private TextView statChannels;
    /** 首页「反封号」卡上的一句话说明（刷新时更新档位文字）。 */
    private TextView homeGuardLine;
    /** 首页「反封号」卡的副标题（今日请求 / 冷却 / 风控数字）。 */
    private TextView homeGuardSub;
    private TextView homeGuardTitle;
    /**
     * 当前展开模型清单的渠道 id 集合。
     *
     * 为什么存在 Activity 上而不是 Channel 里：`Config.channels()` 每次调用都
     * 从 SharedPreferences 反序列化出**新对象**，把展开状态挂在 Channel 上会在
     * 下一次刷新时丢失（点了「模型」没反应就是这个原因）。
     */
    private final java.util.Set<String> expandedChannels = new java.util.HashSet<>();
    /**
     * 积分缓存：渠道 id → 上次查询结果。
     *
     * 为什么缓存：积分查询要走网络（15 秒超时），每次刷新界面都去查会卡顿。
     * 改为「进入界面时用缓存 + 点一下才刷新」，符合「辅助信息」的定位。
     */
    private final java.util.Map<String, Credits.Result> creditsCache = new java.util.HashMap<>();
    /** 正在查积分的渠道 id（界面显示「查询中…」，也防重复提交）。 */
    private final java.util.Set<String> creditsRunning = new java.util.HashSet<>();
    /** 自动查积分是否已在本次前台周期跑过。 */
    private boolean creditsAutoStarted = false;
    /** 已展开积分明细的渠道 id（默认收起，避免 30+ 行资源包撑满界面）。 */
    private final java.util.Set<String> expandedCredits = new java.util.HashSet<>();
    /**
     * 签到结果缓存：渠道 id → 上次签到 / 查状态的结论。
     *
     * <p>为什么缓存：签到是**写操作**，不能每次刷新界面都调一次上游
     * （那等于每次进界面都点一次签到）。所以只在用户主动点击时执行，
     * 结果留在这里给界面显示。
     */
    private final java.util.Map<String, Checkin.Claim> checkinCache = new java.util.HashMap<>();
    /** 正在签到的渠道 id（防止连点重复提交）。 */
    private final java.util.Set<String> checkinRunning = new java.util.HashSet<>();
    /** 自动签到是否已在本次前台周期里跑过（避免 onResume 反复触发）。 */
    private boolean autoCheckinStarted = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        config = new Config(this);
        // 反封号引擎要在网关未启动时也生效：
        // 自动签到 / 积分查询同样计入上游风控，冷却必须与网关共享同一份状态。
        RiskGuard.shared(config);
        // CodeArts 临时凭据续期后要落盘（否则下次启动又拿旧的过期凭据）
        CodeArtsLogin.renewListener = new RenewedChannelWriter(this);
        setContentView(buildRoot());
        // refreshAll 内部会先 rebuildPage 再填数据，所以这里只调它一次
        // （重复调会白白重建一遍视图）
        refreshAll();
        GatewayService.setUiListener(new UiListener(this));
        // 配置已就绪 → 这里再触发一次。
        // onResume 可能比 onCreate 早（或此时配置还没读出来），
        // 只靠 onResume 会漏掉「冷启动」这一次。
        maybeAutoCheckin();
        maybeAutoQueryCredits();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // 从后台切回来 = 用户又「打开」了一次 → 允许再签一次。
        // （首次启动时 paused 还是 false，不动标记，避免与 onCreate 连跑两遍）
        if (wentToBackground) {
            wentToBackground = false;
            autoCheckinStarted = false;
            creditsAutoStarted = false;
        }
        maybeAutoCheckin();
        maybeAutoQueryCredits();
        startTicker();
    }

    @Override
    protected void onPause() {
        super.onPause();
        wentToBackground = true;
        resumed = false;
        // 拖到一半被电话 / 切后台打断时，别把卡片留在「浮起来」的状态
        cancelPendingDrag();
        stopTicker();
    }

    @Override
    protected void onDestroy() {
        stopTicker();
        super.onDestroy();
    }

    // —— 定时刷新：首页的运行时长、防护页的冷却倒计时需要「自己走」——
    //
    // 只在前台跑，且只在首页 / 防护页跑：其它页面没有随时间变化的数字，
    // 每 5 秒重建一次列表纯属浪费电。
    private final GuardTicker ticker = new GuardTicker(this);

    private void startTicker() {
        ui.removeCallbacks(ticker);
        ui.postDelayed(ticker, 5000);
    }

    private void stopTicker() {
        ui.removeCallbacks(ticker);
    }

    private static final class GuardTicker implements Runnable {
        private final WeakReference<MainActivity> ref;

        GuardTicker(MainActivity a) {
            this.ref = new WeakReference<>(a);
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null || !a.resumed) return;
            if (a.selectedTab == 3) {
                a.refreshGuard();
            } else if (a.selectedTab == 0) {
                a.refreshStatus();
            }
            a.ui.postDelayed(this, 5000);
        }
    }

    /** 是否经历过「退到后台」（用来区分冷启动与切回前台）。 */
    private boolean wentToBackground = false;

    /**
     * 需要时跑自动签到（**每次打开 / 回到前台都跑一次**）。
     *
     * <p>用户要求：打开应用就签到一次。所以不再按「今天做过没有」跳过，
     * 每次都问上游 —— 已签过的会返回 `already-claimed`，界面显示
     * 「今天已经签过了」，这本身是有效的确认。
     *
     * <p>防抖只做一层：`autoCheckinStarted` 防止 `onCreate` + `onResume`
     * 在同一次启动里连跑两遍；用户在 App 内切页不会重置它。
     * 从后台切回来（真正的新一次打开）会重置，从而再签一次。
     */
    private void maybeAutoCheckin() {
        if (autoCheckinStarted) return;
        java.util.List<Channel> targets = AutoCheckin.pending(this, config.channels());
        if (targets.isEmpty()) {
            // 没有目标就**不置位**：可能是配置还没加载完，等下一次 onResume 再试
            return;
        }
        autoCheckinStarted = true;
        for (Channel c : targets) checkinRunning.add(c.id);
        refreshLoginsIfVisible();
        new Thread(new AutoCheckinTask(this, targets), "auto-checkin").start();
    }

    /** 后台自动签到的任务。 */
    private static final class AutoCheckinTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final java.util.List<Channel> targets;

        AutoCheckinTask(MainActivity a, java.util.List<Channel> targets) {
            this.ref = new WeakReference<>(a);
            this.targets = targets;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            java.util.Map<String, Checkin.Claim> results = new java.util.LinkedHashMap<>();
            for (Channel c : targets) {
                Checkin.Claim r = Checkin.run(c);
                results.put(c.id, r);
                // 「成功 / 已签 / 无资格」都算已处理（不再重试）；
                // 只有真失败（网络 / 凭据）才留着重试 —— 否则一次抖动就整天不签。
                // ⚠ 无资格（inactive）必须记账，否则每次打开 App 都重打一轮上游。
                boolean settled = r.isSuccess() || "inactive".equals(r.kind);
                if (settled) AutoCheckin.markDone(a, c.id);
            }
            a.ui.post(new AutoCheckinDoneTask(a, results));
        }
    }

    /** 自动签到完成 → 落缓存、刷新界面、按需提示。 */
    private static final class AutoCheckinDoneTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final java.util.Map<String, Checkin.Claim> results;

        AutoCheckinDoneTask(MainActivity a, java.util.Map<String, Checkin.Claim> results) {
            this.ref = new WeakReference<>(a);
            this.results = results;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            for (java.util.Map.Entry<String, Checkin.Claim> e : results.entrySet()) {
                a.checkinRunning.remove(e.getKey());
                // 结果进缓存就够了：切到「账号」页时 refreshLogins() 会从缓存读，
                // 显示的是「今日已签到」而不是「点一下领取」。
                a.checkinCache.put(e.getKey(), e.getValue());
            }
            // 只在**已经停在账号页**时立即重绘。
            // 不在账号页时不做任何重绘：重建首页在启动瞬间会闪一下，
            // 而且没有意义 —— 缓存已经写好，切过去自然会看到最新状态。
            if (a.selectedTab == 1 && a.loginContainer != null) {
                a.refreshLogins();
            }
            String summary = AutoCheckin.summarize(results);
            // 全是「本来就签过 / 无资格」时不打扰（那是每天的正常状态）
            if (!summary.isEmpty()) {
                Toast.makeText(a, summary, Toast.LENGTH_LONG).show();
            }
        }
    }

    // -----------------------------------------------------------------------
    // 界面构建：底部导航 + 分类页
    // -----------------------------------------------------------------------

    /** 当前选中的分类（0=首页 1=账号 2=渠道 3=防护 4=设置）。 */
    private int selectedTab = 0;
    /** 分类页容器：切页时只换这里面的内容。 */
    private LinearLayout pageContainer;
    /** 底部导航的每一项（整块用来切换选中态的背景）。 */
    private final java.util.List<LinearLayout> tabItems = new java.util.ArrayList<>();
    /** 导航图标（选中态要换颜色）。 */
    private final java.util.List<View> tabIcons = new java.util.ArrayList<>();
    /** 导航文字。 */
    private final java.util.List<TextView> tabLabels = new java.util.ArrayList<>();
    /** 各分类的滚动位置，切回来时恢复（不让人每次都从头滚）。 */
    private final int[] tabScrollY = new int[5];

    private static final String[] TAB_TITLES = {"首页", "账号", "渠道", "防护", "设置"};
    private static final int[] TAB_ICONS = {
            Ui.ICON_HOME, Ui.ICON_USER, Ui.ICON_LAYERS, Ui.ICON_SHIELD, Ui.ICON_GEAR
    };

    /** 顶部栏右侧的运行状态胶囊（随网关状态刷新）。 */
    private TextView appBarPill;
    /** 状态胶囊左侧的小圆点（运行时呼吸，停止时灰）。 */
    private View appBarDot;
    /** 状态胶囊的容器（换色时连描边一起换）。 */
    private LinearLayout appBarChip;
    /** 首页 hero 卡（运行状态决定它的辉光颜色）。 */
    private LinearLayout heroCard;
    /** 是否处于前台（定时刷新只在可见时跑，避免后台白耗电）。 */
    private boolean resumed = false;
    /** 「防护」页的渠道清单与事件清单容器（每页重建，切走即失效）。 */
    private LinearLayout guardChannelContainer;
    private LinearLayout guardEventContainer;
    /** 防护页摘要用的三个数字。 */
    private TextView guardReqValue;
    private TextView guardCoolValue;
    private TextView guardRiskValue;
    /** 防护页档位描述。 */
    private TextView guardModeDesc;
    /** 防护页的三段选择器（切档后要重绘选中态）。 */
    private final java.util.List<Button> guardModeButtons = new java.util.ArrayList<>();
    /** 指纹卡的档案说明（切档后更新）。 */
    private TextView fpDesc;
    /** 指纹卡里「按渠道画像」的清单容器（每页重建）。 */
    private LinearLayout fpChannelContainer;
    /** 指纹卡的三段选择器。 */
    private final java.util.List<Button> fpModeButtons = new java.util.ArrayList<>();
    /** 单渠道指纹设置对话框（保存后要关掉它）。 */
    private AlertDialog fpDialog;

    /**
     * 根布局：顶部品牌栏 + 中间可滚动内容 + 底部固定导航。
     *
     * <p>为什么改成分类而不是继续堆一长条：原来五张卡片竖着排，
     * 手机上要滑两三屏才能到「设置」，日志更是几乎没人会翻到底。
     * 分类之后每个页面只放一件事，底部导航随时可切。
     *
     * <p>⚠ 内容区必须是 `weight=1` 的 ScrollView，不能再用
     * `fillViewport` 撑满：否则底部导航会被顶出屏幕。
     */
    private View buildRoot() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        // 根视图用微渐变而不是纯色：整屏死黑会让卡片「浮不起来」，
        // 顶部稍微亮一点点，卡片的受光面才有参照。
        shell.setBackground(Ui.pageBackground(this));

        // —— 顶部品牌栏（所有页面共用）——
        //
        // 为什么提到这里：原来标题区占掉近 1/6 屏，切到哪个页面都先看到一遍
        // 产品名。现在品牌栏固定在顶部（只有一行），页面内再给自己一个小标题，
        // 内容区多出一截，同时「网关运行中」这种全局状态永远可见。
        shell.addView(buildAppBar());

        // —— 内容区（随分类切换）——
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0x00000000);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        scroll.setId(VIEW_ID_CONTENT);
        scroll.setClipToPadding(false);
        pageContainer = new LinearLayout(this);
        pageContainer.setOrientation(LinearLayout.VERTICAL);
        // 渠道卡片拖拽时会被抬高、平移到相邻槽位，父容器不能裁它
        pageContainer.setClipChildren(false);
        int pad = Ui.dp(this, 16);
        // 底部多留一截：导航是浮在上面的，内容要能滚到它下面
        pageContainer.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 104));
        scroll.addView(pageContainer);
        shell.addView(scroll);

        // —— 底部导航（浮在内容之上）——
        shell.addView(buildBottomNav());

        return shell;
    }

    /** 内容 ScrollView 的 id（用代码生成，避免动 res/values）。 */
    private static final int VIEW_ID_CONTENT = 0x7f0f0001;

    /**
     * 顶部品牌栏：渐变标识 + 产品名 + 运行状态胶囊。
     *
     * <p>背景不再是整块实色卡片：顶部栏透明、底部压一条渐变飘带，
     * 让内容「从顶部栏下面滑过」，比一条硬分隔线现代得多。
     */
    private View buildAppBar() {
        LinearLayout wrap = Ui.column(this);
        wrap.setBackgroundColor(0x00000000);

        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 10));

        bar.addView(Ui.brandMark(this, Ui.ICON_BOLT, 32));

        LinearLayout texts = Ui.column(this);
        LinearLayout.LayoutParams tlp = Ui.weight1();
        tlp.leftMargin = Ui.dp(this, 11);
        texts.setLayoutParams(tlp);
        TextView name = Ui.strong(this, "统一 API 网关");
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        name.setLetterSpacing(0.01f);
        texts.addView(name);
        TextView tag = Ui.micro(this, "MOBILE MODEL HUB");
        tag.setLetterSpacing(0.22f);
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
        tag.setTextColor(Ui.DIM);
        tag.setPadding(0, Ui.dp(this, 2), 0, 0);
        texts.addView(tag);
        bar.addView(texts);

        // 状态胶囊：圆点 + 文字，运行时圆点用状态色描边（一眼看到「活着」）
        appBarChip = Ui.row(this);
        appBarChip.setPadding(Ui.dp(this, 10), Ui.dp(this, 5),
                Ui.dp(this, 12), Ui.dp(this, 5));
        appBarChip.setBackground(Ui.roundRect(Ui.alpha(Ui.MUTED, 0x14), Ui.dp(this, 20),
                Ui.alpha(Ui.MUTED, 0x3D), Ui.dp(this, 1)));
        appBarDot = new View(this);
        int dotSize = Ui.dp(this, 6);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dotSize, dotSize);
        dlp.rightMargin = Ui.dp(this, 7);
        dlp.gravity = android.view.Gravity.CENTER_VERTICAL;
        appBarDot.setLayoutParams(dlp);
        appBarDot.setBackground(Ui.circle(Ui.MUTED));
        appBarChip.addView(appBarDot);
        appBarPill = new TextView(this);
        appBarPill.setTextColor(Ui.MUTED);
        appBarPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        appBarPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        appBarPill.setText("已停止");
        appBarChip.addView(appBarPill);
        bar.addView(appBarChip);

        wrap.addView(bar);
        wrap.addView(Ui.hairline(this));
        return wrap;
    }

    /** 页面内标题：大标题（细体）+ 一行说明 + 一条短强调条。 */
    private View pageHeader(String title, String subtitle) {
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(this, 4), Ui.dp(this, 16), 0, Ui.dp(this, 16));

        TextView head = Ui.display(this, title);
        head.setLetterSpacing(-0.025f);
        box.addView(head);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = Ui.caption(this, subtitle);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            sub.setPadding(0, Ui.dp(this, 6), 0, 0);
            box.addView(sub);
        }
        return box;
    }

    /**
     * 底部五分类导航：**浮起的圆角玻璃条**（不再贴着屏幕底边）。
     *
     * <p>为什么这么改：贴底实色条是「工具」形态，浮起 + 圆角 + 分隔的导航条
     * 是「产品」形态；同时它让内容可以滚到导航下面，视觉上屏幕更长。
     */
    private View buildBottomNav() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setPadding(Ui.dp(this, 12), Ui.dp(this, 0), Ui.dp(this, 12), Ui.dp(this, 12));
        outer.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        outer.setBackgroundColor(0x00000000);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackground(Ui.surface(this, 0xFF1A222D, 0xFF0E141C, Ui.alpha(0xFFFFFFFF, 0x14), 22, 0));
        bar.setPadding(Ui.dp(this, 6), Ui.dp(this, 7), Ui.dp(this, 6), Ui.dp(this, 7));
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 64)));

        tabItems.clear();
        tabIcons.clear();
        tabLabels.clear();
        for (int i = 0; i < TAB_TITLES.length; i += 1) {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(android.view.Gravity.CENTER);
            item.setPadding(Ui.dp(this, 4), Ui.dp(this, 5), Ui.dp(this, 4), Ui.dp(this, 5));
            item.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            item.setOnClickListener(new TabClickListener(this, i));

            View icon = Ui.icon(this, TAB_ICONS[i], 20, Ui.DIM);
            item.addView(icon);

            TextView label = new TextView(this);
            label.setText(TAB_TITLES[i]);
            label.setGravity(android.view.Gravity.CENTER);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            label.setTextColor(Ui.DIM);
            label.setLetterSpacing(0.02f);
            label.setPadding(0, Ui.dp(this, 3), 0, 0);
            item.addView(label);

            tabItems.add(item);
            tabIcons.add(icon);
            tabLabels.add(label);
            bar.addView(item);
        }
        updateTabStyles();
        outer.addView(bar);
        return outer;
    }

    /** 刷新底部导航的选中态：选中=强调色 + 胶囊底，未选=灰。 */
    private void updateTabStyles() {
        for (int i = 0; i < tabItems.size(); i += 1) {
            boolean on = i == selectedTab;
            LinearLayout item = tabItems.get(i);
            if (on) {
                item.setBackground(Ui.roundRectGrad(Ui.alpha(Ui.BLUE, 0x2E), Ui.alpha(Ui.CYAN, 0x18),
                        Ui.dp(this, 16), Ui.alpha(Ui.BLUE, 0x3D), Ui.dp(this, 1)));
            } else {
                item.setBackgroundColor(0x00000000);
            }
            Ui.tintIcon(tabIcons.get(i), on ? Ui.BLUE : Ui.DIM);
            TextView label = tabLabels.get(i);
            label.setTextColor(on ? Ui.BLUE : Ui.DIM);
            label.setTypeface(Typeface.create("sans-serif-medium",
                    on ? Typeface.BOLD : Typeface.NORMAL));
        }
    }

    /** 切换分类：记住当前页滚动位置、换内容、恢复目标页位置。 */
    private void selectTab(int index) {
        if (index < 0 || index >= TAB_TITLES.length) return;
        if (index == selectedTab && pageContainer != null && pageContainer.getChildCount() > 0) {
            return;
        }
        // 记住离开时的滚动位置
        ScrollView sv = findViewById(VIEW_ID_CONTENT);
        if (sv != null) tabScrollY[selectedTab] = sv.getScrollY();

        selectedTab = index;
        updateTabStyles();

        // ⚠ 建完视图还必须**填一次数据**：rebuildPage 只把卡片骨架建出来，
        // 里面的列表（登录入口 / 渠道清单）要靠 refreshXxx 填充。
        // 少了这一步的表现是「切过去只有标题和说明文字，列表是空的」。
        refreshAll();

        if (sv != null) {
            final int target = Math.max(0, tabScrollY[index]);
            sv.post(new ScrollRestoreTask(sv, target));
        }
    }

    /** 恢复滚动位置（等布局完成后再设，否则会被重置为 0）。 */
    private static final class ScrollRestoreTask implements Runnable {
        private final ScrollView scroll;
        private final int y;

        ScrollRestoreTask(ScrollView scroll, int y) {
            this.scroll = scroll;
            this.y = y;
        }

        @Override
        public void run() {
            if (scroll != null) scroll.scrollTo(0, y);
        }
    }

    private static final class TabClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final int index;

        TabClickListener(MainActivity a, int index) {
            this.ref = new WeakReference<>(a);
            this.index = index;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a != null) a.selectTab(index);
        }
    }

    /**
     * 重建某一分类的内容。
     *
     * <p>⚠ 用 if-else 而不是 switch：对 int 做 switch 时 javac 会生成
     * 合成类（`MainActivity$N`），build-tools 34 的 d8 碰到它就崩
     * （`NullPointerException: String.length()`）。项目里已有多处踩过这个坑。
     */
    private void rebuildPage(int index) {
        if (pageContainer == null) return;
        pageContainer.removeAllViews();
        if (index == 0) {
            pageContainer.addView(pageHeader("概览", "网关状态、接入地址与实时日志"));
            pageContainer.addView(buildStatusCard());
            pageContainer.addView(buildHomeGuardCard());
            pageContainer.addView(buildLogCard());
            bindLogView();   // 把切页期间攒下的日志回填进视图
        } else if (index == 1) {
            pageContainer.addView(pageHeader("账号", "在 App 内登录平台账号，查看额度、完成签到"));
            pageContainer.addView(buildLoginCard());
        } else if (index == 2) {
            pageContainer.addView(pageHeader("渠道", "每个渠道提供一组带前缀的模型"));
            pageContainer.addView(buildChannelsCard());
        } else if (index == 3) {
            pageContainer.addView(pageHeader("防护", "用人类节奏请求，触发风控后自动冷却"));
            pageContainer.addView(buildGuardPage());
        } else {
            pageContainer.addView(pageHeader("设置", "端口、局域网与后台保活"));
            pageContainer.addView(buildPortCard());
            pageContainer.addView(buildKeepAliveCard());
            pageContainer.addView(buildAboutCard());
        }
    }

    /** ① 首页主卡：运行状态 + 一行指标 + 接入信息。 */
    private View buildStatusCard() {
        // hero 卡的表面带角落辉光（运行中=青绿、停止=无）：
        // 这是整页唯一的「大色块」，用来回答「现在到底在不在跑」。
        heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 18);
        heroCard.setPadding(pad, pad, pad, Ui.dp(this, 16));
        heroCard.setBackground(Ui.surface(this, 0xFF1B2431, 0xFF0F151D, Ui.BORDER, 22, 0));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = Ui.dp(this, 12);
        heroCard.setLayoutParams(cardLp);
        LinearLayout card = heroCard;

        // —— 状态行：状态点 + 大字状态 + 运行时长的胶囊 ——
        LinearLayout statusRow = Ui.row(this);
        statusDot = Ui.dot(this, Ui.DIM);
        statusRow.addView(statusDot);

        LinearLayout statusTexts = Ui.column(this);
        statusTexts.setLayoutParams(Ui.weight1());
        statusTitle = Ui.strong(this, "已停止");
        statusTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        statusTitle.setLetterSpacing(-0.01f);
        statusSub = Ui.caption(this, "点「启动」让网关在后台常驻");
        statusSub.setPadding(0, Ui.dp(this, 3), 0, 0);
        statusTexts.addView(statusTitle);
        statusTexts.addView(statusSub);
        statusRow.addView(statusTexts);
        card.addView(statusRow);

        // —— 指标格（今日请求 / 冷却中 / 渠道）——
        //
        // 三个数字装进凹陷小格而不是裸排一行：数字有了「容器」，
        // 阅读顺序从「一堆文字」变成「三块仪表」。
        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setPadding(0, Ui.dp(this, 16), 0, 0);
        card.addView(stats);
        statRequests = buildStat(stats, "今日请求", "0", 0);
        statCooling = buildStat(stats, "冷却中", "0", 1);
        statChannels = buildStat(stats, "渠道", "0", 2);

        // —— 按钮 ——
        // 按钮单独一行：窄屏上与状态文字并排会被压成两行
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, Ui.dp(this, 16), 0, 0);
        startBtn = Ui.button(this, "启动网关", Ui.GREEN);
        startBtn.setOnClickListener(new StartClickListener(this));
        stopBtn = Ui.button(this, "停止", 0);
        stopBtn.setOnClickListener(new StopClickListener(this));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0,
               LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f);
        btnRow.addView(startBtn, btnLp);
        LinearLayout.LayoutParams btnLp2 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        btnLp2.leftMargin = Ui.dp(this, 10);
        btnRow.addView(stopBtn, btnLp2);
        card.addView(btnRow);

        card.addView(Ui.divider(this));

        // —— 接入信息 ——
        //
        // 关键改动：标签与值分两行，复制按钮独占右侧 36dp。
        // 原来「标签 + 值 + 复制」挤一行，API Key 有 40+ 字符，窄屏上会被
        // 复制按钮切掉尾巴（看起来像 Key 短了一截）。
        TextView connTitle = Ui.sectionLabel(this, "接入配置");
        connTitle.setPadding(0, 0, 0, Ui.dp(this, 6));
        card.addView(connTitle);

        card.addView(fieldBlock("Base URL", new EndpointValue(this), false));
        card.addView(fieldBlock("API Key", new ApiKeyValue(this), true));

        // 局域网地址：只在开启「允许局域网访问」时显示。
        //
        // 为什么必须显示：`127.0.0.1` 是**本机回环**，另一台设备填了必然连不上。
        // 之前界面只给 127.0.0.1，用户拿别的手机试只会失败，且不知道为什么。
        lanRow = buildLanAddressRow();
        card.addView(lanRow);

        return card;
    }

    /**
     * 指标格：凹陷小面板里一个细体大数字 + 标签。
     *
     * <p>三个等宽平分一行，数字基线始终对齐 —— 数字跳动时整行不会左右抖。
     * 数字用细体 24sp：**大而轻**的数字比粗体更有仪表感，也不抢卡片标题。
     *
     * @param index 第几个（中间的加左右间距）
     */
    private TextView buildStat(LinearLayout parent, String label, String value, int index) {
        LinearLayout box = Ui.tile(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (index > 0) lp.leftMargin = Ui.dp(this, 8);
        box.setLayoutParams(lp);

        TextView v = Ui.metric(this, value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        box.addView(v);
        TextView l = Ui.micro(this, label);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        l.setLetterSpacing(0.06f);
        l.setPadding(0, Ui.dp(this, 2), 0, 0);
        box.addView(l);
        parent.addView(box);
        return v;
    }

    /** 首页的「反封号」入口卡：一眼看到保护状态，点进去是防护页。 */
    private View buildHomeGuardCard() {
        LinearLayout card = Ui.card(this);
        card.setOnClickListener(v -> selectTab(3));
        Ui.clickableRow(this, card, 20);

        RiskGuard guard = RiskGuard.sharedOrNull();
        RiskGuard.Config cfg = guard == null ? new RiskGuard.Config() : guard.config();
        int cooling = countCoolingChannels();
        int riskToday = countRiskToday();

        // 手写标题行（而不是 Ui.headerRow）：副标题里的数字要随请求实时变化，
        // 需要留住 TextView 引用在 refreshStatus() 里改。
        LinearLayout head = Ui.row(this);
        head.addView(Ui.iconBadge(this, Ui.ICON_SHIELD, Ui.CYAN));
        LinearLayout headTexts = Ui.column(this);
        LinearLayout.LayoutParams hlp = Ui.weight1();
        hlp.leftMargin = Ui.dp(this, 12);
        headTexts.setLayoutParams(hlp);
        homeGuardTitle = Ui.strong(this, "反封号保护 · " + guardModeName(cfg.mode));
        homeGuardSub = Ui.micro(this, "今日 " + (guard == null ? 0 : guard.totalRequestsToday())
                + " 次请求 · 冷却 " + cooling + " 个 · 风控 " + riskToday + " 次");
        homeGuardSub.setPadding(0, Ui.dp(this, 3), 0, 0);
        headTexts.addView(homeGuardTitle);
        headTexts.addView(homeGuardSub);
        head.addView(headTexts);
        head.addView(Ui.icon(this, Ui.ICON_CHEVRON, 15, Ui.DIM));
        card.addView(head);

        homeGuardLine = Ui.caption(this, guardModeHint(cfg.mode));
        homeGuardLine.setPadding(0, Ui.dp(this, 12), 0, 0);
        card.addView(homeGuardLine);

        TextView link = Ui.caption(this, "调整每个渠道的节奏 →");
        link.setTextColor(Ui.CYAN);
        link.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        link.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(link);
        return card;
    }

    /** 档位的中文名。 */
    static String guardModeName(String mode) {
        if (RiskGuard.MODE_OFF.equals(mode)) return "已关闭";
        if (RiskGuard.MODE_CONSERVATIVE.equals(mode)) return "保守";
        if (RiskGuard.LEVEL_RELAXED.equals(mode)) return "宽松";
        return "均衡";
    }

    /** 档位的一句话解释（首页与防护页共用）。 */
    static String guardModeHint(String mode) {
        if (RiskGuard.MODE_OFF.equals(mode)) {
            return "保护已关闭：只记录风控事件，不限制节奏，也不自动冷却。";
        }
        if (RiskGuard.MODE_CONSERVATIVE.equals(mode)) {
            return "保守：请求间隔翻倍、每账号只允许 1 条并发、每日上限收紧 —— 刚被风控过就选它。";
        }
        return "均衡：请求按渠道排队、带随机抖动，触发风控或限流后自动冷却并返回 429，冷却期间一个字节都不发上游。";
    }

    /** 统计：处于冷却 / 暂停的渠道数。 */
    private int countCoolingChannels() {
        RiskGuard guard = RiskGuard.sharedOrNull();
        if (guard == null) return 0;
        int n = 0;
        for (Channel c : config.channels()) {
            RiskGuard.Status s = guard.status(c);
            if (s.cooling || s.paused) n += 1;
        }
        return n;
    }

    /** 统计：今天累计风控事件次数。 */
    private int countRiskToday() {
        RiskGuard guard = RiskGuard.sharedOrNull();
        if (guard == null) return 0;
        int n = 0;
        for (Channel c : config.channels()) n += guard.status(c).riskToday;
        return n;
    }

    /** 把一个「复制」图标按钮包成可点击方块（避免占用值那一行的宽度）。 */
    private View copyIconButton(ValueSource source) {
        LinearLayout box = new LinearLayout(this);
        box.setGravity(android.view.Gravity.CENTER);
        int size = Ui.dp(this, 38);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.leftMargin = Ui.dp(this, 12);
        box.setLayoutParams(lp);
        box.setBackground(Ui.surface(this, Ui.alpha(Ui.BLUE, 0x2E), Ui.alpha(Ui.BLUE, 0x12),
                Ui.alpha(Ui.BLUE, 0x4A), 12, 0));
        box.addView(Ui.icon(this, Ui.ICON_COPY, 16, Ui.BLUE));
        box.setOnClickListener(new CopyClickListener(this, source));
        Ui.tap(box, 12);
        box.setContentDescription("复制");
        return box;
    }

    /**
     * 接入信息块：小标签 + 等宽值 + 右侧复制按钮。
     *
     * <p>整块装进凹陷面板（{@link Ui#inset}）而非裸排在卡片上：
     * 值有边界，复制按钮也有落点，看起来像「一个可以操作的东西」。
     */
    private View fieldBlock(String label, ValueSource source, boolean secret) {
        LinearLayout panel = Ui.inset(this);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.topMargin = Ui.dp(this, 8);
        panel.setLayoutParams(plp);

        LinearLayout row = Ui.row(this);

        LinearLayout texts = Ui.column(this);
        texts.setLayoutParams(Ui.weight1());

        TextView tag = Ui.sectionLabel(this, label.toUpperCase(java.util.Locale.ROOT));
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tag.setLetterSpacing(0.16f);
        tag.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        texts.addView(tag);

        // 值用「按可用宽度自动缩字号」的等宽文本：Key 有 44 字符，
        // 窄屏必须缩到放得下，**不能靠省略号或裁切**（裁切看起来就像复制不全）。
        TextView value = Ui.monoFit(this, source.get(), 13, 8);
        value.setPadding(0, Ui.dp(this, 5), 0, 0);
        value.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        texts.addView(value);

        row.addView(texts);
        row.addView(copyIconButton(source));
        panel.addView(row);
        return panel;
    }

    /**
     * 构建「局域网地址」行，供**其他设备**填 Base URL。
     *
     * <p>三种状态分别处理，不留空白让用户猜：
     * <ol>
     *   <li>未开启局域网 → 提示去设置里打开；</li>
     *   <li>已开启但拿不到地址（没连 Wi-Fi、没开共享）→ 如实说；</li>
     *   <li>拿到地址 → 显示完整 URL + 复制按钮；有多个候选时列出来，
     *       因为 USB 共享和 Wi-Fi 的地址不一样，用户得挑对的那个。</li>
     * </ol>
     */
    private View buildLanAddressRow() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 2));

        if (!config.lan()) {
            LinearLayout panel = Ui.inset(this);
            LinearLayout hintRow = Ui.row(this);
            hintRow.addView(Ui.icon(this, Ui.ICON_LOCK, 14, Ui.DIM));
            TextView off = Ui.caption(this, "局域网未开启：其他设备无法访问。到「设置」里打开「允许局域网访问」。");
            off.setLayoutParams(Ui.weight1());
            off.setPadding(Ui.dp(this, 8), 0, 0, 0);
            off.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            hintRow.addView(off);
            panel.addView(hintRow);
            box.addView(panel);
            return box;
        }

        java.util.List<LanAddress.Candidate> all = LanAddress.list();
        if (all.isEmpty()) {
            TextView none = Ui.caption(this,
                    "已开启局域网，但当前没有可用地址 —— 请连接 Wi-Fi 或开启 USB 网络共享。");
            none.setTextColor(Ui.YELLOW);
            box.addView(none);
            return box;
        }

        TextView title = Ui.sectionLabel(this, "局域网地址（其他设备填这个）");
        title.setPadding(0, 0, 0, Ui.dp(this, 6));
        box.addView(title);

        // 最多列 3 个，避免蜂窝/虚拟网卡把界面撑爆
        int shown = 0;
        for (LanAddress.Candidate cand : all) {
            if (shown >= 3) break;
            shown += 1;

            LinearLayout row = Ui.row(this);
            row.setPadding(0, Ui.dp(this, 3), 0, 0);

            String url = "http://" + cand.ip + ":" + config.port() + "/v1";
            TextView value = Ui.monoFit(this, url, 12, 8);
            value.setLayoutParams(Ui.weight1());
            value.setTextColor(Ui.CYAN);
            row.addView(value);

            Button copy = Ui.linkButton(this, "复制", Ui.BLUE);
            copy.setOnClickListener(new CopyClickListener(this, new FixedValue(url)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = Ui.dp(this, 8);
            row.addView(copy, lp);
            box.addView(row);

            // 标注网卡来源；蜂窝地址别的设备连不上，必须说明
            String note = cand.iface + (LanAddress.looksReachable(cand.iface)
                    ? "" : "（该网卡通常无法被其他设备访问）");
            TextView cap = Ui.micro(this, note);
            cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            cap.setTextColor(LanAddress.looksReachable(cand.iface) ? Ui.DIM : Ui.YELLOW);
            cap.setPadding(Ui.dp(this, 2), Ui.dp(this, 2), 0, 0);
            box.addView(cap);
        }
        return box;
    }

    

    /** ② 登录平台账号卡。 */
    private View buildLoginCard() {
        LinearLayout card = Ui.card(this);

        // 一键签到：能签的渠道逐个点太麻烦，而且「今天签没签」用户不会记得
        Button checkinAll = Ui.linkButton(this, "一键签到", Ui.BLUE);
        checkinAll.setOnClickListener(new CheckinAllClickListener(this));
        card.addView(Ui.headerRow(this, Ui.ICON_USER, Ui.BLUE, "平台账号",
                "登录后自动同步模型、额度与签到", checkinAll));

        // 说明只留一句：原来那五条「各平台怎么登录」占了半屏，而用户真正
        // 需要的是「点登录按钮」——细节在登录对话框里已经写了。
        TextView hint = Ui.caption(this,
                "七个渠道都能在 App 内直接登录。签到与额度查询也走同一套风控节奏，"
                        + "不会因为「打开 App」就把账号撞进风控。");
        hint.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 2));
        card.addView(hint);

        loginContainer = Ui.column(this);
        card.addView(loginContainer);

        return card;
    }

    /** 「一键签到」按钮。 */
    private static final class CheckinAllClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;

        CheckinAllClickListener(MainActivity a) {
            this.ref = new WeakReference<>(a);
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a != null) a.startCheckinAll();
        }
    }

    /** ③ 已配置渠道卡：标题卡 + 一串独立的渠道卡片（可长按拖动排序）。 */
    private View buildChannelsCard() {
        LinearLayout wrap = Ui.column(this);

        LinearLayout head = Ui.card(this);
        head.addView(Ui.headerRow(this, Ui.ICON_LAYERS, Ui.PURPLE, "渠道与模型",
                "对外模型 id 写作 <渠道>:<模型>", null));

        // 排序说明：默认是固定顺序，拖过之后才变成自定义顺序 —— 两种状态要说清，
        // 否则用户会疑惑「为什么新加的渠道跑到最下面」。
        channelOrderHint = Ui.micro(this, channelOrderHintText());
        channelOrderHint.setPadding(0, Ui.dp(this, 12), 0, 0);
        head.addView(channelOrderHint);

        Button addAll = Ui.button(this, "添加 API Key 渠道", 0);
        addAll.setOnClickListener(new AddChannelClickListener(this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 46));
        lp.topMargin = Ui.dp(this, 14);
        head.addView(addAll, lp);
        wrap.addView(head);

        // 渠道容器单独挂在页面里（而不是塞进上面那张卡）：
        // 每张渠道卡要能独立拖动、独立抬升，套两层卡片会显得厚重。
        channelContainer = Ui.column(this);
        channelContainer.setClipChildren(false);
        wrap.addView(channelContainer);
        wrap.setClipChildren(false);

        return wrap;
    }

    /**
     * 「设置行」：左侧图标 + 标题 + 说明，右侧值 + 按钮。
     *
     * <p>设置页原来每一行都是手写的（缩进、间距、字号各写一遍），
     * 结果四行看起来分属三个 App。收成一个组件后，加一行只是加一次调用。
     */
    private LinearLayout settingRow(int iconKind, int iconColor, String title, String hint,
                                    View value, View action, boolean withTopGap) {
        LinearLayout row = Ui.row(this);
        if (withTopGap) row.setPadding(0, Ui.dp(this, 16), 0, 0);

        row.addView(Ui.iconBadge(this, iconKind, iconColor));

        LinearLayout texts = Ui.column(this);
        LinearLayout.LayoutParams tlp = Ui.weight1();
        tlp.leftMargin = Ui.dp(this, 12);
        texts.setLayoutParams(tlp);
        texts.addView(Ui.body(this, title));
        if (hint != null && !hint.isEmpty()) {
            TextView h = Ui.micro(this, hint);
            h.setPadding(0, Ui.dp(this, 3), 0, 0);
            texts.addView(h);
        }
        row.addView(texts);

        if (value != null) {
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            vlp.leftMargin = Ui.dp(this, 8);
            row.addView(value, vlp);
        }
        if (action != null) {
            Ui.marginLeft(this, action, 10);
            row.addView(action);
        }
        return row;
    }

    /** ④-1 接入设置卡（端口 / 局域网）。 */
    private View buildPortCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_GEAR, Ui.BLUE, "接入设置",
                "改端口或局域网后需要重启网关", null));

        card.addView(Ui.divider(this));

        portValue = Ui.mono(this, String.valueOf(config.port()));
        portValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        Button editPort = Ui.linkButton(this, "修改", Ui.BLUE);
        editPort.setOnClickListener(new EditPortClickListener(this));
        card.addView(settingRow(Ui.ICON_PULSE, Ui.BLUE, "监听端口",
                "客户端 Base URL 里的端口号", portValue, editPort, false));

        lanValue = Ui.pill(this, config.lan() ? "已开启" : "已关闭",
                config.lan() ? Ui.GREEN : Ui.DIM);
        Button toggleLan = Ui.linkButton(this, "切换", Ui.BLUE);
        toggleLan.setOnClickListener(new ToggleLanClickListener(this));
        card.addView(settingRow(Ui.ICON_GLOBE, Ui.CYAN, "局域网访问",
                "开启后其他设备可访问", lanValue, toggleLan, true));

        return card;
    }

    /** ④-2 后台保活卡。 */
    private View buildKeepAliveCard() {
        // 为什么单独一张卡：前台服务只能挡住「普通后台回收」，挡不住
        // 电池优化 / 厂商自启动策略 —— 那两层是**系统策略**，App 自己改不了，
        // 只能带用户去对应设置页。所以这里如实显示当前状态并给跳转入口，
        // 而不是假装「已保活」。
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_LOCK, Ui.YELLOW, "后台保活",
                "不做这一步，息屏后网关会被系统冻结", null));

        card.addView(Ui.divider(this));

        LinearLayout battRow = Ui.row(this);
        LinearLayout battTexts = Ui.column(this);
        battTexts.setLayoutParams(Ui.weight1());
        battTexts.addView(Ui.body(this, "忽略电池优化"));
        boolean ignoring = KeepAlive.isIgnoringBatteryOptimizations(this);
        battTexts.addView(Ui.micro(this, ignoring
                ? "已加入白名单，息屏后不会被冻结"
                : "未加入白名单，息屏几分钟后可能断连"));
        battRow.addView(battTexts);
        TextView battValue = Ui.caption(this, ignoring ? "已开启" : "未开启");
        battValue.setTextColor(ignoring ? Ui.GREEN : Ui.YELLOW);
        battRow.addView(battValue);
        Button battBtn = Ui.linkButton(this, ignoring ? "已设置" : "去设置", Ui.BLUE);
        battBtn.setOnClickListener(new KeepAliveClickListener(this, KeepAliveClickListener.BATTERY));
        Ui.marginLeft(this, battBtn, 8);
        battRow.addView(battBtn);
        card.addView(battRow);

        LinearLayout autoRow = Ui.row(this);
        autoRow.setPadding(0, Ui.dp(this, 12), 0, 0);
        LinearLayout autoTexts = Ui.column(this);
        autoTexts.setLayoutParams(Ui.weight1());
        autoTexts.addView(Ui.body(this, "自启动 / 后台运行"));
        autoTexts.addView(Ui.micro(this, "国产 ROM 需要手动允许，否则划掉任务后会被清理"));
        autoRow.addView(autoTexts);
        Button autoBtn = Ui.linkButton(this, "去设置", Ui.BLUE);
        autoBtn.setOnClickListener(new KeepAliveClickListener(this, KeepAliveClickListener.AUTOSTART));
        Ui.marginLeft(this, autoBtn, 8);
        autoRow.addView(autoBtn);
        card.addView(autoRow);

        // 厂商专属路径提示（各家菜单名不一样，直接说清去哪点最省事）
        TextView hint = Ui.caption(this, KeepAlive.autoStartHint());
        hint.setPadding(0, Ui.dp(this, 12), 0, 0);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        card.addView(hint);

        return card;
    }

    /** ④-3 关于卡：一句话说清产品定位与数据去向。 */
    private View buildAboutCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_INFO, Ui.MUTED, "关于",
                "Mobile Model Hub · 在手机上把模型聚合成一个端点", null));
        TextView text = Ui.caption(this,
                "所有账号凭据、API Key 与聊天内容都只在本机流转：网关只监听本机回环，"
                        + "请求直接转发给你选择的平台，不经过任何第三方服务器。\n\n"
                        + "反封号引擎（RiskGuard）为每个渠道单独维护节奏与冷却，"
                        + "它不会加速请求，只会让请求更像真人操作。");
        text.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(text);
        return card;
    }

    /** ⑤ 日志卡（点「收起」折叠）：做成终端控制台，而不是一段灰字。 */
    private View buildLogCard() {
        LinearLayout card = Ui.card(this);

        // 标题行右侧两个低权重操作：「收起」与「清空」。
        // 用 textButton 而不是链接按钮：日志是辅助信息，操作不该比内容更显眼。
        TextView toggle = Ui.textButton(this, "收起", Ui.MUTED);
        Button clear = Ui.textButton(this, "清空", Ui.DIM);
        clear.setOnClickListener(new ClearLogClickListener(this));
        LinearLayout actions = Ui.row(this);
        actions.addView(clear);
        Ui.marginLeft(this, toggle, 6);
        actions.addView(toggle);
        card.addView(Ui.headerRow(this, Ui.ICON_TERMINAL, Ui.CYAN, "运行日志",
                "最近的转发、拦截与续期记录", actions));

        // 终端面板：更暗的底 + 等宽字 + 青色描边，让它一眼是「控制台」。
        LinearLayout console = Ui.inset(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = Ui.dp(this, 14);
        console.setLayoutParams(clp);
        console.setBackground(Ui.surface(this, 0xFF060A0E, 0xFF04070A,
                Ui.alpha(Ui.CYAN, 0x1F), 14, 0));

        logText = new TextView(this);
        logText.setTextColor(0xFF8FB3A8);
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setLineSpacing(Ui.dp(this, 3), 1f);
        logText.setText(LOG_IDLE);
        console.addView(logText);

        logContainer = Ui.column(this);
        logContainer.addView(console);
        card.addView(logContainer);

        toggle.setOnClickListener(new LogToggleClickListener(this, toggle));
        return card;
    }

    /** 日志为空时的占位（终端风格）。 */
    private static final String LOG_IDLE = "$ 等待网关事件…";

    // -----------------------------------------------------------------------
    // ⑥ 防护页（反封号）
    // -----------------------------------------------------------------------

    /** 防护页：档位 + 摘要 + 每渠道状态 + 最近事件 + 说明。 */
    private View buildGuardPage() {
        LinearLayout wrap = Ui.column(this);
        wrap.addView(buildGuardModeCard());
        wrap.addView(buildGuardSummaryCard());
        wrap.addView(buildGuardChannelsCard());
        wrap.addView(buildGuardEventsCard());
        wrap.addView(buildFingerprintCard());
        wrap.addView(buildGuardHelpCard());
        return wrap;
    }

    /** 档位选择卡：关闭 / 均衡 / 保守 + Key 轮换开关。 */
    private View buildGuardModeCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_SHIELD, Ui.CYAN, "保护档位",
                "所有渠道共用一套节奏，可按渠道单独覆盖", null));

        RiskGuard guard = RiskGuard.sharedOrNull();
        RiskGuard.Config cfg = guard == null ? new RiskGuard.Config() : guard.config();
        guardModeDesc = Ui.caption(this, guardModeHint(cfg.mode));
        guardModeDesc.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(guardModeDesc);

        // 三段式选择器：三个按钮等宽，选中项填色
        LinearLayout segmented = Ui.row(this);
        segmented.setPadding(0, Ui.dp(this, 10), 0, 0);
        guardModeButtons.clear();
        guardModeButtons.add(buildModeButton(segmented, "关闭", RiskGuard.MODE_OFF));
        guardModeButtons.add(buildModeButton(segmented, "均衡", RiskGuard.MODE_BALANCED));
        guardModeButtons.add(buildModeButton(segmented, "保守", RiskGuard.MODE_CONSERVATIVE));
        updateGuardModeButtons();
        card.addView(segmented);

        // 多 Key 轮换（代理型渠道用；登录型只有一个凭据，开了也无副作用）
        LinearLayout keyRow = Ui.row(this);
        keyRow.setPadding(0, Ui.dp(this, 14), 0, 0);
        LinearLayout keyTexts = Ui.column(this);
        keyTexts.setLayoutParams(Ui.weight1());
        keyTexts.addView(Ui.body(this, "多 Key 轮换"));
        keyTexts.addView(Ui.micro(this, "API Key 渠道某个 Key 被限流时，自动换下一个"));
        keyRow.addView(keyTexts);
        android.widget.Switch keySwitch = new android.widget.Switch(this);
        keySwitch.setChecked(cfg.rotateKeys);
        keySwitch.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.CYAN));
        keySwitch.setThumbTintList(android.content.res.ColorStateList.valueOf(
                cfg.rotateKeys ? Ui.CYAN : Ui.DIM));
        keySwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            RiskGuard g = RiskGuard.sharedOrNull();
            if (g == null) return;
            RiskGuard.Config next = g.config().copy();
            next.rotateKeys = isChecked;
            g.saveConfig(next);
            keySwitch.setThumbTintList(android.content.res.ColorStateList.valueOf(
                    isChecked ? Ui.CYAN : Ui.DIM));
            appendLog("[guard] 多 Key 轮换已" + (isChecked ? "开启" : "关闭"));
        });
        keyRow.addView(keySwitch);
        card.addView(keyRow);
        return card;
    }

    /** 单个档位按钮（等宽、选中填色）。 */
    private Button buildModeButton(LinearLayout parent, String text, String mode) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setStateListAnimator(null);
        b.setMinHeight(Ui.dp(this, 38));
        b.setMinimumHeight(Ui.dp(this, 38));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setTag(mode);
        b.setOnClickListener(v -> applyGuardMode((String) v.getTag()));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (parent.getChildCount() > 0) lp.leftMargin = Ui.dp(this, 8);
        b.setLayoutParams(lp);
        parent.addView(b);
        return b;
    }

    /** 应用全局档位（写存储 + 刷新界面）。 */
    private void applyGuardMode(String mode) {
        RiskGuard guard = RiskGuard.sharedOrNull();
        if (guard == null) return;
        RiskGuard.Config cfg = guard.config().copy();
        cfg.mode = RiskGuard.normalizeMode(mode);
        guard.saveConfig(cfg);
        updateGuardModeButtons();
        if (guardModeDesc != null) guardModeDesc.setText(guardModeHint(cfg.mode));
        appendLog("[guard] 保护档位已切换为「" + guardModeName(cfg.mode) + "」");
        refreshGuard();
        Toast.makeText(this, "保护档位：" + guardModeName(cfg.mode), Toast.LENGTH_SHORT).show();
    }

    /** 刷新三段选择器的选中态。 */
    private void updateGuardModeButtons() {
        RiskGuard guard = RiskGuard.sharedOrNull();
        String mode = guard == null ? RiskGuard.MODE_BALANCED : guard.config().mode;
        for (Button b : guardModeButtons) {
            String m = (String) b.getTag();
            boolean on = m.equals(mode);
            int color = RiskGuard.MODE_OFF.equals(m) ? Ui.MUTED
                    : (RiskGuard.MODE_CONSERVATIVE.equals(m) ? Ui.YELLOW : Ui.CYAN);
            // 选中态用「渐变浅色底 + 同色描边 + 同色文字」而不是整块实心：
            // 实心色块在深色界面上过于抢眼，也会把相邻两段挤得像粘连。
            b.setTextColor(on ? color : Ui.DIM);
            b.setTypeface(Typeface.create("sans-serif-medium",
                    on ? Typeface.BOLD : Typeface.NORMAL));
            b.setBackground(on
                    ? Ui.roundRectGrad(Ui.alpha(color, 0x2E), Ui.alpha(color, 0x12),
                            Ui.dp(this, 12), Ui.alpha(color, 0x80), Ui.dp(this, 1))
                    : Ui.roundRect(0x00000000, Ui.dp(this, 12), Ui.BORDER, Ui.dp(this, 1)));
        }
    }

    /** 摘要卡：今日请求 / 冷却中 / 今日风控 + 全部暂停/恢复。 */
    private View buildGuardSummaryCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_BOLT, Ui.YELLOW, "当前状态",
                "冷却期间网关直接回 429，不向上游发请求", null));

        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setPadding(0, Ui.dp(this, 12), 0, 0);
        guardReqValue = buildStat(stats, "今日请求", "0", 0);
        guardCoolValue = buildStat(stats, "冷却中", "0", 1);
        guardRiskValue = buildStat(stats, "今日风控", "0", 2);
        card.addView(stats);

        LinearLayout actions = Ui.row(this);
        actions.setPadding(0, Ui.dp(this, 12), 0, 0);
        Button pauseAll = Ui.linkButton(this, "全部暂停 1 小时", Ui.YELLOW);
        pauseAll.setOnClickListener(v -> pauseAllChannels());
        Button resumeAll = Ui.linkButton(this, "全部恢复", Ui.GREEN);
        Ui.marginLeft(this, resumeAll, 8);
        resumeAll.setOnClickListener(v -> resumeAllChannels());
        actions.addView(pauseAll);
        actions.addView(resumeAll);
        card.addView(actions);
        return card;
    }

    /** 按渠道列出的防护状态。 */
    private View buildGuardChannelsCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_LAYERS, Ui.CYAN, "按渠道",
                "点一行可暂停、恢复或单独调档", null));
        guardChannelContainer = Ui.column(this);
        card.addView(guardChannelContainer);
        return card;
    }

    /** 最近风控事件。 */
    private View buildGuardEventsCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_WARN, Ui.YELLOW, "最近风控事件",
                "最多保留 40 条，跨重启保留", null));
        guardEventContainer = Ui.column(this);
        guardEventContainer.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(guardEventContainer);
        return card;
    }

    /** 「它怎么工作」说明卡。 */
    private View buildGuardHelpCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_INFO, Ui.MUTED, "它怎么工作",
                "只减速，不加速 —— 目标是账号活得久", null));
        String[] lines = {
                "① 节奏：同一渠道相邻请求至少间隔固定时长，并带 ±30% 随机抖动。"
                        + "完全等距的请求本身也是机器特征。",
                "② 并发：每个账号同时最多 2 条请求，超出的排队；排太久就回 429 让客户端退避。",
                "③ 冷却：识别到 3012 / unusual activity / 429 后，按 1×→3×→9× 指数冷却，"
                        + "冷却期间一个字节都不发上游。",
                "④ 上限：每个渠道有每日请求上限，防止客户端的重试循环把额度与风控额度烧光。"
        };
        for (String line : lines) {
            TextView v = Ui.caption(this, line);
            v.setPadding(0, Ui.dp(this, 8), 0, 0);
            card.addView(v);
        }
        return card;
    }

    /** 全部暂停 1 小时。 */
    private void pauseAllChannels() {
        RiskGuard guard = RiskGuard.sharedOrNull();
        if (guard == null) return;
        long ms = 60L * 60L * 1000L;
        for (Channel c : config.channels()) guard.pause(c, ms, "手动全部暂停");
        appendLog("[guard] 已暂停全部渠道 1 小时");
        refreshGuard();
        Toast.makeText(this, "已暂停全部渠道 1 小时", Toast.LENGTH_SHORT).show();
    }

    /** 全部恢复。 */
    private void resumeAllChannels() {
        RiskGuard guard = RiskGuard.sharedOrNull();
        if (guard == null) return;
        for (Channel c : config.channels()) guard.resume(c);
        appendLog("[guard] 已恢复全部渠道");
        refreshGuard();
        Toast.makeText(this, "已恢复全部渠道", Toast.LENGTH_SHORT).show();
    }

    // -----------------------------------------------------------------------
    // ⑥b 指纹伪装（见 Fingerprint）
    // -----------------------------------------------------------------------

    /**
     * 指纹伪装卡：全局档位 + 每渠道画像一览 + 一致性诊断。
     *
     * <p>为什么把「诊断」放在这里而不是藏进日志：伪装的成败取决于**头之间是否
     * 自洽**，而自洽是能用清单说清楚的。藏起来的话，用户只会看到「我开了伪装
     * 但还是被拦」，然后去猜。
     */
    private View buildFingerprintCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.headerRow(this, Ui.ICON_LOCK, Ui.PURPLE, "指纹伪装",
                "让每个渠道的请求像各自的官方客户端发出的", null));

        fpDesc = Ui.caption(this, fpModeHint(Fingerprint.globalMode()));
        fpDesc.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(fpDesc);

        // 三段式：关闭 / 均衡 / 严格
        LinearLayout segmented = Ui.row(this);
        segmented.setPadding(0, Ui.dp(this, 10), 0, 0);
        fpModeButtons.clear();
        fpModeButtons.add(buildFpModeButton(segmented, "关闭", Fingerprint.MODE_OFF));
        fpModeButtons.add(buildFpModeButton(segmented, "均衡", Fingerprint.MODE_BALANCED));
        fpModeButtons.add(buildFpModeButton(segmented, "严格", Fingerprint.MODE_STRICT));
        updateFpModeButtons();
        card.addView(segmented);

        fpChannelContainer = Ui.column(this);
        fpChannelContainer.setPadding(0, Ui.dp(this, 12), 0, 0);
        card.addView(fpChannelContainer);

        TextView note = Ui.micro(this, "只补不改：上游契约要求的头（Accept / X-Domain / "
                + "cosy-* / X-Device-Mid …）一个字节都不动。稳定身份（安装号 / 会话号）"
                + "随渠道落盘，跨重启不变 —— 每次换设备号正是 ZCode 3012 的触发条件。");
        note.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(note);
        return card;
    }

    /** 单个指纹档位按钮（与防护页的档位按钮同款视觉）。 */
    private Button buildFpModeButton(LinearLayout parent, String text, String mode) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setStateListAnimator(null);
        b.setMinHeight(Ui.dp(this, 38));
        b.setMinimumHeight(Ui.dp(this, 38));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setTag(mode);
        b.setOnClickListener(v -> applyFpMode((String) v.getTag()));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (parent.getChildCount() > 0) lp.leftMargin = Ui.dp(this, 8);
        b.setLayoutParams(lp);
        parent.addView(b);
        return b;
    }

    /** 应用全局指纹档位。 */
    private void applyFpMode(String mode) {
        config.setFpMode(mode);
        updateFpModeButtons();
        if (fpDesc != null) fpDesc.setText(fpModeHint(Fingerprint.globalMode()));
        appendLog("[fingerprint] 指纹伪装已切换为「" + fpModeName(Fingerprint.globalMode()) + "」");
        refreshFingerprint();
        Toast.makeText(this, "指纹伪装：" + fpModeName(Fingerprint.globalMode()),
                Toast.LENGTH_SHORT).show();
    }

    /** 刷新三段选择器的选中态。 */
    private void updateFpModeButtons() {
        String mode = Fingerprint.globalMode();
        for (Button b : fpModeButtons) {
            String m = (String) b.getTag();
            boolean on = m.equals(mode);
            int color = Fingerprint.MODE_OFF.equals(m) ? Ui.MUTED
                    : (Fingerprint.MODE_STRICT.equals(m) ? Ui.YELLOW : Ui.PURPLE);
            b.setTextColor(on ? color : Ui.DIM);
            b.setTypeface(Typeface.create("sans-serif-medium",
                    on ? Typeface.BOLD : Typeface.NORMAL));
            b.setBackground(on
                    ? Ui.roundRectGrad(Ui.alpha(color, 0x2E), Ui.alpha(color, 0x12),
                            Ui.dp(this, 12), Ui.alpha(color, 0x80), Ui.dp(this, 1))
                    : Ui.roundRect(0x00000000, Ui.dp(this, 12), Ui.BORDER, Ui.dp(this, 1)));
        }
    }

    /** 档位名（界面用）。 */
    private static String fpModeName(String mode) {
        if (Fingerprint.MODE_OFF.equals(mode)) return "关闭";
        if (Fingerprint.MODE_STRICT.equals(mode)) return "严格";
        return "均衡";
    }

    /** 档位的一句话解释。 */
    private static String fpModeHint(String mode) {
        if (Fingerprint.MODE_OFF.equals(mode)) {
            return "关闭：请求头保持原样（仍会给出一致性诊断，方便对照）";
        }
        if (Fingerprint.MODE_STRICT.equals(mode)) {
            return "严格：在均衡之上再补会话级请求 ID 与各画像的可选头 —— 最像，但多几个头";
        }
        return "均衡（推荐）：补每个渠道画像里「本来就有、我们漏了」的头，既有值一律不动";
    }

    /** 刷新指纹卡里的每渠道画像与一致性诊断。 */
    private void refreshFingerprint() {
        if (fpChannelContainer == null) return;
        fpChannelContainer.removeAllViews();
        java.util.List<Channel> list = config.channels();
        if (list.isEmpty()) {
            fpChannelContainer.addView(Ui.caption(this, "还没有渠道 —— 添加一个之后这里会逐条列出"
                    + "它声称的客户端身份。"));
            return;
        }
        for (int i = 0; i < list.size(); i += 1) {
            if (i > 0) {
                View line = new View(this);
                line.setBackgroundColor(Ui.BORDER);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
                lp.topMargin = Ui.dp(this, 8);
                lp.bottomMargin = Ui.dp(this, 8);
                fpChannelContainer.addView(line, lp);
            }
            fpChannelContainer.addView(buildFingerprintRow(list.get(i)));
        }
    }

    /** 一行指纹画像：渠道名 + 画像摘要 + 一致性状态（点一行改单渠道档位）。 */
    private View buildFingerprintRow(Channel c) {
        LinearLayout box = Ui.column(this);
        box.setPadding(0, 0, 0, 0);

        LinearLayout head = Ui.row(this);
        TextView name = Ui.body(this, c.displayTitle());
        name.setLayoutParams(Ui.weight1());
        head.addView(name);
        // 单渠道档位胶囊（空 = 跟随全局）
        String level = c.fpMode == null ? "" : c.fpMode.trim();
        String pillText = level.isEmpty() ? "跟随全局" : fpModeName(level);
        head.addView(Ui.pill(this, pillText,
                level.isEmpty() ? Ui.MUTED : (Fingerprint.MODE_OFF.equals(level) ? Ui.MUTED
                        : (Fingerprint.MODE_STRICT.equals(level) ? Ui.YELLOW : Ui.PURPLE))));
        box.addView(head);

        Fingerprint.Profile p = Fingerprint.profileOf(c);
        TextView profile = Ui.mono(this, p.summary());
        profile.setPadding(0, Ui.dp(this, 4), 0, 0);
        box.addView(profile);

        // 一致性诊断：把「拟发出去的头」过一遍 lint。
        // 这里刻意显示**分类结果**而不是一堆原始头：用户要的是「有没有不一致」。
        java.util.Map<String, String> outgoing = new java.util.LinkedHashMap<>();
        String ua = p.ua == null ? "" : p.ua;
        if (!ua.isEmpty()) outgoing.put("User-Agent", ua);
        for (java.util.Map.Entry<String, String> e : p.add.entrySet()) {
            outgoing.put(e.getKey(), e.getValue());
        }
        if (LoginProviders.RACCOON.equals(c.loginType)) {
            // Raccoon 聊天路径只发 X-Client-Platform（按 dsh-our-free-model 的
            // raccoon-adapter 规格）；X-Client-Version / X-Client-Device-ID 只有
            // 积分、账号信息那些接口才带，**聊天不带**。
            // 诊断必须按**真实会发出去的头**判，否则界面上的「自洽」与实际
            // 请求脱节 —— 那样的诊断没有意义。
            outgoing.put("X-Client-Platform", LoginProviders.RACCOON_CLIENT_PLATFORM);
        }
        java.util.List<Fingerprint.Issue> issues = Fingerprint.lint(p, outgoing);
        if (issues.isEmpty()) {
            TextView ok = Ui.micro(this, "✓ 头之间自洽");
            ok.setTextColor(Ui.GREEN);
            ok.setPadding(0, Ui.dp(this, 4), 0, 0);
            box.addView(ok);
        } else {
            for (Fingerprint.Issue issue : issues) {
                TextView v = Ui.micro(this, (issue.fatal ? "⚠ " : "· ") + issue.detail);
                v.setTextColor(issue.fatal ? Ui.YELLOW : Ui.MUTED);
                v.setPadding(0, Ui.dp(this, 4), 0, 0);
                box.addView(v);
            }
        }
        // 已评估的取舍（例如 ZCode 如实上报 android）用中性色说明，不算缺陷
        for (String noted : p.lintNoted) {
            TextView v = Ui.micro(this, "· 已知取舍：" + noted);
            v.setTextColor(Ui.DIM);
            v.setPadding(0, Ui.dp(this, 4), 0, 0);
            box.addView(v);
        }

        Ui.clickableRow(this, box, 10);
        box.setOnClickListener(v -> showFingerprintDialog(c));
        return box;
    }

    /** 单渠道指纹设置对话框（只改档位；画像本身是按渠道类型算出来的）。 */
    private void showFingerprintDialog(Channel channel) {
        LinearLayout box = Ui.column(this);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, Ui.dp(this, 8), pad, pad);
        box.addView(Ui.strong(this, channel.displayTitle()));

        Fingerprint.Profile p = Fingerprint.profileOf(channel);
        TextView profile = Ui.mono(this, p.summary());
        profile.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 10));
        box.addView(profile);

        box.addView(Ui.micro(this, "该渠道档位"));
        LinearLayout modes = Ui.row(this);
        modes.setPadding(0, Ui.dp(this, 6), 0, 0);
        String[] labels = {"跟随全局", "关闭", "均衡", "严格"};
        String[] values = {Fingerprint.LEVEL_INHERIT, Fingerprint.MODE_OFF,
                Fingerprint.MODE_BALANCED, Fingerprint.MODE_STRICT};
        for (int i = 0; i < labels.length; i += 1) {
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            b.setStateListAnimator(null);
            b.setMinHeight(Ui.dp(this, 36));
            b.setMinimumHeight(Ui.dp(this, 36));
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
            String cur = channel.fpMode == null ? "" : channel.fpMode.trim();
            boolean on = values[i].equals(cur) || (i == 0 && cur.isEmpty());
            b.setTextColor(on ? Ui.PURPLE : Ui.MUTED);
            b.setBackground(on
                    ? Ui.roundRect(Ui.alpha(Ui.PURPLE, 0x22), Ui.dp(this, 9), Ui.PURPLE, Ui.dp(this, 1))
                    : Ui.roundRect(0x00000000, Ui.dp(this, 9), Ui.BORDER, Ui.dp(this, 1)));
            final String value = values[i];
            b.setOnClickListener(v -> {
                Channel fresh = config.findChannel(channel.id);
                if (fresh == null) return;
                fresh.fpMode = value;
                config.upsertChannel(fresh);
                appendLog("[fingerprint:" + channel.id + "] 档位="
                        + (value.isEmpty() ? "跟随全局" : fpModeName(value)));
                dismissQuietly(fpDialog);
                refreshFingerprint();
                Toast.makeText(this, "已保存该渠道的指纹设置", Toast.LENGTH_SHORT).show();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 6);
            b.setLayoutParams(lp);
            modes.addView(b);
        }
        box.addView(modes);

        TextView note = Ui.caption(this, "画像由渠道类型决定（WorkBuddy 是 Electron 桌面 CLI、"
                + "Qoder/MiniMax 是 Go CLI、ZCode/Raccoon 是手机端、CodeArts 是 Web IDE、"
                + "自填 Key 是产品自有标识）。这里只调松紧，不改画像。");
        note.setPadding(0, Ui.dp(this, 12), 0, 0);
        box.addView(note);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .create();
        fpDialog = dialog;
        dialog.show();
    }

    /** 刷新防护页的三块动态内容。 */
    private void refreshGuard() {
        RiskGuard guard = RiskGuard.sharedOrNull();
        if (guard == null) {
            // 指纹卡不依赖反封号引擎（它读的是渠道自身的画像），
            // 所以这条早退路径也必须刷一次 —— 否则 guard 还没建好时整页是空的。
            refreshFingerprint();
            return;
        }
        RiskGuard.Config cfg = guard.config();

        if (guardModeDesc != null) guardModeDesc.setText(guardModeHint(cfg.mode));
        updateGuardModeButtons();

        int requests = guard.totalRequestsToday();
        int cooling = countCoolingChannels();
        int risk = countRiskToday();
        if (guardReqValue != null) guardReqValue.setText(String.valueOf(requests));
        if (guardCoolValue != null) {
            guardCoolValue.setText(String.valueOf(cooling));
            guardCoolValue.setTextColor(cooling > 0 ? Ui.YELLOW : Ui.TEXT);
        }
        if (guardRiskValue != null) {
            guardRiskValue.setText(String.valueOf(risk));
            guardRiskValue.setTextColor(risk > 0 ? Ui.YELLOW : Ui.TEXT);
        }

        if (guardChannelContainer != null) {
            guardChannelContainer.removeAllViews();
            // 与渠道页同一个顺序：两处列的是同一批渠道，顺序不一致会让人以为漏了
            List<Channel> channels = ChannelOrder.sort(config.channels());
            if (channels.isEmpty()) {
                TextView empty = Ui.caption(this, "还没有渠道 —— 先到「账号」页登录，或添加 API Key 渠道。");
                empty.setPadding(0, Ui.dp(this, 8), 0, 0);
                guardChannelContainer.addView(empty);
            } else {
                int i = 0;
                for (Channel c : channels) {
                    i += 1;
                    guardChannelContainer.addView(buildGuardChannelRow(c, guard.status(c)));
                    if (i < channels.size()) guardChannelContainer.addView(Ui.divider(this));
                }
            }
        }

        if (guardEventContainer != null) {
            guardEventContainer.removeAllViews();
            List<RiskGuard.Event> events = guard.recentEvents();
            if (events.isEmpty()) {
                guardEventContainer.addView(Ui.caption(this,
                        "暂无风控事件 —— 当前节奏没有把任何渠道撞进上游风控。"));
            } else {
                int shown = 0;
                for (RiskGuard.Event ev : events) {
                    if (shown >= 6) break;
                    shown += 1;
                    guardEventContainer.addView(buildGuardEventRow(ev));
                }
            }
        }

        // 指纹卡（与风控无关，但同属「防护」页，且渠道改了就跟着变）
        refreshFingerprint();
    }

    /** 一行渠道防护状态。 */
    private View buildGuardChannelRow(Channel c, RiskGuard.Status s) {
        LinearLayout row = Ui.column(this);
        row.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));

        boolean off = RiskGuard.MODE_OFF.equals(s.mode);
        int stateColor = s.paused || s.cooling ? Ui.YELLOW
                : (s.consecutiveRisk > 0 ? Ui.RED
                : (s.slowPct > 100 ? Ui.CYAN : Ui.GREEN));

        // 第一行：状态点 + 名称 + 右侧操作。
        // 状态/档位胶囊挪到第二行 —— 原来四样东西挤一行，「曾触发风控 · 已恢复」
        // 这类长状态会把「暂停」按钮挤出屏幕右缘（窄屏必现）。
        // 状态点放标题行而不是整行左缘：整行居中会让它悬在胶囊那一行的旁边。
        LinearLayout titleRow = Ui.row(this);
        titleRow.addView(Ui.dot(this, off ? Ui.DIM : stateColor));
        TextView name = Ui.body(this,
                Channel.KIND_LOGIN.equals(c.kind) ? c.displayTitle() : c.name);
        name.setLayoutParams(Ui.weight1());
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleRow.addView(name);
        titleRow.addView(buildGuardRowAction(c, s));
        row.addView(titleRow);

        // 下面的行统一缩进到名称起点（状态点 8dp + 右间距 8dp），
        // 让「状态胶囊 / 计数 / 最近风控」看起来都属于这个渠道名下。
        int indent = Ui.dp(this, 16);

        // 第二行：状态胶囊 + 生效档位胶囊。各有整行宽度可用，不再互相挤压
        // （超长截断由 Ui.stylePill 统一处理）。
        LinearLayout chips = Ui.row(this);
        chips.setPadding(indent, Ui.dp(this, 5), 0, 0);
        chips.addView(Ui.pill(this, s.stateText(), stateColor));
        TextView mode = Ui.pill(this, guardModePillText(s.mode), guardModePillColor(s.mode));
        Ui.marginLeft(this, mode, 6);
        chips.addView(mode);
        row.addView(chips);

        StringBuilder meta = new StringBuilder();
        meta.append("节奏 ").append(s.gapMs <= 0 ? "不限" : (s.gapMs + "ms"))
                .append(" · 并发 ").append(s.inFlight).append("/").append(s.maxConcurrent);
        meta.append(" · 今日 ").append(s.requestsToday);
        if (s.dailyCap > 0) meta.append("/").append(s.dailyCap);
        if (s.consecutiveRisk > 0) meta.append(" · 连续风控 ").append(s.consecutiveRisk);
        if (s.slowPct > 100) meta.append(" · 降速 ").append(s.slowPct).append("%");
        TextView metaView = Ui.micro(this, meta.toString());
        metaView.setPadding(indent, Ui.dp(this, 3), 0, 0);
        row.addView(metaView);

        if (!s.lastRiskText.isEmpty()) {
            TextView last = Ui.micro(this, "最近：" + s.lastRiskText);
            last.setTextColor(s.cooling ? Ui.YELLOW : Ui.DIM);
            last.setPadding(indent, Ui.dp(this, 2), 0, 0);
            row.addView(last);
        }

        row.setClickable(true);
        row.setOnClickListener(v -> showGuardDialog(c));
        return row;
    }

    /** 行尾的「暂停 / 恢复」按钮（恢复=绿、暂停=黄，与其余页面的语义一致）。 */
    private Button buildGuardRowAction(Channel c, RiskGuard.Status s) {
        Button action;
        if (s.cooling || s.paused) {
            action = Ui.linkButton(this, "恢复", Ui.GREEN);
            action.setOnClickListener(v -> {
                RiskGuard g = RiskGuard.sharedOrNull();
                if (g != null) g.resume(c);
                appendLog("[guard:" + c.id + "] 已手动恢复");
                refreshGuard();
            });
        } else {
            action = Ui.linkButton(this, "暂停", Ui.YELLOW);
            action.setOnClickListener(v -> {
                RiskGuard g = RiskGuard.sharedOrNull();
                if (g != null) g.pause(c, 60L * 60L * 1000L, "手动暂停");
                appendLog("[guard:" + c.id + "] 已暂停 1 小时");
                refreshGuard();
            });
        }
        return action;
    }

    /** 生效档位的胶囊文案（防护页按渠道行用；与 guardModeName 保持同一套词）。 */
    static String guardModePillText(String mode) {
        if (RiskGuard.MODE_OFF.equals(mode)) return "已关闭保护";
        if (RiskGuard.MODE_CONSERVATIVE.equals(mode)) return "保守";
        if (RiskGuard.LEVEL_RELAXED.equals(mode)) return "宽松";
        return "均衡";
    }

    /** 生效档位的胶囊颜色：关闭=灰、保守=黄、宽松=蓝、均衡=防护青。 */
    static int guardModePillColor(String mode) {
        if (RiskGuard.MODE_OFF.equals(mode)) return Ui.DIM;
        if (RiskGuard.MODE_CONSERVATIVE.equals(mode)) return Ui.YELLOW;
        if (RiskGuard.LEVEL_RELAXED.equals(mode)) return Ui.BLUE;
        return Ui.CYAN;
    }

    /** 一行风控事件：时间 + 渠道 + 说明。 */
    private View buildGuardEventRow(RiskGuard.Event ev) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));

        TextView time = Ui.mono(this, clockText(ev.at));
        time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        time.setTextColor(Ui.DIM);
        time.setMinWidth(Ui.dp(this, 48));
        row.addView(time);

        TextView text = Ui.caption(this, (ev.channelId.isEmpty() ? "" : ev.channelId + " · ") + ev.text);
        text.setLayoutParams(Ui.weight1());
        int c = ev.kind == RiskGuard.KIND_RISK ? Ui.RED
                : (ev.kind == RiskGuard.KIND_RATE_LIMIT ? Ui.YELLOW : Ui.MUTED);
        text.setTextColor(c);
        row.addView(text);
        return row;
    }

    /** HH:mm 时间文本。 */
    static String clockText(long ms) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA);
        return f.format(new java.util.Date(ms));
    }

    /**
     * 单渠道防护设置对话框。
     *
     * <p>为什么用对话框而不是新页面：这里只有三件事（档位 / 每日上限 / 暂停恢复），
     * 单独一页会把「改完回来看状态」变成两次跳转。
     */
    private void showGuardDialog(Channel channel) {
        LinearLayout box = Ui.column(this);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, Ui.dp(this, 8), pad, pad);

        RiskGuard guard = RiskGuard.sharedOrNull();
        RiskGuard.Status st = guard == null ? new RiskGuard.Status() : guard.status(channel);
        box.addView(Ui.strong(this, channel.displayTitle()));
        TextView stateText = Ui.caption(this, st.stateText() + " · 今日 " + st.requestsToday
                + (st.dailyCap > 0 ? "/" + st.dailyCap : "") + " 次");
        stateText.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 10));
        box.addView(stateText);

        TextView modeLabel = Ui.micro(this, "该渠道档位");
        box.addView(modeLabel);
        LinearLayout modes = Ui.row(this);
        modes.setPadding(0, Ui.dp(this, 6), 0, 0);
        String[] labels = {"跟随全局", "宽松", "保守", "关闭"};
        String[] values = {RiskGuard.LEVEL_INHERIT, RiskGuard.LEVEL_RELAXED,
                RiskGuard.MODE_CONSERVATIVE, RiskGuard.LEVEL_OFF};
        Button[] buttons = new Button[labels.length];
        for (int i = 0; i < labels.length; i += 1) {
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            b.setStateListAnimator(null);
            b.setMinHeight(Ui.dp(this, 36));
            b.setMinimumHeight(Ui.dp(this, 36));
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
            boolean on = values[i].equals(channel.guardLevel)
                    || (i == 0 && channel.guardLevel.isEmpty());
            b.setTextColor(on ? Ui.CYAN : Ui.MUTED);
            b.setBackground(on
                    ? Ui.roundRect(Ui.CYAN_SOFT, Ui.dp(this, 9), Ui.CYAN, Ui.dp(this, 1))
                    : Ui.roundRect(0x00000000, Ui.dp(this, 9), Ui.BORDER, Ui.dp(this, 1)));
            final String value = values[i];
            b.setOnClickListener(v -> saveChannelGuard(channel, value, channel.guardDailyCap));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 6);
            b.setLayoutParams(lp);
            buttons[i] = b;
            modes.addView(b);
        }
        box.addView(modes);

        TextView capLabel = Ui.micro(this, "每日请求上限（0 = 按档位，-1 = 不限）");
        capLabel.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 2));
        box.addView(capLabel);

        LinearLayout capRow = Ui.row(this);
        android.widget.EditText capInput = new android.widget.EditText(this);
        capInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        capInput.setText(String.valueOf(channel.guardDailyCap));
        capInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        capInput.setTextColor(Ui.TEXT);
        capInput.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
        capInput.setBackground(Ui.roundRect(Ui.CARD_ALT, Ui.dp(this, 10), Ui.BORDER, Ui.dp(this, 1)));
        capInput.setLayoutParams(Ui.weight1());
        capRow.addView(capInput);
        Button saveCap = Ui.linkButton(this, "保存", Ui.CYAN);
        saveCap.setOnClickListener(v -> {
            int value;
            try {
                value = Integer.parseInt(capInput.getText().toString().trim());
            } catch (Exception e) {
                Toast.makeText(this, "请输入整数", Toast.LENGTH_SHORT).show();
                return;
            }
            saveChannelGuard(channel, channel.guardLevel, value);
        });
        Ui.marginLeft(this, saveCap, 8);
        capRow.addView(saveCap);
        box.addView(capRow);

        TextView quick = Ui.micro(this, "常用：100 · 300 · 600 · 不限(-1)");
        quick.setPadding(0, Ui.dp(this, 4), 0, 0);
        box.addView(quick);

        // 对话框在下面才创建，但按钮回调需要关掉它 —— 用长度 1 的数组做引用
        final AlertDialog[] holder = new AlertDialog[1];

        LinearLayout pauseRow = Ui.row(this);
        pauseRow.setPadding(0, Ui.dp(this, 16), 0, 0);
        Button pause1h = Ui.linkButton(this, "暂停 1 小时", Ui.YELLOW);
        pause1h.setOnClickListener(v -> {
            RiskGuard g = RiskGuard.sharedOrNull();
            if (g != null) g.pause(channel, 60L * 60L * 1000L, "手动暂停");
            appendLog("[guard:" + channel.id + "] 已暂停 1 小时");
            refreshGuard();
            refreshChannelsIfVisible();
            dismissQuietly(holder[0]);
        });
        Button pause6h = Ui.linkButton(this, "暂停 6 小时", Ui.YELLOW);
        Ui.marginLeft(this, pause6h, 8);
        pause6h.setOnClickListener(v -> {
            RiskGuard g = RiskGuard.sharedOrNull();
            if (g != null) g.pause(channel, 6L * 60L * 60L * 1000L, "手动暂停");
            appendLog("[guard:" + channel.id + "] 已暂停 6 小时");
            refreshGuard();
            refreshChannelsIfVisible();
            dismissQuietly(holder[0]);
        });
        Button resume = Ui.linkButton(this, "立即恢复", Ui.GREEN);
        Ui.marginLeft(this, resume, 8);
        resume.setOnClickListener(v -> {
            RiskGuard g = RiskGuard.sharedOrNull();
            if (g != null) g.resume(channel);
            appendLog("[guard:" + channel.id + "] 已手动恢复");
            refreshGuard();
            refreshChannelsIfVisible();
            dismissQuietly(holder[0]);
        });
        pauseRow.addView(pause1h);
        pauseRow.addView(pause6h);
        pauseRow.addView(resume);
        box.addView(pauseRow);

        TextView note = Ui.caption(this, "暂停与冷却都会跨重启保留 —— 这是刻意设计："
                + "被风控后重开 App 不等于解除限制。");
        note.setPadding(0, Ui.dp(this, 12), 0, 0);
        box.addView(note);

        // 用 ScrollView 包一层：小屏上按钮可能排到屏幕外
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .create();
        holder[0] = dialog;
        dialog.show();
    }

    /** 关掉对话框；已经关了就忽略（避免点两次时抛 IllegalStateException）。 */
    private static void dismissQuietly(AlertDialog dialog) {
        if (dialog == null) return;
        try {
            if (dialog.isShowing()) dialog.dismiss();
        } catch (Exception ignored) {
        }
    }

    /** 保存单渠道档位与上限。 */
    private void saveChannelGuard(Channel channel, String level, int dailyCap) {
        Channel fresh = config.findChannel(channel.id);
        if (fresh == null) return;
        fresh.guardLevel = level == null ? "" : level;
        fresh.guardDailyCap = dailyCap;
        config.upsertChannel(fresh);
        appendLog("[guard:" + channel.id + "] 档位=" + (level.isEmpty() ? "跟随全局" : level)
                + " 每日上限=" + dailyCap);
        refreshGuard();
        refreshChannelsIfVisible();
        Toast.makeText(this, "已保存该渠道的防护设置", Toast.LENGTH_SHORT).show();
    }

    /** 若当前停在渠道页，局部刷新它。 */
    private void refreshChannelsIfVisible() {
        if (selectedTab == 2 && channelContainer != null) refreshChannels();
    }

    // -----------------------------------------------------------------------
    // 刷新
    // -----------------------------------------------------------------------

    /**
     * 按当前分类刷新界面。
     *
     * <p>⚠ 分类改造带来的关键差别：**只有当前可见的那一页的视图存在**，
     * 其余页的字段（statusTitle / loginContainer / channelContainer …）是 null。
     * 所以刷新前先确认它们属于当前页，否则会 NPE 或刷到已经不存在的视图上。
     *
     * <p>做法：当前页先重建（拿到新视图），再逐个刷新；其它页的字段置空，
     * 等切过去时 `rebuildPage` + `refreshAll` 再填。
     */
    private void refreshAll() {
        if (pageContainer == null) return;
        // 清空旧视图引用，避免刷到已经 detach 的控件上
        statusDot = null;
        statusTitle = null;
        statusSub = null;
        startBtn = null;
        stopBtn = null;
        loginContainer = null;
        channelContainer = null;
        channelOrderHint = null;
        portValue = null;
        lanValue = null;
        logText = null;
        logContainer = null;
        statRequests = null;
        statCooling = null;
        statChannels = null;
        homeGuardLine = null;
        guardChannelContainer = null;
        guardEventContainer = null;
        guardReqValue = null;
        guardCoolValue = null;
        guardModeDesc = null;

        rebuildPage(selectedTab);

        if (selectedTab == 0) {
            refreshStatus();
        } else if (selectedTab == 1) {
            refreshLogins();
            // 进「账号」页就自动查一轮积分，不必逐个点
            maybeAutoQueryCredits();
        } else if (selectedTab == 2) {
            refreshChannels();
        } else if (selectedTab == 3) {
            refreshGuard();
        } else {
            refreshSettings();
        }
    }

    /**
     * 局部刷新登录列表（不重建整页）。
     *
     * <p>为什么需要它：签到 / 积分这类操作完成时只想更新一行文字，
     * 走 `refreshAll` 会把整页拆了重建 —— 滚动位置丢失、正在展开的对话框也会闪。
     */
    private void refreshLoginsIfVisible() {
        if (selectedTab == 1 && loginContainer != null) refreshLogins();
    }

    private void refreshStatus() {
        Gateway gw = GatewayService.getGateway();
        boolean running = gw != null && gw.isRunning();

        // 顶部状态胶囊永远更新（其它页也要看到运行状态）。
        // 圆点 + 文字 + 描边三处一起换色，比只换文字更像一个「活的」指示器。
        if (appBarPill != null) {
            int chipColor = running ? Ui.GREEN : Ui.MUTED;
            appBarPill.setText(running ? "运行中" : "已停止");
            appBarPill.setTextColor(chipColor);
            if (appBarDot != null) appBarDot.setBackground(Ui.circle(chipColor));
            if (appBarChip != null) {
                appBarChip.setBackground(Ui.roundRect(Ui.alpha(chipColor, 0x16), Ui.dp(this, 20),
                        Ui.alpha(chipColor, 0x42), Ui.dp(this, 1)));
            }
        }
        if (statusTitle == null) return;
        statusTitle.setText(running ? "运行中" : "已停止");
        statusTitle.setTextColor(running ? Ui.TEXT : Ui.TEXT);
        statusSub.setText(running
                ? "127.0.0.1:" + config.port() + (config.lan() ? " · 局域网可访问" : " · 仅本机")
                        + (gw == null ? "" : " · 已运行 " + uptimeText(gw.startedAt()))
                : "点「启动」让网关在后台常驻，其他 App 才能调用");
        statusDot.setBackground(Ui.circle(running ? Ui.GREEN : Ui.DIM));

        // hero 卡的辉光跟着运行状态走：运行中才有青绿的光，
        // 停止时回到中性表面 —— 不用读文字就知道状态。
        if (heroCard != null) {
            heroCard.setBackground(running
                    ? Ui.surface(this, 0xFF1D2A32, 0xFF0E151D, Ui.alpha(Ui.GREEN, 0x3D), 22, Ui.GREEN)
                    : Ui.surface(this, 0xFF1B2431, 0xFF0F151D, Ui.BORDER, 22, 0));
        }

        // 运行中时把「启动」降级成描边、把「停止」升成红色操作：
        // 只把「启动」调灰会出现「深绿底 + 灰字」的低对比，看起来像渲染坏了。
        if (running) {
            startBtn.setEnabled(false);
            startBtn.setTextColor(Ui.DIM);
            startBtn.setBackground(Ui.roundRect(0, Ui.dp(this, 14), Ui.BORDER, Ui.dp(this, 1)));
            stopBtn.setEnabled(true);
            stopBtn.setTextColor(Ui.RED);
            stopBtn.setBackground(Ui.surface(this, Ui.alpha(Ui.RED, 0x26), Ui.alpha(Ui.RED, 0x12),
                    Ui.alpha(Ui.RED, 0x4A), 14, 0));
        } else {
            startBtn.setEnabled(true);
            startBtn.setTextColor(0xFF04140F);
            startBtn.setBackground(Ui.roundRectGrad(Ui.GREEN, Ui.mix(Ui.GREEN, Ui.CYAN, 0.5f),
                    Ui.dp(this, 14), Ui.alpha(0xFFFFFFFF, 0x33), Ui.dp(this, 1)));
            stopBtn.setEnabled(false);
            stopBtn.setTextColor(Ui.DIM);
            stopBtn.setBackground(Ui.roundRect(0, Ui.dp(this, 14), Ui.BORDER, Ui.dp(this, 1)));
        }

        // 指标条
        RiskGuard guard = RiskGuard.sharedOrNull();
        int requests = guard == null ? 0 : guard.totalRequestsToday();
        int cooling = countCoolingChannels();
        int risk = countRiskToday();
        if (statRequests != null) statRequests.setText(String.valueOf(requests));
        if (statCooling != null) {
            statCooling.setText(String.valueOf(cooling));
            statCooling.setTextColor(cooling > 0 ? Ui.YELLOW : Ui.TEXT);
        }
        if (statChannels != null) statChannels.setText(String.valueOf(config.channels().size()));
        if (homeGuardLine != null && guard != null) {
            RiskGuard.Config cfg = guard.config();
            homeGuardLine.setText(guardModeHint(cfg.mode));
        }
        if (homeGuardTitle != null && guard != null) {
            homeGuardTitle.setText("反封号保护 · " + guardModeName(guard.config().mode));
        }
        if (homeGuardSub != null) {
            homeGuardSub.setText("今日 " + requests + " 次请求 · 冷却 " + cooling
                    + " 个 · 风控 " + risk + " 次");
        }
    }

    /** 运行时长：`12 秒` / `3 分 20 秒` / `1 小时 5 分`。 */
    static String uptimeText(long startedAt) {
        if (startedAt <= 0) return "刚刚";
        long ms = System.currentTimeMillis() - startedAt;
        long sec = Math.max(0, ms / 1000);
        if (sec < 60) return sec + " 秒";
        long min = sec / 60;
        if (min < 60) return min + " 分" + (sec % 60 > 0 ? " " + (sec % 60) + " 秒" : "");
        long hour = min / 60;
        return hour + " 小时" + (min % 60 > 0 ? " " + (min % 60) + " 分" : "");
    }

    private void refreshSettings() {
        if (portValue == null) return;
        portValue.setText(String.valueOf(config.port()));
        lanValue.setText(config.lan() ? "已开启" : "已关闭");
        lanValue.setTextColor(config.lan() ? Ui.GREEN : Ui.MUTED);
    }

    /**
     * 积分 / 额度行的文字。
     *
     * <p>只显示**数字 + 到期时间**，例如：
     * <pre>
     * 积分：4,300 credits · 2026-11-05 到期
     * 额度：还剩 2,000（ZCode）
     * </pre>
     *
     * <p>不写「N 个资源包」：那是内部记账单位，用户只关心剩多少、何时过期
     * （要看明细点「明细」）。
     *
     * <p>ZCode 用「额度」而不是「积分」：它给的是 zcode-plan 订阅额度，
     * 说「积分」会让人误以为是可累积的积分。
     */
    private String creditsText(Channel channel) {
        boolean isZcode = LoginProviders.ZCODE.equals(channel.loginType);
        boolean isCodeArts = LoginProviders.CODEARTS.equals(channel.loginType);
        String label = isZcode ? "额度：" : "积分：";
        if (creditsRunning.contains(channel.id)) return label + "查询中…";
        Credits.Result r = creditsCache.get(channel.id);
        if (r == null) return label + "点一下可重查";
        if (!r.ok) return label + r.message;

        String brief;
        if (isCodeArts) {
            // CodeArts 是**积分机制**：显示「剩余积分」+ 套餐名 + 重置日。
            // 华为的积分按套餐周期重置，所以这里把周期结束日标成「重置」而不是「到期」。
            brief = label + "剩余 " + Credits.formatNumber(r.total) + " 积分";
            if (!r.packages.isEmpty() && !r.packages.get(0).name.isEmpty()) {
                brief += " · " + r.packages.get(0).name;
            }
            if (r.nearestExpiry > 0) {
                brief += " · " + Credits.formatDate(r.nearestExpiry) + " 重置";
            }
            // 总量/已用/即将过期这些明细放在下一行（点明细可见）
            if (!r.message.isEmpty()) brief += "\n" + r.message;
            return brief;
        }
        if (isZcode) {
            // ZCode 的额度是 token 数（几亿量级）。
            //
            // 显示规则：**剩余用精确值，总额用压缩值**。
            // 剩余是用户真正要盯的数（每次调用都在减少），压缩掉等于把
            // 「用掉了几十万」这件事从界面上抹掉 —— 499,505,037 压成「5亿」后
            // 看起来就像一点没用过。总额是不变的背景，压成「5亿」更好读。
            brief = label + "剩余 " + Credits.compact(r.total);
            double grantTotal = 0;
            for (Credits.Package p : r.packages) grantTotal += p.total > 0 ? p.total : p.remaining;
            if (grantTotal > r.total + 1) {
                brief += " / " + Credits.compactTotal(grantTotal);
            }
            if (r.nearestExpiry > 0) {
                brief += " · " + Credits.formatDate(r.nearestExpiry) + " 到期";
            }
        } else {
            brief = label + r.summary();
        }
        // ZCode 只要一行「还剩多少」，不挂 [明细]（它本来就是单一额度桶）
        // ZCode / CodeArts 都是「一行说清」（单一额度桶），不挂 [明细]
        if (isZcode || isCodeArts) return brief;
        if (!expandedCredits.contains(channel.id)) return brief + "  [明细]";
        String detail = r.detail();
        return detail.isEmpty() ? brief : brief + "  [收起]\n" + detail;
    }

    private int creditsColor(Channel channel) {
        if (creditsRunning.contains(channel.id)) return Ui.MUTED;
        Credits.Result r = creditsCache.get(channel.id);
        if (r == null) return Ui.BLUE;
        // 失败标红；成功标绿。凭据过期属于失败（ok=false），会显示成红色提示
        return r.ok ? Ui.GREEN : Ui.RED;
    }

    // -----------------------------------------------------------------------
    // 签到
    // -----------------------------------------------------------------------

    /** 签到行的文字。 */
    private String checkinText(Channel channel) {
        if (checkinRunning.contains(channel.id)) return "签到：正在领取…";
        Checkin.Claim c = checkinCache.get(channel.id);
        if (c != null) {
            if (c.isClaimed()) return "签到：" + c.message;
            if ("already-claimed".equals(c.kind)) return "签到：" + c.message;
            if ("inactive".equals(c.kind)) return "签到：" + c.message;
            return "签到：" + c.message + "  [重试]";
        }
        return "签到：点一下领取今日奖励";
    }

    /** 签到行的颜色：已签 / 可签 / 失败分色，一眼能看出状态。 */
    private int checkinColor(Channel channel) {
        if (checkinRunning.contains(channel.id)) return Ui.MUTED;
        Checkin.Claim c = checkinCache.get(channel.id);
        if (c == null) return Ui.BLUE;
        if (c.isClaimed()) return Ui.GREEN;
        if ("already-claimed".equals(c.kind)) return Ui.MUTED;
        if ("inactive".equals(c.kind)) return Ui.MUTED;
        // 风控冷却中：不是失败，是刻意跳过（用黄色区分，避免用户以为坏了）
        if ("paused".equals(c.kind)) return Ui.YELLOW;
        return Ui.RED;
    }

    /** 点签到行 → 后台领取。 */
    private static final class CheckinClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        CheckinClickListener(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            if (!a.checkinRunning.add(channel.id)) return;   // 已在跑，忽略连点
            a.refreshLoginsIfVisible();
            new Thread(new CheckinTask(a, channel), "checkin").start();
        }
    }

    /** 后台签到（单渠道）。 */
    private static final class CheckinTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        CheckinTask(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            Checkin.Claim result = Checkin.run(channel);
            a.ui.post(new CheckinDoneTask(a, channel.id, result, null));
        }
    }

    /** 签到完成 → 落缓存、刷新界面、提示。 */
    private static final class CheckinDoneTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String channelId;
        private final Checkin.Claim result;
        private final String batchSummary;

        CheckinDoneTask(MainActivity a, String channelId, Checkin.Claim result, String batchSummary) {
            this.ref = new WeakReference<>(a);
            this.channelId = channelId;
            this.result = result;
            this.batchSummary = batchSummary;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            if (channelId != null) {
                a.checkinRunning.remove(channelId);
                if (result != null) a.checkinCache.put(channelId, result);
            }
            a.refreshLoginsIfVisible();
            String msg = batchSummary != null
                    ? batchSummary
                    : (result == null ? "签到结束" : result.message);
            if (msg != null && !msg.isEmpty()) {
                Toast.makeText(a, msg, Toast.LENGTH_SHORT).show();
            }
        }
    }

    /**
     * 一键签到：把所有已登录、且支持签到的渠道跑一遍。
     *
     * <p>为什么要有：六个渠道里能签的只有四个，逐个点很烦；
     * 而且「今天签没签」这种事用户不会记得。一次全扫过去最省事。
     */
    private void startCheckinAll() {
        java.util.List<Channel> targets = new java.util.ArrayList<>();
        for (Channel c : config.channels()) {
            if (!Channel.KIND_LOGIN.equals(c.kind)) continue;
            if (!c.hasCredential()) continue;
            if (!Checkin.supported(c.loginType)) continue;
            if (checkinRunning.contains(c.id)) continue;
            targets.add(c);
        }
        if (targets.isEmpty()) {
            Toast.makeText(this, "没有可签到的已登录渠道", Toast.LENGTH_SHORT).show();
            return;
        }
        for (Channel c : targets) checkinRunning.add(c.id);
        refreshLoginsIfVisible();
        new Thread(new CheckinAllTask(this, targets), "checkin-all").start();
    }

    /** 后台批量签到。 */
    private static final class CheckinAllTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final java.util.List<Channel> targets;

        CheckinAllTask(MainActivity a, java.util.List<Channel> targets) {
            this.ref = new WeakReference<>(a);
            this.targets = targets;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            int claimed = 0;
            int already = 0;
            int failed = 0;
            java.util.Map<String, Checkin.Claim> results = new java.util.LinkedHashMap<>();
            for (Channel c : targets) {
                Checkin.Claim r = Checkin.run(c);
                results.put(c.id, r);
                if (r.isClaimed()) claimed += 1;
                else if ("already-claimed".equals(r.kind)) already += 1;
                else failed += 1;
            }
            StringBuilder sb = new StringBuilder();
            if (claimed > 0) sb.append(claimed).append(" 个签到成功");
            if (already > 0) sb.append(sb.length() > 0 ? "，" : "").append(already).append(" 个今天已签");
            if (failed > 0) sb.append(sb.length() > 0 ? "，" : "").append(failed).append(" 个未成功");
            if (sb.length() == 0) sb.append("没有可签到的渠道");
            a.ui.post(new CheckinAllDoneTask(a, results, sb.toString()));
        }
    }

    /** 批量签到完成 → 全部落缓存并刷新。 */
    private static final class CheckinAllDoneTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final java.util.Map<String, Checkin.Claim> results;
        private final String summary;

        CheckinAllDoneTask(MainActivity a, java.util.Map<String, Checkin.Claim> results, String summary) {
            this.ref = new WeakReference<>(a);
            this.results = results;
            this.summary = summary;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            for (java.util.Map.Entry<String, Checkin.Claim> e : results.entrySet()) {
                a.checkinRunning.remove(e.getKey());
                a.checkinCache.put(e.getKey(), e.getValue());
            }
            a.refreshLoginsIfVisible();
            Toast.makeText(a, summary, Toast.LENGTH_LONG).show();
        }
    }

    /** 点积分那一行 → 后台查询并刷新。 */
    private static final class RefreshCreditsClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        RefreshCreditsClickListener(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            Credits.Result cached = a.creditsCache.get(channel.id);
            if (cached != null && cached.ok) {
                // 已有数据 → 切换明细展开/收起
                if (!a.expandedCredits.add(channel.id)) a.expandedCredits.remove(channel.id);
                a.refreshLoginsIfVisible();
                return;
            }
            // 没数据或上次失败 → 重新查询
            a.creditsCache.remove(channel.id);
            a.refreshLoginsIfVisible();
            new Thread(new CreditsTask(a, channel), "credits").start();
        }
    }

    /**
     * 自动查询所有已登录渠道的积分 / 额度。
     *
     * <p>为什么要有：原来积分必须是「点一下才查」，用户进「账号」页看到的是
     * 「积分：点击查询」——六个渠道就要点六次。改成进页面时自动查一轮，
     * 结果进缓存后界面直接显示数字。
     *
     * <p>只在**没有缓存**时查（`creditsCache` 里已有就不重复打），
     * 且每个渠道只查一次；同一次前台周期内不重复触发（`creditsAutoStarted`）。
     */
    private void maybeAutoQueryCredits() {
        if (creditsAutoStarted) return;
        creditsAutoStarted = true;
        java.util.List<Channel> targets = new java.util.ArrayList<>();
        for (Channel c : config.channels()) {
            if (!Channel.KIND_LOGIN.equals(c.kind)) continue;
            if (!c.hasCredential()) continue;
            if (!Credits.supported(c.loginType)) continue;
            if (creditsCache.containsKey(c.id)) continue;   // 已有结果，不必再查
            targets.add(c);
        }
        if (targets.isEmpty()) return;
        for (Channel c : targets) creditsRunning.add(c.id);
        refreshLoginsIfVisible();
        new Thread(new AutoCreditsTask(this, targets), "auto-credits").start();
    }

    /** 后台批量查积分。 */
    private static final class AutoCreditsTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final java.util.List<Channel> targets;

        AutoCreditsTask(MainActivity a, java.util.List<Channel> targets) {
            this.ref = new WeakReference<>(a);
            this.targets = targets;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            java.util.Map<String, Credits.Result> results = new java.util.LinkedHashMap<>();
            for (Channel c : targets) {
                results.put(c.id, Credits.query(c));
            }
            a.ui.post(new AutoCreditsDoneTask(a, results));
        }
    }

    /** 批量查积分完成 → 落缓存并刷新。 */
    private static final class AutoCreditsDoneTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final java.util.Map<String, Credits.Result> results;

        AutoCreditsDoneTask(MainActivity a, java.util.Map<String, Credits.Result> results) {
            this.ref = new WeakReference<>(a);
            this.results = results;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            for (java.util.Map.Entry<String, Credits.Result> e : results.entrySet()) {
                a.creditsRunning.remove(e.getKey());
                a.creditsCache.put(e.getKey(), e.getValue());
            }
            a.refreshLoginsIfVisible();
        }
    }

    /** 后台查积分。 */
    private static final class CreditsTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        CreditsTask(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            Credits.Result result = Credits.query(channel);
            a.creditsCache.put(channel.id, result);
            a.ui.post(new CreditsDoneTask(a, result));
        }
    }

    /** 查询完成 → 刷新界面 + 提示。 */
    private static final class CreditsDoneTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final Credits.Result result;

        CreditsDoneTask(MainActivity a, Credits.Result result) {
            this.ref = new WeakReference<>(a);
            this.result = result;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            a.refreshLoginsIfVisible();
            if (!result.ok) {
                Toast.makeText(a, result.message, Toast.LENGTH_SHORT).show();
            }
        }
    }
    private void refreshLogins() {
        if (loginContainer == null) return;
        loginContainer.removeAllViews();
        int index = 0;
        int total = LoginProviders.allSpecs().size();
        for (Map.Entry<String, LoginProviders.Spec> entry : LoginProviders.allSpecs().entrySet()) {
            index += 1;
            String loginType = entry.getKey();
            LoginProviders.Spec spec = entry.getValue();
            Channel loggedIn = findChannelByLoginType(loginType);

            LinearLayout block = Ui.column(this);
            block.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));

            // —— 头部：字母徽标 + 名称 + 状态 + 操作 ——
            LinearLayout row = Ui.row(this);
            row.addView(Ui.avatar(this, providerBadge(loginType), providerColor(loginType)));

            LinearLayout texts = Ui.column(this);
            LinearLayout.LayoutParams tlp = Ui.weight1();
            tlp.leftMargin = Ui.dp(this, 12);
            texts.setLayoutParams(tlp);

            LinearLayout titleRow = Ui.row(this);
            TextView nameView = Ui.strong(this, spec.displayName);
            // ⚠ 名字必须 weight=1 + 可截断：否则长名字（WorkBuddy AI（国际版））
            // 会把右侧状态胶囊挤成「未…」——胶囊是短标签，被挤时先垮的是它，
            // 因为它「可以截断」。这里让名字先让位。
            nameView.setLayoutParams(Ui.weight1());
            nameView.setSingleLine(true);
            nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            titleRow.addView(nameView);
            // 只在**已登录**时挂胶囊：未登录时右边的按钮已经写着「登录」，
            // 再挂一个「未登录」是同一句话说两遍，还白占 90px 把名字挤成省略号。
            if (loggedIn != null) {
                TextView status = Ui.pill(this, "已登录", Ui.GREEN);
                Ui.marginLeft(this, status, 8);
                titleRow.addView(status);
            }
            texts.addView(titleRow);

            if (loggedIn != null) {
                // 昵称等于渠道名时不重复显示（取不到真实昵称时会回填成渠道名，
                // 拼出来是「Qoder（中国版） · Qoder（中国版） · 模型 17 个」）
                boolean nickUseful = !loggedIn.nickname.isEmpty()
                        && !loggedIn.nickname.equals(spec.displayName)
                        && !loggedIn.nickname.equals(loginType);
                String who = nickUseful ? loggedIn.nickname : "账号凭据已就绪";
                TextView meta = Ui.micro(this, who + " · 模型 " + loggedIn.effectiveModels().size() + " 个");
                meta.setPadding(0, Ui.dp(this, 3), 0, 0);
                texts.addView(meta);
            } else {
                TextView hint = Ui.micro(this, loginHintFor(loginType, spec));
                hint.setTextColor(Ui.MUTED);
                hint.setPadding(0, Ui.dp(this, 3), 0, 0);
                texts.addView(hint);
            }

            row.addView(texts);

            // 未登录的入口用实心主按钮（整页最该点的就是它），已登录降为描边胶囊
            Button action;
            if (loggedIn != null) {
                action = Ui.linkButton(this, "管理", Ui.GREEN);
                action.setOnClickListener(new ManageLoginClickListener(this, loggedIn));
            } else {
                action = Ui.linkButton(this, "登录", Ui.BLUE);
                action.setOnClickListener(new LoginClickListener(this, loginType));
            }
            row.addView(action);
            block.addView(row);

            // —— 额度 / 签到：装进凹陷面板（缩进一级，和头部形成层级）——
            //
            // 为什么收进面板：登录后的两条状态原来只是两行灰字，夹在渠道之间
            // 分不清属于谁。面板给了它们边界，也给了「这是这个账号的」的归属。
            if (loggedIn != null) {
                LinearLayout details = Ui.inset(this);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                dlp.leftMargin = Ui.dp(this, 50);
                dlp.topMargin = Ui.dp(this, 10);
                details.setLayoutParams(dlp);

                if (Credits.supported(loggedIn.loginType)) {
                    TextView creditsView = Ui.caption(this, creditsText(loggedIn));
                    creditsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    creditsView.setTextColor(creditsColor(loggedIn));
                    creditsView.setOnClickListener(new RefreshCreditsClickListener(this, loggedIn));
                    details.addView(creditsView);
                } else {
                    TextView unsupported = Ui.micro(this, Credits.unsupportedReason(loggedIn.loginType));
                    details.addView(unsupported);
                }

                if (Checkin.supported(loggedIn.loginType)) {
                    TextView checkinView = Ui.caption(this, checkinText(loggedIn));
                    checkinView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    checkinView.setTextColor(checkinColor(loggedIn));
                    checkinView.setPadding(0, Ui.dp(this, 5), 0, 0);
                    checkinView.setOnClickListener(new CheckinClickListener(this, loggedIn));
                    details.addView(checkinView);
                }
                block.addView(details);
            }

            loginContainer.addView(block);
            // 分隔线（最后一行不加，避免和卡片底边贴在一起）
            if (index < total) loginContainer.addView(Ui.divider(this));
        }
    }

    /** 未登录时的一行说明：说清「怎么登」而不是干巴巴一个「未登录」。 */
    private static String loginHintFor(String loginType, LoginProviders.Spec spec) {
        if (spec.supportsDeviceFlow) return "打开登录页扫码，完成自动识别";
        if (LoginProviders.RACCOON.equals(loginType)) return "手机号 + 短信验证码，App 内登录";
        if (LoginProviders.ZCODE.equals(loginType)) return "App 内页面登录，自动截获回调";
        if (LoginProviders.CODEARTS.equals(loginType)) return "华为账号登录，自动续期临时凭据";
        if (LoginProviders.MINIMAX.equals(loginType)) return "设备码授权：显示 8 位码，去浏览器输入即完成";
        if (ChannelLogin.supportsDirectLogin(loginType)) return "打开登录页，完成后自动识别";
        return "粘贴 token";
    }

    /** 渠道卡片左侧的字母徽标。 */
    static String providerBadge(String loginType) {
        if (LoginProviders.WB_INTL.equals(loginType)) return "WB";
        if (LoginProviders.WB_CN.equals(loginType)) return "WB";
        if (LoginProviders.QODER.equals(loginType)) return "Q";
        if (LoginProviders.QODER_CN.equals(loginType)) return "Q";
        if (LoginProviders.ZCODE.equals(loginType)) return "ZC";
        if (LoginProviders.RACCOON.equals(loginType)) return "R";
        if (LoginProviders.CODEARTS.equals(loginType)) return "HW";
        if (LoginProviders.MINIMAX.equals(loginType)) return "MM";
        return "?";
    }

    /** 渠道徽标色：同一家平台用同一色，跨页面保持一致。 */
    static int providerColor(String loginType) {
        if (LoginProviders.WB_INTL.equals(loginType)
                || LoginProviders.WB_CN.equals(loginType)) return Ui.BLUE;
        if (LoginProviders.QODER.equals(loginType)
                || LoginProviders.QODER_CN.equals(loginType)) return Ui.PURPLE;
        if (LoginProviders.ZCODE.equals(loginType)) return Ui.CYAN;
        if (LoginProviders.RACCOON.equals(loginType)) return Ui.YELLOW;
        if (LoginProviders.CODEARTS.equals(loginType)) return Ui.GREEN;
        if (LoginProviders.MINIMAX.equals(loginType)) return Ui.YELLOW;
        return Ui.MUTED;
    }

    private Channel findChannelByLoginType(String loginType) {
        for (Channel c : config.channels()) {
            if (Channel.KIND_LOGIN.equals(c.kind) && loginType.equals(c.loginType) && c.hasCredential()) return c;
        }
        return null;
    }

    private void refreshChannels() {
        if (channelContainer == null) return;
        cancelPendingDrag();
        channelContainer.removeAllViews();
        // 提示语随状态变（默认 / 自定义）：拖完之后不重建标题卡，
        // 但这两句话必须立刻换 —— 否则用户刚拖完还看到「当前为默认顺序」。
        if (channelOrderHint != null) channelOrderHint.setText(channelOrderHintText());
        // ⚠ 顺序**只**在这里应用：Config.channels() 保持存储顺序不变。
        // 网关路由、模型清单、验证用例都依赖「存储顺序 = 读出来的顺序」，
        // 在存储层排序会让它们的行为随界面口味漂移。
        List<Channel> channels = ChannelOrder.sort(config.channels());
        if (channels.isEmpty()) {
            LinearLayout empty = Ui.column(this);
            empty.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            empty.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 8));
            empty.addView(Ui.icon(this, Ui.ICON_LAYERS, 30, Ui.DIM));
            TextView t = Ui.strong(this, "还没有渠道");
            t.setPadding(0, Ui.dp(this, 10), 0, 0);
            empty.addView(t);
            TextView hint = Ui.micro(this, "先到「账号」页登录平台账号，或在上面添加一个 API Key 渠道");
            hint.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 10));
            empty.addView(hint);
            Button goLogin = Ui.textButton(this, "去登录平台账号 →", Ui.CYAN);
            goLogin.setOnClickListener(v -> selectTab(1));
            empty.addView(goLogin);
            channelContainer.addView(empty);
            return;
        }

        RiskGuard guard = RiskGuard.sharedOrNull();
        for (Channel c : channels) {
            channelContainer.addView(buildChannelCard(c, guard));
        }
    }

    /**
     * 一张渠道卡片（= 拖拽的最小单位，容器里**一个渠道正好一个子 View**）。
     *
     * <p>为什么必须「一个渠道 = 一个子 View」：拖拽时要按下标算出落点，
     * 若渠道之间还夹着分隔线这类兄弟 View，下标和渠道就对不上了 ——
     * 那正是拖到一半跳位这类 bug 的来源。
     */
    private View buildChannelCard(Channel c, RiskGuard guard) {
        boolean ready = c.enabled && c.hasCredential();
        boolean ok = ready && c.lastError.isEmpty();
        RiskGuard.Status gs = guard == null ? null : guard.status(c);
        boolean cooling = gs != null && (gs.cooling || gs.paused);

        LinearLayout card = Ui.column(this);
        int pad = Ui.dp(this, 14);
        card.setPadding(pad, pad, Ui.dp(this, 8), pad);
        card.setBackground(Ui.surface(this, 0xFF161D27, 0xFF0F151D, Ui.BORDER, 18, 0));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = Ui.dp(this, 10);
        card.setLayoutParams(clp);
        // 卡片自带渠道 id：拖拽落盘时按子 View 顺序读 tag 即可，
        // 不必再维护一份和视图平行的 id 数组（那种冗余迟早会错位）。
        card.setTag(c.id);

        // —— 右：拖拽把手｜左：全部内容 ——
        LinearLayout body = Ui.row(this);
        LinearLayout main = Ui.column(this);
        main.setLayoutParams(Ui.weight1());

        // —— 标题行：状态点 + 名称 + 冷却胶囊 ——
        LinearLayout head = Ui.row(this);
        head.addView(Ui.dot(this, !c.enabled ? Ui.DIM : (cooling ? Ui.YELLOW : (ok ? Ui.GREEN : Ui.YELLOW))));

        LinearLayout texts = Ui.column(this);
        texts.setLayoutParams(Ui.weight1());

        String title = Channel.KIND_LOGIN.equals(c.kind) ? c.displayTitle()
                : (c.name == null || c.name.isEmpty() ? c.id : c.name);
        LinearLayout titleRow = Ui.row(this);
        TextView titleView = Ui.strong(this, title);
        // 名称让位、胶囊不缩：长渠道名不能把「冷却中」挤成「冷…」
        titleView.setLayoutParams(Ui.weight1());
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleRow.addView(titleView);
        if (cooling && gs != null) {
            TextView pill = Ui.pill(this, gs.stateText(), Ui.YELLOW);
            Ui.marginLeft(this, pill, 8);
            titleRow.addView(pill);
        } else if (!c.enabled) {
            TextView pill = Ui.pill(this, "已停用", Ui.DIM);
            Ui.marginLeft(this, pill, 8);
            titleRow.addView(pill);
        }
        texts.addView(titleRow);
        head.addView(texts);

        Button manage = Ui.linkButton(this,
                Channel.KIND_LOGIN.equals(c.kind) ? "管理" : "编辑", Ui.BLUE);
        if (Channel.KIND_LOGIN.equals(c.kind)) {
            manage.setOnClickListener(new ManageLoginClickListener(this, c));
        } else {
            manage.setOnClickListener(new EditChannelClickListener(this, c));
        }
        head.addView(manage);
        main.addView(head);

        // —— 元信息：前缀 / 模型数 / 防护状态 ——
        int total = c.allModels().size();
        int on = c.effectiveModels().size();
        StringBuilder meta = new StringBuilder();
        meta.append("前缀 ").append(c.id).append(": · 模型 ").append(on);
        if (on != total) meta.append(" / ").append(total);
        meta.append(" 个可用");
        if (Channel.KIND_LOGIN.equals(c.kind) && !c.loginType.isEmpty()) {
            meta.append(" · ").append(loginTypeName(c.loginType));
        }
        if (gs != null && !RiskGuard.MODE_OFF.equals(gs.mode)) {
            meta.append(" · 防护 ").append(guardModeName(gs.mode));
            if (gs.dailyCap > 0) {
                meta.append(" 今日 ").append(gs.requestsToday).append("/").append(gs.dailyCap);
            }
        }
        TextView metaView = Ui.micro(this, meta.toString());
        metaView.setPadding(0, Ui.dp(this, 4), 0, 0);
        main.addView(metaView);

        if (Channel.KIND_PROXY.equals(c.kind)) {
            TextView base = Ui.micro(this, c.baseUrl.isEmpty() ? "（未配置 Base URL）" : c.baseUrl);
            base.setTextColor(c.baseUrl.isEmpty() ? Ui.YELLOW : Ui.DIM);
            base.setPadding(0, Ui.dp(this, 2), 0, 0);
            main.addView(base);
        }

        if (!c.lastError.isEmpty()) {
            TextView err = Ui.micro(this, "⚠ " + c.lastError);
            err.setTextColor(c.lastError.startsWith("HTTP 401") || c.lastError.contains("重新登录")
                    ? Ui.RED : Ui.YELLOW);
            err.setPadding(0, Ui.dp(this, 4), 0, 0);
            main.addView(err);
        }

        // —— 操作行：模型开关 ——
        LinearLayout actions = Ui.row(this);
        actions.setPadding(0, Ui.dp(this, 8), 0, 0);
        Button toggleModels = Ui.linkButton(this,
                expandedChannels.contains(c.id) ? "收起模型" : "模型开关 (" + on + ")", Ui.BLUE);
        toggleModels.setOnClickListener(new ToggleModelsClickListener(this, c));
        actions.addView(toggleModels);
        main.addView(actions);

        // 展开时渲染模型勾选清单（放在内嵌面板里，视觉上是「这张卡的内部」）
        if (expandedChannels.contains(c.id)) {
            LinearLayout panel = Ui.inset(this);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            wlp.topMargin = Ui.dp(this, 10);
            panel.setLayoutParams(wlp);
            panel.addView(buildModelList(c));
            main.addView(panel);
        }

        body.addView(main);

        // —— 拖拽把手 ——
        //
        // 位置在卡片右缘、整列高度居中：这是「卡片可以被拖」的唯一入口，
        // 也让「管理/编辑」这种真正的操作按钮不至于被误触成长按拖拽。
        LinearLayout grip = new LinearLayout(this);
        grip.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                Ui.dp(this, 34), LinearLayout.LayoutParams.MATCH_PARENT);
        glp.leftMargin = Ui.dp(this, 6);
        grip.setLayoutParams(glp);
        grip.setMinimumHeight(Ui.dp(this, 76));
        grip.addView(Ui.icon(this, Ui.ICON_GRIP, 18, Ui.DIM));
        grip.setContentDescription("长按拖动以调整渠道顺序");
        Ui.tap(grip, 12);
        grip.setOnTouchListener(new GripTouchListener(this, card));
        body.addView(grip);

        card.addView(body);
        return card;
    }

    // -----------------------------------------------------------------------
    // ⑦ 拖拽排序（渠道页）
    // -----------------------------------------------------------------------

    /** 渠道页顶部的顺序说明（随「默认 / 自定义」切换）。 */
    private String channelOrderHintText() {
        if (ChannelOrder.customized(config.channels())) {
            return "当前为自定义顺序。长按卡片右侧的把手可继续调整，顺序会记住。";
        }
        return "当前为默认顺序：登录渠道在前、按平台序列，代理渠道在后。长按卡片右侧的把手可自由调整。";
    }

    /**
     * 长按多久才算「按住把手」（毫秒）。
     *
     * <p>取 320 而不是系统的 500：把手是**专用区域**，用户按下去就是要拖，
     * 500ms 会让人觉得「按了没反应」，甚至以为按坏了。
     */
    private static final int DRAG_LONG_PRESS_MS = 320;
    /** 位移超过这个值就认为「不是按住」（dp）。 */
    private static final int DRAG_TOUCH_SLOP_DP = 8;
    /** 拖到内容区距上下边缘这么近时自动滚动（dp）。 */
    private static final int DRAG_AUTOSCROLL_EDGE_DP = 72;
    /** 自动滚动每帧的步长（dp）。 */
    private static final int DRAG_AUTOSCROLL_STEP_DP = 10;

    private DragSession drag;

    /** 一次拖拽会话。松手即丢弃，不跨页面存活。 */
    private static final class DragSession {
        View card;
        LinearLayout container;
        int originIndex;
        int targetIndex;
        float downRawY;
        int startScrollY;
        boolean active;
        int[] tops = new int[0];
        int[] heights = new int[0];
        int stride;
        Runnable longPress;
    }

    /** 长按计时器：到点还没松手就开始拖。 */
    private static final class BeginDragTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final DragSession session;

        BeginDragTask(MainActivity a, DragSession session) {
            this.ref = new WeakReference<>(a);
            this.session = session;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            // 会话已被换掉（松手 / 切页 / 列表重建）就别再动了
            if (a.drag != session || session.active) return;
            a.beginDrag(session);
        }
    }

    /** 把手的触摸处理：按下计时，长按开始拖，移动更新落点，松手落盘。 */
    private static final class GripTouchListener implements View.OnTouchListener {
        private final WeakReference<MainActivity> ref;
        private final View card;

        GripTouchListener(MainActivity a, View card) {
            this.ref = new WeakReference<>(a);
            this.card = card;
        }

        @Override
        public boolean onTouch(View grip, MotionEvent e) {
            MainActivity a = ref.get();
            if (a == null) return false;
            return a.handleGripTouch(grip, card, e);
        }
    }

    private boolean handleGripTouch(View grip, View card, MotionEvent e) {
        int action = e.getActionMasked();

        if (action == MotionEvent.ACTION_DOWN) {
            cancelPendingDrag();
            DragSession s = new DragSession();
            s.card = card;
            s.container = channelContainer;
            s.downRawY = e.getRawY();
            s.startScrollY = currentScrollY();
            drag = s;
            s.longPress = new BeginDragTask(this, s);
            ui.postDelayed(s.longPress, DRAG_LONG_PRESS_MS);
            // ⚠ 必须在 DOWN 就抢走手势：外层是 ScrollView，它在 MOVE 超过阈值时
            // 会 onInterceptTouchEvent 把事件抢过去（给把手一个 ACTION_CANCEL），
            // 于是「往上/下一拖就变成滚动列表」，拖拽永远起不来。
            // 这个 bug 在模拟器上实测过：手指按住把手往下拖，列表滚了，卡片没动。
            android.view.ViewParent parent = grip.getParent();
            if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
            grip.animate().scaleX(1.12f).scaleY(1.12f).setDuration(120).start();
            return true;
        }

        DragSession s = drag;
        if (s == null || s.card != card) return true;

        if (action == MotionEvent.ACTION_MOVE) {
            if (!s.active
                    && Math.abs(e.getRawY() - s.downRawY) > Ui.dp(this, DRAG_TOUCH_SLOP_DP)) {
                // 还没到长按时限就明显移动：把手只用来拖动，意图已经明确，
                // 直接开始（不必逼用户「按住不动」再拖）。长按那条路依然有效。
                if (s.longPress != null) ui.removeCallbacks(s.longPress);
                beginDrag(s);
            }
            if (s.active) updateDrag(s, e);
            return true;
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (s.longPress != null) ui.removeCallbacks(s.longPress);
            android.view.ViewParent parent = grip.getParent();
            if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
            grip.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
            if (s.active) endDrag(s, action == MotionEvent.ACTION_UP);
            drag = null;
            return true;
        }
        return true;
    }

    /** 真正进入拖拽态：记录每个子项的原始位置（拖拽期间不再重新布局）。 */
    private void beginDrag(DragSession s) {
        if (s.container == null || s.card == null || s.active) return;
        if (s.card.getParent() != s.container) return;      // 列表已被重建
        int index = s.container.indexOfChild(s.card);
        if (index < 0) return;
        int count = s.container.getChildCount();
        if (count < 2) return;                              // 只有一个渠道，没得排

        s.originIndex = index;
        s.targetIndex = index;
        s.active = true;
        s.tops = new int[count];
        s.heights = new int[count];
        for (int i = 0; i < count; i++) {
            View v = s.container.getChildAt(i);
            s.tops[i] = v.getTop();
            s.heights[i] = v.getHeight();
        }
        s.stride = s.heights[index] + Ui.dp(this, 10);      // 卡高 + 卡片间距
        s.startScrollY = currentScrollY();

        // 抬起：浮到其它卡片上面 + 描边走强调色（明确「这张正在被移动」）
        s.card.setElevation(Ui.dp(this, 14));
        s.card.setScaleX(1.015f);
        s.card.setScaleY(1.015f);
        s.card.setBackground(Ui.surface(this, 0xFF1D2733, 0xFF111922,
                Ui.alpha(Ui.BLUE, 0x8C), 18, Ui.BLUE));
        ensureNotClipped(s.container);
        s.card.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
    }

    /** 让被抬高 / 平移的卡片不被父容器裁掉。 */
    private void ensureNotClipped(View v) {
        View cur = v;
        for (int i = 0; i < 4 && cur != null; i++) {
            if (cur.getParent() instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) cur.getParent()).setClipChildren(false);
            }
            if (cur instanceof ScrollView) return;          // 滚到内容区就停，别关掉它的裁剪
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
    }

    private void updateDrag(DragSession s, MotionEvent e) {
        ScrollView scroll = findViewById(VIEW_ID_CONTENT);

        // 自动滚动：拖到内容区上下边缘附近时让列表跟着滚，
        // 否则渠道一多，最上面 / 最下面那几张永远拖不到。
        if (scroll != null) {
            int[] loc = new int[2];
            scroll.getLocationOnScreen(loc);
            float edge = Ui.dp(this, DRAG_AUTOSCROLL_EDGE_DP);
            int step = Ui.dp(this, DRAG_AUTOSCROLL_STEP_DP);
            float y = e.getRawY();
            if (y < loc[1] + edge) {
                scroll.scrollBy(0, -step);
            } else if (y > loc[1] + scroll.getHeight() - edge) {
                scroll.scrollBy(0, step);
            }
        }

        // dy 用「手指位移 + 内容滚动量」算：
        // 内容往下滚 s，卡片要让出 s 才能继续贴着手指。
        float dy = (e.getRawY() - s.downRawY) + (currentScrollY() - s.startScrollY);
        s.card.setTranslationY(dy);

        // 落点 = 被拖卡片中心离哪一格的中心最近。
        // 比较的是**原始**槽位中心：被挤开的邻居有位移，用它们的实时位置会来回抖。
        float center = s.tops[s.originIndex] + s.heights[s.originIndex] / 2f + dy;
        int target = s.originIndex;
        float best = Float.MAX_VALUE;
        for (int i = 0; i < s.tops.length; i++) {
            if (i == s.originIndex) continue;
            float slotCenter = s.tops[i] + s.heights[i] / 2f;
            float d = Math.abs(center - slotCenter);
            if (d < best) {
                best = d;
                target = i;
            }
        }
        if (target != s.targetIndex) {
            s.targetIndex = target;
            applyNeighbourShift(s);
        }
    }

    /** 让出空位：被越过的那几张同时平移一格，视觉上就是「中间空出来了」。 */
    private void applyNeighbourShift(DragSession s) {
        for (int i = 0; i < s.tops.length; i++) {
            View v = s.container.getChildAt(i);
            if (v == null || v == s.card) continue;
            float shift = 0f;
            if (s.targetIndex > s.originIndex && i > s.originIndex && i <= s.targetIndex) {
                shift = -s.stride;
            } else if (s.targetIndex < s.originIndex && i >= s.targetIndex && i < s.originIndex) {
                shift = s.stride;
            }
            v.setTranslationY(shift);
        }
    }

    /** 松手：恢复视觉，并把新顺序落盘（取消动手势则什么都不写）。 */
    private void endDrag(DragSession s, boolean commit) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < s.container.getChildCount(); i++) {
            Object tag = s.container.getChildAt(i).getTag();
            ids.add(tag == null ? "" : tag.toString());
        }
        resetDragVisuals(s);

        if (!commit || s.targetIndex == s.originIndex) return;
        if (s.originIndex < 0 || s.originIndex >= ids.size()) return;
        if (s.targetIndex < 0 || s.targetIndex >= ids.size()) return;

        String moved = ids.remove(s.originIndex);
        ids.add(s.targetIndex, moved);
        saveChannelOrder(ids);
        refreshChannels();
        Toast.makeText(this, "已保存渠道顺序", Toast.LENGTH_SHORT).show();
    }

    /** 把视觉状态还原（取消、落盘、列表重建前都要调用）。 */
    private void resetDragVisuals(DragSession s) {
        if (s.container != null) {
            for (int i = 0; i < s.container.getChildCount(); i++) {
                View v = s.container.getChildAt(i);
                if (v != null) v.setTranslationY(0f);
            }
        }
        if (s.card != null) {
            s.card.setTranslationY(0f);
            s.card.setElevation(0f);
            s.card.setScaleX(1f);
            s.card.setScaleY(1f);
            s.card.setBackground(Ui.surface(this, 0xFF161D27, 0xFF0F151D, Ui.BORDER, 18, 0));
        }
    }

    /**
     * 落盘顺序：按 id 写成 1..n。
     *
     * <p>为什么重新读一次 {@code config.channels()} 再写：界面手上的 Channel
     * 是构建时的快照，期间可能已经发生登录续期 / 模型勾选等写入；
     * 用快照整体覆盖会把那些改动一起抹掉。
     */
    private void saveChannelOrder(List<String> idsInOrder) {
        java.util.Map<String, Integer> rank = new java.util.HashMap<>();
        for (int i = 0; i < idsInOrder.size(); i++) rank.put(idsInOrder.get(i), i + 1);
        List<Channel> stored = config.channels();
        for (Channel c : stored) {
            Integer r = rank.get(c.id);
            if (r != null) c.order = r;
        }
        config.saveChannels(stored);
        appendLog("[ui] 渠道顺序已保存：" + String.join(" → ", idsInOrder));
    }

    /** 取消还没开始的手势（切页 / 列表重建 / 退到后台时调用）。 */
    private void cancelPendingDrag() {
        DragSession s = drag;
        if (s == null) return;
        if (s.longPress != null) ui.removeCallbacks(s.longPress);
        if (s.active) resetDragVisuals(s);
        drag = null;
    }

    private int currentScrollY() {
        ScrollView scroll = findViewById(VIEW_ID_CONTENT);
        return scroll == null ? 0 : scroll.getScrollY();
    }

    /** 登录类型的中文短名（渠道卡片元信息用）。 */
    static String loginTypeName(String loginType) {
        if (LoginProviders.WB_INTL.equals(loginType)) return "WorkBuddy 国际版";
        if (LoginProviders.WB_CN.equals(loginType)) return "WorkBuddy 国内版";
        if (LoginProviders.QODER.equals(loginType)) return "Qoder";
        if (LoginProviders.QODER_CN.equals(loginType)) return "Qoder 中国版";
        if (LoginProviders.ZCODE.equals(loginType)) return "ZCode";
        if (LoginProviders.RACCOON.equals(loginType)) return "Raccoon";
        if (LoginProviders.CODEARTS.equals(loginType)) return "CodeArts";
        if (LoginProviders.MINIMAX.equals(loginType)) return "MiniMax Code";
        return loginType;
    }

    /**
     * 渲染某个渠道的模型勾选清单。
     *
     * 每个模型一行：勾选框 + 模型 id。勾上=对外可用，取消=从 /v1/models 移除
     * 且服务端拒绝调用 —— 过滤在 Channel.effectiveModels() 里统一做，
     * 界面、目录、路由三处共享同一份判定。
     */
    private View buildModelList(Channel channel) {
        LinearLayout box = Ui.column(this);

        List<String> models = channel.allModels();
        boolean live = LoginProviders.hasLiveModelCatalog(channel.loginType);
        if (models.isEmpty()) {
            // 有实时目录却拉到空 → 说明该账号确实没有可用模型（或接口暂时失败），
            // 绝不能拿内置表凑数。这里给出明确原因和操作入口。
            String why = live
                    ? "未获取到可用模型清单。\n可能是账号确实没有可用模型，或接口暂时失败 —— 点「刷新模型」重试。"
                    : "该渠道没有模型清单。";
            box.addView(Ui.caption(this, why));
            Button refresh = Ui.linkButton(this, "刷新模型", Ui.BLUE);
            refresh.setOnClickListener(new RefreshModelsClickListenerForModels(this, channel));
            LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rl.topMargin = Ui.dp(this, 6);
            box.addView(refresh, rl);
            return box;
        }

        // 清单来源说明：三种可信度不同，必须写清楚。
        //
        // ⚠ Qoder 没有目录接口，但会**逐个模型真打一次**探可用性
        //   （见 QoderProbe）。那种情况说「未与账号核对」是错的 ——
        //   它恰恰是实测过的，只是清单本身来自内置表。
        boolean probed = LoginProviders.isQoderFamily(channel.loginType);
        String badgeText;
        String srcText;
        int srcColor;
        if (live) {
            badgeText = "实时";
            srcText = "上游实时返回，该账号真实可用";
            srcColor = Ui.GREEN;
        } else if (probed) {
            badgeText = "实测";
            srcText = "内置清单 + 逐个探测（刷新模型时重新核对）";
            srcColor = Ui.GREEN;
        } else {
            badgeText = "内置";
            srcText = "内置清单，未与账号实际权限核对";
            srcColor = Ui.YELLOW;
        }
        LinearLayout srcRow = Ui.row(this);
        srcRow.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 4));
        srcRow.addView(Ui.pill(this, badgeText, srcColor));
        TextView source = Ui.micro(this, srcText);
        source.setLayoutParams(Ui.weight1());
        source.setGravity(android.view.Gravity.END);
        srcRow.addView(source);
        box.addView(srcRow);

        // 全选 / 全不选
        LinearLayout bulk = Ui.row(this);
        Button allOn = Ui.linkButton(this, "全选", Ui.BLUE);
        allOn.setOnClickListener(new BulkModelToggleClickListener(this, channel, true));
        Button allOff = Ui.linkButton(this, "全不选", Ui.MUTED);
        allOff.setOnClickListener(new BulkModelToggleClickListener(this, channel, false));
        bulk.addView(allOn);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 8);
        bulk.addView(allOff, lp);
        TextView counter = Ui.caption(this,
                channel.effectiveModels().size() + " / " + models.size() + " 已启用");
        counter.setLayoutParams(Ui.weight1());
        counter.setGravity(android.view.Gravity.END);
        bulk.addView(counter);
        box.addView(bulk);

        for (String model : models) {
            boolean enabled = !channel.isModelDisabled(model);
            // 规格优先用**上游下发的真实值**（刷新/登录时落进 channel.modelSpecs），
            // 只有上游没给才退回本地静态表 —— 静态表会随上游上新模型而过期，
            // 表现为「新模型显示未知」，所以不能当主来源。
            ModelSpec upstream = channel.modelSpecs.get(model);
            String shownName;
            String spec;
            if (upstream != null && !upstream.isEmpty()) {
                shownName = upstream.name.isEmpty() ? model : upstream.name;
                spec = upstream.specLine();
            } else {
                shownName = ModelMeta.displayName(model);
                spec = ModelMeta.specLine(model);
            }

            // 一行模型 = 勾选框 + 两行文字：
            //   第一行：友好名（查不到元数据时原样显示 id）
            //   第二行：规格（上下文 / 输出 / 推理档位 / 是否支持图片）
            // 上游 id 只在「友好名与 id 不同」时作为第二行的前缀显示，
            // 这样既看得懂、又能在配置里对上号。
            LinearLayout rowBox = new LinearLayout(this);
            rowBox.setOrientation(LinearLayout.HORIZONTAL);
            rowBox.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3));

            android.widget.CheckBox cb = new android.widget.CheckBox(this);
            cb.setText("");
            cb.setChecked(enabled);
            cb.setPadding(0, 0, 0, 0);
            cb.setMinWidth(Ui.dp(this, 36));
            cb.setButtonTintList(android.content.res.ColorStateList.valueOf(
                    enabled ? Ui.GREEN : Ui.MUTED));
            cb.setOnCheckedChangeListener(new ModelCheckListener(this, channel, model, shownName));
            rowBox.addView(cb);

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setLayoutParams(Ui.weight1());

            TextView nameView = Ui.body(this, shownName);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            nameView.setTextColor(enabled ? Ui.TEXT : Ui.MUTED);
            texts.addView(nameView);

            // 积分倍率**直接跟在模型名后面**（用户要求的形态：`DeepSeek-V4.1-Flash x0.11`），
            // 不放第二行 —— 选模型时第一眼就要看到「贵不贵」。
            // 单独占宽屏会让名字被挤压，所以用同一条 TextView 硬拼。
            //
            // 「繁忙」也拼在这里：它和倍率是同一类信息（此刻能不能用），
            // 分两行反而要用户去对照。形态：`Qwen3.8-Flash  x0  繁忙`
            String rateLabel = creditRateText(upstream);
            String subLabel = upstream == null ? "" : upstream.queueBadge();
            StringBuilder nameLine = new StringBuilder(shownName);
            if (!rateLabel.isEmpty()) nameLine.append("  ").append(rateLabel);
            if (!subLabel.isEmpty()) nameLine.append("  ").append(subLabel);
            if (nameLine.length() > shownName.length()) {
                nameView.setText(nameLine.toString());
            }

            StringBuilder detail = new StringBuilder();
            // 有上游规格、或本地静态表认得这个模型 → 算「已知」
            boolean known = upstream != null && !upstream.isEmpty()
                    || ModelMeta.lookup(model) != null;
            boolean nameDiffers = !shownName.equalsIgnoreCase(model);
            // 名字与内部 id 不一致时把 id 显示出来（便于排查「这个名字对应哪个上游 key」），
            // 但要标明它是内部标识，别让人以为那就是模型名。
            if (nameDiffers) detail.append("内部标识 ").append(model);
            if (spec.length() > 0) {
                if (detail.length() > 0) detail.append(" · ");
                detail.append(spec);
            }
            if (!known) {
                // 用户自加的代理渠道模型 / 上游新上、两边都没规格：明确说明而不是留白
                detail.append(detail.length() > 0 ? "\n" : "")
                        .append("上游自定义模型（无规格信息）");
            }
            if (detail.length() > 0) {
                TextView specView = Ui.caption(this, detail.toString());
                specView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                texts.addView(specView);
            }
            rowBox.addView(texts);

            // 点击整行也能切换勾选（CheckBox 本身较小，整行更好点）
            rowBox.setOnClickListener(new ModelRowClickListener(cb));

            box.addView(rowBox);
        }
        return box;
    }

    /**
     * 模型行末尾的积分倍率文案。
     *
     * <p>为什么不直接用 {@link ModelSpec#creditRateLabel()}：那个带「积分」前缀与
     * 分档备注，适合放第二行；模型名后面要的是**最短形态** `x0.11`。
     * 有分档备注时退回长文案，避免把「分档，32K 以内」这种关键信息丢掉。
     *
     * @param upstream 上游规格；可能为 null（此时没有倍率可言）
     */
    static String creditRateText(ModelSpec upstream) {
        if (upstream == null) return "";
        if (!upstream.creditNote.isEmpty()) return upstream.creditRateLabel();
        return upstream.creditRateBadge();
    }

    // -----------------------------------------------------------------------
    // 模型开关监听器
    // -----------------------------------------------------------------------

    /**
     * 保活相关按钮的点击处理。
     *
     * <p>为什么用带参数的具名类（而不是两个类）：这两件事走的是同一条路径
     * ——「跳到某个系统设置页并把结果告诉用户」—— 只差目标页不同。
     */
    private static final class KeepAliveClickListener implements View.OnClickListener {
        static final int BATTERY = 0;
        static final int AUTOSTART = 1;

        private final WeakReference<MainActivity> ref;
        private final int kind;

        KeepAliveClickListener(MainActivity a, int kind) {
            this.ref = new WeakReference<>(a);
            this.kind = kind;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            boolean ok;
            if (kind == BATTERY) {
                ok = KeepAlive.requestIgnoreBatteryOptimizations(a);
                if (ok) {
                    Toast.makeText(a, "在系统页面里选「允许」后返回即可", Toast.LENGTH_LONG).show();
                }
            } else {
                ok = KeepAlive.openAutoStartSettings(a);
                if (ok) {
                    Toast.makeText(a, "把本应用的自启动 / 后台运行打开", Toast.LENGTH_LONG).show();
                }
            }
            if (!ok) {
                Toast.makeText(a, "没能打开系统设置页，请手动到「应用管理」里设置",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** 展开 / 收起某个渠道的模型清单。 */
    private static final class ToggleModelsClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        ToggleModelsClickListener(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            if (!a.expandedChannels.add(channel.id)) a.expandedChannels.remove(channel.id);
            a.refreshChannels();
        }
    }

    /** 模型清单为空时的「刷新模型」入口。 */
    private static final class RefreshModelsClickListenerForModels implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        RefreshModelsClickListenerForModels(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            Toast.makeText(a, "正在刷新…", Toast.LENGTH_SHORT).show();
            new Thread(new RefreshModelsTask(a, null, channel), "refresh-models").start();
        }
    }
    /** 整行可点：点文字区也能切换勾选。 */
    private static final class ModelRowClickListener implements View.OnClickListener {
        private final android.widget.CheckBox box;

        ModelRowClickListener(android.widget.CheckBox box) {
            this.box = box;
        }

        @Override
        public void onClick(View v) {
            box.toggle();
        }
    }

    /** 单个模型的勾选变化。 */
    private static final class ModelCheckListener implements android.widget.CompoundButton.OnCheckedChangeListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;
        private final String model;
        private final String shownName;

        ModelCheckListener(MainActivity a, Channel channel, String model, String shownName) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
            this.model = model;
            this.shownName = shownName;
        }

        @Override
        public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
            MainActivity a = ref.get();
            if (a == null) return;
            if (!channel.setModelEnabled(model, checked)) return;
            a.config.upsertChannel(channel);
            // 只改颜色 + 更新计数，不重建列表 —— 重建会让勾选框被销毁、滚动位置跳动
            a.updateModelCounter(channel);
        }
    }

    /** 批量开 / 关某个渠道的全部模型。 */
    private static final class BulkModelToggleClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;
        private final boolean enable;

        BulkModelToggleClickListener(MainActivity a, Channel channel, boolean enable) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
            this.enable = enable;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            List<String> models = channel.allModels();
            if (enable) {
                channel.disabledModels.clear();
            } else {
                channel.disabledModels.clear();
                channel.disabledModels.addAll(models);
            }
            a.config.upsertChannel(channel);
            a.refreshChannelsKeepingScroll();
            Toast.makeText(a, (enable ? "已启用 " : "已关闭 ") + models.size() + " 个模型", Toast.LENGTH_SHORT).show();
        }
    }
    /**
     * 只重建渠道列表区域（模型勾选后用）。
     *
     * 为什么不整个界面刷新：refreshAll() 会重建登录区等大块视图，
     * 正在操作的勾选框会被销毁，手指下面的位置就会跳。
     */
    private void refreshChannelsKeepingScroll() {
        if (channelContainer == null) return;
        refreshChannels();
    }

    /**
     * 就地更新某个渠道的「x / y 已启用」计数。
     *
     * 不重建视图：勾选模型时若重建整个清单，勾选框会被销毁重建，
     * 用户手指下的位置就会跳走（实测体验很差）。这里只在已渲染的
     * 视图树里找到那个 TextView 改文字。
     */
    private void updateModelCounter(Channel channel) {
        if (channelContainer == null) return;
        int total = channel.allModels().size();
        int on = channel.effectiveModels().size();
        String text = on + " / " + total + " 已启用";
        for (int i = 0; i < channelContainer.getChildCount(); i += 1) {
            View child = channelContainer.getChildAt(i);
            if (child instanceof LinearLayout && child != null && ((LinearLayout) child).getChildCount() > 0) {
                LinearLayout box = (LinearLayout) child;
                // 模型清单块：第一个子是「全选/全不选/计数」行
                View first = box.getChildAt(0);
                if (first instanceof LinearLayout) {
                    LinearLayout bulk = (LinearLayout) first;
                    for (int j = 0; j < bulk.getChildCount(); j += 1) {
                        View item = bulk.getChildAt(j);
                        if (item instanceof TextView) {
                            TextView tv = (TextView) item;
                            CharSequence cur = tv.getText();
                            if (cur != null && cur.toString().contains("已启用")) {
                                tv.setText(text);
                                return;
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * 追加一行日志。
     *
     * <p>⚠ 分类改造后日志只在「首页」可见：在别的分类上时 `logText` 是 null，
     * 直接 return 会让这段日志**永久丢失**（用户切回首页只看到更早的内容，
     * 于是以为网关没在工作）。所以先攒在内存里，等首页建好时回填。
     */
    private void appendLog(String line) {
        // 先记到内存（不管当前在哪一页）
        if (lineLog.length() > 0) lineLog.append('\n');
        lineLog.append(line);
        if (lineLog.length() > 6000) {
            lineLog.delete(0, lineLog.length() - 6000);
        }
        if (logText == null) return;   // 不在首页，等切回去时回填
        logText.setText(lineLog.toString());
    }

    /** 内存里的日志（跨分类保留，最多 6000 字符）。 */
    private final StringBuilder lineLog = new StringBuilder();

    /** 首页建好后把内存日志灌进视图。 */
    private void bindLogView() {
        if (logText == null) return;
        if (lineLog.length() == 0) {
            logText.setText(LOG_IDLE);
        } else {
            logText.setText(lineLog.toString());
        }
    }

    // -----------------------------------------------------------------------
    // 值来源（用于复制）
    // -----------------------------------------------------------------------

    private interface ValueSource {
        String get();
    }

    /** Base URL（随端口变化）。 */
    private static final class EndpointValue implements ValueSource {
        private final WeakReference<MainActivity> ref;

        EndpointValue(MainActivity a) {
            this.ref = new WeakReference<>(a);
        }

        @Override
        public String get() {
            MainActivity a = ref.get();
            if (a == null) return "";
            return "http://127.0.0.1:" + a.config.port() + "/v1";
        }
    }

    /** API Key。 */
    private static final class ApiKeyValue implements ValueSource {
        private final WeakReference<MainActivity> ref;

        ApiKeyValue(MainActivity a) {
            this.ref = new WeakReference<>(a);
        }

        @Override
        public String get() {
            MainActivity a = ref.get();
            return a == null ? "" : a.config.apiKey();
        }
    }

    /** 固定字符串（复制链接用）。 */
    private static final class FixedValue implements ValueSource {
        private final String value;

        FixedValue(String value) {
            this.value = value;
        }

        @Override
        public String get() {
            return value;
        }
    }

    // -----------------------------------------------------------------------
    // 监听器（全部具名静态类）
    // -----------------------------------------------------------------------

    private static final class UiListener implements Gateway.Listener {
        private final WeakReference<MainActivity> ref;

        UiListener(MainActivity activity) {
            this.ref = new WeakReference<>(activity);
        }

        @Override
        public void onLog(String line) {
            MainActivity a = ref.get();
            if (a != null) a.ui.post(new LogRunnable(a, line));
        }

        @Override
        public void onStateChanged(boolean running, int port) {
            MainActivity a = ref.get();
            if (a != null) a.ui.post(new RefreshRunnable(a));
        }
    }

    /**
     * CodeArts 续期成功后把新凭据写回配置。
     *
     * <p>不写回的话，界面上的这条渠道还是旧凭据：下次签到 / 查积分又得续一次，
     * 下次启动 App 更是直接拿过期凭据去请求。
     */
    private static final class RenewedChannelWriter implements CodeArtsLogin.RenewListener {
        private final WeakReference<MainActivity> ref;

        RenewedChannelWriter(MainActivity activity) {
            this.ref = new WeakReference<>(activity);
        }

        @Override
        public void onRenewed(Channel channel) {
            MainActivity a = ref.get();
            if (a == null || channel == null) return;
            a.config.upsertChannel(channel);
        }
    }

    private static final class LogRunnable implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String line;

        LogRunnable(MainActivity a, String line) {
            this.ref = new WeakReference<>(a);
            this.line = line;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a != null) a.appendLog(line);
        }
    }

    private static final class RefreshRunnable implements Runnable {
        private final WeakReference<MainActivity> ref;

        RefreshRunnable(MainActivity a) {
            this.ref = new WeakReference<>(a);
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a != null) a.refreshAll();
        }
    }

    private static final class StartClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;

        StartClickListener(MainActivity a) {
            ref = new WeakReference<>(a);
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            // 先探端口：服务「在运行」但 accept 线程死掉时，只发 START Intent
            // 什么都不会发生（onStartCommand 的启动分支已经跳过了）。
            // 实测（2026-11-10）：端口 LISTEN、状态显示「运行中」、请求全部超时。
            boolean alive = GatewayService.healthy(a.config.port());
            if (!alive && GatewayService.getGateway() != null) {
                Toast.makeText(a, "检测到网关无响应，正在重启…", Toast.LENGTH_SHORT).show();
                boolean ok = GatewayService.forceRestart();
                a.appendLog(ok ? "网关已重启" : "网关重启失败，请点「停止」后再启动");
            }
            // 保险起见仍发一次 START（处理服务未创建的情况）
            Intent i = new Intent(a, GatewayService.class);
            i.setAction(GatewayService.ACTION_START);
            a.startForegroundService(i);
        }
    }

    private static final class StopClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;

        StopClickListener(MainActivity a) {
            ref = new WeakReference<>(a);
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            Intent i = new Intent(a, GatewayService.class);
            i.setAction(GatewayService.ACTION_STOP);
            a.startService(i);
        }
    }

    private static final class CopyClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final ValueSource source;

        CopyClickListener(MainActivity a, ValueSource source) {
            this.ref = new WeakReference<>(a);
            this.source = source;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("value", source.get()));
                Toast.makeText(a, "已复制", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static final class ClearLogClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;

        ClearLogClickListener(MainActivity a) {
            ref = new WeakReference<>(a);
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            // 内存缓冲也要清，否则下次切回首页旧日志又冒出来
            a.lineLog.setLength(0);
            if (a.logText != null) a.logText.setText(LOG_IDLE);
        }
    }

    private static final class LogToggleClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final TextView toggle;

        LogToggleClickListener(MainActivity a, TextView toggle) {
            this.ref = new WeakReference<>(a);
            this.toggle = toggle;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null || a.logContainer == null) return;
            boolean showing = a.logContainer.getVisibility() == View.VISIBLE;
            a.logContainer.setVisibility(showing ? View.GONE : View.VISIBLE);
            toggle.setText(showing ? "展开" : "收起");
        }
    }

    private static final class EditPortClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;

        EditPortClickListener(MainActivity a) {
            ref = new WeakReference<>(a);
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a != null) a.showPortDialog();
        }
    }

    private static final class ToggleLanClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;

        ToggleLanClickListener(MainActivity a) {
            ref = new WeakReference<>(a);
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            a.config.setLan(!a.config.lan());
            a.refreshSettings();
            Toast.makeText(a, a.config.lan()
                    ? "已开启局域网访问（重启网关生效）"
                    : "已关闭局域网访问（重启网关生效）", Toast.LENGTH_SHORT).show();
        }
    }

    private static final class AddChannelClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;

        AddChannelClickListener(MainActivity a) {
            ref = new WeakReference<>(a);
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a != null) a.showProxyDialog(null);
        }
    }

    private static final class EditChannelClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        EditChannelClickListener(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a != null) a.showProxyDialog(channel);
        }
    }

    private static final class LoginClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final String loginType;

        LoginClickListener(MainActivity a, String loginType) {
            this.ref = new WeakReference<>(a);
            this.loginType = loginType;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            LoginProviders.Spec spec = LoginProviders.specOf(loginType);
            if (spec == null) return;
            if (spec.supportsDeviceFlow) {
                a.startDeviceLogin(loginType);
            } else if (LoginProviders.RACCOON.equals(loginType)) {
                // Raccoon 走 WebView 网页登录：它的短信登录带人机验证，
                // captcha_token 绑定页面来源，原生表单发不出去（见 RaccoonLoginActivity）
                a.startRaccoonLogin();
            } else if (LoginProviders.ZCODE.equals(loginType)) {
                // ZCode 也走内置 WebView：官方回调是 zcode://oauth/callback，
                // 在 WebView 里截住即可自动换 token，用户不用再粘 code
                a.startZcodeLogin();
            } else if (LoginProviders.CODEARTS.equals(loginType)) {
                // 华为 CodeArts：回调是 http://127.0.0.1/oauth/callback，同样 WebView 内截获
                a.startCodeArtsLogin();
            } else if (ChannelLogin.supportsDirectLogin(loginType)) {
                a.startDirectLogin(loginType);
            } else {
                a.showImportTokenDialog(loginType);
            }
        }
    }

    private static final class ManageLoginClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final Channel channel;

        ManageLoginClickListener(MainActivity a, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a != null) a.showManageLoginDialog(channel);
        }
    }

    private static final class DismissClickListener implements View.OnClickListener {
        private final AlertDialog dialog;

        DismissClickListener(AlertDialog dialog) {
            this.dialog = dialog;
        }

        @Override
        public void onClick(View v) {
            dialog.dismiss();
        }
    }

    /** 占位：真正的动作在 onShow 里重绑，这里避免对话框默认关闭。 */
    private static final class SilentClickListener implements android.content.DialogInterface.OnClickListener {
        @Override
        public void onClick(android.content.DialogInterface d, int which) {
            // 由对应的 onShow 监听器重新绑定
        }
    }

    /** 统一的输入式对话框（深色主题、自定义按钮行为）。 */
    /**
     * 在对话框里加一行「小标签 + 输入框」，返回输入框。
     *
     * <p>为什么不用 EditText 的 hint 当标签：hint 一输入就消失，用户改到一半
     * 就看不出这一行填的是什么；而且上一版长 hint 在窄屏上会被截断。
     */
    private EditText addDialogField(LinearLayout parent, String label, String hint, int inputType) {
        TextView tag = Ui.micro(this, label);
        tag.setLetterSpacing(0.04f);
        tag.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 4));
        parent.addView(tag);

        EditText input = new EditText(this);
        input.setHint(hint);
        input.setHintTextColor(Ui.DIM);
        input.setTextColor(Ui.TEXT);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        input.setSingleLine(true);
        input.setInputType(inputType);
        input.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
        input.setBackground(Ui.roundRect(Ui.CARD_ALT, Ui.dp(this, 10), Ui.BORDER, Ui.dp(this, 1)));
        parent.addView(input);
        return input;
    }

    private AlertDialog buildInputDialog(String title, View content, String positive) {
        // 不传平台主题：让 AppTheme 的 alertDialogTheme 生效（见 res/values/styles.xml）。
        // 早先这里显式传了 Theme_Material_Dialog_Alert，于是对话框永远是灰色面板，
        // 与手绘的深色卡片完全不是一个产品。
        return new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(content)
                .setPositiveButton(positive, new SilentClickListener())
                .setNegativeButton("取消", new SilentClickListener())
                .create();
    }

    // -----------------------------------------------------------------------
    // 端口设置
    // -----------------------------------------------------------------------

    private void showPortDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, pad, pad, pad);

        box.addView(Ui.caption(this, "建议 1024–65535。改完需要重启网关。"));
        EditText input = new EditText(this);
        input.setText(String.valueOf(config.port()));
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(input);

        AlertDialog dialog = buildInputDialog("监听端口", box, "保存");
        dialog.setOnShowListener(new PortDialogListener(this, dialog, input));
        dialog.show();
    }

    private static final class PortDialogListener implements android.content.DialogInterface.OnShowListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final EditText input;

        PortDialogListener(MainActivity a, AlertDialog dialog, EditText input) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.input = input;
        }

        @Override
        public void onShow(android.content.DialogInterface d) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(new SavePortClickListener(this));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    .setOnClickListener(new DismissClickListener(dialog));
        }
    }

    private static final class SavePortClickListener implements View.OnClickListener {
        private final PortDialogListener owner;

        SavePortClickListener(PortDialogListener owner) {
            this.owner = owner;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = owner.ref.get();
            if (a == null) return;
            int port;
            try {
                port = Integer.parseInt(owner.input.getText().toString().trim());
            } catch (NumberFormatException e) {
                Toast.makeText(a, "端口必须是数字", Toast.LENGTH_SHORT).show();
                return;
            }
            if (port < 1024 || port > 65535) {
                Toast.makeText(a, "端口范围 1024–65535", Toast.LENGTH_SHORT).show();
                return;
            }
            a.config.setPort(port);
            a.refreshSettings();
            a.refreshStatus();
            owner.dialog.dismiss();
            Toast.makeText(a, "已保存，重启网关后生效", Toast.LENGTH_SHORT).show();
        }
    }

    // -----------------------------------------------------------------------
    // 扫码登录
    // -----------------------------------------------------------------------

    private void startDeviceLogin(String loginType) {
        new Thread(new DeviceLoginStarter(this, loginType), "login-start").start();
    }

    /**
     * WorkBuddy 两区域的登录对话框。
     *
     * <p>结构与 {@link #showDirectLoginDialog} **保持一致**：说明两行 + 主按钮
     * 「打开登录页」+ 域名/复制链接 + 状态行。差别只在主按钮打开的是
     * **设备码 authUrl**（带 state，登录完成 App 自动轮询到令牌），
     * 而不是官网首页 —— 那个 authUrl 就是官方给这个流程用的入口。
     */
    private void showLoginProgress(String loginType, LoginProviders.Spec spec,
                                   LoginProviders.DeviceState ds) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, pad, pad, pad);

        box.addView(Ui.body(this, "1. 点「打开登录页」完成登录\n2. 回到本页，会自动变成已登录"));

        Button openPage = Ui.button(this, "打开登录页", Ui.BLUE);
        openPage.setOnClickListener(new OpenUrlClickListener(this, ds.authUrl));
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        openLp.topMargin = Ui.dp(this, 12);
        box.addView(openPage, openLp);

        LinearLayout linkRow = Ui.row(this);
        linkRow.setPadding(0, Ui.dp(this, 6), 0, 0);
        TextView hostView = Ui.caption(this, "官网：" + LoginPage.hostOf(loginType));
        hostView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        hostView.setLayoutParams(Ui.weight1());
        linkRow.addView(hostView);
        Button copy = Ui.linkButton(this, "复制链接", Ui.MUTED);
        copy.setOnClickListener(new CopyClickListener(this, new FixedValue(ds.authUrl)));
        linkRow.addView(copy);
        box.addView(linkRow);

        TextView stateView = Ui.caption(this, "等待扫码…");
        stateView.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
        box.addView(stateView);

        // 底部按钮改成「关闭」：打开登录页已经是中间那个主按钮，
        // 底部再放同名按钮会让用户以为点了才会打开
        AlertDialog dialog = buildInputDialog("登录 " + spec.displayName, box, "关闭");
        dialog.setOnShowListener(new LoginDialogListener(this, dialog, loginType, ds, stateView));
        dialog.show();
    }

    private static final class LoginDialogListener implements android.content.DialogInterface.OnShowListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final String loginType;
        private final LoginProviders.DeviceState ds;
        private final TextView stateView;

        LoginDialogListener(MainActivity a, AlertDialog dialog, String loginType,
                            LoginProviders.DeviceState ds, TextView stateView) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.loginType = loginType;
            this.ds = ds;
            this.stateView = stateView;
        }

        @Override
        public void onShow(android.content.DialogInterface d) {
            MainActivity a = ref.get();
            if (a == null) return;
            // 底部按钮现在是「关闭」：打开登录页已由对话框中间的主按钮负责，
            // 这里再绑「打开登录页」会出现两个同名入口
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(new DismissClickListener(dialog));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    .setOnClickListener(new DismissClickListener(dialog));
            a.startPolling(loginType, ds, stateView, dialog);
        }
    }

    private void startPolling(String loginType, LoginProviders.DeviceState ds,
                              TextView stateView, AlertDialog dialog) {
        new Thread(new PollLoginTask(this, loginType, ds, stateView, dialog), "login-poll").start();
    }

    // -----------------------------------------------------------------------
    // 直接登录（Qoder / Qoder CN / ZCode / Raccoon）
    // -----------------------------------------------------------------------

    /** 发起一次「App 内直接登录」。扫码类先建二维码，浏览器类先拼授权页。 */
    private void startDirectLogin(String loginType) {
        new Thread(new DirectLoginStarter(this, loginType), "direct-login-start").start();
    }

    // -----------------------------------------------------------------------
    // Raccoon：WebView 网页登录
    // -----------------------------------------------------------------------

    /** 请求码：Raccoon 登录页。 */
    private static final int REQ_RACCOON_LOGIN = 4101;

    /** 打开 Raccoon 登录页（WebView 里完成手机号 + 短信验证码）。 */
    private void startRaccoonLogin() {
        try {
            startActivityForResult(new Intent(this, RaccoonLoginActivity.class), REQ_RACCOON_LOGIN);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开登录页：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 请求码：ZCode 登录页。 */
    private static final int REQ_ZCODE_LOGIN = 4102;

    /**
     * 打开 ZCode 登录页（内置 WebView，自动捕获 `zcode://oauth/callback`）。
     *
     * <p>为什么从「弹窗 + 粘 code」改成这个：回调是我们自己再接的，
     * 用户登录完不需要再做任何操作 —— 与其它渠道的体验一致。
     */
    private void startZcodeLogin() {
        try {
            startActivityForResult(new Intent(this, ZcodeLoginActivity.class), REQ_ZCODE_LOGIN);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开登录页：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 请求码：华为 CodeArts 登录页。 */
    private static final int REQ_CODEARTS_LOGIN = 4103;

    /**
     * 打开 CodeArts 登录页（内置 WebView，自动捕获 `127.0.0.1/oauth/callback`）。
     *
     * <p>登录后会一次性存下 AK/SK/security_token、refresh_token、code_verifier
     * 与 DPoP 私钥 —— 后三样是**自动续期**的关键（临时凭据只有约 2 小时）。
     */
    private void startCodeArtsLogin() {
        try {
            startActivityForResult(new Intent(this, CodeArtsLoginActivity.class), REQ_CODEARTS_LOGIN);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开登录页：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_RACCOON_LOGIN && requestCode != REQ_ZCODE_LOGIN
                && requestCode != REQ_CODEARTS_LOGIN) return;
        if (resultCode != RESULT_OK || data == null) {
            // 用户取消：不打扰，界面保持原样
            return;
        }
        String json;
        if (requestCode == REQ_ZCODE_LOGIN) {
            json = data.getStringExtra(ZcodeLoginActivity.EXTRA_CHANNEL_JSON);
        } else if (requestCode == REQ_CODEARTS_LOGIN) {
            json = data.getStringExtra(CodeArtsLoginActivity.EXTRA_CHANNEL_JSON);
        } else {
            json = data.getStringExtra(RaccoonLoginActivity.EXTRA_CHANNEL_JSON);
        }
        if (json == null || json.trim().isEmpty()) {
            Toast.makeText(this, "没有收到登录结果，请重试", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Channel channel = Channel.fromJson(new org.json.JSONObject(json));
            if (!channel.hasCredential()) {
                Toast.makeText(this, "登录结果里没有凭据，请重试", Toast.LENGTH_LONG).show();
                return;
            }
            config.upsertChannel(channel);
            refreshAll();
            Toast.makeText(this, "已登录：" + channel.nickname, Toast.LENGTH_SHORT).show();
            // 刚登录的渠道当天还没签到过 → 立刻补一次（不必等下次打开 App）
            autoCheckinStarted = false;
            maybeAutoCheckin();
        } catch (Exception e) {
            Toast.makeText(this, "保存登录结果失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 直接登录的进度对话框（Qoder / Qoder 中国版）。
     *
     * <p>**所有走这里的渠道弹窗长得一模一样**：说明两行 + 「打开登录页」按钮 +
     * 官网域名 + 复制链接 + 状态行。差别只在文案里的「回本页会自动识别」。
     *
     * <p>ZCode 与 Raccoon 不在这里：它们需要内置 WebView（前者截自定义 scheme 回调，
     * 后者要过阿里云人机验证），各自有独立的 Activity，但**交互与这里一致** ——
     * 点一下、登录、自动回 App。
     *
     * <p>「打开登录页」给的是**本次会话的授权页**（`session.loginUrl`，带
     * state / PKCE），与 {@link #showLoginProgress} 打开设备码 authUrl 是同一设计。
     * 不要改成官网通用登录页：那边登录与 App 的会话无关，轮询永远等不到结果，
     * 用户就被迫靠底部按钮手动「完成登录」—— 这个入口已经废除。
     */
    private void showDirectLoginDialog(String loginType, ChannelLogin.LoginSession session) {
        LoginProviders.Spec spec = LoginProviders.specOf(loginType);
        String title = spec == null ? loginType : spec.displayName;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, pad, pad, pad);

        String mode = ChannelLogin.loginMode(loginType);
        TextView stateView = Ui.caption(this, "正在准备…");

        if ("qr".equals(mode)) {
            box.addView(Ui.body(this, "1. 用手机相机 / 微信扫描下面的二维码\n2. 在手机上确认登录"));
            android.widget.ImageView qrView = new android.widget.ImageView(this);
            qrView.setAdjustViewBounds(true);
            int qrPx = Ui.dp(this, 220);
            LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(qrPx, qrPx);
            qrLp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
            qrLp.topMargin = Ui.dp(this, 10);
            qrLp.bottomMargin = Ui.dp(this, 10);
            qrView.setLayoutParams(qrLp);
            try {
                QrCode qr = QrCode.encode(session.loginUrl, QrCode.Ecc.M);
                qrView.setImageBitmap(QrRenderer.toBitmap(qr, qrPx, 0xFFFFFFFF, 0xFF000000));
            } catch (Exception e) {
                box.addView(Ui.caption(this, "二维码生成失败：" + e.getMessage()));
            }
            box.addView(qrView);
        } else if ("device".equals(mode)) {
            // 设备码：把 user_code 大字显示出来，用户照着输进浏览器即可。
            // 这条流程**没有回调**，所以界面不能只给一个「打开登录页」——
            // 用户切回 App 时既不知道该输什么、也不知道是否已完成。
            box.addView(Ui.body(this, "1. 点「打开授权页」\n"
                    + "2. 把下面这串码输入进去并确认\n"
                    + "3. 回到本页，会自动变成已登录"));

            TextView codeView = Ui.mono(this, session.qrCode == null ? "" : session.qrCode);
            codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            codeView.setGravity(android.view.Gravity.CENTER);
            codeView.setTextColor(Ui.CYAN);
            codeView.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
            box.addView(codeView);

            Button openPage = Ui.button(this, "打开授权页", Ui.BLUE);
            openPage.setOnClickListener(new OpenUrlClickListener(this, session.loginUrl));
            LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            openLp.topMargin = Ui.dp(this, 4);
            box.addView(openPage, openLp);

            LinearLayout linkRow = Ui.row(this);
            linkRow.setPadding(0, Ui.dp(this, 6), 0, 0);
            TextView hostView = Ui.caption(this, "授权页：" + LoginPage.hostOf(loginType));
            hostView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            hostView.setLayoutParams(Ui.weight1());
            linkRow.addView(hostView);
            Button copyCode = Ui.linkButton(this, "复制码", Ui.MUTED);
            copyCode.setOnClickListener(new CopyClickListener(this, new FixedValue(session.qrCode)));
            linkRow.addView(copyCode);
            Button copyLink = Ui.linkButton(this, "复制链接", Ui.MUTED);
            copyLink.setOnClickListener(new CopyClickListener(this, new FixedValue(session.loginUrl)));
            linkRow.addView(copyLink);
            box.addView(linkRow);
        } else {

            // 主按钮：打开本次会话的授权页（带 state），登录完成轮询自动收尾
            Button openPage = Ui.button(this, "打开登录页", Ui.BLUE);
            openPage.setOnClickListener(new OpenUrlClickListener(this, session.loginUrl));
            LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            openLp.topMargin = Ui.dp(this, 12);
            box.addView(openPage, openLp);

            // 官网域名 + 备用「复制链接」
            LinearLayout linkRow = Ui.row(this);
            linkRow.setPadding(0, Ui.dp(this, 6), 0, 0);
            TextView hostView = Ui.caption(this, "官网：" + LoginPage.hostOf(loginType));
            hostView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            hostView.setLayoutParams(Ui.weight1());
            linkRow.addView(hostView);
            Button copy = Ui.linkButton(this, "复制链接", Ui.MUTED);
            copy.setOnClickListener(new CopyClickListener(this, new FixedValue(session.loginUrl)));
            linkRow.addView(copy);
            box.addView(linkRow);
        }

        stateView.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
        box.addView(stateView);

        // 底部按钮与 WorkBuddy 统一为「关闭」：登录由轮询自动完成，
        // 打开授权页已由上方主按钮负责，底部不再放第二个动作入口。
        String positive = "qr".equals(mode) ? "我已扫码" : "关闭";
        AlertDialog dialog = buildInputDialog("登录 " + title, box, positive);
        dialog.setOnShowListener(new DirectLoginDialogListener(
                this, dialog, loginType, session, stateView, null));
        dialog.show();
    }

    /** 打开一个 URL（弹窗内用；失败时把地址复制到剪贴板）。 */
    private static final class OpenUrlClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final String url;

        OpenUrlClickListener(MainActivity a, String url) {
            this.ref = new WeakReference<>(a);
            this.url = url;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            a.openExternalUrl(url);
        }
    }

    /** 打开外部 URL；没有浏览器时复制到剪贴板（而不是只弹一句失败）。 */
    private void openExternalUrl(String url) {
        if (url == null || url.isEmpty()) {
            Toast.makeText(this, "没有可打开的地址", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("loginUrl", url));
                    Toast.makeText(this, "没有可用浏览器，地址已复制", Toast.LENGTH_LONG).show();
                    return;
                }
            } catch (Exception ignored) {
            }
            Toast.makeText(this, "无法打开：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static final class DirectLoginDialogListener
            implements android.content.DialogInterface.OnShowListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final String loginType;
        private final ChannelLogin.LoginSession session;
        private final TextView stateView;
        private final EditText codeInput;

        DirectLoginDialogListener(MainActivity a, AlertDialog dialog, String loginType,
                                  ChannelLogin.LoginSession session, TextView stateView,
                                  EditText codeInput) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.loginType = loginType;
            this.session = session;
            this.stateView = stateView;
            this.codeInput = codeInput;
        }

        @Override
        public void onShow(android.content.DialogInterface d) {
            MainActivity a = ref.get();
            if (a == null) return;
            String mode = ChannelLogin.loginMode(loginType);
            if ("browser".equals(mode)) {
                if (codeInput == null) {
                    // Qoder：轮询自动完成，无需用户干预；底部按钮只是「关闭」，
                    // 打开授权页由上方主按钮负责（与 WorkBuddy 同一设计）
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                            .setOnClickListener(new DismissClickListener(dialog));
                    a.startDirectPolling(session, stateView, dialog, null);
                } else {
                    // ZCode：用户填了 code 再换 token
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                            .setOnClickListener(new ZcodeSubmitClickListener(a, dialog, session, codeInput, stateView));
                }
            } else {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener(new DismissClickListener(dialog));
                a.startDirectPolling(session, stateView, dialog, null);
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    .setOnClickListener(new DismissClickListener(dialog));
        }
    }

    /** ZCode：提交用户粘贴回来的 code。 */
    private static final class ZcodeSubmitClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final ChannelLogin.LoginSession session;
        private final EditText input;
        private final TextView stateView;

        ZcodeSubmitClickListener(MainActivity a, AlertDialog dialog, ChannelLogin.LoginSession session,
                                 EditText input, TextView stateView) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.session = session;
            this.input = input;
            this.stateView = stateView;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            String code = input.getText().toString().trim();
            if (code.isEmpty()) {
                Toast.makeText(a, "请先粘贴 code", Toast.LENGTH_SHORT).show();
                return;
            }
            stateView.setText("正在校验…");
            new Thread(new DirectPollOnceTask(a, session, code, stateView, dialog), "direct-poll-once").start();
        }
    }

    private void startDirectPolling(ChannelLogin.LoginSession session, TextView stateView,
                                    AlertDialog dialog, String code) {
        new Thread(new DirectPollTask(this, session, code, stateView, dialog), "direct-poll").start();
    }

    // -----------------------------------------------------------------------
    // 粘贴 token
    // -----------------------------------------------------------------------

    private void showImportTokenDialog(String loginType) {
        LoginProviders.Spec spec = LoginProviders.specOf(loginType);
        if (spec == null) return;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, pad, pad, pad);

        box.addView(Ui.caption(this,
                "在电脑上登录后，从该应用的本地凭据复制 access_token 粘贴到这里；\n"
                        + "也支持直接粘贴包含 access_token 的 JSON。"));
        EditText input = new EditText(this);
        input.setHint("access_token 或 {json}");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(3);
        input.setPadding(0, Ui.dp(this, 8), 0, 0);
        box.addView(input);

        AlertDialog dialog = buildInputDialog("登录 " + spec.displayName, box, "保存");
        dialog.setOnShowListener(new ImportDialogListener(this, dialog, loginType, input));
        dialog.show();
    }

    private static final class ImportDialogListener implements android.content.DialogInterface.OnShowListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final String loginType;
        private final EditText input;

        ImportDialogListener(MainActivity a, AlertDialog dialog, String loginType, EditText input) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.loginType = loginType;
            this.input = input;
        }

        @Override
        public void onShow(android.content.DialogInterface d) {
            MainActivity a = ref.get();
            if (a == null) return;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(new ImportSaveClickListener(a, dialog, loginType, input));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    .setOnClickListener(new DismissClickListener(dialog));
        }
    }

    private static final class ImportSaveClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final String loginType;
        private final EditText input;

        ImportSaveClickListener(MainActivity a, AlertDialog dialog, String loginType, EditText input) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.loginType = loginType;
            this.input = input;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            Channel probe = new Channel();
            probe.id = loginType;
            probe.kind = Channel.KIND_LOGIN;
            probe.loginType = loginType;
            try {
                Channel saved = LoginProviders.importCredential(probe, input.getText().toString());
                saved.id = loginType;
                LoginProviders.Spec spec = LoginProviders.specOf(loginType);
                saved.name = spec == null ? loginType : spec.displayName;
                saved.kind = Channel.KIND_LOGIN;
                saved.enabled = true;
                a.config.upsertChannel(saved);
                dialog.dismiss();
                a.refreshAll();
                Toast.makeText(a, "已保存：" + saved.nickname, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(a, "保存失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    // -----------------------------------------------------------------------
    // 管理已登录渠道
    // -----------------------------------------------------------------------

    private void showManageLoginDialog(Channel channel) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, pad, pad, pad);

        box.addView(Ui.body(this, "账号：" + (channel.nickname.isEmpty() ? "—" : channel.nickname)));
        box.addView(Ui.caption(this, "站点：" + (channel.domain.isEmpty() ? "默认" : channel.domain)));
        String exp;
        if (channel.expiresAt > 0) {
            exp = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    .format(new java.util.Date(channel.expiresAt));
        } else {
            exp = "未知";
        }
        box.addView(Ui.caption(this, "token 过期：" + exp));
        box.addView(Ui.caption(this, "模型：" + channel.effectiveModels().size() + " 个"));

        AlertDialog dialog = buildInputDialog(channel.name, box, "刷新模型");
        dialog.setButton(AlertDialog.BUTTON_NEUTRAL, "退出登录", new SilentClickListener());
        dialog.setButton(AlertDialog.BUTTON_NEGATIVE, "关闭", new SilentClickListener());
        dialog.setOnShowListener(new ManageDialogListener(this, dialog, channel));
        dialog.show();
    }

    private static final class ManageDialogListener implements android.content.DialogInterface.OnShowListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final Channel channel;

        ManageDialogListener(MainActivity a, AlertDialog dialog, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.channel = channel;
        }

        @Override
        public void onShow(android.content.DialogInterface d) {
            MainActivity a = ref.get();
            if (a == null) return;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(new RefreshModelsClickListener(a, dialog, channel));
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                    .setOnClickListener(new LogoutClickListener(a, dialog, channel));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    .setOnClickListener(new DismissClickListener(dialog));
        }
    }

    private static final class RefreshModelsClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final Channel channel;

        RefreshModelsClickListener(MainActivity a, AlertDialog dialog, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            new Thread(new RefreshModelsTask(a, dialog, channel), "refresh-models").start();
        }
    }

    private static final class LogoutClickListener implements View.OnClickListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final Channel channel;

        LogoutClickListener(MainActivity a, AlertDialog dialog, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.channel = channel;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = ref.get();
            if (a == null) return;
            a.config.removeChannel(channel.id);
            dialog.dismiss();
            a.refreshAll();
        }
    }

    // -----------------------------------------------------------------------
    // API Key 渠道编辑
    // -----------------------------------------------------------------------

    private void showProxyDialog(Channel existing) {
        LinearLayout box = Ui.column(this);
        int pad = Ui.dp(this, 16);
        box.setPadding(pad, Ui.dp(this, 4), pad, pad);

        EditText idInput = addDialogField(box, "前缀 id", "小写字母开头，如 ds",
                InputType.TYPE_CLASS_TEXT);
        EditText nameInput = addDialogField(box, "名称", "如 DeepSeek 官方",
                InputType.TYPE_CLASS_TEXT);
        EditText urlInput = addDialogField(box, "Base URL", "https://api.deepseek.com/v1",
                InputType.TYPE_TEXT_VARIATION_URI);
        EditText keyInput = addDialogField(box, "API Key", "多个用逗号分隔",
                InputType.TYPE_CLASS_TEXT);
        EditText modelInput = addDialogField(box, "模型清单（可选）", "逗号分隔，如 deepseek-chat",
                InputType.TYPE_CLASS_TEXT);

        if (existing != null) {
            idInput.setText(existing.id);
            idInput.setEnabled(false);
            idInput.setTextColor(Ui.MUTED);
            nameInput.setText(existing.name);
            urlInput.setText(existing.baseUrl);
            keyInput.setText(join(existing.apiKeys));
            modelInput.setText(join(existing.manualModels));
        }

        TextView tip = Ui.micro(this, "对外模型 id 写成 <前缀>:<模型>，例如 ds:deepseek-chat。\n"
                + "常用地址：deepseek.com/v1 · siliconflow.cn/v1 · openrouter.ai/api/v1");
        tip.setPadding(0, Ui.dp(this, 10), 0, 0);
        box.addView(tip);

        AlertDialog dialog = buildInputDialog(existing == null ? "添加 API Key 渠道" : "编辑渠道", box, "保存");
        if (existing != null) {
            dialog.setButton(AlertDialog.BUTTON_NEUTRAL, "删除", new SilentClickListener());
        }
        dialog.setOnShowListener(new ProxyDialogListener(this, dialog, existing,
                idInput, nameInput, urlInput, keyInput, modelInput));
        dialog.show();
    }

    private static final class ProxyDialogListener implements android.content.DialogInterface.OnShowListener {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final Channel existing;
        private final EditText idInput;
        private final EditText nameInput;
        private final EditText urlInput;
        private final EditText keyInput;
        private final EditText modelInput;

        ProxyDialogListener(MainActivity a, AlertDialog dialog, Channel existing,
                            EditText idInput, EditText nameInput, EditText urlInput,
                            EditText keyInput, EditText modelInput) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.existing = existing;
            this.idInput = idInput;
            this.nameInput = nameInput;
            this.urlInput = urlInput;
            this.keyInput = keyInput;
            this.modelInput = modelInput;
        }

        @Override
        public void onShow(android.content.DialogInterface d) {
            MainActivity a = ref.get();
            if (a == null) return;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(new SaveProxyClickListener(this));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    .setOnClickListener(new DismissClickListener(dialog));
            if (existing != null) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                        .setOnClickListener(new DeleteProxyClickListener(this));
            }
        }
    }

    private static final class SaveProxyClickListener implements View.OnClickListener {
        private final ProxyDialogListener owner;

        SaveProxyClickListener(ProxyDialogListener owner) {
            this.owner = owner;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = owner.ref.get();
            if (a == null) return;
            if (a.saveProxy(owner.existing, owner.idInput, owner.nameInput,
                    owner.urlInput, owner.keyInput, owner.modelInput)) {
                owner.dialog.dismiss();
            }
        }
    }

    private static final class DeleteProxyClickListener implements View.OnClickListener {
        private final ProxyDialogListener owner;

        DeleteProxyClickListener(ProxyDialogListener owner) {
            this.owner = owner;
        }

        @Override
        public void onClick(View v) {
            MainActivity a = owner.ref.get();
            if (a == null) return;
            a.config.removeChannel(owner.existing.id);
            a.refreshAll();
            owner.dialog.dismiss();
        }
    }

    private boolean saveProxy(Channel existing, EditText idInput, EditText nameInput,
                              EditText urlInput, EditText keyInput, EditText modelInput) {
        String id = idInput.getText().toString().trim().toLowerCase();
        if (!Channel.isValidId(id)) {
            Toast.makeText(this, "前缀 id 不合法：小写字母开头，只能含小写字母/数字/短横线，≤16 字符", Toast.LENGTH_LONG).show();
            return false;
        }
        String url = urlInput.getText().toString().trim();
        if (url.isEmpty()) {
            Toast.makeText(this, "Base URL 必填", Toast.LENGTH_SHORT).show();
            return false;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);

        Channel c = existing == null ? new Channel() : existing;
        c.id = id;
        c.kind = Channel.KIND_PROXY;
        c.name = nameInput.getText().toString().trim();
        if (c.name.isEmpty()) c.name = id;
        c.baseUrl = url;
        c.apiKeys = split(keyInput.getText().toString());
        c.manualModels = split(modelInput.getText().toString());
        c.enabled = true;
        config.upsertChannel(c);
        refreshAll();
        Toast.makeText(this, "已保存渠道 " + id, Toast.LENGTH_SHORT).show();
        return true;
    }

    // -----------------------------------------------------------------------
    // 后台任务
    // -----------------------------------------------------------------------

    private static final class DeviceLoginStarter implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String loginType;

        DeviceLoginStarter(MainActivity a, String loginType) {
            this.ref = new WeakReference<>(a);
            this.loginType = loginType;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            try {
                LoginProviders.Spec spec = LoginProviders.specOf(loginType);
                LoginProviders.DeviceState ds = LoginProviders.requestDeviceState(loginType);
                a.ui.post(new ShowLoginProgressTask(a, loginType, spec, ds));
            } catch (Exception e) {
                a.ui.post(new ShowToastTask(a, "无法发起登录：" + e.getMessage(), true));
            }
        }
    }

    private static final class ShowLoginProgressTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String loginType;
        private final LoginProviders.Spec spec;
        private final LoginProviders.DeviceState ds;

        ShowLoginProgressTask(MainActivity a, String loginType, LoginProviders.Spec spec,
                              LoginProviders.DeviceState ds) {
            this.ref = new WeakReference<>(a);
            this.loginType = loginType;
            this.spec = spec;
            this.ds = ds;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a != null) a.showLoginProgress(loginType, spec, ds);
        }
    }

    private static final class ShowToastTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String message;
        private final boolean longDuration;

        ShowToastTask(MainActivity a, String message, boolean longDuration) {
            this.ref = new WeakReference<>(a);
            this.message = message;
            this.longDuration = longDuration;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a != null) {
                Toast.makeText(a, message, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static final class PollLoginTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String loginType;
        private final LoginProviders.DeviceState ds;
        private final TextView stateView;
        private final AlertDialog dialog;

        PollLoginTask(MainActivity a, String loginType, LoginProviders.DeviceState ds,
                      TextView stateView, AlertDialog dialog) {
            this.ref = new WeakReference<>(a);
            this.loginType = loginType;
            this.ds = ds;
            this.stateView = stateView;
            this.dialog = dialog;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            Channel probe = new Channel();
            probe.id = loginType;
            probe.kind = Channel.KIND_LOGIN;
            probe.loginType = loginType;
            probe.loginState = ds.state;

            long deadline = System.currentTimeMillis() + 5 * 60 * 1000L;
            int tick = 0;
            while (System.currentTimeMillis() < deadline) {
                try {
                    Channel result = LoginProviders.pollToken(probe);
                    tick++;
                    if (result != null) {
                        LoginProviders.Spec spec = LoginProviders.specOf(loginType);
                        result.id = loginType;
                        result.name = spec == null ? loginType : spec.displayName;
                        result.kind = Channel.KIND_LOGIN;
                        result.enabled = true;
                        // 只有「没有真实清单」且「该渠道没有实时目录接口」时才用内置表。
                        // WorkBuddy 有目录接口：拉不到就是拉不到，绝不拿静态表凑数
                        // —— 否则界面又会列出账号根本没权限的模型（上一版就是这个毛病）。
                        if (result.cachedModels.isEmpty()
                                && result.manualModels.isEmpty()
                                && !LoginProviders.hasLiveModelCatalog(loginType)) {
                            // 内置表带完整规格与积分倍率，登录时一次装好，
                            // 界面不必等用户点「刷新模型」才显示真实名与倍率。
                            // ⚠ 必须带 loginType：Qoder 中国版与国际版的模型集合不同。
                            LoginProviders.applyBuiltinModels(result);
                        }
                        a.config.upsertChannel(result);
                        a.ui.post(new LoginSuccessTask(a, dialog, result));
                        return;
                    }
                    a.ui.post(new PollProgressTask(stateView, tick));
                } catch (Exception e) {
                    a.ui.post(new PollProgressTask(stateView, tick, e.getMessage()));
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
            a.ui.post(new PollProgressTask(stateView, tick, "超时（5 分钟），可关掉重试"));
        }
    }

    private static final class LoginSuccessTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final Channel channel;

        LoginSuccessTask(MainActivity a, AlertDialog dialog, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.channel = channel;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            dialog.dismiss();
            a.refreshAll();
            // 登录成功顺手查一次积分 / 额度，省得用户再点一下。
            // 走统一入口：把新渠道加入 targets，与「自动查一轮」共用同一套状态管理
            if (Credits.supported(channel.loginType)) {
                new Thread(new CreditsTask(a, channel), "credits").start();
            }
            Toast.makeText(a, "登录成功：" + channel.nickname, Toast.LENGTH_LONG).show();
            // 新登录的渠道当天还没签到过 → 立刻补一次
            a.autoCheckinStarted = false;
            a.maybeAutoCheckin();
            // 其余渠道的积分也允许重新扫一遍（新渠道刚加进来）
            a.creditsAutoStarted = false;
            a.maybeAutoQueryCredits();
        }
    }

    private static final class PollProgressTask implements Runnable {
        private final TextView stateView;
        private final int tick;
        private final String error;

        PollProgressTask(TextView stateView, int tick) {
            this(stateView, tick, null);
        }

        PollProgressTask(TextView stateView, int tick, String error) {
            this.stateView = stateView;
            this.tick = tick;
            this.error = error;
        }

        @Override
        public void run() {
            if (stateView == null) return;
            if (error == null) {
                stateView.setText("等待登录…（已查 " + tick + " 次，完成后自动识别）");
            } else {
                stateView.setText(error);
            }
        }
    }

    private static final class RefreshModelsTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final Channel channel;

        RefreshModelsTask(MainActivity a, AlertDialog dialog, Channel channel) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.channel = channel;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            // 走统一入口：有实时目录的（WorkBuddy）真去拉，没有的（Qoder/ZCode/Raccoon）
            // 直接用内置表并说明来源 —— 不再对没有目录接口的渠道打一个注定失败的请求
            ModelCatalog.RefreshResult result = ModelCatalog.refresh(channel);
            if (result.ok) {
                a.config.upsertChannel(channel);
            }
            a.ui.post(new RefreshModelsDoneTask(a, dialog, result.message));
        }
    }

    private static final class RefreshModelsDoneTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final AlertDialog dialog;
        private final String message;

        RefreshModelsDoneTask(MainActivity a, AlertDialog dialog, String message) {
            this.ref = new WeakReference<>(a);
            this.dialog = dialog;
            this.message = message;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            if (dialog != null) dialog.dismiss();
            a.refreshAll();
            Toast.makeText(a, message, Toast.LENGTH_SHORT).show();
        }
    }

    // -----------------------------------------------------------------------
    // 直接登录：后台任务
    // -----------------------------------------------------------------------

    /** 发起直接登录（建二维码 / 拼授权页），完成后弹进度框。 */
    private static final class DirectLoginStarter implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String loginType;

        DirectLoginStarter(MainActivity a, String loginType) {
            this.ref = new WeakReference<>(a);
            this.loginType = loginType;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            try {
                ChannelLogin.LoginSession session = ChannelLogin.begin(loginType);
                a.ui.post(new ShowDirectLoginTask(a, loginType, session));
            } catch (Exception e) {
                a.ui.post(new ShowToastTask(a, "无法发起登录：" + e.getMessage(), true));
            }
        }
    }

    private static final class ShowDirectLoginTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final String loginType;
        private final ChannelLogin.LoginSession session;

        ShowDirectLoginTask(MainActivity a, String loginType, ChannelLogin.LoginSession session) {
            this.ref = new WeakReference<>(a);
            this.loginType = loginType;
            this.session = session;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a != null) a.showDirectLoginDialog(loginType, session);
        }
    }

    /** 轮询直到登录成功 / 失败 / 超时。 */
    private static final class DirectPollTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final ChannelLogin.LoginSession session;
        private final String code;
        private final TextView stateView;
        private final AlertDialog dialog;

        DirectPollTask(MainActivity a, ChannelLogin.LoginSession session, String code,
                       TextView stateView, AlertDialog dialog) {
            this.ref = new WeakReference<>(a);
            this.session = session;
            this.code = code;
            this.stateView = stateView;
            this.dialog = dialog;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            long deadline = System.currentTimeMillis() + 5 * 60 * 1000L;
            if (session.expiresAt > 0 && session.expiresAt < deadline) deadline = session.expiresAt;
            long interval = Math.max(1000L, session.pollIntervalMs);
            int tick = 0;

            while (System.currentTimeMillis() < deadline) {
                try {
                    ChannelLogin.PollResult result = ChannelLogin.poll(session, code);
                    tick += 1;
                    if (result.channel != null) {
                        saveAndFinish(a, result.channel, dialog);
                        return;
                    }
                    if (result.terminal) {
                        a.ui.post(new PollProgressTask(stateView, tick, result.message));
                        return;
                    }
                    a.ui.post(new PollProgressTask(stateView, tick, result.message));
                } catch (Exception e) {
                    a.ui.post(new PollProgressTask(stateView, tick, e.getMessage()));
                }
                try {
                    Thread.sleep(interval);
                } catch (InterruptedException ie) {
                    return;
                }
            }
            a.ui.post(new PollProgressTask(stateView, tick, "已超时，可关掉重试"));
        }
    }

    /** ZCode：手动提交一次 code（不循环，避免把无效 code 反复送给上游）。 */
    private static final class DirectPollOnceTask implements Runnable {
        private final WeakReference<MainActivity> ref;
        private final ChannelLogin.LoginSession session;
        private final String code;
        private final TextView stateView;
        private final AlertDialog dialog;

        DirectPollOnceTask(MainActivity a, ChannelLogin.LoginSession session, String code,
                           TextView stateView, AlertDialog dialog) {
            this.ref = new WeakReference<>(a);
            this.session = session;
            this.code = code;
            this.stateView = stateView;
            this.dialog = dialog;
        }

        @Override
        public void run() {
            MainActivity a = ref.get();
            if (a == null) return;
            try {
                ChannelLogin.PollResult result = ChannelLogin.poll(session, code);
                if (result.channel != null) {
                    saveAndFinish(a, result.channel, dialog);
                    return;
                }
                a.ui.post(new PollProgressTask(stateView, 1, result.message));
            } catch (Exception e) {
                a.ui.post(new PollProgressTask(stateView, 1, "失败：" + e.getMessage()));
            }
        }
    }

    /** 登录成功后落库并刷新界面。 */
    private static void saveAndFinish(MainActivity a, Channel channel, AlertDialog dialog) {
        a.config.upsertChannel(channel);
        a.ui.post(new LoginSuccessTask(a, dialog, channel));
    }

    // -----------------------------------------------------------------------
    // 小工具
    // -----------------------------------------------------------------------

    private static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String part : s.split("[,\\n]")) {
            String v = part.trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
