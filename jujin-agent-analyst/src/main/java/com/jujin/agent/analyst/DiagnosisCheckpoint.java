package com.jujin.agent.analyst;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StoragePaths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 管线产出 key 的规范契约 — 供完整性校验（CompletenessGate）与节点重放（NodeDetailCache）复用。
 *
 * <p>历史：曾实现"断点续跑"（save/load + 24h TTL 清理），已停用（无调用方），
 * 仅保留 key 清单与 {@link #clear(String, Market)}。
 */
final class DiagnosisCheckpoint {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisCheckpoint.class);
    private static final Path DIR = StoragePaths.ROOT.resolve(StoragePaths.RUNTIME_CHECKPOINT);

    private DiagnosisCheckpoint() {}

    /** Keys serialized to checkpoint — strings and numbers only. */
    private static final Set<String> SAVED_KEYS = buildSavedKeys();

    /** Expose for completeness gate — the canonical contract of pipeline outputs. */
    public static Set<String> savedKeys() { return SAVED_KEYS; }

    /** Keys expected before PM (completeness gate runs pre-PM, excludes PM output). */
    private static final Set<String> PRE_PM_KEYS = buildPrePmKeys();

    public static Set<String> prePmKeys() { return PRE_PM_KEYS; }

    private static Set<String> buildPrePmKeys() {
        var keys = new LinkedHashSet<>(SAVED_KEYS);
        // Remove PM output — completeness runs BEFORE finalDecide.
        // 注意：PM_RISK/PM_EXIT_PLAN/PM_STOCKHOLDERS_PLAN 同样是 pm 节点产出
        //（后补的 PM 结构化字段），必须一并移除 — 否则每次诊断都误报 3 个缺失，
        // 完整度永不到 100%。
        keys.remove(KEY.PM_DECISION);
        keys.remove(KEY.PM_CONFIDENCE);
        keys.remove(KEY.PM_REASONING);
        keys.remove(KEY.summary("pm"));
        keys.remove(KEY.sentiment("pm"));
        keys.remove(KEY.PM_POSITION);
        keys.remove(KEY.PM_RISK);
        keys.remove(KEY.PM_EXIT_PLAN);
        keys.remove(KEY.PM_STOCKHOLDERS_PLAN);
        return Set.copyOf(keys);
    }

    private static Set<String> buildSavedKeys() {
        var keys = new LinkedHashSet<String>();
        // Setup
        keys.add(KEY.CODE); keys.add(KEY.MARKET); keys.add(KEY.NAME);
        keys.add(KEY.summary("collect")); keys.add(KEY.sentiment("collect"));
        // 7 analyst outputs
        for (var a : AnalystRegistry.ALL) {
            keys.add(KEY.summary(a.role()));
            keys.add(KEY.sentiment(a.role()));
        }
        // Quality gate
        keys.add(KEY.QUALITY_SUMMARY);
        keys.add(KEY.summary("quality_gate")); keys.add(KEY.sentiment("quality_gate"));
        keys.add(KEY.QUALITY_FAILURE_COUNT);
        // Assumptions
        keys.add(KEY.summary("assumptions")); keys.add(KEY.sentiment("assumptions"));
        // Manager
        keys.add(KEY.summary("manager")); keys.add(KEY.sentiment("manager"));
        keys.add(KEY.THESIS);
        // Debate (3 rounds × 2 sides × argument+conviction+confidence+sentiment+summary)
        for (int r = 0; r < 3; r++) {
            for (var side : new String[]{"bull", "bear"}) {
                keys.add(KEY.debate_argument(side, r));
                keys.add(KEY.debate_conviction(side, r));
                keys.add(KEY.debate_confidence(side, r));
                keys.add(KEY.debate_sentiment(side, r));
                keys.add(KEY.debate_summary(side, r));
            }
        }
        // Investment plan (detail fields embedded in plan text)
        keys.add(KEY.INVESTMENT_PLAN);
        keys.add(KEY.summary("plan")); keys.add(KEY.sentiment("plan"));
        // Catalyst hunter
        keys.add(KEY.summary("catalyst")); keys.add(KEY.sentiment("catalyst"));
        // Neutral debate
        keys.add(KEY.summary("neutral_debate")); keys.add(KEY.sentiment("neutral_debate"));
        // Observer
        keys.add(KEY.summary("observer")); keys.add(KEY.sentiment("observer"));
        // Trader (detail fields embedded in trading plan text)
        keys.add(KEY.TRADER_PLAN);
        keys.add(KEY.summary("trader")); keys.add(KEY.sentiment("trader"));
        // Risk debate (2 rounds × 3 stances × argument+position+confidence+sentiment+summary)
        for (int r = 0; r < 2; r++) {
            for (var stance : new String[]{"aggressive", "conservative", "neutral"}) {
                keys.add(KEY.risk_argument(stance, r));
                keys.add(KEY.risk_position(stance, r));
                keys.add(KEY.risk_confidence(stance, r));
                keys.add(KEY.risk_sentiment(stance, r));
                keys.add(KEY.risk_summary(stance, r));
            }
        }
        // PM
        keys.add(KEY.PM_DECISION);
        keys.add(KEY.PM_CONFIDENCE);
        keys.add(KEY.PM_REASONING);
        keys.add(KEY.summary("pm")); keys.add(KEY.sentiment("pm"));
        keys.add(KEY.PM_POSITION);
        keys.add(KEY.PM_RISK);
        keys.add(KEY.PM_EXIT_PLAN);
        keys.add(KEY.PM_STOCKHOLDERS_PLAN);
        // Risk metrics
        keys.add(KEY.VOLATILITY_METRICS);
        return Set.copyOf(keys);
    }

    static void clear(String code, Market market) {
        try { Files.deleteIfExists(file(code, market)); } catch (IOException ignored) {}
    }

    private static Path file(String code, Market market) {
        return DIR.resolve(code + "_" + market.name() + ".json");
    }
}
