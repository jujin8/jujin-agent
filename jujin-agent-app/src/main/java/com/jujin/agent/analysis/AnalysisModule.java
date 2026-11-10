package com.jujin.agent.analysis;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 诊股/量化/能力层装配 —— <b>只负责顺序，内容在各 {@code *Wiring} 里</b>。
 *
 * <p>这个类此前是 406 行、116 处 bind+contribute 的单文件：绑定意图、
 * 启动副作用、跨块共享状态（并行 DAG 线程池）混在一起，改一处要通读全篇，
 * 也很难看出"某块到底依赖谁"。现在按"变更原因"切成六块：
 *
 * <ul>
 *   <li>{@link QuantWiring} —— 量化/诊股核心服务 + 策略插件清单</li>
 *   <li>{@link LedgerWiring} —— 决策账本与归因（写端口/读端口/统计查询）</li>
 *   <li>{@link FlowWiring} —— DAG 驱动、拦截器链、并行线程池</li>
 *   <li>{@link CapabilityWiring} —— 能力池与工具面（bind + contribute 成对）</li>
 *   <li>{@link AgentWiring} —— 对话执行体 TurnExecution</li>
 *   <li>{@link AnalystWiring} —— 七位分析师/辩论/图/三档 LLM/健康检查</li>
 *   <li>{@link RuntimeWiring} —— 启动钩子：图预热、契约模式、调度、关闭回收</li>
 * </ul>
 *
 * <p><b>顺序有意义</b>：contribute 的注册顺序决定 Extension 的默认顺序
 * （分析师列表、能力池、策略插件都靠它）。所以这里按原文件的先后调用，
 * 不要为了"看起来整齐"重排。
 */
public final class AnalysisModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        new QuantWiring().bind(b);
        new LedgerWiring().bind(b);
        var flow = new FlowWiring();
        flow.bind(b);
        new CapabilityWiring().bind(b);
        new AgentWiring().bind(b);
        new AnalystWiring().bind(b);
        new RuntimeWiring(flow).bind(b);
    }
}
