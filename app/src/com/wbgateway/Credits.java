package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 积分 / 余额查询。
 *
 * 只做一件事：跟上游要数字，不碰界面。协议来自桌面版插件里**已实测**的实现
 * （`src/credits.js`），端点与信封形状都是抓包确认的，不是猜的：
 *
 * ```text
 * WorkBuddy（国内/国际，同协议只有域名不同）
 *   POST https://{domain}/v2/billing/meter/get-user-resource
 *   body: { PageNumber:1, PageSize:100, ProductCode:"p_tcaca", Status:[0,3],
 *           PackageEndTimeRangeBegin:"YYYY-MM-DD HH:mm:ss", …End:"…" }
 *   → data.Response.Data.Accounts[]   每个账号一条资源包
 *
 * Qoder / Qoder 中国版
 *   GET https://{openApiBase}/sash/api/v2/me/usage
 *   头：Cosy-ClientType: 10
 *   → qoderUsage.userQuota / addOnQuota
 *
 * Raccoon（商汤）
 *   GET https://xiaohuanxiong.com/api/web/points/v1/balance
 *   → data.available_points（+ 奖励/每日/会员/充值分项）
 *
 * ZCode：上游没有积分查询接口（如实说明，不给假数据）
 * ```
 *
 * ## 两个必须注意的点
 *
 * 1. **WorkBuddy 的月包与一次性包要分开算**：一次性包已过期或已用完的不计入
 *    总额，否则余额会虚高（参考实现踩过这个坑）；
 * 2. **失败要说清原因**：查不到时返回带原因的结果，界面才能显示
 *    「企业账号不显示积分」「ZCode 没有该接口」而不是一片空白。
 */
public final class Credits {

    /** 单次查询超时：积分是辅助信息，等太久不如不给。 */
    private static final int TIMEOUT_MS = 15_000;

    /** 一个资源包（或积分分项）。 */
    public static final class Package {
        public final String name;
        public final double remaining;
        public final String unit;
        public final boolean monthly;
        public final long expiresAt;
        /**
         * 这一笔的**总额**（授予量）；0 表示上游没给。
         *
         * <p>为什么要它：只显示「剩余 4.99 亿」时，用户不知道自己被给了多少、
         * 用掉了多少。ZCode 的桶带 `total_units`，把总额一并带出来才能显示
         * 「剩余 / 总额」。
         */
        public final double total;

        Package(String name, double remaining, String unit, boolean monthly, long expiresAt) {
            this(name, remaining, unit, monthly, expiresAt, 0);
        }

        Package(String name, double remaining, String unit, boolean monthly, long expiresAt,
                double total) {
            this.name = name;
            this.remaining = remaining;
            this.unit = unit;
            this.monthly = monthly;
            this.expiresAt = expiresAt;
            this.total = Math.max(0, total);
        }
    }

    /** 查询结果。 */
    public static final class Result {
        /** 是否查到了数字（false 时看 {@link #message}）。 */
        public final boolean ok;
        /** 总额（各资源包相加）。 */
        public final double total;
        /** 单位：credits / points。 */
        public final String unit;
        /** 明细。 */
        public final List<Package> packages;
        /** 最近到期时间（毫秒），0 表示无。 */
        public final long nearestExpiry;
        /** 失败原因（ok=true 时为空）。 */
        public final String message;

        Result(boolean ok, double total, String unit, List<Package> packages,
               long nearestExpiry, String message) {
            this.ok = ok;
            this.total = total;
            this.unit = unit;
            this.packages = packages;
            this.nearestExpiry = nearestExpiry;
            this.message = message;
        }

        static Result fail(String message) {
            return new Result(false, 0, "", new ArrayList<>(), 0, message);
        }

        /** 给离线验证构造结果用（生产代码不调用）。 */
        public static Result demo(boolean ok, double total, String unit, List<Package> packages,
                                  long nearestExpiry, String message) {
            return new Result(ok, total, unit, packages, nearestExpiry, message);
        }

        /**
         * 给离线验证构造一个 {@link Package}（生产代码不调用）。
         *
         * <p>验证类在默认包里，够不到包私有的构造器，所以留这个公开入口。
         */
        public static Package testPackage(String name, double remaining, String unit,
                                          long expiresAt, double total) {
            return new Package(name, remaining, unit, false, expiresAt, total);
        }

