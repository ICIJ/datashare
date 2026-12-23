package org.icij.datashare.cli.command;

import org.icij.datashare.cli.DatashareCli;
import org.junit.Test;
import picocli.CommandLine;

import java.util.Properties;

import static org.fest.assertions.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_PARALLELISM;

/**
 * These tests verify that the new picocli subcommand path produces
 * the same key properties as the legacy jopt-simple path for equivalent
 * invocations.
 */
public class RetroCompatibilityTest {

    private Properties parseLegacy(String... args) {
        DatashareCli cli = new DatashareCli();
        cli.parseArguments(args);
        return cli.properties;
    }

    private Properties parseNew(String... args) {
        DatashareCommand cmd = new DatashareCommand();
        CommandLine commandLine = new CommandLine(cmd);
        commandLine.setOverwrittenOptionsAllowed(true);
        commandLine.setCaseInsensitiveEnumValuesAllowed(true);
        commandLine.setExecutionStrategy(parseResult -> {
            CommandLine.ParseResult sub = parseResult;
            while (sub.hasSubcommand()) {
                sub = sub.subcommand();
            }
            Object userObject = sub.commandSpec().userObject();
            if (userObject instanceof DatashareSubcommand) {
                cmd.setExecutedSubcommand((DatashareSubcommand) userObject);
            }
            return new CommandLine.RunLast().execute(parseResult);
        });
        DatashareCommand.applySettingsDefaults(commandLine, args);
        commandLine.execute(args);
        return cmd.collectProperties();
    }

    private void parseNewStrict(String... args) {
        new CommandLine(new DatashareCommand()).parseArgs(args);
    }

    /**
     * Verifies that two property sets agree on a specific key.
     */
    private void assertPropertyEqual(Properties legacy, Properties picocli, String key) {
        assertThat(picocli.getProperty(key))
                .as("Property '" + key + "' should be the same in both paths")
                .isEqualTo(legacy.getProperty(key));
    }

    @Test
    public void test_parity_mode_local() {
        Properties legacy = parseLegacy("--mode=LOCAL");
        Properties picocli = parseNew("app", "start", "--mode", "local");
        assertPropertyEqual(legacy, picocli, "mode");
    }

    @Test
    public void test_parity_mode_server() {
        Properties legacy = parseLegacy("--mode=SERVER");
        Properties picocli = parseNew("app", "start", "--mode", "server");
        assertPropertyEqual(legacy, picocli, "mode");
    }

    @Test
    public void test_parity_mode_embedded() {
        Properties legacy = parseLegacy("--mode=EMBEDDED");
        Properties picocli = parseNew("app", "start", "--mode", "embedded");
        assertPropertyEqual(legacy, picocli, "mode");
    }

    @Test
    public void test_parity_mode_ner() {
        Properties legacy = parseLegacy("--mode=NER");
        Properties picocli = parseNew("app", "start", "--mode", "ner");
        assertPropertyEqual(legacy, picocli, "mode");
    }

    @Test
    public void test_parity_mode_task_worker() {
        Properties legacy = parseLegacy("--mode=TASK_WORKER");
        Properties picocli = parseNew("worker", "run");
        assertPropertyEqual(legacy, picocli, "mode");
    }

    @Test
    public void test_parity_mode_cli_with_stages() {
        Properties legacy = parseLegacy("--mode=CLI", "--stages=SCAN,INDEX");
        Properties picocli = parseNew("stage", "run", "--stages", "SCAN,INDEX");
        assertPropertyEqual(legacy, picocli, "mode");
        assertPropertyEqual(legacy, picocli, "stages");
    }

    @Test
    public void test_parity_allow_insecure_addon_url_install() {
        // absent by default in both paths, so a DS_DOCKER_* env var is not overridden by the CLI properties
        assertThat(parseLegacy("").containsKey("allowInsecureAddonUrlInstall")).isFalse();
        assertThat(parseNew("app", "start").containsKey("allowInsecureAddonUrlInstall")).isFalse();

        Properties legacy = parseLegacy("--allowInsecureAddonUrlInstall=true");
        assertThat(legacy.getProperty("allowInsecureAddonUrlInstall")).isEqualTo("true");
        assertPropertyEqual(legacy, parseNew("app", "start", "--allowInsecureAddonUrlInstall"),
                            "allowInsecureAddonUrlInstall");
    }

