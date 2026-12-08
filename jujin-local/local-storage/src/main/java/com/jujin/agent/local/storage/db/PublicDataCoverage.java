package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;

/**
 * {@link DataCoveragePort} 的实现 —— 四库布局下每个数据集一条**覆盖统计**查询
 * （财报/事件/快照的历史 dataset 现在都落到 reference.db）。
 *
 * <p>SQL 集中在这里，是这次端口化的**主要收益**：此前同样的四条 SELECT 在
 * `abilities.DataCoverage` 与 `app.PreCondition` 各写一遍，表名散落两层，
 * schema 改名时没有任何编译期保护。
 *
 * <p>日期列类型不一致（{@code bars.d} 是 epoch day，其余是 ISO 文本），
 * 转换就在本类里做掉 —— 让调用方只看到 {@link LocalDate}。
 */
public final class PublicDataCoverage implements DataCoveragePort {

    private static final Logger LOG = LoggerFactory.getLogger(PublicDataCoverage.class);

    private final PublicDatabases dbs;

    @Inject
    public PublicDataCoverage(PublicDatabases dbs) {
        this.dbs = dbs;
    }

    @Override
    public Coverage coverage(Dataset dataset) {
        return switch (dataset) {
            // 只数普通行集：指数（is_index=1）与股票是两组行，混在一起会让"覆盖多少只"失真
            case QUOTE -> query(StoragePaths.DB_QUOTE, Dataset.QUOTE,
                "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(d) AS maxd "
                    + "FROM bars WHERE period = 'D' AND is_index = 0", true);
            case FUNDAMENTAL -> query(StoragePaths.DB_REFERENCE, Dataset.FUNDAMENTAL,
                "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(report_date) AS d FROM fin_data", false);
            // v2 与旧 JSON 表并行存在：按 (code, as_of) 去重统计，切换写模式后覆盖度不会突然变 0
            case FACTOR -> query(StoragePaths.DB_FACTOR, Dataset.FACTOR,
                "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(as_of) AS d FROM ("
                    + "SELECT code, as_of FROM precomputed_factors UNION "
                    + "SELECT code, as_of FROM precomputed_factors_v2)", false);
            case EVENT -> query(StoragePaths.DB_REFERENCE, Dataset.EVENT,
                "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(as_of) AS d FROM news", false);
            case SNAPSHOT -> query(StoragePaths.DB_REFERENCE, Dataset.SNAPSHOT,
                "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(as_of) AS d FROM valuation", false);
        };
    }

    private Coverage query(String dbName, Dataset dataset, String sql, boolean epochDay) {
        try {
            Row row = dbs.db(dbName).query(sql).one(Row.class).orElse(null);
            if (row == null) return new Coverage(dataset, 0, 0, null);
            long codes = row.asLong("codes");
            long rows = row.asLong("n");
            LocalDate latest = epochDay ? epochToDate(row.asLong("maxd")) : parseDate(row.asString("d"));
            return new Coverage(dataset, rows, codes, latest);
        } catch (RuntimeException e) {
            // 库还没建好 / 表缺失 → 按"没有数据"处理，让调用方决定要不要刷
            LOG.warn("[coverage] {} 读取失败：{}", dataset, e.getMessage());
            return new Coverage(dataset, 0, 0, null);
        }
    }

    private static LocalDate epochToDate(long epochDay) {
        return epochDay <= 0 ? null : LocalDate.ofEpochDay(epochDay);
    }

    /** 日期列是 ISO 文本；解析不了就当没有 —— **不编日期**。 */
    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.length() > 10 ? raw.substring(0, 10) : raw);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
