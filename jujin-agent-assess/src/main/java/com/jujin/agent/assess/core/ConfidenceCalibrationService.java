package com.jujin.agent.assess.core;

import com.jujin.agent.judgment.ConfidenceCalibrator;
import com.jujin.agent.storage.port.DecisionHistoryPort;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * PM 置信度的**运行时校准**。
 *
 * <p>原始 confidence 是模型自评；这里用同账户、同风格、真实诊断的历史回填记录
 * 拟合 {@link ConfidenceCalibrator}，只对方向性决策做校准。HOLD 没有可证伪方向，
 * 不参与历史校准，也不在输出上改它的置信度。
 */
public final class ConfidenceCalibrationService {

    /** 原始值、校准值、是否实际校准、参与拟合的方向样本数。 */
    public record Result(int raw, int calibrated, boolean applied, int samples) { }

    private final DecisionHistoryPort history;

    @Inject
    public ConfidenceCalibrationService(DecisionHistoryPort history) {
        this.history = history;
    }

    /** 测试/离线场景：不提供历史，永远原样返回。 */
    public ConfidenceCalibrationService() {
        this(null);
    }

    public Result calibrate(String accountId, String styleId, String decision, int raw) {
        int bounded = Math.max(0, Math.min(100, raw));
        String action = decision == null ? "HOLD" : decision.toUpperCase(java.util.Locale.ROOT);
        if (history == null || accountId == null || accountId.isBlank()
            || bounded == 0 || "HOLD".equals(action)) {
            return new Result(bounded, bounded, false, 0);
        }
        try {
            var records = history.recentDecisions(accountId, styleId, "diagnosis",
                DecisionHistoryPort.MAX_ROWS);
            var calibration = ConfidenceCalibrator.fit(records);
            if (!calibration.applicable()) {
                return new Result(bounded, bounded, false, calibration.samples());
            }
            int calibrated = (int) Math.round(calibration.calibrate(bounded / 100.0) * 100);
            calibrated = Math.max(0, Math.min(100, calibrated));
            return new Result(bounded, calibrated, true, calibration.samples());
        } catch (RuntimeException e) {
            return new Result(bounded, bounded, false, 0);
        }
    }

    public static Result uncalibrated(int raw) {
        int bounded = Math.max(0, Math.min(100, raw));
        return new Result(bounded, bounded, false, 0);
    }
}
