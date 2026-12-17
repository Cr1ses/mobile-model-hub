package com.wbgateway;

import java.io.ByteArrayOutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Qoder cosy 协议：加密与签名原语。
 *
 * 协议实现参考 dsh-connect-qoder 的 src/cosy.ts（MIT）与
 * fengyinxia/qoder2api 的 qoder_auth.py，逐项对齐后在本机实测通过。
 *
 * 关键点（与常见误解不同）：
 *   1. 会话加密是 **AES-128-CBC**（不是 GCM），IV 直接等于密钥；
 *   2. `info` 是 base64(AES-CBC(identityJson))，不是 nonce 前缀拼接；
 *   3. `cosyKey` 是 base64(RSA-PKCS1v1.5(tempKey))，不是 OAEP；
 *   4. 签名是 md5(payloadB64 \n cosyKey \n date \n body \n pathSig)，
 *      密钥不参与——它是**确定性拼接哈希**，因此可纯 Java 复现；
 *   5. body 必须用 cosyEncode（标准 base64 → n/3 三块重排 → 自定义字母表）。
 */
public final class QoderCosy {

    /** cosy 自定义 base64 字母表。 */
    public static final String CUSTOM_ALPHABET =
        "_doRTgHZBKcGVjlvpC,@aFSx#DPuNJme&i*MzLOEn)sUrthbf%Y^w.(kIQyXqWA!";
    private static final String STD_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    /** 自定义填充符。 */
    public static final char CUSTOM_PAD = '$';

    /** Qoder 网关 RSA 公钥（1024 位，DER 的 base64）。 */
    public static final String SERVER_PUBKEY_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDA8iMH5c02LilrsERw9t6P"
      + "v5Nc4k6Pz1EaDicBMpdpxKduSZu5OANqUq8er4GM95omAGIOPOh+Nx0spthY"
      + "A2BqGz+l6HRkPJ7S236FZz73In/KVuLnwI8JJ2CbuJap8kvheCCZpmAWpb/c"
      + "Px/3Vr/J6I17XcW+ML9FoCI6AOvOzwIDAQAB";

    /**
     * cosy 客户端版本（身份的一部分）。
     *
     * <p>2026-12-14 按 dsh-our-free-model 的 channel-pack 规格对齐：插件的
     * `qoder-wasm.ts` 用的是 `1.1.49`（旧值 `0.1.43`）。这个值会进入
     * Bearer 载荷（`cosyVersion` 字段）参与签名，与请求头
     * {@link #COSY_VERSION_HEADER} 是**两处**独立的值。
     */
    public static final String COSY_VERSION = "1.1.49";

    /**
     * `cosy-clienttype` 与 `cosy-version` 请求头的值（**与上面的 COSY_VERSION 不是一回事**）。
     *
     * <h3>为什么这两个值回到 5 / 1.1.49</h3>
     *
     * <p>2026-12-14 用户决定**全部按 dsh-our-free-model（channel-pack）规格改**。
     * 插件的 `qoder-wasm.ts` / `qoder-product.ts` 里 `clientMetadata` 用的是
     * CLI 身份 `client_type: "5"` / `business_product: "cli"` /
     * `business_type: "agent"` / `scene: "assistant"`，`COSY_VERSION` 为
     * `1.1.49`。本实现早先按另一个参考实现（dsh-connect-qoder 1.27.x）的实测
     * 改成了 `10 / 1.1.69`，两边冲突，以插件为准统一。
     *
     * <p>⚠ 仍然必须**成对**使用：只改一个会得到「签名的协议头与请求头不一致」，
     * 最坏情况是 chat 直接 403 code 112。
     *
     * <p>⚠ 进 bearer **载荷**的 {@link #COSY_VERSION} 与这里的头值一起变成
     * `1.1.49` —— 本次是**一起对齐插件**，不再像上一版那样刻意保持两个不同的值。
     */
    public static final String COSY_CLIENT_TYPE = "5";
    /** 见 {@link #COSY_CLIENT_TYPE}：必须与它成对使用。 */
    public static final String COSY_VERSION_HEADER = "1.1.49";

