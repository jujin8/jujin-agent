package com.jujin.agent.cloud.module;

import com.jujin.agent.cloud.module.AgentCloudModule;
import com.jujin.agent.cloud.module.CloudMarketModule;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.session.SessionModule;
import com.jujin.agent.http.WebSupportModule;
import com.jujin.freeway.cloud.CloudModule;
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

    /**
     * cloud 的启动入口：**显式组合 + 关闭 classpath 自动发现**。
     *
     * <p>{@code freeway-db} 通过 {@code META-INF/services} 声明了 {@code DbModule}，
     * 自动发现会把它带进 cloud 组合 —— 那是本地 SQLite 基座，会按数据根建
     * {@code reference.db}，把 sqlite-jdbc 变成 cloud 的运行期依赖。cloud 的持久化
     * 全部走 {@code CloudDatabase}，没有任何服务注入框架 {@code Database}，
     * 所以这里关掉自动发现，模块表只由 {@link #base(boolean)} 和各入口追加的模块决定。
     * 入口与测试都走这个方法，避免"主程序干净、测试又自动发现回来"。
     */
    public static com.jujin.freeway.boot.FreewayApp app(ModuleEx... modules) {
        return com.jujin.freeway.boot.FreewayApp.create(modules).autoDiscovery(false);
    }

    public static Composition base(boolean withBffApi) {
        var modules = new ArrayList<ModuleEx>();
        modules.add(new AgentCloudModule(withBffApi));
        // 不加载框架 DbModule：它绑定的框架 Database 指向本地 SQLite（reference.db），
        // cloud 的全部持久化都走 CloudDatabase 自建的 Postgres 连接池
        // （`c.get(CloudDatabase.class).db()`），没有任何服务注入框架 Database。
        // 保留它会让 CloudApp/CloudRunnerApp 启动时在数据根下建 SQLite，并把
        // sqlite-jdbc 变成 cloud 的运行期依赖 —— 两条都不成立。
        modules.add(new CloudMarketModule());
        modules.add(new SessionModule());
        modules.add(new AnalysisModule());
        var webSupport = new WebSupportModule();
        modules.add(webSupport);
        modules.add(new FlowModule());
        // Nginx → BFF → Agent 固定拓扑：只使用 freeway-cloud 的通用能力，
        // 不做注册/发现；BFF 侧由 BFF_AGENT_URL 固定 Agent 地址。
        modules.add(new CloudModule()); // 内含 ObserveModule：真实 Metrics + Prometheus /metrics + tracing
        modules.add(new HttpModule());
        return new Composition(modules, webSupport);
    }
}
