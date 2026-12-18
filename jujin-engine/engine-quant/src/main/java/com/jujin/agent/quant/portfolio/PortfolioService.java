package com.jujin.agent.quant.portfolio;

import com.jujin.agent.storage.MarketTime;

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

    /** 组合文件格式版本（见 {@code StoreFormat}），顶层 {@code "v": 1}。 */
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

    /** 端口实现（内存/文件/Postgres）：业务逻辑完全复用。 */
    @Inject
    public PortfolioService(PortfolioRepository repository) {
        this.repository = repository;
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
        // Read and validate the complete snapshot before touching the currently bound account.
        // A transient read failure while switching A -> B must not clear A's cache while leaving
        // loadedAccountId=A; otherwise the next A request would trust the now-empty cache.
        var snapshot = repository.load(accountId);
        if (snapshot == null) {
            throw new IllegalStateException("组合仓储返回空快照: " + accountId);
        }
        var nextTrades = snapshot.trades() == null ? List.<Trade>of() : snapshot.trades();
        var nextHoldings = snapshot.holdings() == null ? List.<Holding>of() : snapshot.holdings();
        var groupedHoldings = new LinkedHashMap<String, List<Holding>>();
        for (var holding : nextHoldings) {
            groupedHoldings.computeIfAbsent(holding.code(), k -> new ArrayList<>()).add(holding);
        }

        trades.clear();
        trades.addAll(nextTrades);
        holdings.clear();
        holdings.putAll(groupedHoldings);
        cash = snapshot.cash() == null ? PortfolioCodec.INITIAL_CASH : snapshot.cash();
        loadedVersion = snapshot.version();
        loadedAccountId = accountId;
    }

    /**
     * 按评级意图成交。加锁：并发成交（双标签页）会丢更新/CME。
     *
     * <p><b>{@code positionPct} 的口径按方向不同</b>（2026-11-04 定）：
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
    public synchronized Trade apply(String accountId, TradeIntent intent, Market market) {
        if (intent == null) return null;
        if (intent.decision() == null) {
            throw new IllegalArgumentException("decision 必须是有效交易方向");
        }
        if (intent.price() == null || intent.price().signum() <= 0) {
            throw new IllegalArgumentException("price 必须 > 0");
        }
        if (intent.positionPct() < 0) {
            throw new IllegalArgumentException("positionPct 不得小于 0");
        }
        boolean buy = intent.decision() == TradeDecision.BUY
            || intent.decision() == TradeDecision.OVERWEIGHT;
        if (buy && intent.positionPct() > 100) {
            throw new IllegalArgumentException("买入 positionPct 不得超过 100");
        }
        if (intent.code() == null || intent.code().isBlank()) return null;
        String code = intent.code().strip();
        // Map-based persistence rejects null values. Normalize optional display metadata before
        // mutating the portfolio so a missing upstream name/date cannot turn a valid trade into
        // a post-mutation serialization failure.
        String name = intent.name() == null || intent.name().isBlank()
            ? code : intent.name().strip();
        String date = intent.date() == null || intent.date().isBlank()
            ? MarketTime.today().toString() : intent.date().strip();
        var normalized = new TradeIntent(date, code, name, intent.decision(),
            intent.positionPct(), intent.price(), intent.reason());
        Market effectiveMarket = market == null ? Market.detect(code) : market;
        for (int attempt = 0; attempt < 8; attempt++) {
            bind(accountId);
            try {
                return applyOnce(normalized, effectiveMarket);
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
     * <p>与 {@link #apply} 共用：绑定账户 → CAS 重试 → 费用模型 → 持仓 FIFO → save()。
     * 额外校验：禁卖空/超卖、买入不得超现金；任何失败在 save() 前抛出，不落盘。
     */
    @Override
    public synchronized Trade recordTrade(String accountId, String code, String name, TradeSide side,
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

    private Trade recordTradeOnce(String accountId, String code, String name, TradeSide side,
                                  int shares, BigDecimal price, Market market, String reason) {
        TradeDecision dec = side == TradeSide.BUY ? TradeDecision.BUY : TradeDecision.SELL;
        // reason 为 null 会让持久化 Map.of 抛 NPE（save 失败但内存已改）——这里统一兜底
        String why = reason == null ? "手工记账" : reason;
        BigDecimal fee = computeFee(price, shares, dec, market);
        Trade trade;
        if (side == TradeSide.BUY) {
            BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
            BigDecimal cost = amount.add(fee);
            if (cash.compareTo(cost) < 0) {
                throw new IllegalArgumentException("现金不足：买入需要 " + cost.toPlainString()
                    + " 元（含费用 " + fee.toPlainString() + "），可用现金 "
                    + cash.setScale(2, RoundingMode.HALF_UP).toPlainString() + " 元");
            }
            if ((long) totalShares(code) + shares > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("单标的持仓股数超过支持上限");
            }
            cash = cash.subtract(cost);
            holdings.computeIfAbsent(code, k -> new ArrayList<>())
                .add(new Holding(code, name, shares, price));
            trade = new Trade(MarketTime.today().toString(), code, name, dec, 0, price, shares, fee, why);
        } else {
            int held = totalShares(code);
            if (shares > held) {
                throw new IllegalArgumentException("持仓不足：持有 " + held + " 股，不能卖出 "
                    + shares + " 股（禁止卖空/超卖）");
            }
            BigDecimal proceeds = price.multiply(BigDecimal.valueOf(shares)).subtract(fee);
            cash = cash.add(proceeds);
            reduceFifo(code, shares);
            trade = new Trade(MarketTime.today().toString(), code, name, dec, 0, price, shares, fee, why);
        }
        trades.add(trade);
        save();
        LOG.info("Portfolio 手工记账 {}: {} {}股 @{} 费用={} 余额={}",
            side, code, shares, price, fee, cash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    /** FIFO 扣减持仓（apply 与手工记账共用）。 */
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

    private Trade applyOnce(TradeIntent intent, Market market) {
        TradeDecision dec = intent.decision();
        int positionPct = intent.positionPct();
        if (dec == null || dec == TradeDecision.HOLD || positionPct == 0) return null;
        if (intent.code() == null || intent.code().isBlank()) return null;

        BigDecimal price = intent.price();
        boolean isBuy = dec == TradeDecision.BUY || dec == TradeDecision.OVERWEIGHT;
        int shares;

        if (isBuy) {
            // 买入：以可用现金为基数；股数向下取整，绝不因四舍五入超过可用现金。
            BigDecimal alloc = cash.multiply(BigDecimal.valueOf(positionPct))
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            shares = exactShareCount(alloc.divide(price, 0, RoundingMode.DOWN), "买入股数");
            // 佣金/过户费也必须能从可用现金支付（尤其 100% 仓位与最低佣金场景）。
            while (shares > 0) {
                BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
                BigDecimal fee = computeFee(price, shares, dec, market);
                if (amount.add(fee).compareTo(cash) <= 0) break;
                shares--;
            }
        } else {
            // 卖出：以现有持仓股数为基数
            int held = totalShares(intent.code());
            if (held <= 0) return null; // 无持仓卖出不成交
            BigDecimal requested = BigDecimal.valueOf(held).multiply(BigDecimal.valueOf(positionPct))
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP);
            shares = exactShareCount(requested.min(BigDecimal.valueOf(held)).max(BigDecimal.ZERO), "卖出股数");
        }
        if (shares == 0) return null;

        BigDecimal fee = computeFee(price, shares, dec, market);
        Trade trade;

        if (isBuy) {
            BigDecimal cost = price.multiply(BigDecimal.valueOf(shares)).add(fee);
            if ((long) totalShares(intent.code()) + shares > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("单标的持仓股数超过支持上限");
            }
            cash = cash.subtract(cost);
            holdings.computeIfAbsent(intent.code(), k -> new ArrayList<>())
                .add(new Holding(intent.code(), intent.name(), shares, price));
            trade = new Trade(intent.date(), intent.code(), intent.name(),
                dec, positionPct, price, shares, fee, intent.reason());
        } else {
            BigDecimal proceeds = price.multiply(BigDecimal.valueOf(shares)).subtract(fee);
            cash = cash.add(proceeds);
            reduceFifo(intent.code(), shares);

            trade = new Trade(intent.date(), intent.code(), intent.name(),
                dec, positionPct, price, shares, fee, intent.reason());
        }

        trades.add(trade);
        save();
        LOG.info("Portfolio {}: {} {}股 @{} 费用={} 余额={}",
            dec, intent.code(), trade.shares(), price, fee, cash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    @Override
    public synchronized PortfolioState state(String accountId) {
        bind(accountId);
        BigDecimal holdingsValue = BigDecimal.ZERO;
        for (var entry : holdings.entrySet()) {
            var lots = entry.getValue();
            int totalShares = totalShares(entry.getKey());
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

    private BigDecimal computeFee(BigDecimal price, int shares, TradeDecision dec, Market market) {
        if (market == Market.US) return BigDecimal.ZERO; // most US brokers $0
        BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
        boolean isBuy = dec != TradeDecision.SELL && dec != TradeDecision.UNDERWEIGHT;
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

    /** 单标的累计持仓以 long 汇总，拒绝 int 溢出后再参与交易计算。 */
    private int totalShares(String code) {
        var lots = holdings.get(code);
        long total = lots == null ? 0L : lots.stream().mapToLong(Holding::shares).sum();
        if (total > Integer.MAX_VALUE) {
            throw new IllegalStateException("单标的持仓股数已超过支持上限: " + code);
        }
        return (int) total;
    }

    private static int exactShareCount(BigDecimal value, String label) {
        try {
            return value.intValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(label + " 超出支持范围（最大 " + Integer.MAX_VALUE + "）", e);
        }
    }

    private void save() {
        try {
            loadedVersion = repository.save(loadedAccountId, new PortfolioSnapshot(
                cash, List.copyOf(trades), flattenHoldings(), loadedVersion), loadedVersion);
        } catch (PortfolioRepository.ConflictException e) {
            throw e;
        } catch (RuntimeException e) {
            // 内存中的 cash/trades/holdings 已在 save() 前变更。写入失败后必须失效缓存，
            // 否则同一 service 的下一次 state()/apply() 会把未落盘交易当成真实持仓继续计算。
            String failedAccount = loadedAccountId;
            loadedAccountId = null;
            LOG.error("持仓保存失败 {} —— 本次交易未确认落盘，后续操作将重载仓储", failedAccount, e);
            throw e;
        }
    }

}
