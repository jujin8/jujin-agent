package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.agent.runtime.prompt.PromptMarkdown;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * 分析师共享的**数据/输出小工具**。
 *
 * <p>从旧的 {@code AnalystBase} 静态面拆出：不是模板、不持有执行状态，
 * 任何分析师（无论是否走 {@link AnalystSupport}）都可以组合使用。
 */
public final class AnalystData {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystData.class);
    public static final int MAX_ITEMS_PER_ANALYST = 12;
    public static final int MAX_ITEM_CONTENT_CHARS = 400;

    private AnalystData() {}

    public static String stylePreface(FlowContext ctx) {
        String s = ctx.<String>getOrDefault(KEY.INVEST_STYLE_CTX, "");
        return s.isBlank() ? "" : PromptMarkdown.load(
            AnalystData.class, "prompts/analyst-style.md", Map.of("style", s));
    }

    public static String contextKey(String role) {
        return "analyst_ctx::" + role;
    }

    public static String ctxStyleId(FlowContext ctx) {
        String id = ctx.<String>getAs(KEY.INVEST_STYLE_ID);
        return id != null ? id : "";
    }

    public static boolean isEmptyResult(JsonObject r) {
        if (r == null) return true;
        try {
            return r.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean transientError(String message) {
        if (message == null) return false;
        String m = message.toLowerCase(java.util.Locale.ROOT);
        for (String marker : new String[]{"429", " 500", " 502", " 503", " 504",
                "timed out", "deadline exceeded", "connection reset", "empty body"}) {
            if (m.contains(marker)) return true;
        }
        return false;
    }

    public static TopicDataResolver requireStore(DataSession session, TopicDataResolver store) {
        if (session == null || store == null) {
            throw new IllegalStateException(
                "DataSession/DataStore 未就绪 — core:collect 必须先于分析师节点运行");
        }
        return store;
    }

    public static List<DataItem> filterByCode(List<DataItem> items, String code) {
        if (items == null || items.isEmpty()) return List.of();
        if (code == null) return items;
        return items.stream().filter(item -> {
            String sc = item.stockCode();
            if (sc == null || sc.isBlank()) return true;
            boolean match = sc.equals(code);
            if (!match) LOG.warn("Cross-stock data filtered: item for {} in diagnosis of {}", sc, code);
            return match;
        }).toList();
    }

    public static List<DataItem> budget(List<DataItem> items) {
        if (items == null || items.isEmpty()) return List.of();
        return items.stream()
            .sorted(java.util.Comparator.comparingInt(DataItem::credibility).reversed())
            .limit(MAX_ITEMS_PER_ANALYST)
            .toList();
    }

    public static String formatItem(DataItem item) {
        if (item == null) return "";
        String head = "[" + item.category() + " | " + item.source()
            + (item.stockCode() != null && !item.stockCode().isBlank() ? " | " + item.stockCode() : "")
            + " | cred:" + item.credibility() + "/10 | " + item.timestamp() + "]\n";
        return head + truncate(item.content(), MAX_ITEM_CONTENT_CHARS);
    }

    public static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    public static String anchor(String name, String code) {
        if (name == null || name.isBlank()) return "";
        return "分析对象: " + name + (code != null ? "(" + code + ")" : "") + "\n\n";
    }

    public static String anchor(com.jujin.agent.storage.StockIdentity identity,
                                com.jujin.agent.storage.StockInfo info) {
        if (identity == null || identity.name() == null || identity.name().isBlank()) return "";
        var sb = new StringBuilder("分析对象: ")
            .append(identity.name()).append("(").append(identity.code()).append(")");
        if (info != null) {
            boolean hasIndustry = info.industry() != null && !info.industry().isBlank();
            sb.append("\n行业: ").append(hasIndustry ? info.industry() : "未知");
            sb.append(" | ").append(info.board().label());
            if (!info.area().isBlank()) sb.append(" | 地区: ").append(info.area());
            if (!info.conceptTags().isEmpty())
                sb.append("\n概念: ").append(String.join(", ", info.conceptTags()));
        }
        return sb.append("\n\n").toString();
    }
}
