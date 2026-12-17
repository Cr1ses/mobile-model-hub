import com.wbgateway.Channel;
import com.wbgateway.ChannelLogin;
import com.wbgateway.LoginProviders;
import com.wbgateway.MinimaxBridge;
import com.wbgateway.ModelSpec;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * MiniMax Code 渠道的离线验证。
 *
 * <h3>为什么这个渠道值得单独钉</h3>
 *
 * 它的上游是 Anthropic Messages 协议，但**有三处与 ZCode 实质不同**，
 * 照抄 ZCode 的实现会静默出错（不是报错，是内容变少 / 思考丢了 / 工具调不通）：
 *
 * <ol>
 *   <li>帧类型判定：ZCode 只看 `event:`，MiniMax 两者都给且 `event:` 可能为空
 *       → 必须**以 `data.type` 为准**；</li>
 *   <li>思考块类型叫 `thinking`，增量键是 `thinking`（不是 `text`）；</li>
 *   <li>思考形态按模型三分（forced_on / switchable / 静默忽略），传错会被 400。</li>
 * </ol>
 *
 * 所以这里的断言全部锁在「这些差异上」，而不是泛泛地测「能转换」。
 */
public final class VerifyMinimax {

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
        testEndpoints();
        testModels();
        testThinkingMode();
        testRequestShape();
        testTools();
        testMessages();
        testNonStreamResponse();
        testStreamTranslator();
        testErrors();
        testWiring();

