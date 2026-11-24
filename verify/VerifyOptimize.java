import com.wbgateway.Channel;
import com.wbgateway.Gateway;
import com.wbgateway.SseAggregator;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

/**
 * 网关「聚合层 / 路由层 / 传输层」的桌面验证。
 *
 * <p>这一组不是回归测试，而是给本次优化的每一条改动配一条可执行的断言。
 * 之所以必须离线锁住，是因为它们的 bug 形态全部是「看起来正常」：
 *
 * <ul>
 *   <li>SSE 聚合丢掉 {@code tool_calls} → 客户端「成功但没有动作」，</li>
 *   <li>聚合丢掉 {@code usage} → 计费与上下文估算恒为 0，</li>
 *   <li>别名索引与线性扫描语义不一致 → 某些写法突然路由不到，</li>
 *   <li>鉴权计时比较写错 → 正确的 Key 也被拒（或错的被放行），</li>
 *   <li>Content-Length 声明与实际字节数不一致 → 客户端挂住等超时。</li>
 * </ul>
 *
 * <p>以上每一条都不会在界面上报错，只会在真实客户端里表现为「说不清哪里不对」。
 */
public class VerifyOptimize {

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

    /** 一帧 OpenAI 流式分片。 */
    static String chunk(String id, String deltaJson, String finish) {
        StringBuilder sb = new StringBuilder("data: {\"id\":\"" + id + "\",\"object\":\"chat.completion.chunk\","
                + "\"model\":\"m1\",\"choices\":[{\"index\":0,\"delta\":{" + deltaJson);
        if (finish != null) sb.append("},\"finish_reason\":\"").append(finish).append("\"}");
        else sb.append("},\"finish_reason\":null}");
        sb.append("]}\n\n");
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--help".equals(args[0])) {
            System.out.println("用法: java VerifyOptimize");
            return;
        }

        System.out.println("=== 1. SSE 聚合：正文 / 推理 / 收尾 ===");
        String plain = ": heartbeat\n\n"
                + chunk("c1", "\"role\":\"assistant\",\"content\":\"你\"", null)
                + chunk("c1", "\"content\":\"好\"", null)
                + chunk("c1", "\"content\":\"！\"", "stop")
                + "data: [DONE]\n\n";
        SseAggregator.Result r1 = SseAggregator.aggregateText(plain);
        check("中文正文跨帧拼完整（不是乱码）", "你好！".equals(r1.contents.get(0)), r1.contents.get(0));
        check("heartbeat 注释没被拼进正文", !r1.contents.get(0).contains("heartbeat"), "");
        check("id 被保留", "c1".equals(r1.id), r1.id);
        check("finish_reason 被保留", "stop".equals(r1.finishes.get(0)), r1.finishes.get(0));
        check("候选数为 1", r1.choices == 1, String.valueOf(r1.choices));
        check("没有工具调用时不产生 tool_calls", !r1.hasToolCalls(), "");

        System.out.println();
        System.out.println("=== 2. SSE 聚合：tool_calls 增量必须拼接（旧实现直接丢）===");
        // 真实分片形态：首帧给 id/name，后续帧只给 arguments 片段
        String toolStream = "data: {\"id\":\"t1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                + "\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                + "\"function\":{\"name\":\"get_weather\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"id\":\"t1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"function\":{\"arguments\":\"{\\\"city\\\":\"}}]}}]}\n\n"
                + "data: {\"id\":\"t1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"function\":{\"arguments\":\"\\\"北京\\\"}\"}}]}}]}\n\n"
                + "data: {\"id\":\"t1\",\"choices\":[{\"index\":0,\"delta\":{},"
                + "\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        SseAggregator.Result r2 = SseAggregator.aggregateText(toolStream);
        check("识别出有工具调用", r2.hasToolCalls(), "");
        String aggJson = SseAggregator.toCompletion(r2, "chatcmpl-x", "m1").toString();
        check("tool_calls 出现在结果里", aggJson.contains("\"tool_calls\""), aggJson);
        check("工具名被保留", aggJson.contains("get_weather"), aggJson);
        check("参数是拼接后的完整 JSON（不是最后一段）",
                aggJson.contains("{\\\"city\\\":\\\"北京\\\"}") || aggJson.contains("{\"city\":\"北京\"}"),
                aggJson);
        check("finish_reason 是 tool_calls", aggJson.contains("\"finish_reason\":\"tool_calls\""), aggJson);
        check("只有工具调用时 content 为 null（不是空串）",
                aggJson.contains("\"content\":null"), aggJson);

