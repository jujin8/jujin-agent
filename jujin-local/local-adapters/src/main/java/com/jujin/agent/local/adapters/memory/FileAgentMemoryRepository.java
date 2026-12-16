package com.jujin.agent.local.adapters.memory;

import com.jujin.agent.storage.memory.AgentMemoryRepository;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import com.jujin.agent.storage.memory.EntryCodec;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.config.StoreFormat;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 记忆的本地 JSON 实现：{@code accounts/<id>/agent-memory/memory.json}。 */
public final class FileAgentMemoryRepository implements AgentMemoryRepository {

    private static final Logger LOG = LoggerFactory.getLogger(FileAgentMemoryRepository.class);
    private final Path home;

    public FileAgentMemoryRepository(Path home) {
        this.home = home;
    }

    public Path file(String accountId) {
        return home.resolve(StoragePaths.accountAgentMemory(accountId)).resolve("memory.json");
    }

    @Override
    public List<AgentMemoryStore.Entry> load(String accountId) {
        Path f = file(accountId);
        var list = new ArrayList<AgentMemoryStore.Entry>();
        if (!Files.exists(f)) return List.of();
        try {
            JsonObject root = JsonUtils.parseObject(Files.readString(f));
            if (root != null) {
                int v = StoreFormat.readVersion(root);
                if (v > AgentMemoryStore.FORMAT_VERSION) {
                    LOG.warn("agent-memory 版本 {} 高于代码期望 {}（{}），按尽力解析处理",
                        v, AgentMemoryStore.FORMAT_VERSION, f);
                }
                JsonArray arr = root.getArray("entries");
                if (arr != null) {
                    for (int i = 0; i < arr.size(); i++) {
                        var entry = EntryCodec.fromJson(arr.getObject(i), i);
                        if (entry != null) list.add(entry);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // 坏文件不阻断对话：读不出来就当没有（但要说一句）
            LOG.warn("长期记忆读取失败（按空处理）{}: {}", f, e.getMessage());
        }
        return List.copyOf(list);
    }

    @Override
    public void save(String accountId, List<AgentMemoryStore.Entry> entries) {
        JsonObject root = JsonUtils.object();
        StoreFormat.putVersion(root, AgentMemoryStore.FORMAT_VERSION);
        JsonArray arr = root.newArray("entries");
        for (var e : entries) {
            e.writeJson(arr.addObject());
        }
        try {
            AtomicFile.writeString(file(accountId), JsonUtils.toPrettyJson(root));
        } catch (IOException e) {
            LOG.error("长期记忆写入失败 {}: {}", file(accountId), e.getMessage());
            throw new com.jujin.agent.storage.DataWriteException(
                "agent-memory:" + accountId, "长期记忆写入失败", e);
        }
    }
}
