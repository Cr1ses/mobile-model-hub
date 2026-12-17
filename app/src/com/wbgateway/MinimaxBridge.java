package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * MiniMax Code（稀宇科技）渠道的协议桥接：OpenAI ⇄ Mavis Messages。
 *
 * <h3>为什么需要一整层转换</h3>
 *
 * MiniMax Code 的上游**不是 OpenAI 兼容端点**，而是 Anthropic Messages 风格：
 *
 * <pre>
 * POST https://agent.minimax.cn/mavis/api/v1/llm/v1/messages
 * Authorization: Bearer &lt;OAuth access_token&gt;
 * Accept: text/event-stream
 *
 * → event: content_block_delta / data: {"type":"text_delta","text":"…"}
 * </pre>
 *
 * 与 OpenAI 的 `choices[].delta.content` 完全不是一回事。直接改 URL 透传必失败，
 * 所以和 ZCode 一样做双向翻译。但与 ZCode 有三处**实质差异**，照抄 ZCode 会踩：
 *
 * <ol>
 *   <li><b>响应里带 `type` 字段</b>。ZCode 的 Anthropic 流靠 `event:` 行分发，
 *       MiniMax 两者都给，且 `event:` 可能是空的 —— 只看 `event:` 会漏帧。</li>
 *   <li><b>思考块类型叫 `thinking`</b>，增量是 `thinking_delta` + `thinking` 键
 *       （不是 Anthropic 官方的 `thinking` / `signature` 组合）。</li>
 *   <li><b>工具定义形状是 `{name, description, input_schema}`</b>，工具调用是
 *       `{type:"tool_use", id, name, input}`，参数增量是
 *       `input_json_delta.partial_json` —— 这一组与 Anthropic 一致，可以复用。</li>
 * </ol>
 *
 * <h3>思考（thinking）的三个坑</h3>
 *
 * 上游对「能不能关思考」按模型分成三种，传错会被**硬拒**：
 * <pre>
 * | 模型                          | 形态        | 传 disabled 的结果              |
 * | ----------------------------- | ----------- | ------------------------------- |
 * | MiniMax-M3.1-*                | forced_on   | 400 requires adaptive thinking  |
 * | MiniMax-M3                    | switchable  | 0 思考块（可关）                 |
 * | MiniMax-M4 / DeepSeek-Flash   | forced_on   | 只发 adaptive（不发送 disabled）  |
 * | MiniMax-M2.7*（旧型号）        | forced_on   | **静默忽略**，仍产出思考块        |
 * </pre>
 * 也就是说 M3.1 系必须发 `thinking:{type:"adaptive"}`，发 `disabled` 会直接报错；
 * M4 / DeepSeek-Flash 当前按 forced_on 处理，也只发 adaptive；旧 M2.7 系发 `disabled`
 * 只是被忽略（不报错但也不生效）。它们都不能当「关掉了」。
 *
 * <h3>凭据</h3>
 *
 * OAuth 设备码换取（`account.minimax.cn/oauth2/device/code`），得到
 * `access_token` / `refresh_token` / `expires_in`。聊天只需要
 * `Authorization: Bearer &lt;access_token&gt;`，不需要额外的设备头 ——
 * 这一点与 ZCode 不同（那边要靠 `X-Device-Mid` 等一堆头）。
 */
public final class MinimaxBridge {

    private MinimaxBridge() {}

    // ------------------------------------------------------------------
    // 端点与常量
    // ------------------------------------------------------------------

    /** 账号与 OAuth 域（设备码、换令牌、续期都在这）。 */
    public static final String ACCOUNT_BASE = "https://account.minimax.cn";
    /** 业务域（模型目录、推理、签到、额度）。 */
    public static final String CHAT_BASE = "https://agent.minimax.cn";

    /** 模型目录（`GET {CHAT_BASE}/mavis/api/v1/models?region=cn&buildEnv=prod`）。 */
    public static final String MODELS_PATH = "/mavis/api/v1/models";
    /** 推理端点（Anthropic Messages 形态）。 */
    public static final String INFER_PATH = "/mavis/api/v1/llm/v1/messages";
    /** 签到状态 / 领取。 */
    public static final String SIGNIN_STATUS_PATH = "/minimax-cloud/api/v1/signin/status";
    public static final String SIGNIN_CLAIM_PATH  = "/minimax-cloud/api/v1/signin/claim";
    /** 积分明细。 */
    public static final String CREDIT_PATH = "/minimax-cloud/api/v1/credit/details";

    /** OAuth 设备码申请。 */
    public static final String DEVICE_CODE_PATH = "/oauth2/device/code";
    /** OAuth 换令牌 / 续期。 */
    public static final String TOKEN_PATH = "/oauth2/token";

    /** OAuth 客户端标识（官方 MiniMax Code 客户端的公开值）。 */
    public static final String CLIENT_ID = "mcode-public";
    /** 申请的权限范围。 */
    public static final String SCOPE = "agent.default";
    /** 令牌受众。 */
    public static final String AUDIENCE = "agent-backend";
    /** 区域与构建环境（目录接口的必填查询参数）。 */
    public static final String REGION = "cn";
    public static final String BUILD_ENV = "prod";

    /**
     * 官方客户端 UA。
     *
     * <p>上游对 UA 没有 ZCode 那么严，但发 `Java/…` 仍然是最明显的
     * 「不是官方客户端」特征。这里跟随参考实现的取值。
     */
    public static final String USER_AGENT = "Go-http-client/2.0";

    /** 单张图片内联上限（超过时上游直接拒，不截断）。 */
    public static final long MAX_INLINE_IMAGE_BYTES = 10L * 1024L * 1024L;

    // ------------------------------------------------------------------
    // 模型表
    // ------------------------------------------------------------------

