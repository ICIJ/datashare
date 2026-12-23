package org.icij.datashare.asyncsearch;

import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.icij.datashare.test.LogbackCapturingRule;
import org.junit.Rule;
import org.junit.Test;
import org.slf4j.event.Level;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import static org.fest.assertions.Assertions.assertThat;

public class SearchMetricsTest {
    private static final List<String> P = List.of("p");
    @Rule public LogbackCapturingRule logs = new LogbackCapturingRule();
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final SearchMetrics metrics = new SearchMetrics(registry, Clock.fixed(Instant.ofEpochMilli(45000), ZoneOffset.UTC));

    @Test
    public void test_each_search_is_logged_once_with_its_times() {
        metrics.submitted(P);
        metrics.finished(List.of("b", "a"), new AsyncSearchState(null, false, 1000L, 41000L));
        metrics.finished(P, new AsyncSearchState(null, false, 1000L, null));
        metrics.cancelled(new RunningSearch(P, 1000L));

        assertThat(logs.logs(Level.INFO)).containsExactly(
                "search finished project=a,b duration=40000ms wait=44000ms",
                "search finished project=p wait=44000ms",
                "search cancelled project=p wait=44000ms");
    }

    @Test
    public void test_submitted() {
        metrics.submitted(P);
        metrics.submitted(P);

        assertThat(registry.scrape()).contains("datashare_search_submitted_total{project=\"p\",} 2.0");
    }

    @Test
    public void test_finished() {
        metrics.finished(P, new AsyncSearchState(null, false, 1000L, 41000L));

        String scrape = registry.scrape();
        assertThat(scrape).contains("datashare_search_duration_seconds_count{project=\"p\",} 1.0");
        assertThat(scrape).contains("datashare_search_duration_seconds_sum{project=\"p\",} 40.0");
        assertThat(scrape).contains("datashare_search_duration_seconds_bucket{project=\"p\",le=\"30.0\",} 0.0");
        assertThat(scrape).contains("datashare_search_duration_seconds_bucket{project=\"p\",le=\"60.0\",} 1.0");
    }

    @Test
    public void test_no_completion() {
        metrics.submitted(P);
        metrics.finished(P, new AsyncSearchState(null, false, 1000L, null));

        assertThat(registry.scrape()).contains("datashare_search_duration_seconds_count{project=\"p\",} 0.0");
    }

    @Test
    public void test_wait_finished() {
        metrics.finished(P, new AsyncSearchState(null, false, 1000L, 41000L));

        assertThat(registry.scrape()).contains("datashare_search_wait_seconds_sum{outcome=\"finished\",project=\"p\",} 44.0");
    }

    @Test
    public void test_wait_finished_without_completion_time() {
        metrics.finished(P, new AsyncSearchState(null, false, 1000L, null));

        assertThat(registry.scrape()).contains("datashare_search_wait_seconds_sum{outcome=\"finished\",project=\"p\",} 44.0");
    }

    @Test
    public void test_wait_cancelled() {
        metrics.cancelled(new RunningSearch(P, 1000L));

        assertThat(registry.scrape()).contains("datashare_search_wait_seconds_sum{outcome=\"cancelled\",project=\"p\",} 44.0");
    }

    @Test
    public void test_wait_clock_behind() {
        metrics.finished(P, new AsyncSearchState(null, false, 46000L, 46500L));

        assertThat(registry.scrape())
                .contains("datashare_search_wait_seconds_count{outcome=\"finished\",project=\"p\",} 1.0")
                .contains("datashare_search_wait_seconds_sum{outcome=\"finished\",project=\"p\",} 0.0");
    }

    @Test
    public void test_one_project() {
        metrics.submitted(List.of("alice-datashare"));

        assertThat(registry.scrape()).contains("datashare_search_submitted_total{project=\"alice-datashare\",} 1.0");
    }

    @Test
    public void test_projects_are_combined_in_any_order() {
        metrics.submitted(List.of("b", "a"));
        metrics.submitted(List.of("a", "b"));

        assertThat(registry.scrape()).contains("datashare_search_submitted_total{project=\"a,b\",} 2.0");
    }

    @Test
    public void test_repeated_project() {
        metrics.submitted(List.of("a", "a"));

        assertThat(registry.scrape()).contains("datashare_search_submitted_total{project=\"a\",} 1.0");
    }

    @Test
    public void test_projects_are_counted_independently() {
        metrics.submitted(List.of("a"));
        metrics.submitted(List.of("a"));
        metrics.submitted(List.of("b"));

        assertThat(registry.scrape())
                .contains("datashare_search_submitted_total{project=\"a\",} 2.0")
                .contains("datashare_search_submitted_total{project=\"b\",} 1.0");
    }

    @Test
    public void test_all_series_of_a_project_start_with_its_first_submit() {
        metrics.submitted(P);

        assertThat(registry.scrape())
                .contains("datashare_search_duration_seconds_count{project=\"p\",} 0.0")
                .contains("datashare_search_wait_seconds_count{outcome=\"finished\",project=\"p\",} 0.0")
                .contains("datashare_search_wait_seconds_count{outcome=\"cancelled\",project=\"p\",} 0.0");
    }

    @Test
    public void test_nothing_exposed_before_the_first_search() {
        assertThat(registry.scrape()).excludes("datashare_search");
    }
}
