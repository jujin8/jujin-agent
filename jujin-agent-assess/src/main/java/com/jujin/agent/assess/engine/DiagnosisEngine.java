package com.jujin.agent.assess.engine;

import com.jujin.agent.assess.core.DiagnosisEvent;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.store.DiagnosisMemory;

import com.jujin.agent.assess.store.DiagnosisStore;

import com.jujin.agent.storage.Market;

import java.time.LocalDate;

/**
 * 诊断引擎接口 — 股票 LLM 诊断的统一入口。
 *
 * <p>默认实现 {@link AnalyseGraph} 基于 FlowEngine DAG + 7 位分析师 + 辩论体系。
 *
 * <h2>账户身份（2026-11-06 起为一等参数）</h2>
 * 诊断会**产生账户私有数据**：节点归因（`node_attribution`）与决策账本（`decision_ledger`）。
 * 所以 accountId 必须在入口就定下来，写进 {@code FlowContext} 的 {@link KEY#ACCOUNT_ID}，
 * 由节点内部（{@code NodeAttributionInterceptor} / {@code DiagnosisStore}）读出。
 *
 * <p>晚一点传、或靠"默认账户"兜底，结果都是**数据写进别人的账户** —— 这类事故不会报错，
 * 只会让账本统计悄悄变脏。因此：
 * <ul>
 *   <li>新代码一律用带 accountId 的方法</li>
 *   <li>无 account 的旧签名保留给**回测/历史重放**，显式落到 {@link #REPLAY_ACCOUNT}</li>
 * </ul>
 */
public interface DiagnosisEngine {

    /** 回测/历史重放专用账户 id —— 与真实用户账户**永不相交**。 */
    String REPLAY_ACCOUNT = "_replay";

    // ── 账户维度（推荐）──────────────────────────────────────

    /** 诊断单只股票（带账户、事件监听器与画像覆盖）。 */
    DiagnosisResult diagnose(String accountId, String ticker, Market market,
                             DiagnosisEvent.Listener listener, String styleOverride);

    /** 轻量诊断（带账户、事件监听器与画像覆盖）。 */
    DiagnosisResult diagnoseLight(String accountId, String ticker, Market market,
                                  DiagnosisEvent.Listener listener, String styleOverride);

    // ── 回测/重放（无账户，落 REPLAY_ACCOUNT）───────────────

    /** 诊断单只股票。 */
    default DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(REPLAY_ACCOUNT, ticker, market, null, null);
    }

    /** 诊断单只股票（带事件监听器和画像覆盖）。 */
    default DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener, String styleOverride) {
        return diagnose(REPLAY_ACCOUNT, ticker, market, listener, styleOverride);
    }

    /** 按指定日期诊断（回测用）。 */
    DiagnosisResult diagnoseWithDate(String ticker, Market market, LocalDate backtestDate);

    /** 轻量诊断。 */
    default DiagnosisResult diagnoseLight(String ticker, Market market) {
        return diagnoseLight(REPLAY_ACCOUNT, ticker, market, null, null);
    }

    /** 轻量诊断（带事件监听器和画像覆盖）。 */
    default DiagnosisResult diagnoseLight(String ticker, Market market,
                                          DiagnosisEvent.Listener listener,
                                          String styleOverride) {
        return diagnoseLight(REPLAY_ACCOUNT, ticker, market, listener, styleOverride);
    }

    /** 解决待定记忆条目（带画像覆盖）。 */
    void resolvePending(String accountId, String code, Market market, DiagnosisMemory.PastEntry pending,
                        String investStyle);

    /** 解决全部待定条目。 */
    void resolveAllPending();
}
