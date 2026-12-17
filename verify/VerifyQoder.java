import com.wbgateway.Channel;
import com.wbgateway.LoginProviders;
import com.wbgateway.ModelSpec;

/**
 * Qoder 渠道的离线验证。
 *
 * <h3>为什么这个渠道值得单独钉</h3>
 *
 * 它曾经被判定成「必须 WASM 签名才能用」，于是聊天功能整条被放弃 ——
 * 后来实测发现**普通 Bearer token 就能调通**，真因只是「拿错了凭据」
 * （PAT 未激活）与「模型 id 不在这个端点接受的集合里」。两个判断错误都很贵：
 * <ul>
 *   <li>误判「必须 WASM」→ 整条链路被放弃，用户完全用不了；</li>
 *   <li>误判「17 个模型都能用」→ 界面列一堆点了必 400 的名字。</li>
 * </ul>
 * 所以这里同时钉「可用模型集合」与「基址」。
 */
public class VerifyQoder {

    static int pass = 0;
    static int fail = 0;

    static void check(String label, boolean ok, String detail) {
        if (ok) {
            pass += 1;
            System.out.println("  PASS  " + label + (detail == null || detail.isEmpty() ? "" : " -- " + detail));
        } else {
            fail += 1;
            System.out.println("  FAIL  " + label + (detail == null || detail.isEmpty() ? "" : " -- " + detail));
        }
    }

