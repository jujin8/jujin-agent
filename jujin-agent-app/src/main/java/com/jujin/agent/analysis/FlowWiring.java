package com.jujin.agent.analysis;

import com.jujin.agent.assess.node.DiagnosisInterceptor;
import com.jujin.agent.assess.flow.TaskGraphDriver;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowInterceptor;
import com.jujin.freeway.ioc.Binder;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 诊股 DAG 的执行驱动 —— 线程池、driver 覆盖、拦截器链。
 *
 * <p>线程池在这里创建，但**关闭发生在启动钩子里**（{@link RuntimeWiring} 的
 * {@code agent.scheduler.stop}），所以把实例暴露出去，而不是各自持有。
 */
final class FlowWiring {

    /** 并行 DAG 线程池（bind 期创建，容器关闭时由 RuntimeWiring 关闭）。 */
    private ExecutorService flowExecutor;

    ExecutorService executor() {
        return flowExecutor;
    }

    void bind(Binder b) {
        // 覆盖默认 FlowDriver：虚线程 executor 供 PARALLEL 分支并发
        //（贡献同名 "default" 时 FlowModule warn 后替换）。v3 词汇表封闭，
        // @name 解析归 driver — TaskGraphDriver 的 handler 表由 PipelineAssembly
        // 在首诊前装配，引擎加载后不可变；SSE 拦截器按 v3 要求在 bind 期贡献成链。
        var vtExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.flowExecutor = vtExecutor;
        // 取消信号必须**同一个实例**同时给 run 服务与 driver：前者置位，后者在每个节点边界观察
        var cancellations = new com.jujin.agent.runtime.run.RunCancellations();
        b.bind(com.jujin.agent.runtime.run.RunCancellations.class).to(c -> cancellations);
        var graphDriver = new TaskGraphDriver(vtExecutor, cancellations);
        b.bind(TaskGraphDriver.class).to(c -> graphDriver);
        b.contribute(FlowDriver.class).add("default", graphDriver);
        b.contribute(FlowInterceptor.class).add("diagnosis", new DiagnosisInterceptor());
        // 归因拦截器用 Class 形式贡献 —— 由容器注入 AttributionStore；
        // 且它与 SSE 监听器无关（DiagnosisInterceptor 在 listener==null 时早退，
        // 批量/回测/定时这些最需要成本数据的路径恰恰没有 listener）
        b.contribute(FlowInterceptor.class)
            .addDeferred(com.jujin.agent.assess.flow.NodeAttributionInterceptor.class);
    }
}
