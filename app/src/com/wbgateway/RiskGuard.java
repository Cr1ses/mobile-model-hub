package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * 反封号（风控保护）引擎：**所有渠道共用同一套「像人一样」的请求节奏**。
 *
 * <h3>为什么需要它</h3>
 *
 * 这些上游（WorkBuddy / Qoder / ZCode / Raccoon / CodeArts）都是**订阅制**，
 * 官方客户端一次只发一个请求、失败也不会立刻重试。而网关面对的是
 * Cherry Studio / ChatBox 这类客户端：它们会并发开多个会话、失败后自动重试、
 * 甚至把「重试」写成循环。同一个令牌在几秒内被打十几次，上游看到的就是
 * 「异常活动」——轻则 429，重则风控封号（ZCode 的 `3012 unusual activity`
 * 就是这个）。**账号被封不是请求格式错了，而是节奏不像人。**
 *
 * <p>所以这里做的不是「加速」，而是**主动减速 + 自动闭嘴**：
 * <ol>
 *   <li><b>节奏</b>：同一渠道相邻两次请求至少间隔 {@code gapMs}，并带随机抖动
 *       （固定间隔本身也是一种指纹）；</li>
 *   <li><b>并发</b>：每个账号同时最多 N 条请求，超出的排队，排太久就明确拒绝
 *       （让客户端退避，而不是无限堆请求）；</li>
 *   <li><b>冷却</b>：识别到风控/限流后按 1×→3×→9×… 指数冷却，冷却期间直接
 *       返回 429 + {@code Retry-After}，**一个字节都不往上游发**；</li>
 *   <li><b>每日上限</b>：防止客户端死循环把账号额度/风控额度烧光；</li>
 *   <li><b>多 Key 轮换</b>：代理型渠道（填 API Key 的）遇到单 Key 限流时换
 *       下一个 Key，而不是对着同一个 Key 硬撞。</li>
 * </ol>
 *
 * <h3>为什么状态要落盘</h3>
 *
 * 冷却必须跨重启有效。否则「被 3012 拦下 → 用户重启 App → 立刻再试」等于
 * 把冷却清零，反复几次就把「短期风控」撞成「账号封禁」。所以冷却、计数、
 * Key 下标都存在 SharedPreferences 里（见 {@link Config}）。
 *
 * <h3>为什么是单例</h3>
 *
 * 网关线程、签到线程、积分线程打的是**同一个账号**，必须共享同一份节奏与冷却。
 * 各自持有一份状态的话，签到刚被风控、聊天还在照发，等于没保护。
 */
public final class RiskGuard {

    // -----------------------------------------------------------------------
    // 档位
    // -----------------------------------------------------------------------

    /** 不做任何保护（只保留风险识别与展示）。 */
    public static final String MODE_OFF = "off";
    /** 默认：够用又不扰民。 */
    public static final String MODE_BALANCED = "balanced";
    /** 保守：间隔翻倍、并发降到 1、每日上限收紧。 */
    public static final String MODE_CONSERVATIVE = "conservative";
    /** 仅作为**单渠道**档位出现：比默认更宽松（适合自有 API Key）。 */
    public static final String LEVEL_RELAXED = "relaxed";

    /** 单渠道：跟随全局档位。 */
    public static final String LEVEL_INHERIT = "";
    /** 单渠道：完全关闭保护。 */
    public static final String LEVEL_OFF = "off";

    // -----------------------------------------------------------------------
    // 风险分类
    // -----------------------------------------------------------------------

    /** 不是风险（网络错误、配置错误、普通 4xx）。 */
    public static final int KIND_NONE = 0;
    /** 限流：429 / too many requests。 */
    public static final int KIND_RATE_LIMIT = 1;
    /** 风控：3012 unusual activity / 异常活动 / 设备异常。 */
    public static final int KIND_RISK = 2;
    /** 凭据问题：401/403（重登才有用，不该冷却）。 */
    public static final int KIND_AUTH = 3;
    /** 上游 5xx：短暂退避即可。 */
    public static final int KIND_SERVER = 4;
    /** 客户端身份/配置类拒绝（11128 / 11101）：改配置才有用。 */
    public static final int KIND_CONFIG = 5;

    /** 一次准入判定的结果。 */
    public static final class Decision {
        /** 是否放行。false 时调用方应直接回 429，不要发上游。 */
        public final boolean allowed;
        /** 建议客户端等待多久（毫秒）；用于 {@code Retry-After}。 */
        public final long retryAfterMs;
        /** 给用户看的一句话（已包含原因与下一步）。 */
        public final String message;

        private Decision(boolean allowed, long retryAfterMs, String message) {
            this.allowed = allowed;
            this.retryAfterMs = retryAfterMs;
            this.message = message;
        }

        static Decision allow() {
            return new Decision(true, 0, "");
        }

        static Decision deny(long waitMs, String message) {
            return new Decision(false, Math.max(1000, waitMs), message);
        }
    }

    /** 一条风险事件（展示用，最多保留 {@link #MAX_EVENTS} 条）。 */
    public static final class Event {
        public final long at;
        public final String channelId;
        public final int kind;
        public final String text;

        public Event(long at, String channelId, int kind, String text) {
            this.at = at;
            this.channelId = channelId == null ? "" : channelId;
            this.kind = kind;
            this.text = text == null ? "" : text;
        }
    }

    /** 某个渠道当前的风控快照（界面用）。 */
    public static final class Status {
        public String channelId = "";
        /** 生效档位（已合并单渠道覆盖）。 */
        public String mode = MODE_BALANCED;
        public boolean cooling;
        public long cooldownUntil;
        public boolean paused;
        public long pauseUntil;
        public int requestsToday;
        public int dailyCap;
        public int riskToday;
        public int consecutiveRisk;
        public long totalRequests;
        public long lastRiskAt;
        public String lastRiskText = "";
        public int inFlight;
        public int maxConcurrent;
        public long gapMs;
        /**
         * 自适应降速倍数（百分比）：100 = 原速，>100 = 因触发过风控而放慢。
         *
         * <p>与冷却不同，这个值在冷却结束后仍然生效，连续成功后会逐级回落。
         * 否则「刚被 3012 拦过 → 冷却一结束立刻全速」等于没学到教训。
         */
        public int slowPct = 100;

        /** 冷却 / 暂停还剩多久（毫秒，已为负时归零）。 */
        public long remainingMs() {
            long until = Math.max(paused ? pauseUntil : 0, cooling ? cooldownUntil : 0);
            return Math.max(0, until - System.currentTimeMillis());
        }

