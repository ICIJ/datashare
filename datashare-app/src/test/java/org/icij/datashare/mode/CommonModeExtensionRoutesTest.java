package org.icij.datashare.mode;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.icij.datashare.test.LogbackCapturingRule;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;

import java.util.Arrays;

import static java.lang.String.format;
import static java.util.stream.Collectors.joining;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.mode.ModeFixtures.localModeProperties;
import static org.icij.datashare.test.JarUtil.createJar;

/** An extension route identical to a core route is served instead of it, and the replacement is logged. */
public class CommonModeExtensionRoutesTest extends AbstractProdWebServerTest {
    @Rule public TemporaryFolder extensionsDir = new TemporaryFolder();
    @Rule public LogbackCapturingRule logback = new LogbackCapturingRule();

    @Test
    public void test_extension_overrides_root_resource_route_and_warns() throws Exception {
        startLocalModeWithExtension("version", "VersionExtResource", "/version");

        get("/version").should().respond(200).contain("from extension");
        assertReplacementLogged("GET /version (org.icij.datashare.ext.version.VersionExtResource)", "GET /version (org.icij.datashare.web.RootResource)");
    }

    @Test
    public void test_extension_overrides_mode_route_and_warns() throws Exception {
        startLocalModeWithExtension("task", "TaskExtResource", "/api/task/:id");

        get("/api/task/42").should().respond(200).contain("from extension");
        assertReplacementLogged("GET /api/task/:id (org.icij.datashare.ext.task.TaskExtResource)", "GET /api/task/:id (org.icij.datashare.web.TaskResource)");
    }

    @Test
    public void test_non_overlapping_extension_does_not_warn() throws Exception {
        startLocalModeWithExtension("foo", "FooExtResource", "/foo-ext/url");

        get("/foo-ext/url").should().respond(200).contain("from extension");
        assertThat(logback.logs(RouteOverlapDetector.class)).isEmpty();
    }

    /** The warning also lists the other core routes the extension route overlaps, which change with the core. */
    private void assertReplacementLogged(String extensionRoute, String coreRoute) {
        assertThat(logback.logs(RouteOverlapDetector.class)).hasSize(1);
        assertThat(logback.logs(RouteOverlapDetector.class).get(0)).startsWith("extension route " + extensionRoute + " ")
                                                                   .contains("replaces core route " + coreRoute);
    }

    /** Builds an extension jar with one GET route answering "from extension", then starts LOCAL mode with it. */
    private void startLocalModeWithExtension(String packageName, String className, String getPath) throws Exception {
        String pathParams = Arrays.stream(getPath.split("/")).filter(s -> s.startsWith(":"))
                                  .map(s -> "String " + s.substring(1)).collect(joining(", "));
        createJar(extensionsDir.getRoot().toPath(), "extension", format("""
                package org.icij.datashare.ext.%s;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/") // extensions are only loaded when annotated at class level
                public class %s {
                    @Get("%s") public String get(%s) { return "from extension"; }
                }""", packageName, className, getPath, pathParams));
        configure(CommonMode.create(localModeProperties(extensionsDir.getRoot().toString())).createWebConfiguration());
        waitForDatashare();
    }
}
