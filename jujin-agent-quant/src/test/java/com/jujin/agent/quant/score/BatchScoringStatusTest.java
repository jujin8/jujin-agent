package com.jujin.agent.quant.score;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BatchScoringStatusTest {

    @Test
    void loadLatestRestoresTotalScoredFromDisk(@TempDir Path home) throws Exception {
        var date = java.time.LocalDate.of(2026, 11, 13);
        var dir = home.resolve("outputs/batch").resolve(date.toString());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("scores.jsonl"), """
            {"code":"600519","name":"贵州茅台","industry":"","techScore":80,"fundamentalScore":70}
            {"code":"000858","name":"五粮液","industry":"","techScore":79,"fundamentalScore":69}
            """);
        var link = home.resolve("outputs/batch/latest");
        Files.createSymbolicLink(link, dir.getFileName());

        var service = new BatchScoringService(home, null, null, List.of());
        var status = service.getLastStatus();

        assertEquals(date, status.date());
        assertEquals("completed", status.status());
        assertEquals(2, status.totalScored(), "重启后不能把 totalScored 硬编码成 0");
        assertEquals(2, status.topCount());
    }

    @Test
    void danglingLatestLinkReportsIdleNotCompletedZero(@TempDir Path home) throws Exception {
        var link = home.resolve("outputs/batch/latest");
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, Path.of("2026-11-13"));

        var status = new BatchScoringService(home, null, null, List.of()).getLastStatus();

        assertEquals("idle", status.status());
        assertEquals(0, status.totalScored());
    }
}
