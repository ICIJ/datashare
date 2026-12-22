package org.icij.datashare.mode;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.icij.datashare.EnvUtils;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.test.JarUtil.createJar;

public class CommonModeExtensionRoutesTest extends AbstractProdWebServerTest {
    @Rule public TemporaryFolder extensionsDir = new TemporaryFolder();
    private final Logger logger = (Logger) LoggerFactory.getLogger(RouteOverlapDetector.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @Before public void setUp() { appender.start(); logger.addAppender(appender); }
    @After public void tearDown() { logger.detachAppender(appender); }

    @Test
    public void extension_overrides_root_resource_route_and_warns() throws Exception {
        startWithExtension("""
                package org.icij.datashare.ext.version;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/")
                public class VersionExtResource {
                    @Get("version") public String version() { return "ext version"; }
                }""");

        get("/version").should().respond(200).contain("ext version");
        assertThat(warnings().stream().anyMatch(w -> w.contains("/version") && w.contains("RootResource"))).isTrue();
    }

    @Test
    public void extension_overrides_mode_route_and_warns() throws Exception {
        startWithExtension("""
                package org.icij.datashare.ext.task;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/api/task")
                public class TaskExtResource {
                    @Get("/:id") public String task(String id) { return "ext task " + id; }
                }""");

        get("/api/task/42").should().respond(200).contain("ext task 42");
        assertThat(warnings().stream().anyMatch(w -> w.contains("/api/task/:id") && w.contains("TaskResource"))).isTrue();
    }

    @Test
    public void non_overlapping_extension_does_not_warn() throws Exception {
        startWithExtension("""
                package org.icij.datashare.ext.foo;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/foo-ext")
                public class FooExtResource {
                    @Get("url") public String url() { return "foo"; }
                }""");

        get("/foo-ext/url").should().respond(200).contain("foo");
        assertThat(warnings()).isEmpty();
    }

    private void startWithExtension(String source) throws Exception {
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

    private List<String> warnings() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
