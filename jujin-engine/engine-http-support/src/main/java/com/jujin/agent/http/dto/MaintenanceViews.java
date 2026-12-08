package com.jujin.agent.http.dto;

/**
 * 维护端点的响应 DTO —— 把"本该由 cron 干的事"手动跑一次并看结果。
 *
 * <p>两个端点各自回答一个问题：
 * <ul>
 *   <li>导入：旧记忆文件里有多少决策被搬进账本（`scanned` → `imported` + `skipped`）；</li>
 *   <li>回填：到期行里有多少填上了真实收益，多少还没到期、多少拿不到行情。</li>
 * </ul>
 * 这两种"跳过"必须分开计数：没到期是**正常**，没数据是**故障**，合成一个 skipped 就看不出问题。
 */
public final class MaintenanceViews {

    private MaintenanceViews() {}

    /** `POST /api/maintenance/ledger-import`。 */
    public record LedgerImport(String account, String dir, int scanned, int imported, int skipped) {}

    /**
     * `POST /api/maintenance/ledger-backfill`。
     *
     * <p>`today` 可覆盖（用于"假设今天是某天"的验证），响应回显实际使用的日期。
     */
    public record LedgerBackfill(String account, String today, int scanned, int filled,
                                 int skippedNotMature, int skippedNoData) {}
}
