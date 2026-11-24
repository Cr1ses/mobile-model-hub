package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * ZCode 的**客户端身份**：版本号、平台、设备标识、身份请求头。
 *
 * <h3>为什么单独成类</h3>
 *
 * `zcode.z.ai` 会把「是不是官方客户端」当成准入条件之一。三条链路
 * （聊天 / 额度 / 领取）**必须发同一套身份头**，否则会出现
 * 「额度能查、聊天 401」这种看起来毫无逻辑的现象。以前这套头散落在
 * {@code Credits} / {@code Checkin} / {@code Gateway} 三处，各自只写了
 * 两三个字段，其中任何一处少写都会让那条链路单独失败。
 *
 * <h3>关键：版本号必须够新</h3>
 *
 * 领取活动（preview/claim）有一条隐含前置：**客户端版本 ≥ 活动要求的最低版本**。
 * 版本低了 preview 会返回「活动列表为空」，看起来像「没有额度可领」——
 * 实际是上游认为你不具备资格。实测（2026-11-14）线上最新版是 `3.18.2`，
 * 而旧代码钉的是 `3.17.2` 与 `3.14.3`（两个不同的常量，甚至互相不一致）。
 *
 * <p>这里从**免鉴权**的 {@code client/configs} 拉一次线上版本与验证码配置
 * 并缓存：官方升版后不用重新发版。拉不到就退回内置兜底值。
 */
public final class ZcodeIdentity {

    private ZcodeIdentity() {
    }

    /** 上游基址（聊天 / 额度 / 领取都在这个域下）。 */
    public static final String BASE = "https://zcode.z.ai";

    /**
     * 兜底版本号。
     *
     * <p>取 2026-11-14 实测的线上最新版。真机上会被
     * {@link #appVersion()} 拉到的动态值覆盖。
     */
    static final String FALLBACK_VERSION = "3.18.2";

    /** 平台标识：客户端原值是 `process.platform-process.arch`，手机上报成 android 才符合事实。 */
    static final String PLATFORM = "android-arm64";

    /** 动态版本的缓存时长：一天足够（官方不会一天升两次）。 */
    private static final long CONFIG_TTL_MS = 24L * 60L * 60L * 1000L;

    private static String cachedVersion = "";
    private static long configFetchedAt = 0L;

    /** 免鉴权配置里的验证码参数（sceneId / region / prefix）。 */
    private static JSONObject cachedCaptcha = null;

    /** 免鉴权配置里的免费额度覆盖的模型（`startPlanPreview.entitlements`）。 */
    private static java.util.List<String> cachedStartPlanModels = null;

    /**
     * **免费额度实际覆盖的模型**（按线上配置动态读）。
     *
     * <p>为什么必须动态读：这是判断「某个模型能不能用免费额度」的唯一依据。
     * 一旦写死，官方调整免费档（换型号、加型号、下线型号）就会失准 ——
     * 表现是用户选了清单里的模型，但请求被拒或扣的是别的额度。
     *
     * <p>来源：`GET /api/v1/client/configs`（免鉴权）→
     * `configs.startPlanPreview.entitlements[].showName`。
     * 2026-11-14 实测为 `GLM-5.3`、`GLM-5.3-Flash`（每日各 300 万 / 500 万 token）。
     *
     * <p>⚠ 不要拿内置 provider 配置的 `builtinModelIds` 当替代品 ——
     * 那是「provider 可能提供哪些模型」，不是「免费额度覆盖哪些」。
     * 两者形状相似但含义不同，混淆会把用不了的模型摆进清单。
     *
     * @return 模型名列表（拿不到时返回空列表，由调用方决定兜底）
     */
    public static java.util.List<String> startPlanModels() {
        ensureConfig();
        if (cachedStartPlanModels == null || cachedStartPlanModels.isEmpty()) {
            return new java.util.ArrayList<>();
        }
        return new java.util.ArrayList<>(cachedStartPlanModels);
    }

    /**
     * 是否成功读到过线上的 startPlanPreview。
     *
     * <p>离线验证（无网络）时需要区分「按线上配置」和「走兜底」两种情况，
     * 否则断言会在两种环境下给出不同的结论。
     */
    public static boolean hasLiveStartPlan() {
        ensureConfig();
        return cachedStartPlanModels != null && !cachedStartPlanModels.isEmpty();
    }

