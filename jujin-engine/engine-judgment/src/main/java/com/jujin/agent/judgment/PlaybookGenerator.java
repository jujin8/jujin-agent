package com.jujin.agent.judgment;

import com.jujin.agent.ledger.model.LedgerModels;

import com.jujin.agent.ledger.port.AttributionStorePort;
import com.jujin.agent.storage.port.PlaybookLifecyclePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.jujin.agent.storage.model.PlaybookEntry;

/**
 * **从角色判责里长出心法候选**（candidate），带证据与统计闸。
 *
 * <h2>为什么不能"让模型反思后自己改心法"</h2>
 * LLM 的自我批评很容易生成"听起来深刻但无根据"的结论（"我过于依赖短期动量" —— 它怎么知道？）。
 * 所以这里的流程是**数据先说话**：
 * <ol>
 *   <li>从 {@code role_verdict} 找出"命中率显著偏低"的切片（角色 × 情境 × 立场）</li>
 *   <li>生成候选心法，**必须**带样本数、命中数、案例 id</li>
 *   <li>{@link #verify} 做**时间外样本**检验（前 70% 建规则，后 30% 验），
 *       只有后段也成立才允许 activated</li>
 * </ol>
 *
 * <h2>这道闸到底在防什么</h2>
 * 在 9 个样本上"命中 1 次"很容易是噪声。若规则只在早期成立、近期失效，
 * 那它不是心法，是过拟合的历史片段。**时间外检验是最低成本的诚实**。
 */
public final class PlaybookGenerator {

    private static final Logger LOG = LoggerFactory.getLogger(PlaybookGenerator.class);

    /** 样本下限：低于这个数一律不生成候选（宁缺毋滥）。 */
    static final int MIN_SAMPLES = 8;
    /** 命中率上限：低于它才算"系统性偏错"。 */
    static final double MAX_HIT_RATE = 0.35;
    /** 时间外检验所需的后段样本下限。 */
    static final int MIN_HOLDOUT = 3;
    /** 后段命中率也要低于这个值（略放宽，避免样本太小误杀）。 */
    static final double MAX_HOLDOUT_HIT_RATE = 0.45;

    private final AttributionStorePort ledger;
    private final PlaybookLifecyclePort playbook;

    @Inject
    public PlaybookGenerator(AttributionStorePort ledger, PlaybookLifecyclePort playbook) {
        this.ledger = ledger;
        this.playbook = playbook;
    }

    /** 生成结果：新增了哪些候选、跳过了多少（已存在/rejected）。 */
    public record Generated(int scanned, int created, int skipped) {}

    /**
     * 扫描三个切面（位置/趋势/波动），为显著偏错的切片生成候选心法。
     */
    public Generated generate(String accountId) {
        int scanned = 0, created = 0, skipped = 0;
        for (String slice : List.of("pos", "trend", "vol")) {
            for (var s : ledger.roleStats(accountId, slice)) {
                if (!"directional".equals(s.kind())) continue;      // 中性带不生成（口径不同）
                if (s.samples() < MIN_SAMPLES) continue;
                if (s.hitRate() > MAX_HIT_RATE) continue;
                scanned++;
                String bucket = sliceKeyOf(s.role());
                String sliceKey = slice + "=" + bucket;
                String role = baseRole(s.role());
                String id = idOf(slice, s.role(), s.stance());
                var entry = new PlaybookEntry(
                    id, role, sliceKey, s.stance(),
                    finding(s, sliceKey), rule(s, sliceKey), s.samples(), s.hits(), s.avgRet(),
                    caseIds(accountId, role, s.stance(), slice, bucket),
                    "candidate", 1, null, null, null, null, null, null);
                if (playbook.createCandidate(accountId, entry)) {
                    created++;
                } else {
                    skipped++;      // 已存在（含 rejected）：不重复提同一假设
                }
            }
        }
        LOG.info("[playbook] 扫描 {} 个偏错切片，新增候选 {} 条，跳过 {} 条",
            scanned, created, skipped);
        return new Generated(scanned, created, skipped);
    }

    /**
     * **时间外检验**：按日期把该切片的案例切成前 70% / 后 30%，
     * 要求后段命中率同样偏低（说明不是只在历史上成立）。
     */
    public record Verified(boolean pass, String note, Integer holdoutSamples, Double holdoutHitRate) {}

