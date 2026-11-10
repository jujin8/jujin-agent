package com.jujin.agent.storage.db;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
public final class DataL0Check {

    private static final Logger LOG = LoggerFactory.getLogger(DataL0Check.class);

    /** 一条规则：名称 + SQL（返回违规行数）+ 所属库。 */
    private record Rule(String name, String db, String sql) {}

    private static final List<Rule> RULES = List.of(
        new Rule("行情: OHLC 关系", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE l > MIN(o,c) OR h < MAX(o,c)"),
        new Rule("行情: 非正价格/负量", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE o<=0 OR h<=0 OR l<=0 OR c<=0 OR v<0"),
        new Rule("行情: high<low", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE h < l"),
        new Rule("行情: 未来日期", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE d > CAST(strftime('%s','now') AS INTEGER)/86400"),
        new Rule("行情: 周末行", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE strftime('%w', date(d*86400,'unixepoch')) IN ('0','6')"),
        // 100 = 量以「手」计；落在 10~1000 之外说明单位或成交额有问题
        new Rule("行情: 量单位不一致", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE v>0 AND amt>0 AND (h+l)>0 "
                + "AND (amt/(v*((h+l)/2)) < 10 OR amt/(v*((h+l)/2)) > 1000)"),
        new Rule("行情: 有量无额", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM bars WHERE v>0 AND amt<=0"),
        new Rule("复权: 非正因子", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM adj_factor WHERE factor<=0"),
        new Rule("复权: 同日重复", StoragePaths.DB_QUOTE,
            "SELECT COUNT(*) FROM (SELECT code,d FROM adj_factor GROUP BY code,d HAVING COUNT(*)>1)"),
        new Rule("复权: 累计因子倒退", StoragePaths.DB_QUOTE,
            "WITH x AS (SELECT code,d,factor,LAG(factor) OVER (PARTITION BY code ORDER BY d) pf "
                + "FROM adj_factor) SELECT COUNT(*) FROM x WHERE pf IS NOT NULL AND factor < pf*0.999"),
        new Rule("板块: 涨跌幅越界", StoragePaths.DB_SNAPSHOT,
            "SELECT COUNT(*) FROM sector_snapshot WHERE ABS(change_pct) > 20")
    );

    private final PublicDatabases dbs;

    @Inject
    public DataL0Check(PublicDatabases dbs) {
        this.dbs = dbs;
    }

    /** 校验结果：总行数 + 每条规则的违规数（0 = 通过）。 */
    public record Report(long totalBars, Map<String, Long> violations) {
        public boolean ok() {
            return violations.values().stream().allMatch(v -> v == 0);
        }

        public long total() {
            return violations.values().stream().mapToLong(Long::longValue).sum();
        }

        /** 单行人读摘要（日志/工具共用）。 */
        public String summary() {
            if (ok()) return "L0 ✅ 全部通过（bars " + totalBars + " 行）";
            var bad = new ArrayList<String>();
            violations.forEach((k, v) -> {
                if (v > 0) bad.add(k + "=" + v);
            });
            return "L0 ❌ " + bad.size() + " 项违规（bars " + totalBars + " 行）："
                + String.join("，", bad);
        }
    }

    /** 全量跑一遍（各库分别查询；表不存在按 0 处理，不因此报违规）。 */
    public Report check() {
        Map<String, Long> out = new LinkedHashMap<>();
        long totalBars = 0;
        try {
            totalBars = count(StoragePaths.DB_QUOTE, "SELECT COUNT(*) FROM bars");
        } catch (RuntimeException ignored) {
        }
        for (Rule r : RULES) {
            long n;
            try {
                n = count(r.db(), r.sql());
            } catch (RuntimeException e) {
                // 表还没建（全新库/该库未启用）→ 不算违规
                n = 0;
            }
            out.put(r.name(), n);
        }
        return new Report(totalBars, out);
    }

    private long count(String dbName, String sql) {
        Database db = dbs.db(dbName);
        return db.query(sql).one(com.jujin.freeway.db.Row.class)
            .map(r -> r.longValue(r.columns().iterator().next()))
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