        /** 「还有 1 分 20 秒恢复」这类可直接显示的文案。 */
        public String stateText() {
            if (paused && pauseUntil > System.currentTimeMillis()) {
                return "手动暂停 · " + humanWait(remainingMs()) + "后恢复";
            }
            if (cooling && cooldownUntil > System.currentTimeMillis()) {
                return "风控冷却 · " + humanWait(remainingMs()) + "后恢复";
            }
            if (slowPct > 100) return "已恢复 · " + slowFactor(slowPct);
            if (consecutiveRisk > 0) return "曾触发风控 · 已恢复";
            return "正常";
        }
    }

    /** 全局配置（持久化为一段 JSON；只有几个开关，读取时缓存）。 */
    public static final class Config {
        /** off / balanced / conservative。 */
        public String mode = MODE_BALANCED;
        /** 代理型渠道是否在单个 Key 被限流时自动换 Key。 */
        public boolean rotateKeys = true;

        public Config copy() {
            Config c = new Config();
            c.mode = mode;
            c.rotateKeys = rotateKeys;
            return c;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("mode", normalizeMode(mode));
                o.put("rotateKeys", rotateKeys);
            } catch (Exception ignored) {
            }
            return o;
        }

        public static Config fromJson(JSONObject o) {
            Config c = new Config();
            if (o == null) return c;
            c.mode = normalizeMode(o.optString("mode", MODE_BALANCED));
            c.rotateKeys = o.optBoolean("rotateKeys", true);
            return c;
        }
    }

    /** 解析后的单渠道策略（纯数据，便于离线验证）。 */
    public static final class Policy {
        public String mode = MODE_BALANCED;
        /** 是否启用节奏/并发/冷却/上限。 */
        public boolean enabled = true;
        /** 相邻两次请求的最小间隔（毫秒，抖动前）。 */
        public long gapMs = 0;
        /** 间隔抖动百分比（20 = ±20%）。 */
        public int jitterPct = 0;
        /** 每渠道并发上限。 */
        public int maxConcurrent = 4;
        /** 等并发槽的最长时间，超时直接拒绝。 */
        public long queueWaitMs = 60_000;
        /** 等节奏排队的上限，超过就告诉客户端稍后再试。 */
        public long maxPaceWaitMs = 20_000;
        /** 每日请求上限（0 = 不限）。 */
        public int dailyCap = 0;
        /** 首次风控冷却时长。 */
        public long cooldownBaseMs = 45_000;
        /** 冷却上限。 */
        public long cooldownCapMs = 30 * 60_000;
        /** 后台请求（签到/积分/诊断）之间的最小间隔。 */
        public long backgroundGapMs = 1_000;
        /** 代理型渠道是否轮换 Key。 */
        public boolean rotateKeys = true;
    }

    // -----------------------------------------------------------------------
    // 内部状态
    // -----------------------------------------------------------------------

    /** 单渠道的运行时状态（落盘）。 */
    static final class State {
        long pauseUntil;
        long cooldownUntil;
        int consecutiveRisk;
        long lastRiskAt;
        String lastRiskText = "";
        int requestsToday;
        int riskToday;
        long totalRequests;
        int day;
        int keyIndex;
        long lastBackgroundAt;
        long nextAllowedAt;
        int inFlight;
        /** 自适应降速百分比：100 = 原速，触发风控后上升，成功请求逐级回落。 */
        int slowPct = 100;
    }

    private static final int MAX_EVENTS = 40;
    /** 计数类状态的落盘节流：每 5 秒最多写一次，避免每个请求都走磁盘。 */
    private static final long SAVE_THROTTLE_MS = 5_000;

    private final Gateway.Store store;
    private final Object lock = new Object();
    private final Random random = new Random();

    private final Map<String, State> states = new LinkedHashMap<>();
    private final List<Event> events = new ArrayList<>();
    /** 代理渠道各 Key 的冷却截止时间（内存态；重启后从头算，不影响正确性）。 */
    private final Map<String, long[]> keyCooldowns = new LinkedHashMap<>();

    private Config cachedConfig;
    private String cachedConfigRaw;
    private boolean loaded;
    private long lastSaveAt;
    private volatile String lastReject = "";

    /**
     * 进程级单例。
     *
     * <p>`volatile`：`sharedOrNull()` 是**无锁读**，被界面十几个地方与
     * 签到 / 积分 / 刷新模型调用。非 volatile 时严格说是「不安全发布」
     * （`loaded` / `cachedConfig` 都非 final），实践中风险很低，
     * 但一个关键字就能消除。
     */
    private static volatile RiskGuard shared;

    public RiskGuard(Gateway.Store store) {
        this.store = store;
    }

    /**
     * 应用级单例：网关、签到、积分、界面共享同一份节奏与冷却。
     *
     * <p>为什么后到的调用要**替换 store**：`GatewayService` 与 `MainActivity`
     * 各建了一个 {@link Config}，底层是同一份 SharedPreferences。
     * 如果因为「不是同一个对象」就新建一个 guard，两边会各自持有一份内存状态，
     * 互相覆盖对方的冷却 —— 保护等于失效。这里始终只保留一个实例。
     */
    public static synchronized RiskGuard shared(Gateway.Store store) {
        if (shared == null) {
            shared = new RiskGuard(store);
        }
        // 第一个 store 会一直保留。它底层是应用级 SharedPreferences
        // （Config 用 getApplicationContext），Activity 销毁也不会失效；
        // 而换 store 会把已加载的冷却状态丢掉，那正是保护最不能丢的东西。
        return shared;
    }

    /** 供后台线程使用；尚未初始化时返回 null（此时不做节奏控制）。 */
    public static RiskGuard sharedOrNull() {
        return shared;
    }

    // -----------------------------------------------------------------------
    // 配置
    // -----------------------------------------------------------------------

    /** 读取全局配置（存储里的 JSON 变化时才重新解析）。 */
    public Config config() {
        String raw = store.riskConfigJson();
        if (raw == null) raw = "";
        synchronized (lock) {
            if (cachedConfig != null && raw.equals(cachedConfigRaw)) return cachedConfig;
            cachedConfig = parseConfig(raw);
            cachedConfigRaw = raw;
            return cachedConfig;
        }
    }

    private static Config parseConfig(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new Config();
        try {
            return Config.fromJson(new JSONObject(raw));
        } catch (Exception e) {
            // 存储损坏时退回默认值而不是崩溃：保护策略宁可按默认来
            return new Config();
        }
    }

    /** 保存全局配置（界面切换档位时调用）。 */
    public void saveConfig(Config cfg) {
        if (cfg == null) return;
        cfg.mode = normalizeMode(cfg.mode);
        String raw = cfg.toJson().toString();
        store.saveRiskConfigJson(raw);
        synchronized (lock) {
            cachedConfig = cfg.copy();
            cachedConfigRaw = raw;
        }
    }

    static String normalizeMode(String raw) {
        if (raw == null) return MODE_BALANCED;
        String m = raw.trim().toLowerCase(Locale.US);
        if (MODE_OFF.equals(m) || MODE_BALANCED.equals(m) || MODE_CONSERVATIVE.equals(m)
                || LEVEL_RELAXED.equals(m)) {
            return m;
        }
        return MODE_BALANCED;
    }

    // -----------------------------------------------------------------------
    // 策略
    // -----------------------------------------------------------------------

    /**
     * 计算某个渠道**此刻生效**的策略。
     *
     * <p>渠道可以单独覆盖档位（`Channel.guardLevel`）：比如自有 API Key 的代理
     * 渠道不必跟着订阅号一起保守，反过来某个已经被风控过的订阅号也可以单独
     * 调成保守。每日上限同理（`Channel.guardDailyCap`）。
     *
     * <p>⚠ 这里**只读一次**配置：{@code config()} 每次都会去 store 取一段
     * JSON 字符串再比较（缓存命中也仍然是一次 SharedPreferences 读 + 字符串
     * 比较）。而本方法在每条请求上被调用 1~2 次，旧写法在同一个方法里调了三次。
     */
    public Policy policyFor(Channel channel) {
        Config cfg = config();
        Policy p = policyFor(cfg, channel);
        p.rotateKeys = cfg.rotateKeys;
        return p;
    }

    /** 纯函数版本：给定配置与渠道，算出策略（离线验证直接调它）。 */
    public static Policy policyFor(Config cfg, Channel channel) {
        Policy p = new Policy();
        String mode = cfg == null ? MODE_BALANCED : normalizeMode(cfg.mode);
        if (channel != null && channel.guardLevel != null) {
            String level = channel.guardLevel.trim().toLowerCase(Locale.US);
            if (LEVEL_OFF.equals(level)) mode = MODE_OFF;
            else if (LEVEL_RELAXED.equals(level)) mode = LEVEL_RELAXED;
            else if (MODE_CONSERVATIVE.equals(level)) mode = MODE_CONSERVATIVE;
        }
        p.mode = mode;
        p.enabled = !MODE_OFF.equals(mode);
        if (!p.enabled) {
            p.gapMs = 0;
            p.maxConcurrent = Integer.MAX_VALUE;
            p.dailyCap = 0;
            p.backgroundGapMs = 0;
            return p;
        }

        boolean login = channel != null && Channel.KIND_LOGIN.equals(channel.kind);
        String type = channel == null ? "" : String.valueOf(channel.loginType);
        int daily;
        if (login) {
            if (LoginProviders.ZCODE.equals(type)) {
                // ZCode 对「设备 + 频率」最敏感（3012），默认就压得更紧
                p.gapMs = 3_200;
                p.jitterPct = 30;
                p.maxConcurrent = 2;
                daily = 260;
                p.backgroundGapMs = 1_600;
            } else if (LoginProviders.isWorkbuddy(type)) {
                p.gapMs = 2_600;
                p.jitterPct = 25;
                p.maxConcurrent = 2;
                daily = 320;
                p.backgroundGapMs = 1_300;
            } else if (LoginProviders.isQoderFamily(type)) {
                p.gapMs = 2_200;
                p.jitterPct = 30;
                p.maxConcurrent = 2;
                daily = 400;
                p.backgroundGapMs = 1_100;
            } else if (LoginProviders.RACCOON.equals(type)) {
                p.gapMs = 2_000;
                p.jitterPct = 30;
                p.maxConcurrent = 2;
                daily = 300;
                p.backgroundGapMs = 1_000;
            } else if (LoginProviders.CODEARTS.equals(type)) {
                // 华为云网关：官方限制是「每账号 3 个并发会话」，并发给到 3 就够了
                p.gapMs = 1_200;
                p.jitterPct = 25;
                p.maxConcurrent = 3;
                daily = 600;
                p.backgroundGapMs = 800;
            } else if (LoginProviders.MINIMAX.equals(type)) {
                // MiniMax Code：OAuth 令牌 + 账号级积分，风控强度介于 ZCode 与
                // Raccoon 之间（没观察到设备指纹类硬拦截，但有 402 额度与 429 限流）。
                // 间隔给到 2.2 秒：它的推理端点首字节较慢，压太紧只会挤在排队里。
                p.gapMs = 2_200;
                p.jitterPct = 30;
                p.maxConcurrent = 2;
                daily = 350;
                p.backgroundGapMs = 1_100;
            } else {
                p.gapMs = 2_000;
                p.jitterPct = 30;
                p.maxConcurrent = 2;
                daily = 300;
                p.backgroundGapMs = 1_000;
            }
        } else {
            // 代理型：自有 API Key，节奏由服务商配额决定。
            // 默认**不做间隔限制**（否则会拖慢正常使用），只保留并发上限 +
            // 429 冷却 +（多 Key 时）轮换。
            p.gapMs = 0;
            p.jitterPct = 0;
            p.maxConcurrent = 4;
            daily = 2_000;
            p.backgroundGapMs = 0;
        }

        if (MODE_CONSERVATIVE.equals(mode)) {
            p.gapMs = p.gapMs <= 0 ? 0 : p.gapMs * 2;
            p.jitterPct = Math.max(p.jitterPct, 30);
            p.maxConcurrent = 1;
            daily = (int) Math.max(50, daily * 0.6);
            p.backgroundGapMs = p.backgroundGapMs * 2;
            p.cooldownBaseMs = 90_000;
            p.cooldownCapMs = 60 * 60_000;
        } else if (LEVEL_RELAXED.equals(mode)) {
            p.gapMs = p.gapMs / 2;
            p.maxConcurrent = p.maxConcurrent + 1;
            daily = daily * 2;
            p.backgroundGapMs = p.backgroundGapMs / 2;
            p.cooldownBaseMs = 30_000;
            p.cooldownCapMs = 10 * 60_000;
        }

        // 单渠道自定义每日上限：0 = 按档位；-1 = 不限；>0 = 自定义
        if (channel != null) {
            if (channel.guardDailyCap < 0) daily = 0;
            else if (channel.guardDailyCap > 0) daily = channel.guardDailyCap;
        }
        p.dailyCap = daily;
        p.rotateKeys = cfg == null || cfg.rotateKeys;
        return p;
    }

    /**
     * 连续风控时的冷却时长：base × 3^(n-1)，封顶 cap。
     *
     * <p>为什么是 3 倍：1 分钟 → 3 分钟 → 9 分钟 → 27 分钟，几轮就拉到半小时。
     * 被风控后**立刻重试**是最糟的做法（az 上游会把「反复撞」当成攻击信号），
     * 所以每次重犯都显著加长，逼客户端真正退避。
     */
    public static long cooldownFor(int consecutive, Policy p) {
        if (p == null) return 60_000;
        long base = Math.max(5_000, p.cooldownBaseMs);
        long cap = Math.max(base, p.cooldownCapMs);
        long ms = base;
        int n = Math.max(1, consecutive);
        for (int i = 1; i < n && ms < cap; i += 1) {
            ms = ms * 3;
            if (ms > cap) ms = cap;
        }
        return Math.min(cap, ms);
    }

    // -----------------------------------------------------------------------
    // 准入
    // -----------------------------------------------------------------------

    /**
     * 聊天请求准入：必要时**阻塞排队**，不满足条件时返回拒绝。
     *
     * <p>调用方必须是后台线程（网关的 worker 线程）。放行后**必须**在
     * finally 里调用 {@link #exit(Channel)}，否则并发计数会泄漏，最终所有请求
     * 都以为渠道满了。
     */
    public Decision enter(Channel channel) {
        if (channel == null) return Decision.allow();
        Policy p = policyFor(channel);
        if (!p.enabled) return Decision.allow();
        State s = state(channel.id);
        long now = now();

        synchronized (lock) {
            rollDay(s);
            if (s.pauseUntil > now) {
                long wait = s.pauseUntil - now;
                lastReject = "渠道 " + channel.id + " 手动暂停中，" + humanWait(wait) + "后恢复";
                return Decision.deny(wait, lastReject);
            }
            if (s.cooldownUntil > now) {
                long wait = s.cooldownUntil - now;
                String reason = s.lastRiskText.isEmpty() ? "上游风控冷却" : s.lastRiskText;
                lastReject = "渠道 " + channel.id + " 正在冷却（" + reason + "），"
                        + humanWait(wait) + "后自动恢复。冷却期间不向上游发任何请求。";
                return Decision.deny(wait, lastReject);
            }
            if (p.dailyCap > 0 && s.requestsToday >= p.dailyCap) {
                long wait = untilNextMidnight();
                lastReject = "渠道 " + channel.id + " 已达今日请求上限（" + p.dailyCap
                        + " 次），明天 0 点自动重置。想继续用可在「防护」页调高该渠道上限。";
                return Decision.deny(wait, lastReject);
            }
        }

        if (!acquireSlot(s, p)) {
            long wait = Math.max(2_000, p.gapMs * 2);
            lastReject = "渠道 " + channel.id + " 的并发已满（上限 " + p.maxConcurrent
                    + " 条），请稍后再试。";
            return Decision.deny(wait, lastReject);
        }

        long wait = reservePacing(s, p);
        if (wait > p.maxPaceWaitMs) {
            releaseSlot(s);
            lastReject = "渠道 " + channel.id + " 的请求节奏已排满（还有 "
                    + humanWait(wait) + " 才轮到），请稍后再试。";
            return Decision.deny(wait, lastReject);
        }
        if (wait > 0) sleep(wait);

        synchronized (lock) {
            s.requestsToday += 1;
            s.totalRequests += 1;
            persist(false);
        }
        return Decision.allow();
    }

    /** 结束一次请求（必须与 {@link #enter(Channel)} 成对调用）。 */
    public void exit(Channel channel) {
        if (channel == null) return;
        releaseSlot(state(channel.id));
    }

    /**
     * 后台请求准入（签到 / 积分 / 诊断）。
     *
     * <p>与聊天共享**冷却**，但用独立的间隔：签到把聊天节奏拖慢会让用户
     * 觉得「网关变卡了」，可两者打的是同一个账号，冷却必须共享 —— 否则
     * 聊天刚被 3012 拦下，自动签到又去撞一次，风控直接升级。
     *
     * @return 不允许时直接返回原因，调用方应跳过这次网络请求
     */
    public Decision background(Channel channel) {
        if (channel == null) return Decision.allow();
        Policy p = policyFor(channel);
        if (!p.enabled) return Decision.allow();
        State s = state(channel.id);
        long now = now();
        long wait;
        synchronized (lock) {
            rollDay(s);
            if (s.cooldownUntil > now + 1_000) {
                long remain = s.cooldownUntil - now;
                return Decision.deny(remain, "渠道 " + channel.id + " 正在风控冷却（还有 "
                        + humanWait(remain) + "），本次跳过，避免加重风控。");
            }
            if (s.pauseUntil > now) {
                long remain = s.pauseUntil - now;
                return Decision.deny(remain, "渠道 " + channel.id + " 已手动暂停（还有 "
                        + humanWait(remain) + "），本次跳过。");
            }
            long earliest = s.lastBackgroundAt + p.backgroundGapMs;
            wait = Math.max(0, earliest - now);
            if (wait > p.maxPaceWaitMs + p.backgroundGapMs) {
                return Decision.deny(wait, "渠道 " + channel.id + " 的后台请求排满了，稍后再试。");
            }
            s.lastBackgroundAt = now + wait;
        }
        if (wait > 0) sleep(wait);
        // 后台请求**不计入**每日请求上限：那个上限是给「聊天请求」设的闸门，
        // 用来挡住客户端的重试循环。把签到/查额度也算进去，会让用户明明没聊
        // 几次就看到「已达今日上限」，而真正的原因是后台任务。
        return Decision.allow();
    }

    private void releaseSlot(State s) {
        synchronized (lock) {
            if (s.inFlight > 0) s.inFlight -= 1;
            lock.notifyAll();
        }
    }

    private boolean acquireSlot(State s, Policy p) {
        long now = now();
        long deadline = now + Math.max(0, p.queueWaitMs);
        synchronized (lock) {
            while (s.inFlight >= p.maxConcurrent) {
                long remain = deadline - now();
                if (remain <= 0) return false;
                try {
                    lock.wait(Math.min(remain, 500));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            s.inFlight += 1;
            return true;
        }
    }

    /**
     * 预约一个「发送时刻」，返回需要等待的毫秒数。
     *
     * <p>做法是维护 `nextAllowedAt`：每次请求把发送时刻推到 `start + gap`。
     * 空闲时 start=now（立刻发），连续请求自然被摊成一条间隔线。
     * 间隔再乘一个 ±jitter 的随机系数 —— 完全等距的请求本身就是机器特征。
     */
    private long reservePacing(State s, Policy p) {
        if (p.gapMs <= 0) return 0;
        long now = now();
        synchronized (lock) {
            long start = Math.max(now, s.nextAllowedAt);
            long gap = p.gapMs;
            // 自适应降速：被风控过一次的渠道先慢下来，连续成功后再逐步回到原速。
            // 冷却是「停」，这里是「恢复后不要立刻全速」，两者互补。
            if (s.slowPct > 100) gap = gap * Math.min(300, s.slowPct) / 100;
            if (p.jitterPct > 0) {
                int span = Math.max(1, p.jitterPct);
                int delta = random.nextInt(span * 2 + 1) - span;
                gap = gap * (100 + delta) / 100;
            }
            s.nextAllowedAt = start + Math.max(1, gap);
            return Math.max(0, start - now);
        }
    }

    // -----------------------------------------------------------------------
    // 上游结果
    // -----------------------------------------------------------------------

    /**
     * 记录一次上游结果。
     *
     * @param retryAfter 上游的 `Retry-After` 头（可为 null）
     * @return 若产生风险事件则返回它（供调用方写日志），否则 null
     */
    public Event onUpstream(Channel channel, int status, String body, String retryAfter) {
        if (channel == null) return null;
        int kind = classify(status, body);
        if (kind == KIND_NONE) {
            // 成功与否由调用方显式调用 onSuccess：这里如果根据 200 自动判定，
            // 「HTTP 200 但体内是错误」的伪成功会被当成成功，把连续风控计数抹掉。
            return null;
        }
        Policy p = policyFor(channel);
        State s = state(channel.id);
        long now = now();
        synchronized (lock) {
            rollDay(s);
            if (kind == KIND_AUTH) {
                // 凭据问题：冷却没有意义（用户重登后应立刻可用），只记录
                s.lastRiskAt = now;
                s.lastRiskText = "凭据无效或过期";
                persist(false);
                return null;
            }
            if (kind == KIND_CONFIG) {
                // 客户端身份/参数类拒绝：改配置才有用，不冷却
                s.lastRiskAt = now;
                s.lastRiskText = "客户端身份校验未通过";
                persist(false);
                return null;
            }
            if (kind == KIND_SERVER) {
                // 上游 5xx：短退避，不计入风控次数（不是我们的节奏问题）
                long pause = Math.max(2_000, p.gapMs * 2);
                s.nextAllowedAt = Math.max(s.nextAllowedAt, now + pause);
                persist(false);
                return null;
            }

            // —— 风控 / 限流 ——
            if (!p.enabled) {
                // 用户关掉了保护，仍然记录事件（界面要能看到），但不冷却
                Event ev = new Event(now, channel.id, kind,
                        describeKind(kind, status, body) + "（保护已关闭，未冷却）");
                addEventLocked(ev);
                persist(true);
                return ev;
            }

            // 代理渠道：先尝试换 Key，而不是整体冷却
            if (channel.kind != null && Channel.KIND_PROXY.equals(channel.kind)
                    && p.rotateKeys && channel.apiKeys != null && channel.apiKeys.size() > 1) {
                long keyWait = parseRetryAfter(retryAfter);
                if (keyWait <= 0) keyWait = 60_000;
                int current = normalizeKeyIndex(s.keyIndex, channel.apiKeys.size());
                keyCooldowns.put(channel.id, markKeyCooling(channel, current, now + keyWait));
                int next = nextUsableKey(channel, s, now);
                if (next >= 0 && next != current) {
                    s.keyIndex = next;
                    Event ev = new Event(now, channel.id, kind,
                            describeKind(kind, status, body) + "，已切换到第 " + (next + 1) + " 个 API Key");
                    addEventLocked(ev);
                    persist(true);
                    return ev;
                }
                // 所有 Key 都在冷却：整体冷却到最早可用的那个
                long earliest = earliestKeyReady(channel, s, now);
                long wait = Math.max(5_000, earliest - now);
                s.cooldownUntil = Math.max(s.cooldownUntil, now + Math.min(wait, p.cooldownCapMs));
                s.lastRiskAt = now;
                s.lastRiskText = "所有 API Key 都触发了限流";
                Event ev = new Event(now, channel.id, kind,
                        "所有 API Key 均被限流，" + humanWait(wait) + "后重试");
                addEventLocked(ev);
                persist(true);
                return ev;
            }

            s.consecutiveRisk += 1;
            s.riskToday += 1;
            // 每触发一次风控/限流，就把该渠道的长期节奏放慢一档（上限 2.5×）。
            // 这个倍数不会随冷却结束而清零 —— 否则「冷却一结束就全速」等于
            // 把刚才撞过的墙再撞一遍。
            s.slowPct = Math.min(250, Math.max(100, s.slowPct) + 25);
            long cool = cooldownFor(s.consecutiveRisk, p);
            long retry = parseRetryAfter(retryAfter);
            if (retry > 0) cool = Math.max(cool, Math.min(retry, p.cooldownCapMs));
            // 冷却也加一点抖动：多设备同时恢复时不要形成新的同步脉冲
            cool = jitter(cool, 10);
            s.cooldownUntil = Math.max(s.cooldownUntil, now + cool);
            s.lastRiskAt = now;
            String why = describeKind(kind, status, body);
            s.lastRiskText = why;
            Event ev = new Event(now, channel.id, kind,
                    why + " → 冷却 " + humanWait(cool) + "（连续第 " + s.consecutiveRisk + " 次）"
                            + (s.slowPct > 100 ? "，此后" + slowFactor(s.slowPct) : ""));
            addEventLocked(ev);
            persist(true);
            return ev;
        }
    }

    /** 请求成功：连续风控计数缓慢衰减（不是直接清零，避免「撞一次成功就又放开」）。 */
    public void onSuccess(Channel channel) {
        if (channel == null) return;
        State s = state(channel.id);
        synchronized (lock) {
            if (s.consecutiveRisk > 0) s.consecutiveRisk -= 1;
            // ⚠ 不清冷却：另一条并发请求可能刚触发风控，把冷却清掉等于没保护。
            // 冷却到期由时间自然解除（status() 只比较时间）。
            if (s.cooldownUntil <= now()) {
                s.cooldownUntil = 0;
                s.lastRiskText = "";
            }
            persist(false);
        }
    }

    /** 只按响应体识别风险（用于 SSE 里 200 但 event:error 的情况）。 */
    public Event onFailureText(Channel channel, String text) {
        return onUpstream(channel, 200, text, null);
    }

    /**
     * 把一次「非聊天路径」的失败结果反馈给风控引擎。
     *
     * <h3>为什么需要它</h3>
     *
     * 签到 / 查额度 / 刷模型 / token 续期这些路径打的是**同一个账号**，
     * 但它们的错误在各自模块里已经被包装成一句人话（如
     * 「额度查询失败：HTTP 429：…」「凭据无效或已过期（HTTP 401）」），
     * 原始状态码散落在消息文本里。如果只有聊天路径会回报风控，
     * 那么签到撞了 3012 之后聊天还在全速发 —— 等于没保护。
     *
     * <p>这里从消息里尽力还原状态码（{@link #statusFromMessage}），
     * 还原不出就按「200 + 文本关键词」交给 {@link #classify} 判定；
     * 判成 {@link #KIND_NONE} 的（网络不可达、尚未登录这类本地原因）自然 no-op，
     * 所以调用方**不需要先判断该不该报**。
     *
     * @return 若产生风险事件则返回它（供调用方写日志），否则 null
     */
    public Event markFailure(Channel channel, String message) {
        if (channel == null || message == null || message.isEmpty()) return null;
        return onUpstream(channel, statusFromMessage(message), message, null);
    }

    /**
     * 从人话错误消息里还原 HTTP 状态码。
     *
     * <p>匹配的都是项目内既有的消息模板：「HTTP 429：…」（ZcodePlan.requireOk）、
     * 「凭据无效或已过期（HTTP 401）」、「HTTP/1.1 429 …」这类。还原不出返回 0，
     * {@link #classify} 对 0 + 无关键词的文本会判 {@link #KIND_NONE}。
     */
    public static int statusFromMessage(String message) {
        if (message == null) return 0;
        java.util.regex.Matcher m = HTTP_STATUS_IN_MESSAGE.matcher(message);
        if (!m.find()) return 0;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 「HTTP 429」「（HTTP 401）」「HTTP/1.1 503」这类消息片段里的状态码。 */
    private static final java.util.regex.Pattern HTTP_STATUS_IN_MESSAGE =
            java.util.regex.Pattern.compile("(?i)\\bhttps?(?:\\s*/\\s*1\\.1)?\\s+([45]\\d{2})\\b");

    // -----------------------------------------------------------------------
    // 手动暂停 / 恢复
    // -----------------------------------------------------------------------

    /** 手动暂停一个渠道（保护性暂停，用户可随时恢复）。 */
    public void pause(Channel channel, long ms, String reason) {
        if (channel == null || ms <= 0) return;
        State s = state(channel.id);
        synchronized (lock) {
            s.pauseUntil = Math.max(s.pauseUntil, now() + ms);
            s.lastRiskText = reason == null || reason.isEmpty() ? "手动暂停" : reason;
            Event ev = new Event(now(), channel.id, KIND_NONE,
                    "手动暂停 " + humanWait(ms) + "（" + s.lastRiskText + "）");
            addEventLocked(ev);
            persist(true);
        }
    }

    /** 恢复一个渠道：清掉手动暂停与冷却（用户明确要求继续用）。 */
    public void resume(Channel channel) {
        if (channel == null) return;
        State s = state(channel.id);
        synchronized (lock) {
            s.pauseUntil = 0;
            s.cooldownUntil = 0;
            s.consecutiveRisk = 0;
            s.lastRiskText = "";
            s.nextAllowedAt = 0;
            Event ev = new Event(now(), channel.id, KIND_NONE, "已手动恢复");
            addEventLocked(ev);
            persist(true);
        }
    }

    // -----------------------------------------------------------------------
    // 状态快照（界面用）
    // -----------------------------------------------------------------------

    public Status status(Channel channel) {
        Status st = new Status();
        if (channel == null) return st;
        st.channelId = channel.id;
        Policy p = policyFor(channel);
        st.mode = p.mode;
        st.maxConcurrent = p.maxConcurrent == Integer.MAX_VALUE ? 99 : p.maxConcurrent;
        st.gapMs = p.gapMs;
        st.dailyCap = p.dailyCap;
        State s = state(channel.id);
        long now = now();
        synchronized (lock) {
            rollDay(s);
            st.cooling = s.cooldownUntil > now;
            st.cooldownUntil = s.cooldownUntil;
            st.paused = s.pauseUntil > now;
            st.pauseUntil = s.pauseUntil;
            st.requestsToday = s.requestsToday;
            st.riskToday = s.riskToday;
            st.consecutiveRisk = s.consecutiveRisk;
            st.totalRequests = s.totalRequests;
            st.lastRiskAt = s.lastRiskAt;
            st.lastRiskText = s.lastRiskText;
            st.inFlight = s.inFlight;
        }
        return st;
    }

    /** 最近风险事件（新的在前）。 */
    public List<Event> recentEvents() {
        synchronized (lock) {
            List<Event> out = new ArrayList<>(events);
            java.util.Collections.reverse(out);
            return out;
        }
    }

    /** 最近一次拒绝的原因（供排查）。 */
    public String lastRejectReason() {
        return lastReject;
    }

    /** 今日全部请求数（所有渠道合计，首页展示用）。 */
    public int totalRequestsToday() {
        int total = 0;
        synchronized (lock) {
            long now = now();
            for (State s : states.values()) {
                rollDay(s);
                total += s.requestsToday;
            }
        }
        return total;
    }

    // -----------------------------------------------------------------------
    // 风险识别（纯函数，离线可验证）
    // -----------------------------------------------------------------------

    /**
     * 把一次上游响应归类。
     *
     * <p>判断顺序很重要：**先看身体里的风控词**，再看状态码。原因是上游经常
     * 用 403/405 同时表达「凭据错误」和「风控拦截」，只看状态码会把风控误判
     * 成「重新登录」，让用户白折腾一轮、还继续往上撞。
     */
    public static int classify(int status, String body) {
        String low = body == null ? "" : body.toLowerCase(Locale.US);
        boolean riskWord = low.contains("unusual activity")
                || low.contains("abnormal")
                || low.contains("suspicious")
                || low.contains("risk control")
                || low.contains("风控")
                || low.contains("异常活动")
                || low.contains("异常行为")
                || low.contains("blocked by risk")
                // 人机验证（ZCode 的 3007 / 403+captcha）也要停：
                // 这类挑战不会因为「再试一次」而消失，继续撞只会升级成风控
                || low.contains("captcha")
                || low.contains("人机验证")
                || low.contains("verification required");
        boolean code3012 = low.contains("3012") && (low.contains("blocked") || riskWord);
        if (riskWord || code3012) return KIND_RISK;

        boolean rateWord = low.contains("rate limit")
                || low.contains("ratelimit")
                || low.contains("too many requests")
                || low.contains("throttl")
                || low.contains("resource_limit")
                || low.contains("resource limit")
                || low.contains("10605")
                // WorkBuddy 的模型限流码 6004（dsh-connect-workbuddy 5.43.0 明确归为
                // soft_rate / 429，不是额度耗尽）：中文正文是「您的使用量已超出频率限制…」。
                || low.contains("6004")
                || low.contains("频率限制")
                || low.contains("请求过于频繁")
                || low.contains("频率过快")
                || low.contains("请求频繁");
        if (status == 429 || rateWord) return KIND_RATE_LIMIT;

        // `11140 request illegal`：固定回 403，两支语义相反，必须分开，且**必须排在
        // configWord 之前** —— 它的文案里就含 "request illegal"，否则会被 11128 那支吞掉。
        //   · 内容策略支 —— 换账号没用，换提示词才有用 → 归 CONFIG（只记录、不冷却）；
        //   · 账号级限制支 —— 换账号有效 → 归 RISK（让这个账号真的进冷却、被轮换掉）。
        // 旧实现没有 11140 分支，于是它掉进下面的 403 → KIND_AUTH：
        // 界面提示「重新登录」，而账号级限制重登是**无效动作**，内容策略支更是被误导。
        if (low.contains("11140")) {
            boolean accountLevel = low.contains("账号")
                    || low.contains("account")
                    || low.contains("restrict")
                    || low.contains("suspend")
                    || low.contains("banned")
                    || low.contains("封")
                    || low.contains("停用")
                    || low.contains("限制");
            return accountLevel ? KIND_RISK : KIND_CONFIG;
        }

        boolean configWord = low.contains("11128")
                || low.contains("11101")
                || low.contains("unapproved channel")
                || low.contains("request illegal");
        if (configWord) return KIND_CONFIG;

        if (status == 401 || status == 403 || status == 405) return KIND_AUTH;
        if (status >= 500) return KIND_SERVER;
        return KIND_NONE;
    }

    /** 风险类事件的中文说明（写日志与界面用）。 */
    public static String describeKind(int kind, int status, String body) {
        String low = body == null ? "" : body.toLowerCase(Locale.US);
        String brief = brief(body, 120);
        if (kind == KIND_RISK) {
            // 已知风控码直接给结论，不要把整段 JSON 糊到界面/日志里：
            // 「{"code":3012,"msg":"request has been blocked due to unusual
            // activity."}」占三行，用户还是不知道发生了什么。
            if (low.contains("3012")) return "上游风控拦截（3012 异常活动）";
            if (low.contains("captcha") || low.contains("人机验证")) return "上游要求人机验证";
            if (low.contains("unusual activity")) return "上游风控拦截（unusual activity）";
            return "上游风控拦截" + (brief.isEmpty() ? "" : "：" + brief);
        }
        if (kind == KIND_RATE_LIMIT) {
            return "上游限流" + (status > 0 ? "（HTTP " + status + "）" : "")
                    + (brief.isEmpty() ? "" : "：" + brief);
        }
        if (kind == KIND_SERVER) return "上游服务异常" + (status > 0 ? "（HTTP " + status + "）" : "");
        if (kind == KIND_AUTH) return "凭据无效或过期" + (status > 0 ? "（HTTP " + status + "）" : "");
        if (kind == KIND_CONFIG) return "客户端身份/参数校验未通过（HTTP " + status + "）";
        return "上游返回 HTTP " + status;
    }

    /** 上游 `Retry-After`：支持秒数与 HTTP 日期两种写法（读不懂就返回 0）。 */
    public static long parseRetryAfter(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        if (s.isEmpty()) return 0;
        try {
            long sec = Long.parseLong(s);
            return sec <= 0 ? 0 : sec * 1000L;
        } catch (NumberFormatException ignored) {
        }
        try {
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
            java.util.Date date = fmt.parse(s);
            if (date == null) return 0;
            return Math.max(0, date.getTime() - System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        return 0;
    }

    /** 把毫秒说成人话：`1 分 20 秒` / `45 秒` / `2 小时 5 分`。 */
    public static String humanWait(long ms) {
        if (ms <= 0) return "0 秒";
        long sec = (ms + 999) / 1000;
        if (sec < 60) return sec + " 秒";
        long min = sec / 60;
        long rest = sec % 60;
        if (min < 60) return min + " 分" + (rest > 0 ? " " + rest + " 秒" : "");
        long hour = min / 60;
        long minRest = min % 60;
        return hour + " 小时" + (minRest > 0 ? " " + minRest + " 分" : "");
    }

    private static String brief(String body, int max) {
        if (body == null) return "";
        String t = body.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() > max) t = t.substring(0, max) + "…";
        return t;
    }

    /**
     * 自适应降速倍数的人话形式（界面/事件文案共用）。
     *
     * <p>slowPct 是百分比（100 = 原速，250 = 封顶 2.5 倍慢）：
     * 100 → 「1×」、130 → 「1.3×」、250 → 「2.5×」。只产生一位小数，
     * 因为 slowPct 永远是 25 的整数倍（每次 +25）。
     */
    static String slowFactor(int slowPct) {
        long tenth = Math.round(slowPct / 10.0);
        if (tenth < 10) tenth = 10;
        return tenth % 10 == 0
                ? (tenth / 10) + "×"
                : (tenth / 10) + "." + (tenth % 10) + "×";
    }

    // -----------------------------------------------------------------------
    // Key 轮换
    // -----------------------------------------------------------------------

    /** 当前该用第几个 Key（代理型渠道）。 */
    public int keyIndex(Channel channel) {
        if (channel == null || channel.apiKeys == null || channel.apiKeys.isEmpty()) return 0;
        State s = state(channel.id);
        synchronized (lock) {
            int idx = normalizeKeyIndex(s.keyIndex, channel.apiKeys.size());
            int usable = nextUsableKey(channel, s, now());
            return usable >= 0 ? usable : idx;
        }
    }

    private static int normalizeKeyIndex(int raw, int size) {
        if (size <= 0) return 0;
        int idx = raw % size;
        return idx < 0 ? idx + size : idx;
    }

    private long[] markKeyCooling(Channel channel, int index, long until) {
        long[] arr = keyCooldowns.get(channel.id);
        if (arr == null || arr.length != channel.apiKeys.size()) {
            arr = new long[channel.apiKeys.size()];
            keyCooldowns.put(channel.id, arr);
        }
        arr[index] = until;
        return arr;
    }

    private int nextUsableKey(Channel channel, State s, long now) {
        if (channel.apiKeys == null || channel.apiKeys.isEmpty()) return -1;
        long[] arr = keyCooldowns.get(channel.id);
        int size = channel.apiKeys.size();
        int start = normalizeKeyIndex(s.keyIndex, size);
        for (int i = 0; i < size; i += 1) {
            int idx = (start + i) % size;
            if (arr == null || idx >= arr.length || arr[idx] <= now) return idx;
        }
        return -1;
    }

    private long earliestKeyReady(Channel channel, State s, long now) {
        long[] arr = keyCooldowns.get(channel.id);
        if (arr == null || arr.length == 0) return now;
        long best = Long.MAX_VALUE;
        for (long until : arr) {
            if (until > now && until < best) best = until;
        }
        return best == Long.MAX_VALUE ? now + 60_000 : best;
    }

    // -----------------------------------------------------------------------
    // 持久化
    // -----------------------------------------------------------------------

    private State state(String channelId) {
        String id = channelId == null ? "" : channelId;
        synchronized (lock) {
            ensureLoadedLocked();
            State s = states.get(id);
            if (s == null) {
                s = new State();
                s.day = dayStamp();
                states.put(id, s);
            }
            return s;
        }
    }

    private void ensureLoadedLocked() {
        if (loaded) return;
        loaded = true;
        String raw = store.riskStateJson();
        if (raw == null || raw.trim().isEmpty()) return;
        try {
            JSONObject root = new JSONObject(raw);
            JSONObject chs = root.optJSONObject("channels");
            if (chs != null) {
                java.util.Iterator<String> keys = chs.keys();
                while (keys.hasNext()) {
                    String id = keys.next();
                    JSONObject o = chs.optJSONObject(id);
                    if (id == null || o == null) continue;
                    State s = new State();
                    s.pauseUntil = o.optLong("pauseUntil", 0);
                    s.cooldownUntil = o.optLong("cooldownUntil", 0);
                    s.consecutiveRisk = o.optInt("consecutiveRisk", 0);
                    s.lastRiskAt = o.optLong("lastRiskAt", 0);
                    s.lastRiskText = o.optString("lastRiskText", "");
                    s.requestsToday = o.optInt("requestsToday", 0);
                    s.riskToday = o.optInt("riskToday", 0);
                    s.totalRequests = o.optLong("totalRequests", 0);
                    s.day = o.optInt("day", 0);
                    s.keyIndex = o.optInt("keyIndex", 0);
                    s.lastBackgroundAt = o.optLong("lastBackgroundAt", 0);
                    states.put(id, s);
                }
            }
            JSONArray arr = root.optJSONArray("events");
            if (arr != null) {
                for (int i = 0; i < arr.length() && events.size() < MAX_EVENTS; i += 1) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    events.add(new Event(o.optLong("at", 0), o.optString("ch", ""),
                            o.optInt("kind", 0), o.optString("text", "")));
                }
            }
        } catch (Exception ignored) {
            // 状态损坏：从干净状态开始，绝不因为保护状态解析失败而让网关崩溃
        }
    }

    /**
     * 把运行时状态落盘（节流 + 强制两种）。
     *
     * <h3>为什么写盘要挪到锁外</h3>
     *
     * <p>`store.saveRiskStateJson` 最终是 `SharedPreferences.commit()` ——
     * **同步 fsync**。而 {@link #lock} 是**全局唯一**的：`enter()` / `exit()` /
     * `keyIndex()` / `status()` / `onUpstream()` 全在它上面。
     *
     * <p>于是原来「一次落盘」= 所有渠道的所有请求 + 界面上每个渠道卡片的
     * 状态刷新全部被阻塞。最坏情况和常见：一个过期凭据的渠道 + 客户端重试循环，
     * 每次请求都走 {@code KIND_AUTH} 的强制落盘（`persist(true)` 绕过节流），
     * 用户在防护页与渠道页会看到明显掉帧，其他渠道的请求也被拖慢。
     *
     * <p>现在：锁内只做**内存序列化**（微秒级），fsync 放锁外。
     * 代价是「后写的旧快照可能覆盖先写的新快照」（同一 5 秒窗口内并发时），
     * 但落盘内容都是「稍旧但自洽」的状态，且风控语义只会更保守
     * （冷却时间偏长一点，不会偏短），可接受。
     */
    private void persist(boolean force) {
        String json;
        synchronized (lock) {
            long now = now();
            if (!force && now - lastSaveAt < SAVE_THROTTLE_MS) return;
            lastSaveAt = now;
            try {
                json = serializeLocked();
            } catch (Exception e) {
                return;
            }
        }
        try {
            store.saveRiskStateJson(json);
        } catch (Exception ignored) {
        }
    }

    private String serializeLocked() {
        JSONObject root = new JSONObject();
        try {
            JSONObject chs = new JSONObject();
            for (Map.Entry<String, State> e : states.entrySet()) {
                State s = e.getValue();
                JSONObject o = new JSONObject();
                o.put("pauseUntil", s.pauseUntil);
                o.put("cooldownUntil", s.cooldownUntil);
                o.put("consecutiveRisk", s.consecutiveRisk);
                o.put("lastRiskAt", s.lastRiskAt);
                o.put("lastRiskText", s.lastRiskText == null ? "" : s.lastRiskText);
                o.put("requestsToday", s.requestsToday);
                o.put("riskToday", s.riskToday);
                o.put("totalRequests", s.totalRequests);
                o.put("day", s.day);
                o.put("keyIndex", s.keyIndex);
                o.put("lastBackgroundAt", s.lastBackgroundAt);
                chs.put(e.getKey(), o);
            }
            root.put("channels", chs);
            JSONArray arr = new JSONArray();
            // 只留最近的事件，避免状态无限膨胀
            int from = Math.max(0, events.size() - MAX_EVENTS);
            for (int i = from; i < events.size(); i += 1) {
                Event ev = events.get(i);
                JSONObject o = new JSONObject();
                o.put("at", ev.at);
                o.put("ch", ev.channelId);
                o.put("kind", ev.kind);
                o.put("text", ev.text);
                arr.put(o);
            }
            root.put("events", arr);
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    private void addEventLocked(Event ev) {
        events.add(ev);
        while (events.size() > MAX_EVENTS) events.remove(0);
    }

    // -----------------------------------------------------------------------
    // 时间
    // -----------------------------------------------------------------------

    private void rollDay(State s) {
        int today = dayStamp();
        if (s.day != today) {
            s.day = today;
            s.requestsToday = 0;
            s.riskToday = 0;
        }
    }

    static int dayStamp() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100
                + c.get(Calendar.DAY_OF_MONTH);
    }

    /** 距离下一个零点还有多久（加 5 秒余量，避免卡在 23:59:59.999）。 */
    static long untilNextMidnight() {
        Calendar now = Calendar.getInstance();
        Calendar next = Calendar.getInstance();
        next.set(Calendar.HOUR_OF_DAY, 0);
        next.set(Calendar.MINUTE, 0);
        next.set(Calendar.SECOND, 5);
        next.set(Calendar.MILLISECOND, 0);
        next.add(Calendar.DAY_OF_MONTH, 1);
        return Math.max(5_000, next.getTimeInMillis() - now.getTimeInMillis());
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static long jitter(long value, int pct) {
        if (pct <= 0 || value <= 0) return value;
        // ⚠ 复用同一个线程安全的随机源：原来是 `new Random()` —— 每次调用都新建，
        //   在「多条请求同时被风控」时会连续构造若干个，且丢掉 Random 的种子演进。
        int delta = SHARED_RANDOM.nextInt(pct * 2 + 1) - pct;
        return Math.max(1_000, value * (100 + delta) / 100);
    }

    /** 供无状态工具方法使用的随机源（Random 本身线程安全）。 */
    private static final Random SHARED_RANDOM = new Random();

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}