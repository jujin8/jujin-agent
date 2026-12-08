package com.jujin.agent.local.market.index;

import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 地区字段的回归 —— 旧版本把东财接口的 f15（现价）写进了 `area`。
 *
 * <p>表现是 `/api/search` 里 600519 的 `area` 等于 `"1457.72"`，而 `StockInfo` 会把
 * 这个值当"地区"带进分析师上下文。接口本身没有地区字段（只有代码/名称/现价），
 * 正确值是空串；真实地区来自另一条数据链，是中文省/直辖市名。
 */
class StockInfoIndexAreaTest {

    @TempDir
    Path homeDir;

    /** 只读本地索引，任何网络调用都算失败。 */
    private static HttpGateway offlineGateway() {
        return new HttpGateway() {
            @Override public HttpResponse<String> send(HttpRequest request) {
                throw new AssertionError("本测试不应发起网络请求");
            }
            @Override public HttpResponse<String> send(HttpRequest request, RequestOptions options) {
                throw new AssertionError("本测试不应发起网络请求");
            }
        };
    }

    private void writeStocksIndex(String lines) throws IOException {
        Files.createDirectories(homeDir.resolve("market"));
        Files.writeString(homeDir.resolve("market/stocks.jsonl"), lines);
    }

    /** 旧缓存里的数字 area 在加载时被清成空串。 */
    @Test
    void numericAreaFromLegacyCacheIsBlanked() throws IOException {
        writeStocksIndex("""
            {"code":"600519","name":"贵州茅台","market":"CN","exchange":"SSE","board":"MAIN","area":"1457.72"}
            """);
        var index = new StockInfoIndex(homeDir, offlineGateway());
        index.ensureLoaded();

        var info = index.getCore(StockIdentity.of("600519", Market.CN));
        assertNotNull(info);
        assertEquals("", info.area(), "价格不是地区");
    }

    /** 真实的地区（中文省名）不受影响。 */
    @Test
    void realAreaIsPreserved() throws IOException {
        writeStocksIndex("""
            {"code":"000001","name":"平安银行","market":"CN","exchange":"SZSE","board":"MAIN","area":"广东"}
            """);
        var index = new StockInfoIndex(homeDir, offlineGateway());
        index.ensureLoaded();

        var info = index.getCore(StockIdentity.of("000001", Market.CN));
        assertNotNull(info);
        assertEquals("广东", info.area());
    }
}
