package com.jujin.agent.market.port;

import com.jujin.agent.market.model.GlobalQuote;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 最新行情快照的读取端口。
 *
 * <p><b>与 K 线端口的边界</b>：本端口只回答“某一时刻的最新报价”，
 * 不提供历史区间、周期、复权或指数 K 线；历史 OHLCV 仍由
 * {@link com.jujin.agent.storage.port.KlineReadPort} 读取。
 *
 * <p>行情快照和 K 线共享“价格”这个字段，但生命周期不同：quote 需要
 * TTL、来源、实时性和上游 fallback；K 线需要 asOf、区间、复权和覆盖率。
 * 两者放在同一个宽接口里会迫使纯历史计算依赖实时行情能力，因此保持分离。
 *
 * <p>实现可以由本地客户端、云端行情服务或缓存提供；调用方只依赖本端口。
 * provider 专属的 symbol 直取、在线历史量等能力不应塞进这里，应另建专用端口。
 */
public interface LatestQuotePort {

    /** 单只股票的最新报价；上游不可用时按实现约定抛出或返回 null。 */
    GlobalQuote latest(StockIdentity stock) throws IOException, InterruptedException;

    /** 同一市场的一批最新报价，返回 code → quote。 */
    Map<String, GlobalQuote> latestBatch(List<String> codes, Market market)
        throws IOException, InterruptedException;
}
