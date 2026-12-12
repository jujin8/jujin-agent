package com.jujin.agent.local.adapters.quant;

import com.jujin.agent.quant.portfolio.PortfolioCodec;
import com.jujin.agent.quant.portfolio.PortfolioRepository;
import com.jujin.agent.quant.portfolio.PortfolioService;
import com.jujin.agent.quant.portfolio.PortfolioSnapshot;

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
    }

    @Override
    public Path file(String accountId) {
        return baseDir.resolve(StoragePaths.accountPath(accountId, "portfolio.json"));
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
            // 损坏文件必须先备份并 fail-closed；不能返回空组合，否则调用方会把
            // 初始现金/空持仓当真，下一次交易就会覆盖唯一的原始证据。
            Path bak = file.resolveSibling(file.getFileName() + ".corrupt-"
                + System.currentTimeMillis() + ".json");
            try {
                Files.copy(file, bak);
                LOG.error("持仓文件无法解析（{}），已备份到 {}；拒绝加载空组合", e.getMessage(), bak, e);
                throw new IllegalStateException("持仓文件损坏，已备份到 " + bak, e);
            } catch (IOException copyFail) {
                throw new IllegalStateException("持仓文件损坏且备份失败；原文件已保留，拒绝加载空组合: "
                    + file, copyFail);
            }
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
            throw new IllegalStateException("持仓保存失败: " + file, e);
        }
    }
}
