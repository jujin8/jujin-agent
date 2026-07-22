package com.jujin.agent.app;

import com.jujin.freeway.commons.logging.JULFileFormatter;
import java.io.*;
import java.util.logging.*;

/**
 * Minimal file handler for scheduler log that auto-flushes.
 * Freeway's JULFileHandler uses BufferedOutputStream without
 * flush(), so we provide a simple FileOutputStream wrapper.
 */
final class SchedulerLogHandler extends StreamHandler {

    SchedulerLogHandler(String path) throws IOException {
        var parent = java.nio.file.Path.of(path).getParent();
        if (parent != null) java.nio.file.Files.createDirectories(parent);
        setOutputStream(new FileOutputStream(path, true));
        setFormatter(new JULFileFormatter());
        setLevel(Level.ALL);
    }

    @Override public synchronized void publish(LogRecord record) {
        if (!isLoggable(record)) return;
        super.publish(record);
        flush();
    }
}
