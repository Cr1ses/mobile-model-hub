package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 统一 API 网关：把多个 OpenAI 兼容上游聚合成一个 /v1 端点。
 *
 * 线程模型：一个 accept 线程 + 固定大小线程池处理连接。
 * 每个连接一个线程（HTTP/1.1 短连接），够用且实现简单。
 *
 * 路由：
 *   GET  /v1/models            → 全部渠道模型（前缀 <渠道id>:）
 *   GET  /v1/models/{id}       → 单个模型（部分 SDK / OpenWebUI 会探它）
 *   POST /v1/chat/completions  → 按模型前缀转发到对应上游（流式/非流式透传）
 *   GET  /                     → 状态页（同机浏览器可看）
 *   GET  /v1                   → 接入信息（JSON，便于脚本读取）
 */
public class Gateway {

    /** 单次请求体上限 20 MiB。 */
    private static final int MAX_BODY = 20 * 1024 * 1024;

    /** 请求体超限时抛出：要回 413，而不是「连接被重置」。 */
    static final class BodyTooLarge extends IOException {
        BodyTooLarge(String message) {
            super(message);
        }
    }

    /**
     * 连接空闲超时（秒）。
     *
     * <p>为什么是 120 秒而不是更长：网关是短连接模型，一个连接做完一次请求就关；
     * 留太长只会占住线程池。而**上游**的读超时另有 300 秒（见 proxyChat），
     * 那是「等模型出字」，与客户端侧超时不是一回事。
     */
    private static final int CLIENT_SO_TIMEOUT_MS = 120_000;

    /**
     * 上游连接超时（毫秒）。
     *
     * <p>是「建立 TCP 连接」的时间。手机网络切换（Wi-Fi ↔ 蜂窝）时偶发要等，
     * 30 秒足够；再长只会让用户以为卡死。
     */
    private static final int UPSTREAM_CONNECT_TIMEOUT_MS = 30_000;

    /**
     * 上游**读**超时（毫秒）。
     *
     * <p>它约束的是「两次收到字节之间最多等多久」，不是整条请求的总时长。
     * 模型思考 + 长输出可能持续很久，但正常情况下每几秒总有 SSE 心跳或增量；
     * 连续 300 秒一个字节都没有，基本可以判定上游已经死了。
     *
     * <p>⚠ 超时**之后**必须给客户端一个明确的结束（见 {@link #writeStreamAbort}）：
     * 直接关连接会退化成「看起来正常结束」，被截断的回答会当成模型的完整回答。
     */
    private static final int UPSTREAM_READ_TIMEOUT_MS = 300_000;

    private final Store config;
    private final Listener listener;
    /**
     * 反封号引擎：所有转发路径共用同一份节奏与冷却。
     *
     * <p>用应用级单例（而不是每个 Gateway 一个）：签到、积分、界面也要读同一份
     * 状态；见 {@link RiskGuard#shared(Gateway.Store)}。
     */
    private final RiskGuard guard;

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running = false;
    /** 本次启动的时间戳（首页显示「已运行 N 分」）。0 表示没起来。 */
    private volatile long startedAt = 0L;
    /**
     * 连接处理线程池。
     *
     * <p>**每次 start() 重建、stop() 关闭**：池 shutdown 之后不能再提交任务，
     * 而用户在界面上会反复「停止 → 启动」—— 复用一个已关闭的池会让第二次启动后
     * 所有请求都没人处理（端口在监听但永远不回）。
     */
    private ExecutorService pool = null;