    /**
     * `cosy-business-product` 的值。
     *
     * <p>2026-12-14 随插件对齐为 `cli`（插件 `qoder-product.ts` 的
     * `clientMetadata.business_product`）。注意这只被 cosy 推理头用；
     * 积分 / 活动那条 `/sash/` 路径用的是**另一套**身份
     * （`Cosy-ClientType: 10` 桌面 app），两套不要混。
     */
    public static final String COSY_BUSINESS_PRODUCT = "cli";

    /**
     * cosy 机器类型：**固定 `"5"`**。
     *
     * <p>2026-12-15 用 dsh-our-free-model 的真实 WASM 跑出聊天请求头后确认：
     * `Cosy-MachineType` 恒为 5，与指纹派生值无关；`Cosy-MachineToken`
     * **就是同一个 machineId**（不是 sha512 派生串）。旧实现把
     * `fingerprint()` 的 fp[1] / fp[2] 当类型 / 令牌发出去，属于自造字段值。
     */
    public static final String COSY_MACHINE_TYPE = "5";

    /**
     * cosy 数据策略：插件 `dataPolicyAgreed` 默认 false，WASM 输出 `disagree`。
     * 旧实现无条件写 `agree`，与官方 CLI 请求不一致。
     */
    public static final String COSY_DATA_POLICY = "disagree";

    /**
     * 官方 CLI 的 User-Agent。
     *
     * <p>cosy 推理端点认的是**桌面 CLI 的 Go 客户端身份**。原来用的
     * `qoder/1.0.0` 是网页版的 UA，与 COSY 签名那套协议不是一套身份 ——
     * 「UA 与协议头互相矛盾」本身就是一条可被挑出来的特征。
     */
    public static final String USER_AGENT = "Go-http-client/2.0";

    /** jobToken 交换端点（cosy 签名族里的「旧式签名」那一条）。 */
    public static final String JOB_TOKEN_PATH = "/algo/api/v3/user/jobToken?Encode=1";

    /**
     * 模型目录端点（cosy 签名族，Bearer 形式）。
     *
     * <p>⚠ 2026-12-14 按 dsh-our-free-model 的 `qoder-catalog.ts` 去掉了
     * `?Encode=1`：插件是用 WASM 的 `prepareAuthRequest({path:"/algo/api/v2/model/list",
     * method:"GET"})` 发的，**没有那个 query**。Encode=1 是 APK 早期沿用
     * jobToken 那条路径的写法（那条确实要它），目录不需要。
     */
    public static final String MODEL_LIST_PATH = "/algo/api/v2/model/list";

    /**
     * 旧式签名的 appcode 与密钥。
     *
     * <p>jobToken 交换用的是**另一套**签名（不是 Bearer COSY 那套）：
     * <pre>signature = md5("cosy&amp;${COSY_SECRET_B64}&amp;${rfc1123Date}")</pre>
     * 这个密钥是公开的（参考实现与多个克隆都用它），它的作用只是「声明这是一个
     * cosy 客户端」，不是真正的秘密 —— 真正的凭据是 PAT 本身。
     */
    private static final String LEGACY_APPCODE = "cosy";
    private static final String LEGACY_SECRET_B64 = "d2FyLCB3YXIgbmV2ZXIgY2hhbmdlcw==";

    private static final char[] S2C = new char[128];
    private static final char[] C2S = new char[128];

    static {
        for (int i = 0; i < 128; i++) {
            S2C[i] = 0;
            C2S[i] = 0;
        }
        for (int i = 0; i < 64; i++) {
            S2C[STD_ALPHABET.charAt(i)] = CUSTOM_ALPHABET.charAt(i);
            C2S[CUSTOM_ALPHABET.charAt(i)] = STD_ALPHABET.charAt(i);
        }
        S2C['='] = CUSTOM_PAD;
        C2S[CUSTOM_PAD] = '=';
    }

