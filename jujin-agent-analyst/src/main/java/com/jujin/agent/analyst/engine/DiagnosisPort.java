package com.jujin.agent.analyst.engine;

import com.jujin.agent.analyst.core.DiagnosisEvent;

import com.jujin.agent.analyst.core.DiagnosisResult;

import com.jujin.agent.data.Market;

/**
 * 诊断端口 —— 工具的**唯一依赖**，把"39 节点 DAG"挡在接口后面。
 *
 * <p>为什么需要它：{@code AnalyseGraph} 是具体类，直接依赖它会让工具无法离线测试
 * （起一个真图要容器 + 数据 + LLM）。抽成端口后，工具契约（默认档位、数量上限、
 * 失败语义）可以用一个 lambda 假实现完整验证 —— 与 {@code AgentModel} 同一条理由。
 *
 * <p>两条方法而不是一个带 depth 的方法：**档位是两种能力**，不是同一个调用的参数。
 * 分开后调用方不会"不小心"把 light 传成 full。
 */
public interface DiagnosisPort {

    /** 快扫：21 节点 / 12 次 LLM 调用。 */
    /**
     * 快扫，带进度出口。
     *
     * <p>**listener 是必填而非可选**：进度不是锦上添花 —— 没有它，客户端在几十秒里
     * 只能看到"卡住"。留一个"可以传 null"的签名，等于给了"忘了传"的机会。
     */
    DiagnosisResult light(String accountId, String code, Market market, String styleOverride,
                          DiagnosisEvent.Listener listener);

    /** 深挖：39 节点 / 27 次调用（含辩论）。 */
    /** 深挖，带进度出口（理由同 {@link #light}）。 */
    DiagnosisResult full(String accountId, String code, Market market, String styleOverride,
                         DiagnosisEvent.Listener listener);

    /**
     * 直接包住 {@link DiagnosisEngine} 的默认实现。
     *
     * <p>依赖**接口**而不是 {@code AnalyseGraph} 具体类：能力层只需要"能诊断"，
     * 不需要知道背后是 40 节点图还是替身。容器里绑的也正是 {@code DiagnosisEngine}。
     *
     * <p>**accountId 是第一个参数**：诊断会产生账户私有数据（节点归因、决策账本），
     * 身份必须在入口就定下来。晚一点传（或靠默认值）就会出现"数据写进默认账户"的事故。
     */
    static DiagnosisPort of(DiagnosisEngine graph) {
        return new DiagnosisPort() {
            @Override public DiagnosisResult light(String accountId, String code, Market market, String style,
                                                   DiagnosisEvent.Listener listener) {
                return graph.diagnoseLight(accountId, code, market, listener, style);
            }

            @Override public DiagnosisResult full(String accountId, String code, Market market, String style,
                                                  DiagnosisEvent.Listener listener) {
                return graph.diagnose(accountId, code, market, listener, style);
            }
        };
    }
}
