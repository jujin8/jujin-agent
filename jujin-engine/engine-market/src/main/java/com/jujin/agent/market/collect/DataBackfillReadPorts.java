package com.jujin.agent.market.collect;

import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.FundFlowPort;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.NewsPort;

/** DataBackfill 覆盖度判断所需的读端口集合。 */
public record DataBackfillReadPorts(
    NewsPort news,
    FundamentalPort fundamentals,
    FundFlowPort fundFlow,
    AnnouncementPort announcements,
    ConsensusPort consensus
) {}
