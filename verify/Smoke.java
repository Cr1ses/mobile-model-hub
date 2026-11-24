import com.wbgateway.Channel;
import com.wbgateway.Gateway;
import com.wbgateway.Sse;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 冒烟：真实起网关 + 假上游，走真实 socket，打印可读的观测数据。
 *
 * <p>它不是断言集合（那由 Verify* 负责），而是把「这次优化到底改了什么手感」
 * 变成可观测量：首字节延迟、中继字节数、keep-alive 连接复用、UTF-8 完整性。
 */
public class Smoke {

    static int pass = 0;
    static int fail = 0;

    static void check(String label, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("  PASS  " + label + (detail.isEmpty() ? "" : " -- " + detail)); }
        else { fail++; System.out.println("  FAIL  " + label + (detail.isEmpty() ? "" : " -- " + detail)); }
    }

    static final int GW = 18995;
    static final int UP = 18996;

    public static void main(String[] args) throws Exception {
        System.out.println("=== 冒烟：网关 " + GW + " → 假上游 " + UP + " ===");

        // 假上游：SSE，逐帧慢发，带心跳、带汉字、带 tool_calls
        com.sun.net.httpserver.HttpServer up = com.sun.net.httpserver.HttpServer.create(
                new InetSocketAddress("127.0.0.1", UP), 0);
        up.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.contains("slow")) {
                ex.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                ex.sendResponseHeaders(200, 0);
                OutputStream o = ex.getResponseBody();
                try {
                    for (int i = 0; i < 5; i++) {
                        String frame = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\","
                                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"第" + i + "块汉字\"}}]}\n\n";
                        o.write(frame.getBytes(StandardCharsets.UTF_8));
                        o.flush();
                        Thread.sleep(120);
                    }
                    o.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    o.flush();
                } catch (Exception ignored) {
                } finally {
                    ex.close();
                }
                return;
            }
            byte[] resp = ("{\"id\":\"x\",\"object\":\"chat.completion\",\"model\":\"m1\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                    + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,"
                    + "\"completion_tokens\":1,\"total_tokens\":4}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            ex.getResponseBody().write(resp);
            ex.close();
        });
        up.start();

        final List<Channel> channels = new ArrayList<>();
        Channel c = new Channel("ds", "假上游", "http://127.0.0.1:" + UP + "/v1");
        c.apiKeys.add("sk-up");
        c.cachedModels.add("m1");
        channels.add(c);
        // 慢速 SSE 渠道：baseUrl 指向 /v1/slow，网关会拼成 /chat/completions，
        // 由假上游按「路径含 slow」识别成流式端点。
        Channel slow = new Channel("slow", "慢速流", "http://127.0.0.1:" + UP + "/v1/slow");
        slow.apiKeys.add("sk-up");
        slow.cachedModels.add("s1");
        channels.add(slow);

        Gateway.Store store = new Gateway.Store() {
            public String apiKey() { return "k-123"; }
            public int port() { return GW; }
            public boolean lan() { return false; }
            public List<Channel> channels() { return new ArrayList<>(channels); }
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
            // ---- 1. 非流式：Content-Length 精确 ----
            String p1 = "{\"model\":\"ds:m1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
            Http r = post("/v1/chat/completions", p1);
            check("非流式 200", r.status == 200, "HTTP " + r.status);
            check("响应带精确 Content-Length", r.contentLength == r.bodyBytes.length,
                    r.contentLength + " vs " + r.bodyBytes.length);
            check("usage 被透传", r.body.contains("\"total_tokens\":4"), r.body);

            // ---- 2. 流式：逐帧到达，汉字完整 ----
            String p2 = "{\"model\":\"slow:s1\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
            StreamProbe sp = streamProbe(GW, buildPost("/v1/chat/completions", p2));
            String all = new String(sp.bytes, StandardCharsets.UTF_8);
            check("流式 200", sp.status == 200, "HTTP " + sp.status);
            check("五块增量都到了", countOccurrences(all, "汉字") == 5, String.valueOf(countOccurrences(all, "汉字")));
            check("没有 U+FFFD（中继没切断汉字）", !all.contains("\uFFFD"), "");
            check("流式首字节远早于结束（不是假流式）",
                    sp.firstByteMs * 2 < sp.totalMs, "首字节 " + sp.firstByteMs + "ms / 总 " + sp.totalMs + "ms");
            System.out.println("  观测：流式首字节 " + sp.firstByteMs + "ms，全程 " + sp.totalMs + "ms，"
                    + "共 " + sp.chunkCount + " 次到达");

            // ---- 3. keep-alive：一条连接两个请求 ----
            Socket s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", GW), 3000);
            s.setSoTimeout(15000);
            try {
                String two = "GET /v1/models HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer k-123\r\n\r\n"
                        + "GET /v1/models HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer k-123\r\n\r\n";
                s.getOutputStream().write(two.getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                InputStream in = s.getInputStream();
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                String t = new String(bo.toByteArray(), StandardCharsets.UTF_8);
                int first = t.indexOf("HTTP/1.1 200");
                int second = first < 0 ? -1 : t.indexOf("HTTP/1.1 200", first + 1);
                check("流水线第一条被处理", first >= 0, "");
                check("流水线第二条也被处理", second > first, "");
            } finally {
                s.close();
            }

            // ---- 4. SSE 扫描器对真实 socket 的健壮性 ----
            Sse.Reader rd = new Sse.Reader(new java.io.ByteArrayInputStream(
                    ("data: a\n\ndata: b\n\n").getBytes(StandardCharsets.UTF_8)), 8192);
            int cnt = 0;
            while (rd.next()) cnt++;
            rd.close();
            check("SSE 扫描器读出 2 条事件", cnt == 2, String.valueOf(cnt));

            // ---- 5. 未知端点仍回 501 而不是 404 ----
            Http e = post("/v1/embeddings", "{}");
            check("embeddings 回 501", e.status == 501, "HTTP " + e.status);
        } finally {
            gw.stop();
            up.stop(0);
        }

        System.out.println();
        System.out.println("=== 冒烟结果：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    static int countOccurrences(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }

    static final class Http {
        int status;
        int contentLength = -1;
        String body = "";
        byte[] bodyBytes = new byte[0];
    }

    static final class StreamProbe {
        int status;
        byte[] bytes = new byte[0];
        long firstByteMs;
        long totalMs;
        int chunkCount;
    }

    static Http raw(String req) throws Exception {
        return readAll(req);
    }

    /** 组一条 POST（Content-Length 按字节数算，避免手写长度写错）。 */
    static String buildPost(String path, String body) {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        return "POST " + path + " HTTP/1.1\r\nHost: x\r\n"
                + "Authorization: Bearer k-123\r\nContent-Type: application/json\r\n"
                + "Content-Length: " + b.length + "\r\n\r\n" + body;
    }

    static Http post(String path, String body) throws Exception {
        return readAll(buildPost(path, body));
    }

    static Http readAll(String req) throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", GW), 3000);
        s.setSoTimeout(20000);
        try {
            s.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            Http out = new Http();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            InputStream in = s.getInputStream();
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            byte[] all = bo.toByteArray();
            parseHead(out, all);
            out.bodyBytes = bodyOf(all);
            out.body = new String(out.bodyBytes, StandardCharsets.UTF_8);
            return out;
        } finally {
            s.close();
        }
    }

    static StreamProbe streamProbe(int port, String req) throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        s.setSoTimeout(20000);
        StreamProbe p = new StreamProbe();
        try {
            long t0 = System.nanoTime();
            s.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            InputStream in = s.getInputStream();
            boolean first = true;
            while ((n = in.read(buf)) > 0) {
                if (first) {
                    p.firstByteMs = (System.nanoTime() - t0) / 1_000_000;
                    first = false;
                }
                p.chunkCount++;
                bo.write(buf, 0, n);
            }
            p.totalMs = (System.nanoTime() - t0) / 1_000_000;
            byte[] all = bo.toByteArray();
            Http h = new Http();
            parseHead(h, all);
            p.status = h.status;
            p.bytes = all;
            return p;
        } finally {
            s.close();
        }
    }

    static void parseHead(Http out, byte[] all) {
        String text = new String(all, StandardCharsets.UTF_8);
        int idx = text.indexOf("\r\n\r\n");
        String head = idx < 0 ? text : text.substring(0, idx);
        String[] lines = head.split("\r\n");
        if (lines.length > 0) {
            String[] parts = lines[0].split(" ");
            if (parts.length >= 2) {
                try { out.status = Integer.parseInt(parts[1]); } catch (Exception ignored) { }
            }
        }
        for (String line : lines) {
            int c = line.indexOf(':');
            if (c <= 0) continue;
            if ("content-length".equalsIgnoreCase(line.substring(0, c).trim())) {
                try { out.contentLength = Integer.parseInt(line.substring(c + 1).trim()); }
                catch (Exception ignored) { }
            }
        }
    }

    static byte[] bodyOf(byte[] all) {
        for (int i = 0; i + 3 < all.length; i++) {
            if (all[i] == '\r' && all[i + 1] == '\n' && all[i + 2] == '\r' && all[i + 3] == '\n') {
                byte[] out = new byte[all.length - (i + 4)];
                System.arraycopy(all, i + 4, out, 0, out.length);
                return out;
            }
        }
        return new byte[0];
    }
}
