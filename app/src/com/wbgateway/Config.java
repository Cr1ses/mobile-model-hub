package com.wbgateway;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 配置存储：API Key、端口、渠道清单。
 *
 * 用 SharedPreferences 而不是文件：Android 上它随应用卸载自动清理，
 * 且不需要处理存储权限。
 */
public class Config implements Gateway.Store {

    private static final String PREF = "modelhub";
    private static final String KEY_API = "apiKey";
    private static final String KEY_PORT = "port";
    private static final String KEY_CHANNELS = "channels";
    private static final String KEY_LAN = "lan";
    /** 反封号：全局配置（档位 / Key 轮换）。 */
    private static final String KEY_GUARD_CONFIG = "guardConfig";
    /** 反封号：运行时状态（冷却 / 计数 / 事件）。必须跨重启保留。 */
    private static final String KEY_GUARD_STATE = "guardState";

    private final SharedPreferences prefs;

    /**
     * 渠道清单的进程级缓存。
     *
     * <p>为什么是 **static**（进程级）而不是每个 Config 一份：
     * {@code MainActivity} 与 {@code GatewayService} 各自 {@code new Config(this)}，
     * 底层是同一个 SharedPreferences 文件。若缓存分实例持有，界面改完渠道后
     * 网关那一侧还拿着旧快照 —— 用户会看到「勾选了模型但调用仍报已关闭」。
     * 进程级一份 + 写后失效，两边就永远一致。
     *
     * <p>安全性来自「唯一的写入口」：{@code channels()} 的所有修改都经由
     * {@link #saveChannels}，它写完立即 {@link ChannelCache#invalidate()}。
     * 也就是说缓存只在「没人写过」的窗口内有效。
     */
    private static final ChannelCache CHANNEL_CACHE = new ChannelCache();

