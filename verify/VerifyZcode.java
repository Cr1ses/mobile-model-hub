import com.wbgateway.ZcodeBridge;

import org.json.JSONObject;

/**
 * ZCode 协议转换的离线验证。
 *
 * <p>为什么这个渠道必须单独验：它的上游是 **Anthropic Messages 协议**，
 * 网关对外是 OpenAI 兼容 —— 中间那层转换错一处，症状都是
 * 「能连上但返回空 / 400」，看不出是哪一步。三类错误最容易发生：
 * <ol>
 *   <li>`system` 没提到顶层 → 上游把它当成一条普通消息，语气与约束全丢；</li>
 *   <li>`content` 没包成块数组 → 上游 400；</li>
 *   <li>流式没转换事件类型 → 客户端收到一堆它不认识的 `content_block_delta`，表现为「一直转圈」。</li>
 * </ol>
 */
public class VerifyZcode {

    /**
     * 把 system（可能是字符串、JSONArray 块数组、或替身里的 List）压成纯文本。
     *
     * <p>为什么要这么个工具：ZCode 的 system 已经从字符串换成块数组（为了挂
     * `cache_control`），而桌面验证的 org.json 替身又把嵌套数组存成 `List`。
     * 断言若只认一种表示，就会出现「产品对了、断言说错」的假故障。
     *
     * @param system 上游请求里的 system 字段
     * @return 所有文本块拼起来的文本
     */
    @SuppressWarnings("unchecked")
    static String flattenSystem(Object system) {
        if (system == null) return "";
        if (system instanceof String) return (String) system;
        StringBuilder sb = new StringBuilder();
        if (system instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) system;
            for (int i = 0; i < arr.length(); i += 1) {
                Object item = arr.opt(i);
                appendBlock(sb, item);
            }
            return sb.toString();
        }
        if (system instanceof java.util.List) {
            for (Object item : (java.util.List<Object>) system) appendBlock(sb, item);
            return sb.toString();
        }
        return String.valueOf(system);
    }

    @SuppressWarnings("unchecked")
    private static void appendBlock(StringBuilder sb, Object item) {
        if (item == null) return;
        if (item instanceof JSONObject) {
            String text = ((JSONObject) item).optString("text", "");
            if (!text.isEmpty()) sb.append(text);
            return;
        }
        if (item instanceof java.util.Map) {
            Object text = ((java.util.Map<String, Object>) item).get("text");
            if (text != null) sb.append(String.valueOf(text));
        }
    }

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
        System.out.println("=== 1. 请求：OpenAI → Anthropic ===");
        String openai = "{\"model\":\"GLM-5.3\",\"messages\":["
                + "{\"role\":\"system\",\"content\":\"你是助手\"},"
                + "{\"role\":\"user\",\"content\":\"你好\"},"
                + "{\"role\":\"assistant\",\"content\":\"在\"},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"继续\"}]}],"
                + "\"max_tokens\":1024,\"stream\":true,\"temperature\":0.7}";
        JSONObject anth = new JSONObject(ZcodeBridge.toAnthropicRequest(new JSONObject(openai)));

        // system 现在是**块数组**（官方四段式 + 调用方片段），而不是一个字符串。
        //
        // 为什么必须改成块数组：只有块数组才能挂 `cache_control`，而 ZCode 上游
        // 同时用这几段做「官方客户端」准入判定与前缀缓存键。旧断言按字符串比较，
        // 会在换成块数组后误报 —— 所以这里断言的是「调用方那一段在不在」。
        String systemText = flattenSystem(anth.opt("system"));
        check("system 提到顶层（且包含调用方那一段）", systemText.contains("你是助手"),
                systemText.length() > 160 ? systemText.substring(0, 160) + "…" : systemText);
        check("system 是官方四段式（自述前缀在）",
                systemText.startsWith("You are ZCode, an interactive coding agent"), "");
        org.json.JSONArray msgs = anth.optJSONArray("messages");
        check("messages 里不再有 system 角色", msgs != null && msgs.length() == 3,
                msgs == null ? "null" : String.valueOf(msgs.length()));
        JSONObject first = msgs == null ? null : msgs.optJSONObject(0);
        check("第一条是 user", first != null && "user".equals(first.optString("role", "")),
                first == null ? "" : first.optString("role", ""));
        org.json.JSONArray blocks = first == null ? null : first.optJSONArray("content");
        // 首条 user 现在会**多一个** `<system-reminder>` 日期块在前（官方客户端的
        // 请求形状），所以块数从 1 变成 2：日期块 + 用户原文。断言要按新形状来，
        // 但仍然要确认「用户内容自己那一块」在、且类型正确。
        check("content 是块数组（不是纯字符串）", blocks != null && blocks.length() == 2,
                blocks == null ? "null" : String.valueOf(blocks.length()));
        check("首块是 <system-reminder> 日期块",
                blocks != null && blocks.length() > 0
                        && blocks.optJSONObject(0) != null
                        && blocks.optJSONObject(0).optString("text", "").startsWith("<system-reminder>"),
                blocks == null || blocks.length() == 0 ? ""
                        : String.valueOf(blocks.optJSONObject(0)).substring(0, Math.min(60,
                        String.valueOf(blocks.optJSONObject(0)).length())));
        JSONObject block = blocks == null || blocks.length() < 2 ? null : blocks.optJSONObject(1);
        check("用户那一块类型是 text 且带 text 字段",
                block != null && "text".equals(block.optString("type", ""))
                        && "你好".equals(block.optString("text", "")),
                block == null ? "" : block.toString());
        check("max_tokens 透传", anth.optInt("max_tokens", 0) == 1024, "");
        check("stream 透传", anth.optBoolean("stream", false), "");
        check("temperature 透传", Math.abs(anth.optDouble("temperature", 0) - 0.7) < 1e-9, "");

        // 没给 max_tokens 时必须补默认值（上游必填，缺了直接 400）
        JSONObject noMax = new JSONObject(ZcodeBridge.toAnthropicRequest(new JSONObject(
                "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}")));
        check("缺 max_tokens 时补默认值", noMax.optInt("max_tokens", 0) > 0,
                String.valueOf(noMax.optInt("max_tokens", 0)));

        // 未知角色（tool）要降级成 user，否则上游 400
        JSONObject toolRole = new JSONObject(ZcodeBridge.toAnthropicRequest(new JSONObject(
                "{\"model\":\"m\",\"messages\":[{\"role\":\"tool\",\"content\":\"结果\"}]}")));
        JSONObject tm = toolRole.optJSONArray("messages").optJSONObject(0);
        check("未知角色降级为 user", "user".equals(tm.optString("role", "")), tm.optString("role", ""));

        System.out.println();
        System.out.println("=== 2. 响应：Anthropic → OpenAI（非流式）===");
        String anthResp = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\","
                + "\"model\":\"GLM-5.3\",\"content\":[{\"type\":\"text\",\"text\":\"你好！\"}],"
                + "\"stop_reason\":\"end_turn\","
                + "\"usage\":{\"input_tokens\":12,\"output_tokens\":5}}";
        JSONObject oa = ZcodeBridge.anthropicToOpenAi(new JSONObject(anthResp), "GLM-5.3");
        check("object 是 chat.completion", "chat.completion".equals(oa.optString("object", "")),
                oa.optString("object", ""));
        JSONObject choice = oa.optJSONArray("choices").optJSONObject(0);
        check("正文被拼出来", "你好！".equals(choice.optJSONObject("message").optString("content", "")),
                choice.optJSONObject("message").optString("content", ""));
        check("finish_reason 映射成 stop", "stop".equals(choice.optString("finish_reason", "")),
                choice.optString("finish_reason", ""));
        JSONObject usage = oa.optJSONObject("usage");
        check("usage 字段名转成 OpenAI 口径",
                usage.optInt("prompt_tokens", 0) == 12 && usage.optInt("completion_tokens", 0) == 5
                        && usage.optInt("total_tokens", 0) == 17,
                usage.toString());

        JSONObject len = ZcodeBridge.anthropicToOpenAi(new JSONObject(
                "{\"content\":[{\"type\":\"text\",\"text\":\"x\"}],\"stop_reason\":\"max_tokens\"}"), "m");
        check("max_tokens → length",
                "length".equals(len.optJSONArray("choices").optJSONObject(0).optString("finish_reason", "")), "");

        System.out.println();
        System.out.println("=== 3. 响应：Anthropic SSE → OpenAI SSE（流式）===");
        String sse =
                "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_2\",\"model\":\"GLM-5.3\","
                        + "\"usage\":{\"input_tokens\":10}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,"
                        + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"你\"}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"好\"}}\n\n"
                        + "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},"
                        + "\"usage\":{\"output_tokens\":2}}\n\n"
                        + "event: message_stop\n"
                        + "data: {\"type\":\"message_stop\"}\n\n";
        String converted = ZcodeBridge.anthropicStreamToOpenAi(sse, "GLM-5.3");
        check("出现 chat.completion.chunk", converted.contains("chat.completion.chunk"), "");
        check("正文分两帧传出", converted.contains("\"content\":\"你\"")
                && converted.contains("\"content\":\"好\""), "");
        check("首帧带 role", converted.contains("\"role\":\"assistant\""), "");
        check("有 finish_reason=stop", converted.contains("\"finish_reason\":\"stop\""), "");
        check("以 [DONE] 结尾", converted.trim().endsWith("data: [DONE]"), "");
        check("不再出现 Anthropic 事件类型",
                !converted.contains("content_block_delta") && !converted.contains("message_stop"),
                "");
        check("usage 带出来", converted.contains("\"total_tokens\":12"),
                converted.contains("\"total_tokens\"") ? "有" : "无");
        // 每帧都是合法的 data: 行
        int dataLines = 0;
        for (String line : converted.split("\n")) {
            if (line.startsWith("data: {")) dataLines += 1;
        }
        check("每帧都可被客户端解析", dataLines >= 4, dataLines + " 帧");

        System.out.println();
        System.out.println("=== 4. 错误说明 ===");
        check("401 说成人话",
                ZcodeBridge.describeError(401, "").contains("请重新登录"),
                ZcodeBridge.describeError(401, ""));
        check("空响应体不崩", !ZcodeBridge.describeError(500, null).isEmpty(), "");

        System.out.println();
        System.out.println("=== 结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }
}
