package com.jujin.agent.quant.selection;

import com.jujin.agent.storage.port.SnapshotRow;

import java.time.LocalDate;
import java.util.Map;

/** 每日全市场快照读取面；SelectionAbility 与筛选服务共用。 */
public interface UniverseSource {

    Map<String, SnapshotRow> snapshot(LocalDate date);
}
