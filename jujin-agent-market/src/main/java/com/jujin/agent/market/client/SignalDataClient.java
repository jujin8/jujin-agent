package com.jujin.agent.market.client;

import com.jujin.agent.storage.Board;

import com.jujin.agent.storage.DataUtils;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A-stock signal data: Dragon Tiger Board, consensus EPS, concept blocks.
 * All from East Money free APIs — zero auth required.
 */
public final class SignalDataClient {

    private final HttpGateway http;
    private final EastMoneyRateLimiter emLimiter;

    @Inject
    public SignalDataClient(HttpGateway http, EastMoneyRateLimiter emLimiter) {
        this.http = http;
        this.emLimiter = emLimiter;
    }

    // ═══════════════════════════════════════════════════════════════
    // Dragon Tiger Board (龙虎榜)
    // ═══════════════════════════════════════════════════════════════

    public record LhbEntry(String date, String reason, String buySeats, String sellSeats,
                           BigDecimal buyAmount, BigDecimal sellAmount, BigDecimal netAmount) {}

    /**
     * Fetch dragon-tiger board appearances for a stock.
     * @param code 6-digit A-stock code
     * @param lookBackDays how many days back to search (default 30)
     */
    public List<LhbEntry> fetchDragonTigerBoard(String code, int lookBackDays)
        throws IOException, InterruptedException {
        // 2026-11：旧 push2 lhb/his 已 404；改用 datacenter 的龙虎榜报表。
        int pageSize = Math.max(1, Math.min(lookBackDays, 60));
        String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
            + "?reportName=RPT_DAILYBILLBOARD_DETAILSNEW&columns=ALL"
            + "&filter=(SECURITY_CODE%3D%22" + code + "%22)"
            + "&sortColumns=TRADE_DATE&sortTypes=-1"
            + "&pageNumber=1&pageSize=" + pageSize;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseLhb(JsonUtils.parseObject(resp.body()));
    }

