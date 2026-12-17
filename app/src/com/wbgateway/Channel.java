package com.wbgateway;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个账号渠道。
 *
 * 两类渠道共用这个结构：
 *   - **登录型**（kind = LOGIN）：WorkBuddy / Qoder / ZCode / Raccoon，
 *     凭据由 App 内的扫码登录或网页登录获得，`credential` 里存 token；
 *   - **代理型**（kind = PROXY）：手动填 BaseURL + API Key 的 OpenAI 兼容上游。
 *
 * 渠道 id 同时是对外模型前缀：id=cn 时模型 id 写作 cn:glm-5.3。
 */
public class Channel {

    /**
     * CodeArts 会话标识的轮换周期：2 小时。
     *
     * <p>与华为云临时凭据（约 2 小时）同寿命：凭据换了、会话也换，看起来就是
     * 「一个工作日里的正常使用」，而不是「一台设备永远一个会话」。
     */
    public static final long SESSION_ROTATE_MS = 2L * 60L * 60L * 1000L;

    /** 代理型：手动填 Key。 */
    public static final String KIND_PROXY = "proxy";
    /** 登录型：App 内登录后自动拿到凭据。 */
    public static final String KIND_LOGIN = "login";

    /** 渠道 id：小写字母开头，只含小写字母/数字/短横线，≤16 字符。 */
    public String id = "";
    /** 展示名。 */
    public String name = "";
    /** KIND_PROXY / KIND_LOGIN。 */
    public String kind = KIND_PROXY;
    /** 上游基址，如 https://api.deepseek.com/v1（末尾不带斜杠）。 */
    public volatile String baseUrl = "";
    /** 上游 API Key 池；代理型用。 */
    public volatile List<String> apiKeys = new ArrayList<>();
    /** 是否启用。 */
    public volatile boolean enabled = true;
    /**
     * 手动指定的模型清单（逗号分隔）。
     * 上游 /models 拉不到时用它兜底（例如某些网关不实现该端点）。
     */
    public volatile List<String> manualModels = new ArrayList<>();
    /** 上次从上游拉到的模型清单（缓存）。 */
    public volatile List<String> cachedModels = new ArrayList<>();
    /**
     * 上游下发的模型规格（模型 id → 展示名/上下文/输出/图片/推理档位）。
     *
     * <p>为什么要存下来：上游的 `data.models[]` 里带了
     * `name` / `maxInputTokens` / `maxOutputTokens` / `supportsImages` / `reasoning`，
     * 这是**账号真实可用**的规格。`ModelMeta` 里那张静态表只是兜底，
     * 遇到新模型会显示成「未知」。存下上游的值，界面就能显示真实名与真实窗口。
     *
     * <p>用 Map 而不是并入 {@link #cachedModels}：模型清单要保序（界面上按上游顺序排），
     * 而且规格是「附加信息」，缺失时界面仍应正常显示模型 id。
     */
    public java.util.Map<String, ModelSpec> modelSpecs = new java.util.LinkedHashMap<>();
    /** 缓存时间戳（毫秒）。 */
    public volatile long modelsUpdatedAt = 0L;
    /** 上次错误信息（仅展示用）。 */
    public volatile String lastError = "";

    /**
     * 用户拖拽排出来的名次：**1 起**，{@link ChannelOrder#UNSET}(0) = 没排过。
     *
     * <p>为什么存名次而不是存一个 id 数组：名次跟着渠道走，
     * 渠道被删除 / 重新登录覆盖时不需要额外维护一份「顺序表」，
     * 也不会出现「顺序表里有个已经不存在的 id」这种脏数据。
     *
     * <p>命名冲突注意：这个字段叫 order，名字短、容易和字符串排序混淆 ——
     * 它只表示列表位置，不参与任何业务逻辑（网关路由与模型清单都不看它）。
     */
    public int order = ChannelOrder.UNSET;

    /**
     * 界面标题：`渠道名 · 昵称`，**昵称与渠道名相同时不重复拼接**。
     *
     * <p>为什么需要这个判断：登录时若上游没给真实昵称，早期版本会回填成
     * `spec.displayName`（渠道名）。拼出来就是
     * 「Qoder（中国版） · Qoder（中国版）」—— 用户会以为界面重复渲染了，
     * 其实是同一个值显示了两次。
     *
     * @return 可直接显示的标题（纯函数，便于离线验证）
     */
    public String displayTitle() {
        String base = name.isEmpty() ? loginType : name;
        if (nickname.isEmpty()) return base;
        // 昵称没有信息量时不拼：等于渠道名，或等于登录类型
        if (nickname.equals(name) || nickname.equals(loginType)) return base;
        return base + " · " + nickname;
    }
    /**
     * 被用户关掉的模型 id 集合。
     *
     * 存「关掉的」而不是「打开的」：新增模型（上游更新清单）默认可用，
     * 用户不必每次刷新后重新勾选一遍。
     */
    public List<String> disabledModels = new ArrayList<>();

