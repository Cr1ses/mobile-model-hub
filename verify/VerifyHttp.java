import com.wbgateway.Channel;
import com.wbgateway.Gateway;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 手写 HTTP 网关的**传输层加固**验证（真实 socket，不需要手机、不需要联网）。
 *
 * <p>这一组针对的是「解析层/写出层」的缺陷。它们的共同点是：
 * 都不会在界面上报错，只会让客户端看到「connection reset」「请求挂住」
 * 或一个语义完全对不上的错误 —— 也就是本项目反复强调的「说不清哪里不对」。
 *
 * <p>覆盖：
 * <ul>
 *   <li>Content-Length 与 Transfer-Encoding: chunked 同时出现 → 必须 400（请求走私面）</li>
 *   <li>重复且值不同的 Content-Length → 必须 400</li>
 *   <li>OPTIONS 预检必须带 CORS 头（否则浏览器端客户端全废）</li>
 *   <li>POST 不带 Content-Length / chunked → 不能挂 120 秒，必须立刻处理（无请求体）</li>
 *   <li>请求头总字节超限 → 400（不能把内存吃光）</li>
 *   <li>204 响应不得带 Content-Length</li>
 *   <li>未鉴权的大请求体 → 401，且不读请求体</li>
 * </ul>
 */
public class VerifyHttp {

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

    private static final int GW_PORT = 18981;

