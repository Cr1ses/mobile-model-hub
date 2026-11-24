package com.wbgateway;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 极小 HTTP 客户端（**纯 JDK，无 Android 依赖**）。
 *
 * <h3>为什么不用现成的</h3>
 *
 * 项目走「SDK 工具链直编」，不能引 OkHttp；而 {@code LoginProviders} 里
 * 那两个请求方法默认会塞一堆 WorkBuddy 专用头（`X-Domain` / `X-Product-Code` 等），
 * 拿去请求 ZCode 是**错的**——那些头会让上游按「别的产品」处理。
 *
 * <p>而且排障时最需要的恰恰是**原始状态码与原始响应体**：封装层通常会把它
 * 变成一句「请求失败」，正是这种丢失让「ZCode 为什么 401」这类问题查不出来。
 * 所以这里刻意暴露 {@link Resp} 的三个字段，不做任何归一化。
 */
final class Http {

    private Http() {
    }

    /** 一次请求的原始结果。 */
    static final class Resp {
        /** HTTP 状态码；网络层失败时为 0。 */
        final int status;
        /** 原始响应体（可能是 HTML、可能是空串）。 */
        final String body;
        /** 网络层异常信息（status=0 时看它）。 */
        final String error;
        /** 上游的 `Retry-After` 头（没有则为空串；请求方法不带它时也是空串）。 */
        final String retryAfter;

        Resp(int status, String body, String error) {
            this(status, body, error, "");
        }

        Resp(int status, String body, String error, String retryAfter) {
            this.status = status;
            this.body = body == null ? "" : body;
            this.error = error == null ? "" : error;
            this.retryAfter = retryAfter == null ? "" : retryAfter;
        }

        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /**
     * 发一个请求。
     *
     * @param headers 二维数组 {{name, value}, …}，可为 null
     * @param body    请求体；null 表示不带体（GET/DELETE）
     */
    static Resp request(String method, String url, String[][] headers, String body, int timeoutMs)
            throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(false);
            // 不用系统默认的 gzip 解压：排障时要看到原始字节
            conn.setRequestProperty("Accept", "application/json");
            boolean hasContentType = false;
            if (headers != null) {
                for (String[] h : headers) {
                    if (h != null && h.length >= 2 && h[0] != null && h[1] != null) {
                        conn.setRequestProperty(h[0], h[1]);
                        if ("Content-Type".equalsIgnoreCase(h[0])) hasContentType = true;
                    }
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                // 没显式给 Content-Type 就补 JSON（上游拒收无类型的体）
                //
                // ⚠ 必须在 getOutputStream() 之前判断：那个调用会隐式 connect，
                //   之后 setRequestProperty 抛 IllegalStateException（曾经在网关
                //   主链路踩过一次，错误信息是「Already connected」，看着像网络问题）。
                if (!hasContentType) {
                    conn.setRequestProperty("Content-Type", "application/json");
                }
                // 显式长度：不给时 JDK 会退化成 chunked，部分企业网关拒收
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.flush();
                os.close();
            }

            int status = conn.getResponseCode();
            InputStream is = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
            String text = is == null ? "" : readAll(is);
            return new Resp(status, text, "");
        } catch (IOException e) {
            // 网络层失败也返回 Resp（而不是抛），排障时更需要「失败原因」
            return new Resp(0, "", String.valueOf(e.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 发一个请求并**保留响应头**（登录/额度链路要用 `Retry-After`、
     * `X-RateLimit-*` 这类头判断是否该退避）。
     *
     * <p>与 {@link #request} 的区别只是多返回一个头查找器；行为完全一致，
     * 所以不需要调用方改逻辑就能拿到更多信息。
     */
    static Resp requestWithHeaders(String method, String url, String[][] headers, String body, int timeoutMs)
            throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Accept", "application/json");
            boolean hasContentType = false;
            if (headers != null) {
                for (String[] h : headers) {
                    if (h != null && h.length >= 2 && h[0] != null && h[1] != null) {
                        conn.setRequestProperty(h[0], h[1]);
                        if ("Content-Type".equalsIgnoreCase(h[0])) hasContentType = true;
                    }
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                if (!hasContentType) conn.setRequestProperty("Content-Type", "application/json");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.flush();
                os.close();
            }
            int status = conn.getResponseCode();
            InputStream is = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
            String text = is == null ? "" : readAll(is);
            return new Resp(status, text, "", conn.getHeaderField("Retry-After"));
        } catch (IOException e) {
            return new Resp(0, "", String.valueOf(e.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 简写：GET。 */
    static Resp get(String url, String[][] headers, int timeoutMs) throws IOException {
        return request("GET", url, headers, null, timeoutMs);
    }

    private static String readAll(InputStream is) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                is.close();
            } catch (IOException ignored) {
            }
        }
    }
}
