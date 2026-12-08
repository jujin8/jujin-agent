package com.jujin.agent.cloud.module;

import com.jujin.agent.cloud.module.AgentCloudModule;
import com.jujin.agent.cloud.module.CloudMarketModule;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.agent.http.WebSupportModule;
import com.jujin.freeway.cloud.CloudModule;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.ModuleEx;

import java.util.ArrayList;
import java.util.List;

/**
 * cloud-core 提供的共享组合根：Postgres/对象存储/业务装配，不注册 API 或 runner。
 * API 与 runner 入口各自追加自己的模块，避免入口互相依赖。
 */
public final class CloudModules {

    public record Composition(List<ModuleEx> modules, WebSupportModule webSupport) {
        public ModuleEx[] array() { return modules.toArray(ModuleEx[]::new); }
    }

    private CloudModules() {}

    public static Composition base(boolean withBffApi) {
        var modules = new ArrayList<ModuleEx>();
        modules.add(new AgentCloudModule(withBffApi));
        modules.add(new DbModule());
        modules.add(new CloudMarketModule());
        modules.add(new SessionModule());
        modules.add(new AnalysisModule());
        var webSupport = new WebSupportModule();
        modules.add(webSupport);
        modules.add(new FlowModule());
        // Nginx → BFF → Agent 固定拓扑：只使用 freeway-cloud 的通用能力，
        // 不做注册/发现；BFF 侧由 BFF_AGENT_URL 固定 Agent 地址。
        modules.add(new CloudModule());
        modules.add(new HttpModule());
        return new Composition(modules, webSupport);
    }
}
