package com.jujin.agent.market.client;

import com.jujin.agent.storage.DataUtils;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches hot stocks with reason attribution from 同花顺 (10jqka).
 *
 * <p>同花顺热点归因 provides daily strong stocks with manually-tagged reason labels
 * (题材归因) such as "算力租赁+Token工厂+AI政务". This is useful for hooking
 * 打板层 with sector/theme heat analysis — knowing not just WHICH stocks
 * are limit-up, but WHY they are being chased.
 *
 * <p>Zero auth, direct HTTP. ~73ms for ~125 stocks.
 */
public final class HotStocksClient {

    private static final String THS_HOT_REASON_URL =
        "https://zx.10jqka.com.cn/event/api/getharden/";

    private final HttpGateway http;

    @Inject
    public HotStocksClient(HttpGateway http) {
        this.http = http;
    }

    /** A hot stock with reason tags. */
    public record HotStock(
        String code, String name, String reason,
        String close, String zhangdie, String zhangfu,
        String huanshou, String chengjiaoe, String chengjiaoliang,
        String ddejingliang, String market
    ) {}

    /**
     * Fetch today's hot stocks with reason tags.
     * @param date YYYY-MM-DD format, null = today
     * @return list of hot stocks, may be empty
     */
    public List<HotStock> fetch(String date) throws IOException, InterruptedException {
        if (date == null) date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
        String url = THS_HOT_REASON_URL
            + "date/" + date + "/orderby/date/orderway/desc/charset/GBK/";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .GET().build();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parse(resp.body());
    }

    private List<HotStock> parse(String body) {
        List<HotStock> out = new ArrayList<>();
        try {
            JsonObject root = JsonUtils.parseObject(body);
            if (root == null) return out;
            Integer errcode = root.getInt("errocode");
            if (errcode != null && errcode != 0) return out;
            JsonArray data = root.getArray("data");
            if (data == null) return out;
            for (int i = 0; i < data.size(); i++) {
                JsonObject item = data.getObject(i);
                if (item == null) continue;
                out.add(new HotStock(
                    nvs(item, "code"), nvs(item, "name"), nvs(item, "reason"),
                    nvs(item, "close"), nvs(item, "zhangdie"), nvs(item, "zhangfu"),
                    nvs(item, "huanshou"), nvs(item, "chengjiaoe"),
                    nvs(item, "chengjiaoliang"), nvs(item, "ddejingliang"),
                    nvs(item, "market")));
            }
        } catch (Exception ignored) {}
        return out;
    }

    /**
     * Group hot stocks by their reason tags for sector/theme heat analysis.
     * @return map of reason tag → list of stock codes
     */
    public java.util.Map<String, List<String>> groupByReason(List<HotStock> stocks) {
        var map = new java.util.LinkedHashMap<String, List<String>>();
        for (var s : stocks) {
            if (s.reason() == null || s.reason().isBlank()) continue;
            // A stock may have multiple reasons separated by "+"
            String[] reasons = s.reason().split("\\+");
            for (String r : reasons) {
                r = r.trim();
                if (r.isBlank()) continue;
                map.computeIfAbsent(r, k -> new ArrayList<>()).add(s.code() + " " + s.name());
            }
        }
        return map;
    }

    public static String format(List<HotStock> stocks) {
        if (stocks.isEmpty()) return "暂无热点数据。";
        var sb = new StringBuilder("🔥 当日强势股热点归因 (" + stocks.size() + " 只):\n");
        for (var s : stocks) {
            sb.append("  ").append(s.name()).append("(").append(s.code()).append(")")
              .append(" ").append(s.zhangfu()).append("%");
            if (s.reason() != null && !s.reason().isBlank())
                sb.append(" | ").append(s.reason());
            sb.append("\n");
        }
        return sb.toString();
    }

    /** Format stocks grouped by reason tag — for sector heat analysis. */
    public static String formatByReason(java.util.Map<String, List<String>> grouped) {
        if (grouped.isEmpty()) return "暂无题材归类数据。";
        var sb = new StringBuilder("📂 题材热度分布:\n");
        // Sort by count desc
        var sorted = grouped.entrySet().stream()
            .sorted((a, b) -> Integer.compare(b.getValue().size(), a.getValue().size()))
            .toList();
        for (var e : sorted) {
            sb.append("  ").append(e.getKey()).append(" (").append(e.getValue().size()).append("只): ");
            sb.append(String.join(", ", e.getValue())).append("\n");
        }
        return sb.toString();
    }

    private static String nvs(JsonObject obj, String key) {
        if (obj == null) return "";
        String v = obj.getString(key);
        return v != null ? v : "";
    }
}
