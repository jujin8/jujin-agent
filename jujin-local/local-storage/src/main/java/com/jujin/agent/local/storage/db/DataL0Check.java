package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.L0Rule;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * **L0 数据不变量校验** —— 结构层守门，不需要外部真值。
 *
 * <h2>它能证明什么、不能证明什么</h2>
 * <ul>
 *   <li>能证明：数据没被写坏（OHLC 关系、单位、日期、主键）</li>
 *   <li><b>不能</b>证明：数值等于上游 —— 那是 L2（{@code BarsUpstreamCheck}）的事</li>
 * </ul>
 *
 * <h2>为什么做成 Java 而不是 SQL 脚本</h2>
 * 定时任务与手工检查必须是**同一份判据**。脚本 + 代码两份实现，改一处忘另一处，
 * 就会变成"脚本说没事、程序里还在按旧规则走"——本项目在别处吃过这种漂移的亏。
 *
 * <h2>判据来源（每条都对应一次真实事故或一次真实缺陷）</h2>
 * <ul>
 *   <li>OHLC 关系 / 非正价 / h&lt;l / 未来日期 / 周末行 —— 写入污染</li>
 *   <li>**量单位**：科创板曾混入「股」（与主板的「手」差 100 倍），跨板块因子会整体错</li>
 *   <li>复权因子：非正、同日重复、以及**累计因子倒退**（累计应单调不减）</li>
 *   <li>板块涨跌幅越界（&gt;20% 说明字段错位）</li>
 * </ul>
 *
 * <p><b>刻意不做</b>："单日涨跌 &gt;21% 即异常" —— `bars` 存真实价，除权日必然跳空
 * （000792 恢复上市首日 +306% 是合法的）。那条判据只对复权价成立。
 */
public final class DataL0Check implements com.jujin.agent.storage.port.DataQualityPort {

    private static final Logger LOG = LoggerFactory.getLogger(DataL0Check.class);

    /** 一条规则：共享规则标识 + SQL（返回违规行数）+ 所属库。 */
    private record Rule(L0Rule rule, String db, String sql) {}