    @Test
    public void test_parity_experimental() {
        assertThat(parseLegacy("").containsKey("experimental")).isFalse();
        assertThat(parseNew("app", "start").containsKey("experimental")).isFalse();

        Properties legacy = parseLegacy("--experimental=true");
        assertThat(legacy.getProperty("experimental")).isEqualTo("true");
        assertPropertyEqual(legacy, parseNew("app", "start", "--experimental"), "experimental");
    }

    @Test
    public void test_parity_experimental_false() {
        Properties legacy = parseLegacy("--experimental=false");
        assertThat(legacy.getProperty("experimental")).isEqualTo("false");
        assertPropertyEqual(legacy, parseNew("app", "start", "--experimental=false"), "experimental");
    }

    @Test
    public void test_experimental_accepted_launch_forms() {
        assertThat(parseLegacy("--experimental", "true").getProperty("experimental")).isEqualTo("true");
        assertThat(parseLegacy("--experimental=true").getProperty("experimental")).isEqualTo("true");
        assertThat(parseNew("app", "start", "--experimental").getProperty("experimental")).isEqualTo("true");
        assertThat(parseNew("app", "start", "--experimental=true").getProperty("experimental")).isEqualTo("true");
    }

    @Test
    public void test_experimental_space_separated_value_fails_on_app_start() {
        assertThrows(CommandLine.UnmatchedArgumentException.class,
                () -> parseNewStrict("app", "start", "--experimental", "true"));
    }

    @Test
    public void test_parity_metrics_port_is_unset_by_default() {
        assertThat(parseLegacy("").containsKey("metricsPort")).isFalse();
        assertThat(parseNew("app", "start").containsKey("metricsPort")).isFalse();
        assertThat(parseNew("worker", "run").containsKey("metricsPort")).isFalse();
    }

    @Test
    public void test_parity_metrics_port_app_start() {
        Properties legacy = parseLegacy("--metricsPort", "9091");
        assertThat(legacy.getProperty("metricsPort")).isEqualTo("9091");
        assertPropertyEqual(legacy, parseNew("app", "start", "--metricsPort", "9091"), "metricsPort");
    }

    @Test
    public void test_parity_metrics_port_worker_run() {
        Properties legacy = parseLegacy("--metricsPort", "9091", "--mode", "TASK_WORKER");
        assertPropertyEqual(legacy, parseNew("--metricsPort", "9091", "worker", "run"), "metricsPort");
    }

    @Test
    public void test_parity_defaults() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");

