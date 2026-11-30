package com.wbgateway;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 渠道清单的内存缓存：**把「每次请求都解析一遍 JSON」变成「变化时才解析」**。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>{@link Config#channels()} 每次被调用都会：
 * <ol>
 *   <li>从 SharedPreferences 读一段几 KB~几十 KB 的 JSON 字符串；</li>
 *   <li>{@code new JSONArray(raw)} 全量解析；</li>
 *   <li>逐条 {@link Channel#fromJson}（内含 modelSpecs、disabledModels 等子结构）。</li>
 * </ol>
 *
 * <p>而网关**每一条**转发请求路上至少要调它两次（{@code findChannel} 一次、
 * {@code effectiveModels} 兜底一次），登录/签到/积分/刷模型各调一次，
 * 界面每 5 秒刷新一次还要调好几次。渠道多、模型多（实测 84 个模型 + 规格表）时，
 * 这段解析会稳定占掉每次请求的主线程外 CPU，并且**产生大量短命对象**
 * （手机上就是 GC 抖动 + 转发首字节延迟）。
 *
 * <h3>为什么缓存是安全的</h3>
 *
 * <p>关键在于「同一份配置只有一个来源」：所有写操作最终都会经过
 * {@code saveChannels} / {@code upsertChannel} / {@code removeChannel}，
 * 它们都会让 {@link #invalidate()} 掉。也就是说：
 * <b>缓存只在「没有任何人写过」的时间窗内有效</b>，写过就失效、下次读时重建。
 *
 * <p>反过来，任何**绕过** Store 直接改 SharedPreferences 的代码都会让缓存变陈旧 ——
 * 所以这个类刻意只由 {@link Config} 自己持有一份（它是唯一的写入方）。
 *
 * <h3>读路径为什么不再加锁</h3>
 *
 * <p>原来 {@code get} 整个方法是 {@code synchronized}：**每一次命中都要抢同一把
 * 对象锁**。单次临界区确实只有纳秒级，但它是全进程唯一的 —— 所有 worker 线程
 * 的 {@code findChannel} / {@code /v1/models} / 界面刷新都在这把锁上排队。
 * 更要紧的是**未命中**那半段：解析 + 可能的迁移写回 {@code commit()}（fsync）
 * 全都在锁内，于是「网关续期一次 token」就能让随后一段时间内所有请求
 * 在重建窗口里排队 —— 表现是「首字节延迟偶发抖动」。
 *
 * <p>现在：
 * <ul>
 *   <li>命中路径是一次 {@code volatile} 读，**不进入任何临界区**；</li>
 *   <li>未命中时在锁外构建（并发未命中会各自多解析一遍，但不阻塞任何人）；</li>
 *   <li>发布时校验**代数**：构建期间若有人 {@link #invalidate()}，就丢弃这次
 *       构建结果，避免「用旧数据覆盖新快照」。</li>
 * </ul>
 *
 * <h3>附带修掉的一个老问题</h3>
 *
 * <p>以前每次 {@code channels()} 都返回**新对象**，于是网关在请求中间写入的
 * 运行时字段（{@code channel.lastError}、自动补全的 {@code uid}、
 * CodeArts 轮换后的 {@code sessionId}）在请求结束后就随着对象一起被丢掉 ——
 * 界面永远看不到上游错误，日志里也只剩入口处的 `[conn]` 行。
 * 现在返回的是同一批对象（调用方仍然**不能原地修改后当作已保存**，
 * 要落盘必须显式 upsert），这些字段因此在进程内可见。
 */
final class ChannelCache {

    /** 不可变快照；null 表示尚未构建。用 volatile 让命中路径完全免锁。 */
    private volatile List<Channel> snapshot;

    /** 代数：每次失效自增。用来识别「构建期间被写过」。 */
    private int generation;

    /** 只用于保护 snapshot 的发布与 generation 的递增，不覆盖解析工作。 */
    private final Object buildLock = new Object();

    /**
     * 读快照（没有就构建）。
     *
     * @param builder 构建器（通常是「从存储读并解析」）；只在缓存失效时才会被调用
     * @return 只读视图（调用方不得增删）
     */
    List<Channel> get(java.util.concurrent.Callable<List<Channel>> builder) {
        // ① 快路径：一次 volatile 读，不取锁。
        List<Channel> current = snapshot;
        if (current != null) return current;

        int gen;
        synchronized (buildLock) {
            gen = generation;
        }
        // ② 构建在**锁外**：解析几十 KB JSON + N 次 fromJson 可能耗时数毫秒，
        //    把它放进锁里会让这段时间内所有读线程排队。
        List<Channel> built;
        try {
            built = builder.call();
        } catch (Exception e) {
            // 构建失败（存储损坏）时返回空清单而不是抛：网关应该继续可用，
            // 由调用方报「没有渠道」而不是整个进程崩掉。
            built = new ArrayList<>();
        }
        if (built == null) built = new ArrayList<>();
        List<Channel> next = Collections.unmodifiableList(built);

        // ③ 发布：只有「构建期间没人写过」才装上，否则丢弃这次结果。
        synchronized (buildLock) {
            if (generation != gen) {
                // 期间被 invalidate 过：我们要么已经有更新的快照，要么让别人重建。
                List<Channel> now = snapshot;
                return now != null ? now : next;
            }
            snapshot = next;
        }
        return next;
    }

    /** 让缓存失效（任何写操作之后必须调用）。 */
    void invalidate() {
        synchronized (buildLock) {
            generation += 1;
            snapshot = null;
        }
    }

    /** 当前是否持有有效快照（测试与诊断用）。 */
    boolean isLoaded() {
        return snapshot != null;
    }
}
