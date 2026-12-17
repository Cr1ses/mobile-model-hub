package com.wbgateway;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型元数据表：把上游 id 翻译成「人话」。
 *
 * ## 为什么需要
 *
 * 上游的模型 id 对人不友好，界面上只看到 `model-a` 或
 * `glm-5.3-flash` 根本判断不了该用哪个：
 *
 * ```text
 * ❌ ☑ cmodel          ← Cantus？上下文多少？能看图吗？全靠猜
 * ✅ ☑ Cantus   Qoder 专用 · 上下文 180K · 输出 32K · 推理 xhigh… · 支持图片
 * ```
 *
 * 表里的数值来自桌面版插件里**已实测**的模型定义
 * （`workbuddyModels` / `qoderModels` / `raccoonModels` / `zcodeModels`），
 * 不是猜的：上下文窗口、最大输出、推理档位、是否支持图片都是上游真实声明。
 *
 * ## 查不到怎么办
 *
 * 用户自己加的代理渠道（DeepSeek 官方、硅基流动…）模型名上游会直接给，
 * 这里查不到就**原样显示 id** —— 不编造元数据，也不隐藏该行。
 *
 * @author modelhub
 */
public final class ModelMeta {

    /** 一条模型信息。 */
    public static final class Info {
        /** 展示名（人类可读）。 */
        public final String name;
        /** 上下文窗口（token），0 表示未知。 */
        public final int contextWindow;
        /** 最大输出（token），0 表示未知。 */
        public final int maxOutput;
        /** 是否支持图片输入。 */
        public final boolean supportsImages;
        /** 推理档位；空表示非推理模型。 */
        public final List<String> efforts;

        Info(String name, int contextWindow, int maxOutput, boolean supportsImages, List<String> efforts) {
            this.name = name;
            this.contextWindow = contextWindow;
            this.maxOutput = maxOutput;
            this.supportsImages = supportsImages;
            this.efforts = efforts;
        }

