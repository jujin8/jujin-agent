package com.jujin.agent.market.port;

import com.jujin.agent.market.model.AssetClass;
import com.jujin.agent.market.model.Instrument;
import com.jujin.agent.market.model.InstrumentId;

import java.util.List;
import java.util.Optional;

/** 多资产标的目录。 */
public interface InstrumentCatalogPort {

    Optional<Instrument> find(InstrumentId id);

    List<Instrument> search(String query, AssetClass assetClass, int limit);

    List<Instrument> list(AssetClass assetClass);
}