    public static void main(String[] args) throws Exception {
        final List<Channel> channels = new ArrayList<>();
        Channel c = new Channel("ds", "假上游", "http://127.0.0.1:18982/v1");
        c.apiKeys.add("sk-up");
        c.cachedModels.add("m1");
        channels.add(c);

        Gateway.Store store = new Gateway.Store() {
            public String apiKey() { return "k-http-123"; }
            public int port() { return GW_PORT; }
            public boolean lan() { return false; }
            public List<Channel> channels() { return new ArrayList<>(channels); }
            public Channel findChannel(String id) { return channels.get(0); }
            public void upsertChannel(Channel x) { }
        };
        Gateway gw = new Gateway(store, new Gateway.Listener() {
            public void onLog(String line) { }
            public void onStateChanged(boolean running, int port) { }
        });
        gw.start();
        Thread.sleep(300);
        try {
            // ① CL + TE: chunked 同时出现 → 400
            Raw r1 = send("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-http-123\r\n"
                    + "Content-Length: 6\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + "6\r\n{}\r\n\r\n");
            check("CL 与 chunked 同时出现 → 400（请求走私面）",
                    r1.status == 400, "HTTP " + r1.status);

            // ② 重复且值不同的 Content-Length → 400
            Raw r2 = send("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-http-123\r\n"
                    + "Content-Length: 5\r\nContent-Length: 50\r\n\r\n");
            check("冲突的重复 Content-Length → 400", r2.status == 400, "HTTP " + r2.status);

            // ③ OPTIONS 预检必须带 CORS 头
            Raw r3 = send("OPTIONS /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Origin: http://localhost\r\n\r\n");
            check("OPTIONS 预检 → 204", r3.status == 204, "HTTP " + r3.status);
            check("预检响应带 Access-Control-Allow-Origin",
                    r3.head.contains("Access-Control-Allow-Origin: *"), r3.head);
            check("预检响应带 Access-Control-Allow-Headers（含 x-stainless-*）",
                    r3.head.contains("x-stainless-lang"), r3.head);
            check("204 不带 Content-Length（RFC 7230 §3.3.2）",
                    !r3.head.toLowerCase().contains("content-length"), r3.head);

            // ④ POST 不带 CL 也不带 chunked → 不能挂住；没有请求体，直接按业务报错
            long t0 = System.currentTimeMillis();
            Raw r4 = send("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-http-123\r\n\r\n");
            long cost = System.currentTimeMillis() - t0;
            check("无 CL 无 chunked 的 POST 不会挂住（<3s）", cost < 3000, cost + "ms");
            check("无请求体 → 明确的 400（body is not JSON）",
                    r4.status == 400, "HTTP " + r4.status + " body=" + r4.body);

            // ⑤ 请求头总大小超限 → 400
            StringBuilder big = new StringBuilder("GET /v1/models HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-http-123\r\n");
            for (int i = 0; i < 40; i += 1) {
                big.append("X-Pad-").append(i).append(": ");
                for (int k = 0; k < 1800; k += 1) big.append('a');
                big.append("\r\n");
            }
            big.append("\r\n");
            Raw r5 = send(big.toString());
            check("请求头总大小超限 → 400（不是 OOM，也不是静默断开）",
                    r5.status == 400, "HTTP " + r5.status);

            // ⑥ 未鉴权的大请求体 → 401，且不读请求体（服务端要能立刻回）
            long t1 = System.currentTimeMillis();
            Raw r6 = send("POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\n"
                    + "Content-Length: 1048576\r\n\r\n");
            long cost2 = System.currentTimeMillis() - t1;
            check("未鉴权的大请求体 → 401（不读体）", r6.status == 401, "HTTP " + r6.status);
            check("未鉴权拒绝是立刻的（<3s）", cost2 < 3000, cost2 + "ms");

            // ⑦ 前导空行要容忍（RFC 7230 §3.5）
            Raw r7 = send("\r\nGET /v1/models HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-http-123\r\n\r\n");
            check("请求行前允许 1 个空行", r7.status == 200, "HTTP " + r7.status);

            // ⑧ 畸形请求行 → 400（不是静默断开）
            Raw r8 = send("GET\r\n\r\n");
            check("畸形请求行 → 400", r8.status == 400, "HTTP " + r8.status);

            // ⑨ 正常请求仍然工作（回归）
            Raw r9 = send("GET /v1/models HTTP/1.1\r\nHost: x\r\n"
                    + "Authorization: Bearer k-http-123\r\n\r\n");
            check("正常请求仍然 200", r9.status == 200, "HTTP " + r9.status);
            check("正常响应带精确 Content-Length",
                    r9.head.toLowerCase().contains("content-length: " + r9.bodyBytes.length), r9.head);
        } finally {
            gw.stop();
        }

        System.out.println();
        System.out.println("=== 传输层加固：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) System.exit(1);
    }

    /** 一次裸 socket 交换的结果。 */
    static final class Raw {
        int status;
        String head = "";
        String body = "";
        byte[] bodyBytes = new byte[0];
    }

    static Raw send(String req) throws Exception {
        Raw out = new Raw();
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", GW_PORT), 3000);
        s.setSoTimeout(8000);
        try {
            OutputStream os = s.getOutputStream();
            os.write(req.getBytes(StandardCharsets.UTF_8));
            os.flush();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            byte[] buf = new byte[4096];
            int n;
            try {
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            } catch (java.net.SocketTimeoutException ignored) {
            }
            byte[] all = bo.toByteArray();
            String text = new String(all, StandardCharsets.UTF_8);
            int headEnd = text.indexOf("\r\n\r\n");
            if (headEnd >= 0) {
                out.head = text.substring(0, headEnd);
                int sp = out.head.indexOf(' ');
                if (sp > 0) {
                    int sp2 = out.head.indexOf(' ', sp + 1);
                    String code = sp2 > 0 ? out.head.substring(sp + 1, sp2) : out.head.substring(sp + 1);
                    try { out.status = Integer.parseInt(code.trim()); } catch (Exception ignored) { }
                }
                int bodyStart = headEnd + 4;
                byte[] bodyBytes = new byte[all.length - bodyStart];
                System.arraycopy(all, bodyStart, bodyBytes, 0, bodyBytes.length);
                out.bodyBytes = bodyBytes;
                out.body = new String(bodyBytes, StandardCharsets.UTF_8);
            }
        } finally {
            s.close();
        }
        return out;
    }
}
