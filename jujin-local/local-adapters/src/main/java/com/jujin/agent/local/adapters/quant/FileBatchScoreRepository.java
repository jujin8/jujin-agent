package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.score.BatchScoreRepository;
import com.jujin.agent.quant.contract.StockScoreJson;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** local 批量评分结果：{@code outputs/batch/<date>/scores.jsonl}。 */
public final class FileBatchScoreRepository implements BatchScoreRepository {

    private final Path homeDir;

    @Inject
    public FileBatchScoreRepository(@Inject("homeDir") Path homeDir) {
        this.homeDir = homeDir;
    }

    @Override
    public List<StockScore> read(LocalDate date) throws IOException {
        Path file = scoresFile(date);
        if (file == null || !Files.exists(file)) return List.of();
        var out = new ArrayList<StockScore>();
        for (String line : Files.readAllLines(file)) {
            String s = line.strip();
            if (s.isBlank()) continue;
            StockScore score = StockScoreJson.parse(s);
            if (score != null) out.add(score);
        }
        return List.copyOf(out);
    }

    @Override
    public void write(LocalDate date, List<StockScore> scores) throws IOException {
        if (homeDir == null) return;
        Path dir = batchDir(date);
        Files.createDirectories(dir);
        var sb = new StringBuilder(scores.size() * 120);
        for (var s : scores) sb.append(JsonUtils.toJson(s.toJson())).append('\n');
        AtomicFile.writeString(dir.resolve("scores.jsonl"), sb.toString());
        updateLatest(date, dir);
    }

    @Override
    public int count(LocalDate date) throws IOException {
        Path file = scoresFile(date);
        if (file == null || !Files.exists(file)) return 0;
        try (Stream<String> lines = Files.lines(file)) {
            return (int) Math.min(Integer.MAX_VALUE,
                lines.map(String::strip).filter(line -> !line.isBlank()).count());
        }
    }

    @Override
    public Optional<LocalDate> latestDateOnOrBefore(LocalDate date) throws IOException {
        if (homeDir == null) return Optional.empty();
        Path dir = homeDir.resolve(StoragePaths.OUTPUTS_BATCH);
        if (!Files.isDirectory(dir)) return Optional.empty();
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                .filter(Files::isDirectory)
                .map(p -> p.getFileName().toString())
                .filter(n -> n.matches("\\d{4}-\\d{2}-\\d{2}"))
                .map(LocalDate::parse)
                .filter(d -> date == null || !d.isAfter(date))
                .filter(d -> Files.exists(scoresFile(d)))
                .max(Comparator.naturalOrder());
        }
    }

    private Path batchDir(LocalDate date) {
        return homeDir.resolve("outputs/batch/" + date);
    }

    private Path scoresFile(LocalDate date) {
        return homeDir == null ? null : batchDir(date).resolve("scores.jsonl");
    }

    private void updateLatest(LocalDate date, Path dir) {
        Path link = homeDir.resolve(StoragePaths.OUTPUTS_BATCH).resolve("latest");
        try {
            Files.createDirectories(link.getParent());
            if (Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.delete(link);
            Files.createSymbolicLink(link, dir.getFileName());
        } catch (IOException ignored) {
            // 软链只是兼容旧读取路径；写 scores.jsonl 成功已经足够。
        }
    }
}
