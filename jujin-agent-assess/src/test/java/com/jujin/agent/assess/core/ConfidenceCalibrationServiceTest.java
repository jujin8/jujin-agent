package com.jujin.agent.assess.core;

import com.jujin.agent.storage.port.DecisionHistoryPort;
import com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfidenceCalibrationServiceTest {

    @Test
    void calibratesDirectionalConfidenceFromHistoricalBuckets() {
        var service = new ConfidenceCalibrationService(history(records(10, 5)));
        var result = service.calibrate("local", "value", "BUY", 80);

        assertTrue(result.applied());
        assertEquals(80, result.raw());
        assertEquals(55, result.calibrated(), "0.8 桶 50% 命中、10 条样本，最多下调 25 点");
        assertEquals(10, result.samples());
    }

    @Test
    void holdIsNeverCalibrated() {
        var service = new ConfidenceCalibrationService(history(records(10, 5)));
        var result = service.calibrate("local", "value", "HOLD", 62);

        assertFalse(result.applied());
        assertEquals(62, result.raw());
        assertEquals(62, result.calibrated());
        assertEquals(0, result.samples());
    }

    @Test
    void insufficientHistoryLeavesConfidenceUntouched() {
        var service = new ConfidenceCalibrationService(history(records(2, 1)));
        var result = service.calibrate("local", "value", "SELL", 70);

        assertFalse(result.applied());
        assertEquals(70, result.calibrated());
        assertEquals(2, result.samples());
    }

    private static DecisionHistoryPort history(List<DecisionRecord> records) {
        return (accountId, style, source, limit) -> records;
    }

    private static List<DecisionRecord> records(int count, int hits) {
        var out = new ArrayList<DecisionRecord>();
        for (int i = 0; i < count; i++) {
            boolean hit = i < hits;
            out.add(new DecisionRecord(
                LocalDate.of(2026, 11, 1), "CN", "600519", "value", "value",
                "BUY", 10, 0.8, 5,
                hit ? 0.02 : -0.02, null, null,
                Instant.parse("2026-11-08T00:00:00Z"), "OK", 7));
        }
        return out;
    }
}
