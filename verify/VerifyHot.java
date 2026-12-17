import com.wbgateway.Channel;
import com.wbgateway.Gateway;
import com.wbgateway.LoginProviders;
import com.wbgateway.MinimaxBridge;
import com.wbgateway.Sse;
import com.wbgateway.ZcodeBridge;
import com.wbgateway.ZcodeIdentity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 热路径验证（第五批）：每条请求**最多解析一次、序列化一次**、正文增量的
 * 直接拼帧、SSE 单行 data 不再编解码三遍、配置拉取失败后的退避。
 *
 * <p>这一批不改变任何成功响应的字节（Android 上）。所以断言分两类：
 * <ul>
 *   <li>**等价性**：新旧两条路径对同一份输入给出相同结果；</li>
 *   <li>**真的省了**：用计数的方式证明「只做了一次」，而不是只看结果对不对
 *       —— 结果对的实现完全可能多做两遍功。</li>
 * </ul>
 *
 * <p>全程不联网：默认 {@link ProxySelector} 被换成「只有回环可达」的实现，
 * 任何外部地址都会立刻连接失败。配置拉取那一节正是要靠「不可达」来验证退避。
 */
public class VerifyHot {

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

    static void section(String title) {
        System.out.println();
        System.out.println("=== " + title + " ===");
    }

    /** 解析后比较（桌面验证用的 org.json 替身键顺序与 Android 不同，不能比字节）。 */
    static boolean sameJson(String a, String b) {
        try {
            return new JSONObject(a).toString().equals(new JSONObject(b).toString());
        } catch (Exception e) {
            return false;
        }
    }

    /** 取出 `data: {...}` 帧里的 JSON。 */
    static String frameJson(String frame) {
        return frame.substring(frame.indexOf('{'), frame.lastIndexOf('}') + 1);
    }

    // ------------------------------------------------------------------
    // 断网：只有回环可达，并统计「试图访问外部地址」的次数
    // ------------------------------------------------------------------

    static final AtomicInteger externalAttempts = new AtomicInteger();

