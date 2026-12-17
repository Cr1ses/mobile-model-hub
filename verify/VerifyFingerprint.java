import com.wbgateway.Channel;
import com.wbgateway.Fingerprint;
import com.wbgateway.LoginProviders;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指纹伪装验证：每个渠道声称的客户端身份是否**内部自洽**，以及补齐逻辑是否
 * 守住了「只补不改」。
 *
 * <p>这一组断言刻意分成四类，因为它们失败的后果完全不同：
 * <ol>
 *   <li><b>画像正确性</b> —— 每个渠道是不是那家的官方客户端；
 *       错了等于主动制造一条新指纹；</li>
 *   <li><b>只补不改</b> —— 上游契约要求的头一个都不能被改写。
 *       这一条错了是**功能性**故障（流式变非流式、签名对不上），
 *       比「不够像」严重得多；</li>
 *   <li><b>不制造矛盾</b> —— CLI 族里不能出现浏览器头、平台声明不能打架；
 *       这是「伪装」这件事唯一真正可验证的部分；</li>
 *   <li><b>稳定性</b> —— 同一渠道的身份值跨调用一致（每次换设备号正是
 *       ZCode {@code 3012 unusual activity} 的触发条件）。</li>
 * </ol>
 *
 * <p>全程不联网、不需要 Android：{@link Fingerprint} 是纯 JDK。
 */
public class VerifyFingerprint {

    static int pass = 0;
    static int fail = 0;

    static void check(String label, boolean ok, String detail) {
        if (ok) {
            pass += 1;
            System.out.println("  PASS  " + label
                    + (detail == null || detail.isEmpty() ? "" : " -- " + detail));
        } else {
            fail += 1;
            System.out.println("  FAIL  " + label
                    + (detail == null || detail.isEmpty() ? "" : " -- " + detail));
        }
    }

    static void section(String title) {
        System.out.println();
        System.out.println("=== " + title + " ===");
    }