    // ---- 登录型渠道专用 ----

    /** 登录渠道的类型标识：workbuddy / workbuddy-cn / qoder / qodercn / zcode / raccoon。 */
    public String loginType = "";
    /** access token（登录后写入）。 */
    public volatile String accessToken = "";
    /** refresh token。 */
    public String refreshToken = "";
    /** token 过期时间（毫秒时间戳，0 表示未知）。 */
    public volatile long expiresAt = 0L;
    /** 凭据归属站点（如 www.workbuddy.ai）。 */
    public String domain = "";
    /** 账号昵称（登录后从 token 或账号接口读出）。 */
    public volatile String nickname = "";
    /** 企业/租户 id（部分上游要用）。 */
    public String enterpriseId = "";
    /** 扫码登录过程中的 state（仅登录期间用，不持久化）。 */
    public String loginState = "";
    /**
     * Qoder 的设备 machine_id。
     *
     * 为什么必须存：Qoder 的令牌与 machine_id 绑定，续期时要原样带回，
     * 换一个 id 续期会被上游拒绝（表现为「刷新一直失败，只能重新登录」）。
     */
    public String machineId = "";
    /**
     * Qoder 的账号 uid。
     *
     * <p>为什么必须存：cosy 签名的 {@code info} 载荷里要带 uid，且
     * {@code cosy-user} 头也用它；缺了就签不出能被网关接受的请求
     * （表现为 403 Signature invalid）。
     */
    public volatile String uid = "";
    /**
     * Qoder 的 jobToken 换来的 `jt-…` 令牌（cosy 身份里的 `security_oauth_token`）。
     *
     * <p>为什么必须单独存：cosy 的 Bearer 载荷里那段**加密身份**要求
     * `security_oauth_token` 是 jobToken 交换的产物。直接把 PAT 放进去会被
     * 上游判成「登录态过期」，回 `{"code":"105","message":"Login expired"}`
     * —— 签名完全正确，所以看不出是令牌类型错了。
     *
     * <p>详见 {@code Gateway.ensureQoderOauthToken}。
     */
    public volatile String qoderOauthToken = "";
    /** 上面的 `jt-…` 令牌的过期时间（毫秒时间戳，0 表示未知）。 */
    public volatile long qoderOauthExpiresAt = 0L;
    /** refresh_token 自身的过期时间（毫秒时间戳，0 表示未知）。 */
    public long refreshExpiresAt = 0L;
    /** ZCode 的 zcode JWT（与业务 access_token 分开存）。 */
    public volatile String zcodeJwt = "";
    /**
     * ZCode 的稳定设备标识（`X-Device-Mid`）。
     *
     * <p>为什么必须存下并在每次请求原样重发：`zcode.z.ai` 的 plan 通道
     * 会按设备指纹做风控，官方客户端**首次生成后永久复用**同一个 UUIDv4。
     * 逐请求随机会被判成「异常设备」——表现是能登录、但聊天与额度请求
     * 稳定 401/3007，且报错里看不出原因。
     *
     * <p>老版本渠道里这个字段是空的，读入时按 id 补一个并落盘
     * （见 {@link #fromJson}）：换 id 会让上游认为换了设备，所以只在
     * 缺失时生成一次，之后永远复用。
     */
    public volatile String deviceMid = "";
    /** Raccoon 的组织标识（个人账号为空串，但客户端总是发这个头）。 */
    public String officeIdentity = "";
    /**
     * Raccoon 的设备标识（`X-Client-Device-ID`）。
     *
     * <p>⚠ 2026-12-14 按 dsh-our-free-model 复核：插件里 Raccoon 的凭据
     * **没有** `device_id` 字段（只有 TRAE 那套渠道有），所以
     * `raccoonHeaders()` 实际永远不会发这个头，聊天链路更是明确不发。
     * 本字段保留只为两件事：① 老版本曾写入过该值，读回时不能丢；
     * ② 若将来上游真的下发设备标识，改一处就能接上。
     * **当前不会发出去**（{@code requestRaccoon} 收到空串即跳过）。
     *
     * <p>为什么单独一个字段而不是复用 {@code deviceMid}：两者属于**不同上游**
     * 的设备体系（ZCode 发 `X-Device-Mid`、Raccoon 发 `X-Client-Device-ID`），
     * 若共用同一个值，两个上游之间就多了一条可关联的标记。
     */
    public volatile String raccoonDeviceId = "";
    /**
     * CodeArts 的会话标识（`Chat-Id` / `Session-Id`）。
     *
     * <p>为什么必须稳定：上游按这组标识算「一个会话」，并限制**每账号 3 个
     * 并发会话**。早期版本每个请求随机生成 → 每个请求各算一个新会话，两三个
     * 客户端并发就会撞上限（表现为莫名 429，但额度充足）。
     *
     * <p>用固定值也有代价：会话长期不换，上游侧的上下文缓存会一直增长。
     * 所以每 {@link #SESSION_ROTATE_MS} 换一次（2 小时，与临时凭据同时长）。
     */
    public volatile String sessionId = "";
    /** sessionId 的生成时间（毫秒），用于定期轮换。 */
    public volatile long sessionAt = 0L;

