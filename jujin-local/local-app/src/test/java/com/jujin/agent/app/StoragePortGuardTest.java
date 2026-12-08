package com.jujin.agent.app;

import com.jujin.agent.abilities.automation.AutomationAbility;
import com.jujin.agent.quant.portfolio.PortfolioPort;
import com.jujin.agent.quant.portfolio.PortfolioService;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.local.storage.account.WatchlistStore;
import com.jujin.agent.scheduler.ScheduleService;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.session.SessionStorePort;
import com.jujin.agent.storage.memory.AgentMemoryPort;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 存储端口守卫：本地实现必须实现端口，业务消费者才可能在不认识本地实现的情况下换适配器。
 *
 * <p>反向验证过：把任一 `implements XxxPort` 删掉，这里立刻红；比“文档里说已端口化”可靠。
 */
class StoragePortGuardTest {

    @Test
    void localImplementationsSatisfyPorts() {
        assertTrue(WatchlistPort.class.isAssignableFrom(WatchlistStore.class),
            "WatchlistStore 必须实现 WatchlistPort");
        assertTrue(PortfolioPort.class.isAssignableFrom(PortfolioService.class),
            "PortfolioService 必须实现 PortfolioPort");
        assertTrue(SessionStorePort.class.isAssignableFrom(SessionStore.class),
            "SessionStore 必须实现 SessionStorePort");
        assertTrue(AgentMemoryPort.class.isAssignableFrom(AgentMemoryStore.class),
            "AgentMemoryStore 必须实现 AgentMemoryPort");
        assertTrue(AutomationAbility.Schedules.class.isAssignableFrom(ScheduleService.class),
            "ScheduleService 必须实现定时任务端口（AutomationAbility.Schedules）");
    }
}
