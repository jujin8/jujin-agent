package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.quant.factor.SectorHeatService.SectorEntry;
import com.jujin.agent.quant.factor.SectorHistoryPort;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Local market/sectors JSONL + stock_info.jsonl historical sector source. */
public final class FileSectorHistory implements SectorHistoryPort {

    private static final Logger LOG = LoggerFactory.getLogger(FileSectorHistory.class);
    private final Path marketDir;
    private final Path infoFile;
    private final ConcurrentHashMap<String, List<String>> conceptTagsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<String>> fileLinesCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LocalDate[]> fileDatesCache = new ConcurrentHashMap<>();

    @Inject
    public FileSectorHistory(@Inject("dataDir") Path baseDir) {
        this.marketDir = baseDir.resolve(StoragePaths.MARKET_SECTORS);
        this.infoFile = baseDir.resolve(StoragePaths.MARKET_STOCK_INFO);
    }

    @Override public Map<String, SectorEntry> loadAsOf(LocalDate asOf) {
        Map<String, SectorEntry> best = Map.of();
        LocalDate bestDate = null;
        var dir = marketDir.toFile();
        if (!dir.exists() || !dir.isDirectory()) return best;
        var files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files == null || files.length == 0) return best;
        for (var f : files) {
            try {
                LocalDate[] dates = fileDatesCache.computeIfAbsent(f.getName(), this::indexFileDates);
                if (dates == null) continue;
                int idx = lastDateAtOrBefore(dates, asOf);
                if (idx < 0) continue;
                var lines = fileLinesCache.computeIfAbsent(f.getName(), this::readAllLinesLazy);
                if (lines == null || idx >= lines.size()) continue;
                var line = lines.get(idx).strip();
                if (line.isBlank()) continue;
                var obj = JsonUtils.parseObject(line);
                var dateStr = obj.getString("date");
                if (dateStr == null) continue;
                var date = LocalDate.parse(dateStr);
                if (date.isAfter(asOf)) continue;
                var snapshot = obj.getArray("snapshot");
                if (snapshot == null || snapshot.isEmpty()) continue;
                var parsed = parseSnapshot(snapshot);
                if (bestDate == null || date.isAfter(bestDate)
                        || (date.equals(bestDate) && parsed.size() > best.size())) {
                    best = parsed;
                    bestDate = date;
                }
            } catch (Exception e) {
                LOG.warn("Failed to load sector heat asOf {} from {}: {}", asOf, f.getName(), e.getMessage());
            }
        }
        return best;
    }

    @Override public List<String> conceptTags(String code) {
        var cached = conceptTagsCache.get(code);
        if (cached != null) return cached;
        loadAllConceptTags();
        return conceptTagsCache.getOrDefault(code, List.of());
    }

    private void loadAllConceptTags() {
        if (!conceptTagsCache.isEmpty()) return;
        synchronized (this) {
            if (!conceptTagsCache.isEmpty()) return;
            if (!Files.exists(infoFile)) return;
            try {
                for (String line : Files.readAllLines(infoFile)) {
                    line = line.strip();
                    if (line.isBlank()) continue;
                    var obj = JsonUtils.parseObject(line);
                    var code = obj.getString("code");
                    if (code == null) continue;
                    var arr = obj.getArray("conceptTags");
                    if (arr == null || arr.isEmpty()) {
                        conceptTagsCache.put(code, List.of());
                        continue;
                    }
                    var tags = new ArrayList<String>();
                    for (int i = 0; i < arr.size(); i++) tags.add(arr.getString(i));
                    conceptTagsCache.put(code, List.copyOf(tags));
                }
                LOG.info("Loaded {} stock concept tags into memory", conceptTagsCache.size());
            } catch (Exception e) {
                LOG.warn("Failed to load concept tags: {}", e.getMessage());
            }
        }
    }

    private LocalDate[] indexFileDates(String name) {
        var lines = fileLinesCache.computeIfAbsent(name, this::readAllLinesLazy);
        if (lines == null || lines.isEmpty()) return null;
        var dates = new LocalDate[lines.size()];
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            int di = line.indexOf("\"date\":\"");
            if (di < 0) continue;
            int start = di + 8;
            if (start + 10 > line.length()) continue;
            try { dates[i] = LocalDate.parse(line.substring(start, start + 10)); }
            catch (Exception ignored) {}
        }
        return dates;
    }

    private List<String> readAllLinesLazy(String name) {
        try { return Files.readAllLines(marketDir.resolve(name)); }
        catch (Exception e) {
            LOG.warn("Failed to read sector file {}: {}", name, e.getMessage());
            return null;
        }
    }

    private static int lastDateAtOrBefore(LocalDate[] dates, LocalDate asOf) {
        for (int i = dates.length - 1; i >= 0; i--) {
            if (dates[i] != null && !dates[i].isAfter(asOf)) return i;
        }
        return -1;
    }

    private static Map<String, SectorEntry> parseSnapshot(JsonArray snapshot) {
        int total = snapshot.size();
        var map = new LinkedHashMap<String, SectorEntry>();
        double sampleSum = 0;
        for (int i = 0; i < Math.min(total, 10); i++) {
            var s = snapshot.getObject(i);
            if (s != null) {
                var v = s.getDouble("changePct");
                if (v != null) sampleSum += Math.abs(v);
            }
        }
        boolean isPercent = (sampleSum / Math.min(total, 10)) > 1.0;
        for (int i = 0; i < total; i++) {
            var obj = snapshot.getObject(i);
            if (obj == null) continue;
            var name = obj.getString("name");
            if (name == null || name.isBlank()) continue;
            var change = obj.getDouble("changePct");
            var leader = obj.getString("leader");
            double changePct = change != null ? change : 0;
            if (isPercent) changePct = changePct / 100.0;
            if (Math.abs(changePct) > 0.5) changePct = 0;
            map.put(name, new SectorEntry(name, changePct,
                total > 0 ? (double) (total - i) / total : 0.5,
                leader != null ? leader : ""));
        }
        return map;
    }
}
