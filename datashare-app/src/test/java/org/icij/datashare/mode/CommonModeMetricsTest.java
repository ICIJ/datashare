package org.icij.datashare.mode;

import com.google.inject.ConfigurationException;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import net.codestory.http.routes.Routes;
import org.icij.datashare.asyncsearch.SearchMetricsFilter;
import org.junit.Test;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.EnvUtils.resolveUri;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Metrics, and the Prometheus registry behind them, only exist when a metrics port is configured. */
public class CommonModeMetricsTest {
    @Test
    public void test_metrics_port_is_empty_by_default() {
        assertThat(localMode(new HashMap<>()).getMetricsPort()).isEqualTo(Optional.empty());
    }

    @Test
    public void test_metrics_port_is_read_from_the_properties() {
        assertThat(localMode(Map.of("metricsPort", "9091")).getMetricsPort()).isEqualTo(Optional.of(9091));
    }

    @Test
    public void test_registry_is_not_bound_without_a_metrics_port() {
        CommonMode mode = localMode(new HashMap<>());

        assertThrows(ConfigurationException.class, () -> mode.get(PrometheusMeterRegistry.class));
    }

    @Test
    public void test_registry_is_a_singleton_when_a_metrics_port_is_set() {
        CommonMode mode = localMode(Map.of("metricsPort", "9091"));

        assertThat(mode.get(PrometheusMeterRegistry.class)).isSameAs(mode.get(PrometheusMeterRegistry.class));
    }

    @Test
    public void test_search_metrics_filter_is_installed_once_when_a_metrics_port_is_set() {
        assertSearchMetricsFilters(localMode(Map.of("metricsPort", "9091")), 1);
    }

    @Test
    public void test_search_metrics_filter_is_not_installed_without_a_metrics_port() {
        assertSearchMetricsFilters(localMode(new HashMap<>()), 0);
    }

    private static void assertSearchMetricsFilters(CommonMode mode, int expected) {
        Routes routes = mock(Routes.class, RETURNS_SELF);

        mode.createWebConfiguration().configure(routes);

        verify(routes, times(expected)).filter(any(SearchMetricsFilter.class));
    }

    private static CommonMode localMode(Map<String, String> extraProperties) {
        Map<String, Object> properties = new HashMap<>(Map.of(
                "mode", "LOCAL",
                "dataDir", CommonModeMetricsTest.class.getResource("/data").getPath(),
                "extensionsDir", CommonModeMetricsTest.class.getResource("/extensions").getPath(),
                "pluginsDir", CommonModeMetricsTest.class.getResource("/plugins").getPath(),
                "redisAddress", resolveUri("redis", "redis://redis:6379"),
                "elasticsearchAddress", resolveUri("elasticsearch", "http://elasticsearch:9200"),
                "messageBusAddress", "amqp://admin:s3cret@rabbitmq:5672"));
        properties.putAll(extraProperties);
        return CommonMode.create(properties);
    }
}
