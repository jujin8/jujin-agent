package com.jujin.agent.storage.contract;

import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * factor 按年归档的清单（{@code factor-archive/manifest.json}）。
 *
 * <p>清单是"哪些年份在哪个只读分区、各有多少行"的唯一来源。读取侧**不猜**：
 * 清单缺失/损坏、分区文件丢失、年份或口径不符都会显式报错，而不是静默当成空。
 *
 * <p>写入是原子的（同目录临时文件 + move），避免掉电留下半个 JSON。
 */
public record FactorArchiveManifest(int version, String caliber, int keepYears,
                                    List<Integer> activeYears, List<Partition> partitions,
                                    String builtAt) {

    public static final int VERSION = 2;

    /**
     * 单个年份分区。{@code file} 是相对 {@code factor-archive/} 的文件名。
     *
     * <p>{@code sizeBytes}/{@code mtimeMs} 用于**轻量**判断分区是否被替换：
     * 加载清单时只比大小（稳定，跨复制不变），mtime 不同只告警不失败（复制/恢复会改 mtime）。
     * 完整行数/日期/抽样校验在 FactorArchiveTool --verify 或重建清单时做，不在每次读时全表扫。
     */
    public record Partition(int year, String file, long rows, long techRows,
                            String minDate, String maxDate, int formatVersion, String builtAt,
                            long sizeBytes, long mtimeMs) {

        /** 兼容旧构造（测试/工具只关心行数与日期时用；size/mtime 置 0 = 不参与比对）。 */
        public Partition(int year, String file, long rows, long techRows, String minDate,
                         String maxDate, int formatVersion, String builtAt) {
            this(year, file, rows, techRows, minDate, maxDate, formatVersion, builtAt, 0L, 0L);
        }
    }

    public FactorArchiveManifest {
        activeYears = activeYears == null ? List.of() : List.copyOf(activeYears);
        partitions = partitions == null ? List.of() : List.copyOf(partitions);
    }

    public static FactorArchiveManifest empty(int keepYears, List<Integer> activeYears) {
        return new FactorArchiveManifest(VERSION, FactorCaliber.CURRENT, keepYears,
            activeYears, List.of(), Instant.now().toString());
    }

    /** 某年的分区（没有返回 null）。 */
    public Partition partition(int year) {
        for (var p : partitions) {
            if (p.year() == year) return p;
        }
        return null;
    }

    /** 归档里的最大日期（用于活动库为空时回退）。 */
    public LocalDate maxDate() {
        LocalDate max = null;
        for (var p : partitions) {
            if (p.maxDate() == null || p.maxDate().isBlank()) continue;
            var d = LocalDate.parse(p.maxDate());
            if (max == null || d.isAfter(max)) max = d;
        }
        return max;
    }

    // ═══════════════════════════════════════════════════════════
    // JSON
    // ═══════════════════════════════════════════════════════════

    /**
     * 读清单。
     *
     * @throws IllegalStateException 文件损坏 / 版本不认识 / 口径不是当前口径
     */
    public static FactorArchiveManifest read(Path file) {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取归档清单失败: " + file + "（" + e.getMessage() + "）", e);
        }
        JsonObject root;
        try {
            root = JsonUtils.parseObject(text);
        } catch (RuntimeException e) {
            throw new IllegalStateException("归档清单不是合法 JSON: " + file, e);
        }
        if (root == null) throw new IllegalStateException("归档清单为空或不是 JSON 对象: " + file);

        Integer version = root.getInt("version");
        if (version == null || version != VERSION) {
            throw new IllegalStateException("不支持的归档清单版本 " + version + "（当前 " + VERSION
                + "）: " + file);
        }
        String caliber = root.getString("caliber");
        if (!FactorCaliber.isCurrent(caliber)) {
            throw new IllegalStateException("归档口径与当前因子口径不一致（manifest=" + caliber
                + "，当前=" + FactorCaliber.CURRENT + "）: " + file
                + "。请用 FactorArchiveTool 重新生成归档。");
        }
        Integer keepYears = root.getInt("keepYears");
        if (keepYears == null || keepYears < 1) {
            throw new IllegalStateException("归档清单 keepYears 非法: " + keepYears + "（" + file + "）");
        }

        var activeYears = new ArrayList<Integer>();
        JsonArray ay = root.getArray("activeYears");
        if (ay != null) {
            for (int i = 0; i < ay.size(); i++) {
                Object v = ay.get(i);
                if (v instanceof Number n) activeYears.add(n.intValue());
            }
        }

        var partitions = new ArrayList<Partition>();
        JsonArray pa = root.getArray("partitions");
        if (pa != null) {
            for (int i = 0; i < pa.size(); i++) {
                JsonObject o = pa.getObject(i);
                if (o == null) throw new IllegalStateException("归档清单 partitions[" + i + "] 不是对象: " + file);
                Integer year = o.getInt("year");
                String partFile = o.getString("file");
                Integer rows = o.getInt("rows");
                Integer techRows = o.getInt("techRows");
                Integer fmt = o.getInt("formatVersion");
                Long sizeBytes = o.get("sizeBytes") instanceof Number n ? n.longValue() : null;
                Long mtimeMs = o.get("mtimeMs") instanceof Number n ? n.longValue() : null;
                if (year == null || partFile == null || rows == null || techRows == null
                        || fmt == null || sizeBytes == null || mtimeMs == null) {
                    throw new IllegalStateException("归档清单 partitions[" + i + "] 缺字段"
                        + "（或仍是旧版清单，请用 FactorArchiveTool 重建）: " + file);
                }
                partitions.add(new Partition(year, partFile, rows, techRows,
                    o.getString("minDate"), o.getString("maxDate"), fmt, o.getString("builtAt"),
                    sizeBytes, mtimeMs));
            }
        }
        return new FactorArchiveManifest(version, caliber, keepYears, activeYears,
            partitions, root.getString("builtAt"));
    }

    /** 原子写：同目录临时文件 + move（覆盖旧文件）。 */
    public void writeAtomic(Path file) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, toJson(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("写入归档清单失败: " + file + "（" + e.getMessage() + "）", e);
        }
    }

    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", version);
        root.put("caliber", caliber);
        root.put("keepYears", keepYears);
        root.put("activeYears", activeYears);
        root.put("builtAt", builtAt);
        var list = new ArrayList<Map<String, Object>>(partitions.size());
        for (var p : partitions) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("year", p.year());
            m.put("file", p.file());
            m.put("rows", p.rows());
            m.put("techRows", p.techRows());
            m.put("minDate", p.minDate());
            m.put("maxDate", p.maxDate());
            m.put("formatVersion", p.formatVersion());
            m.put("builtAt", p.builtAt());
            m.put("sizeBytes", p.sizeBytes());
            m.put("mtimeMs", p.mtimeMs());
            list.add(m);
        }
        root.put("partitions", list);
        return JsonUtils.toPrettyJson(root);
    }
}