        /**
         * 一句话摘要：**只给数字与到期时间，不提资源包**。
         *
         * <p>例如「1,240 credits · 2026-11-01 到期」。
         *
         * <p>为什么不显示「N 个资源包」：那是内部记账单位，用户关心的是
         * 「还剩多少、什么时候过期」。国内版有 36 个资源包，写出来只是噪音
         * （需要看明细时点「明细」即可）。
         */
        public String summary() {
            if (!ok) return message;
            StringBuilder sb = new StringBuilder();
            sb.append(formatNumber(total));
            // 单位可能为空（ZCode 的额度单位不固定，界面用「还剩 X」表述）
            if (unit != null && !unit.isEmpty()) sb.append(' ').append(unit);
            if (nearestExpiry > 0) {
                sb.append(" · ").append(formatDate(nearestExpiry)).append(" 到期");
            }
            return sb.toString();
        }

        /**
         * 明细（展开时看）。
         *
         * <p>只列**每一笔的剩余与到期**，不写「资源包」这种内部说法。
         * 单笔时分项与总数一样，列出来没意义，返回空串让界面只显示摘要。
         */
        public String detail() {
            if (!ok || packages.size() <= 1) return "";
            StringBuilder sb = new StringBuilder();
            for (Package p : packages) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(formatNumber(p.remaining));
                if (!p.unit.isEmpty()) sb.append(' ').append(p.unit);
                if (p.expiresAt > 0) sb.append(" · ").append(formatDate(p.expiresAt)).append(" 到期");
            }
            return sb.toString();
        }
    }

    private Credits() {
    }

    /** 该渠道是否支持查积分（供界面决定是否显示按钮）。 */
    public static boolean supported(String loginType) {
        if (loginType == null) return false;
        return LoginProviders.WB_INTL.equals(loginType)
                || LoginProviders.WB_CN.equals(loginType)
                || LoginProviders.QODER.equals(loginType)
                || LoginProviders.QODER_CN.equals(loginType)
                || LoginProviders.RACCOON.equals(loginType)
                // ZCode 有额度接口（`zcode-plan/billing/current`）。
                // 之前写「ZCode 没有积分查询接口」是**错的** —— 实测：
                // 无 token / 假 token → 401，真 token → 200（结构正常）。
                || LoginProviders.ZCODE.equals(loginType)
                // CodeArts 有积分接口（`/snap-manager/v1/statistics/plugin`，AK/SK 签名）。
                // 之前写「没有查询接口」是错的，见 queryCodeArts 的注释。
                || LoginProviders.CODEARTS.equals(loginType)
                // MiniMax 有积分明细接口（`/minimax-cloud/api/v1/credit/details`）。
                // 端点存在性已实测（无令牌 400 / 假令牌 401）。
                || LoginProviders.MINIMAX.equals(loginType);
    }

    /** 不支持时的原因说明（每个渠道如实写清，不留一句泛泛的「不支持」）。 */
    public static String unsupportedReason(String loginType) {
        return "该渠道没有额度查询接口";
    }

    /**
     * CodeArts 的额度说明。
     *
     * <p>⚠ 之前写过「华为云没有额度查询接口」——**那是错的**。参考实现
     * （dsh-codearts）从官方 CodeArts Agent 客户端里挖出了接口并实测通过：
     *
     * <pre>
     * GET /snap-manager/v1/statistics/plugin
     *   → {metrics:[{name:"usageTotalPackageCredit",
     *                package_credit_amount, package_credit_used,
     *                package_credit_remain, package_credit_expiring_amount}, …],
     *      package:{package_name_cn, spec_code, status, is_credit_package},
     *      start_date, end_date}
     * </pre>
     *
     * <p>华为确实是**积分机制**：`usageTotalPackageCredit` 是总积分，
     * 另有赠送 / 基础套餐 / 按需三个分项。这里取总积分口径展示「剩余 / 总量」。
     *
     * <p>鉴权必须带 AK/SK 签名（只带 `x-auth-token` 会被 APIG 拒）。
     */
    private static Result queryCodeArts(Channel channel) throws java.io.IOException {
        // 临时凭据约 2 小时：过期了先静默续一次，续不上再如实报「请重新登录」
        CodeArtsLogin.refreshIfExpired(channel, TIMEOUT_MS);
        String url = "https://snap-access.cn-north-4.myhuaweicloud.com"
                + "/snap-manager/v1/statistics/plugin";
        String text;
        try {
            text = HuaweiSign.request(
                    channel.accessKeyId, channel.secretAccessKey, channel.securityToken,
                    "GET", url, "", TIMEOUT_MS);
        } catch (java.io.IOException e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("0613")) {
                return Result.fail("华为云鉴权未通过（APIG.0613）：凭据可能无效或已过期，请重新登录");
            }
            if (msg.contains("0301") || msg.contains("401")) {
                return Result.fail("CodeArts 临时凭据已过期，请重新登录");
            }
            return Result.fail("积分查询失败：" + msg);
        }

        JSONObject body;
        try {
            body = new JSONObject(text);
        } catch (Exception e) {
            return Result.fail("积分响应无法解析");
        }
        // 上游两种形态都出现过：直接给数据对象，或包一层 {code:0,data:{…}}
        if (body.has("code")) {
            int code = body.optInt("code", -1);
            if (code != 0) {
                String msg = body.optString("message", "");
                if (msg.isEmpty()) msg = body.optString("msg", "");
                return Result.fail(msg.isEmpty() ? "积分查询失败（业务码 " + code + "）" : msg);
            }
            JSONObject data = body.optJSONObject("data");
            if (data == null) return Result.fail("额度响应缺少 data");
            body = data;
        }

        // 找 usageTotalPackageCredit 这条 metric
        JSONObject total = null;
        org.json.JSONArray metrics = body.optJSONArray("metrics");
        if (metrics != null) {
            for (int i = 0; i < metrics.length(); i += 1) {
                JSONObject m = metrics.optJSONObject(i);
                if (m == null) continue;
                if ("usageTotalPackageCredit".equals(m.optString("name", ""))) {
                    total = m;
                    break;
                }
            }
        }
        if (total == null) {
            // 账号没有积分体系（或上游改了结构）：如实说，不显示一排 0 假装是真的
            return Result.fail("该账号没有积分数据");
        }

        double amount = num(total, "package_credit_amount");
        double used = num(total, "package_credit_used");
        double remain = num(total, "package_credit_remain");
        double expiring = num(total, "package_credit_expiring_amount");

        // 套餐名（界面用它说明「这是什么额度」）
        JSONObject pkg = body.optJSONObject("package");
        String planName = "";
        if (pkg != null) {
            planName = pkg.optString("package_name_cn", "");
            if (planName.isEmpty()) planName = pkg.optString("package_name_en", "");
        }

        List<Package> packages = new ArrayList<>();
        String name = planName.isEmpty() ? "CodeArts 积分" : planName;
        packages.add(new Package(name, Math.max(0, remain), "积分", false, 0));

        // 周期结束日就是积分重置日 —— 用 nearestExpiry 表达，界面会显示「X 到期」
        long resetMs = parseWbTime(body.optString("end_date", ""));

        StringBuilder msg = new StringBuilder();
        if (amount > 0) {
            msg.append("总量 ").append(formatNumber(amount))
                    .append(" · 已用 ").append(formatNumber(used));
            if (expiring > 0) msg.append(" · 即将过期 ").append(formatNumber(expiring));
        }
        return new Result(true, Math.max(0, remain), "积分", packages, resetMs, msg.toString());
    }

    /**
     * 查一个渠道账号的积分。
     *
     * @param channel 已登录的渠道
     * @return 结果（失败时 ok=false 且带原因，不抛异常）
     */
    public static Result query(Channel channel) {
        if (channel == null) return Result.fail("渠道不存在");
        if (!Channel.KIND_LOGIN.equals(channel.kind)) return Result.fail("API Key 渠道没有积分");
        if (!supported(channel.loginType)) return Result.fail(unsupportedReason(channel.loginType));
        if (!channel.hasCredential()) {
            return Result.fail("尚未登录");
        }
        // 反封号：额度查询同样计入上游风控；冷却期间直接跳过，不发请求
        RiskGuard guard = RiskGuard.sharedOrNull();
        if (guard != null) {
            RiskGuard.Decision d = guard.background(channel);
            if (!d.allowed) return Result.fail(d.message);
        }
        Result result;
        try {
            if (LoginProviders.WB_INTL.equals(channel.loginType)
                    || LoginProviders.WB_CN.equals(channel.loginType)) {
                result = queryWorkbuddy(channel);
            } else if (LoginProviders.QODER.equals(channel.loginType)
                    || LoginProviders.QODER_CN.equals(channel.loginType)) {
                result = queryQoder(channel);
            } else if (LoginProviders.RACCOON.equals(channel.loginType)) {
                result = queryRaccoon(channel);
            } else if (LoginProviders.ZCODE.equals(channel.loginType)) {
                result = queryZcode(channel);
            } else if (LoginProviders.CODEARTS.equals(channel.loginType)) {
                result = queryCodeArts(channel);
            } else if (LoginProviders.MINIMAX.equals(channel.loginType)) {
                result = queryMinimax(channel);
            } else {
                result = Result.fail(unsupportedReason(channel.loginType));
            }
        } catch (Exception e) {
            result = Result.fail("查询失败：" + String.valueOf(e.getMessage()));
        }
        // 反封号：签到撞到的风控，聊天路径也要知道，这里同理 ——
        // 查额度撞了 3012 / 人机验证要让整个渠道冷却，成功则衰减计数。
        if (guard != null) {
            if (result.ok) {
                guard.onSuccess(channel);
            } else {
                guard.markFailure(channel, result.message);
            }
        }
        return result;
    }

    // -----------------------------------------------------------------------
    // WorkBuddy（国内 / 国际）
    // -----------------------------------------------------------------------

    private static Result queryWorkbuddy(Channel channel) throws java.io.IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(channel.loginType);
        if (spec == null) return Result.fail("未知登录类型");

        // ⚠ `domain` 可能来自用户粘贴的 JSON，可能自带 `https://` 前缀；
        // 直接拼 "https://" 会得到 `https://https://…`，报出来的却是
        // 「no protocol」，完全看不出是哪里错。这里统一走 hostBase。
        String url = LoginProviders.hostBase(channel, spec.apiDomain) + "/v2/billing/meter/get-user-resource";

        long now = System.currentTimeMillis();
        JSONObject body = new JSONObject();
        try {
            body.put("PageNumber", 1);
            body.put("PageSize", 100);
            body.put("ProductCode", "p_tcaca");
            JSONArray status = new JSONArray();
            status.put(0);
            status.put(3);
            body.put("Status", status);
            body.put("PackageEndTimeRangeBegin", wbStamp(now));
            // 与参考实现一致：往后看 36.8 年（3185136000 秒），覆盖所有长期包
            body.put("PackageEndTimeRangeEnd", wbStamp(now + 3185136000L * 1000L));
        } catch (Exception ignored) {
        }

        JSONObject resp = LoginProviders.requestJson("POST", url, spec, channel, body.toString(), TIMEOUT_MS);
        int code = resp.optInt("code", -1);
        if (code != 0) {
            String msg = resp.optString("msg", "");
            return Result.fail(msg.isEmpty() ? "业务码 " + code : msg);
        }
        // 双层信封：data.Response.Data.Accounts
        JSONObject data = resp.optJSONObject("data");
        JSONObject response = data == null ? null : data.optJSONObject("Response");
        JSONObject respData = response == null ? null : response.optJSONObject("Data");
        JSONArray accounts = respData == null ? null : respData.optJSONArray("Accounts");
        if (accounts == null) {
            // 有些账号走扁平结构，兜底再找一次
            accounts = findAccounts(resp);
        }
        if (accounts == null) return Result.fail("积分响应缺少 Accounts");
        return parseWorkbuddyAccounts(accounts, now);
    }

    /**
     * 解析 WorkBuddy `Accounts[]` → 积分结果（纯函数，可离线验证）。
     *
     * <p>2026-12-24 按 dsh-connect-workbuddy@5.43.1 的 `credits` 解析补齐单位过滤：
     * 上游同一个响应里混着**积分**与**云服务资源点**（`CapacityUnit: point` /
     * `SubProductCode: resource_points`）。旧实现把它们全按 credits 相加，
     * 于是账号看起来「积分虚高」，实际能花的积分远少于此（5.40.2 修复）。
     * 规则与插件逐字一致：
     * <ul>
     *   <li>`CapacityUnit` 非空 → 只认 `credit` / `credits`（5.40.3 起两种单复数都收）；</li>
     *   <li>`CapacityUnit` 缺失 → 用 `SubProductCode` 含 `resource_points` 兜底排除。</li>
     * </ul>
     */
    public static Result parseWorkbuddyAccounts(JSONArray accounts, long now) {
        double total = 0;
        long nearestExpiry = 0;
        List<Package> packages = new ArrayList<>();
        for (int i = 0; i < accounts.length(); i += 1) {
            JSONObject account = accounts.optJSONObject(i);
            if (account == null) continue;

            // —— 单位过滤（插件 5.40.2 / 5.40.3 同款）——
            String unitRaw = account.optString("CapacityUnit", "");
            boolean hasUnit = unitRaw != null && !unitRaw.trim().isEmpty();
            String unit = hasUnit ? unitRaw.trim().toLowerCase(Locale.ROOT) : "";
            boolean isCreditsUnit = "credits".equals(unit) || "credit".equals(unit);
            String subProduct = account.optString("SubProductCode", "");
            boolean resourcePoints = subProduct != null
                    && subProduct.trim().toLowerCase(Locale.ROOT).contains("resource_points");
            if (hasUnit ? !isCreditsUnit : resourcePoints) continue;

            boolean monthly = num(account, "CapacityType") == 4;
            // ⚠ 优先读 `CycleCapacityRemainPrecise`：
            // 原来的判断条件里认了它，但取值只从整数的 `CycleCapacityRemain` 读 ——
            // 上游只下发 precise（这正是该字段存在的理由）时取得 0，
            // 一次性包会被下面「<=0 不计入」整条丢弃，表现为「明明有积分却显示 0」。
            double remain;
            if (account.has("CycleCapacityRemainPrecise")) {
                remain = num(account, "CycleCapacityRemainPrecise");
                if (remain <= 0 && account.has("CycleCapacityRemain")) {
                    remain = num(account, "CycleCapacityRemain");
                }
            } else if (account.has("CycleCapacityRemain")) {
                remain = num(account, "CycleCapacityRemain");
            } else {
                remain = num(account, "CapacityRemain");
            }
            double capped = Math.max(0, remain);

            String rawExpiry = monthly
                    ? account.optString("CycleEndTime", "")
                    : firstNonEmpty(account.optString("ExpiredTime", ""), account.optString("CycleEndTime", ""));
            long expiryMs = parseWbTime(rawExpiry);
            boolean expired = expiryMs > 0 && expiryMs <= now;

            // 一次性包：已用完或已过期的不计入总额（否则余额虚高）。
            // 月度包不过滤：它的「已过期」通常只是本周期结束、上游随即续发新包，
            // 过滤掉会让余额显示成 0（比虚高更误导）。这一条与上游语义绑定，
            // 改动前需要先用真实账号核对 Accounts 里月度包的去留。
            if (!monthly && (capped <= 0 || expired)) continue;

            total += capped;
            if (expiryMs > 0 && (nearestExpiry == 0 || expiryMs < nearestExpiry)) nearestExpiry = expiryMs;
            String name = account.optString("PackageName", "");
            if (name.isEmpty()) name = monthly ? "月度积分包" : "积分包";
            packages.add(new Package(name, capped, "credits", monthly, expiryMs));
        }
        return new Result(true, total, "credits", packages, nearestExpiry, "");
    }

    /** 在任意嵌套里找 `Accounts` 数组（兜底）。 */
    private static JSONArray findAccounts(JSONObject root) {
        if (root == null) return null;
        JSONArray direct = root.optJSONArray("Accounts");
        if (direct != null) return direct;
        for (String key : new String[]{"data", "Response", "Data", "result"}) {
            JSONObject child = root.optJSONObject(key);
            JSONArray found = findAccounts(child);
            if (found != null) return found;
        }
        return null;
    }

    /** WorkBuddy 计费接口要的时间格式：`YYYY-MM-DD HH:mm:ss`（本地时区）。 */
    private static String wbStamp(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(ms));
    }

    /** 解析 WorkBuddy 的时间字段（可能是 ISO 串、也可能已是毫秒数）。 */
    private static long parseWbTime(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        String trimmed = raw.trim();
        if (trimmed.matches("\\d{10,}")) {
            long v = Long.parseLong(trimmed);
            return v < 1_000_000_000_000L ? v * 1000L : v;
        }
        long parsed = LoginProviders.parseDate(trimmed);
        return Math.max(0, parsed);
    }

    // -----------------------------------------------------------------------
    // Qoder / Qoder 中国版
    // -----------------------------------------------------------------------

    private static Result queryQoder(Channel channel) throws java.io.IOException {
        // Qoder 的积分走 openApiBase（与推理端点不同）。
        // 基址从 Spec 取而不是在这里三写一遍 ternary ——
        // 国际版/中国版各写一份，加区域或换域名时必漏一处。
        String url = LoginProviders.qoderOpenApiBase(channel.loginType) + "/sash/api/v2/me/usage";

        // 专用请求：只发 sash 那组头，不带 WorkBuddy 的 X-Domain / X-Product 等
        JSONObject resp = LoginProviders.requestQoderSash("GET", url, channel,
                null, TIMEOUT_MS);

        String displayMode = resp.optString("displayMode", "");
        if ("enterprise".equals(displayMode)) return Result.fail("企业账号不显示积分");

        JSONObject usage = resp.optJSONObject("qoderUsage");
        if (usage == null) return Result.fail("积分响应缺少 qoderUsage");

        List<Package> packages = new ArrayList<>();
        Package userQuota = toQoderPackage("套餐额度", usage.optJSONObject("userQuota"));
        if (userQuota != null) packages.add(userQuota);
        Package addOn = toQoderPackage("资源包", usage.optJSONObject("addOnQuota"));
        if (addOn != null) packages.add(addOn);

        if (packages.isEmpty()) return Result.fail("积分响应里没有可用额度字段");
        double total = 0;
        for (Package p : packages) total += p.remaining;
        return new Result(true, total, "credits", packages, 0, "");
    }

    /**
     * 用 Qoder 凭据反查 uid。
     *
     * <p>为什么需要：cosy 签名必须带 uid，而 `dt-` 形态的 token **不含 uid**
     * （它不是 JWT）。老版本登录没存 uid，升级后会报「凭据缺少 uid」，
     * 看起来像要重新登录 —— 其实凭据是好的。
     *
     * <p>积分接口 `sash/api/v2/me/usage` 会回 `qoderUsage.userId`，
     * 只要 token 有效就能拿到。这是**只读**查询，不消耗额度。
     *
     * @return uid；失败时返回空串（调用方据此提示重新登录）
     */
    public static String fetchQoderUid(Channel channel, int timeoutMs) {
        try {
            LoginProviders.Spec spec = LoginProviders.specOf(channel.loginType);
            if (spec == null) return "";
            String base = LoginProviders.qoderOpenApiBase(channel.loginType);
            JSONObject resp = LoginProviders.requestQoderSash("GET",
                    base + "/sash/api/v2/me/usage", channel, null, timeoutMs);
            JSONObject usage = resp.optJSONObject("qoderUsage");
            if (usage == null) return "";
            return usage.optString("userId", "");
        } catch (Exception e) {
            return "";
        }
    }

    private static Package toQoderPackage(String name, JSONObject quota) {
        if (quota == null) return null;
        if (!quota.has("total") && !quota.has("used") && !quota.has("remaining")) return null;
        double total = num(quota, "total");
        double used = num(quota, "used");
        double remaining = quota.has("remaining") ? num(quota, "remaining") : Math.max(0, total - used);
        String unit = quota.optString("unit", "");
        if (unit.isEmpty()) unit = "credits";
        return new Package(name, Math.max(0, remaining), unit, true, 0);
    }

    // -----------------------------------------------------------------------
    // Raccoon（商汤）
    // -----------------------------------------------------------------------

    // -----------------------------------------------------------------------
    // ZCode（智谱）：`zcode-plan` 额度（免费 Start Plan / 赠送桶）
    // -----------------------------------------------------------------------

    /**
     * 老版本登录的渠道里 `zcodeJwt` 是空的，尝试从 `accessToken` 里认出来。
     *
     * <p>背景：早期登录实现把 `data.token`（zcode-plan JWT）只写进了
     * `zcodeJwt`，而 `accessToken` 存的是 bigmodel 令牌。但如果那时的代码
     * 没写 `zcodeJwt`，两个字段都会是 bigmodel —— 那种情况只能**重新登录**。
     *
     * <p>识别的依据是 ZCode 那个 JWT 的载荷特征（实测）：
     * ```json
     * {"user_id":"...","token_version":0,"sub":"...","iat":...}
     * ```
     * 也就是「含 user_id 且含 token_version」——bigmodel 的令牌没有这两个字段。
     *
     * @return 认得出才返回，否则返回空串（让上层提示重新登录）
     */
    static String pickZcodeJwtFromAccess(String accessToken) {
        if (accessToken == null || accessToken.isEmpty()) return "";
        String payload = LoginProviders.jwtPayloadJson(accessToken);
        if (payload == null || payload.isEmpty()) return "";
        if (payload.contains("\"user_id\"") && payload.contains("\"token_version\"")) {
            return accessToken;
        }
        return "";
    }

    private static Result queryZcode(Channel channel) throws java.io.IOException {
        // ⚠ 端点必须是 `billing/balance`，不是 `billing/current`。
        //
        // 实测（2026-11-14）：`current` 只描述**订阅方案**，对一个只有
        // Start Plan（免费/赠送）的账号返回 `{"code":0}` 而**没有 data** ——
        // 老代码据此得到「额度 0」，界面永远显示「还剩 0」，
        // 用户以为额度丢了。免费桶记在 `balance` 的 `data.balances[]` 里。
        //
        // 协议细节与两种「尚未生效」的处理见 ZcodePlan。
        ZcodePlan.Balance bal = ZcodePlan.fetchBalance(channel);

        List<Package> packages = new ArrayList<>();
        long nearestExpiry = 0;
        double total = 0;

        // ① 已生效的桶：这就是「我现在能用多少」
        for (ZcodePlan.Bucket b : bal.active) {
            if (b.remaining <= 0) continue;      // 用完的桶不计入「还剩」
            total += b.remaining;
            // 把总额一起带上：界面要显示「剩余 / 总额」，否则用户不知道用掉了多少
            packages.add(new Package(b.displayName(), b.remaining, b.unitType, false,
                    b.expiresAt, b.total));
            if (b.expiresAt > 0 && (nearestExpiry == 0 || b.expiresAt < nearestExpiry)) {
                nearestExpiry = b.expiresAt;
            }
        }

        // ② 还没生效的（已领、未到点）：不能加进「还剩」（现在确实用不了），
        // 但**必须在界面上说出来** —— 否则用户刚领完看到「还剩 0」会以为领取失败。
        String pendingNote = "";
        if (!bal.pending.isEmpty()) {
            double pendingSum = 0;
            long earliest = 0;
            for (ZcodePlan.Bucket b : bal.pending) {
                pendingSum += b.remaining;
                if (b.effectiveAt > 0 && (earliest == 0 || b.effectiveAt < earliest)) {
                    earliest = b.effectiveAt;
                }
            }
            pendingNote = "另有 " + Credits.compact(pendingSum) + " 已领取";
            if (earliest > 0) {
                pendingNote += "，" + formatDateTime(earliest) + " 起可用";
            }
        }

        // 单位取第一条的（上游是 token 口径）
        String unit = packages.isEmpty() ? "" : packages.get(0).unit;
        return new Result(true, total, unit, packages, nearestExpiry, pendingNote);
    }

    private static Result queryRaccoon(Channel channel) throws java.io.IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(channel.loginType);
        if (spec == null) return Result.fail("未知登录类型");
        String url = "https://xiaohuanxiong.com/api/web/points/v1/balance";

        // 积分接口用插件的 `raccoonHeaders(cred, {platform, version})` ——
        // 带平台/版本（设备 ID 有才带）。模型目录那条不带，见 fetchRaccoonModels。
        JSONObject resp = LoginProviders.requestRaccoon("GET", url, channel, null,
                TIMEOUT_MS, true, channel.raccoonDeviceId);
        JSONObject data = resp.optJSONObject("data");
        if (data == null) data = resp;
        if (!data.has("available_points")) return Result.fail("积分响应缺少 available_points");

        double available = num(data, "available_points");
        List<Package> packages = new ArrayList<>();
        String[][] parts = {
                {"reward_points", "奖励积分"},
                {"daily_points", "每日积分"},
                {"monthly_points", "会员积分"},
                {"topup_points", "充值积分"},
        };
        for (String[] part : parts) {
            double value = num(data, part[0]);
            if (value <= 0) continue;
            packages.add(new Package(part[1], value, "points", "monthly_points".equals(part[0]), 0));
        }
        if (packages.isEmpty()) {
            packages.add(new Package("可用积分", available, "points", false, 0));
        }
        return new Result(true, available, "points", packages, 0, "");
    }

    /**
     * MiniMax 的积分明细。
     *
     * <h3>协议（与参考实现对齐；**未做 200 响应实测**，见下方说明）</h3>
     *
     * <pre>
     * GET {agent.minimax.cn}/minimax-cloud/api/v1/credit/details
     *   Authorization: Bearer &lt;OAuth access_token&gt;
     * → {"data":{"details":[{"remaining_amount":12345, "expired_at":…}, …],
     *           "total_count":N}}
     * </pre>
     *
     * <p>⚠ **如实说明验证程度**：这个端点的存在性已实测（不带令牌 400、
     * 带假令牌 401），但响应字段取自参考实现 —— 本机没有真实 MiniMax 账号，
     * 所以 200 响应的具体形状**没有实测过**。因此这里只做一件事：
     * 把 `details[].remaining_amount` **相加**给出总数，
     * 拿不到这个字段就如实报错，**绝不拿 `total_count` 当余额**。
     *
     * <p>为什么特别强调这一点：参考实现的注释里明确记着一个同类缺陷 ——
     * `total_count` 被误读成余额，在已知样本上「恰好符合预期」，
     * 于是错误一直没被发现。余额与「条数」是两件完全不同的事。
     */
    private static Result queryMinimax(Channel channel) throws java.io.IOException {
        String url = MinimaxBridge.CHAT_BASE + MinimaxBridge.CREDIT_PATH;
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + channel.accessToken);
            conn.setRequestProperty("User-Agent", MinimaxBridge.USER_AGENT);
            // 指纹伪装：积分查询也是打上游的一条路径，同一套画像
            Fingerprint.apply(conn, channel);
            int status = conn.getResponseCode();
            java.io.InputStream in = status >= 200 && status < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = in == null ? "" : new String(readAllBytes(in),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (status < 200 || status >= 300) {
                return Result.fail(MinimaxBridge.describeError(status, text));
            }
            JSONObject root;
            try {
                root = new JSONObject(text);
            } catch (Exception e) {
                return Result.fail("MiniMax 额度响应无法解析：" + truncateText(text, 160));
            }
            JSONObject data = root.optJSONObject("data");
            if (data == null) data = root;

            org.json.JSONArray details = data.optJSONArray("details");
            if (details == null) {
                // 不拿 total_count 冒充余额 —— 它是「明细条数」
                return Result.fail("MiniMax 额度响应里没有 details 明细"
                        + "（该账号可能没有积分体系，或接口结构已变）");
            }
            double total = 0;
            List<Package> packages = new ArrayList<>();
            for (int i = 0; i < details.length(); i++) {
                JSONObject e = details.optJSONObject(i);
                if (e == null) continue;
                double remaining = num(e, "remaining_amount");
                if (remaining < 0) remaining = 0;
                total += remaining;
                String label = e.optString("name", e.optString("label", ""));
                if (label.isEmpty()) label = "积分包 " + (i + 1);
                long exp = longOf(e, "expired_at");
                packages.add(new Package(label, remaining, "credits", false, exp));
            }
            if (packages.isEmpty()) {
                return Result.fail("MiniMax 额度明细为空");
            }
            return new Result(true, total, "credits", packages, 0, "");
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignore) {}
            }
        }
    }

    /** 读长整数字段（支持数字与数字字符串），缺失返回 0。 */
    private static long longOf(JSONObject o, String key) {
        if (o == null || !o.has(key)) return 0L;
        Object raw = o.opt(key);
        if (raw instanceof Number) return ((Number) raw).longValue();
        if (raw instanceof String) {
            try {
                return Long.parseLong(((String) raw).trim());
            } catch (NumberFormatException e) {
                return 0L;
            }
        }
        return 0L;
    }

    /** 读尽输入流（本类内部的字节级版本）。 */
    private static byte[] readAllBytes(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** 截断到 n 个字符（错误文案用）。 */
    private static String truncateText(String s, int n) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    // -----------------------------------------------------------------------
    // 小工具
    // -----------------------------------------------------------------------

    /** 读数字字段，缺失或非法返回 0。 */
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

    private static String firstNonEmpty(String a, String b) {
        if (a != null && !a.isEmpty()) return a;
        return b == null ? "" : b;
    }

    /** 千分位格式化，整数不带小数点。 */
    public static String formatNumber(double value) {
        long rounded = Math.round(value);
        if (Math.abs(value - rounded) < 0.01) {
            return String.format(Locale.getDefault(), "%,d", rounded);
        }
        return String.format(Locale.getDefault(), "%,.1f", value);
    }

    public static String formatDate(long ms) {
        return new SimpleDateFormat("MM-dd", Locale.getDefault()).format(new Date(ms));
    }

    /** 带时分的日期（「23:00 起可用」这种提示需要精确到分钟）。 */
    public static String formatDateTime(long ms) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(ms));
    }

    /**
     * 额度展示：**剩余用精确值（千分位），总额才压缩**。
     *
     * <p>为什么这样分：
     * <ul>
     *   <li>「剩余」是用户真正要盯的数字（每次调用都在减少），压缩会把它变成
     *       噪声 —— `499,505,037` 压成 `5亿` 之后，「用掉了 100 万」这件事
     *       在界面上完全消失，用户会以为额度没被扣；</li>
     *   <li>「总额」是固定不变的背景信息，压成 `5亿` 反而更易读。</li>
     * </ul>
     *
     * <p>千分位下 9 位数是 `499,505,037`（11 字符），一行放得下，不必压缩。
     */
    public static String compact(double v) {
        return formatNumber(v);
    }

    /**
     * 总额展示：走「亿 / 万」压缩，只用于**固定不变的背景数字**。
     *
     * <p>`500,000,000` → `5亿`，`3,000,000` → `300万`。
     */
    public static String compactTotal(double v) {
        if (v >= 100_000_000) {
            return trimTo(v / 100_000_000.0, 2) + "亿";
        }
        if (v >= 10_000) {
            return trimTo(v / 10_000.0, 1) + "万";
        }
        return formatNumber(v);
    }

    /**
     * 保留至多 {@code maxDecimals} 位小数，**去掉无意义的尾零**。
     *
     * <p>`5.00` → `5`，`4.9161` 保留两位 → `4.92`。
     * 用于压缩**总额**这类背景数字（剩余走精确值，见 {@link #compact}）。
     */
    private static String trimTo(double v, int maxDecimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "0";
        java.math.BigDecimal bd = new java.math.BigDecimal(v);
        bd = bd.setScale(maxDecimals, java.math.RoundingMode.HALF_UP);
        bd = bd.stripTrailingZeros();
        if (bd.scale() < 0) bd = bd.setScale(0);
        return bd.toPlainString();
    }


}
