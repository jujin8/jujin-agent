package com.jujin.agent.local.storage.maintenance;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.db.PayloadStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;

/**
 * 过期清理的**任务定义** —— 从 `app.scheduler.ScheduledTasks.cleanup` 搬回存储层。
 *
 * <h2>为什么归存储</h2>
 * 清什么、留多久，取决于**这些目录是什么**（检查点一天、批量输出两周、报告 90 天、
 * 库表 250 个自然日），那是存储的口径，不是调度器的。放在 app 里，换个入口清理逻辑就丢了。
 *
 * <p>app 侧只保留"什么时候清"（触发）；本类回答"清哪些、留多久、清了之后库胀不胀"。
 */
public final class RetentionSweep implements com.jujin.agent.storage.maintenance.RetentionSweepPort {

    private static final Logger LOG = LoggerFactory.getLogger(RetentionSweep.class);

    /** 事件/快照表保留期（自然日）—— 与文档约定一致，改这里要同步改 data-structure.md。 */
    public static final int EVENT_RETENTION_DAYS = 250;

    /** 库文件超过这个大小就提示人工 VACUUM（SQLite 删行不缩文件）。 */
    private static final long BLOAT_WARN_MB = 2048;

    private final PayloadStore payloads;
    private final Path home;

    @Inject
    public RetentionSweep(PayloadStore payloads, @Inject("homeDir") Path home) {
        this.payloads = payloads;
        this.home = home;
    }

    /** 一次清理的结果（文件数 / 删除行数 / 膨胀提示）。 */
    public record Summary(int purgedFiles, int purgedRows, List<String> bloated) {}

    /** 跑一轮清理。 */
    public Summary run() {
        int files = 0;
        files += purgeOlderThan(home.resolve(StoragePaths.RUNTIME_CHECKPOINT), Duration.ofDays(1), "checkpoint");
        // 长任务状态：一条任务一个文件。RUNNING 的任务会持续刷新 mtime，不会被误删；
        // 保留 14 天是为了让"上次跑到哪"在排查窗口内仍然可查。
        files += purgeOlderThan(home.resolve(StoragePaths.RUNTIME_JOBS), Duration.ofDays(14), "job-state");
        files += purgeOlderThan(home.resolve(StoragePaths.OUTPUTS_BATCH), Duration.ofDays(14), "batch-output");
        files += purgeOlderThan(home.resolve(StoragePaths.OUTPUTS_BACKTEST), Duration.ofDays(14), "backtest-snapshot");
        files += purgeAccountCaches(Duration.ofDays(14));
        // HTML 诊股报告：每次诊断一个新时间戳文件，无 TTL 会无限累积；
        // 历史结论已存 JSONL，HTML 保留 90 天供回看
        files += purgeOlderThan(home.resolve(StoragePaths.OUTPUTS_REPORTS), Duration.ofDays(90), "report-html-legacy");
        files += purgeAccountReports(Duration.ofDays(90));

        int rows = purgePayloadTables();
        return new Summary(files, rows, bloatedDbs());
    }

    /**
     * 事件/快照库的保留期清理（原来靠 JSONL 滚动归档，现在一条 DELETE）。
     *
     * <p>250 个自然日：新闻/公告/估值/两融/资金流/一致预期的历史边际价值递减，
     * 而它们每天全市场写入，不清理会线性膨胀。
     */
    private int purgePayloadTables() {
        var cutoff = MarketTime.today().minusDays(EVENT_RETENTION_DAYS);
        int rows = 0;
        try {
            for (String table : new String[]{"news", "announcements",
                    "valuation", "margin", "fundflow", "consensus"}) {
                rows += payloads.purgeBefore(table, cutoff);
            }
        } catch (RuntimeException e) {
            LOG.warn("[retention] 库保留期清理失败: {}", e.getMessage());
        }
        if (rows > 0) LOG.info("[retention] 库保留期清理 {} 行（早于 {}）", rows, cutoff);
        return rows;
    }

