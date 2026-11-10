package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.FeeModel;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Virtual portfolio with A-share transaction cost model.
 *
 * <p>Fees (A-shares):<ul>
 * <li>印花税 0.05% (sell only)
 * <li>佣金 0.025% (both sides, min 5元)
 * <li>过户费 0.001% (both sides)
 * </ul>
 * US: commission $0 (most brokers)。HK 与 A 股共用同一成本模型（既有行为）。
 */
public final class PortfolioService {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioService.class);
    private static final BigDecimal INITIAL_CASH = new BigDecimal("1000000");

    /** 组合文件格式版本（见 {@link StoreFormat}），顶层 {@code "v": 1}。 */
    public static final int FORMAT_VERSION = 1;

    /** 交易成本与回测共用同一 FeeModel（费率单点来自 BacktestConfig 默认值），虚拟组合与回测口径一致。 */
    private static final FeeModel A_SHARE_FEES = FeeModel.aShare(
        BacktestConfig.DEFAULT_COMMISSION, BacktestConfig.DEFAULT_STAMP_TAX,
        BacktestConfig.DEFAULT_MIN_COMMISSION, BacktestConfig.DEFAULT_TRANSFER_FEE);

    private final Path baseDir;
    private final com.jujin.agent.market.account.AccountStore accounts;
    /** 当前已加载的账户 id；与 {@code accounts.current()} 不一致时按需重载（账户切换即换数据域）。 */
    private String loadedAccountId;
    private final List<Trade> trades = new ArrayList<>();
    private final Map<String, List<Holding>> holdings = new LinkedHashMap<>();
    private BigDecimal cash = INITIAL_CASH;

    public record Trade(String date, String code, String name, Decision decision,
                        int position, BigDecimal price, int shares,
                        BigDecimal fee, String reason) {}

    public record Holding(String code, String name, int shares, BigDecimal costBasis) {}

    public record PortfolioState(BigDecimal cash, List<Trade> trades, List<Holding> holdings,
                                  BigDecimal totalValue, BigDecimal pnl, double pnlPct) {}

    /** 无容器场景（CLI 工具/单测）便捷构造：内部自建 {@link com.jujin.agent.market.account.AccountStore}。 */
    public PortfolioService(Path baseDir) {
        this(baseDir, new com.jujin.agent.market.account.AccountStore(baseDir));
    }

    public PortfolioService(@Inject("homeDir") Path baseDir,
                            @Inject com.jujin.agent.market.account.AccountStore accounts) {
        this.baseDir = baseDir;
        this.accounts = accounts;
        migrateLegacyLayout();
        reload();
    }

    /**
     * 指定账户的持仓文件：{@code store/accounts/<id>/portfolio.json}。
     *
     * <p>必须**按传入的 accountId** 拼路径，不能在这里读 {@code accounts.current()}：
     * {@code execute()} 是"算 + 写"一体的临界区，若中途切了账户，写路径跟着变就会把
     * 交易记到另一个账户上。数据永远落回"它被计算时的那个账户"。
     */
    private Path fileFor(String accountId) {
        return baseDir.resolve(StoragePaths.accountPath(accountId, "portfolio.json"));
    }

    /** 当前已加载账户的数据文件（切换前仍指向旧账户，直到显式重绑）。 */
    Path currentDataFile() {
        return fileFor(loadedAccountId);
    }

    /**
     * 账户切换即换数据域：每次对外操作前确认已加载的账户仍是当前账户，不同则重载。
     * 不加这层的话，切账户后看到的仍是上一个账户的持仓（最坏会记到错的账户上）。
     */
    private void ensureAccountBound() {
        String wanted = accounts.currentId();
        if (!wanted.equals(loadedAccountId)) {
            LOG.info("持仓数据域切换: {} → {}", loadedAccountId, wanted);
            reload();
        }
    }

    /** 从当前账户文件重载内存态（先清空，避免两个账户的数据叠加）。 */
    private void reload() {
        trades.clear();
        holdings.clear();
        cash = INITIAL_CASH;
        // 先绑定账户再建目录/读盘：顺序反了会给**旧**账户建目录，然后到新账户路径读不到东西
        loadedAccountId = accounts.currentId();
        Path f = fileFor(loadedAccountId);
        try {
            Files.createDirectories(f.getParent());
        } catch (IOException e) {
            LOG.error("无法创建持仓目录 {}：持仓将无法持久化", f.getParent(), e);
        }
        load();
    }

    /**
     * 旧布局一次性迁移：{@code store/portfolio.json} → {@code store/accounts/local/portfolio.json}。
     * 只在目标不存在时搬（幂等、不覆盖），让老用户升级后持仓还在。
     */
    private void migrateLegacyLayout() {
        Path legacy = baseDir.resolve(StoragePaths.STORE_PORTFOLIO);
        if (!Files.exists(legacy)) return;
        Path target = baseDir.resolve(StoragePaths.accountPath(
            com.jujin.agent.storage.AccountContext.LOCAL_ID, "portfolio.json"));
        if (Files.exists(target)) return;
        try {
            Files.createDirectories(target.getParent());
            Files.move(legacy, target);
            LOG.info("持仓旧布局已迁入 local 账户: {} → {}", legacy, target);
        } catch (IOException e) {
            LOG.error("持仓旧布局迁移失败（旧文件保留）: {}", e.getMessage(), e);
        }
    }

    /**
     * Execute a diagnosis result as a trade. 加锁：并发 execute（双标签页）会丢更新/CME。
     *
     * <p><b>{@code position} 的口径按方向不同</b>（2026-11-04 定）：
     * <ul>
     *   <li><b>买入</b>（BUY / OVERWEIGHT）：占<b>可用现金</b>的百分比 →
     *       股数 = {@code cash × position% / price}</li>
     *   <li><b>卖出</b>（SELL / UNDERWEIGHT）：占<b>现有持仓股数</b>的百分比 →
     *       股数 = {@code 持仓 × position%}，例如持 5000 股 SELL 50% = 卖 2500 股；
     *       持仓不足时按可卖数量封顶（等价于清仓）</li>
     * </ul>
     * 旧实现两侧都以现金为基数，导致满仓时「SELL 50%」只卖出极少股数（现金见底）。
     */
    public synchronized Trade execute(DiagnosisResult result, BigDecimal currentPrice, Market market) {
        if (result == null || currentPrice == null) return null;
        ensureAccountBound();

        int positionPct = result.position() != null ? result.position().intValue() : 0;
        Decision dec = result.decision();
        if (dec == Decision.HOLD || positionPct == 0) return null;

        boolean isBuy = dec == Decision.BUY || dec == Decision.OVERWEIGHT;
        int shares;

        if (isBuy) {
            // 买入：以可用现金为基数
            BigDecimal alloc = cash.multiply(BigDecimal.valueOf(positionPct))
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            shares = alloc.divide(currentPrice, 0, RoundingMode.HALF_UP).intValue();
        } else {
            // 卖出：以现有持仓股数为基数
            var lots = holdings.get(result.ticker());
            int held = lots == null ? 0 : lots.stream().mapToInt(Holding::shares).sum();
            if (held <= 0) return null; // 无持仓卖出不成交
            shares = BigDecimal.valueOf(held).multiply(BigDecimal.valueOf(positionPct))
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP).intValue();
            shares = Math.min(Math.max(shares, 0), held);
        }
        if (shares == 0) return null;

        BigDecimal fee = computeFee(currentPrice, shares, dec, market);
        Trade trade;

        if (isBuy) {
            BigDecimal cost = currentPrice.multiply(BigDecimal.valueOf(shares)).add(fee);
            cash = cash.subtract(cost);
            holdings.computeIfAbsent(result.ticker(), k -> new ArrayList<>())
                .add(new Holding(result.ticker(), result.tickerName(), shares, currentPrice));
            trade = new Trade(result.date(), result.ticker(), result.tickerName(),
                dec, positionPct, currentPrice, shares, fee, result.reasoning());
        } else {
            var h = holdings.get(result.ticker());
            int toSell = shares;
            BigDecimal proceeds = currentPrice.multiply(BigDecimal.valueOf(toSell)).subtract(fee);
            cash = cash.add(proceeds);
            // Reduce holdings (FIFO)
            int remaining = toSell;
            var it = h.iterator();
            while (it.hasNext() && remaining > 0) {
                var lot = it.next();
                if (lot.shares() <= remaining) {
                    remaining -= lot.shares();
                    it.remove();
                } else {
                    h.set(0, new Holding(lot.code(), lot.name(), lot.shares() - remaining, lot.costBasis()));
                    remaining = 0;
                }
            }
            if (h.isEmpty()) holdings.remove(result.ticker());
            trade = new Trade(result.date(), result.ticker(), result.tickerName(),
                dec, positionPct, currentPrice, toSell, fee, result.reasoning());
        }

        trades.add(trade);
        save();
        LOG.info("Portfolio {}: {} {} {}股 @{} 费用={} 余额={}",
            dec, result.ticker(), trade.shares(), currentPrice, fee, cash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    public synchronized PortfolioState state() {
        ensureAccountBound();
        BigDecimal holdingsValue = BigDecimal.ZERO;
        for (var entry : holdings.entrySet()) {
            var lots = entry.getValue();
            int totalShares = lots.stream().mapToInt(Holding::shares).sum();
            if (totalShares <= 0) continue;
            // 成本价必须按股数加权：各 lot 成本价的算术平均，在"先小仓试探、后加仓"这类
            // 股数差异大的形态下会把持仓市值算高/算低（实测两笔 lot 偏差可达 0.2%+）。
            BigDecimal costSum = lots.stream()
                .map(h -> h.costBasis().multiply(BigDecimal.valueOf(h.shares())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal avgCost = costSum.divide(BigDecimal.valueOf(totalShares), 4, RoundingMode.HALF_UP);
            holdingsValue = holdingsValue.add(avgCost.multiply(BigDecimal.valueOf(totalShares)));
        }
        BigDecimal totalValue = cash.add(holdingsValue);
        BigDecimal pnl = totalValue.subtract(INITIAL_CASH);
        double pnlPct = INITIAL_CASH.signum() != 0
            ? pnl.divide(INITIAL_CASH, 4, RoundingMode.HALF_UP).doubleValue() * 100 : 0;
        return new PortfolioState(cash, List.copyOf(trades), flattenHoldings(),
            totalValue, pnl, pnlPct);
    }

    // ── Fees ─────────────────────────────────────────────

    private BigDecimal computeFee(BigDecimal price, int shares, Decision dec, Market market) {
        if (market == Market.US) return BigDecimal.ZERO; // most US brokers $0
        BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
        boolean isBuy = dec != Decision.SELL && dec != Decision.UNDERWEIGHT;
        double fee = A_SHARE_FEES.calc(amount.doubleValue(), isBuy);
        return BigDecimal.valueOf(fee).setScale(2, RoundingMode.HALF_UP);
    }

    private List<Holding> flattenHoldings() {
        var result = new ArrayList<Holding>();
        for (var entry : holdings.entrySet())
            for (var h : entry.getValue())
                result.add(h);
        return result;
    }

    // ── Persistence ──────────────────────────────────────

    private void load() {
        Path file = currentDataFile();
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file);
            JsonObject obj = JsonUtils.parseObject(json);
            cash = new BigDecimal(obj.getString("cash"));
            JsonArray arr = obj.getArray("trades");
            if (arr != null) for (int i = 0; i < arr.size(); i++) {
                JsonObject t = arr.getObject(i);
                trades.add(new Trade(t.getString("date"), t.getString("code"), t.getString("name"),
                    Decision.valueOf(t.getString("decision")),
                    t.getInt("position"), new BigDecimal(t.getString("price")),
                    t.getInt("shares"), new BigDecimal(t.getString("fee")), t.getString("reason")));
            }
            JsonArray hArr = obj.getArray("holdings");
            if (hArr != null) for (int i = 0; i < hArr.size(); i++) {
                JsonObject h = hArr.getObject(i);
                String code = h.getString("code");
                holdings.computeIfAbsent(code, k -> new ArrayList<>())
                    .add(new Holding(code, h.getString("name"),
                        h.getInt("shares"), new BigDecimal(h.getString("costBasis"))));
            }
        } catch (Exception e) {
            // 损坏的持仓文件绝不能静默当"全新组合"——那样下一次 save 会直接覆盖原文件，
            // 持仓永久丢失。先备份原件（保留人工恢复的可能），再显式报错。
            Path bak = file.resolveSibling(file.getFileName() + ".corrupt-"
                + System.currentTimeMillis() + ".json");
            try {
                Files.copy(file, bak);
                LOG.error("持仓文件无法解析（{}），已备份到 {} —— 本次以初始现金启动，"
                    + "原件不会被覆盖直到下一次 save；请据此手工恢复", e.getMessage(), bak, e);
            } catch (IOException copyFail) {
                LOG.error("持仓文件无法解析（{}）且备份失败（{}）—— 下一次 save 将覆盖原文件",
                    e.getMessage(), copyFail.getMessage(), e);
            }
        }
    }

    private void save() {
        try {
            var m = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(m, FORMAT_VERSION);
            m.put("cash", cash.toString());
            m.put("trades", trades.stream().map(t -> Map.of(
                "date", t.date(), "code", t.code(), "name", t.name(),
                "decision", t.decision().name(), "position", t.position(),
                "price", t.price().toString(), "shares", t.shares(),
                "fee", t.fee().toString(), "reason", t.reason())).toList());
            m.put("holdings", flattenHoldings().stream().map(h -> Map.of(
                "code", h.code(), "name", h.name(), "shares", h.shares(),
                "costBasis", h.costBasis().toString())).toList());
            // store/ 是"不可丢"层：整文件原子写（临时文件 + ATOMIC_MOVE），
            // Files.writeString 的截断-重写会留半截 JSON，正是下一次 load 失败的来源。
            AtomicFile.writeString(currentDataFile(), JsonUtils.stringify(m));
        } catch (IOException e) {
            LOG.error("持仓保存失败 {} —— 本次交易未落盘", currentDataFile(), e);
        }
    }
}
