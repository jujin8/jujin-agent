package com.jujin.agent.analyst;

import com.jujin.agent.data.Market;

import java.time.LocalDate;

/**
 * 诊断引擎接口 — 股票 LLM 诊断的统一入口。
 *
 * <p>默认实现 {@link AnalyseGraph} 基于 FlowEngine DAG + 8 位分析师 + 辩论体系。
 *
 * <p>每个方向只暴露两个签名：最简形式（无 listener/画像）和全参形式。中间跳板
 *（如 {@code diagnose(a,b,c)} → {@code diagnose(a,b,c,null)}）保留为实现内部
 * 委托链，不在接口上暴露。
 */
public interface DiagnosisEngine {

    /** 诊断单只股票。 */
    DiagnosisResult diagnose(String ticker, Market market);

    /** 诊断单只股票（带事件监听器和画像覆盖）。 */
    DiagnosisResult diagnose(String ticker, Market market, DiagnosisEvent.Listener listener,
                              String investStyleOverride);

    /** 按指定日期诊断（回测用）。 */
    DiagnosisResult diagnoseWithDate(String ticker, Market market, LocalDate backtestDate);

    /** 轻量诊断。 */
    DiagnosisResult diagnoseLight(String ticker, Market market);

    /** 轻量诊断（带事件监听器和画像覆盖）。 */
    DiagnosisResult diagnoseLight(String ticker, Market market, DiagnosisEvent.Listener listener,
                                   String investStyleOverride);

    /** 解决待定记忆条目（带画像覆盖）。 */
    void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending,
                         String investStyle);

    /** 解决全部待定条目。 */
    void resolveAllPending();
}
