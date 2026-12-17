package com.wbgateway;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 三个非 WorkBuddy 渠道的**直接登录**实现（Qoder / Qoder 中国版 / ZCode / Raccoon）。
 *
 * <p>这四个渠道以前只能「粘贴 token」，因为它们的官方登录都不是一次 HTTP 调用。
 * 现在各自补齐了可行链路，共同点是：**登录过程不依赖粘贴，也不需要桌面端**。
 *
 * <h3>Qoder / Qoder 中国版 —— 设备码式 PKCE</h3>
 * <pre>
 * 1. 本地生成 PKCE（verifier 43–128 位，challenge = base64url(sha256(verifier))）
 *    与 nonce、machine_id（都是随机 UUID）
 * 2. 打开 {authBase}/device/selectAccounts?challenge=…&amp;challenge_method=S256
 *      &amp;nonce=…&amp;machine_id=…&amp;client_id=…
 *    用户在浏览器里登录并选账号（实测：未登录时 302 到 /users/sign-in）
 * 3. 轮询 {openApiBase}/api/v1/deviceToken/poll?nonce=…&amp;verifier=…&amp;challenge_method=S256
 *    未完成时返回 404；完成时返回 token / refresh_token / …
 * </pre>
 * 这条链路**不需要 WASM 签名器** —— 签名器只在「聊天」那一跳用，登录不需要。
 *
 * <h3>ZCode —— CLI 授权流（2026-12-14 按 dsh-our-free-model 重写）</h3>
 * <pre>
 * 1. 本地生成 flowSecret = 32 字节 hex（只作会话密钥，不是用户凭据）
 * 2. POST https://zcode.z.ai/api/v1/oauth/cli/init
 *    Authorization: Bearer &lt;flowSecret&gt;，body {"provider":"bigmodel"}
 *    → {data:{flow_id, authorize_url, expires_at, poll_interval_sec}}
 * 3. 打开 authorize_url 让用户登录（不需要复制 code）
 * 4. GET https://zcode.z.ai/api/v1/oauth/cli/poll/&lt;flowId&gt;
 *    → status: pending / failed / ready（ready 时带 token / bigmodel / zai / user）
 * </pre>
 * 旧的「bigmodel.cn/login + zcode:// 回调 + /oauth/token」链路已不再使用。
 *
 * <h3>Raccoon —— 本地生成 code 的扫码登录（2026-12-14 按插件重写）</h3>
 * <pre>
 * 1. 本地生成 code = randomBytes(16).toString("hex")（32 位小写 hex）
 * 2. 把「{base}/login/mp?code=…&amp;appname=商汤小浣熊官网」画成二维码
 * 3. 轮询 POST {base}/api/web/auth/v1/login_with_qrcode_code {qrcode_code}
 *    → status: pending / logging / canceled / success（success 时带 access_token）
 * </pre>
 * 二维码由本机用 {@link QrCode} 编码并绘制，不依赖服务端出图。
 * 旧的 `/api/iam/v1/auth/mp/qrcode` 建码接口已不再使用。
 *
 * <p>⚠ 所有上游响应里可能出现 token，本类**不打印**任何凭据，错误消息只保留
 * 状态码与业务提示。
 */
public final class ChannelLogin {

    /** 单次请求超时。 */
    private static final int TIMEOUT_MS = 25_000;

    private ChannelLogin() {
    }

    // -----------------------------------------------------------------------
    // 通用结果
    // -----------------------------------------------------------------------

    /** 一次登录会话（不同渠道字段含义不同，未用的留空）。 */
    public static class LoginSession {
        /** 渠道类型（qoder / qodercn / zcode / raccoon）。 */
        public String loginType = "";
        /** 要打开 / 要编码成二维码的内容。 */
        public String loginUrl = "";
        /** Qoder 用：nonce。 */
        public String nonce = "";
        /** Qoder 用：PKCE verifier。 */
        public String verifier = "";
        /** Qoder 用：machine_id（续期时要原样带回）。 */
        public String machineId = "";
        /** ZCode 用：state。 */
        public String state = "";
        /** ZCode 用：回跳地址（换 token 时要原样带回）。 */
        public String redirectUri = "";
        /** ZCode 用：provider（bigmodel / zai）。 */
        public String provider = "bigmodel";
        /**
         * ZCode 用：CLI 授权流 ID（插件的 `flow_id`）。
         *
         * <p>2026-12-14 按 dsh-our-free-model 的 `zcode-login.ts` 改为
         * `POST /api/v1/oauth/cli/init` + `GET /api/v1/oauth/cli/poll/{flowId}`，
         * 旧的「门户登录 + code 换 token」那条路已不再使用。
         */
        public String flowId = "";
        /**
         * ZCode 用：这轮授权流的**会话密钥**（32 字节 hex）。
         *
         * <p>⚠ 它只是拿来做 `Authorization: Bearer` 的会话标识，**不是用户凭据** ——
         * 官方的 CLI 流就是这么设计的（插件注释：`UH(32).toString("hex")`）。
         * 轮询必须用同一把，否则上游认为「不是同一个授权会话」。
         */
        public String flowSecret = "";
        /** Raccoon 用：二维码 code。 */
        public String qrCode = "";
        /** Raccoon 用：轮询间隔（毫秒）。 */
        public long pollIntervalMs = 2000L;
        /** 会话过期时间（毫秒时间戳；0 表示未知）。 */
        public long expiresAt = 0L;
        /**
         * Qoder 轮询的连续**连接失败**计数（插件 `failures`）。
         *
         * <p>404（用户还没授权）保持/清零；HTTP 非 2xx 插件直接失败；
         * 连续 5 次网络异常则停止轮询，避免对登录端点反复重试。
         */
        public int pollFailures = 0;
    }

    /** 轮询结果：`channel` 非 null 表示登录成功。 */
    public static class PollResult {
        /** 已登录渠道（成功时非 null）。 */
        public Channel channel;
        /** 状态文案（给界面显示）。 */
        public String message = "";
        /** 是否已经无法继续（失败 / 过期 / 取消）。 */
        public boolean terminal = false;

        static PollResult waiting(String message) {
            PollResult r = new PollResult();
            r.message = message;
            return r;
        }

        static PollResult failed(String message) {
            PollResult r = new PollResult();
            r.message = message;
            r.terminal = true;
            return r;
        }

        static PollResult ok(Channel channel, String message) {
            PollResult r = new PollResult();
            r.channel = channel;
            r.message = message;
            r.terminal = true;
            return r;
        }
    }

    /** 该渠道是否已支持「App 内直接登录」。 */
    public static boolean supportsDirectLogin(String loginType) {
        return LoginProviders.QODER.equals(loginType)
                || LoginProviders.QODER_CN.equals(loginType)
                || LoginProviders.ZCODE.equals(loginType)
                || LoginProviders.MINIMAX.equals(loginType);
    }

    /**
     * 该渠道的登录形态。
     *
     * @return `browser`（浏览器完成后回 App）/ `device`（设备码：显示码，等用户去授权页输入）/ 空串
     */
    public static String loginMode(String loginType) {
        if (LoginProviders.QODER.equals(loginType) || LoginProviders.QODER_CN.equals(loginType)) return "browser";
        if (LoginProviders.ZCODE.equals(loginType)) return "browser";
        // MiniMax 是**设备码**：不需要回环回调，用户去 verification_uri 输入 user_code
        if (LoginProviders.MINIMAX.equals(loginType)) return "device";
        return "";
    }

