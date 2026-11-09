package com.jujin.agent.data.db;

import com.jujin.agent.data.DataReadException;
import com.jujin.agent.data.EastMoneyDividendClient.DividendRecord;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 复权因子存储（方案 A 核心，2026-08 新增）。
 *
 * <p>存储"累计复权因子变化点"：{@code factor(t) = hfq价(t) / day价(t)}（腾讯 hfq/不复权推导）。
 * 因子在除权日跳变、平时恒定；历史因子段不受新除权影响（追加式）。
 *
 * <p>任意时点前复权价 = {@code day价(t) × factor(t) / factor(最新)}。
 * 因此 K 线只需存真实价（永不漂移），分红后只需追加新因子变化点，无需重采全历史。
 *
 * <p>存储: {@code market/kline/adj/{code}.jsonl}，每行 {@code {"date":"...","factor":x}}（变化点）。
 */
public final class AdjFactorStore {

    private static final Logger LOG = LoggerFactory.getLogger(AdjFactorStore.class);
    private static final double CHANGE_THRESHOLD = 0.001;   // factor 相对变化 >0.1% 记为变化点

    private final Path dir;
    /** 库存储（quote.db.adj_factor）；测试/工具可走文件后备。 */
    private final QuoteBars bars;
    /** code → 变化点列表（按日期升序）。 */
    private final ConcurrentHashMap<String, List<FactorPoint>> cache = new ConcurrentHashMap<>();

    /** 因子变化点：date 起该因子生效（含当日）。 */
    public record FactorPoint(LocalDate date, double factor) {}

    /**
     * 复权因子落 `quote.db.adj_factor`（2026-11-06 起；原 `market/kline/adj/<code>.jsonl` 已退役）。
     *
     * <p>**为什么必须与 bars 同库**：前复权价 = 真实价 × 因子/最新因子。两者放在不同存储里，
     * "因子更新了但行情没更新"（或反之）就会算出**静默错误的价格** —— 这是本项目历史上
     * 踩过的"假暴跌"来源之一。同库同事务边界，至少不会出现跨存储的半更新。
     */
    @com.jujin.freeway.ioc.annotation.Inject
    public AdjFactorStore(QuoteBars bars) {
        this.bars = bars;
        this.dir = null;
    }

    @Deprecated
    public AdjFactorStore(@com.jujin.freeway.ioc.annotation.Inject("dataDir") Path baseDir) {
        this.dir = baseDir.resolve(StoragePaths.MARKET_KLINE).resolve("adj");
        this.bars = null;
    }

    /**
     * 复权因子序列是否存在。
     *
     * <p>库模式下**绝不能碰 filePath**：新构造把 `dir` 置空，走文件路径会 NPE
     * （实测：全市场采集时每只票都报 `Cannot invoke "Path.resolve(String)" because "dir" is null`）。
     */
    public boolean hasFactors(String code, Market market) {
        if (market != Market.CN) return false;
        List<FactorPoint> pts = cache.get(code);
        if (pts != null) return !pts.isEmpty();
        if (bars != null) return !load(code).isEmpty();
        return dir != null && Files.exists(filePath(code));
    }

    /** 截至 date 的累计复权因子（找 date ≤ t 的最后变化点）。无记录返回 1.0（不调整）。 */
    public double factorAt(String code, String /*Market unused*/ market, LocalDate date) {
        return factorAt(code, date);
    }

