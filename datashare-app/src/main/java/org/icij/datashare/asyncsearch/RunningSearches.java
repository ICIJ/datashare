package org.icij.datashare.asyncsearch;

import java.time.Duration;
import java.util.Optional;

/** The searches whose outcome is not known yet, keyed by their Elasticsearch id. */
public interface RunningSearches {
    // twice as long as the client waits, so that only abandoned searches expire
    Duration TIME_TO_LIVE = Duration.ofMinutes(10);

    void add(String id, RunningSearch search);

    /** Atomic: when several callers remove the same search, only one gets it. */
    Optional<RunningSearch> remove(String id);
}
