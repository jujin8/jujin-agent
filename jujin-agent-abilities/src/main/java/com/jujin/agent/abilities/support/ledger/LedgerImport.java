package com.jujin.agent.abilities.support.ledger;

import com.jujin.agent.storage.port.RoleOpinion;

import com.jujin.agent.storage.port.Decision;

import com.jujin.agent.judgment.LedgerBackfill;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.ledger.AttributionStorePort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * **把历史决策从旧记忆文件导入决策账本**（一次性/可重入）。
 *
 * <h2>为什么需要它</h2>
 * 账本（`decision_ledger`）是 2026-11-06 才引入的，此前的诊断只写进了
 * `~/.jujin-agent/diagnosis/memory/*.json`。结果：账本里只有最近几天几条决策，
 * 而记忆里有几个月前的决策 —— **判责样本白白躺在旧文件里**。
 *
 * <h2>只导「决策事实」，**不导旧结论**</h2>
 * 旧记忆里的 `rawReturn/alphaReturn/reflection` 是 ReflectionEngine 用"到下次诊断就算"
 * 的口径算的（实测出现过 `days=1d, raw=0.0%` 就判"方向错"）。那种结论不能进账本。
 *
 * <p>所以这里只搬 `日期/标的/风格/决策/仓位/置信度`，收益留空，
 * 由 {@link LedgerBackfill} 用**真实日线按 horizon 重新算**。
 *
 * <p>幂等：`diagnosis_id` 用 `mem:<ticker>:<style>:<date>`，重复导入不会堆行。
 */
public final class LedgerImport {

    private static final Logger LOG = LoggerFactory.getLogger(LedgerImport.class);

    private final AttributionStorePort ledger;

    @Inject
    public LedgerImport(AttributionStorePort ledger) {
        this.ledger = ledger;
    }

    /** @return 导入（或已存在）的条数 */
    public record Summary(int scanned, int imported, int skipped) {}

    /**
     * @param memoryDir 旧记忆目录（默认 `~/.jujin-agent/diagnosis/memory`）
     */
    public Summary importFromMemory(String accountId, Path memoryDir) {
        if (memoryDir == null || !Files.isDirectory(memoryDir)) {
            return new Summary(0, 0, 0);
        }
        List<Path> files;
        try (var s = Files.list(memoryDir)) {
            files = s.filter(p -> p.toString().endsWith(".json"))
                .filter(p -> !p.getFileName().toString().startsWith("."))
                .toList();
        } catch (Exception e) {
            LOG.warn("[ledger-import] 列目录失败: {}", e.getMessage());
            return new Summary(0, 0, 0);
        }

        int scanned = 0, imported = 0, skipped = 0;
        var errors = new ArrayList<String>();
        for (Path f : files) {
            scanned++;
            try {
                var root = JsonUtils.parseObject(Files.readString(f));
                if (root == null) { skipped++; continue; }
                // 兼容两种形状：单条记录 / { v, entries:[...] }
                var arr = root.getArray("entries");
                var rows = new ArrayList<com.jujin.freeway.commons.json.JsonObject>();
                if (arr != null) {
                    for (int i = 0; i < arr.size(); i++) rows.add(arr.getObject(i));
                } else if (root.getString("ticker") != null) {
                    rows.add(root);
                }
                for (var r : rows) {
                    if (r == null) continue;
                    String date = str(r, "date");
                    String ticker = str(r, "ticker");
                    String decision = str(r, "decision");
                    if (date == null || ticker == null || decision == null) { skipped++; continue; }
                    LocalDate asOf;
                    try {
                        asOf = LocalDate.parse(date.length() >= 10 ? date.substring(0, 10) : date);
                    } catch (RuntimeException e) {
                        skipped++;
                        continue;
                    }
                    String style = str(r, "investStyle");
                    String market = str(r, "market");
                    Integer pos = r.getInt("position");
                    Double conf = r.getDouble("confidence");
                    String id = "mem:" + ticker + ":" + (style == null ? "" : style) + ":" + asOf;
                    ledger.recordDecision(accountId, id, new Decision(
                        asOf, market == null ? "CN" : market, ticker,
                        style, null, decision, pos == null ? 0 : pos, conf));
                    importRoleOpinions(accountId, id, r, asOf, market, ticker);
                    imported++;
                }
            } catch (Exception e) {
                skipped++;
                if (errors.size() < 3) errors.add(f.getFileName() + ": " + e.getMessage());
            }
        }
        LOG.info("[ledger-import] 扫描 {} 个文件，导入 {} 条决策，跳过 {}（幂等：已存在的会覆盖同 id）",
            scanned, imported, skipped);
        if (!errors.isEmpty()) LOG.warn("[ledger-import] 部分文件解析失败: {}", errors);
        return new Summary(scanned, imported, skipped);
    }

    /**
     * 顺手把旧记忆里的**角色观点**（`reports[].role/sentiment/summary`）导入角色判责表。
     *
     * <p>这样历史 66 条决策立刻有了"各分析师当时怎么说"，可以开始算角色命中率 ——
     * 否则要等新诊断累积几个月。
     */
    private void importRoleOpinions(String accountId, String diagnosisId,
                                    com.jujin.freeway.commons.json.JsonObject row,
                                    LocalDate asOf, String market, String ticker) {
        try {
            // `reports` 在旧记忆里是 **JSON 字符串**（不是数组）—— 按类型分支，别假设形状
            com.jujin.freeway.commons.json.JsonArray reports = null;
            Object raw = row.get("reports");
            if (raw instanceof String str && !str.isBlank()) {
                reports = JsonUtils.parseArray(str);
            } else if (raw != null) {
                reports = row.getArray("reports");
            }
            if (reports == null) return;
            for (int i = 0; i < reports.size(); i++) {
                var rep = reports.getObject(i);
                if (rep == null) continue;
                String role = str(rep, "role");
                if (role == null) continue;
                // 旧数据用 `role_market` 这种前缀，统计时去掉，展示更干净
                if (role.startsWith("role_")) role = role.substring(5);
                ledger.recordRoleOpinions(accountId, diagnosisId,
                    new RoleOpinion(asOf, market == null ? "CN" : market, ticker,
                        role, normalizeStance(str(rep, "sentiment")), str(rep, "summary")));
            }
        } catch (RuntimeException e) {
            LOG.debug("[ledger-import] 角色观点导入跳过 {}: {}", diagnosisId, e.getMessage());
        }
    }

    /** 情绪词归一成三档（与诊断落库侧同一口径）。 */
    static String normalizeStance(String sentiment) {
        if (sentiment == null) return "NEUTRAL";
        String s = sentiment.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("bull") || s.contains("看多") || s.contains("positive")) return "BULLISH";
        if (s.contains("bear") || s.contains("看空") || s.contains("negative")) return "BEARISH";
        return "NEUTRAL";
    }

    private static String str(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try {
            String v = o.getString(k);
            return v == null || v.isBlank() ? null : v;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
