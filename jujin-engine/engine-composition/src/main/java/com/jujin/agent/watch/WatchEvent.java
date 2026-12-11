package com.jujin.agent.watch;

import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.market.client.FundFlowClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.Announcement;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 内部盯盘事件 —— 行情/公告/财报/资金流扫描产生的**不可信线索**。
 *
 * <p>它不是用户消息，也不是系统指令。事件正文只以 untrusted JSON 块追加到
 * 复核轮的 user 消息里；system prompt 不因事件内容变化。
 *
 * <p>eventId 是幂等键：同一条价格预警、同一条公告、同一只票当天的同方向资金流
 * 只会入库一次。eventId 刻意用 ASCII 组成，便于日志/URL/前端 key 使用。
 */
public record WatchEvent(String eventId, Kind kind, String accountId, String code,
                         String name, Market market, String source, Instant observedAt,
                         String summary, Map<String, Object> facts) {

    public enum Kind { PRICE, ANNOUNCEMENT, EARNINGS, FUND_FLOW }

    public WatchEvent {
        if (eventId == null || eventId.isBlank()) throw new IllegalArgumentException("eventId 不得为空");
        if (kind == null) throw new IllegalArgumentException("kind 不得为空");
        if (accountId == null || accountId.isBlank()) throw new IllegalArgumentException("accountId 不得为空");
        if (code == null || code.isBlank()) throw new IllegalArgumentException("code 不得为空");
        if (market == null) market = Market.CN;
        if (source == null) source = "";
        if (observedAt == null) observedAt = Instant.now();
        if (summary == null) summary = "";
        facts = facts == null ? Map.of() : Map.copyOf(facts);
    }

    /** 持久化/API 用：字段值都是数量有限的标量。 */
    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("eventId", eventId);
        m.put("kind", kind.name());
        m.put("accountId", accountId);
        m.put("code", code);
        m.put("name", name == null ? "" : name);
        m.put("market", market.name());
        m.put("source", source);
        m.put("observedAt", observedAt.toString());
        m.put("summary", summary);
        m.put("facts", facts);
        return Map.copyOf(m);
    }

    /**
     * 从会话事件流的 {@code watch_event} payload 恢复事件。
     *
     * <p>只接受 {@link #toMap()} 写出的字段；未知 kind/缺字段/时间损坏/结构不符
     * 一律返回 {@code null}（调用方跳过），**不得**让启动/恢复因一条坏事件失败。
     */
    public static WatchEvent fromMap(Map<String, Object> m) {
        if (m == null) return null;
        try {
            String eventId = str(m.get("eventId"));
            String kindName = str(m.get("kind"));
            String accountId = str(m.get("accountId"));
            String code = str(m.get("code"));
            if (eventId.isBlank() || accountId.isBlank() || code.isBlank()) return null;
            Kind kind = Kind.valueOf(kindName);
            Market market = Market.CN;
            String marketName = str(m.get("market"));
            if (!marketName.isBlank()) {
                try {
                    market = Market.valueOf(marketName);
                } catch (IllegalArgumentException ignored) {
                    market = Market.CN;
                }
            }
            Instant observedAt = Instant.parse(str(m.get("observedAt")));
            return new WatchEvent(eventId, kind, accountId, code,
                str(m.get("name")), market, str(m.get("source")), observedAt,
                str(m.get("summary")), factsOf(m.get("facts")));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Map<String, Object> factsOf(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) return Map.of();
        var facts = new LinkedHashMap<String, Object>();
        map.forEach((key, value) -> {
            if (key != null && value != null) facts.put(String.valueOf(key), value);
        });
        return facts;
    }

    /** 给模型的视图：不重复 accountId（事件只在本账户复核）。 */
    public Map<String, Object> toPromptMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("eventId", eventId);
        m.put("kind", kind.name());
        m.put("code", code);
        m.put("name", name == null ? "" : name);
        m.put("market", market.name());
        m.put("source", source);
        m.put("observedAt", observedAt.toString());
        m.put("summary", summary);
        m.put("facts", facts);
        return Map.copyOf(m);
    }

    /** 价格预警：用户设的阈值命中；价是触发时的现价。 */
    public static WatchEvent price(AlertService.Fired fired, Instant now) {
        var a = fired.alert();
        String target = plain(a.targetPrice());
        String id = "price:" + safe(fired.accountId()) + ":" + safe(a.code()) + ":"
            + safe(a.direction()) + ":" + target;
        var facts = new LinkedHashMap<String, Object>();
        facts.put("type", "price_alert");
        if (a.direction() != null) facts.put("direction", a.direction());
        if (a.targetPrice() != null) facts.put("targetPrice", a.targetPrice());
        if (fired.price() != null) facts.put("price", fired.price());
        String summary = "价格预警：" + text(a.name(), a.code()) + "（" + a.code() + "）"
            + ("above".equals(a.direction()) ? " 达到/高于 " : " 达到/低于 ")
            + target + "，触发价 " + plain(fired.price());
        return new WatchEvent(id, Kind.PRICE, fired.accountId(), a.code(), a.name(),
            detect(a.code()), "price-alert", now, summary, facts);
    }

    /** 公告；标题/类型命中财报关键词时归为 EARNINGS，而不是普通公告。 */
    public static WatchEvent announcement(String accountId, Announcement a, Instant now) {
        String date = a.date() == null ? "" : a.date().toString();
        String id = "announcement:" + safe(accountId) + ":" + safe(a.secCode()) + ":"
            + date + ":" + hash(a.title());
        Kind kind = isEarnings(a.typeName(), a.title()) ? Kind.EARNINGS : Kind.ANNOUNCEMENT;
        var facts = new LinkedHashMap<String, Object>();
        facts.put("title", a.title() == null ? "" : a.title());
        facts.put("announcementType", a.typeName() == null ? "" : a.typeName());
        facts.put("date", date);
        if (a.pdfUrl() != null && !a.pdfUrl().isBlank()) facts.put("pdf", a.pdfUrl());
        String summary = (kind == Kind.EARNINGS ? "财报事件：" : "公告：")
            + (a.title() == null ? "" : a.title())
            + (a.typeName() == null || a.typeName().isBlank() ? "" : "（" + a.typeName() + "）");
        return new WatchEvent(id, kind, accountId, a.secCode(), a.secName(),
            Market.CN, "cninfo", now, summary, facts);
    }

    /** 资金流：同一天同方向只入库一次；金额阈值由 scanner 判断。 */
    public static WatchEvent fundFlow(String accountId, FundFlowClient.FundFlowData d, Instant now) {
        LocalDate day = now.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
        String direction = d.mainDirection() == null ? "unknown" : d.mainDirection();
        // 中文方向不能直接进 ASCII eventId（会被 safe() 抹成同一串下划线）。
        String directionKey = direction.contains("流入") ? "inflow"
            : direction.contains("流出") ? "outflow" : "neutral";
        String id = "fundflow:" + safe(accountId) + ":" + safe(d.code()) + ":"
            + day + ":" + directionKey;
        var facts = new LinkedHashMap<String, Object>();
        facts.put("mainFlowYi", d.mainFlow());
        facts.put("mainDirection", direction);
        if (d.changePct() != null) facts.put("changePct", d.changePct());
        if (d.turnover() != null) facts.put("turnover", d.turnover());
        String summary = "资金流：" + text(d.name(), d.code()) + "（" + d.code() + "）"
            + direction + "，主力净流入 " + plain(d.mainFlow()) + " 亿";
        return new WatchEvent(id, Kind.FUND_FLOW, accountId, d.code(), d.name(),
            Market.CN, "eastmoney-fundflow", now, summary, facts);
    }

    /** 财报关键词判定（保守；宁可归普通公告，也不要把减持公告说成财报）。 */
    static boolean isEarnings(String type, String title) {
        String t = (type == null ? "" : type) + " " + (title == null ? "" : title);
        return t.contains("年度报告") || t.contains("半年度报告") || t.contains("季度报告")
            || t.contains("业绩预告") || t.contains("业绩快报") || t.contains("财务报告")
            || t.toLowerCase(Locale.ROOT).contains("annual report");
    }

    private static Market detect(String code) {
        try { return Market.detect(code); } catch (RuntimeException e) { return Market.CN; }
    }

    private static String safe(String value) {
        return value == null ? "" : value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String plain(BigDecimal value) {
        return value == null ? "?" : value.stripTrailingZeros().toPlainString();
    }

    private static String hash(String value) {
        return Integer.toHexString((value == null ? "" : value).hashCode());
    }
}
