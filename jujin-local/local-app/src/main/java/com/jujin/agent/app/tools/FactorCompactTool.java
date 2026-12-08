package com.jujin.agent.app.tools;

import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.local.storage.maintenance.FactorCompactMigration;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * CLI 入口：把 factor.db 副本的旧 JSON 表重编码为紧凑 v2 表。
 *
 * <p>迁移逻辑在 {@code storage.maintenance.FactorCompactMigration}（storage 模块内可直连
 * storage.db；app 只做参数解析与 Factor 名称预置，避免上层直连表级实现）。
 *
 * <p>用法：
 * <pre>
 *   java -cp jujin-agent.jar com.jujin.agent.app.tools.FactorCompactTool \
 *        --db=/tmp/factor-copy.db [--verify] [--batch=5000]
 * </pre>
 */
public final class FactorCompactTool {

    private FactorCompactTool() {}

    public static void main(String[] args) throws Exception {
        Path dbPath = null;
        boolean verify = false;
        boolean purgeJson = false;
        boolean skipCompact = false;
        boolean vacuum = false;
        int batchSize = 5000;
        for (String a : args) {
            if (a.startsWith("--db=")) {
                dbPath = Path.of(a.substring("--db=".length()));
            } else if (a.equals("--verify")) {
                verify = true;
            } else if (a.equals("--purge-json")) {
                purgeJson = true;
                verify = true;   // 删除前必须校验
            } else if (a.equals("--skip-compact")) {
                skipCompact = true;   // 已 compact 的副本只复验/清理
            } else if (a.equals("--vacuum")) {
                vacuum = true;        // 清理后用 VACUUM 真正回收空间
            } else if (a.startsWith("--batch=")) {
                batchSize = Integer.parseInt(a.substring("--batch=".length()));
            } else if (a.equals("--help") || a.equals("-h")) {
                System.out.println("用法: FactorCompactTool --db=<factor.db 副本> "
                    + "[--verify] [--purge-json] [--skip-compact] [--vacuum] [--batch=5000]");
                return;
            } else {
                throw new IllegalArgumentException("未知参数: " + a);
            }
        }
        if (dbPath == null) throw new IllegalArgumentException("缺少 --db=<factor.db 副本>");
        run(dbPath, verify, batchSize, purgeJson, skipCompact, vacuum);
    }

    /** 供脚本/测试调用：Factor enum 名称按声明顺序预置 catalog。 */
    public static void run(Path dbPath, boolean verify, int batchSize) throws Exception {
        run(dbPath, verify, batchSize, false, false, false);
    }

    public static void run(Path dbPath, boolean verify, int batchSize, boolean purgeJson)
            throws Exception {
        run(dbPath, verify, batchSize, purgeJson, false, false);
    }

    public static void run(Path dbPath, boolean verify, int batchSize, boolean purgeJson,
                           boolean skipCompact) throws Exception {
        run(dbPath, verify, batchSize, purgeJson, skipCompact, false);
    }

    public static void run(Path dbPath, boolean verify, int batchSize, boolean purgeJson,
                           boolean skipCompact, boolean vacuum) throws Exception {
        List<String> names = Arrays.stream(Factor.values()).map(Enum::name).toList();
        FactorCompactMigration.run(dbPath, verify, batchSize, names, purgeJson, skipCompact, vacuum);
    }
}
