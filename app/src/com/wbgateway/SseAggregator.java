package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * SSE 增量 → 一条非流式 `chat.completion`（**纯逻辑，零 Android 依赖**）。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>WorkBuddy 这类上游**只支持流式**（请求 {@code stream:false} 会被
 * {@code 11101} 拒掉），而 OpenAI 客户端经常要非流式。所以网关必须按流式发、
 * 在本地把增量拼回一条 JSON。
 *
 * <h3>旧实现丢掉了什么（都是真实会踩到的）</h3>
 *
 * <table>
 *   <tr><th>字段</th><th>旧行为</th><th>后果</th></tr>
 *   <tr><td>{@code tool_calls}</td><td>完全不读</td>
 *       <td>带工具调用的请求「成功但没有动作」——客户端以为模型什么都没说，
 *           而实际是模型要求执行工具。这是最难排查的一种「假成功」</td></tr>
 *   <tr><td>{@code usage}</td><td>不读</td>
 *       <td>返回体没有 token 用量，客户端的计费/上下文估算全部归零</td></tr>
 *   <tr><td>{@code finish_reason}</td><td>只看 {@code choices[0]}</td>
 *       <td>多候选（{@code n>1}）时其余候选的收尾状态丢失</td></tr>
 *   <tr><td>{@code reasoning_content}</td><td>只认 {@code delta.reasoning_content}</td>
 *       <td>用 {@code reasoning} 字段名的上游（部分 OpenAI 兼容实现）推理内容丢失</td></tr>
 * </table>
 *
 * <h3>拼装规则（与 OpenAI 官方聚合语义一致）</h3>
 *
 * <ul>
 *   <li>{@code tool_calls} 按 {@code index} 归并：首个分片带 {@code id}/{@code name}，
 *       后续分片只带 {@code arguments} 片段，需要**字符串拼接**而不是覆盖；</li>
 *   <li>{@code usage} 取**最后一次**出现的值（多数实现只在末帧给）；</li>
 *   <li>{@code finish_reason} 每个候选各记各的，缺省 {@code stop}；</li>
 *   <li>SSE 注释行（{@code : heartbeat}）与 {@code event:} 行一律跳过 ——
 *       不能把它们当数据，否则心跳会被拼进正文；</li>
 *   <li>跨 8 KiB 边界的多字节字符必须**整体解码**（先收字节再转字符串），
 *       逐块 {@code new String(buf,0,n)} 会把汉字切成 U+FFFD。</li>
 * </ul>
 */
public final class SseAggregator {

    private SseAggregator() {
    }

    /** 聚合结果（可直接序列化成 chat.completion）。 */
    public static final class Result {
        public String id = "";
        public String model = "";
        public long created;
        /** 候选数量（{@code n>1} 时大于 1）。 */
        public int choices;
        /** 各候选的正文（按 index 升序）。 */
        public final List<String> contents = new ArrayList<>();
        /** 各候选的推理内容。 */
        public final List<String> reasonings = new ArrayList<>();
        /** 各候选的收尾原因。 */
        public final List<String> finishes = new ArrayList<>();
        /** 各候选的工具调用（已拼好 arguments），下标与 contents 对齐。 */
        public final List<List<Map<String, Object>>> toolCalls = new ArrayList<>();
        /** 上游给的 usage 原文；null 表示上游没给。 */
        public JSONObject usage;
        /** 解析过程中是否见到过任何可用的 data 帧。 */
        public boolean sawData;
        /** 是否见到过 `[DONE]`（判断「上游是正常收尾还是中途断流」）。 */
        public boolean sawDone;
        /** 上游在流里报的错（错误帧）；null 表示没有。 */
        public String streamError;

        /**
         * 是否收集到了工具调用（public：离线验证要直接断言它）。
         */
        public boolean hasToolCalls() {
            for (List<Map<String, Object>> one : toolCalls) {
                if (one != null && !one.isEmpty()) return true;
            }
            return false;
        }
    }

