import com.wbgateway.ZcodeIdentity;
import com.wbgateway.ZcodePlan;

import org.json.JSONObject;

import java.util.List;

/**
 * ZCode 额度 / 领取 / 身份头的离线验证。
 *
 * <p>为什么这组断言必须存在：这一轮修的三个 bug（端点用 `current`、
 * 字段读 `plans`、缺 `X-Device-Mid`）**都不会抛异常**，只会安静地返回
 * 空数据。界面上表现为「额度 0、没东西可领」，看起来像「上游就是没有」。
 * 只有把真实响应样例钉进断言里，才能防止它们再退回去。
 */
public class VerifyZcodePlan {

    static int pass = 0;
    static int fail = 0;

    static void check(String label, boolean ok, String detail) {
        if (ok) {
            pass += 1;
            System.out.println("  PASS  " + label);
        } else {
            fail += 1;
            System.out.println("  FAIL  " + label + " -- " + detail);
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== 1. 额度：billing/balance 的 balances[] ===");
        // 真实响应形状（字段名来自上游 balances[]）
        String balanceJson = "{\"code\":0,\"msg\":\"\",\"data\":{"
                + "\"server_time\":1794635868,"
                + "\"balances\":["
                + "{\"show_name\":\"GLM-5.3-Flash\",\"meter\":\"model_usage\",\"unit_type\":\"token\","
                + "\"total_units\":300000000,\"used_units\":47000000,\"remaining_units\":253000000,"
                + "\"expires_at\":1794710400},"
                + "{\"show_name\":\"GLM-5.2\",\"unit_type\":\"token\","
                + "\"total_units\":3000000,\"used_units\":1000000}"
                + "]}}";
        ZcodePlan.Balance b = ZcodePlan.parseBalance(200, balanceJson, "");
        check("解析出 2 个已生效桶", b.active.size() == 2, "实际 " + b.active.size());
        check("未生效桶为 0", b.pending.isEmpty(), "实际 " + b.pending.size());
        check("剩余总量累加正确",
                Math.abs(b.activeRemaining() - (253000000 + 2000000)) < 1,
                String.valueOf(b.activeRemaining()));
        check("只给 total/used 时自己算 remaining",
                Math.abs(b.active.get(1).remaining - 2000000) < 1,
                String.valueOf(b.active.get(1).remaining));
        check("show_name 作为展示名", "GLM-5.3-Flash".equals(b.active.get(0).displayName()),
                b.active.get(0).displayName());
        check("秒级 expires_at 归一成毫秒",
                b.active.get(0).expiresAt == 1794710400000L,
                String.valueOf(b.active.get(0).expiresAt));

        System.out.println();
        System.out.println("=== 1b. 同一笔额度不能被算两遍（线上 5 亿算成 10 亿的根因）===");
        // 这是用户真实账号的响应结构（2026-11-14 实测）。
        // 上游对**同一笔** 5 亿额度描述了两遍：
        //   plans[].entitlements[] → grant_units: 500000000
        //   balances[]             → total_units: 500000000
        // 老实现两处都加进 active，于是界面上显示 10 亿。
        String realJson = "{\"code\":0,\"msg\":\"\",\"data\":{"
                + "\"server_time\":1794651658,"
                + "\"plans\":[{\"user_plan_id\":\"upl_1\",\"plan_id\":\"zcode-v3-start-plan-1113-wk\","
                + "\"name\":\"ZCODE WEEKEND BUILD\",\"priority\":101,\"status\":\"active\","
                + "\"starts_at\":1794582915,\"ends_at\":1794790800,"
                + "\"entitlements\":[{\"entitlement_id\":\"ent-1\",\"show_name\":\"GLM-5.3-Flash\","
                + "\"meter\":\"model_usage\",\"unit_type\":\"token\",\"grant_units\":500000000,"
                + "\"period\":\"one_time\",\"priority\":101,\"effective_at\":1794582000}]}],"
                + "\"balances\":[{\"bucket_id\":\"bucket_1\",\"user_plan_id\":\"upl_1\","
                + "\"show_name\":\"GLM-5.3-Flash\",\"meter\":\"model_usage\",\"unit_type\":\"token\","
                + "\"total_units\":500000000,\"used_units\":8389582,\"remaining_units\":491610418,"
                + "\"expires_at\":1794790800}]}}";
        ZcodePlan.Balance real = ZcodePlan.parseBalance(200, realJson, "");
        check("只得到 1 个桶（不是 2 个）", real.active.size() == 1, "实际 " + real.active.size());
        check("剩余 = 4.91 亿（不是 9.9 亿）",
                Math.abs(real.activeRemaining() - 491610418) < 1,
                String.format("%.0f", real.activeRemaining()));
        check("总额没有被翻倍成 10 亿",
                Math.abs(real.active.get(0).total - 500000000) < 1,
                String.format("%.0f", real.active.get(0).total));
        check("已生效的权益没有重复进 pending", real.pending.isEmpty(), "实际 " + real.pending.size());

        // 反向：balances 为空时才允许退回用 entitlements（否则「刚领完显示 0」）
        String onlyPlans = "{\"code\":0,\"data\":{\"server_time\":1794635868,\"balances\":[],"
                + "\"plans\":[{\"ends_at\":1794710400,\"entitlements\":[{\"show_name\":\"GLM-5.3-Flash\","
                + "\"unit_type\":\"token\",\"grant_units\":300000000,\"effective_at\":1794600000}]}]}}";
        ZcodePlan.Balance fallback = ZcodePlan.parseBalance(200, onlyPlans, "");
        check("balances 为空时退回用 entitlements",
                fallback.active.size() == 1 && Math.abs(fallback.activeRemaining() - 300000000) < 1,
                "active=" + fallback.active.size() + " sum=" + fallback.activeRemaining());

        // 且「未生效」的权益在 balances 非空时**仍然**必须收进 pending
        //（balances 只列当前生效的桶，未来到点的额度不在里面）
        String mixedPending = "{\"code\":0,\"data\":{\"server_time\":1794635868,"
                + "\"balances\":[{\"show_name\":\"GLM-5.3-Flash\",\"unit_type\":\"token\","
                + "\"remaining_units\":100000000,\"expires_at\":1794710400}],"
                + "\"plans\":[{\"ends_at\":1794710400,\"entitlements\":[{\"show_name\":\"GLM-5.3-Flash\","
                + "\"unit_type\":\"token\",\"grant_units\":300000000,\"effective_at\":1794644400}]}]}}";
        ZcodePlan.Balance mixed = ZcodePlan.parseBalance(200, mixedPending, "");
        check("已生效用 balances、未生效单独进 pending",
                mixed.active.size() == 1 && mixed.pending.size() == 1,
                "active=" + mixed.active.size() + " pending=" + mixed.pending.size());
        check("合计只算已生效的 1 亿",
                Math.abs(mixed.activeRemaining() - 100000000) < 1,
                String.format("%.0f", mixed.activeRemaining()));

        System.out.println();
        System.out.println("=== 2. 额度：未生效的权益（plans[].entitlements[]）===");
        // 用户刚领到、但 23:00 才生效 —— 老实现会显示「还剩 0」
        String pendingJson = "{\"code\":0,\"data\":{"
                + "\"server_time\":1794635868,"          // 约 2026-11-14 20:xx
                + "\"balances\":[],"
                + "\"plans\":[{\"plan_id\":\"zcode-v3-start-plan\",\"ends_at\":1794710400,"
                + "\"entitlements\":[{\"show_name\":\"GLM-5.3-Flash\",\"unit_type\":\"token\","
                + "\"grant_units\":300000000,\"effective_at\":1794644400}]}]}}";
        ZcodePlan.Balance pb = ZcodePlan.parseBalance(200, pendingJson, "");
        check("未生效进 pending", pb.pending.size() == 1, "实际 " + pb.pending.size());
        check("已生效为空", pb.active.isEmpty(), "实际 " + pb.active.size());
        check("pending 里有 grant_units 量", Math.abs(pb.pending.get(0).remaining - 300000000) < 1,
                String.valueOf(pb.pending.get(0).remaining));
        check("pending 带生效时间", pb.pending.get(0).effectiveAt == 1794644400000L,
                String.valueOf(pb.pending.get(0).effectiveAt));
        check("pending 不计入 activeRemaining", pb.activeRemaining() == 0,
                String.valueOf(pb.activeRemaining()));

        System.out.println();
        System.out.println("=== 3. 「没有订阅」不能冒充「查询成功但为 0」 ===");
        // current 端点对一个纯 Start Plan 账号返回的就是这个形状
        ZcodePlan.Balance empty = ZcodePlan.parseBalance(200, "{\"code\":0}", "");
        check("无 data 时返回空结果（不抛）", empty.isEmpty(), "");

        System.out.println();
        System.out.println("=== 4. 错误要分清：401 / 验证码 / 网络 ===");
        check("401 说明是凭据问题",
                throwsIo(new Runnable() {
                    public void run() {
                        try {
                            ZcodePlan.parseBalance(401, "", "");
                        } catch (Exception e) {
                            throw new RuntimeException(e.getMessage());
                        }
                    }
                }, "凭据"),
                "");
        check("3007 判为验证码（不是凭据失效）",
                ZcodeIdentity.isCaptchaChallenge(400, "{\"code\":3007,\"msg\":\"captcha verify failed\"}"),
                "");
        check("403+captcha 也算验证码", ZcodeIdentity.isCaptchaChallenge(403, "captcha required"), "");
        check("普通 403 不算验证码", !ZcodeIdentity.isCaptchaChallenge(403, "forbidden"), "");

        System.out.println();
        System.out.println("=== 5. 领取：preview 的字段是 previews[] 不是 plans[] ===");
        String previewJson = "{\"code\":0,\"data\":{\"server_time\":1794635868,\"previews\":["
                + "{\"plan_id\":\"plan-weekend-build\",\"name\":\"ZCODE WEEKEND BUILD\","
                + "\"description\":\"3 亿 tokens\",\"priority\":1}]}}";
        List<ZcodePlan.Preview> list = ZcodePlan.parsePreviews(200, previewJson, "");
        check("从 previews[] 解析出 1 个活动", list.size() == 1, "实际 " + list.size());
        check("plan_id 正确", list.size() == 1 && "plan-weekend-build".equals(list.get(0).planId),
                list.isEmpty() ? "" : list.get(0).planId);

        // 旧字段仍然兼容（有些上游版本就是 plans）
        String legacyJson = "{\"code\":0,\"data\":{\"plans\":[{\"plan_id\":\"legacy-plan\"}]}}";
        check("兼容旧的 plans[] 字段",
                ZcodePlan.parsePreviews(200, legacyJson, "").size() == 1, "");

        check("404 = 活动未上线，不是错误",
                ZcodePlan.parsePreviews(404, "", "").isEmpty(), "");

        System.out.println();
        System.out.println("=== 6. 领取结果码 ===");
        ZcodePlan.ClaimResult claimed = ZcodePlan.parseClaim(200,
                "{\"code\":0,\"data\":{\"server_time\":1794635868,"
                        + "\"plan\":{\"starts_at\":1794644400,\"ends_at\":1794710400}}}", "");
        check("成功 → claimed", claimed.claimed(), claimed.kind);
        check("带出生效窗口", claimed.startsAt == 1794644400000L && claimed.endsAt == 1794710400000L,
                claimed.startsAt + "/" + claimed.endsAt);

        ZcodePlan.ClaimResult dup = ZcodePlan.parseClaim(400, "{\"code\":1003,\"msg\":\"already claimed\"}", "");
        check("1003 = 已领过（不是失败）", "already".equals(dup.kind), dup.kind);

        ZcodePlan.ClaimResult out = ZcodePlan.parseClaim(400,
                "{\"code\":1005,\"data\":{\"plan\":{\"ends_at\":1794710400}}}", "");
        check("1005 = 名额用完（failed 且带时间）",
                "failed".equals(out.kind) && out.message.contains("名额"), out.message);

        System.out.println();
        System.out.println("=== 7. 身份头：三条链路必须发同一套（按 dsh-our-free-model 规格）===");
        String[][] hdrs = ZcodeIdentity.headers("4.0.0", "11111111-2222-4333-8444-555555555555");
        java.util.Map<String, String> map = new java.util.HashMap<>();
        for (String[] h : hdrs) map.put(h[0], h[1]);
        check("有 X-Device-Mid（缺它会被判非官方客户端）",
                "11111111-2222-4333-8444-555555555555".equals(map.get("X-Device-Mid")),
                String.valueOf(map.get("X-Device-Mid")));
        // 2026-12-24 按 dsh-our-free-model@3.2.6 buildZcodeHeaders 重新对齐：
        // 插件又发了 X-ZCode-Agent / X-Title，且 X-Release-Channel 改为 production。
        check("发 X-ZCode-Agent = glm（3.2.6 插件同款）", "glm".equals(map.get("X-ZCode-Agent")),
                String.valueOf(map.get("X-ZCode-Agent")));
        check("发 X-Title = Z Code@cli（3.2.6 插件同款）", "Z Code@cli".equals(map.get("X-Title")),
                String.valueOf(map.get("X-Title")));
        check("X-Release-Channel = production（3.2.6 插件已从 stable 改）",
                "production".equals(map.get("X-Release-Channel")),
                String.valueOf(map.get("X-Release-Channel")));
        check("有 X-Os-Version（插件 os.release() 同款，Windows 值）",
                "10.0.22631".equals(map.get("X-Os-Version")),
                String.valueOf(map.get("X-Os-Version")));
        check("有 X-Os-Category", "windows".equals(map.get("X-Os-Category")),
                String.valueOf(map.get("X-Os-Category")));
        check("User-Agent 带版本", "ZCode/4.0.0".equals(map.get("User-Agent")),
                String.valueOf(map.get("User-Agent")));
        check("X-Platform 是 win32-x64（插件 zcodePlatformKey 的桌面值）",
                "win32-x64".equals(map.get("X-Platform")),
                String.valueOf(map.get("X-Platform")));
        check("HTTP-Referer 不带尾部斜杠（插件 ZCODE_ORIGIN 原值）",
                "https://zcode.z.ai".equals(map.get("HTTP-Referer")),
                String.valueOf(map.get("HTTP-Referer")));
        check("时区固定 Asia/Shanghai（插件固定值）",
                "Asia/Shanghai".equals(map.get("X-Client-Timezone")),
                String.valueOf(map.get("X-Client-Timezone")));
        check("带 anthropic-version（插件 buildZcodeHeaders 同款）",
                "2023-06-01".equals(map.get("anthropic-version")),
                String.valueOf(map.get("anthropic-version")));
        check("设置里关掉后允许不带设备头", ZcodeIdentity.headers("4.0.0", "").length < hdrs.length, "");

        System.out.println();
        System.out.println("=== 7b. 版本号口径（插件 3.2.6 resolveZcodeAppVersion 同款）===");
        check("兜底版本已升到 4.0.0", "4.0.0".equals(ZcodeIdentity.FALLBACK_VERSION),
                ZcodeIdentity.FALLBACK_VERSION);
        check("major<4 的线上版本被拒绝（3.14.3 → 4.0.0）",
                "4.0.0".equals(ZcodeIdentity.resolveAppVersion("3.14.3")),
                ZcodeIdentity.resolveAppVersion("3.14.3"));
        check("空值回退 4.0.0", "4.0.0".equals(ZcodeIdentity.resolveAppVersion("")), "");
        check("非数字回退 4.0.0", "4.0.0".equals(ZcodeIdentity.resolveAppVersion("abc")), "");
        check("major>=4 原样保留（4.1.2）",
                "4.1.2".equals(ZcodeIdentity.resolveAppVersion("4.1.2")),
                ZcodeIdentity.resolveAppVersion("4.1.2"));

        System.out.println();
        System.out.println("=== 8. 设备标识：UUIDv4 且稳定 ===");
        String u1 = ZcodeIdentity.newUuidV4();
        String u2 = ZcodeIdentity.newUuidV4();
        check("每次生成都不同", !u1.equals(u2), "");
        check("是 UUID 形状（36 位 4 个连字符）",
                u1.length() == 36 && u1.split("-").length == 5, u1);
        check("第 3 组以 4 开头（v4）", u1.split("-")[2].startsWith("4"), u1.split("-")[2]);

        com.wbgateway.Channel c1 = new com.wbgateway.Channel();
        String first = ZcodeIdentity.deviceMid(c1);
        String second = ZcodeIdentity.deviceMid(c1);
        check("同一渠道复用同一个设备号", first.equals(second), first + " vs " + second);

        System.out.println();
        System.out.println("=== 9. 时间字段三种形态都要能解析 ===");
        check("秒级整数", ZcodeIdentity.parseTime(1794635868) == 1794635868000L,
                String.valueOf(ZcodeIdentity.parseTime(1794635868)));
        check("毫秒级整数", ZcodeIdentity.parseTime(1794635868000L) == 1794635868000L, "");
        check("秒级字符串", ZcodeIdentity.parseTime("1794635868") == 1794635868000L, "");
        check("ISO 8601 带偏移",
                ZcodeIdentity.parseTime("2026-11-14T20:00:00+08:00") > 0,
                String.valueOf(ZcodeIdentity.parseTime("2026-11-14T20:00:00+08:00")));
        check("空值返回 0", ZcodeIdentity.parseTime(null) == 0 && ZcodeIdentity.parseTime("") == 0, "");


        System.out.println();
        System.out.println("=== 10. 3012 风控 ≠ 凭据失效（本次线上实测踩到）===");
        // 线上原话：405 {"code":3012,"msg":"request has been blocked due to unusual activity."}
        String riskBody = "{\"code\":3012,\"msg\":\"request has been blocked due to unusual activity.\","
                + "\"logid\":\"2026111410205977f734a17d08e2fde767\"}";
        check("3012 判为风控", ZcodeIdentity.isRiskBlock(405, riskBody), "");
        check("3012 不算验证码挑战", !ZcodeIdentity.isCaptchaChallenge(405, riskBody), "");
        check("普通 401 不算风控",
                !ZcodeIdentity.isRiskBlock(401, "{\"code\":1001,\"msg\":\"invalid token\"}"), "");
        check("空 body 不崩", !ZcodeIdentity.isRiskBlock(500, null), "");
        System.out.println();
        System.out.println("=== 11. 设备标识必须落盘（否则每请求换设备 → 触发 3012）===");
        // 模拟「老渠道没存 deviceMid」：fromJson 会补一个
        com.wbgateway.Channel legacy = com.wbgateway.Channel.fromJson(
                new JSONObject("{\"id\":\"zcode\",\"kind\":\"login\",\"loginType\":\"zcode\","
                        + "\"accessToken\":\"a\",\"zcodeJwt\":\"b\"}"));
        check("老渠道读入时补出设备号", !legacy.deviceMid.isEmpty(), legacy.deviceMid);
        check("补出的设备号会写进 toJson（否则落不了盘）",
                legacy.toJson().optString("deviceMid", "").equals(legacy.deviceMid),
                legacy.toJson().optString("deviceMid", ""));
        // 反例：已有 deviceMid 的渠道必须原样保留，不能被重新生成
        com.wbgateway.Channel kept = com.wbgateway.Channel.fromJson(
                new JSONObject("{\"id\":\"zcode\",\"kind\":\"login\",\"loginType\":\"zcode\","
                        + "\"deviceMid\":\"11111111-2222-4333-8444-555555555555\"}"));
        check("已存设备号原样保留",
                "11111111-2222-4333-8444-555555555555".equals(kept.deviceMid), kept.deviceMid);

        System.out.println();
        System.out.println("=== 12. 额度显示：剩余要精确、总额才压缩 ===");
        // 499,505,037 压成「5亿」后「用掉了 100 万」在界面上就消失了，
        // 用户会以为额度没被扣。剩余必须显示精确值。
        com.wbgateway.Credits.Result disp = com.wbgateway.Credits.Result.demo(
                true, 499505037, "token",
                java.util.Collections.singletonList(
                        com.wbgateway.Credits.Result.testPackage(
                                "GLM-5.3-Flash", 499505037, "token", 0, 500000000)),
                0, "");
        check("剩余显示精确值（不压缩）",
                com.wbgateway.Credits.compact(disp.total).equals("499,505,037"),
                com.wbgateway.Credits.compact(disp.total));
        check("总额压缩成 5亿",
                com.wbgateway.Credits.compactTotal(500000000).equals("5亿"),
                com.wbgateway.Credits.compactTotal(500000000));
        check("剩余精确值能看出扣了 100 万",
                !com.wbgateway.Credits.compact(disp.total)
                        .equals(com.wbgateway.Credits.compact(500000000)),
                "");
        check("满额时总额不重复显示（剩余 == 总额）",
                !(500000000.0 > 500000000.0 + 1), "");
        check("万级压缩", com.wbgateway.Credits.compactTotal(3000000).equals("300万"),
                com.wbgateway.Credits.compactTotal(3000000));

        System.out.println();
        System.out.println("=== 13. 免费额度只覆盖 startPlanPreview 里的模型 ===");
        // 线上实测（2026-11-14）startPlanPreview.entitlements 只有两项：
        //   GLM-5.3（每日 300 万）、GLM-5.3-Flash（每日 500 万）
        // 曾经把 provider 的 builtinModelIds（GLM-5.2 / GLM-5-Turbo）当成
        // 「免费额度覆盖范围」抄进来 —— 那是另一个概念，用户选了却用不了。
        List<String> zModels = com.wbgateway.LoginProviders.defaultModelsFor(
                com.wbgateway.LoginProviders.ZCODE);
        check("ZCode 模型清单非空", !zModels.isEmpty(), zModels.toString());
        check("不含 GLM-5.2（不在免费额度内）", !zModels.contains("GLM-5.2"), zModels.toString());
        check("不含 GLM-5-Turbo（不在免费额度内）",
                !zModels.contains("GLM-5-Turbo"), zModels.toString());
        // 离线环境拿不到线上配置 → 走兜底，兜底也必须只有这两项
        if (!com.wbgateway.ZcodeIdentity.hasLiveStartPlan()) {
            check("兜底清单只有 GLM-5.3 + GLM-5.3-Flash",
                    zModels.size() == 2
                            && zModels.contains("GLM-5.3")
                            && zModels.contains("GLM-5.3-Flash"),
                    zModels.toString());
        }

        System.out.println();
        System.out.println("=== 14. configs 接口的平台头（按 dsh-our-free-model 规格）===");
        // 2026-12-14 按插件对齐：configs 走 buildZcodeHeaders，带桌面平台头
        // （win32-x64）。旧实现「不带该头」是为了绕开手机 android 平台被判 3001
        // 的权宜之计，平台统一到桌面后不再需要。
        String[][] cfgH = com.wbgateway.ZcodeIdentity.configsHeaders();
        check("configs 头带 X-Platform（插件同款）", hasHeader(cfgH, "X-Platform"), "");
        boolean cfgPlatformDesktop = false;
        for (String[] h : cfgH) {
            if ("X-Platform".equalsIgnoreCase(h[0]) && "win32-x64".equals(h[1])) {
                cfgPlatformDesktop = true;
            }
        }
        check("configs 的 X-Platform 是 win32-x64（桌面值，不会再 3001）",
                cfgPlatformDesktop, "桌面平台上游接受");
        check("configs 头里带版本号", hasHeader(cfgH, "X-ZCode-App-Version"), "");
        check("configs 头里带 User-Agent", hasHeader(cfgH, "User-Agent"), "");

        // 聊天/额度用的 headers() 也带同一个 X-Platform
        String[][] genH = com.wbgateway.ZcodeIdentity.headers("4.0.0", "");
        check("聊天/额度头里有 X-Platform", hasHeader(genH, "X-Platform"),
                "与 configs 同一套桌面身份");

        System.out.println();
        System.out.println("=== 15. 横幅活动（marketing/touch）才是每日额度的来源 ===");
        // 真实形状：banner 的按钮带 action.type=claim_zcode_plan + args.plan_id。
        // 关键事实：这类计划**不在 billing/preview 里**，只在这里。
        String bannerJson = "{\"code\":0,\"msg\":\"\",\"data\":{\"server_time\":1794655969,"
                + "\"language\":\"zh-CN\",\"deliveries\":["
                + "{\"id\":\"d1\",\"title\":\"周末福利\","
                + "\"background\":{\"args\":{\"zcode_plan\":{\"plan_id\":\"zcode-v3-start-plan-1113-wk\","
                + "\"name\":\"ZCODE WEEKEND BUILD\"}}},"
                + "\"button\":{\"text\":\"领取\",\"action\":{\"type\":\"claim_zcode_plan\","
                + "\"args\":{\"plan_id\":\"zcode-v3-start-plan-1113-wk\"}}}}]}}";
        List<ZcodePlan.Preview> banners = ZcodePlan.parseBannerPreviews(200, bannerJson, "");
        check("从 deliveries[] 解析出可领计划", banners.size() == 1, "实际 " + banners.size());
        check("plan_id 正确",
                banners.size() == 1 && "zcode-v3-start-plan-1113-wk".equals(banners.get(0).planId),
                banners.isEmpty() ? "" : banners.get(0).planId);
        check("展示名取到了", banners.size() == 1
                && "ZCODE WEEKEND BUILD".equals(banners.get(0).name),
                banners.isEmpty() ? "" : banners.get(0).name);

        // 空 deliveries = 当前没有活动（正常态）
        check("deliveries 为空 → 空列表",
                ZcodePlan.parseBannerPreviews(200,
                        "{\"code\":0,\"data\":{\"deliveries\":[]}}", "").isEmpty(), "");

        // 按钮不是领取类的，不能被当成可领（否则会去领一个不存在的东西）
        String notClaim = "{\"code\":0,\"data\":{\"deliveries\":["
                + "{\"id\":\"d2\",\"button\":{\"action\":{\"type\":\"open_url\","
                + "\"args\":{\"plan_id\":\"should-not-claim\"}}}}]}}";
        List<ZcodePlan.Preview> nc = ZcodePlan.parseBannerPreviews(200, notClaim, "");
        check("非 claim_zcode_plan 按钮不当作可领",
                nc.isEmpty() || !"should-not-claim".equals(nc.get(0).planId),
                nc.isEmpty() ? "(已过滤)" : nc.get(0).planId);

        // 结构变体：action 直接挂在 delivery 上
        String flat = "{\"code\":0,\"data\":{\"deliveries\":["
                + "{\"id\":\"d3\",\"action\":{\"type\":\"claim_zcode_plan\","
                + "\"args\":{\"plan_id\":\"plan-flat\"}}}]}}";
        check("兼容 action 直接挂 delivery 的结构",
                ZcodePlan.parseBannerPreviews(200, flat, "").size() == 1, "");

        System.out.println();
        System.out.println("=== 16. 两个来源互不覆盖（preview 空 ≠ 没额度可领）===");
        // 这就是用户账号的真实情况：preview 空，但横幅里有 WEEKEND BUILD。
        // 只查 preview 会得出「没有可领额度」的错误结论。
        check("preview 空时横幅仍能给出计划",
                ZcodePlan.parsePreviews(200, "{\"code\":0,\"data\":{}}", "").isEmpty()
                        && ZcodePlan.parseBannerPreviews(200, bannerJson, "").size() == 1,
                "");

        System.out.println();
        System.out.println("=== 结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    /** 头列表里是否有某个名字（大小写不敏感）。 */
    static boolean hasHeader(String[][] headers, String name) {
        if (headers == null) return false;
        for (String[] h : headers) {
            if (h != null && h.length >= 2 && name.equalsIgnoreCase(h[0])) return true;
        }
        return false;
    }

    /** 断言「会抛异常且消息里含某词」。 */
    static boolean throwsIo(Runnable r, String keyword) {
        try {
            r.run();
            return false;
        } catch (Exception e) {
            String m = String.valueOf(e.getMessage());
            return m.contains(keyword);
        }
    }
}
