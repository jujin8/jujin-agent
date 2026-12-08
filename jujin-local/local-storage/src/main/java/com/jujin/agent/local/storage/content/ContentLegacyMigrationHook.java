package com.jujin.agent.local.storage.content;

import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.file.Path;

/** Runs local content migration at startup, outside engine lifecycle. */
public final class ContentLegacyMigrationHook implements RuntimeHook {

    private final Path home;

    @Inject
    public ContentLegacyMigrationHook(@Inject("homeDir") Path home) {
        this.home = home;
    }

    @Override
    public void start(Container c) {
        ContentLegacyMigration.migrate(home);
    }
}
