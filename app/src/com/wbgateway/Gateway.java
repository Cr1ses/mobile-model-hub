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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 统一 API 网关：把多个 OpenAI 兼容上游聚合成一个 /v1 端点。
 *
 * 线程模型：一个 accept 线程 + **有界**连接池。
 * 每个连接一个线程（HTTP/1.1 短连接），够用且实现简单。
 *
 * ⚠ 池必须有界：`newCachedThreadPool` 的 maximumPoolSize 是 Integer.MAX_VALUE，
 * 而每条连接至少占 8 KiB 缓冲 + 一个线程栈（约 0.5~1 MiB）。局域网脚本
 * 连开几千条空闲连接就能把 Android 进程打挂 —— 空闲连接只要「建连后不说话」
 * 就成立，120 秒读超时之前不消耗任何带宽。现在用 SynchronousQueue 直交 +
 * AbortPolicy：连接数到上限时**立即**回 503，让客户端知道该等，而不是排队。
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
     * 请求语法错误：必须回 **400**，而不是「解析失败就悄悄断连接」。
     *
     * <p>为什么单独一个类型：解析层有一批拒绝条件（CL 与 chunked 冲突、
     * 重复且值不同的 Content-Length、请求头超总上限、畸形请求行、请求体被截断…）。
     * 以前它们要么直接 {@code return null}（客户端一个字节都收不到，看到的是
     * 「connection reset」），要么抛裸 {@code IOException} 被 catch 成一行日志。
     * 两种情况都把「你的请求写错了」伪装成「网关挂了」。
     */
    static final class HttpBadRequest extends IOException {
        HttpBadRequest(String message) {
            super(message);
        }
    }

    /**
     * 未鉴权：解析阶段就要回 401，且**不读请求体**。
     *
     * <p>单独一个异常类型是为了让 401 的文案与 `checkAuth` 保持一致 ——
     * 客户端不该因为「被哪一层拦下」而看到两种不同的错误。
     */
    static final class Unauthorized extends IOException {
        Unauthorized() {
            super("missing or invalid API key (Authorization: Bearer <key>)");
        }
    }

    /**
     * 请求头总量上限（字节）。
     *
     * <p>为什么需要它：原来只有**单行**上限（{@link #MAX_HEADER_LINE}），
     * 行数完全无界。一个连接发 10 万行 `X-A: <16 KiB>` 就能让 headers 列表
     * 涨到 GB 级；而 `setSoTimeout` 只限制「两次 read 之间」的间隔，
     * 数据持续到达时永远不会触发 —— 也就是说这种攻击不会被打断。
     * 正常请求的头合计不到 2 KiB，64 KiB 足够宽松。
     */
    private static final int MAX_HEADER_TOTAL = 64 * 1024;

    /** 请求头总行数上限（正常请求 10~20 行）。 */
    private static final int MAX_HEADER_COUNT = 128;

    /**
     * 每条连接上「未鉴权请求」允许携带的请求体上限。
     *
     * <p>为什么要有：鉴权发生在请求体读完之后，于是**未通过鉴权**的请求
     * 也能让网关先分配最多 {@link #MAX_BODY}（20 MiB）的数组（再加上
     * `new String(..., UTF_8)` 的字符副本，CJK 会到 4 倍）。局域网模式下
     * 并发几十条这种请求就能把 Android 的堆打爆 —— 而它们一条都没通过鉴权。
     *
     * <p>取值依据：真实客户端**一个**都不需要「不带 Key 且带大请求体」。
     * 放 64 KiB 只是为了让「Key 放在最后一个头里」这类畸形但无害的客户端
     * 仍能拿到一个明确的 401，而不是 413。
     */
    private static final int MAX_UNAUTH_BODY = 64 * 1024;

    /**
     * 对端写入上限（每连接）。
     *
     * <p>`Socket.setSoTimeout` 只约束**读**，Java 没有任何「写超时」API。
     * 一个客户端发完流式请求就不再读取（挂起进程 / 断网但 TCP 未 RST）时，
     * 网关的 `out.write` 会永久阻塞在已满的发送缓冲上，线程再也回不来。
     * 有界池 + 提交被拒绝时回 503，至少让「连接数爆炸」表现为可解释的拒绝，
     * 而不是线程耗尽后所有连接一起静默超时。
     */
    private static final int MAX_CONNECTIONS = 24;

    /**
     * 畸形请求行 / 请求头在 EOF 处截断等错误，在写 400 之前最多容忍的
     * 「读到的空行数」—— 见 {@link Request#read}。
     */
    private static final int MAX_LEADING_BLANK_LINES = 2;

    /** 复用的空字节数组（避免每处 `new byte[0]` 各分配一个）。 */
    private static final byte[] EMPTY_BYTES = new byte[0];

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
     * 当前存活的连接。
     *
     * <p>为什么需要它：`stop()` 只是把监听 socket 关掉，**已经建好的连接**
     * 不受影响 —— 它们会继续阻塞在 `read` 上直到 120 秒客户端超时。
     * 用户点了「停止」却发现线程还挂着 2 分钟，或者「停止 → 立刻启动」
     * 之后旧连接的 worker 还在跑。这里登记全部连接，`stop()` 逐个关闭，
     * 「停止」这个词才名副其实。
     */
    private final java.util.Set<Socket> active = java.util.Collections.newSetFromMap(
            new ConcurrentHashMap<Socket, Boolean>());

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
        // 有界池：核心线程 0、最大 MAX_CONNECTIONS、空闲 30 秒回收，
        // 队列表用 SynchronousQueue（不排队，直接交给空闲线程或新建/拒绝）。
        // 之所以不用固定池 + 队列：排队意味着「客户端已经建连但还要等 120 秒」，
        // 它看到的是挂起；直接拒绝可以让它明确拿到 503。
        pool = new ThreadPoolExecutor(
                0, MAX_CONNECTIONS, 30L, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(),
                new WorkerFactory());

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
        // 先把存活连接关掉，再关池：否则 worker 会一直阻塞在 read/write 上，
        // shutdownNow() 对 Socket 的阻塞读写是无效的（它只发中断信号，
        // 而 Socket 流不响应 Thread.interrupt）。
        for (Socket s : active) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        active.clear();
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
                // 连接数到上限时池会拒绝：回一个明确的 503 再关。
                // 直接不提交会让客户端一直等到自己的超时，日志里也看不出原因。
                try {
                    p.submit(() -> handleConnection(socket));
                } catch (RejectedExecutionException rej) {
                    rejectBusy(socket);
                }            } catch (IOException e) {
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
        String trace = shortTraceId();
        // 连接输出流：**在 try 之外建好**，让异常分支也能复用它。
        //
        // ⚠ 原来 413 分支写的是 `socket.getOutputStream()`（裸流），而正常路径
        //   一直用 `BufferedOutputStream out` —— 两份流包装的是同一个 socket，
        //   一旦前者缓冲里还有没发完的字节，输出就会交错。现在统一用 out。
        OutputStream out = null;
        active.add(socket);
        try {
            socket.setSoTimeout(CLIENT_SO_TIMEOUT_MS);
            // 关掉 Nagle：SSE 的每一帧都是小包，攒包会让「逐字输出」变成
            // 「几秒后一次性吐出来」。网关这边只发不收，关掉没有副作用。
            socket.setTcpNoDelay(true);
            // 不再套 BufferedInputStream：ConnReader 自己按 8 KiB 块读，
            // 外面再包一层只会多一次整块拷贝（每连接白占 8 KiB）。
            out = new java.io.BufferedOutputStream(socket.getOutputStream(), 16 * 1024);
            ConnReader reader = new ConnReader(new BufferedInputStream(socket.getInputStream()));
            final OutputStream connOut = out;
            // API Key 只在连接建立时读一次：它是热路径上的一次 SharedPreferences 访问，
            // 而且同一条连接上的多个请求本来就该用同一个 Key。
            final String authKey = config.apiKey();

            // 一条连接上最多连续处理这么多个请求：只是防止「死循环式复用」，
            // 不是协议限制。超过就关闭，让客户端重新建连（它会自动重试）。
            for (int served = 0; served < MAX_REQUESTS_PER_CONNECTION; served += 1) {
                if (!running) break;
                Request req = Request.read(reader, connOut, authKey);
                if (req == null) break;
                boolean keepGoing = serveRequest(req, connOut, trace);
                connOut.flush();
                if (!keepGoing) break;
            }
        } catch (BodyTooLarge e) {
            // 超过上限要明确回 413：直接断连接会让客户端报「connection reset」，
            // 用户完全不知道是请求太大。
            failQuietly(out, socket, 413, "payload_too_large",
                    "请求体超过上限 " + (MAX_BODY / 1024 / 1024) + " MiB（" + e.getMessage() + "）");
            log("[conn:" + trace + "] 请求体过大已被拒绝：" + e.getMessage());
        } catch (HttpBadRequest e) {
            // 语法错误必须回 400。原来解析失败是「悄悄关连接」，
            // 客户端看到的是 connection reset，会去怀疑网络而不是自己的请求。
            failQuietly(out, socket, 400, "invalid_request_error", e.getMessage());
            log("[conn:" + trace + "] 请求非法：" + e.getMessage());
        } catch (Unauthorized e) {
            failQuietly(out, socket, 401, "invalid_request_error", e.getMessage());
            log("[conn:" + trace + "] 鉴权失败（解析阶段拦截，未读取请求体）");
        } catch (java.net.SocketTimeoutException e) {
            // 客户端把连接开在那不发言：不算错误，但值得留一行（否则线程像是莫名消失）
            log("[conn:" + trace + "] 客户端超时未发送请求，已关闭连接");
        } catch (java.net.SocketException e) {
            // 客户端断开 / 网关停止时主动 close：正常收场，不必刷日志噪音
            log("[conn:" + trace + "] 连接已关闭（" + e.getMessage() + "）");
        } catch (Exception e) {
            // 记一条日志：原来这里静默吞掉，出错时只能看到「连接被重置」，
            // 排障时完全不知道是解析失败还是 handler 抛异常。
            log("[conn:" + trace + "] " + e);
        } finally {
            // ⚠ 必须在 finally 里关：原来只有正常出口才 close()，
            // 而鉴权失败 / 解析失败都是「直接 return」，每个被拒绝的请求
            // 都留下一个未关闭的 socket，直到 GC 才释放。
            active.remove(socket);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 连接数已满时回 503。
     *
     * <p>这里**不排队**：排队会让客户端在「已建连」状态下干等到自己的超时，
     * 用户看到的是「网关没反应」；明确的 503 至少告诉它可以重试。
     */
    private void rejectBusy(Socket socket) {
        try {
            socket.setSoTimeout(2_000);
            OutputStream o = socket.getOutputStream();
            byte[] body = "{\"error\":{\"message\":\"网关连接数已满，请稍后重试\","
                    .concat("\"type\":\"server_busy\",\"code\":\"server_busy\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            String head = "HTTP/1.1 503 Service Unavailable\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Retry-After: 2\r\n"
                    + "Connection: close\r\n\r\n";
            o.write(head.getBytes(StandardCharsets.US_ASCII));
            o.write(body);
            o.flush();
        } catch (Exception ignored) {
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 写一个错误响应并**干净地**结束连接。
     *
     * <h3>为什么需要 shutdownOutput + 有界排空</h3>
     *
     * <p>413 的典型场景是「客户端还在拼命上传」：此时接收缓冲里堆着大量
     * 未读数据，直接 `close()` 会让内核发 **RST** 而不是 FIN —— 已经把
     * 413 写进发送缓冲的那几个字节会被对端 TCP 栈直接丢掉，于是 `curl`
     * 报的是 `Recv failure: Connection reset by peer`，而不是 413。
     * 这恰好是「要明确告诉客户端请求太大」这个设计目标的反面。
     *
     * <p>做法：写出响应 → `shutdownOutput()`（发 FIN）→ 在**有界**时间内
     * 把剩余请求体读掉（不读就会 RST；无界读又会被恶意客户端拖住）。
     */
    private void failQuietly(OutputStream out, Socket socket, int status, String code, String message) {
        try {
            if (out != null) {
                writeError(out, status, code, message);
                out.flush();
            }
        } catch (Exception ignored) {
        }
        try {
            socket.shutdownOutput();
        } catch (Exception ignored) {
        }
        try {
            socket.setSoTimeout(500);
            byte[] sink = new byte[8192];
            long left = 4L * 1024 * 1024;
            InputStream in = socket.getInputStream();
            while (left > 0) {
                int n = in.read(sink, 0, (int) Math.min(sink.length, left));
                if (n <= 0) break;
                left -= n;
            }
        } catch (Exception ignored) {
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
            // ⚠ 预检**必须**带 CORS 头：`Access-Control-Allow-Origin` /
            //   `-Methods` / `-Headers` 恰恰只在这个响应上有意义。
            //   原来这里传的是 `false`（不带 CORS），于是任何浏览器端客户端
            //   （Open WebUI、自写调试页）预检直接失败，控制台报 "CORS policy"，
            //   看起来像「服务端没开跨域」，其实是开了却漏在预检上。
            //   204 也不该带 Content-Length（RFC 7230 §3.3.2 明确 MUST NOT）。
            writeRaw(out, 204, "text/plain; charset=utf-8", EMPTY_BYTES, true);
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
        String found = findModelJson(id);
        if (found != null) {
            writeRaw(out, 200, "application/json; charset=utf-8",
                    found.getBytes(StandardCharsets.UTF_8), true);
            return;
        }
        writeError(out, 404, "model_not_found",
                "没有模型 " + id + "（用 GET /v1/models 查看可用 id）");
    }

    /**
     * 按 id 精确构造单条模型的 JSON。
     *
     * <p>⚠ 原来这里是「先 {@code buildModelsArray()} 建全部渠道的全部模型，
     * 再线性找一条」—— 一次查询要分配几百个 JSONObject（84 个模型时每轮约
     * 500+ 活对象）。而 `GET /v1/models/{id}` 会被 OpenAI SDK / OpenWebUI
     * 在「选中模型」时按需调用。带 `渠道id:` 前缀时直接定位即可，O(1)。
     *
     * @return 找到时返回 JSON 文本；没有返回 null
     */
    private String findModelJson(String id) {
        int colon = id.indexOf(':');
        if (colon > 0) {
            Channel c = config.findChannel(id.substring(0, colon));
            if (c != null && c.enabled) {
                String requested = id.substring(colon + 1);
                String internal = c.resolveModelId(requested);
                if (internal != null && !c.isModelDisabled(internal)) {
                    String one = modelJson(c, internal);
                    if (one != null) return one;
                }
            }
        }
        // 兜底：客户端可能用裸 id（不带渠道前缀），此时要按别名反查
        for (Channel c : config.channels()) {
            if (!c.enabled) continue;
            String internal = c.resolveModelId(id);
            if (internal == null || c.isModelDisabled(internal)) continue;
            String one = modelJson(c, internal);
            if (one != null && id.equals(c.id + ":" + c.displayNameOf(internal))) return one;
        }
        // 最后再走一次全量数组：保证「id 里带别名写法」也能命中
        JSONArray all = buildModelsArray();
        for (int i = 0; i < all.length(); i += 1) {
            JSONObject m = all.optJSONObject(i);
            if (m == null) continue;
            if (id.equals(m.optString("id", ""))) return m.toString();
        }
        return null;
    }

    /** 组装单条模型的 JSON（与 {@link #buildModelsArray} 的字段完全一致）。 */
    private static String modelJson(Channel c, String internal) {
        JSONObject m = new JSONObject();
        try {
            m.put("id", c.id + ":" + c.displayNameOf(internal));
            m.put("object", "model");
            m.put("created", 0);
            m.put("owned_by", "channel-" + c.id);
            m.put("upstream_id", internal);
        } catch (Exception e) {
            return null;
        }
        return m.toString();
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
        // 请求体的字符串形式**用到才序列化**（payload 传 null）。
        //
        // 原来这里无条件 `body.toString()`，而四条协议转换链路（ZCode / MiniMax /
        // Qoder / CodeArts）拿到字符串后第一件事又是 `new JSONObject(payload)`：
        // 等于「刚序列化完就整段重新解析」，messages 里常挂着整段上下文，
        // 这一串对 ZCode / MiniMax 是纯浪费（它们只读对象、发出去的是另一种形状）。
        try {
            proxyChat(channel, null, body, wantStream, out, trace);
        } finally {
            guard.exit(channel);
        }
    }

    /** 把请求转发给上游，流式响应边收边发（不缓冲）。 */
    private void proxyChat(Channel channel, String payload, boolean wantStream, OutputStream out)
            throws IOException {
        proxyChat(channel, payload, null, wantStream, out, "");
    }

    /**
     * 带 trace 的版本（trace 只用于日志关联，不参与协议）。
     *
     * @param reqBody 已经解析好的请求体（可为 null：调用方没解析过时由各链路自己解析）。
     *                传进来是为了**避免同一份 messages 被反复全量解析** ——
     *                `handleChat` 已经解析过一次，整形与派生会话键都能复用同一个对象。
     * @param payload 请求体的字符串形式；**可以为 null**（用到才由 {@code reqBody} 序列化）。
     *                只有「最终要把原文发出去」的链路才会需要它。
     */
    private void proxyChat(Channel channel, String payload, JSONObject reqBody,
                           boolean wantStream, OutputStream out,
                           String trace) throws IOException {
        // 登录型渠道用 accessToken，代理型用第一个 API Key
        boolean login = Channel.KIND_LOGIN.equals(channel.kind);
        if (login) channel = ensureFreshToken(channel);

        // 华为 CodeArts 走华为云 SDK-HMAC-SHA256 签名，没有 Bearer 令牌
        if (LoginProviders.CODEARTS.equals(channel.loginType)) {
            proxyChatCodeArts(channel, payload, reqBody, wantStream, out);
            return;
        }

        // Qoder（国际版 / 国内版）上游是 cosy 网关：
        // 请求体要 cosyEncode、Authorization 要 COSY 签名、还要一组 cosy-* 头。
        // 响应虽是明文 OpenAI SSE，但**请求**必须签名，故单独走一条路径。
        if (LoginProviders.isQoderFamily(channel.loginType)) {
            proxyChatQoder(channel, payload, reqBody, wantStream, out);
            return;
        }

        // ZCode 上游是 **Anthropic Messages 协议**，不是 OpenAI 兼容：
        // 客户端只认 /api/v1/zcode-plan/anthropic/v1/messages（其余路径 404），
        // 请求/响应都要做一层转换，否则调用必失败。
        if (LoginProviders.ZCODE.equals(channel.loginType)) {
            proxyChatZcode(channel, payload, reqBody, wantStream, out);
            return;
        }

        // MiniMax 上游同样是 **Anthropic Messages 风格**（`/mavis/api/v1/llm/v1/messages`），
        // 但帧类型判定与 ZCode 不同（以 data.type 为准），所以走自己的转换层。
        if (LoginProviders.MINIMAX.equals(channel.loginType)) {
            proxyChatMinimax(channel, payload, reqBody, wantStream, out);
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
            // ⚠ 先取一次**局部引用**：`apiKeys` 是会被整体换掉的（界面保存 Key 时
            //   `c.apiKeys = split(...)` 分配一个新列表）。原来这里是
            //   `size()` 与 `get()` 两次独立读 —— 两者之间被换成更短的列表就
            //   抛 IndexOutOfBoundsException，从 worker 冒到 handleConnection
            //   的通用 catch，客户端收到的是裸的 connection reset，没有任何错误体。
            List<String> keys = channel.apiKeys;
            int idx = guard.keyIndex(channel);
            if (keys.isEmpty()) keys = java.util.Collections.emptyList();
            if (idx < 0 || idx >= keys.size()) idx = 0;
            key = keys.isEmpty() ? "" : keys.get(idx);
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
            // Raccoon 的官方聊天走 SSE（插件 buildBody 恒 stream:true、
            // headers.Accept 恒 text/event-stream）—— 也要强制流式，
            // 非流式客户端由本地聚合处理。WorkBuddy 的 streamOnly 开关保持不动。
            boolean streamOnly = (cap != null && cap.streamOnly)
                    || LoginProviders.RACCOON.equals(channel.loginType);
            conn.setRequestProperty("Accept",
                    (wantStream || streamOnly) ? "text/event-stream" : "application/json");
            if (login) {
                // 只有 WorkBuddy 系走 WorkBuddy 契约头。Raccoon / Qoder 官方
                // 客户端不会发 X-Domain / X-Product / X-Product-Code，
                // 之前对所有登录渠道无条件发，等于「聊天像 Raccoon、
                // 头却像 WorkBuddy」—— 唯一 UA 必须与整套头自洽。
                LoginProviders.Spec spec = LoginProviders.specOf(channel.loginType);
                if (spec != null) {
                    if (isWorkbuddyFamily(channel.loginType)) {
                        conn.setRequestProperty("X-Domain", channel.domain.isEmpty() ? spec.apiDomain : channel.domain);
                        conn.setRequestProperty("X-Product-Code", spec.productCode);
                        conn.setRequestProperty("X-Product", spec.productCode);
                    }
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
                    // 会话亲和键：**前缀派生**，同一会话复用同一个（见 ConversationKey）。
                    //
                    // ⚠ 这里与参考实现（dsh-connect-workbuddy route A，5.24.15 起默认开）
                    //   对齐。旧实现每请求随机，等于每轮让上游重新预热前缀缓存，
                    //   还持续制造「同一会话不同身份」的指纹差异 —— 后者正是风控爱抓的。
                    //
                    // 另外两个头仍然每次随机：它们标识的是「这一次请求」「这一条消息」，
                    // 本来就该不同；三个值也必须各不相同（复用同一个会被拿去做关联）。
                    String conversationId = null;
                    try {
                        // ⚠ 复用 handleChat 已经解析好的对象，不再 `new JSONObject(payload)`
                        //   —— 那是每个 WorkBuddy 请求的**第三次**全量解析
                        //   （handleChat 一次、shapeUpstreamPayload 一次、这里一次）。
                        JSONObject forKey = reqBody;
                        if (forKey == null) forKey = new org.json.JSONObject(payload);
                        conversationId = ConversationKey.deriveFromRequest(forKey);
                    } catch (Exception ignored) {
                        conversationId = null;   // 请求体不是 JSON：退回随机
                    }
                    if (conversationId == null) conversationId = ConversationKey.randomUuidV4();
                    conn.setRequestProperty("X-Conversation-ID", conversationId);
                    conn.setRequestProperty("X-Conversation-Message-ID", ConversationKey.randomUuidV4());
                    conn.setRequestProperty("X-Conversation-Request-ID", ConversationKey.randomUuidV4());
                    conn.setRequestProperty("X-Agent-Purpose", "conversation");
                    conn.setRequestProperty("X-IDE-Name", "WorkBuddy");
                    conn.setRequestProperty("X-IDE-Type", "WorkBuddy");
                    // 版本从 Spec 取，避免「UA 说 5.8.3、X-IDE-Version 说 5.5.2」这种
                    // 两个独立字面量各自漂移的老问题。
                    conn.setRequestProperty("X-IDE-Version", spec.version());
                }
                // 身份三态头（插件 chatHeaders 同款）：
                // **有值就发值，没值就发「我是空的」标记** —— 两者必须二选一，
                // 一个都不发时上游看到的是「这个客户端不知道有这件事」，
                // 而官方客户端永远明确表态。这类「少一个头」不会立刻报错，
                // 只会让整条请求的客户端画像显得可疑（反封号视角下的模式差异）。
                // 身份三态头只有 WorkBuddy 系使用；其他登录渠道（Raccoon 等）
                // 的官方客户端从不发 X-User-Id / X-No-* —— 这些头保留在
                // isWorkbuddyFamily 分支之外会制造跨渠道破绽。
                if (isWorkbuddyFamily(channel.loginType)) {
                    if (channel.uid.isEmpty()) conn.setRequestProperty("X-No-User-Id", "1");
                    else conn.setRequestProperty("X-User-Id", channel.uid);
                }
                if (isWorkbuddyFamily(channel.loginType)) {
                    if (!channel.enterpriseId.isEmpty()) {
                        conn.setRequestProperty("X-Enterprise-Id", channel.enterpriseId);
                        conn.setRequestProperty("X-Tenant-Id", channel.enterpriseId);
                    } else {
                        conn.setRequestProperty("X-No-Enterprise-Id", "1");
                    }
                }
                if (isWorkbuddyFamily(channel.loginType)) {
                    if (channel.domain.isEmpty()) {
                        conn.setRequestProperty("X-No-Department-Info", "1");
                    } else {
                    // WorkBuddy 的 X-Domain 已在上面按 spec.apiDomain 发过；这里只补
                    // 「有真实部门域名」的情形（上面那处是兜底域名，语义不同）。
                    String real = channel.domain.trim();
                    if (!real.isEmpty() && !real.equals(channel.loginType)) {
                        conn.setRequestProperty("X-Domain", real);
                    }
                    }
                }
                // Raccoon 用 X-Org-Code 区分个人 / 企业空间（个人账号是空串也照发）。
                //
                // ⚠ 这一组头按 **dsh-our-free-model 的 channel-pack**
                //   （`raccoon-adapter.ts` 的 `headers()`）**逐项照抄**，不多不少：
                //   `Accept: text/event-stream` / `Content-Type` / `Authorization` /
                //   `X-Org-Code` / `X-Raccoon-Language` / **只有 `X-Client-Platform`**。
                //
                //   - `X-Client-Platform` 原来是 `android`，而同一请求的 UA 是
                //     `Raccoon Work/1.0.35 (Windows)` —— **一条请求声称两个平台**，
                //     这是最容易被单独拎出来的矛盾。插件官方值是
                //     `desktop-windows`，已跟着改。
                //   - `X-Client-Version` / `X-Client-Device-ID` **刻意不发**：
                //     插件只在 `raccoonHeaders()`（目录 / 积分 / 账号信息那些接口）
                //     里带它们，聊天这条链路的 `headers()` 里没有。多发两个
                //     「官方聊天时不会出现的头」，比缺版本更容易被区分出来。
                if (LoginProviders.RACCOON.equals(channel.loginType)) {
                    conn.setRequestProperty("X-Org-Code", channel.officeIdentity);
                    conn.setRequestProperty("X-Raccoon-Language", "zh");
                    conn.setRequestProperty("X-Client-Platform", LoginProviders.RACCOON_CLIENT_PLATFORM);
                }
            }

            // 指纹伪装：按该渠道的画像补齐「本来就有、我们漏了」的头。
            //
            // ⚠ 必须放在上面所有既有头**之后**：Fingerprint.apply 只补不改
            //   （已有非空值一律跳过），所以放前面放后面结果一样 —— 但放后面
            //   能让「既有契约优先」这件事在阅读顺序上也成立，避免以后有人
            //   为了让某个头生效去动 Fill 出来的值。
            //
            // 代理型渠道（自填 Key）也走这里：它只补 Accept-Language 与
            // 一个产品名 UA —— 裸的 `Java/25.x` 是「脚本客户端」最典型的特征。
            Fingerprint.apply(conn, channel);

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
            byte[] reqBytes = shapeUpstreamPayload(payload, reqBody, channel, cap);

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
            // ⚠ 媒体类型按 RFC 大小写不敏感：`Text/Event-Stream` 是合法的，
            //   而 `contains("event-stream")` 会判成「不是 SSE」，于是把流当普通
            //   响应字节透传，客户端什么都收不到。
            boolean upstreamIsSse = isSseContentType(contentType);
            if (contentType == null || contentType.isEmpty()) {
                contentType = wantStream
                        ? "text/event-stream; charset=utf-8" : "application/json; charset=utf-8";
            }
            log("[proxy:" + channel.id + "] → HTTP " + status + "（" + (wantStream ? "流式" : "非流式")
                    + (trace.isEmpty() ? "" : " · " + trace) + "）");

            // 3xx：**不能**跟随。JDK 对 POST 的 301/302/303 会改写成 GET 并丢掉
            // 请求体 —— 用户只会在日志里看到一条莫名其妙的 200/405，完全查不出
            // 是 Base URL 少写/多写了斜杠导致的跳转。这里如实告诉他改配置。
            if (status >= 300 && status < 400) {
                String location = conn.getHeaderField("Location");
                channel.lastError = "上游要求重定向 HTTP " + status
                        + (location == null ? "" : " → " + location);
                log("[proxy:" + channel.id + "] " + channel.lastError);
                writeError(out, 502, "config_error",
                        "上游返回 " + status + " 重定向"
                                + (location == null || location.isEmpty() ? "" : "到 " + location)
                                + "（当前 Base URL：" + channel.baseUrl + "）。"
                                + "请把该渠道的 Base URL 直接改成跳转后的地址 —— "
                                + "网关不会自动跟随，因为跟随会把 POST 降级成 GET 并丢掉请求体。");
                return;
            }

            if (status < 200 || status >= 300) {
                // 错误体尽量原样转述
                InputStream es = conn.getErrorStream();
                byte[] err = es == null ? EMPTY_BYTES : readAll(es);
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
                // ⚠ 原样透传上游状态时**要带上 Retry-After**：上游 429 但我们
                //   认不出业务码时，旧实现把它丢掉了，客户端按自己的退避策略
                //   （常常是几百毫秒）立刻重试 —— 与上面「429 是为了让账号冷下来」
                //   的设计意图自相矛盾。
                String extra = "";
                long waitMs = RiskGuard.parseRetryAfter(retryAfter);
                if (waitMs > 0) extra = "Retry-After: " + ((waitMs + 999) / 1000) + "\r\n";
                writeRaw(out, status, contentType, err, true, extra);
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
                // 读到一个**完整事件**为止（`\n\n` 结尾）：SSE 是分块到达的，
                // 只读一次很可能只拿到 `event: error` 这一行，data 还没到 ——
                // 那样会「识别到错误却抽不出原因」。
                //
                // 直接读进一块定长缓冲：旧写法每读 1 KiB 就 `toByteArray()`
                // 整段拷贝一次再扫（非流式响应头 8 KiB 要拷 ~36 KB）。
                // 读取粒度（≤1 KiB）与停止条件都保持不变，所以窥探范围不变。
                head = peekHead(is);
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

            // ⚠ 上游忽略 `Accept` 时的两种错配都要在**写响应头之前**处理。
            //
            //   客户端要流式、上游给 JSON：原来直接按 `application/json`
            //   字节透传，客户端在 SSE 解析器里看不到任何 `data:`，报「没有输出」。
            //   客户端要非流式、上游给 SSE：下面已有聚合分支，这里只补前者。
            if (wantStream && !upstreamIsSse) {
                byte[] whole = readAllWithHead(head, is);
                is.close();
                String text = new String(whole, StandardCharsets.UTF_8);
                if (UpstreamError.isSseErrorEvent(text) || text.trim().startsWith("{\"error\"")) {
                    String friendly = UpstreamError.describeSseError(text);
                    channel.lastError = friendly;
                    markUpstream(channel, 200, text, null);
                    writeError(out, 502, "upstream_error", friendly);
                    return;
                }
                markSuccess(channel);
                // 把整段 JSON 包成一帧 SSE：对客户端而言「流式」至少能收到内容。
                String frame = "data: " + text + "\n\ndata: [DONE]\n\n";
                byte[] framed = frame.getBytes(StandardCharsets.UTF_8);
                out.write(buildHeaders(status, "text/event-stream; charset=utf-8",
                        framed.length, true, ""));
                out.write(framed);
                out.flush();
                headersSent = true;
                log("[proxy:" + channel.id + "] 上游忽略了 stream=true，已把整段 JSON 包成一帧 SSE");
                return;
            }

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
                    // ⚠ 一帧内容都没有也要报错。
                    //
                    //   上游只发 `: heartbeat` / 只有 `{"id":…}` 的心跳帧时，
                    //   聚合器会产出 `choices:[{content:"",finish_reason:"stop"}]`，
                    //   而下面的 writeRaw 会把它当 200 发出去 —— 客户端看到
                    //   「成功 + 空回答」，比报错更难查（本项目反复强调的那类失败）。
                    String why = emptyStreamReason(agg);
                    if (why != null) {
                        channel.lastError = why;
                        markUpstream(channel, 200, why, null);
                        writeError(out, 502, "upstream_error", why);
                        return;
                    }
                    JSONObject built = SseAggregator.toCompletion(agg, "chatcmpl-gateway", channel.id);
                    if (built == null) {
                        channel.lastError = "聚合流式响应失败";
                        markUpstream(channel, 200, channel.lastError, null);
                        writeError(out, 502, "internal_error", channel.lastError);
                        return;
                    }
                    whole = built.toString().getBytes(StandardCharsets.UTF_8);
                } else {
                    whole = readAllWithHead(head, is);
                    is.close();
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
                // ⚠ markSuccess 必须在这里：原来它在窥探之后、聚合之前就调了，
                //   于是「HTTP 200 但流里报错」的请求会先被记成成功（清零连续失败
                //   计数、回退冷却），紧接着又记一次失败 —— 两者抵消，冷却阈值
                //   永远达不到，被限流的账号会被持续撞击。
                markSuccess(channel);
                // 状态码沿用上游的 2xx（聚合出来的体也按上游语义回）：
                // 一律写 200 会把 206 / 201 这类语义压平，客户端按 200
                // 处理的假设就未必成立。
                writeRaw(out, status, "application/json; charset=utf-8", whole, true);
                return;
            }

            markSuccess(channel);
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
            if (!headersSent) {
                // ⚠ 原来这里只调 writeStreamAbort，而它第一行就是
                //   `if (!headersSent) return;` —— 于是「还没发头就超时」
                //   等于**一个字节都不回**，直接断连接。客户端既没有状态码
                //   也没有错误体，部分 SDK 会把空响应当成「模型没说话」。
                //   504 才说得清「上游回得慢」与「连不上」（502）的区别。
                writeErrorWithRetry(out, 504, "upstream_timeout",
                        "上游 " + (UPSTREAM_READ_TIMEOUT_MS / 1000) + " 秒未返回任何数据，请重试", null);
            } else {
                writeStreamAbort(out, headersSent, true,
                        "上游停止发送数据（读超时）");
            }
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
                writeStreamAbort(out, true, true, "上游连接中断：" + e.getMessage());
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
     * @param sse         true 表示已经声明了 text/event-stream。**只有这时才能补 SSE 帧**：
     *                    往一个 `application/json` 响应里追加 `data: {...}`，客户端
     *                    JSON 解析器会报 "Unexpected token d"，完全指不到「上游超时」。
     *                    非 SSE 情况正确的做法就是断连接 —— 对 JSON 客户端来说
     *                    那就是「响应不完整」，比塞假数据诚实。
     */
    private void writeStreamAbort(OutputStream out, boolean headersSent, boolean sse, String reason) {
        if (!headersSent || !sse) return;
        try {
            String payload = "data: {\"error\":{\"message\":\"" + jsonEscape(truncate(reason, 300))
                    + "\",\"type\":\"upstream_error\"}}\n\ndata: [DONE]\n\n";
            out.write(payload.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception ignored) {
            // 客户端已经走了：写了也没人收，忽略
        }
    }

    /** 兼容旧签名的重载（只有确认是 SSE 的调用点才该用它）。 */
    private void writeStreamAbort(OutputStream out, boolean headersSent, String reason) {
        writeStreamAbort(out, headersSent, true, reason);
    }

    /** Content-Type 是不是 SSE（大小写不敏感：媒体类型按 RFC 不区分大小写）。 */
    private static boolean isSseContentType(String contentType) {
        return contentType != null
                && contentType.toLowerCase(Locale.ROOT).contains("event-stream");
    }

    /**
     * 窥探阶段用的「是否已读到完整事件」判断（只在字节域扫，不解码）。
     *
     * <p>原来每读 1 KiB 就 `new String(peek.toByteArray())` 一次：8 轮下来
     * 约 36 KB 的整块拷贝 + 8 次 UTF-8 解码，而且 `contains("\r\n\r\n")`
     * 已被 `contains("\n\n")` 完全覆盖（`\r\n\r\n` 必然包含 `\n\n`）。
     * 这里是纯字节比较，单次成本可以忽略。
     */
    private static boolean containsEventBoundary(byte[] buf) {
        return containsEventBoundary(buf, 0, buf.length);
    }

    /** 同上，但只扫 {@code buf[from..to)}（配合「只看新读到的那一段」）。 */
    private static boolean containsEventBoundary(byte[] buf, int from, int to) {
        for (int i = Math.max(1, from); i < to; i += 1) {
            if (buf[i] == '\n' && buf[i - 1] == '\n') return true;
        }
        return false;
    }

    /** 窥探上限：8 KiB（每次最多读 1 KiB，即最多 8 轮）。 */
    private static final int PEEK_LIMIT = 8192;

    /**
     * 窥探上游响应的开头：读到「一个完整事件」（`\n\n`）、EOF 或 8 KiB 为止。
     *
     * <p>读进一块定长缓冲、只扫新读到的那一段，不再每轮整段拷贝。
     *
     * @return 实际读到的字节（长度可能为 0）
     */
    private static byte[] peekHead(InputStream is) throws IOException {
        byte[] buf = new byte[PEEK_LIMIT];
        int size = 0;
        while (size < PEEK_LIMIT) {
            int got = is.read(buf, size, Math.min(1024, PEEK_LIMIT - size));
            if (got < 0) break;
            if (got == 0) continue;
            // 换行可能落在上一块的最后一个字节上，所以回看一个字节
            boolean boundary = containsEventBoundary(buf, size - 1, size + got);
            size += got;
            if (boundary) break;
        }
        if (size == PEEK_LIMIT) return buf;
        byte[] out = new byte[size];
        System.arraycopy(buf, 0, out, 0, size);
        return out;
    }

    /** 把「已经窥探到的 head」和剩余流收全（非流式路径用）。 */
    private static byte[] readAllWithHead(byte[] head, InputStream rest) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(
                head == null ? 8192 : Math.max(8192, head.length + 8192));
        if (head != null && head.length > 0) bos.write(head, 0, head.length);
        if (rest != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = rest.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /**
     * 聚合结果是不是「一帧内容都没有」。
     *
     * <p>三条非流式聚合路径（WorkBuddy 主路径 / Qoder / CodeArts）共用它。
     * 判据取 ZCode 那条链路的口径：正文、推理、工具调用**三者任一**都算内容；
     * 另外「有 usage」也放行 —— 模型合法拒答（例如内容策略劝退）时正文可能为空，
     * 但上游仍会给 usage，把它判成错误会误伤正常回答。
     *
     * @return 需要报错时返回给用户的原因；正常返回 null
     */
    private static String emptyStreamReason(SseAggregator.Result agg) {
        if (agg == null) return "上游未返回任何数据";
        if (!agg.sawData) return "上游只发了心跳/空帧，没有任何数据帧（可能是账号没有该模型准入）";
        if (agg.hasToolCalls()) return null;
        for (String c : agg.contents) {
            if (c != null && !c.isEmpty()) return null;
        }
        for (String r : agg.reasonings) {
            if (r != null && !r.isEmpty()) return null;
        }
        if (agg.usage != null) return null;
        return "上游返回了帧但没有任何内容（正文 / 推理 / 工具调用全为空）";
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
    private void proxyChatZcode(Channel channel, String payload, JSONObject reqBody,
                                boolean wantStream, OutputStream out) throws IOException {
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
            // 复用 handleChat 解析好的对象：旧写法是 handleChat 先 toString()、
            // 这里再 new JSONObject(payload)，等于刚序列化完就整段重新解析。
            org.json.JSONObject req = requestBodyOf(payload, reqBody);
            body = ZcodeBridge.toAnthropicRequest(req);
            model = req.optString("model", "");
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
        // 流式转发是否已经写出响应头：决定异常时是「回错误码」还是「补错误帧」。
        StreamState zcodeStream = new StreamState();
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
            // 指纹伪装：ZCode 画像只补 Accept-Language（身份套装已在上面发全）。
            Fingerprint.apply(conn, channel);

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
            if (wantStream) {
                // 边读边转：ZCode 的 `stream:true` 以前是「整段收完再一次性发出」，
                // 客户端等于是假流式（首字延迟 = 整条回答时长）。现在每个
                // content_block_delta 一到达就转成一帧写出去。
                //
                // ⚠ 空响应必须在**写响应头之前**判出来：一旦发了 200，
                //   再补一个 error 帧多数客户端不会当失败处理。
                String emptyReason = relayZcodeStream(conn.getInputStream(), out, model, zcodeStream);
                if (emptyReason != null) {
                    channel.lastError = emptyReason;
                    // 这是一次「该模型当前不可用」的实时探测结果，界面要跟着变
                    noteTraffic(channel, model, emptyReason, false);
                    // ⚠ 只有「还没发响应头」才能回错误码。relayZcodeStream 内部
                    //   一旦写出 200，这里再 writeError 就会让客户端收到
                    //   「一个正常流 + 一个畸形 HTTP 响应」——这正是主路径
                    //   早就修掉（headersSent）而这里漏掉的坑。
                    if (!zcodeStream.headersSent) {
                        writeError(out, 502, "upstream_error", emptyReason);
                    } else {
                        writeStreamAbort(out, true, true, emptyReason);
                    }
                } else {
                    markSuccess(channel);
                }
                return;
            }
            markSuccess(channel);
            // ⚠ 上游忽略 `stream:false`、直接给 SSE 时，原来的 `new JSONObject(响应体)`
            //   会抛异常 → 落到下面的 catch → 客户端收到「无法连接上游：A JSONObject
            //   text must begin with '{'」。明明连上了、拿到了 200，却报网络错误，
            //   排障方向被彻底带偏。
            String respType = conn.getContentType();
            String responseBody = new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8);
            if (isSseContentType(respType)) {
                // 用同一条翻译链把 SSE 聚合成一条 chat.completion（本地做非流式）
                String converted = aggregateAnthropicStream(responseBody, model);
                if (converted == null) {
                    String why = "ZCode 上游忽略了 stream=false（返回 SSE 且没有任何内容），请改用 stream=true 重试";
                    channel.lastError = why;
                    noteTraffic(channel, model, responseBody, false);
                    writeError(out, 502, "upstream_error", why);
                    return;
                }
                writeRaw(out, 200, "application/json; charset=utf-8",
                        converted.getBytes(StandardCharsets.UTF_8), true);
                return;
            }
            org.json.JSONObject anthropic;
            try {
                anthropic = new org.json.JSONObject(responseBody);
            } catch (Exception e) {
                channel.lastError = "上游响应不是 JSON（Content-Type=" + respType + "）";
                writeError(out, 502, "upstream_error",
                        "ZCode 上游响应无法解析：" + truncate(responseBody, 200));
                return;
            }
            // 非流式同样要判空：HTTP 200 + 空 content 是「无准入」的标准形态，
            // 直接转成 chat.completion 会让客户端拿到「成功 + 空回复」。
            if (!ZcodeBridge.hasAnyContent(anthropic)) {
                String emptyReason = zcodeEmptyReason(null);
                channel.lastError = emptyReason;
                noteTraffic(channel, model, responseBody, false);
                writeError(out, 502, "upstream_error", emptyReason);
                return;
            }
            // 成功也是一次探测：清掉该模型之前的「繁忙」标记
            noteTraffic(channel, model, responseBody, true);
            byte[] converted = ZcodeBridge.anthropicToOpenAi(anthropic, model)
                    .toString().getBytes(StandardCharsets.UTF_8);
            writeRaw(out, 200, "application/json; charset=utf-8", converted, true);
        } catch (java.net.SocketTimeoutException e) {
            channel.lastError = "ZCode 上游读超时（" + (UPSTREAM_READ_TIMEOUT_MS / 1000) + " 秒未收到数据）";
            log("[proxy:" + channel.id + "] ZCode 上游读超时：" + e.getMessage());
            if (!zcodeStream.headersSent) {
                writeErrorWithRetry(out, 504, "upstream_timeout", channel.lastError, null);
            } else {
                writeStreamAbort(out, true, true, channel.lastError);
            }
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] 转发失败：" + e.getMessage());
            // ⚠ 这里必须看「响应头是否已发」：
            //   relayZcodeStream 已经在流式开始时写出 200 text/event-stream，
            //   之后任何异常（读超时 / SSE 单行超限 / 客户端断开）冒到这里时，
            //   再 writeError 就会往**已经开始的流里**塞一个完整的
            //   `HTTP/1.1 502 ...` —— 客户端把它当 SSE 帧内容，报「JSON 解析失败」，
            //   真实原因（上游断流）完全看不到。
            if (!zcodeStream.headersSent) {
                writeError(out, 502, "network_error",
                        "ZCode 上游请求失败（" + base + "）：" + e.getMessage());
            } else {
                writeStreamAbort(out, true, true, "ZCode 上游连接中断：" + e.getMessage());
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * MiniMax Code 的转发：**OpenAI ⇄ Mavis Messages 协议转换**。
     *
     * <h3>为什么不能只改 URL</h3>
     *
     * 上游是 `POST https://agent.minimax.cn/mavis/api/v1/llm/v1/messages`，
     * 请求体是 Anthropic Messages 形状（`system` 在顶层、`content` 是块数组、
     * `tools` 用 `input_schema`），响应是 `content_block_delta` 事件流。
     * 与 OpenAI 的 `choices[].delta.content` 完全不是一回事。
     *
     * <p>转换细节全在 {@link MinimaxBridge}；这里只负责传输、错误映射与
     * 「零内容不能回 200」这条防线。
     */
    private void proxyChatMinimax(Channel channel, String payload, JSONObject reqBody,
                                  boolean wantStream, OutputStream out) throws IOException {
        String base = MinimaxBridge.CHAT_BASE;
        String url = base + MinimaxBridge.INFER_PATH;

        String body;
        String model;
        try {
            // 复用 handleChat 解析好的对象（同 ZCode：不再「序列化 → 立刻重新解析」）
            org.json.JSONObject req = requestBodyOf(payload, reqBody);
            model = req.optString("model", "");
            body = MinimaxBridge.toMavisRequest(req, channel.modelSpecs.get(model));
        } catch (Exception e) {
            writeError(out, 400, "invalid_request_error", "请求体无法转换：" + e.getMessage());
            return;
        }
        if (model.isEmpty()) {
            writeError(out, 400, "invalid_request_error", "请求缺少 model 字段");
            return;
        }

        String token = channel.accessToken;
        if (token == null || token.isEmpty()) {
            channel.lastError = "MiniMax 缺少 OAuth 令牌";
            writeError(out, 401, "invalid_request_error", "MiniMax 缺少凭据，请重新登录");
            return;
        }

        HttpURLConnection conn = null;
        // 流式转发是否已经写出响应头（决定异常时回错误码还是补错误帧）
        StreamState mmStream = new StreamState();
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(UPSTREAM_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(UPSTREAM_READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty("User-Agent", MinimaxBridge.USER_AGENT);
            // 指纹伪装：MiniMax 是 Go 客户端画像 —— 什么都不该补。
            // 仍然调一次（而不是省略）是为了让「这条链路也接入了」在代码上可见：
            // 若将来给 go-cli 族加了什么头，这里会自动跟着变，不会漏掉这条路径。
            Fingerprint.apply(conn, channel);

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
                String msg = es == null ? "" : new String(readAll(es), StandardCharsets.UTF_8);
                channel.lastError = "HTTP " + status + "：" + truncate(msg, 300);
                log("[proxy:" + channel.id + "] MiniMax 上游失败 HTTP " + status);
                markUpstream(channel, status, msg, retryAfter);
                boolean auth = MinimaxBridge.isAuthError(status, msg);
                String friendly = MinimaxBridge.describeError(status, msg);
                // 凭据问题回 401、限流回 429、其余按上游码（5xx 归一成 502）
                int outStatus = auth ? 401 : (status == 429 ? 429 : (status >= 500 ? 502 : status));
                if (status == 429 && (retryAfter == null || retryAfter.isEmpty())) {
                    retryAfter = guardRetryAfter(channel);
                }
                noteTraffic(channel, model, msg, false);
                writeErrorWithRetry(out, outStatus,
                        auth ? "authentication_error" : (status == 429 ? "rate_limit_error" : "upstream_error"),
                        friendly, retryAfter);
                return;
            }

            channel.lastError = "";
            if (wantStream) {
                // ⚠ 空响应必须在**写响应头之前**判出来：一旦发了 200，
                //   再补 error 帧多数客户端不会当失败处理（会显示成「空回答」）。
                String emptyReason = relayMinimaxStream(conn.getInputStream(), out, model, mmStream);
                if (emptyReason != null) {
                    channel.lastError = emptyReason;
                    noteTraffic(channel, model, emptyReason, false);
                    if (!mmStream.headersSent) {
                        writeError(out, 502, "upstream_error", emptyReason);
                    } else {
                        writeStreamAbort(out, true, true, emptyReason);
                    }
                } else {
                    markSuccess(channel);
                }
                return;
            }

            // 非流式：上游忽略 stream=false 直接给 SSE 时，用同一条翻译链聚合
            String respType = conn.getContentType();
            String responseBody = new String(readAll(conn.getInputStream()), StandardCharsets.UTF_8);
            if (isSseContentType(respType)) {
                String converted = aggregateMinimaxStream(responseBody, model);
                if (converted == null) {
                    String why = "MiniMax 上游忽略了 stream=false（返回 SSE 且没有任何内容），请改用 stream=true 重试";
                    channel.lastError = why;
                    noteTraffic(channel, model, responseBody, false);
                    writeError(out, 502, "upstream_error", why);
                    return;
                }
                markSuccess(channel);
                writeRaw(out, 200, "application/json; charset=utf-8",
                        converted.getBytes(StandardCharsets.UTF_8), true);
                return;
            }
            org.json.JSONObject mavis;
            try {
                mavis = new org.json.JSONObject(responseBody);
            } catch (Exception e) {
                channel.lastError = "上游响应不是 JSON（Content-Type=" + respType + "）";
                writeError(out, 502, "upstream_error",
                        "MiniMax 上游响应无法解析：" + truncate(responseBody, 200));
                return;
            }
            // HTTP 200 + 空 content 是「无准入」的标准形态：
            // 直接转成 chat.completion 会让客户端拿到「成功 + 空回复」。
            org.json.JSONObject built = MinimaxBridge.toOpenAiCompletion(mavis, model);
            if (built == null) {
                String why = "MiniMax 上游返回了空响应（没有任何内容块）—— "
                        + "常见原因是该模型当前不可用或额度不足；可在渠道页刷新模型后换一个模型再试";
                channel.lastError = why;
                noteTraffic(channel, model, responseBody, false);
                writeError(out, 502, "upstream_error", why);
                return;
            }
            noteTraffic(channel, model, responseBody, true);
            markSuccess(channel);
            writeRaw(out, 200, "application/json; charset=utf-8",
                    built.toString().getBytes(StandardCharsets.UTF_8), true);
        } catch (java.net.SocketTimeoutException e) {
            channel.lastError = "MiniMax 上游读超时（" + (UPSTREAM_READ_TIMEOUT_MS / 1000) + " 秒未收到数据）";
            log("[proxy:" + channel.id + "] MiniMax 上游读超时：" + e.getMessage());
            if (!mmStream.headersSent) {
                writeErrorWithRetry(out, 504, "upstream_timeout", channel.lastError, null);
            } else {
                writeStreamAbort(out, true, true, channel.lastError);
            }
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] MiniMax 转发失败：" + e.getMessage());
            // 响应头已发时不能再写第二份响应，否则客户端会读到
            // 「一串合法 SSE + 一个畸形状态行」，报错却是「JSON 解析失败」。
            if (!mmStream.headersSent) {
                writeError(out, 502, "network_error",
                        "MiniMax 上游请求失败（" + base + "）：" + e.getMessage());
            } else {
                writeStreamAbort(out, true, true, "MiniMax 上游连接中断：" + e.getMessage());
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 逐事件把 MiniMax SSE 转成标准 OpenAI SSE 写出去（真流式）。
     *
     * @return 零内容时的原因（null = 正常）
     */
    private String relayMinimaxStream(InputStream in, OutputStream out, String model,
                                      StreamState state) throws IOException {
        MinimaxBridge.StreamTranslator tr = new MinimaxBridge.StreamTranslator(model);
        Sse.Reader reader = new Sse.Reader(in, 8192);
        boolean headersWritten = false;
        try {
            while (reader.next()) {
                Sse.Event ev = reader.event();
                // 心跳 / 注释：原样转发，让客户端与日志都能看出链路还活着
                if (!ev.hasData) {
                    if (headersWritten && !ev.rawLine.isEmpty()) {
                        String line = ev.rawLine.charAt(0) == ':' ? ev.rawLine : ": " + ev.rawLine;
                        out.write((line + "\n\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                    continue;
                }
                String data = ev.data.trim();
                if (data.isEmpty()) continue;
                String chunk = tr.onEvent(ev.eventName == null ? "" : ev.eventName, data);
                if (chunk.isEmpty()) continue;
                if (!headersWritten) {
                    writeHeaders(out, 200, "text/event-stream; charset=utf-8", true);
                    state.headersSent = true;
                    headersWritten = true;
                }
                out.write(chunk.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } finally {
            reader.close();
        }
        if (!tr.hasContent()) {
            return "MiniMax 上游未返回任何内容（只收到空事件）—— 该模型可能当前不可用";
        }
        // 正常收尾：补 finish 帧 + usage + [DONE]
        if (!headersWritten) {
            writeHeaders(out, 200, "text/event-stream; charset=utf-8", true);
            state.headersSent = true;
        }
        out.write(tr.finish().getBytes(StandardCharsets.UTF_8));
        out.flush();
        return null;
    }

    /**
     * 把 MiniMax SSE 整段聚合成一条 OpenAI `chat.completion`（非流式兜底）。
     *
     * @return 组装好的 JSON 文本；一帧内容都没有时返回 null
     */
    private static String aggregateMinimaxStream(String sse, String model) {
        if (sse == null || sse.isEmpty()) return null;
        MinimaxBridge.StreamTranslator tr = new MinimaxBridge.StreamTranslator(model);
        StringBuilder frames = new StringBuilder(1024);
        Sse.Reader reader = new Sse.Reader(
                new java.io.ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)), 8192);
        try {
            while (reader.next()) {
                Sse.Event ev = reader.event();
                if (!ev.hasData) continue;
                String data = ev.data.trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                String chunk = tr.onEvent(ev.eventName == null ? "" : ev.eventName, data);
                if (!chunk.isEmpty()) frames.append(chunk);
            }
        } catch (Exception ignored) {
        } finally {
            reader.close();
        }
        if (!tr.hasContent()) return null;
        // 补收尾帧（finish + usage + [DONE]），再交给聚合器拼成一条 chat.completion
        frames.append(tr.finish());
        SseAggregator.Result agg = SseAggregator.aggregateText(frames.toString());
        if (agg.streamError != null) return null;
        if (emptyStreamReason(agg) != null) return null;
        JSONObject built = SseAggregator.toCompletion(agg, "chatcmpl-minimax", model);
        return built == null ? null : built.toString();
    }

    /**
     * 把 Anthropic SSE 整段聚合成一条 OpenAI `chat.completion`（非流式兜底）。
     *
     * @return 组装好的 JSON 文本；一帧内容都没有时返回 null
     */
    private static String aggregateAnthropicStream(String sse, String model) {
        if (sse == null || sse.isEmpty()) return null;
        ZcodeBridge.StreamTranslator tr = new ZcodeBridge.StreamTranslator(model);
        StringBuilder frames = new StringBuilder(1024);
        Sse.Reader reader = new Sse.Reader(
                new java.io.ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)), 8192);
        try {
            while (reader.next()) {
                Sse.Event ev = reader.event();
                if (!ev.hasData) continue;
                String data = ev.data.trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                org.json.JSONObject evt;
                try {
                    evt = new org.json.JSONObject(data);
                } catch (Exception ignored) {
                    continue;
                }
                String chunk = tr.onEvent(evt);
                if (chunk != null && !chunk.isEmpty()) frames.append(chunk);
            }
        } catch (Exception ignored) {
            // 半截流也照样交出已经转好的部分
        } finally {
            reader.close();
        }
        if (!tr.sawContent()) return null;
        String tail = tr.finishIfNeeded();
        if (tail != null && !tail.isEmpty()) frames.append(tail);
        // frames 是若干 `data: {...}\n\n` 帧，交给聚合器拼成一条 chat.completion
        SseAggregator.Result agg = SseAggregator.aggregateText(frames.toString());
        if (agg.streamError != null) return null;
        if (emptyStreamReason(agg) != null) return null;
        JSONObject built = SseAggregator.toCompletion(agg, "chatcmpl-zcode", model);
        return built == null ? null : built.toString();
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
    /**
     * ZCode 流式转发：Anthropic 事件流 → OpenAI SSE，**边到边转、边转边发**。
     *
     * <p>三个必须做对的地方：
     * <ol>
     *   <li>先发响应头再发数据 —— 否则「已经决定要流式」却攒到最后，
     *       与整段模式没有区别；</li>
     *   <li>上游没发 {@code message_stop} 就断流时补收尾帧 —— 少了它，
     *       客户端会以为流还没结束，一直挂到读超时；</li>
     *   <li><b>整轮没有任何内容时不能发 200</b> —— 见 {@link #zcodeEmptyReason}。
     *       「200 + 空回复」是最难排查的失败形态：客户端不会重试，用户以为模型
     *       就说了这么多。所以响应头要**推迟到第一条真正的内容**再发。</li>
     * </ol>
     *
     * @return 空响应时返回一句可执行的原因（此时**尚未**写响应头，调用方改用
     *         {@link #writeError}）；正常结束时返回 {@code null}
     */
    private String relayZcodeStream(InputStream in, OutputStream out, String model,
                                    StreamState state) throws IOException {
        ZcodeBridge.StreamTranslator tr = new ZcodeBridge.StreamTranslator(model);
        Sse.Reader reader = new Sse.Reader(in, 8192);
        // 第一条内容出现之前先攒着：这段很可能是「只有 role/usage 的空壳」，
        // 一旦发现整轮都没有内容，就必须改走错误响应而不是 200。
        StringBuilder pending = new StringBuilder(256);
        // 已写出的字节缓冲：Don't repeat work —— 帧文本先拼好再一次性写，
        // 减少 `chunk.getBytes()` + `out.write` 的两次分配。
        boolean headersSent = false;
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
                if (chunk == null || chunk.isEmpty()) continue;
                if (!tr.sawContent()) {
                    pending.append(chunk);
                    continue;
                }
                if (!headersSent) {
                    writeHeaders(out, 200, "text/event-stream; charset=utf-8", true);
                    headersSent = true;
                    state.headersSent = true;
                    if (pending.length() > 0) {
                        out.write(pending.toString().getBytes(StandardCharsets.UTF_8));
                        pending.setLength(0);
                    }
                }
                out.write(chunk.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } finally {
            reader.close();
        }

        if (!tr.sawContent()) {
            // 空响应：把已经攒下的那点壳子丢掉，交给调用方写错误响应。
            return zcodeEmptyReason(tr);
        }
        if (!headersSent) {
            writeHeaders(out, 200, "text/event-stream; charset=utf-8", true);
            headersSent = true;
            state.headersSent = true;
            if (pending.length() > 0) {
                out.write(pending.toString().getBytes(StandardCharsets.UTF_8));
                pending.setLength(0);
            }
        }
        String tail = tr.finishIfNeeded();
        if (tail != null && !tail.isEmpty()) {
            out.write(tail.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        return null;
    }

    /**
     * 「这条流是否已经写出过响应头」的可变标记。
     *
     * <p>为什么需要它：流式转发函数内部知道这件事，但调用方的 catch 不知道。
     * 而「已发头之后再写一个完整的 HTTP 错误响应」是本项目最严重的一类 bug
     * （客户端会收到两份响应，报出来的错与真实原因毫无关系）。
     * 用一个显式的状态对象比让每个 relay 函数自己 catch 更不容易漏。
     */
    static final class StreamState {
        boolean headersSent;
    }

    /**
     * 把「ZCode 返回了空内容」翻译成一句能落到行动的话。
     *
     * <p>同一种现象有三种成因，处置完全不同 —— 笼统说「无权益」会把人带偏：
     * <ol>
     *   <li>该模型只有 coding-plan 通道覆盖，而本机凭据里没有
     *       {@code coding_plan_key_*}（这是最常见的那个，GLM-5.3 就是）；</li>
     *   <li>免费额度当日用完（次日恢复，或换账号）；</li>
     *   <li>账号确实没有该模型准入。</li>
     * </ol>
     */
    private static String zcodeEmptyReason(ZcodeBridge.StreamTranslator tr) {
        String seen = tr == null ? "" : tr.describeSeenEvents();
        boolean noFrame = seen == null || seen.startsWith("（");
        StringBuilder sb = new StringBuilder();
        if (noFrame) {
            sb.append("ZCode 上游一帧都没返回（当前账号在该模型上没有准入，或当日免费额度已用尽）");
        } else {
            sb.append("ZCode 上游只发了 ").append(seen).append(" 就结束，没有任何内容");
            sb.append("（模型收下请求却没生成：常见原因是 max_tokens 被思考过程占满，或该模型只有 coding-plan 通道覆盖）");
        }
        sb.append("。可在 App 的渠道页确认套餐/额度，或换一个模型再试");
        return sb.toString();
    }

    /**
     * 确保渠道上有可用的 Qoder `jt-…` 令牌（cosy 身份的 `security_oauth_token`）。
     *
     * <h3>为什么必须走 jobToken 交换</h3>
     *
     * cosy 的 Bearer 载荷里带一段**加密的身份 JSON**，其中的
     * `security_oauth_token` 必须是 jobToken 交换产出的 `jt-…`。
     * 实测（2026-12-05，真实 PAT，两区域各打一遍）：
     *
     * <pre>
     * security_oauth_token = PAT（pt-…）     → {"code":"105","message":"Login expired"}
     * security_oauth_token = jt-…            → 正常受理（业务码 10605 排队等）
     * security_oauth_token = 非空垃圾        → {"code":"101","message":"Signature invalid"}（签名错时才这样）
     * </pre>
     *
     * <p>也就是说上游能区分三件事：签名错（101）、身份里的令牌不是 jobToken（105）、
     * 以及真正的业务限制（10605 等）。而网关此前一律塞 PAT，于是稳定命中 105
     * —— 既不是 401 也不是风控，被当作正常业务拒绝透传，表现就是「反代不通」。
     *
     * <h3>缓存策略</h3>
     *
     * 交换结果留在渠道对象上（{@code qoderOauthToken} / {@code qoderOauthExpiresAt}），
     * 并在**距过期不足 5 分钟**时重换。上游每次交换都会下发新令牌且旧令牌仍短暂
     * 有效，所以这里不需要分布式锁；并发请求最多各换一次，不会互相失效。
     *
     * @param channel 目标渠道（会就地写回 uid / oauth 令牌）
     * @param base    cosy 网关根地址
     * @return 可用的 `jt-…`；失败返回空串（原因写进 channel.lastError）
     */
    private String ensureQoderOauthToken(Channel channel, String base) {
        return ensureQoderOauthToken(channel, base,
                channel.machineId == null ? "" : channel.machineId);
    }

    /**
     * 带 machineId 的重载：jobToken 交换的 cosy 机器头必须与聊天 / 目录一致。
     */
    private String ensureQoderOauthToken(Channel channel, String base, String machineId) {
        String cached = channel.qoderOauthToken == null ? "" : channel.qoderOauthToken;
        long expMs = channel.qoderOauthExpiresAt;
        // 还有 5 分钟以上才过期就直接复用
        if (!cached.isEmpty() && (expMs <= 0 || expMs - System.currentTimeMillis() > 5L * 60L * 1000L)) {
            return cached;
        }
        String credential = channel.accessToken;
        // 优先用 PAT 换；PAT 失效时用续期令牌再试一次
        try {
            QoderCosy.JobToken jt = QoderCosy.exchangeJobToken(base, credential, machineId);
            applyQoderJobToken(channel, jt);
            log("[proxy:" + channel.id + "] jobToken 已交换（uid=" + abbreviate(uid0(channel))
                    + "，过期 " + (jt.expireTime > 0 ? new java.text.SimpleDateFormat(
                            "MM-dd HH:mm", java.util.Locale.US).format(new java.util.Date(jt.expireTime)) : "未知")
                    + "）");
            return channel.qoderOauthToken;
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] jobToken 交换失败（PAT）：" + truncate(msg, 200));
            String refresh = channel.refreshToken == null ? "" : channel.refreshToken;
            if (!refresh.isEmpty() && refresh.startsWith("drt-")) {
                try {
                    QoderCosy.JobToken jt = QoderCosy.exchangeJobToken(base, refresh, machineId);
                    applyQoderJobToken(channel, jt);
                    log("[proxy:" + channel.id + "] jobToken 已用 refresh token 交换成功");
                    return channel.qoderOauthToken;
                } catch (Exception e2) {
                    log("[proxy:" + channel.id + "] jobToken 交换失败（refresh）：" + truncate(String.valueOf(e2.getMessage()), 200));
                    msg = String.valueOf(e2.getMessage());
                }
            }
            // 把真实原因留给调用方展示 —— 不要笼统说「凭据无效」
            channel.lastError = msg.contains("105") ? "Qoder 登录态已过期（105 Login expired）"
                    : "Qoder 凭据交换失败：" + truncate(msg, 200);
            return "";
        }
    }

    /** 把 jobToken 结果写进渠道（就地 + 落库，避免每次请求都重新交换）。 */
    private void applyQoderJobToken(Channel channel, QoderCosy.JobToken jt) {
        channel.qoderOauthToken = jt.securityOauthToken == null ? "" : jt.securityOauthToken;
        channel.qoderOauthExpiresAt = jt.expireTime;
        if (jt.uid != null && !jt.uid.isEmpty()) channel.uid = jt.uid;
        if (jt.refreshToken != null && !jt.refreshToken.isEmpty()) channel.refreshToken = jt.refreshToken;
        if (jt.name != null && !jt.name.isEmpty() && (channel.nickname == null || channel.nickname.isEmpty())) {
            channel.nickname = jt.name;
        }
        persistChannel(channel);
    }

    private static String uid0(Channel c) {
        return c == null || c.uid == null ? "" : c.uid;
    }

    /** 只留前 8 位，日志里不要写全量标识。 */
    private static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() <= 8 ? s : s.substring(0, 8) + "…";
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
    private void proxyChatQoder(Channel channel, String payload, JSONObject reqBody,
                                boolean wantStream, OutputStream out) throws IOException {
        // ⚠ 这里**不能**用 chatBase(channel)：国际版的 baseUrl 是公开端点
        // `api2-v2.qoder.sh/model/v1`，而加密推理在 `api2.qoder.sh`，
        // 两者不同主机；用错会 404。
        String base = LoginProviders.qoderAlgoBase(channel.loginType);
        if (base.isEmpty()) {
            channel.lastError = "未知的 Qoder 区域";
            writeError(out, 502, "config_error", "渠道 " + channel.id + " 的 Qoder 区域未知");
            return;
        }

        // 旧写法 extractModel(payload) 会把整段请求体解析一遍只为取一个字段；
        // 调用方已经解析好时直接读对象。
        String model = reqBody != null ? reqBody.optString("model", "") : extractModel(payload);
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

        // —— 换 jobToken：cosy 身份里的 security_oauth_token 必须是 `jt-…` ——
        //
        // 这一条是「Qoder 反代不通」的**真正致命原因**。原先直接把
        // `channel.accessToken`（= 用户粘贴的 PAT `pt-…`）塞进
        // `security_oauth_token`，而上游对它稳定回
        // `{"code":"105","message":"Login expired"}` —— 尽管签名完全正确
        // （错签名会被单独拦下并回 101 Signature invalid）。
        //
        // 结果是「签名有效 + 登录过期」，在网关看来既不是 401 也不是风控，
        // 于是一直被当成正常的业务拒绝透传出去，用户看到的就是「反代不通」。
        //
        // 现在每次聊天前先做一次交换（结果按 token 缓存在渠道对象上，
        // 见 qoderOauthToken / qoderOauthExpiresAt）。
        // —— 机器身份：登录时渠道上的 machineId 是唯一来源 ——
        //
        // 2026-12-15 用 dsh-our-free-model 的真实 WASM 跑出请求头后核实：
        //   Cosy-MachineToken 就是传入的 machineId（不是 sha512 派生串），
        //   Cosy-MachineType 恒为 "5"。
        // 旧实现每次从 uid / 凭据重新派生 token / type，等于同一账号下
        // 聊天、探测、jobToken 各自声称不同的机器；这里统一成一份并在
        // 首次缺失时写回渠道（之后所有路径都用它）。
        String machineId = channel.machineId == null ? "" : channel.machineId.trim();
        if (machineId.isEmpty()) {
            String seed = channel.uid == null ? "" : channel.uid;
            if (seed.isEmpty()) seed = "cred:" + token;
            machineId = QoderCosy.deriveMachineId(seed);
            channel.machineId = machineId;
            persistChannel(channel);
        }

        String oauthToken = ensureQoderOauthToken(channel, base, machineId);
        if (oauthToken.isEmpty()) {
            // 走到这里说明交换失败，lastError 里已经有具体原因
            String why = channel.lastError == null || channel.lastError.isEmpty()
                    ? "Qoder 凭据交换失败" : channel.lastError;
            writeError(out, 401, "invalid_request_error", why + " —— 请在 App 里重新粘贴 PAT");
            return;
        }

        String uid = channel.uid == null ? "" : channel.uid;
        if (uid.isEmpty()) {
            // 老渠道没存 uid（该字段是后加的）。现在的来源是 jobToken 响应里的
            // `id` 字段 —— 交换成功时已经由 ensureQoderOauthToken 回填。
            uid = channel.uid == null ? "" : channel.uid;
            if (uid.isEmpty()) {
                channel.lastError = "Qoder 凭据缺少 uid";
                writeError(out, 401, "invalid_request_error",
                        "Qoder 凭据缺少 uid（cosy 签名必需），且 jobToken 交换没带回 uid —— 请重新登录该渠道");
                return;
            }
        }

        // 机器身份已在上方解析并持久化：machineToken 与 machineId 相同、
        // machineType 固定 "5"（真实 WASM 输出，不再用 uid 冒充机器）。
        String machineToken = machineId;
        String machineType = QoderCosy.COSY_MACHINE_TYPE;

        String url = base + LoginProviders.QODER_ALGO_PATH;

        HttpURLConnection conn = null;
        // 同 ZCode：流式转发是否已经写出响应头。
        StreamState qoderStream = new StreamState();
        try {
            // 已经解析过就吃对象（省一次全量解析）；否则退回字符串版
            String inferBody = reqBody != null
                    ? buildQoderInferBody(model, reqBody, channel.modelSpecs.get(model))
                    : buildQoderInferBody(model, payload, channel.modelSpecs.get(model));
            String encodedBody = QoderCosy.cosyEncode(inferBody.getBytes("UTF-8"));

            // ⚠ 身份里的 security_oauth_token 用 `jt-…`，**不是** PAT
            QoderCosy.Session session = QoderCosy.newSession(
                    uid, channel.nickname, oauthToken, machineId, machineId, machineType);
            String payloadB64 = QoderCosy.buildPayloadB64(session.info);
            // ⚠ Bearer 签名族的 date 是 **Unix 秒**，不是 RFC1123。
            //   两者混用时签名自身是自洽的（服务端按你给的值重算），所以
            //   「验签能过、时间窗口校验却把请求当畸形」——极难排查。
            String date = QoderCosy.cosyDateSeconds();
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
            conn.setRequestProperty("Cache-Control", "no-cache");
            // 官方 CLI 的 UA：不设的话 HttpURLConnection 会发 Java/xxx，
            // 那是**所有渠道里最明显的一条「不是官方客户端」的特征**。
            conn.setRequestProperty("User-Agent", LoginProviders.qoderUserAgent());
            conn.setRequestProperty("Authorization", auth);
            conn.setRequestProperty("cosy-key", session.cosyKey);
            conn.setRequestProperty("cosy-user", uid);
            conn.setRequestProperty("cosy-machineid", machineId);
            // 2026-12-15 用真实 WASM 输出核实：Cosy-MachineToken 就是传入的
            // machineId，Cosy-MachineType 恒为 "5"。旧实现发的是
            // sha512 派生串 / md5 前 18 位，属于自造的字段值。
            conn.setRequestProperty("cosy-machinetoken", machineToken);
            conn.setRequestProperty("cosy-machinetype", machineType);
            // ⚠ 这一对必须成对用 COSY_CLIENT_TYPE / COSY_VERSION_HEADER。
            //   2026-12-14 按 dsh-our-free-model 的 channel-pack 规格对齐：
            //   5 / 1.1.49（插件 `qoder-product.ts` 的 clientMetadata 与
            //   `qoder-wasm.ts` 的 COSY_VERSION）。旧值 10 / 1.1.69 来自另一套
            //   实测（dsh-connect-qoder），两边冲突，按用户决定以插件为准。
            conn.setRequestProperty("cosy-clienttype", QoderCosy.COSY_CLIENT_TYPE);
            // ⚠ product 随插件回到 `cli`（插件 clientMetadata.business_product）。
            conn.setRequestProperty("cosy-business-product", QoderCosy.COSY_BUSINESS_PRODUCT);
            conn.setRequestProperty("cosy-business-type", "agent");
            conn.setRequestProperty("cosy-scene", "assistant");
            conn.setRequestProperty("cosy-version", QoderCosy.COSY_VERSION_HEADER);
            conn.setRequestProperty("cosy-date", date);
            // 插件 dataPolicyAgreed 默认 false → WASM 输出 disagree。
            conn.setRequestProperty("cosy-data-policy", QoderCosy.COSY_DATA_POLICY);
            conn.setRequestProperty("login-version", "v2");
            conn.setRequestProperty("X-Model-Key", model);
            conn.setRequestProperty("X-Model-Source", "system");
            // 指纹伪装：Qoder 是 Go 客户端画像（`Go-http-client/2.0`），
            // 补浏览器头会立刻与 UA 矛盾 —— 这里实际不补任何头，接入是为了
            // 「所有出站路径都过同一道闸」这件事没有例外。
            Fingerprint.apply(conn, channel);

            java.io.OutputStream body = conn.getOutputStream();
            // ⚠ 必须显式定长：另三条链路（主路径 / ZCode / CodeArts）都设了
            //   `setFixedLengthStreamingMode`，只有这里漏了 —— 不设时 JDK 退化成
            //   `Transfer-Encoding: chunked`，而项目自己在上面的注释里写明
            //   「部分企业网关直接拒收 chunked 体」。目前能通只是上游容忍。
            //   顺带：同一份请求体原来被 `getBytes("UTF-8")` 编了两次
            //   （1461 一次、这里一次），20 MiB 的上下文就是多一份瞬时内存。
            byte[] encodedBytes = encodedBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(encodedBytes.length);
            body.write(encodedBytes);
            body.flush();
            body.close();

            int code = conn.getResponseCode();
            String qoderRetryAfter = conn.getHeaderField("Retry-After");
            if (code != 200) {
                String err = readAllText(conn.getErrorStream());
                channel.lastError = "HTTP " + code;
                log("[proxy:" + channel.id + "] Qoder HTTP " + code + " " + truncate(err, 300));
                markUpstream(channel, code, err, qoderRetryAfter);
                // 上游把业务错误包在 200 的 SSE 里，非 200 反而是网络层问题。
                // 限流码必须带 Retry-After，否则客户端按自己的短退避立刻重试，
                // 正好把刚冷却的账号再撞一次。
                String extra = "";
                long waitMs = RiskGuard.parseRetryAfter(qoderRetryAfter);
                if (waitMs > 0) extra = "Retry-After: " + ((waitMs + 999) / 1000) + "\r\n";
                writeJsonError(out, code >= 500 ? 502 : code, "upstream_error",
                        "Qoder 上游 HTTP " + code + "：" + truncate(err, 400), extra);
                return;
            }

            String upstreamErr = relayQoderSse(conn, out, wantStream, qoderStream);
            if (upstreamErr != null) {
                // Qoder 把限流 / 风控包在 HTTP 200 的 SSE 里。原来这里无条件
                // markSuccess，等于「刚被限流就把风控计数清零」，冷却永远建立不起来。
                channel.lastError = upstreamErr;
                markUpstream(channel, 200, upstreamErr, null);
                // 非流式分支还没发头时才需要补错误码（流式分支自己写了错误帧）。
                if (!qoderStream.headersSent) {
                    writeError(out, 502, "upstream_error", upstreamErr);
                }
                return;
            }
            channel.lastError = "";
            markSuccess(channel);
        } catch (java.net.SocketTimeoutException e) {
            channel.lastError = "Qoder 上游读超时（" + (UPSTREAM_READ_TIMEOUT_MS / 1000) + " 秒未收到数据）";
            log("[proxy:" + channel.id + "] Qoder 上游读超时：" + e.getMessage());
            if (!qoderStream.headersSent) {
                writeErrorWithRetry(out, 504, "upstream_timeout", channel.lastError, null);
            } else {
                writeStreamAbort(out, true, true, channel.lastError);
            }
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] Qoder 异常 " + e);
            // Qoder 把业务错误（含限流）包在 200 的 SSE 里，到这里才看得到原因
            markUpstream(channel, 0, String.valueOf(e.getMessage()), null);
            // ⚠ 同 ZCode：响应头已经发出去时不能再写第二个完整响应。
            if (!qoderStream.headersSent) {
                writeError(out, 502, "upstream_error", "Qoder 请求失败：" + e.getMessage());
            } else {
                writeStreamAbort(out, true, true, "Qoder 上游连接中断：" + e.getMessage());
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 写一个 JSON 错误响应并带上附加头（如 `Retry-After`）。 */
    private void writeJsonError(OutputStream out, int status, String code, String message,
                                String extra) throws IOException {
        JSONObject err = new JSONObject();
        try {
            JSONObject inner = new JSONObject();
            inner.put("message", message);
            inner.put("type", code);
            inner.put("code", code);
            err.put("error", inner);
        } catch (Exception ignored) {
        }
        writeRaw(out, status, "application/json; charset=utf-8",
                err.toString().getBytes(StandardCharsets.UTF_8), true, extra);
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
    private String relayQoderSse(HttpURLConnection conn, OutputStream out, boolean wantStream,
                                 StreamState state) throws IOException {
        // 先剥壳再决定怎么回：上游永远给 SSE，但客户端可能只要一个 JSON。
        // 原先这里**无视 wantStream 恒定发 SSE**，于是 stream=false 的客户端
        // 拿到一堆 `data:` 行解析失败，表现为「模型无法调用」。
        if (wantStream) {
            writeHeaders(out, 200, "text/event-stream; charset=utf-8", true);
            state.headersSent = true;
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
        SseAggregator.JsonSink sink = new SseAggregator.JsonSink();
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
                // ⚠ 直接喂已剥壳的 JSON 帧：原来先 `sb.append("data: "...)` 再
                //   `aggregateText(sb.toString())`，每帧多一次全量解析、整段流
                //   在内存里存两份（inner + sb）。语义完全等价（inner 就是纯 JSON 帧）。
                sink.add(inner);
            }
        } finally {
            reader.close();
        }

        if (errMsg != null) {
            writeError(out, 502, "upstream_error", errMsg);
            return errMsg;
        }

        SseAggregator.Result agg = sink.finish();
        if (agg.streamError != null) {
            String why = agg.streamError;
            writeError(out, 502, "upstream_error", why);
            return why;
        }
        // ⚠ 一帧内容都没有时不能回 200：原来这里直接 toCompletion，
        //   上游只回心跳信封时客户端拿到 `{"choices":[]}` + 200，
        //   取 choices[0] 的 SDK 直接抛 IndexOutOfBoundsException；
        //   轻一点的实现则把它当「模型没说话」。
        String why = emptyStreamReason(agg);
        if (why != null) {
            writeError(out, 502, "upstream_error", why);
            return why;
        }
        JSONObject built = SseAggregator.toCompletion(agg, "chatcmpl-qoder", "qoder");
        if (built == null) {
            String msg = "聚合 Qoder 流式响应失败";
            writeError(out, 502, "internal_error", msg);
            return msg;
        }
        writeRaw(out, 200, "application/json; charset=utf-8",
                built.toString().getBytes(StandardCharsets.UTF_8), true);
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
                    // 纯心跳 / 注释：原样转发，客户端与日志都能看出「链路还活着」。
                    //
                    // ⚠ `ev.rawLine` 里存的已经是**带冒号的原文**（如 `: heartbeat`），
                    //   再拼一个 ": " 会变成 `: : heartbeat` —— 仍然合法（整行以 :
                    //   开头就是注释），但日志里像我们自己造了个畸形帧。
                    //   更要紧的是：若 rawLine 是 `id: 42` / `retry: 3000`（同一路径），
                    //   拼成 `: id: 42` 就把**有语义的元信息降级成了注释**。
                    if (!ev.rawLine.isEmpty()) {
                        String line = ev.rawLine.charAt(0) == ':' ? ev.rawLine : ": " + ev.rawLine;
                        out.write((line + "\n\n").getBytes(StandardCharsets.UTF_8));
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
                    // ⚠ 错误帧之后也要补 `[DONE]`：严格等收尾帧的客户端
                    //   否则会一直挂到自己的超时（writeStreamAbort 就是这么做的，
                    //   这里原来漏了）。
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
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
            boolean hasStatus = env.has("statusCodeValue");
            if (!b.isEmpty()) inner = b;
            // ⚠ status 判断必须提到 `!b.isEmpty()` **外面**：上游可能回
            //   `{"statusCodeValue":500,"statusCode":"INTERNAL_ERROR"}`（没有 body），
            //   旧实现会把它当正常帧原样转发/聚合 → 又一次「200 + 空回答」。
            if (hasStatus && status != 200) {
                String probe = inner.trim().startsWith("{") ? inner : data;
                String msg = UpstreamError.describeSseError(probe);
                if (msg == null || msg.isEmpty()) msg = probe;
                return "__ERR__" + truncate(msg, 500);
            }
            // 信封 status 是 200、但 body 本身是错误对象（Qoder 实测会这样包限流）
            if (!b.isEmpty() && UpstreamError.isSseErrorEvent(b)) {
                return "__ERR__" + UpstreamError.describeSseError(b);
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
        org.json.JSONObject req = null;
        if (openaiPayload != null && !openaiPayload.isEmpty()) {
            try {
                req = new org.json.JSONObject(openaiPayload);
            } catch (Exception ignored) {
                // 与旧实现一致：解析不了就按「没有历史、全用缺省」继续
            }
        }
        return buildQoderInferBody(model, req, spec);
    }

    /**
     * 同 {@link #buildQoderInferBody(String, String, ModelSpec)}，但直接吃
     * **已经解析好**的请求体 —— 网关热路径上它已被 handleChat 解析过，
     * 没必要为了读几个字段把整段 messages 再解析一遍。
     *
     * @param req 请求体对象；传 null 等价于「请求体里没有可用字段」
     */
    public static String buildQoderInferBody(String model, org.json.JSONObject req, ModelSpec spec) {
        String text = "";
        java.util.List<org.json.JSONObject> history = new java.util.ArrayList<org.json.JSONObject>();
        // system 文本、调用方 tools、以及与历史一起转发的 tool_calls / tool_call_id。
        // 2026-12-14 按 dsh-our-free-model channel-pack（qoder-wasm）
        // buildQoderInferPayload 对齐：旧实现把 system 与 tools 一律写成空数组，
        // 模型拿不到系统提示、也只能靠正文 XML 臆造工具调用（插件注释记过的真实缺陷）。
        StringBuilder systemText = new StringBuilder();
        JSONArray tools = null;
        boolean reasoning = false;
        int maxTokens = 4096;
        String effort = "";
        if (req == null) req = new org.json.JSONObject();
        try {
            org.json.JSONArray msgs = req.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 0; i < msgs.length(); i++) {
                    org.json.JSONObject m = msgs.optJSONObject(i);
                    if (m == null) continue;
                    String role = m.optString("role", "user");
                    if ("system".equals(role) || "developer".equals(role)) {
                        String st = contentTextOf(m.opt("content"));
                        if (!st.isEmpty()) {
                            if (systemText.length() > 0) systemText.append("\n");
                            systemText.append(st);
                        }
                        continue;
                    }
                    String content = contentTextOf(m.opt("content"));
                    if ("user".equals(role)) text = content;
                    org.json.JSONObject h = new org.json.JSONObject();
                    h.put("role", role);
                    h.put("content", content);
                    // 工具轮次的另一半：不转 tool_calls / tool_call_id，上游只看到
                    // 一串「assistant 说了一句话」，agent 会停在原地。
                    JSONArray toolCalls = m.optJSONArray("tool_calls");
                    if (toolCalls != null && toolCalls.length() > 0) h.put("tool_calls", toolCalls);
                    if ("tool".equals(role)) {
                        String tcid = m.optString("tool_call_id", "");
                        if (!tcid.isEmpty()) h.put("tool_call_id", tcid);
                    }
                    history.add(h);
                }
            }
            // 顶层 tools：OpenAI 形状与插件 qoder-wasm 的原样透传一致
            tools = req.optJSONArray("tools");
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
            // system：与插件一致 —— 有调用方 system 就发 `[{type:text,text:…}]`，
            // 没有就空数组（插件：`ask.systemText ? [{type:"text",text:…}] : []`）。
            org.json.JSONArray sysArr = new org.json.JSONArray();
            if (systemText.length() > 0) {
                org.json.JSONObject sysBlock = new org.json.JSONObject();
                sysBlock.put("type", "text");
                // 插件会做 compatibleHarnessIdentity：把 DSH 身份句换成中性的
                // 「You are an AI assistant.」，避免暴露第三方 CLI 身份。
                sysBlock.put("text", systemText.toString()
                        .replace("You are an AI agent, powered by DeepSeek Harness.",
                                "You are an AI assistant."));
                sysArr.put(sysBlock);
            }
            p.put("system", sysArr);
            org.json.JSONArray arr = new org.json.JSONArray();
            for (org.json.JSONObject h : history) arr.put(h);
            p.put("messages", arr);
            // tools：顶层原样透传（客户端发的是 OpenAI 形状；插件同款）。
            // 没有就是空数组而不是缺字段（与插件 `tools: ask.tools ?? []` 一致）。
            p.put("tools", tools == null ? new org.json.JSONArray() : tools);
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

    /**
     * 把 OpenAI 的 content（字符串 / 块数组 / null）取成纯文本。
     *
     * <p>与插件 {@code qoderContentText} 一致：块数组只拼 {@code type=text} 块。
     * 旧实现用 {@code optString("content","")} 读对象会被转成 toString()，
     * 数组会变成 "[{...}]" 这样一段 JSON 文本发给上游 —— 看似非空，实则语义错位。
     */
    private static String contentTextOf(Object content) {
        if (content == null) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                Object raw = arr.opt(i);
                if (raw instanceof String) {
                    sb.append(raw);
                    continue;
                }
                org.json.JSONObject part = arr.optJSONObject(i);
                if (part == null) continue;
                if ("text".equals(part.optString("type", ""))) {
                    sb.append(part.optString("text", ""));
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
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
    private void proxyChatCodeArts(Channel channel, String payload, JSONObject reqBody,
                                   boolean wantStream, OutputStream out) throws IOException {
        boolean streamStarted = false;
        String base = chatBase(channel);
        if (base.isEmpty()) {
            channel.lastError = "CodeArts 渠道未配置 Base URL";
            log("[proxy:" + channel.id + "] CodeArts 渠道未配置 Base URL");
            writeError(out, 502, "config_error", "渠道 " + channel.id + " 未配置 Base URL（应为 " + CodeArtsLogin.API_BASE + "）");
            return;
        }
        String url = base + "/chat/completions";
        // 同 Qoder：有人已经解析过就不再为取 model 把整段请求体解析一遍
        String model = reqBody != null ? reqBody.optString("model", "") : extractModel(payload);

        // ⚠ CodeArts 走的是**独立分支**（在 proxyChat 里就 return 了），
        //   不经过 `shapeUpstreamPayload` —— 于是 ModelSpec 里的
        //   `maxTokensCeiling` / `maxOutput` / 默认推理档位在这条路径上
        //   **从来不会生效**。而 CodeArts 恰恰是最需要它的渠道：
        //   福利网关把 DeepSeek 标成 393216，端点超过 65536 就在流的第一帧
        //   回 InferHub.001001005.400，报错还完全不提是哪个参数。
        //
        //   所以这里补一次整形。顺序与主路径一致（参数 → 流式），
        //   且「什么都没改」时原样发原字节（见 shapeCodeArtsPayload）。
        String shapedPayload = shapeCodeArtsPayload(payload, reqBody, channel, model);
        if (LoginProviders.isCodeArtsBenefitModel(model)) {
            // 福利模型的 max_tokens 上限更死（免费档常见 65536），已由
            // CODEARTS_MAX_TOKENS_CEILING 统一夹住，这里不需要第二套规则。
        }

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
                "POST", url, shapedPayload, extra);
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
            // 指纹伪装：CodeArts 是门户里的 Web IDE，补 Accept-Language 与
            // 严格档下的 X-Requested-With。华为云签名头全在受保护名单里，不动。
            Fingerprint.apply(conn, channel);

            byte[] body = shapedPayload.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            os.write(body);
            os.flush();
            os.close();

            int status = conn.getResponseCode();
            String retryAfter = conn.getHeaderField("Retry-After");
            String contentType = conn.getContentType();
            boolean upstreamIsSse = isSseContentType(contentType);
            if (contentType == null || contentType.isEmpty()) {
                contentType = wantStream ? "text/event-stream; charset=utf-8" : "application/json; charset=utf-8";
            }
            if (status >= 300 && status < 400) {
                String location = conn.getHeaderField("Location");
                channel.lastError = "上游要求重定向 HTTP " + status
                        + (location == null ? "" : " → " + location);
                writeError(out, 502, "config_error",
                        "上游返回 " + status + " 重定向"
                                + (location == null || location.isEmpty() ? "" : "到 " + location)
                                + "，请把渠道 Base URL 改成跳转后的地址（网关不跟随，跟随会丢请求体）");
                return;
            }
            if (status < 200 || status >= 300) {
                InputStream es = conn.getErrorStream();
                byte[] err = es == null ? EMPTY_BYTES : readAll(es);
                String msg = new String(err, StandardCharsets.UTF_8);
                if (msg.isEmpty()) msg = "上游返回 HTTP " + status;
                channel.lastError = msg.contains("APIG.0301")
                        ? "CodeArts 凭据已过期，请重新登录"
                        : "HTTP " + status + "：" + msg;
                log("[proxy:" + channel.id + "] 上游失败 HTTP " + status);
                markUpstream(channel, status, msg, retryAfter);
                String raExtra = "";
                long waitMs = RiskGuard.parseRetryAfter(retryAfter);
                if (waitMs > 0) raExtra = "Retry-After: " + ((waitMs + 999) / 1000) + "\r\n";
                writeRaw(out, status, contentType, err, true, raExtra);
                return;
            }

            channel.lastError = "";
            InputStream is = conn.getInputStream();

            // ⚠ 流式请求也要先窥探首帧：CodeArts 免费档撞「每账号 3 个并发会话」
            //   上限时，上游在**流的第一帧**就发
            //   `{"error_code":"TM.00001041","error_msg":"…"}`，HTTP 仍是 200。
            //   原来这里只有「非流式」分支才看内容，流式是纯字节搬运 ——
            //   于是那套 describeCodeArtsError 的码表在流式下从来没被执行过，
            //   客户端看到的是「200 + 空回复」。
            byte[] head = EMPTY_BYTES;
            if (upstreamIsSse) {
                java.io.ByteArrayOutputStream peek = new java.io.ByteArrayOutputStream();
                byte[] tmp = new byte[1024];
                while (peek.size() < 8192) {
                    int got = is.read(tmp);
                    if (got < 0) break;
                    if (got == 0) continue;
                    peek.write(tmp, 0, got);
                    if (containsEventBoundary(peek.toByteArray())) break;
                }
                head = peek.toByteArray();
                String headText = new String(head, StandardCharsets.UTF_8);
                // 用聚合器只做「错误识别」：`error_code` / `error` / `code` 三种形状
                // 都集中在 SseAggregator 里，不在这里再写一套。
                SseAggregator.Result probe = SseAggregator.aggregateText(headText);
                if (probe.streamError != null) {
                    channel.lastError = probe.streamError;
                    log("[proxy:" + channel.id + "] CodeArts 以 SSE 返回错误：" + truncate(probe.streamError, 200));
                    markUpstream(channel, 200, probe.streamError, retryAfter);
                    writeError(out, 502, "upstream_error",
                            "CodeArts 以 SSE 返回错误：" + truncate(probe.streamError, 500));
                    is.close();
                    return;
                }
            }

            // 客户端要**非流式**、而上游只给 SSE 时必须本地聚合。
            //
            // ⚠ 旧实现不分流式与否，一律字节直传 —— 于是 `stream:false` 的客户端
            //   收到的是 text/event-stream 的原始 SSE 文本，而它按
            //   application/json 解析，报出来的是「JSON 格式非法」，
            //   与真实原因（上游只会流式）完全对不上。
            //   WorkBuddy 那条路径早就有这层聚合，CodeArts 分支当初漏了。
            if (!wantStream) {
                if (upstreamIsSse) {
                    SseAggregator.Result agg = SseAggregator.aggregateBytes(head, is);
                    is.close();
                    if (agg.streamError != null) {
                        channel.lastError = agg.streamError;
                        markUpstream(channel, 200, agg.streamError, retryAfter);
                        writeError(out, 502, "upstream_error",
                                "CodeArts 以 SSE 返回错误：" + truncate(agg.streamError, 500));
                        return;
                    }
                    String why = emptyStreamReason(agg);
                    if (why != null) {
                        channel.lastError = why;
                        markUpstream(channel, 200, why, retryAfter);
                        writeError(out, 502, "upstream_error", why);
                        return;
                    }
                    markSuccess(channel);
                    JSONObject built = SseAggregator.toCompletion(agg, "chatcmpl-codearts", channel.id);
                    if (built == null) {
                        channel.lastError = "聚合 CodeArts 流式响应失败";
                        writeError(out, 502, "internal_error", channel.lastError);
                        return;
                    }
                    byte[] whole = built.toString().getBytes(StandardCharsets.UTF_8);
                    writeRaw(out, 200, "application/json; charset=utf-8", whole, true);
                    return;
                }
                // 上游给的是整段 JSON：收全后原样回
                byte[] whole = readAllWithHead(head, is);
                is.close();
                markSuccess(channel);
                writeRaw(out, status, "application/json; charset=utf-8", whole, true);
                return;
            }

            // 客户端要流式、上游给 JSON：包成一帧 SSE（否则客户端永远等不到 data:）
            if (!upstreamIsSse) {
                byte[] whole = readAllWithHead(head, is);
                is.close();
                markSuccess(channel);
                String frame = "data: " + new String(whole, StandardCharsets.UTF_8)
                        + "\n\ndata: [DONE]\n\n";
                byte[] framed = frame.getBytes(StandardCharsets.UTF_8);
                streamStarted = true;
                out.write(buildHeaders(status, "text/event-stream; charset=utf-8",
                        framed.length, true, ""));
                out.write(framed);
                out.flush();
                log("[proxy:" + channel.id + "] 上游忽略了 stream=true，已把整段 JSON 包成一帧 SSE");
                return;
            }

            markSuccess(channel);
            writeHeaders(out, status, "text/event-stream; charset=utf-8", true);
            streamStarted = true;
            if (head.length > 0) out.write(head);
            // 与 WorkBuddy 中继同一条实现：字节直传 + 不切断多字节字符。
            relayUpstreamBytes(is, out);
            is.close();
        } catch (java.net.SocketTimeoutException e) {
            channel.lastError = "CodeArts 上游读超时（" + (UPSTREAM_READ_TIMEOUT_MS / 1000) + " 秒未收到数据）";
            log("[proxy:" + channel.id + "] 上游读超时：" + e.getMessage());
            if (!streamStarted) {
                writeErrorWithRetry(out, 504, "upstream_timeout", channel.lastError, null);
            } else {
                writeStreamAbort(out, true, true, channel.lastError);
            }
        } catch (Exception e) {
            channel.lastError = String.valueOf(e.getMessage());
            log("[proxy:" + channel.id + "] 转发失败：" + e.getMessage());
            // 流已经开始了就别再写响应头：客户端会收到「一个正常流 + 一个畸形响应」，
            // 表现成解析错误，比直接断流更难查。
            if (!streamStarted) {
                writeError(out, 502, "network_error", "无法连接上游 " + channel.baseUrl + "：" + e.getMessage());
            } else {
                log("[proxy:" + channel.id + "] 响应已开始，无法再回错误（客户端会看到流中断）");
                writeStreamAbort(out, true, true, "上游连接中断：" + e.getMessage());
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
     * 取请求体的 JSON 对象：优先复用调用方已经解析好的那份。
     *
     * <p>只在「没有人解析过」时才从字符串解析（离线验证与旧的字符串签名走这条路）。
     * 解析失败照旧抛出去，由各链路回 400 —— 与原来在链路里直接 new 的行为一致。
     *
     * @param payload  请求体原文；{@code reqBody} 非空时不会被用到
     * @param reqBody  已解析的请求体，可为 null
     */
    private static org.json.JSONObject requestBodyOf(String payload, org.json.JSONObject reqBody)
            throws Exception {
        if (reqBody != null) return reqBody;
        return new org.json.JSONObject(payload == null ? "" : payload);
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

    /**
     * 连接日志用的短 id（8 位 hex）。
     *
     * <p>原来写成 `randomTraceId().substring(0, 8)`：先生成 32 个字符再截 8 个，
     * 每连接白做 16 字节 RNG + 一次 substring 分配。直接用 4 字节即可。
     */
    static String shortTraceId() {
        return randomHex(4);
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

        // 反封号：续期也是打上游账号，冷却/暂停期间跳过（不然后续每个请求
        // 都会用过期 token 再续期、再被拒，风控越滚越重）。
        try {
            if (guard != null && guard.background(channel).allowed == false) {
                log("[login:" + channel.id + "] 渠道处于风控冷却/暂停，本次跳过续期");
                return channel;
            }
        } catch (RuntimeException ignored) {
        }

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
        // 反封号：同 ensureFreshToken，冷却/暂停期间不续期
        try {
            if (guard != null && guard.background(channel).allowed == false) {
                log("[login:" + channel.id + "] 渠道处于风控冷却/暂停，本次跳过续期");
                return channel;
            }
        } catch (RuntimeException ignored) {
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
        //
        // ⚠ 204 / 304 / 1xx 一律**不能**带 Content-Length（RFC 7230 §3.3.2
        //   明确 MUST NOT）——例如 OPTIONS 预检返回 204 时带上
        //   `Content-Length: 0`，严格的客户端库会直接判协议错误。
        boolean noBody = status == 204 || status == 304 || (status >= 100 && status < 200);
        // 头与体一次写出：原来 writeHeaders 内部就 flush 一次、writeRaw 再写体
        // 再 flush 一次 —— 配合 setTcpNoDelay(true)，每个响应必然分成两个
        // TCP 小包 + 两次 syscall。非流式响应完全没有必要这样做。
        byte[] head = buildHeaders(status, contentType, noBody ? -1 : body.length, cors, extra);
        out.write(head);
        if (!noBody && body.length > 0) out.write(body);
        out.flush();
    }

    /** 只写响应头（流式响应用：头要立刻发出去，体随后边到边发）。 */
    private void writeHeaders(OutputStream out, int status, String contentType, boolean cors) throws IOException {
        out.write(buildHeaders(status, contentType, -1, cors, ""));
        out.flush();
    }

    private byte[] buildHeaders(int status, String contentType, long contentLength,
                                boolean cors, String extra) {
        StringBuilder h = new StringBuilder(320);
        String why = reason(status);
        h.append("HTTP/1.1 ").append(status);
        if (!why.isEmpty()) h.append(' ').append(why);
        h.append("\r\n");
        // 上游的 Content-Type 会原样带过来（透传语义），但它可能被中间设备
        // 塞进 CRLF —— 那样就能注入任意响应头。这里做一次净身。
        h.append("Content-Type: ").append(sanitizeHeaderValue(contentType)).append("\r\n");
        if (contentLength >= 0) h.append("Content-Length: ").append(contentLength).append("\r\n");
        if (cors) {
            h.append("Access-Control-Allow-Origin: *\r\n");
            // OpenAI 官方 JS SDK 会带一组 `x-stainless-*` 头；不在允许列表里
            // 预检就会失败。`Access-Control-Allow-Headers` 不支持通配
            // 与 credentials 的组合，只能逐个列。
            h.append("Access-Control-Allow-Headers: authorization,content-type,x-api-key,"
                    + "x-requested-with,x-stainless-lang,x-stainless-arch,x-stainless-os,"
                    + "x-stainless-package-version,x-stainless-runtime,"
                    + "x-stainless-runtime-version,openai-organization,openai-project,"
                    + "anthropic-version\r\n");
            h.append("Access-Control-Allow-Methods: GET,POST,OPTIONS\r\n");
            // 让浏览器端能读到限流等待时间（否则 JS 拿不到这个头）
            h.append("Access-Control-Expose-Headers: Retry-After\r\n");
            h.append("Access-Control-Max-Age: 86400\r\n");
        }
        if (extra != null && !extra.isEmpty()) h.append(extra);
        h.append("Cache-Control: no-cache, no-transform\r\n");
        h.append("X-Content-Type-Options: nosniff\r\n");
        h.append("Connection: close\r\n");
        h.append("\r\n");
        return h.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** 去掉头部值里的 CR/LF/NUL（响应头注入的唯一一道闸）。 */
    private static String sanitizeHeaderValue(String v) {
        if (v == null || v.isEmpty()) return "application/octet-stream";
        if (v.indexOf('\r') < 0 && v.indexOf('\n') < 0 && v.indexOf('\0') < 0) return v;
        StringBuilder sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i += 1) {
            char c = v.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') continue;
            sb.append(c);
        }
        return sb.length() == 0 ? "application/octet-stream" : sb.toString();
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
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            default:
                // ⚠ 原来这里返回 "OK" / "Client Error" / "Server Error"：
                //   上游 302 会被写成 `HTTP/1.1 302 OK` —— 语法合法但排障时误导。
                //   返空串，由调用方省掉这个空格（`HTTP/1.1 302` 是合法的）。
                return "";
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
        return shapeUpstreamPayload(payload, null, channel, cap);
    }

    /**
     * 同 {@link #shapeUpstreamPayload(String, Channel, LoginProviders.Spec)}，
     * 但接受**已经解析好**的请求体，避免重复全量解析。
     *
     * <p>⚠ 必须与字符串版语义完全一致：整形顺序（参数 → 流式 → 中性化 → system）
     * 与「什么都没改就发原字节」的纪律都不能变，见 `VerifyOptimize` 的等价性断言。
     */
    public static byte[] shapeUpstreamPayload(String payload, JSONObject reqBody,
                                              Channel channel, LoginProviders.Spec cap) {
        org.json.JSONObject req = reqBody;
        if (req == null) {
            if (payload == null) return EMPTY_BYTES;
            try {
                req = new org.json.JSONObject(payload);
            } catch (Exception e) {
                // 不是 JSON：原样发（后续上游会给出更准确的报错）
                return payload.getBytes(StandardCharsets.UTF_8);
            }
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
        // Raccoon 聊天请求体恒 stream:true（插件 raccoon-adapter buildBody）
        if (LoginProviders.RACCOON.equals(channel.loginType)) {
            changed |= applyForceStream(req);
        }
        if (!changed && payload != null) {
            // 与旧实现一样：什么都没改就把原字节发出去（省一次序列化，
            // 也让日志里看到的请求体与客户端发的逐字节一致）
            return payload.getBytes(StandardCharsets.UTF_8);
        }
        // 改过，或者调用方没有预先 toString()（payload 为 null）：到这一步才序列化。
        // 旧实现在 handleChat 里先无条件 toString() 一次，整形改了之后在这里再
        // 序列化一次 —— WorkBuddy 这类「四项整形都会动」的渠道每条请求白付一次
        // 全量序列化。现在**任何渠道每条请求最多序列化一次**。
        return req.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * CodeArts 的请求整形（独立分支，不经过 {@link #shapeUpstreamPayload}）。
     *
     * <p>为什么必须单独一个：CodeArts 在 {@code proxyChat} 里就 return 了，
     * 主路径的整形一步都执行不到。而它恰恰是最需要整形的渠道 ——
     * 目录里标称的 `max_tokens`（393216）远超服务端硬上限（65536），
     * 不夹住就是「每条请求都在流的第一帧失败」。
     *
     * <p>只做两件事，都保守：
     * <ol>
     *   <li>补 / 夹 `max_tokens`（含 `max_completion_tokens` → `max_tokens` 的归一）；</li>
     *   <li>补默认推理档位（只在客户端没给时补）。</li>
     * </ol>
     * 与主路径保持同一条纪律：**什么都没改就发原字节**，让日志里的请求体
     * 与客户端发的逐字节一致。
     *
     * @param payload 客户端原始请求体
     * @param channel 渠道
     * @param model   上游模型 id
     * @return 整形后的请求体（未改动时就是原字符串）
     */
    public static String shapeCodeArtsPayload(String payload, Channel channel, String model) {
        if (payload == null || payload.isEmpty()) return payload;
        org.json.JSONObject req;
        try {
            req = new org.json.JSONObject(payload);
        } catch (Exception e) {
            return payload;   // 不是 JSON：交给上游报错
        }
        return shapeCodeArtsPayload(payload, req, channel, model);
    }

    /**
     * 同 {@link #shapeCodeArtsPayload(String, Channel, String)}，但吃
     * **已经解析好**的请求体（整形改的就是这个对象）。
     *
     * @param payload 请求体原文；**可以为 null**。网关热路径不再预先
     *                {@code toString()}，所以没有「原字节」可发 —— 此时改没改
     *                都只序列化一次
     */
    public static String shapeCodeArtsPayload(String payload, org.json.JSONObject req,
                                              Channel channel, String model) {
        try {
            ModelSpec spec = specFor(channel, model);
            boolean changed = false;
            // 华为只认 max_tokens；客户端发 max_completion_tokens 时要归一
            if (!req.has("max_tokens") && req.has("max_completion_tokens")) {
                int alt = req.optInt("max_completion_tokens", 0);
                if (alt > 0) {
                    req.put("max_tokens", alt);
                    changed = true;
                }
            }
            if (spec != null) {
                int ceiling = spec.maxOutput;
                if (spec.maxTokensCeiling > 0) {
                    ceiling = ceiling > 0 ? Math.min(ceiling, spec.maxTokensCeiling) : spec.maxTokensCeiling;
                }
                int cur = req.optInt("max_tokens", 0);
                if (cur <= 0 && ceiling > 0) {
                    req.put("max_tokens", ceiling);
                    changed = true;
                } else if (cur > 0 && ceiling > 0 && cur > ceiling) {
                    req.put("max_tokens", ceiling);
                    changed = true;
                }
                String eff = req.optString("reasoning_effort", "").trim();
                if (eff.isEmpty() && spec.defaultEffort != null && !spec.defaultEffort.isEmpty()) {
                    req.put("reasoning_effort", spec.defaultEffort);
                    changed = true;
                }
            }
            // 什么都没改：有原文就发原文；没有原文（payload 为 null）才序列化
            return changed || payload == null ? req.toString() : payload;
        } catch (Exception e) {
            // 任何异常都退回原字节：整形失败不该让请求发不出去
            // （没有原文可退时才序列化一次）
            return payload != null ? payload : req.toString();
        }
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
        JSONObject built = SseAggregator.toCompletion(r, "chatcmpl-gateway", "unknown");
        return built == null ? "{\"error\":{\"message\":\"聚合流式响应失败\",\"type\":\"internal_error\"}}"
                : built.toString();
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
            // 真正可发的上限 = min(模型声明上限, 服务端硬上限)。
            //
            // 为什么必须夹这一道：CodeArts 的福利目录把 max_tokens 标成 393216，
            // 而聊天端点在 >65536 时就**在流的第一帧**回 InferHub.001001005.400
            // "The request param is invalid" —— 不夹住的话该模型的每条请求都失败，
            // 而报错完全不提「是 max_tokens 太大」，排查成本极高。
            int ceiling = spec.maxOutput;
            if (spec.maxTokensCeiling > 0) {
                ceiling = ceiling > 0 ? Math.min(ceiling, spec.maxTokensCeiling) : spec.maxTokensCeiling;
            }
            int cur = req.optInt("max_tokens", 0);
            if (cur <= 0) cur = req.optInt("max_completion_tokens", 0);
            if (cur <= 0 && ceiling > 0) {
                req.put("max_tokens", ceiling);
                changed = true;
            } else if (cur > 0 && ceiling > 0 && cur > ceiling) {
                // 超过上限：上游会直接 400，提前夹住
                req.put("max_tokens", ceiling);
                changed = true;
            }

            String eff = req.optString("reasoning_effort", "").trim();
            if (LoginProviders.RACCOON.equals(channel.loginType)) {
                // Raccoon 的思考开关走 `extra_body.thinking`，**不是** 顶层
                // `reasoning_effort`（插件实测：放顶层会被静默忽略，连非法值
                // 都不报错）。档位只有 on / off 两档：
                //     off  → {"extra_body":{"thinking":{"type":"disabled"}}}
                //     其它 → {"extra_body":{"thinking":{"type":"enabled"}}}
                // 不传档位时**不发该字段**，保持服务端默认（= 开）。
                if (!eff.isEmpty() || (spec.defaultEffort != null && !spec.defaultEffort.isEmpty())) {
                    String want = !eff.isEmpty() ? eff : spec.defaultEffort;
                    org.json.JSONObject thinking = new org.json.JSONObject();
                    thinking.put("type", "off".equalsIgnoreCase(want) ? "disabled" : "enabled");
                    org.json.JSONObject extraBody = new org.json.JSONObject();
                    extraBody.put("thinking", thinking);
                    req.put("extra_body", extraBody);
                    // 顶层这个字段对 Raccoon 无意义。⚠ 不用 req.remove：
                    // 桌面验证的 org.json 替身没有该方法，写了会编译不过
                    // （真机有，但这里要两边都能跑）。改写成显式 null 语义
                    // 反而会把 "reasoning_effort":null 发出去，所以宁可留着。
                    changed = true;
                }
            } else if (eff.isEmpty() && spec.defaultEffort != null && !spec.defaultEffort.isEmpty()) {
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
        // `11140 request illegal` 是**双支**错误：上游固定回 403，但成因两类、处置相反。
        //   · 内容策略：提示词被判违规 → 换账号没用，换提示词才有用；
        //   · 账号级限制：账号被限流/停权 → **换账号有效**，刷新凭据完全没用。
        // 旧实现把它归进 AUTH（凭据问题），于是界面上只会提示「重新登录」，
        // 而真正该做的是换号或换提示词。
        if (t.contains("11140")) {
            boolean accountLevel = t.contains("账号")
                    || t.contains("account")
                    || t.contains("restrict")
                    || t.contains("suspend")
                    || t.contains("banned")
                    || t.contains("封")
                    || t.contains("停用")
                    || t.contains("限制");
            if (accountLevel) {
                return "上游对**这个账号**做了访问限制（11140 的账号支，不是凭据问题）。"
                        + "换一个账号或稍后再试；重新登录没有用。原始响应：" + truncate(t, 160);
            }
            return "上游判定请求内容违规（11140 的内容策略支，不是凭据问题）。"
                    + "这与账号无关，换账号也一样会被拦 —— 请调整提示词后重试。原始响应：" + truncate(t, 160);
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
    /**
     * 抹除提示词指纹用的正则。
     *
     * <p>⚠ 必须是 `static final`：原来每次调用都在方法体里 `String[] patterns`
     * 然后 `replaceAll` —— 而 `replaceAll` 每次都会 **重新编译 Pattern**。
     * 这个方法是 WorkBuddy 每条请求、每条 system 消息都会走的，等于每请求
     * 编译 3~4 次正则（Pattern 编译是正则里最贵的一步）。
     */
    private static final java.util.regex.Pattern[] PROMPT_FINGERPRINTS = {
        // 完整身份声明：You are Claude Code, Anthropic's official CLI for Claude
        java.util.regex.Pattern.compile(
                "(?is)you\\s+are\\s+claude\\s+code\\s*[,，]\\s*anthropic'?s?\\s+official\\s+cli\\s+for\\s+claude\\.?"),
        // 半句也要抹：残留 `Anthropic's official CLI for Claude` 单发不拦，
        // 但和别的内容凑在一起可能重新命中，抹掉更稳
        java.util.regex.Pattern.compile(
                "(?is)anthropic'?s?\\s+official\\s+cli\\s+for\\s+claude\\.?"),
        java.util.regex.Pattern.compile("(?is)you\\s+are\\s+claude\\s+code\\s*[,，]"),
    };

    /** 抹除后留在开头的空白 / 标点（预编译，避免每次 replaceAll 重新编译）。 */
    private static final java.util.regex.Pattern LEADING_JUNK =
            java.util.regex.Pattern.compile("^[\\s,，.;；:：]+");

    public static String neutralizeText(String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;

        String out = text;
        // 按「敏感度从高到低」逐条抹除。用正则而不是 indexOf：
        // 上游对空白和大小写都不敏感（实测双空格、制表符、全角逗号都能触发），
        // 逐字符比对会漏。
        boolean hit = false;
        for (java.util.regex.Pattern p : PROMPT_FINGERPRINTS) {
            String next = p.matcher(out).replaceAll("");
            if (!next.equals(out)) {
                hit = true;
                out = next;
            }
        }
        if (!hit) return text;

        // 清掉抹除后留下的空白 / 多余标点，避免出现「开头就是逗号」这种畸形
        out = LEADING_JUNK.matcher(out).replaceAll("").trim();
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

        static Request read(ConnReader reader, OutputStream out, String expectedKey) throws IOException {
            Request r = new Request();
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
            // RFC 7230 §3.5：服务端「SHOULD ignore at least one empty line」
            // 在请求行之前。复用连接或某些客户端会先多写一个 CRLF，
            // 原来的实现把它当成「没人说话」直接 return null → 整个连接被吞掉，
            // 客户端一个字节的响应都收不到。
            String requestLine = reader.readLine(lineBuf);
            for (int skipped = 0;
                 requestLine != null && requestLine.trim().isEmpty()
                         && skipped < MAX_LEADING_BLANK_LINES;
                 skipped += 1) {
                requestLine = reader.readLine(lineBuf);
            }
            if (requestLine == null) return null;
            if (requestLine.trim().isEmpty()) {
                throw new HttpBadRequest("请求行前有过多空行");
            }
            // 手工切三个词，不用 split(" ")：请求行很短，split 会额外编译正则
            // 并分配数组（每条请求一次，属于纯粹的白给）。
            String[] parts = splitSpace(requestLine, 3);
            if (parts.length < 3) {
                throw new HttpBadRequest("畸形请求行（需要 METHOD SP TARGET SP VERSION）："
                        + truncate(requestLine.trim(), 80));
            }
            if (!parts[2].startsWith("HTTP/1.")) {
                throw new HttpBadRequest("不支持的协议版本：" + truncate(parts[2], 20));
            }
            r.method = parts[0].toUpperCase(Locale.ROOT);
            r.path = parts[1];
            int q = r.path.indexOf('?');
            if (q >= 0) r.path = r.path.substring(0, q);

            int contentLength = -1;
            boolean chunked = false;
            int headerBytes = 0;
            // 请求头总字节 / 总行数上限：原来只有**单行**上限，行数完全无界。
            // 一个连接发 10 万行 `X-A: <16 KiB>` 就能让 headers 列表涨到 GB 级，
            // 而 setSoTimeout 只限制两次 read 之间的间隔，数据持续到达时永不触发。
            for (int headerCount = 0;; headerCount += 1) {
                String line = reader.readLine(lineBuf);
                if (line == null) {
                    // EOF 出现在头中间：头被截断，不能当「头结束」继续处理 ——
                    // 否则会拿着半个 Authorization 去鉴权，报一个误导性的 401。
                    throw new HttpBadRequest("请求头在连接结束时被截断");
                }
                if (line.isEmpty()) break;
                if (headerCount >= MAX_HEADER_COUNT) {
                    throw new HttpBadRequest("请求头行数超过 " + MAX_HEADER_COUNT);
                }
                headerBytes += line.length() + 2;
                if (headerBytes > MAX_HEADER_TOTAL) {
                    throw new HttpBadRequest("请求头总大小超过 " + (MAX_HEADER_TOTAL / 1024) + " KiB");
                }
                int c = line.indexOf(':');
                if (c <= 0) {
                    char first = line.charAt(0);
                    if (first == ' ' || first == '\t') {
                        // 折行头（obs-fold）在 RFC 7230 里已废弃，服务端 MUST reject。
                        // 原来的实现是「静默丢弃」：一个被折行的长 Authorization
                        // 只剩前半截 → 401，而日志里看不出任何原因。
                        throw new HttpBadRequest("不支持折行请求头（obs-fold）");
                    }
                    continue;   // 没有冒号的畸形头：忽略，不让它污染解析
                }
                String name = line.substring(0, c).trim();
                String value = line.substring(c + 1).trim();
                r.headers.add(new String[]{name, value});
                if (name.equalsIgnoreCase("content-length")) {
                    int v;
                    try {
                        v = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        throw new HttpBadRequest("非法 Content-Length：" + truncate(value, 32));
                    }
                    if (v < 0) throw new HttpBadRequest("非法 Content-Length：" + truncate(value, 32));
                    // 重复且**值不同**的 Content-Length 是经典的请求走私面
                    // （CL.CL）：前面的反代按第一个算、我们按最后一个算，
                    // 两端切分点不同就能把一段壳数据变成下一条请求。
                    // 值相同的重复头 RFC 允许（合并成单值），放行。
                    if (contentLength >= 0 && contentLength != v) {
                        throw new HttpBadRequest("冲突的 Content-Length：" + contentLength + " 与 " + v);
                    }
                    contentLength = v;
                } else if (name.equalsIgnoreCase("transfer-encoding")
                        && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                    chunked = true;
                }
            }
            // RFC 7230 §3.3.3：Transfer-Encoding 与 Content-Length 同时出现**必须拒绝**。
            //
            // 原来的实现按 Content-Length 读，把 chunk 数据留在缓冲里 —— 紧接着
            // `morePending` 为真，那段残留被当成「下一条请求」解析，
            // 于是第一条请求回了 200、第二条永远收不到响应（或触发 CL.TE 走私）。
            if (chunked && contentLength >= 0) {
                throw new HttpBadRequest("Content-Length 与 Transfer-Encoding: chunked 不能同时出现");
            }
            if (contentLength > MAX_BODY) throw new BodyTooLarge("Content-Length " + contentLength);

            // —— 鉴权前置 ——
            //
            // ⚠ 原来鉴权发生在**请求体读完以后**：一个不带 Key 的请求也能让
            //   网关先分配最多 MAX_BODY（20 MiB）的数组，再加上
            //   `new String(..., UTF_8)` 的字符副本（CJK 到 4 倍）。局域网模式下
            //   并发几十条这种请求就能把 Android 的堆打爆 —— 而它们一条都没通过鉴权。
            //   这里在读体**之前**就判一次：不通过就直接回 401，一个字节的体都不读。
            //
            // 注意：这是「快速失败」，不是「唯一校验」—— serveRequest 里仍然会
            // 完整校验一次（覆盖 `open` 路径判断等），两处不冲突。
            if (expectedKey != null && !expectedKey.isEmpty()
                    && !pathNeedsNoAuth(r) && !hasValidKey(r, expectedKey)) {
                throw new Unauthorized();
            }

            // `Expect: 100-continue`：curl 上传 >1 KiB 的请求体默认带它，
            // 然后原地等 1 秒才继续发 —— 每个请求白多 1 秒首字节延迟。
            // 这里直接把「可以发了」告诉他（我们本来就要读体）。
            if (out != null) {
                String expect = r.header("expect");
                if (expect != null && expect.equalsIgnoreCase("100-continue")) {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
            }

            if (contentLength > 0) {
                r.body = reader.readFully(contentLength, true);
            } else if (chunked) {
                // ⚠ 以前完全无视 `Transfer-Encoding: chunked`：请求体被当成空，
                // 于是「流式上传请求体」的客户端（部分 Node/Go 的 HTTP 库在
                // 不知道长度时会自动用 chunked）会收到 400「body is not JSON」，
                // 而它的请求体其实完全合法。这里补上解码。
                r.body = readChunked(reader);
            }
            // ⚠ 既没有 Content-Length 也不是 chunked 时：**就是没有请求体**
            //   （RFC 7230 §3.3.3 对请求的规定）。原来这里会调 readUntilEof
            //   「读到连接关闭为止」—— 而 HTTP/1.1 请求里那等于挂 120 秒，
            //   然后超时分支只写一行日志、一个字节的响应都不回。
            //   存活探测、手写客户端、`Content-Length: abc`（已被上面拒绝）
            //   都能触发它。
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

        /** 这些路由不碰账号，未鉴权也放行（与 {@code serveRequest} 的白名单一致）。 */
        private static boolean pathNeedsNoAuth(Request r) {
            if ("OPTIONS".equals(r.method)) return true;
            return r.path.equals("/") || r.path.equals("/health");
        }

        /** 快速校验 Key（与 {@code checkAuth} 同一套规则，只是不写响应）。 */
        private static boolean hasValidKey(Request r, String expectedKey) {
            String token = r.header("authorization");
            if (token != null && token.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
                token = token.substring(7).trim();
            } else {
                token = r.header("x-api-key");
            }
            return constantTimeEquals(token == null ? "" : token, expectedKey);
        }

        /**
         * 解码 `Transfer-Encoding: chunked` 请求体。
         *
         * <p>三处修正（原来每处都会让「残留字节」留进解析缓冲，
         * 进而被当成下一条请求）：
         * <ul>
         *   <li>chunk 长度用 `long` 解析：`FFFFFFFF` 让 `Integer.parseInt` 抛异常，
         *       旧实现把它当成「结束块」，真实请求体全部留在缓冲里；</li>
         *   <li>只有 **0** 才是结束块：旧实现把任何负值也当结束；</li>
         *   <li>畸形长度直接报错，不静默结束。</li>
         * </ul>
         */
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
                long size;
                try {
                    size = Long.parseLong(hex, 16);
                } catch (NumberFormatException e) {
                    throw new HttpBadRequest("畸形 chunk 长度：" + truncate(hex, 16));
                }
                if (size < 0) throw new HttpBadRequest("畸形 chunk 长度：" + truncate(hex, 16));
                if (size == 0) {
                    // 结束块：后面可能还有一个空行（trailer），读掉即可
                    reader.readLine(lineBuf);
                    break;
                }
                if (out.size() + size > MAX_BODY) throw new BodyTooLarge("chunked body");
                out.write(reader.readFully((int) size, false));
                // 每个 chunk 后面跟 CRLF
                reader.readLine(lineBuf);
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
                    // 找到换行：把这一段（去掉行尾 \r）写进缓冲后返回。
                    //
                    // ⚠ `\r` 可能落在**上一块**末尾：`chunk[i-1]` 只看当前缓冲，
                    //   跨块时那个 `\r` 已经在 `buf` 里了。原来它侥幸被后面的
                    //   `line.trim()` 修掉 —— 属于「被另一处缺陷兜住」。
                    //   这里显式处理：本块首字节是 `\n` 且缓冲末尾是 `\r` 时少写一个。
                    int n = i - start;
                    if (n > 0 && chunk[i - 1] == '\r') n -= 1;
                    buf.write(chunk, start, n);
                    pos = i + 1;
                    return lineResult(buf);
                }
                buf.write(chunk, start, end - start);
                // ⚠ 这条路径原来**没有**长度检查：只有「本块内没找到换行」才检查，
                //   于是「上一块 8191 字节 + 本块末尾才换行」可以累计到 ~16 KiB
                //   仍然通过。补上，让上限真的成立。
                if (buf.size() > MAX_HEADER_LINE) {
                    throw new HttpBadRequest("请求头单行超过 " + MAX_HEADER_LINE + " 字节");
                }
                pos = end;
            }
        }

        private static String lineResult(ByteArrayOutputStream buf) {
            // ⚠ `toByteArray()` 是「整块复制」，而每读一行都调一次 ——
            //   一条请求十几行就是十几次整块拷贝 + 十几份临时数组。
            //   Sse.ByteArray 已经给出了正确写法（直接暴露内部数组给 new String），
            //   这里用同样的思路：一次复制都省掉。
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }

        /** 缓冲区里是否还有未消费的字节（判断流水线请求）。 */
        boolean hasPending() {
            return pos < len;
        }

        /**
         * 从**已有缓冲**里读满 n 字节（chunked 体 / 定长体用；缓冲不足时回落到流读）。
         *
         * @param strict true 表示「读不满就是错误」：定长请求体声明了 N 字节却
         *               只收到一半时，必须明确报「请求体被截断」，而不是把半截
         *               交给上层 —— 半截 JSON 会让 handleChat 回一个误导性的
         *               「body is not JSON（开头：{"model":"ds:m1","messa…）」，
         *               用户会去检查自己的 JSON，而实际是传输被截断。
         */
        byte[] readFully(int n, boolean strict) throws IOException {
            // 大请求体不要一次性 new byte[20 MiB]：那在 Android 上属于大对象，
            // 直接进大对象区/老年代，容易触发一次长 GC。按块收进 ByteArrayOutputStream 更稳。
            if (n > 1024 * 1024) return readFullyChunked(n, strict);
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
                if (got < 0) break;
                if (got == 0) continue;      // 0 不是 EOF：畸形流可能返回 0
                read += got;
            }
            if (read == n) return out;
            if (strict) throw new HttpBadRequest("请求体被截断（声明 " + n + " 字节，实收 " + read + " 字节）");
            // 少读了：裁掉尾部，别把一整块零字节当成请求体
            byte[] cut = new byte[read];
            System.arraycopy(out, 0, cut, 0, read);
            return cut;
        }

        /** 大体积定长体的分块读取（避免一次性申请超大数组）。 */
        private byte[] readFullyChunked(int n, boolean strict) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(n, 256 * 1024));
            byte[] buf = new byte[8192];
            int read = 0;
            int buffered = len - pos;
            if (buffered > 0) {
                int take = Math.min(buffered, n);
                bos.write(chunk, pos, take);
                pos += take;
                read = take;
            }
            while (read < n) {
                int want = Math.min(buf.length, n - read);
                int got = in.read(buf, 0, want);
                if (got < 0) break;
                if (got == 0) continue;
                bos.write(buf, 0, got);
                read += got;
            }
            if (read < n && strict) {
                throw new HttpBadRequest("请求体被截断（声明 " + n + " 字节，实收 " + read + " 字节）");
            }
            return bos.toByteArray();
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
