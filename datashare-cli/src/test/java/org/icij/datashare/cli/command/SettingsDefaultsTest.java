package org.icij.datashare.cli.command;

import org.icij.datashare.PropertiesProvider;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.fest.assertions.Assertions.assertThat;
import static org.fest.assertions.MapAssert.entry;

public class SettingsDefaultsTest extends AbstractDatashareCommandTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void test_settings_file_value_beats_an_annotation_default() throws IOException {
        // --ocr is declared with defaultValue = "true" in PipelineOptions
        Path settings = settingsFile("ocr=false\n");

        Properties props = parse("-s", settings.toString(), "stage", "run", "--stages", "INDEX");

        assertThat(props).includes(entry("ocr", "false"));
    }

    @Test
    public void test_an_explicit_option_beats_the_settings_file() throws IOException {
        Path settings = settingsFile("ocr=false\n");

        Properties props = parse("-s", settings.toString(), "stage", "run", "--stages", "INDEX",
                "--ocr", "true");

        assertThat(props).includes(entry("ocr", "true"));
    }

    @Test
    public void test_annotation_default_applies_for_a_key_the_settings_file_omits() throws IOException {
        Path settings = settingsFile("ocr=false\n");

        Properties props = parse("-s", settings.toString(), "stage", "run", "--stages", "INDEX");

        // scrollSize is declared with defaultValue = "1000" and the file says nothing about it
        assertThat(props).includes(entry("scrollSize", "1000"));
    }

    @Test
    public void test_a_settings_file_does_not_invert_an_arity_zero_flag() throws IOException {
        // picocli sets an arity-0 boolean to !defaultValue when the flag is present, and it takes that
        // default from the value provider. A file saying resume=true must not turn -r into "do not resume".
        Path settings = settingsFile("resume=true\n");

        Properties props = parse("-s", settings.toString(), "stage", "run", "--stages", "ARTIFACT", "-r");

        assertThat(props).includes(entry("resume", "true"));
    }

    @Test
    public void test_an_arity_zero_flag_is_left_out_of_the_settings_defaults() throws IOException {
        // The flag keeps its own meaning instead: an untyped -r stays false here, and CommonMode's
        // overrideWith fold-in is what applies the file's resume=true, as it did before this provider.
        Path settings = settingsFile("resume=true\n");

        Properties props = parse("-s", settings.toString(), "stage", "run", "--stages", "ARTIFACT");

        assertThat(props.containsKey("resume")).isFalse();
    }

    @Test
    public void test_a_classpath_properties_file_is_not_consulted_without_a_settings_option() throws Exception {
        // PropertiesProvider(null) resolves datashare.properties off the context classloader, which is
        // not the operator's settings file, so it may not outrank a declared option default.
        Files.writeString(tmp.getRoot().toPath().resolve("datashare.properties"), "ocr=false\n");
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(
                new URLClassLoader(new URL[] {tmp.getRoot().toURI().toURL()}, previous));
        try {
            Properties props = parse("stage", "run", "--stages", "INDEX");

            // both the key the classpath file names and one it does not keep their annotation defaults
            assertThat(props).includes(entry("ocr", "true"));
            assertThat(props).includes(entry("scrollSize", "1000"));
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    public void test_a_settings_file_can_disable_the_digest_project() throws IOException {
        Path settings = settingsFile("noDigestProject=true\n");

        Properties props = mergedAsCommonModeDoes(settings, "app", "start");

        assertThat(props).includes(entry("noDigestProject", "true"));
        assertThat(props.getProperty("digestProjectName")).isNull();
    }

    @Test
    public void test_a_settings_file_disables_the_digest_project_even_with_a_digest_project_name() throws IOException {
        // PropertiesProvider.save() writes digestProjectName, so a file saved from the UI carries one.
        Path settings = settingsFile("noDigestProject=true\ndigestProjectName=local-datashare\n");

        Properties props = mergedAsCommonModeDoes(settings, "app", "start");

        assertThat(props).includes(entry("noDigestProject", "true"));
        assertThat(props.getProperty("digestProjectName")).isNull();
    }

    @Test
    public void test_a_bare_flag_drops_the_digest_project_name_of_the_settings_file() throws IOException {
        Path settings = settingsFile("digestProjectName=local-datashare\n");

        Properties props = mergedAsCommonModeDoes(settings, "--noDigestProject", "app", "start");

        assertThat(props).includes(entry("noDigestProject", "true"));
        assertThat(props.getProperty("digestProjectName")).isNull();
    }

    @Test
    public void test_an_explicit_false_keeps_the_digest_project_name_of_the_settings_file() throws IOException {
        Path settings = settingsFile("noDigestProject=true\ndigestProjectName=my-project\n");

        Properties props = mergedAsCommonModeDoes(settings, "--noDigestProject=false", "app", "start");

        assertThat(props).includes(entry("noDigestProject", "false"));
        assertThat(props).includes(entry("digestProjectName", "my-project"));
    }

    @Test
    public void test_a_settings_file_can_enable_the_browser_open_link() throws IOException {
        Path settings = settingsFile("browserOpenLink=true\n");

        Properties props = mergedAsCommonModeDoes(settings, "app", "start");

        assertThat(props).includes(entry("browserOpenLink", "true"));
    }

    @Test
    public void test_an_explicit_false_beats_a_settings_file_true() throws IOException {
        Path settings = settingsFile("noDigestProject=true\nbrowserOpenLink=true\n");

        Properties props = mergedAsCommonModeDoes(settings,
                "--noDigestProject", "false", "app", "start", "--browserOpenLink=false");

        assertThat(props).includes(entry("noDigestProject", "false"));
        assertThat(props).includes(entry("browserOpenLink", "false"));
        assertThat(props).includes(entry("digestProjectName", "local-datashare"));
    }

    @Test
    public void test_a_bare_flag_still_beats_a_settings_file_false() throws IOException {
        Path settings = settingsFile("noDigestProject=false\nbrowserOpenLink=false\n");

        Properties props = mergedAsCommonModeDoes(settings,
                "--noDigestProject", "app", "start", "--browserOpenLink");

        assertThat(props).includes(entry("noDigestProject", "true"));
        assertThat(props).includes(entry("browserOpenLink", "true"));
    }

    @Test
    public void test_a_bare_flag_does_not_swallow_the_next_argument() {
        Properties props = parse("--noDigestProject", "app", "start", "--browserOpenLink", "--mode", "SERVER");

        assertThat(props).includes(entry("noDigestProject", "true"));
        assertThat(props).includes(entry("browserOpenLink", "true"));
        assertThat(props).includes(entry("mode", "SERVER"));
    }

    @Test
    public void test_the_digest_and_browser_flags_still_default_to_false_without_a_settings_file() {
        // SourceExtractor reads an absent noDigestProject as true, so the key must keep being written.
        Properties props = parse("app", "start");

        assertThat(props).includes(entry("noDigestProject", "false"));
        assertThat(props).includes(entry("browserOpenLink", "false"));
        assertThat(props).includes(entry("digestProjectName", "local-datashare"));
    }

    private Path settingsFile(String content) throws IOException {
        Path file = tmp.newFile("datashare-test.properties").toPath();
        Files.writeString(file, content);
        return file;
    }

    /**
     * CommonMode's fold-in: the CLI properties are applied over the settings file with a putAll, then
     * digestProjectName is dropped when the digest project is disabled.
     */
    private Properties mergedAsCommonModeDoes(Path settings, String... args) {
        String[] withSettings = new String[args.length + 2];
        withSettings[0] = "-s";
        withSettings[1] = settings.toString();
        System.arraycopy(args, 0, withSettings, 2, args.length);
        Properties merged =
                new PropertiesProvider(settings.toString()).overrideWith(parse(withSettings)).getProperties();
        DatashareOptions.dropDigestProjectNameWhenDisabled(merged);
        return merged;
    }
}