    // —— 反封号：单渠道覆盖 ——
    /**
     * 反封号档位：空串 = 跟随全局；`off` = 不保护；`relaxed` = 更宽松；
     * `conservative` = 更保守。
     */
    public String guardLevel = "";
    /**
     * 每日请求上限：0 = 按档位；-1 = 不限；>0 = 自定义次数。
     *
     * <p>客户端的重试循环是烧额度、触发风控的头号原因，所以这个上限是硬闸门：
     * 到点直接拒绝，不再向上游发任何请求。
     */
    public int guardDailyCap = 0;

    // —— 指纹伪装（见 Fingerprint）——
    /**
     * 单渠道指纹档位：空串 = 跟随全局；{@code off} / {@code balanced} / {@code strict}。
     *
     * <p>为什么允许单渠道覆盖：七个上游对「客户端身份」的松紧程度差得很远 ——
     * 自填 API Key 的代理型上游连 UA 都不看，而 WorkBuddy 少一个会话头就回
     * 11128。用一把全局开关要么在严的上游不够、要么在松的上游多此一举。
     */
    public volatile String fpMode = "";

    /**
     * 指纹需要**跨请求稳定**的那些值（键 → 值，随渠道一起落盘）。
     *
     * <p>里面通常只有 {@code install} / {@code session} / {@code uabuild} 几个键，
     * 由 {@link Fingerprint#stable} 首次生成后永远复用。
     *
     * <p>为什么必须落盘：上游按「同一个令牌是否来自同一台设备」判风险。
     * 逐请求随机会让同一个账号看起来在每台设备上各出现一次 —— 这正是
     * ZCode {@code 3012 unusual activity} 的触发条件，本项目为这个坑付过代价
     * （见 {@link #deviceMid} 的注释）。所以这里存的是**身份**，不是缓存。
     */
    private java.util.Map<String, String> fpValues = new java.util.LinkedHashMap<String, String>();

    /** 取指纹稳定值的可写视图（{@link Fingerprint#stable} 用；回写由 {@link #fpMapSave} 负责）。 */
    java.util.Map<String, String> fpMap() {
        if (fpValues == null) fpValues = new java.util.LinkedHashMap<String, String>();
        return fpValues;
    }

    /**
     * 把指纹稳定值写回存储。
     *
     * <p>⚠ 这些值一旦下次启动重新随机，上游看到的就是「换了一台设备」。所以必须
     * 立即落盘（走 {@link Config#persistFingerprintValues}）。
     *
     * <p>热路径代价：只有某个键**首次生成**时才会走到落盘，之后每次都是纯内存读 ——
     * 也就是说每条聊天请求不会因此多一次磁盘写。
     */
    void fpMapSave(java.util.Map<String, String> values) {
        if (values == null) return;
        fpValues = values;
        Config.persistFingerprintValues(id, new java.util.LinkedHashMap<String, String>(values));
    }

    // —— 华为 CodeArts（华为云临时凭据 + AK/SK 签名）——
    //
    // 为什么不用 accessToken：CodeArts 调 InferHub 走的是华为云
    // SDK-HMAC-SHA256 签名，要 AK / SK / security_token 三件套；
    // 而这三件有效期约 2 小时，靠 refreshToken + DPoP 私钥续期。
    /** 临时凭据：access key。 */
    public String accessKeyId = "";
    /** 临时凭据：secret key。 */
    public String secretAccessKey = "";
    /** 临时凭据：安全令牌（不带它华为会说「access key not found」）。 */
    public String securityToken = "";
    /** DPoP 私钥 JWK（续期时复用，丢了就只能重新登录）。 */
    public String dpopJwk = "";
    /** 登录时生成的 PKCE code_verifier（续期要带同一个）。 */
    public String codeVerifier = "";