    static List<LhbEntry> parseLhb(JsonObject root) {
        JsonObject result = root != null ? root.getObject("result") : null;
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null || data.size() == 0) return List.of();
        List<LhbEntry> entries = new ArrayList<>();
        for (int i = 0; i < Math.min(data.size(), 20); i++) {
            JsonObject item = data.getObject(i);
            if (item == null) continue;
            String date = str(item, "TRADE_DATE");
            if (date.length() >= 10) date = date.substring(0, 10);
            String reason = str(item, "EXPLANATION");
            if (reason.isBlank()) reason = str(item, "EXPLAIN");
            entries.add(new LhbEntry(date, reason,
                str(item, "BUY_SEAT_NEW"), str(item, "SELL_SEAT_NEW"),
                wan(item, "BILLBOARD_BUY_AMT"), wan(item, "BILLBOARD_SELL_AMT"),
                wan(item, "BILLBOARD_NET_AMT")));
        }
        return entries;
    }

    /** 数据中心的金额单位是元，对外沿用“万”的口径。 */
    private static BigDecimal wan(JsonObject item, String key) {
        BigDecimal yuan = DataUtils.bd(item.getString(key));
        return yuan == null ? null : yuan.divide(BigDecimal.valueOf(10_000));
    }

    private static String str(JsonObject item, String key) {
        String v = item.getString(key);
        return v == null ? "" : v.strip();
    }

    // ═══════════════════════════════════════════════════════════════
    // Consensus EPS (分析师一致预期)
    // ═══════════════════════════════════════════════════════════════

    public record ConsensusEps(int analystCount, BigDecimal epsAvg, BigDecimal epsHigh,
                               BigDecimal epsLow, BigDecimal forwardPE, BigDecimal peg,
                               String fiscalYear) {}

    public List<ConsensusEps> fetchConsensus(String code) throws IOException, InterruptedException {
        String marketCode = code.startsWith("6") ? "SH" + code : "SZ" + code;
        // F10 盈利预测接口：返回逐年 EPS/PE/ROE/净利润预测 + 评级机构数。
        // 旧端点 RPT_VALUEANALYSIS_DET 是"估值分析"（单行当前估值，无预测 EPS），
        // 且 SECURITY_CODE 过滤器不接受 SH/SZ 前缀 → 一直返回空。
        String url = "https://emweb.securities.eastmoney.com/PC_HSF10/ProfitForecast/PageAjax"
            + "?code=" + marketCode;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseConsensus(JsonUtils.parseObject(resp.body()));
    }

    private List<ConsensusEps> parseConsensus(JsonObject root) {
        if (root == null) return List.of();
        // yctj_chart: 逐年 EPS/PE/ROE 预测（yctj_list 的 PE 为空）
        JsonArray list = root.getArray("yctj_chart");
        if (list == null || list.isEmpty()) return List.of();

        // 评级机构数（pjtj 首条）
        int analystCount = 0;
        JsonArray pjtj = root.getArray("pjtj");
        if (pjtj != null && !pjtj.isEmpty()) {
            Integer n = pjtj.getObject(0).getInt("RATING_ORG_NUM");
            if (n != null) analystCount = n;
        }

        List<ConsensusEps> items = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            JsonObject item = list.getObject(i);
            if (item == null) continue;
            items.add(new ConsensusEps(analystCount,
                item.getBigDecimal("EPS"), null, null,
                item.getBigDecimal("PE"), null,
                item.getString("YEAR")));
        }
        // 前瞻 PEG = PE ÷ 预测 EPS 同比增速（次年/当年 - 1），最后一年无增速 → null
        for (int i = 0; i + 1 < items.size(); i++) {
            var cur = items.get(i);
            var next = items.get(i + 1);
            if (cur.forwardPE() != null && cur.epsAvg() != null && next.epsAvg() != null
                    && cur.epsAvg().signum() > 0) {
                double growth = next.epsAvg().doubleValue() / cur.epsAvg().doubleValue() - 1.0;
                if (growth > 0) {
                    items.set(i, new ConsensusEps(cur.analystCount(), cur.epsAvg(), null, null,
                        cur.forwardPE(),
                        BigDecimal.valueOf(cur.forwardPE().doubleValue() / (growth * 100.0)),
                        cur.fiscalYear()));
                }
            }
        }
        return items;
    }

    // ═══════════════════════════════════════════════════════════════
    // Concept blocks (概念板块)
    // ═══════════════════════════════════════════════════════════════

    public record ConceptBlock(String name, BigDecimal changePct, int stockCount, String leadingStock) {}

    /**
     * 个股所属板块（slist/get）中的一个标签。
     *
     * <p>东财用 {@code f19} 区分板块层级：1=地域、2=行业、3=概念/指数。
     * 行业和概念标签用于 StockInfoEnricher，不能把地域当行业。
     */
    public record BoardTag(String name, int type) {}

    /**
     * 拉取一只股票所属的全部行业/概念标签。
     *
     * <p>东财当前 {@code clist/get} 对非浏览器请求会直接断连接，但
     * {@code slist/get} 仍正常；这是个股维度的可用替代，不用于全市场排行。
     */
    public List<BoardTag> fetchBoardTags(String code) throws IOException, InterruptedException {
        String secid = code.startsWith("6") ? "1." + code : "0." + code;
        String url = "https://push2.eastmoney.com/api/qt/slist/get"
            + "?secid=" + secid
            + "&spt=3&fltt=2&invt=2&pi=0&pz=100&po=1&np=1"
            + "&fields=f12,f14,f19";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/").GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseBoardTags(JsonUtils.parseObject(resp.body()));
    }

    static List<BoardTag> parseBoardTags(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (!(diff instanceof JsonArray arr)) return List.of();
        List<BoardTag> tags = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            String name = item.getString("f14");
            Integer type = item.getInt("f19");
            if (name == null || name.isBlank() || type == null) continue;
            tags.add(new BoardTag(name, type));
        }
        return tags;
    }

    public List<ConceptBlock> fetchConceptBlocks(String code) throws IOException, InterruptedException {
        String secid = code.startsWith("6") ? "1." + code : "0." + code;
        // 2026-11：上游要求分页参数，缺 pi/pz 时返回 rc=102 空数据。
        String url = "https://push2.eastmoney.com/api/qt/slist/get"
            + "?secid=" + secid
            + "&spt=3&fltt=2&invt=2&pi=0&pz=20&po=1&np=1"
            + "&fields=f12,f14,f3,f104,f105,f106,f128";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/").GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseBlocks(JsonUtils.parseObject(resp.body()));
    }

    static List<ConceptBlock> parseBlocks(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        JsonArray arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        List<ConceptBlock> blocks = new ArrayList<>();
        for (int i = 0; i < Math.min(arr.size(), 10); i++) {
            JsonObject item = arr.getObject(i);
            if (item == null) continue;
            blocks.add(new ConceptBlock(
                item.getString("f14"),
                BigDecimal.valueOf(
                    item.getDouble("f3") != null ? item.getDouble("f3") : 0),
                boardStockCount(item),
                item.getString("f128")));
        }
        return blocks;
    }

    /**
     * 板块家数 = 上涨 + 下跌 + 平盘（东财没有单独的"成分股数"字段）。
     *
     * <p><b>不要再把 f124 当家数</b>：它是行情更新时间（epoch 秒），
     * 曾被写进 sector_snapshot 变成 17 亿家的"板块"。
     */
    public static int boardStockCount(JsonObject item) {
        return intOf(item.get("f104")) + intOf(item.get("f105")) + intOf(item.get("f106"));
    }

    private static int intOf(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    // ═══════════════════════════════════════════════════════════════
    // Formatting for LLM context
    // ═══════════════════════════════════════════════════════════════

    public static String formatDragonTiger(List<LhbEntry> entries) {
        if (entries.isEmpty()) return "近30日无龙虎榜记录。";
        StringBuilder sb = new StringBuilder("龙虎榜 (最近" + entries.size() + "次上榜):\n");
        for (var e : entries) {
            sb.append("  ").append(e.date()).append(" | ").append(e.reason()).append("\n");
            sb.append("  买入席位: ").append(e.buySeats()).append("\n");
            sb.append("  卖出席位: ").append(e.sellSeats()).append("\n");
            sb.append("  净买额: ").append(e.netAmount()).append("万\n");
        }
        return sb.toString();
    }

    public static String formatConsensus(List<ConsensusEps> items) {
        if (items.isEmpty()) return "暂无分析师一致预期数据。";
        StringBuilder sb = new StringBuilder("分析师一致预期:\n");
        for (var e : items) {
            sb.append("  ").append(e.fiscalYear()).append(" | ")
              .append(e.analystCount()).append("家机构\n");
            if (e.epsAvg() != null) sb.append("  EPS: ").append(e.epsAvg()).append("\n");
            if (e.forwardPE() != null) sb.append("  PE: ").append(e.forwardPE()).append("\n");
            if (e.peg() != null) sb.append("  PEG: ").append(e.peg()).append("\n");
        }
        return sb.toString();
    }

    public static String formatBlocks(List<ConceptBlock> blocks) {
        if (blocks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("所属概念板块:\n");
        for (var b : blocks) {
            sb.append("  ").append(b.name()).append(" ")
              .append(String.format("%+.2f%%", b.changePct())).append("\n");
        }
        return sb.toString();
    }
    // ═══════════════════════════════════════════════════════════════
    // Industry ranking (申万行业)
    // ═══════════════════════════════════════════════════════════════

    public record IndustryRank(String name, BigDecimal changePct, int stockCount, String leadingStock) {}

    public List<IndustryRank> fetchIndustryRanking() throws IOException, InterruptedException {
        String url = "https://push2.eastmoney.com/api/qt/clist/get"
            + "?pn=1&pz=10&po=1&np=1&fltt=2&invt=2&fid=f3&fs=m:90+t:2"
            + "&fields=f3,f12,f14,f104,f105,f106,f128";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA).header("Referer", "https://quote.eastmoney.com/").GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseIndustryRanking(JsonUtils.parseObject(resp.body()));
    }

    static List<IndustryRank> parseIndustryRanking(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        JsonArray arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        List<IndustryRank> ranks = new ArrayList<>();
        for (int i = 0; i < Math.min(arr.size(), 10); i++) {
            JsonObject item = arr.getObject(i);
            if (item == null) continue;
            Double f3 = item.getDouble("f3");
            ranks.add(new IndustryRank(item.getString("f14"),
                f3 != null ? BigDecimal.valueOf(f3) : BigDecimal.ZERO,
                boardStockCount(item),
                item.getString("f128")));
        }
        return ranks;
    }

    public static String formatIndustryRanking(List<IndustryRank> ranks) {
        if (ranks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("行业板块涨幅排名 (申万):\n");
        for (var r : ranks)
            sb.append("  ").append(r.name()).append(" ").append(String.format("%+.2f%%", r.changePct()))
              .append(" (").append(r.stockCount()).append("家, 龙头:").append(r.leadingStock()).append(")\n");
        return sb.toString();
    }
    // ═══════════════════════════════════════════════════════════════
    // Hot stocks (强势股)
    // ═══════════════════════════════════════════════════════════════

    public record HotStock(String code, String name, BigDecimal changePct, String reason) {}

    /** Fetch today's top gainers with reason tags. A-stock only. */
    public List<HotStock> fetchHotStocks() throws IOException, InterruptedException {
        String url = "https://push2.eastmoney.com/api/qt/clist/get"
            + "?pn=1&pz=10&po=1&np=1&fltt=2&invt=2&fid=f3&fs=m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23"
            + "&fields=f3,f12,f14";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA).header("Referer", "https://quote.eastmoney.com/").GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseHotStocks(JsonUtils.parseObject(resp.body()));
    }

    private List<HotStock> parseHotStocks(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        JsonArray arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        List<HotStock> stocks = new ArrayList<>();
        for (int i = 0; i < Math.min(arr.size(), 10); i++) {
            JsonObject item = arr.getObject(i);
            if (item == null) continue;
            Double f3 = item.getDouble("f3");
            stocks.add(new HotStock(item.getString("f12"), item.getString("f14"),
                f3 != null ? BigDecimal.valueOf(f3) : BigDecimal.ZERO, ""));
        }
        return stocks;
    }

    public static String formatHotStocks(List<HotStock> stocks) {
        if (stocks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("今日强势股 (涨幅榜):\n");
        for (var s : stocks)
            sb.append("  ").append(s.code()).append(" ").append(s.name()).append(" ")
              .append(String.format("%+.2f%%", s.changePct())).append("\n");
        return sb.toString();
    }
}
