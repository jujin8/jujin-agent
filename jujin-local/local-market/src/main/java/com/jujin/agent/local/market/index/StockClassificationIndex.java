package com.jujin.agent.local.market.index;

import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 行业/概念的**反向索引** —— 从 {@code stock_info.jsonl} 的逐股富化结果，
 * 构建"行业 → 股票""概念 → 股票"以及板块目录。
 *
 * <p><b>为什么要有它</b>：富化缓存只能按代码查（诊断/单票展示够用），
 * 但选股工具要回答的是反过来的问题 —— "银行板块有哪些票""有哪些概念"。
 * 没有这一层，每次筛选都得遍历全市场再逐个查缓存，且拿不到板块清单。
 *
 * <p><b>数据来源与新鲜度</b>：读取 {@link StockInfoEnricher} 已 warmup 的缓存
 * （落盘文件 {@code market/stock_info.jsonl}）。它是离线快照，不触发网络；
 * 行业/概念变更、新股未富化时会滞后，工具输出里要如实说明覆盖率。
 *
 * <p><b>构建时机</b>：首次查询时惰性构建，之后驻留内存；数据量约 5000 只 /
 * 400 行业 / 600 概念，构建耗时毫秒级。进程内富化新增的股票不会自动进索引，
 * 重启或重新构建后生效 —— 分类是低频数据，这个代价可以接受。
 */
public final class StockClassificationIndex implements StockClassificationPort {

    private record Snapshot(
        Map<String, Member> byCode,
        Map<String, List<String>> byIndustry,
        Map<String, List<String>> byConcept,
        List<Sector> industries,
        List<Sector> concepts
    ) {}

    private final StockInfoEnricher enricher;
    private final StockInfoIndex stocks;
    private volatile Snapshot snapshot;

    @Inject
    public StockClassificationIndex(StockInfoEnricher enricher, StockInfoIndex stocks) {
        this.enricher = enricher;
        this.stocks = stocks;
    }

    @Override public boolean isEmpty() { return snapshot().byCode.isEmpty(); }

    @Override public int size() { return snapshot().byCode.size(); }

    @Override public List<Sector> sectors(Kind kind) {
        return index(kind).sectors;
    }

    @Override public List<Sector> search(Kind kind, String query, int limit) {
        var all = index(kind).sectors;
        if (query == null || query.isBlank()) {
            return limit <= 0 || all.size() <= limit ? all : all.subList(0, limit);
        }
        String q = query.strip().toLowerCase(Locale.ROOT);
        var out = new ArrayList<Sector>();
        for (var s : all) {
            if (s.name().toLowerCase(Locale.ROOT).contains(q)) {
                out.add(s);
                if (limit > 0 && out.size() >= limit) break;
            }
        }
        return out;
    }

    @Override public List<Member> match(Kind kind, String query) {
        if (query == null || query.isBlank()) return List.of();
        var idx = index(kind);
        String q = query.strip();
        List<String> codes = idx.reverse.get(q);
        if (codes == null) {
            // 没有精确命中：按名称包含匹配并取并集（"银行" → 银行Ⅱ/股份制银行Ⅱ/…）。
            var union = new TreeSet<String>();
            String lower = q.toLowerCase(Locale.ROOT);
            for (var e : idx.reverse.entrySet()) {
                if (e.getKey().toLowerCase(Locale.ROOT).contains(lower)) union.addAll(e.getValue());
            }
            codes = new ArrayList<>(union);
        }
        var out = new ArrayList<Member>(codes.size());
        for (String code : codes) {
            var m = idx.byCode.get(code);
            if (m != null) out.add(m);
        }
        return out;
    }

    @Override public Set<String> codes(Kind kind, String query) {
        var members = match(kind, query);
        if (members.isEmpty()) return Set.of();
        var out = new LinkedHashSet<String>(members.size());
        for (var m : members) out.add(m.code());
        return out;
    }

    @Override public Optional<Member> of(String code) {
        return Optional.ofNullable(snapshot().byCode.get(code));
    }

    // ── 构建 ────────────────────────────────────────────────

    private record Index(Map<String, Member> byCode, Map<String, List<String>> reverse,
                         List<Sector> sectors) {}

    private Index index(Kind kind) {
        var s = snapshot();
        return kind == Kind.CONCEPT
            ? new Index(s.byCode, s.byConcept, s.concepts)
            : new Index(s.byCode, s.byIndustry, s.industries);
    }

    private Snapshot snapshot() {
        var s = snapshot;
        if (s != null) return s;
        synchronized (this) {
            if (snapshot != null) return snapshot;
            snapshot = build();
            return snapshot;
        }
    }

    private Snapshot build() {
        var entries = enricher.snapshot();
        if (entries.isEmpty()) {
            // 启动钩子会 warmup；这里兜底"首次查询早于钩子/测试直接构造"的场景。
            enricher.warmup();
            entries = enricher.snapshot();
        }
        var names = new HashMap<String, String>();
        for (StockIdentity id : stocks.allCn()) names.put(id.code(), id.name());

        var byCode = new HashMap<String, Member>(entries.size());
        var byIndustry = new HashMap<String, List<String>>();
        var byConcept = new HashMap<String, List<String>>();

        for (var e : entries.entrySet()) {
            String code = e.getKey();
            String name = names.get(code);
            // 只保留股票目录里的 CN 股票：富化文件可能残留退市/非 CN 记录。
            if (name == null) continue;
            var c = e.getValue();
            String industry = c.industry() == null ? "" : c.industry().strip();
            byCode.put(code, new Member(code, name, industry));
            if (!industry.isEmpty()) {
                byIndustry.computeIfAbsent(industry, k -> new ArrayList<>()).add(code);
            }
            var tags = new LinkedHashSet<String>();
            for (String t : c.conceptTags()) {
                if (t != null && !t.isBlank()) tags.add(t.strip());
            }
            for (String t : tags) {
                byConcept.computeIfAbsent(t, k -> new ArrayList<>()).add(code);
            }
        }
        for (var list : byIndustry.values()) list.sort(Comparator.naturalOrder());
        for (var list : byConcept.values()) list.sort(Comparator.naturalOrder());

        return new Snapshot(byCode, byIndustry, byConcept,
            sectorsOf(byIndustry), sectorsOf(byConcept));
    }

    private static List<Sector> sectorsOf(Map<String, List<String>> map) {
        var out = new ArrayList<Sector>(map.size());
        for (var e : map.entrySet()) out.add(new Sector(e.getKey(), e.getValue().size()));
        out.sort(Comparator.comparingInt(Sector::count).reversed()
            .thenComparing(Sector::name));
        return List.copyOf(out);
    }
}
