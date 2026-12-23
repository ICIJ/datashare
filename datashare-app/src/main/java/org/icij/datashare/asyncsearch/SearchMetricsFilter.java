package org.icij.datashare.asyncsearch;

import com.google.inject.Inject;
import com.google.inject.Provider;
import net.codestory.http.Context;
import net.codestory.http.filters.Filter;
import net.codestory.http.filters.PayloadSupplier;
import net.codestory.http.payload.Payload;
import org.icij.datashare.utils.IndexAccessVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.List;
import java.util.Optional;

/**
 * Measures the async searches going through {@link org.icij.datashare.web.IndexResource}, from the outside: it reads
 * the responses and never changes them. A failure to measure never fails a request.
 *
 * A search has a single outcome, given by whoever removes it from the {@link RunningSearches}: the first poll that
 * finds it finished, or a DELETE. The client also sends a DELETE to clean up a finished search. That one finds
 * nothing to remove, so it is not measured.
 */
public class SearchMetricsFilter implements Filter {
    private static final Logger LOGGER = LoggerFactory.getLogger(SearchMetricsFilter.class);
    private static final String SEARCH_PATH = "/api/index/search/";
    private final SearchMetrics metrics;
    // a provider, so that Redis being down does not prevent the server from starting
    private final Provider<RunningSearches> runningSearches;

    @Inject
    public SearchMetricsFilter(SearchMetrics metrics, Provider<RunningSearches> runningSearches) {
        this.metrics = metrics;
        this.runningSearches = runningSearches;
    }

    @Override
    public boolean matches(String uri, Context context) {
        return uri.startsWith(SEARCH_PATH) && uri.contains("_async_search");
    }

    @Override
    public Payload apply(String uri, Context context, PayloadSupplier nextFilter) throws Exception {
        String path = uri.substring(SEARCH_PATH.length());
        String method = context.method();
        if ("POST".equals(method) && IndexAccessVerifier.isAsyncSearchSubmit(path)) {
            Payload payload = nextFilter.get();
            safely(() -> measureSubmit(path, payload));
            return payload;
        }
        if ("GET".equals(method) && IndexAccessVerifier.isAsyncSearchStatusPath(path)) {
            Payload payload = nextFilter.get();
            safely(() -> measurePoll(IndexAccessVerifier.asyncSearchId(path), payload));
            return payload;
        }
        if ("DELETE".equals(method) && IndexAccessVerifier.isAsyncSearchStatusPath(path)) {
            return measureCancel(IndexAccessVerifier.asyncSearchId(path), nextFilter);
        }
        return nextFilter.get();
    }

    private void measureSubmit(String path, Payload payload) {
        if (!payload.isSuccess()) {
            return;
        }
        List<String> projects = IndexAccessVerifier.baseProjects(path.split("/")[0]);
        metrics.submitted(projects);
        AsyncSearchState.parse(payload.rawContent()).ifPresent(state -> {
            if (state.finished()) {
                metrics.finished(projects, state);
            } else if (state.id() != null) {
                runningSearches.get().add(state.id(), new RunningSearch(projects, state.startedAtMillis()));
            }
        });
    }

    // Elasticsearch answers the poll of a failed search with an error status: that search is over but not measured, and
    // must be forgotten, or its cleanup would count as a cancel.
    private void measurePoll(String id, Payload payload) {
        AsyncSearchState.parse(payload.rawContent()).filter(AsyncSearchState::finished).ifPresent(
                state -> runningSearches.get().remove(id).filter(search -> payload.isSuccess())
                                        .ifPresent(search -> metrics.finished(search.projects, state)));
    }

    // The search is removed before the DELETE reaches Elasticsearch: cancelling makes a pending poll return a truncated
    // result marked as finished, which must not be measured. It is put back when the DELETE is refused.
    private Payload measureCancel(String id, PayloadSupplier nextFilter) throws Exception {
        Optional<RunningSearch> search = removeSafely(id);
        boolean cancelled = false;
        try {
            Payload payload = nextFilter.get();
            cancelled = payload.isSuccess();
            return payload;
        } finally {
            if (search.isPresent()) {
                RunningSearch removed = search.get();
                safely(cancelled ? () -> metrics.cancelled(removed) : () -> runningSearches.get().add(id, removed));
            }
        }
    }

    private Optional<RunningSearch> removeSafely(String id) {
        try {
            return runningSearches.get().remove(id);
        } catch (RuntimeException e) {
            logFailure(e);
            return Optional.empty();
        }
    }

    private static void safely(Runnable measure) {
        try {
            measure.run();
        } catch (RuntimeException e) {
            logFailure(e);
        }
    }

    // the exception message can quote the response, so only its type is logged
    private static void logFailure(RuntimeException e) {
        LOGGER.warn("cannot measure async search: {}", e.getClass().getSimpleName());
    }
}
