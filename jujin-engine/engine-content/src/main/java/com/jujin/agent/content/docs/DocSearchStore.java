package com.jujin.agent.content.docs;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 本地全文检索 —— 在**已物化的语料**里找东西（网页、投喂文档、报告）。
 *
 * <p><b>为什么需要它</b>：`web_search` 是看外部世界的窗口，但真正天天用的是
 * "翻自己的账本" —— "三个月前我怎么判断这只票""那份研报里怎么讲硅料价格"。
 * 这些内容已经落在 {@code accounts/<id>/documents}，不检索等于没用。
 *
 * <p><b>为什么先不用 Lucene（如实记录的取舍）</b>：Lucene 需要三个 jar（core/queryparser/
 * analysis），当前环境离线取不到。而 jujin 的语料规模是"千级文档"，线性扫描完全够用。
 * 所以 v1 用**零依赖扫描 + 二段计分**：
 * <pre>
 * score = 整串命中次数 × 3 + 双字（bigram）命中次数
 * </pre>
 * 中文没有空格分词，双字切分是小语料下最稳的近似（且不需要词典）。
 * 换 Lucene 是**替换实现**而非改调用方 —— 所以接口按"能换"设计。
 *
 * <p><b>三条纪律</b>：
 * <ul>
 *   <li>**命中必带日期**：{@code SourceRef.fetchedAt} / {@code publishedAt} 一起返回 ——
 *       复盘场景只能看当时已存在的内容，没有日期的命中无法用于判断</li>
 *   <li>**只搜已落盘的**：不搜"实时抓取结果"，否则同一查询在不同时间给不同答案，破坏可复现</li>
 *   <li>**空结果与检索失败要区分**：语料里真没有 vs 索引读不出来，回给模型的话不一样</li>
 * </ul>
 */
public final class DocSearchStore {

    private static final Logger LOG = LoggerFactory.getLogger(DocSearchStore.class);

    /** 单条命中。 */
    public record Hit(String id, String uri, String title, String snippet, int score,
                      String source, String publishedAt, String fetchedAt) {}

    /** 检索结果（区分"没命中"与"检索失败"）。 */
    public record Result(List<Hit> hits, boolean failed, String note) {}

    private final DocumentStore docs;

    @Inject
    public DocSearchStore(DocumentStore docs) {
        this.docs = docs;
    }

    /**
     * 检索。
     *
     * @param query 关键词（中文按整串 + 双字匹配）
     * @param limit 返回条数上限
     * @param from  只搜该日期之后抓取/发布的（可空）
     * @param to    只搜该日期之前（可空）
     * @param kinds 限定来源类型（空 = 全部）
     */
    public Result search(String accountId, String query, int limit, LocalDate from, LocalDate to,
                         Set<DocumentStore.Kind> kinds) {
        if (accountId == null || accountId.isBlank()) {
            return new Result(List.of(), true,
                "本地检索缺少账户（不能跨账户检索语料）");
        }
        if (query == null || query.isBlank()) {
            return new Result(List.of(), false, "查询为空");
        }
        List<DocumentStore.SourceRef> refs;
        try {
            refs = docs.list(accountId);
        } catch (RuntimeException e) {
            // 索引读不出来 ≠ 没命中 —— 必须区分，否则模型会以为"这事没发生过"
            LOG.warn("doc_search 读取索引失败: {}", e.getMessage());
            return new Result(List.of(), true, "索引读取失败：" + e.getMessage());
        }
        if (refs.isEmpty()) {
            return new Result(List.of(), false, "语料为空（还没有抓取或投喂过文档）");
        }

        String q = query.trim();
        var hits = new ArrayList<Hit>();
        int readFailures = 0;
        String readError = null;
        for (var ref : refs) {
            if (kinds != null && !kinds.isEmpty() && !kinds.contains(ref.kind())) continue;
            if (!inWindow(ref, from, to)) continue;

            String text;
            try {
                text = docs.textOfChecked(accountId, ref.sha256()).orElse("");
            } catch (IOException e) {
                readFailures++;
                if (readError == null) readError = e.getMessage();
                continue;
            }
            if (text.isEmpty()) continue;

            int score = score(text, q);
            if (score <= 0) continue;
            hits.add(new Hit(ref.id(), ref.uri(), ref.title(), snippet(text, q),
                score, ref.kind().name(), ref.publishedAt(), ref.fetchedAt().toString()));
        }

        hits.sort(Comparator.comparingInt(Hit::score).reversed());
        if (hits.size() > limit) hits = new ArrayList<>(hits.subList(0, limit));
        if (readFailures > 0) {
            return new Result(List.copyOf(hits), true,
                "正文读取失败 " + readFailures + " 篇（结果可能不完整）：" + readError);
        }
        return new Result(List.copyOf(hits), false,
            hits.isEmpty() ? "已检索 " + refs.size() + " 篇，没有命中" : null);
    }

    // ── 计分与摘要 ──────────────────────────────────────────

    /** 整串命中权重高于双字；双字覆盖"多处分散出现"的情况。 */
    static int score(String text, String query) {
        int exact = countOccurrences(text, query);
        int bigram = 0;
        for (int i = 0; i + 1 < query.length(); i++) {
            bigram += countOccurrences(text, query.substring(i, i + 2));
        }
        return exact * 3 + bigram;
    }

    /** 取首次命中前后各 80 字的摘要（让模型看到上下文，而不是只有关键词）。 */
    static String snippet(String text, String query) {
        int at = text.indexOf(query);
        if (at < 0) {
            // 整串没命中（只有双字命中）→ 用首个双字定位
            for (int i = 0; i + 1 < query.length(); i++) {
                at = text.indexOf(query.substring(i, i + 2));
                if (at >= 0) break;
            }
        }
        if (at < 0) return text.length() > 160 ? text.substring(0, 160) : text;
        int start = Math.max(0, at - 80);
        int end = Math.min(text.length(), at + query.length() + 80);
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }

    private static int countOccurrences(String haystack, String needle) {
        if (needle == null || needle.isEmpty() || haystack == null) return 0;
        int count = 0, idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static boolean inWindow(DocumentStore.SourceRef ref, LocalDate from, LocalDate to) {
        LocalDate d = dateOf(ref);
        if (d == null) return from == null && to == null;
        if (from != null && d.isBefore(from)) return false;
        if (to != null && d.isAfter(to)) return false;
        return true;
    }

    /** 优先用原文发布日；没有则用抓取日（抓取日是"这份东西何时进入语料"）。 */
    private static LocalDate dateOf(DocumentStore.SourceRef ref) {
        String raw = ref.publishedAt() != null && !ref.publishedAt().isBlank()
            ? ref.publishedAt()
            : ref.fetchedAt() != null ? ref.fetchedAt().toString() : null;
        if (raw == null) return null;
        try {
            return LocalDate.parse(raw.length() > 10 ? raw.substring(0, 10) : raw);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
