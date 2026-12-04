package com.jujin.agent.app.setup;

import com.jujin.agent.assess.llm.LlmClientDefault;
import com.jujin.agent.assess.llm.LlmCredentialSource;
import com.jujin.agent.assess.llm.LlmEndpoint;
import com.jujin.agent.assess.llm.LlmHealth;
import com.jujin.agent.assess.llm.LlmHealthProbe;
import com.jujin.agent.assess.llm.LlmSettingsSource;
import com.jujin.agent.assess.llm.LlmTier;
import com.jujin.agent.runtime.config.LocalProfile;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.agent.storage.secret.AccountSecretKeys;
import com.jujin.agent.storage.secret.AccountSecretRepository;
import com.jujin.agent.local.web.dto.SetupViews;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 单机首启状态 —— 把“能不能聊天”和“网关/数据现在怎么样”分开回答。
 *
 * <p><b>聊天门禁只认 key</b>：{@code configured} 与 {@code LlmGateFilter} 用同一个
 * {@link LlmCredentialSource}，健康/验证失败只进 {@code attention}，不改变
 * {@code setupRequired}。这样一次网络抖动不会让前端把用户挡在对话外。
 *
 * <p>状态读取默认**零网络**：health 只读 {@link LlmHealthProbe#peek}，只有
 * {@code probe=true} 才调用 3s 的 {@code /models}。回填/行情摘要各自缓存，
 * 不调用全市场 readiness 扫描。
 */
public final class SetupStatusService {

    private static final Logger LOG = LoggerFactory.getLogger(SetupStatusService.class);
    private static final long BACKFILL_TTL_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long QUOTE_TTL_NANOS = Duration.ofSeconds(60).toNanos();

    private final LlmCredentialSource credentials;
    private final LlmSettingsSource settings;
    private final LlmHealthProbe healthProbe;
    private final AccountSecretRepository secrets;
    private final SetupVerificationCache verification;
    private final BackfillStatusSource backfill;
    private final StockIndexSize stockIndex;
    private final DataCoveragePort coverage;

    private volatile CachedBackfill cachedBackfill;
    private volatile CachedQuote cachedQuote;

    @Inject
    public SetupStatusService(LlmCredentialSource credentials,
                              LlmSettingsSource settings,
                              LlmHealthProbe healthProbe,
                              AccountSecretRepository secrets,
                              SetupVerificationCache verification,
                              BackfillStatusSource backfill,
                              StockIndexSize stockIndex,
                              DataCoveragePort coverage) {
        this.credentials = credentials;
        this.settings = settings;
        this.healthProbe = healthProbe;
        this.secrets = secrets;
        this.verification = verification;
        this.backfill = backfill;
        this.stockIndex = stockIndex;
        this.coverage = coverage;
    }

    public SetupViews.Status status(String accountId, boolean probe) {
        String account = accountId == null ? "" : accountId;
        String key = credentials.resolve(account);
        boolean configured = key != null && !key.isBlank();

        LlmEndpoint fast = endpoint(account, LlmTier.FAST);
        LlmEndpoint deep = endpoint(account, LlmTier.DEEP);
        LlmHealth health = probe ? healthProbe.check(account) : healthProbe.peek(account);
        if (health == null) {
            health = new LlmHealth(LlmHealth.Status.UNKNOWN, 0, 0, "尚未探测");
        }

        Map<String, Boolean> verified = verified(account, fast, deep, key);
        boolean allVerified = Boolean.TRUE.equals(verified.get("fast"))
            && Boolean.TRUE.equals(verified.get("deep"));
        String attention = attention(configured, health, allVerified);
        String nextStep = !configured ? "CONFIGURE_LLM"
            : allVerified ? "READY" : "VERIFY_LLM";

        return new SetupViews.Status(
            true,
            LocalProfile.isCloud() ? "cloud" : "local",
            account,
            new SetupViews.Llm(
                configured,
                keySource(account, configured),
                fast.baseUrl(),
                fast.backupUrl() != null && !fast.backupUrl().isBlank(),
                fast.model(),
                deep.model(),
                new SetupViews.Health(health.status().name(), health.latencyMs(), health.detail()),
                verified,
                attention),
            data(),
            !configured,
            nextStep);
    }

    private LlmEndpoint endpoint(String account, LlmTier tier) {
        try {
            return settings.resolve(account, tier);
        } catch (RuntimeException e) {
            LOG.warn("[setup] 读取账户模型配置失败 account={} tier={}：{}",
                account, tier, e.getMessage());
            return new LlmEndpoint(LlmClientDefault.DEFAULT_BASE_URL, null,
                tier == LlmTier.FAST
                    ? LlmClientDefault.DEFAULT_FAST_MODEL
                    : LlmClientDefault.DEFAULT_DEEP_MODEL);
        }
    }

    private String keySource(String account, boolean configured) {
        if (!configured) return "missing";
        try {
            Optional<String> own = account == null || account.isBlank()
                ? Optional.empty()
                : secrets.find(account, AccountSecretKeys.LLM_API_KEY);
            if (own.isPresent() && !own.get().isBlank()) return "account";
        } catch (RuntimeException e) {
            LOG.warn("[setup] 读取账户密钥来源失败 account={}：{}", account, e.getMessage());
        }
        return "global";
    }

    private Map<String, Boolean> verified(String account, LlmEndpoint fast, LlmEndpoint deep,
                                          String key) {
        Map<String, Boolean> raw = verification.verified(account, fast.baseUrl(),
            fast.model(), deep.model(), key);
        var out = new LinkedHashMap<String, Boolean>();
        out.put("fast", Boolean.TRUE.equals(raw.get("fast")));
        out.put("deep", Boolean.TRUE.equals(raw.get("deep")));
        return Map.copyOf(out);
    }

    private static String attention(boolean configured, LlmHealth health, boolean allVerified) {
        if (!configured) return "unverified";
        return switch (health.status()) {
            case INVALID_KEY -> "invalid_key";
            case INSUFFICIENT_BALANCE -> "insufficient_balance";
            case RATE_LIMITED -> "rate_limited";
            case UNREACHABLE -> "unreachable";
            case UNKNOWN -> allVerified ? "none" : "unverified";
            case READY, UNSUPPORTED -> allVerified ? "none" : "unverified";
            case MISSING_KEY -> "unverified";
        };
    }

    private SetupViews.Data data() {
        return new SetupViews.Data(backfill(), quote(), stockIndexCodes());
    }

    private SetupViews.Backfill backfill() {
        long now = System.nanoTime();
        var cached = cachedBackfill;
        if (cached != null && now - cached.atNanos() < BACKFILL_TTL_NANOS) {
            return cached.view;
        }
        BackfillStatusSource.Snapshot s;
        try {
            s = backfill.snapshot();
        } catch (RuntimeException e) {
            LOG.warn("[setup] 读取回填进度失败：{}", e.getMessage());
            s = BackfillStatusSource.Snapshot.idle();
        }
        if (s == null) s = BackfillStatusSource.Snapshot.idle();
        var view = new SetupViews.Backfill(s.status(), s.running(), s.percent(),
            s.currentWindow(), s.updatedAt());
        cachedBackfill = new CachedBackfill(view, now);
        return view;
    }

    private SetupViews.Quote quote() {
        long now = System.nanoTime();
        var cached = cachedQuote;
        if (cached != null && now - cached.atNanos() < QUOTE_TTL_NANOS) {
            return cached.view;
        }
        long codes = 0;
        String latest = null;
        try {
            var c = coverage.coverage(DataCoveragePort.Dataset.QUOTE);
            if (c != null) {
                codes = c.codes();
                latest = c.latest() == null ? null : c.latest().toString();
            }
        } catch (RuntimeException e) {
            LOG.warn("[setup] 读取行情覆盖失败：{}", e.getMessage());
        }
        var view = new SetupViews.Quote(codes, latest);
        cachedQuote = new CachedQuote(view, now);
        return view;
    }

    private int stockIndexCodes() {
        try {
            return Math.max(0, stockIndex.size());
        } catch (RuntimeException e) {
            LOG.warn("[setup] 读取股票列表规模失败：{}", e.getMessage());
            return 0;
        }
    }

    private record CachedBackfill(SetupViews.Backfill view, long atNanos) {}

    private record CachedQuote(SetupViews.Quote view, long atNanos) {}
}