        System.out.println();
        System.out.println("=== 结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    // ------------------------------------------------------------------

    static void testEndpoints() {
        System.out.println("=== 1. 端点常量（写错就整条不通）===");
        check("账号域是 account.minimax.cn",
                "https://account.minimax.cn".equals(MinimaxBridge.ACCOUNT_BASE),
                MinimaxBridge.ACCOUNT_BASE);
        check("业务域是 agent.minimax.cn",
                "https://agent.minimax.cn".equals(MinimaxBridge.CHAT_BASE),
                MinimaxBridge.CHAT_BASE);
        check("推理路径是 /mavis/api/v1/llm/v1/messages",
                "/mavis/api/v1/llm/v1/messages".equals(MinimaxBridge.INFER_PATH),
                MinimaxBridge.INFER_PATH);
        check("目录路径是 /mavis/api/v1/models",
                "/mavis/api/v1/models".equals(MinimaxBridge.MODELS_PATH),
                MinimaxBridge.MODELS_PATH);
        check("OAuth 设备码路径", "/oauth2/device/code".equals(MinimaxBridge.DEVICE_CODE_PATH), "");
        check("OAuth 换令牌路径", "/oauth2/token".equals(MinimaxBridge.TOKEN_PATH), "");
        check("client_id 是 mcode-public", "mcode-public".equals(MinimaxBridge.CLIENT_ID),
                MinimaxBridge.CLIENT_ID);
        check("scope 是 agent.default", "agent.default".equals(MinimaxBridge.SCOPE), "");
        check("audience 是 agent-backend", "agent-backend".equals(MinimaxBridge.AUDIENCE), "");

        check("chat 基址与 LoginProviders 一致",
                MinimaxBridge.CHAT_BASE.equals(LoginProviders.chatBaseFor(LoginProviders.MINIMAX)),
                LoginProviders.chatBaseFor(LoginProviders.MINIMAX));
        check("渠道常量是 minimax", "minimax".equals(LoginProviders.MINIMAX), "");
        check("Spec 已注册", LoginProviders.specOf(LoginProviders.MINIMAX) != null, "");
    }

    static void testModels() {
        System.out.println();
        System.out.println("=== 2. 内置模型表（当前 4 个：M3 / M3.1-Flash / M4 / DeepSeek-Flash）===");
        java.util.Map<String, ModelSpec> m = MinimaxBridge.builtinSpecs();
        check("恰好 4 个模型", m.size() == 4, "共 " + m.size());
        for (String id : new String[]{"MiniMax-M3", "MiniMax-M3.1-Flash",
                "MiniMax-M4", "DeepSeek-Flash"}) {
            check("含 " + id, m.containsKey(id), "");
        }
        for (String gone : new String[]{"MiniMax-M3.1-Flash-Preview",
                "MiniMax-M2.7-highspeed", "MiniMax-M2.7"}) {
            check("不再含旧型号 " + gone, !m.containsKey(gone), "");
        }
        check("内置 id 顺序是 M3 / M3.1-Flash / M4 / DeepSeek-Flash",
                MinimaxBridge.builtinModels().equals(java.util.Arrays.asList(
                        "MiniMax-M3", "MiniMax-M3.1-Flash", "MiniMax-M4", "DeepSeek-Flash")),
                MinimaxBridge.builtinModels().toString());
        ModelSpec m3 = m.get("MiniMax-M3");
        check("M3 上下文 1M", m3 != null && m3.contextWindow == 1000000,
                m3 == null ? "" : String.valueOf(m3.contextWindow));
        check("M3 输出上限 128K", m3 != null && m3.maxOutput == 128000,
                m3 == null ? "" : String.valueOf(m3.maxOutput));
        check("M3 支持图片", m3 != null && m3.supportsImages, "");
        check("M3 展示名是 M3", m3 != null && "M3".equals(m3.name), m3 == null ? "" : m3.name);

        ModelSpec m31 = m.get("MiniMax-M3.1-Flash");
        check("M3.1 带推理档位（6 档，含 default）", m31 != null && m31.efforts.size() == 6,
                m31 == null ? "" : m31.efforts.toString());
        check("M3.1 默认档位 default", m31 != null && "default".equals(m31.defaultEffort),
                m31 == null ? "" : m31.defaultEffort);
        check("M3.1 档位列表含 default",
                m31 != null && m31.efforts.contains("default"),
                m31 == null ? "" : m31.efforts.toString());
        check("M3.1 展示名是 M3.1-Flash", m31 != null && "M3.1-Flash".equals(m31.name),
                m31 == null ? "" : m31.name);
        check("M3 无档位（只有开/关两态）", m3 != null && m3.efforts.isEmpty(), "");

        ModelSpec m4 = m.get("MiniMax-M4");
        check("M4 上下文 1M", m4 != null && m4.contextWindow == 1000000,
                m4 == null ? "" : String.valueOf(m4.contextWindow));
        check("M4 输出上限 128K", m4 != null && m4.maxOutput == 128000,
                m4 == null ? "" : String.valueOf(m4.maxOutput));
        check("M4 支持图片", m4 != null && m4.supportsImages, "");
        check("M4 展示名是 M4", m4 != null && "M4".equals(m4.name), m4 == null ? "" : m4.name);
        check("M4 带推理档位（6 档）", m4 != null && m4.efforts.size() == 6,
                m4 == null ? "" : m4.efforts.toString());
        check("M4 默认档位 default", m4 != null && "default".equals(m4.defaultEffort),
                m4 == null ? "" : m4.defaultEffort);

        ModelSpec ds = m.get("DeepSeek-Flash");
        check("DeepSeek-Flash 上下文 1M / 输出 128K",
                ds != null && ds.contextWindow == 1000000 && ds.maxOutput == 128000, "");
        check("DeepSeek-Flash 支持图片", ds != null && ds.supportsImages, "");
        check("DeepSeek-Flash 展示名是 DeepSeek-Flash-1214",
                ds != null && "DeepSeek-Flash-1214".equals(ds.name),
                ds == null ? "" : ds.name);
        check("DeepSeek-Flash 带推理档位（6 档）",
                ds != null && ds.efforts.size() == 6 && ds.efforts.contains("default"),
                ds == null ? "" : ds.efforts.toString());
        check("DeepSeek-Flash 默认档位 default",
                ds != null && "default".equals(ds.defaultEffort),
                ds == null ? "" : ds.defaultEffort);

        check("内置 id 清单与规格表同序",
                MinimaxBridge.builtinModels().equals(new java.util.ArrayList<String>(m.keySet())), "");
        check("defaultModelsFor 用同一份清单",
                LoginProviders.defaultModelsFor(LoginProviders.MINIMAX)
                        .equals(MinimaxBridge.builtinModels()), "");
    }

    static void testThinkingMode() {
        System.out.println();
        System.out.println("=== 3. 思考形态三分（传错会 400 或静默失效）===");
        check("M3.1 系是 forced_on", "forced_on".equals(MinimaxBridge.thinkingModeOf("MiniMax-M3.1-Flash")), "");
        check("M3.1 前缀都算 forced_on", "forced_on".equals(MinimaxBridge.thinkingModeOf("MiniMax-M3.1-Xyz")), "");
        check("M3 是 switchable", "switchable".equals(MinimaxBridge.thinkingModeOf("MiniMax-M3")), "");
        check("M4 是 forced_on", "forced_on".equals(MinimaxBridge.thinkingModeOf("MiniMax-M4")), "");
        check("DeepSeek-Flash 是 forced_on",
                "forced_on".equals(MinimaxBridge.thinkingModeOf("DeepSeek-Flash")), "");
        check("旧 M2.7 仍按兼容逻辑识别为 forced_on",
                "forced_on".equals(MinimaxBridge.thinkingModeOf("MiniMax-M2.7")), "");
        check("未知模型返回空（不猜）", MinimaxBridge.thinkingModeOf("Some-Other").isEmpty(), "");
        check("null 不炸", MinimaxBridge.thinkingModeOf(null).isEmpty(), "");

        // 请求形态：M3.1 必须 adaptive
        try {
            JSONObject req = new JSONObject("{\"model\":\"MiniMax-M3.1-Flash\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                    + "\"reasoning_effort\":\"none\"}");
            JSONObject out = new JSONObject(MinimaxBridge.toMavisRequest(req,
                    MinimaxBridge.builtinSpecs().get("MiniMax-M3.1-Flash")));
            JSONObject thinking = out.optJSONObject("thinking");
            check("M3.1 即使客户端要 none，也发 adaptive（否则 400）",
                    thinking != null && "adaptive".equals(thinking.optString("type", "")),
                    thinking == null ? "无 thinking" : thinking.toString());

            JSONObject req3 = new JSONObject("{\"model\":\"MiniMax-M3\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                    + "\"reasoning_effort\":\"none\"}");
            JSONObject out3 = new JSONObject(MinimaxBridge.toMavisRequest(req3,
                    MinimaxBridge.builtinSpecs().get("MiniMax-M3")));
            JSONObject t3 = out3.optJSONObject("thinking");
            check("M3 可关：客户端要 none 时发 disabled",
                    t3 != null && "disabled".equals(t3.optString("type", "")),
                    t3 == null ? "无 thinking" : t3.toString());

            JSONObject req4 = new JSONObject("{\"model\":\"MiniMax-M4\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                    + "\"reasoning_effort\":\"none\"}");
            JSONObject out4 = new JSONObject(MinimaxBridge.toMavisRequest(req4,
                    MinimaxBridge.builtinSpecs().get("MiniMax-M4")));
            JSONObject t4 = out4.optJSONObject("thinking");
            check("M4 forced_on：即使客户端要 none 也发 adaptive",
                    t4 != null && "adaptive".equals(t4.optString("type", "")),
                    t4 == null ? "无 thinking" : t4.toString());

            JSONObject reqDS = new JSONObject("{\"model\":\"DeepSeek-Flash\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                    + "\"reasoning_effort\":\"none\"}");
            JSONObject outDS = new JSONObject(MinimaxBridge.toMavisRequest(reqDS,
                    MinimaxBridge.builtinSpecs().get("DeepSeek-Flash")));
            JSONObject tDS = outDS.optJSONObject("thinking");
            check("DeepSeek-Flash forced_on：只发 adaptive",
                    tDS != null && "adaptive".equals(tDS.optString("type", "")),
                    tDS == null ? "无 thinking" : tDS.toString());
        } catch (Exception e) {
            check("思考形态转换不抛异常", false, e.toString());
        }
    }

    static void testRequestShape() {
        System.out.println();
        System.out.println("=== 4. 请求体形状（system 提顶层 / content 恒为数组）===");
        try {
            JSONObject req = new JSONObject("{\"model\":\"MiniMax-M3\","
                    + "\"messages\":["
                    + "{\"role\":\"system\",\"content\":\"你是助手\"},"
                    + "{\"role\":\"user\",\"content\":\"你好\"}],"
                    + "\"max_tokens\":4096,\"temperature\":0.5,\"stop\":[\"END\"]}");
            JSONObject out = new JSONObject(MinimaxBridge.toMavisRequest(req,
                    MinimaxBridge.builtinSpecs().get("MiniMax-M3")));

            check("system 提到顶层", "你是助手".equals(out.optString("system", "")),
                    out.optString("system", ""));
            check("stream 恒为 true（上游该端点只做流式）", out.optBoolean("stream", false), "");
            check("model 原样透传", "MiniMax-M3".equals(out.optString("model", "")), "");
            check("max_tokens 透传", out.optInt("max_tokens", 0) == 4096,
                    String.valueOf(out.optInt("max_tokens", 0)));
            check("temperature 透传", Math.abs(out.optDouble("temperature", 0) - 0.5) < 1e-9,
                    String.valueOf(out.optDouble("temperature", 0)));
            check("stop 转成 stop_sequences",
                    out.optJSONArray("stop_sequences") != null
                            && "END".equals(out.optJSONArray("stop_sequences").optString(0, "")),
                    out.optJSONArray("stop_sequences") == null
                            ? "无" : out.optJSONArray("stop_sequences").toString());

            JSONArray msgs = out.optJSONArray("messages");
            check("messages 只剩 1 条（system 被剔除）", msgs != null && msgs.length() == 1,
                    msgs == null ? "无" : String.valueOf(msgs.length()));
            JSONObject only = msgs == null ? null : msgs.optJSONObject(0);
            check("剩下的是 user", only != null && "user".equals(only.optString("role", "")), "");
            JSONArray content = only == null ? null : only.optJSONArray("content");
            check("content 是**数组**不是字符串", content != null,
                    only == null ? "" : only.opt("content").getClass().getSimpleName());
            JSONObject block = content == null ? null : content.optJSONObject(0);
            check("文本块类型是 text", block != null && "text".equals(block.optString("type", "")), "");
            check("文本内容正确", block != null && "你好".equals(block.optString("text", "")),
                    block == null ? "" : block.optString("text", ""));

            // max_tokens 超出模型上限要夹住
            JSONObject big = new JSONObject("{\"model\":\"MiniMax-M4\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                    + "\"max_tokens\":9999999}");
            JSONObject bigOut = new JSONObject(MinimaxBridge.toMavisRequest(big,
                    MinimaxBridge.builtinSpecs().get("MiniMax-M4")));
            check("max_tokens 超上限被夹到 128000",
                    bigOut.optInt("max_tokens", 0) == 128000,
                    String.valueOf(bigOut.optInt("max_tokens", 0)));

            // max_completion_tokens 也要认
            JSONObject alt = new JSONObject("{\"model\":\"DeepSeek-Flash\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                    + "\"max_completion_tokens\":1234}");
            JSONObject altOut = new JSONObject(MinimaxBridge.toMavisRequest(alt,
                    MinimaxBridge.builtinSpecs().get("DeepSeek-Flash")));
            check("max_completion_tokens 也被用作 max_tokens",
                    altOut.optInt("max_tokens", 0) == 1234,
                    String.valueOf(altOut.optInt("max_tokens", 0)));
        } catch (Exception e) {
            check("请求转换不抛异常", false, e.toString());
        }
    }

    static void testTools() {
        System.out.println();
        System.out.println("=== 5. 工具定义（缺 input_schema 会 400）===");
        try {
            JSONObject req = new JSONObject("{\"model\":\"MiniMax-M3\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                    + "\"tools\":[{\"type\":\"function\",\"function\":{"
                    + "\"name\":\"read_file\",\"description\":\"读文件\","
                    + "\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}}},"
                    + "{\"type\":\"function\",\"function\":{\"name\":\"no_params\"}}]}");
            JSONObject out = new JSONObject(MinimaxBridge.toMavisRequest(req,
                    MinimaxBridge.builtinSpecs().get("MiniMax-M3")));
            JSONArray tools = out.optJSONArray("tools");
            check("tools 被转换", tools != null && tools.length() == 2,
                    tools == null ? "无" : String.valueOf(tools.length()));
            JSONObject t0 = tools == null ? null : tools.optJSONObject(0);
            check("工具名在顶层（不是嵌在 function 里）",
                    t0 != null && "read_file".equals(t0.optString("name", "")), "");
            check("参数用 input_schema 而不是 parameters",
                    t0 != null && t0.optJSONObject("input_schema") != null && !t0.has("parameters"), "");
            check("描述透传", t0 != null && "读文件".equals(t0.optString("description", "")), "");
            // 没有 parameters 的必须补空 schema，不能是 null
            JSONObject t1 = tools == null ? null : tools.optJSONObject(1);
            check("缺 parameters 时补空 input_schema（null 会被 400）",
                    t1 != null && t1.optJSONObject("input_schema") != null,
                    t1 == null ? "" : t1.toString());
        } catch (Exception e) {
            check("工具转换不抛异常", false, e.toString());
        }
    }

    static void testMessages() {
        System.out.println();
        System.out.println("=== 6. 工具历史配对（tool_use ↔ tool_result）===");
        try {
            JSONObject req = new JSONObject("{\"model\":\"MiniMax-M3\",\"messages\":["
                    + "{\"role\":\"user\",\"content\":\"读一下 a.txt\"},"
                    + "{\"role\":\"assistant\",\"content\":\"好的\",\"tool_calls\":[{"
                    + "\"id\":\"call_1\",\"type\":\"function\","
                    + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"a.txt\\\"}\"}}]},"
                    + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"文件内容\"},"
                    + "{\"role\":\"user\",\"content\":\"谢谢\"}]}");
            JSONObject out = new JSONObject(MinimaxBridge.toMavisRequest(req,
                    MinimaxBridge.builtinSpecs().get("MiniMax-M3")));
            JSONArray msgs = out.optJSONArray("messages");
            check("4 条输入 → 4 条输出", msgs != null && msgs.length() == 4,
                    msgs == null ? "无" : String.valueOf(msgs.length()));

            JSONObject asst = msgs == null ? null : msgs.optJSONObject(1);
            JSONArray aContent = asst == null ? null : asst.optJSONArray("content");
            boolean hasToolUse = false;
            JSONObject toolUseBlock = null;
            for (int i = 0; aContent != null && i < aContent.length(); i++) {
                JSONObject b = aContent.optJSONObject(i);
                if (b != null && "tool_use".equals(b.optString("type", ""))) {
                    hasToolUse = true;
                    toolUseBlock = b;
                }
            }
            check("assistant 里产出 tool_use 块", hasToolUse, "");
            check("tool_use 的 id 与调用一致",
                    toolUseBlock != null && "call_1".equals(toolUseBlock.optString("id", "")), "");
            check("tool_use 的 name 正确",
                    toolUseBlock != null && "read_file".equals(toolUseBlock.optString("name", "")), "");
            Object input = toolUseBlock == null ? null : toolUseBlock.opt("input");
            // ⚠ 桌面替身把对象存成 Map（Android 上才是 JSONObject），
            //   所以断言「是对象而不是字符串」而不是绑定具体类型。
            check("input 是**对象**（不是 JSON 字符串）",
                    input != null && !(input instanceof String), 
                    input == null ? "缺" : input.getClass().getSimpleName());
            String inputPath = "";
            if (input instanceof JSONObject) inputPath = ((JSONObject) input).optString("path", "");
            else if (input instanceof java.util.Map) {
                Object v = ((java.util.Map<?, ?>) input).get("path");
                inputPath = v == null ? "" : String.valueOf(v);
            }
            check("input 内容正确", "a.txt".equals(inputPath), String.valueOf(input));

            // tool 角色必须变成 **user** 消息里的 tool_result 块
            JSONObject result = msgs == null ? null : msgs.optJSONObject(2);
            check("role:tool 变成 user 消息",
                    result != null && "user".equals(result.optString("role", "")),
                    result == null ? "" : result.optString("role", ""));
            JSONArray rBlocks = result == null ? null : result.optJSONArray("content");
            JSONObject rBlock = rBlocks == null ? null : rBlocks.optJSONObject(0);
            check("块类型是 tool_result",
                    rBlock != null && "tool_result".equals(rBlock.optString("type", "")), "");
            check("tool_use_id 与原 id 对得上",
                    rBlock != null && "call_1".equals(rBlock.optString("tool_use_id", "")), "");
            check("结果文本透传",
                    rBlock != null && "文件内容".equals(rBlock.optString("content", "")), "");
        } catch (Exception e) {
            check("工具历史转换不抛异常", false, e.toString());
        }
    }

    static void testNonStreamResponse() {
        System.out.println();
        System.out.println("=== 7. 非流式响应（Mavis → OpenAI）===");
        try {
            JSONObject mavis = new JSONObject("{\"id\":\"msg_1\",\"type\":\"message\","
                    + "\"role\":\"assistant\",\"model\":\"MiniMax-M3\",\"stop_reason\":\"end_turn\","
                    + "\"content\":[{\"type\":\"thinking\",\"thinking\":\"思考中\"},"
                    + "{\"type\":\"text\",\"text\":\"你好\"}],"
                    + "\"usage\":{\"input_tokens\":10,\"output_tokens\":5}}");
            JSONObject out = MinimaxBridge.toOpenAiCompletion(mavis, "MiniMax-M3");
            check("能转换", out != null, "");
            if (out != null) {
                check("object 是 chat.completion",
                        "chat.completion".equals(out.optString("object", "")), "");
                JSONArray choices = out.optJSONArray("choices");
                check("有一条候选", choices != null && choices.length() == 1, "");
                JSONObject ch = choices == null ? null : choices.optJSONObject(0);
                JSONObject msg = ch == null ? null : ch.optJSONObject("message");
                check("正文正确", msg != null && "你好".equals(msg.optString("content", "")),
                        msg == null ? "" : msg.optString("content", ""));
                check("思考进 reasoning_content",
                        msg != null && "思考中".equals(msg.optString("reasoning_content", "")), "");
                check("finish_reason 是 stop",
                        ch != null && "stop".equals(ch.optString("finish_reason", "")), "");
                JSONObject usage = out.optJSONObject("usage");
                check("usage 转换（10+5=15）",
                        usage != null && usage.optInt("prompt_tokens", 0) == 10
                                && usage.optInt("completion_tokens", 0) == 5
                                && usage.optInt("total_tokens", 0) == 15,
                        usage == null ? "" : usage.toString());
            }

            // 只有工具调用：content 必须为 null，finish_reason 为 tool_calls
            JSONObject toolOnly = new JSONObject("{\"type\":\"message\","
                    + "\"content\":[{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"f\","
                    + "\"input\":{\"a\":1}}],\"stop_reason\":\"tool_use\"}");
            JSONObject toolOut = MinimaxBridge.toOpenAiCompletion(toolOnly, "MiniMax-M3");
            check("纯工具调用也能转换", toolOut != null, "");
            if (toolOut != null) {
                JSONObject ch = toolOut.optJSONArray("choices").optJSONObject(0);
                JSONObject msg = ch.optJSONObject("message");
                // ⚠ 实现用的是 org.json 的两个不同常量：真机是 JSONObject.NULL，
                //   替身把 NULL 归一成 Java null。两者都表示「显式的 null」，
                //   所以这里只锁「不是空串」这一条语义（空串才是真 bug）。
                Object contentVal = msg == null ? null : msg.opt("content");
                check("无正文时 content 不是空串（null 语义）",
                        !"".equals(contentVal),
                        msg == null ? "" : String.valueOf(contentVal));
                check("finish_reason 是 tool_calls",
                        "tool_calls".equals(ch.optString("finish_reason", "")), "");
                JSONArray calls = msg == null ? null : msg.optJSONArray("tool_calls");
                check("产出 tool_calls", calls != null && calls.length() == 1, "");
                JSONObject fn = calls == null ? null
                        : calls.optJSONObject(0).optJSONObject("function");
                check("arguments 是**字符串**（OpenAI 约定）",
                        fn != null && fn.opt("arguments") instanceof String,
                        fn == null ? "" : fn.opt("arguments").getClass().getSimpleName());
            }

            // 空响应必须返回 null，不能造一个「成功但空」
            JSONObject empty = new JSONObject("{\"content\":[]}");
            check("空 content → null（不能假装成功）",
                    MinimaxBridge.toOpenAiCompletion(empty, "m") == null, "");
            check("null 输入 → null", MinimaxBridge.toOpenAiCompletion(null, "m") == null, "");
        } catch (Exception e) {
            check("非流式转换不抛异常", false, e.toString());
        }
    }

    static void testStreamTranslator() {
        System.out.println();
        System.out.println("=== 8. 流式翻译（以 data.type 为准，event 只兜底）===");
        MinimaxBridge.StreamTranslator tr = new MinimaxBridge.StreamTranslator("MiniMax-M3");
        StringBuilder all = new StringBuilder();
        // ⚠ 故意把 event: 行留空 —— ZCode 的实现靠 event: 分发，这里会漏帧
        all.append(tr.onEvent("", "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":7}}}"));
        all.append(tr.onEvent("", "{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"));
        all.append(tr.onEvent("", "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"你\"}}"));
        all.append(tr.onEvent("", "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"好\"}}"));
        all.append(tr.onEvent("", "{\"type\":\"content_block_stop\",\"index\":0}"));
        all.append(tr.onEvent("", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                + "\"usage\":{\"output_tokens\":2}}"));
        all.append(tr.onEvent("", "{\"type\":\"message_stop\"}"));
        all.append(tr.finish());
        String sse = all.toString();

        check("空 event: 也没漏帧（有正文）", sse.contains("\"content\":\"你\""), "");
        check("正文分两帧产出（真流式）",
                sse.contains("\"content\":\"你\"") && sse.contains("\"content\":\"好\""), "");
        check("产出 role 首帧", sse.contains("\"role\":\"assistant\""), "");
        check("finish_reason 是 stop", sse.contains("\"finish_reason\":\"stop\""), "");
        check("结尾有 [DONE]", sse.trim().endsWith("data: [DONE]"), "");
        check("usage 带出来（output_tokens=2）", sse.contains("\"completion_tokens\":2"), "");
        check("sawContent 为真", tr.hasContent(), "");

        // 思考增量：键是 thinking，不是 text
        MinimaxBridge.StreamTranslator tr2 = new MinimaxBridge.StreamTranslator("MiniMax-M3.1-Flash");
        StringBuilder b2 = new StringBuilder();
        b2.append(tr2.onEvent("", "{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}"));
        b2.append(tr2.onEvent("", "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"推理过程\"}}"));
        b2.append(tr2.onEvent("", "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"答案\"}}"));
        String s2 = b2.toString();
        check("thinking_delta 产出 reasoning_content",
                s2.contains("\"reasoning_content\":\"推理过程\""), "");
        check("思考之后正文照常产出", s2.contains("\"content\":\"答案\""), "");

        // 工具调用：首片带 id/name，后续片只带 arguments 增量
        MinimaxBridge.StreamTranslator tr3 = new MinimaxBridge.StreamTranslator("MiniMax-M3");
        StringBuilder b3 = new StringBuilder();
        b3.append(tr3.onEvent("", "{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_9\",\"name\":\"read_file\"}}"));
        b3.append(tr3.onEvent("", "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"path\\\":\"}}"));
        b3.append(tr3.onEvent("", "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"\\\"a.txt\\\"}\"}}"));
        b3.append(tr3.finish());
        String s3 = b3.toString();
        check("工具首片带 id", s3.contains("\"id\":\"call_9\""), "");
        check("工具首片带 name", s3.contains("\"name\":\"read_file\""), "");
        check("参数增量真的产出（不是只置标志）",
                s3.contains("{\\\"path\\\":"), "");
        check("工具调用时 finish_reason 是 tool_calls",
                s3.contains("\"finish_reason\":\"tool_calls\""), "");

        // 流内错误帧
        MinimaxBridge.StreamTranslator tr4 = new MinimaxBridge.StreamTranslator("MiniMax-M3");
        String err = tr4.onEvent("", "{\"type\":\"error\",\"error\":{\"message\":\"额度不足\"}}");
        check("流内 error 帧被识别", err.contains("\"error\"") && err.contains("额度不足"), "");
        check("错误帧后补了 [DONE]", err.contains("[DONE]"), "");

        // 零内容：不能报成功
        MinimaxBridge.StreamTranslator tr5 = new MinimaxBridge.StreamTranslator("MiniMax-M3");
        tr5.onEvent("", "{\"type\":\"message_start\",\"message\":{}}");
        tr5.onEvent("", "{\"type\":\"message_stop\"}");
        check("只有 message_start/stop 时 hasContent 为假", !tr5.hasContent(), "");

        // 垃圾帧不能炸
        MinimaxBridge.StreamTranslator tr6 = new MinimaxBridge.StreamTranslator("m");
        String junk = tr6.onEvent("", "not json at all");
        check("非 JSON 帧被安全跳过", junk.isEmpty(), junk);
        check("[DONE] 帧被跳过", tr6.onEvent("", "[DONE]").isEmpty(), "");
    }

