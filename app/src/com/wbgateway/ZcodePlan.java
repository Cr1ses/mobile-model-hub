package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * ZCode 的**额度（免费桶）与活动领取**协议。
 *
 * <h3>为什么原来的实现什么都拿不到</h3>
 *
 * 老代码三处都错，而且错得各不相同 —— 这也是「聊天、额度、领取全废」
 * 看起来像「整个渠道挂了」的原因：
 *
 * <ol>
 *   <li><b>用错端点查额度</b>：查的是 {@code billing/current}（订阅方案），
 *       而免费/赠送额度记在 {@code billing/balance}。`current` 对一个
 *       只有 Start Plan 的账号返回 {@code {"code":0}} 没有 data ——
 *       于是界面永远「还剩 0」。</li>
 *   <li><b>用错字段读领取列表</b>：读 {@code data.plans[]}，
 *       而 preview 实际返回 {@code data.previews[]}。字段名不对 →
 *       永远解析出「没有可领额度」→ 一键签到静默什么都不做。</li>
 *   <li><b>身份头不全</b>：只发了 {@code X-ZCode-App-Version} 与
 *       {@code X-Platform}，缺 {@code X-Device-Mid} 等一整套客户端身份头。
 *       上游据此判定「非官方客户端」。</li>
 * </ol>
 *
 * <h3>两个集合都要读</h3>
 *
 * {@code billing/balance} 的 {@code data} 里有**两个**集合：
 * <ul>
 *   <li>{@code balances[]} —— 只列**当前已生效**的桶；</li>
 *   <li>{@code plans[].entitlements[]} —— 权益明细，未生效的条目带
 *       {@code effective_at} 与 {@code grant_units}。</li>
 * </ul>
 * 只读 {@code balances[]} 时，用户刚领到的「今晚 23:00 起生效」的额度
 * 会显示成「还剩 0」—— 他会以为领取失败。所以这里把未生效的单独列出来。
 */
public final class ZcodePlan {

    private ZcodePlan() {
    }

    /** 单次请求超时：额度是辅助信息，不该等太久。 */
    static final int TIMEOUT_MS = 20_000;

    // -----------------------------------------------------------------------
    // 数据模型
    // -----------------------------------------------------------------------

    /** 一个额度桶。 */
    public static final class Bucket {
        /** 展示名（模型名，如 `GLM-5.3-Flash`）。 */
        public final String showName;
        /** 计量方式（`model_usage` 等）。 */
        public final String meter;
        /** 单位（`token`）。 */
        public final String unitType;
        /** 剩余。 */
        public final double remaining;
        /** 总量（0 表示上游没给）。 */
        public final double total;
        /** 已用（0 表示上游没给）。 */
        public final double used;
        /** 到期时间（毫秒，0 表示不过期/未知）。 */
        public final long expiresAt;
        /** 是否**尚未生效**（带 `effective_at` 且晚于服务端时间）。 */
        public final boolean pending;
        /** 生效时间（毫秒；已生效为 0）。 */
        public final long effectiveAt;

        Bucket(String showName, String meter, String unitType, double remaining, double total,
               double used, long expiresAt, boolean pending, long effectiveAt) {
            this.showName = showName == null ? "" : showName;
            this.meter = meter == null ? "" : meter;
            this.unitType = unitType == null || unitType.isEmpty() ? "token" : unitType;
            this.remaining = Math.max(0, remaining);
            this.total = Math.max(0, total);
            this.used = Math.max(0, used);
            this.expiresAt = expiresAt;
            this.pending = pending;
            this.effectiveAt = effectiveAt;
        }

        /** 展示名兜底：没有 showName 时用 meter，再不行给一个中性名。 */
        public String displayName() {
            if (!showName.isEmpty()) return showName;
            if (!meter.isEmpty()) return meter;
            return "额度";
        }
    }

    /** 额度总览。 */
    public static final class Balance {
        /** 已生效的桶。 */
        public final List<Bucket> active;
        /** 尚未生效的桶（已领取、未到点）。 */
        public final List<Bucket> pending;
        /** 服务端时间（毫秒，0 表示没给）。 */
        public final long serverTime;
        /** 原始响应（排障用；正常路径不看）。 */
        public final String rawBody;

