package com.jujin.agent.abilities.portfolio;

import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 组合的本地 JSON 实现：{@code accounts/<id>/portfolio.json}。 */
public final class FilePortfolioRepository implements PortfolioRepository {

    private static final Logger LOG = LoggerFactory.getLogger(FilePortfolioRepository.class);
    private static final BigDecimal INITIAL_CASH = new BigDecimal("1000000");

    private final Path baseDir;

    public FilePortfolioRepository(Path baseDir) {
        this.baseDir = baseDir;
        migrateLegacyLayout();
    }

    @Override
    public Path file(String accountId) {
        return baseDir.resolve(StoragePaths.accountPath(accountId, "portfolio.json"));
    }

    private void migrateLegacyLayout() {
        Path legacy = baseDir.resolve(StoragePaths.STORE_PORTFOLIO);
        if (!Files.exists(legacy)) return;
        Path target = baseDir.resolve(StoragePaths.accountPath(
            AccountContext.LOCAL_ID, "portfolio.json"));
        if (Files.exists(target)) return;
        try {
            Files.createDirectories(target.getParent());
            Files.move(legacy, target);
            LOG.info("持仓旧布局已迁入 local 账户: {} → {}", legacy, target);
        } catch (IOException e) {
            LOG.error("持仓旧布局迁移失败（旧文件保留）: {}", e.getMessage(), e);
        }
    }

    @Override
    public Snapshot load(String accountId) {
        Path file = file(accountId);
        var trades = new ArrayList<PortfolioService.Trade>();
        var holdings = new ArrayList<PortfolioService.Holding>();
        BigDecimal cash = INITIAL_CASH;
        if (!Files.exists(file)) return new Snapshot(cash, trades, holdings);
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(file));
            cash = new BigDecimal(obj.getString("cash"));
            JsonArray arr = obj.getArray("trades");
            if (arr != null) for (int i = 0; i < arr.size(); i++) {
                JsonObject t = arr.getObject(i);
                trades.add(new PortfolioService.Trade(t.getString("date"), t.getString("code"),
                    t.getString("name"), Decision.valueOf(t.getString("decision")),
                    t.getInt("position"), new BigDecimal(t.getString("price")),
                    t.getInt("shares"), new BigDecimal(t.getString("fee")), t.getString("reason")));
            }
            JsonArray hArr = obj.getArray("holdings");
            if (hArr != null) for (int i = 0; i < hArr.size(); i++) {
                JsonObject h = hArr.getObject(i);
                String code = h.getString("code");
                holdings.add(new PortfolioService.Holding(code, h.getString("name"),
                    h.getInt("shares"), new BigDecimal(h.getString("costBasis"))));
            }
            return new Snapshot(cash, trades, holdings);
        } catch (Exception e) {
            // 损坏文件绝不静默当“全新组合”——先备份，再显式报错；下一次 save 前不覆盖原件。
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
            return new Snapshot(INITIAL_CASH, List.of(), List.of());
        }
    }

    @Override
    public void save(String accountId, Snapshot snapshot) {
        Path file = file(accountId);
        try {
            var m = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(m, PortfolioService.FORMAT_VERSION);
            m.put("cash", snapshot.cash().toString());
            m.put("trades", snapshot.trades().stream().map(t -> Map.of(
                "date", t.date(), "code", t.code(), "name", t.name(),
                "decision", t.decision().name(), "position", t.position(),
                "price", t.price().toString(), "shares", t.shares(),
                "fee", t.fee().toString(), "reason", t.reason())).toList());
            m.put("holdings", snapshot.holdings().stream().map(h -> Map.of(
                "code", h.code(), "name", h.name(), "shares", h.shares(),
                "costBasis", h.costBasis().toString())).toList());
            AtomicFile.writeString(file, JsonUtils.stringify(m));
        } catch (IOException e) {
            LOG.error("持仓保存失败 {} —— 本次交易未落盘", file, e);
        }
    }
}
