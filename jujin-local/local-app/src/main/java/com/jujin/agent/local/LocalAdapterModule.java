package com.jujin.agent.local;

import com.jujin.agent.market.collect.MarketCollectionTasks;
import com.jujin.agent.market.port.MarketCollectionPort;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.db.DataL0Check;
import com.jujin.agent.storage.db.FileJobStore;
import com.jujin.agent.storage.db.FileRunStore;
import com.jujin.agent.storage.maintenance.FactorArchiveMaintenance;
import com.jujin.agent.storage.maintenance.FactorArchiveMaintenancePort;
import com.jujin.agent.storage.maintenance.RetentionSweep;
import com.jujin.agent.storage.maintenance.RetentionSweepPort;
import com.jujin.agent.storage.port.DataQualityPort;
import com.jujin.agent.runtime.job.JobStore;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/** local shell 专属 adapter 绑定；共享 engine-app 不直接认识 SQLite/文件实现。 */
public final class LocalAdapterModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.bind(MarketCollectionPort.class).to(MarketCollectionTasks.class);
        b.bind(RetentionSweepPort.class).to(RetentionSweep.class);
        b.bind(FactorArchiveMaintenancePort.class).to(FactorArchiveMaintenance.class);
        b.bind(RunStore.class).to(FileRunStore.class);
        b.bind(JobStore.class).to(FileJobStore.class);
        b.bind(DataQualityPort.class).to(DataL0Check.class);
    }
}
