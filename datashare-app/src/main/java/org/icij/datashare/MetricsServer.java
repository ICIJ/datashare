package org.icij.datashare;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.icij.datashare.mode.CommonMode;
import org.icij.datashare.session.AllowedNetworks;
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
 * The endpoint is not authenticated: restricting who can reach the port is left to the network layer, and requires
 * the caller to be part of the allowed network set from the option {@link org.icij.datashare.cli.DatashareCliOptions#STATUS_ALLOWED_NETS_OPT}
 */
public class MetricsServer implements Closeable {
    private static final Logger LOGGER = LoggerFactory.getLogger(MetricsServer.class);
    static final String PROMETHEUS_TEXT_FORMAT = "text/plain;version=0.0.4;charset=utf-8";
    private static final String METRICS_PATH = "/metrics";
    private static final int FORBIDDEN = 403;
    private static final int NO_RESPONSE_BODY = -1;
    private final HttpServer server;
    private final PrometheusMeterRegistry registry;
    private final AllowedNetworks allowedNetworks;

    private MetricsServer(HttpServer server, PrometheusMeterRegistry registry, AllowedNetworks allowedNetworks) {
        this.server = server;
        this.registry = registry;
        this.allowedNetworks = allowedNetworks;
    }

    /** Starts the server on the mode's metrics port and closes it with the mode, when a metrics port is set. */
    static void startIfConfigured(CommonMode mode) throws IOException {
        Optional<Integer> metricsPort = mode.getMetricsPort();
        if (metricsPort.isEmpty()) {
            return;
        }
        String host = WebApp.resolveBindHost(mode);
        AllowedNetworks allowedNetworks = new AllowedNetworks(mode.get(PropertiesProvider.class));
        mode.addCloseable(start(mode.get(PrometheusMeterRegistry.class), host, metricsPort.get(), allowedNetworks));
    }

    static MetricsServer start(PrometheusMeterRegistry registry, String host, int port,
                               AllowedNetworks allowedNetworks) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        MetricsServer metricsServer = new MetricsServer(server, registry, allowedNetworks);
        server.createContext(METRICS_PATH, metricsServer::handleScrape);
        LOGGER.info("binding metrics server to {}:{}, accepting requests from {}", host, port,
                    allowedNetworks.asCidrBlocks());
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

    private void handleScrape(HttpExchange exchange) throws IOException {
        if (!isFromAllowedNetwork(exchange)) {
            rejectScrape(exchange);
            return;
        }
        sendMetrics(exchange);
    }

    private boolean isFromAllowedNetwork(HttpExchange exchange) {
        return allowedNetworks.isAllowed(exchange.getRemoteAddress().getAddress());
    }

    // The exchange must be closed even without a body, otherwise the scraper waits on the connection until it times out.
    private void rejectScrape(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(FORBIDDEN, NO_RESPONSE_BODY);
        exchange.close();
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
