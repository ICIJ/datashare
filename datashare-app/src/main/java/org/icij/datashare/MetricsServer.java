package org.icij.datashare;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.icij.datashare.mode.CommonMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Optional;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Serves the Prometheus registry on {@code /metrics}, on a port of its own rather than on the application server.
 *
 * Task workers have no application server, so this is the only way to scrape them. A dedicated port also keeps
 * the metrics out of the public ingress and away from the application thread pool, which a scrape must not wait
 * for when the application is saturated. The endpoint is not authenticated: restricting who can reach the port
 * is left to the network layer.
 */
public class MetricsServer implements Closeable {
    private static final Logger LOGGER = LoggerFactory.getLogger(MetricsServer.class);
    static final String PROMETHEUS_TEXT_FORMAT = "text/plain;version=0.0.4;charset=utf-8";
    private static final String METRICS_PATH = "/metrics";
    private final HttpServer server;
    private final PrometheusMeterRegistry registry;

    private MetricsServer(HttpServer server, PrometheusMeterRegistry registry) {
        this.server = server;
        this.registry = registry;
    }

    /** Starts the server on the mode's metrics port and closes it with the mode, when a metrics port is set. */
    static void startIfConfigured(CommonMode mode) throws IOException {
        Optional<Integer> metricsPort = mode.getMetricsPort();
        if (metricsPort.isEmpty()) {
            return;
        }
        String host = WebApp.resolveBindHost(mode);
        LOGGER.info("binding metrics server to {}:{}", host, metricsPort.get());
        mode.addCloseable(start(mode.get(PrometheusMeterRegistry.class), host, metricsPort.get()));
    }

    static MetricsServer start(PrometheusMeterRegistry registry, String host, int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        MetricsServer metricsServer = new MetricsServer(server, registry);
        server.createContext(METRICS_PATH, metricsServer::sendMetrics);
        server.start();
        return metricsServer;
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void sendMetrics(HttpExchange exchange) throws IOException {
        byte[] body = registry.scrape().getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", PROMETHEUS_TEXT_FORMAT);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream responseBody = exchange.getResponseBody()) {
            responseBody.write(body);
        }
    }
}