        Balance(List<Bucket> active, List<Bucket> pending, long serverTime, String rawBody) {
            this.active = active == null ? new ArrayList<Bucket>() : active;
            this.pending = pending == null ? new ArrayList<Bucket>() : pending;
            this.serverTime = serverTime;
            this.rawBody = rawBody == null ? "" : rawBody;
        }

        /** 已生效桶的剩余总量。 */
        public double activeRemaining() {
            double sum = 0;
            for (Bucket b : active) sum += b.remaining;
            return sum;
        }

        public boolean isEmpty() {
            return active.isEmpty() && pending.isEmpty();
        }
    }

    /** 一个可领取的活动。 */
    public static final class Preview {
        public final String planId;
        public final String name;
        public final String description;

        Preview(String planId, String name, String description) {
            this.planId = planId == null ? "" : planId;
            this.name = name == null ? "" : name;
            this.description = description == null ? "" : description;
        }
    }

    // -----------------------------------------------------------------------
    // 额度查询
    // -----------------------------------------------------------------------

    /**
     * 查额度（`billing/balance`）。
     *
     * <p>这是**免费桶的正确来源**。老代码用 `current`，对只有
     * Start Plan 的账号永远返回空。
     */
    public static Balance fetchBalance(Channel channel) throws IOException {
        String url = ZcodeIdentity.BASE + "/api/v1/zcode-plan/billing/balance"
                + "?app_version=" + ZcodeIdentity.appVersion()
                + "&platform=" + ZcodeIdentity.PLATFORM;
        Http.Resp r = Http.get(url, authHeaders(channel), TIMEOUT_MS);
        return parseBalance(r.status, r.body, r.error);
    }

    /**
     * 解析 `billing/balance` 的响应（**纯函数**，可离线验证）。
     *
     * @param status HTTP 状态（0 表示网络层失败）
     */
    public static Balance parseBalance(int status, String body, String error) throws IOException {
        requireOk(status, body, error);


        JSONObject resp = parseJson(body);
        if (resp == null) throw new IOException("响应不是 JSON：" + ZcodeIdentity.brief(body, 160));
        int code = resp.optInt("code", 0);
        if (resp.has("code") && code != 0) {
            String msg = resp.optString("msg", "");
            throw new IOException(msg.isEmpty() ? "业务码 " + code : msg + "（" + code + "）");
        }

        JSONObject data = resp.optJSONObject("data");
        if (data == null) return new Balance(null, null, 0, body);

        long serverTime = ZcodeIdentity.parseTime(data.opt("server_time"));
        List<Bucket> active = new ArrayList<>();
        List<Bucket> pending = new ArrayList<>();

        // ① balances[]：**已生效的余额**。这是唯一权威的「还剩多少」。
        JSONArray balances = data.optJSONArray("balances");
        if (balances != null) {
            for (int i = 0; i < balances.length(); i += 1) {
                JSONObject b = balances.optJSONObject(i);
                if (b == null) continue;
                Bucket bucket = readBucket(b, serverTime);
                if (bucket == null) continue;
                if (bucket.pending) pending.add(bucket);
                else active.add(bucket);
            }
        }

        // ② plans[].entitlements[]：**权益说明**，不是余额。
        //
        // ⚠ 这里曾经把 entitlements 无条件加进 active，导致额度翻倍（5 亿显示成 10 亿）。
        // 原因是上游对同一笔额度会在两处各描述一次：
        //   plans[].entitlements[] → {grant_units: 500000000, effective_at: …}   ← 授予额
        //   balances[]             → {total_units: 500000000, remaining_units: …} ← 实际余额
        // 两者是**同一份额度的两种视图**，相加等于算了两遍。
        //
        // 现在的规则分两半，缺一不可：
        //   • **未生效**的权益（effective_at 晚于服务端时间）→ 无条件收进 pending。
        //     因为 balances[] 只列当前生效的桶，未来到点的额度根本不在里面，
        //     不收就会「刚领完显示还剩 0」；
        //   • **已生效**的权益 → 仅当 balances 为空时才退回用它，
        //     否则就是与 balances 重复计数。
        boolean balancesUsable = balances != null && balances.length() > 0;
        JSONArray plans = data.optJSONArray("plans");
        if (plans != null) {
            for (int i = 0; i < plans.length(); i += 1) {
                JSONObject plan = plans.optJSONObject(i);
                if (plan == null) continue;
                long planEnd = ZcodeIdentity.parseTime(plan.opt("ends_at"));
                JSONArray ents = plan.optJSONArray("entitlements");
                if (ents == null) continue;
                for (int k = 0; k < ents.length(); k += 1) {
                    JSONObject ent = ents.optJSONObject(k);
                    if (ent == null) continue;
                    Bucket bucket = readBucket(ent, serverTime);
                    if (bucket == null) continue;
                    // plans 里的条目到期时间常常只在 plan 上，补一层
                    if (bucket.expiresAt <= 0 && planEnd > 0) {
                        bucket = new Bucket(bucket.showName, bucket.meter, bucket.unitType,
                                bucket.remaining, bucket.total, bucket.used, planEnd,
                                bucket.pending, bucket.effectiveAt);
                    }
                    if (bucket.pending) {
                        // 未生效：balances 里没有它，必须收
                        pending.add(bucket);
                    } else if (!balancesUsable && !containsBucket(active, bucket)) {
                        // 已生效但 balances 为空：退回用权益说明
                        active.add(bucket);
                    }
                    // 已生效且 balances 有数据 → 跳过（否则重复计数）
                }
            }
        }

        return new Balance(active, pending, serverTime, body);
    }

