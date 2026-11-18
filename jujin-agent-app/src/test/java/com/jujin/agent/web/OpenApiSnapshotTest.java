package com.jujin.agent.web;

import com.jujin.agent.web.openapi.OpenApiDocument;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 从**真实路由表 + ApiContracts** 生成 OpenAPI 文档，并与仓库里的快照比对。
 *
 * <h2>为什么是"生成 + 比对"而不是手写文档</h2>
 * 154 条路由 —— 手写文档必然与代码漂移，而且漂移时没有任何东西会红。
 * 现在 path/method/operationId 来自路由表，schema 来自 {@code ApiContracts}；
 * 改路由或 schema 不更新快照，构建就失败。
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

    @Test
    void openApiSnapshotMatchesRouteTable() throws IOException {
        String expected = OpenApiDocument.render(routes());

        if (Boolean.getBoolean("jujin.openapi.update")) {
            Files.writeString(snapshotPath(), expected, StandardCharsets.UTF_8);
            return;   // 只在显式更新时写盘，平时绝不改文件
        }

        assertTrue(Files.exists(snapshotPath()),
            "缺少 docs/openapi.json —— 用 -Djujin.openapi.update=true 生成一次");
        String actual = Files.readString(snapshotPath(), StandardCharsets.UTF_8);
        assertEquals(expected, actual,
            "路由表/schema 与 docs/openapi.json 不一致 —— 按测试类注释里的命令重新生成，再 review diff");
    }

    /** 快照必须覆盖每一条路由（防止渲染逻辑把某些路由吃掉）。 */
    @Test
    void snapshotCoversEveryRoute() {
        var rendered = OpenApiDocument.render(routes());
        for (var r : routes()) {
            assertTrue(rendered.contains("\"" + r.path() + "\""), "路径缺失: " + r.path());
        }
        // 每个 operation 都有一份 responses（生成器保证，这里防止回退成只有 operationId）
        int operations = rendered.split("\"responses\"", -1).length - 1;
        assertEquals(routes().size(), operations, "每个路由都必须有 responses");
    }
}