    /**
     * 聚合一段完整的 SSE 文本（已经收全的响应体）。
     *
     * <p>用于「上游响应本身是整段返回」的场景（ZCode 的 Anthropic 流、
     * 以及离线验证）。
     */
    public static Result aggregateText(String sse) {
        Result r = new Result();
        r.created = System.currentTimeMillis() / 1000L;
        if (sse == null || sse.isEmpty()) return r;
        Accumulator acc = new Accumulator(r);
        for (String line : sse.split("\n")) {
            acc.line(line);
        }
        acc.finish();
        return r;
    }

    /**
     * 累计响应的字节上限。
     *
     * <p>为什么需要：`aggregateBytes` 原来是「一路 read 到底、`ByteArrayOutputStream`
     * 无上限倍增」，而项目对请求体有 `MAX_BODY`、对 SSE 单行/单事件也有上限 ——
     * 唯独聚合路径没有。上游一条不断流的响应可以一路涨到 OOM，
     * 与 {@code Sse} 里「防止畸形流入侵内存」的说法自相矛盾。
     * 64 MiB 足够覆盖任何真实回答（按 3 字节/汉字也有 2000 万字）。
     */
    private static final int MAX_AGGREGATE = 64 * 1024 * 1024;

    /**
     * 聚合「已经预读了 head 的字节流」。
     *
     * <p>为什么是字节而不是 Reader：SSE 是 UTF-8，一个汉字 3 字节，
     * 在缓冲区边界处会被切断。先整体收字节再解码是唯一不会产生乱码的做法
     * （旧实现已经在注释里记录过这个坑，这里保持）。
     *
     * @param head 已经读出来的开头若干字节（可为 null）
     * @param rest 剩余输入流（会被读完，**不关闭** —— 由调用方负责）
     */
    public static Result aggregateBytes(byte[] head, InputStream rest) throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        if (head != null && head.length > 0) all.write(head, 0, head.length);
        if (rest != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = rest.read(buf)) > 0) {
                if (all.size() + n > MAX_AGGREGATE) {
                    throw new IOException("聚合响应超过 " + (MAX_AGGREGATE / 1024 / 1024) + " MiB，已放弃");
                }
                all.write(buf, 0, n);
            }
        }
        return aggregateText(new String(all.toByteArray(), StandardCharsets.UTF_8));
    }

    /**
     * 直接喂「已解析 JSON 帧」的聚合器。
     *
     * <p>给上游本来就是 JSON 帧的链路用（Qoder 非流式）：那里每帧已经
     * `new JSONObject(...)` 剥过一次壳，再拼成 `data: {...}` 文本交给
     * {@link #aggregateText} 会让每帧重新解析一遍、并多存一份整段字符串。
     *
     * <p>用法：`add(json)` … `finish()`。
     */
    public static final class JsonSink {
        private final Result r = new Result();
        private final Accumulator acc;

        public JsonSink() {
            r.created = System.currentTimeMillis() / 1000L;
            acc = new Accumulator(r);
        }

        /** 喂一个 JSON 文本帧（解析失败忽略，与逐行路径一致）。 */
        public void add(String json) {
            if (json == null || json.isEmpty()) return;
            if ("[DONE]".equals(json.trim())) {
                r.sawDone = true;
                return;
            }
            JSONObject chunk;
            try {
                chunk = new JSONObject(json);
            } catch (Exception e) {
                return;
            }
            acc.chunk(chunk, json);
        }

        /** 收尾并返回聚合结果。 */
        public Result finish() {
            acc.finish();
            return r;
        }
    }

    // -----------------------------------------------------------------------

    /** 逐行累积器（把「解析文本」与「状态机」分开，两种入口共用）。 */
    private static final class Accumulator {
        private final Result out;
        /** index → 正文; 用 TreeMap 保证输出按 index 升序。 */
        private final TreeMap<Integer, StringBuilder> content = new TreeMap<>();
        private final TreeMap<Integer, StringBuilder> reasoning = new TreeMap<>();
        private final TreeMap<Integer, String> finish = new TreeMap<>();
        /** index → (tool index → 累积中的 tool call)。 */
        private final TreeMap<Integer, TreeMap<Integer, Map<String, Object>>> tools = new TreeMap<>();

        Accumulator(Result out) {
            this.out = out;
        }

        void line(String raw) {
            if (raw == null) return;
            String line = raw;
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            String trimmed = line.trim();
            if (trimmed.isEmpty()) return;
            // `:` 开头是注释 / 心跳（WorkBuddy 实测会先发 `: heartbeat`），
            // 不能当数据；`event:` / `id:` / `retry:` 也是元信息行。
            if (trimmed.startsWith(":")) return;
            if (!trimmed.startsWith("data:")) return;
            String data = trimmed.substring("data:".length()).trim();
            if (data.isEmpty()) return;
            if ("[DONE]".equals(data)) { out.sawDone = true; return; }

            JSONObject chunk;
            try {
                chunk = new JSONObject(data);
            } catch (Exception e) {
                // 单帧坏了不影响整体：聚合的目标是「尽量给出正文」。
                // 但如果首帧就是坏 JSON，让它继续跑完仍是正确的（后面可能正常）。
                return;
            }
            chunk(chunk, data);
        }

        /**
         * 直接吃一个**已解析**的帧。
         *
         * <p>给「上游本来就是 JSON 帧」的链路（Qoder 非流式）用：它们拿到的是
         * 已经解析过一次的对象，再拼成 SSE 文本让这里重新 `new JSONObject`
         * 等于每帧多一次全量解析 + 一份等长字符串。`data` 只在需要报错原文时用。
         */
        void chunk(JSONObject chunk, String rawText) {
            if (chunk == null) return;
            out.sawData = true;

            if (out.id.isEmpty()) out.id = chunk.optString("id", "");
            if (out.model.isEmpty()) out.model = chunk.optString("model", "");
            long created = chunk.optLong("created", 0L);
            if (created > 0) out.created = created;

            // 错误帧：`{"error":{…}}`，或 Qoder 那种 `{"code":"…","message":"…"}`（无 choices）。
            //
            // ⚠ 后一种**不能漏**：Qoder 上游把业务错误（invalid_model_error /
            //   RESOURCE_LIMIT）放在这种形状里，HTTP 状态仍是 200。以前只认
            //   `error` 字段，于是错误被聚合成「正文为空 + finish_reason=stop」
            //   的成功响应 —— 客户端看到 200 与空回答，比报错更难查。
            JSONObject err = chunk.optJSONObject("error");
            if (err != null) {
                String msg = err.optString("message", "");
                if (msg.isEmpty()) msg = err.optString("code", "");
                out.streamError = msg.isEmpty() ? rawText : msg;
                return;
            }
            // 华为 CodeArts 的流内错误：`{"error_code":"TM.00001041","error_msg":"…"}`。
            //
            // ⚠ 它既不是 `error` 也不是 `code`/`message` —— 三种字段名各一套，
            //   只认前两种的代价是：并发上限 / 积分耗尽 / 参数非法 / 福利缺失
            //   全部被聚合成「200 + 空正文」，而这正是 CodeArts 最常见的失败形态
            //   （免费档 3 个并发会话，撞上限时上游就发这么一帧）。
            //   `error_code:"0"` 是正常结束标记，不能当错误。
            Object errorCode = chunk.opt("error_code");
            if (errorCode != null) {
                String code = String.valueOf(errorCode).trim();
                if (!code.isEmpty() && !"0".equals(code) && !"null".equals(code)) {
                    String msg = chunk.optString("error_msg", chunk.optString("error_message", ""));
                    out.streamError = msg.isEmpty()
                            ? "CodeArts 错误码 " + code
                            : describeCodeArtsError(code, msg);
                    return;
                }
            }
            if (chunk.optJSONArray("choices") == null) {
                // ⚠ 判据必须收紧：`optString` 对数字返回 `String.valueOf`，于是
                //   `{"code":0}` / `{"code":200,"message":"success"}` 这种**成功标记帧**
                //   会被当成错误 → 用户看到「上游以 SSE 返回错误：0」。
                //   `{"message":null}` 也会变成字符串 "null"。同文件的 `error_code`
                //   分支早就排除了 "0" / "null"，两套判据必须一致。
                Object rawCode = chunk.opt("code");
                String code = (rawCode == null || JSONObject.NULL.equals(rawCode))
                        ? "" : String.valueOf(rawCode).trim();
                String msg = chunk.optString("message", "").trim();
                if ("null".equals(msg)) msg = "";
                boolean codeIsError = !code.isEmpty()
                        && !"0".equals(code) && !"200".equals(code) && !"success".equalsIgnoreCase(code);
                boolean msgIsError = !msg.isEmpty()
                        && !"success".equalsIgnoreCase(msg) && !"ok".equalsIgnoreCase(msg);
                // 只有「有 code 或 message」才算错误；纯 usage 帧（只有 usage 字段）
                // 和纯 id 帧（心跳）不能被误判成错误。
                if (codeIsError || (msgIsError && chunk.optJSONArray("choices") == null)) {
                    out.streamError = msg.isEmpty() ? code : msg;
                    return;
                }
            }

            JSONObject usage = chunk.optJSONObject("usage");
            if (usage != null) out.usage = usage;

            JSONArray choices = chunk.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return;
            for (int i = 0; i < choices.length(); i += 1) {
                JSONObject ch = choices.optJSONObject(i);
                if (ch == null) continue;
                int index = ch.optInt("index", 0);
                String fr = ch.optString("finish_reason", "");
                if (!fr.isEmpty() && !"null".equals(fr)) finish.put(index, fr);

                JSONObject delta = ch.optJSONObject("delta");
                if (delta == null) delta = ch.optJSONObject("message");
                if (delta == null) continue;
                appendText(content, index, firstNonEmpty(delta, "content"));
                // 推理内容有两种字段名：reasoning_content（主流）/ reasoning（部分实现）
                String rc = firstNonEmpty(delta, "reasoning_content");
                if (rc.isEmpty()) rc = firstNonEmpty(delta, "reasoning");
                appendText(reasoning, index, rc);

                mergeToolCalls(index, delta.optJSONArray("tool_calls"));
            }
        }

        /**
         * 合并一帧里的 {@code tool_calls} 增量。
         *
         * <p>OpenAI 的分片语义：同一 {@code index} 的 {@code function.arguments}
         * 是**逐段追加**的。直接覆盖会只剩最后一段 JSON（多半是 `}`），
         * 客户端解析参数时必然失败 —— 表现是「工具调用参数总是空的」。
         */
        private void mergeToolCalls(int choiceIndex, JSONArray arr) {
            if (arr == null || arr.length() == 0) return;
            TreeMap<Integer, Map<String, Object>> slot = tools.get(choiceIndex);
            if (slot == null) {
                slot = new TreeMap<>();
                tools.put(choiceIndex, slot);
            }
            for (int i = 0; i < arr.length(); i += 1) {
                JSONObject tc = arr.optJSONObject(i);
                if (tc == null) continue;
                // 分片里 index 可能缺失；缺省时用本帧内的位置兜底
                int idx = tc.optInt("index", i);
                Map<String, Object> acc = slot.get(idx);
                if (acc == null) {
                    acc = new LinkedHashMap<>();
                    // 用 index 作为初始 id 兜底，但保持「id 出现时以 id 为准」
                    acc.put("index", idx);
                    acc.put("id", "");
                    acc.put("type", "function");
                    acc.put("name", "");
                    acc.put("arguments", new StringBuilder());
                    slot.put(idx, acc);
                }
                String id = tc.optString("id", "");
                if (!id.isEmpty()) acc.put("id", id);
                String type = tc.optString("type", "");
                if (!type.isEmpty()) acc.put("type", type);
                JSONObject fn = tc.optJSONObject("function");
                if (fn != null) {
                    String name = fn.optString("name", "");
                    if (!name.isEmpty()) acc.put("name", name);
                    Object args = fn.opt("arguments");
                    if (args != null) {
                        // ⚠ 少数实现把 `arguments` 直接给成**对象**，
                        //   `String.valueOf(object)` 会得到 `{path=a.txt}` 这种
                        //   非 JSON 文本 —— 客户端拿去 JSON.parse 必然失败。
                        //   ZcodeBridge 里已有一个处理好的 `argumentsJson`，
                        //   这里复用它，保持两条链路同一条规则。
                        ((StringBuilder) acc.get("arguments")).append(argumentsToJson(args));
                    }
                }
            }
        }

        void finish() {
            // ⚠ 必须按键的**并集**遍历，不能拿 `size()` 当上界。
            //
            //   原来写的是 `int n = max(content.size(), finish.size(), tools.size())`
            //   然后 `for (i = 0; i < n; i++) content.get(i)` —— 这假定 index 是
            //   稠密的 0..n-1。上游若只发 `index:1`（部分实现从 1 起编号，或
            //   n>1 时只回一个候选却把 index 标成 1），`get(0)` 得到 null，
            //   于是输出 `contents=[""]`、`choices=1` —— **整条回答被静默丢弃**，
            //   客户端收到「200 + 空回答」，正是本项目最忌讳的假成功。
            //   反过来 index 有空洞（0、2）时会产出 4 个幽灵候选。
            java.util.TreeSet<Integer> keys = new java.util.TreeSet<>();
            keys.addAll(content.keySet());
            keys.addAll(finish.keySet());
            keys.addAll(tools.keySet());
            if (keys.isEmpty()) {
                // 一帧 choices 都没有：交给调用方判断（`sawData` 已知）
                out.choices = out.sawData ? 1 : 0;
                for (int i = 0; i < out.choices; i += 1) {
                    out.contents.add("");
                    out.reasonings.add("");
                    out.finishes.add("stop");
                    out.toolCalls.add(new ArrayList<Map<String, Object>>());
                }
                return;
            }
            for (int idx : keys) {
                StringBuilder c = content.get(idx);
                out.contents.add(c == null ? "" : c.toString());
                StringBuilder r = reasoning.get(idx);
                out.reasonings.add(r == null ? "" : r.toString());
                String f = finish.get(idx);
                TreeMap<Integer, Map<String, Object>> slot = tools.get(idx);
                if (!"".equals(f == null ? "" : f)) {
                    out.finishes.add(f);
                } else {
                    out.finishes.add(slot != null && !slot.isEmpty() ? "tool_calls" : "stop");
                }
                List<Map<String, Object>> list = new ArrayList<>();
                if (slot != null) list.addAll(slot.values());
                out.toolCalls.add(list);
            }
            out.choices = keys.size();
        }

        private static void appendText(TreeMap<Integer, StringBuilder> map, int index, String text) {
            if (text == null || text.isEmpty()) return;
            StringBuilder sb = map.get(index);
            if (sb == null) {
                sb = new StringBuilder();
                map.put(index, sb);
            }
            sb.append(text);
        }

        /** 取第一个非空字段（`optString` 对 null 会给 "null" 字样，这里过滤掉）。 */
        private static String firstNonEmpty(JSONObject o, String key) {
            if (!o.has(key)) return "";
            String v = o.optString(key, "");
            if (v == null || "null".equals(v)) return "";
            return v;
        }
    }

    /**
     * 把 `function.arguments` 归一成**字符串**。
     *
     * <p>OpenAI 的约定是字符串；若上游给了对象，必须序列化成 JSON 字符串，
     * 否则客户端拿到的是 `[object Object]` / `{path=a.txt}` 这类非 JSON 文本。
     * 大部分情况下入参本来就是字符串，这条路径零分配。
     */
    static String argumentsToJson(Object args) {
        if (args == null || JSONObject.NULL.equals(args)) return "";
        if (args instanceof String) return (String) args;
        if (args instanceof JSONObject || args instanceof JSONArray) {
            try {
                return String.valueOf(args);
            } catch (Exception e) {
                return "{}";
            }
        }
        // ⚠ 桌面验证的 org.json 替身把嵌套对象存成 Map/List（Android 版是
        //   JSONObject/JSONArray）。两条路径都要能序列化，否则「对象型
        //   arguments」在真机上正常、在离线验证里变成 `{path=a.txt}`。
        if (args instanceof java.util.Map || args instanceof java.util.List) {
            StringBuilder sb = new StringBuilder(64);
            appendPlainJson(sb, args);
            return sb.toString();
        }
        // 数字 / 布尔：都退化成 JSON 字面量
        String s = String.valueOf(args);
        return "null".equals(s) ? "" : s;
    }

    /** 把 Map / List / 标量写成 JSON（只用于「替身返回 Map」这条兼容路径）。 */
    private static void appendPlainJson(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
            return;
        }
        if (v instanceof java.util.Map) {
            sb.append('{');
            boolean first = true;
            for (Object o : ((java.util.Map<?, ?>) v).entrySet()) {
                java.util.Map.Entry<?, ?> e = (java.util.Map.Entry<?, ?>) o;
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(escapeJson(String.valueOf(e.getKey()))).append("\":");
                appendPlainJson(sb, e.getValue());
            }
            sb.append('}');
            return;
        }
        if (v instanceof java.util.List) {
            sb.append('[');
            boolean first = true;
            for (Object o : (java.util.List<?>) v) {
                if (!first) sb.append(',');
                first = false;
                appendPlainJson(sb, o);
            }
            sb.append(']');
            return;
        }
        if (v instanceof Boolean || v instanceof Number) {
            sb.append(v);
            return;
        }
        sb.append('"').append(escapeJson(String.valueOf(v))).append('"');
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i += 1) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    // -----------------------------------------------------------------------
    // 输出
    // -----------------------------------------------------------------------

    /**
     * CodeArts 的业务错误码 → 一句能动手的话。
     *
     * <p>为什么必须翻译：上游这些码的文案要么是英文缩写，要么干脆不写
     * 「该怎么办」。用户在 App 里看到 `TM.00001041` 只会以为网关坏了，
     * 而真实原因是「免费档每账号 3 个并发会话，已经占满」——
     * 处置是「等约 2 分钟」或「换模型」，不是重装 App。
     *
     * <p>码表来源：参考实现（dsh-codearts）逐条实测记录，见 upstream.ts 的常量。
     *
     * @param code 上游 error_code
     * @param msg  上游 error_msg（原样保留在末尾，便于报障）
     * @return 面向用户的说明
     */
    static String describeCodeArtsError(String code, String msg) {
        String base;
        if ("TM.00001041".equals(code)) {
            base = "CodeArts 并发会话已达上限（免费档每账号 3 个），请等约 2 分钟或换一个模型";
        } else if ("TM.00001050".equals(code)) {
            base = "CodeArts 积分已用尽，请到 CodeArts 控制台查看额度";
        } else if ("InferHub.4004.200".equals(code)) {
            base = "该模型是 CodeArts 的限时福利，当前账号未获得资格";
        } else if ("InferHub.001001005.400".equals(code)) {
            base = "CodeArts 判定请求参数非法（最常见是 max_tokens 过大或 prompt 超出窗口）";
        } else if (code.startsWith("InferHub.ModelArts.") && code.endsWith(".429")) {
            base = "CodeArts 模型级 TPM 配额超限，请稍后或换账号";
        } else if (code.startsWith("TM.")) {
            base = "CodeArts 拒绝了这次请求（业务码 " + code + "）";
        } else {
            base = "CodeArts 上游返回错误（" + code + "）";
        }
        if (msg == null || msg.isEmpty()) return base;
        return base + "。上游原话：" + msg;
    }

    /**
     * 把聚合结果组装成 OpenAI 的 {@code chat.completion}。
     *
     * @param r            聚合结果
     * @param fallbackId   id 缺失时用的兜底
     * @param fallbackModel 模型名缺失时用的兜底
     */
    public static JSONObject toCompletion(Result r, String fallbackId, String fallbackModel) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("id", r == null || r.id.isEmpty() ? fallbackId : r.id);
            resp.put("object", "chat.completion");
            resp.put("created", r == null || r.created <= 0
                    ? System.currentTimeMillis() / 1000L : r.created);
            resp.put("model", r == null || r.model.isEmpty() ? fallbackModel : r.model);

            JSONArray choices = new JSONArray();
            int n = r == null ? 0 : r.choices;
            for (int i = 0; i < n; i += 1) {
                JSONObject msg = new JSONObject();
                msg.put("role", "assistant");
                String text = r.contents.get(i);
                // 只有工具调用时 content 必须是 null（OpenAI 的约定），
                // 空串会让部分客户端认为「有内容但是空的」而不去执行工具。
                boolean tools = r.toolCalls.get(i) != null && !r.toolCalls.get(i).isEmpty();
                if (text.isEmpty() && tools) {
                    msg.put("content", JSONObject.NULL);
                } else {
                    msg.put("content", text);
                }
                String reasoning = r.reasonings.get(i);
                if (!reasoning.isEmpty()) msg.put("reasoning_content", reasoning);
                if (tools) msg.put("tool_calls", buildToolCalls(r.toolCalls.get(i)));

                JSONObject choice = new JSONObject();
                choice.put("index", i);
                choice.put("message", msg);
                choice.put("finish_reason", r.finishes.get(i));
                choices.put(choice);
            }
            resp.put("choices", choices);
            if (r != null && r.usage != null) {
                resp.put("usage", normalizeUsage(r.usage));
            }
        } catch (Exception e) {
            // ⚠ 原来这里返回一个 `{"error":…}` 对象，而调用方是
            //   `writeRaw(out, 200, …, toCompletion(...).toString())` ——
            //   于是**HTTP 200 + error 体**：客户端按成功分支走，再取
            //   `choices[0]` 就崩了。现在返回 null，由调用方决定状态码。
            return null;
        }
        return resp;
    }

    /** 组装 tool_calls 数组（arguments 必须是**字符串**，不是对象）。 */
    private static JSONArray buildToolCalls(List<Map<String, Object>> list) {
        JSONArray arr = new JSONArray();
        for (Map<String, Object> tc : list) {
            try {
                JSONObject one = new JSONObject();
                Object idx = tc.get("index");
                one.put("index", idx instanceof Integer ? (Integer) idx : 0);
                String id = String.valueOf(tc.get("id"));
                one.put("id", id.isEmpty() || "null".equals(id) ? "" : id);
                one.put("type", String.valueOf(tc.get("type")));
                JSONObject fn = new JSONObject();
                String name = String.valueOf(tc.get("name"));
                fn.put("name", "null".equals(name) ? "" : name);
                Object args = tc.get("arguments");
                fn.put("arguments", args == null ? "" : args.toString());
                one.put("function", fn);
                arr.put(one);
            } catch (Exception ignored) {
                // 单个工具调用组装失败不应吞掉整条回答
            }
        }
        return arr;
    }

    /** usage 字段名归一（Anthropic 的 input/output_tokens 也吃）。 */
    static JSONObject normalizeUsage(JSONObject raw) {
        int in = raw.optInt("prompt_tokens", -1);
        int outTok = raw.optInt("completion_tokens", -1);
        if (in < 0) in = raw.optInt("input_tokens", 0);
        if (outTok < 0) outTok = raw.optInt("output_tokens", 0);
        int total = raw.optInt("total_tokens", -1);
        if (total < 0) total = in + outTok;
        JSONObject u = new JSONObject();
        try {
            u.put("prompt_tokens", in);
            u.put("completion_tokens", outTok);
            u.put("total_tokens", total);
        } catch (Exception ignored) {
        }
        return u;
    }
}