    /**
     * 从一个桶对象里读数值。
     *
     * <p>三种「没有剩余」的写法都要处理：直接给 `remaining_units`；
     * 只给 `total_units` + `used_units`（要相减）；或两者都有但 remaining 为 null。
     *
     * @return null 表示这条应当丢弃（既没剩余也没总量，纯噪音）
     */
    private static Bucket readBucket(JSONObject o, long serverTime) {
        if (o == null) return null;

        double total = num(o, "total_units");
        double used = num(o, "used_units");
        double remaining = num(o, "remaining_units");
        if (remaining <= 0 && total > 0) remaining = Math.max(0, total - used);

        // 未生效判定：有 effective_at 且晚于服务端时间（缺服务端时间就用本机）
        long effectiveAt = ZcodeIdentity.parseTime(firstNonNull(o, "effective_at", "effectiveAt"));
        long now = serverTime > 0 ? serverTime : System.currentTimeMillis();
        boolean pending = (effectiveAt > 0 && effectiveAt > now);

        // 未生效的条目往往只给 grant_units（还没发下来的量）
        if (remaining <= 0) {
            double grant = num(o, "grant_units");
            if (grant > 0) {
                remaining = grant;
                if (total <= 0) total = grant;
            }
        }
        if (remaining <= 0 && total <= 0) return null;   // 空桶，不显示

        String showName = firstNonEmpty(o, "show_name", "showName", "model", "name");
        long expiresAt = ZcodeIdentity.parseTime(firstNonNull(o, "expires_at", "expiresAt"));

        return new Bucket(showName, o.optString("meter", ""), o.optString("unit_type", ""),
                remaining, total, used, expiresAt, pending, pending ? effectiveAt : 0);
    }

    private static boolean containsBucket(List<Bucket> list, Bucket b) {
        for (Bucket x : list) {
            if (x.showName.equals(b.showName) && Math.abs(x.remaining - b.remaining) < 0.001) return true;
        }
        return false;
    }

    // -----------------------------------------------------------------------
    // 可领取的活动
    // -----------------------------------------------------------------------

