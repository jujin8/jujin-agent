package com.jujin.agent.market.client;

import java.util.Set;

/**
 * 基准指数目录 — 与股票严格区分。
 *
 * <p>指数只作为收益基准（回测 benchmark / 市场择时上下文），
 * <b>不参与交易运算</b>：不进股票宇宙（allCnCodes）、不评分、不进 daily_chunk 可交易集合。
 *
 * <p>这些代码的指数 K 线存放在独立子目录 {@code market/kline/{M}/index/}，
 * 与股票文件（{@code market/kline/{M}/{code}.bin}）严格分开：
 * <ul>
 *   <li>000016 上证50（≈2900 点）</li>
 *   <li>000300 沪深300（≈4700 点）</li>
 *   <li>000905 中证500（≈7400 点）</li>
 *   <li>000906 中证800（≈5000 点）</li>
 *   <li>399001 深证成指（≈14000 点）</li>
 *   <li>399006 创业板指（≈3600 点）</li>
 * </ul>
 *
 * <p>数值代码可与股票并存（如 000906 = 中证800 指数 + 浙商中拓股票）：
 * 指数走 index 子目录，股票走主目录，互不覆盖。
 */
public final class IndexCatalog {

    private IndexCatalog() {}

    /** CN 基准指数代码 — 指数 K 线位于 index 子目录，只作收益基准/市场上下文。 */
    public static final Set<String> CN_BENCHMARK_CODES = Set.of(
        "000016", "000300", "000905", "000906", "399001", "399006");

    /** 主命名空间文件为指数数据、对应股票从未采集的代码 — 从交易宇宙排除。 */
    public static final Set<String> CN_STOCK_ABSENT_CODES = Set.of(
        "000016", "000300", "000905");

    /** 是否为基准指数（走 index 子目录读取）。 */
    public static boolean isCnBenchmark(String code) {
        return code != null && CN_BENCHMARK_CODES.contains(code);
    }

    /** 主命名空间是否缺失该股票的独立数据（指数占用了文件）。 */
    public static boolean isCnStockAbsent(String code) {
        return code != null && CN_STOCK_ABSENT_CODES.contains(code);
    }
}
