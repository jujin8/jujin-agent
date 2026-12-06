package com.jujin.agent.storage.port;

import java.util.List;
import java.util.Optional;

/** 个股完整分类（行业 + 概念），供板块派生等通用逻辑使用。 */
public interface StockProfilePort {

    record Profile(String code, String name, String industry, List<String> concepts) {}

    Optional<Profile> profile(String code);
}