    /**
     * 拉「活动横幅」里的可领计划（`marketing/touch`）。
     *
     * <h3>为什么必须查这个接口，光看 preview 会漏掉每日额度</h3>
     *
     * 上游有**两个**发额度的地方，互不覆盖：
     * <ul>
     *   <li>{@code billing/preview} —— 常规活动，字段 {@code data.previews[]}；</li>
     *   <li>{@code marketing/touch} —— **横幅（banner）类活动**，字段
     *       {@code data.deliveries[]}，每条的按钮带
     *       {@code action.type == "claim_zcode_plan"} 与 {@code args.plan_id}。</li>
     * </ul>
     *
     * <p>客户端左下角那个「每天可领」的弹窗走的就是后者。实测（用户账号
     * 2026-11-14）：`preview` 返回空，而账号里已经有 `ZCODE WEEKEND BUILD`
     * —— 说明这类计划**只在横幅里**，查 preview 永远看不到它。
     * 老实现只查 preview，于是「每天能领的额度」在 App 里永远显示「没有可领」。
     *
     * <p>⚠ **必须发完整的客户端身份头**（走 {@link #authHeaders}），否则会返回
     * {@code 400 {"code":3001,"msg":"parameter error"}}。实测（2026-11-14）：
     * 只给版本号 + User-Agent 三件套会 400；带齐身份套装（桌面平台 + 时区
     * + 语言 + Referer + X-Device-Mid）才 200。
     *
     * <p>⚠ 2026-12-14 按 dsh-our-free-model 调整了这套头的内容：去掉了插件
     * 不发的 `X-ZCode-Agent` / `X-Title`，`X-Platform` / `X-Os-Category` 统一为
     * 桌面值（`win32-x64` / `windows`）。「必须带完整套装」这条结论不变 ——
     * 变的只是套装里具体有哪几个头。
     *
     * <p>注：这个接口**带不带 `app_version` 查询参数都能通**（两者都试过），
     * 所以真正决定成败的是**请求头是否完整**，不是查询参数。
     * 版本号走 `X-ZCode-App-Version` 请求头。
     */
    public static List<Preview> fetchBannerPreviews(Channel channel) throws IOException {
        String url = ZcodeIdentity.BASE + "/api/v1/marketing/touch";
        Http.Resp r = Http.get(url, authHeaders(channel), TIMEOUT_MS);
        return parseBannerPreviews(r.status, r.body, r.error);
    }

    /** 解析 `marketing/touch` 响应（纯函数）。 */
    public static List<Preview> parseBannerPreviews(int status, String body, String error)
            throws IOException {
        List<Preview> out = new ArrayList<>();
        if (status == 404) return out;      // 没投放活动，正常态
        requireOk(status, body, error);


        JSONObject resp = parseJson(body);
        if (resp == null) return out;
        if (resp.has("code") && resp.optInt("code", 0) != 0) return out;

        JSONObject data = resp.optJSONObject("data");
        if (data == null) return out;
        JSONArray deliveries = data.optJSONArray("deliveries");
        if (deliveries == null) return out;

        for (int i = 0; i < deliveries.length(); i += 1) {
            JSONObject d = deliveries.optJSONObject(i);
            if (d == null) continue;
            String planId = bannerPlanId(d);
            if (planId.isEmpty()) continue;
            if (containsPreview(out, planId)) continue;
            String name = bannerName(d);
            out.add(new Preview(planId, name, ""));
        }
        return out;
    }

    /**
     * 从一条 delivery 里抠出 `plan_id`。
     *
     * <p>结构有三层，且**字段名不统一**（实测混用 snake/camel），所以逐层找：
     * <pre>
     * { "background": { "args": { "zcode_plan": { … } } },
     *   "button":     { "action": { "type": "claim_zcode_plan", "args": { "plan_id": … } } } }
     * </pre>
     * 只要出现 `claim_zcode_plan` 就认，不依赖它挂在哪一层。
     */
    static String bannerPlanId(JSONObject delivery) {
        if (delivery == null) return "";
        // ① 常见的 button.action.args.plan_id
        String id = planIdIn(delivery.optJSONObject("button"));
        if (!id.isEmpty()) return id;
        // ② 有时 action 直接挂在 delivery 上
        id = planIdInAction(delivery.optJSONObject("action"));
        if (!id.isEmpty()) return id;
        // ③ 兜底：从整个 JSON 里找 plan_id（横幅结构变过几次）
        return deepPlanId(delivery);
    }

    private static String planIdIn(JSONObject button) {
        if (button == null) return "";
        String id = button.optString("plan_id", "").trim();
        if (!id.isEmpty()) return id;
        JSONObject action = button.optJSONObject("action");
        id = planIdInAction(action);
        if (!id.isEmpty()) return id;
        JSONObject args = button.optJSONObject("args");
        return planIdFromArgs(args);
    }