    static void testErrors() {
        System.out.println();
        System.out.println("=== 9. 错误分类（按「用户该做什么」分，不按状态码猜）===");
        check("401 判为凭据问题", MinimaxBridge.isAuthError(401, "unauthorized"), "");
        check("403 无额度信息判为凭据", MinimaxBridge.isAuthError(403, "forbidden"), "");
        check("403 带 quota 不判凭据（额度不是凭据问题）",
                !MinimaxBridge.isAuthError(403, "{\"error\":\"quota exceeded\"}"), "");
        check("403 带 balance 不判凭据", !MinimaxBridge.isAuthError(403, "balance not enough"), "");
        check("429 不判凭据", !MinimaxBridge.isAuthError(429, "too many requests"), "");
        check("500 不判凭据", !MinimaxBridge.isAuthError(500, "server error"), "");

        String quota = MinimaxBridge.describeError(402, "quota");
        check("402 说明是额度问题", quota.contains("额度") || quota.contains("付费"), quota);
        check("额度问题提示「重新登录没有用」", quota.contains("重新登录"), quota);
        String auth = MinimaxBridge.describeError(401, "unauthorized");
        check("401 说明要重新登录", auth.contains("重新登录"), auth);
        String rl = MinimaxBridge.describeError(429, "rate");
        check("429 说明已进入冷却", rl.contains("冷却"), rl);
        String sv = MinimaxBridge.describeError(503, "down");
        check("5xx 说明是上游故障", sv.contains("服务端") || sv.contains("上游"), sv);
    }

