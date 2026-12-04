package com.jujin.agent.runtime.maintenance;

/**
 * 公共数据维护动作端口（ingest 清理等）。
 *
 * <p>local 是无操作；cloud 绑定到 CloudDataRetention，由 ScheduledTasks.cleanup 调用。
 */
public interface PublicDataMaintenancePort {

    /** 每个 dataset 保留 active + 最近 N 个 ingest；返回清理的 ingest 数。 */
    int cleanup(int keepVersions);

    PublicDataMaintenancePort NOOP = keepVersions -> 0;
}
