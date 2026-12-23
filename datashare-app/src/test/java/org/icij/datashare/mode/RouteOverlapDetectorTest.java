package org.icij.datashare.mode;

import net.codestory.http.annotations.Get;
import net.codestory.http.annotations.Head;
import net.codestory.http.annotations.Post;
import net.codestory.http.annotations.Prefix;
import net.codestory.http.routes.Routes;
import org.junit.Rule;
import org.junit.Test;
import org.icij.datashare.policies.Policy;
import org.icij.datashare.policies.Role;
import org.icij.datashare.test.LogbackCapturingRule;

import java.io.File;
import java.util.List;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.mode.RouteOverlapDetector.overlaps;
import static org.junit.Assert.assertThrows;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An extension route matching the same URLs as core routes or a bound folder is always logged, saying who wins. */
public class RouteOverlapDetectorTest {
    @Rule public LogbackCapturingRule logback = new LogbackCapturingRule();
    private final RouteOverlapDetector detector = new RouteOverlapDetector();

    @Prefix("/api/core")
    public static class CoreResource {
        @Get("/:id") public String get(String id) { return id; }
        @Post("/:id") public String post(String id) { return id; }
    }

    public static class CoreLiteralResource {
        @Get("/api/core/literal") public String get() { return "literal"; }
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

    public static class CorePolicyResource {
        @Policy(role = Role.PROJECT_ADMIN) @Get("/api/policy/:id") public String get(String id) { return id; }
    }

    public static class ExtWithoutPolicyResource {
        @Get("/api/policy/:id") public String get(String id) { return id; }
    }

    @Policy(role = Role.PROJECT_ADMIN)
    public static class ExtWithPolicyResource {
        @Get("/api/policy/:id") public String get(String id) { return id; }
    }

    @Test
    public void test_patterns_matching_the_same_urls_overlap() {
        assertOverlap("/version", "/version");
        assertOverlap("/api/task/:id", "/api/task/:taskId");
        assertOverlap("/api/task/ext-only", "/api/task/:id");
        assertOverlap("/api/foo?q=:q", "/api/foo");
        assertOverlap("/api/index/search/:index/stats", "/api/index/search/:path:");
        assertOverlap("/api/index/search/:path:", "/api/index/search/:index/stats");
    }

    @Test
    public void test_patterns_never_matching_the_same_url_do_not_overlap() {
        assertNoOverlap("/", "/version");
        assertNoOverlap("/api/foo", "/api/bar");
        assertNoOverlap("/api/task/:id", "/api/task/:id/result");
        assertNoOverlap("/api/other/search/x/y", "/api/index/search/:path:");
        assertNoOverlap("/api/project", "/api/project/");
        assertNoOverlap("/api/a/b/c", "/api/a/:p:?x=:y");
        assertNoOverlap("/", "/:path:");
        assertNoOverlap("/api/project/", "/api/project/:id");
    }

    @Test
    public void test_exact_duplicate_says_extension_replaces_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtSamePatternResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/core/:id", ExtSamePatternResource.class,
                "replaces", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_route_with_fewer_params_shadows_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/core/ext", ExtResource.class,
                "shadows", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_route_with_more_params_is_shadowed_by_core_route() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtShadowedResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/:any/:id", ExtShadowedResource.class,
                "is shadowed by", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_renamed_param_says_order_is_undefined() {
        detector.record(mock(Routes.class)).add(CoreResource.class);

        detector.warnOverlaps(ExtRenamedResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/core/:coreId", ExtRenamedResource.class,
                "may shadow or be shadowed by (undefined order)", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_says_when_extension_route_lacks_the_access_policy_of_the_core_route() {
        detector.record(mock(Routes.class)).add(CorePolicyResource.class);

        detector.warnOverlaps(ExtWithoutPolicyResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/policy/:id", ExtWithoutPolicyResource.class,
                "replaces", "GET /api/policy/:id", CorePolicyResource.class) + " whose access policy it lacks");
    }

    @Test
    public void test_does_not_mention_the_access_policy_when_extension_route_has_one() {
        detector.record(mock(Routes.class)).add(CorePolicyResource.class);

        detector.warnOverlaps(ExtWithPolicyResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/policy/:id", ExtWithPolicyResource.class,
                "replaces", "GET /api/policy/:id", CorePolicyResource.class));
    }

