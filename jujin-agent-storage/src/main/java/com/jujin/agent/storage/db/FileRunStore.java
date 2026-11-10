package com.jujin.agent.storage.db;

import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * run 的文件实现 —— 一条 run 一个文件：{@code <私有根>/runtime/runs/<runId>.json}。
 *
 * <h2>为什么是文件而不是库</h2>
 * run 是**观察记录**，不是业务数据：写入频率低（一条 run 只有几次状态变更）、读是点查、
 * 删了不心疼。放进账户库反而要管表、管迁移、管并发写，收益为零。
 *
 * <h2>三条硬性质（对应 {@link RunStore} 的契约）</h2>
 * <ol>
 *   <li><b>原子写</b>：一次写整份（{@link AtomicFile}）—— 半截 JSON 会让下次启动读不出来，
 *       于是"那次跑到哪了"永久丢失；</li>
 *   <li><b>终态不回退</b>：{@link #finish} 先读旧状态再用 {@link RunStatus#canMoveTo} 校验，
 *       非法则抛；</li>
 *   <li><b>重启不撒谎</b>：{@link #sweepInterrupted()} 把残留的 {@code QUEUED/RUNNING}
 *       改写成 {@link RunStatus#INTERRUPTED}。**这是启动钩子必须调用的一次动作** ——
 *       否则界面上会出现一个"进行中 3 天"的 run，比报错更误导。</li>
 * </ol>
 *
 * <p>读坏文件**不抛**：返回空并 WARN。run 列表是高频路径，一条坏记录不该让整张列表消失。
 */
public final class FileRunStore implements RunStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileRunStore.class);

    private final Path dir;
    private final Clock clock;

    @Inject
    public FileRunStore(@Inject("homeDir") Path homeDir) {
        this(homeDir, Clock.systemUTC());
    }

    /** 测试用：指定时钟（时间前缀与耗时断言需要确定性）。 */
    public FileRunStore(Path homeDir, Clock clock) {
        this.dir = homeDir.resolve(StoragePaths.RUNTIME_RUNS);
        this.clock = clock;
    }

    // ── 写路径 ──────────────────────────────────────────────

    @Override
    public RunHandle create(String kind, String accountId, String title) {
        var id = RunId.generate(clock);
        var now = Instant.now(clock);
        var handle = new RunHandle(id, kind, accountId, title, RunStatus.QUEUED,
            now, null, null, null, 0, null, null);
        write(handle);
        return handle;
    }

    @Override
    public void markRunning(RunId id) {
        var h = require(id);
        if (h.status() == RunStatus.RUNNING) return;          // 幂等
        if (!h.status().canMoveTo(RunStatus.RUNNING)) {
            throw new IllegalStateException("run " + id + " 处于 " + h.status() + "，不能再进入 RUNNING");
        }
        write(new RunHandle(h.id(), h.kind(), h.accountId(), h.title(), RunStatus.RUNNING,
            h.createdAt(), Instant.now(clock), null, h.currentStep(), h.stepsDone(),
            h.summary(), h.error()));
    }

    @Override
    public void progress(RunId id, String step, int stepsDone) {
        var h = require(id);
        if (h.terminal()) return;                              // 终态上写进度是迟到的噪声，忽略而非报错
        write(new RunHandle(h.id(), h.kind(), h.accountId(), h.title(), h.status(),
            h.createdAt(), h.startedAt(), null, step, Math.max(stepsDone, h.stepsDone()),
            h.summary(), h.error()));
    }

    @Override
    public void finish(RunId id, RunStatus status, String summary, String error) {
        if (status == null || !status.terminal()) {
            throw new IllegalArgumentException("finish 只接受终态，收到 " + status);
        }
        var h = require(id);
        if (!h.status().canMoveTo(status)) {
            throw new IllegalStateException("run " + id + " 已经是 " + h.status() + "，不能再改成 " + status);
        }
        // 构造 RunHandle 时还会校验 FAILED 必须带 error
        write(new RunHandle(h.id(), h.kind(), h.accountId(), h.title(), status,
            h.createdAt(), h.startedAt() == null ? Instant.now(clock) : h.startedAt(),
            Instant.now(clock), h.currentStep(), h.stepsDone(), summary, error));
    }

    /**
     * 启动钩子调用：把残留的非终态 run 改写成 {@link RunStatus#INTERRUPTED}。
     *
     * @return 被改写的条数（启动日志打这一条就够说明"上次有几次没跑完"）
     */
    public int sweepInterrupted() {
        int swept = 0;
        for (var h : nonTerminal()) {
            try {
                finish(h.id(), RunStatus.INTERRUPTED, h.summary(),
                    "进程在本次 run 结束前退出（重启/崩溃），已标记为中断");
                swept++;
            } catch (RuntimeException e) {
                LOG.warn("[run] 改写 {} 为 INTERRUPTED 失败：{}", h.id(), e.getMessage());
            }
        }
        if (swept > 0) LOG.warn("[run] 上次有 {} 个 run 未正常结束，已标记为 INTERRUPTED", swept);
        return swept;
    }

    // ── 读路径 ──────────────────────────────────────────────

    @Override
    public Optional<RunHandle> get(RunId id) {
        return read(fileOf(id));
    }

    @Override
    public List<RunHandle> recent(String accountId, int limit) {
        int cap = Math.max(1, limit);
        var all = new ArrayList<RunHandle>();
        for (var f : listFiles()) {
            read(f).filter(h -> accountId == null || accountId.equals(h.accountId())).ifPresent(all::add);
        }
        // runId 带时间前缀 → 按文件名倒序即时间倒序
        all.sort(Comparator.comparing((RunHandle h) -> h.createdAt()).reversed());
        return all.size() <= cap ? List.copyOf(all) : List.copyOf(all.subList(0, cap));
    }

    @Override
    public List<RunHandle> nonTerminal() {
        var out = new ArrayList<RunHandle>();
        for (var f : listFiles()) {
            read(f).filter(h -> !h.terminal()).ifPresent(out::add);
        }
        return List.copyOf(out);
    }

    @Override
    public Instant now() {
        return Instant.now(clock);
    }

    // ── 实现细节 ────────────────────────────────────────────

    private Path fileOf(RunId id) {
        return dir.resolve(id.value() + ".json");
    }

    private void write(RunHandle h) {
        var o = JsonUtils.object();
        o.put("id", h.id().value());
        o.put("kind", h.kind());
        o.put("accountId", h.accountId());
        o.put("title", h.title());
        o.put("status", h.status().name());
        o.put("createdAt", h.createdAt().toString());
        putInstant(o, "startedAt", h.startedAt());
        putInstant(o, "finishedAt", h.finishedAt());
        if (h.currentStep() != null) o.put("currentStep", h.currentStep());
        o.put("stepsDone", h.stepsDone());
        if (h.summary() != null) o.put("summary", h.summary());
        if (h.error() != null) o.put("error", h.error());
        try {
            AtomicFile.writeString(fileOf(h.id()), JsonUtils.stringify(o));
        } catch (IOException e) {
            throw new IllegalStateException("写入 run " + h.id() + " 失败：" + e.getMessage(), e);
        }
    }

    private static void putInstant(JsonObject o, String key, Instant v) {
        if (v != null) o.put(key, v.toString());
    }

    /** 读一条；不存在或读坏了都返回空（WARN 留痕，但不影响列表）。 */
    private Optional<RunHandle> read(Path file) {
        if (!Files.isRegularFile(file)) return Optional.empty();
        try {
            JsonObject o = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (o == null) return Optional.empty();
            var handle = new RunHandle(
                RunId.of(o.getString("id")),
                o.getString("kind"),
                o.getString("accountId"),
                o.getString("title"),
                RunStatus.valueOf(o.getString("status")),
                Instant.parse(o.getString("createdAt")),
                parseInstant(o.getString("startedAt")),
                parseInstant(o.getString("finishedAt")),
                o.getString("currentStep"),
                o.getInt("stepsDone") == null ? 0 : o.getInt("stepsDone"),
                o.getString("summary"),
                o.getString("error"));
            return Optional.of(handle);
        } catch (Exception e) {
            // 坏记录：跳过并留痕。这里**不能抛** —— 一条坏文件不该让界面上的 run 列表整体消失
            LOG.warn("[run] 读取 {} 失败（已跳过）：{}", file.getFileName(), e.toString());
            return Optional.empty();
        }
    }

    private static Instant parseInstant(String raw) {
        return raw == null || raw.isBlank() ? null : Instant.parse(raw);
    }

    private RunHandle require(RunId id) {
        return get(id).orElseThrow(() -> new IllegalArgumentException("没有这个 run：" + id));
    }

    private List<Path> listFiles() {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".json")).toList();
        } catch (IOException e) {
            LOG.warn("[run] 列目录失败 {}：{}", dir, e.getMessage());
            return List.of();
        }
    }
}
