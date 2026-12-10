package org.icij.datashare.cli;

import joptsimple.OptionException;
import org.junit.Rule;
import org.junit.Before;
import org.junit.After;
import org.junit.Test;
import org.junit.contrib.java.lang.system.ExpectedSystemExit;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.fest.assertions.Assertions.assertThat;
import static org.fest.assertions.MapAssert.entry;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_PARALLELISM;

public class DatashareCliTest {
    private DatashareCli cli = new DatashareCli();
    @Rule
    public final ExpectedSystemExit exit = ExpectedSystemExit.none();
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Before
    public void setUp() {
        System.setProperty("user.home", "/home/datashare");
    }

    @After
    public void tearDown() {
        System.clearProperty("user.home");
    }

    @Test
    public void test_web_opt() {
        assertThat(cli.parseArguments(new String[] {"-o true"})).isNotNull();
        assertThat(cli.isWebServer()).isTrue();
        assertThat(cli.parseArguments(new String[] {"--mode=TASK_WORKER"})).isNotNull();
        assertThat(cli.isWebServer()).isFalse();
        assertThat(cli.parseArguments(new String[] {"--mode=CLI"})).isNotNull();
        assertThat(cli.isWebServer()).isFalse();
    }

    @Test
    public void test_override_opt_last_option_wins() {
        cli.parseArguments(new String[] {"--mode=SERVER", "--mode=LOCAL"});
        assertThat(cli.properties).includes(entry("mode", "LOCAL"));
    }

    @Test
    public void test_port_opt() {
        cli.parseArguments(new String[] {"--port=7777"});
        assertThat(cli.properties).includes(entry("tcpListenPort", "7777"));
        assertThat(cli.properties).excludes(entry("port", "7777"));
    }