        // Critical defaults that must match
        assertPropertyEqual(legacy, picocli, "mode");
        assertPropertyEqual(legacy, picocli, "defaultProject");
        assertPropertyEqual(legacy, picocli, "tcpListenPort");
        assertPropertyEqual(legacy, picocli, "logLevel");
        assertPropertyEqual(legacy, picocli, "cors");
        assertPropertyEqual(legacy, picocli, "dataDir");
        assertPropertyEqual(legacy, picocli, "defaultUserName");
        assertPropertyEqual(legacy, picocli, "digestProjectName");
        assertPropertyEqual(legacy, picocli, "noDigestProject");
        assertPropertyEqual(legacy, picocli, "queueCapacity");
        assertPropertyEqual(legacy, picocli, "indexTimeout");
        assertPropertyEqual(legacy, picocli, "nlpPipeline");
        assertPropertyEqual(legacy, picocli, "ocr");
        assertPropertyEqual(legacy, picocli, "followSymlinks");
        assertPropertyEqual(legacy, picocli, "browserOpenLink");
        assertPropertyEqual(legacy, picocli, "sessionTtlSeconds");
        assertPropertyEqual(legacy, picocli, "apiKeyMaxLifetime");
        assertPropertyEqual(legacy, picocli, "redisPoolSize");
        assertPropertyEqual(legacy, picocli, "scrollSize");
        assertPropertyEqual(legacy, picocli, "scrollSlices");
        assertPropertyEqual(legacy, picocli, "taskRoutingStrategy");
        assertPropertyEqual(legacy, picocli, "taskRepositoryType");
        assertPropertyEqual(legacy, picocli, "taskWorkers");
    }

    @Test
    public void test_parity_max_http_body_size_default() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertPropertyEqual(legacy, picocli, "maxHttpBodySize");
    }

    @Test
    public void test_parity_max_http_body_size_custom() {
        Properties legacy = parseLegacy("--maxHttpBodySize", "0");
        Properties picocli = parseNew("app", "start", "--maxHttpBodySize", "0");
        assertPropertyEqual(legacy, picocli, "maxHttpBodySize");
    }

    @Test
    public void test_parity_secure_session_cookie() {
        Properties legacy = parseLegacy("--secureSessionCookie", "true");
        Properties picocli = parseNew("app", "start", "--secureSessionCookie", "true");
        assertThat(picocli.getProperty("secureSessionCookie")).isEqualTo("true");
        assertPropertyEqual(legacy, picocli, "secureSessionCookie");
    }

    @Test
    public void test_invalid_secure_session_cookie_is_not_turned_into_false() {
        Properties legacy = parseLegacy("--secureSessionCookie", "yes");
        Properties picocli = parseNew("app", "start", "--secureSessionCookie", "yes");
        assertThat(legacy.getProperty("secureSessionCookie")).isEqualTo("yes");
        assertThat(picocli.getProperty("secureSessionCookie")).isNull();
    }

    @Test
    public void test_parity_session_store_max_size_default() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertThat(picocli.getProperty("sessionStoreMaxSize")).isEqualTo("10000");
        assertPropertyEqual(legacy, picocli, "sessionStoreMaxSize");
    }

    @Test
    public void test_parity_session_store_max_size_custom() {
        Properties legacy = parseLegacy("--sessionStoreMaxSize", "50");
        Properties picocli = parseNew("app", "start", "--sessionStoreMaxSize", "50");
        assertPropertyEqual(legacy, picocli, "sessionStoreMaxSize");
    }

    @Test
    public void test_parity_data_dir_default() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertPropertyEqual(legacy, picocli, "dataDir");
    }

    @Test
    public void test_parity_elasticsearch_data_path_default() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertPropertyEqual(legacy, picocli, "elasticsearchDataPath");
    }

    @Test
    public void test_parity_extensions_dir_default() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertPropertyEqual(legacy, picocli, "extensionsDir");
    }

    @Test
    public void test_parity_plugins_dir_default() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertPropertyEqual(legacy, picocli, "pluginsDir");
    }

    @Test
    public void test_parity_port_alias() {
        Properties legacy = parseLegacy("--port=7777");
        Properties picocli = parseNew("app", "start", "--port=7777");
        assertPropertyEqual(legacy, picocli, "tcpListenPort");
        // Both should NOT have "port" as a key
        assertThat(legacy.getProperty("port")).isNull();
        assertThat(picocli.getProperty("port")).isNull();
    }

    @Test
    public void test_parity_digest_project_name_default() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertPropertyEqual(legacy, picocli, "digestProjectName");
    }

    @Test
    public void test_parity_digest_project_name_custom() {
        Properties legacy = parseLegacy("--defaultProject=myproject");
        Properties picocli = parseNew("--defaultProject=myproject", "app", "start");
        assertPropertyEqual(legacy, picocli, "digestProjectName");
    }

    @Test
    public void test_parity_no_digest_project() {
        Properties legacy = parseLegacy("--noDigestProject", "true");
        Properties picocli = parseNew("--noDigestProject=true", "app", "start");
        assertPropertyEqual(legacy, picocli, "noDigestProject");
        assertThat(legacy.getProperty("digestProjectName")).isNull();
        assertThat(picocli.getProperty("digestProjectName")).isNull();
    }

    @Test
    public void test_parity_digest_project_name_explicit() {
        Properties legacy = parseLegacy("--digestProjectName", "foo");
        Properties picocli = parseNew("--digestProjectName", "foo", "app", "start");
        assertPropertyEqual(legacy, picocli, "digestProjectName");
    }

    @Test
    public void test_parity_custom_bind() {
        Properties legacy = parseLegacy("--bind", "0.0.0.0");
        Properties picocli = parseNew("app", "start", "--bind", "0.0.0.0");
        assertPropertyEqual(legacy, picocli, "bind");
    }

    @Test
    public void test_parity_custom_bind_short() {
        Properties legacy = parseLegacy("-b", "0.0.0.0");
        Properties picocli = parseNew("app", "start", "-b", "0.0.0.0");
        assertPropertyEqual(legacy, picocli, "bind");
    }

    @Test
    public void test_parity_custom_elasticsearch_address() {
        Properties legacy = parseLegacy("--elasticsearchAddress", "http://localhost:9200");
        Properties picocli = parseNew("--elasticsearchAddress", "http://localhost:9200", "app", "start");
        assertPropertyEqual(legacy, picocli, "elasticsearchAddress");
    }

    @Test
    public void test_parity_custom_data_dir() {
        Properties legacy = parseLegacy("-d", "/data/docs");
        Properties picocli = parseNew("-d", "/data/docs", "app", "start");
        assertPropertyEqual(legacy, picocli, "dataDir");
    }

    @Test
    public void test_parity_batch_download_dir_relative() {
        Properties legacy = parseLegacy("--batchDownloadDir", "foo");
        Properties picocli = parseNew("app", "start", "--batchDownloadDir", "foo");
        assertPropertyEqual(legacy, picocli, "batchDownloadDir");
    }

    @Test
    public void test_parity_batch_download_dir_absolute() {
        Properties legacy = parseLegacy("--batchDownloadDir", "/home/foo");
        Properties picocli = parseNew("app", "start", "--batchDownloadDir", "/home/foo");
        assertPropertyEqual(legacy, picocli, "batchDownloadDir");
    }

    @Test
    public void test_parity_language() {
        Properties legacy = parseLegacy("--language", "ENGLISH");
        Properties picocli = parseNew("--language", "ENGLISH", "app", "start");
        assertPropertyEqual(legacy, picocli, "language");
    }

    @Test
    public void test_parity_no_language() {
        Properties legacy = parseLegacy("");
        Properties picocli = parseNew("app", "start");
        assertThat(legacy.getProperty("language")).isNull();
        assertThat(picocli.getProperty("language")).isNull();
    }

    @Test
    public void test_parity_plugin_list() {
        Properties legacy = parseLegacy("--pluginList");
        Properties picocli = parseNew("plugin", "list");
        assertPropertyEqual(legacy, picocli, "pluginList");
    }

    @Test
    public void test_parity_plugin_list_with_filter() {
        Properties legacy = parseLegacy("--pluginList=.*");
        Properties picocli = parseNew("plugin", "list", ".*");
        assertPropertyEqual(legacy, picocli, "pluginList");
    }

    @Test
    public void test_parity_plugin_install() {
        Properties legacy = parseLegacy("--pluginInstall", "my-plugin");
        Properties picocli = parseNew("plugin", "install", "my-plugin");
        assertPropertyEqual(legacy, picocli, "pluginInstall");
    }

    @Test
    public void test_parity_plugin_delete() {
        Properties legacy = parseLegacy("--pluginDelete", "my-plugin");
        Properties picocli = parseNew("plugin", "delete", "my-plugin");
        assertPropertyEqual(legacy, picocli, "pluginDelete");
    }

    @Test
    public void test_parity_extension_list() {
        Properties legacy = parseLegacy("--extensionList");
        Properties picocli = parseNew("extension", "list");
        assertPropertyEqual(legacy, picocli, "extensionList");
    }

    @Test
    public void test_parity_extension_install() {
        Properties legacy = parseLegacy("--extensionInstall", "my-ext");
        Properties picocli = parseNew("extension", "install", "my-ext");
        assertPropertyEqual(legacy, picocli, "extensionInstall");
    }

    @Test
    public void test_parity_extension_delete() {
        Properties legacy = parseLegacy("--extensionDelete", "my-ext");
        Properties picocli = parseNew("extension", "delete", "my-ext");
        assertPropertyEqual(legacy, picocli, "extensionDelete");
    }

    @Test
    public void test_parity_create_api_key() {
        Properties legacy = parseLegacy("--createApiKey", "alice");
        Properties picocli = parseNew("api-key", "create", "alice");
        assertPropertyEqual(legacy, picocli, "createApiKey");
    }

    @Test
    public void test_parity_create_api_key_short() {
        Properties legacy = parseLegacy("-k", "alice");
        Properties picocli = parseNew("api-key", "create", "alice");
        assertPropertyEqual(legacy, picocli, "createApiKey");
    }

    @Test
    public void test_parity_get_api_key() {
        Properties legacy = parseLegacy("--apiKey", "alice");
        Properties picocli = parseNew("api-key", "get", "alice");
        assertPropertyEqual(legacy, picocli, "apiKey");
    }

    @Test
    public void test_parity_delete_api_key() {
        Properties legacy = parseLegacy("--deleteApiKey", "alice");
        Properties picocli = parseNew("api-key", "delete", "alice");
        assertPropertyEqual(legacy, picocli, "deleteApiKey");
    }

    @Test
    public void test_parity_batch_download_max_size() {
        Properties legacy = parseLegacy("--batchDownloadMaxSize", "500M");
        Properties picocli = parseNew("app", "start", "--batchDownloadMaxSize", "500M");
        assertPropertyEqual(legacy, picocli, "batchDownloadMaxSize");
    }

    @Test
    public void test_parity_batch_download_max_nb_files() {
        Properties legacy = parseLegacy("--batchDownloadMaxNbFiles", "50");
        Properties picocli = parseNew("app", "start", "--batchDownloadMaxNbFiles", "50");
        assertPropertyEqual(legacy, picocli, "batchDownloadMaxNbFiles");
    }

    @Test
    public void test_parity_batch_search_max_time_seconds() {
        Properties legacy = parseLegacy("--batchSearchMaxTimeSeconds", "120");
        Properties picocli = parseNew("app", "start", "--batchSearchMaxTimeSeconds", "120");
        assertPropertyEqual(legacy, picocli, "batchSearchMaxTimeSeconds");
    }

    @Test
    public void test_parity_ocr_language() {
        Properties legacy = parseLegacy("--ocrLanguage", "fra");
        Properties picocli = parseNew("app", "start", "--ocrLanguage", "fra");
        assertPropertyEqual(legacy, picocli, "ocrLanguage");
    }

    @Test
    public void test_parity_nlp_parallelism() {
        Properties legacy = parseLegacy("--nlpParallelism", "4", "--stages", "SCAN,INDEX,NLP");
        Properties picocli = parseNew("stage", "run", "--stages", "SCAN,INDEX,NLP", "--nlpParallelism", "4");
        assertPropertyEqual(legacy, picocli, "nlpParallelism");
    }

    @Test
    public void test_parity_task_routing_key() {
        Properties legacy = parseLegacy("--taskRoutingKey", "mykey");
        Properties picocli = parseNew("app", "start", "--taskRoutingKey", "mykey");
        assertPropertyEqual(legacy, picocli, "taskRoutingKey");
    }

    @Test
    public void test_legacy_mode_default() {
        Properties props = parseLegacy("");
        assertThat(props.getProperty("mode")).isEqualTo("LOCAL");
    }

    @Test
    public void test_legacy_mode_server() {
        Properties props = parseLegacy("--mode=SERVER");
        assertThat(props.getProperty("mode")).isEqualTo("SERVER");
    }

    @Test
    public void test_legacy_stages() {
        Properties props = parseLegacy("--stages=SCAN,INDEX,CATEGORIZE,NLP");
        assertThat(props.getProperty("stages")).isEqualTo("SCAN,INDEX,CATEGORIZE,NLP");
    }

    @Test
    public void test_legacy_override_last_option_wins() {
        Properties props = parseLegacy("--mode=SERVER", "--mode=LOCAL");
        assertThat(props.getProperty("mode")).isEqualTo("LOCAL");
    }

    @Test
    public void test_legacy_port_alias() {
        Properties props = parseLegacy("--port=7777");
        assertThat(props.getProperty("tcpListenPort")).isEqualTo("7777");
        assertThat(props.getProperty("port")).isNull();
    }

    @Test
    public void test_parity_bus_type() {
        Properties legacy = parseLegacy("--busType", "REDIS");
        Properties picocli = parseNew("app", "start", "--busType", "REDIS");
        assertPropertyEqual(legacy, picocli, "busType");
    }

    @Test
    public void test_parity_queue_type() {
        Properties legacy = parseLegacy("--queueType", "REDIS");
        Properties picocli = parseNew("app", "start", "--queueType", "REDIS");
        assertPropertyEqual(legacy, picocli, "queueType");
    }

    @Test
    public void test_parity_redis_address() {
        Properties legacy = parseLegacy("--redisAddress", "redis://my-redis:6379");
        Properties picocli = parseNew("app", "start", "--redisAddress", "redis://my-redis:6379");
        assertPropertyEqual(legacy, picocli, "redisAddress");
    }

    @Test
    public void test_parity_data_source_url() {
        Properties legacy = parseLegacy("--dataSourceUrl", "jdbc:postgresql://db/ds");
        Properties picocli = parseNew("app", "start", "--dataSourceUrl", "jdbc:postgresql://db/ds");
        assertPropertyEqual(legacy, picocli, "dataSourceUrl");
    }

    @Test
    public void test_parity_auth_filter() {
        Properties legacy = parseLegacy("--authFilter", "org.icij.datashare.session.YesCookieAuthFilter", "--mode", "SERVER");
        Properties picocli = parseNew("app", "start", "--authFilter", "org.icij.datashare.session.YesCookieAuthFilter");
        assertPropertyEqual(legacy, picocli, "authFilter");
    }

    @Test
    public void test_parity_parallelism_default() {
        // a stage that gets no parallelism runs one worker: both CLIs must emit the same default
        Properties legacy = parseLegacy("--stages", "SCAN,INDEX");
        Properties picocli = parseNew("stage", "run", "--stages", "SCAN,INDEX");
        assertPropertyEqual(legacy, picocli, "parallelism");
        assertThat(picocli.getProperty("parallelism")).isEqualTo(String.valueOf(DEFAULT_PARALLELISM));
    }

    @Test
    public void test_parity_parallelism() {
        Properties legacy = parseLegacy("--parallelism", "8", "--stages", "SCAN,INDEX");
        Properties picocli = parseNew("stage", "run", "--stages", "SCAN,INDEX", "--parallelism", "8");
        assertPropertyEqual(legacy, picocli, "parallelism");
    }

    @Test
    public void test_parity_temporal_server_address_app_start() {
        Properties legacy = parseLegacy("--temporalAddress", "http://my-temporal:7233");
        Properties picocli = parseNew("--temporalAddress", "http://my-temporal:7233", "app", "start");
        assertPropertyEqual(legacy, picocli, "temporalAddress");
    }

    @Test
    public void test_parity_temporal_server_address_worker_run() {
        Properties legacy = parseLegacy("--temporalAddress", "http://my-temporal:7233", "--mode", "TASK_WORKER");
        Properties picocli = parseNew("--temporalAddress", "http://my-temporal:7233", "worker", "run");
        assertPropertyEqual(legacy, picocli, "temporalAddress");
    }

    @Test
    public void test_parity_temporal_namespace() {
        Properties legacy = parseLegacy("--temporalNamespace", "my-ns");
        Properties picocli = parseNew("--temporalNamespace", "my-ns", "app", "start");
        assertPropertyEqual(legacy, picocli, "temporalNamespace");
    }
}
