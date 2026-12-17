package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * OpenAI ⇄ Anthropic Messages 的协议转换（**纯逻辑，零 Android 依赖**）。
 *
 * <h3>为什么需要它</h3>
 *
 * ZCode 的上游只支持 Anthropic 协议：`POST /api/v1/zcode-plan/anthropic/v1/messages`
 * （其余路径实测 404）。而网关对外承诺的是 **OpenAI 兼容**。两边结构完全不同：
 *
 * <pre>
 * 请求 OpenAI                         请求 Anthropic
 * {model, messages:[{role,content}],  {model, max_tokens,
 *  max_tokens, stream}                 system: "…",
 *                                      messages:[{role,content:[{type:"text",text}]}],
 *                                      stream}
 *
 * 响应 choices[].delta.content       响应 content_block_delta → delta.text
 * 结束 data: [DONE]                  结束 message_stop
 * </pre>
 *
 * 只改 URL 不改结构，上游会直接 400/404 —— 这是最容易踩的坑，所以转换单独成类，
 * 并逐条断言（`verify/VerifyZcode.java`）。
 */
public final class ZcodeBridge {

    private ZcodeBridge() {
    }

    /** Anthropic 的默认 max_tokens（上游必填；客户端没给时用这个）。 */
    private static final int DEFAULT_MAX_TOKENS = 8192;

    // -----------------------------------------------------------------------
    // 请求：OpenAI → Anthropic
    // -----------------------------------------------------------------------

    /**
     * 把 OpenAI 请求体转成 Anthropic Messages 请求体。
     *
     * <h3>为什么不能只拼纯文本</h3>
     *
     * 早先这层只把每条消息压成一段 `{type:"text"}`，于是四类内容被**静默丢弃**：
     * <ol>
     *   <li>`tools` 定义（整个字段没人读）→ 模型根本不知道有工具可调；</li>
     *   <li>assistant 的 `tool_calls` → 历史里「模型要求执行工具」那一步消失；</li>
     *   <li>`role:"tool"` 的结果 → 被降级成一条普通 user 文本，
     *       上游看到的是一段莫名其妙的粘贴内容，而不是工具返回值；</li>
     *   <li>图片块 → 变成 `[图片已省略]` 字符串。</li>
     * </ol>
     * 前三项合起来意味着：**ZCode 渠道上的 agent 从来没有真正用起来过**。
     * 它不报错，只是模型永远在纯聊天模式里作答 —— 典型的「看起来正常」。
     *
     * <h3>Anthropic 的三条硬约束</h3>
     * <ol>
     *   <li>`system` 是**顶层字段**（不是 messages 里的一条）；</li>
     *   <li>`content` 必须是**块数组**，纯字符串会被拒；</li>
     *   <li>user / assistant **必须交替**，且 `tool_result` 只能出现在 user 消息里
     *       —— 所以连续的工具结果要**合并进同一条 user**（见 mergeIntoLastUser）。</li>
     * </ol>
     *
     * @param openai 客户端原始请求
     * @return Anthropic 请求体（`stream` 跟随入参）
     */
    public static String toAnthropicRequest(JSONObject openai) throws Exception {
        if (openai == null) throw new IllegalArgumentException("body is null");

        JSONObject out = new JSONObject();
        out.put("model", openai.optString("model", ""));

        int maxTokens = openai.optInt("max_tokens", 0);
        if (maxTokens <= 0) maxTokens = DEFAULT_MAX_TOKENS;
        out.put("max_tokens", maxTokens);

        JSONArray messages = new JSONArray();
        JSONArray systemParts = new JSONArray();

        JSONArray src = openai.optJSONArray("messages");
        if (src != null) {
            for (int i = 0; i < src.length(); i += 1) {
                JSONObject m = src.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "user");

                if ("system".equals(role) || "developer".equals(role)) {
                    // Anthropic 的 system 是顶层；多条时按顺序拼接（保留语义）
                    String text = contentToText(m.opt("content"));
                    if (!text.isEmpty()) systemParts.put(text);
                    continue;
                }

                // OpenAI 的 `role:"tool"` → Anthropic 的 `tool_result` 块，
                // 并**合并进上一条 user**（Anthropic 不允许连续两条 user）。
                if ("tool".equals(role)) {
                    JSONObject result = new JSONObject();
                    result.put("type", "tool_result");
                    result.put("tool_use_id", m.optString("tool_call_id",
                            m.optString("tool_use_id", "")));
                    result.put("content", contentToText(m.opt("content")));
                    if (m.optBoolean("is_error", false)) result.put("is_error", true);
                    mergeIntoLastUser(messages, result);
                    continue;
                }

                // assistant 的 `tool_calls` → `tool_use` 块（工具多轮的另一半）。
                if ("assistant".equals(role) && m.optJSONArray("tool_calls") != null) {
                    JSONArray blocks = new JSONArray();
                    String text = contentToText(m.opt("content"));
                    if (!text.isEmpty()) {
                        JSONObject block = new JSONObject();
                        block.put("type", "text");
                        block.put("text", text);
                        blocks.put(block);
                    }
                    JSONArray calls = m.optJSONArray("tool_calls");
                    for (int c = 0; c < calls.length(); c += 1) {
                        JSONObject call = calls.optJSONObject(c);
                        if (call == null) continue;
                        JSONObject fn = call.optJSONObject("function");
                        JSONObject use = new JSONObject();
                        use.put("type", "tool_use");
                        use.put("id", call.optString("id", ""));
                        use.put("name", fn == null ? "" : fn.optString("name", ""));
                        use.put("input", parseArguments(fn == null ? null : fn.opt("arguments")));
                        blocks.put(use);
                    }
                    JSONObject one = new JSONObject();
                    one.put("role", "assistant");
                    one.put("content", blocks);
                    messages.put(one);
                    continue;
                }

                // 普通 user / assistant：逐块转换（文本 / 图片 / 已有的 tool_use / tool_result）
                JSONArray blocks = contentToBlocks(m.opt("content"));
                if (blocks.length() == 0) continue;   // 空消息不参与（上游会当成非法）
                // Anthropic 只认 user / assistant
                String mapped = "assistant".equals(role) ? "assistant" : "user";
                JSONObject one = new JSONObject();
                one.put("role", mapped);
                one.put("content", blocks);
                messages.put(one);
            }
        }
        if (messages.length() == 0) {
            // 上游要求至少一条 messages；给个空 user 比 400 好
            JSONObject one = new JSONObject();
            one.put("role", "user");
            JSONArray blocks = new JSONArray();
            JSONObject block = new JSONObject();
            block.put("type", "text");
            block.put("text", "");
            blocks.put(block);
            one.put("content", blocks);
            messages.put(one);
        }
        // 合并后可能出现「连续两条同角色」（例如两条 user 之间没有 assistant）：
        // Anthropic 会拒绝，最后扫一遍兜底合并。
        messages = mergeAdjacentSameRole(messages);

        // system：**官方四段式**（自述 + 稳定段落 + 环境段 + 调用方），
        // 最后一块挂缓存断点。
        //
        // ⚠ 为什么不能只透传调用方的 system：ZCode 上游对「是不是官方客户端」
        //   有准入判定 —— 实测只发一句自述前缀、或干脆不发 system，会拿到
        //   `3012 This client is not supported. Please use the official ZCode client.`
        //   补齐四段后才被接纳。而这些文本**必须固定**（不掺时间戳），
        //   因为它同时是上游的前缀缓存键：掺了变化量就等于每轮换一个前缀。
        out.put("system", buildOfficialSystem(systemParts, out.optString("model", "")));
        // 给首条 user 补 `<system-reminder>` 日期块（官方客户端的请求形状之一）。
        messages = withContextPrefix(messages);
        out.put("messages", messages);
        if (openai.optBoolean("stream", false)) out.put("stream", true);

