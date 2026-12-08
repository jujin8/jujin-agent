package com.jujin.agent.cloud.runner;

import com.jujin.agent.cloud.module.CloudModules;
import com.jujin.agent.cloud.config.CloudStartup;
import com.jujin.agent.config.AgentConfigLoader;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * cloud 的后台 Runner 入口。
 *
 * <p>Runner 与 API 共享 PostgreSQL、会话、run/job 状态和同一套 {@code server}
 * 业务装配，但不注册 BFF internal API。它消费 {@code cloud_run_job} 的
 * diagnosis durable queue，并承载用户定时任务循环。Cloud 只承载诊断/内容任务，
 * 当前只注册 diagnosis.full；不注册回测、批量评分、预计算等其他任务。
 */
public final class CloudRunnerApp {

    private CloudRunnerApp() {}

    static ModuleEx[] modules() {
        var composition = CloudModules.base(false);
        composition.modules().add(new com.jujin.agent.cloud.runner.CloudRunnerModule());
        return composition.array();
    }

    public static void main(String[] args) throws Exception {
        CloudStartup.prepare();

        var app = FreewayApp.create(modules())
            .config(AgentConfigLoader.load(CloudRunnerApp.class.getClassLoader(), args))
            .start();

        try {
            app.get(com.jujin.agent.scheduler.ScheduleLoop.class).start();
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(CloudRunnerApp.class)
                .warn("cloud runner 定时任务循环启动失败: {}", e.getMessage());
        }

        org.slf4j.LoggerFactory.getLogger(CloudRunnerApp.class)
            .info("cloud Runner 已启动（无 BFF internal API；共享 PostgreSQL 状态）");
    }
}
