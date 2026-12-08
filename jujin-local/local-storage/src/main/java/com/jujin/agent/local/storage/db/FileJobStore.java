package com.jujin.agent.local.storage.db;

import com.jujin.agent.runtime.job.JobStore;
import com.jujin.agent.runtime.job.JobStore.Job;
import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/** 长任务状态的文件实现：{@code runtime/jobs/<id>.json}。 */
public final class FileJobStore implements JobStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileJobStore.class);
    private final Path dir;
    private final Object lock = new Object();

    @Inject
    public FileJobStore(@Inject("homeDir") Path homeDir) {
        this.dir = homeDir.resolve(StoragePaths.RUNTIME_JOBS);
    }

    @Override
    public Job save(Job job) {
        synchronized (lock) {
            var existing = get(job.id()).orElse(null);
            if (existing != null && CANCELLED.equals(existing.state())
                    && !CANCELLED.equals(job.state())) {
                return existing;
            }
            long version = existing == null ? 1 : existing.version() + 1;
            var next = new Job(job.id(), job.kind(), job.state(), job.percent(),
                job.message(), job.data(), System.currentTimeMillis(), version);
            write(next);
            return next;
        }
    }

    @Override
    public synchronized Optional<Job> get(String id) {
        return read(file(id));
    }

    @Override
    public Optional<Job> latest(String kind) {
        return recent(kind, 1).stream().findFirst();
    }

    @Override
    public synchronized List<Job> recent(String kind, int limit) {
        var out = new ArrayList<Job>();
        for (Path f : files()) read(f).filter(j -> kind == null || kind.equals(j.kind())).ifPresent(out::add);
        out.sort(Comparator.comparingLong(Job::updatedAt).reversed());
        return List.copyOf(out.subList(0, Math.min(Math.max(0, limit), out.size())));
    }

    @Override
    public synchronized boolean cancel(String id, String reason) {
        var existing = get(id).orElse(null);
        if (existing == null
                || !(RUNNING.equals(existing.state()) || INTERRUPTED.equals(existing.state()))) {
            return false;
        }
        save(new Job(existing.id(), existing.kind(), CANCELLED, existing.percent(),
            reason, existing.data(), System.currentTimeMillis(), existing.version()));
        return true;
    }

    @Override
    public boolean isCancelled(String id) {
        return get(id).map(j -> CANCELLED.equals(j.state())).orElse(false);
    }

    @Override
    public synchronized int interruptRunning(String kind, String reason) {
        int n = 0;
        for (Job j : recent(kind, 10_000)) {
            if (RUNNING.equals(j.state())) {
                save(new Job(j.id(), j.kind(), INTERRUPTED, j.percent(), reason,
                    j.data(), System.currentTimeMillis(), j.version()));
                n++;
            }
        }
        return n;
    }

    private Path file(String id) { return dir.resolve(id + ".json"); }

    private List<Path> files() {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".json")).toList();
        } catch (IOException e) {
            LOG.warn("读取 job 目录失败: {}", e.getMessage());
            return List.of();
        }
    }

    private Optional<Job> read(Path file) {
        if (!Files.isRegularFile(file)) return Optional.empty();
        try {
            JsonObject o = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (o == null) return Optional.empty();
            return Optional.of(new Job(o.getString("id"), o.getString("kind"),
                o.getString("state"), o.getInt("percent") == null ? 0 : o.getInt("percent"),
                o.getString("message"),
                o.getObject("data") == null ? Map.of() : o.getObject("data").toMap(),
                o.getLong("updatedAt") == null ? 0 : o.getLong("updatedAt"),
                o.getLong("version") == null ? 0 : o.getLong("version")));
        } catch (Exception e) {
            LOG.warn("读取 job 失败 {}: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    private void write(Job job) {
        try {
            Files.createDirectories(dir);
            var o = JsonUtils.object();
            o.put("id", job.id());
            o.put("kind", job.kind());
            o.put("state", job.state());
            o.put("percent", job.percent());
            if (job.message() != null) o.put("message", job.message());
            o.put("data", job.data());
            o.put("updatedAt", job.updatedAt());
            o.put("version", job.version());
            AtomicFile.writeString(file(job.id()), JsonUtils.toJson(o));
        } catch (IOException e) {
            throw new IllegalStateException("写入 job 失败: " + job.id(), e);
        }
    }
}
