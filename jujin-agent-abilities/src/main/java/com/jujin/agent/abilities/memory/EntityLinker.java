package com.jujin.agent.abilities.memory;

import com.jujin.agent.market.client.TickerResolver;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.storage.StockIdentity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * **实体链接** —— 把查询里的股票名补成代码（以及反过来）。
 *
 * <h2>为什么需要</h2>
 * 记忆是用户/模型自由写的："用户持有 600519 作为底仓"。用户问"茅台还在吗"时，
 * 字面检索不可能对上 —— 名称和代码之间没有公共字。这不是检索打分能解决的，是实体对齐。
 *
 * <h2>为什么不做一张"别名表"</h2>
 * 个股有 5000 多只，任何手写映射都会立刻过期。这里用**行情目录**现场判断，并且只认
 * "**目录里唯一**"的提法：
 * <ul>
 *   <li>"茅台" → 目录里只有"贵州茅台"包含它 → 补 600519；</li>
 *   <li>"银行" → 招商银行/工商银行/… 一大片 → 有歧义，**不补**；</li>
 *   <li>"时代" → 宁德时代、时代电气都包含 → 不补；</li>
 *   <li>"平安" → 中国平安、平安银行 → 不补（用户得说全称）。</li>
 * </ul>
 * 唯一性比"看起来像股票名"可靠：通用后缀（银行/集团/科技/时代）天然会命中多家，
 * 而不像黑名单那样需要不断补词。{@link #GENERIC} 只作为**种子表**（目录还没加载时）
 * 的兜底 —— 那种情况下"银行"在 10 个种子里可能恰好唯一，必须挡住。
 *
 * <p>全称（"贵州茅台"/"中国平安"）永远优先：即使短提法有歧义，全称命中就补。
 *
 * <h2>数据从哪来</h2>
 * 优先用已加载的 {@link StockInfoIndex}（5000+ 只）；没加载/不可用时退回
 * {@link TickerResolver} 的种子表（10 只常见票）。**不在这里触发目录下载** ——
 * 一次记忆检索不该卡在一次网络抓取上；目录被别处加载后，下次检索会自动重建。
 */
final class EntityLinker {

    /** 目录里出现多次的提法不补；这张表只挡"种子表恰好唯一"的通用词。 */
    private static final Set<String> GENERIC = Set.of(
        "银行", "集团", "时代", "中国", "北京", "上海", "深圳", "广东", "江苏", "浙江", "山东",
        "科技", "股份", "控股", "实业", "发展", "国际", "证券", "保险", "基金",
        "医药", "能源", "电力", "汽车", "电子", "电器", "地产", "传媒", "通信", "软件", "网络",
        "材料", "化工", "钢铁", "煤炭", "有色", "机械", "重工", "航空", "港口", "高速", "机场",
        "旅游", "酒店", "食品", "白酒", "黄酒", "啤酒", "酒业", "药业", "生物", "医疗", "健康",
        "环保", "水务", "燃气", "物流", "建筑", "建材", "家居", "纺织", "服装", "农业");

    /** 提法最长取几个字：A 股简称很少超过 6 字，再长基本是句子片段。 */
    private static final int MAX_MENTION = 6;

    private static final Pattern CODE = Pattern.compile("(?<!\\d)\\d{6}(?!\\d)");

    /** 一只股票（只保留链接需要的两个字段）。 */
    record Stock(String code, String name) { }

    private final List<Stock> stocks;
    private final Map<String, String> codeToName;

    private EntityLinker(List<Stock> stocks) {
        this.stocks = List.copyOf(stocks);
        var map = new LinkedHashMap<String, String>();
        for (var s : this.stocks) map.putIfAbsent(s.code(), s.name());
        this.codeToName = Map.copyOf(map);
    }

    /** 测试/离线用：直接给一份目录。 */
    static EntityLinker of(List<Stock> stocks) {
        return new EntityLinker(stocks == null ? List.of() : stocks);
    }

    /** 装配用：优先全量目录，目录未加载时退回种子表。 */
    static EntityLinker from(StockInfoIndex index) {
        var stocks = new ArrayList<Stock>();
        if (index != null && index.size() > 0) {
            try {
                for (StockIdentity id : index.allCn()) {
                    if (id == null || id.name() == null || id.name().isBlank()
                        || id.name().equals(id.code())) {
                        continue;
                    }
                    stocks.add(new Stock(id.code(), id.name()));
                }
            } catch (RuntimeException e) {
                // 目录坏了不能影响检索：退回种子表
                stocks.clear();
            }
        }
        if (stocks.isEmpty()) {
            for (String name : TickerResolver.allNames()) {
                String code = TickerResolver.resolve(name);
                if (code != null) stocks.add(new Stock(code, name));
            }
        }
        return new EntityLinker(stocks);
    }

    /** 目录规模（装配层据此判断"目录后来加载了，该重建了"）。 */
    int universeSize() {
        return stocks.size();
    }

    /**
     * 给查询补实体：名称 → 代码，代码 → 名称。
     *
     * <p>只**追加**，不改写原查询 —— 原查询里的词仍参与打分，补进去的代码/名称
     * 只是多给检索一次对上的机会。没有可补的就原样返回。
     */
    String expand(String query) {
        if (query == null || query.isBlank() || stocks.isEmpty()) return query;

        var codes = new LinkedHashSet<String>();
        // 1) 全称：目录里的名字完整出现在查询里，直接补（哪怕短提法有歧义）
        for (var s : stocks) {
            if (!s.name().isEmpty() && query.contains(s.name())) codes.add(s.code());
        }
        // 2) 短提法：只有"目录里唯一包含它"时才补；通用后缀/多家命中一律跳过
        for (String mention : mentions(query)) {
            if (GENERIC.contains(mention)) continue;
            String only = null;
            boolean ambiguous = false;
            for (var s : stocks) {
                if (!s.name().contains(mention)) continue;
                if (only != null && !only.equals(s.code())) {
                    ambiguous = true;
                    break;
                }
                only = s.code();
            }
            if (!ambiguous && only != null) codes.add(only);
        }

        var sb = new StringBuilder(query);
        for (String code : codes) {
            if (!query.contains(code)) sb.append(' ').append(code);
        }
        // 反向：用户直接说代码时，把名称也补进去（记忆里可能只写了名称）
        Matcher m = CODE.matcher(query);
        while (m.find()) {
            String name = codeToName.get(m.group());
            if (name != null && !query.contains(name)) sb.append(' ').append(name);
        }
        return sb.toString();
    }

    /** 查询里的中文片段（2..6 字），去重。 */
    static List<String> mentions(String query) {
        var out = new LinkedHashSet<String>();
        int i = 0;
        while (i < query.length()) {
            if (!isCjk(query.charAt(i))) {
                i++;
                continue;
            }
            int j = i;
            while (j < query.length() && isCjk(query.charAt(j))) j++;
            int max = Math.min(MAX_MENTION, j - i);
            for (int len = 2; len <= max; len++) {
                for (int k = i; k + len <= j; k++) {
                    out.add(query.substring(k, k + len));
                }
            }
            i = j;
        }
        return List.copyOf(out);
    }

    private static boolean isCjk(char c) {
        return Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN;
    }
}
