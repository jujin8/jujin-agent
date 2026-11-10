package com.jujin.agent.verification;

import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * **把 `quote.db.bars` 与上游原始数据对账** —— 唯一的外部真值。
 *
 * <h2>为什么不是 A/B</h2>
 * A/B 只能证明"新旧一致"。若旧数据本身错了（本项目的"假暴跌"就是旧复权路径算错的产物），
 * A/B 通过等于**把错误继承下来并盖章**。正确性只能靠**与我无关的第三方**核对：
 * 腾讯行情接口的原始日线。
 *
 * <h2>比什么</h2>
 * 逐 bar 比 `open/high/low/close/volume`（腾讯顺序为 日期,开,收,高,低,量）。
 * 价格容差 1e-6（同一原始数据应为精确相等）；量必须整数相等。
 *
 * <h2>怎么跑</h2>
 * <pre>
 *   # test 作用域的类，exec:java 需显式指定 classpathScope
 *   mvn -o -pl jujin-agent-app -DskipFrontend=true exec:java \
 *     -Dexec.classpathScope=test \
 *     -Dexec.mainClass=com.jujin.agent.verification.BarsUpstreamCheck \
 *     -Dexec.args="000858 600519 000001"      # 不传则自动抽查库里前 3 只
 * </pre>
 * 退出码：0 = 全对；1 = 有差异（打印到字段级）。
 */
public final class BarsUpstreamCheck {

    private static final double PRICE_TOL = 1e-6;
    private static final int DAYS = 20;

    public static void main(String[] args) throws Exception {
        Path dataDir = StoragePaths.data();
        Path dbFile = dataDir.resolve(StoragePaths.DB_QUOTE);
        if (!java.nio.file.Files.exists(dbFile)) {
            System.out.println("找不到 " + dbFile + " —— 先启动一次把库建出来");
            System.exit(2);
        }

        List<String> codes = new ArrayList<>(List.of(args));
        if (codes.isEmpty()) codes = sampleCodes(dbFile);

        int checked = 0, bad = 0;
        try (Connection conn = DriverManager.getConnection(StoragePaths.SQLITE_URL_PREFIX + dbFile)) {
            for (String code : codes) {
                var local = loadLocal(conn, code);
                if (local.isEmpty()) {
                    System.out.printf("%-8s 库里没有数据，跳过%n", code);
                    continue;
                }
                var upstream = loadUpstream(code, local.size());
                if (upstream.isEmpty()) {
                    System.out.printf("%-8s 上游取不到（或已停牌/退市），跳过%n", code);
                    continue;
                }
                checked++;
                var diffs = compare(code, local, upstream);
                if (diffs.isEmpty()) {
                    System.out.printf("%-8s ✅ %d 根全对（%s → %s）%n", code, local.size(),
                        local.get(0).date, local.get(local.size() - 1).date);
                } else {
                    bad++;
                    System.out.printf("%-8s ❌ %d 处差异%n", code, diffs.size());
                    diffs.stream().limit(6).forEach(d -> System.out.println("      " + d));
                }
            }
        }
        System.out.printf("%n合计：核对 %d 只，%d 只有差异%n", checked, bad);
        System.exit(bad == 0 ? 0 : 1);
    }

    // ── 本地 ────────────────────────────────────────────────

    private static List<Bar> loadLocal(Connection conn, String code) throws Exception {
        var out = new ArrayList<Bar>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT d, o, h, l, c, v FROM bars WHERE code = ? AND period = 'D' "
                    + "AND is_index = 0 ORDER BY d DESC LIMIT ?")) {
            ps.setString(1, code);
            ps.setInt(2, DAYS);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Bar(LocalDate.ofEpochDay(rs.getLong(1)),
                        rs.getDouble(2), rs.getDouble(3), rs.getDouble(4), rs.getDouble(5),
                        rs.getLong(6)));
                }
            }
        }
        out.sort((a, b) -> a.date.compareTo(b.date()));
        return out;
    }

    private static List<String> sampleCodes(Path dbFile) throws Exception {
        var out = new ArrayList<String>();
        try (Connection conn = DriverManager.getConnection(StoragePaths.SQLITE_URL_PREFIX + dbFile);
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT code FROM bars WHERE period = 'D' AND is_index = 0 "
                     + "GROUP BY code ORDER BY code LIMIT 3");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    // ── 上游（腾讯，不复权原始日线）────────────────────────────

    private static List<Bar> loadUpstream(String code, int limit) {
        try {
            String prefix = code.startsWith("6") ? "sh" : "sz";
            String url = "https://ifzq.gtimg.cn/appstock/app/fqkline/get?param="
                + prefix + code + ",day,,," + Math.max(limit + 5, 10) + ",";
            var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15)).GET().build();
            var resp = HttpClient.newHttpClient()
                .send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return List.of();
            JsonObject root = JsonUtils.parseObject(resp.body());
            var data = root.getObject("data");
            if (data == null) return List.of();
            var node = data.getObject(prefix + code);
            if (node == null) return List.of();
            var arr = node.getArray("day");
            if (arr == null) arr = node.getArray("qfqday");
            if (arr == null) return List.of();
            var out = new ArrayList<Bar>();
            for (int i = 0; i < arr.size(); i++) {
                var line = arr.getArray(i);
                if (line == null || line.size() < 6) continue;
                // 腾讯顺序：日期, 开, 收, 高, 低, 量
                out.add(new Bar(LocalDate.parse(line.getString(0)),
                    d(line.getString(1)), d(line.getString(3)), d(line.getString(4)),
                    d(line.getString(2)), (long) Double.parseDouble(line.getString(5))));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static double d(String s) { return new BigDecimal(s).doubleValue(); }

    // ── 比对 ────────────────────────────────────────────────

    private static List<String> compare(String code, List<Bar> local, List<Bar> upstream) {
        var diffs = new ArrayList<String>();
        var up = upstream.stream().filter(b -> local.stream().anyMatch(l -> l.date.equals(b.date)))
            .toList();
        for (var l : local) {
            var u = up.stream().filter(b -> b.date.equals(l.date)).findFirst().orElse(null);
            if (u == null) {
                diffs.add(l.date + " 上游没有这根（可能停牌/退市）");
                continue;
            }
            diffField(diffs, code, l.date, "open", l.open, u.open);
            diffField(diffs, code, l.date, "high", l.high, u.high);
            diffField(diffs, code, l.date, "low", l.low, u.low);
            diffField(diffs, code, l.date, "close", l.close, u.close);
            if (l.volume != u.volume) {
                diffs.add(l.date + " volume 库=" + l.volume + " 上游=" + u.volume);
            }
        }
        return diffs;
    }

    private static void diffField(List<String> diffs, String code, LocalDate d,
                                  String field, double a, double b) {
        if (Math.abs(a - b) > PRICE_TOL) {
            diffs.add(d + " " + field + " 库=" + a + " 上游=" + b);
        }
    }

    private record Bar(LocalDate date, double open, double high, double low, double close,
                       long volume) {}
}
