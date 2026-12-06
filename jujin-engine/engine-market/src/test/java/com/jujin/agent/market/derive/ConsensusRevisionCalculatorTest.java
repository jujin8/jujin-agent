package com.jujin.agent.market.derive;

import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.Snapshot;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConsensusRevisionCalculatorTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 7);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 25);

    @Test
    void emptySnapshotsProduceNoAnalysis() {
        var analysis = ConsensusRevisionCalculator.analyze(List.of());

        assertNull(analysis.latest());
        assertNull(analysis.primary());
        assertNull(analysis.revision());
    }

    @Test
    void singleSnapshotHasNoRevision() {
        var analysis = ConsensusRevisionCalculator.analyze(List.of(
            new Snapshot(D2, List.of(new ConsensusRecord("2028", 33, 74.85, 19.5, null)))));

        assertEquals("2028", analysis.primary().fiscalYear());
        assertFalse(analysis.revision().present());
        assertEquals(0.0, analysis.revision().epsChangePct(), 1e-9);
    }

    @Test
    void comparesEarliestAndLatestSnapshotOfSameFiscalYear() {
        var analysis = ConsensusRevisionCalculator.analyze(List.of(
            new Snapshot(D1, List.of(new ConsensusRecord("2028", 30, 74.0, 20.0, null))),
            new Snapshot(D2, List.of(new ConsensusRecord("2028", 33, 74.85, 19.5, null)))));

        var revision = analysis.revision();
        assertTrue(revision.present());
        assertEquals(D1, revision.fromDate());
        assertEquals(D2, revision.toDate());
        assertEquals(74.0, revision.from().eps(), 1e-9);
        assertEquals(74.85, revision.to().eps(), 1e-9);
        assertEquals(74.85 / 74.0 - 1, revision.epsChangePct(), 1e-9);
    }

    @Test
    void picksLargestFiscalYearFromLatestSnapshot() {
        var analysis = ConsensusRevisionCalculator.analyze(List.of(
            new Snapshot(D1, List.of(
                new ConsensusRecord("2027", 20, 60.0, 25.0, null),
                new ConsensusRecord("2028", 22, 70.0, 21.0, null))),
            new Snapshot(D2, List.of(
                new ConsensusRecord("2027", 21, 61.0, 24.0, null),
                new ConsensusRecord("2028", 23, 72.0, 20.5, null)))));

        assertEquals("2028", analysis.primary().fiscalYear());
        assertEquals(70.0, analysis.revision().from().eps(), 1e-9,
            "基准应取同财年最早快照的记录");
        assertTrue(analysis.revision().present());
    }

    @Test
    void latestFiscalYearOnlyAppearingInLatestSnapshotIsNotARevision() {
        var analysis = ConsensusRevisionCalculator.analyze(List.of(
            new Snapshot(D1, List.of(new ConsensusRecord("2028", 30, 74.0, 20.0, null))),
            new Snapshot(D2, List.of(new ConsensusRecord("2029", 12, 80.0, 18.0, null)))));

        assertEquals("2029", analysis.primary().fiscalYear());
        assertEquals(D2, analysis.revision().fromDate());
        assertFalse(analysis.revision().present());
    }

    @Test
    void missingEpsYieldsNoRevisionRate() {
        var analysis = ConsensusRevisionCalculator.analyze(List.of(
            new Snapshot(D1, List.of(new ConsensusRecord("2028", 30, null, 20.0, null))),
            new Snapshot(D2, List.of(new ConsensusRecord("2028", 33, 74.85, 19.5, null)))));

        assertNull(analysis.revision().epsChangePct());
    }
}
