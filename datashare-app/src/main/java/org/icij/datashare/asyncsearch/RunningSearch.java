package org.icij.datashare.asyncsearch;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * What the metrics need to remember of a search until its outcome is known. Not a record, for the reason given in
 * {@link AsyncSearchOwner}.
 */
public class RunningSearch {
    public final List<String> projects;
    /** Epoch millis on the Elasticsearch clock. */
    public final long startedAtMillis;

    @JsonCreator
    public RunningSearch(@JsonProperty("projects") List<String> projects,
                         @JsonProperty("startedAtMillis") long startedAtMillis) {
        this.projects = List.copyOf(projects);
        this.startedAtMillis = startedAtMillis;
    }
}
