package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;

    /** 股票元信息（ST/可交易/流动性）— chunk 快照与遗留查询共用。 */
public record MetaRow(boolean isSt, boolean tradeable, boolean liquid) {}
