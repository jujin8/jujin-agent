package com.jujin.agent.market.derive;

import com.jujin.agent.market.derive.EventImpactCalculator.EventInput;
import com.jujin.agent.market.port.EventResearchSource;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把公告/新闻读成事件输入，并做去重与分类。
 *
 * <p>单票研究、单板块汇总、板块排行共用同一套口径，避免三个工具各写一份
 * “官方类型优先、缺失回退标题关键词”的规则。
 */
public final class EventInputLoader {

    private final EventResearchSource source;

    public EventInputLoader(EventResearchSource source) {
        this.source = source;
    }

    public List<EventInput> load(String code, LocalDate since, LocalDate asOf,
                          boolean includeAnn, boolean includeNews) {
        return load(code, since, asOf, includeAnn, includeNews, "auto");
    }

    /**
     * @param classification auto=官方类型优先、缺失回退标题；official=只用官方类型
     *                       （无类型公告跳过、新闻跳过）；title=无视官方类型，强制标题关键词。
     */
    public List<EventInput> load(String code, LocalDate since, LocalDate asOf,
                          boolean includeAnn, boolean includeNews, String classification) {
        var unique = new LinkedHashMap<String, Loaded>();
        if (includeAnn) {
            for (var a : source.announcements(code, since, asOf)) {
                String type = a.type() == null ? "" : a.type().strip();
                if ("official".equals(classification) && type.isBlank()) continue;
                boolean official = !type.isBlank() && !"title".equals(classification);
                String category = official ? type : classify(a.title(), true);
                var e = new EventInput(a.date(), "公告", EventText.clean(a.title()), category);
                merge(unique, e, official);
            }
        }
        if (includeNews && !"official".equals(classification)) {
            for (var n : source.news(code)) {
                if (n.date() == null || n.date().isBefore(since) || n.date().isAfter(asOf)) continue;
                String content = n.content() == null ? "" : n.content();
                int sep = content.indexOf(" — ");
                String title = sep > 0 ? content.substring(0, sep) : content;
                var e = new EventInput(n.date(), "新闻", EventText.clean(title),
                    classify(title, false));
                merge(unique, e, false);
            }
        }
        return unique.values().stream().map(Loaded::input).toList();
    }

    /** 同一事件旧行(无官方类型)与新行(有官方类型)并存时，优先保留官方分类。 */
    private static void merge(Map<String, Loaded> unique, EventInput e, boolean official) {
        String key = e.kind() + "|" + e.date() + "|" + e.title();
        var old = unique.get(key);
        if (old == null || (official && !old.official())) unique.put(key, new Loaded(e, official));
    }

    /** 标题关键词分类 —— 只做粗分，工具输出会注明“启发式、可能误分”。 */
    public static String classify(String title, boolean announcement) {
        String t = title == null ? "" : title;
        if (has(t, "立案", "调查", "处罚", "监管", "问询", "警示", "退市", "风险")) return "监管风险";
        if (has(t, "减持", "质押", "解押", "冻结")) return "股东减持/质押";
        if (has(t, "增持", "回购")) return "增持回购";
        if (has(t, "分红", "利润分配", "派息")) return "分红";
        if (has(t, "业绩", "年报", "季报", "预告", "快报", "营收", "净利", "亏损", "扭亏")) return "业绩";
        if (has(t, "重组", "并购", "收购", "资产", "股权转让")) return "并购重组";
        if (has(t, "合同", "中标", "订单", "签署")) return "订单合同";
        if (has(t, "诉讼", "仲裁")) return "诉讼仲裁";
        if (has(t, "停牌", "复牌")) return "停牌复牌";
        if (has(t, "股东会", "董事会", "监事会", "股东大会")) return "公司治理";
        return announcement ? "其他公告" : "其他新闻";
    }

    private static boolean has(String text, String... keys) {
        for (String k : keys) if (text.contains(k)) return true;
        return false;
    }

    private record Loaded(EventInput input, boolean official) {}
}
