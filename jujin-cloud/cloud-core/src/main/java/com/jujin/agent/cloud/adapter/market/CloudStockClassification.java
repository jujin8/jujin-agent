package com.jujin.agent.cloud.adapter.market;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.StockProfilePort;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Cloud 股票分类：读取 cloud_stock 的 industry/concepts，提供行业和概念反向索引。 */
public final class CloudStockClassification implements StockClassificationPort, StockProfilePort {

    private record Entry(String code, String name, String industry, List<String> concepts) {}

    private final CloudDatabase database;
    private volatile List<Entry> cache = List.of();
    private volatile Map<String, Entry> byCode = Map.of();
    private volatile long loadedAt;

    @Inject
    public CloudStockClassification(CloudDatabase database) {
        this.database = database;
    }

    @Override public boolean isEmpty() { return entries().stream().allMatch(e ->
        e.industry().isBlank() && e.concepts().isEmpty()); }

    @Override public int size() {
        return (int) entries().stream().filter(e ->
            !e.industry().isBlank() || !e.concepts().isEmpty()).count();
    }

    @Override public List<Sector> sectors(Kind kind) {
        return sectors(kind, "");
    }

    @Override public List<Sector> search(Kind kind, String query, int limit) {
        String q = query == null ? "" : query.strip().toLowerCase(java.util.Locale.ROOT);
        return sectors(kind, q).stream().limit(Math.max(0, limit)).toList();
    }

    @Override public List<Member> match(Kind kind, String query) {
        String q = query == null ? "" : query.strip().toLowerCase(java.util.Locale.ROOT);
        if (q.isBlank()) return List.of();
        var exact = new LinkedHashSet<String>();
        var contains = new LinkedHashSet<String>();
        for (Entry e : entries()) {
            for (String sector : sectorsOf(e, kind)) {
                if (sector.toLowerCase(java.util.Locale.ROOT).equals(q)) exact.add(e.code());
                else if (sector.toLowerCase(java.util.Locale.ROOT).contains(q)) contains.add(e.code());
            }
        }
        var codes = exact.isEmpty() ? contains : exact;
        var byCode = new LinkedHashMap<String, Entry>();
        for (Entry e : entries()) byCode.put(e.code(), e);
        return codes.stream().map(byCode::get).filter(java.util.Objects::nonNull)
            .map(e -> new Member(e.code(), e.name(), e.industry()))
            .sorted(Comparator.comparing(Member::code)).toList();
    }

    @Override public Set<String> codes(Kind kind, String query) {
        var out = new LinkedHashSet<String>();
        for (Member m : match(kind, query)) out.add(m.code());
        return Set.copyOf(out);
    }

    @Override public Optional<Member> of(String code) {
        if (code == null || code.isBlank()) return Optional.empty();
        entries();
        var e = byCode.get(code);
        return e == null ? Optional.empty()
            : Optional.of(new Member(e.code(), e.name(), e.industry()));
    }

    /** 个股完整分类（行业 + 概念）；供诊断 INDUSTRY topic 与板块派生使用。 */
    @Override
    public Optional<Profile> profile(String code) {
        if (code == null || code.isBlank()) return Optional.empty();
        entries();
        var e = byCode.get(code);
        return e == null ? Optional.empty()
            : Optional.of(new Profile(e.code(), e.name(), e.industry(), e.concepts()));
    }

    private List<Sector> sectors(Kind kind, String query) {
        var counts = new LinkedHashMap<String, Integer>();
        for (Entry e : entries()) {
            for (String sector : sectorsOf(e, kind)) {
                if (!query.isBlank() && !sector.toLowerCase(java.util.Locale.ROOT).contains(query)) {
                    continue;
                }
                counts.merge(sector, 1, Integer::sum);
            }
        }
        return counts.entrySet().stream()
            .map(en -> new Sector(en.getKey(), en.getValue()))
            .sorted(Comparator.comparingInt(Sector::count).reversed()
                .thenComparing(Sector::name))
            .toList();
    }

    private static List<String> sectorsOf(Entry entry, Kind kind) {
        if (kind == Kind.INDUSTRY) {
            return entry.industry().isBlank() ? List.of() : List.of(entry.industry());
        }
        return entry.concepts();
    }

    private List<Entry> entries() {
        long now = System.currentTimeMillis();
        if (!cache.isEmpty() && now - loadedAt < 60_000) return cache;
        var out = new ArrayList<Entry>();
        try {
            for (Row row : database.db().query("SELECT code,name,industry,concepts FROM cloud_stock")
                .list(Row.class)) {
                out.add(new Entry(row.asString("code"), row.asString("name"),
                    row.asString("industry") == null ? "" : row.asString("industry"),
                    parse(row.asString("concepts"))));
            }
        } catch (RuntimeException ignored) {
            // 表未迁移时保持空分类，调用方按“未加载”处理。
        }
        var map = new LinkedHashMap<String, Entry>(out.size() * 2);
        for (Entry e : out) map.put(e.code(), e);
        byCode = Map.copyOf(map);
        cache = List.copyOf(out);
        loadedAt = now;
        return cache;
    }

    private static List<String> parse(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonArray array = JsonUtils.parseArray(json);
            if (array == null) return List.of();
            var out = new ArrayList<String>();
            for (int i = 0; i < array.size(); i++) {
                String value = array.getString(i);
                if (value != null && !value.isBlank()) out.add(value);
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            return List.of();
        }
    }
}