    /**
     * 内置模型兜底表（拉不到 `/mavis/api/v1/models` 时用它）。
     *
     * <p>2026-12-16 按 MiniMax Code 当前目录同步：只保留四个模型
     *（`MiniMax-M3` / `MiniMax-M3.1-Flash` / `MiniMax-M4` / `DeepSeek-Flash`）。
     * 旧的 `MiniMax-M2.7*` 与 `MiniMax-M3.1-Flash-Preview` 已不在内置清单内。
     *
     * <p>规格取自官方客户端目录：`context_window_options` 有值时取最大值
     *（四个都是 1M），输出 128K，均支持图片；M3 为 switchable，
     * M3.1-Flash / M4 / DeepSeek-Flash 为 forced_on。
     */
    public static java.util.Map<String, ModelSpec> builtinSpecs() {
        java.util.Map<String, ModelSpec> m = new java.util.LinkedHashMap<String, ModelSpec>();
        addSpec(m, "MiniMax-M3", "M3",
                1000000, 128000, true, "", "", false);
        addSpec(m, "MiniMax-M3.1-Flash", "M3.1-Flash",
                1000000, 128000, true, "default/low/medium/high/xhigh/max", "default", false);
        addSpec(m, "MiniMax-M4", "M4",
                1000000, 128000, true, "low/medium/high/xhigh/max/default", "default", false);
        addSpec(m, "DeepSeek-Flash", "DeepSeek-Flash-1214",
                1000000, 128000, true, "low/medium/high/xhigh/max/default", "default", false);
        return m;
    }

    private static void addSpec(java.util.Map<String, ModelSpec> m, String id, String name,
                                int contextWindow, int maxOutput, boolean images,
                                String efforts, String defaultEffort, boolean free) {
        ModelSpec s = new ModelSpec();
        s.name = name;
        s.contextWindow = contextWindow;
        s.maxOutput = maxOutput;
        s.supportsImages = images;
        if (efforts != null && !efforts.isEmpty()) {
            for (String one : efforts.split("/")) {
                String e = one.trim();
                if (!e.isEmpty() && !s.efforts.contains(e)) s.efforts.add(e);
            }
        }
        s.defaultEffort = defaultEffort == null ? "" : defaultEffort;
        s.free = free;
        m.put(id, s);
    }

    /**
     * 内置模型 id 清单（保序，用于界面与「刷新模型」兜底）。
     */
    public static List<String> builtinModels() {
        return new java.util.ArrayList<String>(builtinSpecs().keySet());
    }

    /**
     * 该模型的思考形态。
     *
     * @return `forced_on` / `switchable` / 空串（未知）
     */
    public static String thinkingModeOf(String model) {
        if (model == null) return "";
        // M3.1 系：必须 adaptive，传 disabled 会被 400 硬拒
        if (model.startsWith("MiniMax-M3.1")) return "forced_on";
        // M3：可开关（不传 / disabled → 0 思考块；adaptive → 有思考块）
        if ("MiniMax-M3".equals(model)) return "switchable";
        // 当前清单里的 M4 / DeepSeek-Flash 也是 forced_on
        if ("MiniMax-M4".equals(model) || "DeepSeek-Flash".equals(model)) return "forced_on";
        // 旧型号 M2.7 系：forced_on，传 disabled 是**静默忽略**（兼容保留）
        if (model.startsWith("MiniMax-M2.7")) return "forced_on";
        return "";
    }

    // ------------------------------------------------------------------
    // 请求：OpenAI → Mavis Messages
    // ------------------------------------------------------------------