    /**
     * 免费额度里某模型的**每日授予量**（token）；未收录返回 0。
     *
     * <p>用于界面显示「每日 500 万」这类信息，也便于验证解析是否正常。
     */
    public static double startPlanDailyGrant(String model) {
        ensureConfig();
        if (model == null || cachedStartPlanGrants == null) return 0;
        Double v = cachedStartPlanGrants.get(model.trim());
        return v == null ? 0 : v;
    }

    /** 模型 → 每日授予量（token）。 */
    private static java.util.Map<String, Double> cachedStartPlanGrants = null;

    // -----------------------------------------------------------------------
    // 版本
    // -----------------------------------------------------------------------

    /**
     * 当前应使用的客户端版本号（上游会校验）。
     *
     * <p>不是写死的常量：会从免鉴权的 `client/configs` 取线上最新版并缓存一天。
     * 写死的版本号有个隐蔽后果 —— 官方升版后，领取活动要求的最低客户端版本
     * 会高于它，preview 于是返回「没有可领活动」，看起来像「没有额度」。
     *
     * <p>不抛异常：拿不到就用兜底值 —— 额度查询失败不该让整个页面崩掉。
     */
    public static String appVersion() {
        ensureConfig();
        return cachedVersion.isEmpty() ? FALLBACK_VERSION : cachedVersion;
    }

    /**
     * 拉一次 `client/configs`（免鉴权），缓存版本号与验证码参数。
     *
     * <p>这个接口**不需要 token**，所以在登录前也能用；失败就静默退回兜底值
     * （网络差不该让额度页显示成错误）。
     */
    static synchronized void ensureConfig() {
        long now = System.currentTimeMillis();
        // 跳过条件必须看「我们要的东西是否都拿到」。
        //
        // ⚠ 这里踩过一次：原来只判断 `cachedVersion` 非空就 return。
        // 于是 `appVersion()` 先跑（拿到版本号）之后，`startPlanModels()`
        // 再来时直接被跳过，缓存永远为空 —— 表现为「模型清单是空的」，
        // 而且看不出是 bug，只像「上游没给」。
        // 现在把「版本号」和「免费模型表」都算进必要的缓存项。
        boolean haveAll = !cachedVersion.isEmpty()
                && cachedStartPlanModels != null && !cachedStartPlanModels.isEmpty();
        if (now - configFetchedAt < CONFIG_TTL_MS && haveAll) return;
        configFetchedAt = now;   // 先记时间：失败也退避一天，避免每次点击都卡一秒
        try {
            String url = BASE + "/api/v1/client/configs?app_version=" + FALLBACK_VERSION;
            // ⚠ 这个接口**不能带 `X-Platform: android-arm64`** —— 上游只认桌面平台，
            // 手机平台会直接返回 `400 {"code":3001,"msg":"parameter error"}`。
            // 实测（2026-11-14）：
            //     android-arm64  → 400 / 3001
            //     win32-x64      → 200
            //     darwin-arm64   → 200
            //     linux-x64      → 200
            //     不带该头        → 200
            // 这里取「不带该头」：既不谎报桌面平台，也能拿到配置。
            // 注意这只适用于 configs 这个**读配置**接口；真正调模型/额度时
            // 仍如实上报 android（见 headers()），那是用户设备的真实情况。
            Http.Resp r = Http.get(url, configsHeaders(), 10_000);
            if (!r.ok()) return;
            JSONObject resp = new JSONObject(r.body);
            JSONObject data = resp.optJSONObject("data");
            JSONObject configs = data == null ? null : data.optJSONObject("configs");
            if (configs == null) return;
            // 上游会下发「当前客户端版本」；字段名在几版里变过，都试一遍。
            String ver = firstNonEmpty(configs, "appVersion", "app_version", "latestVersion", "version");
            if (isPrintableAscii(ver)) cachedVersion = ver.trim();
            JSONObject captcha = configs.optJSONObject("captcha");
            if (captcha != null) cachedCaptcha = captcha;
            // 免费额度覆盖的模型：界面的模型清单直接用它，
            // 不再由代码写死（写死会与上游调整脱节）
            JSONObject preview = configs.optJSONObject("startPlanPreview");
            if (preview != null) {
                java.util.List<String> models = new java.util.ArrayList<>();
                java.util.Map<String, Double> grants = new java.util.LinkedHashMap<>();
                org.json.JSONArray ents = preview.optJSONArray("entitlements");
                if (ents != null) {
                    for (int i = 0; i < ents.length(); i += 1) {
                        JSONObject e = ents.optJSONObject(i);
                        if (e == null) continue;
                        String name = e.optString("showName", "").trim();
                        if (name.isEmpty()) name = e.optString("show_name", "").trim();
                        if (name.isEmpty()) continue;
                        if (!models.contains(name)) models.add(name);
                        grants.put(name, e.optDouble("grantUnits",
                                e.optDouble("grant_units", 0)));
                    }
                }
                if (!models.isEmpty()) {
                    cachedStartPlanModels = models;
                    cachedStartPlanGrants = grants;
                }
            }
        } catch (Exception ignored) {
            // 静默：这是增强项，不是必需项
        }
    }

