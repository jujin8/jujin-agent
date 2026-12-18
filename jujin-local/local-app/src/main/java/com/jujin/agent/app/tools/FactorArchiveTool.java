package com.jujin.agent.app.tools;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.local.storage.maintenance.FactorArchiveMigration;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

/**
 * CLI：把已 compact 的 factor.db **副本**按年拆分归档，保留最近 keep-years 年，写 manifest。
 *
 * <p>逻辑在 {@code storage.maintenance.FactorArchiveMigration}；本类只做参数解析。
 *
 * <pre>
 *   java -cp jujin-agent.jar com.jujin.agent.app.tools.FactorArchiveTool \
 *        --db=/tmp/factor-copy.db [--archive-dir=/tmp/factor-archive] [--keep-years=2] [--verify]
 * </pre>
 *
 * <p>默认 archive-dir = {@code <db 所在目录>/factor-archive}。**不要在真实数据根上运行**：
 * 归档会删除活动库里被归档年份的行。
 */
public final class FactorArchiveTool {

    private FactorArchiveTool() {}

    public static void main(String[] args) throws Exception {
        Path db = null;
        Path archiveDir = null;
        int keepYears = 2;
        boolean verify = false;
        String probe = null;
        for (String a : args) {
            if (a.startsWith("--db=")) {
                db = Path.of(a.substring("--db=".length()));
            } else if (a.startsWith("--archive-dir=")) {
                archiveDir = Path.of(a.substring("--archive-dir=".length()));
            } else if (a.startsWith("--keep-years=")) {
                keepYears = Integer.parseInt(a.substring("--keep-years=".length()));
            } else if (a.equals("--verify")) {
                verify = true;
            } else if (a.startsWith("--probe=")) {
                probe = a.substring("--probe=".length());
            } else if (a.equals("--help") || a.equals("-h")) {
                System.out.println("用法: FactorArchiveTool --db=<factor.db 副本> "
                    + "[--archive-dir=<目录>] [--keep-years=2] [--verify] "
                    + "[--probe=YYYY-MM-DD,YYYY-MM-DD]");
                return;
            } else {
                throw new IllegalArgumentException("未知参数: " + a);
            }
        }
        if (db == null) throw new IllegalArgumentException("缺少 --db=<factor.db 副本>");
        run(db, archiveDir, keepYears, verify, parseDates(probe));
    }

    /** 供脚本/测试调用。{@code archiveDir} 为空时用 {@code <db 父目录>/factor-archive}。 */
    public static FactorArchiveMigration.Report run(Path db, Path archiveDir,
                                                    int keepYears, boolean verify) throws Exception {
        return run(db, archiveDir, keepYears, verify, List.of());
    }

    public static FactorArchiveMigration.Report run(Path db, Path archiveDir, int keepYears,
                                                    boolean verify, List<LocalDate> probes)
            throws Exception {
        Path archive = archiveDir != null ? archiveDir
            : db.toAbsolutePath().getParent().resolve("factor-archive");
        System.out.println("== FactorArchiveTool: db=" + db + " archive=" + archive
            + " keepYears=" + keepYears + " verify=" + verify
            + " currentYear=" + MarketTime.today().getYear());
        var report = FactorArchiveMigration.run(db, archive, keepYears, verify);
        if (!probes.isEmpty()) {
            FactorArchiveMigration.probe(db, archive, keepYears, probes);
        }
        return report;
    }

    private static List<LocalDate> parseDates(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        var out = new java.util.ArrayList<LocalDate>();
        for (String s : raw.split(",")) {
            if (!s.isBlank()) out.add(LocalDate.parse(s.strip()));
        }
        return out;
    }
}
