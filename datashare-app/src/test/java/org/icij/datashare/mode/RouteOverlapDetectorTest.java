package org.icij.datashare.mode;

import net.codestory.http.annotations.Get;
import net.codestory.http.annotations.Head;
import net.codestory.http.annotations.Post;
import net.codestory.http.annotations.Prefix;
import net.codestory.http.routes.Routes;
import org.junit.Rule;
import org.junit.Test;

import java.io.File;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.mode.RouteOverlapDetector.overlaps;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An extension route matching the same URLs as a core route or a bound folder is always logged, saying who wins. */
public class RouteOverlapDetectorTest {
    @Rule public LogCapture warnings = new LogCapture(RouteOverlapDetector.class);
    private final RouteOverlapDetector detector = new RouteOverlapDetector();

    @Prefix("/api/core")
    public static class CoreResource {
        @Get("/:id") public String get(String id) { return id; }
        @Post("/:id") public String post(String id) { return id; }
    }

    public static class CoreHeadResource {
        @Head("/api/head/:id") public String head(String id) { return id; }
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

    public static class ExtRenamedResource {
        @Get("/api/core/:coreId") public String ext(String id) { return id; }
    }

    public static class ExtSamePatternResource {
        @Get("/api/core/:id") public String ext(String id) { return id; }
    }

    public static class ExtShadowedResource {
        @Get("/api/:any/:id") public String ext(String any, String id) { return id; }
    }

    public static class ExtGetOnHeadResource {
        @Get("/api/head/:id") public String ext(String id) { return id; }
    }

    public static class ExtUnderPluginsResource {
        @Get("/plugins/my-plugin/:file") public String get(String file) { return file; }
        @Post("/plugins/my-plugin/:file") public String post(String file) { return file; }
    }

    public static class ExtGreedyResource {
        @Get("/:path:") public String get(String path) { return path; }
    }

    @Test public void test_same_pattern_overlaps() { assertThat(overlaps("/version", "/version")).isTrue(); }
    @Test public void test_renamed_param_overlaps() { assertThat(overlaps("/api/task/:id", "/api/task/:taskId")).isTrue(); }
    @Test public void test_literal_shadows_param() { assertThat(overlaps("/api/task/ext-only", "/api/task/:id")).isTrue(); }
    @Test public void test_query_string_is_ignored() { assertThat(overlaps("/api/foo?q=:q", "/api/foo")).isTrue(); }
    @Test public void test_root_does_not_overlap_version() { assertThat(overlaps("/", "/version")).isFalse(); }
    @Test public void test_different_literals_do_not_overlap() { assertThat(overlaps("/api/foo", "/api/bar")).isFalse(); }
    @Test public void test_different_length_does_not_overlap() { assertThat(overlaps("/api/task/:id", "/api/task/:id/result")).isFalse(); }
    @Test public void test_greedy_param_swallows_longer_pattern() { assertThat(overlaps("/api/index/search/:index/stats", "/api/index/search/:path:")).isTrue(); }
    @Test public void test_greedy_param_is_symmetric() { assertThat(overlaps("/api/index/search/:path:", "/api/index/search/:index/stats")).isTrue(); }
    @Test public void test_greedy_param_needs_same_prefix() { assertThat(overlaps("/api/other/search/x/y", "/api/index/search/:path:")).isFalse(); }

    @Test
    public void test_exact_duplicate_says_extension_replaces_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtSamePatternResource.class);

        assertThat(warnings.messages()).containsOnly(warning("GET /api/core/:id", ExtSamePatternResource.class,
                "replaces", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_route_with_fewer_params_shadows_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtResource.class);

        assertThat(warnings.messages()).containsOnly(warning("GET /api/core/ext", ExtResource.class,
                "shadows", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_route_with_more_params_is_shadowed_by_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtShadowedResource.class);

        assertThat(warnings.messages()).containsOnly(warning("GET /api/:any/:id", ExtShadowedResource.class,
                "is shadowed by", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_renamed_param_says_order_is_undefined() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtRenamedResource.class);

        assertThat(warnings.messages()).containsOnly(warning("GET /api/core/:coreId", ExtRenamedResource.class,
                "may shadow or be shadowed by (undefined order)", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_extension_get_overlaps_core_head_route() {
        detector.record(mock(Routes.class)).add(CoreHeadResource.class);

        detector.warnOverlaps(ExtGetOnHeadResource.class);

        assertThat(warnings.messages()).containsOnly(warning("GET /api/head/:id", ExtGetOnHeadResource.class,
                "may shadow or be shadowed by (undefined order)", "HEAD /api/head/:id", CoreHeadResource.class));
    }

    @Test
    public void test_records_prefix_of_two_arg_add() {
        detector.record(mock(Routes.class)).add("/p", CoreResource.class);

        detector.warnOverlaps(ExtOnPrefixedResource.class);

        assertThat(warnings.messages()).hasSize(1);
    }

    @Test
    public void test_records_resource_added_as_an_instance() {
        detector.record(mock(Routes.class)).add(new CoreResource());

        detector.warnOverlaps(ExtSamePatternResource.class);

        assertThat(warnings.messages()).hasSize(1);
    }

    @Test
    public void test_records_chained_adds() {
        Routes delegate = mock(Routes.class);
        when(delegate.add(any(Class.class))).thenReturn(delegate);

        detector.record(delegate).add(OtherResource.class).add(CoreResource.class);
        detector.warnOverlaps(ExtResource.class);

        assertThat(warnings.messages()).hasSize(1);
    }

    @Test
    public void test_does_not_warn_without_overlap() {
        detector.record(mock(Routes.class)).add(OtherResource.class);

        detector.warnOverlaps(ExtResource.class);

        assertThat(warnings.messages()).isEmpty();
    }

    @Test
    public void test_warns_when_extension_get_route_hides_a_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));

        detector.warnOverlaps(ExtUnderPluginsResource.class);

        assertThat(warnings.messages()).containsOnly("extension route GET /plugins/my-plugin/:file (" +
                ExtUnderPluginsResource.class.getName() + ") hides the files served under /plugins");
    }

    @Test
    public void test_warns_when_greedy_extension_route_hides_a_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));

        detector.warnOverlaps(ExtGreedyResource.class);

        assertThat(warnings.messages()).containsOnly("extension route GET /:path: (" +
                ExtGreedyResource.class.getName() + ") hides the files served under /plugins");
    }

    @Test
    public void test_does_not_warn_for_route_outside_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));

        detector.warnOverlaps(ExtResource.class);

        assertThat(warnings.messages()).isEmpty();
    }

    private static String warning(String extensionRoute, Class<?> extension, String outcome, String coreRoute, Class<?> core) {
        return "extension route " + extensionRoute + " (" + extension.getName() + ") " + outcome + " core route " +
               coreRoute + " (" + core.getName() + ")";
    }
}
