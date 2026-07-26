package com.jujin.agent.analyst.contract;

import com.jujin.agent.analyst.KEY;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfo;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.freeway.flow.FlowContext;

import java.util.List;

/**
 * {@code core:catalyst} 节点的类型安全读取契约。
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
    public LocalDataStore dataStore() { return ctx.getAs(KEY.DATA_STORE); }

    @SuppressWarnings("unchecked")
    public List<DataItem> fundamentals() {
        return ctx.getAs(KEY.CAT_FUNDAMENTALS);
    }

    public String thesis() {
        String t = ctx.getAs(KEY.THESIS);
        return t != null ? t : "(无)";
    }
}
