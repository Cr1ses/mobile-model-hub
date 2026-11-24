import com.wbgateway.Channel;
import com.wbgateway.ChannelOrder;
import com.wbgateway.LoginProviders;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 渠道排序的桌面验证。
 *
 * <p>这条链路的 bug 形态是「看起来只是顺序不对」，但真实后果是：
 *
 * <ul>
 *   <li>同一份配置在两台设备上装出来顺序不同（依赖了 JSON 数组顺序）；</li>
 *   <li>删掉再登录回来，渠道位置换了 —— 用户找不到自己常用的那个；</li>
 *   <li>拖拽落盘的名次和界面显示的对不上（索引算错一位），
 *       表现是「拖完了下次打开又变回去」。</li>
 * </ul>
 *
 * <p>所以这里锁四件事：默认顺序确定、自定义顺序优先、<b>未排序的新渠道排在最后</b>、
 * 落盘编号从 1 开始且连续。
 */
public class VerifyChannelOrder {

    static int pass = 0;
    static int fail = 0;

    static void check(String label, boolean ok, String detail) {
        if (ok) {
            pass += 1;
            System.out.println("  PASS  " + label + (detail.isEmpty() ? "" : " -- " + detail));
        } else {
            fail += 1;
            System.out.println("  FAIL  " + label + (detail.isEmpty() ? "" : " -- " + detail));
        }
    }

    static Channel login(String id, String loginType) {
        Channel c = new Channel();
        c.id = id;
        c.loginType = loginType;
        c.kind = Channel.KIND_LOGIN;
        c.accessToken = "t";
        return c;
    }

    static Channel proxy(String id) {
        Channel c = new Channel();
        c.id = id;
        c.name = id.toUpperCase();
        c.kind = Channel.KIND_PROXY;
        c.baseUrl = "https://example.com/v1";
        return c;
    }