    /** 当前可用的模型清单：缓存优先，其次手动，去重。 */
    /** 渠道提供的**全部**模型（含被关掉的），去重。 */
    public List<String> allModels() {
        // 用 LinkedHashSet 去重：原来是 `out.contains()` 逐条查，模型多时是 O(n²)，
        // 而这个方法在路由热路径上（每条请求至少一次）。
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        for (String m : cachedModels) {
            if (m != null) {
                String t = m.trim();
                if (!t.isEmpty()) seen.add(t);
            }
        }
        for (String m : manualModels) {
            if (m != null) {
                String t = m.trim();
                if (!t.isEmpty()) seen.add(t);
            }
        }
        return new ArrayList<>(seen);
    }

    // -----------------------------------------------------------------------
    // 模型别名索引（路由热路径）
    // -----------------------------------------------------------------------

    /**
     * 模型 id / 展示名的索引：小写别名 → 内部 id。
     *
     * <h3>为什么需要它</h3>
     *
     * <p>路由（裸模型 id → 渠道）与「真实名 → 内部 key」的解析**每条请求都会走**，
     * 而原来的实现是三重线性扫描：{@code allModels()} 每次新建列表并逐条
     * {@code contains} 去重（O(n²)），再对每个 id 调 {@code displayNameOf}
     * （内部又查一次 Map + 静态表，大小写不敏感的回退还是 O(表大小)）。
     * 渠道模型多的时候，单条请求就要做上千次字符串比较。
     *
     * <p>现在改成**一次性建索引**：键是小写别名（内部 id、展示名、规格名），
     * 值统一是内部 id。命中即 O(1)。
     *
     * <h3>失效</h3>
     *
     * <p>索引以「模型清单内容指纹」为版本（{@link #modelIndexSignature()}）：
     * 清单或规格一变指纹就变，下一次查询自动重建。缓存对象本身可由
     * {@link ChannelCache} 长期持有，不需要额外的失效回调。
     *
     * <p>语义与原实现保持一致：精确 id 由调用方先判；索引覆盖
     * 展示名精确 / 大小写不敏感。别名冲突时**内部 id 优先**
     * （先写入者赢），这与「精确 id 最可信」的直觉一致。
     */
    private volatile ModelIndex modelIndex;

    /** 索引与其签名打包成不可变对象，避免两个字段分开更新造成「新表配旧签名」。 */
    private static final class ModelIndex {
        final int sig;
        /** 小写别名 → 内部 id。 */
        final java.util.Map<String, String> aliases;
        /** 内部 id 的**原样**集合（用于「精确命中内部 id」的 O(1) 判定）。 */
        final java.util.Set<String> exactIds;
        /** 去重后的全部内部 id（`allModels()` 的快照，路由/列表复用）。 */
        final List<String> all;
        /** 内部 id → 展示名（建索引时顺手算好，`/v1/models` 直接用）。 */
        final java.util.Map<String, String> displayNames;

        ModelIndex(int sig, java.util.Map<String, String> aliases, java.util.Set<String> exactIds,
                   List<String> all, java.util.Map<String, String> displayNames) {
            this.sig = sig;
            this.aliases = aliases;
            this.exactIds = exactIds;
            this.all = all;
            this.displayNames = displayNames;
        }
    }

    /**
     * 模型清单的「版本指纹」：任何影响别名的输入变化都会让它变。
     *
     * <h3>为什么不能用「条数」拼签名</h3>
     *
     * <p>原来是 {@code cachedModels.size() + "/" + manualModels.size() + ...}。
     * 只要用户做的是**等量替换**（把代理渠道的模型清单从 `a,b` 改成 `a,c`），
     * 所有 size 都不变、`modelsUpdatedAt` 在 `saveProxy` 这条路径上也不更新 ——
     * 指纹完全相同，索引就永远不重建。后果是三条能同时被用户看到的怪现象：
     * <ol>
     *   <li>新模型（`c`）在 `/v1/models` 里列着，但按名字调用报「模型不存在」；</li>
     *   <li>已删除的旧模型（`b`）仍能被解析并转发到上游 → 上游报错；</li>
     *   <li>只能靠重启 App 恢复。</li>
     * </ol>
     *
     * <p>所以这里改成**内容哈希**：{@code modelEpoch} 计数器虽然更便宜，
     * 但要记住每一个写入点（刷新目录、勾选开关、手动加模型、规格回写、
     * 登录完成回写…），漏一个就会复发；内容哈希是「不可能漏」的。
     * 代价是每次查询多一次 O(n) 扫描（n≈84，String.hashCode 有缓存），
     * 比原来 5 段字符串拼接的 4~5 次分配更便宜。
     */
    private int modelIndexSignature() {
        int h = 17;
        for (String m : cachedModels) h = h * 31 + (m == null ? 0 : m.hashCode());
        h = h * 31 + cachedModels.size();
        for (String m : manualModels) h = h * 31 + (m == null ? 0 : m.hashCode());
        h = h * 31 + manualModels.size();
        h = h * 31 + modelSpecs.size();
        h = h * 31 + (int) (modelsUpdatedAt ^ (modelsUpdatedAt >>> 32));
        // ⚠ 刻意**不**混入 disabledModels.size()：aliasIndex() 从头到尾都不读
        //   它，混进来只会让「勾一个模型」白白触发一次全量重建。
        return h;
    }