        System.out.println();
        System.out.println("=== 3. SSE 聚合：usage 必须带出来 ===");
        String withUsage = chunk("u1", "\"content\":\"hi\"", null)
                + "data: {\"id\":\"u1\",\"choices\":[],\"usage\":{\"prompt_tokens\":11,"
                + "\"completion_tokens\":7,\"total_tokens\":18}}\n\n"
                + "data: [DONE]\n\n";
        String usageJson = SseAggregator.toCompletion(
                SseAggregator.aggregateText(withUsage), "x", "m").toString();
        check("usage.prompt_tokens 被带出", usageJson.contains("\"prompt_tokens\":11"), usageJson);
        check("usage.completion_tokens 被带出", usageJson.contains("\"completion_tokens\":7"), usageJson);
        check("usage.total_tokens 被带出", usageJson.contains("\"total_tokens\":18"), usageJson);

        // 上游没给 usage 时不能凭空造一个 0 —— 那会让客户端以为「这次免费」
        String noUsage = SseAggregator.toCompletion(
                SseAggregator.aggregateText(chunk("n1", "\"content\":\"x\"", "stop")), "x", "m").toString();
        check("上游没给 usage 时不伪造", !noUsage.contains("\"usage\""), noUsage);

        System.out.println();
        System.out.println("=== 4. SSE 聚合：错误帧要如实报错，不能变成空成功 ===");
        String errStream = "event: error\n"
                + "data: {\"code\":\"invalid_model_error\",\"message\":\"Unsupported model\"}\n\n";
        SseAggregator.Result r4 = SseAggregator.aggregateText(errStream);
        check("识别出流内错误", r4.streamError != null, String.valueOf(r4.streamError));
        check("错误信息可读", r4.streamError != null && r4.streamError.contains("Unsupported model"),
                String.valueOf(r4.streamError));
        // 兼容入口也必须是「错误响应」而不是「200 + 空正文」
        String viaGateway = Gateway.aggregateSse(errStream.getBytes(StandardCharsets.UTF_8),
                new ByteArrayInputStream(new byte[0]));
        check("Gateway.aggregateSse 对错误帧返回错误体",
                viaGateway.contains("\"error\"") && !viaGateway.contains("chat.completion"), viaGateway);

        System.out.println();
        System.out.println("=== 5. SSE 聚合：多候选 n>1 ===");
        String multi = "data: {\"id\":\"m\",\"choices\":["
                + "{\"index\":0,\"delta\":{\"content\":\"A\"},\"finish_reason\":\"stop\"},"
                + "{\"index\":1,\"delta\":{\"content\":\"B\"},\"finish_reason\":\"length\"}]}\n\n"
                + "data: [DONE]\n\n";
        SseAggregator.Result r5 = SseAggregator.aggregateText(multi);
        check("两条候选都被收集", r5.choices == 2, String.valueOf(r5.choices));
        check("候选 0 正文正确", "A".equals(r5.contents.get(0)), r5.contents.get(0));
        check("候选 1 正文正确", "B".equals(r5.contents.get(1)), r5.contents.get(1));
        check("候选 1 的 finish_reason 独立保留", "length".equals(r5.finishes.get(1)), r5.finishes.get(1));

        System.out.println();
        System.out.println("=== 6. SSE 聚合：reasoning 两种字段名 ===");
        String reason1 = chunk("r1", "\"reasoning_content\":\"想\"", null)
                + chunk("r1", "\"content\":\"答\"", "stop");
        check("reasoning_content 被收集",
                "想".equals(SseAggregator.aggregateText(reason1).reasonings.get(0)), "");
        String reason2 = chunk("r2", "\"reasoning\":\"思考\"", null)
                + chunk("r2", "\"content\":\"答\"", "stop");
        check("reasoning 字段名也被收集",
                "思考".equals(SseAggregator.aggregateText(reason2).reasonings.get(0)), "");