    static String ids(List<Channel> list) {
        StringBuilder sb = new StringBuilder();
        for (Channel c : list) {
            if (sb.length() > 0) sb.append(',');
            sb.append(c.id);
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        // ------------------------------------------------------------------
        System.out.println("=== 1. 默认顺序：登录型在前、按平台固定序列 ===");

        // 故意打乱输入顺序，验证输出不依赖数组顺序
        List<Channel> messy = new ArrayList<>(Arrays.asList(
                proxy("ds"), login("q1", LoginProviders.QODER),
                login("wb2", LoginProviders.WB_CN), proxy("mock"),
                login("zc", LoginProviders.ZCODE), login("wb1", LoginProviders.WB_INTL)));

        List<Channel> sorted = ChannelOrder.sort(messy);
        check("不修改入参（返回新列表）", messy.get(0).id.equals("ds"), ids(messy));
        check("登录型整体排在代理型前面", sorted.get(0).kind.equals(Channel.KIND_LOGIN),
                sorted.get(0).kind);
        check("WorkBuddy 国际版在最前", sorted.get(0).id.equals("wb1"), ids(sorted));
        check("WorkBuddy 国内版第二", sorted.get(1).id.equals("wb2"), ids(sorted));
        check("Qoder 在 WorkBuddy 之后", sorted.get(2).id.equals("q1"), ids(sorted));
        check("ZCode 在 Qoder 之后", sorted.get(3).id.equals("zc"), ids(sorted));
        check("代理渠道在最后", sorted.get(4).kind.equals(Channel.KIND_PROXY)
                && sorted.get(5).kind.equals(Channel.KIND_PROXY), ids(sorted));
        check("代理渠道按 id 排（ds 在 mock 前）", sorted.get(4).id.equals("ds")
                && sorted.get(5).id.equals("mock"), ids(sorted));

        // 同一批渠道换个输入顺序 → 结果必须完全一样（确定性）
        List<Channel> reversed = new ArrayList<>();
        for (int i = messy.size() - 1; i >= 0; i -= 1) reversed.add(messy.get(i));
        check("换一个输入顺序，结果完全一致", ids(sorted).equals(ids(ChannelOrder.sort(reversed))),
                ids(ChannelOrder.sort(reversed)));

        // ------------------------------------------------------------------
        System.out.println("=== 2. 七个平台按注册顺序（不另抄一份名单）===");

        List<Channel> seven = new ArrayList<>(Arrays.asList(
                login("a", LoginProviders.CODEARTS), login("b", LoginProviders.RACCOON),
                login("c", LoginProviders.ZCODE), login("d", LoginProviders.QODER_CN),
                login("e", LoginProviders.QODER), login("f", LoginProviders.WB_CN),
                login("g", LoginProviders.WB_INTL)));
        List<Channel> sevenSorted = ChannelOrder.sort(seven);
        StringBuilder expected = new StringBuilder();
        int rank = 0;
        for (String key : LoginProviders.allSpecs().keySet()) {
            for (Channel c : seven) {
                if (c.loginType.equals(key)) {
                    if (expected.length() > 0) expected.append(',');
                    expected.append(c.id);
                    rank += 1;
                }
            }
        }
        check("七平台与 allSpecs() 的注册顺序一致", expected.toString().equals(ids(sevenSorted)),
                ids(sevenSorted));
        check("平台数量对得上", rank == 7, "rank=" + rank);

        // 未知登录类型排最后
        List<Channel> unknown = new ArrayList<>(Arrays.asList(
                login("u", "some-new-platform"), login("k", LoginProviders.QODER)));
        check("未知登录类型排在已知平台之后",
                ids(ChannelOrder.sort(unknown)).equals("k,u"), ids(ChannelOrder.sort(unknown)));

        // ------------------------------------------------------------------
        System.out.println("=== 3. 自定义顺序优先 ===");

        Channel wb = login("wb", LoginProviders.WB_INTL);
        Channel zd = login("zd", LoginProviders.ZCODE);
        Channel px = proxy("px");
        wb.order = 3;
        zd.order = 1;
        px.order = 2;
        List<Channel> custom = new ArrayList<>(Arrays.asList(wb, zd, px));
        check("按 order 升序", ids(ChannelOrder.sort(custom)).equals("zd,px,wb"),
                ids(ChannelOrder.sort(custom)));
        check("customized() 为真", ChannelOrder.customized(custom), "");
        check("全是 0 时 customized() 为假",
                !ChannelOrder.customized(Arrays.asList(login("x", LoginProviders.QODER))), "");

        // 自定义顺序与默认规则冲突时，自定义赢
        check("自定义顺序压过默认规则（ZCode 排到 WorkBuddy 前面）",
                idAt(ChannelOrder.sort(custom), 0).equals("zd"), ids(ChannelOrder.sort(custom)));

        // ------------------------------------------------------------------
        System.out.println("=== 4. 新增渠道（order=0）排在最后，不冲掉用户顺序 ===");

        Channel fresh = login("new", LoginProviders.QODER);
        List<Channel> mixed = new ArrayList<>(Arrays.asList(fresh, wb, zd, px));
        check("新增的排最后", ids(ChannelOrder.sort(mixed)).equals("zd,px,wb,new"),
                ids(ChannelOrder.sort(mixed)));
        check("新增渠道本身 order 仍是 0", fresh.order == ChannelOrder.UNSET,
                String.valueOf(fresh.order));

        // order 相同的两个渠道 → 按默认规则兜底，结果仍然确定
        Channel r1 = login("r1", LoginProviders.RACCOON);
        Channel r2 = login("r2", LoginProviders.QODER);
        r1.order = 5;
        r2.order = 5;
        List<Channel> tie = new ArrayList<>(Arrays.asList(r1, r2));
        check("同名额按默认规则兜底（Qoder 在 Raccoon 前）",
                ids(ChannelOrder.sort(tie)).equals("r2,r1"), ids(ChannelOrder.sort(tie)));

        // ------------------------------------------------------------------
        System.out.println("=== 5. 落盘编号：从 1 开始、连续、可往返 ===");

        List<Channel> toStamp = new ArrayList<>(Arrays.asList(
                login("p", LoginProviders.QODER), proxy("q"), login("r", LoginProviders.ZCODE)));
        ChannelOrder.restamp(toStamp);
        check("第一名是 1", toStamp.get(0).order == 1, String.valueOf(toStamp.get(0).order));
        check("第二名是 2", toStamp.get(1).order == 2, String.valueOf(toStamp.get(1).order));
        check("第三名是 3", toStamp.get(2).order == 3, String.valueOf(toStamp.get(2).order));

        // 往返：编号后再排序，顺序不变
        List<Channel> after = new ArrayList<>(Arrays.asList(
                toStamp.get(2), toStamp.get(0), toStamp.get(1)));
        check("编号后乱序输入仍能还原同一顺序",
                ids(ChannelOrder.sort(after)).equals("p,q,r"), ids(ChannelOrder.sort(after)));

        // 删除中间一个再编号：不留空洞（空洞不影响排序，但会让「第几名」看着怪）
        toStamp.remove(1);
        ChannelOrder.restamp(toStamp);
        check("删掉一个后重新编号仍然连续",
                toStamp.get(0).order == 1 && toStamp.get(1).order == 2,
                toStamp.get(0).order + "," + toStamp.get(1).order);

        // ------------------------------------------------------------------
        System.out.println("=== 6. 边界 ===");

        check("空列表不炸", ChannelOrder.sort(new ArrayList<Channel>()).isEmpty(), "");
        check("null 不炸", ChannelOrder.sort(null).isEmpty(), "");
        List<Channel> withNull = new ArrayList<>();
        withNull.add(null);
        withNull.add(proxy("only"));
        check("列表里有 null 时跳过它",
                ids(ChannelOrder.sort(withNull)).equals("only"), ids(ChannelOrder.sort(withNull)));
        check("customized(null) 为假", !ChannelOrder.customized(null), "");
        ChannelOrder.restamp(null);   // 不应抛异常
        check("restamp(null) 不炸", true, "");

        // 同 id 大小写不同也不会让顺序变得不确定
        Channel up = proxy("ABC");
        Channel low = proxy("abc");
        check("id 大小写不同按不区分大小写排，再按原始字节兜底",
                ids(ChannelOrder.sort(new ArrayList<>(Arrays.asList(up, low)))).equals("ABC,abc"),
                ids(ChannelOrder.sort(new ArrayList<>(Arrays.asList(up, low)))));

        // ------------------------------------------------------------------
        System.out.println();
        System.out.println("渠道排序：PASS " + pass + " / FAIL " + fail);
        if (fail != 0) System.exit(1);
    }

    static String idAt(List<Channel> list, int index) {
        return list.get(index).id;
    }
}