package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * 会话亲和键（WorkBuddy 的 `X-Conversation-ID`）—— **纯逻辑，零 Android 依赖**。
 *
 * <h3>为什么不再「每请求随机 UUID」</h3>
 *
 * 上游拿 `X-Conversation-ID` 做**提示词缓存与路由亲和**。每轮换一个 id，等于
 * 每轮都让上游重新预热前缀缓存，同时不断制造「同一会话、不同身份」的指纹差异 ——
 * 后者正是风控最容易抓的那类模式。
 *
 * <h3>为什么是「前缀派生」而不是「宿主会话 id」</h3>
 *
 * 一个会话里只有**前缀**是稳定的：模型、system 提示词、首条真实用户消息。
 * 追加的历史、工具调用、assistant 回复每轮都在变，不能进哈希 —— 否则 key
 * 每轮都变，等于没做亲和。
 *
 * <p>另一端：宿主会话 id 也**不能**直接上链（它是本地身份，且会跨会话泄露关联）。
 * 这里只用「前缀的哈希」，既不掺账号/设备信息，也不暴露宿主会话。
 *
 * <h3>与参考实现的语义对齐（dsh-connect-workbuddy route A）</h3>
 *
 * <pre>
 * key = SHA-256( JSON[ scheme, model, systemText, firstUserText ] )
 * 输出摆成 UUID v4 形状（上游只校验形状，不校验内容）
 * </pre>
 *
 * 三个字段任一为空就算「派生失败」，退回随机 id：**宁可不亲和，也不要所有会话
 * 共用一个 id**（那等于把全部流量塞进一个路由桶，比随机更糟）。
 *
 * <p>域分隔串 `dsh-stable-conversation-id/v1` 与参考实现同名，保证两边派生的
 * key 落在同一命名空间；换 scheme 就等于换一整批 key，它是版本边界。
 */
public final class ConversationKey {

    /** 与参考实现同名的域分隔串（= key 的版本边界）。 */
    static final String SCHEME = "dsh-stable-conversation-id/v1";

    private ConversationKey() {
    }

    /** 共享的安全随机源（每次请求都要用，不重复构造）。 */
    private static final SecureRandom RNG = new SecureRandom();

    /**
     * 生成一个随机的 64 位 hex 串（32 字节）。
     *
     * <p>给「派生失败」与 CodeArts 的 chat_id 兜底用。
     */
    public static String randomHex32() {
        byte[] raw = new byte[16];
        RNG.nextBytes(raw);
        return toHex(raw);
    }

    /**
     * 派生会话亲和键。
     *
     * @param model     上游协议里的模型 id（**规范化之后**的，否则大小写变化会换 key）
     * @param system    system 文本（可为 null / 空）
     * @param messages  已整形的 messages 数组
     * @return UUID v4 形状的亲和键；派生失败返回 {@code null}
     */
    public static String derive(String model, String system, JSONArray messages) {
        if (model == null || model.isEmpty()) return null;
        String systemText = system == null ? "" : system;
        if (systemText.trim().isEmpty()) return null;

        String firstUserText = null;
        if (messages != null) {
            for (int i = 0; i < messages.length(); i += 1) {
                JSONObject message = messages.optJSONObject(i);
                if (message == null) continue;
                if (!"user".equals(message.optString("role", ""))) continue;
                String text = contentToText(message.opt("content"));
                if (text.trim().isEmpty()) continue;   // 空 user 不参与：它常是客户端占位
                firstUserText = text;
                break;
            }
        }
        if (firstUserText == null) return null;

        JSONArray tuple = new JSONArray();
        tuple.put(SCHEME);
        tuple.put(model);
        tuple.put(systemText);
        tuple.put(firstUserText);
        byte[] digest = sha256(tuple.toString());
        if (digest == null) return null;
        return asUuidV4(digest);
    }

    /**
     * 从 OpenAI 请求体直接派生（system 可能在顶层字段，也可能在 messages 里）。
     *
     * <p>为什么两处都要看：客户端把 system 放哪一处都有可能，而它不是同一个值
     * 就不是同一个前缀 —— 漏看一处会让「带 system」的请求全部退化成随机 id。
     *
     * @param body 客户端原始请求体
     * @return 亲和键；派生失败返回 {@code null}
     */
    public static String deriveFromRequest(JSONObject body) {
        if (body == null) return null;
        String model = body.optString("model", "");
        if (model.isEmpty()) return null;

        String system = body.optString("system", "");
        if (system.trim().isEmpty()) {
            JSONArray messages = body.optJSONArray("messages");
            if (messages != null) {
                for (int i = 0; i < messages.length(); i += 1) {
                    JSONObject message = messages.optJSONObject(i);
                    if (message == null) continue;
                    String role = message.optString("role", "");
                    if (!"system".equals(role) && !"developer".equals(role)) continue;
                    String text = contentToText(message.opt("content"));
                    if (!text.trim().isEmpty()) {
                        system = text;
                        break;
                    }
                }
            }
        }
        return derive(model, system, body.optJSONArray("messages"));
    }

    /**
     * 派生失败时的兜底：给一个随机 UUID v4 形状的值。
     *
     * <p>为什么不是直接 {@code randomUUID()}：形状必须一致。上游对三个会话头
     * 只做形状校验，混用两种形状（带连字符 / 不带）会让日志里的关联断掉。
     */
    public static String randomUuidV4() {
        byte[] raw = new byte[16];
        RNG.nextBytes(raw);
        return asUuidV4(raw);
    }

    /** 把任意长度的字节摘要摆成 UUID v4 形状（第 13 位固定 4，第 17 位取 8/9/a/b）。 */
    static String asUuidV4(byte[] digest) {
        if (digest == null || digest.length < 16) return randomUuidV4();
        String hex = toHex(digest);
        String h = hex.length() >= 32 ? hex.substring(0, 32) : hex;
        char variant = "89ab".charAt(Integer.parseInt(h.substring(16, 17), 16) & 0x3);
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-4" + h.substring(13, 16)
                + "-" + variant + h.substring(17, 20) + "-" + h.substring(20, 32);
    }

    /**
     * 内容 → 参与哈希的文本。
     *
     * <p>块数组里只取文本块，非文本块（图片等）用类型占位。为什么不序列化整个块：
     * 图片的 base64 每次都可能不同（重新编码），把它算进去会让同一张图换 key。
     */
    static String contentToText(Object content) {
        if (content == null) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray blocks = (JSONArray) content;
            StringBuilder sb = new StringBuilder(64);
            for (int i = 0; i < blocks.length(); i += 1) {
                JSONObject block = blocks.optJSONObject(i);
                if (block == null) {
                    Object raw = blocks.opt(i);
                    if (raw instanceof String) sb.append((String) raw);
                    continue;
                }
                String text = block.optString("text", "");
                if (!text.isEmpty()) {
                    sb.append(text);
                    continue;
                }
                String type = block.optString("type", "");
                if (!type.isEmpty()) sb.append('[').append(type).append(']');
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    /** SHA-256；失败返回 null（调用方退回随机 id）。 */
    static byte[] sha256(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /** 字节 → 小写 hex。 */
    static String toHex(byte[] bytes) {
        if (bytes == null) return "";
        char[] table = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i += 1) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = table[v >>> 4];
            out[i * 2 + 1] = table[v & 0x0F];
        }
        return new String(out);
    }
}
