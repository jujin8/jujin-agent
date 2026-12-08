package com.jujin.agent.local.storage.content;

import com.jujin.agent.config.StoragePaths;
import com.jujin.agent.local.storage.object.FileObjectStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** One-shot local-only migration of legacy outputs directories into object storage. */
public final class ContentLegacyMigration {

    private static final Logger LOG = LoggerFactory.getLogger(ContentLegacyMigration.class);
    private static final String BUCKET = "accounts";

    private ContentLegacyMigration() {}

    public static void migrate(Path home) {
        var objects = new FileObjectStorage(home);
        moveInto(objects, home.resolve(StoragePaths.OUTPUTS_EXTRACT), "local/documents/");
        moveInto(objects, home.resolve(StoragePaths.OUTPUTS_REPORTS), "local/reports/");
    }

    private static void moveInto(FileObjectStorage objects, Path legacy, String prefix) {
        if (!Files.isDirectory(legacy)) return;
        try {
            if (!objects.list(BUCKET, prefix).isEmpty()) return;
            try (var files = Files.list(legacy)) {
                for (Path file : (Iterable<Path>) files::iterator) {
                    if (!Files.isRegularFile(file)) continue;
                    objects.put(BUCKET, prefix + file.getFileName(),
                        Files.readAllBytes(file), "application/octet-stream");
                    Files.delete(file);
                }
            }
            try (var rest = Files.list(legacy)) {
                if (rest.findAny().isEmpty()) Files.delete(legacy);
            }
        } catch (IOException e) {
            LOG.warn("旧内容迁移失败 {}: {}", legacy, e.getMessage());
        }
    }
}
