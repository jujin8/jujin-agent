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
 *   <li>**实时路径必须显式传 accountId**（2026-11-11 删除了默认落 REPLAY 的旧重载：
 *       它们曾被 HTTP 实时诊断误用，导致节点归因写进 {@code _replay}）</li>
 *   <li>只有回测/历史重放没有账户，显式落 {@link #REPLAY_ACCOUNT}</li>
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

    /** 按指定日期诊断（回测用；回放本来就没有账户，落 {@link #REPLAY_ACCOUNT}）。 */
    DiagnosisResult diagnoseWithDate(String ticker, Market market, LocalDate backtestDate);

    // ⚠️ 2026-11-11 删除了四个"不带 accountId"的便捷重载（`diagnose(ticker, market, …)` /
    // `diagnoseLight(ticker, market, …)`）。它们默认落 REPLAY_ACCOUNT，而 **HTTP/UI 的实时诊断
    // 恰好调的是它们** —— 端到端实跑时抓到：一次正常的 600519 诊断，5 条 node_attribution
    // 写进了 `accounts/_replay/`，用户自己的账户里一条没有。归因是"哪一步慢、烧了多少 token"
    // 的唯一来源，写错账户等于没有。
    //
    // 删掉而不是"标记 @Deprecated"：留着就会有人再调（编译期看不出来，运行期悄无声息）。
    // 现在所有实时路径必须显式传 accountId，编译器是最好的守卫。

    /** 解决待定记忆条目（带画像覆盖）。 */
    void resolvePending(String accountId, String code, Market market, DiagnosisMemory.PastEntry pending,
                        String investStyle);

    /** 解决全部待定条目。 */
    void resolveAllPending();
}