    static void testWiring() {
        System.out.println();
        System.out.println("=== 10. 接线（登录 / 刷新 / 网关分支）===");
        check("支持 App 内直接登录", ChannelLogin.supportsDirectLogin(LoginProviders.MINIMAX), "");
        check("登录形态是 device（设备码）",
                "device".equals(ChannelLogin.loginMode(LoginProviders.MINIMAX)),
                ChannelLogin.loginMode(LoginProviders.MINIMAX));
        check("Qoder 形态未被误改",
                "browser".equals(ChannelLogin.loginMode(LoginProviders.QODER)),
                ChannelLogin.loginMode(LoginProviders.QODER));

        // 渠道 → 内置表接线
        Channel c = new Channel();
        c.id = "mm";
        c.kind = Channel.KIND_LOGIN;
        c.loginType = LoginProviders.MINIMAX;
        LoginProviders.applyBuiltinModels(c);
        check("applyBuiltinModels 装上 4 个模型", c.manualModels.size() == 4,
                String.valueOf(c.manualModels.size()));
        check("规格也装上了", c.modelSpecs.size() == 4, String.valueOf(c.modelSpecs.size()));
        check("cachedModels 保持为空（内置表不冒充实时）", c.cachedModels.isEmpty(), "");

        // JWT 解析
        String payload = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"uid-1\",\"exp\":1800000000}".getBytes());
        String jwt = "eyJhbGciOiJub25lIn0." + payload + ".sig";
        check("从 JWT 取 sub", "uid-1".equals(MinimaxBridge.jwtSubject(jwt)),
                MinimaxBridge.jwtSubject(jwt));
        check("从 JWT 取 exp（秒 → 毫秒）",
                MinimaxBridge.jwtExpiresAt(jwt) == 1800000000000L,
                String.valueOf(MinimaxBridge.jwtExpiresAt(jwt)));
        check("非 JWT 返回 0（不瞎猜过期）", MinimaxBridge.jwtExpiresAt("opaque-token") == 0L, "");
        check("空 token 不炸", MinimaxBridge.jwtExpiresAt(null) == 0L, "");

        System.out.println();
        System.out.println("=== 11. 签到 / 积分接线 ===");
        check("支持每日签到", com.wbgateway.Checkin.supported(LoginProviders.MINIMAX), "");
        check("支持积分查询", com.wbgateway.Credits.supported(LoginProviders.MINIMAX), "");
        // 未登录时必须报「尚未登录」，不能假装查到 0
        Channel notLogged = new Channel();
        notLogged.id = "mm2";
        notLogged.kind = Channel.KIND_LOGIN;
        notLogged.loginType = LoginProviders.MINIMAX;
        com.wbgateway.Checkin.Status st = com.wbgateway.Checkin.status(notLogged);
        check("未登录时签到状态如实报错", !st.ok && st.message.contains("登录"), st.message);
        check("端点常量与协议一致",
                "/minimax-cloud/api/v1/signin/status".equals(MinimaxBridge.SIGNIN_STATUS_PATH)
                        && "/minimax-cloud/api/v1/signin/claim".equals(MinimaxBridge.SIGNIN_CLAIM_PATH)
                        && "/minimax-cloud/api/v1/credit/details".equals(MinimaxBridge.CREDIT_PATH), "");
    }
}