    /** 小写别名索引（必要时重建）。字段是 volatile：重建后对其他线程立即可见。 */
    private ModelIndex aliasIndex() {
        int sig = modelIndexSignature();
        ModelIndex cur = modelIndex;
        if (cur != null && sig == cur.sig) return cur;

        java.util.Map<String, String> built = new java.util.HashMap<>();
        java.util.Set<String> exact = new java.util.HashSet<>();
        java.util.Map<String, String> disp = new java.util.HashMap<>();
        List<String> all = allModels();
        // 先落内部 id：保证「id 命中」优先于「展示名命中」
        for (String id : all) {
            exact.add(id);
            putAlias(built, id, id);
            disp.put(id, computeDisplayName(id));
        }
        for (String id : all) {
            putAlias(built, disp.get(id), id);
            ModelSpec spec = modelSpecs.get(id);
            if (spec != null) putAlias(built, spec.name, id);
        }
        ModelIndex next = new ModelIndex(sig, built, exact,
                java.util.Collections.unmodifiableList(all), disp);
        modelIndex = next;
        return next;
    }

    /** 只在键有效且**尚未被占用**时写入（保证优先级：先写者赢）。 */
    private static void putAlias(java.util.Map<String, String> idx, String alias, String id) {
        if (alias == null) return;
        String key = alias.trim().toLowerCase(java.util.Locale.ROOT);
        if (key.isEmpty()) return;
        if (!idx.containsKey(key)) idx.put(key, id);
    }

    /**
     * 由**展示名**反查内部模型 id（路由用）。
     *
     * <p>客户端拿到的是真实名（`Qwen3.7-Plus`），但它回传时要能找回
     * `qmodel` 才能发请求。这里做反向映射。
     *
     * <p>匹配规则：先精确匹配 id，再精确匹配展示名，最后忽略大小写匹配。
     * 匹配不到返回 null（调用方再走别的兜底）。
     *
     * <p>性能：两条路径都是 O(1)（精确 id 走 Set、别名走 Map），
     * **不存在线性兜底**。
     */
    public String resolveModelId(String requested) {
        if (requested == null) return null;
        String key = requested.trim();
        if (key.isEmpty()) return null;
        ModelIndex idx = aliasIndex();
        // ① 精确命中内部 id（最常见路径）
        if (idx.exactIds.contains(key)) return key;
        // ② 索引：展示名精确 / 两者大小写不敏感
        return idx.aliases.get(key.toLowerCase(java.util.Locale.ROOT));
    }

    /** 界面里该渠道的模型清单是否展开（仅内存态，不持久化）。 */
    private boolean modelsExpanded = false;

    public boolean modelsExpanded() {
        return modelsExpanded;
    }

    public void setModelsExpanded(boolean expanded) {
        this.modelsExpanded = expanded;
    }

    /** 该模型是否被用户关掉。 */
    public boolean isModelDisabled(String modelId) {
        return modelId != null && disabledModels.contains(modelId);
    }

    /** 打开 / 关闭某个模型（返回是否发生了变化）。 */
    public boolean setModelEnabled(String modelId, boolean enabled) {
        if (modelId == null || modelId.trim().isEmpty()) return false;
        String id = modelId.trim();
        if (enabled) {
            return disabledModels.remove(id);
        }
        if (disabledModels.contains(id)) return false;
        disabledModels.add(id);
        return true;
    }

    /**
     * 生效的模型清单：`allModels()` 去掉被关掉的。
     *
     * 只在这一处做过滤 —— `/v1/models`、裸 id 路由、模型计数都走它，
     * 保证「界面里关掉的模型」= 「对外不可见 + 不可调用」。
     */
    /**
     * 取模型的**对外展示名**（真实名）。
     *
     * <p>为什么不能用内部 key：`qodercn:qmodel` 对用户毫无意义，
     * 而它真实是 `Qwen3.7-Plus`。客户端模型选择器里应该照真实名显示。
     *
     * <p>命中索引时 O(1)（索引重建时已经把每个 id 的展示名算好并存下来了），
     * 未命中/索引未建时回退到 {@link #computeDisplayName}。
     *
     * <p>⚠ 回退方法必须是**独立的私有方法**：如果这里直接调 {@code aliasIndex()}
     *   而索引构建又调 {@code displayNameOf}，就会无限递归。
     */
    public String displayNameOf(String modelId) {
        if (modelId == null || modelId.isEmpty()) return "";
        ModelIndex idx = modelIndex;
        // 只有「指纹仍然匹配」才敢用索引里的缓存值，否则说明清单已经变了
        if (idx != null && idx.sig == modelIndexSignature()) {
            String cached = idx.displayNames.get(modelId);
            if (cached != null && !cached.isEmpty()) return cached;
        }
        return computeDisplayName(modelId);
    }

