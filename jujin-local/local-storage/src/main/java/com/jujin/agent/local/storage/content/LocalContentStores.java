package com.jujin.agent.local.storage.content;

import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.InboxStore;
import com.jujin.agent.content.docs.ReportStore;
import com.jujin.agent.local.storage.db.AccountDatabases;
import com.jujin.agent.local.storage.object.FileObjectStorage;

import java.nio.file.Path;

/** local shell 的便利工厂：把文件系统对象存储与 SQLite 账户库接到 engine-content 上。 */
public final class LocalContentStores {

    private LocalContentStores() {}

    public static DocumentStore documents(Path home) {
        ContentLegacyMigration.migrate(home);
        return new DocumentStore(new FileObjectStorage(home), new AccountDatabases(home));
    }

    public static ReportStore reports(Path home, DocumentStore docs) {
        ContentLegacyMigration.migrate(home);
        return new ReportStore(new FileObjectStorage(home), new AccountDatabases(home), docs);
    }

    public static InboxStore inbox(Path home) {
        return new InboxStore(new FileObjectStorage(home));
    }
}
