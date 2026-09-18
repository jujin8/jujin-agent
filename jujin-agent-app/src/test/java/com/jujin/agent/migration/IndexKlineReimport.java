package com.jujin.agent.migration;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.KlineStore.Period;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 指数/股票 K 线重采工具（修复 000906 混合序列问题）：
 * <ol>
 *   <li>抓取中证800 指数（sh000906）全历史 → {@code CN/index/000906.bin}（指数命名空间）</li>
 *   <li>备份并重采浙商中拓股票（sz000906）全历史 → {@code CN/000906.bin}（股票命名空间）</li>
 *   <li>把既有指数文件（000016/000300/000905/399001/399006）移动到 index 子目录</li>
 * </ol>
 * 数据源：腾讯行情 fqkline API，向前翻页（每页 800 根）。
 */
public final class IndexKlineReimport {

    private static final Logger LOG = LoggerFactory.getLogger(IndexKlineReimport.class);

    private static final int PAGE_SIZE = 800;

    /** CN 基准指数 → 腾讯行情 symbol（全部重采到 index 子目录）。 */
    private static final Map<String, String> INDEX_SYMBOLS = Map.of(
        "000016", "sh000016",   // 上证50
        "000300", "sh000300",   // 沪深300
        "000905", "sh000905",   // 中证500
        "000906", "sh000906",   // 中证800
        "399001", "sz399001",   // 深证成指
        "399006", "sz399006");  // 创业板指

    private IndexKlineReimport() {}

    public static void main(String[] args) throws Exception {
        run(args.length > 0 ? Path.of(args[0]) : StoragePaths.ROOT);
    }

    public static void run(Path appDir) throws Exception {
        var klineStore = new KlineStore(appDir, new AdjFactorStore(appDir));
        var http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

        // ── 1. 全部 CN 基准指数重采到指数命名空间（CN/index/{code}.bin） ──
        for (var e : INDEX_SYMBOLS.entrySet()) {
            var indexBars = fetchAll(http, e.getValue(), LocalDate.of(2000, 1, 1));
            int n = klineStore.upsertIndex(indexBars, e.getKey(), Market.CN, Period.DAILY);
            LOG.info("index {} ({}) written: {} bars -> CN/index/{}.bin",
                e.getKey(), e.getValue(), n, e.getKey());
        }

        // ── 2. 根目录的遗留指数文件备份（可能损坏/混合序列，避免回退读到坏数据） ──
        for (String code : INDEX_SYMBOLS.keySet()) {
            Path p = klineStore.filePath(code, Market.CN, Period.DAILY, false);
            if (!Files.exists(p)) continue;
            Path bak = p.resolveSibling(p.getFileName() + ".legacy.bak");
            Files.move(p, bak, StandardCopyOption.REPLACE_EXISTING);
            LOG.info("backed up legacy root index file -> {}", bak);
        }
    }

    /** 腾讯 fqkline 向后翻页抓取全历史（接口返回"截至 END 的最近 N 根"）。 */
    static List<KLineBar> fetchAll(HttpClient http, String symbol, LocalDate start) throws Exception {
        var all = new TreeMap<LocalDate, KLineBar>();
        LocalDate cursor = LocalDate.now().plusDays(1);
        int pages = 0;
        while (pages < 60) {
            String url = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param="
                + symbol + ",day,," + cursor + "," + PAGE_SIZE + ",qfq";
            var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", "Mozilla/5.0")
                .GET().build();
            String body;
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            body = resp.body();
            JsonArray rows = dayRows(body, symbol);
            if (rows == null || rows.isEmpty()) break;

            LocalDate last = null;
            LocalDate first = null;
            for (int i = 0; i < rows.size(); i++) {
                JsonArray row = rows.getArray(i);
                if (row == null || row.size() < 6) continue;
                try {
                    LocalDate d = LocalDate.parse(row.getString(0));
                    double open = Double.parseDouble(row.getString(1));
                    double close = Double.parseDouble(row.getString(2));
                    double high = Double.parseDouble(row.getString(3));
                    double low = Double.parseDouble(row.getString(4));
                    long vol = (long) Double.parseDouble(row.getString(5));
                    // A股成交量单位=手（×100 股）；成交额 ≈ 量×100×均价
                    double amount = vol * 100.0 * (open + high + low + close) / 4.0;
                    all.put(d, new KlineStore.Bar(d,
                        bd(open), bd(high), bd(low), bd(close), vol, bd(amount)));
                    last = d;
                    if (first == null || d.isBefore(first)) first = d;
                } catch (Exception ignored) {}
            }
            pages++;
            if (rows.size() < PAGE_SIZE || first == null) break;
            if (first.isBefore(start)) break;
            cursor = first.minusDays(1);
            Thread.sleep(200);
        }
        LOG.info("fetched {} bars for {}", all.size(), symbol);
        return new ArrayList<>(all.values());
    }

    /** 取 day/qfqday 数组。 */
    private static JsonArray dayRows(String body, String symbol) {
        try {
            var data = JsonUtils.parseObject(body).getObject("data").getObject(symbol);
            if (data == null) return null;
            var day = data.getArray("day");
            return day != null ? day : data.getArray("qfqday");
        } catch (Exception e) {
            return null;
        }
    }

    private static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }
}