    /**
     * 真实计算的展示名（**不查索引**，避免与 {@link #aliasIndex()} 相互递归）。
     *
     * <p>回退顺序：
     * <ol>
     *   <li>上游/内置规格表里的 `name`（最准）；</li>
     *   <li>{@link ModelMeta} 的本地已知名；</li>
     *   <li>都没有就退回 id 本身（不编造）。</li>
     * </ol>
     */
    private String computeDisplayName(String modelId) {
        ModelSpec spec = modelSpecs.get(modelId);
        if (spec != null && spec.name != null && !spec.name.isEmpty()) return spec.name;
        ModelMeta.Info info = ModelMeta.lookup(modelId);
        if (info != null && info.name != null && !info.name.isEmpty()) return info.name;
        return modelId;
    }

    /**
     * 生效的模型清单：`allModels()` 去掉被关掉的（保序）。
     *
     * <p>用 HashSet 做禁用判定：原来是 `disabledModels.contains()` 逐条线性查，
     * 而本方法同样在 `/v1/models` 与模型计数里被反复调用。
     *
     * <p>没有禁用项时直接返回索引里那份**不可变快照**，不再每次新建列表 ——
     * `/v1/models` 每轮询一次就会为每个渠道分配一次。
     */
    public List<String> effectiveModels() {
        ModelIndex idx = aliasIndex();
        List<String> all = idx.sig == modelIndexSignature() ? idx.all : allModels();
        if (disabledModels.isEmpty()) return all;
        java.util.Set<String> off = new java.util.HashSet<>(disabledModels);
        List<String> out = new ArrayList<>(all.size());
        for (String m : all) {
            if (!off.contains(m)) out.add(m);
        }
        return out;
    }

    public Channel() {
    }

    /** 便捷构造：代理型渠道。 */
    public Channel(String id, String name, String baseUrl) {
        this.id = id;
        this.name = name;
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.kind = KIND_PROXY;
    }

    /**
     * 是否已有可用凭据（登录型看 token，代理型看 Key）。
     *
     * <p>CodeArts 是**唯一没有 Bearer token 的登录型渠道**：它的凭据是华为云
     * 临时三件套（AK / SK / security_token）。只判 `accessToken` 会把它当成
     * 「没登录」—— 表现是登录成功后界面仍是「登录」按钮、网关回 401、
     * 积分/签到都点不动（这三处都先过这个方法）。
     */
    public boolean hasCredential() {
        if (KIND_LOGIN.equals(kind)) {
            if (accessToken != null && !accessToken.isEmpty()) return true;
            // 临时凭据也是凭据：三件套齐全即可用（过期由 isExpired 判断）
            return !accessKeyId.isEmpty() && !secretAccessKey.isEmpty() && !securityToken.isEmpty();
        }
        return !apiKeys.isEmpty();
    }