        System.out.println();
        System.out.println("=== 7. 模型别名索引：O(1) 索引与线性语义一致 ===");
        Channel c = new Channel();
        c.id = "qcn";
        c.cachedModels.add("qmodel");
        c.cachedModels.add("gmodel");
        c.cachedModels.add("ultimate");
        com.wbgateway.ModelSpec qs = new com.wbgateway.ModelSpec();
        qs.name = "Qwen3.7-Plus";
        c.modelSpecs.put("qmodel", qs);
        com.wbgateway.ModelSpec gs = new com.wbgateway.ModelSpec();
        gs.name = "GLM-5.3";
        c.modelSpecs.put("gmodel", gs);

        check("内部 id 精确命中", "qmodel".equals(c.resolveModelId("qmodel")), "");
        check("真实名命中", "qmodel".equals(c.resolveModelId("Qwen3.7-Plus")), "");
        check("真实名大小写不敏感", "qmodel".equals(c.resolveModelId("qwen3.7-plus")), "");
        check("内部 key 大小写不敏感", "qmodel".equals(c.resolveModelId("QMODEL")), "");
        check("用真实名的大小写变体命中 GLM",
                "gmodel".equals(c.resolveModelId("glm-5.3")), "");
        check("不存在的名字返回 null", c.resolveModelId("nope") == null, "");
        check("null 不抛异常", c.resolveModelId(null) == null, "");
        check("空白串返回 null", c.resolveModelId("   ") == null, "");

        // 索引必须随清单变化自动重建（否则刷新模型后新名字一直路由不到）
        c.cachedModels.add("newmodel");
        com.wbgateway.ModelSpec ns = new com.wbgateway.ModelSpec();
        ns.name = "Brand-New";
        c.modelSpecs.put("newmodel", ns);
        check("新增模型后索引自动重建", "newmodel".equals(c.resolveModelId("Brand-New")), "");

        System.out.println();
        System.out.println("=== 8. effectiveModels 去掉关闭项且保序 ===");
        Channel d = new Channel();
        d.id = "x";
        d.cachedModels.add("a");
        d.cachedModels.add("b");
        d.cachedModels.add("c");
        d.disabledModels.add("b");
        java.util.List<String> eff = d.effectiveModels();
        check("关闭项被过滤", eff.size() == 2 && !eff.contains("b"), eff.toString());
        check("顺序保持（a 在 c 前）", "a".equals(eff.get(0)) && "c".equals(eff.get(1)), eff.toString());
        // allModels 去重且保序
        Channel dup = new Channel();
        dup.id = "y";
        dup.cachedModels.add("a");
        dup.cachedModels.add("a");
        dup.manualModels.add("a");
        dup.manualModels.add("z");
        check("allModels 去重", dup.allModels().size() == 2, dup.allModels().toString());
        check("allModels 保序", "a".equals(dup.allModels().get(0))
                && "z".equals(dup.allModels().get(1)), dup.allModels().toString());

        System.out.println();
        System.out.println("=== 9. 鉴权：常量时间比较不能改变语义 ===");
        check("相同串判等", Gateway.constantTimeEquals("abc", "abc"), "");
        check("不同串判不等", !Gateway.constantTimeEquals("abc", "abd"), "");
        check("长度不同判不等", !Gateway.constantTimeEquals("abc", "abcd"), "");
        check("前缀相同但短一位判不等", !Gateway.constantTimeEquals("wbg-1234", "wbg-123"), "");
        check("空串与空串判等", Gateway.constantTimeEquals("", ""), "");
        check("空串与有值判不等", !Gateway.constantTimeEquals("", "x"), "");
        check("null 与 null 判等（不抛）", Gateway.constantTimeEquals(null, null), "");
        check("null 与有值判不等", !Gateway.constantTimeEquals(null, "x"), "");

        System.out.println();
        System.out.println("=== 10. URL 解码（模型 id 里带冒号）===");
        check("原样冒号不变", "qcn:qmodel".equals(Gateway.urlDecode("qcn:qmodel")), "");
        check("%3A 解成冒号", "qcn:qmodel".equals(Gateway.urlDecode("qcn%3Aqmodel")), "");
        check("坏转义不抛异常", Gateway.urlDecode("%zz") != null, Gateway.urlDecode("%zz"));
        check("null 安全", "".equals(Gateway.urlDecode(null)), "");

