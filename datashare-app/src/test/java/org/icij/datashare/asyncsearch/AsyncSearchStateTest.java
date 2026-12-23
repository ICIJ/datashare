package org.icij.datashare.asyncsearch;

import org.junit.Test;
import java.util.Optional;
import static org.fest.assertions.Assertions.assertThat;

public class AsyncSearchStateTest {
    @Test
    public void test_finished() {
        assertThat(AsyncSearchState.parse("{\"is_running\":false,\"start_time_in_millis\":1000,"
                + "\"completion_time_in_millis\":1019,\"response\":{\"took\":19}}"))
                .isEqualTo(Optional.of(new AsyncSearchState(null, false, 1000L, 1019L)));
    }

    @Test
    public void test_running() {
        assertThat(AsyncSearchState.parse("{\"id\":\"x\",\"is_running\":true,\"start_time_in_millis\":1000,\"response\":{}}"))
                .isEqualTo(Optional.of(new AsyncSearchState("x", true, 1000L, null)));
    }

    @Test
    public void test_fields_after_the_response() {
        assertThat(AsyncSearchState.parse("{\"response\":{\"took\":19,\"hits\":[{}]},\"is_running\":false,"
                + "\"start_time_in_millis\":1000,\"completion_time_in_millis\":1019}"))
                .isEqualTo(Optional.of(new AsyncSearchState(null, false, 1000L, 1019L)));
    }

    @Test
    public void test_nested_fields_are_ignored() {
        assertThat(AsyncSearchState.parse("{\"response\":{\"is_running\":false,\"start_time_in_millis\":1}}"))
                .isEqualTo(Optional.empty());
    }

    @Test
    public void test_no_completion_time() {
        assertThat(AsyncSearchState.parse("{\"is_running\":false,\"start_time_in_millis\":1000}"))
                .isEqualTo(Optional.of(new AsyncSearchState(null, false, 1000L, null)));
    }

    @Test
    public void test_id_after_the_other_fields() {
        assertThat(AsyncSearchState.parse("{\"is_running\":true,\"start_time_in_millis\":1000,\"id\":\"x\"}"))
                .isEqualTo(Optional.of(new AsyncSearchState("x", true, 1000L, null)));
    }

    @Test
    public void test_unusable() {
        for (Object response : new Object[]{null, 12, "", "null", "not json", "[]", "{}",
                "{\"is_running\":false,\"start_time_in_millis\":"}) {
            assertThat(AsyncSearchState.parse(response)).isEqualTo(Optional.empty());
        }
    }
}