    /** token 是否已过期（提前 60 秒判定，避免临界失败）。 */
    public boolean isExpired() {
        if (expiresAt <= 0) return false;
        return System.currentTimeMillis() >= expiresAt - 60_000L;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", name);
            o.put("kind", kind);
            o.put("baseUrl", baseUrl);
            o.put("apiKeys", new JSONArray(apiKeys));
            o.put("enabled", enabled);
            o.put("manualModels", new JSONArray(manualModels));
            o.put("cachedModels", new JSONArray(cachedModels));
            o.put("disabledModels", new JSONArray(disabledModels));
            o.put("modelsUpdatedAt", modelsUpdatedAt);
            // 上游下发的真实规格（模型 id → 规格）；空时不写，省体积
            if (!modelSpecs.isEmpty()) {
                JSONObject specs = new JSONObject();
                for (java.util.Map.Entry<String, ModelSpec> e : modelSpecs.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    specs.put(e.getKey(), e.getValue().toJson());
                }
                o.put("modelSpecs", specs);
            }
            o.put("loginType", loginType);
            o.put("accessToken", accessToken);
            o.put("refreshToken", refreshToken);
            o.put("expiresAt", expiresAt);
            o.put("domain", domain);
            o.put("nickname", nickname);
            o.put("enterpriseId", enterpriseId);
            o.put("machineId", machineId);
            if (!uid.isEmpty()) o.put("uid", uid);
            if (!qoderOauthToken.isEmpty()) {
                o.put("qoderOauthToken", qoderOauthToken);
                o.put("qoderOauthExpiresAt", qoderOauthExpiresAt);
            }
            o.put("refreshExpiresAt", refreshExpiresAt);
            o.put("zcodeJwt", zcodeJwt);
            if (!deviceMid.isEmpty()) o.put("deviceMid", deviceMid);
            o.put("officeIdentity", officeIdentity);
            if (raccoonDeviceId != null && !raccoonDeviceId.isEmpty()) {
                o.put("raccoonDeviceId", raccoonDeviceId);
            }
            if (!sessionId.isEmpty()) {
                o.put("sessionId", sessionId);
                o.put("sessionAt", sessionAt);
            }
            if (!guardLevel.isEmpty()) o.put("guardLevel", guardLevel);
            if (guardDailyCap != 0) o.put("guardDailyCap", guardDailyCap);
            // 指纹：档位 + 稳定身份值（install / session / uabuild）。
            // 空值不写，保持老配置的体积。
            if (fpMode != null && !fpMode.isEmpty()) o.put("fpMode", fpMode);
            if (fpValues != null && !fpValues.isEmpty()) {
                JSONObject fp = new JSONObject();
                for (java.util.Map.Entry<String, String> e : fpValues.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    if (e.getValue().trim().isEmpty()) continue;
                    fp.put(e.getKey(), e.getValue().trim());
                }
                if (fp.length() > 0) o.put("fp", fp);
            }
            // 拖拽排出来的名次；没排过就不写（保持老配置的体积）
            if (order > ChannelOrder.UNSET) o.put("order", order);
            // CodeArts：临时凭据 + DPoP 私钥（续期必需，丢了得重新登录）
            if (!accessKeyId.isEmpty()) o.put("accessKeyId", accessKeyId);
            if (!secretAccessKey.isEmpty()) o.put("secretAccessKey", secretAccessKey);
            if (!securityToken.isEmpty()) o.put("securityToken", securityToken);
            if (!dpopJwk.isEmpty()) o.put("dpopJwk", dpopJwk);
            if (!codeVerifier.isEmpty()) o.put("codeVerifier", codeVerifier);
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * 是否是**已下线**的 Qoder 基址。
     *
     * <h3>为什么需要这条判断</h3>
     *
     * Qoder 曾提供过一个公开的 OpenAI 兼容端点 `api2-v2.qoder.sh/model/v1`，
     * 网关据此把它写进了国际版渠道的 `baseUrl`。2026-12-05 复核时该域名
     * **已经解析不到任何 A 记录**（NXDOMAIN）——请求连 TCP 都建不起来。
     *
     * <p>而 `baseUrl` 是**落库**的：老用户的渠道里永远留着这个死域名，
     * 升级 App 也不会自动变。症状是「登录状态好好的，一聊天就超时」，
     * 报错文本只说「无法连接」，完全指不到这个字段。所以读入时改写。
     *
     * @param baseUrl 渠道里存的基址
     * @return true 表示需要改写成当前的合法基址
     */
    static boolean isRetiredQoderBase(String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty()) return false;
        return baseUrl.contains("api2-v2.qoder.sh");
    }

