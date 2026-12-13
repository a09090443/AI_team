package com.zipe.aiteam.monitor;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class MonitorSettingsTest {
    @Test void disabledByDefaultLeavesArgumentsUntouched() {
        String[] args = {"--foo=bar"};
        assertThat(MonitorSettings.apply(args, Map.<String, String>of()::get)).isSameAs(args);
        assertThat(MonitorSettings.apply(args, Map.of(MonitorSettings.ENABLED, "false")::get)).isSameAs(args);
    }

    @Test void enabledSwitchesToServletBoundToLoopback() {
        String[] result = MonitorSettings.apply(new String[]{"--foo=bar"},
                Map.of(MonitorSettings.ENABLED, "true", MonitorSettings.PORT, "9090")::get);
        assertThat(result).containsExactly("--foo=bar", "--spring.main.web-application-type=servlet",
                "--server.address=127.0.0.1", "--server.port=9090");
        assertThat(MonitorSettings.apply(new String[0], Map.of(MonitorSettings.ENABLED, "TRUE")::get))
                .contains("--server.port=" + MonitorSettings.DEFAULT_PORT);
    }

    @Test void rejectsInvalidPorts() {
        for (String port : new String[]{"80", "70000", "abc", "8787;"})
            assertThatThrownBy(() -> MonitorSettings.port(Map.of(MonitorSettings.PORT, port)::get))
                    .isInstanceOf(IllegalArgumentException.class);
    }

    /** 未開啟時 web-application-type=none，這些 bean 一個都不載入。 */
    @Test void everyWebBeanIsConditionalOnWebApplication() {
        for (Class<?> type : new Class<?>[]{MonitorController.class, MonitorQueries.class, MonitorStream.class, LoopbackOnlyFilter.class})
            assertThat(type.isAnnotationPresent(ConditionalOnWebApplication.class)).as(type.getSimpleName()).isTrue();
    }

    @Test void loopbackCheckAcceptsOnlyLiteralLoopbackAddresses() {
        assertThat(LoopbackOnlyFilter.loopback("127.0.0.1")).isTrue();
        assertThat(LoopbackOnlyFilter.loopback("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(LoopbackOnlyFilter.loopback("::1")).isTrue();
        assertThat(LoopbackOnlyFilter.loopback("10.0.0.5")).isFalse();
        assertThat(LoopbackOnlyFilter.loopback("localhost")).isFalse();
        assertThat(LoopbackOnlyFilter.loopback("")).isFalse();
        assertThat(LoopbackOnlyFilter.loopback(null)).isFalse();
    }
}
