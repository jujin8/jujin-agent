package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicDataResolver;
import com.jujin.freeway.flow.FlowContext;

import java.util.List;

/**
 * {@code core:stage_catalyst} 节点的类型安全读取契约。
 */
public final class CatalystInput {

    private final FlowContext ctx;

    public CatalystInput(FlowContext ctx) {
        this.ctx = ctx;
    }

    public String code()   { return ctx.getAs(KEY.CODE); }
    public String name()   { return ctx.getAs(KEY.NAME); }
    public StockIdentity identity() { return ctx.getAs(KEY.STOCK_IDENTITY); }
    public StockInfo stockInfo() { return ctx.getAs(KEY.STOCK_INFO); }

    public DataSession dataSession() { return ctx.getAs(KEY.DATA_SESSION); }
    public TopicDataResolver dataStore() { return ctx.getAs(KEY.DATA_STORE); }

    public String thesis() {
        String t = ctx.getAs(KEY.THESIS);
        return t != null ? t : "(无)";
    }
}
