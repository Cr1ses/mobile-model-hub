package com.wbgateway;

import org.json.JSONObject;

/**
 * OpenAI 流式分片（`chat.completion.chunk`）的**直接拼装**：纯正文增量的快路径。
 *
 * <h3>为什么要有它</h3>
 *
 * <p>一条回答里 95% 以上的帧都是「正文增量」：
 *
 * <pre>
 * data: {"id":"…","object":"chat.completion.chunk","created":…,"model":"…",
 *        "choices":[{"index":0,"delta":{"content":"…"}}]}
 * </pre>
 *
 * <p>旧实现每来一个增量就 {@code new} 四个 {@code JSONObject} / 一个 {@code JSONArray}
 * （delta → choice → choices → chunk），再让 org.json 把整棵对象树序列化一遍。
 * 这些对象用完即弃，纯粹是为了「得到上面这行字」。ZCode / MiniMax 这两条要逐帧
 * 翻译的链路上，它就是每帧成本里最大的一块，也是流式过程中垃圾的主要来源
 * （手机上表现为输出过程中的 GC 抖动）。
 *
 * <h3>输出与原实现逐字节一致（在 Android 上）</h3>
 *
 * <p>Android 的 {@code JSONObject} 用 {@code LinkedHashMap} 存键，序列化按插入顺序；
 * 字符串转义由 {@code JSONStringer.string()} 负责。这里照着同一条路径手写：
 * 键顺序相同、数字格式相同（整数不带小数点）、转义规则相同 —— 所以发到客户端的
 * 字节一个都没变。
 *
 * <p>⚠ 桌面验证用的是开源版 org.json 替身，它的键顺序（HashMap）与 {@code /} 的
 * 转义和 Android 不同。所以「快路径 vs 通用路径」的逐字节比较只在 Android 上成立；
 * 桌面上的等价性断言比较的是**解析后的 JSON**。
 */
final class ChunkFrames {

    private ChunkFrames() {
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /**
     * 追加一条「纯正文增量」分片（含 {@code data: } 前缀与结尾空行）。
     *
     * @param finishReason 收尾帧的 {@code finish_reason}；中间帧传 null（不写该字段）
     */
    static void appendContentDelta(StringBuilder out, String id, long created, String model,
                                   String text, String finishReason) {
        int room = 72 + id.length() + model.length() + text.length();
        if (finishReason != null) room += finishReason.length() + 18;
        out.ensureCapacity(out.length() + room);
        out.append("data: {\"id\":");
        appendJsonString(out, id);
        out.append(",\"object\":\"chat.completion.chunk\",\"created\":").append(created)
                .append(",\"model\":");
        appendJsonString(out, model);
        out.append(",\"choices\":[{\"index\":0,\"delta\":{\"content\":");
        appendJsonString(out, text);
        out.append('}');
        if (finishReason != null) {
            out.append(",\"finish_reason\":");
            appendJsonString(out, finishReason);
        }
        out.append("}]}\n\n");
    }

    /**
     * 与 Android {@code JSONStringer.string()} 逐字符一致的 JSON 字符串转义。
     *
     * <p>要点：{@code /} 也会被写成 {@code \/}（开源版 org.json 只在 {@code <} 之后才转义）；
     * 0x1F 以下的控制字符写成「反斜杠 + u + 四位小写十六进制」。
     */
    static void appendJsonString(StringBuilder out, String s) {
        out.append('"');
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                case '\\':
                case '/':
                    out.append('\\').append(c);
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                default:
                    if (c <= 0x1F) {
                        out.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xF]);
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
    }

    /**
     * {@code delta} 是否「只有 {@code content} 一个键、且值是字符串」。
     *
     * <p>只有这种情况能走快路径：其余形状（{@code role}、{@code tool_calls}、
     * {@code reasoning_content}、空 delta + finish_reason）仍交给通用路径。
     */
    static boolean isPlainContentDelta(JSONObject delta) {
        if (delta == null || delta.length() != 1) return false;
        return delta.opt("content") instanceof String;
    }
}