    public static void main(String[] args) {
        modeNormalization();
        profiles();
        addOnlyNotChange();
        noSelfContradiction();
        lintDetectsProblems();
        stability();
        runtimeFacts();
        endsToEnds();
        overTheWire();

        System.out.println();
        System.out.println("=== 指纹伪装：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    // ------------------------------------------------------------------
    // 1. 档位
    // ------------------------------------------------------------------

    static void modeNormalization() {
        section("1. 档位：未知值一律回均衡，绝不悄悄变成「关闭」");
        check("空 → 均衡", Fingerprint.MODE_BALANCED.equals(Fingerprint.normalizeMode("")), "");
        check("null → 均衡", Fingerprint.MODE_BALANCED.equals(Fingerprint.normalizeMode(null)), "");
        check("乱写 → 均衡",
                Fingerprint.MODE_BALANCED.equals(Fingerprint.normalizeMode("whatever")), "");
        check("off 保留", Fingerprint.MODE_OFF.equals(Fingerprint.normalizeMode("off")), "");
        check("strict 保留", Fingerprint.MODE_STRICT.equals(Fingerprint.normalizeMode(" strict ")),
                "");

        // 单渠道覆盖优先于全局；空 = 跟随全局
        Channel c = channel("c1", "代理渠道");
        Fingerprint.setGlobalMode(Fingerprint.MODE_STRICT);
        check("跟随全局时取全局档",
                Fingerprint.MODE_STRICT.equals(Fingerprint.effectiveMode(c)), "");
        c.fpMode = Fingerprint.MODE_OFF;
        check("单渠道 off 覆盖全局 strict",
                Fingerprint.MODE_OFF.equals(Fingerprint.effectiveMode(c)), "");
        c.fpMode = "";
        check("清空后回到跟随全局",
                Fingerprint.MODE_STRICT.equals(Fingerprint.effectiveMode(c)), "");
        Fingerprint.setGlobalMode(Fingerprint.MODE_BALANCED);
        check("恢复默认档", Fingerprint.MODE_BALANCED.equals(Fingerprint.globalMode()), "");
    }

    // ------------------------------------------------------------------
    // 2. 各渠道画像
    // ------------------------------------------------------------------

    static void profiles() {
        section("2. 每个渠道都有画像，且是「那一家」的客户端");

        // 七个登录型 + 代理型，一个都不能落到兜底画像上
        String[] loginTypes = {
                LoginProviders.WB_INTL, LoginProviders.WB_CN, LoginProviders.QODER,
                LoginProviders.QODER_CN, LoginProviders.ZCODE, LoginProviders.RACCOON,
                LoginProviders.CODEARTS, LoginProviders.MINIMAX,
        };
        String[] families = {
                Fingerprint.FAMILY_ELECTRON_CLI, Fingerprint.FAMILY_ELECTRON_CLI,
                Fingerprint.FAMILY_GO_CLI, Fingerprint.FAMILY_GO_CLI,
                Fingerprint.FAMILY_DESKTOP_APP, Fingerprint.FAMILY_DESKTOP_APP,
                Fingerprint.FAMILY_WEB_IDE, Fingerprint.FAMILY_GO_CLI,
        };
        for (int i = 0; i < loginTypes.length; i += 1) {
            Channel c = channel("ch" + i, loginTypes[i]);
            c.loginType = loginTypes[i];
            c.kind = Channel.KIND_LOGIN;
            Fingerprint.Profile p = Fingerprint.profileOf(c);
            check(loginTypes[i] + " 的画像是 " + families[i],
                    families[i].equals(p.family), p.family);
            check(loginTypes[i] + " 画像有可读名", !p.label.isEmpty(), p.label);
        }

        Channel proxy = channel("ds", "DeepSeek");
        Fingerprint.Profile pp = Fingerprint.profileOf(proxy);
        check("代理型是 api-key 画像",
                Fingerprint.FAMILY_API_KEY.equals(pp.family), pp.family);
        String ua = pp.add.get("User-Agent");
        check("代理型 UA 不再是裸 Java/（最典型的脚本特征）",
                ua != null && ua.startsWith("MobileModelHub/"), String.valueOf(ua));
        check("代理型补 Accept-Language", pp.add.containsKey("Accept-Language"),
                String.valueOf(pp.add.get("Accept-Language")));
        check("代理型**不**补 Origin（它没有网页来源，补了就是编造）",
                !pp.add.containsKey("Origin"), "");

        // WorkBuddy：Electron 客户端会带 Origin/Referer/X-Requested-With
        Channel wbcn = channel("wbcn", "WB");
        wbcn.loginType = LoginProviders.WB_CN;
        Fingerprint.Profile wbp = Fingerprint.profileOf(wbcn);
        check("WorkBuddy 带 Origin", "https://www.codebuddy.cn".equals(wbp.add.get("Origin")),
                String.valueOf(wbp.add.get("Origin")));
        check("WorkBuddy 国内版语言是 zh-CN",
                String.valueOf(wbp.add.get("Accept-Language")).startsWith("zh-CN"),
                String.valueOf(wbp.add.get("Accept-Language")));
        Channel wbintl = channel("wbintl", "WB");
        wbintl.loginType = LoginProviders.WB_INTL;
        Fingerprint.Profile wbi = Fingerprint.profileOf(wbintl);
        check("WorkBuddy 国际版语言是 en-US",
                String.valueOf(wbi.add.get("Accept-Language")).startsWith("en-US"),
                String.valueOf(wbi.add.get("Accept-Language")));
        check("WorkBuddy 两区域 Origin 不同（合并会让一边显得像另一边）",
                !wbp.add.get("Origin").equals(wbi.add.get("Origin")), "");

        // Go CLI 族：什么都不补
        Channel qoder = channel("q", "Qoder");
        qoder.loginType = LoginProviders.QODER;
        Fingerprint.Profile qp = Fingerprint.profileOf(qoder);
        check("Qoder 画像不发 X-Requested-With（Go 客户端不会有）",
                !qp.add.containsKey("X-Requested-With"), "");
        check("Qoder 画像不发 Origin", !qp.add.containsKey("Origin"), "");
        check("Qoder 画像不补 X-Request-Id（Go 客户端不自发）",
                !qp.wantsRequestId, "");

        // ZCode：2026-12-14 按 dsh-our-free-model 规格改为桌面身份 win32-x64
        Channel zc = channel("z", "ZCode");
        zc.loginType = LoginProviders.ZCODE;
        Fingerprint.Profile zp = Fingerprint.profileOf(zc);
        check("ZCode 画像是桌面身份 win32-x64（与插件 zcodePlatformKey 一致）",
                "win32-x64".equals(zp.platform), zp.platform);
        check("ZCode 画像族是 desktop-app",
                Fingerprint.FAMILY_DESKTOP_APP.equals(zp.family), zp.family);
        check("ZCode 不再把 android 当已知取舍（已统一到桌面身份）",
                zp.lintNoted.isEmpty(), String.valueOf(zp.lintNoted.size()));
        // 桌面族不再无条件要求 X-Client-Version：ZCode 的官方客户端不发它，
        // 只有 Raccoon 带。若改回「整个桌面族都要求」，ZCode 会天天误报。
        check("ZCode 画像不要求 X-Client-Version（官方客户端不发）",
                !zp.requiresClientVersion, "");

        // Raccoon：桌面客户端身份（desktop-windows + v1.0.35）
        Channel rc = channel("r", "Raccoon");
        rc.loginType = LoginProviders.RACCOON;
        Fingerprint.Profile rp = Fingerprint.profileOf(rc);
        check("Raccoon 画像是 desktop-app",
                Fingerprint.FAMILY_DESKTOP_APP.equals(rp.family), rp.family);
        check("Raccoon 平台是 desktop-windows（插件 clientPlatform）",
                "desktop-windows".equals(rp.platform), rp.platform);
        // 只有积分接口带 X-Client-Version；聊天 / 账号信息 / 目录都不带，
        // 所以画像不能要求每个请求都有版本（否则聊天永远误报缺失）。
        check("Raccoon 画像不要求全局 X-Client-Version（只有积分接口带）",
                !rp.requiresClientVersion, "");
        check("ZCode 画像不发 X-Request-Id（插件 buildZcodeHeaders 没有）",
                !zp.wantsRequestId, "");
        check("Raccoon 画像不发 X-Request-Id（插件两套头都没有）",
                !rp.wantsRequestId, "");
    }

    // ------------------------------------------------------------------
    // 3. 只补不改
    // ------------------------------------------------------------------

    static void addOnlyNotChange() {
        section("3. 只补不改：受保护的头一个都不会被补/改");

        // 上游契约要求的头：逐个确认在受保护名单里
        String[] protectedNames = {
                "Accept", "Content-Type", "Accept-Encoding", "Authorization",
                "X-Domain", "X-Product", "X-Product-Code", "X-User-Id", "X-No-User-Id",
                "X-Enterprise-Id", "X-Tenant-Id", "X-No-Department-Info",
                "X-IDE-Name", "X-IDE-Type", "X-IDE-Version",
                "X-Conversation-ID", "X-Conversation-Request-ID", "X-Conversation-Message-ID",
                "X-Device-Mid", "X-Platform", "X-Os-Category", "X-Title", "HTTP-Referer",
                "X-Model-Key", "X-Model-Source",
                "cosy-key", "cosy-user", "cosy-machineid", "cosy-machinetoken",
                "cosy-machinetype", "cosy-clienttype", "cosy-version", "cosy-date",
                "cosy-business-product", "cosy-data-policy", "login-version",
                "signature", "date", "appcode",
                "x-auth-token", "app-id", "x-language", "x-snap-traceid", "maas-type",
                "Chat-Id", "Session-Id", "X-Org-Code", "anthropic-version",
        };
        int bad = 0;
        for (String n : protectedNames) {
            if (!Fingerprint.isProtected(n)) {
                bad += 1;
                System.out.println("    未受保护：" + n);
            }
        }
        check("契约头全部受保护（" + protectedNames.length + " 个）", bad == 0, "缺失 " + bad);

        // 补齐清单里不能出现受保护的头
        int leaked = 0;
        for (String lt : new String[]{LoginProviders.WB_INTL, LoginProviders.WB_CN,
                LoginProviders.QODER, LoginProviders.QODER_CN, LoginProviders.ZCODE,
                LoginProviders.RACCOON, LoginProviders.CODEARTS, LoginProviders.MINIMAX, ""}) {
            for (String[] h : Fingerprint.extraFor(lt)) {
                if (Fingerprint.isProtected(h[0])) {
                    leaked += 1;
                    System.out.println("    " + lt + " 试图补受保护的头：" + h[0]);
                }
            }
        }
        check("没有任何画像去补受保护的头", leaked == 0, "泄漏 " + leaked);

        // 受保护判定必须大小写不敏感（HTTP 头就是）
        check("isProtected 大小写不敏感",
                Fingerprint.isProtected("ACCEPT") && Fingerprint.isProtected("x-domain")
                        && Fingerprint.isProtected("Cosy-Date"), "");
        check("空名算受保护（写不了就按受保护处理）",
                Fingerprint.isProtected(null) && Fingerprint.isProtected(""), "");
        check("普通指纹头不受保护",
                !Fingerprint.isProtected("Accept-Language")
                        && !Fingerprint.isProtected("X-Requested-With"), "");
    }

    // ------------------------------------------------------------------
    // 4. 不制造矛盾
    // ------------------------------------------------------------------

    static void noSelfContradiction() {
        section("4. 补齐后的头必须自洽（这是「伪装」唯一可验证的部分）");

        String[] loginTypes = {
                LoginProviders.WB_INTL, LoginProviders.WB_CN, LoginProviders.QODER,
                LoginProviders.QODER_CN, LoginProviders.ZCODE, LoginProviders.RACCOON,
                LoginProviders.CODEARTS, LoginProviders.MINIMAX, "",
        };
        for (String lt : loginTypes) {
            Channel c = channel("x", "x");
            c.loginType = lt;
            if (!lt.isEmpty()) c.kind = Channel.KIND_LOGIN;
            Fingerprint.Profile p = Fingerprint.profileOf(c);

            // 模拟「补齐之后」真正会发出去的头集合
            Map<String, String> outgoing = new LinkedHashMap<>();
            if (p.ua != null && !p.ua.isEmpty()) outgoing.put("User-Agent", p.ua);
            outgoing.put("Accept", "application/json");
            for (Map.Entry<String, String> e : p.add.entrySet()) {
                outgoing.put(e.getKey(), e.getValue());
            }
            List<Fingerprint.Issue> issues = Fingerprint.lint(p, outgoing);
            // Raccoon 聊天路径还会发 X-Client-Platform / X-Client-Version
            // （按 dsh-our-free-model 的 raccoon-product 规格）。
            // 这两条必须**与实际请求一致**，所以要让它们参与自洽判定 ——
            // 断言的是「按真实头判定后仍然自洽」，而不是把它排除在外。
            if (LoginProviders.RACCOON.equals(lt)) {
                outgoing.put("X-Client-Platform", LoginProviders.RACCOON_CLIENT_PLATFORM);
                outgoing.put("X-Client-Version", LoginProviders.RACCOON_CLIENT_VERSION);
                List<Fingerprint.Issue> raccoon = Fingerprint.lint(p, outgoing);
                boolean mismatch = false;
                for (Fingerprint.Issue i : raccoon) {
                    if ("PLATFORM_MISMATCH".equals(i.code)) mismatch = true;
                }
                check("Raccoon 按官方 desktop-windows 身份自洽（UA 与平台头一致）",
                        !mismatch, describe(raccoon));
                check("Raccoon 的官方平台标识取自插件规格",
                        "desktop-windows".equals(LoginProviders.RACCOON_CLIENT_PLATFORM),
                        LoginProviders.RACCOON_CLIENT_PLATFORM);
                check("Raccoon 的官方版本标识取自插件规格",
                        "v1.0.35".equals(LoginProviders.RACCOON_CLIENT_VERSION),
                        LoginProviders.RACCOON_CLIENT_VERSION);
                continue;
            }
            check((lt.isEmpty() ? "代理型" : lt) + " 补齐后无自洽问题",
                    issues.isEmpty(), describe(issues));
        }
        // 只有 ZCode / Raccoon / Qoder 等的补头结果不能凭空出现 X-Request-Id
        for (String lt : new String[]{LoginProviders.QODER, LoginProviders.QODER_CN,
                LoginProviders.ZCODE, LoginProviders.RACCOON}) {
            boolean hasRequestId = false;
            for (String[] h : Fingerprint.extraFor(lt)) {
                if ("X-Request-Id".equalsIgnoreCase(h[0])) hasRequestId = true;
            }
            check(lt + " 补头结果不含 X-Request-Id", !hasRequestId, "");
        }

        // CLI 族里绝不出现浏览器 client hints
        Channel qoder = channel("q", "Qoder");
        qoder.loginType = LoginProviders.QODER;
        Fingerprint.Profile qp = Fingerprint.profileOf(qoder);
        Map<String, String> withHints = new LinkedHashMap<>();
        withHints.put("User-Agent", "Go-http-client/2.0");
        withHints.put("Sec-Ch-Ua", "\"Chromium\";v=\"120\"");
        boolean flagged = false;
        for (Fingerprint.Issue i : Fingerprint.lint(qp, withHints)) {
            if ("CLIENT_HINTS_ON_CLI".equals(i.code)) flagged = true;
        }
        check("Go CLI 画像 + Sec-Ch-Ua 被判为矛盾", flagged, "");
    }

    // ------------------------------------------------------------------
    // 5. lint 真的能抓问题
    // ------------------------------------------------------------------

    static void lintDetectsProblems() {
        section("5. 诊断本身要有效 —— 抓不到问题的检查等于没检查");

        Channel wb = channel("wb", "WB");
        wb.loginType = LoginProviders.WB_CN;
        Fingerprint.Profile p = Fingerprint.profileOf(wb);

        // ① 裸 Java UA
        Map<String, String> m1 = new LinkedHashMap<>();
        m1.put("User-Agent", "Java/25.0.5");
        check("裸 Java UA 被判 fatal", hasCode(Fingerprint.lint(p, m1), "DEFAULT_UA"), "");

        // ② 缺 UA
        check("缺 UA 被判 fatal",
                hasCode(Fingerprint.lint(p, new LinkedHashMap<>()), "MISSING_UA"), "");

        // ③ 版本漂移：UA 5.8.3 而 X-IDE-Version 5.5.2
        Map<String, String> m3 = new LinkedHashMap<>();
        m3.put("User-Agent", "WorkBuddy/5.8.3 WorkBuddy AI/5.8.3 CLI/5.8.3");
        m3.put("X-IDE-Version", "5.5.2");
        check("UA 与 X-IDE-Version 版本不一致被报出",
                hasCode(Fingerprint.lint(p, m3), "VERSION_DRIFT"), "");

        // ④ 版本一致时不报（否则会天天误报）
        Map<String, String> m4 = new LinkedHashMap<>();
        m4.put("User-Agent", "WorkBuddy/5.8.3 WorkBuddy AI/5.8.3 CLI/5.8.3");
        m4.put("X-IDE-Version", "5.8.3");
        check("版本一致时不误报", !hasCode(Fingerprint.lint(p, m4), "VERSION_DRIFT"), "");

        // ⑤ gzip：会真的读不出响应
        Map<String, String> m5 = new LinkedHashMap<>();
        m5.put("User-Agent", "WorkBuddy/5.8.3");
        m5.put("Accept-Encoding", "gzip, deflate");
        check("声称 gzip 被判 fatal（本网关不解压）",
                hasCode(Fingerprint.lint(p, m5), "ENCODING_RISK"), "");

        // ⑥ Electron 族缺语言/来源
        Map<String, String> m6 = new LinkedHashMap<>();
        m6.put("User-Agent", "WorkBuddy/5.8.3");
        List<Fingerprint.Issue> i6 = Fingerprint.lint(p, m6);
        check("Electron 族缺 Accept-Language 被提示",
                hasCode(i6, "MISSING_LANGUAGE"), describe(i6));
        check("Electron 族缺 Origin 被提示", hasCode(i6, "MISSING_ORIGIN"), "");

        // ⑦ 缺 Accept-Language 的建议项不是 fatal（不该吓人）
        boolean nonFatal = true;
        for (Fingerprint.Issue i : i6) {
            if ("MISSING_LANGUAGE".equals(i.code) && i.fatal) nonFatal = false;
        }
        check("「缺语言」只是建议项（fatal=false）", nonFatal, "");
    }

    // ------------------------------------------------------------------
    // 6. 稳定身份
    // ------------------------------------------------------------------

    static void stability() {
        section("6. 稳定身份：同一渠道装过什么就永远是什么（换设备号 = 3012）");

        Channel c = channel("stable", "稳定");
        String a = Fingerprint.stable(c, "install");
        String b = Fingerprint.stable(c, "install");
        check("同一渠道两次取 install 一致", a.equals(b), a);
        check("install 是 UUIDv4 形状", isUuidV4(a), a);

        String s1 = Fingerprint.stable(c, "session");
        check("session 与 install 不同（复用同一个会被拿去做关联）", !s1.equals(a), s1);

        String build = Fingerprint.stable(c, "uabuild");
        check("uabuild 是四段版本号", build.matches("\\d+\\.\\d+\\.\\d+\\.\\d+"), build);
        check("uabuild 两次一致", build.equals(Fingerprint.stable(c, "uabuild")), build);

        // 不同渠道之间必须不同（同一个值会变成跨账号的可关联标记）
        Channel d = channel("other", "另一个");
        check("不同渠道的 install 不同",
                !a.equals(Fingerprint.stable(d, "install")), "");

        // 落盘：序列化再解析后仍是同一个值
        String json = c.toJson().toString();
        Channel back;
        try {
            back = Channel.fromJson(new org.json.JSONObject(json));
        } catch (Exception e) {
            // 桌面用的 org.json 替身把解析错误声明成受检异常；这里只想证明能读回
            check("渠道 JSON 能被解析回对象", false, String.valueOf(e));
            return;
        }
        check("install 随渠道落盘并能读回",
                a.equals(Fingerprint.stable(back, "install")), json);

        // 空渠道也不能炸（返回临时值即可）
        check("channel=null 不抛异常",
                isUuidV4(Fingerprint.stable(null, "install")), "");
    }

    // ------------------------------------------------------------------
    // 7. 运行时事实
    // ------------------------------------------------------------------

    static void runtimeFacts() {
        section("7. 运行时事实取真值，不编造");
        check("os 是已知值", !Fingerprint.runtimeOs().isEmpty(), Fingerprint.runtimeOs());
        check("arch 是已知值", !Fingerprint.runtimeArch().isEmpty(), Fingerprint.runtimeArch());
        check("runtimeVersion 非空（不编造 JVM 号）",
                !Fingerprint.runtimeVersion().isEmpty(), Fingerprint.runtimeVersion());
        check("locale 非空", !Fingerprint.deviceLocale().isEmpty(), Fingerprint.deviceLocale());
        check("timezone 非空", !Fingerprint.deviceTimezone().isEmpty(),
                Fingerprint.deviceTimezone());
        check("acceptLanguage 带 q 值",
                "zh-CN,zh;q=0.9".equals(Fingerprint.acceptLanguage("zh-CN")),
                Fingerprint.acceptLanguage("zh-CN"));
        check("acceptLanguage 对无地区码也成立",
                "en,en;q=0.9".equals(Fingerprint.acceptLanguage("en")),
                Fingerprint.acceptLanguage("en"));
        check("acceptLanguage 空入参有兜底",
                !Fingerprint.acceptLanguage(null).isEmpty(), "");
    }

    // ------------------------------------------------------------------
    // 8. 端到端：头数组拼接顺序（已有值优先）
    // ------------------------------------------------------------------

    static void endsToEnds() {
        section("8. 端到端：补充头追加在末尾，已有值优先");
        Channel wb = channel("wb", "WB");
        wb.loginType = LoginProviders.WB_CN;
        wb.kind = Channel.KIND_LOGIN;

        String[][] base = {{"Accept", "text/event-stream"}, {"X-Domain", "copilot.tencent.com"}};
        String[][] merged = Fingerprint.append(base, Fingerprint.extra(wb));
        check("原头一个不少", merged.length > base.length,
                base.length + " → " + merged.length);
        check("首两个仍是原有头",
                "Accept".equals(merged[0][0]) && "X-Domain".equals(merged[1][0]), "");
        check("新头追加在后面（Http 按顺序写入，后者覆盖前者 → 已有值优先）",
                merged[base.length][0] != null, merged[base.length][0]);

        // 关档后不再补
        Fingerprint.setGlobalMode(Fingerprint.MODE_OFF);
        check("关闭档位后不补任何头",
                Fingerprint.extra(wb).length == 0, String.valueOf(Fingerprint.extra(wb).length));
        Fingerprint.setGlobalMode(Fingerprint.MODE_BALANCED);
        check("均衡档位下有补充", Fingerprint.extra(wb).length > 0,
                String.valueOf(Fingerprint.extra(wb).length));

        // 严格档位比均衡多（多出的必须是可选头，而不是重复的必需头）
        int balanced = Fingerprint.extra(wb).length;
        Fingerprint.setGlobalMode(Fingerprint.MODE_STRICT);
        int strict = Fingerprint.extra(wb).length;
        check("严格档位补的头不少于均衡档", strict >= balanced,
                balanced + " → " + strict);
        Fingerprint.setGlobalMode(Fingerprint.MODE_BALANCED);

        // 每请求唯一 ID 必须每次都不一样（同一个 ID 会把两次请求关联起来）
        Channel proxy = channel("p", "代理");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i += 1) {
            for (String[] h : Fingerprint.extra(proxy)) {
                if ("X-Request-Id".equalsIgnoreCase(h[0])) ids.add(h[1]);
            }
        }
        boolean allDistinct = ids.size() == 5;
        for (int i = 0; allDistinct && i < ids.size(); i += 1) {
            for (int j = i + 1; j < ids.size(); j += 1) {
                if (ids.get(i).equals(ids.get(j))) allDistinct = false;
            }
        }
        check("X-Request-Id 每请求都不同（5 次取样）", allDistinct, String.valueOf(ids.size()));
    }

    // ------------------------------------------------------------------
    // 9. 端到端：真的发到线上（假上游），看实际收到的头
    // ------------------------------------------------------------------

    /**
     * 起一个假上游 + 真网关，让**真实的转发路径**跑一遍，检查上游实际收到的头。
     *
     * <h3>为什么非要有这一节</h3>
     *
     * <p>前面 8 节验的都是「画像和补头逻辑本身对不对」。但真实故障形态是
     * **「画像是对的，补头却没生效」** —— 比如 {@code Fingerprint.apply} 被放在了
     * {@code getOutputStream()} 之后（那时连接已经建立，{@code setRequestProperty}
     * 抛异常被 catch 吞掉），或者某条链路忘了调 {@code apply}。
     * 这两种情况下前 8 节全绿，而线上一个头都没补上。
     *
     * <p>所以这一节只信「假上游实际读到的头」。
     */
    static void overTheWire() {
        section("9. 端到端：假上游实际收到的头（不是「画像里写了什么」）");

        final List<Map<String, String>> seen = new java.util.ArrayList<>();
        com.sun.net.httpserver.HttpServer up = null;
        com.wbgateway.Gateway gw = null;
        try {
            up = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress("127.0.0.1", GW_UP_PORT), 0);
            up.createContext("/", ex -> {
                Map<String, String> h = new LinkedHashMap<>();
                for (Map.Entry<String, List<String>> e : ex.getRequestHeaders().entrySet()) {
                    if (e.getKey() == null) continue;
                    h.put(e.getKey().toLowerCase(java.util.Locale.ROOT),
                            e.getValue() == null || e.getValue().isEmpty() ? "" : e.getValue().get(0));
                }
                synchronized (seen) {
                    seen.add(h);
                }
                byte[] resp = ("{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":"
                        + "[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, resp.length);
                ex.getResponseBody().write(resp);
                ex.close();
            });
            up.start();

            final List<Channel> channels = new ArrayList<>();
            // 代理型：补 UA 与 Accept-Language
            Channel proxy = new Channel("ds", "假上游",
                    "http://127.0.0.1:" + GW_UP_PORT + "/v1");
            proxy.apiKeys.add("sk-up");
            proxy.cachedModels.add("m1");
            channels.add(proxy);

            com.wbgateway.Gateway.Store store = new com.wbgateway.Gateway.Store() {
                public String apiKey() { return "k-fp"; }
                public int port() { return GW_PORT; }
                public boolean lan() { return false; }
                public List<Channel> channels() { return new ArrayList<>(channels); }
                public Channel findChannel(String id) {
                    for (Channel c : channels) if (c.id.equals(id)) return c;
                    return null;
                }
                public void upsertChannel(Channel c) { }
            };
            gw = new com.wbgateway.Gateway(store, new com.wbgateway.Gateway.Listener() {
                public void onLog(String line) { }
                public void onStateChanged(boolean running, int port) { }
            });
            gw.start();
            Thread.sleep(250);

            // ---- 均衡档（默认）----
            Fingerprint.setGlobalMode(Fingerprint.MODE_BALANCED);
            postChat(proxy.id);
            Map<String, String> h1 = lastOf(seen);
            check("端到端：上游收到了请求", h1 != null, h1 == null ? "无" : "");
            if (h1 == null) return;

            String ua = h1.get("user-agent");
            check("端到端：UA 不再是裸 Java/（代理型换成产品名）",
                    ua != null && ua.startsWith("MobileModelHub/"), String.valueOf(ua));
            check("端到端：补上了 Accept-Language",
                    h1.containsKey("accept-language"), String.valueOf(h1.get("accept-language")));
            check("端到端：带了每请求唯一 ID",
                    h1.containsKey("x-request-id"), String.valueOf(h1.get("x-request-id")));
            check("端到端：没有声称 gzip（会读不出响应体）",
                    h1.get("accept-encoding") == null
                            || !h1.get("accept-encoding").toLowerCase(java.util.Locale.ROOT)
                                    .contains("gzip"),
                    String.valueOf(h1.get("accept-encoding")));
            check("端到端：Authorization 未被改动",
                    "Bearer sk-up".equals(h1.get("authorization")),
                    String.valueOf(h1.get("authorization")));
            check("端到端：Content-Type 未被改动",
                    String.valueOf(h1.get("content-type")).startsWith("application/json"),
                    String.valueOf(h1.get("content-type")));

            // 每请求唯一 ID 必须真的每次都变（同一 ID 会被拿去做关联）
            String id1 = h1.get("x-request-id");
            postChat(proxy.id);
            String id2 = lastOf(seen).get("x-request-id");
            check("端到端：两次请求的 X-Request-Id 不同",
                    id1 != null && id2 != null && !id1.equals(id2),
                    String.valueOf(id1) + " vs " + String.valueOf(id2));

            // ---- 关闭档：一个都不补 ----
            Fingerprint.setGlobalMode(Fingerprint.MODE_OFF);
            postChat(proxy.id);
            Map<String, String> hOff = lastOf(seen);
            check("端到端：关闭档不再补 Accept-Language",
                    !hOff.containsKey("accept-language"), "");
            check("端到端：关闭档不再补 X-Request-Id",
                    !hOff.containsKey("x-request-id"), "");
            check("端到端：关闭档仍能正常转发",
                    "Bearer sk-up".equals(hOff.get("authorization")), "");
            Fingerprint.setGlobalMode(Fingerprint.MODE_BALANCED);

            // ---- 单渠道覆盖优先于全局 ----
            proxy.fpMode = Fingerprint.MODE_OFF;
            postChat(proxy.id);
            check("端到端：单渠道关闭覆盖全局均衡",
                    !lastOf(seen).containsKey("accept-language"), "");
            proxy.fpMode = "";
            postChat(proxy.id);
            check("端到端：清空覆盖后恢复跟随全局",
                    lastOf(seen).containsKey("accept-language"), "");

        } catch (Exception e) {
            check("端到端链路跑通", false, String.valueOf(e));
        } finally {
            Fingerprint.setGlobalMode(Fingerprint.MODE_BALANCED);
            if (gw != null) {
                try {
                    gw.stop();
                } catch (Exception ignored) {
                }
            }
            if (up != null) up.stop(0);
        }
    }

    static final int GW_PORT = 18997;
    static final int GW_UP_PORT = 18998;

    static void postChat(String channelId) throws Exception {
        String body = "{\"model\":\"" + channelId + ":m1\","
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        byte[] payload = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.net.Socket s = new java.net.Socket("127.0.0.1", GW_PORT);
        try {
            s.setSoTimeout(15_000);
            java.io.OutputStream out = s.getOutputStream();
            String head = "POST /v1/chat/completions HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Authorization: Bearer k-fp\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + payload.length + "\r\n\r\n";
            out.write(head.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.write(payload);
            out.flush();
            // 读到连接关闭为止（网关会带 Content-Length，读完即可）
            java.io.InputStream in = s.getInputStream();
            byte[] buf = new byte[4096];
            while (in.read(buf) >= 0) {
                // 丢弃响应体：本节只关心上游收到了什么
            }
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    static Map<String, String> lastOf(List<Map<String, String>> seen) {
        synchronized (seen) {
            return seen.isEmpty() ? null : seen.get(seen.size() - 1);
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    static Channel channel(String id, String name) {
        Channel c = new Channel(id, name, "https://example.com/v1");
        c.apiKeys.add("sk-test");
        return c;
    }

    static boolean hasCode(List<Fingerprint.Issue> issues, String code) {
        for (Fingerprint.Issue i : issues) {
            if (code.equals(i.code)) return true;
        }
        return false;
    }

    static String describe(List<Fingerprint.Issue> issues) {
        if (issues.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Fingerprint.Issue i : issues) {
            if (sb.length() > 0) sb.append("；");
            sb.append(i.code).append("(").append(i.fatal ? "fatal" : "note").append(")");
        }
        return sb.toString();
    }

    static boolean isUuidV4(String s) {
        if (s == null) return false;
        // 8-4-4-4-12，第 3 组以 4 开头，第 4 组以 8/9/a/b 开头
        return s.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}"
                + "-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}");
    }
}