    public double factorAt(String code, LocalDate date) {
        var pts = load(code);
        if (pts.isEmpty()) return 1.0;
        int lo = 0, hi = pts.size() - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (!pts.get(mid).date().isAfter(date)) { ans = mid; lo = mid + 1; }
            else hi = mid - 1;
        }
        return ans < 0 ? pts.get(0).factor() : pts.get(ans).factor();
    }

    /** 最新复权因子（除权基准）。无记录返回 1.0。 */
    public double latestFactor(String code, Market market) {
        var pts = load(code);
        return pts.isEmpty() ? 1.0 : pts.get(pts.size() - 1).factor();
    }

    /**
     * 复权变化点全量（日期升序快照；无记录返回空）。
     *
     * <p>供需要事件粒度的场景（如量能股本口径对齐：从相邻点比值还原单次除权
     * 因子，区分送转股数变动与纯现金分红）。返回副本，可安全遍历。
     */
    public List<FactorPoint> points(String code) {
        return List.copyOf(load(code));
    }

    public double latestFactor(String code) {
        return latestFactor(code, Market.CN);
    }

    /**
     * 保存某股复权因子（全量覆盖，幂等）。
     * points 须按日期升序；空列表 = 删除因子（该股无复权记录）。
     */
    public void save(String code, Market market, List<FactorPoint> points) {
        if (market != Market.CN) return;
        List<FactorPoint> sorted = new ArrayList<>(points);
        sorted.sort((a, b) -> a.date().compareTo(b.date()));
        write(code, sorted);
        cache.put(code, List.copyOf(sorted));
    }

    /**
     * 变化点序列逐点比对 — 日期必须完全一致，倍率相对差 &gt;0.1% 视为不同。
     *
     * <p>重推与实时采集共用：判断"是否真的有变化"，避免无变化时重写文件
     * （也让"整批重推 0 变化"成为一个可被外部识别的信号）。
     */
    public static boolean samePoints(List<FactorPoint> a, List<FactorPoint> b) {
        if (a == null || b == null) return a == b;
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).date().equals(b.get(i).date())) return false;
            double x = a.get(i).factor(), y = b.get(i).factor();
            if (Math.abs(x / y - 1.0) > 0.001) return false;
        }
        return true;
    }

    /**
     * 从真实价日 K + 分红送转记录推导标准累计复权因子变化点。
     *
     * <p>A 股标准算法：除权除息日 t，除权前收盘 P_pre、每股送转 S、每股派息 D，
     * 除权参考价 P_ref = (P_pre - D)/(1+S)，复权因子 f = P_pre/P_ref = P_pre×(1+S)/(P_pre-D)。
     * 累计因子 C(t) = ∏_{除权日≤t}(f)。P_pre 取除权日前一交易日的真实收盘。
     *
     * <p>返回 (除权日, 累计因子 C) 变化点，按日期升序。
     *
     * <p><b>注意</b>：这是<b>旧口径</b>（纯东财分红推导）。全市场重推与实时采集
     * 都应走 {@link com.jujin.agent.data.AdjFactorBuilder}（东财事件全集 × 新浪幅度），
     * 否则会用旧口径静默覆盖合并结果。保留此方法仅作退路与对账基线。
     */
    public static List<FactorPoint> buildFromDividends(
            List<? extends KLineBar> dayBars, List<DividendRecord> dividends) {
        Map<LocalDate, Double> closeByDate = new java.util.HashMap<>();
        for (var b : dayBars) {
            if (b.close().signum() > 0) closeByDate.put(b.date(), b.close().doubleValue());
        }
        var sortedDivs = new ArrayList<>(dividends);
        sortedDivs.sort((a, b) -> a.exDate().compareTo(b.exDate()));

        var points = new ArrayList<FactorPoint>();
        double cum = 1.0;
        for (var d : sortedDivs) {
            double S = d.bonusPerShare() + d.transferPerShare();
            double D = d.dividendPerShare();
            if (S <= 0 && D <= 0) continue;
            // 除权日前一交易日真实收盘
            double pre = 0;
            LocalDate scan = d.exDate().minusDays(1);
            for (int i = 0; i < 10 && !scan.isBefore(d.exDate().minusDays(10)); i++) {
                Double c = closeByDate.get(scan);
                if (c != null && c > 0) { pre = c; break; }
                scan = scan.minusDays(1);
            }
            if (pre <= D) continue;   // 派息超股价（异常）跳过
            double f = pre * (1 + S) / (pre - D);
            cum *= f;
            points.add(new FactorPoint(d.exDate(), cum));
        }
        return points;
    }

    /**
     * 从完整日度序列推导变化点：factor 相对上一变化点变化 > 阈值时记录。
     * dates/factors 须对齐且按日期升序。
     */
    public static List<FactorPoint> derivePoints(List<LocalDate> dates, List<Double> factors) {
        var points = new ArrayList<FactorPoint>();
        double last = 0;
        for (int i = 0; i < dates.size(); i++) {
            double f = factors.get(i);
            if (f <= 0) continue;
            if (points.isEmpty() || Math.abs(f / last - 1) > CHANGE_THRESHOLD) {
                points.add(new FactorPoint(dates.get(i), f));
                last = f;
            }
        }
        return points;
    }

    // ── IO ──────────────────────────────────────────────

    private Path filePath(String code) {
        if (dir == null) {
            // 库模式没有文件目录：说明调用点漏改（见 hasFactors 的注释）
            throw new IllegalStateException(
                "AdjFactorStore 运行在库模式（quote.db.adj_factor），不应访问文件路径: " + code);
        }
        return dir.resolve(code + ".jsonl");
    }

    private List<FactorPoint> load(String code) {
        List<FactorPoint> cached = cache.get(code);
        if (cached != null) return cached;
        // 优先库（quote.db.adj_factor）；库不可用时才回退文件（测试/导入工具）
        if (bars != null) {
            var pts = bars.adjFactors(code).stream()
                .map(q -> new FactorPoint(q.date(), q.factor())).toList();
            if (!pts.isEmpty() || dir == null) {
                cache.put(code, pts);
                return pts;
            }
        }
        try {
            Path f = filePath(code);
            if (!Files.exists(f)) return List.of();
            var pts = new ArrayList<FactorPoint>();
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                JsonObject o;
                try {
                    o = JsonUtils.parseObject(line);
                } catch (RuntimeException torn) {
                    // 撕裂的半行只丢这一行 — 旧写法整文件抛穿 load()，
                    // factorAt 退 1.0 = 该股终身未复权。
                    LOG.warn("Adj factor line unparseable for {} (dropped): {}", code, torn.getMessage());
                    continue;
                }
                if (o == null) continue;
                String d = o.getString("date");
                Double fac = o.getDouble("factor");
                if (d == null || fac == null) continue;
                pts.add(new FactorPoint(LocalDate.parse(d), fac));
            }
            var immutable = List.copyOf(pts);
            cache.put(code, immutable);
            return immutable;
        } catch (IOException e) {
            LOG.warn("Failed to load adj factor for {}: {}", code, e.getMessage());
            throw new DataReadException("adj_factor(file):" + code,
                "读取复权因子文件失败", e);
        }
    }

    private void write(String code, List<FactorPoint> points) {
        if (bars != null) {
            bars.replaceAdjFactors(code, points.stream()
                .map(p -> new QuoteBars.FactorPoint(p.date(), p.factor())).toList());
            return;
        }
        try {
            Files.createDirectories(dir);
            Path f = filePath(code);
            if (points.isEmpty()) {
                Files.deleteIfExists(f);
                return;
            }
            var sb = new StringBuilder();
            for (var p : points) {
                sb.append("{\"date\":\"").append(p.date())
                  .append("\",\"factor\":").append(p.factor()).append("}\n");
            }
            com.jujin.agent.data.AtomicFile.writeString(f, sb.toString());
        } catch (IOException e) {
            LOG.warn("Failed to save adj factor for {}: {}", code, e.getMessage());
        }
    }

    /** 供测试/诊断。 */
    List<FactorPoint> pointsOf(String code) {
        return load(code);
    }

    List<FactorPoint> pointsOfUncached(String code) {
        var pts = new ArrayList<FactorPoint>();
        try {
            Path f = filePath(code);
            if (Files.exists(f)) {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) continue;
                    JsonObject o = JsonUtils.parseObject(line);
                    if (o == null) continue;
                    String d = o.getString("date");
                    Double fac = o.getDouble("factor");
                    if (d != null && fac != null) pts.add(new FactorPoint(LocalDate.parse(d), fac));
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read adj factor for {}: {}", code, e.getMessage());
        }
        return Collections.unmodifiableList(pts);
    }
}
