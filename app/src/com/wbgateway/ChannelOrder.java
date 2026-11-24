package com.wbgateway;

import java.util.ArrayList;
import java.util.List;

/**
 * 渠道在列表里的顺序：**默认固定顺序** + **用户拖拽出来的顺序**。
 *
 * <h3>为什么需要它</h3>
 *
 * 渠道原来按「存储数组的顺序」显示，也就是「先加的在上」：
 *
 * <ul>
 *   <li>新登录一个平台就插在最前面，用户熟悉的渠道被挤下去；</li>
 *   <li>删掉再加回来，位置又变了 —— 每次打开都像换了个 App；</li>
 *   <li>同一份配置在两台设备上装出来的顺序可能不同（JSON 数组顺序不同）。</li>
 * </ul>
 *
 * 所以这里定两件事：
 *
 * <ol>
 *   <li><b>没有自定义顺序时，按默认规则排</b> —— 规则是确定的，不看存储顺序：
 *       登录型渠道在前（按 {@link LoginProviders#allSpecs()} 的注册顺序，
 *       也就是「WorkBuddy 国际版 → 国内版 → Qoder → Qoder 中国版 → ZCode →
 *       Raccoon → CodeArts」这条平台序列），代理型渠道在后，同类内按 id 排。
 *       于是**同一份配置永远得到同一个顺序**，与添加先后无关。</li>
 *   <li><b>拖拽过后按 {@link Channel#order} 排</b> —— 用户在渠道页长按把手拖动
 *       卡片时，落盘的是 1..n 的名次，下次打开保持用户排的样子。</li>
 * </ol>
 *
 * <h3>为什么「有自定义的排前面、没有的排后面」</h3>
 *
 * 新增渠道的 `order` 是 0（它还没被排过）。把 0 当作「无穷大」而不是「最前」，
 * 新渠道就自然落在列表末尾 —— 符合「新加的东西在后面」的直觉，
 * 也不会把用户辛苦排好的顺序冲掉。
 *
 * <p>本类是纯逻辑（零 Android 依赖），可以被 {@code verify/VerifyChannelOrder} 离线验证。
 */
public final class ChannelOrder {

    /** 未排序（新增渠道的初始值）。 */
    public static final int UNSET = 0;

    private ChannelOrder() {
    }

    /**
     * 按最终顺序返回**新列表**（不修改入参，也不修改渠道对象）。
     *
     * @param in 任意顺序的渠道（通常是 {@link Config#channels()} 的返回值）
     */
    public static List<Channel> sort(List<Channel> in) {
        List<Channel> out = new ArrayList<>();
        if (in == null) return out;

        // ① 有自定义名次的：按名次升序
        List<Channel> custom = new ArrayList<>();
        // ② 没有的：按默认规则，接在后面
        List<Channel> defaults = new ArrayList<>();
        for (Channel c : in) {
            if (c == null) continue;
            if (c.order > UNSET) custom.add(c); else defaults.add(c);
        }

        insertionSort(custom, true);
        insertionSort(defaults, false);

        out.addAll(custom);
        out.addAll(defaults);
        return out;
    }

    /**
     * 名次是否「已由用户排过」（只要有一个渠道有名次就算）。
     *
     * <p>界面用它决定提示语：排过之后说「长按拖动可调整」，否则说
     * 「按默认顺序，长按拖动可自定义」。
     */
    public static boolean customized(List<Channel> in) {
        if (in == null) return false;
        for (Channel c : in) {
            if (c != null && c.order > UNSET) return true;
        }
        return false;
    }

    /**
     * 把拖好的顺序写成 1..n 的名次。
     *
     * <p>由界面在落盘前调用：{@code ordered} 是用户看到的顺序，
     * 写回的编号从 1 开始（0 留给「未排序」）。
     */
    public static void restamp(List<Channel> ordered) {
        if (ordered == null) return;
        int rank = 1;
        for (Channel c : ordered) {
            if (c == null) continue;
            c.order = rank;
            rank += 1;
        }
    }

    /**
     * 默认规则下的比较：登录型在前、同类内按平台序列 / id。
     *
     * <p>返回负数表示 a 应排在 b 前面。
     */
    static int compareDefault(Channel a, Channel b) {
        boolean al = a != null && Channel.KIND_LOGIN.equals(a.kind);
        boolean bl = b != null && Channel.KIND_LOGIN.equals(b.kind);
        if (al != bl) return al ? -1 : 1;

        if (al) {
            int ra = loginRank(a.loginType);
            int rb = loginRank(b.loginType);
            if (ra != rb) return ra < rb ? -1 : 1;
        }
        // 同类内按 id 兜底：这是「确定性」的关键 —— 不依赖数组顺序
        String ai = a == null || a.id == null ? "" : a.id;
        String bi = b == null || b.id == null ? "" : b.id;
        int byId = ai.compareToIgnoreCase(bi);
        if (byId != 0) return byId;
        return ai.compareTo(bi);
    }

    /**
     * 登录平台在默认顺序里的名次。
     *
     * <p>直接用 {@link LoginProviders#allSpecs()} 的迭代顺序，而不是在这里
     * 再抄一份平台列表 —— 抄一份就会有两份「权威」，加渠道时必有一处忘改。
     * 未知登录类型排在所有已知平台之后。
     */
    static int loginRank(String loginType) {
        if (loginType == null || loginType.isEmpty()) return Integer.MAX_VALUE;
        int rank = 0;
        for (String key : LoginProviders.allSpecs().keySet()) {
            if (key.equals(loginType)) return rank;
            rank += 1;
        }
        return Integer.MAX_VALUE;
    }

    /**
     * 插入排序：n 只有几十个，稳定、无分配、不引 Comparator。
     *
     * @param byOrder true = 先按 {@code order} 升序；false = 只按默认规则
     */
    private static void insertionSort(List<Channel> list, boolean byOrder) {
        for (int i = 1; i < list.size(); i++) {
            Channel cur = list.get(i);
            int j = i - 1;
            while (j >= 0 && compareAny(list.get(j), cur, byOrder) > 0) {
                list.set(j + 1, list.get(j));
                j -= 1;
            }
            list.set(j + 1, cur);
        }
    }

    /** 按需先比 order、再比默认规则。 */
    private static int compareAny(Channel a, Channel b, boolean byOrder) {
        if (byOrder && a.order != b.order) return a.order < b.order ? -1 : 1;
        return compareDefault(a, b);
    }
}