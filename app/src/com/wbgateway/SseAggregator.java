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
            while ((n = rest.read(buf)) > 0) all.write(buf, 0, n);
        }
        return aggregateText(new String(all.toByteArray(), StandardCharsets.UTF_8));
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
            if ("[DONE]".equals(data)) return;

            JSONObject chunk;
            try {
                chunk = new JSONObject(data);
            } catch (Exception e) {
                // 单帧坏了不影响整体：聚合的目标是「尽量给出正文」。
                // 但如果首帧就是坏 JSON，让它继续跑完仍是正确的（后面可能正常）。
                return;
            }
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
                out.streamError = msg.isEmpty() ? data : msg;
                return;
            }
            if (chunk.optJSONArray("choices") == null) {
                String code = chunk.optString("code", "");
                String msg = chunk.optString("message", "");
                // 只有「有 code 或 message」才算错误；纯 usage 帧（只有 usage 字段）
                // 和纯 id 帧（心跳）不能被误判成错误。
                if (!code.isEmpty() || !msg.isEmpty()) {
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
                        ((StringBuilder) acc.get("arguments")).append(String.valueOf(args));
                    }
                }
            }
        }

        void finish() {
            // 没有任何 choices 但有 error → 交给调用方按错误处理
            int n = Math.max(content.size(), Math.max(finish.size(), tools.size()));
            if (n <= 0) n = out.sawData ? 1 : 0;
            for (int i = 0; i < n; i += 1) {
                StringBuilder c = content.get(i);
                out.contents.add(c == null ? "" : c.toString());
                StringBuilder r = reasoning.get(i);
                out.reasonings.add(r == null ? "" : r.toString());
                String f = finish.get(i);
                TreeMap<Integer, Map<String, Object>> slot = tools.get(i);
                if (!"".equals(f == null ? "" : f)) {
                    out.finishes.add(f);
                } else {
                    out.finishes.add(slot != null && !slot.isEmpty() ? "tool_calls" : "stop");
                }
                List<Map<String, Object>> list = new ArrayList<>();
                if (slot != null) list.addAll(slot.values());
                out.toolCalls.add(list);
            }
            out.choices = n;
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

    // -----------------------------------------------------------------------
    // 输出
    // -----------------------------------------------------------------------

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
            // 组装失败也要给出结构合法的错误，别返回半截 JSON
            JSONObject err = new JSONObject();
            try {
                JSONObject inner = new JSONObject();
                inner.put("message", "聚合流式响应失败：" + e);
                inner.put("type", "internal_error");
                err.put("error", inner);
            } catch (Exception ignored) {
            }
            return err;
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
