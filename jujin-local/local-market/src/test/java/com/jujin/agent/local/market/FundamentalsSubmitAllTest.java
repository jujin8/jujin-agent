package com.jujin.agent.local.market;

import com.jujin.agent.local.market.service.FundamentalsRefreshService;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 全量回填的**提交语义**：不丢码、并发受控。
 *
 * <p>两次真实故障：①超出并发上限就丢弃 → 5,561 只只采前 500；
 * ②背压加在"spawn 完即返回"的外层 → 信号量管不到真实请求，500 并发被上游软限流成空。
 */
class FundamentalsSubmitAllTest {

    /** 无论多少只，**一个都不能丢**（旧实现超过上限就 return）。 */
    @Test
    void submitsEveryCodeEvenWhenWorkIsSlow() {
        var svc = service();
        var seen = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var codes = new ArrayList<String>();
        IntStream.range(0, 300).forEach(i -> codes.add(String.format("%06d", i)));

        int submitted = svc.submitAll(codes, code -> {
            seen.add(code);
            try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });

        assertEquals(300, submitted, "提交数必须等于输入数");
        assertEquals(300, seen.size(), "每一只都必须被真正执行，不能因为并发上限被丢弃");
    }

    /** 并发受控：同时在飞的不超过上限（否则被上游软限流）。 */
    @Test
    void concurrencyIsBounded() {
        var svc = service();
        var inFlight = new AtomicInteger();
        var peak = new AtomicInteger();
        var codes = new ArrayList<String>();
        IntStream.range(0, 120).forEach(i -> codes.add(String.format("%06d", i)));

        svc.submitAll(codes, code -> {
            int now = inFlight.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try { Thread.sleep(10); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            inFlight.decrementAndGet();
        });

        assertTrue(peak.get() <= 12, "在飞峰值应受信号量约束（实测配置 8），实际 " + peak.get());
    }

    private FundamentalsRefreshService service() {
        var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String n) { return null; }
            @Override public String resolve(String n, String d) { return d; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> s) {
                return s.defaultValue();
            }
            @Override public String expand(String i) { return i; }
        };
        // 只需 submitAll，不碰网络：client/store 传 null 安全（该路径不用它们）
        return new FundamentalsRefreshService(null, null);
    }
}
