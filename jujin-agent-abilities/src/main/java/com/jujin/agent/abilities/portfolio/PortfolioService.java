package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.assess.core.DiagnosisResult;

import java.nio.file.Path;
import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.storage.Market;
import com.jujin.agent.quant.backtest.BacktestConfig;
import com.jujin.agent.quant.backtest.FeeModel;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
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
public final class PortfolioService implements PortfolioPort {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioService.class);

    /** 组合文件格式版本（见 {@link StoreFormat}），顶层 {@code "v": 1}。 */
    public static final int FORMAT_VERSION = 1;

    /** 交易成本与回测共用同一 FeeModel（费率单点来自 BacktestConfig 默认值），虚拟组合与回测口径一致。 */
    private static final FeeModel A_SHARE_FEES = FeeModel.aShare(
        BacktestConfig.DEFAULT_COMMISSION, BacktestConfig.DEFAULT_STAMP_TAX,
        BacktestConfig.DEFAULT_MIN_COMMISSION, BacktestConfig.DEFAULT_TRANSFER_FEE);

    private final PortfolioRepository repository;
    /** 当前已加载的账户 id；每次操作都按显式 accountId 检查，不同则重载。 */
    private String loadedAccountId;
    private long loadedVersion;
    private final List<Trade> trades = new ArrayList<>();
    private final Map<String, List<Holding>> holdings = new LinkedHashMap<>();
    private BigDecimal cash = PortfolioCodec.INITIAL_CASH;

    public record Trade(String date, String code, String name, Decision decision,
                        int position, BigDecimal price, int shares,
                        BigDecimal fee, String reason) {}

    public record Holding(String code, String name, int shares, BigDecimal costBasis) {}

    public record PortfolioState(BigDecimal cash, List<Trade> trades, List<Holding> holdings,
                                  BigDecimal totalValue, BigDecimal pnl, double pnlPct) {}

    /** 本地实现：账户目录 JSON；账户由调用方显式传入，首次 state/execute 才加载。 */
    @Inject
    public PortfolioService(@Inject("homeDir") Path baseDir) {
        this(new FilePortfolioRepository(baseDir));
    }

    /** 端口实现（cloud Postgres/测试）：业务逻辑完全复用。 */
    public PortfolioService(PortfolioRepository repository) {
        this.repository = repository;
    }

    /** 指定账户的本地文件（仅本地实现有；测试/迁移用）。 */
    Path dataFile(String accountId) {
        return repository.file(accountId);
    }

    /**
     * 账户切换即换数据域：每次对外操作前确认已加载的账户就是调用方传入的账户。
     * 不加这层的话，切账户后看到的仍是上一个账户的持仓（最坏会记到错的账户上）。
     */
    private void bind(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不得为空");
        }
        if (!accountId.equals(loadedAccountId)) {
            LOG.info("持仓数据域切换: {} → {}", loadedAccountId, accountId);
            reload(accountId);
        }
    }

    /** 从指定账户快照重载内存态（先清空，避免两个账户的数据叠加）。 */
    private void reload(String accountId) {
        trades.clear();
        holdings.clear();
        var snapshot = repository.load(accountId);
        cash = snapshot.cash() == null ? PortfolioCodec.INITIAL_CASH : snapshot.cash();
        loadedVersion = snapshot.version();
        loadedAccountId = accountId;
        if (snapshot.trades() != null) trades.addAll(snapshot.trades());
        if (snapshot.holdings() != null) {
            for (var h : snapshot.holdings()) {
                holdings.computeIfAbsent(h.code(), k -> new ArrayList<>()).add(h);
            }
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
    @Override
    public synchronized Trade execute(String accountId, DiagnosisResult result,
                                       BigDecimal currentPrice, Market market) {
        if (result == null || currentPrice == null) return null;
        for (int attempt = 0; attempt < 8; attempt++) {
            bind(accountId);
            try {
                return executeOnce(accountId, result, currentPrice, market);
            } catch (PortfolioRepository.ConflictException conflict) {
                // 另一个副本先写了：丢掉本地快照，重载后重放这次交易。
                loadedAccountId = null;
                LOG.info("Portfolio CAS 冲突，重载后重试（account={}，attempt={}）",
                    accountId, attempt + 1);
            }
        }
        throw new IllegalStateException("组合并发更新冲突，请稍后重试（account=" + accountId + "）");
    }

    /**
     * 手工记账：买/卖指定股数（虚拟组合，不接券商）。
     *
     * <p>与 {@link #execute} 共用：绑定账户 → CAS 重试 → 费用模型 → 持仓 FIFO → save()。
     * 额外校验：禁卖空/超卖、买入不得超现金；任何失败在 save() 前抛出，不落盘。
     */
    @Override
    public synchronized Trade recordTrade(String accountId, String code, String name, Side side,
                                          int shares, BigDecimal price, Market market,
                                          String reason) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("股票代码不能为空");
        }
        if (side == null) {
            throw new IllegalArgumentException("side 必须是 BUY 或 SELL");
        }
        if (shares <= 0) {
            throw new IllegalArgumentException("shares 必须是正整数（收到 " + shares + "）");
        }
        if (price == null || price.signum() <= 0) {
            throw new IllegalArgumentException("price 必须 > 0");
        }
        String c = code.strip();
        String n = name == null || name.isBlank() ? c : name.strip();
        Market m = market == null ? Market.detect(c) : market;
        for (int attempt = 0; attempt < 8; attempt++) {
            bind(accountId);
            try {
                return recordTradeOnce(accountId, c, n, side, shares, price, m, reason);
            } catch (PortfolioRepository.ConflictException conflict) {
                loadedAccountId = null;
                LOG.info("Portfolio CAS 冲突，重载后重试（account={}，attempt={}）",
                    accountId, attempt + 1);
            }
        }
        throw new IllegalStateException("组合并发更新冲突，请稍后重试（account=" + accountId + "）");
    }

    private Trade recordTradeOnce(String accountId, String code, String name, Side side,
                                  int shares, BigDecimal price, Market market, String reason) {
        Decision dec = side == Side.BUY ? Decision.BUY : Decision.SELL;
        // reason 为 null 会让持久化 Map.of 抛 NPE（save 失败但内存已改）——这里统一兜底
        String why = reason == null ? "手工记账" : reason;
        BigDecimal fee = computeFee(price, shares, dec, market);
        Trade trade;
        if (side == Side.BUY) {
            BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
            BigDecimal cost = amount.add(fee);
            if (cash.compareTo(cost) < 0) {
                throw new IllegalArgumentException("现金不足：买入需要 " + cost.toPlainString()
                    + " 元（含费用 " + fee.toPlainString() + "），可用现金 "
                    + cash.setScale(2, RoundingMode.HALF_UP).toPlainString() + " 元");
            }
            cash = cash.subtract(cost);
            holdings.computeIfAbsent(code, k -> new ArrayList<>())
                .add(new Holding(code, name, shares, price));
            trade = new Trade(LocalDate.now().toString(), code, name, dec, 0, price, shares, fee, why);
        } else {
            var lots = holdings.get(code);
            int held = lots == null ? 0 : lots.stream().mapToInt(Holding::shares).sum();
            if (shares > held) {
                throw new IllegalArgumentException("持仓不足：持有 " + held + " 股，不能卖出 "
                    + shares + " 股（禁止卖空/超卖）");
            }
            BigDecimal proceeds = price.multiply(BigDecimal.valueOf(shares)).subtract(fee);
            cash = cash.add(proceeds);
            reduceFifo(code, shares);
            trade = new Trade(LocalDate.now().toString(), code, name, dec, 0, price, shares, fee, why);
        }
        trades.add(trade);
        save();
        LOG.info("Portfolio 手工记账 {}: {} {}股 @{} 费用={} 余额={}",
            side, code, shares, price, fee, cash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    /** FIFO 扣减持仓（execute 与手工记账共用）。 */
    private void reduceFifo(String code, int shares) {
        var lots = holdings.get(code);
        if (lots == null) return;
        int remaining = shares;
        var it = lots.iterator();
        while (it.hasNext() && remaining > 0) {
            var lot = it.next();
            if (lot.shares() <= remaining) {
                remaining -= lot.shares();
                it.remove();
            } else {
                lots.set(0, new Holding(lot.code(), lot.name(), lot.shares() - remaining, lot.costBasis()));
                remaining = 0;
            }
        }
        if (lots.isEmpty()) holdings.remove(code);
    }

    private Trade executeOnce(String accountId, DiagnosisResult result,
                              BigDecimal currentPrice, Market market) {
        if (result == null || currentPrice == null) return null;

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
            int toSell = shares;
            BigDecimal proceeds = currentPrice.multiply(BigDecimal.valueOf(toSell)).subtract(fee);
            cash = cash.add(proceeds);
            reduceFifo(result.ticker(), toSell);

            trade = new Trade(result.date(), result.ticker(), result.tickerName(),
                dec, positionPct, currentPrice, toSell, fee, result.reasoning());
        }

        trades.add(trade);
        save();
        LOG.info("Portfolio {}: {} {} {}股 @{} 费用={} 余额={}",
            dec, result.ticker(), trade.shares(), currentPrice, fee, cash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    @Override
    public synchronized PortfolioState state(String accountId) {
        bind(accountId);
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
        BigDecimal pnl = totalValue.subtract(PortfolioCodec.INITIAL_CASH);
        double pnlPct = PortfolioCodec.INITIAL_CASH.signum() != 0
            ? pnl.divide(PortfolioCodec.INITIAL_CASH, 4, RoundingMode.HALF_UP).doubleValue() * 100 : 0;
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

    private void save() {
        try {
            loadedVersion = repository.save(loadedAccountId, new PortfolioRepository.Snapshot(
                cash, List.copyOf(trades), flattenHoldings(), loadedVersion), loadedVersion);
        } catch (PortfolioRepository.ConflictException e) {
            throw e;
        } catch (RuntimeException e) {
            LOG.error("持仓保存失败 {} —— 本次交易未落盘", loadedAccountId, e);
            throw e;
        }
    }

}