    /**
     * 库膨胀提示 —— SQLite 的 {@code VACUUM} 可在线执行，但删除行后文件不会自动缩小，
     * 因此只在超阈值时提示人工/定时 VACUUM（H2 时代的 SHUTDOWN COMPACT 已随 H2 一并移除）。
     */
    private List<String> bloatedDbs() {
        // 查**公开数据根**下的公开库（PUBLIC_DBS 是唯一清单；旧实现写死 store/*.db，
        // 五库分家后那两个文件根本不存在，检查永远不触发）
        var out = new java.util.ArrayList<String>();
        for (var dbFile : StoragePaths.PUBLIC_DBS) {
            var f = StoragePaths.data().resolve(dbFile).toFile();
            if (f.exists() && f.length() > BLOAT_WARN_MB * 1024 * 1024) {
                out.add(dbFile + " (" + f.length() / 1048576 + "MB)");
            }
        }
        return List.copyOf(out);
    }

    /** 报告存档已按账户分区；逐账户清理旧 HTML/Markdown。 */
    private int purgeAccountReports(Duration ttl) {
        Path root = home.resolve(StoragePaths.ACCOUNTS_DIR);
        if (!Files.isDirectory(root)) return 0;
        int purged = 0;
        try (Stream<Path> accounts = Files.list(root)) {
            for (Path dir : accounts.filter(Files::isDirectory).toList()) {
                String id = dir.getFileName().toString();
                if (!StoragePaths.isValidAccountId(id)) continue;
                purged += purgeOlderThan(home.resolve(StoragePaths.accountReports(id)), ttl, "report");
            }
        } catch (IOException e) {
            LOG.warn("[retention] 账户报告清理失败: {}", e.getMessage());
        }
        return purged;
    }

    /** 诊断缓存已按账户分区；逐账户清理，旧全局目录只服务迁移。 */
    private int purgeAccountCaches(Duration ttl) {
        Path root = home.resolve(StoragePaths.ACCOUNTS_DIR);
        if (!Files.isDirectory(root)) return 0;
        int purged = 0;
        try (Stream<Path> accounts = Files.list(root)) {
            for (Path dir : accounts.filter(Files::isDirectory).toList()) {
                String id = dir.getFileName().toString();
                if (!StoragePaths.isValidAccountId(id)) continue;
                purged += purgeOlderThan(home.resolve(
                    StoragePaths.accountDiagnosisAnalystCache(id)), ttl, "analyst-cache");
                purged += purgeOlderThan(home.resolve(
                    StoragePaths.accountDiagnosisNodeCache(id)), ttl, "node-cache");
            }
        } catch (IOException e) {
            LOG.warn("[retention] 账户诊断缓存清理失败: {}", e.getMessage());
        }
        return purged;
    }

    /** 删除目录下早于 TTL 的文件（按修改时间），返回删除数。 */
    private static int purgeOlderThan(Path dir, Duration ttl, String tag) {
        if (!Files.isDirectory(dir)) return 0;
        long cutoff = System.currentTimeMillis() - ttl.toMillis();
        int purged = 0;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                try {
                    if (Files.getLastModifiedTime(f).toMillis() < cutoff) {
                        Files.delete(f);
                        purged++;
                    }
                } catch (IOException ignored) { }
            }
        } catch (IOException e) {
            LOG.warn("[retention] 清理 {} 失败: {}", tag, e.getMessage());
        }
        if (purged > 0) LOG.info("[retention] 清理 {} {} 个文件", tag, purged);
        return purged;
    }

    @Override
    public com.jujin.agent.storage.maintenance.RetentionSweepPort.Summary runForPort() {
        var s = run();
        return new com.jujin.agent.storage.maintenance.RetentionSweepPort.Summary(
            s.purgedFiles(), s.purgedRows(), s.bloated());
    }
}
