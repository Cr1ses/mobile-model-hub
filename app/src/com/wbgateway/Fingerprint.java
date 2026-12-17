package com.wbgateway;

import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 每个渠道的**客户端指纹**：让发往上游的请求看起来像「那家官方客户端」发出的。
 *
 * <h2>先说清楚「指纹」到底是什么</h2>
 *
 * <p>上游判定「这是不是官方客户端」从来不看单个 {@code User-Agent}，而是看
 * **一整组头之间是否自洽**。举个本项目的真实例子：Raccoon 的 UA 钉的是
 * {@code Raccoon Work/1.0.35 (Windows)}（桌面客户端），而聊天路径曾经发
 * {@code X-Client-Platform: android} —— 一条请求里同时声称「Windows」和
 * 「android」。这种**内部矛盾**比「UA 旧了一个版本」显眼得多，而且是任何
 * 特征工程的第一步（互相矛盾的信号会被单独拎出来）。这一条已在 2026-12-14
 * 按 dsh-our-free-model 的 channel-pack 修正为 {@code desktop-windows}，
 * 并且 ZCode 也一并统一到了桌面身份（{@code win32-x64} / {@code windows}）——
 * 三个渠道的平台声明现在都与各自的官方客户端一致。
 *
 * <p>所以这里的做法不是「多贴几个头」，而是三条：
 * <ol>
 *   <li><b>每个渠道一套画像</b>（{@link Profile}）：明确声称是哪个官方客户端、
 *       什么平台、什么语言、什么版本；</li>
 *   <li><b>只补该画像本来就有、而我们漏了的头</b>，绝不改写上游契约要求的
 *       既有值（`Accept: text/event-stream`、`X-Domain`、`cosy-*`、
 *       `X-Device-Mid`、`X-IDE-Version` 这些一个字节都不动）；</li>
 *   <li><b>补齐后做一致性自检</b>（{@link #lint}）：版本号与 UA 是否对得上、
 *       CLI 族里是否混进了浏览器头、平台声明是否自相矛盾。自检结果同时给
 *       界面显示和离线验证断言 —— 「伪装」如果不可验证，就只是自我感觉良好。</li>
 * </ol>
 *
 * <h2>两条刻意不做的「伪装」</h2>
 *
 * <p>这两条都是权衡过的：做了收益为负，或者会盖过实测事实。
 *
 * <ol>
 *   <li><b>不谎报版本号</b>。{@code X-Stainless-Runtime-Version} 这类头若填一个
 *       和真实运行时不符的值，就新增了一处「声称与实际不符」。这里一律取真实值
 *       （{@code java.version}、{@code os.arch}），只把**必须**是常量的一处
 *       （SDK 包版本）集中成单一常量。</li>
 *   <li><b>不给代理型（API Key）渠道冒充 OpenAI SDK</b>。这类上游本来就不校验
 *       客户端指纹（curl 都能调），冒充一个不存在的 SDK 版本只会多一处不一致；
 *       这里如实标识成 {@code MobileModelHub/…}，只补通用的
 *       {@code Accept-Language} 与每请求唯一 ID。</li>
 * </ol>
 *
 * <p>⚠ 之前这里还有第三条「不改 ZCode 的 android-arm64，实测通过优先于理论上
 * 的更像」。2026-12-14 用户明确决定按 dsh-our-free-model 的 channel-pack 统一，
 * 因此 ZCode 已改为桌面身份 {@code win32-x64 / windows}（与插件
 * {@code buildZcodeHeaders} 一致）。这里记下原因，免得将来又有人把它改回
 * android 并以为那是「实测过的更稳方案」。
 *
 * <h2>为什么 {@code Accept-Encoding} 一律不补 gzip</h2>
 *
 * <p>这不是指纹问题而是**正确性**问题：{@link HttpURLConnection} 不会替我们
 * 解压响应体，一旦声称 {@code Accept-Encoding: gzip} 而真的收到压缩体，
 * 上面所有 JSON 解析都会拿到一堆二进制垃圾，表现为「上游 200 但解析失败」。
 * 所以这里把 {@code Accept-Encoding} 列进 {@link #NEVER_TOUCH}，
 * {@link #lint} 也会把「声称 gzip 却不解压」报出来。
 *
 * <h2>稳定性：为什么身份要落盘</h2>
 *
 * <p>{@link #stable} 派生出来的值（安装标识、会话标识、UA 的 build 号）必须
 * **同一渠道永远同一个**。逐请求随机会制造「同一账号、每请求来自不同设备」，
 * 那正是 ZCode {@code 3012 unusual activity} 的触发条件（见 {@code Channel.deviceMid}
 * 的注释，本项目为这个坑付过一次代价）。所以它们存进
 * {@link Channel#fp}（一段 JSON），跟渠道一起落盘。
 *
 * <p>本类是**纯 JDK**（零 Android 依赖）：离线验证可以直接调，不需要模拟器。
 */
public final class Fingerprint {

    private Fingerprint() {
    }

    // =======================================================================
    // 档位
    // =======================================================================

    /** 完全不补（保持原样）。仍会给界面/验证提供 {@link #lint} 诊断。 */
    public static final String MODE_OFF = "off";
    /** 默认：补齐画像里「确定存在」的头，不动任何既有值。 */
    public static final String MODE_BALANCED = "balanced";
    /** 严格：在均衡之上，再补会话级唯一 ID，并把可选头也补齐。 */
    public static final String MODE_STRICT = "strict";

    /** 单渠道：跟随全局。 */
    public static final String LEVEL_INHERIT = "";

    /**
     * 全局档位。
     *
     * <p>{@code volatile}：网关线程每条请求都读它，界面线程随时可能改。
     * 由 {@link Config} 在构造与保存时同步进来（与 {@code RiskGuard.shared} 同款做法）。
     */
    private static volatile String globalMode = MODE_BALANCED;

    public static String globalMode() {
        return globalMode;
    }

    public static void setGlobalMode(String mode) {
        globalMode = normalizeMode(mode);
    }

    /** 规范化档位字符串（未知/空一律回默认档，不抛异常）。 */
    public static String normalizeMode(String mode) {
        if (mode == null) return MODE_BALANCED;
        String m = mode.trim();
        if (MODE_OFF.equals(m) || MODE_STRICT.equals(m) || MODE_BALANCED.equals(m)) return m;
        return MODE_BALANCED;
    }

    /**
     * 该渠道**实际生效**的档位（单渠道覆盖优先于全局）。
     *
     * <p>单渠道档位为 {@link #LEVEL_INHERIT}（空串）时跟随全局。
     */
    public static String effectiveMode(Channel channel) {
        if (channel != null && channel.fpMode != null && !channel.fpMode.trim().isEmpty()) {
            return normalizeMode(channel.fpMode);
        }
        return globalMode;
    }

    // =======================================================================
    // 画像族
    // =======================================================================

    /** Electron 打包的 CLI / 桌面客户端（WorkBuddy 系）：会带浏览器味的那几个头。 */
    public static final String FAMILY_ELECTRON_CLI = "electron-cli";
    /** Go 写的 CLI（Qoder cosy、MiniMax Code）：只发 UA，不带任何浏览器头。 */
    public static final String FAMILY_GO_CLI = "go-cli";
    /** 原生手机 App / 内嵌 WebView（ZCode）：如实上报 android。 */
    public static final String FAMILY_MOBILE_APP = "mobile-app";
    /**
     * 有桌面客户端、但被我们跑在手机上的渠道（Raccoon）。
     *
     * <p>与 {@link #FAMILY_MOBILE_APP} 分开的理由：这一族**必须**声称桌面平台
     * （官方没有手机版），而手机族必须声称 android。两者在
     * {@link #lint} 里的平台判定规则正好相反，合并成一族就只能二选一。
     */
    public static final String FAMILY_DESKTOP_APP = "desktop-app";
    /** 浏览器里跑出来的 IDE 门户（华为 CodeArts / snap_AIIDE）。 */
    public static final String FAMILY_WEB_IDE = "web-ide";
    /** 代理型（用户自填 Base URL + Key）：不冒充任何 SDK，如实标识。 */
    public static final String FAMILY_API_KEY = "api-key";

    /**
     * 一律不由本类改写/补齐的头。
     *
     * <p>每一个都是「改了会坏」而不是「改了不好看」：
     * <ul>
     *   <li>{@code Accept} —— 流式判定靠它（{@code text/event-stream}），
     *       动了就变成「上游回了完整 JSON 而客户端在等 SSE」；</li>
     *   <li>{@code Content-Type} / {@code Content-Length} / {@code Transfer-Encoding}
     *       —— 传输层，见 {@code Http} 与 {@code Gateway} 里关于定长流的注释；</li>
     *   <li>{@code Authorization} / 各类 token 头 —— 凭据，不是指纹；</li>
     *   <li>{@code Accept-Encoding} —— 见类注释，会真的读不出响应；</li>
     *   <li>{@code Host} / {@code Connection} —— 由 {@link HttpURLConnection} 管。</li>
     * </ul>
     */
    static final String[] NEVER_TOUCH = {
            "accept", "content-type", "content-length", "transfer-encoding",
            "authorization", "accept-encoding", "host", "connection", "cookie",
            "x-domain", "x-product", "x-product-code",
            "x-user-id", "x-no-user-id", "x-enterprise-id", "x-no-enterprise-id",
            "x-no-department-info", "x-tenant-id",
            "x-ide-name", "x-ide-type", "x-ide-version",
            "x-conversation-id", "x-conversation-request-id", "x-conversation-message-id",
            "x-device-mid", "x-model-key", "x-model-source",
            "x-zcode-app-version", "x-zcode-agent", "x-platform", "x-os-category",
            "x-title", "http-referer", "x-client-language", "x-client-timezone",
            "cosy-key", "cosy-user", "cosy-machineid", "cosy-machinetoken",
            "cosy-machinetype", "cosy-clienttype", "cosy-business-product",
            "cosy-business-type", "cosy-scene", "cosy-version", "cosy-date",
            "cosy-data-policy", "login-version", "signature", "date", "appcode",
            "x-auth-token", "app-id", "x-language", "is-confidential",
            "x-snap-traceid", "maas-type", "chat-id", "session-id",
            "x-org-code", "x-raccoon-language", "anthropic-version",
            "x-goog-api-key", "api-key",
    };

    /** 该头是否属于「绝不改写」名单（大小写不敏感，空名一律算受保护）。 */
    public static boolean isProtected(String name) {
        // 空名当受保护：它写不出去（HttpURLConnection 会抛），
        // 与其在 apply 里靠异常兜住，不如在判定上就说「这个头别碰」。
        if (name == null || name.trim().isEmpty()) return true;
        String low = name.trim().toLowerCase(Locale.ROOT);
        for (String p : NEVER_TOUCH) {
            if (p.equals(low)) return true;
        }
        return false;
    }

    // =======================================================================
    // 画像
    // =======================================================================

    /**
     * 一个渠道声称的客户端画像。
     *
     * <p>字段都带注释说明「凭什么是这个值」—— 画像里最怕的是拍脑袋，
     * 因为一处拍错就会和多处实测事实打架。
     */
    public static final class Profile {
        /** 画像族（{@code FAMILY_*}）。 */
        public String family = FAMILY_API_KEY;
        /** 界面显示名。 */
        public String label = "";
        /** 声称的平台标识，形如 {@code win32-x64} / {@code android-arm64}。 */
        public String platform = "";
        /** 声称的语言（Accept-Language 的主值）。 */
        public String locale = "";
        /** 声称的时区。 */
        public String timezone = "";
        /** Electron/Web 族的 Origin（空表示不发）。 */
        public String origin = "";
        /** Electron/Web 族的 Referer（空表示不发）。 */
        public String referer = "";
        /** 该渠道的官方 UA（用于版本对齐自检；空表示不校验）。 */
        public String ua = "";
        /**
         * 是否补每请求唯一 ID。
         *
         * <p>Go CLI 族设 false：{@code net/http} 默认不会自发 {@code X-Request-Id}，
         * 补了就是凭空多一条「官方客户端没有的行为」。
         */
        public boolean wantsRequestId = true;
        /**
         * 是否要求带 {@code X-Client-Version}。
         *
         * <p>只有 Raccoon 的官方客户端带这个头（插件 {@code raccoon-product.ts}
         * 的 {@code clientVersion: "v1.0.35"}）。ZCode 的桌面客户端不发它，
         * 所以不能给整个桌面族都要求 —— 否则会天天误报。
         */
        public boolean requiresClientVersion = false;
        /**
         * 已知取舍：这些「看起来像缺陷」的点已经评估过，界面用「已注明」而不是
         * 「异常」来展示。目前为空（ZCode 已统一到桌面身份，不再有 android 取舍）。
         */
        public final List<String> lintNoted = new ArrayList<String>();
        /** 要补齐的头（键 → 值）；这就是「画像」的可执行部分。 */
        public final Map<String, String> add = new LinkedHashMap<String, String>();

        /** 画像一句话摘要（界面用）。 */
        public String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append(label.isEmpty() ? family : label);
            if (!platform.isEmpty()) sb.append(" · ").append(platform);
            if (!locale.isEmpty()) sb.append(" · ").append(locale);
            return sb.toString();
        }
    }

    /**
     * 派生某渠道的画像。
     *
     * <p>判定顺序与 {@code Gateway.proxyChat} 的分派顺序保持一致，避免
     * 「网关把它当 WorkBuddy 发、指纹把它当代理型补」这种两套说法。
     */
    public static Profile profileOf(Channel channel) {
        return profileOf(channel == null ? "" : channel.loginType, channel);
    }

    /**
     * 按登录类型派生画像（登录链路还没有 Channel 对象时用这条）。
     *
     * <p>为什么登录链路也要画像：{@code /v2/plugin/auth/state} 这种接口在上游
     * 侧同样是「用哪个客户端来登录」的特征，登录请求的 UA/头与后续聊天不一致
     * 本身就是一条可关联的差异。
     *
     * @param loginType 登录类型（可为空：空 = 代理型 / 未知）
     * @param channel   渠道（可为 null；仅代理型画像用它取平台/语言）
     */
    public static Profile profileOf(String loginType, Channel channel) {
        String lt = loginType == null ? "" : loginType.trim();

        if (LoginProviders.isWorkbuddy(lt)) {
            boolean cn = LoginProviders.WB_CN.equals(lt);
            return electronCli(cn);
        }
        if (LoginProviders.isQoderFamily(lt)) {
            boolean cn = LoginProviders.QODER_CN.equals(lt);
            return goCli("Qoder" + (cn ? "（中国版）" : ""), cn ? "zh-CN" : "en-US",
                    LoginProviders.specOf(cn ? LoginProviders.QODER_CN : LoginProviders.QODER));
        }
        if (LoginProviders.ZCODE.equals(lt)) return zcode();
        if (LoginProviders.RACCOON.equals(lt)) return raccoon();
        if (LoginProviders.CODEARTS.equals(lt)) return codeArts();
        if (LoginProviders.MINIMAX.equals(lt)) {
            return goCli("MiniMax Code", "zh-CN", LoginProviders.specOf(LoginProviders.MINIMAX));
        }
        return apiKey(channel);
    }

    /** 便捷：按登录类型取「要补的头」（{@code String[][]} 形态，给不走连接的调用路径）。 */
    public static String[][] extraFor(String loginType) {
        if (MODE_OFF.equals(globalMode)) return new String[0][];
        Profile p = profileOf(loginType, null);
        List<String[]> out = new ArrayList<String[]>();
        for (Map.Entry<String, String> e : p.add.entrySet()) {
            if (isProtected(e.getKey())) continue;
            out.add(new String[]{e.getKey(), e.getValue()});
        }
        if (p.wantsRequestId) out.add(new String[]{"X-Request-Id", newUuidV4()});
        return out.toArray(new String[0][]);
    }

    /**
     * WorkBuddy 系：Electron 打包的 CLI / 桌面客户端。
     *
     * <p>依据是参考实现的 {@code legacyCommonHeaders}（见
     * {@code 2026-11-26-API聚合网关优化/调研/spec-workbuddy-protocol.md} §2.1）：
     * Electron 进程发出的请求**确实**带 {@code X-Requested-With} / {@code Origin} /
     * {@code Referer}，所以补这几个不是「装成浏览器」，而是「补上本来就有的」。
     *
     * <p>{@code X-CodeBuddy-Request: 1} 只在参考实现的 {@code balanced} profile 下
     * 才发（同文档 §2.1 的 {@code commonHeaders}），所以它归到严格档。
     */
    private static Profile electronCli(boolean cn) {
        Profile p = new Profile();
        p.family = FAMILY_ELECTRON_CLI;
        p.label = "WorkBuddy 桌面 CLI";
        p.platform = "win32-x64";
        p.locale = cn ? "zh-CN" : "en-US";
        p.timezone = cn ? "Asia/Shanghai" : "UTC";
        p.origin = cn ? "https://www.codebuddy.cn" : "https://www.workbuddy.ai";
        p.referer = p.origin + "/";
        LoginProviders.Spec spec = LoginProviders.specOf(cn ? LoginProviders.WB_CN : LoginProviders.WB_INTL);
        p.ua = spec == null ? "" : spec.userAgent;
        p.add.put("Accept-Language", cn ? "zh-CN,zh;q=0.9" : "en-US,en;q=0.9");
        p.add.put("X-Requested-With", "XMLHttpRequest");
        p.add.put("Origin", p.origin);
        p.add.put("Referer", p.referer);
        return p;
    }

    /**
     * Go 写的 CLI：只发 UA，**不带任何浏览器头**。
     *
     * <p>这一族刻意「什么都不补浏览器头」：{@code net/http} 默认只发
     * {@code User-Agent} 与 {@code Accept-Encoding: gzip}，凭空多一个
     * {@code Accept-Language} 或 {@code X-Requested-With} 就立刻与 UA 矛盾。
     * 换句话说，这一族的正确伪装是**保持沉默**，{@link #lint} 负责确认它确实干净。
     *
     * <p>⚠ 但 {@code User-Agent} 本身必须写进画像：它是这一族**唯一**的身份信号，
     * 而 {@code lint} 正是靠它判定「有没有冒充成官方客户端」。漏了它，画像就变成
     * 「什么都不发」的空白族 —— 那样 {code lint} 会正确报 MISSING_UA，但问题在
     * 画像而不在请求。所以 {@code ua} 取该渠道 spec 里的官方 UA。
     *
     * @param spec 该渠道的 Spec（可为 null：拿不到就留空，由 lint 如实报出）
     */
    private static Profile goCli(String label, String locale, LoginProviders.Spec spec) {
        Profile p = new Profile();
        p.family = FAMILY_GO_CLI;
        p.label = label;
        p.platform = "darwin-arm64";
        p.locale = locale;
        p.timezone = "Asia/Shanghai";
        p.ua = spec == null || spec.userAgent == null ? "" : spec.userAgent;
        p.wantsRequestId = false;   // Go 客户端不会自发 X-Request-Id
        return p;
    }

    /**
     * ZCode：**Electron 桌面客户端**身份（`win32-x64` / `windows`）。
     *
     * <p>2026-12-14 按 dsh-our-free-model 的 channel-pack 对齐：插件的
     * `zcodePlatformKey()` 是 `${process.platform}-${process.arch}`，桌面客户端
     * 取值 `win32-x64`，`X-Os-Category` 固定 `windows`。旧实现如实上报
     * `android-arm64`（官方没有手机版客户端），聊天虽可通，但所有身份头
     * 必须与 UA 声称的桌面客户端自洽。
     *
     * <p>⚠ 2026-12-14 起**画像不再补任何头**：插件 {@code buildZcodeHeaders} 的
     * 头集合里没有 {@code Accept-Language}（它用 {@code X-Client-Language} 表达语言），
     * 也没有 Origin / Referer（Referer 由 {@code HTTP-Referer} 单独表达）。
     * 身份套装已经由 {@link ZcodeIdentity#headers} 发全，画像只负责声明
     * 「声称是哪个客户端」（平台 / UA），用于自检。
     */
    private static Profile zcode() {
        Profile p = new Profile();
        p.family = FAMILY_DESKTOP_APP;
        p.label = "ZCode 桌面客户端";
        p.platform = ZcodeIdentity.PLATFORM;
        p.locale = "zh-CN";
        p.timezone = "Asia/Shanghai";
        p.ua = "ZCode/" + ZcodeIdentity.FALLBACK_VERSION;
        // ⚠ 插件 buildZcodeHeaders 没有 X-Request-Id：ZCode 客户端不会每请求
        //   自发这个头。之前 wantsRequestId 沿用默认 true，聊天/额度/签到
        //   都被多补了一个随机 ID，和已经对齐的其余头自相矛盾。
        p.wantsRequestId = false;
        return p;
    }

    /**
     * Raccoon：**桌面客户端**身份（`desktop-windows`）。
     *
     * <h3>这一族的平台声明曾经自相矛盾，现已按官方规格修正</h3>
     *
     * <p>UA 一直是 {@code Raccoon Work/1.0.35 (Windows)}（桌面客户端），
     * 而聊天路径发的 {@code X-Client-Platform} 是 {@code android} ——
     * **同一条请求声称两个平台**。
     *
     * <p>按 dsh-our-free-model 的 {@code raccoon-product.ts}，官方值是
     * {@code clientPlatform: "desktop-windows"} / {@code clientVersion: "v1.0.35"}。
     * Raccoon 从来没有发布过手机版客户端，所以「像官方客户端」在这里等于
     * **承认自己是桌面客户端**，而不是把平台头改成 android 去迁就「跑在手机上」
     * 这个事实 —— 后者恰好是最容易被拎出来的矛盾。
     *
     * <p>因此这一族现在归到 {@link #FAMILY_DESKTOP_APP}（原先记为
     * {@code FAMILY_MOBILE_APP}，那本身就是把矛盾写进了画像）。
     */
    private static Profile raccoon() {
        Profile p = new Profile();
        p.family = FAMILY_DESKTOP_APP;
        p.label = "Raccoon 桌面客户端";
        p.platform = LoginProviders.RACCOON_CLIENT_PLATFORM;   // desktop-windows
        p.locale = "zh-CN";
        p.timezone = "Asia/Shanghai";
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.RACCOON);
        p.ua = spec == null ? "" : spec.userAgent;
        // 插件里只有积分接口（`raccoonHeaders(cred, {platform, version})`）
        // 带 X-Client-Version；聊天 headers() 与 user_info / 目录都不带。
        // 所以画像**不能**要求每个请求都有版本，否则聊天/账号信息永远误报
        // MISSING_CLIENT_VERSION（2026-12-15 起改为按实际请求分层）。
        p.requiresClientVersion = false;
        // 插件两套 Raccoon 头都没有 X-Request-Id（聊天 headers() 与
        // raccoonHeaders() 都不发）。这个头不是「少补一个」的取舍，而是
        // 多出来就会被拿来做客户端分类的差异，按插件关掉。
        p.wantsRequestId = false;
        // ⚠ 2026-12-14 起**画像不再补任何头**：插件的两套 Raccoon 头
        // （`raccoonHeaders()` 与聊天用的 `headers()`）里都没有
        // Accept-Language / X-Requested-With / Origin / Referer。
        // 之前按「Electron 客户端一定带」补这四个，属于凭想象加特征 ——
        // 官方客户端一个都不发，多发就是最容易被区分的破绽。
        return p;
    }

    /**
     * 华为 CodeArts：商店/门户里跑出来的 IDE（{@code snap_AIIDE/5.2.0}）。
     *
     * <p>只补 {@code Accept-Language}。华为云 APIG 的签名头（{@code X-Language} /
     * {@code app-id} / {@code x-auth-token} …）全部在 {@link #isProtected} 名单里，
     * 一个都不动 —— 动了签名就对不上（见 {@code HuaweiSign}）。
     */
    private static Profile codeArts() {
        Profile p = new Profile();
        p.family = FAMILY_WEB_IDE;
        p.label = "华为 CodeArts IDE";
        p.platform = "win32-x64";
        p.locale = "zh-cn";   // 华为习惯小写语言标签
        p.timezone = "Asia/Shanghai";
        LoginProviders.Spec spec = LoginProviders.specOf(LoginProviders.CODEARTS);
        p.ua = spec == null ? "" : spec.userAgent;
        p.add.put("Accept-Language", "zh-cn,zh;q=0.9");
        return p;
    }

    /**
     * 代理型渠道：如实标识自己，不冒充任何 SDK。
     *
     * <p>为什么不去装 OpenAI SDK：这类上游（DeepSeek / 各类聚合站）根本不校验
     * 客户端指纹（curl 都能调），冒充一个不存在的 SDK 版本只会多一处「声称与实际
     * 不符」。这里只做两件确定有益的事：
     * <ol>
     *   <li>把 {@code User-Agent} 从裸的 {@code Java/25.x} 换成产品名 ——
     *       {@code Java/…} 是所有 UA 里最典型的「脚本/裸 HTTP 客户端」特征；</li>
     *   <li>补 {@code Accept-Language} 与每请求唯一 ID（网关自然会说中文，
     *       谎称 en-US 反而是新的不一致）。</li>
     * </ol>
     */
    private static Profile apiKey(Channel channel) {
        Profile p = new Profile();
        p.family = FAMILY_API_KEY;
        p.label = "自有 API Key";
        p.platform = runtimeOs() + "-" + runtimeArch();
        p.locale = deviceLocale();
        p.timezone = deviceTimezone();
        p.add.put("User-Agent", "MobileModelHub/1.0 (" + runtimeOs() + "; " + runtimeArch() + ")");
        p.add.put("Accept-Language", acceptLanguage(p.locale));
        return p;
    }

    // =======================================================================
    // 应用：把画像补到连接上
    // =======================================================================

    /**
     * 按渠道画像补齐一条出站请求的头。
     *
     * <p>语义是**只补不改**：{@code conn.getRequestProperty(name)} 已经有非空值就
     * 跳过。这一点很关键 —— 上游契约要求的那些值（{@code Accept: text/event-stream}、
     * {@code X-IDE-Version}、{@code cosy-date} …）全部由各链路自己按实测设定，
     * 本方法绝不覆盖。
     *
     * <p>⚠ 关于 {@code getRequestProperty} 的一个坑：它只看得见**调用方自己设过**的头，
     * 看不见 JDK 内部默认加的那些（{@code Host} / {@code Content-Length}）。
     * 对我们关心的这批头（{@code Accept-Language}、{@code Origin}、{@code X-Requested-With}…）
     * 默认值并不存在，所以判定是可靠的；但这也是 {@link #NEVER_TOUCH} 里绝不能出现
     * 系统默认头的原因 —— 那种情况下「已存在」判定会失效。
     */
    public static void apply(HttpURLConnection conn, Channel channel) {
        if (conn == null) return;
        String mode = effectiveMode(channel);
        Profile p = profileOf(channel);
        if (MODE_OFF.equals(mode)) return;
        boolean strict = MODE_STRICT.equals(mode);

        for (Map.Entry<String, String> e : p.add.entrySet()) {
            putIfAbsent(conn, channel, e.getKey(), e.getValue());
        }
        // 严格档才发的那几个：都是「可选但常见」的头，均衡档刻意不发
        if (strict) {
            if (p.family.equals(FAMILY_ELECTRON_CLI) || p.family.equals(FAMILY_WEB_IDE)) {
                // 参考实现只在 balanced profile 才发它（见 spec §2.1）
                putIfAbsent(conn, channel, "X-CodeBuddy-Request", "1");
                putIfAbsent(conn, channel, "Cache-Control", "no-cache");
            }
            if (p.family.equals(FAMILY_WEB_IDE)) {
                // 华为门户的 XHR 会带这个；它是通用值，不带信息量
                putIfAbsent(conn, channel, "X-Requested-With", "XMLHttpRequest");
            }
        }
        if (p.wantsRequestId) {
            // 每请求唯一：这条**必须**每请求都变（同一个 ID 出现在两次请求里，
            // 上游可以直接把两次请求关联成同一条链路）。所以它不落盘、不缓存。
            putIfAbsent(conn, channel, "X-Request-Id", newUuidV4());
        }
    }

    /** 写一个头（已存在非空值则不动，且永不写受保护的头）。 */
    private static void putIfAbsent(HttpURLConnection conn, Channel channel, String name, String value) {
        if (name == null || value == null || value.isEmpty()) return;
        if (isProtected(name)) return;
        try {
            String existing = conn.getRequestProperty(name);
            if (existing != null && !existing.trim().isEmpty()) return;
            conn.setRequestProperty(name, value);
        } catch (Exception ignored) {
            // 已经 connect 之后再设头会抛 IllegalStateException。
            // 这是调用方的顺序问题（本项目踩过一次，见 Http 里的注释），
            // 指纹补齐不该因此让整条请求失败 —— 少一个头 < 整条请求变 500。
        }
    }

    /**
     * 给「{@code String[][]} 头数组」这类调用路径补同一套头。
     *
     * <p>存在理由：{@link Http#request} 与几个 {@code authHeaders()} 用的是数组而不是
     * {@link HttpURLConnection}，没法走 {@link #apply}。语义一致：**只补不改**。
     */
    public static String[][] extra(Channel channel) {
        String mode = effectiveMode(channel);
        if (MODE_OFF.equals(mode)) return new String[0][];
        Profile p = profileOf(channel);
        boolean strict = MODE_STRICT.equals(mode);
        List<String[]> out = new ArrayList<String[]>();
        for (Map.Entry<String, String> e : p.add.entrySet()) {
            if (isProtected(e.getKey())) continue;
            out.add(new String[]{e.getKey(), e.getValue()});
        }
        if (strict && (p.family.equals(FAMILY_ELECTRON_CLI) || p.family.equals(FAMILY_WEB_IDE))) {
            out.add(new String[]{"X-CodeBuddy-Request", "1"});
        }
        if (p.wantsRequestId) {
            out.add(new String[]{"X-Request-Id", newUuidV4()});
        }
        return out.toArray(new String[0][]);
    }

    /**
     * 追加到已有头数组（后面的同名片会被 {@link Http} 按顺序覆盖，
     * 所以本方法把补充追加在**末尾** = 已有值优先）。
     */
    public static String[][] append(String[][] base, String[][] extra) {
        if (extra == null || extra.length == 0) return base == null ? new String[0][] : base;
        if (base == null || base.length == 0) return extra;
        String[][] out = new String[base.length + extra.length][];
        System.arraycopy(base, 0, out, 0, base.length);
        System.arraycopy(extra, 0, out, base.length, extra.length);
        return out;
    }

    // =======================================================================
    // 一致性自检
    // =======================================================================

    /** 一条不一致。 */
    public static final class Issue {
        /** 机器可读的代码（验证断言用）。 */
        public final String code;
        /** 给人看的一句话。 */
        public final String detail;
        /** true = 会明显暴露「不是官方客户端」；false = 建议修但不致命。 */
        public final boolean fatal;

        Issue(String code, String detail, boolean fatal) {
            this.code = code;
            this.detail = detail;
            this.fatal = fatal;
        }

        @Override
        public String toString() {
            return code + "：" + detail;
        }
    }

    /**
     * 检查一组将要发往上游的头是否**内部自洽**。
     *
     * <p>这是本类最有价值的出口：伪装做得好不好，不该靠感觉，而该能列出清单。
     * 界面用它显示「一致 / N 处不一致」，离线验证用它断言每一族都干净。
     *
     * @param profile 渠道画像（决定「这一族应该有/不该有什么」）
     * @param headers 即将发出的头（键 → 值，大小写不敏感查找）
     */
    public static List<Issue> lint(Profile profile, Map<String, String> headers) {
        List<Issue> issues = new ArrayList<Issue>();
        if (profile == null) return issues;
        Map<String, String> h = lowerKeys(headers);

        String ua = h.get("user-agent");
        // ① 裸 JDK UA：最典型的「非官方客户端」
        if (ua == null || ua.trim().isEmpty()) {
            issues.add(new Issue("MISSING_UA", "没有 User-Agent（HTTP 默认会发 Java/…）", true));
        } else if (ua.startsWith("Java/") || ua.startsWith("Apache-HttpClient")) {
            issues.add(new Issue("DEFAULT_UA", "UA 是 " + ua + "，属于最明显的非官方客户端特征", true));
        }

        // ② 版本漂移：UA 声明的版本与 X-IDE-Version 不一致（本项目 README 记过的老坑）
        String ideVer = h.get("x-ide-version");
        if (ua != null && ideVer != null && !ideVer.isEmpty()) {
            String uaVer = LoginProviders.Spec.versionOf(ua);
            if (!uaVer.isEmpty() && !uaVer.equals(ideVer)) {
                issues.add(new Issue("VERSION_DRIFT",
                        "UA 说 " + uaVer + "、X-IDE-Version 说 " + ideVer
                                + "（同一条请求里两个版本，比整体旧一版更显眼）", true));
            }
        }

        // ③ 浏览器头混进 CLI 族：Go/Electron 的 CLI 请求不该带 Sec-Ch-Ua
        boolean hasClientHints = h.containsKey("sec-ch-ua") || h.containsKey("sec-ch-ua-platform");
        if (hasClientHints && (FAMILY_GO_CLI.equals(profile.family)
                || FAMILY_ELECTRON_CLI.equals(profile.family))) {
            issues.add(new Issue("CLIENT_HINTS_ON_CLI",
                    "CLI 族请求带了 Sec-Ch-Ua（只有浏览器会带），与 UA 矛盾", true));
        }

        // ④ Electron/Web 族缺语言与来源：补齐后就不该再缺
        if (FAMILY_ELECTRON_CLI.equals(profile.family) || FAMILY_WEB_IDE.equals(profile.family)) {
            if (!h.containsKey("accept-language")) {
                issues.add(new Issue("MISSING_LANGUAGE", "缺 Accept-Language（这一族一定会有）", false));
            }
            if (FAMILY_ELECTRON_CLI.equals(profile.family) && !h.containsKey("origin")) {
                issues.add(new Issue("MISSING_ORIGIN", "缺 Origin / Referer（Electron 客户端会带）", false));
            }
        }

        // ⑤ 平台声明矛盾：UA 声称的平台与平台头必须一致
        //
        // ⚠ 这一条曾经抓到过真问题：Raccoon 的 UA 是 `Raccoon Work/1.0.35 (Windows)`
        //   而 `X-Client-Platform` 发的是 `android`。现在两者已按官方规格对齐
        //   （`desktop-windows`），但这个判定必须留着 —— 它是「伪装自洽」的
        //   唯一守门人，任何人再改其中一个地方都会立刻被它拦下。
        String plat = h.get("x-client-platform");
        if (plat != null && ua != null) {
            boolean uaSaysWindows = ua.contains("Windows");
            boolean uaSaysMac = ua.contains("Macintosh") || ua.contains("Mac OS");
            boolean headSaysAndroid = plat.equalsIgnoreCase("android");
            boolean headSaysDesktop = plat.toLowerCase(Locale.ROOT).contains("desktop")
                    || plat.toLowerCase(Locale.ROOT).contains("windows");
            if ((uaSaysWindows || uaSaysMac) && headSaysAndroid) {
                issues.add(new Issue("PLATFORM_MISMATCH",
                        "UA 声称 " + (uaSaysWindows ? "Windows" : "macOS")
                                + "，但 X-Client-Platform 说 " + plat
                                + "（同一条请求声称两个平台，最容易被拎出来）", true));
            }
            // 反向：桌面族画像却发了 android
            if (FAMILY_DESKTOP_APP.equals(profile.family) && headSaysAndroid) {
                issues.add(new Issue("PLATFORM_MISMATCH",
                        "桌面客户端画像（" + profile.label + "）却声称 X-Client-Platform=android"
                                + "（官方没有手机版客户端）", true));
            }
            // 反向：UA 说 Windows 但平台头既不是桌面也不是 android（例如 ios）
            if ((uaSaysWindows || uaSaysMac) && !headSaysAndroid && !headSaysDesktop) {
                issues.add(new Issue("PLATFORM_MISMATCH",
                        "UA 声称 Windows/macOS，但 X-Client-Platform 说 " + plat, true));
            }
        }
        String hintsPlat = h.get("sec-ch-ua-platform");
        if (hintsPlat != null && FAMILY_MOBILE_APP.equals(profile.family)) {
            String v = hintsPlat.replace("\"", "").trim();
            if (!v.isEmpty() && !v.equalsIgnoreCase("Android")) {
                issues.add(new Issue("PLATFORM_MISMATCH",
                        "手机端画像却声称 sec-ch-ua-platform=" + v, true));
            }
        }
        if (hintsPlat != null && FAMILY_DESKTOP_APP.equals(profile.family)) {
            String v = hintsPlat.replace("\"", "").trim();
            if (v.equalsIgnoreCase("Android") || v.equalsIgnoreCase("iOS")) {
                issues.add(new Issue("PLATFORM_MISMATCH",
                        "桌面客户端画像却声称 sec-ch-ua-platform=" + v, true));
            }
        }
        // 桌面族必须声明版本（官方桌面客户端一定带 X-Client-Version）
        // 只有画像声明需要的渠道才要求 X-Client-Version（Raccoon 桌面客户端带它；
        // ZCode 的桌面身份不发，不能给整个桌面族都要求，否则天天误报）
        if (profile.requiresClientVersion && !h.containsKey("x-client-version")) {
            issues.add(new Issue("MISSING_CLIENT_VERSION",
                    "该客户端缺 X-Client-Version（官方客户端会带）", false));
        }

        // ⑥ 传输正确性：声称 gzip 却不解压（不是伪装问题，但同样致命）
        String enc = h.get("accept-encoding");
        if (enc != null && enc.toLowerCase(Locale.ROOT).contains("gzip")) {
            issues.add(new Issue("ENCODING_RISK",
                    "声称 Accept-Encoding: gzip，但本网关不替调用方解压 → 响应体会解析失败", true));
        }

        // ⑦ ZCode 的已知取舍不算缺陷（避免界面天天报警导致用户忽略真问题）
        List<Issue> kept = new ArrayList<Issue>();
        for (Issue i : issues) {
            if ("PLATFORM_MISMATCH".equals(i.code) && FAMILY_MOBILE_APP.equals(profile.family)
                    && plat != null && plat.equalsIgnoreCase("android")
                    && ua != null && ua.startsWith("ZCode/")) {
                continue;   // 见 Profile#lintNoted
            }
            kept.add(i);
        }
        return kept;
    }

    /** {@link #lint} 的便捷重载（直接吃 {@link HttpURLConnection}）。 */
    public static List<Issue> lintConnection(HttpURLConnection conn, Profile profile) {
        Map<String, String> h = new LinkedHashMap<String, String>();
        if (conn != null) {
            // 只能看到调用方设过的头 —— 与 apply 里那处注释同一个原因。
            for (String name : KNOWN_CHECK_HEADERS) {
                String v = conn.getRequestProperty(name);
                if (v != null && !v.trim().isEmpty()) h.put(name, v);
            }
            String ua = conn.getRequestProperty("User-Agent");
            if (ua != null) h.put("User-Agent", ua);
            String ide = conn.getRequestProperty("X-IDE-Version");
            if (ide != null) h.put("X-IDE-Version", ide);
            String cp = conn.getRequestProperty("X-Client-Platform");
            if (cp != null) h.put("X-Client-Platform", cp);
            String cv = conn.getRequestProperty("X-Client-Version");
            if (cv != null) h.put("X-Client-Version", cv);
            String ac = conn.getRequestProperty("Accept-Encoding");
            if (ac != null) h.put("Accept-Encoding", ac);
        }
        return lint(profile, h);
    }

    private static final String[] KNOWN_CHECK_HEADERS = {
            "Accept-Language", "Origin", "Referer", "User-Agent", "Sec-Ch-Ua",
            "Sec-Ch-Ua-Platform", "X-Client-Platform", "X-Client-Version",
            "X-IDE-Version", "Accept-Encoding",
    };

    private static Map<String, String> lowerKeys(Map<String, String> src) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (src == null) return out;
        for (Map.Entry<String, String> e : src.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            out.put(e.getKey().trim().toLowerCase(Locale.ROOT), e.getValue());
        }
        return out;
    }

    // =======================================================================
    // 稳定身份（落盘在 Channel.fp）
    // =======================================================================

    /**
     * 取该渠道的稳定标识，没有就生成一个并写回 {@link Channel#fp}。
     *
     * <p>为什么必须稳定：见类注释。这里是「一次生成、永远复用」的唯一入口，
     * 所以不要在别处再生成一份 —— 两份随机值等于两个身份。
     *
     * <p>值的形状按 {@code kind} 决定：
     * <ul>
     *   <li>{@code install} —— UUIDv4（安装标识，多数客户端是这种形状）；</li>
     *   <li>{@code session} —— UUIDv4；</li>
     *   <li>{@code uabuild} —— 四段版本号（{@code 120.0.6099.109}），
     *       同一个画像永远同一个 build 号（客户端不会一次会话换一个 build）；</li>
     * </ul>
     *
     * @return 稳定值；channel 为 null 时返回一个临时值（调用方没有落盘位置）
     */
    public static String stable(Channel channel, String kind) {
        if (channel == null) {
            return newUuidV4();
        }
        Map<String, String> map = channel.fpMap();
        String key = kind == null ? "install" : kind.trim().toLowerCase(Locale.ROOT);
        String v = map.get(key);
        if (v != null && !v.trim().isEmpty()) return v.trim();
        String generated;
        if ("uabuild".equals(key)) {
            // 四段固定、段值落在真实浏览器/Electron 常见区间
            generated = "120." + (6099 + (Math.abs(channel.id.hashCode()) % 40))
                    + "." + (100 + (Math.abs(channel.id.hashCode()) % 90)) + ".109";
        } else {
            generated = newUuidV4();
        }
        map.put(key, generated);
        channel.fpMapSave(map);
        return generated;
    }

    /** 生成一个 RFC 4122 v4 UUID（与 {@link ZcodeIdentity#newUuidV4()} 同形状）。 */
    public static String newUuidV4() {
        return UUID.randomUUID().toString();
    }

    // =======================================================================
    // 运行时事实（真实值，不是声称值）
    // =======================================================================

    /** 运行平台：{@code Android} / {@code Windows} / {@code MacOS} / {@code Linux}。 */
    public static String runtimeOs() {
        String vm = lower(System.getProperty("java.vm.name", ""));
        if (vm.contains("dalvik") || vm.contains("art")) return "Android";
        String os = lower(System.getProperty("os.name", ""));
        if (os.contains("win")) return "Windows";
        if (os.contains("mac") || os.contains("darwin")) return "MacOS";
        if (os.contains("linux")) return "Linux";
        return os.isEmpty() ? "Unknown" : System.getProperty("os.name", "Unknown");
    }

    /** 运行架构：{@code arm64} / {@code x64} / {@code x86} / {@code arm}。 */
    public static String runtimeArch() {
        String a = lower(System.getProperty("os.arch", ""));
        if (a.contains("aarch64") || a.contains("arm64")) return "arm64";
        if (a.equals("amd64") || a.contains("x86_64") || a.equals("x64")) return "x64";
        if (a.contains("arm")) return "arm";
        if (a.contains("x86") || a.contains("i386") || a.contains("i686")) return "x86";
        return a.isEmpty() ? "unknown" : a;
    }

    /**
     * 运行时版本（用于 {@code X-Stainless-Runtime-Version} 这类头）。
     *
     * <p>取**真实值**：桌面 JVM 上是 {@code java.version}；Android 上 Dalvik/ART
     * 报的是 {@code "0"}（没有意义），此时退回内核版本 {@code os.version}
     * —— 那是这台设备真实跑的东西，而不是编一个 JVM 号。编造运行时会直接
     * 与 {@code User-Agent} / 其它头对不上，属于自己制造指纹。
     */
    public static String runtimeVersion() {
        String v = System.getProperty("java.version", "");
        boolean unknown = v.trim().isEmpty() || "0".equals(v.trim());
        if (unknown) v = System.getProperty("os.version", "");
        return v == null ? "" : v.trim();
    }

    /** 设备语言（形如 {@code zh-CN}）；拿不到时 {@code zh-CN}（网关界面就是中文）。 */
    public static String deviceLocale() {
        try {
            String l = Locale.getDefault().toLanguageTag();
            if (l != null && !l.trim().isEmpty() && !"und".equals(l.trim())) return l.trim();
        } catch (Exception ignored) {
        }
        return "zh-CN";
    }

    /** 设备时区 id（形如 {@code Asia/Shanghai}）。 */
    public static String deviceTimezone() {
        try {
            String tz = java.util.TimeZone.getDefault().getID();
            if (tz != null && !tz.trim().isEmpty()) return tz.trim();
        } catch (Exception ignored) {
        }
        return "Asia/Shanghai";
    }

    /** {@code zh-CN} → {@code zh-CN,zh;q=0.9}（浏览器/Electron 的常见写法）。 */
    public static String acceptLanguage(String locale) {
        if (locale == null || locale.trim().isEmpty()) return "zh-CN,zh;q=0.9";
        String l = locale.trim();
        int dash = l.indexOf('-');
        String primary = dash > 0 ? l.substring(0, dash) : l;
        return l + "," + primary + ";q=0.9";
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
