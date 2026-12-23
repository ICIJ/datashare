package org.icij.datashare.asyncsearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.icij.datashare.json.JsonObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.util.Optional;

/**
 * The fields of an Elasticsearch async search response needed to measure it. The completion time is null while the
 * search runs, and when Elasticsearch does not send it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AsyncSearchState(@JsonProperty("id") String id, @JsonProperty(
        "is_running") Boolean running, @JsonProperty("start_time_in_millis") Long startedAtMillis, @JsonProperty(
        "completion_time_in_millis") Long completedAtMillis) {
    private static final Logger LOGGER = LoggerFactory.getLogger(AsyncSearchState.class);

    /** Never throws: returns empty when the response cannot be read, so that metrics never fail a search. */
    public static Optional<AsyncSearchState> parse(Object response) {
        if (!(response instanceof String json)) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(JsonObjectMapper.readValue(json, AsyncSearchState.class))
                           .filter(state -> state.running != null && state.startedAtMillis != null);
        } catch (IOException e) {
            // the exception message can quote the response, so only its type is logged
            LOGGER.debug("cannot read async search state: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public boolean finished() {
        return !running;
    }
}