    public Verified verify(String accountId, PlaybookEntry e) {
        String role = e.role();
        String stance = e.stance();
        String slice = null, bucket = null;
        String sk = e.sliceKey();
        if (sk != null) {
            int eq = sk.indexOf('=');
            if (eq > 0 && eq < sk.length() - 1) {
                slice = sk.substring(0, eq).strip();
                bucket = sk.substring(eq + 1).strip();
            }
        }
        var rows = slice == null ? ledger.roleSamples(accountId, role, stance)
            : ledger.roleSamples(accountId, role, stance, slice, bucket);
        if (rows.size() < MIN_SAMPLES) {
            return new Verified(false, "样本不足：" + rows.size() + " < " + MIN_SAMPLES, null, null);
        }
        int split = (int) Math.floor(rows.size() * 0.7);
        var holdout = rows.subList(Math.max(0, split), rows.size());
        if (holdout.size() < MIN_HOLDOUT) {
            return new Verified(false, "后段样本不足：" + holdout.size() + " < " + MIN_HOLDOUT, null, null);
        }
        long hits = holdout.stream().filter(LedgerModels.RoleSample::hit).count();
        double rate = (double) hits / holdout.size();
        boolean pass = rate <= MAX_HOLDOUT_HIT_RATE;
        return new Verified(pass, String.format(Locale.ROOT,
            "时间外检验：后段 %d 例命中 %d（%.0f%%），门槛 ≤%.0f%% → %s",
            holdout.size(), hits, rate * 100, MAX_HOLDOUT_HIT_RATE * 100,
            pass ? "通过" : "不通过（只在早期成立，疑似过拟合）"),
            holdout.size(), rate);
    }

    // ── 文案（人读的，必须带数字与条件）──────────────────────

    private static String finding(LedgerModels.RoleStats s, String sliceKey) {
        return String.format(Locale.ROOT,
            "%s 在「%s」情境下持 %s：%d 例命中 %d（%.0f%%），该组平均收益 %.2f%%",
            baseRole(s.role()), sliceKey, s.stance(),
            s.samples(), s.hits(), s.hitRate() * 100, s.avgRet() * 100);
    }

    private static String rule(LedgerModels.RoleStats s, String sliceKey) {
        String role = baseRole(s.role());
        String ctx = sliceKey;
        String stance = s.stance();
        if ("BULLISH".equals(stance)) {
            return "「" + ctx + "」情境下的看多信号降权：要求价格止跌（如收盘站回 5 日线）"
                + "或情绪拐点被价格确认后再采信，不单独作为加仓理由。";
        }
        if ("BEARISH".equals(stance)) {
            return "「" + ctx + "」情境下的看空信号降权：先区分「偏早」与「方向错」，"
                + "要求跌破关键支撑后再确认，不以估值/情绪单独看空。";
        }
        return "「" + ctx + "」情境下的「" + role + "」判断与结果不符，需重新校准阈值。";
    }

    static String idOf(String slice, String roleAtCtx, String stance) {
        // 必须带 slice 维度：同一角色/立场在 pos=high 与 vol=high 是两个不同的切片。
        return ("pb:" + roleAtCtx + ":" + slice + ":" + stance)
            .replaceAll("[^A-Za-z0-9:_.-]", "_");
    }

    /** `sentiment@down` → `sentiment`。 */
    static String baseRole(String roleAtCtx) {
        int at = roleAtCtx == null ? -1 : roleAtCtx.indexOf('@');
        return at > 0 ? roleAtCtx.substring(0, at) : roleAtCtx;
    }

    /** `sentiment@down` → `trend=down`（切片名要能自解释）。 */
    static String sliceKeyOf(String roleAtCtx) {
        int at = roleAtCtx == null ? -1 : roleAtCtx.indexOf('@');
        if (at < 0 || at == roleAtCtx.length() - 1) return "all";
        return roleAtCtx.substring(at + 1);
    }

    /** 证据：该角色该立场下**命中的反例**（判错的那些 diagnosis_id）。 */
    private String caseIds(String accountId, String role, String stance,
                           String slice, String bucket) {
        var ids = new ArrayList<String>();
        var rows = ledger.roleSamples(accountId, role, stance, slice, bucket);
        for (var r : rows) {
            if (!r.hit() && ids.size() < 20) ids.add(r.diagnosisId());
        }
        return String.join(",", ids);
    }
}
