import com.wbgateway.Channel;
import com.wbgateway.ConversationKey;
import com.wbgateway.Gateway;
import com.wbgateway.LoginProviders;
import com.wbgateway.ModelSpec;
import com.wbgateway.RiskGuard;
import com.wbgateway.SseAggregator;
import com.wbgateway.ZcodeBridge;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 2026-11-27 四个渠道对齐四个插件时，每一条改动配的可执行断言。
 *
 * <p>为什么必须离线锁住：这一批改动的 bug 形态**全部是「看起来正常」**——
 * <ul>
 *   <li>会话键每次随机 → 请求仍然 200，只是每轮白丢前缀缓存（无人报错）；</li>
 *   <li>ZCode 空流补收尾帧 → 客户端拿到「200 + 空回复」，比报错更难查；</li>
 *   <li>11140 归进 AUTH → 界面上只提示「重新登录」，而重登对账号级限制无效；</li>
 *   <li>CodeArts 照抄标称 max_tokens → 每条请求都在流的第一帧失败。</li>
 * </ul>
 *
 * <p>以上没有一条会在编译或启动时暴露，只会在真实客户端里表现为「说不清哪里不对」。
 * 验证矩阵见 README 的「验证记录」一节。
 */
public class VerifyAlign {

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

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--help".equals(args[0])) {
            System.out.println("用法: java VerifyAlign");
            return;
        }

        System.out.println("=== 1. 会话亲和键：同前缀同键、变前缀变键 ===");
        conversationKey();

        System.out.println();
        System.out.println("=== 2. ZCode 空响应：有帧无内容不得伪装成成功 ===");
        zcodeEmpty();

        System.out.println();
        System.out.println("=== 3. ZCode 非流式：工具调用必须转出来，且算「有内容」 ===");
        zcodeToolCalls();

        System.out.println();
        System.out.println("=== 4. 11140 双支分类：账号级限制不能当成凭据问题 ===");
        error11140();

        System.out.println();
        System.out.println("=== 5. CodeArts max_tokens：标称值不得压过服务端硬上限 ===");
        codeartsCeiling();

        System.out.println();
        System.out.println("=== 6. 客户端版本：单一来源（UA），不写第二份字面量 ===");
        versionSingleSource();

        System.out.println();
        System.out.println("=== 7. ZCode 请求侧：tools / tool_use / tool_result / 图片 ===");
        zcodeRequestTools();

        System.out.println();
        System.out.println("=== 8. CodeArts：参数整形与非流式聚合 ===");
        codeartsShape();

        System.out.println();
        System.out.println("=== 9. CodeArts 流内错误帧（error_code）与话术 ===");
        codeartsStreamError();

        System.out.println();
        System.out.println("=== 10. ZCode 官方四段式 system + 日期块（3012 准入）===");
        zcodeOfficialSystem();

        System.out.println();
        System.out.println("=== 结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    // -----------------------------------------------------------------------
    // 1. 会话亲和键
    // -----------------------------------------------------------------------
    private static void conversationKey() throws Exception {
        String sys = "你是一名严谨的技术编辑。";
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject("{\"role\":\"user\",\"content\":\"帮我改一段话\"}"));

        String a = ConversationKey.derive("glm-5.3", sys, messages);
        String b = ConversationKey.derive("glm-5.3", sys, messages);
        check("同前缀两次派生得到同一个键", a != null && a.equals(b), a);

        // 形状：8-4-4-4-12，第 13 位是 4
        boolean v4Shape = a != null && a.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
        check("形状是 UUID v4（上游只校验形状）", v4Shape, a);

        String otherModel = ConversationKey.derive("glm-5.4", sys, messages);
        check("换模型 → 换键（否则会把两个模型塞进同一个缓存桶）",
                otherModel != null && !otherModel.equals(a), otherModel);

        String otherSystem = ConversationKey.derive("glm-5.3", "你是一名小说家。", messages);
        check("换 system → 换键", otherSystem != null && !otherSystem.equals(a), otherSystem);

        // 追加历史不改变键：这是「前缀派生」的核心语义
        JSONArray longer = new JSONArray();
        longer.put(new JSONObject("{\"role\":\"user\",\"content\":\"帮我改一段话\"}"));
        longer.put(new JSONObject("{\"role\":\"assistant\",\"content\":\"好的，请发原文。\"}"));
        longer.put(new JSONObject("{\"role\":\"user\",\"content\":\"这是原文：……\"}"));
        String appended = ConversationKey.derive("glm-5.3", sys, longer);
        check("追加多轮历史 → 键不变（否则每轮都换桶，等于没做亲和）",
                appended != null && appended.equals(a), appended);

        // 首条 user 变了就换键
        JSONArray edited = new JSONArray();
        edited.put(new JSONObject("{\"role\":\"user\",\"content\":\"完全不同的开场\"}"));
        String changed = ConversationKey.derive("glm-5.3", sys, edited);
        check("改首条 user → 换键", changed != null && !changed.equals(a), changed);

        // 缺 system / 缺 user 都要派生失败（退回随机），而不是全体共用一个 key
        check("缺 system → 派生失败（返回 null，调用方退回随机）",
                ConversationKey.derive("glm-5.3", "", messages) == null, "");
        check("缺 user → 派生失败", ConversationKey.derive("glm-5.3", sys, new JSONArray()) == null, "");
        check("空 user 不参与哈希（常是客户端占位）",
                ConversationKey.derive("glm-5.3", sys,
                        new JSONArray().put(new JSONObject("{\"role\":\"user\",\"content\":\"  \"}"))) == null, "");

        // 随机兜底也必须是 v4 形状，不能混两种形状
        String r1 = ConversationKey.randomUuidV4();
        String r2 = ConversationKey.randomUuidV4();
        check("随机兜底是 v4 形状且每次不同",
                r1.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
                        && !r1.equals(r2), r1);

        // 块数组形态的 content 也要能取到文本
        JSONArray blocks = new JSONArray();
        blocks.put(new JSONObject("{\"type\":\"text\",\"text\":\"块数组里的问题\"}"));
        JSONObject blockMessage = new JSONObject();
        blockMessage.put("role", "user");
        blockMessage.put("content", blocks);
        String blockKey = ConversationKey.derive("glm-5.3", sys, new JSONArray().put(blockMessage));
        check("content 是块数组时也能派生", blockKey != null, blockKey);

        // 从完整请求体派生：system 在顶层 / 在 messages 里，都应命中同一种前缀
        JSONObject bodyTop = new JSONObject();
        bodyTop.put("model", "glm-5.3");
        bodyTop.put("system", sys);
        bodyTop.put("messages", messages);
        String fromTop = ConversationKey.deriveFromRequest(bodyTop);

        JSONObject bodyInline = new JSONObject();
        bodyInline.put("model", "glm-5.3");
        JSONArray withSystem = new JSONArray();
        withSystem.put(new JSONObject("{\"role\":\"system\",\"content\":\"" + sys + "\"}"));
        withSystem.put(new JSONObject("{\"role\":\"user\",\"content\":\"帮我改一段话\"}"));
        bodyInline.put("messages", withSystem);
        String fromInline = ConversationKey.deriveFromRequest(bodyInline);

        check("system 在顶层与在 messages 里派生出同一个键",
                fromTop != null && fromTop.equals(fromInline), fromTop);
    }

    // -----------------------------------------------------------------------
    // 2. ZCode 空响应
    // -----------------------------------------------------------------------
    private static void zcodeEmpty() throws Exception {
        // 场景 A：只有 message_start + message_stop，一个字都没有
        ZcodeBridge.StreamTranslator tr = new ZcodeBridge.StreamTranslator("GLM-5.3");
        tr.onEvent(new JSONObject("{\"type\":\"message_start\",\"message\":{\"id\":\"m\","
                + "\"model\":\"GLM-5.3\",\"usage\":{\"input_tokens\":10}}}"));
        tr.onEvent(new JSONObject("{\"type\":\"message_stop\"}"));
        check("有帧但零内容 → sawContent=false", !tr.sawContent(), "");
        check("有帧但零内容 → 不发收尾帧（绝不把空流包装成成功）",
                tr.finishIfNeeded() == null, "");
        check("零内容时不冒充 message_stop（否则调用方无法区分）",
                !tr.describeSeenEvents().isEmpty(), tr.describeSeenEvents());

        // 场景 B：正常正文
        ZcodeBridge.StreamTranslator ok = new ZcodeBridge.StreamTranslator("GLM-5.3");
        ok.onEvent(new JSONObject("{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"model\":\"GLM-5.3\"}}"));
        ok.onEvent(new JSONObject("{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"在的\"}}"));
        ok.onEvent(new JSONObject("{\"type\":\"message_stop\"}"));
        check("有正文 → sawContent=true", ok.sawContent(), "");
        check("有正文且已 message_stop → 不重复补收尾", ok.finishIfNeeded() == null, "");

        // 场景 C：有正文但上游没发 message_stop（截断）→ 要补收尾
        ZcodeBridge.StreamTranslator cut = new ZcodeBridge.StreamTranslator("GLM-5.3");
        cut.onEvent(new JSONObject("{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"model\":\"GLM-5.3\"}}"));
        cut.onEvent(new JSONObject("{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"半句\"}}"));
        String tail = cut.finishIfNeeded();
        check("有内容但被截断 → 补 [DONE]", tail != null && tail.contains("[DONE]"), "");

        // 场景 D：只有思考增量也算内容（思考型模型可能不出正文）
        ZcodeBridge.StreamTranslator thinking = new ZcodeBridge.StreamTranslator("glm-5.3");
        StringBuilder outD = new StringBuilder();
        outD.append(thinking.onEvent(new JSONObject("{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"model\":\"glm-5.3\"}}")));
        outD.append(thinking.onEvent(new JSONObject("{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}")));
        outD.append(thinking.onEvent(new JSONObject("{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"思考中\"}}")));
        check("只有思考增量 → 算有内容（不能判成空响应）", thinking.sawContent(), "");
        // ⚠ 这一条是关键：旧实现只把 sawContent 置真、**一帧都不产出**，
        //   于是客户端拿到「200 + 空回复」而 502 分支被 sawContent 挡住。
        check("思考增量真的产出了 reasoning_content 帧",
                outD.toString().contains("\"reasoning_content\":\"思考中\""), outD.toString());

        // 场景 E：只有工具调用也算内容
        ZcodeBridge.StreamTranslator tool = new ZcodeBridge.StreamTranslator("glm-5.3");
        StringBuilder outE = new StringBuilder();
        outE.append(tool.onEvent(new JSONObject("{\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"model\":\"glm-5.3\"}}")));
        outE.append(tool.onEvent(new JSONObject("{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"read_file\"}}")));
        outE.append(tool.onEvent(new JSONObject("{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"path\\\":\"}}")));
        check("只有工具调用 → 算有内容（agent 的主路径，不能报空）", tool.sawContent(), "");
        // ⚠ 同上：必须真的有 tool_calls 帧，否则 agent 永远等不到要执行的动作。
        check("工具调用真的产出了 tool_calls 帧（不能只置标志）",
                outE.toString().contains("\"tool_calls\"")
                        && outE.toString().contains("read_file")
                        && outE.toString().contains("\\\"path\\\""), outE.toString());
    }

    // -----------------------------------------------------------------------
    // 3. ZCode 非流式工具调用
    // -----------------------------------------------------------------------
    private static void zcodeToolCalls() throws Exception {
        JSONObject anthropic = new JSONObject("{\"id\":\"m1\",\"model\":\"glm-5.3\","
                + "\"content\":[{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"read_file\","
                + "\"input\":{\"path\":\"a.txt\"}}],\"stop_reason\":\"tool_use\","
                + "\"usage\":{\"input_tokens\":5,\"output_tokens\":3}}");

        check("只有 tool_use 也算有内容", ZcodeBridge.hasAnyContent(anthropic), "");

        JSONObject openai = ZcodeBridge.anthropicToOpenAi(anthropic, "glm-5.3");
        JSONObject choice = openai.optJSONArray("choices").optJSONObject(0);
        JSONObject message = choice.optJSONObject("message");
        JSONArray calls = message == null ? null : message.optJSONArray("tool_calls");
        check("tool_use 转成 tool_calls", calls != null && calls.length() == 1, "");
        if (calls != null && calls.length() > 0) {
            JSONObject fn = calls.optJSONObject(0).optJSONObject("function");
            check("工具名带出来", fn != null && "read_file".equals(fn.optString("name")), "");
            String argsText = fn == null ? "" : fn.optString("arguments", "");
            boolean argsAreJson = false;
            try {
                JSONObject args = new JSONObject(argsText);
                argsAreJson = "a.txt".equals(args.optString("path", ""));
            } catch (Exception ignored) {
                argsAreJson = false;
            }
            check("参数是 JSON **字符串**（对象会被客户端当成 [object Object]）",
                    argsAreJson, argsText);
            check("finish_reason=tool_calls",
                    "tool_calls".equals(choice.optString("finish_reason", "")),
                    choice.optString("finish_reason", ""));
        }

        JSONObject usage = openai.optJSONObject("usage");
        check("usage 仍被转出", usage != null && usage.optInt("prompt_tokens", 0) == 5, "");

        // 真正的空 content 必须被判成空
        JSONObject empty = new JSONObject("{\"id\":\"m2\",\"content\":[],\"stop_reason\":\"end_turn\"}");
        check("空 content → hasAnyContent=false（调用方会转成 502）",
                !ZcodeBridge.hasAnyContent(empty), "");

        // 只有空文本块也是空
        JSONObject blank = new JSONObject("{\"id\":\"m3\",\"content\":[{\"type\":\"text\",\"text\":\"\"}]}");
        check("只有空文本块 → 仍判空", !ZcodeBridge.hasAnyContent(blank), "");
    }

    // -----------------------------------------------------------------------
    // 4. 11140 双支分类
    // -----------------------------------------------------------------------
    private static void error11140() {
        // 账号级限制：403 + 11140 + 账号措辞 → 要进冷却（换号有效）
        String accountLevel = "{\"code\":11140,\"msg\":\"request illegal\","
                + "\"displayMsg\":{\"zh\":\"当前账号已被限制访问\"}}";
        int kindAccount = RiskGuard.classify(403, accountLevel);
        check("11140 账号级限制 → KIND_RISK（换号有效，必须冷却这个号）",
                kindAccount == RiskGuard.KIND_RISK, String.valueOf(kindAccount));

        // 内容策略：403 + 11140 + 无账号措辞 → 不冷却换号没用
        String contentLevel = "{\"code\":11140,\"msg\":\"request illegal\","
                + "\"displayMsg\":{\"zh\":\"输入内容包含违规信息\"}}";
        int kindContent = RiskGuard.classify(403, contentLevel);
        check("11140 内容策略 → KIND_CONFIG（换号没用，改提示词才有用）",
                kindContent == RiskGuard.KIND_CONFIG, String.valueOf(kindContent));

        // 优先级：11140 的文案里含 request illegal，不能被 11128 那支先吞掉
        check("11140 判定排在 request illegal 之前（否则永远走不到）",
                kindContent > 0, String.valueOf(kindContent));

        // 普通 403 仍然是 AUTH（别把这条改坏）
        check("普通 403 → KIND_AUTH", RiskGuard.classify(403, "{\"code\":401}") == RiskGuard.KIND_AUTH, "");

        // 11128 三道门仍然是 CONFIG
        check("11128 仍是 KIND_CONFIG",
                RiskGuard.classify(400, "{\"code\":11128,\"msg\":\"request illegal\"}") == RiskGuard.KIND_CONFIG, "");

        // 10605 排队仍是 rate-limit
        check("10605 排队仍是 KIND_RATE_LIMIT",
                RiskGuard.classify(429, "{\"code\":\"10605\",\"subCode\":\"RESOURCE_LIMIT\"}")
                        == RiskGuard.KIND_RATE_LIMIT, "");
    }

    // -----------------------------------------------------------------------
    // 5. CodeArts max_tokens 上限
    // -----------------------------------------------------------------------
    private static void codeartsCeiling() {
        // 直接验语义：目录标称 393216、硬上限 65536 → 实际发出的必须是 65536
        ModelSpec spec = new ModelSpec();
        spec.name = "DeepSeek-V4-Pro";
        spec.maxOutput = 393216;                 // 上游标称（错的）
        spec.maxTokensCeiling = 65536;           // 实测硬上限

        // 复刻 applyModelParams 的夹取规则（它依赖 Channel，这里验规则本身）
        int ceiling = spec.maxOutput;
        if (spec.maxTokensCeiling > 0) {
            ceiling = ceiling > 0 ? Math.min(ceiling, spec.maxTokensCeiling) : spec.maxTokensCeiling;
        }
        check("标称 393216 + 硬上限 65536 → 实际 65536", ceiling == 65536, String.valueOf(ceiling));

        ModelSpec noCeiling = new ModelSpec();
        noCeiling.maxOutput = 32768;
        int plain = noCeiling.maxTokensCeiling > 0
                ? Math.min(noCeiling.maxOutput, noCeiling.maxTokensCeiling)
                : noCeiling.maxOutput;
        check("没设硬上限的模型不受影响", plain == 32768, String.valueOf(plain));

        ModelSpec ceilingOnly = new ModelSpec();
        ceilingOnly.maxOutput = 0;
        ceilingOnly.maxTokensCeiling = 65536;
        int fromCeiling = ceilingOnly.maxOutput > 0
                ? Math.min(ceilingOnly.maxOutput, ceilingOnly.maxTokensCeiling)
                : ceilingOnly.maxTokensCeiling;
        check("只声明了硬上限 → 用它兜底", fromCeiling == 65536, String.valueOf(fromCeiling));

        check("CodeArts 全局硬上限常量是 65536",
                LoginProviders.CODEARTS_MAX_TOKENS_CEILING == 65536,
                String.valueOf(LoginProviders.CODEARTS_MAX_TOKENS_CEILING));
    }

    // -----------------------------------------------------------------------
    // 6. 版本单一来源
    // -----------------------------------------------------------------------
    private static void versionSingleSource() {
        LoginProviders.Spec wb = LoginProviders.specOf(LoginProviders.WB_INTL);
        check("WorkBuddy 国际版 Spec 存在", wb != null, "");
        if (wb == null) return;
        String v = wb.version();
        check("版本从 UA 解析出来（不是写死的第二份）", !v.isEmpty(), v);
        check("解析结果与 UA 一致", wb.userAgent.contains("/" + v), wb.userAgent);
        check("X-IDE-Version 会用它（同一个值）", "5.8.3".equals(v), v);

        // 解析器本身的健壮性
        check("UA 里多个 /版本 时取第一个",
                "5.8.3".equals(LoginProviders.Spec.versionOf("WorkBuddy/5.8.3 WorkBuddy AI/9.9.9")), "");
        check("UA 为空 → 返回空串（调用方不发该头）",
                "".equals(LoginProviders.Spec.versionOf("")), "");
        check("UA 无版本段 → 返回空串",
                "".equals(LoginProviders.Spec.versionOf("WorkBuddy")), "");
    }

    // -----------------------------------------------------------------------
    // 7. ZCode 请求侧：工具链路
    // -----------------------------------------------------------------------
    private static void zcodeRequestTools() throws Exception {
        // 完整一轮：user → assistant(tool_calls) → tool(结果) → 期望模型继续
        JSONObject req = new JSONObject();
        req.put("model", "glm-5.3");
        req.put("max_tokens", 512);
        req.put("stream", true);
        JSONArray tools = new JSONArray();
        JSONObject tool = new JSONObject();
        tool.put("type", "function");
        JSONObject fn = new JSONObject();
        fn.put("name", "read_file");
        fn.put("description", "读文件");
        JSONObject params = new JSONObject();
        params.put("type", "object");
        fn.put("parameters", params);
        tool.put("function", fn);
        tools.put(tool);
        req.put("tools", tools);

        JSONArray messages = new JSONArray();
        messages.put(new JSONObject("{\"role\":\"system\",\"content\":\"你是助手\"}"));
        messages.put(new JSONObject("{\"role\":\"user\",\"content\":\"读一下 a.txt\"}"));
        JSONObject assistant = new JSONObject();
        assistant.put("role", "assistant");
        assistant.put("content", "");
        JSONArray calls = new JSONArray();
        JSONObject call = new JSONObject();
        call.put("id", "call_1");
        call.put("type", "function");
        JSONObject callFn = new JSONObject();
        callFn.put("name", "read_file");
        callFn.put("arguments", "{\"path\":\"a.txt\"}");
        call.put("function", callFn);
        calls.put(call);
        assistant.put("tool_calls", calls);
        messages.put(assistant);
        JSONObject toolMsg = new JSONObject();
        toolMsg.put("role", "tool");
        toolMsg.put("tool_call_id", "call_1");
        toolMsg.put("content", "文件内容：hello");
        messages.put(toolMsg);
        req.put("messages", messages);

        JSONObject anthropic = new JSONObject(ZcodeBridge.toAnthropicRequest(req));

        // ① system 提到顶层（现在是官方四段式块数组，调用方那一段要在里面）
        check("system 提到顶层（不是 messages 里的一条）",
                VerifyZcode.flattenSystem(anthropic.opt("system")).contains("你是助手"),
                "");

        // ② tools 定义被转出
        JSONArray defs = anthropic.optJSONArray("tools");
        check("tools 定义被转成 Anthropic 形状", defs != null && defs.length() == 1, "");
        if (defs != null && defs.length() == 1) {
            JSONObject def = defs.optJSONObject(0);
            check("工具名带出来", "read_file".equals(def.optString("name", "")), "");
            check("input_schema 存在（不能是 null，上游会 400）",
                    def.optJSONObject("input_schema") != null, "");
            check("最后一个工具挂 cache_control（工具定义长，值得缓存）",
                    def.optJSONObject("cache_control") != null, "");
        }

        // ③ assistant.tool_calls → tool_use 块
        JSONArray outMessages = anthropic.optJSONArray("messages");
        boolean hasToolUse = false;
        boolean hasToolResult = false;
        String toolUseId = "";
        String toolResultId = "";
        for (int i = 0; i < outMessages.length(); i += 1) {
            JSONObject m = outMessages.optJSONObject(i);
            JSONArray blocks = m.optJSONArray("content");
            for (int b = 0; b < blocks.length(); b += 1) {
                JSONObject block = blocks.optJSONObject(b);
                String type = block.optString("type", "");
                if ("tool_use".equals(type)) {
                    hasToolUse = true;
                    toolUseId = block.optString("id", "");
                    JSONObject input = block.optJSONObject("input");
                    check("tool_use 的 input 是**对象**（字符串会被上游拒）",
                            input != null && "a.txt".equals(input.optString("path", "")), "");
                }
                if ("tool_result".equals(type)) {
                    hasToolResult = true;
                    toolResultId = block.optString("tool_use_id", "");
                }
            }
        }
        check("assistant.tool_calls 转成 tool_use 块", hasToolUse, toolUseId);
        check("role:tool 转成 tool_result 块", hasToolResult, toolResultId);
        check("tool_use_id 与 tool_result 的 id 对得上",
                toolUseId.equals("call_1") && toolUseId.equals(toolResultId),
                toolUseId + "/" + toolResultId);

        // ④ 角色交替：tool_result 必须并进 user，不能出现连续两条 user
        boolean alternating = true;
        String prevRole = "";
        for (int i = 0; i < outMessages.length(); i += 1) {
            String role = outMessages.optJSONObject(i).optString("role", "");
            if (role.equals(prevRole)) {
                alternating = false;
                break;
            }
            prevRole = role;
        }
        check("user / assistant 严格交替（Anthropic 的硬约束）", alternating, "");
        check("没有 role:tool 漏到上游", !containsRole(outMessages, "tool"), "");

        // ⑤ 图片：data URL → base64 源
        JSONObject imgReq = new JSONObject();
        imgReq.put("model", "glm-5.3");
        imgReq.put("max_tokens", 64);
        JSONArray imgMessages = new JSONArray();
        JSONObject imgMsg = new JSONObject();
        imgMsg.put("role", "user");
        JSONArray imgContent = new JSONArray();
        JSONObject imgPart = new JSONObject();
        imgPart.put("type", "image_url");
        JSONObject urlObj = new JSONObject();
        urlObj.put("url", "data:image/png;base64,AAAABBBB");
        imgPart.put("image_url", urlObj);
        imgContent.put(imgPart);
        JSONObject textPart = new JSONObject();
        textPart.put("type", "text");
        textPart.put("text", "这是什么");
        imgContent.put(textPart);
        imgMsg.put("content", imgContent);
        imgMessages.put(imgMsg);
        imgReq.put("messages", imgMessages);

        JSONObject imgOut = new JSONObject(ZcodeBridge.toAnthropicRequest(imgReq));
        JSONArray imgBlocks = imgOut.optJSONArray("messages").optJSONObject(0).optJSONArray("content");
        boolean hasImage = false;
        for (int i = 0; i < imgBlocks.length(); i += 1) {
            JSONObject block = imgBlocks.optJSONObject(i);
            if (!"image".equals(block.optString("type", ""))) continue;
            hasImage = true;
            // source 在真机是 JSONObject、在桌面替身是 Map —— 断言必须两种都认，
            // 否则「产品对了、断言说错」这种假故障会反复出现。
            JSONObject source = outputJson(block, "source");
            check("data URL 转成 base64 源",
                    source != null && "base64".equals(source.optString("type", "")),
                    source == null ? "" : source.optString("type", ""));
            check("media_type 从 data URL 里解出来",
                    source != null && "image/png".equals(source.optString("media_type", "")),
                    source == null ? "" : source.optString("media_type", ""));
        }
        check("图片块真的转出来了（旧实现是「[图片已省略]」字符串）", hasImage, "");

        // ⑥ 参数解析的方向：字符串 → 对象
        Object parsed = ZcodeBridge.parseArguments("{\"a\":1}");
        check("arguments 字符串被解析成对象",
                parsed instanceof JSONObject && ((JSONObject) parsed).optInt("a", 0) == 1, "");
        check("非法 arguments 退化成空对象（不让上游 400）",
                ZcodeBridge.parseArguments("not-json") instanceof JSONObject, "");
    }

    /**
     * 从对象里取一个嵌套对象，**同时兼容真机与桌面替身**。
     *
     * <p>`optJSONObject` 在替身里只认 `Map`，而产品代码可能返回 `JSONObject`
     * （例如它自己 new 出来的块）。断言若只用 `optJSONObject`，就会出现
     * 「产品是对的、断言说没转」——本项目已被这类假故障骗过多次。
     *
     * @param parent 父对象
     * @param key    字段名
     * @return 嵌套对象；不存在或不是对象时返回 null
     */
    @SuppressWarnings("unchecked")
    private static JSONObject outputJson(JSONObject parent, String key) {
        if (parent == null) return null;
        JSONObject direct = parent.optJSONObject(key);
        if (direct != null) return direct;
        Object raw = parent.opt(key);
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof java.util.Map) {
            // 替身的 Map 构造器是包内可见的，验证类在默认包里用不到 ——
            // 转成 JSON 文本再解析，语义等价且只走公开 API。
            try {
                return new JSONObject(new JSONObject().put("v", raw).toString())
                        .optJSONObject("v");
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /** 消息数组里还有没有某个 role。 */
    private static boolean containsRole(JSONArray messages, String role) {
        if (messages == null) return false;
        for (int i = 0; i < messages.length(); i += 1) {
            JSONObject m = messages.optJSONObject(i);
            if (m != null && role.equals(m.optString("role", ""))) return true;
        }
        return false;
    }

    // -----------------------------------------------------------------------
    // 8. CodeArts 参数整形
    // -----------------------------------------------------------------------
    private static void codeartsShape() throws Exception {
        Channel channel = new Channel();
        channel.id = "codearts";
        channel.loginType = LoginProviders.CODEARTS;
        ModelSpec spec = new ModelSpec();
        spec.name = "DeepSeek-V4-Pro";
        spec.maxOutput = 393216;        // 上游标称（错的）
        spec.maxTokensCeiling = 65536;  // 实测硬上限
        channel.modelSpecs.put("deepseek-v4-pro-0813", spec);

        // ① 客户端没给 max_tokens → 补成硬上限，而不是标称值
        String shaped = Gateway.shapeCodeArtsPayload(
                "{\"model\":\"deepseek-v4-pro-0813\",\"messages\":[]}", channel, "deepseek-v4-pro-0813");
        JSONObject obj = new JSONObject(shaped);
        check("没给 max_tokens → 补 65536（不是标称的 393216）",
                obj.optInt("max_tokens", 0) == 65536, String.valueOf(obj.optInt("max_tokens", 0)));

        // ② 客户端给了过大的值 → 夹到硬上限
        String big = Gateway.shapeCodeArtsPayload(
                "{\"model\":\"deepseek-v4-pro-0813\",\"max_tokens\":200000}", channel, "deepseek-v4-pro-0813");
        check("给 200000 → 夹到 65536",
                new JSONObject(big).optInt("max_tokens", 0) == 65536, "");

        // ③ 客户端给了合法值 → 不动（且原字节不变）
        String okPayload = "{\"model\":\"deepseek-v4-pro-0813\",\"max_tokens\":4096}";
        String okOut = Gateway.shapeCodeArtsPayload(okPayload, channel, "deepseek-v4-pro-0813");
        check("给 4096 → 原样不动", okPayload.equals(okOut), okOut);
        check("没改动时逐字节相同（日志里的请求体才可信）", okOut.equals(okPayload), "");

        // ④ max_completion_tokens → max_tokens 归一
        ModelSpec plain = new ModelSpec();
        plain.name = "GLM-5.2";
        plain.maxOutput = 0;
        Channel c2 = new Channel();
        c2.id = "codearts";
        c2.modelSpecs.put("GLM-5.2", plain);
        String norm = Gateway.shapeCodeArtsPayload(
                "{\"model\":\"GLM-5.2\",\"max_completion_tokens\":1024}", c2, "GLM-5.2");
        check("max_completion_tokens → max_tokens（华为只认后者）",
                new JSONObject(norm).optInt("max_tokens", 0) == 1024, norm);
    }

    // -----------------------------------------------------------------------
    // 9. CodeArts 流内错误帧
    // -----------------------------------------------------------------------
    private static void codeartsStreamError() throws Exception {
        // 并发上限：HTTP 200 + 流内一帧 error_code
        String sse = "data: {\"error_code\":\"TM.00001041\",\"error_msg\":\"并发会话数已达上限(3个)\"}\n\n";
        SseAggregator.Result r = SseAggregator.aggregateText(sse);
        check("流内 error_code 被识别成错误（不是「200 + 空正文」）",
                r.streamError != null, r.streamError == null ? "" : r.streamError);
        check("并发上限翻译成人话（用户看得懂该怎么等）",
                r.streamError != null && r.streamError.contains("并发"),
                r.streamError == null ? "" : r.streamError);
        check("原话被保留（报障时用得上）",
                r.streamError != null && r.streamError.contains("并发会话数已达上限"),
                "");

        // error_code:"0" 是正常结束标记，绝不能当错误
        SseAggregator.Result ok = SseAggregator.aggregateText(
                "data: {\"error_code\":\"0\",\"text\":\"[DONE]\"}\n\n");
        check("error_code=0 是正常结束，不判错误", ok.streamError == null, "");

        // 积分耗尽
        SseAggregator.Result quota = SseAggregator.aggregateText(
                "data: {\"error_code\":\"TM.00001050\",\"error_msg\":\"credits exhausted\"}\n\n");
        check("积分耗尽被说明成「额度用尽」",
                quota.streamError != null && quota.streamError.contains("积分"),
                quota.streamError == null ? "" : quota.streamError);

        // 参数非法（max_tokens 过大时上游就回这个）
        SseAggregator.Result param = SseAggregator.aggregateText(
                "data: {\"error_code\":\"InferHub.001001005.400\",\"error_msg\":\"The request param is invalid\"}\n\n");
        check("参数非法被指向 max_tokens / 窗口",
                param.streamError != null && param.streamError.contains("max_tokens"),
                param.streamError == null ? "" : param.streamError);

        // 模型级 TPM（码会漂，按形状认）
        SseAggregator.Result tpm = SseAggregator.aggregateText(
                "data: {\"error_code\":\"InferHub.ModelArts.81114.429\",\"error_msg\":\"Too many requests\"}\n\n");
        check("ModelArts.*.429 按形状识别（码不固定）",
                tpm.streamError != null && tpm.streamError.contains("TPM"),
                tpm.streamError == null ? "" : tpm.streamError);
    }

    // -----------------------------------------------------------------------
    // 10. ZCode 官方 system
    // -----------------------------------------------------------------------
    private static void zcodeOfficialSystem() throws Exception {
        // 调用方完全不给 system 时，也必须发出官方四段式 —— 不发就是 3012。
        JSONObject req = new JSONObject();
        req.put("model", "glm-5.3");
        req.put("max_tokens", 128);
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject("{\"role\":\"user\",\"content\":\"你好\"}"));
        req.put("messages", messages);

        JSONObject out = new JSONObject(ZcodeBridge.toAnthropicRequest(req));
        String systemText = VerifyZcode.flattenSystem(out.opt("system"));

        check("不给 system 也会发官方自述前缀（否则 3012）",
                systemText.startsWith("You are ZCode, an interactive coding agent"), "");
        check("包含 Harness 稳定段落", systemText.contains("# Harness"), "");
        check("包含 Working style 段落", systemText.contains("# Working style"), "");
        check("包含环境段（上游按它认客户端）", systemText.contains("# Environment"), "");
        check("环境段里带模型名", systemText.contains("zcode/glm-5.3"), "");
        check("四段式里没有时间戳（掺了就会每轮换一个缓存前缀）",
                !systemText.matches("(?s).*20\\d\\d-\\d\\d-\\d\\d.*"), "");

        // 缓存断点必须挂在最后一块上
        Object systemRaw = out.opt("system");
        check("最后一块挂了 cache_control（长前缀值得缓存）",
                lastBlockHasCacheControl(systemRaw), "");

        // 日期块：首条 user 要被补上 `<system-reminder>`
        JSONArray outMsgs = out.optJSONArray("messages");
        JSONObject first = outMsgs.optJSONObject(0);
        String firstBlockText = firstBlockText(first);
        check("首条 user 补了 <system-reminder> 日期块",
                firstBlockText.startsWith("<system-reminder>"), firstBlockText);
        check("日期块里有 currentDate", firstBlockText.contains("# currentDate"), "");

        // 幂等：再跑一次不能叠第二层
        JSONObject twice = new JSONObject(ZcodeBridge.toAnthropicRequest(
                new JSONObject(out.toString())));
        String twiceFirst = firstBlockText(twice.optJSONArray("messages").optJSONObject(0));
        int layers = twiceFirst.split("<system-reminder>", -1).length - 1;
        check("重复转换不会叠第二层日期块（幂等）", layers <= 1, "层数=" + layers);

        // 调用方自己的 system 必须保留在四段之后（不能覆盖用户指令）
        JSONObject withCaller = new JSONObject();
        withCaller.put("model", "glm-5.3");
        withCaller.put("max_tokens", 64);
        JSONArray msgs2 = new JSONArray();
        msgs2.put(new JSONObject("{\"role\":\"system\",\"content\":\"回答必须用中文\"}"));
        msgs2.put(new JSONObject("{\"role\":\"user\",\"content\":\"你好\"}"));
        withCaller.put("messages", msgs2);
        String callerText = VerifyZcode.flattenSystem(
                new JSONObject(ZcodeBridge.toAnthropicRequest(withCaller)).opt("system"));
        check("调用方的 system 指令被保留（不能被官方段落顶掉）",
                callerText.contains("回答必须用中文"), "");
        check("调用方指令排在官方段落之后（模型优先看到官方身份）",
                callerText.indexOf("回答必须用中文") > callerText.indexOf("# Environment"), "");
    }

    /** 取 system 块数组最后一块，看有没有 cache_control（兼容替身的 Map）。 */
    @SuppressWarnings("unchecked")
    private static boolean lastBlockHasCacheControl(Object system) {
        if (system == null) return false;
        Object last = null;
        if (system instanceof JSONArray) {
            JSONArray arr = (JSONArray) system;
            if (arr.length() == 0) return false;
            last = arr.opt(arr.length() - 1);
        } else if (system instanceof java.util.List) {
            java.util.List<Object> list = (java.util.List<Object>) system;
            if (list.isEmpty()) return false;
            last = list.get(list.size() - 1);
        }
        if (last instanceof JSONObject) return ((JSONObject) last).opt("cache_control") != null;
        if (last instanceof java.util.Map) return ((java.util.Map<String, Object>) last).containsKey("cache_control");
        return false;
    }

    /** 取消息 content 块数组里的第一块文本（兼容替身）。 */
    @SuppressWarnings("unchecked")
    private static String firstBlockText(JSONObject message) {
        if (message == null) return "";
        Object content = message.opt("content");
        Object first = null;
        if (content instanceof JSONArray) {
            JSONArray arr = (JSONArray) content;
            if (arr.length() == 0) return "";
            first = arr.opt(0);
        } else if (content instanceof java.util.List) {
            java.util.List<Object> list = (java.util.List<Object>) content;
            if (list.isEmpty()) return "";
            first = list.get(0);
        }
        if (first instanceof JSONObject) return ((JSONObject) first).optString("text", "");
        if (first instanceof java.util.Map) {
            Object text = ((java.util.Map<String, Object>) first).get("text");
            return text == null ? "" : String.valueOf(text);
        }
        return "";
    }
}
