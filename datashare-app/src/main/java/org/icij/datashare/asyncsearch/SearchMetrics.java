package org.icij.datashare.asyncsearch;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

/**
 * Search meters, labelled with the searched projects and, for the waits, the outcome. Also logs one line for each
 * search, to find the slow ones. No user or query text must leak into either.
 */
@Singleton
public class SearchMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger(SearchMetrics.class);
    private static final Duration[] DURATION_BUCKETS =
            LongStream.of(100, 250, 500, 1_000, 2_500, 5_000, 10_000, 30_000, 60_000, 120_000, 300_000)
                      .mapToObj(Duration::ofMillis).toArray(Duration[]::new);
    private final MeterRegistry registry;
    private final Clock clock;
    private final Map<String, ProjectMeters> metersByProject = new ConcurrentHashMap<>();

    private record ProjectMeters(Counter submitted, Timer duration, Timer finishedWait, Timer cancelledWait) {}

    @Inject
    public SearchMetrics(PrometheusMeterRegistry registry) {
        this(registry, Clock.systemUTC());
    }

    SearchMetrics(MeterRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock;
    }

    public void submitted(List<String> projects) {
        meters(projects).submitted().increment();
    }

    /** Records the Elasticsearch duration of a finished search, and how long the user waited for it. */
    public void finished(List<String> projects, AsyncSearchState state) {
        ProjectMeters meters = meters(projects);
        long wait = recordWait(meters.finishedWait(), state.startedAtMillis());
        if (state.completedAtMillis() == null) {
            LOGGER.info("search finished project={} wait={}ms", projectNames(projects), wait);
            return;
        }
        long duration = state.completedAtMillis() - state.startedAtMillis();
        meters.duration().record(Duration.ofMillis(duration));
        LOGGER.info("search finished project={} duration={}ms wait={}ms", projectNames(projects), duration, wait);
    }

    public void cancelled(RunningSearch search) {
        long wait = recordWait(meters(search.projects).cancelledWait(), search.startedAtMillis);
        LOGGER.info("search cancelled project={} wait={}ms", projectNames(search.projects), wait);
    }

    private ProjectMeters meters(List<String> projects) {
        // every combination of projects adds its own series: cap them if Prometheus gets too many
        return metersByProject.computeIfAbsent(projectNames(projects), this::register);
    }

    private static String projectNames(List<String> projects) {
        return projects.stream().distinct().sorted().collect(Collectors.joining(","));
    }

    private ProjectMeters register(String project) {
        Counter submitted =
                Counter.builder("datashare.search.submitted").description("Async searches submitted to Elasticsearch")
                       .tag("project", project).register(registry);
        Timer duration = Timer.builder("datashare.search.duration")
                              .description("Elasticsearch duration of finished async searches").tag("project", project)
                              .serviceLevelObjectives(DURATION_BUCKETS).register(registry);
        return new ProjectMeters(submitted, duration, waitTimer(project, "finished"), waitTimer(project, "cancelled"));
    }

    private Timer waitTimer(String project, String outcome) {
        return Timer.builder("datashare.search.wait").description("Time users waited for async searches")
                    .tag("project", project).tag("outcome", outcome).serviceLevelObjectives(DURATION_BUCKETS)
                    .register(registry);
    }

    // the start time comes from the Elasticsearch clock, which can be ahead of ours
    private long recordWait(Timer timer, long startedAtMillis) {
        long wait = Math.max(0, clock.millis() - startedAtMillis);
        timer.record(Duration.ofMillis(wait));
        return wait;
    }
}
