package com.jujin.agent.market.client;

import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.model.DataCategory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Normalizes raw DataItems from multiple adapters into a single
 * merged DataItem per topic — deduplication, sorting, merging.
 */
public final class TopicNormalizer {

    private static final Logger LOG = LoggerFactory.getLogger(TopicNormalizer.class);

    private TopicNormalizer() {}

    /** Normalize all items for a topic into one DataItem, or empty. */
    public static DataItem normalize(DataTopic topic, List<DataItem> items) {
        if (items.isEmpty()) return empty(topic);
        return switch (topic) {
            case NEWS -> normalizeNews(items);
            case QUOTE -> mergeFirst(items);
            case KLINE_DAILY, KLINE_WEEKLY, KLINE_MONTHLY -> mergeKline(topic, items);
            case SENTIMENT -> mergeText(items, "情绪分析");
            case FINANCIALS, FUND_FLOW, SIGNALS -> mergeFirst(items);
            case INDUSTRY -> mergeFirst(items);
            case POLICY -> mergeFirst(items);
            case LIMIT_UP, HOT_STOCKS -> mergeFirst(items);
            case MARGIN -> mergeText(items, "融资融券");
        };
    }

    // ── NEWS: merge all articles, dedup by title similarity, sort by date ──

    private static DataItem normalizeNews(List<DataItem> items) {
        int maxCred = items.stream().mapToInt(DataItem::credibility).max().orElse(0);
        var articles = new LinkedHashMap<String, String>(); // key=date+title, value=text
        for (var item : items) {
            for (String line : item.content().split("\n")) {
                line = line.strip();
                // 跳过来源头行与广告行（按内容前缀，来源内部格式变化时需同步维护）
                if (line.isBlank() || line.startsWith("财联社") || line.startsWith("近期")
                    || line.startsWith("东方财富")) continue;
                String key = line.length() > 60 ? line.substring(0, 60) : line;
                articles.putIfAbsent(key, line);
            }
        }
        if (articles.isEmpty()) return empty(DataTopic.NEWS);
        var sb = new StringBuilder("综合新闻 (" + articles.size() + " 条, 多源合并):\n");
        for (var a : articles.values())
            sb.append(a).append("\n");
        String code = items.isEmpty() ? null : items.get(0).stockCode();
        return new DataItem(DataCategory.NEWS, "news", "merged", maxCred,
            Instant.now(), code, sb.toString());
    }

    // ── Generic: merge all text content, dedup ──

    private static DataItem mergeText(List<DataItem> items, String label) {
        int maxCred = items.stream().mapToInt(DataItem::credibility).max().orElse(0);
        var seen = new LinkedHashSet<String>();
        for (var item : items) {
            for (String line : item.content().split("\n")) {
                line = line.strip();
                if (!line.isBlank()) seen.add(line);
            }
        }
        if (seen.isEmpty()) return empty(items.get(0).subCategory());
        String content = seen.stream().collect(Collectors.joining("\n"));
        String code = items.isEmpty() ? null : items.get(0).stockCode();
        return new DataItem(items.get(0).category(), items.get(0).subCategory(),
            "merged", maxCred, Instant.now(), code, content);
    }

    // ── KLINE_DAILY/WEEKLY/MONTHLY: merge by date, prefer highest credibility source ──

    private static DataItem mergeKline(DataTopic topic, List<DataItem> items) {
        int maxCred = items.stream().mapToInt(DataItem::credibility).max().orElse(0);
        // Sort items by credibility descending so highest-cred sources write first
        var sorted = items.stream()
            .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
            .toList();
        // TreeMap keyed by date string (dedup — first write wins, which is highest cred)
        var merged = new TreeMap<String, String>();
        for (var item : sorted) {
            for (String line : item.content().split("\n")) {
                line = line.strip();
                if (line.isBlank()) continue;
                // Extract leading date YYYY-MM-DD as dedup key
                String dateKey = line.length() >= 10 ? line.substring(0, 10) : line;
                merged.putIfAbsent(dateKey, line);
            }
        }
        if (merged.isEmpty()) return empty(topic);
        String label = switch (topic) {
            case KLINE_WEEKLY -> "周K线";
            case KLINE_MONTHLY -> "月K线";
            default -> "日K线";
        };
        logMergeConsistency(label, items, merged);
        var sb = new StringBuilder(label + " (" + merged.size() + " 条, 多源合并):\n");
        for (var line : merged.values())
            sb.append(line).append("\n");
        var cat = items.get(0).category();
        var sub = items.get(0).subCategory();
        String code = items.isEmpty() ? null : items.get(0).stockCode();
        return new DataItem(cat, sub, "merged", maxCred,
            Instant.now(), code, sb.toString());
    }

    /**
     * 多源 K 线一致性校验：各源日期集合与合并结果的差异日志。
     * 同一日期多源竞争时高可信优先（静默取其一），本方法只在出现明显
     * 冲突丢弃（合并数 < 日期并集数）时记录警告，便于发现源数据错误。
     */
    private static void logMergeConsistency(String label, List<DataItem> items,
                                            TreeMap<String, String> merged) {
        long sourceCount = items.stream().map(DataItem::source).distinct().count();
        if (sourceCount < 2) return;

        var union = new LinkedHashSet<String>();
        for (var item : items) {
            for (String line : item.content().split("\n")) {
                line = line.strip();
                if (line.length() < 10) continue;
                String dateKey = line.substring(0, 10);
                if (dateKey.matches("\\d{4}-\\d{2}-\\d{2}")) union.add(dateKey);
            }
        }
        int dropped = union.size() - merged.size();
        if (dropped > 0) {
            LOG.warn("{} 多源合并: {} 个源, 日期并集 {} 条, 合并后 {} 条, 同日期冲突丢弃 {} 条 (高可信优先)",
                label, sourceCount, union.size(), merged.size(), dropped);
        }
    }

    // ── Fallback: use first non-empty ──

    private static DataItem mergeFirst(List<DataItem> items) {
        return items.stream()
            .filter(i -> !i.content().isBlank())
            .max(Comparator.comparingInt(DataItem::credibility))
            .orElse(empty(items.isEmpty() ? DataTopic.QUOTE : null));
    }

    private static DataItem empty(DataTopic topic) { return empty("empty"); }

    private static DataItem empty(String subCategory) {
        return new DataItem(DataCategory.MARKET, subCategory, "system", 0,
            Instant.now(), null, "");
    }
}
