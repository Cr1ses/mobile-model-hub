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
    /**
     * 指纹伪装：全局档位（off / balanced / strict）。
     *
     * <p>它单独一个键而**没有**塞进 {@link #KEY_GUARD_CONFIG}：体量极小的一个字符串，
     * 独立存可以让「网关线程每条请求都读」的路径不必解析一整段 JSON。
     */
    private static final String KEY_FP_MODE = "fpMode";

    private final SharedPreferences prefs;

    /**
     * 进程级最新实例（供不持有 Config 对象的 {@link Channel} 回写指纹身份用）。
     *
     * <p>为什么允许 Channel 这样反向找 Config：{@link Fingerprint#stable} 是在
     * 请求热路径上被调的，而 {@code Channel} 本身不持有存储句柄；为了这一次
     * 「首次生成身份」而给每个 Channel 塞一个 Context 引用，代价与收益不成比例。
     * 界面与网关服务都各建过一个 Config、底层是同一份 SharedPreferences，
     * 所以用哪个实例都一样。
     */
    private static volatile Config latest;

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
        latest = this;
        // 把落盘的全局档位同步进 Fingerprint 的静态字段。
        // 为什么在这里做：网关线程每请求都要读档位（热路径），不能每次都碰
        // SharedPreferences（那是一次同步 IPC）。写入路径见 setFpMode，它两处都更新。
        Fingerprint.setGlobalMode(prefs.getString(KEY_FP_MODE, Fingerprint.MODE_BALANCED));
    }

    // -----------------------------------------------------------------------
    // 指纹伪装
    // -----------------------------------------------------------------------

    /** 全局指纹档位（见 {@link Fingerprint}）。 */
    public String fpMode() {
        return Fingerprint.normalizeMode(prefs.getString(KEY_FP_MODE, Fingerprint.MODE_BALANCED));
    }

    /**
     * 设置全局指纹档位。
     *
     * <p>同步更新 {@link Fingerprint#setGlobalMode} 的静态副本，否则网关线程
     * 要到下次构造 Config 才会看到新值 —— 表现是「切了档但请求头没变」。
     */
    public void setFpMode(String mode) {
        String m = Fingerprint.normalizeMode(mode);
        prefs.edit().putString(KEY_FP_MODE, m).commit();
        Fingerprint.setGlobalMode(m);
    }

    /**
     * 把某个渠道的指纹稳定身份写回存储（由 {@link Channel#fpMapSave} 调用）。
     *
     * <p>⚠ 走 {@link #updateChannel} 而不是整体 upsert：这是请求热路径触发的写，
     * 而界面可能正在同时改模型开关。整体 upsert 会用旧快照覆盖用户的修改
     * （本项目 README 里记过一次「勾了模型又要重新登录」的同类事故）。
     *
     * <p>找不到该渠道（例如离线验证用的内存 Store，或渠道刚被删）时静默放弃：
     * 身份值仍然保存在内存对象上，本次运行内是一致的。
     */
    static void persistFingerprintValues(String channelId, java.util.Map<String, String> values) {
        Config cfg = latest;
        if (cfg == null || channelId == null || channelId.isEmpty() || values == null) return;
        try {
            cfg.updateChannel(channelId, cur -> {
                if (cur == null) return;
                cur.fpMap().putAll(values);
            });
        } catch (RuntimeException ignored) {
            // 存储失败只影响下次启动，本次请求不受影响
        }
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
                // ⚠ try/catch 必须在**循环体**里，不能包整个 for。
                //   原来它在 for 外面：任一条渠道的数据畸形（`Channel.fromJson`
                //   会调 `LoginProviders.chatBaseFor` / `ZcodeIdentity.newUuidV4`
                //   等），异常就会中断整个循环 —— **后面的渠道全部丢失**，
                //   而这份残缺清单会被缓存到下一次写入为止。用户看到的是
                //   「渠道列表里少了几个」，点刷新也没用。
                try {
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
                        o.put("deviceMid", c.deviceMid);
                        migrated = true;
                    }
                    out.add(c);
                } catch (Exception one) {
                    // 单条坏数据只丢这一条，其余照常加载 —— 一个渠道配错了
                    // 不该让整份渠道清单消失。
                }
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
            // ⚠ 写回前先确认「期间没人写过」。`raw` 是本次解析的输入，
            //   若存储里的值已经变了，说明有人刚保存过（用户勾选 / 网关续期落盘）——
            //   我们这份 arr 是旧快照，整份覆盖回去会**静默回退用户的修改**。
            //
            //   放弃写回是安全的：任何 saveChannels 序列化的都是 Channel 活对象，
            //   而 deviceMid 就设在这些对象上，所以「别人写的那份」已经含迁移结果。
            String now = prefs.getString(KEY_CHANNELS, "");
            if (now != null && now.equals(raw)) {
                prefs.edit().putString(KEY_CHANNELS, arr.toString()).commit();
            }
        }
        return out;
    }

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
    public synchronized void saveChannels(List<Channel> channels) {
        JSONArray arr = new JSONArray();
        for (Channel c : channels) arr.put(c.toJson());
        prefs.edit().putString(KEY_CHANNELS, arr.toString()).commit();
        // 写后必须失效：否则网关那一侧会继续用旧快照路由。
        CHANNEL_CACHE.invalidate();
    }

    /**
     * 原子地「重新取当前对象 → 就地改 → 写回」。
     *
     * <h3>为什么必须有它</h3>
     *
     * <p>{@link ChannelCache} 改成返回**同一批活对象**之后，「对象身份」这件事就变了：
     * 界面拿到的 Channel 是历史快照，而网关线程可能已经用 {@code upsertChannel}
     * 把同一个 id 换成了**新对象**（token 续期、自动补 uid、模型目录刷新）。
     * 如果界面拿着旧对象整体 upsert，就会把那些更新的字段（新 token / 新 uid /
     * 新模型清单）一起覆盖回旧值 —— 用户只是勾了一个开关，却突然被要求「重新登录」。
     *
     * <p>这个入口保证：改动永远作用在**当前**对象上，且读-改-写整体串行。
     *
     * @param id      渠道 id
     * @param updater 就地修改回调（入参一定是最新的那个 Channel 实例）
     * @return 是否找到了该渠道
     */
    public boolean updateChannel(String id, ChannelUpdater updater) {
        if (id == null || id.isEmpty() || updater == null) return false;
        synchronized (this) {
            List<Channel> list = new ArrayList<>(channels());
            for (Channel cur : list) {
                if (!id.equals(cur.id)) continue;
                updater.apply(cur);
                saveChannels(list);
                return true;
            }
            return false;
        }
    }

    /** {@link #updateChannel} 的回调。 */
    public interface ChannelUpdater {
        void apply(Channel current);
    }

    /**
     * 新增或更新一个渠道（按 id 匹配）。
     *
     * <p>⚠ 这里是「读整份清单 → 改 → 写回」，**必须串行**：网关线程补 uid /
     * 续期落盘与界面改模型开关是两条并行路径，不加锁时两者各自基于同一快照，
     * 后写者会整体覆盖前者（典型现象：续期成功了但没落盘 → 下一次请求仍用旧
     * token → 好好的账号突然 401；或「勾了模型又弹回去」）。
     *
     * <p>⚠ 锁顺序：{@code Config 对象锁 → ChannelCache.buildLock → prefs 内部锁}。
     * 持有本锁时**不得**调用 RiskGuard 的同步方法（那把锁独立持有 prefs，
     * 混用会引入 ABBA）。目前没有任何路径这么做。
     */
    public synchronized void upsertChannel(Channel next) {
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
    public synchronized void removeChannel(String id) {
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