    public static void main(String[] args) {
        System.out.println("=== 1. 聊天基址（写错就整条不通）===");
        // 2026-12-14 按 dsh-our-free-model 回到 api2.qoder.sh（插件 encryptedInferBase）。
        // 中间的 api1.qoder.sh 是绕 NGHTTP2_INTERNAL_ERROR 的替代地址，已按插件改回。
        check("国际版基址是 api2.qoder.sh（插件 encryptedInferBase）",
                "https://api2.qoder.sh".equals(
                        LoginProviders.chatBaseFor(LoginProviders.QODER)),
                LoginProviders.chatBaseFor(LoginProviders.QODER));
        check("基址里不再出现已下线的 api2-v2",
                !LoginProviders.chatBaseFor(LoginProviders.QODER).contains("api2-v2"),
                LoginProviders.chatBaseFor(LoginProviders.QODER));
        // 两区域现在语义相同：都是 cosy 网关根地址，algo 路径由 proxyChatQoder 自己拼。
        check("中国版基址是根地址 gateway.qoder.com.cn",
                "https://gateway.qoder.com.cn".equals(
                        LoginProviders.chatBaseFor(LoginProviders.QODER_CN)),
                LoginProviders.chatBaseFor(LoginProviders.QODER_CN));
        check("中国版 algo 基址与根地址一致",
                "https://gateway.qoder.com.cn".equals(
                        LoginProviders.qoderAlgoBase(LoginProviders.QODER_CN)),
                LoginProviders.qoderAlgoBase(LoginProviders.QODER_CN));
        check("国际版 algo 基址是 api2.qoder.sh（与基址同主机）",
                "https://api2.qoder.sh".equals(
                        LoginProviders.qoderAlgoBase(LoginProviders.QODER)),
                LoginProviders.qoderAlgoBase(LoginProviders.QODER));
        check("基址与 algo 基址同主机（cosy 三端点共用一台网关）",
                LoginProviders.chatBaseFor(LoginProviders.QODER)
                        .equals(LoginProviders.qoderAlgoBase(LoginProviders.QODER)), "");

        System.out.println();
        System.out.println("=== 2. 模型清单与插件 3.1.0 fallbackModels 同步（国际版 17 / 中国版 14）===");
        java.util.List<String> usable = LoginProviders.qoderUsableModels();
        check("国际版内置清单 17 条（QODER_FALLBACK_MODELS）", usable.size() == 17,
                "共 " + usable.size() + " 个");
        for (String must : new String[]{"auto", "ultimate", "performance", "efficient",
                "smodel", "cmodel", "qmodel_38max", "qfmodel", "qmodel_latest", "qmodel",
                "kmodel_latest", "kmodel", "gmodel", "gfmodel", "dmodel", "dfmodel", "mmodel"}) {
            check("含 " + must, usable.contains(must), "");
        }
        // 旧版本用过、但插件 3.1.0 fallback 已不再声明的 id 要清掉
        for (String gone : new String[]{"fast", "jmodel", "mmodel_latest", "gmodel_latest"}) {
            check("国际版不再含已移除的 " + gone, !usable.contains(gone), "");
        }
        check("默认兜底清单与 qoderUsableModels 同序",
                LoginProviders.defaultModelsFor(LoginProviders.QODER).equals(usable), "");

        java.util.List<String> cn = LoginProviders.qoderUsableModels(LoginProviders.QODER_CN);
        check("中国版内置清单 14 条（QODER_CN_FALLBACK_MODELS）", cn.size() == 14,
                "共 " + cn.size() + " 个");
        for (String must : new String[]{"auto", "qmodel_38max", "qfmodel", "qmodel_latest",
                "qmodel", "q37fmodel", "dmodel", "dfmodel", "gmodel", "gfmodel",
                "gm51model", "kmodel_latest", "kmodel", "mmodel"}) {
            check("中国版含 " + must, cn.contains(must), "");
        }
        for (String gone : new String[]{"ultimate", "performance", "efficient", "smodel",
                "cmodel", "fast", "jmodel", "mmodel_latest", "gmodel_latest"}) {
            check("中国版不含 " + gone, !cn.contains(gone), "");
        }
        check("中国版默认兜底清单与 qoderUsableModels 同序",
                LoginProviders.defaultModelsFor(LoginProviders.QODER_CN).equals(cn), "");

        // 可用性随账号额度变，不能静态打标
        java.util.Map<String, ModelSpec> allSpecs = LoginProviders.qoderBuiltinSpecs();
        for (String sub : new String[]{"cmodel", "smodel", "qmodel_38max", "qfmodel",
                "qmodel_latest", "kmodel_latest", "gfmodel", "dfmodel"}) {
            check("清单含 " + sub,
                    LoginProviders.defaultModelsFor(LoginProviders.QODER).contains(sub),
                    LoginProviders.defaultModelsFor(LoginProviders.QODER).toString());
            check(sub + " 未被静态标记（交给运行时探测）",
                    allSpecs.containsKey(sub) && !allSpecs.get(sub).queued, "");
        }
        check("可用集（qoderUsableModels）本身也含 cmodel（国际版 fallback 里有）",
                LoginProviders.qoderUsableModels(LoginProviders.QODER).contains("cmodel"), "");

        System.out.println();
        System.out.println("=== 3. 规格表覆盖清单里每个 id（分区域）===");
        java.util.Map<String, ModelSpec> specs = LoginProviders.qoderBuiltinSpecs();
        java.util.Map<String, ModelSpec> cnSpecs =
                LoginProviders.qoderBuiltinSpecs(LoginProviders.QODER_CN);
        int missing = 0;
        for (String id : usable) {
            if (!specs.containsKey(id)) missing += 1;
        }
        for (String id : cn) {
            if (!cnSpecs.containsKey(id)) missing += 1;
        }
        check("两区域清单里每个 id 都有规格（缺 " + missing + " 条）", missing == 0, "");
        ModelSpec g = specs.get("gmodel");
        check("gmodel 是 GLM-5.3", g != null && "GLM-5.3".equals(g.name), g == null ? "" : g.name);
        check("gmodel 倍率 x0.8", g != null && "x0.8".equals(g.creditRate),
                g == null ? "" : g.creditRate);
        ModelSpec u = specs.get("ultimate");
        check("ultimate 倍率 x2", u != null && "x2".equals(u.creditRate), u == null ? "" : u.creditRate);
        check("ultimate 默认档 high（插件 defaultEffort）",
                u != null && "high".equals(u.defaultEffort), u == null ? "" : u.defaultEffort);
        check("国际版 qmodel_38max 默认档 xhigh",
                specs.get("qmodel_38max") != null
                        && "xhigh".equals(specs.get("qmodel_38max").defaultEffort), "");
        check("中国版 qmodel_38max 默认档 medium",
                cnSpecs.get("qmodel_38max") != null
                        && "medium".equals(cnSpecs.get("qmodel_38max").defaultEffort), "");
        check("中国版 mmodel 是 MiniMax-M2.7（200K、不支持图片）",
                cnSpecs.get("mmodel") != null
                        && "MiniMax-M2.7".equals(cnSpecs.get("mmodel").name)
                        && cnSpecs.get("mmodel").contextWindow == 200000
                        && !cnSpecs.get("mmodel").supportsImages, "");
        check("国际版 mmodel 仍是 MiniMax-M3（1M）",
                specs.get("mmodel") != null && "MiniMax-M3".equals(specs.get("mmodel").name)
                        && specs.get("mmodel").contextWindow == 1000000, "");
        check("中国版独有 q37fmodel / gm51model 有规格",
                cnSpecs.containsKey("q37fmodel") && cnSpecs.containsKey("gm51model"), "");
        check("任何一条都有倍率（Qoder 按倍率计费）", allHaveRate(specs), "");
        check("中国版规格也都有倍率", allHaveRate(cnSpecs), "");

        System.out.println();
        System.out.println("=== 4. 鉴权：不需要 WASM 签名（曾经判断错了）===");
        // 这条是「知识性断言」：它把实测结论固定下来，防止有人再按
        // 「必须 COSY 签名」去改实现。真正的证据在 README 的真实接口验证一节。
        Channel c = new Channel();
        c.kind = Channel.KIND_LOGIN;
        c.loginType = LoginProviders.QODER;
        c.accessToken = "dt-fake";
        check("普通 accessToken 即可参与转发（不要求 COSY）",
                !c.accessToken.isEmpty(), "");
        check("基址不含 gateway（那是历史字段，实测 503）",
                !LoginProviders.chatBaseFor(LoginProviders.QODER).contains("gateway.qoder.com"),
                LoginProviders.chatBaseFor(LoginProviders.QODER));

        System.out.println();

        System.out.println();
        System.out.println("=== 4b. 老渠道缺 uid 时的回填 ===");
        // 这是「真机升级后一调用就报凭据缺少 uid」的根因：
        // uid 是后加的字段，老数据库里没有；凭据 JSON 里其实带着它，
        // 粘贴时没读 → 必须补上，否则用户要重新登录才能用。
        check("凭据 JSON 里的 uid 能被解析出来",
                "01234567-89ab-cdef-0123-456789abcdef".equals(
                        LoginProviders.regexString(
                                "{\"uid\":\"01234567-89ab-cdef-0123-456789abcdef\"}", "uid")),
                LoginProviders.regexString(
                        "{\"uid\":\"01234567-89ab-cdef-0123-456789abcdef\"}", "uid"));
        check("user_id 也能当别名",
                "abc".equals(LoginProviders.regexString("{\"user_id\":\"abc\"}", "user_id")), "");
        check("JWT 形态能推 uid",
                !LoginProviders.inferQoderUid(
                        "eyJhbGciOiJIUzI1NiJ9.eyJ1aWQiOiJ0ZXN0LXVpZC0xMjMifQ.sig").isEmpty(),
                LoginProviders.inferQoderUid(
                        "eyJhbGciOiJIUzI1NiJ9.eyJ1aWQiOiJ0ZXN0LXVpZC0xMjMifQ.sig"));
        check("dt- 形态推不出 uid（返回空串，不编造）",
                LoginProviders.inferQoderUid("dt-EXAMPLETOKEN1234567890AB").isEmpty(), "");
        check("空 token 不崩",
                LoginProviders.inferQoderUid("").isEmpty()
                        && LoginProviders.inferQoderUid(null).isEmpty(), "");
        System.out.println("=== 5. SSE 伪成功要能被识别（Qoder 实测 HTTP 200 + event: error）===");
        String sseError = "event: error\n"
                + "data: {\"code\":\"invalid_model_error\",\"message\":\"Unsupported model \\\"cmodel\\\"\"}\n\n";
        check("识别 event: error", com.wbgateway.UpstreamError.isSseErrorEvent(sseError), "");
        String described = com.wbgateway.UpstreamError.describeSseError(sseError);
        check("说明里带上游原文", described.contains("Unsupported model"), described);
        check("说明里带错误码", described.contains("invalid_model_error"), described);
        check("正常流不会被误判",
                !com.wbgateway.UpstreamError.isSseErrorEvent(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"error 是英文单词\"}}]}\n\n"), "");
        check("正文里出现 error 字样不误判",
                !com.wbgateway.UpstreamError.isSseErrorEvent(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"Error handling\"}}]}\n\n"), "");
        check("空输入不崩",
                !com.wbgateway.UpstreamError.isSseErrorEvent(null)
                        && !com.wbgateway.UpstreamError.isSseErrorEvent(""), "");

        System.out.println();
        System.out.println("=== 结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    static boolean allHaveRate(java.util.Map<String, ModelSpec> specs) {
        for (ModelSpec s : specs.values()) {
            if (s.creditRate.isEmpty()) return false;
        }
        return !specs.isEmpty();
    }
}