    public static Channel fromJson(JSONObject o) {
        Channel c = new Channel();
        c.id = o.optString("id", "");
        c.name = o.optString("name", c.id);
        c.kind = o.optString("kind", KIND_PROXY);
        c.baseUrl = normalizeBaseUrl(o.optString("baseUrl", ""));
        c.enabled = o.optBoolean("enabled", true);
        c.modelsUpdatedAt = o.optLong("modelsUpdatedAt", 0L);
        c.apiKeys = readStringArray(o.optJSONArray("apiKeys"));
        c.manualModels = readStringArray(o.optJSONArray("manualModels"));
        c.cachedModels = readStringArray(o.optJSONArray("cachedModels"));
        c.disabledModels = readStringArray(o.optJSONArray("disabledModels"));
        // 上游下发的真实规格
        JSONObject specs = o.optJSONObject("modelSpecs");
        if (specs != null) {
            java.util.Iterator<String> keys = specs.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject one = specs.optJSONObject(k);
                if (k == null || one == null) continue;
                c.modelSpecs.put(k, ModelSpec.fromJson(one));
            }
        }
        c.loginType = o.optString("loginType", "");
        c.accessToken = o.optString("accessToken", "");
        c.refreshToken = o.optString("refreshToken", "");
        c.expiresAt = o.optLong("expiresAt", 0L);
        c.domain = o.optString("domain", "");
        c.nickname = o.optString("nickname", "");
        c.enterpriseId = o.optString("enterpriseId", "");
        c.machineId = o.optString("machineId", "");
        c.uid = o.optString("uid", "");
        c.qoderOauthToken = o.optString("qoderOauthToken", "");
        c.qoderOauthExpiresAt = o.optLong("qoderOauthExpiresAt", 0L);
        c.refreshExpiresAt = o.optLong("refreshExpiresAt", 0L);
        c.zcodeJwt = o.optString("zcodeJwt", "");
        c.deviceMid = o.optString("deviceMid", "");
        c.officeIdentity = o.optString("officeIdentity", "");
        c.raccoonDeviceId = o.optString("raccoonDeviceId", "");
        c.sessionId = o.optString("sessionId", "");
        c.sessionAt = o.optLong("sessionAt", 0L);
        c.guardLevel = o.optString("guardLevel", "");
        c.guardDailyCap = o.optInt("guardDailyCap", 0);
        c.fpMode = o.optString("fpMode", "");
        JSONObject fp = o.optJSONObject("fp");
        if (fp != null) {
            java.util.Iterator<String> fpKeys = fp.keys();
            while (fpKeys.hasNext()) {
                String k = fpKeys.next();
                String v = fp.optString(k, "");
                if (k != null && v != null && !v.trim().isEmpty()) {
                    c.fpMap().put(k, v.trim());
                }
            }
        }
        c.order = o.optInt("order", ChannelOrder.UNSET);
        c.accessKeyId = o.optString("accessKeyId", "");
        c.secretAccessKey = o.optString("secretAccessKey", "");
        c.securityToken = o.optString("securityToken", "");
        c.dpopJwk = o.optString("dpopJwk", "");
        c.codeVerifier = o.optString("codeVerifier", "");
        // 迁移：早期 CodeArts 登录没有写 `baseUrl`，存下来的渠道会把请求拼成
        // 裸的 `/chat/completions`（报「no protocol: /chat/completions」）。
        // 读到时就补上，用户不用重新登录。
        if (c.baseUrl.isEmpty()) {
            c.baseUrl = LoginProviders.chatBaseFor(c.loginType);
        }
        // 迁移：**已下线的 Qoder 国际版公开端点**。
        //
        // 老版本把 `https://api2-v2.qoder.sh/model/v1` 写进了渠道的 baseUrl。
        // 该域名 2026-12-05 已无 A 记录（NXDOMAIN），留着它等于让每条请求
        // 发往一个不存在的域名 —— 症状是「登录成功、一聊天就超时」，
        // 而且报错文本只会说「无法连接」，指不到这个字段。
        // 读到旧值时改写成当前的合法基址，用户不必重新登录。
        if (LoginProviders.isQoderFamily(c.loginType) && isRetiredQoderBase(c.baseUrl)) {
            c.baseUrl = LoginProviders.chatBaseFor(c.loginType);
            c.lastError = "已自动修正 Qoder 基址（旧端点 api2-v2.qoder.sh 已下线）";
        }
        // 迁移：Qoder 的 `uid` 字段是后加的，老渠道没存 —— 读到时尽力补。
        //
        // 不补的后果是「升级后一调用就报凭据缺少 uid」，看起来像要重新登录，
        // 其实凭据是好的。`dt-` 形态推不出来时留空，由网关如实报错。
        if (LoginProviders.isQoderFamily(c.loginType) && c.uid.isEmpty()) {
            c.uid = LoginProviders.inferQoderUid(c.accessToken);
        }
        if (c.baseUrl.isEmpty() && LoginProviders.CODEARTS.equals(c.loginType)) {
            c.baseUrl = CodeArtsLogin.API_BASE;
        }
        // 迁移：ZCode 的 `deviceMid` 是后加的，老渠道没存 —— 读到时补一个。
        //
        // 为什么必须补而不是留空：上游按设备指纹做风控，缺这个头会被判成
        // 「非官方客户端」，表现是聊天/额度稳定 401，且错误信息毫无指向性。
        // 生成一次后随渠道落盘，之后永远复用同一个值
        // （换 id 等于换设备，上游会重新判风险）。
        if (LoginProviders.ZCODE.equals(c.loginType) && c.deviceMid.isEmpty()) {
            c.deviceMid = ZcodeIdentity.newUuidV4();
        }
        return c;
    }

    /**
     * 规范化 Base URL：去首尾空白、去掉末尾的 `/`。
     *
     * <p>末尾带斜杠时拼出来是 `//chat/completions`，部分上游会 404；
     * 用户从文档里复制地址时经常带斜杠，所以在入口处统一处理。
     */
    static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static List<String> readStringArray(JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.optString(i, "");
            if (!v.trim().isEmpty()) out.add(v.trim());
        }
        return out;
    }

    /** 校验渠道 id 是否合法（同时是模型前缀，不能与保留字冲突）。 */
    public static boolean isValidId(String id) {
        if (id == null) return false;
        if (!id.matches("^[a-z][a-z0-9-]{0,15}$")) return false;
        return !(id.equals("v1") || id.equals("admin"));
    }
}
