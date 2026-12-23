package org.icij.datashare;

import org.icij.datashare.asynctasks.TaskAlreadyExists;
import org.icij.datashare.asynctasks.TaskManager;
import org.icij.datashare.batch.BatchSearch;
import org.icij.datashare.batch.BatchSearchRecord;
import org.icij.datashare.batch.BatchSearchRepository;
import org.icij.datashare.cli.Mode;
import org.icij.datashare.mode.CommonMode;
import org.icij.datashare.project.admin.ProjectAdminService;
import org.icij.datashare.tasks.BatchDownloadCleaner;
import org.icij.datashare.tasks.BatchSearchRunner;
import org.icij.datashare.utils.WebBrowserUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import static java.lang.Boolean.parseBoolean;
import static java.lang.Integer.parseInt;
import static org.icij.datashare.cli.DatashareCliOptions.BROWSER_OPEN_LINK_OPT;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_MAX_HTTP_BODY_SIZE;
import static org.icij.datashare.cli.DatashareCliOptions.MAX_HTTP_BODY_SIZE_OPT;

public class WebApp {
    private static final Logger LOGGER = LoggerFactory.getLogger(WebApp.class);

    static String resolveBindHost(CommonMode mode) {
        String host = mode.properties().getProperty(PropertiesProvider.BIND_HOST_OPT);
        if (host == null) {
            host = Mode.valueOf(mode.properties().getProperty("mode")).isLocal() ? "localhost" : "0.0.0.0";
        }
        return host;
    }

    static long maxHttpBodySize(Properties properties) {
        String value = properties.getProperty(MAX_HTTP_BODY_SIZE_OPT);
        if (value == null) {
            return DEFAULT_MAX_HTTP_BODY_SIZE;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException invalidValue) {
            throw new InvalidMaxHttpBodySizeException(value, invalidValue);
        }
    }

    static void start(CommonMode mode) throws Exception {
        long maxBodyBytes = maxHttpBodySize(mode.properties());
        // Workers start before the HTTP server binds, so a WorkflowRegistrationException aborts startup instead
        // of leaving a server that looks healthy but never requeues pending batch searches.
        if (mode.shouldRunWorker()) {
            mode.runWorkers();
        }

        if (backfillsAtStartup(Mode.valueOf(mode.properties().getProperty("mode")))) {
            backfillWideAdminInventories(mode.get(ProjectAdminService.class));
        }

        String host = resolveBindHost(mode);
        warnIfNotLocalhost(host, mode);
        int port = parseInt(mode.properties().getProperty(PropertiesProvider.TCP_LISTEN_PORT_OPT));
        LOGGER.info("binding HTTP server to {}:{}", host, port);
        new BindableWebServer(host, maxBodyBytes).withThreadCount(10).withSelectThreads(2).withWebSocketThreads(1)
                                                 .configure(mode.createWebConfiguration()).start(port);
        MetricsServer.startIfConfigured(mode);

        ScheduledExecutorService cleanupScheduler =
                BatchDownloadApp.scheduleCleanup(mode.get(BatchDownloadCleaner.class));
        mode.addCloseable(() -> {
            cleanupScheduler.shutdown();
            try {
                cleanupScheduler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        boolean shouldOpenBrowser = parseBoolean(mode.properties().getProperty(BROWSER_OPEN_LINK_OPT));
        WebBrowserUtils.openBrowser(port, shouldOpenBrowser);

        requeueDatabaseBatchSearches(mode.get(BatchSearchRepository.class), mode.get(TaskManager.class));
    }

    // Only the server: NER also runs a web server, and would rewrite user rows and Casbin roles at the
    // same time as the server replicas.
    static boolean backfillsAtStartup(Mode mode) {
        return mode == Mode.SERVER;
    }

    // Admins granted before the wide-role inventory sync existed only list their former project
    // grants. A failure here must not keep the server down: those admins keep their old list.
    private static void backfillWideAdminInventories(ProjectAdminService projectAdminService) {
        try {
            projectAdminService.backfillWideAdminInventories();
        } catch (RuntimeException e) {
            LOGGER.error("cannot backfill wide admins' project inventories", e);
        }
    }

    private static void warnIfNotLocalhost(String host, CommonMode mode) {
        if (Mode.valueOf(mode.properties().getProperty("mode")).isLocal() &&
            ("0.0.0.0".equals(host) || "[::]".equals(host))) {
            LOGGER.warn("Binding to 0.0.0.0 or [::] can expose datashare to the entire local network " +
                        "accessible from outside this computer");
        }
    }

    private static void requeueDatabaseBatchSearches(BatchSearchRepository repository, TaskManager taskManager) throws
            IOException {
        for (String batchSearchUuid : repository.getQueued()) {
            BatchSearch batchSearch = repository.get(batchSearchUuid);
            try {
                taskManager.startTask(batchSearchUuid, BatchSearchRunner.class, batchSearch.user,
                                      Map.of("batchRecord", new BatchSearchRecord(batchSearch)));
            } catch (TaskAlreadyExists e) {
                LOGGER.info("ignoring already started task <{}>", batchSearchUuid);
            }
        }
    }
}