    // -----------------------------------------------------------------------
    // 第一步：发起登录
    // -----------------------------------------------------------------------

    /** 发起一次登录，返回会话（内含要打开的 URL）。 */
    public static LoginSession begin(String loginType) throws IOException {
        if (LoginProviders.QODER.equals(loginType)) return beginQoder(loginType);
        if (LoginProviders.QODER_CN.equals(loginType)) return beginQoder(loginType);
        if (LoginProviders.ZCODE.equals(loginType)) return beginZcode();
        if (LoginProviders.MINIMAX.equals(loginType)) return beginMinimax();
        throw new IOException("该渠道不走这条登录链路：" + loginType);
    }

    // ---- MiniMax Code ----

    /**
     * MiniMax 设备码授权（RFC 8628 的 device_code 流）。
     *
     * <h3>为什么这个流程特别适合手机</h3>
     *
     * 它**没有回调**：申请一次设备码 → 得到 `user_code` + `verification_uri` →
     * 用户去那个页面输码 → 我们轮询换令牌。全程不需要回环端口、不需要
     * 自定义 scheme、不需要把 code 粘回来。这比 Qoder 的 PKCE 回环和 ZCode 的
     * 「复制地址栏 code」都更适合「只有一台手机」的场景。
     *
     * <h3>两个必须照抄的细节</h3>
     * <ul>
     *   <li>请求体是 **form-urlencoded**（不是 JSON）；</li>
     *   <li>`scope` 与 `audience` 必须带 —— 少了换到的令牌 scope 不含
     *       `agent.default`，聊天会被拒（参考实现在换令牌时还会再校验一次）。</li>
     * </ul>
     */
    private static LoginSession beginMinimax() throws IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.MINIMAX);
        if (spec == null) throw new IOException("未知登录类型");

        LoginSession s = new LoginSession();
        s.loginType = LoginProviders.MINIMAX;
        // PKCE：verifier 由调用方保存，换令牌时原样带回
        s.verifier = randomPkceVerifier();
        String challenge = sha256Base64Url(s.verifier);

        String body = "client_id=" + urlEncode(MinimaxBridge.CLIENT_ID)
                + "&scope=" + urlEncode(MinimaxBridge.SCOPE)
                + "&audience=" + urlEncode(MinimaxBridge.AUDIENCE)
                + "&code_challenge=" + urlEncode(challenge)
                + "&code_challenge_method=S256";

        String url = MinimaxBridge.ACCOUNT_BASE + MinimaxBridge.DEVICE_CODE_PATH;
        HttpResult r = requestForm(url, spec, body);
        if (r.status < 200 || r.status >= 300) {
            throw new IOException("申请 MiniMax 设备码失败（HTTP " + r.status + "）："
                    + truncateText(r.body, 200));
        }
        JSONObject o;
        try {
            o = new JSONObject(r.body);
        } catch (Exception e) {
            throw new IOException("MiniMax 设备码响应不是 JSON：" + truncateText(r.body, 200));
        }
        String deviceCode = o.optString("device_code", "");
        String userCode = o.optString("user_code", "");
        String verifyUri = o.optString("verification_uri",
                o.optString("verification_url", ""));
        if (deviceCode.isEmpty() || userCode.isEmpty()) {
            throw new IOException("MiniMax 设备码响应缺少 device_code / user_code");
        }
        long expiresIn = o.optLong("expires_in", 900L);
        long interval = o.optLong("interval", 5L);

        // 复用既有字段承载设备码流的三个值（避免给 LoginSession 加一堆只用一次的字段）：
        //   nonce    = device_code
        //   qrCode   = user_code（界面上要显示给用户看）
        //   state    = verification_uri
        s.nonce = deviceCode;
        s.qrCode = userCode;
        s.state = o.optString("verification_uri_complete", verifyUri);
        if (s.state.isEmpty()) s.state = verifyUri;
        s.loginUrl = s.state;
        s.pollIntervalMs = Math.max(1000L, Math.min(60_000L, interval * 1000L));
        s.expiresAt = System.currentTimeMillis() + Math.max(60L, expiresIn) * 1000L;
        return s;
    }

    // ---- Qoder / Qoder 中国版 ----

    private static LoginSession beginQoder(String loginType) throws IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(loginType);
        if (spec == null) throw new IOException("未知登录类型：" + loginType);

        LoginSession s = new LoginSession();
        s.loginType = loginType;
        s.verifier = randomPkceVerifier();
        String challenge = sha256Base64Url(s.verifier);
        s.nonce = UUID.randomUUID().toString();
        s.machineId = UUID.randomUUID().toString();

        // client_id 来自 Qoder 客户端的 authClientIds.prod（国际版与国内版不同）
        String clientId = loginType.equals(LoginProviders.QODER_CN)
                ? "732aef47-9cf2-46a2-95fe-4cebb5d0d1fa"
                : "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb";

        String query = "challenge=" + urlEncode(challenge)
                + "&challenge_method=S256"
                + "&nonce=" + urlEncode(s.nonce)
                + "&machine_id=" + urlEncode(s.machineId)
                + "&client_id=" + urlEncode(clientId);
        s.loginUrl = spec.endpoint + "/device/selectAccounts?" + query;
        return s;
    }

    // ---- ZCode ----

    /**
     * 发起 ZCode 登录 —— 插件的 **CLI 授权流**（`oauth/cli/init`）。
     *
     * <p>2026-12-14 按 dsh-our-free-model 的 `zcode-login.ts` 重写。旧实现是
     * 「打开 bigmodel.cn/login，等回调带 code 回来，再 POST /api/v1/oauth/token」；
     * 插件走的是官方 CLI 那一套：
     *
     * <pre>
     * POST https://zcode.z.ai/api/v1/oauth/cli/init
     *   Authorization: Bearer &lt;flowSecret&gt;      ← 自己生成的 32 字节 hex，不是用户凭据
     *   User-Agent: ZCode/&lt;ver&gt;，HTTP-Referer: https://zcode.z.ai
     *   X-ZCode-App-Version: &lt;ver&gt;，X-Platform: win32
     *   body: {"provider":"bigmodel"}
     * → {code:0, data:{flow_id, authorize_url, expires_at, poll_interval_sec, poll_token?}}
     * </pre>
     *
     * <p>拿到 `authorize_url` 后让用户在浏览器/WebView 里登录，App 侧同时按
     * `poll_interval_sec` 轮询 `GET /api/v1/oauth/cli/poll/{flowId}`。
     * **不需要用户复制 code** —— 这是这条流程相对旧流程最大的体验差别。
     */
    private static LoginSession beginZcode() throws IOException {
        LoginSession s = new LoginSession();
        s.loginType = LoginProviders.ZCODE;
        s.provider = "bigmodel";
        s.flowSecret = randomHex64();
        String ver = ZcodeIdentity.appVersion();

        String url = "https://zcode.z.ai/api/v1/oauth/cli/init";
        JSONObject req = new JSONObject();
        try {
            req.put("provider", s.provider);
        } catch (Exception ignored) {
        }

        HttpResult r = requestRawWithHeaders("POST", url, req.toString(),
                new String[][]{
                        {"Authorization", "Bearer " + s.flowSecret},
                        {"Content-Type", "application/json"},
                        {"User-Agent", "ZCode/" + ver},
                        {"HTTP-Referer", "https://zcode.z.ai"},
                        {"X-ZCode-App-Version", ver},
                        {"X-Platform", "win32"},
                }, TIMEOUT_MS);

        if (r.status < 200 || r.status >= 300) {
            throw new IOException("授权初始化失败（HTTP " + r.status + "）："
                    + truncateText(r.body, 200));
        }
        JSONObject body;
        try {
            body = new JSONObject(r.body);
        } catch (Exception e) {
            throw new IOException("授权初始化响应不是 JSON：" + truncateText(r.body, 200));
        }
        JSONObject data = body.optJSONObject("data");
        if (data == null) throw new IOException("授权初始化响应缺少 data");

        String flowId = data.optString("flow_id", "");
        if (flowId.isEmpty()) {
            throw new IOException("授权初始化响应缺 flow_id："
                    + truncateText(body.optString("msg", r.body), 160));
        }
        String authorizeUrl = data.optString("authorize_url", "");
        if (!authorizeUrl.startsWith("https://")) {
            throw new IOException("授权初始化响应缺合法的 authorize_url");
        }

        s.flowId = flowId;
        s.loginUrl = authorizeUrl;
        // expires_at 是**秒**；0 表示上游没给，退回 5 分钟。
        long expiresAtSec = data.optLong("expires_at", 0L);
        s.expiresAt = expiresAtSec > 0
                ? expiresAtSec * 1000L
                : System.currentTimeMillis() + 5L * 60L * 1000L;
        long interval = data.optLong("poll_interval_sec", 2L);
        if (interval < 1) interval = 2L;
        s.pollIntervalMs = Math.max(1000L, Math.min(60_000L, interval * 1000L));
        return s;
    }

    // ---- Raccoon ----

    /**
     * 发起 Raccoon 扫码登录 —— **本地生成 code，不请求任何建码接口**。
     *
     * <p>2026-12-14 按 dsh-our-free-model 的 `raccoon-oauth.ts` 对齐。插件是：
     * <pre>
     * generateQrCode() = randomBytes(16).toString("hex")     ← 32 位小写 hex
     * 扫码页 = {apiBase}/login/mp?code=&lt;code&gt;&amp;appname=商汤小浣熊官网
     * 轮询   = POST {apiBase}/api/web/auth/v1/login_with_qrcode_code  {qrcode_code}
     * </pre>
     *
     * <p>旧实现走的是 `/api/iam/v1/auth/mp/qrcode` 先向服务端申请一个 code，
     * 再用 `appname=商汤小浣熊`（少「官网」两个字）+ `source=platform` 拼扫码页。
     * 两条差异都会让扫码页落到不同的前端路由 / 不同的应用标识上 ——
     * 按用户「全部按插件规格」的决定，这里改用插件的本地生成 + 插件原样的 appname。
     *
     * <p>代价要说清：code 是我们自己随机的，如果上游对未登记 code 直接判
     * 「pending」直到超时，界面就会一直转圈。所以 {@link #pollRaccoon} 里
     * 对「响应不是 JSON / code≠0」保持 pending 语义（与插件一致），
     * 同时靠 5 分钟超时兜底，不会无限等。
     */
    private static LoginSession beginRaccoon() throws IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.RACCOON);
        if (spec == null) throw new IOException("未知登录类型");

        LoginSession s = new LoginSession();
        s.loginType = LoginProviders.RACCOON;
        s.qrCode = randomHex64();
        s.pollIntervalMs = 2000L;
        // 插件 RACCOON_LOGIN_TIMEOUT_MS = 5 分钟
        s.expiresAt = System.currentTimeMillis() + 5L * 60L * 1000L;

        // 扫码页：插件 buildQrImageUrl 的原样拼法（appname 是「商汤小浣熊官网」，
        // 不带 source 参数 —— 那两个字符正是它选中的前端应用标识）。
        s.loginUrl = spec.endpoint + "/login/mp"
                + "?code=" + urlEncode(s.qrCode)
                + "&appname=" + urlEncode("商汤小浣熊官网");
        return s;
    }

    /** 32 位小写 hex（等价插件 `randomBytes(16).toString("hex")`）。 */
    static String randomHex64() {
        java.security.SecureRandom rnd = new java.security.SecureRandom();
        byte[] buf = new byte[16];
        rnd.nextBytes(buf);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : buf) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    // -----------------------------------------------------------------------
    // 第二步：轮询 / 完成
    // -----------------------------------------------------------------------

    /**
     * 轮询一次登录状态。
     *
     * @param session 会话
     * @param code    ZCode 需要用户粘贴回来的 code；其它渠道传 null
     */
    public static PollResult poll(LoginSession session, String code) throws IOException {
        if (LoginProviders.QODER.equals(session.loginType)
                || LoginProviders.QODER_CN.equals(session.loginType)) {
            return pollQoder(session);
        }
        if (LoginProviders.ZCODE.equals(session.loginType)) {
            return exchangeZcode(session, code);
        }
        if (LoginProviders.RACCOON.equals(session.loginType)) {
            return pollRaccoon(session);
        }
        if (LoginProviders.MINIMAX.equals(session.loginType)) {
            return pollMinimax(session);
        }
        return PollResult.failed("未知登录会话：" + session.loginType);
    }

    // ---- MiniMax Code ----

    /**
     * 轮询 MiniMax 设备码。
     *
     * <p>上游把「还没授权」表达在三处，**三处都要认**，否则会出现
     * 「用户明明授权了、App 却说失败」：
     * <pre>
     * {"status":"pending"}               HTTP 200
     * {"error":"authorization_pending"}  HTTP 400
     * {"error":"slow_down"}              HTTP 400（要拉长轮询间隔）
     * </pre>
     * 而真正的失败是 `denied` / `access_denied` / `expired` / `expired_token`。
     */
    private static PollResult pollMinimax(LoginSession s) throws IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.MINIMAX);
        if (spec == null) return PollResult.failed("未知登录类型");

        // 设备码自身过期：上游的 expires_in 到了就别再打
        if (s.expiresAt > 0 && System.currentTimeMillis() > s.expiresAt) {
            return PollResult.failed("MiniMax 设备码已过期，请重新发起登录");
        }

        String body = "grant_type=" + urlEncode("urn:ietf:params:oauth:grant-type:device_code")
                + "&device_code=" + urlEncode(s.nonce)
                + "&client_id=" + urlEncode(MinimaxBridge.CLIENT_ID)
                + "&code_verifier=" + urlEncode(s.verifier);

        String url = MinimaxBridge.ACCOUNT_BASE + MinimaxBridge.TOKEN_PATH;
        HttpResult r = requestForm(url, spec, body);

        JSONObject o = null;
        try {
            o = new JSONObject(r.body);
        } catch (Exception ignore) {
        }
        if (o == null) {
            return PollResult.waiting("等待在浏览器里完成授权…");
        }

        String status = o.optString("status", "");
        String error = o.optString("error", "");

        // —— 三种「还没好」 ——
        if ("pending".equals(status) || "authorization_pending".equals(error)) {
            return PollResult.waiting("等待在浏览器里完成授权…");
        }
        if ("slow_down".equals(status) || "slow_down".equals(error)) {
            // 上游要求拉长间隔：加到 5 秒，下一轮起生效
            s.pollIntervalMs = Math.min(60_000L, s.pollIntervalMs + 5000L);
            return PollResult.waiting("上游要求降低轮询频率，已自动放慢…");
        }
        // —— 两种「结束了」 ——
        if ("denied".equals(status) || "access_denied".equals(status)
                || "access_denied".equals(error)) {
            return PollResult.failed("MiniMax 授权被拒绝");
        }
        if ("expired".equals(status) || "expired_token".equals(status)
                || "expired_token".equals(error)) {
            return PollResult.failed("MiniMax 设备码已过期，请重新发起登录");
        }

        String access = o.optString("access_token", "");
        if (access.isEmpty()) {
            // 既不是 pending 也没有 token：把上游原文带出来，别猜
            if (r.status < 200 || r.status >= 300) {
                return PollResult.waiting("MiniMax 返回 HTTP " + r.status
                        + "，稍后重试" + (r.body.isEmpty() ? "" : "：" + truncateText(r.body, 120)));
            }
            return PollResult.waiting("等待在浏览器里完成授权…");
        }

        String refresh = o.optString("refresh_token", "");
        if (refresh.isEmpty()) {
            // 没有 refresh_token 就永远续不了期，宁可当场说清楚
            return PollResult.failed("MiniMax 令牌响应缺少 refresh_token —— 无法续期，请重新登录");
        }
        String tokenType = o.optString("token_type", "");
        if (!tokenType.isEmpty() && !"bearer".equalsIgnoreCase(tokenType)) {
            return PollResult.failed("MiniMax 令牌类型异常（token_type=" + tokenType + "）");
        }

        Channel c = newChannel(LoginProviders.MINIMAX);
        c.accessToken = access;
        c.refreshToken = refresh;
        long expiresIn = o.optLong("expires_in", 0L);
        // 优先用 JWT 的 exp（更准）；拿不到才用 expires_in 推算
        long jwtExp = MinimaxBridge.jwtExpiresAt(access);
        c.expiresAt = jwtExp > 0 ? jwtExp
                : (expiresIn > 0 ? System.currentTimeMillis() + expiresIn * 1000L : 0L);
        c.domain = spec.apiDomain;
        String sub = MinimaxBridge.jwtSubject(access);
        if (!sub.isEmpty()) c.uid = sub;
        c.nickname = o.optString("name", o.optString("nickname", ""));
        finishChannel(c);
        return PollResult.ok(c, "登录成功");
    }

    // ---- Qoder ----

    private static PollResult pollQoder(LoginSession s) throws IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(s.loginType);
        if (spec == null) return PollResult.failed("未知登录类型");

        String query = "nonce=" + urlEncode(s.nonce)
                + "&verifier=" + urlEncode(s.verifier)
                + "&challenge_method=S256";
        String url = spec.openApiBase + "/api/v1/deviceToken/poll?" + query;

        HttpResult result;
        try {
            result = requestRaw("GET", url, spec, null, null, TIMEOUT_MS);
        } catch (IOException e) {
            // 插件 pollQoderDeviceToken：网络异常累计 5 次才放弃
            s.pollFailures += 1;
            if (s.pollFailures >= 5) {
                return PollResult.failed("无法连接 Qoder 登录服务（连续 " + s.pollFailures + " 次失败）");
            }
            return PollResult.waiting("连接 Qoder 登录服务失败，稍后重试（" + s.pollFailures + "/5）");
        }
        // 插件收到任何 HTTP 响应都把连续失败计数清零
        s.pollFailures = 0;
        // 未完成时上游返回 404（实测），不是错误
        if (result.status == 404) return PollResult.waiting("等待在浏览器里完成登录…");
        if (result.status < 200 || result.status >= 300) {
            // 插件对非 404 的非 2xx 直接停止（不再无限重试登录端点）
            return PollResult.failed("登录服务返回 HTTP " + result.status + "，请稍后重新发起登录");
        }
        JSONObject payload;
        try {
            payload = new JSONObject(result.body);
        } catch (Exception e) {
            return PollResult.waiting("响应解析中…");
        }
        String access = firstNonEmpty(payload, "token", "device_token", "access_token");
        if (access.isEmpty()) return PollResult.waiting("等待在浏览器里完成登录…");

        Channel c = newChannel(s.loginType);
        c.accessToken = access;
        c.refreshToken = firstNonEmpty(payload, "refresh_token", "refreshToken");
        c.expiresAt = readTimestamp(payload.opt("expires_at") != null
                ? payload.opt("expires_at") : payload.opt("expiresAt"));
        long refreshExp = readTimestamp(payload.opt("refresh_token_expires_at") != null
                ? payload.opt("refresh_token_expires_at") : payload.opt("refreshTokenExpiresAt"));
        // 过期时间未知时按 access token 的 JWT 兜底
        if (c.expiresAt <= 0) c.expiresAt = LoginProviders.jwtExpiresAt(access);
        c.domain = spec.apiDomain;
        // machine_id 必须与发起登录时用的一致，否则续期会被上游拒绝
        c.machineId = s.machineId;
        c.refreshExpiresAt = refreshExp;
        c.nickname = firstNonEmpty(payload, "user_name", "userName", "nickname");
        if (c.nickname.isEmpty()) c.nickname = LoginProviders.jwtNickname(access);
        // 取不到真实昵称时**留空**，不要把渠道名当昵称存进去 —— 那会让界面显示成「名字 · 名字」

        finishChannel(c);
        return PollResult.ok(c, "登录成功");
    }

    // ---- ZCode ----

    /**
     * 轮询 ZCode 的 CLI 授权流（插件的 `pollZcodeLogin`）。
     *
     * <p>2026-12-14 按 dsh-our-free-model 的 `zcode-login.ts` 重写：不再需要
     * 用户粘 code，改成按 `flow_id` 轮询，直到 `data.status` 变成 `ready`。
     *
     * <pre>
     * GET https://zcode.z.ai/api/v1/oauth/cli/poll/&lt;flowId&gt;
     *   Authorization: Bearer &lt;flowSecret&gt;
     *   User-Agent: ZCode/&lt;ver&gt;，HTTP-Referer: https://zcode.z.ai
     *   X-ZCode-App-Version: &lt;ver&gt;
     * → {code:0, data:{status:"pending"|"failed"|"ready",
     *                 token:&lt;zcodeJwt&gt;,
     *                 bigmodel:{access_token, refresh_token} 或 zai:{…},
     *                 user:{user_id, name, email}}}
     * </pre>
     *
     * <p>三类边界要分清（插件里逐条对应）：
     * <ul>
     *   <li>HTTP 4xx（除 408/429）= **真的失败**，把上游文案带出来；</li>
     *   <li>其它非 2xx、非 JSON、`code≠0`、`status=pending` = 继续等；</li>
     *   <li>`status=ready` 但缺 `token` / `user_id` / 第三方 access_token = 失败
     *       （缺第三方令牌意味着「授权成功但拿不到业务令牌」，
     *       静默当成功会让后续每次调用都 401）。</li>
     * </ul>
     *
     * @param code 已废弃（旧流程用）；现在传 null 即可
     */
    private static PollResult exchangeZcode(LoginSession s, String code) throws IOException {
        if (s.flowId == null || s.flowId.isEmpty()) {
            return PollResult.failed("登录会话缺少 flow_id，请重新发起登录");
        }
        if (s.expiresAt > 0 && System.currentTimeMillis() > s.expiresAt) {
            return PollResult.failed("授权已超时，请重新发起登录");
        }
        String ver = ZcodeIdentity.appVersion();
        String url = "https://zcode.z.ai/api/v1/oauth/cli/poll/" + urlEncode(s.flowId);

        HttpResult r;
        try {
            r = requestRawWithHeaders("GET", url, null, new String[][]{
                    {"Authorization", "Bearer " + s.flowSecret},
                    {"User-Agent", "ZCode/" + ver},
                    {"HTTP-Referer", "https://zcode.z.ai"},
                    {"X-ZCode-App-Version", ver},
            }, 20_000);
        } catch (IOException e) {
            // 插件：网络异常一律当 pending（授权过程中偶发失败不该让用户重来）
            return PollResult.waiting("等待授权完成…");
        }
        if (r.status >= 400 && r.status < 500 && r.status != 408 && r.status != 429) {
            return PollResult.failed("轮询被拒（HTTP " + r.status + "）：" + truncateText(r.body, 200));
        }
        if (r.status < 200 || r.status >= 300) return PollResult.waiting("等待授权完成…");

        JSONObject body;
        try {
            body = new JSONObject(r.body);
        } catch (Exception e) {
            return PollResult.waiting("等待授权完成…");
        }
        JSONObject data = body.optJSONObject("data");
        if (body.optInt("code", -1) != 0 || data == null) return PollResult.waiting("等待授权完成…");

        String status = data.optString("status", "");
        if ("pending".equals(status)) return PollResult.waiting("请在浏览器里完成授权…");
        if ("failed".equals(status)) return PollResult.failed("授权被拒绝或失败");
        if (!"ready".equals(status)) {
            return PollResult.failed("轮询响应状态无法识别：" + status);
        }

        String zcodeJwt = data.optString("token", "");
        String bigmodelAccess = tokenOf(data.optJSONObject("bigmodel"));
        String zaiAccess = tokenOf(data.optJSONObject("zai"));
        JSONObject user = data.optJSONObject("user");
        String userId = user == null ? "" : firstNonEmpty(user, "user_id", "id");

        if (zcodeJwt.isEmpty() || userId.isEmpty()) {
            return PollResult.failed("轮询响应缺关键字段（token / user_id）");
        }
        if (bigmodelAccess.isEmpty() && zaiAccess.isEmpty()) {
            return PollResult.failed("轮询响应缺第三方 access_token（data.zai 与 data.bigmodel 均为空）");
        }

        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.ZCODE);
        if (spec == null) return PollResult.failed("未知登录类型");

        Channel c = newChannel(LoginProviders.ZCODE);
        // accessToken 存第三方业务令牌（bigmodel 优先，其次 zai）；
        // zcodeJwt 单独存 —— 聊天/额度用的是后者，见 proxyChatZcode。
        c.accessToken = !bigmodelAccess.isEmpty() ? bigmodelAccess : zaiAccess;
        c.zcodeJwt = zcodeJwt;
        c.refreshToken = refreshOf(data);
        c.domain = spec.apiDomain;
        c.uid = userId;
        // 设备标识：上游按它做风控，首次生成后**永久复用**。
        // 在登录时落定，后续聊天/额度/领取三条链路都发同一个值。
        c.deviceMid = ZcodeIdentity.deviceMid(c);
        c.nickname = user == null ? "" : firstNonEmpty(user, "name", "email");
        if (c.nickname.isEmpty()) c.nickname = LoginProviders.jwtNickname(zcodeJwt);
        // 取不到真实昵称时**留空**，不要把渠道名当昵称存进去 —— 那会让界面显示成「名字 · 名字」
        c.expiresAt = LoginProviders.jwtExpiresAt(zcodeJwt);

        finishChannel(c);
        return PollResult.ok(c, "登录成功");
    }

    /** 从 `{access_token|accessToken}` 取令牌（插件 `pickToken` 同款）。 */
    private static String tokenOf(JSONObject block) {
        if (block == null) return "";
        return firstNonEmpty(block, "access_token", "accessToken");
    }

    /** 第三方 refresh_token（bigmodel 优先，其次 zai）。 */
    private static String refreshOf(JSONObject data) {
        JSONObject bm = data.optJSONObject("bigmodel");
        if (bm != null) {
            String r = firstNonEmpty(bm, "refresh_token", "refreshToken");
            if (!r.isEmpty()) return r;
        }
        JSONObject zai = data.optJSONObject("zai");
        if (zai != null) return firstNonEmpty(zai, "refresh_token", "refreshToken");
        return "";
    }

    /**
     * 从「粘贴的整段内容」里抠出 code：支持 URL、`code=…`、JSON、纯 code。
     *
     * <p>⚠ 有一条容易被忽略的分支：**看起来像参数串但不是 code 的内容**
     * （比如用户把整个回调地址里的 `state=…` 段粘进来）。此时不能把原文当
     * 纯 code 送上游 —— 那会用一串无效字符去换 token，得到的是一句含糊的
     * 「登录失败」，而真正的原因是「你粘错了东西」。所以带 `=` 但不含
     * `code=` 的文本一律视为无效。
     */
    static String extractCode(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return "";

        int idx = t.indexOf("code=");
        if (idx >= 0) {
            String rest = t.substring(idx + 5);
            int amp = rest.indexOf('&');
            if (amp >= 0) rest = rest.substring(0, amp);
            return urlDecode(rest).trim();
        }

        if (t.startsWith("{")) {
            try {
                JSONObject o = new JSONObject(t);
                return firstNonEmpty(o, "code", "authCode");
            } catch (Exception ignored) {
                return "";
            }
        }

        // 带 `key=value` 形态但不是 code：粘错了东西，别当成 code 用
        if (t.contains("=") && !t.startsWith("code")) return "";

        // 纯 code：去掉可能残留的空白与引号
        return t.replaceAll("[\"']", "").trim();
    }

    // ---- Raccoon ----

    private static PollResult pollRaccoon(LoginSession s) throws IOException {
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.RACCOON);
        if (spec == null) return PollResult.failed("未知登录类型");
        if (s.expiresAt > 0 && System.currentTimeMillis() > s.expiresAt) {
            return PollResult.failed("二维码已过期，请重新发起登录");
        }

        // 插件用的是 auth 前缀（`/api/web/auth/v1`）+ `/login_with_qrcode_code`，
        // 不是旧的 iam 建码接口。请求体只有 `{qrcode_code}`，且**不带任何身份头**
        // （这正是「扫码前还没有令牌」的那一步）。
        String url = spec.endpoint + "/api/web/auth/v1/login_with_qrcode_code";
        JSONObject req = new JSONObject();
        try {
            req.put("qrcode_code", s.qrCode);
        } catch (Exception ignored) {
        }
        JSONObject body;
        try {
            body = requestJson("POST", url, spec, null, req.toString(), TIMEOUT_MS);
        } catch (IOException e) {
            // 插件：这一跳任何网络/解析失败都当 pending（`catch { return {status:"pending"} }`）——
            // 扫码过程中偶发失败不该让用户重来一次。
            return PollResult.waiting("等待扫码…");
        }
        JSONObject data = body.optJSONObject("data");
        if (data == null) return PollResult.waiting("等待扫码…");

        String status = data.optString("status", "");
        if ("pending".equals(status)) return PollResult.waiting("等待扫码…");
        if ("logging".equals(status)) return PollResult.waiting("已扫码，请在手机上确认");
        if ("canceled".equals(status)) return PollResult.failed("登录已取消，请重新发起");
        if (!"success".equals(status)) return PollResult.waiting("等待扫码…");

        String access = data.optString("access_token", "");
        if (access.isEmpty()) return PollResult.waiting("登录确认中…");

        Channel c = newChannel(LoginProviders.RACCOON);
        c.accessToken = access;
        c.refreshToken = data.optString("refresh_token", "");
        c.domain = spec.apiDomain;
        c.officeIdentity = data.optString("office_identity", "");
        c.expiresAt = LoginProviders.jwtExpiresAt(access);
        String nick = firstNonEmpty(data, "name", "nickname", "user_name");
        if (!nick.isEmpty()) c.nickname = nick;
        if (c.nickname.isEmpty()) c.nickname = LoginProviders.jwtNickname(access);
        // 取不到真实昵称时**留空**，不要把渠道名当昵称存进去 —— 那会让界面显示成「名字 · 名字」

        // 拉一次账号信息，把昵称补全（失败不影响登录）
        try {
            JSONObject me = fetchRaccoonUserInfo(c, spec);
            if (me != null) {
                String name = firstNonEmpty(me, "name", "nickname");
                if (!name.isEmpty()) c.nickname = name;
                String office = me.optString("office_identity", "");
                if (!office.isEmpty()) c.officeIdentity = office;
            }
        } catch (IOException ignored) {
        }

        finishChannel(c);
        return PollResult.ok(c, "登录成功");
    }

    /**
     * Raccoon 账号信息（昵称 / 组织标识）。
     *
     * <p>2026-12-15 再按插件细分：`user_info` 用 `raccoonHeaders(credential)`，
     * 有 Content-Type、**没有**平台/版本（那两项只给积分接口）；设备 ID 有才发。
     * 不混 WorkBuddy 的通用头。
     */
    private static JSONObject fetchRaccoonUserInfo(Channel channel, LoginProviders.Spec spec) throws IOException {
        String url = spec.endpoint + "/api/web/auth/v1/user_info";
        try {
            JSONObject body = LoginProviders.requestRaccoon("GET", url, channel, null,
                    12_000, false, channel.raccoonDeviceId);
            return body.optJSONObject("data");
        } catch (IOException e) {
            return null;
        }
    }

    // -----------------------------------------------------------------------
    // 续期
    // -----------------------------------------------------------------------

    /**
     * 各渠道的 token 续期。
     *
     * @return 续期后的渠道；无法续期返回 null（调用方保持原样并如实报错）
     */
    public static Channel refresh(Channel channel) throws IOException {
        if (LoginProviders.QODER.equals(channel.loginType)
                || LoginProviders.QODER_CN.equals(channel.loginType)) {
            return refreshQoder(channel);
        }
        if (LoginProviders.ZCODE.equals(channel.loginType)) return refreshZcode(channel);
        if (LoginProviders.RACCOON.equals(channel.loginType)) return refreshRaccoon(channel);
        if (LoginProviders.MINIMAX.equals(channel.loginType)) return refreshMinimax(channel);
        return null;
    }

    /**
     * MiniMax 的 OAuth 续期（`grant_type=refresh_token`）。
     *
     * <p>与登录同一个端点、同样是 form-urlencoded。三条判定要注意：
     * <ul>
     *   <li>`scope` 与 `audience` 必须一起带 —— 少了换到的令牌 scope 不含
     *       `agent.default`，聊天会被拒；</li>
     *   <li>响应可能不给新的 `refresh_token`，那就**保留旧的**（不能清空）；</li>
     *   <li>`token_type` 不是 Bearer 属于异常，宁可返回 null 让界面提示重登录。</li>
     * </ul>
     */
    private static Channel refreshMinimax(Channel channel) throws IOException {
        if (channel.refreshToken == null || channel.refreshToken.isEmpty()) return null;
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.MINIMAX);
        if (spec == null) return null;

        String form = "grant_type=refresh_token"
                + "&refresh_token=" + urlEncode(channel.refreshToken)
                + "&client_id=" + urlEncode(MinimaxBridge.CLIENT_ID)
                + "&scope=" + urlEncode(MinimaxBridge.SCOPE)
                + "&audience=" + urlEncode(MinimaxBridge.AUDIENCE);

        String url = MinimaxBridge.ACCOUNT_BASE + MinimaxBridge.TOKEN_PATH;
        HttpResult r = requestForm(url, spec, form);
        if (r.status < 200 || r.status >= 300) return null;
        JSONObject body;
        try {
            body = new JSONObject(r.body);
        } catch (Exception e) {
            return null;
        }
        String access = body.optString("access_token", "");
        if (access.isEmpty()) return null;
        String tokenType = body.optString("token_type", "");
        if (!tokenType.isEmpty() && !"bearer".equalsIgnoreCase(tokenType)) return null;

        Channel c = copyOf(channel);
        c.accessToken = access;
        String nextRefresh = body.optString("refresh_token", "");
        if (!nextRefresh.isEmpty()) c.refreshToken = nextRefresh;
        long expiresIn = body.optLong("expires_in", 0L);
        long jwtExp = MinimaxBridge.jwtExpiresAt(access);
        c.expiresAt = jwtExp > 0 ? jwtExp
                : (expiresIn > 0 ? System.currentTimeMillis() + expiresIn * 1000L : 0L);
        return c;
    }

    private static Channel refreshQoder(Channel channel) throws IOException {
        if (channel.refreshToken.isEmpty()) return null;
        LoginProviders.Spec spec = LoginProviders.specOf(channel.loginType);
        if (spec == null) return null;

        JSONObject req = new JSONObject();
        try {
            req.put("refresh_token", channel.refreshToken);
            req.put("machine_id", channel.machineId == null ? "" : channel.machineId);
        } catch (Exception ignored) {
        }
        String url = spec.openApiBase + "/api/v1/deviceToken/refresh";
        // 插件 refreshCredential：Content-Type / Accept / User-Agent: qoder/1.0.0，
        // **不带 Authorization**（凭据就是 body 里的 refresh_token）。
        HttpResult r = requestRawWithHeaders("POST", url, req.toString(), new String[][]{
                {"Content-Type", "application/json"},
                {"Accept", "application/json"},
                {"User-Agent", "qoder/1.0.0"},
        }, TIMEOUT_MS);
        if (r.status < 200 || r.status >= 300) return null;
        JSONObject body;
        try {
            body = new JSONObject(r.body);
        } catch (Exception e) {
            return null;
        }
        String access = firstNonEmpty(body, "token", "device_token", "access_token");
        if (access.isEmpty()) return null;

        Channel c = copyOf(channel);
        c.accessToken = access;
        String nextRefresh = firstNonEmpty(body, "refresh_token", "refreshToken");
        if (!nextRefresh.isEmpty()) c.refreshToken = nextRefresh;
        c.expiresAt = readTimestamp(body.opt("expires_at") != null
                ? body.opt("expires_at") : body.opt("expiresAt"));
        if (c.expiresAt <= 0) c.expiresAt = LoginProviders.jwtExpiresAt(access);
        return c;
    }

    private static Channel refreshZcode(Channel channel) throws IOException {
        // ZCode 的业务令牌由 ChatGPT 侧 OAuth 发行，没有公开 refresh 端点；
        // 拿 zcode JWT 自行续期属于未验证行为，这里如实返回 null（界面提示重新登录）。
        return null;
    }

    private static Channel refreshRaccoon(Channel channel) throws IOException {
        if (channel.refreshToken.isEmpty()) return null;
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.RACCOON);
        if (spec == null) return null;

        JSONObject req = new JSONObject();
        try {
            req.put("refresh_token", channel.refreshToken);
        } catch (Exception ignored) {
        }
        String url = spec.endpoint + "/api/web/auth/v1/refresh";
        // 插件 refreshRaccoonCredential 走 postJson：只有 Content-Type，
        // **不带 Authorization**（凭据就是 refresh_token 本身），也不带平台/版本。
        HttpResult r = requestRaw("POST", url, spec, null, req.toString(), TIMEOUT_MS);
        if (r.status < 200 || r.status >= 300) return null;
        JSONObject body;
        try {
            body = new JSONObject(r.body);
        } catch (Exception e) {
            return null;
        }
        JSONObject data = body.optJSONObject("data");
        if (data == null) return null;
        String access = data.optString("access_token", "");
        if (access.isEmpty()) return null;

        Channel c = copyOf(channel);
        c.accessToken = access;
        String nextRefresh = data.optString("refresh_token", "");
        if (!nextRefresh.isEmpty()) c.refreshToken = nextRefresh;
        c.expiresAt = LoginProviders.jwtExpiresAt(access);
        return c;
    }

    // -----------------------------------------------------------------------
    // 登录后的收尾：拉模型
    // -----------------------------------------------------------------------

    /**
     * 登录成功后统一收尾：建渠道对象、拉一次模型清单。
     *
     * <p>只有 Raccoon 有可信的模型目录接口（`/api/web/llm/v2/models` 之类未必存在，
     * 因此这里**优先真实接口，失败才退内置表**）；Qoder / ZCode 上游没有目录接口，
     * 用内置表并在界面标注来源（`hasLiveModelCatalog` 决定标注）。
     */
    private static void finishChannel(Channel channel) {
        channel.enabled = true;
        channel.modelsUpdatedAt = System.currentTimeMillis();
        try {
            java.util.List<String> models = fetchModels(channel);
            if (!models.isEmpty()) {
                channel.cachedModels = models;
                return;
            }
        } catch (IOException ignored) {
            // 拉不到就走内置表
        }
        if (channel.manualModels.isEmpty() && !LoginProviders.hasLiveModelCatalog(channel.loginType)) {
            // ⚠ 统一走 applyBuiltinModels：它会按 loginType 选对区域规格。
            // 原来这里调的是无参的 qoderBuiltinSpecs()（= 国际版），
            // Qoder 中国版渠道会混进国际版规格。
            LoginProviders.applyBuiltinModels(channel);
        }
    }

    /**
     * 拉该渠道的模型清单。
     *
     * <p>只有 Raccoon 有目录端点：`GET /api/web/llm/v2/model_catalog`
     * （实测无 token 时 401 = 存在且要鉴权；`/llm/v2/models` 才是 404）。
     * 目录返回空（没权限 / 没开通）时返回空列表，由调用方退回内置表 ——
     * 内置表同样带积分倍率，界面不会因此少信息。
     *
     * <p>Qoder / ZCode 上游没有目录端点（Qoder 的 `/sash/api/v1/me/models`
     * 等路径全 404，同一 token 调其它接口都 200），所以这里返回空。
     */
    static java.util.List<String> fetchModels(Channel channel) throws IOException {
        if (LoginProviders.RACCOON.equals(channel.loginType)) {
            // 端点存在（`/api/web/llm/v2/model_catalog`，无 token 时 401），
            // 但没权限 / 没开通时会返回空 —— 交给调用方退回内置表。
            LoginProviders.Catalog cat = LoginProviders.fetchRaccoonModels(channel);
            if (!cat.ids.isEmpty()) {
                channel.modelSpecs.clear();
                channel.modelSpecs.putAll(cat.specs);
            }
            return new java.util.ArrayList<>(cat.ids);
        }
        return new java.util.ArrayList<>();
    }

    // -----------------------------------------------------------------------
    // 工具
    // -----------------------------------------------------------------------

    /** 裸 HTTP 结果。 */
    static class HttpResult {
        int status;
        String body = "";
    }

    private static Channel newChannel(String loginType) {
        Channel c = new Channel();
        c.id = loginType;
        c.loginType = loginType;
        c.kind = Channel.KIND_LOGIN;
        LoginProviders.Spec spec = LoginProviders.specOf(loginType);
        c.name = spec == null ? loginType : spec.displayName;
        c.baseUrl = inferBaseUrl(loginType);
        return c;
    }

    /** 聊天转发的基址（各渠道的 chat/completions 前缀不同；统一走一张表）。 */
    static String inferBaseUrl(String loginType) {
        return LoginProviders.chatBaseFor(loginType);
    }

    /** 深拷贝渠道（避免就地改 UI 持有的对象）。 */
    static Channel copyOf(Channel src) {
        return Channel.fromJson(src.toJson());
    }

    /** PKCE verifier：43–128 位，字符集严格按 RFC 7636。 */
    static String randomPkceVerifier() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";
        java.security.SecureRandom random = new java.security.SecureRandom();
        int length = 64;
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i += 1) {
            sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    /**
     * `base64url(sha256(text))`，去掉 padding。
     *
     * <p>为什么不用 `android.util.Base64`：这个类只存在于 Android，
     * 桌面验证（`verify/VerifyLogin.java`）跑同一份代码时会 `NoClassDefFoundError`。
     * 手写 base64url 只有十几行，换来「同一份实现两端都能跑」——
     * 而 PKCE 算错的症状是「浏览器里登录完了，轮询永远拿不到 token」，
     * 那种问题必须在离线的验证里就能发现。
     */
    static String sha256Base64Url(String text) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            return base64UrlNoPadding(digest);
        } catch (Exception e) {
            return text;
        }
    }

    /** 标准 base64 的 URL 安全变体，去掉尾部 `=`（RFC 4648 §5）。 */
    static String base64UrlNoPadding(byte[] data) {
        final char[] alphabet =
                "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();
        StringBuilder sb = new StringBuilder((data.length * 4 + 2) / 3);
        int i = 0;
        while (i + 3 <= data.length) {
            int chunk = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8) | (data[i + 2] & 0xFF);
            sb.append(alphabet[(chunk >>> 18) & 0x3F]);
            sb.append(alphabet[(chunk >>> 12) & 0x3F]);
            sb.append(alphabet[(chunk >>> 6) & 0x3F]);
            sb.append(alphabet[chunk & 0x3F]);
            i += 3;
        }
        int rest = data.length - i;
        if (rest == 1) {
            int chunk = (data[i] & 0xFF) << 16;
            sb.append(alphabet[(chunk >>> 18) & 0x3F]);
            sb.append(alphabet[(chunk >>> 12) & 0x3F]);
        } else if (rest == 2) {
            int chunk = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8);
            sb.append(alphabet[(chunk >>> 18) & 0x3F]);
            sb.append(alphabet[(chunk >>> 12) & 0x3F]);
            sb.append(alphabet[(chunk >>> 6) & 0x3F]);
        }
        return sb.toString();
    }

    /** 读时间戳：支持秒 / 毫秒 / ISO 字符串。 */
    static long readTimestamp(Object raw) {
        if (raw == null) return 0L;
        if (raw instanceof Number) {
            double v = ((Number) raw).doubleValue();
            if (v <= 0) return 0L;
            return v < 1e12 ? (long) (v * 1000) : (long) v;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) return 0L;
        try {
            long v = Long.parseLong(text);
            return v < 1e12 ? v * 1000 : v;
        } catch (NumberFormatException ignored) {
        }
        return LoginProviders.parseDate(text);
    }

    static String firstNonEmpty(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.optString(k, "");
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    // ---- HTTP ----

    private static JSONObject requestJson(String method, String url, LoginProviders.Spec spec,
                                          Channel credential, String body, int timeoutMs) throws IOException {
        HttpResult r = requestRaw(method, url, spec, credential, body, timeoutMs);
        if (r.status < 200 || r.status >= 300) {
            throw new IOException("HTTP " + r.status + (r.body.isEmpty() ? "" : "：" + shrink(r.body)));
        }
        try {
            return new JSONObject(r.body);
        } catch (Exception e) {
            throw new IOException("响应不是 JSON（HTTP " + r.status + "）：" + shrink(r.body));
        }
    }

    /** 给同包内其它类用的包内版本（{@link RaccoonLoginActivity} 取账号信息用）。 */
    static JSONObject requestJsonPublic(String method, String url, LoginProviders.Spec spec,
                                        Channel credential, String body, int timeoutMs) throws IOException {
        return requestJson(method, url, spec, credential, body, timeoutMs);
    }

    static HttpResult requestRaw(String method, String url, LoginProviders.Spec spec,
                                 Channel credential, String body, int timeoutMs) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", spec == null
                    ? "MobileModelHub/1.0" : spec.userAgent);
            if (credential != null && !credential.accessToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + credential.accessToken);
                if (!credential.officeIdentity.isEmpty()) {
                    conn.setRequestProperty("X-Org-Code", credential.officeIdentity);
                }
            }
            // 指纹伪装：登录 / 续期 / 探测三条路径共用本方法，接一次就全覆盖。
            // credential 为空时（登录早期）按 spec 的 loginType 取画像 ——
            // 目标是「登录用的客户端」与「聊天用的客户端」是同一个人。
            if (credential != null) {
                Fingerprint.apply(conn, credential);
            } else {
                for (String[] h : Fingerprint.extraFor(spec == null ? "" : spec.loginType)) {
                    if (h != null && h.length >= 2 && conn.getRequestProperty(h[0]) == null) {
                        conn.setRequestProperty(h[0], h[1]);
                    }
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                OutputStream os = conn.getOutputStream();
                os.write(body.getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.close();
            }
            HttpResult r = new HttpResult();
            r.status = conn.getResponseCode();
            InputStream is = r.status >= 200 && r.status < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            r.body = is == null ? "" : new String(readAll(is), StandardCharsets.UTF_8);
            return r;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String shrink(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return t.length() <= 200 ? t : t.substring(0, 200) + "…";
    }

    /**
     * 只发**显式给定**的请求头（不掺任何渠道默认头）。
     *
     * <p>为什么需要它：ZCode 的 CLI 授权流是插件里唯一一条「头集合完全手写」的
     * 链路 —— `Authorization: Bearer &lt;flowSecret&gt;` / `User-Agent: ZCode/&lt;ver&gt;` /
     * `HTTP-Referer` / `X-ZCode-App-Version` / `X-Platform: win32`。若复用
     * {@link #requestRaw}（它会发 `Accept`、Spec UA，还会调
     * {@code Fingerprint.apply} 补 `Accept-Language` 等），这条请求就会带上
     * 官方 CLI 登录时**不会出现**的头。按用户「全部按插件规格」的决定，
     * 这里做一条干净的通道，只发调用方给的那几个。
     *
     * @param headers 二维数组 {{name, value}, …}
     */
    static HttpResult requestRawWithHeaders(String method, String url, String body,
                                            String[][] headers, int timeoutMs) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            if (headers != null) {
                for (String[] h : headers) {
                    if (h != null && h.length >= 2) conn.setRequestProperty(h[0], h[1]);
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                OutputStream os = conn.getOutputStream();
                os.write(body.getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.close();
            }
            HttpResult r = new HttpResult();
            r.status = conn.getResponseCode();
            InputStream is = r.status >= 200 && r.status < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            r.body = is == null ? "" : new String(readAll(is), StandardCharsets.UTF_8);
            return r;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * `application/x-www-form-urlencoded` 的 POST（MiniMax OAuth 专用）。
     *
     * <p>为什么不复用 {@link #requestRaw}：那个方法写死了
     * `Content-Type: application/json`。MiniMax 的 OAuth 端点只接受表单编码，
     * 发 JSON 会回 400 —— 而 400 的文案里不会说「content-type 不对」，
     * 看起来像参数问题，很容易被误判成 `client_id` 写错。
     */
    static HttpResult requestForm(String url, LoginProviders.Spec spec, String formBody) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("User-Agent", spec == null ? "MobileModelHub/1.0" : spec.userAgent);
            // 指纹伪装：OAuth 换令牌 / 续期（MiniMax 走表单编码）。
            // 这里没有渠道对象，按 spec 的 loginType 取画像。
            for (String[] h : Fingerprint.extraFor(spec == null ? "" : spec.loginType)) {
                if (h != null && h.length >= 2 && conn.getRequestProperty(h[0]) == null) {
                    conn.setRequestProperty(h[0], h[1]);
                }
            }
            byte[] bytes = formBody == null ? new byte[0] : formBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            HttpResult r = new HttpResult();
            r.status = conn.getResponseCode();
            InputStream is = r.status >= 200 && r.status < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            r.body = is == null ? "" : new String(readAll(is), StandardCharsets.UTF_8);
            return r;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 截断到 n 个字符（带省略号），用于错误文案。 */
    static String truncateText(String text, int n) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
