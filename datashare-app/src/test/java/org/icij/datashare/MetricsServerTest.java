package org.icij.datashare;

import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import net.codestory.rest.FluentRestTest;
import org.icij.datashare.session.AllowedNetworks;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import java.io.IOException;
import java.net.ConnectException;
import java.util.Map;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.cli.DatashareCliOptions.STATUS_ALLOWED_NETS_OPT;
import static org.junit.Assert.assertThrows;

public class MetricsServerTest implements FluentRestTest {
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private MetricsServer server;

    @Override
    public int port() {
        return server.port();
    }

    @Before
    public void setUp() throws IOException {
        server = MetricsServer.start(registry, "localhost", 0, new AllowedNetworks(new PropertiesProvider()));
    }

    @After
    public void tearDown() {
        server.close();
    }

    @Test(timeout = 10000)
    public void test_get_metrics_returns_the_registry_content() {
        registry.counter("datashare_test_events").increment(3);
        get("/metrics").should().respond(200).contain("datashare_test_events_total 3.0");
    }

    @Test(timeout = 10000)
    public void test_get_metrics_is_served_in_the_prometheus_text_format() {
        get("/metrics").should().haveHeader("Content-Type", "text/plain;version=0.0.4;charset=utf-8");
    }

    @Test(timeout = 10000)
    public void test_get_metrics_reflects_the_registry_at_each_scrape() {
        registry.counter("datashare_test_events").increment();
        get("/metrics").should().contain("datashare_test_events_total 1.0");

        registry.counter("datashare_test_events").increment();
        get("/metrics").should().contain("datashare_test_events_total 2.0");
    }

    @Test(timeout = 10000)
    public void test_get_metrics_is_forbidden_from_outside_the_allowed_networks() throws IOException {
        server.close();
        server = MetricsServer.start(registry, "localhost", 0, allowedNetworksExcludingLocalhost());

        get("/metrics").should().respond(403);
    }

    @Test(timeout = 10000)
    public void test_closed_server_stops_listening() {
        server.close();

        RuntimeException scrapeFailure = assertThrows(RuntimeException.class, () -> get("/metrics").response());
        assertThat(scrapeFailure.getCause()).isInstanceOf(ConnectException.class);
    }

    private static AllowedNetworks allowedNetworksExcludingLocalhost() {
        return new AllowedNetworks(new PropertiesProvider(Map.of(STATUS_ALLOWED_NETS_OPT, "10.0.0.0/8")));
    }
}