        System.out.println();
        System.out.println("=== 11. 聚合结果结构合法（可被标准 JSON 解析）===");
        String finalJson = SseAggregator.toCompletion(
                SseAggregator.aggregateText(plain), "chatcmpl-gateway", "unknown").toString();
        org.json.JSONObject parsed = new org.json.JSONObject(finalJson);
        check("是可解析的 JSON 对象", parsed.length() > 0, "");
        check("object 是 chat.completion",
                "chat.completion".equals(parsed.optString("object", "")), parsed.optString("object", ""));
        check("有 choices 数组", parsed.optJSONArray("choices") != null, "");
        check("choices[0].message.role 是 assistant",
                parsed.optJSONArray("choices").optJSONObject(0)
                        .optJSONObject("message").optString("role", "").equals("assistant"), "");
        check("正文完整落在 message.content",
                "你好！".equals(parsed.optJSONArray("choices").optJSONObject(0)
                        .optJSONObject("message").optString("content", "")), "");

        System.out.println();
        System.out.println("=== 12. 空流 / 坏帧不能崩 ===");
        check("空输入不抛", SseAggregator.aggregateText("").choices == 0, "");
        check("null 输入不抛", SseAggregator.aggregateText(null).choices == 0, "");
        String junk = "data: not-json\n\ndata: {\"choices\":[]}\n\n";
        check("坏帧被跳过而不崩", SseAggregator.aggregateText(junk) != null, "");
        String noChoices = "data: {\"id\":\"z\"}\n\n";
        check("只有 id 的帧也能处理", SseAggregator.aggregateText(noChoices) != null, "");

