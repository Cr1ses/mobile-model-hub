package com.wbgateway;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * SSE 行的字节级扫描器（**纯逻辑，零 Android 依赖**）。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>网关有三条链路都在「逐行读上游 SSE」：WorkBuddy / CodeArts 的透传中继、
 * Qoder 的信封拆壳、ZCode 的 Anthropic 转换。它们原来的写法各自是
 * {@code BufferedReader.readLine()} 或 {@code data.split("\n")}，三个问题：
 *
 * <ol>
 *   <li><b>每行都是一次完整解码 + 一次字符串分配</b>：中继链路只是把字节从上游
 *       搬到客户端，却要对每一行 {@code getBytes("UTF-8")} 编回去 —— 一来一回
 *       等于把扇出成本翻倍，长回答（几千行）时在手机上就是实打实的 CPU 与 GC；</li>
 *   <li><b>块边界上的汉字会被切碎</b>：{@code readLine} 走的是 Reader，本身安全；
 *       但按 {@code byte[]} 自己拼再逐块 {@code new String} 就会产生 U+FFFD ——
 *       本项目已经踩过一次（见 {@code SseAggregator} 的注释）。所以这里**按行
 *       归一化字节**：一行里若含中文，也一定是完整的 UTF-8 序列；</li>
 *   <li><b>上游分块即事件边界</b>：SSE 的一行可能跨两次 TCP 到达。按块读就得
 *       自己维护跨块的残行，写漏了就会出现「一帧被拆成两帧转发给客户端」。</li>
 * </ol>
 *
 * <h3>它保证什么</h3>
 *
 * <ul>
 *   <li>每个事件只产出一条 {@link Event}，{@code data} 已按 SSE 规范用 {@code \n}
 *       拼好多行（{@code data: a} + {@code data: b} → {@code "a\nb"}）；</li>
 *   <li>注释行（{@code : heartbeat}）、{@code event:} / {@code id:} / {@code retry:}
 *       等元信息行**不进 {@code data}**，但可通过 {@link Event#eventName} 读到；</li>
 *   <li>事件以空行分隔；**流结束时未闭合的最后一个事件也会交出去**
 *       （上游中途断开时，那半帧往往正是错误信息的载体）；</li>
 *   <li>非 {@code data:}/{@code event:} 的其它行不丢，见 {@link Event#rawLine}。</li>
 * </ul>
 *
 * <p>调用方用完必须 {@link #close()}（释放行缓冲；不关闭上游流本身）。
 */
public final class Sse {

    private Sse() {
    }

    /** 上限：单行 64 KiB、单事件 8 MiB（与请求体上限同一量级，防止畸形流入侵内存）。 */
    private static final int MAX_LINE = 64 * 1024;
    private static final int MAX_EVENT = 8 * 1024 * 1024;

    /** 一个 SSE 事件。 */
    public static final class Event {
        /** `data:` 行的拼接结果（多行用 `\n` 连接）；没有 data 时为空串。 */
        public String data = "";
        /** `event:` 行的值（没有则为空串）。 */
        public String eventName = "";
        /** 是否有过 data 行（区分「空事件」与「只有 event/id 的事件」）。 */
        public boolean hasData;
        /** 最近一条非 data / 非 event 的行（如 `id:`、注释或上游自定义行）。 */
        public String rawLine = "";

        void reset() {
            data = "";
            eventName = "";
            hasData = false;
            rawLine = "";
        }

        /** 注释或空事件：没有任何可转发内容。 */
        boolean isEmpty() {
            return !hasData && eventName.isEmpty() && rawLine.isEmpty();
        }
    }

    /**
     * 逐事件遍历上游 SSE。
     *
     * <p>这是四条链路共用的入口；{@link #next()} 返回 false 表示流结束。
     */
    public static final class Reader {
        private final InputStream in;
        private final byte[] buf;
        private int pos;
        private int len;
        private boolean eof;

        /** 当前行（UTF-8 字节，不含换行符）。 */
        private final ByteArray line = new ByteArray(256);

        /**
         * 当前事件里 `data:` 行的拼接结果。
         *
         * <p>绝大多数事件只有**一条** `data:` 行 —— 这时直接留住那条行的字符串，不复制；
         * 只有多行 data 时才建 {@link StringBuilder} 拼。旧实现在这里放了一个字节缓冲：
         * 每条 data 行都要「解码成字符串 → 再编码回字节 → 拷进缓冲」，事件结束时再
         * 整段解码一次 —— 同一个载荷被编解码三遍。逐帧翻译的两条链路（ZCode / MiniMax）
         * 每个事件都要走一遍这里。
         */
        private String dataFirst;
        private int dataLines;
        /** 已累计的 data 行字节数（按整行计，偏保守），只用于大小上限。 */
        private long dataBytes;
        private StringBuilder dataJoined;

        private final Event event = new Event();

        public Reader(InputStream in, int bufferSize) {
            this.in = in;
            this.buf = new byte[Math.max(1024, bufferSize)];
        }

        /**
         * 取下一个事件。
         *
         * @return 还有事件返回 true；流结束返回 false
         */
        public boolean next() throws IOException {
            event.reset();
            dataFirst = null;
            dataLines = 0;
            dataBytes = 0;
            dataJoined = null;
            boolean sawAnything = false;
            for (;;) {
                int lineState = readLineBytes();
                if (lineState < 0) {
                    // 流结束：把最后一个未闭合的事件交出去（可能是半帧错误信息）
                    if (sawAnything || event.hasData) {
                        flushEventData();
                        return !event.isEmpty();
                    }
                    return false;
                }
                sawAnything = true;
                // 空行 = 事件分隔
                if (line.size == 0) {
                    if (event.hasData || !event.eventName.isEmpty() || !event.rawLine.isEmpty()) {
                        flushEventData();
                        return true;
                    }
                    continue;
                }
                String text = line.toUtf8String().trim();
                if (text.isEmpty()) {
                    if (event.hasData || !event.eventName.isEmpty() || !event.rawLine.isEmpty()) {
                        flushEventData();
                        return true;
                    }
                    continue;
                }
                if (text.charAt(0) == ':') {
                    // 注释 / 心跳：不构成事件，但要记下来（调用方可能想原样转发）
                    event.rawLine = text;
                    continue;
                }
                if (text.length() >= 5 && text.regionMatches(true, 0, "data:", 0, 5)) {
                    String piece = text.substring(5);
                    if (piece.startsWith(" ")) piece = piece.substring(1);
                    if (dataBytes + line.size + 1 > MAX_EVENT) {
                        throw new IOException("SSE 事件过大（超过 " + MAX_EVENT + " 字节）");
                    }
                    dataBytes += line.size + 1;
                    if (dataLines == 0) {
                        dataFirst = piece;
                    } else {
                        if (dataJoined == null) {
                            dataJoined = new StringBuilder(dataFirst.length() + piece.length() + 16);
                            dataJoined.append(dataFirst);
                        }
                        dataJoined.append('\n').append(piece);
                    }
                    dataLines += 1;
                    event.hasData = true;
                    continue;
                }
                if (text.length() >= 6 && text.regionMatches(true, 0, "event:", 0, 6)) {
                    String name = text.substring(6).trim();
                    event.eventName = name;
                    continue;
                }
                // id: / retry: / 上游自定义行：记下来但不进 data
                event.rawLine = text;
            }
        }

        private void flushEventData() {
            if (dataJoined != null) event.data = dataJoined.toString();
            else event.data = dataFirst == null ? "" : dataFirst;
        }

        /**
         * 读一行到 {@link #line}（去掉 \r\n / \n）。
         *
         * @return 0 表示读到一行；-1 表示流结束（此时 line 可能仍有残内容）
         */
        private int readLineBytes() throws IOException {
            line.reset();
            for (;;) {
                if (pos >= len) {
                    if (eof) return -1;
                    len = in.read(buf, 0, buf.length);
                    pos = 0;
                    if (len <= 0) {
                        eof = true;
                        len = 0;
                        return -1;
                    }
                }
                // 在这一块里找换行，逐字节扫描（比每次 read() 一次方法调用便宜得多）
                int i = pos;
                int end = len;
                while (i < end) {
                    byte b = buf[i];
                    if (b == '\n') {
                        int n = i - pos;
                        if (n > 0 && buf[i - 1] == '\r') n -= 1;
                        if (line.size + n > MAX_LINE) throw new IOException("SSE 单行超过 " + MAX_LINE + " 字节");
                        line.write(buf, pos, n);
                        pos = i + 1;
                        return 0;
                    }
                    i += 1;
                }
                int n = end - pos;
                if (line.size + n > MAX_LINE) throw new IOException("SSE 单行超过 " + MAX_LINE + " 字节");
                line.write(buf, pos, n);
                pos = end;
            }
        }

        /** 释放缓冲（不关闭上游流 —— 由调用方负责）。 */
        public void close() {
            line.reset();
            dataFirst = null;
            dataJoined = null;
            eof = true;
            pos = 0;
            len = 0;
        }

        /** 当前事件的只读视图（{@link #next()} 返回后有效，下一次调用会被重置）。 */
        public Event event() {
            return event;
        }
    }

    /**
     * 最小可变字节缓冲：避免 {@code ByteArrayOutputStream.toByteArray()} 的整块复制。
     *
     * <p>SSE 行都很短，用 ByteArrayOutputStream 每行都要「扩容 → 拷到新数组 →
     * new String 再拷一次」，小对象全是垃圾。这里直接暴露内部数组给
     * {@link #toUtf8String()} 用，一行只分配一个字符串。
     */
    static final class ByteArray {
        byte[] buf;
        int size;

        ByteArray(int cap) {
            buf = new byte[Math.max(16, cap)];
        }

        void reset() {
            size = 0;
        }

        void ensure(int extra) {
            if (size + extra <= buf.length) return;
            int want = buf.length;
            while (want < size + extra) want <<= 1;
            byte[] next = new byte[want];
            System.arraycopy(buf, 0, next, 0, size);
            buf = next;
        }

        void write(int b) {
            ensure(1);
            buf[size++] = (byte) b;
        }

        void write(byte[] src, int off, int n) {
            if (n <= 0) return;
            ensure(n);
            System.arraycopy(src, off, buf, size, n);
            size += n;
        }

        String toUtf8String() {
            return new String(buf, 0, size, StandardCharsets.UTF_8);
        }

        @Override
        public String toString() {
            return toUtf8String();
        }
    }
}