    public Config(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /**
     * 丢弃渠道缓存（仅用于诊断/测试；正常写入路径会自动失效）。
     *
     * <p>只在「绕过 Config 直接改了 SharedPreferences」之后才需要手动调用 ——
     * 项目内没有这种代码，所以它基本只服务于离线验证。
     */
    public static void invalidateChannelCache() {
        CHANNEL_CACHE.invalidate();
    }

    /** 渠道缓存是否已构建（诊断用）。 */
    static boolean channelCacheLoaded() {
        return CHANNEL_CACHE.isLoaded();
    }

    /** 网关自己的 API Key（客户端调用时用）；首次生成后保持不变。 */
    public String apiKey() {
        String existing = prefs.getString(KEY_API, "");
        if (existing != null && !existing.trim().isEmpty()) return existing.trim();
        String generated = "wbg-" + UUID.randomUUID().toString().replace("-", "");
        prefs.edit().putString(KEY_API, generated).commit();
        return generated;
    }

    public void setApiKey(String key) {
        prefs.edit().putString(KEY_API, key == null ? "" : key.trim()).commit();
    }

    /** 监听端口，默认 8787。 */
    public int port() {
        return prefs.getInt(KEY_PORT, 8787);
    }

    public void setPort(int port) {
        prefs.edit().putInt(KEY_PORT, port).commit();
    }

    /** 是否监听 0.0.0.0（局域网可访问）；默认 false，只听 127.0.0.1。 */
    public boolean lan() {
        return prefs.getBoolean(KEY_LAN, false);
    }

    public void setLan(boolean lan) {
        prefs.edit().putBoolean(KEY_LAN, lan).commit();
    }

    /**
     * 读取全部渠道。
     *
     * <p>⚠ 这是网关**热路径**上的方法（每条转发请求至少调一次），实现要点：
     * <ul>
     *   <li>命中 {@link ChannelCache} 时直接返回，**不碰 SharedPreferences、不解析 JSON**；</li>
     *   <li>未命中时解析一次并缓存；</li>
     *   <li>任何写入（{@link #saveChannels}）都会让缓存失效，所以不会读到旧值。</li>
     * </ul>
     *
     * <p>返回的清单**不可增删**（是只读视图），但里面的 {@link Channel} 是活对象 ——
     * 网关在请求中间补的运行时字段（`lastError` / `uid` / `sessionId`）因此对
     * 界面可见。要持久化仍然必须显式 {@link #upsertChannel}。
     */
    public List<Channel> channels() {
        return CHANNEL_CACHE.get(this::loadChannels);
    }

    /** 从存储解析渠道（只在缓存失效时执行）。 */
    private List<Channel> loadChannels() {
        List<Channel> out = new ArrayList<>();
        String raw = prefs.getString(KEY_CHANNELS, "");
        if (raw == null || raw.trim().isEmpty()) return out;
        boolean migrated = false;
        JSONArray arr;
        try {
            arr = new JSONArray(raw);
        } catch (Exception e) {
            return out;
        }
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Channel c = Channel.fromJson(o);
                // 迁移：早期版本在取不到真实昵称时把「渠道显示名」当昵称存了下来，
                // 于是界面显示成「Qoder（中国版） · Qoder（中国版）」，看着像重复渲染。
                // 这里在读入时清掉这类无信息量的昵称（不改写存储，只影响内存表现）。
                if (c.nickname.equals(c.name) || c.nickname.equals(c.loginType)) {
                    c.nickname = "";
                }
                // ⚠ deviceMid 的落盘：Channel.fromJson 会给老渠道补一个设备号，
                // 但那只是**内存里**的值。如果这个值不回写，下次 channels()
                // 又读原始 JSON、又补一个**新**的随机 UUID —— 于是每次读取都换设备。
                // 后果正是上游说的 `3012 unusual activity`：同一个令牌、
                // 每个请求都来自一台陌生设备。
                //
                // 只在该字段原本缺失时才写回，避免每次读渠道都触发一次磁盘写。
                if (!c.deviceMid.isEmpty() && !c.deviceMid.equals(o.optString("deviceMid", ""))) {
                    try {
                        o.put("deviceMid", c.deviceMid);
                        migrated = true;
                    } catch (Exception ignored) {
                    }
                }
                out.add(c);
            }
        } catch (Exception ignored) {
        }
        // 一次写回所有补齐的字段（commit 而非 apply：这是身份标识，
        // 丢了等于换设备，宁可多一次同步写）。
        //
        // ⚠ 这里**直接写**而非走 saveChannels：saveChannels 会让缓存失效，
        //   而我们正处在「构建缓存」的过程中 —— 让它失效只会导致下一次读再次
        //   全量解析（迁移是幂等的，第二次不会再到这个分支，但白跑一遍解析）。
        if (migrated) {
            prefs.edit().putString(KEY_CHANNELS, arr.toString()).commit();
        }
        return out;
    }

    /** 保存全部渠道。 */
    /**
     * 保存渠道清单。
     *
     * <p>⚠ 必须用 `commit()` 而不是 `apply()`：渠道配置（尤其模型勾选）
     * 是用户刚做的操作，`apply()` 是**异步落盘**，进程随后被系统回收
     * （或用户划掉最近任务）时写入会丢 —— 表现就是「勾选好的模型
     * 重启后全没了、于是调用报模型已关闭」。
     *
     * <p>代价是主线程上有一次磁盘写（几 KB），相对丢配置可接受。
     */
    public void saveChannels(List<Channel> channels) {
        JSONArray arr = new JSONArray();
        for (Channel c : channels) arr.put(c.toJson());
        prefs.edit().putString(KEY_CHANNELS, arr.toString()).commit();
        // 写后必须失效：否则网关那一侧会继续用旧快照路由。
        CHANNEL_CACHE.invalidate();
    }

    /**
     * 新增或更新一个渠道（按 id 匹配）。
     *
     * <p>⚠ 必须真的按 id 替换，而不是「拿整份清单改完再整体写回」：
     * 后者会在「网关线程补 uid」与「界面改模型开关」并发时互相覆盖。
     * 这里先把缓存快照的**当前内容**读出来（命中缓存，不解析 JSON），
     * 只替换目标那一条。
     */
    public void upsertChannel(Channel next) {
        if (next == null || next.id == null || next.id.isEmpty()) return;
        List<Channel> list = new ArrayList<>(channels());
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(next.id)) {
                list.set(i, next);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(next);
        saveChannels(list);
    }

    /** 删除一个渠道。 */
    public void removeChannel(String id) {
        List<Channel> list = channels();
        List<Channel> kept = new ArrayList<>();
        for (Channel c : list) {
            if (!c.id.equals(id)) kept.add(c);
        }
        saveChannels(kept);
    }

    /**
     * 按 id 查找渠道（命中缓存，O(n) 但 n 是渠道数，且不解析 JSON）。
     *
     * @return 找不到返回 null
     */
    public Channel findChannel(String id) {
        if (id == null || id.isEmpty()) return null;
        for (Channel c : channels()) {
            if (id.equals(c.id)) return c;
        }
        return null;
    }

    // -----------------------------------------------------------------------
    // 反封号状态（见 RiskGuard）
    // -----------------------------------------------------------------------

    /**
     * 冷却 / 计数必须用 `commit()` 同步落盘。
     *
     * <p>为什么不能用 `apply()`：用户在「风控冷却中」时最常做的动作就是
     * 划掉任务重开 App。apply 是异步写，进程被杀时可能还没落盘 ——
     * 重开之后冷却归零，用户又去撞一次，风控从「临时」升级成「封号」。
     * 这里的写入只有几 KB、且已经节流（见 RiskGuard.persist），代价可接受。
     */
    @Override
    public String riskStateJson() {
        return prefs.getString(KEY_GUARD_STATE, "");
    }

    @Override
    public void saveRiskStateJson(String json) {
        prefs.edit().putString(KEY_GUARD_STATE, json == null ? "" : json).commit();
    }

    @Override
    public String riskConfigJson() {
        return prefs.getString(KEY_GUARD_CONFIG, "");
    }

    @Override
    public void saveRiskConfigJson(String json) {
        prefs.edit().putString(KEY_GUARD_CONFIG, json == null ? "" : json).commit();
    }

    /** 便捷读取（界面用；没有配置时返回默认档位）。 */
    public RiskGuard.Config guardConfig() {
        String raw = riskConfigJson();
        if (raw == null || raw.trim().isEmpty()) return new RiskGuard.Config();
        try {
            return RiskGuard.Config.fromJson(new org.json.JSONObject(raw));
        } catch (Exception e) {
            return new RiskGuard.Config();
        }
    }

    /** 保存反封号配置（同时刷新 RiskGuard 的缓存）。 */
    public void saveGuardConfig(RiskGuard.Config cfg) {
        if (cfg == null) return;
        RiskGuard g = RiskGuard.sharedOrNull();
        if (g != null) {
            // guard.saveConfig 内部会经 store（即本对象）落盘，不要再写一遍
            g.saveConfig(cfg);
        } else {
            saveRiskConfigJson(cfg.toJson().toString());
        }
    }
}