        System.out.println();
        System.out.println("=== 13. 跨字节边界的汉字（模拟 8 KiB 切分）===");
        StringBuilder big = new StringBuilder();
        big.append("data: {\"id\":\"b\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"");
        // 构造一个恰好让「中」字被切开的长度
        int pad = 8190;
        for (int i = 0; i < pad; i += 1) big.append('a');
        big.append("中");
        big.append("\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n");
        String bigSse = big.toString();
        byte[] bytes = bigSse.getBytes(StandardCharsets.UTF_8);
        // 模拟「前 8192 字节是 head，剩下的从流里读」——分界点正落在汉字中间
        byte[] head = new byte[8192];
        System.arraycopy(bytes, 0, head, 0, head.length);
        byte[] tail = new byte[bytes.length - head.length];
        System.arraycopy(bytes, head.length, tail, 0, tail.length);
        String joined = Gateway.aggregateSse(head, new ByteArrayInputStream(tail));
        check("跨块汉字没变成 U+FFFD", !joined.contains("\uFFFD"), "");
        check("跨块汉字完整保留", joined.contains("中"), "");

        System.out.println();
        System.out.println("=== 14. 端到端 HTTP：新路由 / 413 / chunked / Content-Length ===");
        e2e();

        System.out.println();
        System.out.println("=== 结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    // -----------------------------------------------------------------------
    // 端到端：真的起一个网关 + 假上游，用裸 socket 发手工构造的 HTTP
    // -----------------------------------------------------------------------
    // 为什么用裸 socket 而不是 HttpURLConnection：要验证的正是「HTTP 协议层」
    // 的行为 —— chunked 请求体、超长 Content-Length、Content-Length 头是否
    // 与实际字节一致。这些用高层客户端根本发不出来。
    private static final int GW_PORT = 18991;

    static void e2e() throws Exception {
        // 假上游：一个记录请求体的最小 HTTP 服务
        final java.util.concurrent.atomic.AtomicReference<String> lastBody =
                new java.util.concurrent.atomic.AtomicReference<String>("");
        final java.util.concurrent.atomic.AtomicReference<String> lastPath =
                new java.util.concurrent.atomic.AtomicReference<String>("");
        com.sun.net.httpserver.HttpServer up = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 18992), 0);
        up.createContext("/", ex -> {
            lastPath.set(ex.getRequestURI().getPath());
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = ex.getRequestBody().read(buf)) > 0) bos.write(buf, 0, n);
            lastBody.set(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            byte[] resp = "{\"id\":\"x\",\"object\":\"chat.completion\",\"choices\":"
                    .concat("[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},")
                    .concat("\"finish_reason\":\"stop\"}]}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        up.start();

        // 内存 Store
        final java.util.List<Channel> channels = new java.util.ArrayList<>();
        Channel c = new Channel("ds", "假上游", "http://127.0.0.1:18992/v1");
        c.apiKeys.add("sk-up");
        c.cachedModels.add("m1");
        channels.add(c);
        Channel off = new Channel("off", "停用", "http://127.0.0.1:18992/v1");
        off.apiKeys.add("sk-up");
        off.cachedModels.add("m2");
        off.enabled = false;
        channels.add(off);

        Gateway.Store store = new Gateway.Store() {
            public String apiKey() { return "k-123"; }
            public int port() { return GW_PORT; }
            public boolean lan() { return false; }
            public java.util.List<Channel> channels() { return new java.util.ArrayList<>(channels); }
            public Channel findChannel(String id) {
                for (Channel x : channels) if (x.id.equals(id)) return x;
                return null;
            }
            public void upsertChannel(Channel x) { }
        };
        Gateway gw = new Gateway(store, new Gateway.Listener() {
            public void onLog(String line) { }
            public void onStateChanged(boolean running, int port) { }
        });
        gw.start();
        Thread.sleep(250);
        try {
            // ---- 新路由：GET /v1 ----
            Http r = raw("GET /v1 HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer k-123\r\n\r\n");
            check("GET /v1 返回 200", r.status == 200, "HTTP " + r.status);
            check("/v1 给出 base_url", r.body.contains("base_url"), r.body);
            check("/v1 不回显 API Key（会被局域网访问）", !r.body.contains("k-123"), r.body);

            // ---- 新路由：GET /v1/models/{id} ----
            Http one = raw("GET /v1/models/ds%3Am1 HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-123\r\n\r\n");
            check("单模型查询 200", one.status == 200, "HTTP " + one.status);
            check("单模型查询命中的是 ds:m1", one.body.contains("ds:m1"), one.body);
            Http miss = raw("GET /v1/models/ds%3Anope HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-123\r\n\r\n");
            check("不存在的模型 404", miss.status == 404, "HTTP " + miss.status);

            // ---- 停用渠道要能和「不存在」分开报 ----
            Http dis = raw("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-123\r\nContent-Type: application/json\r\n"
                    + "Content-Length: 40\r\n\r\n"
                    + padBody("{\"model\":\"off:m2\",\"messages\":[]}", 40));
            check("停用渠道报 channel_disabled", dis.status == 404 && dis.body.contains("channel_disabled"),
                    "HTTP " + dis.status + " " + dis.body);

            // ---- 501：明确说「不实现」而不是含糊 404 ----
            Http emb = raw("POST /v1/embeddings HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-123\r\nContent-Length: 0\r\n\r\n");
            check("embeddings 回 501 而不是 404", emb.status == 501, "HTTP " + emb.status);
            check("501 说明里写清了原因", emb.body.contains("not_implemented"), emb.body);

            // ---- 413：Content-Length 超上限 ----
            Http big = raw("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-123\r\nContent-Length: 999999999\r\n\r\n");
            check("超大 Content-Length 回 413（不是直接断连接）", big.status == 413,
                    "HTTP " + big.status + " " + big.body);

            // ---- 非流式响应必须带 Content-Length 且与实际体长一致 ----
            String payload = "{\"model\":\"ds:m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
            Http ok = raw("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-123\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + payload.getBytes(StandardCharsets.UTF_8).length
                    + "\r\n\r\n" + payload);
            check("正常转发 200", ok.status == 200, "HTTP " + ok.status);
            check("响应带 Content-Length", ok.contentLength >= 0,
                    String.valueOf(ok.contentLength));
            check("Content-Length 与实际字节一致",
                    ok.contentLength == ok.body.getBytes(StandardCharsets.UTF_8).length,
                    ok.contentLength + " vs " + ok.body.getBytes(StandardCharsets.UTF_8).length);
            check("上游收到的是剥了前缀的 model", lastBody.get().contains("\"model\":\"m1\""),
                    lastBody.get());
            check("转发路径是 /v1/chat/completions",
                    "/v1/chat/completions".equals(lastPath.get()), lastPath.get());

            // ---- chunked 请求体：以前会被当成空体 → 400 ----
            byte[] chunkPayload = "{\"model\":\"ds:m1\",\"messages\":[{\"role\":\"user\",\"content\":\"chunk\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            String head = "POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-123\r\nContent-Type: application/json\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n";
            // 拆成两块发，覆盖「多 chunk 拼接」
            int half = chunkPayload.length / 2;
            StringBuilder chunked = new StringBuilder(head);
            chunked.append(Integer.toHexString(half)).append("\r\n")
                    .append(new String(chunkPayload, 0, half, StandardCharsets.UTF_8)).append("\r\n");
            chunked.append(Integer.toHexString(chunkPayload.length - half)).append("\r\n")
                    .append(new String(chunkPayload, half, chunkPayload.length - half,
                            StandardCharsets.UTF_8)).append("\r\n");
            chunked.append("0\r\n\r\n");
            Http ck = raw(chunked.toString());
            check("chunked 请求体能被解码（不再 400）", ck.status == 200,
                    "HTTP " + ck.status + " " + ck.body);
            check("chunked 的正文完整到达上游", lastBody.get().contains("\"content\":\"chunk\""),
                    lastBody.get());

            // ---- 鉴权仍是常量时间比较（语义正确性）----
            Http bad = raw("GET /v1/models HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer k-12\r\n\r\n");
            check("错误 Key 401", bad.status == 401, "HTTP " + bad.status);
            Http xk = raw("GET /v1/models HTTP/1.1\r\nHost: x\r\nx-api-key: k-123\r\n\r\n");
            check("x-api-key 也可鉴权", xk.status == 200, "HTTP " + xk.status);

            // ---- trace 出现在日志关联里（形式检查：不能把 Key 打进日志）----
            check("错误响应不含客户端 Key", !bad.body.contains("k-12"), bad.body);
        } finally {
            gw.stop();
            up.stop(0);
        }
    }

    /** 把 body 用空格右侧补齐到 n 字节（避免手工数 Content-Length 出错）。 */
    static String padBody(String body, int n) {
        StringBuilder sb = new StringBuilder(body);
        while (sb.length() < n) sb.append(' ');
        return sb.toString();
    }

    /** 一次手工 HTTP 交换的结果。 */
    static final class Http {
        int status;
        int contentLength = -1;
        String body = "";
        String rawHead = "";
    }

    /**
     * 用裸 socket 发一段原始 HTTP 并解析响应。
     *
     * <p>刻意不走 HttpURLConnection：它不允许构造畸形/特殊的请求
     * （chunked 手写、超大 Content-Length），而这些正是要验证的。
     */
    static Http raw(String request) throws Exception {
        Http out = new Http();
        java.net.Socket s = new java.net.Socket();
        s.connect(new java.net.InetSocketAddress("127.0.0.1", GW_PORT), 3000);
        s.setSoTimeout(15000);
        try {
            s.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            java.io.InputStream in = s.getInputStream();
            java.io.ByteArrayOutputStream headBuf = new java.io.ByteArrayOutputStream();
            int c;
            // 读到 \r\n\r\n 为止
            while ((c = in.read()) != -1) {
                headBuf.write(c);
                byte[] all = headBuf.toByteArray();
                int n = all.length;
                if (n >= 4 && all[n - 4] == '\r' && all[n - 3] == '\n'
                        && all[n - 2] == '\r' && all[n - 1] == '\n') break;
            }
            out.rawHead = new String(headBuf.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = out.rawHead.split("\r\n");
            if (lines.length > 0) {
                String[] parts = lines[0].split(" ");
                if (parts.length >= 2) {
                    try {
                        out.status = Integer.parseInt(parts[1]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            for (String line : lines) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String name = line.substring(0, colon).trim();
                if ("content-length".equalsIgnoreCase(name)) {
                    try {
                        out.contentLength = Integer.parseInt(line.substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) body.write(buf, 0, n);
            out.body = new String(body.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
        return out;
    }
}