        /** 一句话规格，如「上下文 1M · 输出 128K · 推理 low/high · 支持图片」。 */
        public String specLine() {
            StringBuilder sb = new StringBuilder();
            if (contextWindow > 0) sb.append("上下文 ").append(shortTokens(contextWindow));
            if (maxOutput > 0) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("输出 ").append(shortTokens(maxOutput));
            }
            if (efforts != null && !efforts.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("推理 ").append(joinEfforts(efforts));
            }
            if (supportsImages) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("支持图片");
            }
            return sb.toString();
        }

        private static String joinEfforts(List<String> list) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append('/');
                sb.append(list.get(i));
            }
            return sb.toString();
        }
    }

    /**
     * 把 token 数写成 128K / 1M 这种好读的形式。
     *
     * <p>用 **1024 进制**：模型窗口本身是 2 的幂（131072 = 128×1024），
     * 用 1000 进制会显示成 `131K`，既不是常见写法也不好看。
     * 上游给的值多数是「人类的整数」如 200000 / 1000000，那时仍按 1024 算会得到
     * `195K` —— 所以做个折中：**先看能不能被 1024 整除**，能就按 1024 报，
     * 不能就按 1000 报（这样 200000 → 200K、131072 → 128K，两者都符合直觉）。
     */
    public static String shortTokens(int n) {
        if (n <= 0) return "—";
        // 2 的幂形态（131072 = 128×1024）优先按 1024 报 → 128K
        if (n % 1024 == 0 && n >= 1024) {
            int k = n / 1024;
            return (k % 1024 == 0 ? (k / 1024) + "M" : k + "K");
        }
        // 人类整数形态（200000 / 1000000）按 1000 报 → 200K / 1M
        if (n >= 1000000) {
            double m = n / 1000000.0;
            return (m == Math.floor(m) ? String.valueOf((int) m) : String.valueOf(m)) + "M";
        }
        if (n >= 1000) return (n / 1000) + "K";
        return String.valueOf(n);
    }

    /** id → 元信息。 */
    private static final Map<String, Info> TABLE = new HashMap<>();

    /**
     * 小写 id → 元信息（查表用）。
     *
     * <p>⚠ 必须声明在 {@link #TABLE} 旁边、静态初始化块之前：
     * Java 按**声明顺序**初始化静态字段，而静态块里的 `m(...)` 会往这里 put。
     * 若把它声明在方法区（静态块之后），第一次查表时 `LOWER` 还是 null，
     * 类初始化直接抛 `ExceptionInInitializerError` —— 那是 Error 不是 Exception，
     * 网关的 `catch (Exception)` 兜不住，表现为「请求发过去、连接被关、零字节响应」。
     */
    private static final Map<String, Info> LOWER = new HashMap<>();

    private static void m(String id, String name, int ctx, int out, boolean img, String efforts) {
        List<String> list = efforts == null || efforts.isEmpty()
                ? java.util.Collections.<String>emptyList()
                : Arrays.asList(efforts.split(","));
        Info info = new Info(name, ctx, out, img, list);
        TABLE.put(id, info);
        // 小写索引（查表用）。同一 id 的大写变体互相覆盖没有影响：
        // 它们本来就指向同一类元信息。
        LOWER.put(id.toLowerCase(java.util.Locale.ROOT), info);
    }

    static {
        // —— WorkBuddy 国际版 / 国内版（两区域并集，重复 id 已合并）——
        m("auto", "Auto", 200000, 32768, true, null);
        m("balanced-model", "Balanced", 256000, 32000, true, "medium");
        m("primary-model", "Primary", 272000, 72000, true, "high");
        m("deep-model", "Deep", 300000, 48000, true, "low,medium,high,xhigh,max");
        m("fast-model", "Fast", 200000, 32000, true, "medium");
        m("default-model", "Auto（旧版别名）", 176000, 24000, true, null);
        m("gpt-6-astra", "GPT-6 Astra", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gpt-5.6-sol", "GPT-5.6 Sol", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gpt-5.6-terra", "GPT-5.6 Terra", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gpt-5.6-luna", "GPT-5.6 Luna", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gpt-5.5", "GPT-5.5", 1000000, 128000, true, "low,medium,high,xhigh");
        m("gpt-5.4", "GPT-5.4", 272000, 72000, true, "low,medium,high,xhigh");
        m("gpt-5.3-codex", "GPT-5.3 Codex", 272000, 0, true, "medium");
        m("grok-4.7", "Grok 4.7", 500000, 128000, true, "low,medium,high,xhigh");
        m("gemini-3.5-flash", "Gemini 3.5 Flash", 1000000, 65536, true, "medium");
        m("glm-5.3", "GLM-5.3", 1000000, 64000, true, "low,high,max");
        m("glm-5.3-flash", "GLM-5.3 Flash", 1000000, 32000, true, "low,high,max");
        m("glm-5.2", "GLM-5.2", 1000000, 64000, true, "high,xhigh");
        m("glm-5.1", "GLM-5.1", 200000, 48000, true, "medium");
        m("glm-5v-turbo", "GLM-5v Turbo", 200000, 64000, true, "medium");
        m("deepseek-v4-pro", "DeepSeek V4 Pro", 1000000, 128000, true, "low,high,xhigh");
        m("deepseek-v4-flash", "DeepSeek V4 Flash", 1000000, 50000, true, "low,high,max");
        m("deepseek-v4.1-flash", "DeepSeek V4.1 Flash", 1000000, 128000, true, "low,high,max");
        m("deepseek-v4.1-flash-sg", "DeepSeek V4.1 Flash（新加坡）", 1000000, 128000, true, "high");
        m("kimi-k3", "Kimi K3", 1000000, 32000, true, "medium");
        m("kimi-k3-1", "Kimi K3（国内通道）", 1000000, 32000, true, "medium");
        m("kimi-k2.8-preview", "Kimi K2.8 Preview", 1000000, 64000, true, "low,high,max");
        m("kimi-k2.7", "Kimi K2.7 Code", 256000, 32000, true, "medium");
        m("kimi-k2.6", "Kimi K2.6", 256000, 32000, true, "medium");
        m("minimax-m3", "MiniMax M3", 512000, 64000, true, "medium");
        m("minimax-m2.7", "MiniMax M2.7", 200000, 48000, true, "medium");
        m("hy4-preview-f", "Hy4 preview（免费）", 1000000, 64000, true, "high");
        m("hy4-preview", "Hy4 preview（Pro）", 1000000, 64000, true, "high");
        m("hy3", "Hy3", 192000, 64000, true, "low,high");
        m("hy3-x", "Hy3（x）", 192000, 64000, true, "low,high");
        m("step-5-preview", "Step 5 Preview", 1000000, 64000, true, "low,medium,high");
        m("space-bunny", "Space Bunny", 1000000, 128000, true, "low,medium,high,xhigh,max");
        // 2026-12-17：按本机 DSH 里 dsh-connect-workbuddy 5.40.1 的当前目录补齐
        // （CN 21 / global 38 的并集；只补缺失项，不删旧别名）。
        m("hy4std", "Hy4", 960000, 64000, true, "high");
        m("hy4flash-free", "Hy4 flash", 960000, 64000, true, "high");
        m("hy4flash", "Hy4 flash", 960000, 64000, true, "high");
        m("minimax-m4", "MiniMax-M4", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("minimax-m4-highspeed", "MiniMax-M4-Highspeed", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("minimax-m3.1-flash", "MiniMax-M3.1-Flash", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("glm-5.4", "GLM-5.4", 1000000, 32768, true, "low,high,max");
        m("kimi-k3.1-pro", "Kimi-K3.1-Pro", 1000000, 32000, true, "low,high,max");
        m("kimi-k3.1-pro-highspeed", "Kimi-K3.1-Pro-Highspeed", 1000000, 32000, true, "low,high,max");
        m("max-model", "Max", 272000, 72000, true, "low,medium,high,xhigh,max");
        m("gpt-6.1-sol", "GPT-6.1-Sol", 1000000, 128000, true, "low,medium,high,xhigh");
        m("gpt-6-sol", "GPT-6-Sol", 1000000, 128000, true, "low,medium,high,xhigh");
        m("gpt-6-luna", "GPT-6-Luna", 1000000, 128000, true, "low,medium,high,xhigh");
        m("gemini-3.8-flash", "Gemini-3.8-Flash", 1000000, 65536, true, "low,medium,high");
        m("gpt-6.3-astra", "GPT-6.3-Astra", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gpt-6.2-astra", "GPT-6.2-Astra", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gpt-6.2-sol", "GPT-6.2-Sol", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gpt-6.1-terra", "GPT-6.1-Terra", 1000000, 128000, true, "low,medium,high,xhigh,max");
        m("gemini-4-hydrogen", "Gemini-4-Hydrogen", 1000000, 65536, true, "low,medium,high,xhigh");
        m("gemini-4-argon", "Gemini-4-Argon", 1000000, 65536, true, "low,medium,high");
        m("step-5", "Step-5", 1000000, 64000, true, "low,medium,high,xhigh,max");
        m("mimo-v2.6-pro", "Xiaomi MiMo-V2.6-Pro", 1000000, 128000, true, "low,medium,high,xhigh,max");

        // —— Raccoon（商汤小浣熊）：推理只有开/关两档 ——
        // 2026-12-17 按当前实时目录（visible:true 的 9 条）更新。
        m("sn-sensenova-6-9-flash", "SenseNova 6.9 Flash", 1000000, 100000, true, "on,off");
        m("sn-sensenova-6-8-flash-lite", "SenseNova 6.8 Flash Lite", 262144, 65536, true, "on,off");
        m("sn-qwen4-max", "Qwen4-Max（Raccoon）", 1000000, 100000, true, "on,off");
        m("sn-minimax-m4", "MiniMax-M4（Raccoon）", 1000000, 262144, true, "on,off");
        m("sn-glm-5-4", "GLM-5.4（Raccoon）", 1000000, 100000, true, "on,off");
        m("sn-kimi-k3-1-pro", "Kimi-K3.1-Pro（Raccoon）", 1000000, 100000, true, "on,off");
        m("sn-glm-5-3-flash", "GLM-5.3 Flash（Raccoon）", 1000000, 100000, true, "on,off");
        m("sn-deepseek-v4-1-flash-1017", "DeepSeek V4.1 Flash 1017（Raccoon）", 1000000, 100000, true, "on,off");
        m("sn-deepseek-v4-1-flash-1214", "DeepSeek V4.1 Flash 1214（Raccoon）", 1000000, 100000, true, "on,off");

        // —— ZCode（智谱）——
        // 2026-12-14 按 dsh-our-free-model 的 ZCODE_FALLBACK_MODELS 对齐：
        // GLM-5.4 之前完全缺失（插件把它排在第一），GLM-5.3 的 vision 是 false
        // （上游 capabilities 是空对象，插件注释特意记了「按同族推断是错的」）。
        m("GLM-5.4", "GLM-5.4（ZCode）", 1000000, 131072, true, "low,high,max");
        m("GLM-5.3", "GLM-5.3（ZCode）", 1000000, 128000, false, "low,high,max");
        m("GLM-5.3-Flash", "GLM-5.3 Flash（ZCode）", 1000000, 128000, true, "low,high,max");

        // —— Qoder（国际版 + 中国版）——
        // 2026-12-16 按插件 3.1.0 的 QODER_FALLBACK_MODELS / QODER_CN_FALLBACK_MODELS 对齐。
        // ⚠ 旧值大面积偏差：`smodel` / `cmodel` / `qmodel*` 原来写 180000，
        //   插件按官方档位表取**最大档 1M**（插件注释：官方客户端只认档位表，
        //   `max_input_tokens` 根本不是权威值）。填 180K 会让 DSH 远早于
        //   官方能力就触发压缩。`efficient` 同理是 1M，不是 200K。
        m("ultimate", "Ultimate", 1000000, 32768, true, "low,medium,high,xhigh,max");
        m("performance", "Performance", 1000000, 32768, true, "low,medium,high,xhigh,max");
        m("efficient", "Efficient", 1000000, 32768, true, null);
        m("smodel", "Sonus", 1000000, 32768, true, "low,medium,high,xhigh,max");
        m("cmodel", "Cantus", 1000000, 32768, true, "low,medium,high,xhigh,max");
        m("qmodel_38max", "Qwen3.8-Max", 1000000, 32768, true, "low,medium,xhigh");
        m("qfmodel", "Qwen3.8-Flash", 1000000, 32768, true, "low,medium,xhigh");
        m("qmodel_latest", "Qwen3.7-Max", 1000000, 32768, true, null);
        m("qmodel", "Qwen3.7-Plus", 1000000, 32768, true, null);
        // 中国版独有（3.1.0 fallbackModels）：Qwen3.7-Flash、GLM-5.2
        m("q37fmodel", "Qwen3.7-Flash", 1000000, 32768, true, null);
        m("gm51model", "GLM-5.2", 1000000, 32768, true, "high,max");
    }

    private ModelMeta() {
    }

    /**
     * 查一个模型 id 的元信息。
     *
     * <h3>为什么要有小写索引</h3>
     *
     * <p>原来「查不到就直接返回 null」之后还留着一个
     * {@code for (entry : TABLE.entrySet()) equalsIgnoreCase} 的全表扫描。
     * 而 {@code displayNameOf} 对**代理渠道**的模型（`deepseek-chat`、
     * `llama-3.3-70b` 这类自定义名）永远查不到 —— 于是每次
     * {@code /v1/models} 都要为每个模型做一次 60 条的全表扫描，
     * 而 {@code aliasIndex()} 重建时又会放大 N 倍。
     *
     * <p>现在静态块里建一张小写索引：两次 {@code HashMap.get} 就够，
     * 并且顺手修掉 {@code toLowerCase()} 缺 Locale 的隐患（土耳其语环境下
     * `"I".toLowerCase()` 是 `ı`，`GLM-5.3` 这类带大写 I 的 id 会查不到）。
     */
    public static Info lookup(String modelId) {
        if (modelId == null) return null;
        Info direct = TABLE.get(modelId);
        if (direct != null) return direct;
        // 大小写不敏感的兜底：上游偶有 GLM-5.3 / glm-5.3 混用
        return LOWER.get(modelId.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * 展示用名字：查得到就用友好名，查不到原样返回 id。
     *
     * @param modelId 上游模型 id
     * @return 展示名
     */
    public static String displayName(String modelId) {
        Info info = lookup(modelId);
        if (info == null) return modelId;
        // 名字与 id 实质相同时不重复显示
        if (info.name.equalsIgnoreCase(modelId)) return modelId;
        return info.name;
    }

    /**
     * 展示用规格行：查不到返回空串（调用方据此隐藏第二行）。
     *
     * @param modelId 上游模型 id
     * @return 规格描述
     */
    public static String specLine(String modelId) {
        Info info = lookup(modelId);
        return info == null ? "" : info.specLine();
    }
}
