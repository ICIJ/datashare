package org.icij.datashare.mode;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.icij.datashare.session.UsersInDb;
import org.icij.datashare.test.LogbackCapturingRule;
import org.icij.datashare.user.ApiKeyRepository;
import org.icij.datashare.user.DatashareApiKey;
import org.icij.datashare.user.User;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;

import javax.crypto.SecretKey;
import java.util.Arrays;
import java.util.List;

import static java.lang.String.format;
import static java.util.stream.Collectors.joining;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.mode.ModeFixtures.localMode;
import static org.icij.datashare.mode.ModeFixtures.serverMode;
import static org.icij.datashare.test.JarUtil.createJar;

/** Extension routes are added last: they win over an identical core route, with a warning, and their policies apply. */
public class CommonModeExtensionRoutesTest extends AbstractProdWebServerTest {
    @Rule public TemporaryFolder home = new TemporaryFolder();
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

    @Test
    public void test_policy_of_an_extension_route_is_enforced_in_server_mode() throws Exception {
        createJar(extensionsDir.getRoot().toPath(), "extension", """
                package org.icij.datashare.ext.policy;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                import org.icij.datashare.policies.Policy;
                import org.icij.datashare.policies.Role;
                @Prefix("/api/policy-ext")
                public class PolicyExtResource {
                    @Get("/open") public String open() { return "from extension"; }
                    @Get("/admin") @Policy(role = Role.INSTANCE_ADMIN) public String admin() { return "from extension"; }
                }""");
        CommonMode mode = serverMode(home.getRoot().toPath(), extensionsDir.getRoot().toPath());
        String authorization = "Bearer " + createApiKey(mode, User.localUser("alice"));
        configure(mode.createWebConfiguration());
        waitForDatashare();

        get("/api/policy-ext/open").withHeader("Authorization", authorization).should().respond(200).contain("from extension");
        get("/api/policy-ext/admin").withHeader("Authorization", authorization).should().respond(403);
    }

    private static String createApiKey(CommonMode mode, User user) throws Exception {
        mode.get(UsersInDb.class).save(user);
        SecretKey secretKey = DatashareApiKey.generateSecretKey();
        mode.get(ApiKeyRepository.class).save(new DatashareApiKey(secretKey, user));
        return DatashareApiKey.getBase64Encoded(secretKey);
    }

    /** The warning also lists the other core routes the extension route overlaps, which change with the core. */
    private void assertReplacementLogged(String extensionRoute, String coreRoute) {
        List<String> warnings = logback.logs(RouteOverlapDetector.class);
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).startsWith("extension route " + extensionRoute + " ").contains("replaces core route " + coreRoute);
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
        configure(localMode(extensionsDir.getRoot().toString()).createWebConfiguration());
        waitForDatashare();
    }
}
