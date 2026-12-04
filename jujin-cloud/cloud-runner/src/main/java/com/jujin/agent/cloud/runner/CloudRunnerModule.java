package com.jujin.agent.cloud.runner;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import com.jujin.freeway.ioc.symbol.SymbolSource;

/**
 * Worker role 的装配：按 kind 注册全部 CloudJobHandler，只启动 durable 消费循环，
 * 不注册 BFF 路由。新增 backtest/batch/precompute/backfill 时只需贡献 handler。
 */
public final class CloudRunnerModule implements ModuleEx {

    /** 测试/运维可关闭 cloud-runner；默认开启。旧 run-worker 配置键继续兼容。 */
    private static final SymbolSpec<Boolean> ENABLED = SymbolSpec.of(
        "agent.cloud.runner.enabled", Boolean.class, true, Boolean::parseBoolean);

    @Override
    public void bind(Binder binder) {
        binder.bind(DiagnosisCloudJobHandler.class).to(DiagnosisCloudJobHandler.class);
        binder.contribute(CloudJobHandler.class).addDeferred(DiagnosisCloudJobHandler.class);
        binder.bind(BacktestCloudJobHandler.class).to(BacktestCloudJobHandler.class);
        binder.contribute(CloudJobHandler.class).addDeferred(BacktestCloudJobHandler.class);
        binder.bind(BatchCloudJobHandler.class).to(BatchCloudJobHandler.class);
        binder.contribute(CloudJobHandler.class).addDeferred(BatchCloudJobHandler.class);
        binder.bind(PrecomputeCloudJobHandler.class).to(PrecomputeCloudJobHandler.class);
        binder.contribute(CloudJobHandler.class).addDeferred(PrecomputeCloudJobHandler.class);
        binder.bind(CloudJobRunner.class).to(CloudJobRunner.class);
        binder.contribute(RuntimeHook.class).add("cloud.runner", new RuntimeHook() {
            @Override public void start(Container c) {
                if (c.get(SymbolSource.class).resolve(ENABLED)) {
                    c.get(CloudJobRunner.class).start();
                }
            }

            @Override public void stop(Container c) {
                try { c.get(CloudJobRunner.class).close(); } catch (Exception ignored) {}
            }
        }).after("data.warmup");
    }
}