    static void blockNetwork() {
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                String h = uri.getHost();
                if ("127.0.0.1".equals(h) || "localhost".equals(h)) {
                    return Collections.singletonList(Proxy.NO_PROXY);
                }
                externalAttempts.incrementAndGet();
                // 指向一个没人监听的端口：立刻连接失败
                return Collections.singletonList(
                        new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", 9)));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) { }
        });
    }

    public static void main(String[] args) throws Exception {
        blockNetwork();

        String raw = "{\"model\":\"m1\",\"stream\":false,\"max_tokens\":64,\"messages\":["
                + "{\"role\":\"user\",\"content\":\"你好 \\\"引号\\\" \\/ 反斜杠\\\\ 与emoji 😀\"}]}";

        // --------------------------------------------------------------
        section("1. 请求体：每条请求最多序列化一次");

        // 会数自己 toString() 次数的 JSONObject —— 「只做了一次」要靠它来证明
        final int[] serializations = {0};
        JSONObject counted = new JSONObject(raw) {
            @Override
            public String toString() {
                serializations[0] += 1;
                return super.toString();
            }
        };
        Channel plain = new Channel("api", "代理", "http://127.0.0.1:1/v1");
        plain.apiKeys.add("sk");
        plain.cachedModels.add("m1");

        byte[] lazyPlain = Gateway.shapeUpstreamPayload(null, counted, plain, null);
        check("无整形（惰性）：恰好序列化一次", serializations[0] == 1, "toString ×" + serializations[0]);
        check("无整形（惰性）：字节等于预先序列化的结果",
                new String(lazyPlain, StandardCharsets.UTF_8).equals(new JSONObject(raw).toString()), "");

        serializations[0] = 0;
        LoginProviders.Spec wbSpec = LoginProviders.specOf(LoginProviders.WB_INTL);
        JSONObject countedWb = new JSONObject(raw) {
            @Override
            public String toString() {
                serializations[0] += 1;
                return super.toString();
            }
        };
        byte[] lazyWb = Gateway.shapeUpstreamPayload(null, countedWb, plain, wbSpec);
        check("有整形（WorkBuddy）：只序列化一次（旧实现是两次）", serializations[0] == 1,
                "toString ×" + serializations[0]);
        byte[] eagerWb = Gateway.shapeUpstreamPayload(raw, new JSONObject(raw), plain, wbSpec);
        check("有整形：与字符串版结果逐字节一致", java.util.Arrays.equals(lazyWb, eagerWb), "");
        String shapedText = new String(lazyWb, StandardCharsets.UTF_8);
        check("整形确实生效（强制流式）", shapedText.contains("\"stream\":true"), "");
        check("整形后 messages 仍在（没有被丢）", new JSONObject(shapedText).optJSONArray("messages").length() >= 1, "");

        // CodeArts：独立分支的整形
        JSONObject caChanged = new JSONObject("{\"model\":\"m1\",\"max_completion_tokens\":123456,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        String caLazy = Gateway.shapeCodeArtsPayload(null, caChanged, plain, "m1");
        String caStr = Gateway.shapeCodeArtsPayload("{\"model\":\"m1\",\"max_completion_tokens\":123456,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", plain, "m1");
        check("CodeArts（惰性）：与字符串版结果一致", sameJson(caLazy, caStr), caLazy);
        check("CodeArts：max_completion_tokens 已归一成 max_tokens", new JSONObject(caLazy).has("max_tokens"), "");
        JSONObject caSame = new JSONObject("{\"model\":\"m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        String caUnchanged = Gateway.shapeCodeArtsPayload(null, caSame, plain, "m1");
        check("CodeArts 无改动（没有原文可发）：序列化一次而不是返回 null", caUnchanged != null
                && sameJson(caUnchanged, "{\"model\":\"m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"), "");
        check("CodeArts 字符串版无改动仍返回原文（旧行为不变）",
                "{\"model\":\"m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}".equals(
                        Gateway.shapeCodeArtsPayload("{\"model\":\"m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", plain, "m1")), "");

        // Qoder：infer 请求体
        String qFromObject = Gateway.buildQoderInferBody("qmodel", new JSONObject(raw), null);
        String qFromString = Gateway.buildQoderInferBody("qmodel", raw, null);
        check("Qoder：对象版与字符串版结果一致（随机 id 除外）",
                sameJson(stripRandomIds(qFromObject), stripRandomIds(qFromString)), "");
        check("Qoder：对象版真的带上了历史消息", new JSONObject(qFromObject).optJSONArray("messages").length() == 1, "");
        String qNull = Gateway.buildQoderInferBody("qmodel", (JSONObject) null, null);
        String qBad = Gateway.buildQoderInferBody("qmodel", "not json at all", null);
        check("Qoder：传 null 对象等价于「字符串解析失败」", sameJson(stripRandomIds(qNull), stripRandomIds(qBad)), "");

        // --------------------------------------------------------------
        section("2. 正文增量：直接拼帧（输出与 Android 的 org.json 逐字节一致）");

        String tricky = "a/b \"q\" \\x\n\t\u0001\u001f\b\f\r 汉字 😀";
        // 用 org.json 自己来编码这段「难缠」文本，避免手写转义写错
        JSONObject textEvent = new JSONObject().put("type", "content_block_delta").put("index", 0)
                .put("delta", new JSONObject().put("type", "text_delta").put("text", tricky));
        ZcodeBridge.StreamTranslator tr = new ZcodeBridge.StreamTranslator("m1");
        tr.onEvent(new JSONObject("{\"type\":\"message_start\",\"message\":{\"id\":\"msg_9\",\"model\":\"GLM-5.3\"}}"));
        String zFrame = tr.onEvent(textEvent);
        // 传了兜底模型名时，模型以它为准（message_start 里的 model 只在没传时才用）
        String want = "data: {\"id\":\"msg_9\",\"object\":\"chat.completion.chunk\",\"created\":0,\"model\":\"m1\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\\/b \\\"q\\\" \\\\x\\n\\t\\u0001\\u001f\\b\\f\\r 汉字 😀\"}}]}\n\n";
        check("ZCode 正文帧：字节与 Android JSONStringer 的转义一致（/ → \\/、控制字符小写 \\u00xx）",
                zFrame.replaceFirst("\"created\":\\d+", "\"created\":0").equals(want), zFrame);
        JSONObject expected = new JSONObject().put("id", "msg_9").put("object", "chat.completion.chunk")
                .put("created", 0).put("model", "m1").put("choices", new JSONArray().put(
                        new JSONObject().put("index", 0).put("delta", new JSONObject().put("content", tricky))));
        check("ZCode 正文帧：与通用 org.json 拼装的结果语义相同",
                sameJson(frameJson(zFrame).replaceFirst("\"created\":\\d+", "\"created\":0"), expected.toString()), "");

        // 非正文帧仍走通用路径：工具调用首片必须带 id / name / 空 arguments
        ZcodeBridge.StreamTranslator tool = new ZcodeBridge.StreamTranslator("m1");
        tool.onEvent(new JSONObject("{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"read_file\",\"input\":{}}}"));
        String toolFrame = tool.onEvent(new JSONObject("{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"path\\\":\"}}"));
        JSONObject toolDelta = new JSONObject(frameJson(toolFrame)).optJSONArray("choices").optJSONObject(0)
                .optJSONObject("delta");
        check("ZCode 工具参数增量：仍产出 tool_calls（通用路径没被快路径抢走）",
                toolDelta.optJSONArray("tool_calls").optJSONObject(0).optJSONObject("function")
                        .optString("arguments").equals("{\"path\":"),
                        toolFrame);

        // 收尾帧：delta 为空 + finish_reason —— 同样不是「纯正文」，必须照旧
        ZcodeBridge.StreamTranslator fin = new ZcodeBridge.StreamTranslator("m1");
        fin.onEvent(new JSONObject("{\"type\":\"message_start\",\"message\":{\"id\":\"m\"}}"));
        fin.onEvent(new JSONObject("{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"text_delta\",\"text\":\"好\"}}"));
        String finFrame = fin.onEvent(new JSONObject("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}"));
        // end_turn 在 OpenAI 这边叫 stop
        check("ZCode 收尾帧：delta 为空且带 finish_reason",
                finFrame.contains("\"delta\":{}") && finFrame.contains("\"finish_reason\":\"stop\""), finFrame);

        // MiniMax：同一条快路径
        MinimaxBridge.StreamTranslator mm = new MinimaxBridge.StreamTranslator("m1");
        mm.onEvent("", "{\"type\":\"message_start\",\"message\":{\"id\":\"mm1\",\"usage\":{\"input_tokens\":7}}}");
        mm.onEvent("", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
        String mmFrame = mm.onEvent("", new JSONObject().put("type", "content_block_delta").put("index", 0)
                .put("delta", new JSONObject().put("type", "text_delta").put("text", tricky)).toString());
        // MiniMax 的分片 id 由翻译器自己生成（chatcmpl-minimax-随机串），比较前抹平
        String mmFlat = mmFrame.replaceFirst("\"id\":\"[^\"]*\"", "\"id\":\"\"")
                .replaceFirst("\"created\":\\d+", "\"created\":0");
        String mmWant = "data: {\"id\":\"\",\"object\":\"chat.completion.chunk\",\"created\":0,\"model\":\"m1\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\\/b \\\"q\\\" \\\\x\\n\\t\\u0001\\u001f\\b\\f\\r 汉字 😀\"}}]}\n\n";
        check("MiniMax 正文帧：字节与 Android 的转义一致", mmFlat.equals(mmWant), mmFrame);
        String mmId = new JSONObject(frameJson(mmFrame)).optString("id");
        check("MiniMax 正文帧：与通用 org.json 拼装的结果语义相同",
                sameJson(frameJson(mmFrame).replaceFirst("\"created\":\\d+", "\"created\":0"),
                        new JSONObject().put("id", mmId).put("object", "chat.completion.chunk")
                        .put("created", 0).put("model", "m1").put("choices", new JSONArray().put(
                                new JSONObject().put("index", 0).put("delta", new JSONObject().put("content", tricky))))
                        .toString()), "");

        // --------------------------------------------------------------
        section("3. SSE 读取：单行 data 不再「解码 → 编码 → 再解码」");

        String stream = "event: x\r\ndata: a\r\ndata: b\r\n\r\n"
                + "data:\n\n"
                + ": ping\n\n"
                + "data: 汉字\n";
        Sse.Reader reader = new Sse.Reader(
                new ByteArrayInputStream(stream.getBytes(StandardCharsets.UTF_8)), 1024);
        boolean ok1 = reader.next() && "a\nb".equals(reader.event().data) && reader.event().hasData
                && "x".equals(reader.event().eventName);
        check("多行 data 用 \\n 拼接，event 名照常给出", ok1, reader.event().data);
        boolean ok2 = reader.next() && reader.event().hasData && reader.event().data.isEmpty();
        check("空的 data 行：hasData 为真且 data 是空串", ok2, "");
        boolean ok3 = reader.next() && !reader.event().hasData && ": ping".equals(reader.event().rawLine);
        check("注释行不进 data（rawLine 可读）", ok3, reader.event().rawLine);
        boolean ok4 = reader.next() && "汉字".equals(reader.event().data);
        check("流结束时未闭合的事件也交出来", ok4, reader.event().data);
        boolean ok5 = !reader.next();
        check("之后没有更多事件", ok5, "");
        reader.close();
        // 单行 data 是绝大多数事件：值必须是那一行去掉前缀后的原文
        Sse.Reader single = new Sse.Reader(new ByteArrayInputStream(
                "data: {\"a\":1}\n\n".getBytes(StandardCharsets.UTF_8)), 1024);
        single.next();
        check("单行 data：原样给出（不多不少）", "{\"a\":1}".equals(single.event().data), single.event().data);
        single.close();

        // --------------------------------------------------------------
        section("4. ZCode 配置拉取：失败后按间隔退避，不再每条请求都同步卡一次");

        Field fAt = ZcodeIdentity.class.getDeclaredField("configFetchedAt");
        Field fFail = ZcodeIdentity.class.getDeclaredField("configFetchFailed");
        Field fVer = ZcodeIdentity.class.getDeclaredField("cachedVersion");
        Field fModels = ZcodeIdentity.class.getDeclaredField("cachedStartPlanModels");
        Field fGrants = ZcodeIdentity.class.getDeclaredField("cachedStartPlanGrants");
        Field fCaptcha = ZcodeIdentity.class.getDeclaredField("cachedCaptcha");
        fAt.setAccessible(true);
        fFail.setAccessible(true);
        fVer.setAccessible(true);
        fModels.setAccessible(true);
        fGrants.setAccessible(true);
        fCaptcha.setAccessible(true);
        long savedAt = fAt.getLong(null);
        boolean savedFail = fFail.getBoolean(null);
        Object savedVer = fVer.get(null);
        Object savedModels = fModels.get(null);
        Object savedGrants = fGrants.get(null);
        Object savedCaptcha = fCaptcha.get(null);
        try {
            long now = System.currentTimeMillis();
            fAt.setLong(null, now - 1_000);
            fFail.setBoolean(null, true);
            fVer.set(null, "");
            int before = externalAttempts.get();
            long t0 = System.nanoTime();
            String version = ZcodeIdentity.appVersion();
            long dtMs = (System.nanoTime() - t0) / 1_000_000;
            check("拉取失败后一分钟内：不再发请求、立即返回",
                    externalAttempts.get() == before && fAt.getLong(null) == now - 1_000 && dtMs < 500,
                    externalAttempts.get() - before + " 次请求，耗时 " + dtMs + "ms");
            check("退避期间仍有版本号可用（兜底值）", version != null && !version.isEmpty(), version);

            fAt.setLong(null, now - 61_000);
            ZcodeIdentity.appVersion();
            check("超过一分钟才重试一次（时间戳被刷新）", fAt.getLong(null) >= now - 2_000,
                    String.valueOf(fAt.getLong(null)));
            check("重试仍然失败 → 重新进入退避", fFail.getBoolean(null), "");
            long at = fAt.getLong(null);
            ZcodeIdentity.appVersion();
            ZcodeIdentity.appVersion();
            check("退避窗口内后续调用不再发请求", fAt.getLong(null) == at, "");
        } finally {
            fAt.setLong(null, savedAt);
            fFail.setBoolean(null, savedFail);
            fVer.set(null, savedVer);
            fModels.set(null, savedModels);
            fGrants.set(null, savedGrants);
            fCaptcha.set(null, savedCaptcha);
        }

        // --------------------------------------------------------------
        section("5. 端到端：惰性请求体经真实网关 + 假上游（三条链路）");

        final int upPort = 19411;
        final int gwPort = 19412;
        com.sun.net.httpserver.HttpServer up = com.sun.net.httpserver.HttpServer.create(
                new InetSocketAddress("127.0.0.1", upPort), 0);
        final AtomicInteger plainHits = new AtomicInteger();
        final AtomicInteger wbHits = new AtomicInteger();
        final AtomicInteger zcHits = new AtomicInteger();
        up.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            // 把请求体读完（连接才能被复用/正常关闭）
            InputStream in = exchange.getRequestBody();
            byte[] sink = new byte[8192];
            while (in.read(sink) > 0) { }
            boolean zcode = path.contains("zcode");
            if (path.contains("plain")) plainHits.incrementAndGet();
            else if (path.contains("/wb/")) wbHits.incrementAndGet();
            else if (zcode) zcHits.incrementAndGet();
            if (path.contains("bad")) {
                byte[] body = "nope".getBytes(StandardCharsets.US_ASCII);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(500, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            try {
                exchange.sendResponseHeaders(200, 0);
                OutputStream o = exchange.getResponseBody();
                if (zcode) {
                    o.write(("event: message_start\n" + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_e\","
                            + "\"type\":\"message\",\"role\":\"assistant\",\"model\":\"glm-5.3\",\"content\":[],"
                            + "\"stop_reason\":null,\"usage\":{\"input_tokens\":12,\"output_tokens\":1}}}\n\n").getBytes(StandardCharsets.UTF_8));
                    o.write(("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,"
                            + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n").getBytes(StandardCharsets.UTF_8));
                    o.write(("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
                            + "\"delta\":{\"type\":\"text_delta\",\"text\":\"第一段/含斜杠 \\\"引号\\\"\"}}\n\n").getBytes(StandardCharsets.UTF_8));
                    o.write(("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,"
                            + "\"delta\":{\"type\":\"text_delta\",\"text\":\"第二段\"}}\n\n").getBytes(StandardCharsets.UTF_8));
                    o.write("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n".getBytes(StandardCharsets.UTF_8));
                    o.write("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}\n\n".getBytes(StandardCharsets.UTF_8));
                    o.write("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    o.write("data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"透传正文\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                    o.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                }
                o.flush();
            } catch (IOException ignored) {
            } finally {
                exchange.close();
            }
        });
        up.start();

        final List<Channel> channels = new ArrayList<>();
        Channel api = new Channel("api", "代理", "http://127.0.0.1:" + upPort + "/plain/v1");
        api.apiKeys.add("sk-up");
        api.cachedModels.add("m1");
        channels.add(api);
        Channel wb = new Channel();
        wb.id = "wb";
        wb.kind = Channel.KIND_LOGIN;
        wb.loginType = LoginProviders.WB_CN;
        wb.accessToken = "token-x";
        wb.domain = "www.codebuddy.cn";
        wb.baseUrl = "http://127.0.0.1:" + upPort + "/wb/v2";
        wb.cachedModels.add("glm-5.3");
        channels.add(wb);
        Channel zc = new Channel();
        zc.id = "zc";
        zc.kind = Channel.KIND_LOGIN;
        zc.loginType = LoginProviders.ZCODE;
        zc.accessToken = "access-x";
        zc.zcodeJwt = "jwt-x";
        zc.baseUrl = "http://127.0.0.1:" + upPort + "/zcode/api/v1/zcode-plan/anthropic/v1";
        zc.cachedModels.add("glm-5.3");
        channels.add(zc);

        Gateway.Store store = new Gateway.Store() {
            public String apiKey() { return "k-hot"; }
            public int port() { return gwPort; }
            public boolean lan() { return false; }
            public List<Channel> channels() { return new ArrayList<>(channels); }
            public Channel findChannel(String id) {
                for (Channel c : channels) if (c.id.equals(id)) return c;
                return null;
            }
            public void upsertChannel(Channel c) { }
            public String riskConfigJson() { return "{\"mode\":\"off\"}"; }
        };
        Gateway gw = new Gateway(store, new Gateway.Listener() {
            public void onLog(String line) { }
            public void onStateChanged(boolean running, int port) { }
        });
        gw.start();
        Thread.sleep(250);
        try {
            String body = "{\"model\":\"api:m1\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}";
            Resp r1 = post(gwPort, body);
            check("代理型：200 且透传正文", r1.status == 200 && r1.body.contains("透传正文") && r1.body.contains("[DONE]"),
                    "HTTP " + r1.status);

            String wbBody = "{\"model\":\"wb:glm-5.3\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}";
            Resp r2 = post(gwPort, wbBody);
            check("WorkBuddy：200 且正文到位（整形走的是惰性序列化）", r2.status == 200 && r2.body.contains("透传正文"),
                    "HTTP " + r2.status);

            String zcBody = "{\"model\":\"zc:glm-5.3\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}";
            Resp r3 = post(gwPort, zcBody);
            check("ZCode：200 且转出了正文帧", r3.status == 200 && r3.body.contains("\"content\":\"第一段\\/含斜杠 \\\"引号\\\"\"")
                    && r3.body.contains("\"content\":\"第二段\"") && r3.body.contains("data: [DONE]"),
                    "HTTP " + r3.status + " " + abbreviate(r3.body));
            check("ZCode：每条请求只打一次上游", zcHits.get() == 1, zcHits.get() + " 次");

            int before = externalAttempts.get();
            for (int i = 0; i < 3; i++) post(gwPort, zcBody);
            check("ZCode：连续 3 条请求不再各触发一次配置拉取（失败退避）",
                    externalAttempts.get() - before == 0, (externalAttempts.get() - before) + " 次");
            check("ZCode：4 条请求对应 4 次上游调用", zcHits.get() == 4, zcHits.get() + " 次");

            Resp r4 = post(gwPort, "{\"model\":\"zc:glm-5.3\",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}");
            check("ZCode 非流式：聚合出一条 chat.completion",
                    r4.status == 200 && r4.body.contains("\"content\":\"第一段/含斜杠 \\\"引号\\\"第二段\""),
                    "HTTP " + r4.status + " " + abbreviate(r4.body));
        } finally {
            gw.stop();
            up.stop(0);
        }

        System.out.println();
        System.out.println("=== 结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    static String abbreviate(String s) {
        if (s == null) return "";
        String one = s.replace("\n", "\\n");
        return one.length() > 160 ? one.substring(0, 160) + "…" : one;
    }

    static final java.util.regex.Pattern RANDOM_ID = java.util.regex.Pattern.compile(
            "\"(request_id|request_set_id|chat_record_id|session_id)\":\"[^\"]*\"");

    /** Qoder 的 infer 请求体里有四个随机 id，比较前抹平（桌面替身没有 remove()）。 */
    static String stripRandomIds(String json) {
        return RANDOM_ID.matcher(json).replaceAll("\"$1\":\"\"");
    }

    static final class Resp {
        int status;
        String body = "";
    }

    static Resp post(int port, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/v1/chat/completions")
                .openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Authorization", "Bearer k-hot");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "text/event-stream");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        OutputStream os = conn.getOutputStream();
        os.write(bytes);
        os.close();
        Resp r = new Resp();
        r.status = conn.getResponseCode();
        InputStream in = r.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        r.body = new String(readAll(in), StandardCharsets.UTF_8);
        in.close();
        conn.disconnect();
        return r;
    }

    static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }
}