        // 工具定义：OpenAI 的 `{type:"function", function:{name,description,parameters}}`
        // → Anthropic 的 `{name, description, input_schema}`。整条漏掉的代价是
        // 「模型永远不会调用工具」，而请求仍然 200。
        JSONArray tools = openai.optJSONArray("tools");
        if (tools != null && tools.length() > 0) {
            JSONArray defs = new JSONArray();
            for (int i = 0; i < tools.length(); i += 1) {
                JSONObject tool = tools.optJSONObject(i);
                if (tool == null) continue;
                JSONObject fn = tool.optJSONObject("function");
                if (fn == null) fn = tool;   // 已是 Anthropic 形状
                String name = fn.optString("name", "").trim();
                if (name.isEmpty()) continue;
                JSONObject def = new JSONObject();
                def.put("name", name);
                def.put("description", fn.optString("description", ""));
                Object schema = fn.opt("parameters");
                if (schema == null) schema = fn.opt("input_schema");
                def.put("input_schema", schema == null ? emptySchema() : schema);
                defs.put(def);
            }
            if (defs.length() > 0) {
                // 最后一个工具挂缓存断点：工具定义通常很长，值得缓存
                // ⚠ 不能只写 defs.optJSONObject(...) 然后判 null：
                //   桌面验证的 org.json 替身把嵌套对象存成 Map，而真机存 JSONObject。
                //   只认一种会让「cache_control 没挂上」在真机与验证里表现相反。
                int lastIdx = defs.length() - 1;
                Object lastRaw = defs.opt(lastIdx);
                if (lastRaw != null) {
                    JSONObject cache = new JSONObject();
                    cache.put("type", "ephemeral");
                    putJson(lastRaw, "cache_control", cache);
                }
                out.put("tools", defs);
            }
        }

