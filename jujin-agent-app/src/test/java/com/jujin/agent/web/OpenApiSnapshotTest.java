package com.jujin.agent.web;

import com.jujin.freeway.http.route.ResolvableHandler;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 从**真实路由表**生成 OpenAPI 文档，并与仓库里的快照比对。
 *
 * <h2>为什么是"生成 + 比对"而不是手写文档</h2>
 * 144 条路由、前端只调其中 24 条 —— 手写文档必然与代码漂移，而且漂移时没有任何东西会红。
 * 这里让文档**由路由表算出**：改路由不更新快照，构建就失败。快照里带 handler 类名，
 * 于是"路径还在、handler 换了"这种最危险的静默改动也会被看见。
 *
 * <h2>它不是什么</h2>
 * 这不是完整的 OpenAPI：本项目的 handler 没有声明式请求/响应模型（参数靠
 * {@code queryParam/pathVar} 手取），所以只有 paths + method + operationId，
 * **没有 schema**。写上假的 schema 比不写更糟。
 *
 * <h2>怎么更新</h2>
 * <pre>
 *   mvn -o -pl jujin-agent-app test -Dtest=OpenApiSnapshotTest -Djujin.openapi.update=true
 * </pre>
 * 然后 review {@code docs/openapi.json} 的 diff —— 那份 diff 就是这次 API 变更单。
 */
class OpenApiSnapshotTest {

    /** docs/ 在仓库根，而测试的工作目录是模块目录（surefire 的 basedir）。 */
    private static Path snapshotPath() {
        Path base = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
        for (Path p = base; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("docs"))) return p.resolve("docs/openapi.json");
        }
        return base.resolve("../docs/openapi.json").normalize();
    }

    private static List<Route> routes() {
        try (var c = Freeway.create(new HttpModule())) {
            return c.extension(Route.class).all();
        }
    }

    /** 把路由表渲染成确定性 JSON（path 排序、method 排序、字段顺序固定）。 */
    static String render(List<Route> routes) {
        var byPath = new TreeMap<String, TreeMap<String, String>>();
        for (var r : routes) {
            String op = r.handler() instanceof ResolvableHandler rh
                ? rh.handlerType().getSimpleName()
                : r.handler().getClass().getSimpleName();
            byPath.computeIfAbsent(r.path(), k -> new TreeMap<>())
                .put(r.method().toLowerCase(), op);
        }
        var sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"openapi\": \"3.1.0\",\n");
        sb.append("  \"info\": {\n");
        sb.append("    \"title\": \"jujin-agent HTTP API\",\n");
        sb.append("    \"version\": \"0.1.12\",\n");
        sb.append("    \"description\": \"由 jujin-agent-app 的路由表自动生成（OpenApiSnapshotTest）。"
            + "不要手改：改路由后按测试类注释里的命令重新生成，并 review diff。\"\n");
        sb.append("  },\n");
        sb.append("  \"paths\": {\n");
        int pi = 0;
        for (Map.Entry<String, TreeMap<String, String>> e : byPath.entrySet()) {
            sb.append("    \"").append(e.getKey()).append("\": {\n");
            int mi = 0;
            for (Map.Entry<String, String> m : e.getValue().entrySet()) {
                sb.append("      \"").append(m.getKey()).append("\": {")
                  .append("\"operationId\": \"").append(m.getValue()).append("\"")
                  .append(", \"responses\": {\"200\": {\"description\": \"OK\"}}")
                  .append(", \"x-handler\": \"").append(m.getValue()).append("\"}")
                  .append(++mi < e.getValue().size() ? ",\n" : "\n");
            }
            sb.append("    }").append(++pi < byPath.size() ? ",\n" : "\n");
        }
        sb.append("  }\n");
        sb.append("}\n");
        return sb.toString();
    }

    @Test
    void openApiSnapshotMatchesRouteTable() throws IOException {
        String expected = render(routes());

        if (Boolean.getBoolean("jujin.openapi.update")) {
            Files.writeString(snapshotPath(), expected, StandardCharsets.UTF_8);
            return;   // 只在显式更新时写盘，平时绝不改文件
        }

        assertTrue(Files.exists(snapshotPath()),
            "缺少 docs/openapi.json —— 用 -Djujin.openapi.update=true 生成一次");
        String actual = Files.readString(snapshotPath(), StandardCharsets.UTF_8);
        assertEquals(expected, actual,
            "路由表与 docs/openapi.json 不一致 —— 按测试类注释里的命令重新生成，再 review diff");
    }

    /** 快照必须覆盖每一条路由（防止渲染逻辑把某些路由吃掉）。 */
    @Test
    void snapshotCoversEveryRoute() {
        var rendered = render(routes());
        int methods = 0;
        for (var r : routes()) {
            assertTrue(rendered.contains("\"" + r.path() + "\""), "路径缺失: " + r.path());
            methods++;
        }
        assertEquals(routes().size(), methods);
    }
}