    @Test
    public void test_one_warning_lists_every_core_route_an_extension_route_overlaps() {
        detector.record(mock(Routes.class, RETURNS_SELF)).add(CoreResource.class).add(CoreLiteralResource.class);

        detector.warnOverlaps(ExtShadowedResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/:any/:id", ExtShadowedResource.class,
                "is shadowed by", "GET /api/core/:id", CoreResource.class) + ", is shadowed by core route " +
                "GET /api/core/literal (" + CoreLiteralResource.class.getName() + ")");
    }

    @Test
    public void test_extension_get_overlaps_core_head_route_on_head_requests_only() {
        detector.record(mock(Routes.class)).add(CoreHeadResource.class);

        detector.warnOverlaps(ExtGetOnHeadResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/head/:id", ExtGetOnHeadResource.class,
                "on HEAD requests may shadow or be shadowed by (undefined order)", "HEAD /api/head/:id", CoreHeadResource.class));
    }

    @Test
    public void test_records_prefix_of_two_arg_add() {
        detector.record(mock(Routes.class)).add("/p", CoreResource.class);

        detector.warnOverlaps(ExtOnPrefixedResource.class);

        assertThat(warnings()).containsOnly(warning("GET /p/api/core/x", ExtOnPrefixedResource.class,
                "shadows", "GET /p/api/core/:id", CoreResource.class));
    }

    @Test
    public void test_records_resource_added_as_an_instance() {
        detector.record(mock(Routes.class)).add(new CoreResource());

        detector.warnOverlaps(ExtSamePatternResource.class);

        assertThat(warnings()).containsOnly(warning("GET /api/core/:id", ExtSamePatternResource.class,
                "replaces", "GET /api/core/:id", CoreResource.class));
    }

    @Test
    public void test_does_not_record_a_resource_the_routes_rejected() {
        Routes delegate = mock(Routes.class);
        when(delegate.add(CoreResource.class)).thenThrow(new IllegalArgumentException("rejected"));

        assertThrows(IllegalArgumentException.class, () -> detector.record(delegate).add(CoreResource.class));
        detector.warnOverlaps(ExtSamePatternResource.class);

        assertThat(warnings()).isEmpty();
    }

    @Test
    public void test_does_not_warn_without_overlap() {
        detector.record(mock(Routes.class)).add(OtherResource.class);

        detector.warnOverlaps(ExtResource.class);

        assertThat(warnings()).isEmpty();
    }

    @Test
    public void test_warns_when_extension_get_route_hides_a_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));

        detector.warnOverlaps(ExtUnderPluginsResource.class);

        assertThat(warnings()).containsOnly("extension route GET /plugins/my-plugin/:file (" +
                ExtUnderPluginsResource.class.getName() + ") hides the files it matches under /plugins");
    }

    @Test
    public void test_warns_when_greedy_extension_route_hides_a_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));

        detector.warnOverlaps(ExtGreedyResource.class);

        assertThat(warnings()).containsOnly("extension route GET /:path: (" +
                ExtGreedyResource.class.getName() + ") hides the files it matches under /plugins");
    }

    @Test
    public void test_does_not_warn_for_route_outside_bound_folder() {
        detector.record(mock(Routes.class)).bind("/plugins", new File("plugins"));

        detector.warnOverlaps(ExtResource.class);

        assertThat(warnings()).isEmpty();
    }

    private List<String> warnings() {
        return logback.logs(RouteOverlapDetector.class);
    }

    private static void assertOverlap(String pattern, String otherPattern) {
        assertThat(overlaps(pattern, otherPattern)).as(pattern + " overlaps " + otherPattern).isTrue();
    }

    private static void assertNoOverlap(String pattern, String otherPattern) {
        assertThat(overlaps(pattern, otherPattern)).as(pattern + " does not overlap " + otherPattern).isFalse();
    }

    private static String warning(String extensionRoute, Class<?> extension, String outcome, String coreRoute, Class<?> core) {
        return "extension route " + extensionRoute + " (" + extension.getName() + ") " + outcome + " core route " +
               coreRoute + " (" + core.getName() + ")";
    }
}