    /**
     * 把 OpenAI chat 请求体翻译成 Mavis Messages 请求体。
     *
     * <h3>输出形状</h3>
     * <pre>
     * {
     *   "model": "MiniMax-M3",
     *   "stream": true,
     *   "max_tokens": 8192,
     *   "system": "…",                       // 顶层 system 字段，不是 system 角色消息
     *   "messages": [{role, content:[{type:"text",text}, {type:"image",source:{…}}]}],
     *   "tools":  [{name, description, input_schema}],
     *   "thinking": {"type":"adaptive"|"disabled"},
     *   "output_config": {"effort":"high"},
     *   "temperature": 0.7, "stop_sequences": ["…"]
     * }
     * </pre>
     *
     * <h3>三个必须做对的地方</h3>
     * <ol>
     *   <li><b>system 提到顶层</b>，并从 messages 里剔除 —— 留在数组里会被
     *       当成普通用户消息，弱化指令。</li>
     *   <li><b>content 恒为数组</b>（`[{type:"text",text}]`）。传字符串在某些
     *       分支会被拒；数组形式两边都接受。</li>
     *   <li><b>工具历史必须成对</b>：`tool_calls` → `tool_use` 块（在 assistant
     *       消息里），`role:"tool"` → `tool_result` 块（在 **user** 消息里）。
     *       上游要求 `tool_use_id` 能对上，缺一条就整轮 400。</li>
     * </ol>
     *
     * @param openai 客户端发来的 OpenAI 请求体
     * @param spec   该模型规格（用于思考形态与 max_tokens 夹取）；可传 null
     * @return 可直接发给上游的 JSON 字符串
     */
    public static String toMavisRequest(JSONObject openai, ModelSpec spec) throws Exception {
        String model = openai.optString("model", "");
        JSONObject out = new JSONObject();
        out.put("model", model);
        // 上游这条端点只做流式；非流式在网关侧聚合。
        out.put("stream", true);

        // ---- system：提到顶层，并从 messages 里剔除 ----
        StringBuilder system = new StringBuilder();
        JSONArray msgs = openai.optJSONArray("messages");
        JSONArray kept = new JSONArray();
        if (msgs != null) {
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "user");
                if ("system".equals(role) || "developer".equals(role)) {
                    String text = flattenText(m.opt("content"));
                    if (!text.isEmpty()) {
                        if (system.length() > 0) system.append("\n\n");
                        system.append(text);
                    }
                    continue;
                }
                kept.put(m);
            }
        }
        if (system.length() > 0) out.put("system", system.toString());

        // ---- messages ----
        out.put("messages", convertMessages(kept));

        // ---- 参数 ----
        Integer maxTokens = pickMaxTokens(openai, spec);
        if (maxTokens != null) out.put("max_tokens", maxTokens);
        if (openai.has("temperature")) {
            double t = openai.optDouble("temperature", Double.NaN);
            if (!Double.isNaN(t)) out.put("temperature", t);
        }
        if (openai.has("top_p")) {
            double p = openai.optDouble("top_p", Double.NaN);
            if (!Double.isNaN(p)) out.put("top_p", p);
        }
        JSONArray stop = stopSequencesOf(openai);
        if (stop.length() > 0) out.put("stop_sequences", stop);

        // ---- 工具定义 ----
        JSONArray tools = convertTools(openai.optJSONArray("tools"));
        if (tools.length() > 0) out.put("tools", tools);

        // ---- 思考形态：按模型分三种，传错会被硬拒 ----
        applyThinking(out, model, openai, spec);

        return out.toString();
    }

    /**
     * 按模型形态决定 `thinking` / `output_config`。
     *
     * <p>这块是本渠道**最容易踩**的地方，三条规则各不相同，见类注释的表。
     */
    static void applyThinking(JSONObject out, String model, JSONObject openai, ModelSpec spec) throws Exception {
        String mode = thinkingModeOf(model);
        String effort = requestedEffort(openai, spec);

        // forced_on 的当前型号统一发 adaptive，绝不发送 disabled（M3.1 实测会 400；
        // M4 / DeepSeek-Flash 也按 forced_on 声明处理）
        boolean mustAdaptive = "forced_on".equals(mode) && model != null
                && (model.startsWith("MiniMax-M3.1") || model.startsWith("MiniMax-M4")
                || model.startsWith("DeepSeek-Flash"));
        if (mustAdaptive) {
            JSONObject thinking = new JSONObject();
            thinking.put("type", "adaptive");
            out.put("thinking", thinking);
            if (!effort.isEmpty()) {
                JSONObject oc = new JSONObject();
                oc.put("effort", effort);
                out.put("output_config", oc);
            }
            return;
        }

        if ("switchable".equals(mode)) {
            // 客户端显式要求关思考时才发 disabled；否则让它自己决定（更聪明）
            String req = openai.optString("reasoning_effort", "");
            JSONObject thinking = new JSONObject();
            if ("none".equalsIgnoreCase(req) || "off".equalsIgnoreCase(req)) {
                thinking.put("type", "disabled");
            } else {
                thinking.put("type", "adaptive");
            }
            out.put("thinking", thinking);
            if (!effort.isEmpty() && !"none".equalsIgnoreCase(req)) {
                JSONObject oc = new JSONObject();
                oc.put("effort", effort);
                out.put("output_config", oc);
            }
            return;
        }

        if ("forced_on".equals(mode)) {
            // M2.7 系：发 disabled 会被静默忽略，所以**不发** thinking 字段，
            // 避免「以为关掉了、其实还在思考」的错觉留在请求里。
            if (!effort.isEmpty()) {
                JSONObject oc = new JSONObject();
                oc.put("effort", effort);
                out.put("output_config", oc);
            }
            return;
        }
        // 未知模型：不猜，什么都不加（上游按自己的默认来）
    }

    /** 从 OpenAI 请求里取要用的思考档位；客户端没给就用规格默认值。 */
    static String requestedEffort(JSONObject openai, ModelSpec spec) {
        String req = openai.optString("reasoning_effort", "").trim();
        if (!req.isEmpty() && !"none".equalsIgnoreCase(req) && !"off".equalsIgnoreCase(req)) return req;
        if (spec != null && spec.defaultEffort != null && !spec.defaultEffort.isEmpty()) {
            String d = spec.defaultEffort;
            if (!"default".equalsIgnoreCase(d) && !"none".equalsIgnoreCase(d)) return d;
        }
        return "";
    }

    /** max_tokens：客户端给的优先（并夹到模型输出上限内）。 */
    static Integer pickMaxTokens(JSONObject openai, ModelSpec spec) {
        int req = openai.optInt("max_tokens", 0);
        if (req <= 0) req = openai.optInt("max_completion_tokens", 0);
        int cap = spec != null ? spec.maxOutput : 0;
        if (req > 0) {
            if (cap > 0 && req > cap) return cap;
            return req;
        }
        if (cap > 0) return cap;
        return null;
    }

    /** `stop` 在 OpenAI 里可以是字符串或数组，统一成数组。 */
    static JSONArray stopSequencesOf(JSONObject openai) {
        JSONArray arr = new JSONArray();
        Object raw = openai.opt("stop");
        if (raw == null) return arr;
        if (raw instanceof String) {
            String s = (String) raw;
            if (!s.isEmpty()) arr.put(s);
            return arr;
        }
        if (raw instanceof JSONArray) {
            JSONArray src = (JSONArray) raw;
            for (int i = 0; i < src.length(); i++) {
                String s = src.optString(i, "");
                if (!s.isEmpty()) arr.put(s);
            }
            return arr;
        }
        // ⚠ 还要认**裸 List**：`JSONObject.opt` 在不同实现里返回的形状不同
        //   （Android 的 org.json 给 JSONArray，部分实现/替身直接给 List）。
        //   只判 JSONArray 会让 `stop` 在那些实现上被静默丢掉 —— 表现为
        //   「用户设了停止词，模型还是说个不停」。
        if (raw instanceof java.util.List) {
            for (Object one : (java.util.List<?>) raw) {
                if (one == null) continue;
                String s = String.valueOf(one);
                if (!s.isEmpty() && !"null".equals(s)) arr.put(s);
            }
        }
        return arr;
    }

    /**
     * OpenAI `tools` → Mavis `tools`。
     *
     * <p>形状：`{type:"function", function:{name,description,parameters}}`
     * → `{name, description, input_schema}`。
     *
     * <p>⚠ `parameters` 缺失时必须补 `{"type":"object","properties":{}}`：
     * 上游对 `input_schema: null` 直接 400。
     */
    static JSONArray convertTools(JSONArray src) {
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length(); i++) {
            JSONObject t = src.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            String name = "";
            String desc = "";
            JSONObject params = null;
            if (fn != null) {
                name = fn.optString("name", "");
                desc = fn.optString("description", "");
                params = fn.optJSONObject("parameters");
            } else {
                // 已经是扁平形态（name 在顶层）的也接受
                name = t.optString("name", "");
                desc = t.optString("description", "");
                params = t.optJSONObject("input_schema");
            }
            if (name.isEmpty()) continue;
            JSONObject one = new JSONObject();
            try {
                one.put("name", name);
                if (!desc.isEmpty()) one.put("description", desc);
                one.put("input_schema", params != null ? params : blankSchema());
            } catch (Exception ignore) {
            }
            out.put(one);
        }
        return out;
    }

    static JSONObject blankSchema() {
        JSONObject s = new JSONObject();
        try {
            s.put("type", "object");
            s.put("properties", new JSONObject());
        } catch (Exception ignore) {
        }
        return s;
    }

    /**
     * OpenAI messages → Mavis messages。
     *
     * <h3>tool 配对规则</h3>
     *
     * `assistant.tool_calls[]` 与随后的 `role:"tool"` 消息必须成对出现：
     * <ul>
     *   <li>`tool_calls` → assistant 消息里的 `tool_use` 块；</li>
     *   <li>`role:"tool"` → **user** 消息里的 `tool_result` 块（上游不认 tool 角色）；</li>
     *   <li>`tool_call_id` 必须与前面的 `tool_use.id` 一致，否则整轮 400。</li>
     * </ul>
     * 所以这里把连续的 tool 消息合并进同一条 user 消息，并保持 id 原样。
     */
    static JSONArray convertMessages(JSONArray src) {
        JSONArray out = new JSONArray();
        java.util.List<JSONObject> pendingResults = new java.util.ArrayList<JSONObject>();

        for (int i = 0; i < src.length(); i++) {
            JSONObject m = src.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "user");

            // tool 结果先攒着：它们要合并成一条 user 消息
            if ("tool".equals(role)) {
                JSONObject block = new JSONObject();
                try {
                    block.put("type", "tool_result");
                    block.put("tool_use_id", m.optString("tool_call_id", ""));
                    block.put("content", flattenText(m.opt("content")));
                    if (m.optBoolean("is_error", false)) block.put("is_error", true);
                } catch (Exception ignore) {
                }
                pendingResults.add(block);
                continue;
            }

            // 遇到非 tool 消息：先把攒下的结果落成一条 user 消息
            if (!pendingResults.isEmpty()) {
                out.put(resultsMessage(pendingResults));
                pendingResults = new java.util.ArrayList<JSONObject>();
            }

            boolean assistant = "assistant".equals(role);
            JSONArray content = convertContent(m.opt("content"), assistant);

            // assistant 的 tool_calls → tool_use 块
            JSONArray calls = m.optJSONArray("tool_calls");
            if (assistant && calls != null && calls.length() > 0) {
                for (int j = 0; j < calls.length(); j++) {
                    JSONObject c = calls.optJSONObject(j);
                    if (c == null) continue;
                    JSONObject fn = c.optJSONObject("function");
                    String name = fn == null ? "" : fn.optString("name", "");
                    if (name.isEmpty()) continue;
                    JSONObject block = new JSONObject();
                    try {
                        block.put("type", "tool_use");
                        block.put("id", c.optString("id", ""));
                        block.put("name", name);
                        // ⚠ input 必须是**对象**；arguments 是 JSON 字符串时先解析
                        block.put("input", parseArguments(fn == null ? null : fn.opt("arguments")));
                    } catch (Exception ignore) {
                    }
                    content.put(block);
                }
            }

            // 纯工具调用的 assistant 消息允许 content 为空数组（上游接受），
            // 但空内容的普通消息要丢掉 —— 发空数组会触发 400。
            if (content.length() == 0) continue;

            JSONObject o = new JSONObject();
            try {
                o.put("role", assistant ? "assistant" : "user");
                o.put("content", content);
            } catch (Exception ignore) {
            }
            out.put(o);
        }

        if (!pendingResults.isEmpty()) out.put(resultsMessage(pendingResults));
        return out;
    }

    static JSONObject resultsMessage(java.util.List<JSONObject> results) {
        JSONArray content = new JSONArray();
        for (JSONObject one : results) content.put(one);
        JSONObject o = new JSONObject();
        try {
            o.put("role", "user");
            o.put("content", content);
        } catch (Exception ignore) {
        }
        return o;
    }

    /**
     * OpenAI 的 content（字符串 / 数组）→ Mavis 的 content 块数组。
     *
     * @param assistant assistant 消息里不允许带图片块（上游会拒），这里只留文本
     */
    static JSONArray convertContent(Object raw, boolean assistant) {
        JSONArray out = new JSONArray();
        if (raw == null) return out;
        if (raw instanceof String) {
            String s = (String) raw;
            if (!s.isEmpty()) out.put(textBlock(s));
            return out;
        }
        if (!(raw instanceof JSONArray)) {
            String s = String.valueOf(raw);
            if (!s.isEmpty() && !"null".equals(s)) out.put(textBlock(s));
            return out;
        }
        JSONArray parts = (JSONArray) raw;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null) {
                String s = parts.optString(i, "");
                if (!s.isEmpty()) out.put(textBlock(s));
                continue;
            }
            String type = part.optString("type", "");
            if ("text".equals(type) || "input_text".equals(type)) {
                String text = part.optString("text", "");
                if (!text.isEmpty()) out.put(textBlock(text));
                continue;
            }
            if ("image_url".equals(type) || "image".equals(type)) {
                if (assistant) continue;          // assistant 消息里不能有图片
                JSONObject block = imageBlock(part);
                if (block != null) out.put(block);
                continue;
            }
            // 未知类型：尽量把 text 字段捞出来，不整块丢弃
            String text = part.optString("text", "");
            if (!text.isEmpty()) out.put(textBlock(text));
        }
        return out;
    }

    static JSONObject textBlock(String text) {
        JSONObject b = new JSONObject();
        try {
            b.put("type", "text");
            b.put("text", text);
        } catch (Exception ignore) {
        }
        return b;
    }

    /**
     * OpenAI `image_url` → Mavis `{type:"image", source:{…}}`。
     *
     * <p>只支持 data URL（`data:image/png;base64,…`）：上游这条端点不接受
     * 远程 URL，发过去会 400。取不到就返回 null（调用方跳过该块）。
     */
    static JSONObject imageBlock(JSONObject part) {
        Object raw = part.opt("image_url");
        String url = "";
        if (raw instanceof JSONObject) url = ((JSONObject) raw).optString("url", "");
        else if (raw instanceof String) url = (String) raw;
        if (url.isEmpty()) url = part.optString("url", "");
        if (url.isEmpty()) return null;

        int comma = url.indexOf(',');
        if (!url.startsWith("data:") || comma < 0) return null;
        String header = url.substring(5, comma);           // image/png;base64
        String data = url.substring(comma + 1);
        String mediaType = "image/png";
        int semi = header.indexOf(';');
        if (semi > 0) mediaType = header.substring(0, semi);
        if (!header.contains("base64")) return null;
        if (data.isEmpty()) return null;

        JSONObject src = new JSONObject();
        JSONObject block = new JSONObject();
        try {
            src.put("type", "base64");
            src.put("media_type", mediaType);
            src.put("data", data);
            block.put("type", "image");
            block.put("source", src);
        } catch (Exception e) {
            return null;
        }
        return block;
    }

    /** 把字符串 / 数组形态的 content 拍平成纯文本。 */
    public static String flattenText(Object raw) {
        if (raw == null) return "";
        if (raw instanceof String) return (String) raw;
        if (raw instanceof JSONArray) {
            StringBuilder sb = new StringBuilder();
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.length(); i++) {
                Object one = arr.opt(i);
                if (one instanceof JSONObject) {
                    String t = ((JSONObject) one).optString("text", "");
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(t);
                    }
                } else if (one != null) {
                    String t = String.valueOf(one);
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        }
        return String.valueOf(raw);
    }

    /**
     * 把 tool_call 的 `arguments` 解析成对象。
     *
     * <p>OpenAI 的 arguments 是 **JSON 字符串**，Mavis 的 `input` 要**对象**。
     * 解析失败退回空对象 —— 不编造参数，也不丢块。
     */
    static Object parseArguments(Object raw) {
        if (raw == null) return new JSONObject();
        if (raw instanceof JSONObject) return raw;
        if (raw instanceof JSONArray) return raw;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(s);
        } catch (Exception e) {
            try {
                return new JSONArray(s);
            } catch (Exception e2) {
                return new JSONObject();
            }
        }
    }

    // ------------------------------------------------------------------
    // 响应：Mavis → OpenAI
    // ------------------------------------------------------------------

    /**
     * 非流式：Mavis Messages 响应 → OpenAI `chat.completion`。
     *
     * @param mavis 上游返回的 JSON
     * @param model 模型 id（回填到响应里）
     * @return 转换后的 JSON；无内容时返回 null（调用方据此报 502，不能假装成功）
     */
    public static JSONObject toOpenAiCompletion(JSONObject mavis, String model) {
        if (mavis == null) return null;
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        JSONArray toolCalls = new JSONArray();
        JSONArray blocks = mavis.optJSONArray("content");
        boolean sawAny = false;
        if (blocks != null) {
            for (int i = 0; i < blocks.length(); i++) {
                JSONObject b = blocks.optJSONObject(i);
                if (b == null) continue;
                String type = b.optString("type", "");
                if ("text".equals(type)) {
                    String t = b.optString("text", "");
                    if (!t.isEmpty()) { text.append(t); sawAny = true; }
                } else if ("thinking".equals(type) || "reasoning".equals(type)) {
                    String t = b.optString("thinking", b.optString("text", ""));
                    if (!t.isEmpty()) { reasoning.append(t); sawAny = true; }
                } else if ("tool_use".equals(type)) {
                    JSONObject fn = new JSONObject();
                    JSONObject call = new JSONObject();
                    try {
                        fn.put("name", b.optString("name", ""));
                        // OpenAI 的 arguments 是**字符串**，这里要把对象序列化回去
                        fn.put("arguments", b.opt("input") == null
                                ? "{}" : String.valueOf(b.opt("input")));
                        call.put("id", b.optString("id", ""));
                        call.put("type", "function");
                        call.put("function", fn);
                    } catch (Exception ignore) {
                    }
                    toolCalls.put(call);
                    sawAny = true;
                }
            }
        }
        if (!sawAny) return null;

        JSONObject usage = toOpenAiUsage(mavis.optJSONObject("usage"));
        String finish = mapFinishReason(mavis.optString("stop_reason", ""), toolCalls.length() > 0);

        JSONObject message = new JSONObject();
        JSONObject choice = new JSONObject();
        JSONObject out = new JSONObject();
        try {
            message.put("role", "assistant");
            // 只有工具调用时 content 用 null（OpenAI 的既有约定），不是空串
            message.put("content", text.length() > 0 ? text.toString() : JSONObject.NULL);
            if (reasoning.length() > 0) message.put("reasoning_content", reasoning.toString());
            if (toolCalls.length() > 0) message.put("tool_calls", toolCalls);
            choice.put("index", 0);
            choice.put("message", message);
            choice.put("finish_reason", finish);
            out.put("id", "chatcmpl-minimax-" + java.util.UUID.randomUUID().toString().substring(0, 8));
            out.put("object", "chat.completion");
            out.put("created", System.currentTimeMillis() / 1000L);
            out.put("model", model == null || model.isEmpty() ? mavis.optString("model", "") : model);
            out.put("choices", new JSONArray().put(choice));
            if (usage != null) out.put("usage", usage);
        } catch (Exception ignore) {
        }
        return out;
    }

    static JSONObject toOpenAiUsage(JSONObject usage) {
        if (usage == null || usage.length() == 0) return null;
        int in = usage.optInt("input_tokens", usage.optInt("prompt_tokens", 0));
        int outT = usage.optInt("output_tokens", usage.optInt("completion_tokens", 0));
        JSONObject o = new JSONObject();
        JSONObject details = new JSONObject();
        try {
            int cached = usage.optInt("cache_read_input_tokens",
                    usage.optInt("cached_tokens", 0));
            o.put("prompt_tokens", in);
            o.put("completion_tokens", outT);
            o.put("total_tokens", in + outT);
            if (cached > 0) details.put("cached_tokens", cached);
            if (details.length() > 0) {
                JSONObject pd = new JSONObject();
                pd.put("cached_tokens", details.optInt("cached_tokens", 0));
                o.put("prompt_tokens_details", pd);
            }
        } catch (Exception ignore) {
        }
        return o;
    }

    /** Mavis `stop_reason` → OpenAI `finish_reason`。 */
    static String mapFinishReason(String stopReason, boolean hasTools) {
        if (hasTools) return "tool_calls";
        if (stopReason == null) return "stop";
        if ("max_tokens".equals(stopReason)) return "length";
        if ("tool_use".equals(stopReason)) return "tool_calls";
        // end_turn / stop_sequence / 空串 → stop
        return "stop";
    }

    // ------------------------------------------------------------------
    // 流式：Mavis SSE → 标准 OpenAI SSE
    // ------------------------------------------------------------------

    /**
     * 流式翻译器：逐事件把 Mavis 的 Anthropic 风格 SSE 转成 OpenAI chunk。
     *
     * <h3>为什么不用 ZCode 的 StreamTranslator</h3>
     *
     * 两者相似但**帧类型判定不同**：ZCode 只看 `event:` 行，MiniMax 两者都给、
     * 且 `event:` 可能为空。靠 `event:` 分发会在空 `event:` 时漏帧 ——
     * 表现为「有输出但内容少一半」，极难查。所以这里以 **`data.type` 为准**，
     * `event:` 只作兜底。
     *
     * <p>状态是逐连接独立的，每次请求 new 一个。
     */
    public static final class StreamTranslator {
        private final String model;
        private final String id;
        private final long created;
        /** 是否已经发过首帧（role 帧）。 */
        private boolean sentRole = false;
        /** 是否产出过任何可展示内容（正文 / 思考 / 工具调用）。 */
        public boolean sawContent = false;
        /** 当前正在累积的工具调用下标（按上游 index）。 */
        private final java.util.Map<Integer, String> toolIds = new java.util.LinkedHashMap<Integer, String>();
        private final java.util.Map<Integer, String> toolNames = new java.util.LinkedHashMap<Integer, String>();
        private String stopReason = "";
        private JSONObject usage;

        public StreamTranslator(String model) {
            this.model = model == null ? "" : model;
            this.id = "chatcmpl-minimax-" + java.util.UUID.randomUUID().toString().substring(0, 8);
            this.created = System.currentTimeMillis() / 1000L;
        }

        /** 是否已经有可展示内容（调用方用它决定「零帧不能回 200」）。 */
        public boolean hasContent() {
            return sawContent;
        }

        /**
         * 处理一条 SSE 事件。
         *
         * @param eventName `event:` 行的值（可能为空）
         * @param data      `data:` 行的值（已 trim）
         * @return 要写给客户端的内容（可能为空串表示跳过）
         */
        public String onEvent(String eventName, String data) {
            if (data == null) return "";
            String d = data.trim();
            if (d.isEmpty() || "[DONE]".equals(d)) return "";
            JSONObject frame;
            try {
                frame = new JSONObject(d);
            } catch (Exception e) {
                return "";
            }
            // ⚠ 以 data.type 为准；event: 只在 data 里没有 type 时兜底
            String type = frame.optString("type", "");
            if (type.isEmpty()) type = eventName == null ? "" : eventName;

            if ("error".equals(type)) {
                JSONObject err = frame.optJSONObject("error");
                String msg = err == null ? frame.optString("message", "MiniMax 上游返回错误")
                        : err.optString("message", "MiniMax 上游返回错误");
                return errorFrame(msg);
            }
            if ("message_start".equals(type)) {
                JSONObject message = frame.optJSONObject("message");
                if (message != null) usage = mergeUsage(usage, message.optJSONObject("usage"));
                return roleFrame();
            }
            if ("content_block_start".equals(type)) {
                JSONObject block = frame.optJSONObject("content_block");
                if (block == null) return "";
                String kind = block.optString("type", "");
                int index = frame.optInt("index", 0);
                if ("tool_use".equals(kind)) {
                    String tid = block.optString("id", "");
                    String name = block.optString("name", "");
                    toolIds.put(Integer.valueOf(index), tid);
                    toolNames.put(Integer.valueOf(index), name);
                    sawContent = true;
                    return toolCallFrame(index, tid, name, "", true);
                }
                if ("thinking".equals(kind)) {
                    // 思考块开始：先发 role 帧，思考内容由 thinking_delta 给
                    sawContent = true;
                    return roleFrame();
                }
                if ("text".equals(kind)) {
                    String initial = block.optString("text", "");
                    if (!initial.isEmpty()) {
                        sawContent = true;
                        return contentFrame(initial);
                    }
                }
                return "";
            }
            if ("content_block_delta".equals(type)) {
                JSONObject delta = frame.optJSONObject("delta");
                if (delta == null) return "";
                String kind = delta.optString("type", "");
                if ("text_delta".equals(kind)) {
                    String t = delta.optString("text", "");
                    if (t.isEmpty()) return "";
                    sawContent = true;
                    return contentFrame(t);
                }
                if ("thinking_delta".equals(kind)) {
                    String t = delta.optString("thinking", "");
                    if (t.isEmpty()) return "";
                    sawContent = true;
                    return reasoningFrame(t);
                }
                if ("input_json_delta".equals(kind)) {
                    String partial = delta.optString("partial_json", "");
                    int index = frame.optInt("index", 0);
                    if (partial.isEmpty()) return "";
                    sawContent = true;
                    return toolCallFrame(index,
                            toolIds.get(Integer.valueOf(index)),
                            toolNames.get(Integer.valueOf(index)),
                            partial, false);
                }
                return "";
            }
            if ("message_delta".equals(type)) {
                JSONObject delta = frame.optJSONObject("delta");
                if (delta != null) {
                    String sr = delta.optString("stop_reason", "");
                    if (!sr.isEmpty()) stopReason = sr;
                }
                usage = mergeUsage(usage, frame.optJSONObject("usage"));
                return "";
            }
            // message_stop / content_block_stop / ping / 其它：不产出
            return "";
        }

        private JSONObject mergeUsage(JSONObject base, JSONObject add) {
            if (add == null) return base;
            JSONObject o = base == null ? new JSONObject() : base;
            try {
                if (add.has("input_tokens")) o.put("input_tokens",
                        add.optInt("input_tokens", o.optInt("input_tokens", 0)));
                if (add.has("output_tokens")) o.put("output_tokens",
                        add.optInt("output_tokens", o.optInt("output_tokens", 0)));
            } catch (Exception ignore) {
            }
            return o;
        }

        /** 收尾：finish_reason 帧 + usage + `[DONE]`。 */
        public String finish() {
            StringBuilder sb = new StringBuilder();
            String finish = mapFinishReason(stopReason, !toolIds.isEmpty());
            JSONObject choice = new JSONObject();
            JSONObject chunk = new JSONObject();
            try {
                choice.put("index", 0);
                choice.put("delta", new JSONObject());
                choice.put("finish_reason", finish);
                chunk.put("id", id);
                chunk.put("object", "chat.completion.chunk");
                chunk.put("created", created);
                chunk.put("model", model);
                chunk.put("choices", new JSONArray().put(choice));
                JSONObject u = toOpenAiUsage(usage);
                if (u != null) chunk.put("usage", u);
            } catch (Exception ignore) {
            }
            sb.append("data: ").append(chunk.toString()).append("\n\n");
            sb.append("data: [DONE]\n\n");
            return sb.toString();
        }

        private String roleFrame() {
            if (sentRole) return "";
            sentRole = true;
            return frameWithDelta(roleDelta());
        }

        private String contentFrame(String text) {
            StringBuilder sb = new StringBuilder();
            String role = roleFrame();
            if (!role.isEmpty()) sb.append(role);
            // 纯正文增量走直接拼装的快路径（输出与 frameWithDelta 在 Android 上逐字节一致）
            ChunkFrames.appendContentDelta(sb, id, created, model, text == null ? "" : text, null);
            return sb.toString();
        }

        private String reasoningFrame(String text) {
            StringBuilder sb = new StringBuilder();
            String role = roleFrame();
            if (!role.isEmpty()) sb.append(role);
            JSONObject delta = new JSONObject();
            try {
                delta.put("reasoning_content", text);
            } catch (Exception ignore) {
            }
            sb.append(frameWithDelta(delta));
            return sb.toString();
        }

        /**
         * 工具调用增量帧。
         *
         * @param first true 表示首片（带 id / name / 空 arguments）
         */
        private String toolCallFrame(int index, String toolId, String name, String args, boolean first) {
            StringBuilder sb = new StringBuilder();
            String role = roleFrame();
            if (!role.isEmpty()) sb.append(role);
            JSONObject fn = new JSONObject();
            JSONObject call = new JSONObject();
            JSONArray arr = new JSONArray();
            JSONObject delta = new JSONObject();
            JSONObject chunk = new JSONObject();
            try {
                if (first) {
                    call.put("index", index);
                    call.put("id", toolId == null ? "" : toolId);
                    call.put("type", "function");
                    fn.put("name", name == null ? "" : name);
                    fn.put("arguments", args == null ? "" : args);
                } else {
                    call.put("index", index);
                    fn.put("arguments", args == null ? "" : args);
                }
                call.put("function", fn);
                arr.put(call);
                delta.put("tool_calls", arr);
                chunk.put("id", id);
                chunk.put("object", "chat.completion.chunk");
                chunk.put("created", created);
                chunk.put("model", model);
                JSONObject choice = new JSONObject();
                choice.put("index", 0);
                choice.put("delta", delta);
                chunk.put("choices", new JSONArray().put(choice));
            } catch (Exception ignore) {
            }
            sb.append("data: ").append(chunk.toString()).append("\n\n");
            return sb.toString();
        }

        private JSONObject roleDelta() {
            JSONObject delta = new JSONObject();
            try {
                delta.put("role", "assistant");
                delta.put("content", "");
            } catch (Exception ignore) {
            }
            return delta;
        }

        private String frameWithDelta(JSONObject delta) {
            JSONObject chunk = new JSONObject();
            try {
                chunk.put("id", id);
                chunk.put("object", "chat.completion.chunk");
                chunk.put("created", created);
                chunk.put("model", model);
                JSONObject choice = new JSONObject();
                choice.put("index", 0);
                choice.put("delta", delta);
                chunk.put("choices", new JSONArray().put(choice));
            } catch (Exception ignore) {
            }
            return "data: " + chunk.toString() + "\n\n";
        }

        private String errorFrame(String message) {
            JSONObject err = new JSONObject();
            JSONObject body = new JSONObject();
            try {
                err.put("message", message == null ? "MiniMax 上游返回错误" : message);
                err.put("type", "upstream_error");
                body.put("error", err);
            } catch (Exception ignore) {
            }
            // 错误帧之后补 [DONE]：严格等收尾帧的客户端否则会挂到自己的超时
            return "data: " + body.toString() + "\n\ndata: [DONE]\n\n";
        }
    }

    // ------------------------------------------------------------------
    // 错误说明
    // ------------------------------------------------------------------

    /**
     * 把上游错误体翻译成一句**指向下一步动作**的中文。
     *
     * <p>三条判定按「用户该做什么」分，而不是按 HTTP 码分：
     * <ul>
     *   <li>401/403 → 凭据问题（重新登录），但要排除「额度不足」被包在 403 里的情况；</li>
     *   <li>402 / quota → 额度用完（充值或换模型，重登无效）；</li>
     *   <li>其余 → 原样带出，不猜。</li>
     * </ul>
     */
    public static String describeError(int status, String body) {
        String b = body == null ? "" : body;
        String lower = b.toLowerCase(java.util.Locale.US);
        if (lower.contains("insufficient") || lower.contains("quota")
                || lower.contains("balance") || lower.contains("credit")) {
            return "MiniMax 额度不足或积分已用完（http " + status
                    + "）：充值或换一个模型即可，重新登录没有用。原文：" + truncate(b, 300);
        }
        if (status == 401 || status == 403) {
            return "MiniMax 凭据失效或已过期（http " + status + "）—— 请在 App 里重新登录该渠道。原文："
                    + truncate(b, 300);
        }
        if (status == 402) {
            return "MiniMax 要求付费/额度不足（http 402）。原文：" + truncate(b, 300);
        }
        if (status == 429) {
            return "MiniMax 限流（http 429）—— 网关已自动进入冷却，稍后重试。原文：" + truncate(b, 300);
        }
        if (status >= 500) {
            return "MiniMax 服务端异常（http " + status + "）—— 这是上游故障，重试或换模型。原文："
                    + truncate(b, 300);
        }
        return "MiniMax 上游拒绝（http " + status + "）：" + truncate(b, 400);
    }

    /** 该错误是否属于「凭据失效」（决定要不要提示重新登录）。 */
    public static boolean isAuthError(int status, String body) {
        if (status != 401 && status != 403) return false;
        String lower = body == null ? "" : body.toLowerCase(java.util.Locale.US);
        // 额度类错误也常是 403，别让它被说成「凭据失效」
        if (lower.contains("quota") || lower.contains("balance")
                || lower.contains("insufficient") || lower.contains("credit")) return false;
        return true;
    }

    private static String truncate(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    // ------------------------------------------------------------------
    // 凭据解析
    // ------------------------------------------------------------------

    /**
     * 从 JWT 形态的 access_token 里取 `exp`（毫秒）。
     *
     * <p>MiniMax 的 access_token 是 JWT；目录/续期都用它的过期时间。
     * 解析失败返回 0（表示「未知」，调用方不要据此判定已过期）。
     */
    public static long jwtExpiresAt(String token) {
        JSONObject payload = jwtPayload(token);
        if (payload == null) return 0L;
        long exp = payload.optLong("exp", 0L);
        if (exp <= 0) return 0L;
        return exp > 1000000000000L ? exp : exp * 1000L;
    }

    /** 从 JWT 里取 `sub`（账号 id）。 */
    public static String jwtSubject(String token) {
        JSONObject payload = jwtPayload(token);
        return payload == null ? "" : payload.optString("sub", "");
    }

    /** 解析 JWT 的 payload 段（不验签，只读取声明）。 */
    static JSONObject jwtPayload(String token) {
        if (token == null) return null;
        String[] seg = token.split("\\.");
        if (seg.length < 2 || seg[1] == null || seg[1].isEmpty()) return null;
        try {
            byte[] raw = java.util.Base64.getUrlDecoder().decode(padBase64Url(seg[1]));
            return new JSONObject(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static String padBase64Url(String s) {
        int pad = (4 - s.length() % 4) % 4;
        StringBuilder sb = new StringBuilder(s);
        for (int i = 0; i < pad; i++) sb.append('=');
        return sb.toString();
    }
}
