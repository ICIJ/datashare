package org.icij.datashare.mode;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import net.codestory.http.annotations.Get;
import net.codestory.http.annotations.Post;
import net.codestory.http.annotations.Prefix;
import net.codestory.http.routes.Routes;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.List;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.mode.RouteOverlapDetector.overlaps;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class RouteOverlapDetectorTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(RouteOverlapDetector.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final RouteOverlapDetector detector = new RouteOverlapDetector();

    @Prefix("/api/core")
    public static class CoreResource {
        @Get("/:id") public String get(String id) { return id; }
        @Post("/:id") public String post(String id) { return id; }
    }

    public static class OtherResource {
        @Get("/other") public String other() { return "other"; }
    }

    public static class ExtResource {
        @Get("/api/core/ext") public String ext() { return "ext"; }
    }

    public static class ExtOnPrefixedResource {
        @Get("/p/api/core/x") public String ext() { return "ext"; }
    }

    @Before public void setUp() { appender.start(); logger.addAppender(appender); }
    @After public void tearDown() { logger.detachAppender(appender); }

    private List<String> warnings() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test public void same_pattern_overlaps() { assertThat(overlaps("/version", "/version")).isTrue(); }
    @Test public void renamed_param_overlaps() { assertThat(overlaps("/api/task/:id", "/api/task/:taskId")).isTrue(); }
    @Test public void literal_shadows_param() { assertThat(overlaps("/api/task/ext-only", "/api/task/:id")).isTrue(); }
    @Test public void query_string_is_ignored() { assertThat(overlaps("/api/foo?q=:q", "/api/foo")).isTrue(); }
    @Test public void root_does_not_overlap_version() { assertThat(overlaps("/", "/version")).isFalse(); }
    @Test public void different_literals_do_not_overlap() { assertThat(overlaps("/api/foo", "/api/bar")).isFalse(); }
    @Test public void different_length_does_not_overlap() { assertThat(overlaps("/api/task/:id", "/api/task/:id/result")).isFalse(); }

    @Test public void greedy_param_swallows_longer_pattern() { assertThat(overlaps("/api/index/search/:index/stats", "/api/index/search/:path:")).isTrue(); }
    @Test public void greedy_param_is_symmetric() { assertThat(overlaps("/api/index/search/:path:", "/api/index/search/:index/stats")).isTrue(); }
    @Test public void greedy_param_needs_same_prefix() { assertThat(overlaps("/api/other/search/x/y", "/api/index/search/:path:")).isFalse(); }

    public static class ExtRenamedResource {
        @Get("/api/core/:coreId") public String ext(String id) { return id; }
    }

    public static class ExtSamePatternResource {
        @Get("/api/core/:id") public String ext(String id) { return id; }
    }

    @Test
    public void exact_duplicate_says_extension_replaces_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);
        detector.warnOverlaps(ExtSamePatternResource.class);
        assertThat(warnings().get(0)).contains("replaces");
    }

    @Test
    public void renamed_param_does_not_claim_extension_wins() {
        detector.record(mock(Routes.class)).add(CoreResource.class);
        detector.warnOverlaps(ExtRenamedResource.class);
        assertThat(warnings().get(0)).excludes("replaces").contains("shadow");
    }

    public static class ExtUnderPluginsResource {
        @Get("/plugins/my-plugin/:file") public String get(String file) { return file; }
        @Post("/plugins/my-plugin/:file") public String post(String file) { return file; }
    }

    @Test
    public void warns_when_extension_get_route_hides_a_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));
        detector.warnOverlaps(ExtUnderPluginsResource.class);
        assertThat(warnings()).hasSize(1);
        assertThat(warnings().get(0)).contains("GET").contains("/plugins/my-plugin/:file").contains("ExtUnderPluginsResource")
                .contains("/plugins");
    }

    @Test
    public void does_not_warn_for_route_outside_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));
        detector.warnOverlaps(ExtResource.class);
        assertThat(warnings()).isEmpty();
    }

    @Test
    public void warns_on_extension_route_over_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);
        detector.warnOverlaps(ExtResource.class);
        assertThat(warnings()).hasSize(1);
        assertThat(warnings().get(0)).contains("GET").contains("ExtResource").contains("/api/core/ext")
                .contains("CoreResource").contains("/api/core/:id");
    }

    @Test
    public void records_prefix_of_two_arg_add() {
        detector.record(mock(Routes.class)).add("/p", CoreResource.class);
        detector.warnOverlaps(ExtOnPrefixedResource.class);
        assertThat(warnings()).hasSize(1);
    }

    @Test
    public void records_chained_adds() {
        Routes delegate = mock(Routes.class);
        when(delegate.add(any(Class.class))).thenReturn(delegate);
        detector.record(delegate).add(OtherResource.class).add(CoreResource.class);
        detector.warnOverlaps(ExtResource.class);
        assertThat(warnings()).hasSize(1);
    }

    @Test
    public void does_not_warn_without_overlap() {
        detector.record(mock(Routes.class)).add(OtherResource.class);
        detector.warnOverlaps(ExtResource.class);
        assertThat(warnings()).isEmpty();
    }
}