    private static String planIdInAction(JSONObject action) {
        if (action == null) return "";
        String type = action.optString("type", "");
        if (!type.isEmpty() && !"claim_zcode_plan".equals(type)) return "";   // 别的按钮不认
        String id = action.optString("plan_id", "").trim();
        if (!id.isEmpty()) return id;
        id = planIdFromArgs(action.optJSONObject("args"));
        if (!id.isEmpty()) return id;
        // args 里可能还套一层 zcode_plan
        JSONObject plan = action.optJSONObject("zcode_plan");
        return plan == null ? "" : plan.optString("plan_id", "").trim();
    }

    private static String planIdFromArgs(JSONObject args) {
        if (args == null) return "";
        String id = args.optString("plan_id", "").trim();
        if (!id.isEmpty()) return id;
        JSONObject plan = args.optJSONObject("zcode_plan");
        if (plan != null) {
            id = plan.optString("plan_id", "").trim();
            if (!id.isEmpty()) return id;
        }
        return "";
    }

    /** 深度搜索 `plan_id`（结构不稳定时的兜底；只找第一处）。 */
    private static String deepPlanId(Object node) {
        if (node == null) return "";
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String id = o.optString("plan_id", "").trim();
            if (!id.isEmpty()) return id;
            id = o.optString("planId", "").trim();
            if (!id.isEmpty()) return id;
            java.util.Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                Object v = o.opt(k);
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    String found = deepPlanId(v);
                    if (!found.isEmpty()) return found;
                }
            }
            return "";
        }
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i += 1) {
                String found = deepPlanId(arr.opt(i));
                if (!found.isEmpty()) return found;
            }
        }
        return "";
    }

    /** 横幅里这个计划的展示名（找不到给空串，界面会退回 plan_id）。 */
    static String bannerName(JSONObject delivery) {
        if (delivery == null) return "";
        JSONObject bg = delivery.optJSONObject("background");
        if (bg != null) {
            JSONObject args = bg.optJSONObject("args");
            if (args != null) {
                JSONObject plan = args.optJSONObject("zcode_plan");
                if (plan != null) {
                    String n = plan.optString("name", "").trim();
                    if (!n.isEmpty()) return n;
                }
            }
            String t = bg.optString("title", "").trim();
            if (!t.isEmpty()) return t;
        }
        String t = delivery.optString("title", "").trim();
        if (!t.isEmpty()) return t;
        return delivery.optString("name", "").trim();
    }

    private static boolean containsPreview(List<Preview> list, String planId) {
        for (Preview p : list) {
            if (p.planId.equals(planId)) return true;
        }
        return false;
    }

    /**
     * 拉可领取的活动列表（`billing/preview`）。
     *
     * <p>⚠ 响应字段是 {@code data.previews[]}，**不是** {@code data.plans[]}。
     * 老代码读 `plans` 所以永远得到空列表 —— 领取功能「看起来没坏」、
     * 实际一次都没成功过。
     *
     * <p>活动未上线时上游可能返 404，属正常态（不是错误）。
     */
    public static List<Preview> fetchPreviews(Channel channel) throws IOException {
        String url = ZcodeIdentity.BASE + "/api/v1/zcode-plan/billing/preview"
                + "?app_version=" + ZcodeIdentity.appVersion()
                + "&platform=" + ZcodeIdentity.PLATFORM;
        Http.Resp r = Http.get(url, authHeaders(channel), TIMEOUT_MS);
        return parsePreviews(r.status, r.body, r.error);
    }

    /** 解析 preview 响应（纯函数）。 */
    public static List<Preview> parsePreviews(int status, String body, String error) throws IOException {
        List<Preview> out = new ArrayList<>();
        // 活动未上线时 404 —— 正常态，静默当作「没有可领」
        if (status == 404) return out;
        requireOk(status, body, error);


        JSONObject resp = parseJson(body);
        if (resp == null) return out;
        if (resp.has("code") && resp.optInt("code", 0) != 0) return out;   // 业务码非 0 = 没有可领

        JSONObject data = resp.optJSONObject("data");
        if (data == null) return out;

        // ① 正确字段
        JSONArray previews = data.optJSONArray("previews");
        if (previews != null) {
            for (int i = 0; i < previews.length(); i += 1) {
                JSONObject p = previews.optJSONObject(i);
                if (p == null) continue;
                String id = p.optString("plan_id", "").trim();
                if (id.isEmpty()) continue;
                out.add(new Preview(id, p.optString("name", ""), p.optString("description", "")));
            }
        }
        // ② 兼容旧字段（老实现读的那个；有些上游版本确实这么返回）
        if (out.isEmpty()) {
            JSONArray plans = data.optJSONArray("plans");
            if (plans != null) {
                for (int i = 0; i < plans.length(); i += 1) {
                    JSONObject p = plans.optJSONObject(i);
                    if (p == null) continue;
                    String id = p.optString("plan_id", "").trim();
                    if (id.isEmpty()) continue;
                    out.add(new Preview(id, p.optString("name", ""), p.optString("description", "")));
                }
            }
        }
        return out;
    }

    /** 领取结果。 */
    public static final class ClaimResult {
        /** claimed / already（已领过）/ failed。 */
        public final String kind;
        public final String message;
        /** 领取成功后的生效窗口（毫秒，0 表示没给）。 */
        public final long startsAt;
        public final long endsAt;

        ClaimResult(String kind, String message, long startsAt, long endsAt) {
            this.kind = kind;
            this.message = message == null ? "" : message;
            this.startsAt = startsAt;
            this.endsAt = endsAt;
        }

        public boolean claimed() {
            return "claimed".equals(kind);
        }
    }

    /**
     * 领取一个活动。
     *
     * <p>失败码要分清：{@code 1003} = 已经领过（不是失败）、
     * {@code 1005} = 名额用完（下次可领时间在 `data.plan.ends_at`）。
     * 把「已领过」报成失败会让用户以为功能坏了。
     */
    public static ClaimResult claim(Channel channel, String planId) throws IOException {
        String url = ZcodeIdentity.BASE + "/api/v1/zcode-plan/billing/claim";
        JSONObject req = new JSONObject();
        try {
            req.put("plan_id", planId);
        } catch (Exception ignored) {
        }
        Http.Resp r = Http.request("POST", url, authHeaders(channel), req.toString(), TIMEOUT_MS);
        return parseClaim(r.status, r.body, r.error);
    }

    /** 解析领取响应（纯函数）。 */
    public static ClaimResult parseClaim(int status, String body, String error) throws IOException {
        if (status == 0) {
            throw new IOException("网络不可达" + (error == null || error.isEmpty() ? "" : "：" + error));
        }
        if (status == 401 || status == 403) {
            throw new IOException("凭据无效或已过期（HTTP " + status + "）");
        }
        if (ZcodeIdentity.isCaptchaChallenge(status, body)) {
            throw new IOException("上游要求人机验证，请稍后重试（HTTP " + status + "）");
        }

        JSONObject resp = parseJson(body);
        if (resp == null) {
            if (status >= 200 && status < 300) {
                return new ClaimResult("claimed", "已领取", 0, 0);
            }
            throw new IOException("HTTP " + status + "：" + ZcodeIdentity.brief(body, 160));
        }

        int code = resp.optInt("code", 0);
        if (code != 0) {
            String msg = resp.optString("msg", "");
            if (code == 1003) return new ClaimResult("already", "这个额度已经领过了", 0, 0);
            if (code == 1005) {
                // 名额用完：data.plan.ends_at × 1000 = 下次可领时间
                long next = 0;
                JSONObject data = resp.optJSONObject("data");
                if (data != null) {
                    JSONObject plan = data.optJSONObject("plan");
                    if (plan != null) next = ZcodeIdentity.parseTime(plan.opt("ends_at"));
                }
                String when = next > 0 ? "（" + Credits.formatDate(next) + " 后重试）" : "";
                return new ClaimResult("failed", "名额已领完" + when, 0, 0);
            }
            return new ClaimResult("failed", msg.isEmpty() ? "业务码 " + code : msg, 0, 0);
        }

        JSONObject data = resp.optJSONObject("data");
        JSONObject plan = data == null ? null : data.optJSONObject("plan");
        long starts = plan == null ? 0 : ZcodeIdentity.parseTime(plan.opt("starts_at"));
        long ends = plan == null ? 0 : ZcodeIdentity.parseTime(plan.opt("ends_at"));
        return new ClaimResult("claimed", "已领取额度", starts, ends);
    }

    // -----------------------------------------------------------------------
    // 鉴权
    // -----------------------------------------------------------------------

    /**
     * ZCode 的鉴权头。
     *
     * <p>⚠ 两个令牌别用错：{@code accessToken} 是 bigmodel 业务令牌，
     * 调 zcode-plan 接口会 401；要的是 {@code zcodeJwt}。
     * 老版本渠道可能没写 {@code zcodeJwt}，用
     * {@link Credits#pickZcodeJwtFromAccess} 从 accessToken 里再认一次。
     */
    static String[][] authHeaders(Channel channel) {
        String token = pickToken(channel);
        // 身份头 + 指纹伪装（额度 / 领取 / 横幅四条链路共用这一个出口，
        // 所以指纹只在这里接一次就覆盖全部 —— 分别接只会漏掉某条）。
        String[][] id = ZcodeIdentity.shapedHeadersFor(channel);
        if (token.isEmpty()) return id;
        String[][] out = new String[id.length + 1][];
        System.arraycopy(id, 0, out, 0, id.length);
        out[id.length] = new String[]{"Authorization", "Bearer " + token};
        return out;
    }

    /** 取可用的 zcode-plan 令牌（空表示没有）。 */
    static String pickToken(Channel channel) {
        if (channel == null) return "";
        if (channel.zcodeJwt != null && !channel.zcodeJwt.trim().isEmpty()) {
            return channel.zcodeJwt.trim();
        }
        String fromAccess = Credits.pickZcodeJwtFromAccess(channel.accessToken);
        return fromAccess == null ? "" : fromAccess;
    }

    // -----------------------------------------------------------------------
    // 小工具
    // -----------------------------------------------------------------------

    /**
     * 统一的 HTTP 状态校验（四个响应解析器共用）。
     *
     * <p>抽出来的理由不只是去重：这四条判断的**顺序**是有讲究的 ——
     * 必须先排除「网络层失败 → 凭据 → 验证码 → 其它」，否则同一个 401
     * 会被描述成不同原因，用户按错误方向排查。
     * 四处各写一遍时，改一处忘另一处就会导致同类错误在不同端点下
     * 表现不一致（本项目已经踩过一次：一处认 3007、另一处不认）。
     *
     * @throws IOException 状态不可接受时抛出，消息已是人话
     */
    private static void requireOk(int status, String body, String error) throws IOException {
        if (status == 0) {
            throw new IOException("网络不可达" + (error == null || error.isEmpty() ? "" : "：" + error));
        }
        if (status == 401 || status == 403) {
            throw new IOException("凭据无效或已过期（HTTP " + status + "）");
        }
        if (ZcodeIdentity.isCaptchaChallenge(status, body)) {
            throw new IOException("上游要求人机验证，请稍后重试（HTTP " + status + "）");
        }
        if (status < 200 || status >= 300) {
            throw new IOException("HTTP " + status + "：" + ZcodeIdentity.brief(body, 160));
        }
    }

    private static JSONObject parseJson(String body) {
        if (body == null || body.trim().isEmpty()) return null;
        try {
            return new JSONObject(body);
        } catch (Exception e) {
            return null;
        }
    }

    private static double num(JSONObject o, String key) {
        if (o == null || !o.has(key)) return 0;
        Object raw = o.opt(key);
        if (raw instanceof Number) return ((Number) raw).doubleValue();
        if (raw instanceof String) {
            try {
                return Double.parseDouble(((String) raw).trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static Object firstNonNull(JSONObject o, String... keys) {
        if (o == null) return null;
        for (String k : keys) {
            Object v = o.opt(k);
            if (v != null && !String.valueOf(v).trim().isEmpty()) return v;
        }
        return null;
    }

    private static String firstNonEmpty(JSONObject o, String... keys) {
        Object v = firstNonNull(o, keys);
        return v == null ? "" : String.valueOf(v).trim();
    }
}