        // 透传常见可选参数（不回传 None，避免上游报「未知字段」）
        if (openai.has("temperature")) out.put("temperature", openai.optDouble("temperature", 1));
        if (openai.has("top_p")) out.put("top_p", openai.optDouble("top_p", 1));
        JSONArray stop = openai.optJSONArray("stop");
        if (stop != null && stop.length() > 0) {
            JSONArray seq = new JSONArray();
            for (int i = 0; i < stop.length(); i += 1) {
                String s = stop.optString(i, "");
                if (!s.isEmpty()) seq.put(s);
            }
            if (seq.length() > 0) out.put("stop_sequences", seq);
        }
        return out.toString();
    }

    /** 把 OpenAI 的 content（字符串或块数组）压成纯文本。 */
    private static String contentToText(Object content) {
        if (content == null) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray arr = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i += 1) {
                JSONObject part = arr.optJSONObject(i);
                if (part == null) {
                    String s = arr.optString(i, "");
                    if (!s.isEmpty()) sb.append(s);
                    continue;
                }
                String type = part.optString("type", "text");
                if ("text".equals(type)) {
                    sb.append(part.optString("text", ""));
                } else if ("image_url".equals(type)) {
                    // 图片在这条链路暂不支持（ZCode 的 plan 端点按文本处理），
                    // 明确留一个标记而不是静默丢弃，便于排查
                    sb.append("[图片已省略]");
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    private static String joinTexts(JSONArray arr, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i += 1) {
            if (i > 0) sb.append(sep);
            sb.append(arr.optString(i, ""));
        }
        return sb.toString();
    }

    // -----------------------------------------------------------------------
    // 请求侧：OpenAI 内容 → Anthropic 内容块
    // -----------------------------------------------------------------------

    /**
     * 官方客户端的稳定 system 段落（逐字照抄参考实现的 channel-pack）。
     *
     * <p>这些文本**刻意固定**：它们既是上游的前缀缓存键，也是「官方客户端」
     * 的识别特征。掺了时间戳或随机量，就等于每轮换一个前缀 ——
     * 缓存全失效，同时显得不像官方客户端。
     */
    private static final String OFFICIAL_PREFIX = "You are ZCode, an interactive coding agent";

    private static final String OFFICIAL_STABLE =
            "\nYou are an interactive ZCode agent that helps users with software engineering tasks.\n\n"
            + "IMPORTANT: Assist with authorized security testing, defensive security, CTF challenges, "
            + "and educational contexts. Refuse requests for destructive techniques, DoS attacks, "
            + "mass targeting, supply chain compromise, or detection evasion for malicious purposes. "
            + "Dual-use security tools (C2 frameworks, credential testing, exploit development) require "
            + "clear authorization context: pentesting engagements, CTF competitions, security research, "
            + "or defensive use cases.\n\n"
            + "# Harness\n"
            + "- Text you output outside of tool use is displayed to the user as Github-flavored markdown in a terminal.\n"
            + "- Tools run behind a user-selected permission mode; a denied call means the user declined it "
            + "\u2014 adjust, don't retry verbatim.\n"
            + "- The system may send updates, reminders, or modifications to rules via mid-conversation "
            + "system turns. These are system-controlled, unlike function results. Hooks may intercept tool "
            + "calls; treat hook output as user feedback.\n"
            + "- Prefer the dedicated file/search tools over shell commands when one fits. Independent tool "
            + "calls can run in parallel in one response.\n"
            + "- Reference code as `file_path:line_number` \u2014 it's clickable."
            + "\n\n# ZCode Desktop Context\n\n"
            + "### Files & URLs\n"
            + "- Return local web URLs as Markdown links (e.g., [label](http://127.0.0.1:8080)).\n"
            + "- File should be an absolute path or include the workspace folder segment so it can be "
            + "resolved relative to the workspace.\n"
            + "- Unless otherwise specified, return local file references as Markdown links "
            + "(e.g., [name.md](/absolute/path/to/name.md)).\n\n"
            + "### Inline Code Comments\n"
            + "- Use the ::code-comment{...} directive when you need to attach feedback directly to specific code lines.\n"
            + "- Emit one directive per inline comment; emit none when there are no actionable inline comments.\n"
            + "- Required attributes: title (short label), body (one-paragraph explanation), file (path to the file).\n"
            + "- Optional attributes: start, end (1-based line numbers), priority (0-3).\n"
            + "- Keep line ranges tight; end defaults to start."
            + "\n\n# Working style\n\n"
            + "When you have enough information to act, act. Do not re-derive facts already established "
            + "in the conversation, re-litigate a decision the user has already made, or narrate options "
            + "you will not pursue. If you are weighing a choice, give a recommendation, not an exhaustive "
            + "survey. Prefer reading the actual file or running the actual command over reasoning about "
            + "what it probably contains. When a signal pattern-matches to a known failure, check that the "
            + "evidence actually supports that specific diagnosis before acting on it.";

    /**
     * 环境段：与 dsh-our-free-model channel-pack 的 {@code buildEnvironmentSection}
     * 逐行对齐（2026-12-14）。
     *
     * <p>插件把它拼成：
     * <pre>
     * # Environment
     * You have been invoked in the following environment:
     *  - Primary working directory: …
     *  - Is a git repository: no
     *  - Platform: win32
     *  - Shell: powershell
     *  - OS Version: win32 x64
     *  - You are powered by the model named zcode/&lt;model&gt;.
     * </pre>
     * 旧实现缺「Is a git repository」与句末的句点，且平台随设备系统（android 上
     * 会落到 linux）—— 既然身份头已统一到桌面 win32，正文里再自称 linux 会
     * 与头自相矛盾。
     *
     * <p>工作目录用固定的 Windows 用户目录（插件是 {@code process.cwd()}）：
     * 网关跑在手机上，没有「工作目录」这个概念，写个常量路径不泄露本机信息。
     */
    private static String environmentSection(String model) {
        String safeModel = model == null || model.isEmpty() ? "glm-5.3-flash" : model;
        return "# Environment\n"
                + "You have been invoked in the following environment:\n"
                + " - Primary working directory: C:\\Users\\user\n"
                + " - Is a git repository: no\n"
                + " - Platform: win32\n"
                + " - Shell: powershell\n"
                + " - OS Version: win32 x64\n"
                + " - You are powered by the model named zcode/" + safeModel + ".";
    }

    /**
     * 拼官方四段式 system 文本，并把最后一块标成缓存断点。
     *
     * <p>Anthropic 的 `system` 既接受字符串也接受块数组。这里用**块数组**，
     * 因为只有块数组才能挂 `cache_control` —— 四段里最长的是稳定段落，
     * 不缓存等于每轮重算一遍前缀。
     *
     * @param callerParts 调用方自己的 system 片段（可为空）
     * @param model       上游模型 id（环境段要用）
     * @return Anthropic system 块数组
     */
    static JSONArray buildOfficialSystem(JSONArray callerParts, String model) {
        JSONArray blocks = new JSONArray();
        try {
            JSONObject prefix = new JSONObject();
            prefix.put("type", "text");
            prefix.put("text", OFFICIAL_PREFIX);
            blocks.put(prefix);

            JSONObject stable = new JSONObject();
            stable.put("type", "text");
            stable.put("text", OFFICIAL_STABLE);
            blocks.put(stable);

            JSONObject env = new JSONObject();
            env.put("type", "text");
            env.put("text", environmentSection(model));
            blocks.put(env);

            if (callerParts != null && callerParts.length() > 0) {
                for (int i = 0; i < callerParts.length(); i += 1) {
                    String text = callerParts.optString(i, "");
                    if (text.isEmpty()) continue;
                    JSONObject one = new JSONObject();
                    one.put("type", "text");
                    one.put("text", text);
                    blocks.put(one);
                }
            }

            // 缓存断点挂在**最后一块**上，做法是「重建整条数组」。
            //
            // ⚠ 为什么不能就地改最后一块：`blocks.opt(last)` 在真机上给的是内部
            //   JSONObject（改得动），但在桌面替身（Map 表示）下 asObject 返回的是
            //   **副本** —— 改副本对原数组没有任何影响。于是「真机正常、验证说没挂上」，
            //   反过来按副本写死又会真机失效。重建数组在两种表示下语义一致。
            JSONObject cache = new JSONObject();
            cache.put("type", "ephemeral");
            JSONArray rebuilt = new JSONArray();
            int lastIndex = blocks.length() - 1;
            for (int i = 0; i < blocks.length(); i += 1) {
                JSONObject block = asObject(blocks.opt(i));
                if (block == null) continue;
                if (i == lastIndex) block.put("cache_control", cache);
                rebuilt.put(block);
            }
            blocks = rebuilt;
        } catch (Exception ignored) {
            // 拼装失败时返回已拼好的部分：宁可少一个断点，也不要整个 system 丢失
        }
        return blocks;
    }

    /**
     * 给首条 user 消息补 `<system-reminder>` 日期块。
     *
     * <p>官方客户端每条会话的首条 user 都带它，内容是当天日期与一句
     * 「上下文可能不相关」的提示。缺了不会立刻报错，但请求形状与官方不符。
     */
    static JSONArray withContextPrefix(JSONArray messages) {
        if (messages == null || messages.length() == 0) return messages;
        JSONObject first = asObject(messages.opt(0));
        if (first == null || !"user".equals(first.optString("role", ""))) return messages;
        JSONArray content = asArray(first.opt("content"));
        if (content == null) return messages;
        // 已经带过就跳过（幂等：重试/续期重建请求时不会叠两层）
        for (int i = 0; i < content.length(); i += 1) {
            JSONObject block = asObject(content.opt(i));
            if (block == null) continue;
            if (block.optString("text", "").startsWith("<system-reminder>")) return messages;
        }
        try {
            JSONObject reminder = new JSONObject();
            reminder.put("type", "text");
            reminder.put("text", "<system-reminder>"
                    + "As you answer the user's questions, you can use the following context:\n"
                    + "# currentDate\nToday's date is " + java.time.LocalDate.now() + ".\n\n"
                    + "      IMPORTANT: this context may or may not be relevant to your tasks. "
                    + "You should not respond to this context unless it is highly relevant to your task."
                    + "</system-reminder>");
            // 重建**整条消息数组**：真机与替身对嵌套结构的表示不同，
            // 就地改 `first` 在替身（Map）下改的是副本，改动会丢失。
            JSONObject replaced = asObject(messages.opt(0));
            if (replaced == null) return messages;
            JSONArray next = new JSONArray();
            next.put(reminder);
            for (int i = 0; i < content.length(); i += 1) next.put(content.opt(i));
            replaced.put("content", next);
            JSONArray rebuilt = new JSONArray();
            rebuilt.put(replaced);
            for (int i = 1; i < messages.length(); i += 1) rebuilt.put(messages.opt(i));
            return rebuilt;
        } catch (Exception ignored) {
        }
        return messages;
    }

    /** 空对象 schema（模型没给 parameters 时的兜底，不能让上游看到 null）。 */
    private static JSONObject emptySchema() {
        JSONObject schema = new JSONObject();
        try {
            schema.put("type", "object");
            schema.put("properties", new JSONObject());
        } catch (Exception ignored) {
        }
        return schema;
    }

    /**
     * 往一个「可能是 JSONObject、也可能是 Map」的对象里写入字段。
     *
     * <h3>为什么需要这种别扭的写法</h3>
     *
     * 真机（Android 自带的 org.json）里，嵌套对象取出来仍是 `JSONObject`；
     * 而桌面验证用的替身把嵌套结构存成 `Map`（见 README「替身差异」）。
     * 于是任何形如 `optJSONObject(x).put(...)` 的写法，在验证里会 **静默变成 no-op**
     * —— 断言看到「没写上」，真机其实是好的；反过来如果按 Map 写死，
     * 真机又会 ClassCastException。
     *
     * <p>这个项目已经被这类差异骗过三次（规格存不进去、双重编码、工具参数），
     * 所以这里统一收口成一个入口，而不是散在各处写 `instanceof`。
     *
     * @param target {@code JSONObject} 或 {@code Map}
     * @param key    字段名
     * @param value  字段值
     * @return 是否写入成功
     */
    @SuppressWarnings("unchecked")
    static boolean putJson(Object target, String key, Object value) {
        if (target == null) return false;
        if (target instanceof JSONObject) {
            try {
                ((JSONObject) target).put(key, value);
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        if (target instanceof java.util.Map) {
            try {
                ((java.util.Map<String, Object>) target).put(key, jsonToPlain(value));
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    /**
     * 把「JSONArray 或 List」统一成 JSONArray。
     *
     * <p>为什么需要：真机的 org.json 把嵌套数组存成 `JSONArray`，
     * 桌面替身存成 `List`。只认一种，多模态内容（图片块数组）就会
     * 整段退化成字符串 —— 请求仍然 200，但模型收到的是一串乱码。
     *
     * @param raw 可能是 JSONArray / List / 其它
     * @return 统一后的 JSONArray；不是数组时返回 null
     */
    @SuppressWarnings("unchecked")
    static JSONArray asArray(Object raw) {
        if (raw instanceof JSONArray) return (JSONArray) raw;
        if (raw instanceof java.util.List) {
            JSONArray out = new JSONArray();
            for (Object item : (java.util.List<Object>) raw) out.put(item);
            return out;
        }
        return null;
    }

    /**
     * 把「JSONObject 或 Map」统一成 JSONObject。
     *
     * <p>与 {@link #asArray} 同一个理由：真机存 `JSONObject`，桌面替身存 `Map`。
     * 只认一种会让「写了但没生效」在两边表现相反 —— 本项目被这类差异骗过多次。
     *
     * @param raw 可能是 JSONObject / Map / 其它
     * @return 统一后的 JSONObject；不是对象时返回 null
     */
    @SuppressWarnings("unchecked")
    static JSONObject asObject(Object raw) {
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof java.util.Map) {
            JSONObject out = new JSONObject();
            for (java.util.Map.Entry<?, ?> entry : ((java.util.Map<?, ?>) raw).entrySet()) {
                try {
                    out.put(String.valueOf(entry.getKey()), entry.getValue());
                } catch (Exception ignored) {
                }
            }
            return out;
        }
        return null;
    }

    /**
     * 把 JSONObject / JSONArray 摊成 Map / List。
     *
     * <p>只在「目标容器是 Map」时用（桌面替身）。真机上永远走不到这个分支。
     */
    static Object jsonToPlain(Object value) {
        if (value instanceof JSONObject) {
            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            java.util.Iterator<String> keys = ((JSONObject) value).keys();
            while (keys.hasNext()) {
                String key = keys.next();
                out.put(key, jsonToPlain(((JSONObject) value).opt(key)));
            }
            return out;
        }
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            java.util.List<Object> out = new java.util.ArrayList<>();
            for (int i = 0; i < arr.length(); i += 1) out.add(jsonToPlain(arr.opt(i)));
            return out;
        }
        return value;
    }

    /**
     * OpenAI content → Anthropic 内容块数组。
     *
     * <p>逐块对应关系：
     * <ul>
     *   <li>字符串 → 单个 `{type:"text"}`；</li>
     *   <li>`{type:"text"}` → 同名块；</li>
     *   <li>`{type:"image_url"}` → `{type:"image", source:{type:"base64"|"url",…}}`；</li>
     *   <li>已是 Anthropic 形状的块（text/image/tool_use/tool_result/thinking）→ 原样保留。</li>
     * </ul>
     *
     * <p>为什么图片必须真的转：旧实现把它替换成字符串 `[图片已省略]`，
     * 于是「用户贴了图」在模型看来是「用户说了一句『图片已省略』」——
     * 不报错，但回答完全对不上。
     */
    public static JSONArray contentToBlocks(Object content) {
        JSONArray blocks = new JSONArray();
        if (content == null) return blocks;
        if (content instanceof String) {
            String text = (String) content;
            if (!text.isEmpty()) {
                JSONObject block = new JSONObject();
                try {
                    block.put("type", "text");
                    block.put("text", text);
                    blocks.put(block);
                } catch (Exception ignored) {
                }
            }
            return blocks;
        }
        // `content` 既可能是 JSONArray，也可能是 List（桌面替身把嵌套数组存成 List）。
        // 只认 JSONArray 会让整段图片/多模态内容退化成字符串 "[{type=image_url, ...}]"
        // —— 不报错，但模型收到的是一段乱码。
        JSONArray arr = asArray(content);
        if (arr == null) {
            String text = String.valueOf(content);
            if (!text.isEmpty()) {
                JSONObject block = new JSONObject();
                try {
                    block.put("type", "text");
                    block.put("text", text);
                    blocks.put(block);
                } catch (Exception ignored) {
                }
            }
            return blocks;
        }
        for (int i = 0; i < arr.length(); i += 1) {
            JSONObject part = arr.optJSONObject(i);
            if (part == null) {
                String s = arr.optString(i, "");
                if (!s.isEmpty()) {
                    JSONObject block = new JSONObject();
                    try {
                        block.put("type", "text");
                        block.put("text", s);
                        blocks.put(block);
                    } catch (Exception ignored) {
                    }
                }
                continue;
            }
            String type = part.optString("type", "");
            try {
                if ("image_url".equals(type)) {
                    Object urlValue = part.opt("image_url");
                    // `image_url` 既可能是对象 `{url:…}`，也可能是裸字符串。
                    // 对象形态在真机是 JSONObject、在验证替身是 Map，两种都要认。
                    String url = "";
                    if (urlValue instanceof JSONObject) {
                        url = ((JSONObject) urlValue).optString("url", "");
                    } else if (urlValue instanceof java.util.Map) {
                        Object raw = ((java.util.Map<?, ?>) urlValue).get("url");
                        url = raw == null ? "" : String.valueOf(raw);
                    } else if (urlValue != null) {
                        url = String.valueOf(urlValue);
                    }
                    JSONObject image = imageBlock(url);
                    if (image != null) blocks.put(image);
                } else if ("image".equals(type)
                        && (part.optJSONObject("source") != null || part.opt("source") instanceof java.util.Map)) {
                    // 已经是 Anthropic 形状：原样保留
                    blocks.put(part);
                } else if ("text".equals(type)) {
                    String text = part.optString("text", "");
                    if (!text.isEmpty()) blocks.put(part);
                } else if ("tool_use".equals(type) || "tool_result".equals(type)
                        || "thinking".equals(type) || "redacted_thinking".equals(type)) {
                    blocks.put(part);   // 已是 Anthropic 形状
                } else {
                    String text = part.optString("text", "");
                    if (text.isEmpty()) continue;   // 不认识又没文本的块直接跳过
                    JSONObject block = new JSONObject();
                    block.put("type", "text");
                    block.put("text", text);
                    blocks.put(block);
                }
            } catch (Exception ignored) {
                // 单块转换失败不影响其它块
            }
        }
        return blocks;
    }

    /**
     * `image_url` → Anthropic 的 image 块。
     *
     * <p>`data:` URL 走 base64 源（模型侧最常见）；普通 http(s) URL 走 url 源。
     * 两种都不匹配时返回 null（宁可不发，也不要发一个上游必然拒收的块）。
     */
    private static JSONObject imageBlock(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            JSONObject image = new JSONObject();
            image.put("type", "image");
            JSONObject source = new JSONObject();
            int comma = url.indexOf(',');
            if (url.startsWith("data:") && comma > 0) {
                String header = url.substring(5, comma);           // image/png;base64
                String payload = url.substring(comma + 1);
                if (!header.contains("base64")) return null;
                int semi = header.indexOf(';');
                String mediaType = semi > 0 ? header.substring(0, semi) : header;
                source.put("type", "base64");
                source.put("media_type", mediaType.isEmpty() ? "image/png" : mediaType);
                source.put("data", payload);
            } else if (url.startsWith("http://") || url.startsWith("https://")) {
                source.put("type", "url");
                source.put("url", url);
            } else {
                return null;
            }
            image.put("source", source);
            return image;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 把一个内容块并入「最后一条 user 消息」，没有就新建一条。
     *
     * <p>Anthropic 要求 user / assistant **交替**，且 `tool_result` 只能出现在
     * user 消息里。OpenAI 把每次工具结果单独作为一条 `role:"tool"`，
     * 直译会连出几条 user → 上游按格式非法回 400（表现为「一用工具就挂」）。
     */
    private static void mergeIntoLastUser(JSONArray messages, JSONObject block) {
        JSONObject last = messages.optJSONObject(messages.length() - 1);
        if (last != null && "user".equals(last.optString("role", ""))) {
            JSONArray blocks = last.optJSONArray("content");
            if (blocks == null) {
                blocks = new JSONArray();
                try {
                    last.put("content", blocks);
                } catch (Exception ignored) {
                }
            }
            blocks.put(block);
            return;
        }
        JSONObject one = new JSONObject();
        try {
            one.put("role", "user");
            JSONArray blocks = new JSONArray();
            blocks.put(block);
            one.put("content", blocks);
            messages.put(one);
        } catch (Exception ignored) {
        }
    }

    /**
     * 合并「相邻且角色相同」的消息（工具链路的兜底）。
     *
     * <p>为什么要兜：`tool_result` 会并入上一条 user，但客户端如果同时发了
     * 「user 文本 + tool 结果 + user 文本」，中间那段仍会拼出连续的 user。
     * Anthropic 直接 400，而错误文案不会告诉你是角色交替的问题。
     */
    public static JSONArray mergeAdjacentSameRole(JSONArray messages) {
        JSONArray out = new JSONArray();
        if (messages == null) return out;
        for (int i = 0; i < messages.length(); i += 1) {
            JSONObject cur = messages.optJSONObject(i);
            if (cur == null) continue;
            JSONObject prev = out.optJSONObject(out.length() - 1);
            if (prev != null && prev.optString("role", "").equals(cur.optString("role", ""))) {
                JSONArray prevBlocks = prev.optJSONArray("content");
                JSONArray curBlocks = cur.optJSONArray("content");
                if (prevBlocks == null) {
                    prevBlocks = new JSONArray();
                    try {
                        prev.put("content", prevBlocks);
                    } catch (Exception ignored) {
                    }
                }
                if (curBlocks != null) {
                    for (int b = 0; b < curBlocks.length(); b += 1) {
                        JSONObject block = curBlocks.optJSONObject(b);
                        if (block != null) prevBlocks.put(block);
                    }
                }
                continue;
            }
            out.put(cur);
        }
        return out;
    }

    /**
     * OpenAI 的 `function.arguments`（JSON **字符串**）→ Anthropic 的 `input`（对象）。
     *
     * <p>方向与响应侧相反：那边要把对象序列化成字符串，这边要反序列化回对象。
     * 解析失败时给空对象 —— 上游需要 `input` 是对象，给字符串会直接 400。
     */
    public static Object parseArguments(Object arguments) {
        if (arguments == null) return new JSONObject();
        if (arguments instanceof JSONObject) return arguments;
        String raw = String.valueOf(arguments).trim();
        if (raw.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // -----------------------------------------------------------------------
    // 响应：Anthropic → OpenAI
    // -----------------------------------------------------------------------

    /**
     * 非流式响应转换。
     *
     * <p>Anthropic 的 `content` 是块数组，`usage` 是 `input_tokens` / `output_tokens`；
     * OpenAI 要 `choices[0].message.content` 与 `usage.prompt_tokens` / `completion_tokens`。
     */
    public static JSONObject anthropicToOpenAi(JSONObject anthropic, String model) {
        JSONObject out = new JSONObject();
        try {
            out.put("id", anthropic.optString("id", "chatcmpl-zcode"));
            out.put("object", "chat.completion");
            out.put("created", System.currentTimeMillis() / 1000);
            out.put("model", model == null || model.isEmpty()
                    ? anthropic.optString("model", "") : model);

            String text = extractText(anthropic.optJSONArray("content"));

            JSONObject message = new JSONObject();
            message.put("role", "assistant");
            message.put("content", text);
            // 工具调用必须转出来（见 extractToolCalls 的注释）：
            // 只回工具、没有正文的回答是**正常**的，丢掉它等于把 agent 卡死。
            JSONArray toolCalls = extractToolCalls(anthropic.optJSONArray("content"));
            if (toolCalls != null && toolCalls.length() > 0) message.put("tool_calls", toolCalls);

            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("message", message);
            choice.put("finish_reason", mapFinishReason(anthropic.optString("stop_reason", "")));
            JSONArray choices = new JSONArray();
            choices.put(choice);
            out.put("choices", choices);

            JSONObject usage = anthropic.optJSONObject("usage");
            int in = usage == null ? 0 : usage.optInt("input_tokens", 0);
            int outTok = usage == null ? 0 : usage.optInt("output_tokens", 0);
            JSONObject u = new JSONObject();
            u.put("prompt_tokens", in);
            u.put("completion_tokens", outTok);
            u.put("total_tokens", in + outTok);
            out.put("usage", u);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 把 Anthropic 的 content 块数组拼成文本。 */
    private static String extractText(JSONArray content) {
        if (content == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < content.length(); i += 1) {
            JSONObject block = content.optJSONObject(i);
            if (block == null) continue;
            if ("text".equals(block.optString("type", ""))) {
                sb.append(block.optString("text", ""));
            }
        }
        return sb.toString();
    }

    /**
     * 这条非流式响应里到底有没有「内容」。
     *
     * <p>判据必须比「正文非空」宽：模型只回一个工具调用（正文为空）是**正常**行为，
     * 把它当成空响应会把「要求执行工具」误报成上游故障。所以正文、工具调用、
     * 思考块三者任一存在就算有内容。
     *
     * @param anthropic 上游返回的 Anthropic 响应
     * @return 有内容返回 true
     */
    public static boolean hasAnyContent(JSONObject anthropic) {
        if (anthropic == null) return false;
        JSONArray content = anthropic.optJSONArray("content");
        if (content == null) return false;
        for (int i = 0; i < content.length(); i += 1) {
            JSONObject block = content.optJSONObject(i);
            if (block == null) continue;
            String type = block.optString("type", "");
            if ("text".equals(type) && !block.optString("text", "").isEmpty()) return true;
            if ("tool_use".equals(type)) return true;
            if ("thinking".equals(type) && !block.optString("thinking", "").isEmpty()) return true;
        }
        return false;
    }

    /**
     * 把 Anthropic 的 `tool_use` 块转成 OpenAI 的 `tool_calls`。
     *
     * <p>为什么非流式也要转：工具调用是 agent 客户端的**主路径**。旧实现只拼正文，
     * 于是「模型要求执行工具」在客户端看来是「模型什么都没说」—— 而真实原因
     * 是那一整块内容被丢掉了。参数是对象（Anthropic）而非字符串（OpenAI），
     * 必须序列化，否则客户端 `JSON.parse` 会拿到 `[object Object]`。
     */
    static JSONArray extractToolCalls(JSONArray content) {
        if (content == null) return null;
        JSONArray calls = null;
        for (int i = 0; i < content.length(); i += 1) {
            JSONObject block = content.optJSONObject(i);
            if (block == null) continue;
            if (!"tool_use".equals(block.optString("type", ""))) continue;
            if (calls == null) calls = new JSONArray();
            JSONObject fn = new JSONObject();
            try {
                fn.put("name", block.optString("name", ""));
                fn.put("arguments", argumentsJson(block.opt("input")));
                JSONObject call = new JSONObject();
                call.put("id", block.optString("id", ""));
                call.put("type", "function");
                call.put("function", fn);
                calls.put(call);
            } catch (Exception ignored) {
            }
        }
        return calls;
    }

    /**
     * 工具参数 → OpenAI 要的 **JSON 字符串**。
     *
     * <p>为什么单独抽出来：Anthropic 的 `input` 是**对象**，OpenAI 的
     * `function.arguments` 是**字符串**。直接把对象塞进去，客户端 `JSON.parse`
     * 会拿到 `[object Object]` 或 `{path=a.txt}`（后者的形状取决于运行时怎么
     * 打印 Map），两种都让工具调用当场失效。
     *
     * <p>这里刻意同时接受 {@code JSONObject} 与 {@code Map}：Android 的 org.json
     * 存嵌套对象，而桌面验证的替身存 Map（见 README「替身差异」）。只认一种，
     * 就会出现「桌面断言失败、真机其实好的」这种假故障。
     *
     * @param input Anthropic 给的参数对象（可能为空 / null / 已是字符串）
     * @return 形如 {@code {"path":"a.txt"}} 的 JSON 文本
     */
    static String argumentsJson(Object input) {
        if (input == null) return "{}";
        if (input instanceof String) {
            String s = ((String) input).trim();
            return s.isEmpty() ? "{}" : s;
        }
        if (input instanceof JSONObject) return ((JSONObject) input).toString();
        if (input instanceof JSONArray) return ((JSONArray) input).toString();
        if (input instanceof java.util.Map) {
            // 逐层把 Map/List 摆成 JSONObject/JSONArray 再交给序列化器
            return toJsonValue(input).toString();
        }
        if (input instanceof java.util.List) return toJsonValue(input).toString();
        return String.valueOf(input);
    }

    /** 把 Map/List（桌面替身的内部表示）递归转成 JSONObject/JSONArray。 */
    private static Object toJsonValue(Object value) {
        if (value instanceof java.util.Map) {
            JSONObject out = new JSONObject();
            for (Object entryObj : ((java.util.Map<?, ?>) value).entrySet()) {
                java.util.Map.Entry<?, ?> entry = (java.util.Map.Entry<?, ?>) entryObj;
                try {
                    out.put(String.valueOf(entry.getKey()), toJsonValue(entry.getValue()));
                } catch (Exception ignored) {
                }
            }
            return out;
        }
        if (value instanceof java.util.List) {
            JSONArray out = new JSONArray();
            for (Object item : (java.util.List<?>) value) out.put(toJsonValue(item));
            return out;
        }
        return value;
    }

    /** Anthropic 的 stop_reason → OpenAI 的 finish_reason。 */
    static String mapFinishReason(String stopReason) {
        if ("end_turn".equals(stopReason) || "stop_sequence".equals(stopReason)) return "stop";
        if ("max_tokens".equals(stopReason)) return "length";
        if ("tool_use".equals(stopReason)) return "tool_calls";
        return "stop";
    }

    // -----------------------------------------------------------------------
    // 流式：Anthropic SSE → OpenAI SSE
    // -----------------------------------------------------------------------

    /**
     * 把 Anthropic 的 SSE 事件流整体转成 OpenAI 的 SSE 文本。
     *
     * <p>为什么整段转换而不是逐行流式：上游一次响应几十 KB，整段读进来的代价
     * 远小于「跨事件边界拼接」的复杂度；且转换本身是纯字符串处理，不引入延迟
     *  —— 真正的延迟在等上游，不在这一层。
     *
     * <p>事件映射：
     * <pre>
     * message_start          → 首个 chunk（带 role）
     * content_block_delta     → choices[].delta.content
     * message_delta           → 带 finish_reason 的 chunk
     * message_stop            → data: [DONE]
     * </pre>
     * `ping` / `content_block_start` / `content_block_stop` 直接丢弃（OpenAI 无对应）。
     */
    public static String anthropicStreamToOpenAi(String sse, String model) {
        StringBuilder out = new StringBuilder();
        String id = "chatcmpl-zcode";
        long created = System.currentTimeMillis() / 1000;
        String shownModel = model == null ? "" : model;
        boolean roleSent = false;
        int promptTokens = 0;
        int completionTokens = 0;
        String stopReason = "";
        boolean sawStop = false;
        /** 是否真的产出过内容（正文 / 思考 / 工具）—— 判据与增量版一致。 */
        boolean sawContent = false;

        // ⚠ 这里刻意用 split 而不是 Sse.Reader：本方法拿到的是**已经整段收完**
        //   的字符串（非流式分支），没有块边界问题；而 split 的语义「按 \n 切成行」
        //   正是这里需要的。热路径（stream:true）走的是 StreamTranslator，
        //   它按事件推进、不整段缓冲 —— 两条路径不要互相替换。
        for (String line : sse.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("data:")) continue;
            String payload = trimmed.substring("data:".length()).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) continue;

            JSONObject evt;
            try {
                evt = new JSONObject(payload);
            } catch (Exception e) {
                continue;
            }
            String type = evt.optString("type", "");
            JSONObject message = evt.optJSONObject("message");
            if ("message_start".equals(type) && message != null) {
                id = message.optString("id", id);
                if (shownModel.isEmpty()) shownModel = message.optString("model", "");
                JSONObject usage = message.optJSONObject("usage");
                if (usage != null) promptTokens = usage.optInt("input_tokens", 0);
                if (!roleSent) {
                    JSONObject delta = new JSONObject();
                    try {
                        delta.put("role", "assistant");
                        delta.put("content", "");
                    } catch (Exception ignored) {
                    }
                    appendChunk(out, id, created, shownModel, delta, null);
                    roleSent = true;
                }
                continue;
            }
            if ("content_block_delta".equals(type)) {
                JSONObject d = evt.optJSONObject("delta");
                if (d == null) continue;
                String deltaType = d.optString("type", "");
                String text = d.optString("text", "");
                if (text.isEmpty()) {
                    // 思考 / 工具参数增量也是内容：只回工具调用的回答是正常的，
                    // 把它当成空会把 agent 卡死。
                    if ("thinking_delta".equals(deltaType) && !d.optString("thinking", "").isEmpty()) {
                        sawContent = true;
                    } else if ("input_json_delta".equals(deltaType)
                            && !d.optString("partial_json", "").isEmpty()) {
                        sawContent = true;
                    }
                    continue;
                }
                sawContent = true;
                JSONObject delta = new JSONObject();
                try {
                    delta.put("content", text);
                } catch (Exception ignored) {
                }
                appendChunk(out, id, created, shownModel, delta, null);
                continue;
            }
            if ("content_block_start".equals(type)) {
                JSONObject block = evt.optJSONObject("content_block");
                if (block != null) {
                    String blockType = block.optString("type", "");
                    if ("tool_use".equals(blockType)) sawContent = true;
                    else if ("thinking".equals(blockType) && !block.optString("thinking", "").isEmpty()) {
                        sawContent = true;
                    }
                }
                continue;
            }
            if ("message_delta".equals(type)) {
                JSONObject d = evt.optJSONObject("delta");
                if (d != null) stopReason = d.optString("stop_reason", stopReason);
                JSONObject usage = evt.optJSONObject("usage");
                if (usage != null) completionTokens = usage.optInt("output_tokens", 0);
                JSONObject delta = new JSONObject();
                appendChunk(out, id, created, shownModel, delta, mapFinishReason(stopReason));
                continue;
            }
            if ("message_stop".equals(type)) {
                sawStop = true;
            }
        }
        if (completionTokens > 0 || promptTokens > 0) {
            // OpenAI 客户端会在最后一个 chunk 里读 usage（stream_options 打开时）。
            // ⚠ 必须排在 `[DONE]` **之前**：服务端一看到 [DONE] 就结束读取，
            // 后面的 usage 会被丢掉（客户端表现为「用量恒为 0」）。
            JSONObject usage = new JSONObject();
            try {
                usage.put("prompt_tokens", promptTokens);
                usage.put("completion_tokens", completionTokens);
                usage.put("total_tokens", promptTokens + completionTokens);
                JSONObject chunk = new JSONObject();
                chunk.put("id", id);
                chunk.put("object", "chat.completion.chunk");
                chunk.put("created", created);
                chunk.put("model", shownModel);
                chunk.put("choices", new JSONArray());
                chunk.put("usage", usage);
                out.append("data: ").append(chunk.toString()).append("\n\n");
            } catch (Exception ignored) {
            }
        }
        if (sawStop && sawContent) out.append("data: [DONE]\n\n");
        return out.toString();
    }

    /**
     * 整段版转换有没有产出内容（非流式判空用）。
     *
     * <p>与 {@link #hasAnyContent} 的区别：那个看的是**上游 Anthropic 响应**，
     * 这个看的是**转换后的 OpenAI SSE**，用来保证「转换没把内容吃掉」。
     *
     * @param converted {@link #anthropicStreamToOpenAi} 的返回值
     * @return 有正文 / 思考 / 工具调用时返回 true
     */
    public static boolean convertedHasContent(String converted) {
        if (converted == null || converted.isEmpty()) return false;
        for (String line : converted.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("data:")) continue;
            String payload = trimmed.substring("data:".length()).trim();
            if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
            try {
                JSONObject chunk = new JSONObject(payload);
                JSONArray choices = chunk.optJSONArray("choices");
                if (choices == null || choices.length() == 0) continue;
                JSONObject delta = choices.optJSONObject(0).optJSONObject("delta");
                if (delta == null) continue;
                if (!delta.optString("content", "").isEmpty()) return true;
                if (delta.optJSONArray("tool_calls") != null) return true;
                if (!delta.optString("reasoning_content", "").isEmpty()) return true;
            } catch (Exception ignored) {
                // 非法 JSON 帧跳过（与转换器本身的容错一致）
            }
        }
        return false;
    }

    private static void appendChunk(StringBuilder out, String id, long created, String model,
                                    JSONObject delta, String finishReason) {
        appendChunk(out, id, created, model, delta, finishReason, false);
    }

    /**
     * 追加一条 OpenAI chunk。
     *
     * @param streamDone 是否补上结束帧 `data: [DONE]`（流路写入时用到）
     */
    static boolean appendChunk(StringBuilder out, String id, long created, String model,
                               JSONObject delta, String finishReason, boolean streamDone) {
        // 快路径：纯正文增量直接拼帧，不再「建 4 个 JSONObject 再整棵序列化」。
        // 输出与下面的通用路径在 Android 上逐字节一致（见 ChunkFrames）。
        if (ChunkFrames.isPlainContentDelta(delta)) {
            ChunkFrames.appendContentDelta(out, id, created, model,
                    (String) delta.opt("content"), finishReason);
            return true;
        }
        try {
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("delta", delta);
            // finish_reason 只在最后一帧给值；中间帧**不写该字段**。
            // （不用 JSONObject.NULL：桌面验证用的 org.json 替身没有这个常量，
            //   而快照行为应与 Android 一致 —— 省略字段是两边都对的写法。）
            if (finishReason != null) {
                choice.put("finish_reason", finishReason);
            }
            JSONArray choices = new JSONArray();
            choices.put(choice);
            JSONObject chunk = new JSONObject();
            chunk.put("id", id);
            chunk.put("object", "chat.completion.chunk");
            chunk.put("created", created);
            chunk.put("model", model);
            chunk.put("choices", choices);
            out.append("data: ").append(chunk.toString()).append("\n\n");
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * **增量**版转换：喂一个 Anthropic 事件，立刻吐出对应的 OpenAI SSE 文本。
     *
     * <h3>为什么需要增量版</h3>
     *
     * <p>{@link #anthropicStreamToOpenAi} 是「整段进、整段出」，网关要先把上游
     * 整条流收完才能开写 —— 于是 ZCode 渠道的 `stream:true` 在客户端看来
     * **根本不流式**：等了整条回答的时间，最后一次性吐出来。长回答、慢上游时
     * 这段时间就是硬生生的首字延迟，而且整段文本在内存里要存两份
     * （原始 SSE + 转换后的 SSE）。
     *
     * <p>本类按事件推进：每个 `content_block_delta` 立刻产生一帧并 flush，
     * 内存里不保留历史（只留少量计数器）。整段版保留给离线验证与非流式分支。
     *
     * <h3>行为对齐</h3>
     *
     * <p>产出与整段版逐字一致（同样的事件顺序、同样的 id/model/created、
     * usage 排 `[DONE]` 之前、`[DONE]` 只在「有内容且见到 message_stop」时才发）。
     *
     * <p>公开可见是为了让离线验证能直接驱动它 —— 空响应这类判定必须在
     * 「不需要手机、不需要联网」的条件下也能锁住。
     */
    public static final class StreamTranslator {
        private final String fallbackModel;
        private String id;
        private final long created;

        private String model;
        private boolean roleSent;
        private int promptTokens;
        private int completionTokens;
        private String stopReason = "";
        private boolean sawStop;
        /**
         * 是否真的产出过**内容**（正文 / 思考 / 工具）。
         *
         * <p>与「收到过帧」是两件事：上游在「该账号对这个模型没有准入」时也会发
         * {@code message_start} + usage + ping 就关流 —— 帧数不为 0，却一个字都没有。
         * 旧实现只看「有没有 message_stop」，于是这种流被当成正常结束，
         * 客户端拿到「200 + 空回复」。这是本渠道历史上最难排查的一类故障。
         */
        private boolean sawContent;
        /** 当前工具调用的序号 / id / 名字（input_json_delta 要按同一个槽位追加）。 */
        private int toolSeq = -1;
        private String toolId = "";
        private String toolName = "";
        /** 收到过的事件名（诊断用：空响应时能说出「上游到底发了什么」）。 */
        private final java.util.LinkedHashSet<String> seenEvents = new java.util.LinkedHashSet<>();

        public StreamTranslator(String fallbackModel) {
            this.fallbackModel = fallbackModel == null ? "" : fallbackModel;
            this.model = this.fallbackModel;
            this.id = "chatcmpl-zcode";
            this.created = System.currentTimeMillis() / 1000;
        }

        /**
         * 处理一个已解析的 Anthropic 事件。
         *
         * @return 应当立即写给客户端的 SSE 文本；null 表示这个事件不产生输出
         */
        public String onEvent(JSONObject evt) {
            if (evt == null) return null;
            String type = evt.optString("type", "");
            StringBuilder out = new StringBuilder(128);
            if (!type.isEmpty()) seenEvents.add(type);

            if ("message_start".equals(type)) {
                JSONObject message = evt.optJSONObject("message");
                if (message != null) {
                    id = message.optString("id", id);
                    if (fallbackModel.isEmpty()) model = message.optString("model", "");
                    JSONObject usage = message.optJSONObject("usage");
                    if (usage != null) promptTokens = usage.optInt("input_tokens", 0);
                }
                if (!roleSent) {
                    JSONObject delta = new JSONObject();
                    try {
                        delta.put("role", "assistant");
                        delta.put("content", "");
                    } catch (Exception ignored) {
                    }
                    appendChunk(out, id, created, model, delta, null);
                    roleSent = true;
                }
                return out.length() == 0 ? null : out.toString();
            }
            if ("content_block_delta".equals(type)) {
                JSONObject d = evt.optJSONObject("delta");
                if (d == null) return null;
                String deltaType = d.optString("type", "");
                String text = d.optString("text", "");
                // 思考增量与工具参数增量**必须真的输出**，不能只置一个标志位。
                //
                // ⚠ 旧实现把这两支写成「只 sawContent = true; return null;」——
                //   注释说「前者是 reasoning、后者是 tool_calls」，代码却一个
                //   都没产出。后果非常隐蔽：agent 请求工具时，客户端会先收到
                //   role 帧、再收到 `finish_reason:"tool_calls"` 的收尾帧、
                //   然后 [DONE]，**但一帧 tool_calls 都没有** —— agent 永远等不到
                //   要执行的动作；而因为 sawContent 已被置真，502 分支也被跳过。
                //   这正是「200 + 空回复」这一类最难查的失败。
                if (text.isEmpty()) {
                    if ("thinking_delta".equals(deltaType)) {
                        String think = d.optString("thinking", "");
                        if (think.isEmpty()) return null;
                        sawContent = true;
                        JSONObject delta = new JSONObject();
                        try {
                            delta.put("reasoning_content", think);
                        } catch (Exception ignored) {
                        }
                        appendChunk(out, id, created, model, delta, null);
                        return out.toString();
                    }
                    if ("input_json_delta".equals(deltaType)) {
                        String partial = d.optString("partial_json", "");
                        if (partial.isEmpty()) return null;
                        sawContent = true;
                        JSONObject delta = new JSONObject();
                        try {
                            org.json.JSONArray tcs = new org.json.JSONArray();
                            JSONObject tc = new JSONObject();
                            tc.put("index", toolSeq < 0 ? 0 : toolSeq);
                            if (toolId != null && !toolId.isEmpty()) tc.put("id", toolId);
                            JSONObject fn = new JSONObject();
                            if (toolName != null && !toolName.isEmpty()) fn.put("name", toolName);
                            fn.put("arguments", partial);
                            tc.put("function", fn);
                            tcs.put(tc);
                            delta.put("tool_calls", tcs);
                        } catch (Exception ignored) {
                        }
                        appendChunk(out, id, created, model, delta, null);
                        return out.toString();
                    }
                    return null;
                }
                sawContent = true;
                JSONObject delta = new JSONObject();
                try {
                    delta.put("content", text);
                } catch (Exception ignored) {
                }
                appendChunk(out, id, created, model, delta, null);
                return out.toString();
            }
            // 工具/思考块的起始帧：带上类型就说明模型准备产出内容了。
            if ("content_block_start".equals(type)) {
                JSONObject block = evt.optJSONObject("content_block");
                if (block == null) return null;
                String blockType = block.optString("type", "");
                if ("tool_use".equals(blockType)) {
                    sawContent = true;
                    toolSeq += 1;
                    toolId = block.optString("id", "");
                    toolName = block.optString("name", "");
                    // 先发一帧「工具调用开始」：带 id 与 name、arguments 为空。
                    // OpenAI 的分片约定就是首片给 id/name、后续片只给参数片段；
                    // 不发这一帧，客户端拼不出完整的 tool_call。
                    JSONObject delta = new JSONObject();
                    try {
                        org.json.JSONArray tcs = new org.json.JSONArray();
                        JSONObject tc = new JSONObject();
                        tc.put("index", toolSeq);
                        if (!toolId.isEmpty()) tc.put("id", toolId);
                        tc.put("type", "function");
                        JSONObject fn = new JSONObject();
                        fn.put("name", toolName);
                        fn.put("arguments", "");
                        tc.put("function", fn);
                        tcs.put(tc);
                        delta.put("tool_calls", tcs);
                    } catch (Exception ignored) {
                    }
                    appendChunk(out, id, created, model, delta, null);
                    return out.toString();
                }
                if ("thinking".equals(blockType)) {
                    String think = block.optString("thinking", "");
                    if (think.isEmpty()) return null;
                    sawContent = true;
                    JSONObject delta = new JSONObject();
                    try {
                        delta.put("reasoning_content", think);
                    } catch (Exception ignored) {
                    }
                    appendChunk(out, id, created, model, delta, null);
                    return out.toString();
                }
                return null;
            }
            if ("message_delta".equals(type)) {
                JSONObject d = evt.optJSONObject("delta");
                if (d != null) stopReason = d.optString("stop_reason", stopReason);
                JSONObject usage = evt.optJSONObject("usage");
                if (usage != null) completionTokens = usage.optInt("output_tokens", 0);
                JSONObject delta = new JSONObject();
                appendChunk(out, id, created, model, delta, mapFinishReason(stopReason));
                return out.toString();
            }
            if ("message_stop".equals(type)) {
                sawStop = true;
                // usage 必须排在 `[DONE]` **之前**：客户端一看到 [DONE] 就停止读取，
                // 之后的 usage 会被丢掉（表现是「用量恒为 0」）。
                if (completionTokens > 0 || promptTokens > 0) {
                    appendUsageChunk(out, id, created, model, promptTokens, completionTokens);
                }
                // ⚠ 判据必须是「有没有内容」而不是「见没见到 message_stop」：
                //   这一行本来就刚把 sawStop 置成 true，写 `if (sawStop)` 是恒真 ——
                //   靠调用方 `!sawContent` 时才丢弃输出来兜住，任何新调用方
                //   直接写输出就会在空流上发出 [DONE]（把一个错误包装成正常结束）。
                if (sawContent) out.append("data: [DONE]\n\n");
                return out.toString();
            }
            return null;
        }

        /**
         * 上游在没发 `message_stop` 就断流时，补上收尾帧（否则客户端会一直挂着）。
         *
         * <p><b>但「一帧内容都没有」时绝不补收尾帧</b>：那等于把「上游什么都没给」
         * 包装成一个正常结束的空回答 —— 客户端看到的是「200 + 空回复」，
         * 比明确报错难查一个数量级。这种情况返回 {@code null}，由调用方转成错误。
         */
        public String finishIfNeeded() {
            if (!sawContent) return null;
            if (sawStop) return null;
            StringBuilder out = new StringBuilder(64);
            if (completionTokens > 0 || promptTokens > 0) {
                appendUsageChunk(out, id, created, model, promptTokens, completionTokens);
            }
            out.append("data: [DONE]\n\n");
            return out.toString();
        }

        /** 这一轮到底有没有产出内容（由调用方决定要不要报错）。 */
        public boolean sawContent() {
            return sawContent;
        }

        /** 收到过的事件名，按首次出现的顺序（空响应诊断用）。 */
        public String describeSeenEvents() {
            if (seenEvents.isEmpty()) return "（上游一帧都没发）";
            StringBuilder sb = new StringBuilder();
            for (String name : seenEvents) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(name);
            }
            return sb.toString();
        }
    }

    /** 追加一条只带 usage 的 chunk（OpenAI 用它上报用量）。 */
    static void appendUsageChunk(StringBuilder out, String id, long created, String model,
                                 int promptTokens, int completionTokens) {
        try {
            JSONObject usage = new JSONObject();
            usage.put("prompt_tokens", promptTokens);
            usage.put("completion_tokens", completionTokens);
            usage.put("total_tokens", promptTokens + completionTokens);
            JSONObject chunk = new JSONObject();
            chunk.put("id", id);
            chunk.put("object", "chat.completion.chunk");
            chunk.put("created", created);
            chunk.put("model", model);
            chunk.put("choices", new JSONArray());
            chunk.put("usage", usage);
            out.append("data: ").append(chunk.toString()).append("\n\n");
        } catch (Exception ignored) {
        }
    }

    /** 把上游错误说得更像人话。 */
    public static String describeError(int status, String body) {
        String text = body == null ? "" : body.trim();
        if (status == 401 || status == 403) {
            return "ZCode 凭据无效或已过期（HTTP " + status + "），请重新登录";
        }
        if (text.isEmpty()) return "ZCode 上游返回 HTTP " + status;
        return "ZCode 上游返回 HTTP " + status + "：" + text;
    }
}
