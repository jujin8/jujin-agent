package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.quant.portfolio.PortfolioCodec;
import com.jujin.agent.quant.portfolio.PortfolioRepository;
import com.jujin.agent.quant.portfolio.PortfolioService;
import com.jujin.agent.quant.portfolio.PortfolioSnapshot;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 组合的本地 JSON 实现：{@code accounts/<id>/portfolio.json}。 */
public final class FilePortfolioRepository implements PortfolioRepository {

    private static final Logger LOG = LoggerFactory.getLogger(FilePortfolioRepository.class);
    private final Path baseDir;

    @Inject
    public FilePortfolioRepository(@Inject("homeDir") Path baseDir) {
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
    public PortfolioSnapshot load(String accountId) {
        Path file = file(accountId);
        if (!Files.exists(file)) {
            return new PortfolioSnapshot(PortfolioCodec.INITIAL_CASH, List.of(), List.of());
        }
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(file));
            // 本地文件一直带 cash；缺了就是坏文件，保留"备份 + 显式报错"语义，
            // 不能像 cloud 旧数据那样静默按初始现金继续（下一次 save 会覆盖原件）。
            if (obj.getString("cash") == null) {
                throw new IllegalStateException("portfolio.json 缺少 cash 字段");
            }
            return PortfolioCodec.decode(obj, 0);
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
            return new PortfolioSnapshot(PortfolioCodec.INITIAL_CASH, List.of(), List.of());
        }
    }

    @Override
    public void save(String accountId, PortfolioSnapshot snapshot) {
        Path file = file(accountId);
        try {
            var m = PortfolioCodec.toMap(snapshot);
            StoreFormat.putVersion(m, PortfolioService.FORMAT_VERSION);
            AtomicFile.writeString(file, JsonUtils.toJson(m));
        } catch (IOException e) {
            LOG.error("持仓保存失败 {} —— 本次交易未落盘", file, e);
        }
    }
}