    private static final List<Rule> RULES = List.of(
        // 指数不参与个股 OHLC 关系校验：指数点位是浮点合成值，
        // 真实数据里存在 h 比 o/c 小千分之一级别的舍入差（如 000016），
        // 把它判成"写坏"只会制造噪声；个股仍必须严格满足。
        new Rule(L0Rule.OHLC_RELATION, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE is_index = 0 AND (l > MIN(o,c) OR h < MAX(o,c))"),
        new Rule(L0Rule.NON_POSITIVE_PRICE, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE o<=0 OR h<=0 OR l<=0 OR c<=0 OR v<0"),
        new Rule(L0Rule.HIGH_BELOW_LOW, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE h < l"),
        new Rule(L0Rule.FUTURE_DATE, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE d > CAST(strftime('%s','now') AS INTEGER)/86400"),
        new Rule(L0Rule.WEEKEND_ROW, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE strftime('%w', date(d*86400,'unixepoch')) IN ('0','6')"),
        // 量以「手」计、成交额以「万元」计：amt_万元×10000 / (v_手×均价) ≈ 100。
        // 落在 10~1000 之外说明单位或成交额有问题（旧版只按元计算，迁移到万元后会全表误报）。
        // 只校验个股：指数没有可靠成交额，V102 起 amt=0 是正常状态，
        // 不能把 3 万行指数当成“有量无额”的坏数据。
        new Rule(L0Rule.VOLUME_UNIT, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE is_index = 0 AND v>0 AND amt>0 AND (h+l)>0 "
                + "AND ((amt*10000)/(v*((h+l)/2)) < 10 OR (amt*10000)/(v*((h+l)/2)) > 1000)"),
        new Rule(L0Rule.VOLUME_WITHOUT_AMOUNT, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE is_index = 0 AND v>0 AND amt<=0"),
        new Rule(L0Rule.INDEX_AMOUNT_UNAVAILABLE, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE is_index = 1 AND amt<>0"),
        new Rule(L0Rule.ADJ_NON_POSITIVE, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM adj_factor WHERE factor<=0"),
        new Rule(L0Rule.ADJ_DUPLICATE, StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM (SELECT code,d FROM adj_factor GROUP BY code,d HAVING COUNT(*)>1)"),
        new Rule(L0Rule.ADJ_REGRESSION, StoragePaths.DB_QUOTE,
            "WITH x AS (SELECT code,d,factor,LAG(factor) OVER (PARTITION BY code ORDER BY d) pf "
                + "FROM adj_factor) SELECT COUNT(*) FROM x WHERE pf IS NOT NULL AND factor < pf*0.999"),
        new Rule(L0Rule.SECTOR_CHANGE_RANGE, StoragePaths.DB_REFERENCE,
            "SELECT COUNT(*) FROM sector_snapshot WHERE ABS(change_pct) > 20")
    );

    private final PublicDatabases dbs;
    private final QuoteBars quoteBars;

    @Inject
    public DataL0Check(PublicDatabases dbs) {
        this.dbs = dbs;
        this.quoteBars = new QuoteBars(dbs);
    }

    /** 校验结果：总行数 + 每条规则违规数（0 = 通过）+ 查询失败（不能伪装通过）。 */
    public record Report(long totalBars, Map<String, Long> violations,
                         Map<String, String> errors) {
        public Report(long totalBars, Map<String, Long> violations) {
            this(totalBars, violations, Map.of());
        }

        public boolean ok() {
            return errors.isEmpty()
                && violations.values().stream().allMatch(v -> v == 0);
        }

        public long total() {
            return violations.values().stream().mapToLong(Long::longValue).sum();
        }

        /** 单行人读摘要（日志/工具共用）。 */
        public String summary() {
            if (!errors.isEmpty()) {
                var failed = new ArrayList<String>();
                errors.forEach((k, v) -> failed.add(k + ": " + v));
                return "L0 ❌ " + failed.size() + " 条规则执行失败（bars " + totalBars
                    + " 行）：" + String.join("；", failed);
            }
            if (ok()) return "L0 ✅ 全部通过（bars " + totalBars + " 行）";
            var bad = new ArrayList<String>();
            violations.forEach((k, v) -> {
                if (v > 0) bad.add(k + "=" + v);
            });
            return "L0 ❌ " + bad.size() + " 项违规（bars " + totalBars + " 行）："
                + String.join("，", bad);
        }
    }

    private static boolean missingTable(Throwable e) {
        String message = e.getMessage();
        return message != null && message.toLowerCase(java.util.Locale.ROOT)
            .contains("no such table");
    }

    /** 全量跑一遍（各库分别查询；仅"表不存在"按 0 处理，其余查询失败必须可见）。 */
    public Report check() {
        Map<String, Long> out = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        long totalBars = 0;
        try {
            totalBars = count(StoragePaths.DB_QUOTE, "SELECT COUNT(*) FROM bars");
        } catch (RuntimeException e) {
            if (!missingTable(e)) {
                errors.put("bars.total", String.valueOf(e.getMessage()));
            }
        }
        for (Rule r : RULES) {
            long n;
            try {
                n = count(r.db(), r.sql());
            } catch (RuntimeException e) {
                // 表还没建（全新库/该库未启用）→ 不算违规；其他失败不能伪装成 0。
                if (missingTable(e)) {
                    n = 0;
                } else {
                    n = 0;
                    errors.put(r.rule().displayName(), String.valueOf(e.getMessage()));
                }
            }
            out.put(r.rule().displayName(), n);
        }
        out.put(L0Rule.MISSING_LATEST_STOCK_BARS.displayName(),
            missingStockBarsOnLatestDay(totalBars, errors));
        return new Report(totalBars, out, errors);
    }

    /**
     * 结构性缺口：最新交易日只有指数/非日线，没有个股日线（0 = 通过，1 = 缺口）。
     *
     * <p>上游偶尔只补了指数或周月线，个股日线整日缺失；此时行情页"最新数据"看起来有值，
     * 回测/选股却整日落空。库为空或查询失败按 0（不算违规，表未建不是缺陷）。
     */
    private long missingStockBarsOnLatestDay(long totalBars, Map<String, String> errors) {
        if (totalBars <= 0) return 0;
        LocalDate latest;
        try {
            latest = dbs.db(StoragePaths.DB_QUOTE)
                .query("SELECT MAX(d) AS latest FROM bars")
                .one(com.jujin.freeway.db.Row.class)
                .map(r -> r.asLong("latest"))
                .map(LocalDate::ofEpochDay)
                .orElse(null);
        } catch (RuntimeException e) {
            if (!missingTable(e)) {
                errors.put(L0Rule.MISSING_LATEST_STOCK_BARS.displayName(),
                    String.valueOf(e.getMessage()));
            }
            return 0;
        }
        if (latest == null) return 0;
        try {
            return quoteBars.countForDay(latest, KlinePeriod.DAILY.code(), false) > 0 ? 0 : 1;
        } catch (RuntimeException e) {
            if (!missingTable(e)) {
                errors.put(L0Rule.MISSING_LATEST_STOCK_BARS.displayName(),
                    String.valueOf(e.getMessage()));
            }
            return 0;
        }
    }

    /** 端口形态：把嵌套 Report 适配成契约面值类型（供 abilities 等上层消费）。 */
    @Override
    public com.jujin.agent.storage.model.DataQualityReport quality() {
        var r = check();
        if (!r.errors().isEmpty()) {
            throw new com.jujin.agent.storage.DataReadException("l0",
                "L0 校验查询失败：" + r.summary(), null);
        }
        return new com.jujin.agent.storage.model.DataQualityReport(r.totalBars(), r.violations());
    }

    private long count(String dbName, String sql) {
        Database db = dbs.db(dbName);
        return db.query(sql).one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asLong(r.columns().iterator().next()))
            .orElse(0L);
    }

    /** 手工执行入口（与定时任务同一份判据）。 */
    public static void main(String[] args) {
        var dataDir = StoragePaths.data();
        var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String name) { return null; }
            @Override public String resolve(String name, String def) { return def; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
            @Override public String expand(String input) { return input; }
        };
        try (var dbs = new PublicDatabases(symbols, dataDir)) {
            var report = new DataL0Check(dbs).check();
            System.out.println("数据目录: " + dataDir);
            report.violations().forEach((k, v) ->
                System.out.printf("  %-24s %s%n", k, v == 0 ? "✅ 0" : "❌ " + v));
            System.out.println();
            System.out.println(report.summary());
            System.exit(report.ok() ? 0 : 1);
        }
    }
}
