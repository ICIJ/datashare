package org.icij.datashare.asyncsearch;

import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import net.codestory.http.filters.basic.BasicAuthFilter;
import net.codestory.http.security.Users;
import net.codestory.rest.Response;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.elasticsearch.client.ResponseException;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.session.DatashareUser;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.user.User;
import org.icij.datashare.web.IndexResource;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;
import org.junit.Before;
import org.junit.Test;
import java.io.IOException;
import java.util.Map;
import static org.fest.assertions.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class SearchMetricsFilterTest extends AbstractProdWebServerTest {
    // ends with "=" as Elasticsearch ids do: the client sends it percent-encoded
    private static final String STATUS_PATH = "/api/index/search/_async_search/search-id%3D%3D";
    private static final String RUNNING =
            "{\"id\":\"search-id==\",\"is_running\":true,\"start_time_in_millis\":1000}";
    private static final String FINISHED = "{\"id\":\"search-id==\",\"is_running\":false," +
            "\"start_time_in_millis\":1000,\"completion_time_in_millis\":3000}";
    private static final String FINISHED_WITHOUT_ID =
            "{\"is_running\":false,\"start_time_in_millis\":1000,\"completion_time_in_millis\":3000}";
    private static final String ACKNOWLEDGED = "{\"acknowledged\":true}";
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final RunningSearches runningSearches = new MemoryRunningSearches();
    private final Indexer indexer = mock(Indexer.class);

    @Before
    public void setUp() {
        configureWith(new SearchMetrics(registry), runningSearches);
    }

    @Test
    public void test_finished_on_submit() throws IOException {
        elasticsearchAnswers("POST", FINISHED_WITHOUT_ID);

        assertUnchanged(submit("a"), FINISHED_WITHOUT_ID);

        assertCounts("a", 1, 1, 1, 0);
    }

    @Test
    public void test_finished_on_poll_is_measured_once() throws IOException {
        elasticsearchAnswers("POST", RUNNING);
        elasticsearchAnswers("GET", RUNNING, FINISHED, FINISHED);
        elasticsearchAnswers("DELETE", ACKNOWLEDGED);

        submit("a");
        assertUnchanged(poll(), RUNNING);
        assertCounts("a", 1, 0, 0, 0);
        assertUnchanged(poll(), FINISHED);
        poll();
        assertUnchanged(deleteAs("alice"), ACKNOWLEDGED); // the client cleans up

        assertCounts("a", 1, 1, 1, 0);
    }

    @Test
    public void test_cleanup_after_finished_on_submit() throws IOException {
        elasticsearchAnswers("POST", FINISHED);
        elasticsearchAnswers("DELETE", ACKNOWLEDGED);

        submit("a");
        deleteAs("alice");

        assertCounts("a", 1, 1, 1, 0);
    }

    @Test
    public void test_cancel() throws IOException {
        elasticsearchAnswers("POST", RUNNING);
        elasticsearchAnswers("DELETE", ACKNOWLEDGED);

        submit("a");
        assertUnchanged(deleteAs("alice"), ACKNOWLEDGED);

        assertCounts("a", 1, 0, 0, 1);
    }

    @Test
    public void test_poll_answered_because_of_a_cancel_is_not_measured() throws IOException {
        elasticsearchAnswers("POST", RUNNING);
        elasticsearchAnswers("GET", FINISHED);
        when(indexer.executeRaw(eq("DELETE"), any(), any())).thenAnswer(cancel -> {
            assertUnchanged(poll(), FINISHED);
            return ACKNOWLEDGED;
        });

        submit("a");
        assertThat(deleteAs("alice").code()).isEqualTo(200);

        assertCounts("a", 1, 0, 0, 1);
    }

    @Test
    public void test_delete_from_another_user_is_ignored() throws IOException {
        elasticsearchAnswers("POST", RUNNING);
        elasticsearchAnswers("GET", FINISHED);

        submit("a");
        assertThat(deleteAs("bob").code()).isEqualTo(404);
        assertCounts("a", 1, 0, 0, 0);
        poll();

        assertCounts("a", 1, 1, 1, 0);
    }

    @Test
    public void test_delete_failing_in_elasticsearch_is_ignored() throws IOException {
        ResponseException unavailable = elasticsearchError(503, "");
        elasticsearchAnswers("POST", RUNNING);
        when(indexer.executeRaw(eq("DELETE"), any(), any())).thenThrow(unavailable).thenReturn(ACKNOWLEDGED);

        submit("a");
        assertThat(deleteAs("alice").code()).isEqualTo(503);
        assertCounts("a", 1, 0, 0, 0);
        deleteAs("alice");

        assertCounts("a", 1, 0, 0, 1);
    }

    @Test
    public void test_delete_throwing_is_ignored() throws IOException {
        elasticsearchAnswers("POST", RUNNING);
        when(indexer.executeRaw(eq("DELETE"), any(), any())).thenThrow(new IOException("timeout"))
                                                            .thenReturn(ACKNOWLEDGED);

        submit("a");
        assertThat(deleteAs("alice").code()).isEqualTo(500);
        assertCounts("a", 1, 0, 0, 0);
        deleteAs("alice");

        assertCounts("a", 1, 0, 0, 1);
    }

    @Test
    public void test_search_failed_in_elasticsearch_has_no_outcome() throws IOException {
        ResponseException failed = elasticsearchError(400, FINISHED);
        elasticsearchAnswers("POST", RUNNING);
        when(indexer.executeRaw(eq("GET"), any(), any())).thenThrow(failed);
        elasticsearchAnswers("DELETE", ACKNOWLEDGED);

        submit("a");
        assertThat(poll().code()).isEqualTo(400);
        deleteAs("alice");

        assertCounts("a", 1, 0, 0, 0);
    }

    @Test
    public void test_several_indices_are_labelled_with_their_projects() throws IOException {
        elasticsearchAnswers("POST", FINISHED);

        submit("b.entities,a");

        assertCounts("a,b", 1, 1, 1, 0);
    }

    @Test
    public void test_refused_search_is_not_measured() {
        assertThat(submit("not-granted").code()).isEqualTo(401);

        assertThat(registry.scrape()).excludes("datashare_search");
    }

    @Test
    public void test_plain_search_is_not_measured() throws IOException {
        elasticsearchAnswers("POST", "{}");

        post("/api/index/search/a/_search", "{}").withPreemptiveAuthentication("alice", "").should().respond(200);

        assertThat(registry.scrape()).excludes("datashare_search");
    }

    @Test
    public void test_unreadable_poll_is_returned_unchanged() throws IOException {
        elasticsearchAnswers("POST", RUNNING);
        elasticsearchAnswers("GET", "not json");

        submit("a");
        assertUnchanged(poll(), "not json");

        assertCounts("a", 1, 0, 0, 0);
    }

    @Test
    public void test_running_searches_failure_does_not_change_the_responses() throws IOException {
        RunningSearches failing = mock(RunningSearches.class);
        doThrow(new IllegalStateException("redis is down")).when(failing).add(any(), any());
        when(failing.remove(any())).thenThrow(new IllegalStateException("redis is down"));
        configureWith(new SearchMetrics(registry), failing);
        elasticsearchAnswers("POST", RUNNING);
        elasticsearchAnswers("GET", FINISHED);
        elasticsearchAnswers("DELETE", ACKNOWLEDGED);

        assertUnchanged(submit("a"), RUNNING);
        assertUnchanged(poll(), FINISHED);
        assertUnchanged(deleteAs("alice"), ACKNOWLEDGED);
    }

    @Test
    public void test_metrics_failure_does_not_change_the_responses() throws IOException {
        SearchMetrics failing = mock(SearchMetrics.class);
        doThrow(new IllegalStateException("metrics are down")).when(failing).finished(any(), any());
        doThrow(new IllegalStateException("metrics are down")).when(failing).cancelled(any());
        configureWith(failing, runningSearches);
        elasticsearchAnswers("POST", RUNNING);
        elasticsearchAnswers("GET", FINISHED);
        elasticsearchAnswers("DELETE", ACKNOWLEDGED);

        submit("a");
        assertUnchanged(poll(), FINISHED);
        submit("a");
        assertUnchanged(deleteAs("alice"), ACKNOWLEDGED);
    }

    private void configureWith(SearchMetrics metrics, RunningSearches searches) {
        PropertiesProvider properties = new PropertiesProvider(Map.of("mode", "SERVER"));
        IndexResource resource = new IndexResource(indexer, new MemoryAsyncSearchStore(), properties);
        configure(routes -> routes.filter(new SearchMetricsFilter(metrics, () -> searches)).add(resource)
                                  .filter(new BasicAuthFilter("/", "icij", usersGranted("a", "b"))));
    }

    private static Users usersGranted(String... projects) {
        return new Users() {
            @Override
            public net.codestory.http.security.User find(String login, String password) {
                return find(login);
            }

            @Override
            public net.codestory.http.security.User find(String login) {
                return new DatashareUser(User.localUser(login, projects));
            }
        };
    }

    private static ResponseException elasticsearchError(int status, String body) {
        ResponseException error = mock(ResponseException.class, RETURNS_DEEP_STUBS);
        when(error.getResponse().getStatusLine().getStatusCode()).thenReturn(status);
        when(error.getResponse().getEntity()).thenReturn(new StringEntity(body, ContentType.APPLICATION_JSON));
        return error;
    }

    private void elasticsearchAnswers(String method, String first, String... next) throws IOException {
        when(indexer.executeRaw(eq(method), any(), any())).thenReturn(first, next);
    }

    private Response submit(String indices) {
        return post("/api/index/search/" + indices + "/_async_search", "{}").withPreemptiveAuthentication("alice", "")
                                                                          .response();
    }

    private Response poll() {
        return get(STATUS_PATH).withPreemptiveAuthentication("alice", "").response();
    }

    private Response deleteAs(String user) {
        return delete(STATUS_PATH).withPreemptiveAuthentication(user, "").response();
    }

    private static void assertUnchanged(Response response, String expectedBody) {
        assertThat(response.code()).isEqualTo(200);
        assertThat(response.content()).isEqualTo(expectedBody);
    }

    private void assertCounts(String project, int submitted, int durations, int finished, int cancelled) {
        assertThat(registry.get("datashare.search.submitted").tag("project", project).counter().count()).isEqualTo(submitted);
        assertThat(registry.get("datashare.search.duration").tag("project", project).timer().count()).isEqualTo(durations);
        assertThat(waits(project, "finished")).isEqualTo(finished);
        assertThat(waits(project, "cancelled")).isEqualTo(cancelled);
    }

    private long waits(String project, String outcome) {
        return registry.get("datashare.search.wait").tags("project", project, "outcome", outcome).timer().count();
    }
}