    private QoderCosy() {}

    // ---------- 自定义 base64 ----------

    /** 标准 base64 → n/3 三块重排 → 自定义字母表。 */
    public static String cosyEncode(byte[] plain) {
        String std = java.util.Base64.getEncoder().encodeToString(plain);
        int n = std.length();
        int a = n / 3;
        String rearranged = std.substring(n - a) + std.substring(a, n - a) + std.substring(0, a);
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            char ch = rearranged.charAt(i);
            char m = ch < 128 ? S2C[ch] : 0;
            if (m == 0) throw new IllegalArgumentException("cosy encode: 字符不在字母表内: " + ch);
            sb.append(m);
        }
        return sb.toString();
    }

    /** cosyEncode 的逆运算。 */
    public static byte[] cosyDecode(String encoded) {
        StringBuilder mapped = new StringBuilder(encoded.length());
        for (int i = 0; i < encoded.length(); i++) {
            char ch = encoded.charAt(i);
            char s = ch < 128 ? C2S[ch] : 0;
            if (s == 0) throw new IllegalArgumentException("cosy decode: 字符不在自定义字母表内: " + ch);
            mapped.append(s);
        }
        String m = mapped.toString();
        int n = m.length();
        int a = n / 3;
        String std = m.substring(n - a) + m.substring(a, n - a) + m.substring(0, a);
        return java.util.Base64.getDecoder().decode(std);
    }

    // ---------- 加密原语 ----------

    /** AES-128-CBC + PKCS7，IV = key。 */
    public static byte[] aesCbcEncrypt(byte[] plain, byte[] key) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
        return c.doFinal(plain);
    }

    /** AES-128-CBC 解密。 */
    public static byte[] aesCbcDecrypt(byte[] enc, byte[] key) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
        return c.doFinal(enc);
    }

    /** RSA PKCS1v1.5 加密（网关公钥）。 */
    public static byte[] rsaEncrypt(byte[] plain) throws Exception {
        Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        c.init(Cipher.ENCRYPT_MODE,
                java.security.KeyFactory.getInstance("RSA").generatePublic(
                        new java.security.spec.X509EncodedKeySpec(
                                java.util.Base64.getDecoder().decode(SERVER_PUBKEY_B64))));
        return c.doFinal(plain);
    }

    // ---------- 会话 ----------

    /** 一次 cosy 会话的全部签名要素。 */
    public static final class Session {
        public byte[] tempKey;
        public String cosyKey;
        public String info;
        String uid;
        String securityOauthToken;
        String machineId;
        String machineToken;
        String machineType;
    }

    /**
     * 新建会话：随机 16 字节临时密钥 → cosyKey / info。
     *
     * `machineId` 用账号真实值；设备指纹派生值在 CN 网关实测也能通过，
     * 但真实值更稳（见 QoderCosy.fingerprint 注释）。
     */
    public static Session newSession(String uid, String name, String securityOauthToken,
                              String machineId, String machineToken, String machineType)
            throws Exception {
        byte[] rnd = new byte[16];
        new SecureRandom().nextBytes(rnd);
        String hex = hex(rnd);
        byte[] tempKey = hex.substring(0, 16).getBytes("UTF-8");

        Session s = new Session();
        s.tempKey = tempKey;
        s.cosyKey = java.util.Base64.getEncoder().encodeToString(rsaEncrypt(tempKey));
        s.uid = uid;
        s.securityOauthToken = securityOauthToken;
        s.machineId = machineId;
        s.machineToken = machineToken;
        s.machineType = machineType;

        Map<String, String> id = new LinkedHashMap<String, String>();
        id.put("name", name == null ? "" : name);
        id.put("aid", uid);
        id.put("uid", uid);
        id.put("yx_uid", "");
        id.put("organization_id", "");
        id.put("organization_name", "");
        id.put("user_type", "personal_standard");
        id.put("security_oauth_token", securityOauthToken);
        id.put("refresh_token", "");
        s.info = java.util.Base64.getEncoder().encodeToString(
                aesCbcEncrypt(json(id).getBytes("UTF-8"), tempKey));
        return s;
    }

    /**
     * Bearer 载荷：键序字典序的 JSON，标准 base64。
     *
     * 键序必须字典序（cosyVersion < ideVersion < info < requestId < version），
     * 因为签名直接对这个 base64 串做哈希——顺序变了签名就错。
     */
    public static String buildPayloadB64(String info) {
        Map<String, String> p = new LinkedHashMap<String, String>();
        p.put("cosyVersion", COSY_VERSION);
        p.put("ideVersion", "");
        p.put("info", info);
        p.put("requestId", UUID.randomUUID().toString());
        p.put("version", "v1");
        return java.util.Base64.getEncoder().encodeToString(
                json(p).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 请求签名：md5(payloadB64\ncosyKey\ndate\nbody\npathSig)。 */
    public static String signRequest(String payloadB64, String cosyKey, String cosyDate,
                              String body, String pathSig) throws Exception {
        return md5Hex(payloadB64 + "\n" + cosyKey + "\n" + cosyDate + "\n" + body + "\n" + pathSig);
    }

    /** 组装 Authorization 头。 */
    public static String composeBearer(String payloadB64, String sig) {
        return "Bearer COSY." + payloadB64 + "." + sig;
    }

    /** 从完整 URL 派生签名路径：去掉 /algo 前缀，不含查询串。 */
    public static String pathSigFrom(String fullUrl) {
        String path;
        try {
            path = java.net.URI.create(fullUrl).getPath();
        } catch (Exception e) {
            path = fullUrl;
        }
        if (path == null) path = "";
        return path.startsWith("/algo") ? path.substring("/algo".length()) : path;
    }

    /** 当前 UTC 时间的 RFC1123 表示（**jobToken 交换的旧式签名**用它）。 */
    public static String rfc1123() {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date());
    }

    /**
     * 当前 UTC 时间的 **Unix 秒**字符串（`cosy-date` 头 + Bearer 签名用它）。
     *
     * <h3>这是一个真 bug 的修复点</h3>
     *
     * 原来 chat / probe 两条路径的 `cosy-date` 用的是 {@link #rfc1123()}，
     * 即 `Fri, 05 Dec 2026 05:30:00 GMT`。但 cosy 的 **Bearer 签名族**要的是
     * **Unix 秒**（`1764999000`）—— 参考实现里是
     * `String(Math.floor(Date.now() / 1e3))`，而 RFC1123 只出现在
     * `jobToken` 那条**旧式签名**路径上。
     *
     * <p>两者混用的后果很隐蔽：签名与头**用的是同一个错值**，所以服务端
     * 「验签」是能过的（它按你给的值重算），但时间戳窗口校验会把请求当成
     * 畸形时间 —— 表现为「签名有效、登录态也有效，就是不出字」。
     *
     * @return 形如 `1764999000`
     */
    public static String cosyDateSeconds() {
        return String.valueOf(System.currentTimeMillis() / 1000L);
    }

    /**
     * 旧式签名：`md5("cosy&${secret}&${rfc1123 date}")`。
     *
     * <p>只用于 **jobToken 交换**（`/algo/api/v3/user/jobToken`）。签名族不同：
     * 那条路径不认 `Authorization: Bearer COSY.…`，认的是
     * `signature` + `date` + `appcode` 三个头。
     */
    public static String signLegacy(String rfc1123Date) throws Exception {
        return md5Hex(LEGACY_APPCODE + "&" + LEGACY_SECRET_B64 + "&" + rfc1123Date);
    }

    // ---------- 设备指纹 ----------

    /** 由账号 uid 派生的稳定设备指纹（对应 cosy.ts 的 deriveFingerprint）。 */
    public static String[] fingerprint(String uid) throws Exception {
        String id = md5Hex("machine:" + uid);
        String type = md5Hex("machinetype:" + uid).substring(0, 18);
        String token = sha512B64Url("machinetoken:" + uid).substring(0, 43);
        return new String[] {id, type, token};
    }

    /**
     * 由种子派生稳定 machineId（`md5("machine:" + seed)`）。
     *
     * <p>只取旧指纹的第一个值；**type / token 不再从指纹派生** —— 按真实
     * WASM 输出，machineType 恒 `"5"`、machineToken 与 machineId 相同。
     * 种子为空时退回随机 UUID（绝不把 uid 本身当机器 ID）。
     */
    public static String deriveMachineId(String seed) {
        String s = seed == null ? "" : seed;
        if (s.isEmpty()) return UUID.randomUUID().toString();
        try {
            return md5Hex("machine:" + s);
        } catch (Exception e) {
            return UUID.randomUUID().toString();
        }
    }

    // ---------- jobToken 交换 ----------

    /**
     * 一次 jobToken 交换的结果。
     *
     * <p>`securityOauthToken` 是后续所有 cosy 请求里 `security_oauth_token`
     * 字段的正确来源 —— **这是 Qoder 反代失效的第二层、也是真正致命的一层原因**。
     */
    public static final class JobToken {
        /** 账号 uid（cosy 身份里的 uid / aid）。 */
        public String uid = "";
        /** 真实昵称。 */
        public String name = "";
        /** 换来的 `jt-…` 令牌 —— 必须放进身份的 `security_oauth_token`。 */
        public String securityOauthToken = "";
        /** 换来的 `jrt-…` 续期令牌。 */
        public String refreshToken = "";
        /** 过期时间（毫秒时间戳）。 */
        public long expireTime = 0L;
        /** 用户类型（`personal_standard` 等）。 */
        public String userType = "personal_standard";
    }

    /**
     * 用 PAT / refresh token 换 jobToken。
     *
     * <h3>为什么非有这一步不可</h3>
     *
     * cosy 的 Bearer 载荷里带一个**加密的身份 JSON**，其中
     * `security_oauth_token` 必须是 jobToken 交换产出的 `jt-…` 令牌。
     *
     * <p>实测（2026-12-05，真实 PAT，两区域各打一遍）把这一条钉死了：
     * <pre>
     * security_oauth_token = PAT（pt-…）  → {"code":"105","message":"Login expired"}
     * security_oauth_token = jt-…（本方法） → 正常受理（返回业务码，如 10605 排队）
     * </pre>
     *
     * <p>也就是说：**签名本身是对的**（错的签名会被单独拦下并回
     * `{"code":"101","message":"Signature invalid"}`），但身份里放 PAT 会被
     * 判成「登录态过期」。而网关此前正是直接把 `accessToken`（= PAT）塞进
     * `security_oauth_token` —— 于是每条聊天请求都稳定得到
     * 「签名有效 + 登录过期」，在界面上看起来就是「反代不通」。
     *
     * <h3>请求形状</h3>
     * <pre>
     * POST {gateway}/algo/api/v3/user/jobToken?Encode=1
     *   date: &lt;RFC1123&gt;      signature: md5("cosy&amp;${secret}&amp;${date}")
     *   body: cosyEncode({"payload":"{\"personalToken\":…}","encodeVersion":"1"})
     * → {"id","name","securityOauthToken","refreshToken","expireTime","userType"}
     * </pre>
     *
     * @param base      cosy 网关根地址（{@link LoginProviders#qoderAlgoBase}）
     * @param credential PAT（`pt-…`）或续期令牌（`drt-…`）
     * @return 交换结果；失败抛 IOException（消息可直接展示）
     */
    public static JobToken exchangeJobToken(String base, String credential) throws Exception {
        return exchangeJobToken(base, credential, "");
    }

    /**
     * 带显式 machineId 的 jobToken 交换（与聊天 / 目录共用同一个机器身份）。
     *
     * <p>真实 WASM 实测：`cosy-machinetoken` == `cosy-machineid`，
     * `cosy-machinetype` 恒 `"5"`。旧实现按凭据再派生 fp[1] / fp[2]，
     * 等于同一条账号下每次交换都换一台「机器」，这里统一由调用方传入
     * 渠道持久化的 machineId。传空时仍按凭据派生 fp[0]（仅兼容旧调用）。
     */
    public static JobToken exchangeJobToken(String base, String credential, String machineId) throws Exception {
        if (base == null || base.isEmpty()) throw new java.io.IOException("Qoder 网关地址未知");
        if (credential == null || credential.isEmpty()) {
            throw new java.io.IOException("Qoder 缺少凭据（PAT 或 refresh token）");
        }

        boolean isRefresh = credential.startsWith("drt-");
        String mid = machineId == null ? "" : machineId.trim();
        if (mid.isEmpty()) mid = deriveMachineId("cred:" + credential);

        org.json.JSONObject payload = new org.json.JSONObject();
        try {
            payload.put("personalToken", isRefresh ? "" : credential);
            payload.put("securityOauthToken", "");
            payload.put("refreshToken", isRefresh ? credential : "");
            payload.put("needRefresh", isRefresh);
            payload.put("authInfo", new org.json.JSONObject());
        } catch (Exception e) {
            throw new java.io.IOException("构造 jobToken 请求失败：" + e.getMessage());
        }
        org.json.JSONObject outer = new org.json.JSONObject();
        try {
            // ⚠ payload 是**字符串**，不是嵌套对象：上游按 cosyEncode 解开后
            //   再对这一层做 JSON.parse。写成对象会直接被拒。
            outer.put("payload", payload.toString());
            outer.put("encodeVersion", "1");
        } catch (Exception e) {
            throw new java.io.IOException("构造 jobToken 请求失败：" + e.getMessage());
        }

        String encodedBody = cosyEncode(outer.toString().getBytes("UTF-8"));
        String date = rfc1123();                    // ← 旧式签名用 RFC1123
        String sig = signLegacy(date);

        String url = base + JOB_TOKEN_PATH;
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(20_000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("appcode", LEGACY_APPCODE);
            conn.setRequestProperty("login-version", "v2");
            conn.setRequestProperty("date", date);
            conn.setRequestProperty("signature", sig);
            conn.setRequestProperty("cosy-version", COSY_VERSION_HEADER);
            conn.setRequestProperty("cosy-clienttype", COSY_CLIENT_TYPE);
            conn.setRequestProperty("cosy-machineid", mid);
            conn.setRequestProperty("cosy-machinetoken", mid);
            conn.setRequestProperty("cosy-machinetype", COSY_MACHINE_TYPE);

            byte[] bytes = encodedBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            java.io.OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();

            int status = conn.getResponseCode();
            java.io.InputStream in = status >= 200 && status < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = readAllText(in);
            if (status < 200 || status >= 300) {
                throw new java.io.IOException("jobToken 交换失败 HTTP " + status + "：" + truncate(text, 300));
            }

            org.json.JSONObject o;
            try {
                o = new org.json.JSONObject(text);
            } catch (Exception e) {
                throw new java.io.IOException("jobToken 响应不是 JSON：" + truncate(text, 200));
            }
            JobToken jt = new JobToken();
            jt.uid = o.optString("id", "");
            jt.name = o.optString("name", "");
            jt.securityOauthToken = o.optString("securityOauthToken", "");
            jt.refreshToken = o.optString("refreshToken", "");
            jt.expireTime = o.optLong("expireTime", 0L);
            String ut = o.optString("userType", "");
            if (!ut.isEmpty()) jt.userType = ut;
            if (jt.uid.isEmpty() && jt.securityOauthToken.isEmpty()) {
                throw new java.io.IOException("jobToken 响应缺少身份字段：" + truncate(text, 200));
            }
            return jt;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignore) {}
            }
        }
    }

    /**
     * 拉模型目录（`GET {gateway}/algo/api/v2/model/list`）。
     *
     * <p>响应是 `{"chat":[{key, display_name, enable, is_vl, is_default, …}], …}`，
     * **`key` 才是调用用的 id**（`display_name` 是展示名）。
     *
     * @param base   cosy 网关根地址
     * @param uid    账号 uid
     * @param name   昵称（进加密身份）
     * @param oauth  jobToken 换来的 `jt-…` 令牌
     * @param machineId 设备标识（与 chat 用同一个，否则风控会当成两台机器）
     * @return 模型 id（保序）
     */
    public static java.util.List<String> fetchModelList(String base, String uid, String name,
                                                        String oauth, String machineId) throws Exception {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (base == null || base.isEmpty()) return out;
        String url = base + MODEL_LIST_PATH;

        String mid = machineId == null || machineId.isEmpty()
                ? deriveMachineId(uid == null || uid.isEmpty() ? "anon" : uid) : machineId;
        Session s = newSession(uid == null ? "" : uid, name, oauth, mid, mid,
                COSY_MACHINE_TYPE);
        String payloadB64 = buildPayloadB64(s.info);
        String date = cosyDateSeconds();          // ← Bearer 签名族用 Unix 秒
        // GET 没有请求体：签名里的 body 段是空串
        String sig = signRequest(payloadB64, s.cosyKey, date, "", pathSigFrom(url));

        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(20_000);
            conn.setRequestProperty("Accept", "application/json");
            // 真实 WASM 的 prepareAuthRequest：目录请求比聊天多这两条，且没有 UA。
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Authorization", composeBearer(payloadB64, sig));
            conn.setRequestProperty("cosy-key", s.cosyKey);
            conn.setRequestProperty("cosy-user", uid == null ? "" : uid);
            conn.setRequestProperty("cosy-machineid", mid);
            conn.setRequestProperty("cosy-machinetoken", mid);
            conn.setRequestProperty("cosy-machinetype", COSY_MACHINE_TYPE);
            conn.setRequestProperty("cosy-clienttype", COSY_CLIENT_TYPE);
            conn.setRequestProperty("cosy-business-product", COSY_BUSINESS_PRODUCT);
            conn.setRequestProperty("cosy-business-type", "agent");
            conn.setRequestProperty("cosy-scene", "assistant");
            conn.setRequestProperty("cosy-version", COSY_VERSION_HEADER);
            conn.setRequestProperty("cosy-date", date);
            conn.setRequestProperty("cosy-data-policy", COSY_DATA_POLICY);
            // WASM 实测目录认证请求带 Cosy-ClientIp，值就是传入的 machineId。
            conn.setRequestProperty("cosy-clientip", mid);
            conn.setRequestProperty("login-version", "v2");

            int status = conn.getResponseCode();
            java.io.InputStream in = status >= 200 && status < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = readAllText(in);
            if (status < 200 || status >= 300) {
                throw new java.io.IOException("模型目录 HTTP " + status + "：" + truncate(text, 200));
            }
            org.json.JSONObject o = new org.json.JSONObject(text);
            org.json.JSONArray chat = o.optJSONArray("chat");
            if (chat == null) return out;
            for (int i = 0; i < chat.length(); i++) {
                org.json.JSONObject e = chat.optJSONObject(i);
                if (e == null) continue;
                String key = e.optString("key", "");
                if (key.isEmpty()) continue;
                // enable=false 的条目上游表示「当前账号不可用」，仍然收进来：
                // 界面要能显示它并让用户看到真实状态，而不是让它凭空消失。
                if (!out.contains(key)) out.add(key);
            }
            return out;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignore) {}
            }
        }
    }

    /** 读尽输入流并当 UTF-8 文本返回。 */
    private static String readAllText(java.io.InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String truncate(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    // ---------- 工具 ----------

    public static String json(Map<String, String> m) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append("\":\"")
              .append(escape(e.getValue())).append('"');
        }
        return sb.append('}').toString();
    }

    public static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String md5Hex(String s) throws Exception {
        return hex(MessageDigest.getInstance("MD5").digest(s.getBytes("UTF-8")));
    }

    public static String sha512B64Url(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-512").digest(s.getBytes("UTF-8"));
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(d);
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