    /** 验证码是否启用（`skip_model_request` 为 true 时模型请求不需要验证码）。 */
    public static boolean captchaRequired() {
        ensureConfig();
        if (cachedCaptcha == null) return false;
        // enabled=true 但 skip_model_request=true 表示：聊天可以不带验证码
        if (cachedCaptcha.optBoolean("skip_model_request", false)) return false;
        return cachedCaptcha.optBoolean("enabled", false);
    }

    /** 验证码的 sceneId（无痕验证 SDK 要用；拿不到给空串）。 */
    public static String captchaSceneId() {
        ensureConfig();
        return cachedCaptcha == null ? "" : cachedCaptcha.optString("sceneId", "");
    }


    // -----------------------------------------------------------------------
    // 设备标识
    // -----------------------------------------------------------------------

    /**
     * 取渠道的稳定设备标识；没有就生成一个并**写回渠道**（调用方负责落盘）。
     *
     * <p>必须是 UUIDv4（第 3 组高位为 4、第 4 组高位为 8/9/a/b），
     * 因为上游按这个形状校验；每次调用都复用同一个值。
     */
    public static String deviceMid(Channel channel) {
        if (channel == null) return newUuidV4();
        if (channel.deviceMid == null) channel.deviceMid = "";
        if (channel.deviceMid.trim().isEmpty()) {
            channel.deviceMid = newUuidV4();
        }
        return channel.deviceMid.trim();
    }

    /** 生成一个 RFC 4122 v4 UUID。 */
    public static String newUuidV4() {
        UUID u = UUID.randomUUID();
        return u.toString();
    }

    // -----------------------------------------------------------------------
    // 请求头
    // -----------------------------------------------------------------------

    /**
     * `client/configs` 专用的请求头：**不带 `X-Platform`**。
     *
     * <p>原因见 {@link #ensureConfig()} 里的实测表 —— 这个接口对
     * `android-arm64` 返回 `3001 parameter error`，只认桌面平台或干脆不传。
     * 刻意选「不传」而不是伪造成 `win32-x64`：不谎报平台，同时也能拿到配置。
     */
    public static String[][] configsHeaders() {
        return new String[][]{
                {"Accept", "application/json"},
                {"User-Agent", "ZCode/" + FALLBACK_VERSION},
                {"X-ZCode-App-Version", FALLBACK_VERSION},
                {"X-ZCode-Agent", "glm"},
                {"X-Release-Channel", "stable"},
                {"X-Client-Language", "zh-CN"},
                {"X-Title", "Z Code@android"},
                {"HTTP-Referer", "https://zcode.z.ai/"},
        };
    }

    /**
     * ZCode 的完整身份头（**聊天 / 额度 / 领取共用**）。
     *
     * @param version 版本号（传空则用当前值）
     * @param device  设备标识（传空则不带该头；聊天/额度应尽量带上）
     */
    public static String[][] headers(String version, String device) {
        String ver = version == null || version.trim().isEmpty() ? appVersion() : version.trim();
        String platform = PLATFORM;
        String[][] base = new String[][]{
                {"User-Agent", "ZCode/" + ver},
                {"X-ZCode-App-Version", ver},
                {"X-ZCode-Agent", "glm"},
                {"X-Platform", platform},
                {"X-Os-Category", "android"},
                {"X-Release-Channel", "stable"},
                {"X-Client-Language", "zh-CN"},
                {"X-Client-Timezone", TimeZone.getDefault().getID()},
                {"X-Title", "Z Code@android"},
                {"HTTP-Referer", "https://zcode.z.ai/"},
        };
        if (device == null || device.trim().isEmpty()) return base;
        String[][] withDevice = new String[base.length + 1][];
        System.arraycopy(base, 0, withDevice, 0, base.length);
        withDevice[base.length] = new String[]{"X-Device-Mid", device.trim()};
        return withDevice;
    }

