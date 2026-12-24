import com.wbgateway.Channel;
import com.wbgateway.Gateway;
import com.wbgateway.LoginProviders;
import com.wbgateway.RiskGuard;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 反封号引擎（RiskGuard）的离线验证。
 *
 * <h3>为什么这个文件单独存在</h3>
 *
 * 风控逻辑错了**在界面上完全看不出来**：网关照常转发、客户端照常出字，
 * 直到账号被封才发现「冷却根本没生效」。所以这里必须把三件事都钉死：
 * <ol>
 *   <li>识别：什么是风控、什么是限流、什么是「凭据过期」（不能混为一谈）；</li>
 *   <li>策略：每个渠道的间隔 / 并发 / 上限是否按预期派生；</li>
 *   <li>闸门：触发风控后**第二个请求必须一个字节都不发上游**，
 *       直接回 429 + Retry-After —— 这是「反封号」真正起作用的地方。</li>
 * </ol>
 *
 * <p>第三项用真实 HTTP 做端到端验证：本地起一个假上游（回 3012），
 * 再起一个真 Gateway，数一数它到底被打了几次。
 */
public class VerifyGuard {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        pure();
        policy();
        engine();
        marking();
        persistence();
        endToEnd();

        System.out.println();
        System.out.println("=== 反封号： " + passed + " PASS / " + failed + " FAIL ===");
        if (failed > 0) System.exit(1);
    }

    // -----------------------------------------------------------------------
    // 1. 纯函数：风险识别 / 冷却阶梯 / 时间文案
    // -----------------------------------------------------------------------

    private static void pure() {
        System.out.println("=== 1. 风险识别 ===");
        check("3012 + unusual activity 判为风控",
                RiskGuard.classify(405, "{\"code\":3012,\"msg\":\"request has been blocked due to unusual activity.\"}")
                        == RiskGuard.KIND_RISK, "");
        check("200 体内的风控文案也认（伪成功）",
                RiskGuard.classify(200, "event: error\ndata: {\"msg\":\"abnormal activity detected\"}")
                        == RiskGuard.KIND_RISK, "");
        check("captcha 挑战归类为风控（继续重试只会升级）",
                RiskGuard.classify(403, "{\"msg\":\"captcha verification required\"}") == RiskGuard.KIND_RISK, "");
        check("429 判为限流", RiskGuard.classify(429, "{}") == RiskGuard.KIND_RATE_LIMIT, "");
        check("too many requests 判为限流",
                RiskGuard.classify(200, "Too Many Requests") == RiskGuard.KIND_RATE_LIMIT, "");
        check("11128 request illegal 不算风控（改配置才有用）",
                RiskGuard.classify(400, "{\"code\":11128,\"msg\":\"request illegal\"}")
                        == RiskGuard.KIND_CONFIG, "");
        check("401 判为凭据（不该冷却）",
                RiskGuard.classify(401, "{\"msg\":\"invalid token\"}") == RiskGuard.KIND_AUTH, "");
        check("500 判为上游服务异常",
                RiskGuard.classify(500, "internal error") == RiskGuard.KIND_SERVER, "");
        check("普通成功响应不是风险", RiskGuard.classify(200, "{\"ok\":true}") == RiskGuard.KIND_NONE, "");
        // WorkBuddy 6004：模型级频率限制（dsh-connect-workbuddy 5.43.0 归为 soft_rate/429），
        // 不是额度耗尽、更不是凭据失效 —— 必须走限流冷却而不是让用户重登。
        check("WorkBuddy 6004 频率限制判为限流（不是额度/凭据）",
                RiskGuard.classify(429, "{\"code\":6004,\"msg\":\"您的使用量已超出频率限制，将在 2026-09-30 02:30:30 UTC+8 重置，您也可以切换其他模型继续使用。\"}")
                        == RiskGuard.KIND_RATE_LIMIT, "");
        check("6004 中文频率限制文案即使非 429 也判为限流",
                RiskGuard.classify(400, "{\"code\":6004,\"msg\":\"您的使用量已超出频率限制\"}")
                        == RiskGuard.KIND_RATE_LIMIT, "");

        System.out.println("=== 2. 冷却阶梯与 Retry-After ===");
        RiskGuard.Policy p = new RiskGuard.Policy();
        p.cooldownBaseMs = 60_000;
        p.cooldownCapMs = 600_000;
        check("第 1 次 = 基准", RiskGuard.cooldownFor(1, p) == 60_000, String.valueOf(RiskGuard.cooldownFor(1, p)));
        check("第 2 次 = 3 倍", RiskGuard.cooldownFor(2, p) == 180_000, "");
        check("第 3 次 = 9 倍", RiskGuard.cooldownFor(3, p) == 540_000, "");
        check("第 4 次封顶", RiskGuard.cooldownFor(4, p) == 600_000, "");
        check("Retry-After 秒数", RiskGuard.parseRetryAfter("120") == 120_000, "");
        check("Retry-After 非法值返回 0", RiskGuard.parseRetryAfter("soon") == 0, "");
        check("Retry-After 负数返回 0", RiskGuard.parseRetryAfter("-5") == 0, "");
        check("人话：秒", "45 秒".equals(RiskGuard.humanWait(45_000)), RiskGuard.humanWait(45_000));
        check("人话：分秒", "1 分 30 秒".equals(RiskGuard.humanWait(90_000)), RiskGuard.humanWait(90_000));
        check("人话：小时", RiskGuard.humanWait(3_600_000).startsWith("1 小时"),
                RiskGuard.humanWait(3_600_000));
    }

    // -----------------------------------------------------------------------
    // 2. 策略派生
    // -----------------------------------------------------------------------

    private static void policy() {
        System.out.println("=== 3. 每渠道策略（档位 / 覆盖 / 上限）===");
        RiskGuard.Config cfg = new RiskGuard.Config();   // 默认 balanced

        Channel proxy = proxyChannel("p", 1);
        RiskGuard.Policy pp = RiskGuard.policyFor(cfg, proxy);
        check("代理型不限制间隔（不拖慢正常使用）", pp.gapMs == 0, String.valueOf(pp.gapMs));
        check("代理型并发 4", pp.maxConcurrent == 4, String.valueOf(pp.maxConcurrent));
        check("代理型每日上限 2000", pp.dailyCap == 2000, String.valueOf(pp.dailyCap));

        Channel zcode = loginChannel("z", LoginProviders.ZCODE);
        RiskGuard.Policy zp = RiskGuard.policyFor(cfg, zcode);
        check("ZCode 间隔 3.2 秒（最敏感）", zp.gapMs == 3_200, String.valueOf(zp.gapMs));
        check("ZCode 并发 2", zp.maxConcurrent == 2, String.valueOf(zp.maxConcurrent));
        check("ZCode 每日上限 260", zp.dailyCap == 260, String.valueOf(zp.dailyCap));

        Channel wb = loginChannel("w", LoginProviders.WB_INTL);
        check("WorkBuddy 间隔 2.6 秒", RiskGuard.policyFor(cfg, wb).gapMs == 2_600, "");

        RiskGuard.Config strict = new RiskGuard.Config();
        strict.mode = RiskGuard.MODE_CONSERVATIVE;
        RiskGuard.Policy sp = RiskGuard.policyFor(strict, zcode);
        check("保守：间隔翻倍", sp.gapMs == 6_400, String.valueOf(sp.gapMs));
        check("保守：并发降到 1", sp.maxConcurrent == 1, String.valueOf(sp.maxConcurrent));
        check("保守：每日上限收紧", sp.dailyCap < 260, String.valueOf(sp.dailyCap));

        RiskGuard.Config off = new RiskGuard.Config();
        off.mode = RiskGuard.MODE_OFF;
        RiskGuard.Policy op = RiskGuard.policyFor(off, zcode);
        check("关闭档位时不做任何限制", !op.enabled && op.gapMs == 0 && op.dailyCap == 0, "");

        zcode.guardLevel = RiskGuard.LEVEL_OFF;
        check("单渠道关闭优先于全局", !RiskGuard.policyFor(cfg, zcode).enabled, "");
        zcode.guardLevel = RiskGuard.LEVEL_RELAXED;
        RiskGuard.Policy rp = RiskGuard.policyFor(cfg, zcode);
        check("单渠道宽松：间隔减半", rp.gapMs == 1_600, String.valueOf(rp.gapMs));
        zcode.guardLevel = "";
        zcode.guardDailyCap = 50;
        check("单渠道自定义上限生效", RiskGuard.policyFor(cfg, zcode).dailyCap == 50, "");
        zcode.guardDailyCap = -1;
        check("单渠道 -1 = 不限", RiskGuard.policyFor(cfg, zcode).dailyCap == 0, "");

        RiskGuard.Config rot = new RiskGuard.Config();
        rot.rotateKeys = false;
        check("Key 轮换可关闭", !RiskGuard.policyFor(rot, proxy).rotateKeys, "");
    }

    // -----------------------------------------------------------------------
    // 3. 运行时引擎：准入 / 冷却 / 上限 / 轮换 / 暂停
    // -----------------------------------------------------------------------

    private static void engine() {
        System.out.println("=== 4. 准入与冷却 ===");
        MemStore store = new MemStore();
        RiskGuard g = new RiskGuard(store);
        Channel proxy = proxyChannel("p", 1);
        store.channels.add(proxy);

        RiskGuard.Decision d1 = g.enter(proxy);
        check("空闲时立即放行", d1.allowed, d1.message);
        g.exit(proxy);
        check("请求计数 +1", g.status(proxy).requestsToday == 1, "");

        // 预置冷却：模拟「上次已被风控」
        long until = System.currentTimeMillis() + 60_000;
        store.state = stateWithCooldown("p", until);
        RiskGuard g2 = new RiskGuard(store);
        RiskGuard.Decision d2 = g2.enter(proxy);
        check("冷却中拒绝", !d2.allowed, "");
        check("拒绝带 Retry-After", d2.retryAfterMs > 30_000, String.valueOf(d2.retryAfterMs));
        check("拒绝话术说明是冷却", d2.message.contains("冷却"), d2.message);
        check("状态快照标为冷却", g2.status(proxy).cooling, "");

        g2.resume(proxy);
        check("手动恢复后放行", g2.enter(proxy).allowed, "");

        System.out.println("=== 5. 每日上限 ===");
        MemStore capStore = new MemStore();
        Channel capped = proxyChannel("c", 1);
        capped.guardDailyCap = 1;
        capStore.channels.add(capped);
        RiskGuard gc = new RiskGuard(capStore);
        check("第一次放行", gc.enter(capped).allowed, "");
        gc.exit(capped);
        RiskGuard.Decision capDecision = gc.enter(capped);
        check("超过每日上限拒绝", !capDecision.allowed, "");
        check("上限话术可执行", capDecision.message.contains("上限"), capDecision.message);
        check("上限状态展示正确", gc.status(capped).dailyCap == 1, "");

        System.out.println("=== 6. 上游结果回填 ===");
        MemStore riskStore = new MemStore();
        Channel riskCh = loginChannel("r", LoginProviders.QODER);
        riskStore.channels.add(riskCh);
        RiskGuard gr = new RiskGuard(riskStore);
        RiskGuard.Event ev = gr.onUpstream(riskCh, 429, "too many requests", "3");
        check("429 产生事件", ev != null && ev.kind == RiskGuard.KIND_RATE_LIMIT, ev == null ? "null" : ev.text);
        check("429 进入冷却", gr.status(riskCh).cooling, "");
        check("冷却至少采信 Retry-After", gr.status(riskCh).remainingMs() >= 2_000, "");
        check("冷却中聊天被拦", !gr.enter(riskCh).allowed, "");
        check("事件里写明冷却时长", ev != null && ev.text.contains("冷却"), ev == null ? "" : ev.text);

        RiskGuard.Event authEv = gr.onUpstream(riskCh, 401, "{\"msg\":\"invalid token\"}", null);
        check("401 不冷却（重登后应立刻可用）", authEv == null, "");
        check("401 记录原因", gr.status(riskCh).lastRiskText.contains("凭据"), gr.status(riskCh).lastRiskText);

        System.out.println("=== 7. 多 Key 轮换 ===");
        MemStore rotStore = new MemStore();
        Channel multi = proxyChannel("m", 2);
        rotStore.channels.add(multi);
        RiskGuard grot = new RiskGuard(rotStore);
        check("初始用第 1 个 Key", grot.keyIndex(multi) == 0, String.valueOf(grot.keyIndex(multi)));
        RiskGuard.Event rotEv = grot.onUpstream(multi, 429, "rate limit", "1");
        check("限流后换下一个 Key", grot.keyIndex(multi) == 1, String.valueOf(grot.keyIndex(multi)));
        check("轮换事件说明切换", rotEv != null && rotEv.text.contains("切换"), rotEv == null ? "" : rotEv.text);
        check("换 Key 后不整体冷却", !grot.status(multi).cooling, "");

        System.out.println("=== 8. 手动暂停 / 恢复 ===");
        MemStore pauseStore = new MemStore();
        Channel pauseCh = proxyChannel("q", 1);
        pauseStore.channels.add(pauseCh);
        RiskGuard gp = new RiskGuard(pauseStore);
        gp.pause(pauseCh, 60_000, "手动暂停");
        check("暂停后拒绝", !gp.enter(pauseCh).allowed, "");
        check("状态标为暂停", gp.status(pauseCh).paused, "");
        gp.resume(pauseCh);
        check("恢复后放行", gp.enter(pauseCh).allowed, "");
    }

    // -----------------------------------------------------------------------
    // 3b. 非聊天路径的失败回填（markFailure / statusFromMessage）
    //
    // 签到 / 查额度 / 刷模型 / token 续期撞到的风控，必须让整个渠道冷却 ——
    // 否则「签到被 3012 拦了、聊天还在全速发」等于没保护。
    // 这些路径拿不到原始 HTTP 状态（错误已被包成一句人话），
    // 所以先从消息里还原状态码，再走同一套识别。
    // -----------------------------------------------------------------------

    private static void marking() {
        System.out.println("=== 8b. 失败消息 → 风控回填 ===");
        check("消息还原状态码：HTTP 429",
                RiskGuard.statusFromMessage("额度查询失败：HTTP 429：请求过于频繁") == 429, "");
        check("消息还原状态码：（HTTP 401）",
                RiskGuard.statusFromMessage("凭据无效或已过期（HTTP 401）") == 401, "");
        check("消息还原状态码：HTTP/1.1 503",
                RiskGuard.statusFromMessage("HTTP/1.1 503 Service Unavailable") == 503, "");
        check("本地原因不还原状态码", RiskGuard.statusFromMessage("网络不可达：timeout") == 0, "");
        check("null 消息返回 0", RiskGuard.statusFromMessage(null) == 0, "");
        check("2xx 状态码不在还原范围", RiskGuard.statusFromMessage("HTTP 204 No Content") == 0, "");

        MemStore rateStore = new MemStore();
        Channel rateCh = loginChannel("mk1", LoginProviders.ZCODE);
        rateStore.channels.add(rateCh);
        RiskGuard grate = new RiskGuard(rateStore);
        RiskGuard.Event rateEv = grate.markFailure(rateCh, "签到失败：HTTP 429：too many requests");
        check("markFailure 识别 429 → 冷却", rateEv != null && grate.status(rateCh).cooling,
                rateEv == null ? "null" : rateEv.text);

        MemStore captchaStore = new MemStore();
        Channel captchaCh = loginChannel("mk2", LoginProviders.ZCODE);
        captchaStore.channels.add(captchaCh);
        RiskGuard gcaptcha = new RiskGuard(captchaStore);
        // 消息里既有「人机验证」又有 HTTP 403 —— 风控词必须赢过状态码（403 单看是凭据问题）
        RiskGuard.Event captchaEv = gcaptcha.markFailure(captchaCh,
                "上游要求人机验证，请稍后重试（HTTP 403）");
        check("人机验证判为风控（词优先于状态码）",
                captchaEv != null && captchaEv.kind == RiskGuard.KIND_RISK,
                captchaEv == null ? "null" : captchaEv.text);
        check("风控进入冷却", gcaptcha.status(captchaCh).cooling, "");

        MemStore localStore = new MemStore();
        Channel localCh = loginChannel("mk3", LoginProviders.ZCODE);
        localStore.channels.add(localCh);
        RiskGuard glocal = new RiskGuard(localStore);
        check("本地原因（尚未登录）不产生事件",
                glocal.markFailure(localCh, "尚未登录") == null, "");
        check("本地原因不冷却", !glocal.status(localCh).cooling, "");
        check("本地原因不计风控次数", glocal.status(localCh).riskToday == 0, "");
    }

    // -----------------------------------------------------------------------
    // 4. 持久化：重启后冷却必须还在
    // -----------------------------------------------------------------------

    private static void persistence() {
        System.out.println("=== 9. 冷却跨重启 ===");
        MemStore store = new MemStore();
        Channel ch = loginChannel("z", LoginProviders.ZCODE);
        store.channels.add(ch);
        RiskGuard first = new RiskGuard(store);
        first.pause(ch, 90_000, "测试暂停");
        check("状态已写回存储", store.state.contains("pauseUntil"), store.state.substring(0, Math.min(120, store.state.length())));

        RiskGuard second = new RiskGuard(store);   // 模拟重开 App
        check("重启后仍处于暂停", second.status(ch).paused, "");
        check("重启后聊天仍被拦", !second.enter(ch).allowed, "");
        check("事件也保留", !second.recentEvents().isEmpty(), "");

        System.out.println("=== 10. 跨天重置 ===");
        MemStore dayStore = new MemStore();
        Channel dayCh = proxyChannel("d", 1);
        dayStore.channels.add(dayCh);
        dayStore.state = "{\"channels\":{\"d\":{\"day\":1,\"requestsToday\":999,\"riskToday\":7}}}";
        RiskGuard gd = new RiskGuard(dayStore);
        RiskGuard.Status st = gd.status(dayCh);
        check("昨天计数归零", st.requestsToday == 0, String.valueOf(st.requestsToday));
        check("昨天风控计数归零", st.riskToday == 0, String.valueOf(st.riskToday));
    }

    // -----------------------------------------------------------------------
    // 5. 端到端：真 Gateway + 假上游，验证「冷却期间一个字节都不发」
    // -----------------------------------------------------------------------

    private static void endToEnd() throws Exception {
        System.out.println("=== 11. 端到端：冷却闸门 ===");
        final AtomicInteger hits = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 18999), 0);
        upstream.createContext("/v1/chat/completions", (HttpExchange ex) -> {
            hits.incrementAndGet();
            drain(ex.getRequestBody());
            byte[] body = "{\"code\":3012,\"msg\":\"request has been blocked due to unusual activity.\"}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(405, body.length);
            OutputStream os = ex.getResponseBody();
            os.write(body);
            os.close();
        });
        upstream.start();

        MemStore store = new MemStore();
        store.port = 18899;
        Channel ch = proxyChannel("p", 1);
        ch.baseUrl = "http://127.0.0.1:18999/v1";
        store.channels.add(ch);

        Gateway gw = new Gateway(store, new QuietListener());
        try {
            gw.start();
            Resp first = post("http://127.0.0.1:18899/v1/chat/completions", "t", "p:m");
            check("风控错误回 429（不是 502，避免客户端立刻重试）", first.status == 429,
                    "HTTP " + first.status + " " + first.body);
            check("首次说明来自上游风控（含 3012/风控）",
                    first.body.contains("风控"), first.body);
            check("上游命中 1 次", hits.get() == 1, String.valueOf(hits.get()));

            Resp second = post("http://127.0.0.1:18899/v1/chat/completions", "t", "p:m");
            check("风控后第二个请求被网关拦下（429）", second.status == 429,
                    "HTTP " + second.status + " " + second.body);
            check("上游没有收到第二次请求", hits.get() == 1, String.valueOf(hits.get()));
            check("429 带 Retry-After", second.retryAfter != null && !second.retryAfter.isEmpty(),
                    String.valueOf(second.retryAfter));
            check("429 说明是风控冷却",
                    second.body.contains("冷却") || second.body.contains("风控"), second.body);

            RiskGuard.shared(store).resume(ch);
            Resp third = post("http://127.0.0.1:18899/v1/chat/completions", "t", "p:m");
            check("手动恢复后重新打到上游", third.status == 429 && hits.get() == 2,
                    "HTTP " + third.status + " hits=" + hits.get());
        } finally {
            try {
                gw.stop();
            } catch (Exception ignored) {
            }
            upstream.stop(0);
        }
    }

    // -----------------------------------------------------------------------
    // 工具
    // -----------------------------------------------------------------------

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed += 1;
            System.out.println("  PASS  " + name);
        } else {
            failed += 1;
            System.out.println("  FAIL  " + name + (detail == null || detail.isEmpty() ? "" : "  → " + detail));
        }
    }

    private static Channel proxyChannel(String id, int keys) {
        Channel c = new Channel(id, id, "http://127.0.0.1:1/v1");
        c.kind = Channel.KIND_PROXY;
        for (int i = 0; i < keys; i += 1) c.apiKeys.add("key-" + (i + 1));
        return c;
    }

    private static Channel loginChannel(String id, String loginType) {
        Channel c = new Channel();
        c.id = id;
        c.name = id;
        c.kind = Channel.KIND_LOGIN;
        c.loginType = loginType;
        c.baseUrl = "http://127.0.0.1:1/v1";
        c.accessToken = "token";
        return c;
    }

    private static String stateWithCooldown(String channelId, long until) {
        long day = dayStamp();
        return "{\"channels\":{\"" + channelId + "\":{\"cooldownUntil\":" + until
                + ",\"day\":" + day + ",\"requestsToday\":0,\"riskToday\":1"
                + ",\"lastRiskText\":\"测试冷却\"}},\"events\":[]}";
    }

    private static long dayStamp() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100
                + c.get(Calendar.DAY_OF_MONTH);
    }

    /** 一次聊天请求的结果（状态 / 响应体 / Retry-After）。 */
    static final class Resp {
        int status;
        String body = "";
        String retryAfter = "";
    }

    private static Resp post(String url, String key, String model) throws Exception {
        HttpURLConnection conn = openChat(url, key);
        String body = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(bytes.length);
        OutputStream os = conn.getOutputStream();
        os.write(bytes);
        os.flush();
        os.close();
        Resp r = new Resp();
        r.status = conn.getResponseCode();
        r.retryAfter = conn.getHeaderField("Retry-After");
        r.body = readAll(r.status >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        return r;
    }

    private static HttpURLConnection openChat(String url, String key) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(15_000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + key);
        return conn;
    }

    private static void drain(InputStream in) {
        if (in == null) return;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
        } catch (Exception ignored) {
        }
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 内存版 Store（桌面没有 SharedPreferences）。 */
    static final class MemStore implements Gateway.Store {
        int port = 18899;
        String apiKey = "t";
        String state = "";
        String config = "";
        final List<Channel> channels = new ArrayList<>();

        @Override
        public String apiKey() {
            return apiKey;
        }

        @Override
        public int port() {
            return port;
        }

        @Override
        public boolean lan() {
            return false;
        }

        @Override
        public List<Channel> channels() {
            return channels;
        }

        @Override
        public Channel findChannel(String id) {
            for (Channel c : channels) {
                if (c.id.equals(id)) return c;
            }
            return null;
        }

        @Override
        public void upsertChannel(Channel channel) {
            for (int i = 0; i < channels.size(); i += 1) {
                if (channels.get(i).id.equals(channel.id)) {
                    channels.set(i, channel);
                    return;
                }
            }
            channels.add(channel);
        }

        @Override
        public String riskConfigJson() {
            return config;
        }

        @Override
        public void saveRiskConfigJson(String json) {
            config = json;
        }

        @Override
        public String riskStateJson() {
            return state;
        }

        @Override
        public void saveRiskStateJson(String json) {
            state = json;
        }
    }

    /** 静默监听器：本文件只关心 HTTP 行为，不打印网关日志。 */
    static final class QuietListener implements Gateway.Listener {
        @Override
        public void onLog(String line) {
        }

        @Override
        public void onStateChanged(boolean running, int port) {
        }
    }
}