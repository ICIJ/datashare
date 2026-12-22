package org.icij.datashare.mode;

import net.codestory.http.routes.Routes;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.InOrder;
import org.icij.datashare.EnvUtils;
import org.icij.datashare.cli.DatashareCli;
import org.icij.datashare.policies.Policy;
import org.icij.datashare.policies.PolicyAnnotation;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;

import java.util.HashMap;
import java.util.Map;

import static java.lang.String.format;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.test.JarUtil.createJar;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

/** Extensions are registered after every core route: they win identical routes, get the mode's around-annotations, and each overlap is logged. */
public class CommonModeExtensionRoutesTest extends AbstractProdWebServerTest {
    @Rule public TemporaryFolder extensionsDir = new TemporaryFolder();
    @Rule public LogCapture warnings = new LogCapture(RouteOverlapDetector.class);

    @Test
    public void test_extension_overrides_root_resource_route_and_warns() throws Exception {
        startLocalModeWithExtension("""
                package org.icij.datashare.ext.version;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/")
                public class VersionExtResource {
                    @Get("version") public String version() { return "ext version"; }
                }""");

        get("/version").should().respond(200).contain("ext version");
        assertThat(warnings.messages()).contains("extension route GET /version (org.icij.datashare.ext.version.VersionExtResource) " +
                                                 "replaces core route GET /version (org.icij.datashare.web.RootResource)");
    }

    @Test
    public void test_extension_overrides_mode_route_and_warns() throws Exception {
        startLocalModeWithExtension("""
                package org.icij.datashare.ext.task;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/api/task")
                public class TaskExtResource {
                    @Get("/:id") public String task(String id) { return "ext task " + id; }
                }""");

        get("/api/task/42").should().respond(200).contain("ext task 42");
        assertThat(warnings.messages()).contains("extension route GET /api/task/:id (org.icij.datashare.ext.task.TaskExtResource) " +
                                                 "replaces core route GET /api/task/:id (org.icij.datashare.web.TaskResource)");
    }

    @Test
    public void test_non_overlapping_extension_does_not_warn() throws Exception {
        startLocalModeWithExtension("""
                package org.icij.datashare.ext.foo;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/foo-ext")
                public class FooExtResource {
                    @Get("url") public String url() { return "foo"; }
                }""");

        get("/foo-ext/url").should().respond(200).contain("foo");
        assertThat(warnings.messages()).isEmpty();
    }

    @Test
    public void test_server_mode_adds_extensions_after_registering_policy_annotations() throws Exception {
        createJar(extensionsDir.getRoot().toPath(), "extension", """
                package org.icij.datashare.ext.policy;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/policy-ext")
                public class PolicyExtResource {
                    @Get("url") public String url() { return "policy"; }
                }""");
        Routes routes = mock(Routes.class, RETURNS_SELF);

        serverMode().createWebConfiguration().configure(routes);

        // fluent-http binds around-annotations to a route when it is added, so the order is what enforces @Policy
        InOrder order = inOrder(routes);
        order.verify(routes).registerAroundAnnotation(eq(Policy.class), any(PolicyAnnotation.class));
        order.verify(routes).add(argThat((Class<?> c) -> c.getName().equals("org.icij.datashare.ext.policy.PolicyExtResource")));
    }

    private void startLocalModeWithExtension(String source) throws Exception {
        createJar(extensionsDir.getRoot().toPath(), "extension", source);
        Map<String, Object> properties = new HashMap<>(Map.of(
                "mode", "LOCAL",
                "dataDir", getClass().getResource("/data").getPath(),
                "extensionsDir", extensionsDir.getRoot().toString(),
                "pluginsDir", getClass().getResource("/plugins").getPath(),
                "redisAddress", EnvUtils.resolveUri("redis", "redis://redis:6379"),
                "elasticsearchAddress", EnvUtils.resolveUri("elasticsearch", "http://elasticsearch:9200"),
                "messageBusAddress", "amqp://admin:s3cret@rabbitmq:5672"));
        configure(CommonMode.create(properties).createWebConfiguration());
        waitForDatashare();
    }

    private CommonMode serverMode() {
        String home = extensionsDir.getRoot().toString();
        String[] args = {"--mode=SERVER", format("--dataSourceUrl=jdbc:sqlite:file:%s/db.db", home),
                format("--pluginsDir=%s", home), format("--extensionsDir=%s", home)};
        return CommonMode.create(new DatashareCli().parseArguments(args).properties);
    }
}