    /** 快捷：带渠道设备标识的身份头。 */
    public static String[][] headersFor(Channel channel) {
        return headers("", deviceMid(channel));
    }

    // -----------------------------------------------------------------------
    // 时间
    // -----------------------------------------------------------------------

    /**
     * 把上游的时间字段解析成毫秒时间戳。
     *
     * <p>ZCode 的时间字段**三種形态都出现过**，只认一种就会漏额度：
     * <ul>
     *   <li>秒级整数（`1794635868`）—— 最容易踩坑，直接当毫秒会得到 1970 年；</li>
     *   <li>毫秒级整数（`1794635868000`）；</li>
     *   <li>ISO 8601 字符串（`2026-11-14T20:00:00+08:00`）。</li>
     * </ul>
     */
    public static long parseTime(Object raw) {
        if (raw == null) return 0L;
        if (raw instanceof Number) {
            long v = ((Number) raw).longValue();
            return normalizeEpoch(v);
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return 0L;
        if (s.matches("\\d{9,}")) {
            try {
                return normalizeEpoch(Long.parseLong(s));
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        // ISO 8601：先试带时区偏移的，再退回不带时区的
        String[] patterns = {
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd' 'HH:mm:ss",
                "yyyy-MM-dd'T'HH:mm:ss",
        };
        for (String p : patterns) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
                f.setLenient(false);
                Date d = f.parse(s);
                if (d != null) return d.getTime();
            } catch (Exception ignored) {
            }
        }
        return 0L;
    }

    /** 秒级 → 毫秒级（阈值取 1e12：2001 年之后的秒级都小于它）。 */
    private static long normalizeEpoch(long v) {
        if (v <= 0) return 0L;
        return v < 1_000_000_000_000L ? v * 1000L : v;
    }

    // -----------------------------------------------------------------------
    // 小工具
    // -----------------------------------------------------------------------

    private static String firstNonEmpty(JSONObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) {
            String v = o.optString(k, "");
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    /**
     * 版本号必须是**可打印 ASCII**：上游对非法值会静默回退默认值，
     * 结果就是「明明设了版本却按默认版处理」，难查。
     */
    private static boolean isPrintableAscii(String s) {
        if (s == null || s.trim().isEmpty()) return false;
        for (int i = 0; i < s.length(); i += 1) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) return false;
        }
        return true;
    }

    /**
     * 把字节数组转成 JSON 时用不到，但上游偶尔回 HTML 错误页 ——
     * 这里给一个把响应体截断成可读片段的helper，报错时用。
     */
    static String brief(String body, int max) {
        if (body == null) return "";
        String t = body.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /**
     * 判断上游是不是在说「**这批请求被风控拦了**」（`3012`）。
     *
     * <p>实测原话：{@code 405 {"code":3012,"msg":"request has been blocked due to
     * unusual activity."}}。
     *
     * <p>为什么必须单独识别：它长得像 401（都是被拒），但**原因和解法完全不同** ——
     * 凭据可能是好的，重登也没用。最常见的触发条件是**设备标识抖动**：
     * 上游按 `X-Device-Mid` 认设备，如果同一个令牌的请求来自不断变化的设备号，
     * 就成了「异常活动」。这类问题重试不会好转，反而会加重风控。
     */
    public static boolean isRiskBlock(int status, String body) {
        if (body == null) return false;
        try {
            JSONObject o = new JSONObject(body);
            if (o.optInt("code", 0) == 3012) return true;
        } catch (Exception ignored) {
        }
        String low = body.toLowerCase(Locale.US);
        // 英文原话与中文译法都给上，避免只认一种
        return low.contains("unusual activity")
                || low.contains("request has been blocked")
                || body.contains("异常活动");
    }

    /**
     * 判断上游是不是在要求「补验证码」。
     *
     * <p>信号有两个（实测）：HTTP 403 + 带 captcha 挑战头；或 HTTP 400
     * 且 body 里 `code == 3007`。这两种**都不是凭据失效**，
     * 报「请重新登录」会把用户带偏。
     */
    public static boolean isCaptchaChallenge(int status, String body) {
        if (status == 403) {
            String b = body == null ? "" : body.toLowerCase(Locale.US);
            return b.contains("captcha") || b.contains("verify");
        }
        if (status == 400 && body != null) {
            try {
                JSONObject o = new JSONObject(body);
                return o.optInt("code", 0) == 3007;
            } catch (Exception ignored) {
                return body.contains("3007");
            }
        }
        return false;
    }

}