    /**
     * 连接处理线程工厂：**daemon**。
     *
     * <p>为什么要 daemon：`newCachedThreadPool` 的默认线程不是 daemon，
     * 空闲线程会活 60 秒、阻塞在 `accept` 之外的读上也最多活 120 秒。
     * 结果是「网关已停止」之后进程/测试 JVM 还赖着不退 —— 离线验证会卡住，
     * 排查时很容易误以为是死锁。
     */
    private static final class WorkerFactory implements java.util.concurrent.ThreadFactory {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "gateway-worker");
            t.setDaemon(true);
            return t;
        }
    }

    /** 回调：让 UI 能感知启动/停止与错误。 */
    public interface Listener {
        void onLog(String line);
        void onStateChanged(boolean running, int port);
    }

    public Gateway(Store config, Listener listener) {
        this.config = config;
        this.listener = listener;
        this.guard = RiskGuard.shared(config);
    }

    public boolean isRunning() {
        return running;
    }

    /** 本次启动的时间戳（毫秒）；未运行时为 0。 */
    public long startedAt() {
        return running ? startedAt : 0L;
    }

    /** 启动监听。 */
    public synchronized void start() throws IOException {
        if (running) return;
        int port = config.port();
        String host = config.lan() ? "0.0.0.0" : "127.0.0.1";
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByName(host), port), 50);
        running = true;
        startedAt = System.currentTimeMillis();
        pool = Executors.newCachedThreadPool(new WorkerFactory());

        acceptThread = new Thread(this::acceptLoop, "gateway-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        log("网关已启动：http://" + host + ":" + port + "/v1");
        listener.onStateChanged(true, port);
    }

    /** 停止监听。 */
    public synchronized void stop() {
        running = false;
        startedAt = 0L;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        serverSocket = null;
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        ExecutorService p = pool;
        pool = null;
        if (p != null) p.shutdownNow();
        log("网关已停止");
        listener.onStateChanged(false, config.port());
    }

    private void acceptLoop() {
        while (running) {
            // 每轮抓一次引用：stop() 会把 serverSocket 关掉/置空，
            // 而重启会换一个新的 —— 用局部引用才能分清「是哪一次启动的 socket」。
            ServerSocket ss = serverSocket;
            if (ss == null) break;
            try {
                final Socket socket = ss.accept();
                ExecutorService p = pool;
                if (p == null) {
                    socket.close();
                    break;
                }
                p.submit(() -> handleConnection(socket));
            } catch (IOException e) {
                // 停止时 close 会让 accept 抛 Socket closed —— 这不是错误，直接退出循环。
                if (ss.isClosed() || !running) break;
                log("accept 失败：" + e.getMessage());
            }
        }
    }

    // -----------------------------------------------------------------------
    // 单个连接
    // -----------------------------------------------------------------------

    /**
     * 单个连接的处理：**循环读取**该连接上的每一个请求。
     *
     * <h3>为什么必须循环</h3>
     *
     * <p>网关对每个请求都回 {@code Connection: close}，所以绝大多数客户端
     * 一次连接只发一个请求 —— 但「绝大多数」不是「全部」，下面两种情况都会
     * 让连接上出现**第二个**请求：
     *
     * <ol>
     *   <li>客户端复用连接（部分 Node / Go 的 HTTP 客户端会忽略响应头，
     *       仍把第二条请求发到同一条连接上）；</li>
     *   <li>HTTP/1.1 流水线：客户端可能把两条请求连着写进来。</li>
     * </ol>
     *
     * <p>旧实现在第一条响应后直接 {@code socket.close()}，于是第二条请求要么
     * 收到 RST（客户端报「connection reset」，随后自动重试 → 上游被多打一次，
     * 对风控账号是实打实的风险），要么客户端傻等到读超时。
     * 现在：把已经到达的请求**接着处理**，处理完再关；真的没有后续数据时才关闭。
     */
    private void handleConnection(Socket socket) {
        // 每次连接一个可供日志/排障关联的短 id：客户端侧报「某次请求失败」时，
        // 能在一屏日志里把同一请求的入口行与上游结果行对上。
        String trace = randomTraceId().substring(0, 8);
        try {
            socket.setSoTimeout(CLIENT_SO_TIMEOUT_MS);
            // 关掉 Nagle：SSE 的每一帧都是小包，攒包会让「逐字输出」变成
            // 「几秒后一次性吐出来」。网关这边只发不收，关掉没有副作用。
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new java.io.BufferedOutputStream(socket.getOutputStream(), 16 * 1024);
            ConnReader reader = new ConnReader(in);

            // 一条连接上最多连续处理这么多个请求：只是防止「死循环式复用」，
            // 不是协议限制。超过就关闭，让客户端重新建连（它会自动重试）。
            for (int served = 0; served < MAX_REQUESTS_PER_CONNECTION; served += 1) {
                if (!running) break;
                Request req = Request.read(reader);
                if (req == null) break;
                boolean keepGoing = serveRequest(req, out, trace);
                out.flush();
                if (!keepGoing) break;
            }
        } catch (BodyTooLarge e) {
            // 超过上限要明确回 413：直接断连接会让客户端报「connection reset」，
            // 用户完全不知道是请求太大。
            try {
                writeError(socket.getOutputStream(), 413, "payload_too_large",
                        "请求体超过上限 " + (MAX_BODY / 1024 / 1024) + " MiB（Content-Length 声明得更大）");
                socket.getOutputStream().flush();
            } catch (Exception ignored) {
            }
            log("[conn:" + trace + "] 请求体过大已被拒绝");
        } catch (java.net.SocketTimeoutException e) {
            // 客户端把连接开在那不发言：不算错误，但值得留一行（否则线程像是莫名消失）
            log("[conn:" + trace + "] 客户端超时未发送请求，已关闭连接");
        } catch (Exception e) {
            // 记一条日志：原来这里静默吞掉，出错时只能看到「连接被重置」，
            // 排障时完全不知道是解析失败还是 handler 抛异常。
            log("[conn:" + trace + "] " + e);
        } finally {
            // ⚠ 必须在 finally 里关：原来只有正常出口才 close()，
            // 而鉴权失败 / 解析失败都是「直接 return」，每个被拒绝的请求
            // 都留下一个未关闭的 socket，直到 GC 才释放。
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 一条连接上最多处理多少个请求（防病态复用；正常客户端只发 1 个）。 */
    private static final int MAX_REQUESTS_PER_CONNECTION = 8;

    /**
     * 处理单个已解析的请求。
     *
     * @return 这条连接还能不能继续处理下一个请求（false = 应当关闭）
     */
    private boolean serveRequest(Request req, OutputStream out, String trace) throws IOException {
        // 鉴权必须覆盖**所有**会消耗账号额度的路由。
        //
        // ⚠ 原来的条件是 `path.startsWith("/v1/")`，而下面的路由同时接受
        // `POST /chat/completions`（不带 /v1）—— 于是那条路径完全不需要 Key。
        // 默认只听 127.0.0.1 时看不出来，一旦开了「允许局域网访问」，同网段
        // 任何设备不带 Key 就能转发、把账号额度烧掉。这里改成「白名单之外一律鉴权」：
        // 只有 OPTIONS 预检、`/` 与 `/health` 状态页不需要 Key（它们不碰账号）。
        String path = req.path;
        boolean open = "OPTIONS".equals(req.method)
                || path.equals("/") || path.equals("/health");
        if (!open && !checkAuth(req, out, trace)) return false;

        if ("GET".equals(req.method) && (path.equals("/v1/models") || path.equals("/v1/models/"))) {
            handleModels(out);
        } else if ("GET".equals(req.method) && path.startsWith("/v1/models/")) {
            // 单个模型查询。以前落到 404 分支 —— 但 OpenAI SDK 和 OpenWebUI
            // 会在「选完模型」后探一次 `/v1/models/{id}`，404 会被当成
            // 「模型不存在」，于是在客户端里该模型直接不可选。
            handleModelOne(out, path.substring("/v1/models/".length()));
        } else if ("POST".equals(req.method) && (path.equals("/v1/chat/completions") || path.equals("/chat/completions"))) {
            handleChat(req, out, trace);
        } else if ("GET".equals(req.method) && (path.equals("/") || path.equals("/health"))) {
            handleStatus(out);
        } else if ("GET".equals(req.method) && (path.equals("/v1") || path.equals("/v1/"))) {
            handleIndex(out);
        } else if ("OPTIONS".equals(req.method)) {
            writeRaw(out, 204, "text/plain", new byte[0], false);
        } else if (isKnownUnsupported(req.method, path)) {
            // 明确告诉客户端「这个端点没有」，而不是给一个含糊的 404 ——
            // 后者会让调用方以为地址填错了，去改 Base URL。
            writeError(out, 501, "not_implemented",
                    "网关不提供 " + path + "：上游没有该能力（只代理 chat/completions 与 models）。"
                            + " embeddings / images / audio 请直接用原始服务商。");
        } else {
            writeError(out, 404, "not_found_error", "no route for " + req.method + " " + path);
        }
        // 响应已写：只有「连接上确实已经排着下一个请求」才继续这条连接。
        // 否则应当关闭 —— 客户端正在等 FIN，让线程白等一个读超时没有意义。
        return req.morePending;
    }

    /**
     * 是否是「OpenAI 有、但我们明确不代理」的端点。
     *
     * <p>回 501 而不是 404 的意义：客户端看到 404 会以为 Base URL 填错了，
     * 从而去改配置；501 明确说「这个网关不实现它」，用户就知道该换服务商。
     */
    private static boolean isKnownUnsupported(String method, String path) {
        if (!"POST".equals(method)) return false;
        String p = path;
        if (p.startsWith("/v1/")) p = p.substring(3);
        return p.equals("/embeddings") || p.equals("/completions")
                || p.equals("/images/generations") || p.equals("/audio/speech")
                || p.equals("/audio/transcriptions") || p.equals("/rerank");
    }

    /**
     * 校验调用方的 Key（`Authorization: Bearer …` 或 `x-api-key`）。
     *
     * <p>用 {@link #constantTimeEquals} 而不是 `String.equals`：后者在首个不同
     * 字节处就返回，理论上可以被计时攻击逐字节猜出 Key。网关一旦开了局域网
     * 访问就在网络里，这个成本很低、值得做。
     */
    private boolean checkAuth(Request req, OutputStream out, String trace) throws IOException {
        String token = req.header("authorization");
        if (token != null && token.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
            token = token.substring(7).trim();
        } else {
            token = req.header("x-api-key");
        }
        if (token == null) token = "";
        if (!constantTimeEquals(token, config.apiKey())) {
            log("[conn:" + trace + "] 鉴权失败（" + (token.isEmpty() ? "未提供 Key" : "Key 不匹配") + "）");
            writeError(out, 401, "invalid_request_error",
                    "missing or invalid API key (Authorization: Bearer <key>)");
            return false;
        }
        return true;
    }

    /**
     * 常量时间字符串比较（长度不同也走固定轮数）。
     *
     * <p>不追求严格意义上的「与长度无关」，只保证**内容比较**不提前返回：
     * 长度本身会在任何实现里泄漏，而真正的密钥内容不会被逐字节试出来。
     */
    public static boolean constantTimeEquals(String a, String b) {        if (a == null || b == null) return a == b;
        int diff = a.length() ^ b.length();
        int n = Math.min(a.length(), b.length());
        for (int i = 0; i < n; i += 1) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        // 长度不同时把剩下的也走一遍，避免「长度差」直接短路
        for (int i = n; i < Math.max(a.length(), b.length()); i += 1) {
            diff |= 1;
        }
        return diff == 0;
    }

    // -----------------------------------------------------------------------
    // /v1/models
    // -----------------------------------------------------------------------

    private void handleModels(OutputStream out) throws IOException {
        JSONArray data = buildModelsArray();
        JSONObject body = new JSONObject();
        try {
            body.put("object", "list");
            body.put("data", data);
        } catch (Exception ignored) {
        }
        writeRaw(out, 200, "application/json; charset=utf-8",
                body.toString().getBytes(StandardCharsets.UTF_8), true);
    }

    /**
     * 单个模型的查询（`GET /v1/models/{id}`）。
     *
     * <p>为什么必须有：OpenAI 官方 SDK 的 `client.models.retrieve("…")`、
     * OpenWebUI / LibreChat 这类界面在「选中模型」后会探一次这个端点。
     * 缺失时它们把模型标成不可用 —— 列表里明明有、却选不中。
     *
     * <p>id 里的冒号（`qcn:qmodel`）与可能的路径转义都要兼容：
     * 客户端可能发 `%3A`，也可能原样发冒号。
     */
    private void handleModelOne(OutputStream out, String rawId) throws IOException {
        String id = rawId == null ? "" : rawId;
        if (id.endsWith("/")) id = id.substring(0, id.length() - 1);
        id = urlDecode(id);
        JSONArray all = buildModelsArray();
        for (int i = 0; i < all.length(); i += 1) {
            JSONObject m = all.optJSONObject(i);
            if (m == null) continue;
            if (id.equals(m.optString("id", ""))) {
                writeRaw(out, 200, "application/json; charset=utf-8",
                        m.toString().getBytes(StandardCharsets.UTF_8), true);
                return;
            }
        }
        writeError(out, 404, "model_not_found",
                "没有模型 " + id + "（用 GET /v1/models 查看可用 id）");
    }

    /** 组装 `/v1/models` 的 data 数组（列表与单条查询共用同一份数据源）。 */
    private JSONArray buildModelsArray() {
        JSONArray data = new JSONArray();
        for (Channel c : config.channels()) {
            if (!c.enabled) continue;
            for (String model : c.effectiveModels()) {
                JSONObject m = new JSONObject();
                try {
                    // id 用**真实名**（如 `Qwen3.7-Plus`），用户才能看懂。
                    // 内部 key（`qmodel`）也仍然接受，见 handleChat 的 resolve。
                    m.put("id", c.id + ":" + c.displayNameOf(model));
                    m.put("object", "model");
                    m.put("created", 0);
                    m.put("owned_by", "channel-" + c.id);
                    // 把内部 id 一并给出：需要精确指定时客户端可以用它，
                    // 也方便排查「这个名字对应哪个上游 key」。
                    m.put("upstream_id", model);
                } catch (Exception ignored) {
                }
                data.put(m);
            }
        }
        return data;
    }

    /** URL 解码（只处理 `%XX`；坏转义原样返回，不让它把路由搞崩）。 */
    public static String urlDecode(String s) {
        if (s == null || s.indexOf('%') < 0) return s == null ? "" : s;
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /**
     * `GET /v1`：接入信息（JSON）。
     *
     * <p>为什么值得有：配客户端时最常问的是「Base URL 到底填哪个」。
     * 直接访问 `/v1` 就能拿到 `base_url` 与端点清单，
     * 不必去翻 App 或状态页 —— 而且脚本化检查也更方便。
     *
     * <p>**不返回 API Key**：这个端点可能被局域网访问，Key 只能从 App 取。
     */
    private void handleIndex(OutputStream out) throws IOException {
        JSONObject body = new JSONObject();
        try {
            String base = "http://127.0.0.1:" + config.port() + "/v1";
            body.put("object", "gateway");
            body.put("base_url", base);
            body.put("auth", "Authorization: Bearer <api key>（Key 见 App 首页）");
            JSONArray eps = new JSONArray();
            eps.put("POST " + base + "/chat/completions");
            eps.put("GET " + base + "/models");
            eps.put("GET " + base + "/models/{model}");
            body.put("endpoints", eps);
            int enabled = 0;
            int models = 0;
            for (Channel c : config.channels()) {
                if (!c.enabled) continue;
                enabled += 1;
                models += c.effectiveModels().size();
            }
            body.put("channels", enabled);
            body.put("models", models);
        } catch (Exception ignored) {
        }
        writeRaw(out, 200, "application/json; charset=utf-8",
                body.toString().getBytes(StandardCharsets.UTF_8), true);
    }

    // -----------------------------------------------------------------------
    // /v1/chat/completions
    // -----------------------------------------------------------------------

    private void handleChat(Request req, OutputStream out, String trace) throws IOException {
        String bodyText = new String(req.body, StandardCharsets.UTF_8);
        JSONObject body;
        try {
            body = new JSONObject(bodyText);
        } catch (Exception e) {
            // 把解析失败的原因带出来一点：客户端发空体 / 发成表单时，
            // 只回一句「body is not JSON」帮不上忙。
            String hint = bodyText.trim().isEmpty() ? "（请求体为空）"
                    : "（开头：" + truncate(bodyText.trim(), 60) + "）";
            writeError(out, 400, "invalid_request_error", "body is not JSON " + hint);
            return;
        }

        String modelId = body.optString("model", "").trim();
        if (modelId.isEmpty()) {
            writeError(out, 400, "invalid_request_error", "body.model is required");
            return;
        }
        // messages 缺失也要早报：上游会回一句语义含糊的 400，
        // 而这里能明确说是哪个字段。
        if (!body.has("messages") && !body.has("input")) {
            writeError(out, 400, "invalid_request_error",
                    "body.messages is required（chat/completions 至少需要一条消息）");
            return;
        }

        // 解析 <渠道id>:<模型>
        String channelId;
        String upstreamModel;
        int colon = modelId.indexOf(':');
        if (colon > 0) {
            channelId = modelId.substring(0, colon);
            upstreamModel = modelId.substring(colon + 1);
        } else {
            // 裸模型 id：在已启用渠道里唯一命中才路由
            channelId = null;
            upstreamModel = modelId;
            List<Channel> hits = new ArrayList<>();
            for (Channel c : config.channels()) {
                if (!c.enabled) continue;
                // 裸名可能是内部 key，也可能是真实名（`Qwen3.7-Plus`）
                if (c.resolveModelId(modelId) != null) hits.add(c);
            }
            if (hits.size() == 1) {
                channelId = hits.get(0).id;
            } else if (hits.size() > 1) {
                // 多命中时给一条能直接复制的命令，而不是只抱怨「有歧义」。
                StringBuilder sb = new StringBuilder();
                sb.append("模型 ").append(modelId).append(" 在 ")
                        .append(hits.size()).append(" 个渠道中都存在，请加前缀指定：");
                for (Channel c : hits) {
                    sb.append("`").append(c.id).append(':').append(modelId).append("` ");
                }
                writeError(out, 400, "invalid_request_error", sb.toString().trim());
                return;
            } else {
                writeError(out, 404, "model_not_found",
                        "没有渠道提供模型 " + modelId + "（用 GET /v1/models 查看可用 id）");
                return;
            }
        }

        Channel channel = config.findChannel(channelId);
        if (channel == null) {
            writeError(out, 404, "channel_not_found",
                    "渠道 " + channelId + " 不存在（用 GET /v1/models 查看可用的渠道前缀）");
            return;
        }
        if (!channel.enabled) {
            writeError(out, 404, "channel_disabled",
                    "渠道 " + channelId + " 已停用（到 App「渠道」页启用）");
            return;
        }
        // 统一归一化一次：到这里 upstreamModel 可能是内部 key（`qmodel`）、
        // 也可能是真实名（`Qwen3.7-Plus`），后续所有判断（开关、路由、上游请求）
        // 都必须用内部 key，否则「按真实名关掉的模型」会绕过检查。
        {
            String resolved = channel.resolveModelId(upstreamModel);
            if (resolved != null) upstreamModel = resolved;
        }
        // 模型级开关：前缀写法（ds:model-b）也要拦。
        //
        // 只过滤 /v1/models 是不够的 —— 客户端可以绕过列表直接指定 id，
        // 那样「关掉的模型」仍会消耗账号额度。这里对带前缀的请求同样校验。
        if (channel.isModelDisabled(upstreamModel)) {
            writeError(out, 403, "model_disabled",
                    "模型 " + channelId + ":" + upstreamModel + " 已在该渠道里关闭（到 App 里勾选启用）");
            return;
        }
        // 代理型渠道必须有 Key；登录型看 token
        if (!Channel.KIND_LOGIN.equals(channel.kind) && channel.apiKeys.isEmpty()) {
            writeError(out, 503, "insufficient_quota", "渠道 " + channelId + " 没有配置 API Key");
            return;
        }
        if (Channel.KIND_LOGIN.equals(channel.kind) && !channel.hasCredential()) {
            writeError(out, 401, "invalid_request_error", "渠道 " + channelId + " 尚未登录");
            return;
        }

        boolean wantStream = body.optBoolean("stream", false);
        try {
            body.put("model", upstreamModel);
        } catch (Exception ignored) {
        }

        // —— 反封号闸门 ——
        //
        // 放在这里（渠道、模型、凭据都校验完之后）而不是更靠前：
        // 参数错误不该占节奏配额，也不该被记进「今日请求数」。
        // 冷却是**硬闸门**：判定不过时一个字节都不发上游，否则「一边冷却
        // 一边继续撞」只会加重风控。
        RiskGuard.Decision decision = guard.enter(channel);
        if (!decision.allowed) {
            log("[guard:" + channel.id + "] 已拦截：" + decision.message);
            writeGuardError(out, decision);
            return;
        }
        try {
            proxyChat(channel, body.toString(), wantStream, out, trace);
        } finally {
            guard.exit(channel);
        }
    }

    /** 把请求转发给上游，流式响应边收边发（不缓冲）。 */
    private void proxyChat(Channel channel, String payload, boolean wantStream, OutputStream out)
            throws IOException {
        proxyChat(channel, payload, wantStream, out, "");
    }

    /** 带 trace 的版本（trace 只用于日志关联，不参与协议）。 */
    private void proxyChat(Channel channel, String payload, boolean wantStream, OutputStream out,
                           String trace) throws IOException {
        // 登录型渠道用 accessToken，代理型用第一个 API Key
        boolean login = Channel.KIND_LOGIN.equals(channel.kind);
        if (login) channel = ensureFreshToken(channel);

        // 华为 CodeArts 走华为云 SDK-HMAC-SHA256 签名，没有 Bearer 令牌
        if (LoginProviders.CODEARTS.equals(channel.loginType)) {
            proxyChatCodeArts(channel, payload, wantStream, out);
            return;
        }

        // Qoder（国际版 / 国内版）上游是 cosy 网关：
        // 请求体要 cosyEncode、Authorization 要 COSY 签名、还要一组 cosy-* 头。
        // 响应虽是明文 OpenAI SSE，但**请求**必须签名，故单独走一条路径。
        if (LoginProviders.isQoderFamily(channel.loginType)) {
            proxyChatQoder(channel, payload, wantStream, out);
            return;
        }

        // ZCode 上游是 **Anthropic Messages 协议**，不是 OpenAI 兼容：
        // 客户端只认 /api/v1/zcode-plan/anthropic/v1/messages（其余路径 404），
        // 请求/响应都要做一层转换，否则调用必失败。
        if (LoginProviders.ZCODE.equals(channel.loginType)) {
            proxyChatZcode(channel, payload, wantStream, out);
            return;
        }

        // 基址缺失时报「no protocol: /chat/completions」只会让人以为是网络问题。
        // 这是配置问题，要说清楚是哪个渠道、怎么补。
        String base = chatBase(channel);
        if (base.isEmpty()) {
            channel.lastError = "渠道未配置 Base URL";
            log("[proxy:" + channel.id + "] 渠道未配置 Base URL");
            writeError(out, 502, "config_error",
                    "渠道 " + channel.id + " 缺少 Base URL"
                            + (login ? "（登录型渠道请重新登录以补齐）"
                                     : "（到 App「渠道」页补上，如 https://api.deepseek.com/v1）"));
            return;
        }

        // 代理型的 Key 由反封号引擎挑：单 Key 被限流后自动轮到下一个。
        // 登录型没有「多账号轮换」的概念（换令牌等于换账号），只用当前令牌。
        String key;
        if (login) {
            key = channel.accessToken;
        } else {
            int idx = guard.keyIndex(channel);
            if (idx < 0 || idx >= channel.apiKeys.size()) idx = 0;
            key = channel.apiKeys.get(idx);
        }
        HttpURLConnection conn = null;
        // 是否已经往客户端写出过响应头。流式进行中失败时不能再写第二份响应，
        // 否则客户端会读到「一个完整响应 + 一个畸形响应」。
        boolean headersSent = false;
        try {
            URL url = new URL(base + "/chat/completions");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(UPSTREAM_READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            // WorkBuddy **只支持流式**：要 `application/json` 会回
            // `11101 Non-stream chat request is currently not supported`。
            // 所以它永远要 SSE，非流式的聚合在下面自己做。
            LoginProviders.Spec cap = LoginProviders.specOf(channel.loginType);
            boolean streamOnly = cap != null && cap.streamOnly;
            conn.setRequestProperty("Accept",
                    (wantStream || streamOnly) ? "text/event-stream" : "application/json");
            if (login) {
                // WorkBuddy 网关靠这几个头把请求认成「官方插件」的调用
                LoginProviders.Spec spec = LoginProviders.specOf(channel.loginType);
                if (spec != null) {
                    conn.setRequestProperty("X-Domain", channel.domain.isEmpty() ? spec.apiDomain : channel.domain);
                    conn.setRequestProperty("X-Product-Code", spec.productCode);
                    conn.setRequestProperty("X-Product", spec.productCode);
                    conn.setRequestProperty("User-Agent", spec.userAgent);
                }
                // WorkBuddy 两区域的 chat 网关会校验「会话三元组」。
                //
                // ⚠ 这是实测出来的硬要求（2026-11-04）：
                //   不带这三个头 → HTTP 400 {"code":11128,"msg":"request illegal"}
                //   错误文案说「没通过渠道校验，可能不是官方客户端发出的」，
                //   看起来像需要伪造客户端指纹，其实只要补这三个头就 200 + SSE。
                //   国内版宽松（不带也 200），但带上无害、且能吃到会话级缓存。
                if (isWorkbuddyFamily(channel.loginType)) {
                    String chatId = randomTraceId();
                    conn.setRequestProperty("X-Conversation-ID", channel.id + "-" + chatId);
                    conn.setRequestProperty("X-Conversation-Message-ID", chatId);
                    conn.setRequestProperty("X-Conversation-Request-ID", chatId);
                    conn.setRequestProperty("X-Agent-Purpose", "conversation");
                    conn.setRequestProperty("X-IDE-Name", "WorkBuddy");
                    conn.setRequestProperty("X-IDE-Type", "WorkBuddy");
                    conn.setRequestProperty("X-IDE-Version", "5.5.2");
                }
                if (!channel.enterpriseId.isEmpty()) {
                    conn.setRequestProperty("X-Enterprise-Id", channel.enterpriseId);
                    conn.setRequestProperty("X-Tenant-Id", channel.enterpriseId);
                }
                // Raccoon 用 X-Org-Code 区分个人 / 企业空间（个人账号是空串也照发）
                if (LoginProviders.RACCOON.equals(channel.loginType)) {
                    conn.setRequestProperty("X-Org-Code", channel.officeIdentity);
                    conn.setRequestProperty("X-Raccoon-Language", "zh");
                    conn.setRequestProperty("X-Client-Platform", "android");
                }
            }

            // WorkBuddy 要求 messages 的**第一条必须是 system 角色**。
            //
            // ⚠ 这是实测出来的（2026-11-10）：不带 system 时上游回
            //   `11128 first message is not system prompt` —— 与「渠道校验」
            //   是**同一个错误码**，文案却完全不同，极易误判成要伪造客户端指纹。
            //   补一条空内容的 system 即可通过（空串也认）。
            //
            // 发往上游之前的所有整形（补参数 / 强制流式 / 中性化指纹 / 补 system）
            // 现在合并成**一次解析、一次序列化**，见 shapeUpstreamPayload。
            // 旧写法是四个字符串函数串联：WorkBuddy 渠道每个请求要做 4 次
            // JSON 解析 + 4 次序列化 + 4 次 getBytes，而 messages 里通常挂着
            // 整段上下文 —— 这是首字节延迟里最实的一块。
            byte[] reqBytes = shapeUpstreamPayload(payload, channel, cap);

            // ⚠⚠ 定长流式模式（= 显式 Content-Length）必须在 **connect 之前** 设置。
            // getOutputStream() 会隐式 connect；之后再调 setFixedLengthStreamingMode
            // 会抛 `IllegalStateException: Already connected`，被 catch 包成
            // 「转发失败：Already connected」——看起来像网络问题，实际是调用顺序。
            //
            // 为什么一定要显式给长度：不给时 HttpURLConnection 退化成 chunked，
            // 部分企业网关（华为云 APIG 等）直接拒收 chunked 体。
            conn.setFixedLengthStreamingMode(reqBytes.length);
            OutputStream os = conn.getOutputStream();
            os.write(reqBytes);
            os.flush();
            os.close();

            int status = conn.getResponseCode();
            // 上游的 Retry-After 比我们的估算更准（尤其代理型 API），优先采信
            String retryAfter = conn.getHeaderField("Retry-After");
            String contentType = conn.getContentType();
            if (contentType == null) contentType = wantStream
                    ? "text/event-stream; charset=utf-8" : "application/json; charset=utf-8";
            boolean upstreamIsSse = contentType.contains("event-stream");
            log("[proxy:" + channel.id + "] → HTTP " + status + "（" + (wantStream ? "流式" : "非流式")
                    + (trace.isEmpty() ? "" : " · " + trace) + "）");

            if (status < 200 || status >= 300) {
                // 错误体尽量原样转述
                InputStream es = conn.getErrorStream();
                byte[] err = es == null ? new byte[0] : readAll(es);
                String msg = new String(err, StandardCharsets.UTF_8);
                if (msg.isEmpty()) msg = "上游返回 HTTP " + status;
                channel.lastError = "HTTP " + status + "：" + msg;
                log("[proxy:" + channel.id + "] 上游失败 HTTP " + status + "：" + truncate(msg, 200));
                RiskGuard.Event risk = markUpstream(channel, status, msg, retryAfter);
                // 识别「共用错误码」的门，给出能动手的说明而不是照抄上游文案
                String hint = explainUpstreamRejection(channel, msg);
                if (hint != null) {
                    channel.lastError = hint;
                    // 风控 / 限流必须回 429：502 会让客户端当成「服务端故障」立刻重试，
                    // 正好把刚刚冷却下来的账号又撞一次。
                    if (needsBackoff(risk)) {
                        String ra = retryAfter == null || retryAfter.isEmpty()
                                ? guardRetryAfter(channel) : retryAfter;
                        writeErrorWithRetry(out, 429, "upstream_error", hint, ra);
                    } else {
                        writeError(out, 502, "upstream_error", hint);
                    }
                    return;
                }
                writeRaw(out, status, contentType, err, true);
                return;
            }

            channel.lastError = "";
            InputStream is = conn.getInputStream();

            // SSE 里的「伪成功」：有些上游（Qoder 已实测）**HTTP 200 但响应体是
            // `event: error` + `{"code":"invalid_model_error"}`。直接透传的话，
            // 客户端会以为请求成功、只是「没有输出」，永远看不到真实原因。
            // 所以先窥探首块：真是错误就改写成正常错误响应。
            //
            // ⚠ 非流式请求也可能收到 SSE（streamOnly 上游），所以窥探**不能只在
            //   wantStream 时做**：以前的条件是 `if (wantStream)`，于是
            //   WorkBuddy 在 stream=false 时遇到 SSE 错误事件会走进聚合器，
            //   被聚合成一条「正文为空、finish_reason=stop」的成功响应 ——
            //   客户端看到 200 + 空回答，比报错更难查。
            byte[] head = new byte[0];
            {
                java.io.ByteArrayOutputStream peek = new java.io.ByteArrayOutputStream();
                byte[] tmp = new byte[1024];
                // 读到一个**完整事件**为止（`\n\n` 结尾）：SSE 是分块到达的，
                // 只读一次很可能只拿到 `event: error` 这一行，data 还没到 ——
                // 那样会「识别到错误却抽不出原因」。
                //
                // 循环上限就是 8192 字节（每次最多读 1024，即最多 8 轮），
                // 不需要额外的轮次计数。
                while (peek.size() < 8192) {
                    int got = is.read(tmp);
                    if (got <= 0) break;
                    peek.write(tmp, 0, got);
                    String sofar = new String(peek.toByteArray(), StandardCharsets.UTF_8);
                    if (sofar.contains("\n\n") || sofar.contains("\r\n\r\n")) break;
                }
                head = peek.toByteArray();
                String headText = new String(head, StandardCharsets.UTF_8);
                if (UpstreamError.isSseErrorEvent(headText)) {
                    String friendly = UpstreamError.describeSseError(headText);
                    channel.lastError = friendly;
                    log("[proxy:" + channel.id + "] 上游以 SSE 返回错误：" + friendly);
                    // HTTP 200 + `event: error` 也算一次上游失败：里面可能是
                    // 限流/风控文案，交给引擎识别（认得出来就会冷却）。
                    RiskGuard.Event risk = markUpstream(channel, 200, headText, null);
                    if (needsBackoff(risk)) {
                        writeErrorWithRetry(out, 429, "upstream_error", friendly,
                                guardRetryAfter(channel));
                    } else {
                        writeError(out, 502, "upstream_error", friendly);
                    }
                    is.close();
                    return;
                }
            }
            // 到这里才确认是真正的成功响应（不是 SSE 伪成功）
            markSuccess(channel);

            // 客户端要的是**非流式**：先把整段响应收完，再一次性发出去。
            //
            // 为什么不边收边发：非流式响应只有在收全之后才能知道长度，
            // 而不知长度就只能靠「关连接」告诉客户端结束 —— 客户端要多等
            // 一次 FIN，且中途上游截断时它分不清「正常结束」还是「断了」。
            // 收全之后我们可以给出精确的 Content-Length，并且能识别截断。
            //
            // 流式（wantStream）仍走下面的边收边发：那才是它的价值所在。
            if (!wantStream) {
                byte[] whole;
                if (upstreamIsSse) {
                    // 上游只会给 SSE（WorkBuddy）：本地聚合成一条 chat.completion
                    SseAggregator.Result agg = SseAggregator.aggregateBytes(head, is);
                    is.close();
                    if (agg.streamError != null) {
                        // 聚合过程中发现错误帧：如实报错，不要回一条空的「成功」。
                        channel.lastError = agg.streamError;
                        markUpstream(channel, 200, agg.streamError, null);
                        writeError(out, 502, "upstream_error",
                                "上游以 SSE 返回错误：" + truncate(agg.streamError, 500));
                        return;
                    }
                    whole = SseAggregator.toCompletion(agg, "chatcmpl-gateway", channel.id)
                            .toString().getBytes(StandardCharsets.UTF_8);
                } else {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    if (head.length > 0) bos.write(head, 0, head.length);
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                    is.close();
                    whole = bos.toByteArray();
                }
                // 上游声明了长度却少给了字节 → 这是截断，必须让客户端知道，
                // 否则它会拿一段不完整的 JSON 去解析，报出的错指向「格式非法」。
                long declared = conn.getContentLengthLong();
                if (declared > 0 && !upstreamIsSse && whole.length < declared) {
                    channel.lastError = "上游响应被截断";
                    log("[proxy:" + channel.id + "] 上游响应截断：" + whole.length + "/" + declared);
                    writeError(out, 502, "upstream_truncated",
                            "上游响应被截断（收到 " + whole.length + " / " + declared
                                    + " 字节），这不是网关的问题，请重试");
                    return;
                }
                // 状态码沿用上游的 2xx（聚合出来的体也按上游语义回）：
                // 一律写 200 会把 206 / 201 这类语义压平，客户端按 200
                // 处理的假设就未必成立。
                writeRaw(out, status, "application/json; charset=utf-8", whole, true);
                return;
            }

            writeHeaders(out, status, contentType, true);
            headersSent = true;
            if (head.length > 0) {
                out.write(head);
                out.flush();
            }
            // 上游 → 客户端：**字节级搬运**，不解码、不逐行转字符串。
            //
            // ⚠ 旧实现虽已按块读写，但块尾可能恰好切在 UTF-8 三字节字符中间 ——
            //   那块字节被原样发出去，客户端解码时就变成 U+FFFD。中继链路
            //   本来的工作只是搬字节，所以这里按块直传，只在「块尾残缺」时
            //   把残字节留到下一块拼回去。
            relayUpstreamBytes(is, out);
        } catch (java.net.SocketTimeoutException e) {
            // 上游静默（读到一半不再发字节）→ 读超时。它和「连接失败」是两回事：
            // 客户端已经收到了一部分正文，必须收到一个**明确的结束**，否则它会
            // 一直等到自己超时（OpenAI 客户端通常 600s），表现为「卡住不动」。
            channel.lastError = "上游读超时（" + UPSTREAM_READ_TIMEOUT_MS / 1000 + " 秒未收到数据）";
            log("[proxy:" + channel.id + "] 上游读超时：" + e.getMessage());
            writeStreamAbort(out, headersSent, "上游停止发送数据（读超时）");
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] 转发失败：" + e.getMessage());
            // 头可能已经发出去了（流式进行中失败）。这时候再写一个完整的
            // HTTP 响应会让客户端收到「两份响应」——所以只在还没写头时回错误。
            if (!headersSent) {
                writeError(out, 502, "network_error",
                        "无法连接上游 " + channel.baseUrl + "：" + e.getMessage());
            } else {
                log("[proxy:" + channel.id + "] 响应已开始，无法再回错误（客户端会看到流中断）");
                writeStreamAbort(out, true, "上游连接中断：" + e.getMessage());
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 流已经开了之后必须中止时，给客户端一个**明确的结束**。
     *
     * <h3>为什么不能「直接不写了」</h3>
     *
     * <p>流式响应的响应头没有 Content-Length，客户端是靠「读到连接关闭」
     * 判断结束的。如果我们什么都不写就返回，连接关闭的那一刻客户端会把它
     * 当成**正常结束**：一条被上游截断的回答会看起来像「模型就说这么多」，
     * 而不是「出错了」——这正是本项目反复强调的「假成功比报错更难查」。
     *
     * <p>所以中止时要补一个 SSE 错误帧（客户端会把它显示成错误），并补上
     * {@code data: [DONE]} 让按行解析的客户端正常退出循环。
     *
     * @param headersSent 响应头是否已经写出（没写就别补帧，交给调用方回错误码）
     */
    private void writeStreamAbort(OutputStream out, boolean headersSent, String reason) {
        if (!headersSent) return;
        try {
            String payload = "data: {\"error\":{\"message\":\"" + jsonEscape(truncate(reason, 300))
                    + "\",\"type\":\"upstream_error\"}}\n\ndata: [DONE]\n\n";
            out.write(payload.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception ignored) {
            // 客户端已经走了：写了也没人收，忽略
        }
    }

    /**
     * 把上游流**按字节**中继给客户端（SSE 透传）。
     *
     * <h3>两个必须做对的细节</h3>
     *
     * <ol>
     *   <li><b>不做解码/编码</b>：中继的语义就是「上游发什么，客户端收什么」。
     *       逐行 {@code new String} + {@code getBytes} 会把扇出成本翻倍，
     *       长回答时在手机上就是可感知的 CPU 与 GC 抖动。</li>
     *   <li><b>块边界不切汉字</b>：{@code InputStream.read} 可能停在 UTF-8
     *       字符中间。我们不做解码，但客户端会 —— 所以这里把「本块末尾残缺的
     *       多字节序列」留到下一块，与下一块的字节拼成完整字符再发。</li>
     * </ol>
     *
     * <p>每块写完都 flush：SSE 的价值是「逐字出现」，攒在缓冲区里客户端会以为卡住。
     * 不关闭输入流 —— 由调用方统一 close（这几条链路里 conn.disconnect()
     * 在 finally 负责收尾）。
     *
     * @return 实际转发的字节数（诊断用）
     */
    public static long relayUpstreamBytes(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[RELAY_BUF_SIZE];
        // 上一块尾部没发出去的残缺字节（最多 3 个）
        int carry = 0;
        long total = 0;
        int n;
        while ((n = in.read(buf, carry, buf.length - carry)) > 0) {
            int end = carry + n;
            int cut = trimIncompleteUtf8(buf, end);
            int send = end - cut;
            if (send > 0) {
                out.write(buf, 0, send);
                out.flush();
                total += send;
            }
            if (cut > 0) System.arraycopy(buf, send, buf, 0, cut);
            carry = cut;
        }
        // 流结束时把残字节也发出去（上游既然断了，别再吞字节）
        if (carry > 0) {
            out.write(buf, 0, carry);
            out.flush();
            total += carry;
        }
        return total;
    }

    /** 中继缓冲区：8 KiB 对 SSE 足够，又不至于在慢客户端上占用过多。 */
    private static final int RELAY_BUF_SIZE = 8192;

    /**
     * 计算 {@code buf[0..end)} 末尾「不完整的 UTF-8 序列」字节数。
     *
     * <p>返回 0 表示整块都可以安全发出去；返回 1~3 表示末尾这么多字节要留到下一块。
     * 只往回看最多 3 个字节（UTF-8 最长 4 字节，前导字节之后最多 3 个续字节）。
     *
     * @return 需要保留的字节数
     */
    public static int trimIncompleteUtf8(byte[] buf, int end) {
        if (end <= 0) return 0;
        int i = end - 1;
        int back = 0;
        while (i >= 0 && back < 4) {
            int b = buf[i] & 0xFF;
            if ((b & 0xC0) != 0x80) {
                // 前导字节：算它需要几个字节
                int need;
                if ((b & 0x80) == 0x00) need = 1;         // 0xxxxxxx
                else if ((b & 0xE0) == 0xC0) need = 2;    // 110xxxxx
                else if ((b & 0xF0) == 0xE0) need = 3;    // 1110xxxx
                else if ((b & 0xF8) == 0xF0) need = 4;    // 11110xxx
                else return 0;                            // 非法前导：不拦，原样发
                int have = end - i;
                return have >= need ? 0 : have;
            }
            back += 1;
            i -= 1;
        }
        // 整块都是续字节（8 KiB 的续字节不可能，属于畸形数据）：原样发
        return 0;
    }

    /**
     * ZCode 的转发：**OpenAI ⇄ Anthropic Messages 协议转换**。
     *
     * <h3>为什么必须转换</h3>
     *
     * ZCode 的上游是 Anthropic 兼容端点
     * `POST /api/v1/zcode-plan/anthropic/v1/messages`（实测：其余
     * `/api/v1/chat/completions`、`/api/v1/anthropic/v1/messages` 都是 404）。
     * 它的请求体是 `{model, max_tokens, system, messages:[{role, content:[{type:"text",text}]}]}`，
     * 响应是 Anthropic 的 `content_block_delta` 事件流 —— 与 OpenAI 的
     * `choices[].delta.content` 完全不是一回事。直接透传必失败。
     *
     * <p>所以这里做双向转换（流式也转）：客户端仍然只说 OpenAI，
     * 网关负责两头翻译。**不能只改 URL 了事** —— 那是最容易踩的坑。
     */
    private void proxyChatZcode(Channel channel, String payload, boolean wantStream,
                                OutputStream out) throws IOException {
        String base = chatBase(channel);
        if (base.isEmpty()) {
            channel.lastError = "ZCode 渠道未配置 Base URL";
            writeError(out, 502, "config_error", "渠道 " + channel.id + " 未配置 Base URL（应为 "
                    + LoginProviders.chatBaseFor(LoginProviders.ZCODE) + "）");
            return;
        }
        String url = base + "/messages";

        String body;
        String model;
        try {
            body = ZcodeBridge.toAnthropicRequest(new org.json.JSONObject(payload));
            model = new org.json.JSONObject(payload).optString("model", "");
        } catch (Exception e) {
            writeError(out, 400, "invalid_request_error", "请求体无法转换：" + e.getMessage());
            return;
        }

        // ZCode 的鉴权是 zcode-plan 的 JWT（`zcodeJwt`），不是 bigmodel 的 accessToken。
        // 用错稳定 401（与签到/额度同一个坑，见 Checkin.zcodeAuth）。
        String token = channel.zcodeJwt == null || channel.zcodeJwt.isEmpty()
                ? Credits.pickZcodeJwtFromAccess(channel.accessToken)
                : channel.zcodeJwt;
        if (token == null || token.isEmpty()) {
            channel.lastError = "ZCode 缺少 zcode-plan 凭据";
            writeError(out, 401, "invalid_request_error", "ZCode 缺少 zcode-plan 凭据，请重新登录");
            return;
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(UPSTREAM_READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("anthropic-version", "2023-06-01");
            conn.setRequestProperty("Accept",
                    wantStream ? "text/event-stream" : "application/json");
            // 客户端身份头：上游按这套头认出「官方客户端」。
            // ⚠ 之前这里手写了六七个字段，缺 X-ZCode-Agent / X-Os-Category /
            //   X-Device-Mid —— 少任何一个都会被判成非官方客户端，
            //   表现是「登录是好的、聊天稳定 401」。统一走 ZcodeIdentity，
            //   保证聊天 / 额度 / 领取三条链路发的是同一套身份。
            for (String[] h : ZcodeIdentity.headersFor(channel)) {
                if (h != null && h.length >= 2) conn.setRequestProperty(h[0], h[1]);
            }

            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();

            int status = conn.getResponseCode();
            String retryAfter = conn.getHeaderField("Retry-After");
            if (status < 200 || status >= 300) {
                InputStream es = conn.getErrorStream();
                byte[] err = es == null ? new byte[0] : readAll(es);
                String msg = new String(err, StandardCharsets.UTF_8);
                channel.lastError = "HTTP " + status + "：" + msg;
                log("[proxy:" + channel.id + "] 上游失败 HTTP " + status);
                // 交给风控引擎：3012 / 验证码都会自动进入冷却，后续请求直接拦下
                markUpstream(channel, status, msg, retryAfter);
                // 三种失败要分开说，否则用户只会被一句「请重新登录」带偏：
                //   ① 凭据问题 → 让用户重新登录；
                //   ② 验证码挑战（3007 / 403+captcha）→ 不是凭据问题，重登没用；
                //   ③ 其它上游错误 → 原样带出来，别猜。
                String friendly;
                String type;
                if (ZcodeIdentity.isRiskBlock(status, msg)) {
                    // 3012 unusual activity：风控，不是凭据问题。
                    // 报「请重新登录」会让用户白折腾一轮，而且频繁重试会加重风控。
                    friendly = "ZCode 上游风控拦截（3012 unusual activity）："
                            + "这不是凭据过期。网关已自动进入冷却并在冷却期间停发请求，"
                            + "剩余时间可在「防护」页查看；若持续出现请覆盖安装最新版。";
                    type = "rate_limit_error";
                } else if (ZcodeIdentity.isCaptchaChallenge(status, msg)) {
                    friendly = "ZCode 要求人机验证，请在 App 里点该渠道的「额度」刷新一次后重试";
                    type = "rate_limit_error";
                } else if (status == 401 || status == 403) {
                    friendly = ZcodeBridge.describeError(status, msg);
                    type = "authentication_error";
                } else {
                    friendly = ZcodeBridge.describeError(status, msg);
                    type = "upstream_error";
                }
                // 风控 / 验证码统一回 429：405 会让客户端以为「方法不对」，
                // 502 会被当成服务端故障立刻重试，两者都在鼓励它继续撞。
                boolean rateLimited = "rate_limit_error".equals(type);
                int outStatus = rateLimited ? 429 : status;
                if (rateLimited && (retryAfter == null || retryAfter.isEmpty())) {
                    retryAfter = guardRetryAfter(channel);
                }
                // 这次失败也是该模型可用性的一次「实时探测」：回写规格，
                // 界面上「繁忙 / 不可用」才会跟着真实流量走，而不必等下次刷新模型。
                noteTraffic(channel, model, msg, false);
                writeErrorWithRetry(out, outStatus, type, friendly, retryAfter);
                return;
            }

            channel.lastError = "";
            markSuccess(channel);
            if (wantStream) {
                // 边读边转：ZCode 的 `stream:true` 以前是「整段收完再一次性发出」，
                // 客户端等于是假流式（首字延迟 = 整条回答时长）。现在每个
                // content_block_delta 一到达就转成一帧写出去。
                relayZcodeStream(conn.getInputStream(), out, model);
                return;
            }
            String responseBody = new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8);
            // 成功也是一次探测：清掉该模型之前的「繁忙」标记
            noteTraffic(channel, model, responseBody, true);
            byte[] converted = ZcodeBridge.anthropicToOpenAi(
                    new org.json.JSONObject(responseBody), model).toString().getBytes(StandardCharsets.UTF_8);
            writeRaw(out, 200, "application/json; charset=utf-8", converted, true);
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] 转发失败：" + e.getMessage());
            writeError(out, 502, "network_error", "无法连接上游 " + base + "：" + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * ZCode 流式转发：Anthropic 事件流 → OpenAI SSE，**边到边转、边转边发**。
     *
     * <p>两个必须做对的地方：
     * <ol>
     *   <li>先发响应头再发数据 —— 否则「已经决定要流式」却攒到最后，
     *       与整段模式没有区别；</li>
     *   <li>上游没发 {@code message_stop} 就断流时补收尾帧 —— 少了它，
     *       客户端会以为流还没结束，一直挂到读超时。</li>
     * </ol>
     */
    private void relayZcodeStream(InputStream in, OutputStream out, String model) throws IOException {
        writeHeaders(out, 200, "text/event-stream; charset=utf-8", true);
        ZcodeBridge.StreamTranslator tr = new ZcodeBridge.StreamTranslator(model);
        Sse.Reader reader = new Sse.Reader(in, 8192);
        try {
            while (reader.next()) {
                Sse.Event ev = reader.event();
                if (!ev.hasData) continue;
                String payload = ev.data.trim();
                if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                org.json.JSONObject evt;
                try {
                    evt = new org.json.JSONObject(payload);
                } catch (Exception e) {
                    continue;
                }
                String chunk = tr.onEvent(evt);
                if (chunk != null && !chunk.isEmpty()) {
                    out.write(chunk.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
        } finally {
            reader.close();
        }
        String tail = tr.finishIfNeeded();
        if (tail != null && !tail.isEmpty()) {
            out.write(tail.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /**
     * Qoder（国际版 / 国内版）chat 代理。
     *
     * <p>上游是 cosy 网关的**加密推理端点**（不是 OpenAI 兼容端点）：
     * <ul>
     *   <li>国际版 {@code https://api2.qoder.sh/algo/api/v2/...}（本账户被套餐挡死）</li>
     *   <li>国内版 {@code https://gateway.qoder.com.cn/algo/api/v2/...}（实测 10 个模型可用）</li>
     * </ul>
     *
     * <p>请求侧三件事缺一不可（少任何一项都回 403 Signature invalid）：
     * <ol>
     *   <li>body 用 {@link QoderCosy#cosyEncode} 编码（自定义字母表 + n/3 重排）；</li>
     *   <li>{@code Authorization: Bearer COSY.<payloadB64>.<md5 签名>}；</li>
     *   <li>一组 {@code cosy-*} 头（user / machineid / machinetoken / machinetype /
     *       clienttype / business-* / scene / version / date / key）。</li>
     * </ol>
     *
     * <p>响应是明文 OpenAI SSE，每个 {@code data:} 帧里再套一层
     * {@code {"headers":…,"body":"<真正的 JSON 字符串>","statusCodeValue":200}}，
     * 所以要拆壳后重新拼成标准 SSE 给客户端。
     */
    private void proxyChatQoder(Channel channel, String payload, boolean wantStream,
                                OutputStream out) throws IOException {
        // ⚠ 这里**不能**用 chatBase(channel)：国际版的 baseUrl 是公开端点
        // `api2-v2.qoder.sh/model/v1`，而加密推理在 `api2.qoder.sh`，
        // 两者不同主机；用错会 404。
        String base = LoginProviders.qoderAlgoBase(channel.loginType);
        if (base.isEmpty()) {
            channel.lastError = "未知的 Qoder 区域";
            writeError(out, 502, "config_error", "渠道 " + channel.id + " 的 Qoder 区域未知");
            return;
        }

        String model = extractModel(payload);
        if (model.isEmpty()) {
            writeError(out, 400, "invalid_request_error", "请求缺少 model 字段");
            return;
        }

        String token = channel.accessToken;
        if (token == null || token.isEmpty()) {
            channel.lastError = "Qoder 缺少 accessToken";
            writeError(out, 401, "invalid_request_error", "Qoder 缺少凭据，请重新登录");
            return;
        }
        String uid = channel.uid == null ? "" : channel.uid;
        if (uid.isEmpty()) {
            // 老渠道没存 uid（该字段是后加的）。`dt-` token 不含 uid，
            // 但积分接口 `sash/api/v2/me/usage` 会回 `qoderUsage.userId` ——
            // 只要 token 有效就能拿到，用户不用重新登录。
            uid = Credits.fetchQoderUid(channel, 15_000);
            if (uid.isEmpty()) {
                channel.lastError = "Qoder 凭据缺少 uid 且无法自动获取";
                writeError(out, 401, "invalid_request_error",
                        "Qoder 凭据缺少 uid（cosy 签名必需），且自动获取失败 —— 请重新登录该渠道");
                return;
            }
            // 回填并落库：下次就不用再查
            //
            // ⚠ 必须真的落库。Config.channels() 每次都从 JSON 反序列化出**新对象**，
            // 这里只改内存里的 channel，请求结束就丢了 —— 于是之后**每一次**
            // Qoder 请求都要再打一次 uid 接口（多一次上游请求，还可能阻塞 15 秒）。
            channel.uid = uid;
            persistChannel(channel);
            log("[proxy:" + channel.id + "] 已自动补全 uid=" + uid);
        }

        // 设备指纹：优先用账号真实 machine_id，缺了才按 uid 派生。
        String machineId = channel.machineId == null ? "" : channel.machineId;
        String machineType = "5";
        if (machineId.isEmpty()) {
            try {
                String[] fp = QoderCosy.fingerprint(uid);
                machineId = fp[0];
                machineType = fp[1];
            } catch (Exception e) {
                machineId = uid;
            }
        }

        String url = base + LoginProviders.QODER_ALGO_PATH;

        HttpURLConnection conn = null;
        try {
            String inferBody = buildQoderInferBody(model, payload, channel.modelSpecs.get(model));
            String encodedBody = QoderCosy.cosyEncode(inferBody.getBytes("UTF-8"));

            QoderCosy.Session session = QoderCosy.newSession(
                    uid, channel.nickname, token, machineId, machineId, machineType);
            String payloadB64 = QoderCosy.buildPayloadB64(session.info);
            String date = QoderCosy.rfc1123();
            String sig = QoderCosy.signRequest(payloadB64, session.cosyKey, date,
                    encodedBody, QoderCosy.pathSigFrom(url));
            String auth = QoderCosy.composeBearer(payloadB64, sig);

            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(UPSTREAM_READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "text/event-stream");
            // 官方客户端的 UA：不设的话 HttpURLConnection 会发 Java/xxx，
            // 那是**所有渠道里最明显的一条「不是官方客户端」的特征**。
            conn.setRequestProperty("User-Agent", LoginProviders.qoderUserAgent());
            conn.setRequestProperty("Authorization", auth);
            conn.setRequestProperty("cosy-key", session.cosyKey);
            conn.setRequestProperty("cosy-user", uid);
            conn.setRequestProperty("cosy-machineid", machineId);
            conn.setRequestProperty("cosy-machinetoken", machineId);
            conn.setRequestProperty("cosy-machinetype", machineType);
            conn.setRequestProperty("cosy-clienttype", "5");
            conn.setRequestProperty("cosy-business-product", "cli");
            conn.setRequestProperty("cosy-business-type", "agent");
            conn.setRequestProperty("cosy-scene", "assistant");
            conn.setRequestProperty("cosy-version", QoderCosy.COSY_VERSION);
            conn.setRequestProperty("cosy-date", date);
            conn.setRequestProperty("X-Model-Key", model);
            conn.setRequestProperty("X-Model-Source", "system");

            java.io.OutputStream body = conn.getOutputStream();
            body.write(encodedBody.getBytes("UTF-8"));
            body.flush();
            body.close();

            int code = conn.getResponseCode();
            if (code != 200) {
                String err = readAllText(conn.getErrorStream());
                channel.lastError = "HTTP " + code;
                log("[proxy:" + channel.id + "] Qoder HTTP " + code + " " + truncate(err, 300));
                markUpstream(channel, code, err, conn.getHeaderField("Retry-After"));
                // 上游把业务错误包在 200 的 SSE 里，非 200 反而是网络层问题
                writeError(out, code >= 500 ? 502 : code, "upstream_error",
                        "Qoder 上游 HTTP " + code + "：" + truncate(err, 400));
                return;
            }

            String upstreamErr = relayQoderSse(conn, out, wantStream);
            if (upstreamErr != null) {
                // Qoder 把限流 / 风控包在 HTTP 200 的 SSE 里。原来这里无条件
                // markSuccess，等于「刚被限流就把风控计数清零」，冷却永远建立不起来。
                channel.lastError = upstreamErr;
                markUpstream(channel, 200, upstreamErr, null);
                return;
            }
            channel.lastError = "";
            markSuccess(channel);
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] Qoder 异常 " + e);
            // Qoder 把业务错误（含限流）包在 200 的 SSE 里，到这里才看得到原因
            markUpstream(channel, 0, String.valueOf(e.getMessage()), null);
            writeError(out, 502, "upstream_error", "Qoder 请求失败：" + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 把 Qoder 的「信封式」SSE 拆成标准 OpenAI SSE 转发。
     *
     * <p>上游每帧形如：
     * <pre>data:{"headers":{…},"body":"{\"choices\":[…]}","statusCodeValue":200,"statusCode":"OK"}</pre>
     * 其中 {@code body} 是**转义后的 JSON 字符串**，真正的增量在它里面。
     * 直接透传会让客户端看不懂，所以逐帧拆壳。
     *
     * @return 上游在流里报的错（`__ERR__` 帧）；正常结束返回 null。
     *         调用方据此决定记「成功」还是「上游失败」—— Qoder 把限流等
     *         业务错误包在 **HTTP 200** 的 SSE 里，不看返回值就会把一次
     *         被限流的请求记成成功，风控计数被错误地衰减。
     */
    private String relayQoderSse(HttpURLConnection conn, OutputStream out, boolean wantStream)
            throws IOException {
        // 先剥壳再决定怎么回：上游永远给 SSE，但客户端可能只要一个 JSON。
        // 原先这里**无视 wantStream 恒定发 SSE**，于是 stream=false 的客户端
        // 拿到一堆 `data:` 行解析失败，表现为「模型无法调用」。
        if (wantStream) {
            writeHeaders(out, 200, "text/event-stream; charset=utf-8", true);
            return relayQoderStream(conn, out);
        }

        // 非流式：把增量聚合成一条 chat.completion。
        //
        // ⚠ 这里**必须走 SseAggregator**，不能只拼 content：Qoder 的模型也会发
        //   tool_calls（它上游本来就是 OpenAI 帧），只拼正文会让「要求调用工具」
        //   的请求变成「成功但没有动作」；usage 也同理（客户端的计费/上下文估算
        //   全靠它）。
        //
        // 两件事要保持原样：剥壳（unwrapQoderEnvelope）与「流里报错要如实回报」。
        StringBuilder sb = new StringBuilder();
        String errMsg = null;
        Sse.Reader reader = new Sse.Reader(conn.getInputStream(), 8192);
        try {
            while (reader.next()) {
                Sse.Event ev = reader.event();
                if (!ev.hasData) continue;
                String data = ev.data.trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                String inner = unwrapQoderEnvelope(data);
                if (inner == null) continue;
                if (inner.startsWith("__ERR__")) {
                    errMsg = inner.substring("__ERR__".length());
                    break;
                }
                // 拼回标准 SSE 交给聚合器处理，避免两套解析逻辑各漂各的
                sb.append("data: ").append(inner).append("\n\n");
            }
        } finally {
            reader.close();
        }

        if (errMsg != null) {
            writeError(out, 502, "upstream_error", errMsg);
            return errMsg;
        }

        SseAggregator.Result agg = SseAggregator.aggregateText(sb.toString());
        if (agg.streamError != null) {
            writeError(out, 502, "upstream_error", agg.streamError);
            return agg.streamError;
        }
        writeRaw(out, 200, "application/json; charset=utf-8",
                SseAggregator.toCompletion(agg, "chatcmpl-qoder", "qoder")
                        .toString().getBytes(StandardCharsets.UTF_8), true);
        return null;
    }

    /**
     * 流式转发：逐**事件**拆壳后拼成标准 OpenAI SSE。
     *
     * <h3>这一版修掉的两个语义问题</h3>
     *
     * <ol>
     *   <li><b>心跳被当成事件转发</b>：Qoder 会发 `: heartbeat` 之类的 SSE 注释。
     *       旧实现把它们拼成一条 `data:` 帧，客户端会去解析一个空帧。</li>
     *   <li><b>上游分块即事件边界</b>：旧实现用 {@code readLine()}，一行到达一次
     *       就转发一次 —— 一帧被拆成两包时客户端会收到半截 JSON。
     *       现在按 {@link Sse} 的**事件**粒度转发（空行才是一个事件结束）。</li>
     * </ol>
     *
     * @return 上游报的错（null = 正常结束）
     */
    private String relayQoderStream(HttpURLConnection conn, OutputStream out) throws IOException {
        boolean sawData = false;
        String err = null;
        Sse.Reader reader = new Sse.Reader(conn.getInputStream(), 8192);
        try {
            while (reader.next()) {
                Sse.Event ev = reader.event();
                if (!ev.hasData) {
                    // 纯心跳 / 注释：原样转发，客户端与日志都能看出「链路还活着」
                    if (!ev.rawLine.isEmpty()) {
                        out.write((": " + ev.rawLine + "\n\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                    continue;
                }
                String data = ev.data.trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;

                String inner = unwrapQoderEnvelope(data);
                if (inner == null) continue;
                if (inner.startsWith("__ERR__")) {
                    err = inner.substring("__ERR__".length());
                    if (err.isEmpty()) err = "Qoder 上游返回错误";
                    // 错误帧**只在这里写一次**。原来 unwrap 内部先写一帧、这里再写一帧，
                    // 客户端会收到两个 error 帧，第二个 message 还是空的。
                    out.write(("data: {\"error\":{\"message\":\""
                            + jsonEscape(truncate(err, 500))
                            + "\",\"type\":\"upstream_error\"}}\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    break;
                }
                sawData = true;
                out.write(("data: " + inner + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } finally {
            reader.close();
        }

        if (err == null) {
            if (sawData) {
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            } else {
                err = "Qoder 上游未返回任何数据";
                out.write(("data: {\"error\":{\"message\":\"" + err
                        + "\",\"type\":\"upstream_error\"}}\n\n").getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
        }
        return err;
    }

    /**
     * 拆掉 Qoder 的 SSE 信封，取出真正的 OpenAI 帧。
     *
     * <p>上游每帧是 `{"headers":…,"body":"<转义 JSON>","statusCodeValue":200}`，
     * 少数帧直接就是 OpenAI chunk。
     *
     * <p>错误**只返回不写流**：调用方（流式 / 非流式）各自决定怎么呈现，
     * 避免两边都写一遍导致重复错误帧。
     *
     * @return 真正的 JSON 文本；应跳过时返回 null；上游报错时返回 `__ERR__<说明>`
     */
    private String unwrapQoderEnvelope(String data) {
        String inner = data;
        try {
            org.json.JSONObject env = new org.json.JSONObject(data);
            String b = env.optString("body", "");
            int status = env.optInt("statusCodeValue", 200);
            if (!b.isEmpty()) {
                inner = b;
                if (status != 200) {
                    String msg = UpstreamError.describeSseError(inner);
                    if (msg == null || msg.isEmpty()) msg = inner;
                    return "__ERR__" + msg;
                }
            }
        } catch (Exception ignore) {
            // 不是信封（少数帧直接是 OpenAI chunk），原样转发
        }
        if ("null".equals(inner) || inner.isEmpty()) return null;
        return inner;
    }
    /**
     * 把 OpenAI chat 请求体翻译成 Qoder 的 {@code agent_chat_generation} 载荷。
     *
     * <p>Qoder 的字段与 OpenAI 不同名也不同构：文本放在 {@code chat_context.text}，
     * 历史放在 {@code messages}，模型键同时出现在 {@code model_config.key} 与
     * {@code chat_context.extra.modelConfig.key}。缺字段会被服务端路由到错误的后端。
     */
    /**
     * 把 OpenAI 请求翻译成 Qoder 载荷，并**自动填充真实规格**。
     *
     * <p>为什么必须填：Qoder 的 `model_config` 里 `max_input_tokens`、
     * 顶层 `parameters.context_length`、`parameters.reasoning_effort` 都是
     * 服务端用来选后端/限流的依据。之前一律写死 `max_input_tokens=200000`、
     * `max_tokens=4096`，对 1M 上下文的模型是**严重低估**（会被当成小模型
     * 路由、也可能触发不必要的截断），对 180K 的模型又是高估（可能被拒）。
     *
     * <p>现在按渠道里已存的规格（来自上游目录或内置实测表）填：
     * <ul>
     *   <li>`max_input_tokens` ← {@link ModelSpec#contextWindow}；</li>
     *   <li>`context_length` ← 同上（客户端没显式指定时）；</li>
     *   <li>`max_tokens` ← 客户端指定值，缺省用 {@link ModelSpec#maxOutput}，
     *       都没有才退 4096；</li>
     *   <li>`reasoning_effort` ← 客户端指定值，缺省用
     *       {@link ModelSpec#defaultEffort}；</li>
     *   <li>`is_reasoning` / `is_vl` ← 规格里的能力声明。</li>
     * </ul>
     *
     * @param spec 该模型的规格；null 时退回安全缺省值
     */
    public static String buildQoderInferBody(String model, String openaiPayload, ModelSpec spec) {
        String text = "";
        java.util.List<org.json.JSONObject> history = new java.util.ArrayList<org.json.JSONObject>();
        boolean reasoning = false;
        int maxTokens = 4096;
        String effort = "";
        try {
            org.json.JSONObject req = new org.json.JSONObject(openaiPayload);
            org.json.JSONArray msgs = req.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 0; i < msgs.length(); i++) {
                    org.json.JSONObject m = msgs.optJSONObject(i);
                    if (m == null) continue;
                    String role = m.optString("role", "user");
                    String content = m.optString("content", "");
                    if ("system".equals(role)) continue;
                    if ("user".equals(role)) text = content;
                    org.json.JSONObject h = new org.json.JSONObject();
                    h.put("role", role);
                    h.put("content", content);
                    history.add(h);
                }
            }
            // ---- 参数：客户端显式指定的优先，否则用规格里的真实值 ----
            String reqEffort = req.optString("reasoning_effort", "").trim();
            if (!reqEffort.isEmpty()) {
                effort = reqEffort;
                reasoning = !"none".equalsIgnoreCase(reqEffort);
            } else if (spec != null && spec.defaultEffort != null && !spec.defaultEffort.isEmpty()) {
                effort = spec.defaultEffort;
                reasoning = !"none".equalsIgnoreCase(effort);
            } else {
                // 没指定也没有默认档位：按「该模型是否推理模型」决定，
                // 而不是凭 effort 字段猜（那是字符串，类型不对）
                reasoning = spec != null && !spec.efforts.isEmpty();
            }

            // max_tokens：客户端给了就用（并夹到模型上限内），否则用规格的输出上限
            int reqMax = req.optInt("max_tokens", 0);
            if (reqMax <= 0) reqMax = req.optInt("max_completion_tokens", 0);
            if (reqMax > 0) {
                maxTokens = reqMax;
            } else if (spec != null && spec.maxOutput > 0) {
                maxTokens = spec.maxOutput;
            } else {
                maxTokens = 4096;
            }
            // 不能超过模型声明的输出上限，否则上游直接 400
            if (spec != null && spec.maxOutput > 0 && maxTokens > spec.maxOutput) {
                maxTokens = spec.maxOutput;
            }
            // 兜底：没有历史时至少带一条 user 消息，否则上游会拒
            if (history.isEmpty()) {
                org.json.JSONObject h = new org.json.JSONObject();
                h.put("role", "user");
                h.put("content", text);
                history.add(h);
            }
        } catch (Exception ignore) {
        }

        // 上下文窗口：优先规格，其次下游客户端的 messages 估算兜底。
        // 0 表示「不知道」——那种情况不要把假数字发给上游，让它自己决定。
        int inputTokens = spec != null ? spec.contextWindow : 0;

        String rid = java.util.UUID.randomUUID().toString();
        org.json.JSONObject p = new org.json.JSONObject();
        try {
            p.put("request_id", rid);
            p.put("request_set_id", rid);
            p.put("chat_record_id", rid);
            p.put("session_id", java.util.UUID.randomUUID().toString());
            p.put("stream", true);
            p.put("chat_task", "FREE_INPUT");
            org.json.JSONObject ctx = new org.json.JSONObject();
            ctx.put("text", text);
            ctx.put("features", new org.json.JSONArray());
            org.json.JSONObject extra = new org.json.JSONObject();
            extra.put("context", new org.json.JSONArray());
            org.json.JSONObject mc = new org.json.JSONObject();
            mc.put("key", model);
            mc.put("is_reasoning", reasoning);
            extra.put("modelConfig", mc);
            extra.put("originalContent", text);
            ctx.put("extra", extra);
            ctx.put("chatPrompt", "");
            ctx.put("imageUrls", (Object) null);
            p.put("chat_context", ctx);
            p.put("is_reply", true);
            p.put("is_retry", false);
            p.put("source", 1);
            p.put("version", "3");
            p.put("agent_id", "agent_common");
            p.put("task_id", "common");
            p.put("session_type", "qodercli");
            p.put("aliyun_user_type", "");
            org.json.JSONObject mcfg = new org.json.JSONObject();
            mcfg.put("key", model);
            // display_name 传真实名：上游按它做展示与部分路由判断，空串会让
            // 日志/后台把它当成「未知模型」。
            mcfg.put("display_name", spec != null && spec.name != null ? spec.name : "");
            mcfg.put("model", "");
            mcfg.put("format", "openai");
            // is_vl / is_reasoning 一律按规格声明，不要凭猜：
            // 写 true 但模型不支持图片，上游会按「多模态」路由到错误后端。
            mcfg.put("is_vl", spec != null && spec.supportsImages);
            mcfg.put("is_reasoning", reasoning);
            mcfg.put("api_key", "");
            mcfg.put("url", "");
            mcfg.put("source", "system");
            mcfg.put("max_input_tokens", inputTokens);
            p.put("model_config", mcfg);
            p.put("custom_model", (Object) null);
            p.put("system", new org.json.JSONArray());
            org.json.JSONArray arr = new org.json.JSONArray();
            for (org.json.JSONObject h : history) arr.put(h);
            p.put("messages", arr);
            p.put("tools", new org.json.JSONArray());
            org.json.JSONObject params = new org.json.JSONObject();
            params.put("max_tokens", maxTokens);
            // 上下文预算也要显式给出：上游会用它做截断与后端选择。
            if (inputTokens > 0) params.put("context_length", inputTokens);
            if (!effort.isEmpty()) {
                // 双写顶层与 parameters —— 与 Qoder 桌面客户端一致
                params.put("reasoning_effort", effort);
                params.put("enable_thinking", reasoning);
                p.put("reasoning_effort", effort);
            }
            p.put("parameters", params);
            org.json.JSONObject biz = new org.json.JSONObject();
            biz.put("type", "agent");
            p.put("business", biz);
        } catch (Exception ignore) {
        }
        return p.toString();
    }

    /** 读尽输入流并当 UTF-8 文本返回（用于错误体；与已有的二进制 readAll 区分）。 */
    private static String readAllText(java.io.InputStream in) {
        if (in == null) return "";
        try {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            return new String(buf.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static String truncate(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    /** 最小 JSON 字符串转义（不依赖 org.json，验证用的 stub 里没有 quote）。 */
    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        // ⚠ 原来这里用 String.format("\\u%04x", c)：控制字符很少见，
                        //   但一旦上游错误体里带 escape 字符，每出现一次就要走一遍
                        //   Formatter（构造 + Locale 查找 + 解析），在拼错误响应的
                        //   路径上是纯浪费。直接查表拼四字符。
                        sb.append("\\u")
                          .append(HEX[(c >> 12) & 0xF])
                          .append(HEX[(c >> 8) & 0xF])
                          .append(HEX[(c >> 4) & 0xF])
                          .append(HEX[c & 0xF]);
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** 十六进制字符表（jsonEscape 用，避免 String.format）。 */
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /**
     * 华为 CodeArts 的转发（华为云 SDK-HMAC-SHA256 签名）。
     *
     * <p>与其它渠道的区别：
     * <ul>
     *   <li>没有 `Authorization: Bearer`，改成算签名的 Authorization；</li>
     *   <li>签名绑定了 **body 的 SHA256** 和**时间戳**，所以必须先把
     *      payload 完整读出来再签（不能边读边发）；</li>
     *   <li>端点固定为 `snap-access…/api/v2/chat/completions`。</li>
     * </ul>
     *
     * <p>⚠ 临时凭据约 2 小时有效：过期时这里会返回华为的
     * `APIG.0301 Unauthorized`，界面提示重新登录（续期在
     * {@link #ensureFreshToken} 里先试过）。
     */
    private void proxyChatCodeArts(Channel channel, String payload, boolean wantStream,
                                   OutputStream out) throws IOException {
        boolean streamStarted = false;
        String base = chatBase(channel);
        if (base.isEmpty()) {
            channel.lastError = "CodeArts 渠道未配置 Base URL";
            log("[proxy:" + channel.id + "] CodeArts 渠道未配置 Base URL");
            writeError(out, 502, "config_error", "渠道 " + channel.id + " 未配置 Base URL（应为 " + CodeArtsLogin.API_BASE + "）");
            return;
        }
        String url = base + "/chat/completions";
        String model = extractModel(payload);

        // CodeArts 的业务头必须在**签名之前**准备好（签名会把所有 header 计入
        // SignedHeaders），并且要真的发出去。这套头来自参考实现实测：
        //   x-auth-token    = STS security_token
        //                     —— 光有签名不带它会被 APIG 拒（APIG.0301 decrypt token fail）
        //   app-id          = CodeAgent3.0
        //   X-Language      = zh-cn
        //   is_confidential = false
        //   x-snap-traceid  = 每次随机
        //   maas_type       = benefit（仅免费额度模型；不带就用不上免费额度）
        java.util.Map<String, String> extra = new java.util.LinkedHashMap<>();
        extra.put("x-auth-token", channel.securityToken == null ? "" : channel.securityToken);
        extra.put("X-Language", "zh-cn");
        extra.put("app-id", "CodeAgent3.0");
        extra.put("is_confidential", "false");
        extra.put("x-snap-traceid", randomTraceId());
        if (LoginProviders.isCodeArtsBenefitModel(model)) {
            extra.put("maas_type", "benefit");
        }

        HuaweiSign.Signed signed = HuaweiSign.sign(
                channel.accessKeyId, channel.secretAccessKey, channel.securityToken,
                "POST", url, payload, extra);
        if (!signed.ok()) {
            channel.lastError = signed.error;
            writeError(out, 502, "credential_error", signed.error);
            return;
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(UPSTREAM_READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept",
                    wantStream ? "text/event-stream" : "application/json");
            // 官方 UA：不设的话发出去的是 Java 默认 UA，属于「非官方客户端」特征
            LoginProviders.Spec caSpec = LoginProviders.specOf(LoginProviders.CODEARTS);
            if (caSpec != null) conn.setRequestProperty("User-Agent", caSpec.userAgent);
            for (java.util.Map.Entry<String, String> e : signed.headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            // Chat-Id / Session-Id 在签名**之后**追加（不参与签名）。
            //
            // ⚠ 这里原来**每个请求都随机生成** —— 与注释里说的恰好相反：
            //   每个请求各算一个会话，同时开 3 个客户端就撞上「每账号 3 个
            //   并发会话」的上限，看起来像随机 429。现在按渠道持久化一个会话
            //   标识，每 2 小时（与临时凭据同寿命）轮换一次。
            String chatId = channel.sessionId;
            long nowMs = System.currentTimeMillis();
            if (chatId.isEmpty() || channel.sessionAt <= 0
                    || nowMs - channel.sessionAt > Channel.SESSION_ROTATE_MS) {
                chatId = randomTraceId();
                channel.sessionId = chatId;
                channel.sessionAt = nowMs;
                persistChannel(channel);
            }
            conn.setRequestProperty("Chat-Id", chatId);
            conn.setRequestProperty("Session-Id", chatId);

            byte[] body = payload.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            os.write(body);
            os.flush();
            os.close();

            int status = conn.getResponseCode();
            String retryAfter = conn.getHeaderField("Retry-After");
            String contentType = conn.getContentType();
            if (contentType == null) {
                contentType = wantStream ? "text/event-stream; charset=utf-8" : "application/json; charset=utf-8";
            }
            if (status < 200 || status >= 300) {
                InputStream es = conn.getErrorStream();
                byte[] err = es == null ? new byte[0] : readAll(es);
                String msg = new String(err, StandardCharsets.UTF_8);
                if (msg.isEmpty()) msg = "上游返回 HTTP " + status;
                channel.lastError = msg.contains("APIG.0301")
                        ? "CodeArts 凭据已过期，请重新登录"
                        : "HTTP " + status + "：" + msg;
                log("[proxy:" + channel.id + "] 上游失败 HTTP " + status);
                markUpstream(channel, status, msg, retryAfter);
                writeRaw(out, status, contentType, err, true);
                return;
            }

            channel.lastError = "";
            markSuccess(channel);
            writeHeaders(out, status, contentType, true);
            streamStarted = true;
            InputStream is = conn.getInputStream();
            // 与 WorkBuddy 中继同一条实现：字节直传 + 不切断多字节字符。
            relayUpstreamBytes(is, out);
            is.close();
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] 转发失败：" + e.getMessage());
            // 流已经开始了就别再写响应头：客户端会收到「一个正常流 + 一个畸形响应」，
            // 表现成解析错误，比直接断流更难查。
            if (!streamStarted) {
                writeError(out, 502, "network_error", "无法连接上游 " + channel.baseUrl + "：" + e.getMessage());
            } else {
                log("[proxy:" + channel.id + "] 响应已开始，无法再回错误（客户端会看到流中断）");
                writeStreamAbort(out, true, "上游连接中断：" + e.getMessage());
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 从请求体里取 `model` 字段（拿不到就返回空串）。
     */
    static String extractModel(String payload) {
        if (payload == null || payload.isEmpty()) return "";
        try {
            org.json.JSONObject body = new org.json.JSONObject(payload);
            return body.optString("model", "");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 随机 trace / chat id（32 位 hex）。
     *
     * <p>⚠ 复用同一个 SecureRandom 实例：构造 SecureRandom 相对昂贵
     * （要初始化种子源），而本方法在「每条 WorkBuddy 请求（会话三元组）」
     * 「每次 CodeArts 请求（traceid）」「每次连接（日志关联）」上都会调用。
     * {@code SecureRandom} 本身是线程安全的，共享没有副作用。
     */
    static String randomTraceId() {
        return randomHex(16);
    }

    /** 共享的安全随机源（SecureRandom 线程安全）。 */
    private static final java.security.SecureRandom RNG = new java.security.SecureRandom();

    /**
     * 生成 n 字节的随机 hex 串（2n 个字符）。
     *
     * <p>比 {@code UUID.randomUUID().toString().replace("-","")} 少两次字符串
     * 分配与一次正则替换，且在需要非 16 字节长度的场合也能用。
     */
    static String randomHex(int bytes) {
        byte[] b = new byte[Math.max(1, bytes)];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    /** 把续期后的渠道写回配置（失败不影响本次请求）。 */
    private void persistChannel(Channel channel) {
        try {
            config.upsertChannel(channel);
        } catch (RuntimeException ignored) {
            // 存储失败只影响下次启动，本次请求仍然可用
        }
    }

    /**
     * 登录型渠道的 token 保鲜：过期（或临近过期）时用 refresh_token 续期。
     *
     * 为什么在这里做而不是定时任务：手机上后台任务会被系统压制，
     * 而「用户真的要发请求」是唯一可靠的触发点。续期成功后把新凭据写回
     * 配置（否则下次启动又用旧的），失败则保持原样让请求如实报错。
     */
    private Channel ensureFreshToken(Channel channel) {
        if (!Channel.KIND_LOGIN.equals(channel.kind)) return channel;

        // 华为 CodeArts：临时凭据约 2 小时，用 refresh_token + DPoP 私钥续期。
        // 这条路必须在「accessToken 判空」之前处理 —— CodeArts 没有 accessToken。
        if (LoginProviders.CODEARTS.equals(channel.loginType)) {
            return ensureFreshCodeArts(channel);
        }

        if (channel.accessToken.isEmpty() || channel.refreshToken.isEmpty()) return channel;
        if (!channel.isExpired()) return channel;

        LoginProviders.Spec spec = LoginProviders.specOf(channel.loginType);
        if (spec == null) return channel;

        try {
            Channel renewed;
            if (spec.supportsDeviceFlow) {
                renewed = LoginProviders.refresh(channel);
            } else if (ChannelLogin.supportsDirectLogin(channel.loginType)) {
                // Qoder / Raccoon 有各自的续期端点；ZCode 没有公开续期，返回 null
                renewed = ChannelLogin.refresh(channel);
            } else {
                renewed = null;
            }
            if (renewed == null) {
                log("[login:" + channel.id + "] token 续期失败，请重新登录");
                return channel;
            }
            persistChannel(renewed);
            log("[login:" + channel.id + "] token 已自动续期");
            // 续期成功也是一次成功的上游交互：让连续风控计数衰减
            guard.onSuccess(channel);
            return renewed;
        } catch (IOException e) {
            // 反封号：续期请求本身也可能撞上风控/限流（响应体里带 3012/429 等），
            // 不回报的话客户端重试 → 再续期 → 再撞，风控越滚越重。
            guard.markFailure(channel, String.valueOf(e.getMessage()));
            log("[login:" + channel.id + "] token 续期出错：" + e.getMessage());
            return channel;
        }
    }

    /**
     * CodeArts 的凭据保鲜。
     *
     * <p>华为云临时凭据（AK/SK/security_token）只有约 2 小时，一旦过期
     * 所有签名请求都报 `APIG.0301 Unauthorized`。续期要三样东西：
     * `refreshToken`、`codeVerifier`、`dpopJwk` —— 都是登录时存下的。
     * 缺任何一样就只能让用户重新登录（如实记日志）。
     */
    private Channel ensureFreshCodeArts(Channel channel) {
        if (!channel.isExpired()) return channel;
        if (channel.refreshToken.isEmpty()) {
            log("[login:" + channel.id + "] 临时凭据已过期，且没有 refresh_token，请重新登录");
            return channel;
        }
        CodeArtsLogin.DpopKey key = CodeArtsLogin.jwkFromStore(channel.dpopJwk);
        if (key == null) {
            log("[login:" + channel.id + "] 临时凭据已过期，DPoP 私钥丢失，请重新登录");
            return channel;
        }
        try {
            org.json.JSONObject token = CodeArtsLogin.refresh(
                    channel.refreshToken, channel.codeVerifier, key, 20_000);
            Channel renewed = Channel.fromJson(channel.toJson());
            if (!CodeArtsLogin.applyCredentials(renewed, token)) {
                log("[login:" + channel.id + "] 续期响应缺少凭据");
                return channel;
            }
            persistChannel(renewed);
            log("[login:" + channel.id + "] CodeArts 临时凭据已自动续期");
            guard.onSuccess(channel);
            return renewed;
        } catch (Exception e) {
            // 反封号：续期撞到的限流/风控也要回报（消息里带 HTTP 状态或响应体片段）
            guard.markFailure(channel, String.valueOf(e.getMessage()));
            log("[login:" + channel.id + "] CodeArts 续期失败：" + e.getMessage());
            return channel;
        }
    }
    // -----------------------------------------------------------------------
    // 状态页
    // -----------------------------------------------------------------------

    /**
     * `/` 状态页（同机浏览器可看）。
     *
     * <p>它和 App 是同一套视觉：深色底、卡片、胶囊、等宽值。为什么值得对齐：
     * 用户会在电脑浏览器上打开它排查问题，如果这里像「另一个产品」，
     * 会怀疑自己是不是连错了网关。
     *
     * <p>不引 JS：状态页只需要「看一眼」，任何脚本都增加被拦截/加载慢的风险。
     */
    private void handleStatus(OutputStream out) throws IOException {
        String green = "#3fb950";
        String yellow = "#e3a008";
        String cyan = "#2dd4bf";
        String muted = "#8c9aa8";
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
          .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
          .append("<title>统一 API 网关</title><style>")
          .append(":root{color-scheme:dark}")
          .append("body{margin:0;padding:20px;font:14px/1.65 -apple-system,system-ui,'Segoe UI',sans-serif;")
          .append("background:#0a0e13;color:#e8eef5}")
          .append(".wrap{max-width:760px;margin:0 auto}")
          .append("header{display:flex;align-items:center;gap:10px;margin-bottom:18px}")
          .append(".mark{width:30px;height:30px;border-radius:9px;display:grid;place-items:center;")
          .append("background:rgba(91,157,255,.12);border:1px solid rgba(91,157,255,.4);color:#5b9dff;font-weight:700}")
          .append("h1{font-size:17px;margin:0;font-weight:600}")
          .append(".pill{margin-left:auto;font-size:11px;padding:3px 9px;border-radius:99px;")
          .append("border:1px solid rgba(63,185,80,.5);background:rgba(63,185,80,.12);color:").append(green).append("}")
          .append(".card{background:#131920;border:1px solid #262f3a;border-radius:14px;padding:14px;margin-bottom:12px}")
          .append(".card h2{font-size:12px;font-weight:600;letter-spacing:.06em;color:").append(muted).append(";margin:0 0 10px}")
          .append(".row{display:flex;align-items:center;gap:12px;padding:7px 0;border-bottom:1px solid #1d252e}")
          .append(".row:last-child{border-bottom:0}")
          .append(".k{color:").append(muted).append(";font-size:11px;min-width:86px}")
          .append("code{font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:12.5px;")
          .append("background:#1a222b;border:1px solid #262f3a;border-radius:6px;padding:3px 7px;")
          .append("user-select:all;-webkit-user-select:all;word-break:break-all}")
          .append("table{border-collapse:collapse;width:100%}")
          .append("th{text-align:left;font-size:11px;font-weight:600;color:").append(muted).append(";")
          .append("padding:0 8px 8px 0;letter-spacing:.04em}")
          .append("td{padding:8px 8px 8px 0;border-top:1px solid #1d252e;font-size:13px;vertical-align:top}")
          .append(".muted{color:").append(muted).append(";font-size:12px}")
          .append(".warn{color:").append(yellow).append("}")
          .append(".ok{color:").append(green).append("}")
          .append(".cool{color:").append(yellow).append("}")
          .append(".guard{color:").append(cyan).append(";font-size:12px}")
          .append(".foot{color:#5f6c7a;font-size:11px;margin-top:16px}")
          .append("</style></head><body><div class=\"wrap\">")
          .append("<header><div class=\"mark\">M</div><h1>统一 API 网关</h1>")
          .append("<span class=\"pill\">运行中 · 端口 ").append(config.port()).append("</span></header>");

        sb.append("<div class=\"card\"><h2>接入信息</h2>")
          .append("<div class=\"row\"><span class=\"k\">Base URL</span><code>http://127.0.0.1:")
          .append(config.port()).append("/v1</code></div>")
          .append("<div class=\"row\"><span class=\"k\">API Key</span><code>")
          .append(escape(config.apiKey())).append("</code></div>")
          .append("<div class=\"muted\" style=\"margin-top:8px\">供应商类型选「OpenAI 兼容」，")
          .append("填上面两行即可。局域网设备的地址请以 App 首页显示为准。</div></div>");

        RiskGuard.Config guardCfg = guard.config();
        // 只读一次渠道清单：原来这里调了两次 channels()，每次都要走一遍
        // 存储快照 + 每渠道 guard.status()（后者在锁内做 rollDay 与多次字段拷贝）。
        List<Channel> channels = config.channels();
        int cooling = 0;
        int requests = 0;
        for (Channel c : channels) {
            RiskGuard.Status st = guard.status(c);
            requests += st.requestsToday;
            if (st.cooling || st.paused) cooling += 1;
        }
        sb.append("<div class=\"card\"><h2>反封号</h2><div class=\"row\">")
          .append("<span class=\"k\">档位</span><span class=\"guard\">")
          .append(escape(guardModeLabel(guardCfg.mode))).append("</span></div>")
          .append("<div class=\"row\"><span class=\"k\">今日请求</span><span>").append(requests)
          .append(" 次</span><span class=\"k\" style=\"min-width:60px;margin-left:24px\">冷却中</span><span>")
          .append(cooling).append(" 个</span></div>")
          .append("<div class=\"muted\" style=\"margin-top:8px\">同一渠道按间隔排队，触发风控 / 限流后")
          .append("自动冷却；冷却期间请求直接返回 429，不向上游发出。</div></div>");

        sb.append("<div class=\"card\"><h2>渠道</h2><table>")
          .append("<tr><th>前缀</th><th>渠道</th><th>模型</th><th>状态</th></tr>");
        for (Channel c : channels) {
            RiskGuard.Status st = guard.status(c);
            String state;
            if (!c.enabled) {
                state = "<span class=\"muted\">已停用</span>";
            } else if (st.paused) {
                state = "<span class=\"cool\">已暂停 · " + escape(RiskGuard.humanWait(st.remainingMs())) + "</span>";
            } else if (st.cooling) {
                state = "<span class=\"cool\">冷却 · " + escape(RiskGuard.humanWait(st.remainingMs())) + "</span>";
            } else if (!c.lastError.isEmpty()) {
                state = "<span class=\"warn\">" + escape(c.lastError) + "</span>";
            } else {
                state = "<span class=\"ok\">可用</span>";
            }
            sb.append("<tr><td><code>").append(escape(c.id)).append(":</code></td><td>")
              .append(escape(c.name)).append("</td><td>").append(c.effectiveModels().size())
              .append("</td><td>").append(state).append("</td></tr>");
        }
        sb.append("</table></div>");
        sb.append("<div class=\"foot\">数据只在本机流转 · 统一 API 网关</div>");
        sb.append("</div></body></html>");
        writeRaw(out, 200, "text/html; charset=utf-8",
                sb.toString().getBytes(StandardCharsets.UTF_8), true);
    }

    /** 状态页上的档位文案（纯函数，便于和 App 保持同一套叫法）。 */
    static String guardModeLabel(String mode) {
        if (RiskGuard.MODE_OFF.equals(mode)) return "已关闭";
        if (RiskGuard.MODE_CONSERVATIVE.equals(mode)) return "保守";
        if (RiskGuard.LEVEL_RELAXED.equals(mode)) return "宽松";
        return "均衡";
    }

    // -----------------------------------------------------------------------
    // HTTP 小工具
    // -----------------------------------------------------------------------

    private void writeError(OutputStream out, int status, String code, String message) throws IOException {
        writeErrorWithRetry(out, status, code, message, null);
    }

    /** 带 `Retry-After` 的错误（风控 / 限流必须让客户端知道该等多久）。 */
    private void writeErrorWithRetry(OutputStream out, int status, String code, String message,
                                     String retryAfter) throws IOException {
        JSONObject err = new JSONObject();
        try {
            JSONObject inner = new JSONObject();
            inner.put("message", message);
            inner.put("type", code);
            inner.put("code", code);
            err.put("error", inner);
        } catch (Exception ignored) {
        }
        String extra = "";
        long waitMs = RiskGuard.parseRetryAfter(retryAfter);
        if (waitMs > 0) extra = "Retry-After: " + ((waitMs + 999) / 1000) + "\r\n";
        writeRaw(out, status, "application/json; charset=utf-8",
                err.toString().getBytes(StandardCharsets.UTF_8), true, extra);
    }


    private void writeRaw(OutputStream out, int status, String contentType, byte[] body, boolean cors)
            throws IOException {
        writeRaw(out, status, contentType, body, cors, "");
    }

    /** 带附加响应头的版本（如 429 的 `Retry-After`）；extra 需自带结尾 CRLF。 */
    private void writeRaw(OutputStream out, int status, String contentType, byte[] body, boolean cors,
                          String extra) throws IOException {
        // 带上 Content-Length：不给长度会让客户端读到连接关闭为止，而我们对
        // 流式响应用的是「写满就断」。非流式响应明确标长度能让客户端立刻完成
        // 请求、少等一次 FIN —— 对状态页这种几十 KB 的 HTML 也能省一次往返。
        writeHeaders(out, status, contentType, body.length, cors, extra);
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private void writeHeaders(OutputStream out, int status, String contentType, boolean cors) throws IOException {
        writeHeaders(out, status, contentType, -1, cors, "");
    }

    /** @param contentLength 字节数；负数表示「不声明」（流式，读到连接关闭为止） */
    private void writeHeaders(OutputStream out, int status, String contentType, long contentLength,
                              boolean cors, String extra) throws IOException {
        StringBuilder h = new StringBuilder(256);
        h.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        h.append("Content-Type: ").append(contentType).append("\r\n");
        if (contentLength >= 0) h.append("Content-Length: ").append(contentLength).append("\r\n");
        if (cors) {
            h.append("Access-Control-Allow-Origin: *\r\n");
            h.append("Access-Control-Allow-Headers: authorization,content-type,x-api-key\r\n");
            h.append("Access-Control-Allow-Methods: GET,POST,OPTIONS\r\n");
            // 让浏览器端能读到限流等待时间（否则 JS 拿不到这个头）
            h.append("Access-Control-Expose-Headers: Retry-After\r\n");
        }
        if (extra != null && !extra.isEmpty()) h.append(extra);
        h.append("Cache-Control: no-cache, no-transform\r\n");
        h.append("X-Content-Type-Options: nosniff\r\n");
        h.append("Connection: close\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    /** HTTP 原因短语（客户端/日志会直接显示它，缺项时给个通用的而不是错的）。 */
    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 201: return "Created";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 402: return "Payment Required";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 409: return "Conflict";
            case 413: return "Payload Too Large";
            case 415: return "Unsupported Media Type";
            case 422: return "Unprocessable Entity";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default:
                return status < 400 ? "OK" : (status < 500 ? "Client Error" : "Server Error");
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void log(String line) {
        if (listener != null) listener.onLog(line);
    }

    // -----------------------------------------------------------------------
    // 反封号：结果回填
    // -----------------------------------------------------------------------

    /**
     * 把一次上游结果告诉风控引擎，并把产生的事件写进日志。
     *
     * <p>为什么所有渠道都要经过它：风控识别不能只做在「看得懂的那条链路」上。
     * 只要有一条路径漏了，客户端在那条路径上的重试循环就完全不受保护。
     *
     * @param retryAfter 上游 `Retry-After` 头（可为 null）
     */
    private RiskGuard.Event markUpstream(Channel channel, int status, String body, String retryAfter) {
        if (channel == null) return null;
        RiskGuard.Event ev = guard.onUpstream(channel, status, body, retryAfter);
        if (ev != null && !ev.text.isEmpty()) log("[guard:" + channel.id + "] " + ev.text);
        return ev;
    }

    /**
     * 本次冷却还剩多少秒（作为 `Retry-After`）。
     *
     * <p>上游的 3012 通常**不带** `Retry-After`，但客户端需要一个明确的等待时间，
     * 否则它会按自己的退避策略（常常是几百毫秒）继续重试。这里用我们自己的
     * 冷却倒计时回答，客户端会真的等。
     */
    private String guardRetryAfter(Channel channel) {
        long ms = guard.status(channel).remainingMs();
        return ms > 0 ? String.valueOf((ms + 999) / 1000) : null;
    }

    /** 成功的请求：让连续风控计数缓慢衰减。 */
    private void markSuccess(Channel channel) {
        if (channel == null) return;
        guard.onSuccess(channel);
    }

    /**
     * 这次失败是否需要「回 429 让客户端退避」。
     *
     * <p>风控（3012 / unusual activity）与限流（429）必须回 429：回 502 会被
     * 客户端当成「服务端故障」立刻重试，正好把刚冷却下来的账号又撞一次。
     * 其余错误回 502 即可。
     *
     * <p>抽成一行判断是因为同样的三行条件原本写了两遍。
     */
    private static boolean needsBackoff(RiskGuard.Event e) {
        return e != null
                && (e.kind == RiskGuard.KIND_RISK || e.kind == RiskGuard.KIND_RATE_LIMIT);
    }

    /**
     * 把一条真实流量的结果回写成模型规格（只有 Qoder 家族会生效）。
     *
     * <p>为什么值得接上：Qoder 没有模型目录端点，规格来自「内置表 + 逐个探测」，
     * 而探测只在「刷新模型」时发生 —— 两次刷新之间上游繁忙 / 下线状态变了，
     * 界面并不知道，表现为「模型状态不实时」。而网关转发的每条真实请求本身
     * 就是一次探测：成功 = 可用，错误体里的 `invalid_model_error` /
     * `RESOURCE_LIMIT` / `provider_error` 就是答案。
     *
     * <p>只在真的发生变化时落盘（`noteTrafficResult` 返回 true），
     * 避免每条请求都写一次 SharedPreferences。
     */
    private void noteTraffic(Channel channel, String model, String body, boolean success) {
        if (channel == null || model == null || model.isEmpty()) return;
        try {
            if (ModelCatalog.noteTrafficResult(channel, model, body, success)) {
                persistChannel(channel);
            }
        } catch (RuntimeException ignored) {
            // 规格回写失败不该影响这次转发
        }
    }

    /**
     * 被风控闸门拒绝时的响应。
     *
     * <p>必须回 **429 + Retry-After**，而不是 500 或直接断开：
     * OpenAI 兼容客户端普遍认这个语义，会自动延迟重试；回 500 会触发
     * 「立刻重试」逻辑，正好把本该避免的请求又送上来。
     */
    private void writeGuardError(OutputStream out, RiskGuard.Decision d) throws IOException {
        JSONObject err = new JSONObject();
        try {
            JSONObject inner = new JSONObject();
            inner.put("message", d.message);
            inner.put("type", "rate_limit_error");
            inner.put("code", "risk_guard");
            err.put("error", inner);
        } catch (Exception ignored) {
        }
        long sec = Math.max(1, (d.retryAfterMs + 999) / 1000);
        writeRaw(out, 429, "application/json; charset=utf-8",
                err.toString().getBytes(StandardCharsets.UTF_8), true,
                "Retry-After: " + sec + "\r\n");
    }

    /** WorkBuddy 两个区域（国际版 / 国内版）：共用同一套 chat 网关约定。 */
    private static boolean isWorkbuddyFamily(String loginType) {
        return LoginProviders.WB_INTL.equals(loginType) || LoginProviders.WB_CN.equals(loginType);
    }

    /**
     * 发往上游之前的**一次成型**：解析一次请求体，就地把所有整形改完，
     * 最多序列化一次，直接给出要写进 socket 的 UTF-8 字节。
     *
     * <h3>为什么要有它</h3>
     *
     * <p>整形本来就是四件事：补模型参数、强制流式、中性化提示词指纹、补首条 system。
     * 旧写法把它们做成四个「字符串进、字符串出」的纯函数并串联起来，于是
     * WorkBuddy 渠道（四个开关全开）每条请求要做：
     *
     * <pre>
     *   4 × new JSONObject(payload)   全量解析（messages 里常挂着整段上下文）
     *   4 × json.toString()           全量序列化
     *   + getBytes(UTF_8)             最后一次编码
     * </pre>
     *
     * <p>这是首字节延迟里最实的一块开销，而且完全不影响语义：那四个函数
     * 都只读字段、只改自己关心的键，没有任何一步依赖「字符串形式」。
     *
     * <p>语义与原串联实现**逐条对齐**（顺序也一样：先补参数、再强制流式、
     * 再中性化、最后补 system），四个纯函数仍然保留给离线验证直接调用。
     *
     * <h3>失败时的行为</h3>
     *
     * <p>解析不了就原样把字节发出去 —— 与旧实现一致（四个函数在解析失败时
     * 都是「原样返回入参」）。宁可让上游去报错，也不要在这里把请求吞掉。
     *
     * @param payload 客户端原始请求体
     * @param channel 目标渠道（规格表用于补参数）
     * @param cap     渠道能力（可为 null：代理型渠道没有 Spec）
     * @return 要写入上游的 UTF-8 字节
     */
    public static byte[] shapeUpstreamPayload(String payload, Channel channel, LoginProviders.Spec cap) {
        if (payload == null) return new byte[0];
        org.json.JSONObject req;
        try {
            req = new org.json.JSONObject(payload);
        } catch (Exception e) {
            // 不是 JSON：原样发（后续上游会给出更准确的报错）
            return payload.getBytes(StandardCharsets.UTF_8);
        }
        // 从已经解析好的对象里取 model，不再为了拿一个字段把整段请求体再解析一次
        String model = req.optString("model", "");
        boolean changed = false;
        // ① 模型参数（上下文 / 输出上限 / 推理档位）
        changed |= applyModelParams(req, channel, model);
        if (cap != null) {
            // ② WorkBuddy 只吃流式
            if (cap.streamOnly) changed |= applyForceStream(req);
            // ③ 提示词指纹风控
            if (cap.promptFingerprintGuard) changed |= applyNeutralizePrompt(req);
            // ④ 首条必须是 system
            if (cap.requiresSystemFirst) changed |= applyEnsureSystemFirst(req);
        }
        if (!changed) {
            // 与旧实现一样：什么都没改就把原字节发出去（省一次序列化，
            // 也让日志里看到的请求体与客户端发的逐字节一致）
            return payload.getBytes(StandardCharsets.UTF_8);
        }
        return req.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 把 SSE 增量聚合成一条非流式 `chat.completion`。
     *
     * <p>给「只能流式」的上游（WorkBuddy）用：客户端要 `stream:false` 时，
     * 我们仍然按流式请求，然后在这里把 `choices[].delta` 逐帧拼起来，
     * 输出成标准的一条 JSON。
     *
     * <p>实现已迁到 {@link SseAggregator}（要支持 tool_calls / usage /
     * 多候选，纯字符串拼装已经不够用了）。这里保留方法名与签名，
     * 因为离线验证直接调用它，而验证本身不该为了重构而改断言。
     *
     * @see SseAggregator
     */
    public static String aggregateSse(byte[] head, InputStream rest) throws IOException {
        SseAggregator.Result r = SseAggregator.aggregateBytes(head, rest);
        if (r.streamError != null) {
            // 与真机行为一致：错误帧要变成错误响应，而不是「200 + 空正文」
            return "{\"error\":{\"message\":\"" + jsonEscape(truncate(r.streamError, 500))
                    + "\",\"type\":\"upstream_error\"}}";
        }
        return SseAggregator.toCompletion(r, "chatcmpl-gateway", "unknown").toString();
    }

    /**
     * 给发往上游的 OpenAI 请求**自动补齐模型参数**。
     *
     * <p>为什么需要：客户端往往只给 `messages`，`max_tokens` 缺省、推理档位不传。
     * 而多数上游会用这些字段决定「按哪个档位计费 / 是否截断 / 路由到哪个后端」。
     * 缺省时不同上游行为不一致（有的给很小的默认值，直接导致回答被截断），
     * 表现成「模型答到一半停了」，很难排查。
     *
     * <p>补齐规则（**客户端显式指定的永远优先**，这里只补空缺）：
     * <ul>
     *   <li>`max_tokens` 缺失 → 用模型声明的输出上限；超过上限则夹到上限；</li>
     *   <li>`reasoning_effort` 缺失 → 用模型的默认档位（没有就留空，不瞎填）；</li>
     *   <li>`top_p` / `temperature` 等**不动** —— 那些没有「规格」可言，
     *       替用户设默认值会改变输出风格。</li>
     * </ul>
     *
     * @return 补齐后的请求体；解析失败时原样返回
     */
    public static String fillModelParams(String payload, Channel channel, String model) {
        if (payload == null || payload.isEmpty()) return payload;
        if (specFor(channel, model) == null) return payload;
        try {
            org.json.JSONObject req = new org.json.JSONObject(payload);
            return applyModelParams(req, channel, model) ? req.toString() : payload;
        } catch (Exception e) {
            return payload;
        }
    }

    /**
     * 找模型规格：先按内部 id 精确查，再按「真实名（忽略大小写）」扫一遍。
     *
     * <p>⚠ 不能只靠 {@code resolveModelId}：它只在 {@code allModels()}（可用清单）里找，
     * 而规格表里可能有还没进清单的模型（刚刷新、或按真实名传入）。
     *
     * @return 找不到返回 null
     */
    private static ModelSpec specFor(Channel channel, String model) {
        if (channel == null) return null;
        ModelSpec spec = channel.modelSpecs.get(model);
        if (spec != null) return spec;
        if (model == null || model.isEmpty()) return null;
        for (java.util.Map.Entry<String, ModelSpec> e : channel.modelSpecs.entrySet()) {
            if (e.getKey().equals(model)) return e.getValue();
            ModelSpec v = e.getValue();
            if (v != null && v.name != null && v.name.equalsIgnoreCase(model)) return v;
        }
        return null;
    }

    /**
     * 就地补齐模型参数（{@code fillModelParams} 的解析器内版本）。
     *
     * @return 是否真的改动了请求体
     */
    private static boolean applyModelParams(org.json.JSONObject req, Channel channel, String model) {
        if (req == null) return false;
        ModelSpec spec = specFor(channel, model);
        if (spec == null || spec.isEmpty()) return false;
        boolean changed = false;
        try {
            int cur = req.optInt("max_tokens", 0);
            if (cur <= 0) cur = req.optInt("max_completion_tokens", 0);
            if (cur <= 0 && spec.maxOutput > 0) {
                req.put("max_tokens", spec.maxOutput);
                changed = true;
            } else if (cur > 0 && spec.maxOutput > 0 && cur > spec.maxOutput) {
                // 超过模型上限：上游会直接 400，提前夹住
                req.put("max_tokens", spec.maxOutput);
                changed = true;
            }

            String eff = req.optString("reasoning_effort", "").trim();
            if (eff.isEmpty() && spec.defaultEffort != null && !spec.defaultEffort.isEmpty()) {
                req.put("reasoning_effort", spec.defaultEffort);
                changed = true;
            }
        } catch (Exception ignored) {
            // 字段类型异常：按「没改」处理，交给上游报错
        }
        return changed;
    }

    /**
     * 把请求体的 `stream` 强制改成 `true`。
     *
     * <p>WorkBuddy 的 chat 网关**只支持流式**：请求 `stream:false` 时上游回
     * {@code 11101 Non-stream chat request is currently not supported}。
     * 但 OpenAI 协议的客户端会把 `stream` 设成 false —— 我们照发就必然失败。
     *
     * <p>所以对这类上游一律按流式发，非流式的那条聚合在本地做
     * （见 {@link #aggregateSse}）。对调用方完全透明。
     *
     * @return stream=true 的请求体；解析失败时原样返回
     */
    public static String forceStream(String payload) {
        try {
            org.json.JSONObject req = new org.json.JSONObject(payload);
            applyForceStream(req);
            return req.toString();
        } catch (Exception e) {
            return payload;
        }
    }

    /**
     * 就地强制流式（{@link #forceStream} 的解析器内版本）。
     *
     * @return 是否真的改动了请求体
     */
    private static boolean applyForceStream(org.json.JSONObject req) {
        if (req == null) return false;
        // 已经是 true 就不用改：让「没有变化」这条路径保持原样返回，
        // 少一次全量序列化（客户端本来就要求流式时很常见）。
        if (req.optBoolean("stream", false)) return false;
        try {
            req.put("stream", true);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 中性化 system 提示词开头，避开 WorkBuddy 的**提示词指纹**拦截。
     *
     * <p>实测（2026-11-10，国际版）：三种 `11128` 其实是三道不同的门，
     * 上游返回的文案却完全一样（都写「可能不是官方客户端发出的」）：
     * <ol>
     *   <li>缺 `X-Domain` → `request illegal`；</li>
     *   <li>首条不是 system → `first message is not system prompt`；</li>
     *   <li><b>system 开头命中第三方客户端特征</b>
     *       → `Illegal API invocation from an unapproved channel`。</li>
     * </ol>
     *
     * <p>第 3 道是最难查的：它看的是**提示词内容**。实测能复现的最小样本：
     * <pre>
     *   "You are Claude Code, Anthropic's official CLI for Claude."  → 被拦
     *   "You are a helpful assistant."                               → 通过
     *   "You are an AI programming assistant."                       → 通过
     * </pre>
     * 所以这里把命中特征的 system **前缀**替换成中性开场，其余内容原样保留
     * （指令本身对模型仍然有效，只是不再带「我是别家 CLI」的指纹）。
     *
     * @return 中性化后的请求体；没有命中特征时原样返回
     */
    /**
     * 把上游「共用错误码」翻译成**能动手**的说明。
     *
     * <p>为什么需要：WorkBuddy 的三道门共用 `11128`，而文案几乎一样
     * （都写「可能不是官方客户端发出的」）。用户看到那句话只会去查账号，
     * 而实际原因可能是「没带 X-Domain」「首条不是 system」「提示词像别家 CLI」。
     *
     * <p>这里按「上游原文 + 我们自己的请求」判断是哪道门，然后说清楚：
     * 是网关的问题就说网关（并可让用户报障），是客户端的问题就指出具体动作。
     *
     * @return 面向用户的说明；识别不出时返回 null（调用方回原始错误体）
     */
    public static String explainUpstreamRejection(Channel channel, String rawError) {
        if (rawError == null || rawError.isEmpty()) return null;
        String t = rawError;
        boolean wb = isWorkbuddyFamily(channel.loginType);

        if (wb && t.contains("11128")) {
            if (t.contains("first message is not system prompt")) {
                return "上游要求 messages 第一条必须是 system 角色（WorkBuddy 网关规定）。"
                        + "网关已自动补空的 system；若仍报错，说明请求体结构异常，请检查客户端发的 messages。";
            }
            if (t.contains("request illegal")) {
                return "上游判定请求形态非法（缺少渠道校验头）。"
                        + "常见原因是网关未带 X-Domain / 会话三元组；请确认渠道的 domain 已正确填写（当前："
                        + (channel.domain.isEmpty() ? "<空>" : channel.domain) + "）。";
            }
            if (t.contains("unapproved channel")) {
                return "上游的**提示词指纹**风控拦下了这次请求：system 消息开头像第三方 CLI"
                        + "（如 Claude Code / Cursor 等）。网关已尝试中性化；"
                        + "若仍被拦，请把 system 提示词里「你是什么客户端」这类身份声明去掉。";
            }
            return "上游以 11128 拒绝（渠道校验类）。这个码有三种含义：渠道头缺失 / 首条非 system / "
                    + "提示词指纹。原始响应：" + truncate(t, 200);
        }
        if (wb && t.contains("11101")) {
            return "上游不支持非流式请求（WorkBuddy 网关限制）。网关已自动改为流式并在本地聚合；"
                    + "若仍报错，说明请求未被网关处理，请检查渠道配置。";
        }
        if (t.contains("3012") || t.contains("unusual activity")) {
            return "上游风控拦截（账号异常活动）。这与请求格式无关 —— "
                    + "请到对应客户端正常使用一次该账号，或稍后重试；持续出现需要联系上游。";
        }
        return null;
    }

    public static String neutralizePrompt(String payload) {
        try {
            org.json.JSONObject req = new org.json.JSONObject(payload);
            return applyNeutralizePrompt(req) ? req.toString() : payload;
        } catch (Exception e) {
            return payload;
        }
    }

    /**
     * 就地中性化 system 提示词（{@link #neutralizePrompt} 的解析器内版本）。
     *
     * @return 是否真的改动了请求体
     */
    private static boolean applyNeutralizePrompt(org.json.JSONObject req) {
        if (req == null) return false;
        org.json.JSONArray msgs = req.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) return false;
        try {
            // ⚠ 不就地改嵌套对象：不同 org.json 实现对「取出的子对象」是否
            // 与原数组共享引用并不一致（Android 共享，verify 的 stub 不共享），
            // 就地改会让行为依赖实现。这里重建 array，语义确定。
            boolean changed = false;
            org.json.JSONArray out = new org.json.JSONArray();
            for (int i = 0; i < msgs.length(); i += 1) {
                org.json.JSONObject m = msgs.optJSONObject(i);
                if (m == null) {
                    out.put(msgs.opt(i));
                    continue;
                }
                String role = m.optString("role", "");
                if ("system".equals(role)) {
                    String content = m.optString("content", "");
                    String neutral = neutralizeText(content);
                    if (!neutral.equals(content)) {
                        // 只搬这两个字段：OpenAI 的 system 消息本来就只有它们，
                        // 用固定字段重建也避免依赖 `keys()`（不是所有实现都有）。
                        org.json.JSONObject copy = new org.json.JSONObject();
                        copy.put("role", "system");
                        copy.put("content", neutral);
                        if (m.has("name")) copy.put("name", m.optString("name", ""));
                        out.put(copy);
                        changed = true;
                        continue;
                    }
                }
                out.put(m);
            }
            if (!changed) return false;
            req.put("messages", out);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 抹掉 system 提示词里的**第三方客户端身份指纹**。
     *
     * <h3>实测出来的规则边界（2026-11-10）</h3>
     *
     * <p>上游只匹配**一个精确短语**（大小写不敏感、忽略前导空白）：
     * <pre>
     *   You are Claude Code, Anthropic's official CLI for Claude.
     * </pre>
     * 变体实测：
     * <table>
     *   <tr><td>原句</td><td>❌ 被拦</td></tr>
     *   <tr><td>全小写</td><td>❌ 被拦</td></tr>
     *   <tr><td>前面多一句（同行）</td><td>✅ 通过</td></tr>
     *   <tr><td>用换行分隔</td><td>✅ 通过</td></tr>
     *   <tr><td>只写 `You are Claude Code.`</td><td>✅ 通过</td></tr>
     *   <tr><td>只写 `Anthropic's official CLI for Claude.`</td><td>✅ 通过</td></tr>
     *   <tr><td>Cursor / Roo / Cline / Copilot / Gemini CLI 等</td><td>✅ 通过</td></tr>
     * </table>
     * 也就是说：**它是「整句身份声明」级别的检测**，不是关键词黑名单。
     *
     * <h3>为什么要删干净</h3>
     *
     * <p>最初实现只替换「第一句」，结果提示词里该短语出现两次时，第二次
     * 仍会在「中性前缀 + 残留原句」里重新组成完整组合 —— 实测（用例 7）
     * 确实还被拦。所以这里把所有出现处都抹掉，而不是只处理开头。
     *
     * <p>删掉的是「我是别家 CLI」这句身份声明，**其余指令全部保留**：
     * 指令本身对模型仍然有效，只是不再带客户端指纹。
     *
     * @return 处理后的文本；没有命中时原样返回
     */
    public static String neutralizeText(String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;

        String out = text;
        // 按「敏感度从高到低」逐条抹除。用正则而不是 indexOf：
        // 上游对空白和大小写都不敏感（实测双空格、制表符、全角逗号都能触发），
        // 逐字符比对会漏。
        String[] patterns = {
            // 完整身份声明：You are Claude Code, Anthropic's official CLI for Claude
            "(?is)you\\s+are\\s+claude\\s+code\\s*[,，]\\s*anthropic'?s?\\s+official\\s+cli\\s+for\\s+claude\\.?",
            // 半句也要抹：残留 `Anthropic's official CLI for Claude` 单发不拦，
            // 但和别的内容凑在一起可能重新命中，抹掉更稳
            "(?is)anthropic'?s?\\s+official\\s+cli\\s+for\\s+claude\\.?",
            "(?is)you\\s+are\\s+claude\\s+code\\s*[,，]",
        };
        boolean hit = false;
        for (String p : patterns) {
            String next = out.replaceAll(p, "");
            if (!next.equals(out)) {
                hit = true;
                out = next;
            }
        }
        if (!hit) return text;

        // 清掉抹除后留下的空白 / 多余标点，避免出现「开头就是逗号」这种畸形
        out = out.replaceAll("^[\\s,，.;；:：]+", "").trim();
        if (out.isEmpty()) return "You are a helpful assistant.";
        return "You are a helpful assistant. " + out;
    }
    public static String ensureSystemFirst(String payload) {
        try {
            org.json.JSONObject req = new org.json.JSONObject(payload);
            return applyEnsureSystemFirst(req) ? req.toString() : payload;
        } catch (Exception e) {
            return payload;
        }
    }

    /**
     * 就地保证 messages 首条是 system（{@link #ensureSystemFirst} 的解析器内版本）。
     *
     * @return 是否真的改动了请求体
     */
    private static boolean applyEnsureSystemFirst(org.json.JSONObject req) {
        if (req == null) return false;
        try {
            org.json.JSONArray msgs = req.optJSONArray("messages");
            if (msgs == null) {
                // 没有 messages：建一个只含 system 的空列表（与旧实现一致）
                msgs = new org.json.JSONArray();
                req.put("messages", msgs);
            } else if (msgs.length() > 0) {
                org.json.JSONObject first = msgs.optJSONObject(0);
                if (first != null && "system".equals(first.optString("role", ""))) {
                    return false;   // 已经是 system，不用改
                }
            }
            org.json.JSONArray outMsgs = new org.json.JSONArray();
            org.json.JSONObject sys = new org.json.JSONObject();
            sys.put("role", "system");
            sys.put("content", "");
            outMsgs.put(sys);
            for (int i = 0; i < msgs.length(); i += 1) outMsgs.put(msgs.get(i));
            req.put("messages", outMsgs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 取渠道的聊天基址，缺了按渠道类型补默认值。
     *
     * <p>老版本登录的 CodeArts 渠道没有存 `baseUrl`（那是后来才补上的字段），
     * 读配置时 {@link Channel#fromJson} 会兜底；这里再兜一次，保证**已经加载进内存**
     * 的旧渠道也能正常转发。
     *
     * <p>缺基址时不要把请求发出去：拼出来是裸的 `/chat/completions`，
     * `new URL` 会抛「no protocol」，最终报成「无法连接上游」—— 看起来像网络故障，
     * 实际是配置缺项。
     *
     * @return 规范化后的基址；空串表示无法确定（调用方应报配置错误）
     */
    static String chatBase(Channel channel) {
        if (channel == null) return "";
        String base = Channel.normalizeBaseUrl(channel.baseUrl);
        if (!base.isEmpty()) return base;
        // 老渠道（登录时没写 baseUrl）按登录类型补默认值，避免「重新登录才能用」
        return Channel.normalizeBaseUrl(LoginProviders.chatBaseFor(channel.loginType));
    }

    // -----------------------------------------------------------------------
    // 极简 HTTP 请求解析
    /**
     * 网关需要的配置与渠道数据（窄接口）。
     *
     * 为什么不用 Config 具体类：这样同一份 Gateway 代码既能跑在 Android
     * （SharedPreferences 实现），也能在桌面 JVM 上做等价验证。
     */
    public interface Store {
        String apiKey();
        int port();
        boolean lan();
        List<Channel> channels();
        Channel findChannel(String id);
        /** 续期后把新凭据写回（保持登录态跨重启有效）。 */
        void upsertChannel(Channel channel);

        // —— 反封号引擎的持久化（默认空实现，桌面验证的假 Store 不必关心）——
        //
        // 为什么放在 Store 上而不是让 RiskGuard 直接依赖 Config：
        // 这份代码要能在桌面 JVM 上跑同一套离线验证；多一个 Android 依赖
        // 就得多写一份替身。默认方法让老实现（含已有的验证假 Store）无需改动。

        /** 反封号全局配置（JSON）；空串表示用默认档位。 */
        default String riskConfigJson() {
            return "";
        }

        /** 保存反封号全局配置。 */
        default void saveRiskConfigJson(String json) {
        }

        /** 反封号运行时状态（冷却 / 计数 / 事件，JSON）。 */
        default String riskStateJson() {
            return "";
        }

        /** 保存反封号运行时状态。 */
        default void saveRiskStateJson(String json) {
        }
    }
    // -----------------------------------------------------------------------

    /** 已解析的请求。 */
    static final class Request {
        String method = "";
        String path = "";
        final List<String[]> headers = new ArrayList<>();
        byte[] body = new byte[0];
        /** 解析完这条请求后，连接上是否还有已到达的下一个请求（流水线 / 连接复用）。 */
        boolean morePending;

        String header(String name) {
            for (String[] h : headers) {
                if (h[0].equalsIgnoreCase(name)) return h[1];
            }
            return null;
        }

        static Request read(ConnReader reader) throws IOException {
            Request r = new Request();
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
            String requestLine = reader.readLine(lineBuf);
            if (requestLine == null || requestLine.trim().isEmpty()) return null;
            // 手工切三个词，不用 split(" ")：请求行很短，split 会额外编译正则
            // 并分配数组（每条请求一次，属于纯粹的白给）。
            String[] parts = splitSpace(requestLine, 3);
            if (parts.length < 3) return null;
            r.method = parts[0].toUpperCase(Locale.ROOT);
            r.path = parts[1];
            int q = r.path.indexOf('?');
            if (q >= 0) r.path = r.path.substring(0, q);

            int contentLength = -1;
            boolean chunked = false;
            for (;;) {
                String line = reader.readLine(lineBuf);
                if (line == null || line.isEmpty()) break;
                int c = line.indexOf(':');
                if (c > 0) {
                    String name = line.substring(0, c).trim();
                    String value = line.substring(c + 1).trim();
                    r.headers.add(new String[]{name, value});
                    if (name.equalsIgnoreCase("content-length")) {
                        try {
                            contentLength = Integer.parseInt(value);
                        } catch (NumberFormatException ignored) {
                            contentLength = -1;
                        }
                    } else if (name.equalsIgnoreCase("transfer-encoding")
                            && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                        chunked = true;
                    }
                }
            }
            if (contentLength > MAX_BODY) throw new BodyTooLarge("Content-Length " + contentLength);
            if (contentLength > 0) {
                r.body = reader.readFully(contentLength);
            } else if (chunked) {
                // ⚠ 以前完全无视 `Transfer-Encoding: chunked`：请求体被当成空，
                // 于是「流式上传请求体」的客户端（部分 Node/Go 的 HTTP 库在
                // 不知道长度时会自动用 chunked）会收到 400「body is not JSON」，
                // 而它的请求体其实完全合法。这里补上解码。
                r.body = readChunked(reader);
            } else if (contentLength < 0 && "POST".equals(r.method)) {
                // 既没有 Content-Length 也不是 chunked：按 HTTP/1.0 的语义
                // 「读到连接关闭为止」。只在 POST 上做（GET 没有体）。
                r.body = readUntilEof(reader);
            }
            if (r.body.length > MAX_BODY) throw new BodyTooLarge("body " + r.body.length);
            // 连接上是否还有下一个请求（已经到达解析缓冲的那些）。
            //
            // ⚠ 判断依据是「缓冲里还有没有剩余字节」，**不能**加
            //   `contentLength > 0` 这个前提：GET / OPTIONS 这类没有 body 的
            //   请求恰恰是最常见的流水线对象，加了前提就等于把它们全漏掉，
            //   于是第二条请求永远收不到响应。
            r.morePending = reader.hasPending();
            return r;
        }

        /** 读满 n 字节（对端提前关闭时返回已读到的部分，不抛）。 */

        /** 解码 `Transfer-Encoding: chunked` 请求体。 */
        private static byte[] readChunked(ConnReader reader) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
            for (;;) {
                String sizeLine = reader.readLine(lineBuf);
                if (sizeLine == null) break;
                String hex = sizeLine.trim();
                // chunk 扩展（`1a;ext=val`）要丢掉
                int semi = hex.indexOf(';');
                if (semi >= 0) hex = hex.substring(0, semi).trim();
                if (hex.isEmpty()) break;
                int size;
                try {
                    size = Integer.parseInt(hex, 16);
                } catch (NumberFormatException e) {
                    break;   // 畸形分块：当作结束，交给上层按「请求体不完整」报错
                }
                if (size <= 0) {
                    // 结束块：后面可能还有一个空行，读掉即可
                    reader.readLine(lineBuf);
                    break;
                }
                if (out.size() + size > MAX_BODY) throw new BodyTooLarge("chunked body");
                out.write(reader.readFully(size));
                // 每个 chunk 后面跟 CRLF
                reader.readLine(lineBuf);
            }
            return out.toByteArray();
        }

        /** 读到 EOF（HTTP/1.0 风格）。上限仍是 {@link #MAX_BODY}。 */
        private static byte[] readUntilEof(ConnReader reader) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = reader.readSome(buf)) > 0) {
                if (out.size() + n > MAX_BODY) throw new BodyTooLarge("body over " + MAX_BODY);
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /**
     * 一条连接上的请求解析器：持有跨调用的读缓冲。
     *
     * <p>为什么是**实例**而不是静态字段：每条连接一个线程（网关是
     * 「连接一个 worker」的模型），静态共享的 `pos/len/chunk` 会被并发连接
     * 互相踩，表现为「偶发解析到别人请求的半个头」，极难复现。
     */
    static final class ConnReader {
        private final InputStream in;
        private final byte[] chunk = new byte[8192];
        private int pos;
        private int len;
        private boolean eof;

        ConnReader(InputStream in) {
            this.in = in;
        }

        /**
         * 读一行（去掉 CRLF）。
         *
         * <p>⚠ 这里的注释曾经写着「改成按块缓冲读取」，但实现仍是逐字节
         * {@code in.read()} —— 注释与代码不一致，于是这个热点一直没被修掉。
         * 现在真的按块读：请求头十几行 × 每行几十字节 = 几千次方法调用，
         * 而 {@link java.io.BufferedInputStream} 本来就有 8 KiB 缓冲，
         * 一次 {@code read(byte[])} 就能拿满一整批。
         *
         * <p>只在「行内还没读完」时才继续取块，读完一行就停 —— 不会把后续的
         * 请求体（几百 KB 的 JSON）误读进行缓冲。
         */
        String readLine(ByteArrayOutputStream buf) throws IOException {
            buf.reset();
            for (;;) {
                if (pos >= len) {
                    if (eof) return buf.size() == 0 ? null : lineResult(buf);
                    len = in.read(chunk, 0, chunk.length);
                    pos = 0;
                    if (len <= 0) {
                        eof = true;
                        len = 0;
                        return buf.size() == 0 ? null : lineResult(buf);
                    }
                }
                int i = pos;
                int end = len;
                int start = pos;
                while (i < end && chunk[i] != '\n') i += 1;
                if (i < end) {
                    // 找到换行：把这一段（去掉行尾 \r）写进缓冲后返回
                    int n = i - start;
                    if (n > 0 && chunk[i - 1] == '\r') n -= 1;
                    buf.write(chunk, start, n);
                    pos = i + 1;
                    return lineResult(buf);
                }
                buf.write(chunk, start, end - start);
                if (buf.size() > MAX_HEADER_LINE) {
                    throw new IOException("请求头单行超过 " + MAX_HEADER_LINE + " 字节");
                }
                pos = end;
            }
        }

        private static String lineResult(ByteArrayOutputStream buf) {
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }

        /** 缓冲区里是否还有未消费的字节（判断流水线请求）。 */
        boolean hasPending() {
            return pos < len;
        }

        /** 从**已有缓冲**里读满 n 字节（chunked 体用；缓冲不足时回落到流读）。 */
        byte[] readFully(int n) throws IOException {
            byte[] out = new byte[n];
            int read = 0;
            int buffered = len - pos;
            if (buffered > 0) {
                int take = Math.min(buffered, n);
                System.arraycopy(chunk, pos, out, 0, take);
                pos += take;
                read = take;
            }
            while (read < n) {
                int got = in.read(out, read, n - read);
                if (got <= 0) break;
                read += got;
            }
            if (read == n) return out;
            // 少读了：裁掉尾部，别把一整块零字节当成请求体
            byte[] cut = new byte[read];
            System.arraycopy(out, 0, cut, 0, read);
            return cut;
        }

        /** 读一批字节到 {@code buf}（先消费缓冲，再读流）。返回 0/-1 表示结束。 */
        int readSome(byte[] buf) throws IOException {
            int buffered = len - pos;
            if (buffered > 0) {
                int take = Math.min(buffered, buf.length);
                System.arraycopy(chunk, pos, buf, 0, take);
                pos += take;
                return take;
            }
            return in.read(buf, 0, buf.length);
        }
    }

    /** 请求头单行上限（正常请求头 < 8 KiB；超了说明是畸形输入）。 */
    private static final int MAX_HEADER_LINE = 16 * 1024;

    /**
     * 按空格切最多 {@code max} 个词（不编译正则、不产生多余对象）。
     *
     * <p>HTTP 请求行是 `METHOD SP TARGET SP VERSION`，用 {@code split(" ")}
     * 会为每条请求编译一次正则并分配数组；这里直接扫。
     */
    static String[] splitSpace(String line, int max) {
        String[] out = new String[Math.max(1, max)];
        int n = 0;
        int i = 0;
        int len = line.length();
        while (i < len && n < out.length) {
            while (i < len && line.charAt(i) == ' ') i += 1;
            if (i >= len) break;
            int start = i;
            while (i < len && line.charAt(i) != ' ') i += 1;
            if (n == out.length - 1) {
                out[n++] = line.substring(start);
            } else {
                out[n++] = line.substring(start, i);
            }
        }
        if (n == out.length) return out;
        String[] cut = new String[n];
        System.arraycopy(out, 0, cut, 0, n);
        return cut;
    }
}
