package com.jujin.agent.web;

import com.jujin.agent.web.openapi.ApiContracts;
import com.jujin.agent.web.openapi.OpenApiDocument;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 契约覆盖率棘轮：schema 可以逐步补，但不能悄悄退回去。
 *
 * <p>P2-2 的教训：OpenAPI 曾经只有 path/operationId，看起来存在、实际不能生成客户端。
 * 这里把"已建模路由数"钉住；新增路由没建模不会红（有 x-unmodeled 显式标记），
 * 但已建模的路由被删/改路径会红。
 */
class ApiContractCoverageTest {

    private static final Pattern REF = Pattern.compile("#/components/schemas/([A-Za-z0-9_]+)");

    private static List<Route> routes() {
        try (var c = Freeway.create(new HttpModule())) {
            return c.extension(Route.class).all();
        }
    }

    @Test
    void modeledContractsPointAtRealRoutes() {
        Set<String> routeKeys = routes().stream()
            .map(r -> r.method().toUpperCase() + " " + r.path())
            .collect(Collectors.toSet());
        for (var op : ApiContracts.modeled()) {
            assertTrue(routeKeys.contains(op.method() + " " + op.path()),
                "契约指向不存在的路由（陈条，删掉或改路径）: " + op.method() + " " + op.path());
        }
    }

    @Test
    void modeledCoverageDoesNotRegress() {
        int modeled = ApiContracts.modeled().size();
        // 随每批 DTO 化抬高：2026-11-19 分析读模型/量化筛选/PM 履历收口后为 132
        assertTrue(modeled >= 132, "已建模路由数量下降（当前 " + modeled + "）—— schema 只能补、不能退");
    }

    @Test
    void componentsCarryErrorBodyAndEveryRefResolves() {
        String doc = OpenApiDocument.render(routes());
        assertTrue(doc.contains("\"components\""), "OpenAPI 必须有 components");
        assertTrue(doc.contains("\"ErrorBody\""), "统一错误体必须登记为 schema");
        assertTrue(doc.contains("\"x-contract-coverage\""), "必须报告建模覆盖率");

        var missing = new java.util.LinkedHashSet<String>();
        Matcher m = REF.matcher(doc);
        while (m.find()) {
            String name = m.group(1);
            if (!doc.contains("\"" + name + "\": {")) missing.add(name);
        }
        assertTrue(missing.isEmpty(), "悬空 schema 引用: " + missing);
    }

    @Test
    void unmodeledRoutesAreExplicitlyMarked() {
        String doc = OpenApiDocument.render(routes());
        assertTrue(doc.contains("\"x-unmodeled\""),
            "尚未建模的路由应带 x-unmodeled 原因，不能假装完整");
    }
}
