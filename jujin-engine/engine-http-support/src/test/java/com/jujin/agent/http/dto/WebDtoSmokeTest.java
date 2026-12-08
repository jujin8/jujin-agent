package com.jujin.agent.http.dto;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 所有 Web DTO 的构造/JSON 冒烟：字段形状可序列化，空列表不会 NPE。 */
class WebDtoSmokeTest {

    private static final List<Class<?>> DTO_TYPES = List.of(
        ContentViews.class, PlaybookViews.class, MemoryViews.class, SessionViews.class,
        MarketViews.class, CatalogViews.class, QuantViews.class, PmViews.class,
        CommandViews.class, ScheduleViews.class, ConfigViews.class, SearchViews.class,
        DataOpsViews.class, AnalysisViews.class, MetricsViews.class, MonitorViews.class,
        MaintenanceViews.class
    );

    @Test
    void everyDtoRecordCanBeConstructedAndSerialized() throws Exception {
        int count = 0;
        for (Class<?> type : DTO_TYPES) {
            for (Class<?> nested : type.getDeclaredClasses()) {
                if (!nested.isRecord()) continue;
                RecordComponent[] components = nested.getRecordComponents();
                Object[] args = new Object[components.length];
                Class<?>[] parameterTypes = new Class<?>[components.length];
                for (int i = 0; i < components.length; i++) {
                    parameterTypes[i] = components[i].getType();
                    args[i] = defaultValue(components[i].getType());
                }
                Constructor<?> ctor = nested.getDeclaredConstructor(parameterTypes);
                ctor.setAccessible(true);
                Object value = ctor.newInstance(args);
                assertNotNull(JsonUtils.toJson(value));
                count++;
            }
        }
        assertTrue(count >= 50, "DTO record 数量异常: " + count);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        if (type == BigDecimal.class) return BigDecimal.ZERO;
        if (List.class.isAssignableFrom(type)) return new ArrayList<>();
        return null;
    }
}
