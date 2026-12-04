package com.jujin.agent.market.index;

import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.StockInfo;

import java.util.List;

/** 股票目录：存在性、身份、搜索与全市场枚举。实现可为本地 JSONL 或云端目录。 */
public interface StockCatalogPort {

    void ensureLoaded();

    StockInfo getCore(StockIdentity stock);

    StockIdentity getIdentity(String code);

    List<StockIdentity> search(String query, int limit);

    int size();

    List<StockIdentity> allCn();

    List<String> allCnCodes();
}
