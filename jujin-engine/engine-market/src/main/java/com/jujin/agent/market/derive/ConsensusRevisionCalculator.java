package com.jujin.agent.market.derive;

import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.Snapshot;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;

/**
 * 一致预期的“同一财年修正” —— 从采集日快照里选出主财年，并与该财年最早一篇对比。
 *
 * <p>口径：
 * <ul>
 *   <li>主财年 = 最新快照中财年字符串最大的一条（缺失按空串，保持既有行为）；</li>
 *   <li>基准 = 最早一篇**包含该财年**的快照中的同财年记录；</li>
 *   <li>最新与基准是同一天时，不产生“修正”（只有一份快照）。</li>
 * </ul>
 *
 * <p>纯函数：不取数、不格式化；EPS 修正率返回比例（0.01 = +1%），缺失时返回 null。
 */
public final class ConsensusRevisionCalculator {

    /** 主财年与基准；{@code fromDate/from} 在找不到更早快照时可为 null。 */
    public record Revision(ConsensusRecord from, ConsensusRecord to,
                           LocalDate fromDate, LocalDate toDate) {

        /** 是否存在可展示的“从旧到新”修正。 */
        public boolean present() {
            return from != null && fromDate != null && toDate != null
                && !fromDate.equals(toDate);
        }

        /** EPS 修正率（to / from - 1）；任一缺失或基准为 0 时返回 null。 */
        public Double epsChangePct() {
            if (from == null || to == null) return null;
            Double before = from.eps();
            Double after = to.eps();
            if (before == null || before == 0 || after == null) return null;
            return after / before - 1;
        }
    }

    /** {@code latest} 为空表示没有任何快照；{@code primary} 为空表示最新快照没有记录。 */
    public record Analysis(Snapshot latest, ConsensusRecord primary, Revision revision) {}

    private ConsensusRevisionCalculator() {}

    /** @param snapshots 采集日升序（{@link com.jujin.agent.storage.port.ConsensusPort} 的契约） */
    public static Analysis analyze(List<Snapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return new Analysis(null, null, null);
        }
        var latest = snapshots.get(snapshots.size() - 1);
        var records = latest.records();
        if (records == null || records.isEmpty()) {
            return new Analysis(latest, null, null);
        }
        var primary = records.stream()
            .max(Comparator.comparing(r -> r.fiscalYear() == null ? "" : r.fiscalYear()))
            .orElse(records.get(0));

        Snapshot first = null;
        ConsensusRecord baseline = null;
        for (var snapshot : snapshots) {
            if (snapshot.records() == null) continue;
            for (var record : snapshot.records()) {
                if (record.fiscalYear() != null && record.fiscalYear().equals(primary.fiscalYear())) {
                    first = snapshot;
                    baseline = record;
                    break;
                }
            }
            if (first != null) break;
        }
        return new Analysis(latest, primary, new Revision(
            baseline, primary, first == null ? null : first.date(), latest.date()));
    }
}