    @Test
    public void test_experimental_opt_absent_by_default() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties.containsKey("experimental")).isFalse();
    }

    @Test
    public void test_experimental_opt_keeps_an_invalid_value_for_the_launch_check() {
        cli.parseArguments(new String[] {"--experimental=1"});
        assertThat(cli.properties).includes(entry("experimental", "1"));
    }

    @Test
    public void test_experimental_opt() {
        cli.parseArguments(new String[] {"--experimental", "true"});
        assertThat(cli.properties).includes(entry("experimental", "true"));
    }

    @Test
    public void test_tcp_listen_port_opt() {
        cli.parseArguments(new String[] {"--tcpListenPort=7777"});
        assertThat(cli.properties).includes(entry("tcpListenPort", "7777"));
    }

    @Test
    public void test_mode_opt() {
        cli.parseArguments(new String[] {""});
        assertThat(cli.properties).includes(entry("mode", "LOCAL"));

        cli.parseArguments(new String[] {"--mode=SERVER"});
        assertThat(cli.properties).includes(entry("mode", "SERVER"));
    }

    @Test
    public void test_stages_opt() {
        cli.parseArguments(new String[] {"--stages=SCAN,INDEX,CATEGORIZE,NLP"});
        assertThat(cli.properties).includes(entry("stages", "SCAN,INDEX,CATEGORIZE,NLP"));
    }

    @Test
    public void test_option_not_specified() {
        cli.parseArguments(new String[] {""});

        assertThat(cli.properties).excludes(entry("oauthClientId", "false"));
    }

    @Test
    public void test_option_list_plugins() {
        cli.parseArguments(new String[] {"--pluginList"});
        assertThat(cli.properties).includes(entry("pluginList", "true"));

        cli.parseArguments(new String[] {"--pluginList=.*"});
        assertThat(cli.properties).includes(entry("pluginList", ".*"));

        cli.parseArguments(new String[] {""});
        assertThat(cli.properties).excludes(entry("pluginList", "unused"));
    }

    @Test
    public void test_get_version() throws IOException {
        assertThat(cli.getVersion()).isEqualTo("7.0.2");
    }

    @Test
    public void test_max_batch_download_size() {
        cli.parseArguments(new String[] {"--batchDownloadMaxSize", "123"});
        assertThat(cli.properties).includes(entry("batchDownloadMaxSize", "123"));

        cli.parseArguments(new String[] {"--batchDownloadMaxSize", "123G"});
        assertThat(cli.properties).includes(entry("batchDownloadMaxSize", "123G"));
    }

    @Test(expected = OptionException.class)
    public void test_max_batch_download_size_illegal_value() {
        cli.asProperties(cli.createParser().parse("--embeddedDocumentDownloadMaxSize", "123A"), null);
    }

    @Test
    public void test_embedded_document_download_max_size() {
        cli.parseArguments(new String[] {"--embeddedDocumentDownloadMaxSize", "123"});
        assertThat(cli.properties).includes(entry("embeddedDocumentDownloadMaxSize", "123"));

        cli.parseArguments(new String[] {"--embeddedDocumentDownloadMaxSize", "123G"});
        assertThat(cli.properties).includes(entry("embeddedDocumentDownloadMaxSize", "123G"));
    }

    @Test(expected = OptionException.class)
    public void test_embedded_document_download_max_size_illegal_value() {
        cli.asProperties(cli.createParser().parse("--batchDownloadMaxSize", "123A"), null);
    }
    @Test
    public void test_relative_batch_download_dir() {
        cli.parseArguments(new String[] {"--batchDownloadDir", "foo"});
        Path userDir = Path.of(System.getProperty("user.dir"));
        assertThat(cli.properties).includes(entry("batchDownloadDir", userDir.resolve("foo").toString()));
    }

    @Test
    public void test_user_projects_key() {
        cli.parseArguments(new String[] {"--oauthUserProjectsAttribute", "foo.bar.baz"});
        assertThat(System.getProperty("datashare.user.projects")).isEqualTo("foo.bar.baz");
    }

    @Test
    public void test_absolute_batch_download_dir() {
        cli.parseArguments(new String[] {"--batchDownloadDir", "/home/foo"});
        assertThat(cli.properties).includes(entry("batchDownloadDir", "/home/foo"));
    }

    @Test
    public void test_no_default_indexing_language_value() {
        cli.parseArguments(new String[] {""});
        assertThat(cli.properties).excludes(entry("language", null));
    }

    @Test
    public void test_artifacts_dir_alias_writes_the_artifact_dir_key() {
        cli.parseArguments(new String[] {"--artifactsDir", "/tmp/art"});
        assertThat(cli.properties).includes(entry("artifactDir", "/tmp/art"));
        assertThat(cli.properties.containsKey("artifactsDir")).isFalse();
    }

    @Test
    public void test_mapping_file() {
        cli.parseArguments(new String[] {"--stages", "ENTITIES", "--mappingFile", "/tmp/m.json"});
        assertThat(cli.properties).includes(entry("mappingFile", "/tmp/m.json"));
    }

    @Test
    public void test_has_english_indexing_language_value() {
        cli.parseArguments(new String[] {"--language", "ENGLISH"});
        assertThat(cli.properties).includes(entry("language", "ENGLISH"));
    }

    @Test
    public void test_digest_project_name_should_be_the_same_as_default_project() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties).includes(entry("defaultProject", "local-datashare"));
        assertThat(cli.properties).includes(entry("digestProjectName", "local-datashare"));
    }

    @Test
    public void test_digest_project_name_defaults_to_local_datashare_when_default_project_is_missing() {
        // Simulates the case where defaultProject is absent from the parsed properties
        // (e.g. when running in Docker without --defaultProject and a settings file
        // overrides the parsed options). This should not throw a NullPointerException.
        DatashareCli spyCli = new DatashareCli() {
            @Override
            java.util.Properties asProperties(joptsimple.OptionSet options, String prefix) {
                java.util.Properties props = super.asProperties(options, prefix);
                props.remove("defaultProject");
                return props;
            }
        };
        spyCli.parseArguments(new String[] {});
        assertThat(spyCli.properties).includes(entry("digestProjectName", "local-datashare"));
    }

    @Test
    public void test_digest_project_name_should_be_emptied_if_no_digest_project_flag() {
        cli.parseArguments(new String[] {"--noDigestProject", "true"});
        assertThat(cli.properties).includes(entry("defaultProject", "local-datashare"));
        assertThat(cli.properties).includes(entry("noDigestProject", "true"));
        assertThat(cli.properties.getProperty("digestProjectName")).isNull();
    }

    @Test
    public void test_digest_project_name_should_be_left_as_is_if_provided() {
        cli.parseArguments(new String[] {"--digestProjectName", "foo"});
        assertThat(cli.properties).includes(entry("defaultProject", "local-datashare"));
        assertThat(cli.properties).includes(entry("digestProjectName", "foo"));
        assertThat(cli.properties).includes(entry("noDigestProject", "false"));
    }

    @Test
    public void test_foo_extension_loaded() {
        cli.parseArguments(new String[] {"--foo", "bar"});
        assertThat(cli.properties).includes(entry("foo", "bar"));
    }

    @Test
    public void test_foo_extension_loaded_help() {
        cli.parseArguments(new String[] {"-s", "someSettingsPath", "--ext", "foo", "--fooCommand"});
        assertThat(cli.properties).includes(entry("settings", "someSettingsPath"));
    }

    @Test
    public void test_foo_extension_should_exit_with_3_for_unknown_extension_id() {
        exit.expectSystemExitWithStatus(3);
        cli.parseArguments(new String[] {"--ext", "bar"});
        assertThat(cli.properties).excludes(entry("defaultProject", "local-datashare"));
    }

    @Test
    public void test_index_timeout_option_exists() {
        cli.parseArguments(new String[]{});
        assertThat(cli.properties).includes(entry("indexTimeout","30"));
        cli.parseArguments(new String[] {"--indexTimeout", "10"});
        assertThat(cli.properties).includes(entry("indexTimeout","10"));
    }

    @Test(expected = OptionException.class)
    public void test_index_timeout_option_is_invalid() {
        cli.asProperties(cli.createParser().parse("--indexTimeout", "-10"), null);
    }

    @Test
    public void test_data_dir_is_based_on_current_user_dir() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties).includes(entry("dataDir", "/home/datashare/Datashare"));
    }

    @Test
    public void test_elasticsearch_data_path_is_based_on_current_user_dir() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties).includes(entry("elasticsearchDataPath", "/home/datashare/.local/share/datashare/es"));
    }

    @Test
    public void test_elasticsearch_max_idle_time_is_valid() {
        cli.parseArguments(new String[] {"--elasticsearchMaxIdleConnectionTime", "29"});
        assertThat(cli.properties).includes(entry("elasticsearchMaxIdleConnectionTime", "29"));
    }

    @Test
    public void test_extensions_dir_is_based_on_current_user_dir() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties).includes(entry("extensionsDir", "/home/datashare/.local/share/datashare/extensions"));
    }

    @Test
    public void test_plugins_dir_is_based_on_current_user_dir() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties).includes(entry("pluginsDir", "/home/datashare/.local/share/datashare/plugins"));
    }

    @Test
    public void test_bind_opt() {
        cli.parseArguments(new String[] {"--bind", "127.0.0.1"});
        assertThat(cli.properties).includes(entry("bind", "127.0.0.1"));
    }

    @Test
    public void test_bind_short_opt() {
        cli.parseArguments(new String[] {"-b", "0.0.0.0"});
        assertThat(cli.properties).includes(entry("bind", "0.0.0.0"));
    }

    @Test
    public void test_mode_is_local() {
        assertThat(Mode.LOCAL.isLocal()).isTrue();
        assertThat(Mode.EMBEDDED.isLocal()).isTrue();
        assertThat(Mode.SERVER.isLocal()).isFalse();
        assertThat(Mode.CLI.isLocal()).isFalse();
        assertThat(Mode.TASK_WORKER.isLocal()).isFalse();
    }

    @Test
    public void test_bind_opt_not_set_by_default() {
        cli.parseArguments(new String[] {""});
        assertThat(cli.properties.getProperty("bind")).isNull();
    }

    @Test
    public void test_policy_reload_interval_absent_when_not_set() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties.getProperty("policyReloadInterval")).isNull();
    }

    @Test
    public void test_policy_reload_interval_propagated_when_set() {
        cli.parseArguments(new String[] {"--policyReloadInterval", "5000"});
        assertThat(cli.properties).includes(entry("policyReloadInterval", "5000"));
    }

    @Test
    public void test_queue_capacity_exists() {
        cli.parseArguments(new String[] {});
        assertThat(cli.properties).includes(entry("queueCapacity", "1000000")); // 1e6
        cli.parseArguments(new String[] {"--queueCapacity", "10"});
        assertThat(cli.properties).includes(entry("queueCapacity", "10"));
    }

    @Test
    public void test_ocr_strategy_opt() {
        cli.parseArguments(new String[] {"--ocrStrategy=AUTO"});
        assertThat(cli.properties).includes(entry("ocrStrategy", "AUTO"));
    }

    @Test
    public void test_ocr_strategy_opt_absent_by_default() {
        cli.parseArguments(new String[] {""});
        assertThat(cli.properties.containsKey("ocrStrategy")).isFalse();
    }

    @Test(expected = OptionException.class)
    public void test_ocr_strategy_opt_rejects_invalid_value() {
        cli.asProperties(cli.createParser().parse("--ocrStrategy", "NOPE"), null);
    }

    @Test
    public void test_max_embed_depth_opt() {
        cli.parseArguments(new String[] {"--maxEmbedDepth=5"});
        assertThat(cli.properties).includes(entry("maxEmbedDepth", "5"));
    }

    @Test
    public void test_max_embed_depth_opt_defaults_to_20() {
        cli.parseArguments(new String[] {""});
        assertThat(cli.properties).includes(entry("maxEmbedDepth", "20"));
    }

    @Test
    public void test_parse_timeout_opt() {
        cli.parseArguments(new String[] {"--parseTimeout", "48h"});
        assertThat(cli.properties).includes(entry("parseTimeout", "48h"));
    }

    @Test
    public void test_parse_timeout_opt_defaults_to_24h() {
        cli.parseArguments(new String[] {""});
        assertThat(cli.properties).includes(entry("parseTimeout", "24h"));
    }

    @Test
    public void test_artifacts_opt_with_value() {
        cli.parseArguments(new String[] {"--artifacts", "raw"});
        assertThat(cli.properties).includes(entry("artifacts", "raw"));
    }

    @Test
    public void test_artifacts_opt_bare_flag() {
        cli.parseArguments(new String[] {"--artifacts"});
        assertThat(cli.properties).includes(entry("artifacts", "true"));
    }

    @Test
    public void test_settings_file_value_is_not_overridden_by_an_option_default() throws IOException {
        Path settings = settingsFile("parallelism=42\n");

        cli.parseArguments(new String[] {"-s", settings.toString()});

        // parallelism declares a default (DEFAULT_PARALLELISM). The operator never typed the option,
        // so the settings value must be the one that lands in the properties, not that default.
        assertThat(cli.properties).includes(entry("parallelism", "42"));
    }

    @Test
    public void test_a_settings_value_is_substituted_not_dropped() throws IOException {
        // Regression guard for the stranding this replaced: several consumers read these raw
        // properties without CommonMode's settings fold-in, so an absent key silently falls through
        // to an unrelated fallback. logLevel is the sharp case: Main.startApplication does
        // Level.toLevel(getProperty("logLevel")), and Level.toLevel(null) is DEBUG, not the INFO
        // default. pluginsDir/extensionsDir would drop to cwd-relative ./plugins and ./extensions.
        Path settings = settingsFile("logLevel=WARN\npluginsDir=/opt/ds/plugins\n");

        cli.parseArguments(new String[] {"-s", settings.toString()});

        assertThat(cli.properties).includes(entry("logLevel", "WARN"));
        assertThat(cli.properties).includes(entry("pluginsDir", "/opt/ds/plugins"));
    }

    @Test
    public void test_an_explicit_option_still_beats_the_settings_file() throws IOException {
        Path settings = settingsFile("artifactsForce=true\n");

        cli.parseArguments(new String[] {"-s", settings.toString(), "--artifactsForce=false"});

        assertThat(cli.properties).includes(entry("artifactsForce", "false"));
    }

    @Test
    public void test_qr_codes() {
        cli.parseArguments(new String[] {"--qrCodes=true"});

        assertThat(cli.properties).includes(entry("qrCodes", "true"));
    }

    @Test
    public void test_qr_codes_rejects_a_non_boolean_value() {
        exit.expectSystemExitWithStatus(1);

        cli.parseArguments(new String[] {"--qrCodes=yes"});
    }

    @Test
    public void test_qr_codes_absent_by_default() {
        cli.parseArguments(new String[] {"--stages", "INDEX"});

        assertThat(cli.properties.containsKey("qrCodes")).isFalse();
    }

    @Test
    public void test_qr_codes_from_settings_file_is_kept() throws IOException {
        Path settings = settingsFile("qrCodes=true\n");

        cli.parseArguments(new String[] {"-s", settings.toString()});

        assertThat(cli.properties).includes(entry("qrCodes", "true"));
    }

    @Test
    public void test_option_defaults_are_still_emitted_without_a_settings_file() {
        cli.parseArguments(new String[] {"--stages", "INDEX"});

        // guards against the settings lookup dropping defaults app-wide
        assertThat(cli.properties).includes(entry("parallelism", String.valueOf(DEFAULT_PARALLELISM)));
    }

    @Test
    public void test_a_settings_file_only_overrides_the_defaults_it_defines() throws IOException {
        Path settings = settingsFile("artifactsForce=true\n");

        cli.parseArguments(new String[] {"-s", settings.toString()});

        // a key the file does not mention keeps its declared default
        assertThat(cli.properties).includes(entry("parallelism", String.valueOf(DEFAULT_PARALLELISM)));
    }

    @Test
    public void test_settings_file_supplies_an_option_that_declares_no_default() throws IOException {
        // artifactDir is withRequiredArg() with no defaultsTo, so jopt reports an empty value list for
        // it when it is not typed. ArtifactTask reads only the task args built from these properties,
        // so dropping the key here fails the ARTIFACT stage outright.
        Path settings = settingsFile("artifactDir=/mnt/artifacts\n");

        cli.parseArguments(new String[] {"-s", settings.toString(), "--stages", "ARTIFACT"});

        assertThat(cli.properties).includes(entry("artifactDir", "/mnt/artifacts"));
    }

    @Test
    public void test_a_classpath_properties_file_is_not_consulted_without_a_settings_option() throws Exception {
        // PropertiesProvider(null) resolves datashare.properties off the context classloader, which is
        // not the operator's settings file, so it may not outrank a declared option default.
        Files.writeString(tmp.getRoot().toPath().resolve("datashare.properties"), "parallelism=99\n");
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(
                new URLClassLoader(new URL[] {tmp.getRoot().toURI().toURL()}, previous));
        try {
            cli.parseArguments(new String[] {"--stages", "INDEX"});
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }

        assertThat(cli.properties).includes(entry("parallelism", String.valueOf(DEFAULT_PARALLELISM)));
    }

    @Test
    public void test_a_docker_env_var_outranks_the_settings_file_value() throws IOException {
        // CommonMode.overrideWith is a putAll, so a value substituted here lands on top of the merged
        // provider: substituting the file's artifactDir blindly would demote DS_DOCKER_ARTIFACT_DIR.
        Path settings = settingsFile("artifactDir=/file/path\n");
        DatashareCli cli = new DatashareCli() {
            @Override
            Properties envProperties() {
                Properties env = new Properties();
                env.setProperty("artifactDir", "/env/path");
                env.setProperty("parallelism", "7");
                return env;
            }
        };

        cli.parseArguments(new String[] {"-s", settings.toString(), "--stages", "ARTIFACT"});

        assertThat(cli.properties).includes(entry("artifactDir", "/env/path"));
        // scoped to the keys the file declares: an env-only key keeps ranking through CommonMode, so
        // it does not start outranking a declared option default here
        assertThat(cli.properties).includes(entry("parallelism", String.valueOf(DEFAULT_PARALLELISM)));
    }

    private Path settingsFile(String content) throws IOException {
        Path file = tmp.newFile("datashare-test.properties").toPath();
        Files.writeString(file, content);
        return file;
    }

    @Test
    public void test_ocr_confidence_options() {
        Properties properties = cli.asProperties(
                cli.createParser().parse("--ocrRetryConfidence", "40", "--ocrMinConfidence", "70"), null);
        assertThat(properties).includes(entry("ocrRetryConfidence", "40"), entry("ocrMinConfidence", "70"));
    }

    @Test
    public void test_ocr_confidence_options_absent_by_default() {
        Properties properties = cli.asProperties(cli.createParser().parse(), null);
        assertThat(properties.containsKey("ocrRetryConfidence")).isFalse();
        assertThat(properties.containsKey("ocrMinConfidence")).isFalse();
    }

    @Test
    public void test_ocr_page_seg_mode_option() {
        Properties properties = cli.asProperties(cli.createParser().parse("--ocrPageSegMode", "6"), null);
        assertThat(properties).includes(entry("ocrPageSegMode", "6"));
    }

    @Test
    public void test_ocr_page_seg_mode_absent_by_default() {
        Properties properties = cli.asProperties(cli.createParser().parse(), null);
        assertThat(properties.containsKey("ocrPageSegMode")).isFalse();
    }

    @Test
    public void test_task_manager_opt() {
        cli.parseArguments(new String[] {"--taskManager=TEMPORAL"});
        assertThat(cli.properties).includes(entry("taskManager", "TEMPORAL"));
    }

    @Test
    public void test_batch_queue_type_alias_writes_the_task_manager_key() {
        cli.parseArguments(new String[] {"--batchQueueType=REDIS"});
        assertThat(cli.properties).includes(entry("taskManager", "REDIS"));
        assertThat(cli.properties.containsKey("batchQueueType")).isFalse();
    }

    @Test
    public void test_task_manager_has_no_cli_default() {
        // a default here would hide a legacy batchQueueType coming from a settings file or a DS_DOCKER_* var
        cli.parseArguments(new String[] {""});
        assertThat(cli.properties.containsKey("taskManager")).isFalse();
    }
}
