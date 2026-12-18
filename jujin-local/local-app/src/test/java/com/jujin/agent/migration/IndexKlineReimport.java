package com.jujin.agent.migration;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.AdjFactorStore;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.model.KlinePeriod;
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
        run(args.length > 0 ? Path.of(args[0]) : StoragePaths.home());
    }

    public static void run(Path homeDir) throws Exception {
        var klineStore = new KlineStore(homeDir);
        var http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

        // ── 1. 全部 CN 基准指数重采到指数命名空间（CN/index/{code}.bin） ──
        for (var e : INDEX_SYMBOLS.entrySet()) {
            var indexBars = fetchAll(http, e.getValue(), LocalDate.of(2000, 1, 1));
            int n = klineStore.upsertIndex(indexBars, e.getKey(), Market.CN, KlinePeriod.DAILY);
            // 注意：upsertIndex **现在已经写库**（quote.db.bars, is_index=1），不再写 .bin。
            // 下面这段额外写一次库里是历史上的"文件+库双写"，保留只为不改变这个已离线跑的
            // 迁移工具的行为（两次 upsert 幂等）；重跑前可只在库缺失时执行。
            int dbRows = 0;
            try {
                // 需要一个 SymbolSource（PublicDatabases 会读 pool 参数）；null 会直接 NPE
                var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
                    @Override public String resolve(String name) { return null; }
                    @Override public String resolve(String name, String def) { return def; }
                    @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                        return spec.defaultValue();
                    }
                    @Override public String expand(String input) { return input; }
                };
                var dbs = new com.jujin.agent.local.storage.db.PublicDatabases(symbols, StoragePaths.data());
                dbs.bootstrapAll();
                dbRows = new com.jujin.agent.local.storage.db.QuoteBars(dbs)
                    .upsert(indexBars, e.getKey(), Market.CN, "D", true);
            } catch (RuntimeException ex) {
                LOG.warn("index {} 写库失败: {}", e.getKey(), ex.getMessage());
            }
            LOG.info("index {} ({}) written: {} bars (file) + {} bars (quote.db, is_index=1)",
                e.getKey(), e.getValue(), n, dbRows);
        }

        // ── 2. 根目录的遗留指数文件备份（可能损坏/混合序列，避免回退读到坏数据） ──
        // 系统已不再读 .bin（KlineStore 只剩 SQLite 一条路径），这里只是把历史文件挪开；
        // 路径由 StoragePaths.klineFile 描述（旧文件布局的唯一来源）。
        for (String code : INDEX_SYMBOLS.keySet()) {
            Path p = StoragePaths.klineFile(homeDir, "CN", code, "");
            if (!Files.exists(p)) continue;
            Path bak = p.resolveSibling(p.getFileName() + ".legacy.bak");
            Files.move(p, bak, StandardCopyOption.REPLACE_EXISTING);
            LOG.info("backed up legacy root index file -> {}", bak);
        }
    }

    /** 腾讯 fqkline 向后翻页抓取全历史（接口返回"截至 END 的最近 N 根"）。 */
    static List<KLineBar> fetchAll(HttpClient http, String symbol, LocalDate start) throws Exception {
        var all = new TreeMap<LocalDate, KLineBar>();
        LocalDate cursor = MarketTime.today().plusDays(1);
        int pages = 0;
        while (pages < 60) {
            String url = "https://ifzq.gtimg.cn/appstock/app/fqkline/get?param="
                + symbol + ",day,," + cursor + "," + PAGE_SIZE + ",qfq";
            // 参数位必须有（不带会 401 "bad params"），但返回的 `day` 数组是**原始**值；
            // 指数没有分红，真正被复权的是 `qfqday`，我们不读它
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
                    // 上游指数日线有 53/31,607 根 OHLC 不自洽（open 2261.993 > high 2261.99；
                    // 2015-03-27 那根 open/close 跌破 low）。收盘价决定收益、必须保留；
                    // 让高低点包住开收即可 —— 确定性修正，不编造价格。
                    high = Math.max(high, Math.max(open, close));
                    low = Math.min(low, Math.min(open, close));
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
