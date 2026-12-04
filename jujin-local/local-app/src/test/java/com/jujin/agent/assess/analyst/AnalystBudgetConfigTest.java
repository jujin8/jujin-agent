package com.jujin.agent.assess.analyst;

import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分析师预算：只能由容器启动钩子从 SymbolSource 写入，static 初始化不读环境。
 *
 * <p>这条测试钉住三件事：配置链能改它、非法值退回默认、低于下限被夹住。
 */
class AnalystBudgetConfigTest {

    @AfterEach
    void reset() {
        AnalystBudgetConfig.reset();
    }

    private static SymbolSource source(String raw) {
        return SymbolSource.of(new CoercerDefault(),
            SymbolProvider.of(() -> Map.of(AnalystBudgetConfig.KEY, raw), 0));
    }

    @Test
    void resolvesFromTheSameSymbolChain() {
        AnalystBudgetConfig.configure(source("123"));
        assertEquals(123, AnalystBudgetConfig.seconds());
    }

    @Test
    void invalidValueFallsBackToDefault() {
        AnalystBudgetConfig.configure(source("not-a-number"));
        assertEquals(AnalystBudgetConfig.DEFAULT_SECONDS, AnalystBudgetConfig.seconds());
    }

    @Test
    void belowMinimumIsClamped() {
        AnalystBudgetConfig.configure(source("1"));
        assertEquals(AnalystBudgetConfig.MIN_SECONDS, AnalystBudgetConfig.seconds());
    }

    @Test
    void missingOrNullUsesDefault() {
        AnalystBudgetConfig.configure(null);
        assertEquals(AnalystBudgetConfig.DEFAULT_SECONDS, AnalystBudgetConfig.seconds());
        AnalystBudgetConfig.configure(SymbolSource.of(new CoercerDefault()));
        assertEquals(AnalystBudgetConfig.DEFAULT_SECONDS, AnalystBudgetConfig.seconds());
    }
}
