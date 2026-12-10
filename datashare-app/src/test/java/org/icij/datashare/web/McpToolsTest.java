package org.icij.datashare.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.codestory.http.filters.basic.BasicAuthFilter;
import net.codestory.http.security.Users;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.Repository;
import org.icij.datashare.asynctasks.Task;
import org.icij.datashare.asynctasks.TaskFilters;
import org.icij.datashare.asynctasks.TaskManager;
import org.icij.datashare.cli.Mode;
import org.icij.datashare.batch.BatchDownload;
import org.icij.datashare.batch.BatchSearchRepository;
import org.icij.datashare.project.ProjectAccessService;
import org.icij.datashare.project.admin.ProjectAdminService;
import org.icij.datashare.policies.TaskPolicyChecker;
import org.icij.datashare.session.DatashareUser;
import org.icij.datashare.session.McpProjectScopeFilter;
import org.icij.datashare.session.ScopedUser;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.DocumentBuilder;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.ExtractedText;
import org.icij.datashare.utils.DocumentSourceAccess;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.tasks.DatashareTaskFactory;
import org.icij.datashare.tasks.TaskFinder;
import org.icij.datashare.text.Tag;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.user.User.localUser;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.initMocks;

public class McpToolsTest extends AbstractProdWebServerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    @Mock Repository repository;
    @Mock Indexer indexer;
    @Mock TaskManager taskManager;
    @Mock ProjectAdminService projectAdminService;
    @Mock BatchSearchRepository batchSearchRepository;
    private final Set<String> closedToMcp = new HashSet<>();
    private final PropertiesProvider propertiesProvider = new PropertiesProvider(Map.of("mode", Mode.SERVER.name()));

    @Before
    public void setUp() {
        initMocks(this);
    }

    private Set<McpTool> mcpTools() {
        TaskFinder taskFinder = new TaskFinder(taskManager, batchSearchRepository);
        ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider,
                                                              projectAdminService);
        DocumentSourceAccess sources = new DocumentSourceAccess(repository, indexer, propertiesProvider);
        DocumentResource documentResource = new DocumentResource(repository, indexer, propertiesProvider, sources);
        TaskResource taskResource = new TaskResource(mock(DatashareTaskFactory.class), taskManager, propertiesProvider,
                                                     batchSearchRepository, taskFinder);
        McpIndexSearch indexSearch = new McpIndexSearch(indexer);
        McpTagByQuery tagByQuery = new McpTagByQuery(indexSearch);
        return Set.of(new McpListProjectsTool(projectResource),
                      new McpSearchDocumentsTool(indexSearch),
                      new McpGetDocumentTool(documentResource),
                      new McpGetDocumentSourceTool(sources),
                      new McpListTasksTool(taskResource),
                      new McpStopTaskTool(taskResource, taskManager, TaskPolicyChecker.ALLOW_ALL),
                      new McpTagDocumentsTool(documentResource, tagByQuery),
                      new McpUntagDocumentsTool(documentResource, tagByQuery),
                      new McpListTagsTool(documentResource));
    }

    private void serveAs(String login, String... projects) {
        serveAsUser(new DatashareUser(localUser(login, projects)));
    }

    // The user is handed over as is, whereas DatashareUser.singleUser copies it and so drops the scope of a key.
    private void serveAsUser(DatashareUser user) {
        // the database only answers the rows asked for, and every project is open to the MCP unless a test closes it
        when(repository.getProjects(anyList())).thenAnswer(call -> projectsAsTheDatabaseHasThem(call.getArgument(0)));
        McpResource mcp = new McpResource(mcpTools());
        McpProjectScopeFilter projectScope = new McpProjectScopeFilter(new ProjectAccessService(repository));
        Users users = new Users() {
            @Override
            public net.codestory.http.security.User find(String login, String password) {
                return user;
            }

            @Override
            public net.codestory.http.security.User find(String login) {
                return user;
            }
        };
        configure(routes -> routes.add(mcp).filter(new BasicAuthFilter("/", "icij", users)).filter(projectScope));
    }

    private List<Project> projectsAsTheDatabaseHasThem(List<String> projectIds) {
        return projectIds.stream().map(id -> new Project(id).withMcpReadable(!closedToMcp.contains(id))).toList();
    }

    private void verifyOnlyTheProjectLookupReachedTheRepository() {
        verify(repository, atLeast(0)).getProjects(anyList());
        verifyNoMoreInteractions(repository);
    }

    private JsonNode call(String login, String tool, String arguments) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                      + "\",\"arguments\":" + arguments + "}}";
        return MAPPER.readTree(post("/api/mcp", body).withPreemptiveAuthentication(login, "").response().content());
    }

    private JsonNode payload(JsonNode response) throws Exception {
        assertThat(response.at("/result/isError").asBoolean()).as(response.toString()).isFalse();
        return MAPPER.readTree(response.at("/result/content/0/text").asText());
    }

    @Test
    public void test_list_projects_returns_only_the_callers_projects() throws Exception {
        serveAs("local", "foo");
        when(repository.getProjects(eq(List.of("foo")))).thenReturn(List.of(new Project("foo").withMcpReadable(true)));
        when(repository.getProjects()).thenReturn(List.of(new Project("foo"), new Project("bar")));

        JsonNode projects = payload(call("local", "list_projects", "{}"));

        assertThat(projects.size()).isEqualTo(1);
        assertThat(projects.at("/0/name").asText()).isEqualTo("foo");
    }

    @Test
    public void test_list_projects_hides_a_granted_project_closed_to_the_mcp() throws Exception {
        closedToMcp.add("secret");
        serveAs("local", "open", "secret");

        JsonNode projects = payload(call("local", "list_projects", "{}"));

        assertThat(projects.size()).isEqualTo(1);
        assertThat(projects.at("/0/name").asText()).isEqualTo("open");
    }

    private record ToolCall(String tool, String arguments) {}

    // Every way to reach the project "secret" through a tool: the same call must be refused whichever tool carries it.
    private static final List<ToolCall> CALLS_ON_THE_SECRET_PROJECT = List.of(
            new ToolCall("search_documents", "{\"project\":\"secret\",\"query\":\"leak\"}"),
            new ToolCall("get_document", "{\"project\":\"secret\",\"id\":\"doc1\"}"),
            new ToolCall("get_document_source", "{\"project\":\"secret\",\"id\":\"doc1\"}"),
            new ToolCall("list_tags", "{\"project\":\"secret\"}"),
            new ToolCall("tag_documents", "{\"project\":\"secret\",\"doc_ids\":[\"doc1\"],\"tags\":[\"t\"]}"),
            new ToolCall("tag_documents", "{\"project\":\"secret\",\"query\":\"leak\",\"tags\":[\"t\"]}"),
            new ToolCall("untag_documents", "{\"project\":\"secret\",\"doc_ids\":[\"doc1\"],\"tags\":[\"t\"]}"),
            new ToolCall("untag_documents", "{\"project\":\"secret\",\"query\":\"leak\",\"tags\":[\"t\"]}"));

    @Test
    public void test_a_granted_project_closed_to_the_mcp_is_forbidden_on_every_tool_taking_a_project() throws Exception {
        closedToMcp.add("secret");
        serveAs("local", "open", "secret");

        for (ToolCall toolCall : CALLS_ON_THE_SECRET_PROJECT) {
            JsonNode response = call("local", toolCall.tool(), toolCall.arguments());

            assertThat(response.at("/result/isError").asBoolean()).as(toolCall.toString()).isTrue();
            assertThat(response.at("/result/content/0/text").asText()).as(toolCall.toString())
                                                                       .isEqualTo("forbidden: secret");
        }
        verifyNoInteractions(indexer);
    }

    // This test ensures that further developed tools will be tested against a restricted project to ensure it doesn't access it by mistake
    // If this test is failing, it means you need to add it to CALLS_ON_THE_SECRET_PROJECT. Make sure that your tool enforces the restriction of the project
    @Test
    public void test_every_tool_taking_a_project_is_tried_against_a_closed_project() {
        Set<String> toolsTakingAProject = mcpTools().stream().filter(tool -> tool.inputSchema().at("/properties/project").isObject())
                                                   .map(McpTool::name).collect(Collectors.toSet());
        Set<String> toolsTried = CALLS_ON_THE_SECRET_PROJECT.stream().map(ToolCall::tool).collect(Collectors.toSet());

        Set<String> toolsNotTried = new HashSet<>(toolsTakingAProject);
        toolsNotTried.removeAll(toolsTried);

        assertThat(toolsNotTried).as("tools taking a project that CALLS_ON_THE_SECRET_PROJECT does not try").isEmpty();
    }

    // Every spelling the router resolves to the MCP resource must reach the filter as /api/mcp, or a closed project
    // would be listed to a client that only changed how it writes the path.
    @Test
    public void test_the_project_scope_applies_whatever_spelling_of_the_mcp_path_reaches_the_resource() throws Exception {
        closedToMcp.add("secret");
        serveAs("local", "open", "secret");
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"list_projects\"}}";

        for (String path : List.of("/api/mcp?x=1", "/api/./mcp", "/api/%6dcp")) {
            JsonNode projects = payload(MAPPER.readTree(
                    post(path, body).withPreemptiveAuthentication("local", "").response().content()));

            assertThat(projects.size()).as(path).isEqualTo(1);
            assertThat(projects.at("/0/name").asText()).as(path).isEqualTo("open");
        }
    }

    @Test
    public void test_a_key_scope_and_the_mcp_flag_both_apply() throws Exception {
        closedToMcp.add("secret");
        // jane is granted both projects, secret is closed to the MCP, and the key reaches only open and secret
        DatashareUser jane = new DatashareUser(localUser("local", "open", "secret", "other"));
        serveAsUser(new ScopedUser(jane, List.of("open", "secret")));

        JsonNode projects = payload(call("local", "list_projects", "{}"));

        assertThat(projects.size()).isEqualTo(1);
        assertThat(projects.at("/0/name").asText()).isEqualTo("open");
    }

    @Test
    public void test_a_key_scope_still_narrows_a_project_open_to_the_mcp() throws Exception {
        DatashareUser jane = new DatashareUser(localUser("local", "open", "other"));
        serveAsUser(new ScopedUser(jane, List.of("other")));

        JsonNode response = call("local", "search_documents", "{\"project\":\"open\",\"query\":\"x\"}");

        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: open");
    }

    @Test
    public void test_list_tasks_hides_the_tasks_of_a_project_closed_to_the_mcp() throws Exception {
        closedToMcp.add("secret");
        serveAs("local", "open", "secret");
        Task<?> onOpen = new Task<>("org.icij.datashare.tasks.ScanTask", localUser("local"), Map.of("defaultProject", "open"));
        Task<?> onSecret = new Task<>("org.icij.datashare.tasks.ScanTask", localUser("local"), Map.of("defaultProject", "secret"));
        when(taskManager.getTasks(any(TaskFilters.class))).thenAnswer(call -> java.util.stream.Stream.of(onOpen, onSecret));
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        assertThat(ids(payload(call("local", "list_tasks", "{}")))).containsOnly(onOpen.id);
    }

    @Test
    public void test_the_entities_index_of_a_project_closed_to_the_mcp_is_forbidden() throws Exception {
        closedToMcp.add("secret");
        serveAs("local", "secret");

        JsonNode response = call("local", "search_documents", "{\"project\":\"secret.entities\",\"query\":\"x\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: secret.entities");
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_the_entities_index_of_a_project_open_to_the_mcp_is_searched() throws Exception {
        serveAs("local", "open");
        when(indexer.executeRaw(eq("POST"), eq("open.entities/_search?preference=local"), any())).thenReturn(ES_RESPONSE);

        JsonNode result = payload(call("local", "search_documents", "{\"project\":\"open.entities\",\"query\":\"x\"}"));

        assertThat(result.get("total").asLong()).isEqualTo(1);
    }

    private static final String ES_RESPONSE = """
            {"hits":{"total":{"value":1,"relation":"eq"},"hits":[{"_id":"doc1","_routing":"root1",
              "_source":{"path":"/data/a.pdf","contentType":"application/pdf"},
              "highlight":{"content":["a <em>leak</em> here"]}}]}}""";

    @Test
    public void test_search_on_granted_project_returns_trimmed_hits() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(ES_RESPONSE);

        JsonNode result = payload(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\"}"));

        assertThat(result.get("total").asLong()).isEqualTo(1);
        assertThat(result.get("relation").asText()).isEqualTo("eq");
        assertThat(result.at("/hits/0/id").asText()).isEqualTo("doc1");
        assertThat(result.at("/hits/0/routing").asText()).isEqualTo("root1");
        assertThat(result.at("/hits/0/path").asText()).isEqualTo("/data/a.pdf");
        assertThat(result.at("/hits/0/contentType").asText()).isEqualTo("application/pdf");
        assertThat(result.at("/hits/0/highlights/0").asText()).isEqualTo("a <em>leak</em> here");
    }

    @Test
    public void test_search_sends_query_string_filtered_on_documents() throws Exception {
        serveAs("local", "foo");
        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(ES_RESPONSE);

        call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\",\"size\":5}");

        JsonNode sent = MAPPER.readTree(body.getValue());
        assertThat(sent.get("size").asInt()).isEqualTo(5);
        assertThat(sent.at("/query/bool/must/query_string/query").asText()).isEqualTo("leak");
        assertThat(sent.at("/query/bool/filter/term/type").asText()).isEqualTo("Document");
        assertThat(sent.at("/highlight/fields/content/max_analyzed_offset").asInt()).isEqualTo(999999);
        assertThat(sent.at("/highlight/fields/content/fragment_size").asInt()).isEqualTo(280);
        assertThat(sent.at("/highlight/fields/content/number_of_fragments").asInt()).isEqualTo(2);
    }

    @Test
    public void test_search_pins_the_pages_to_one_shard_copy_per_user() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(ES_RESPONSE);

        JsonNode response = call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\"}");

        assertThat(response.at("/result/isError").asBoolean()).isFalse();
        org.mockito.Mockito.verify(indexer).executeRaw(eq("POST"), eq("foo/_search?preference=local"), any());
    }

    @Test
    public void test_search_with_failed_shards_is_an_error() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any()))
                .thenReturn("{\"_shards\":{\"failed\":1},\"hits\":{\"total\":{\"value\":0},\"hits\":[]}}");

        JsonNode response = call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("search failed on 1 shard(s)");
    }

    private static org.elasticsearch.client.ResponseException elasticsearchError(int status) throws Exception {
        org.elasticsearch.client.Response response = mock(org.elasticsearch.client.Response.class);
        when(response.getRequestLine()).thenReturn(
                new org.apache.http.message.BasicRequestLine("POST", "/foo/_search",
                                                             org.apache.http.HttpVersion.HTTP_1_1));
        when(response.getHost()).thenReturn(new org.apache.http.HttpHost("elasticsearch", 9200));
        when(response.getStatusLine()).thenReturn(
                new org.apache.http.message.BasicStatusLine(org.apache.http.HttpVersion.HTTP_1_1, status, "error"));
        return new org.elasticsearch.client.ResponseException(response);
    }

    @Test
    public void test_search_with_a_rejected_query_is_an_invalid_argument() throws Exception {
        serveAs("local", "foo");
        org.elasticsearch.client.ResponseException rejected = elasticsearchError(400);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenThrow(rejected);

        JsonNode response = call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"foo AND\"}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.toString()).excludes("elasticsearch:9200");
    }

    @Test
    public void test_search_with_a_cluster_failure_is_a_tool_error() throws Exception {
        serveAs("local", "foo");
        org.elasticsearch.client.ResponseException unavailable = elasticsearchError(503);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenThrow(unavailable);

        JsonNode response = call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.toString()).excludes("elasticsearch:9200");
    }

    @Test
    public void test_search_on_ungranted_project_is_forbidden() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "search_documents", "{\"project\":\"bar\",\"query\":\"leak\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: bar");
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_search_ignores_the_mcp_request_query_string() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(ES_RESPONSE);
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"search_documents\","
                      + "\"arguments\":{\"project\":\"foo\",\"query\":\"leak\"}}}";

        post("/api/mcp?q=x", body).withPreemptiveAuthentication("local", "").response();

        verify(indexer).executeRaw(eq("POST"), eq("foo/_search?preference=local"), any());
    }

    @Test
    public void test_search_rejects_project_with_a_path() throws Exception {
        serveAs("local", "foo");

        assertThat(call("local", "search_documents", "{\"project\":\"_search/scroll\",\"query\":\"x\"}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "search_documents", "{\"project\":\"foo,bar\",\"query\":\"x\"}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "search_documents", "{\"project\":\"foo/_doc/1\",\"query\":\"x\"}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_search_size_above_50_is_invalid() throws Exception {
        serveAs("local", "foo");
        assertThat(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"x\",\"size\":51}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
    }

    @Test
    public void test_search_sends_from() throws Exception {
        serveAs("local", "foo");
        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(ES_RESPONSE);

        call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\",\"size\":5,\"from\":20}");

        assertThat(MAPPER.readTree(body.getValue()).get("from").asInt()).isEqualTo(20);
    }

    @Test
    public void test_search_without_from_starts_at_the_first_hit() throws Exception {
        serveAs("local", "foo");
        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(ES_RESPONSE);

        JsonNode result = payload(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\"}"));

        assertThat(MAPPER.readTree(body.getValue()).get("from").asInt()).isEqualTo(0);
        assertThat(result.get("total").asLong()).isEqualTo(1);
        assertThat(result.at("/hits/0/id").asText()).isEqualTo("doc1");
    }

    @Test
    public void test_search_on_the_last_answerable_page_is_accepted() throws Exception {
        serveAs("local", "foo");
        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(ES_RESPONSE);

        JsonNode response = call("local", "search_documents",
                                 "{\"project\":\"foo\",\"query\":\"leak\",\"from\":9990,\"size\":10}");

        assertThat(response.has("error")).isFalse();
        assertThat(MAPPER.readTree(body.getValue()).get("from").asInt()).isEqualTo(9990);
    }

    @Test
    public void test_search_past_the_result_window_is_invalid() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "search_documents",
                                 "{\"project\":\"foo\",\"query\":\"leak\",\"from\":9999,\"size\":10}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).isEqualTo("invalid argument: from + size");
        org.mockito.Mockito.verifyNoInteractions(indexer);
    }

    @Test
    public void test_search_names_the_pair_when_size_is_what_overflows_the_window() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "search_documents",
                                 "{\"project\":\"foo\",\"query\":\"leak\",\"from\":9960,\"size\":50}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).isEqualTo("invalid argument: from + size");
        org.mockito.Mockito.verifyNoInteractions(indexer);
    }

    @Test
    public void test_search_from_above_the_result_window_is_invalid() throws Exception {
        serveAs("local", "foo");

        assertThat(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"x\",\"from\":10001}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"x\",\"from\":10000}")
                           .at("/error/message").asText()).isEqualTo("invalid argument: from");
        org.mockito.Mockito.verifyNoInteractions(indexer);
    }

    @Test
    public void test_search_with_a_negative_or_fractional_from_is_invalid() throws Exception {
        serveAs("local", "foo");

        assertThat(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"x\",\"from\":-1}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"x\",\"from\":1.5}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"x\",\"from\":20.9}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        org.mockito.Mockito.verifyNoInteractions(indexer);
    }

    @Test
    public void test_search_accepts_a_whole_number_written_as_a_float() throws Exception {
        serveAs("local", "foo");
        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(ES_RESPONSE);

        call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\",\"size\":20.0,\"from\":10.0}");

        JsonNode sent = MAPPER.readTree(body.getValue());
        assertThat(sent.get("size").asInt()).isEqualTo(20);
        assertThat(sent.get("from").asInt()).isEqualTo(10);
    }

    @Test
    public void test_search_says_when_the_total_is_a_lower_bound() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any()))
                .thenReturn("{\"hits\":{\"total\":{\"value\":10000,\"relation\":\"gte\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\"}"));

        assertThat(result.get("total").asLong()).isEqualTo(10000);
        assertThat(result.get("relation").asText()).isEqualTo("gte");
    }

    @Test
    public void test_search_without_query_is_invalid() throws Exception {
        serveAs("local", "foo");
        assertThat(call("local", "search_documents", "{\"project\":\"foo\"}").at("/error/code").asInt())
                .isEqualTo(-32602);
    }

    private Document doc(String content) {
        return DocumentBuilder.createDoc("doc1").with(content).with(java.nio.file.Paths.get("/data/a.pdf"))
                              .ofContentType("application/pdf").build();
    }

    @Test
    public void test_get_document_on_granted_project() throws Exception {
        serveAs("local", "foo");
        when(indexer.get("foo", "doc1", "doc1")).thenReturn(doc("hello world"));
        when(indexer.getExtractedText("foo", "doc1", null, 0, 11, null))
                .thenReturn(new ExtractedText("hello world", 0, 11, 11));

        JsonNode result = payload(call("local", "get_document", "{\"project\":\"foo\",\"id\":\"doc1\"}"));

        assertThat(result.get("id").asText()).isEqualTo("doc1");
        assertThat(result.get("contentType").asText()).isEqualTo("application/pdf");
        assertThat(result.get("text").asText()).isEqualTo("hello world");
        assertThat(result.get("maxOffset").asInt()).isEqualTo(11);
    }

    @Test
    public void test_get_document_of_a_duplicate_id_is_not_found() throws Exception {
        serveAs("local", "foo");
        when(indexer.get("foo", "dup1", "dup1"))
                .thenReturn(new org.icij.datashare.text.Duplicate(java.nio.file.Paths.get("/data/a.pdf"), "doc1"));

        JsonNode response = call("local", "get_document", "{\"project\":\"foo\",\"id\":\"dup1\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: dup1");
    }

    // A real file on disk: the tool refuses to hand out a URL whose download could not read any bytes.
    private Document sourceDoc(String id, String rootId) throws Exception {
        java.io.File file = temp.newFile(id + ".pdf");
        return DocumentBuilder.createDoc(id).with(new Project("foo")).with(java.nio.file.Paths.get(file.getPath()))
                              .withRootId(rootId).withExtractionLevel((short) (id.equals(rootId) ? 0 : 1))
                              .ofContentType("application/pdf").build();
    }

    @Test
    public void test_get_document_source_returns_a_download_url() throws Exception {
        serveAs("local", "foo");
        when(indexer.get(eq("foo"), eq("doc1"), eq("doc1"), anyList())).thenReturn(sourceDoc("doc1", "doc1"));

        JsonNode result = payload(call("local", "get_document_source", "{\"project\":\"foo\",\"id\":\"doc1\"}"));

        assertThat(result.get("url").asText()).isEqualTo("/api/foo/documents/src/doc1");
    }

    @Test
    public void test_get_document_source_of_an_embedded_document_carries_its_routing() throws Exception {
        serveAs("local", "foo");
        when(indexer.get(eq("foo"), eq("doc1"), eq("root1"), anyList())).thenReturn(sourceDoc("doc1", "root1"));
        when(indexer.get("foo", "root1")).thenReturn(sourceDoc("root1", "root1"));

        JsonNode result = payload(call("local", "get_document_source",
                                       "{\"project\":\"foo\",\"id\":\"doc1\",\"routing\":\"root1\"}"));

        assertThat(result.get("url").asText()).isEqualTo("/api/foo/documents/src/doc1?routing=root1");
    }

    // An LLM client routinely fills an optional string with "", which must mean absent and not an empty routing.
    @Test
    public void test_get_document_source_ignores_a_blank_routing() throws Exception {
        serveAs("local", "foo");
        when(indexer.get(eq("foo"), eq("doc1"), eq("doc1"), anyList())).thenReturn(sourceDoc("doc1", "doc1"));

        JsonNode result = payload(call("local", "get_document_source",
                                       "{\"project\":\"foo\",\"id\":\"doc1\",\"routing\":\"\"}"));

        assertThat(result.get("url").asText()).isEqualTo("/api/foo/documents/src/doc1");
    }

    @Test
    public void test_get_document_source_whose_file_is_gone_is_not_found() throws Exception {
        serveAs("local", "foo");
        when(indexer.get(eq("foo"), eq("doc1"), eq("doc1"), anyList())).thenReturn(doc("hello world"));

        JsonNode response = call("local", "get_document_source", "{\"project\":\"foo\",\"id\":\"doc1\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: doc1");
    }

    @Test
    public void test_get_document_source_of_an_embed_whose_root_is_too_large_is_refused() throws Exception {
        serveAs("local", "foo");
        when(indexer.get(eq("foo"), eq("doc1"), eq("root1"), anyList())).thenReturn(sourceDoc("doc1", "root1"));
        when(indexer.get("foo", "root1")).thenReturn(
                DocumentBuilder.createDoc("root1").withContentLength(2_000_000_000L).build());

        JsonNode response = call("local", "get_document_source",
                                 "{\"project\":\"foo\",\"id\":\"doc1\",\"routing\":\"root1\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("The file or its parent is too large");
    }

    // A duplicate's id is a Document id as far as an agent can tell, and used to reach the caller as a 500.
    @Test
    public void test_get_document_source_of_a_duplicate_id_is_not_found() throws Exception {
        serveAs("local", "foo");
        when(indexer.get(eq("foo"), eq("dup1"), eq("dup1"), anyList()))
                .thenReturn(new org.icij.datashare.text.Duplicate(java.nio.file.Paths.get("/data/a.pdf"), "doc1"));

        JsonNode response = call("local", "get_document_source", "{\"project\":\"foo\",\"id\":\"dup1\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: dup1");
    }

    @Test
    public void test_get_document_source_on_a_project_with_no_index_is_not_found() throws Exception {
        serveAs("local", "foo");
        when(indexer.get(eq("foo"), eq("doc1"), eq("doc1"), anyList())).thenThrow(
                new co.elastic.clients.elasticsearch._types.ElasticsearchException("es/get",
                        co.elastic.clients.elasticsearch._types.ErrorResponse.of(r -> r.status(404).error(
                                co.elastic.clients.elasticsearch._types.ErrorCause.of(
                                        c -> c.type("index_not_found_exception").reason("no such index [foo]"))))));

        JsonNode response = call("local", "get_document_source", "{\"project\":\"foo\",\"id\":\"doc1\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: foo");
    }

    @Test
    public void test_get_document_source_on_ungranted_project_is_forbidden() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "get_document_source", "{\"project\":\"bar\",\"id\":\"doc1\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: bar");
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_get_document_source_unknown_id_is_not_found() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "get_document_source", "{\"project\":\"foo\",\"id\":\"nope\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: nope");
    }

    @Test
    public void test_get_document_on_ungranted_project_is_forbidden() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "get_document", "{\"project\":\"bar\",\"id\":\"doc1\"}");

        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: bar");
        verifyNoInteractions(indexer);
    }

    // An index that does not exist gets past the grant check, which only knows the user's memberships, and used
    // to reach the catch-all and answer with nothing but the exception type.
    @Test
    public void test_get_document_on_a_project_with_no_index_is_not_found() throws Exception {
        serveAs("local", "foo");
        when(indexer.get("foo", "doc1", "doc1")).thenThrow(
                new co.elastic.clients.elasticsearch._types.ElasticsearchException("es/get",
                        co.elastic.clients.elasticsearch._types.ErrorResponse.of(r -> r.status(404).error(
                                co.elastic.clients.elasticsearch._types.ErrorCause.of(
                                        c -> c.type("index_not_found_exception").reason("no such index [foo]"))))));

        JsonNode response = call("local", "get_document", "{\"project\":\"foo\",\"id\":\"doc1\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: foo");
    }

    @Test
    public void test_get_document_unknown_id_is_not_found() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "get_document", "{\"project\":\"foo\",\"id\":\"nope\"}");

        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: nope");
    }

    @Test
    public void test_get_document_clamps_slice_to_content_length() throws Exception {
        serveAs("local", "foo");
        when(indexer.get("foo", "doc1", "doc1")).thenReturn(doc("hello world"));
        when(indexer.getExtractedText("foo", "doc1", null, 6, 5, null))
                .thenReturn(new ExtractedText("world", 6, 5, 11));

        JsonNode result = payload(call("local", "get_document",
                                        "{\"project\":\"foo\",\"id\":\"doc1\",\"offset\":6,\"limit\":500}"));

        assertThat(result.get("text").asText()).isEqualTo("world");
    }

    @Test
    public void test_get_document_never_reads_text_from_repository() throws Exception {
        serveAs("local", "foo");
        when(indexer.get("foo", "doc1", "doc1")).thenReturn(doc("hello world"));
        when(indexer.getExtractedText(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(),
                                      org.mockito.ArgumentMatchers.anyInt(), any()))
                .thenReturn(new ExtractedText("hello world", 0, 11, 11));

        call("local", "get_document", "{\"project\":\"foo\",\"id\":\"doc1\"}");

        verify(repository, never()).getDocument(any());
    }

    @Test
    public void test_list_tasks_only_returns_the_callers_tasks() throws Exception {
        serveAs("local", "foo");
        Task<?> mine = new Task<>("org.icij.datashare.tasks.ScanTask", localUser("local"), Map.of("defaultProject", "foo"));
        when(taskManager.getTasks(any(TaskFilters.class))).thenAnswer(invocation -> {
            TaskFilters filters = invocation.getArgument(0);
            assertThat(filters.getUser().id).isEqualTo("local");
            return java.util.stream.Stream.of(mine);
        });
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        JsonNode tasks = payload(call("local", "list_tasks", "{}"));

        assertThat(tasks.size()).isEqualTo(1);
        assertThat(tasks.at("/0/id").asText()).isEqualTo(mine.id);
    }

    @Test
    public void test_list_tasks_does_not_name_a_project_closed_to_the_mcp_in_the_owner_of_an_open_task() throws Exception {
        closedToMcp.add("secret");
        serveAs("local", "open", "secret");
        // the owner is stored with every project it is granted, including the closed one
        Task<?> onOpen = new Task<>("org.icij.datashare.tasks.ScanTask", localUser("local", "open", "secret"),
                                    Map.of("defaultProject", "open"));
        when(taskManager.getTasks(any(TaskFilters.class))).thenAnswer(call -> java.util.stream.Stream.of(onOpen));
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        JsonNode tasks = payload(call("local", "list_tasks", "{}"));

        assertThat(ids(tasks)).containsOnly(onOpen.id);
        assertThat(tasks.toString()).doesNotContain("secret");
    }

    @Test
    public void test_list_tasks_keeps_a_task_naming_no_project_for_a_session_user() throws Exception {
        serveAs("local", "foo");
        Task<?> onNoProject = new Task<>("org.icij.datashare.tasks.ScanTask", localUser("local"), Map.of());
        when(taskManager.getTasks(any(TaskFilters.class))).thenAnswer(call -> java.util.stream.Stream.of(onNoProject));
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        // a scope refusing the empty project list, as an API key does, would hide it
        assertThat(ids(payload(call("local", "list_tasks", "{}")))).containsOnly(onNoProject.id);
    }

    @Test
    public void test_list_tasks_is_limited_and_paginated() throws Exception {
        serveAs("local", "foo");
        List<Task<?>> tasks = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            tasks.add(new Task<>("org.icij.datashare.tasks.ScanTask", localUser("local"),
                                 Map.of("defaultProject", "foo")));
        }
        when(taskManager.getTasks(any(TaskFilters.class))).thenAnswer(invocation -> tasks.stream());
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        assertThat(payload(call("local", "list_tasks", "{}")).size()).isEqualTo(20);

        JsonNode page = payload(call("local", "list_tasks", "{\"from\":25,\"size\":100}"));
        assertThat(page.size()).isEqualTo(5);
    }

    private static Task<?> taskCreatedAt(String id, long createdAt) {
        return new Task<>(id, "org.icij.datashare.tasks.ScanTask", new java.util.Date(createdAt), localUser("local"),
                          Map.of("defaultProject", "foo"));
    }

    private static List<String> ids(JsonNode tasks) {
        List<String> ids = new java.util.ArrayList<>();
        tasks.forEach(task -> ids.add(task.get("id").asText()));
        return ids;
    }

    @Test
    public void test_list_tasks_pages_are_stable_when_the_source_order_changes() throws Exception {
        serveAs("local", "foo");
        List<Task<?>> tasks = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            tasks.add(taskCreatedAt("task" + i, 1000L * i));
        }
        when(taskManager.getTasks(any(TaskFilters.class))).thenAnswer(invocation -> {
            java.util.Collections.rotate(tasks, 2);
            return new java.util.ArrayList<>(tasks).stream();
        });
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        List<String> firstPage = ids(payload(call("local", "list_tasks", "{\"size\":3}")));
        List<String> secondPage = ids(payload(call("local", "list_tasks", "{\"from\":3,\"size\":3}")));

        assertThat(firstPage).containsExactly("task4", "task3", "task2");
        assertThat(secondPage).containsExactly("task1", "task0");
    }

    @Test
    public void test_list_tasks_breaks_a_creation_date_tie_on_the_id() throws Exception {
        serveAs("local", "foo");
        List<Task<?>> tasks = new java.util.ArrayList<>(
                List.of(taskCreatedAt("b", 1000L), taskCreatedAt("c", 1000L), taskCreatedAt("a", 1000L)));
        when(taskManager.getTasks(any(TaskFilters.class))).thenAnswer(invocation -> {
            java.util.Collections.rotate(tasks, 1);
            return new java.util.ArrayList<>(tasks).stream();
        });
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        assertThat(ids(payload(call("local", "list_tasks", "{}")))).containsExactly("a", "b", "c");
        assertThat(ids(payload(call("local", "list_tasks", "{}")))).containsExactly("a", "b", "c");
    }

    @Test
    public void test_list_tasks_says_what_order_its_pages_are_in() {
        TaskResource taskResource = mock(TaskResource.class);

        assertThat(new McpListTasksTool(taskResource).description()).contains("newest first");
    }

    @Test
    public void test_list_tasks_size_above_100_is_invalid() throws Exception {
        serveAs("local", "foo");
        assertThat(call("local", "list_tasks", "{\"size\":101}").at("/error/code").asInt()).isEqualTo(-32602);
    }

    @Test
    public void test_list_tasks_serializes_batch_download_arguments() throws Exception {
        serveAs("local", "foo");
        BatchDownload batchDownload = new BatchDownload(List.of(new Project("foo")), localUser("local"), "leak");
        Task<?> task = new Task<>(BatchDownload.class.getName(), localUser("local"), Map.of("batchDownload", batchDownload));
        when(taskManager.getTasks(any(TaskFilters.class))).thenReturn(java.util.stream.Stream.of(task));
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of());

        JsonNode tasks = payload(call("local", "list_tasks", "{}"));

        assertThat(tasks.at("/0/id").asText()).isEqualTo(task.id);
    }

    @Test
    public void test_tag_documents_writes_to_the_repository_and_the_index() throws Exception {
        serveAs("local", "foo");
        // Mockito 5 captures a varargs parameter one element at a time, so the captor takes the element type.
        ArgumentCaptor<Tag> written = ArgumentCaptor.forClass(Tag.class);

        JsonNode result = payload(call("local", "tag_documents",
                                       "{\"project\":\"foo\",\"doc_ids\":[\"doc1\",\"doc2\"],\"tags\":[\"invoice\"]}"));

        verify(repository).tag(eq(new Project("foo")), eq(List.of("doc1", "doc2")), written.capture());
        verify(indexer).tag(eq(new Project("foo")), eq(List.of("doc1", "doc2")), any(Tag[].class));
        assertThat(written.getValue().label).isEqualTo("invoice");
        assertThat(result.get("tagged").asInt()).isEqualTo(2);
    }

    @Test
    public void test_tag_documents_attributes_the_tags_to_the_caller() throws Exception {
        serveAs("local", "foo");
        ArgumentCaptor<Tag> written = ArgumentCaptor.forClass(Tag.class);

        call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        verify(repository).tag(any(Project.class), eq(List.of("doc1")), written.capture());
        assertThat(written.getValue().user.id).isEqualTo("local");
    }

    // repository.tag writes the row whether or not the id exists, exactly like the REST route. The count is a count
    // of requested ids, not a proof the documents are there.
    @Test
    public void test_tag_documents_counts_unknown_ids_too() throws Exception {
        serveAs("local", "foo");

        JsonNode result = payload(call("local", "tag_documents",
                                       "{\"project\":\"foo\",\"doc_ids\":[\"nope\"],\"tags\":[\"invoice\"]}"));

        assertThat(result.get("tagged").asInt()).isEqualTo(1);
    }

    @Test
    public void test_untag_documents_removes_the_tags() throws Exception {
        serveAs("local", "foo");

        JsonNode result = payload(call("local", "untag_documents",
                                       "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}"));

        verify(repository).untag(eq(new Project("foo")), eq(List.of("doc1")), any(Tag[].class));
        verify(indexer).untag(eq(new Project("foo")), eq(List.of("doc1")), any(Tag[].class));
        assertThat(result.get("untagged").asInt()).isEqualTo(1);
    }

    @Test
    public void test_tag_documents_with_a_query_counts_without_writing() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":42,\"relation\":\"eq\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "tag_documents",
                                       "{\"project\":\"foo\",\"query\":\"content:passeport\","
                                       + "\"tags\":[\"passeport\"]}"));

        assertThat(result.get("matched").asInt()).isEqualTo(42);
        assertThat(result.get("confirmation_required").asBoolean()).isTrue();
        assertThat(result.get("message").asText()).contains("42").contains("confirmed");
        verify(repository, never()).tag(any(Project.class), anyList(), any(Tag[].class));
        verify(indexer, never()).tag(any(Project.class), anyList(), any(Tag[].class));
    }

    @Test
    public void test_tag_documents_with_a_query_counts_the_documents_only() throws Exception {
        serveAs("local", "foo");
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":0,\"relation\":\"eq\"},\"hits\":[]}}");

        call("local", "tag_documents", "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"p\"]}");

        JsonNode sent = MAPPER.readTree(body.getValue());
        assertThat(sent.get("size").asInt()).isEqualTo(0);
        assertThat(sent.get("_source").asBoolean()).isFalse();
        assertThat(sent.at("/query/bool/must/query_string/query").asText()).isEqualTo("content:passeport");
        assertThat(sent.at("/query/bool/filter/term/type").asText()).isEqualTo("Document");
    }

    // The ten thousand window is Elasticsearch's default track_total_hits cap, left alone rather than forced
    // exact: an agent deciding whether to proceed does not need the difference between 10000 and 1000000.
    @Test
    public void test_tag_documents_reports_a_count_above_the_window_as_a_lower_bound() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":10000,\"relation\":\"gte\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "tag_documents",
                                       "{\"project\":\"foo\",\"query\":\"content:passeport\","
                                       + "\"tags\":[\"passeport\"]}"));

        assertThat(result.get("matched").asInt()).isEqualTo(10000);
        assertThat(result.get("lower_bound").asBoolean()).isTrue();
        assertThat(result.get("message").asText()).contains("at least 10000");
    }

    @Test
    public void test_tag_documents_with_a_query_matching_nothing_asks_for_no_confirmation() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":0,\"relation\":\"eq\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "tag_documents",
                                       "{\"project\":\"foo\",\"query\":\"content:nope\",\"tags\":[\"passeport\"]}"));

        assertThat(result.get("matched").asInt()).isEqualTo(0);
        assertThat(result.get("confirmation_required").asBoolean()).isFalse();
        verify(repository, never()).tag(any(Project.class), anyList(), any(Tag[].class));
        verify(indexer, never()).tag(any(Project.class), anyList(), any(Tag[].class));
    }

    @Test
    public void test_untag_documents_with_a_query_counts_without_writing() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":42,\"relation\":\"eq\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "untag_documents",
                                       "{\"project\":\"foo\",\"query\":\"content:passeport\","
                                       + "\"tags\":[\"passeport\"]}"));

        assertThat(result.get("matched").asInt()).isEqualTo(42);
        assertThat(result.get("confirmation_required").asBoolean()).isTrue();
        assertThat(result.get("message").asText()).contains("42").contains("confirmed");
        verify(repository, never()).untag(any(Project.class), anyList(), any(Tag[].class));
        verify(indexer, never()).untag(any(Project.class), anyList(), any(Tag[].class));
    }

    // Builds a _search response whose hits are exactly `count` documents, the shape a resolved batch has when it
    // fills the size it asked for.
    private static String fullBatchSearchResponse(int count, String relation, String... carried) {
        StringBuilder hits = new StringBuilder();
        String tags = carried.length == 0 ? "" :
                      ",\"_source\":{\"tags\":[\"" + String.join("\",\"", carried) + "\"]}";
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                hits.append(',');
            }
            hits.append("{\"_id\":\"doc").append(i).append("\"").append(tags).append("}");
        }
        return "{\"hits\":{\"total\":{\"value\":" + count + ",\"relation\":\"" + relation + "\"},"
               + "\"hits\":[" + hits + "]}}";
    }

    @Test
    public void test_confirmed_tag_by_query_writes_the_resolved_ids() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":2,\"relation\":\"eq\"},"
                + "\"hits\":[{\"_id\":\"doc1\"},{\"_id\":\"doc2\"}]}}");

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        verify(indexer).tag(eq(new Project("foo")), eq(List.of("doc1", "doc2")), any(Tag[].class));
        verify(repository).tag(eq(new Project("foo")), eq(List.of("doc1", "doc2")), any(Tag[].class));
        assertThat(result.get("tagged").asInt()).isEqualTo(2);
        assertThat(result.get("more").asBoolean()).isFalse();
        assertThat(result.has("next_query")).isFalse();
    }

    @Test
    public void test_confirmed_tag_by_query_refreshes_the_index_after_writing() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":1,\"relation\":\"eq\"},\"hits\":[{\"_id\":\"doc1\"}]}}");

        call("local", "tag_documents",
             "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}");

        verify(indexer).executeRaw(eq("POST"), eq("foo/_refresh"), any());
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(indexer);
        order.verify(indexer).tag(eq(new Project("foo")), eq(List.of("doc1")), any(Tag[].class));
        order.verify(indexer).executeRaw(eq("POST"), eq("foo/_refresh"), any());
    }

    // The case the design exists for: a search cannot page past index.max_result_window, so the only way to reach
    // the rest of the matches is a query that excludes what this batch just tagged.
    @Test
    public void test_a_full_batch_returns_the_self_excluding_continuation_query() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "gte"));

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        assertThat(result.get("more").asBoolean()).isTrue();
        assertThat(result.get("next_query").asText())
                .isEqualTo("(content:passeport) AND NOT (tags:\"passeport\")");
        assertThat(result.get("message").asText()).contains("more documents remain").contains("next_query");
    }

    // The boundary the review caught: a full batch is not proof more remain when the count is exact and equals
    // what was just written. 100 tags would size this batch at 1000, which is exactly what a 1000-document exact
    // match means is left over: nothing.
    @Test
    public void test_a_batch_that_exactly_matches_the_count_reports_no_more_work() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "eq"));

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        assertThat(result.get("tagged").asInt()).isEqualTo(10000);
        assertThat(result.get("more").asBoolean()).isFalse();
        assertThat(result.has("next_query")).isFalse();
    }

    // An exact count past what this batch wrote is the one case where a precise remaining figure is both known
    // and true, unlike the lower-bound case above.
    @Test
    public void test_an_exact_count_past_the_batch_reports_how_many_remain() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "eq").replace("\"value\":10000", "\"value\":10042"));

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        assertThat(result.get("more").asBoolean()).isTrue();
        assertThat(result.get("message").asText()).contains("42 more remain");
    }

    @Test
    public void test_the_continuation_query_of_an_untag_keeps_the_tagged_documents() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "gte", "a", "b"));

        JsonNode result = payload(call("local", "untag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"a\",\"b\"],\"confirmed\":true}"));

        assertThat(result.get("more").asBoolean()).isTrue();
        assertThat(result.get("next_query").asText())
                .isEqualTo("(content:passeport) AND (tags:\"a\" OR tags:\"b\")");
    }

    @Test
    public void test_the_continuation_query_of_a_multi_tag_write_excludes_only_fully_tagged_documents()
            throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "gte"));

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"a\",\"b\"],\"confirmed\":true}"));

        assertThat(result.get("next_query").asText())
                .isEqualTo("(content:passeport) AND NOT (tags:\"a\" AND tags:\"b\")");
    }

    @Test
    public void test_the_continuation_query_quotes_a_tag_carrying_query_syntax() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "gte"));
        String tagValue = "a:b \"c\"";
        String tagsJson = MAPPER.writeValueAsString(List.of(tagValue));

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":" + tagsJson + ",\"confirmed\":true}"));

        String quote = "\"";
        String escapedQuote = "\\" + quote;
        String expectedClause = "tags:" + quote + "a:b " + escapedQuote + "c" + escapedQuote + quote;
        assertThat(result.get("next_query").asText())
                .isEqualTo("(content:passeport) AND NOT (" + expectedClause + ")");
    }

    @Test
    public void test_a_confirmed_query_matching_nothing_writes_nothing() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":0,\"relation\":\"eq\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:nope\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        assertThat(result.get("tagged").asInt()).isEqualTo(0);
        assertThat(result.get("more").asBoolean()).isFalse();
        verify(repository, never()).tag(any(Project.class), anyList(), any(Tag[].class));
        verify(indexer, never()).tag(any(Project.class), anyList(), any(Tag[].class));
        verify(indexer, never()).executeRaw(eq("POST"), eq("foo/_refresh"), any());
    }

    @Test
    public void test_the_batch_is_sized_to_the_write_budget() throws Exception {
        serveAs("local", "foo");
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":0,\"relation\":\"eq\"},\"hits\":[]}}");
        List<String> twentyTags = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            twentyTags.add("\"t" + i + "\"");
        }
        String tags = "[" + String.join(",", twentyTags) + "]";

        call("local", "tag_documents",
             "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":" + tags + ",\"confirmed\":true}");

        JsonNode sent = MAPPER.readTree(body.getValue());
        assertThat(sent.get("size").asInt()).isEqualTo(5000);
    }

    @Test
    public void test_a_refresh_failure_does_not_undo_a_successful_write() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":2,\"relation\":\"eq\"},"
                + "\"hits\":[{\"_id\":\"doc1\"},{\"_id\":\"doc2\"}]}}");
        when(indexer.executeRaw(eq("POST"), eq("foo/_refresh"), any()))
                .thenThrow(new java.io.IOException("connection refused to elasticsearch:9200"));

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        verify(indexer).tag(eq(new Project("foo")), eq(List.of("doc1", "doc2")), any(Tag[].class));
        verify(repository).tag(eq(new Project("foo")), eq(List.of("doc1", "doc2")), any(Tag[].class));
        assertThat(result.get("tagged").asInt()).isEqualTo(2);
        assertThat(result.get("message").asText()).contains("next_query may not be accurate yet");
    }

    // The case that drove the design: a first confirmed call fills its batch, then a second confirmed call with
    // the continuation query it handed back finds nothing left, so the exhaustion is visible rather than an
    // endless loop on the same first batch.
    @Test
    public void test_a_query_continued_to_exhaustion_stops_when_nothing_matches() throws Exception {
        serveAs("local", "foo");
        ArgumentCaptor<String> searchBody = ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), searchBody.capture()))
                .thenReturn(fullBatchSearchResponse(10000, "gte"))
                .thenReturn("{\"hits\":{\"total\":{\"value\":0,\"relation\":\"eq\"},\"hits\":[]}}");

        JsonNode first = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}"));
        assertThat(first.get("more").asBoolean()).isTrue();
        String nextQuery = first.get("next_query").asText();

        JsonNode second = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"" + nextQuery.replace("\"", "\\\"")
                + "\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        assertThat(second.get("more").asBoolean()).isFalse();
        assertThat(second.get("tagged").asInt()).isEqualTo(0);
        // The second call must have actually searched with the continuation query, not silently repeated the
        // first one, or this test would pass even if next_query were thrown away.
        JsonNode secondSearch = MAPPER.readTree(searchBody.getAllValues().get(1));
        assertThat(secondSearch.at("/query/bool/must/query_string/query").asText())
                .contains("AND NOT (tags:\"passeport\")");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> writtenIds = ArgumentCaptor.forClass(List.class);
        verify(indexer, org.mockito.Mockito.times(1)).tag(any(Project.class), writtenIds.capture(),
                                                           any(Tag[].class));
        verify(repository, org.mockito.Mockito.times(1)).tag(any(Project.class), anyList(), any(Tag[].class));
        assertThat(writtenIds.getValue().size()).isEqualTo(10000);
    }

    @Test
    public void test_tag_documents_rejects_a_query_and_doc_ids_together() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"query\":\"a\",\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("doc_ids").contains("query");
    }

    @Test
    public void test_tag_documents_rejects_neither_query_nor_doc_ids() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents", "{\"project\":\"foo\",\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("doc_ids").contains("query");
    }

    // An explicit JSON null for one side, with the other side absent, must read as "neither", not as "present":
    // McpArguments.optionalText/requireTexts both resolve a NullNode away, so a naive presence check (has) that
    // treats a null value as present would let this slip past the xor guard and crash the write downstream.
    @Test
    public void test_tag_documents_rejects_an_explicit_null_query_with_no_doc_ids() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"query\":null,\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("doc_ids").contains("query");
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_tag_documents_rejects_an_explicit_null_doc_ids_with_no_query() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"doc_ids\":null,\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("doc_ids").contains("query");
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_tag_documents_by_id_still_writes_in_one_call_when_confirmed_is_given() throws Exception {
        serveAs("local", "foo");

        JsonNode confirmedTrue = payload(call("local", "tag_documents",
                                              "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"],"
                                              + "\"confirmed\":true}"));
        JsonNode confirmedFalse = payload(call("local", "tag_documents",
                                               "{\"project\":\"foo\",\"doc_ids\":[\"doc2\"],\"tags\":[\"invoice\"],"
                                               + "\"confirmed\":false}"));

        assertThat(confirmedTrue.get("tagged").asInt()).isEqualTo(1);
        assertThat(confirmedFalse.get("tagged").asInt()).isEqualTo(1);
        verify(repository, org.mockito.Mockito.times(2)).tag(any(Project.class), anyList(), any(Tag[].class));
    }

    @Test
    public void test_tag_documents_reports_a_malformed_query_as_an_invalid_argument() throws Exception {
        serveAs("local", "foo");
        org.elasticsearch.client.ResponseException rejected = elasticsearchError(400);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenThrow(rejected);

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"query\":\"foo AND\",\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("query");
    }

    // executeRaw answers a missing index with a 404 ResponseException, never the typed ElasticsearchException the
    // java client raises, so the mapping belongs where the raw call is made.
    @Test
    public void test_tag_documents_reports_a_missing_index_as_not_found() throws Exception {
        serveAs("local", "foo");
        org.elasticsearch.client.ResponseException missing = elasticsearchError(404);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenThrow(missing);

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"t\"]}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: foo");
    }

    // The message of a repository failure carries the statement that failed. Only the exceptions this package
    // authors are meant to reach the client.
    @Test
    public void test_a_repository_failure_does_not_hand_the_client_the_sql() throws Exception {
        serveAs("local", "foo");
        when(repository.tag(any(Project.class), anyList(), any(Tag[].class))).thenThrow(new RuntimeException(
                "SQL [insert into \"document_tag\" (\"doc_id\", \"label\", \"prj_id\") values (?, ?, ?) "
                + "on conflict do nothing]; ERROR: value too long for type character varying(64)"));

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.toString()).excludes("document_tag").excludes("insert into").excludes("conflict");
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("RuntimeException");
    }

    // DocumentResource writes the index first, so an index failure leaves the database untouched. The index may
    // hold part of the batch, because groupTagUntag accumulates across its retries before giving up.
    @Test
    public void test_tag_documents_says_so_when_only_the_index_write_failed() throws Exception {
        serveAs("local", "foo");
        when(indexer.tag(any(Project.class), anyList(), any(Tag[].class)))
                .thenThrow(new java.io.IOException("connection refused to elasticsearch:9200"));

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).contains("nothing was saved in the database").contains("retry");
        assertThat(response.toString()).excludes("elasticsearch:9200");
        verifyOnlyTheProjectLookupReachedTheRepository();
    }

    @Test
    public void test_untag_documents_says_so_when_only_the_index_write_failed() throws Exception {
        serveAs("local", "foo");
        when(indexer.untag(any(Project.class), anyList(), any(Tag[].class)))
                .thenThrow(new java.io.IOException("connection refused to elasticsearch:9200"));

        JsonNode response = call("local", "untag_documents",
                                 "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).contains("nothing was removed from the database").contains("retry");
        assertThat(response.toString()).excludes("elasticsearch:9200");
        verifyOnlyTheProjectLookupReachedTheRepository();
    }

    // The Elasticsearch client throws ElasticsearchException, a RuntimeException, for index_not_found and for a
    // failing script. Those are the likely index failures, so they must reach the same explanation.
    @Test
    public void test_tag_documents_says_so_when_the_index_rejects_the_write() throws Exception {
        serveAs("local", "foo");
        when(indexer.tag(any(Project.class), anyList(), any(Tag[].class))).thenThrow(indexMissing());

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).contains("nothing was saved in the database");
    }

    @Test
    public void test_untag_documents_says_so_when_the_index_rejects_the_write() throws Exception {
        serveAs("local", "foo");
        when(indexer.untag(any(Project.class), anyList(), any(Tag[].class))).thenThrow(indexMissing());

        JsonNode response = call("local", "untag_documents",
                                 "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).contains("nothing was removed from the database");
    }

    private static co.elastic.clients.elasticsearch._types.ElasticsearchException indexMissing() {
        return new co.elastic.clients.elasticsearch._types.ElasticsearchException("es/update_by_query",
                co.elastic.clients.elasticsearch._types.ErrorResponse.of(r -> r.status(404).error(
                        co.elastic.clients.elasticsearch._types.ErrorCause.of(
                                c -> c.type("index_not_found_exception").reason("no such index [foo]")))));
    }

    @Test
    public void test_tag_documents_on_ungranted_project_is_forbidden() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"bar\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: bar");
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_untag_documents_on_ungranted_project_is_forbidden() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "untag_documents",
                                 "{\"project\":\"bar\",\"doc_ids\":[\"doc1\"],\"tags\":[\"invoice\"]}");

        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: bar");
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    private String manyTags(int count) {
        List<String> tags = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            tags.add("\"tag" + i + "\"");
        }
        return "[" + String.join(",", tags) + "]";
    }

    /** A JSON array of distinct document ids, so a test about the cap reads as a test about the cap. */
    private String manyDocIds(int count) {
        List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add("\"doc" + i + "\"");
        }
        return "[" + String.join(",", ids) + "]";
    }



    // The columns these land in are document_tag.label varchar(64) and document_tag.doc_id varchar(96)
    // (002-tag-document.yml). Without this rail Postgres rejects the insert and its message, which carries the
    // whole INSERT statement, is what the MCP client gets back.
    @Test
    public void test_tag_documents_rejects_an_over_long_tag() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\""
                                                           + "x".repeat(65) + "\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.toString()).excludes("document_tag");
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    // Hasher.SHA_512 produces 128 character ids, wider than document_tag.doc_id, and SQLite stores them anyway.
    // Rejecting on the column width here would break every tag call on such an instance.
    @Test
    public void test_tag_documents_accepts_a_sha512_length_doc_id() throws Exception {
        serveAs("local", "foo");
        String sha512Id = "a".repeat(128);

        JsonNode result = payload(call("local", "tag_documents",
                                       "{\"project\":\"foo\",\"doc_ids\":[\"" + sha512Id + "\"],\"tags\":[\"invoice\"]}"));

        assertThat(result.get("tagged").asInt()).isEqualTo(1);
        verify(repository).tag(any(Project.class), eq(List.of(sha512Id)), any(Tag[].class));
    }

    // A delete cannot overflow a column, and a label that is already stored and too long must stay removable.
    @Test
    public void test_untag_documents_accepts_an_over_long_tag() throws Exception {
        serveAs("local", "foo");
        String stored = "x".repeat(65);

        JsonNode result = payload(call("local", "untag_documents",
                                       "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"" + stored + "\"]}"));

        assertThat(result.get("untagged").asInt()).isEqualTo(1);
        verify(repository).untag(any(Project.class), anyList(), any(Tag[].class));
    }

    @Test
    public void test_tag_documents_accepts_the_largest_allowed_call() throws Exception {
        serveAs("local", "foo");

        JsonNode result = payload(call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":"
                                                                 + manyDocIds(10000) + ",\"tags\":[\"invoice\"]}"));

        assertThat(result.get("tagged").asInt()).isEqualTo(10000);
    }

    @Test
    public void test_tag_documents_above_10000_ids_is_invalid() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":" + manyDocIds(10001)
                                                           + ",\"tags\":[\"invoice\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    // The product is what bounds the work: one row per pair. 10000 x 100 is a million rows and took 29 seconds
    // against PostgreSQL, long enough for a client to give up while the transaction is still open.
    @Test
    public void test_tag_documents_beyond_the_write_budget_is_invalid() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":" + manyDocIds(10000)
                                                           + ",\"tags\":" + manyTags(100) + "}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("1000000");
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_tag_documents_at_the_write_budget_is_accepted() throws Exception {
        serveAs("local", "foo");

        JsonNode result = payload(call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":"
                                                                 + manyDocIds(10000) + ",\"tags\":"
                                                                 + manyTags(10) + "}"));

        assertThat(result.get("tagged").asInt()).isEqualTo(10000);
    }

    // Untagging deletes with two IN lists, so the product does not multiply the work and is not capped.
    @Test
    public void test_untag_documents_is_not_capped_by_the_write_budget() throws Exception {
        serveAs("local", "foo");

        JsonNode result = payload(call("local", "untag_documents", "{\"project\":\"foo\",\"doc_ids\":"
                                                                   + manyDocIds(10000) + ",\"tags\":"
                                                                   + manyTags(100) + "}"));

        assertThat(result.get("untagged").asInt()).isEqualTo(10000);
    }

    @Test
    public void test_tag_documents_rejects_bad_lists() throws Exception {
        serveAs("local", "foo");

        assertThat(call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":[],\"tags\":[\"a\"]}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":[1],\"tags\":[\"a\"]}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"],\"tags\":[\"\"]}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "tag_documents", "{\"project\":\"foo\",\"doc_ids\":[\"doc1\"]}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(call("local", "tag_documents", "{\"doc_ids\":[\"doc1\"],\"tags\":[\"a\"]}")
                           .at("/error/code").asInt()).isEqualTo(-32602);
        verifyOnlyTheProjectLookupReachedTheRepository();
        verifyNoInteractions(indexer);
    }

    @Test
    public void test_get_document_lists_its_tags() throws Exception {
        serveAs("local", "foo");
        when(indexer.get("foo", "doc1", "doc1")).thenReturn(doc("hello world"));
        when(indexer.getExtractedText("foo", "doc1", null, 0, 11, null))
                .thenReturn(new ExtractedText("hello world", 0, 11, 11));
        when(repository.getTags(new Project("foo"), "doc1"))
                .thenReturn(List.of(new Tag("invoice"), new Tag("Reviewed")));

        JsonNode result = payload(call("local", "get_document", "{\"project\":\"foo\",\"id\":\"doc1\"}"));

        assertThat(result.get("tags").size()).isEqualTo(2);
        assertThat(result.at("/tags/0").asText()).isEqualTo("invoice");
        assertThat(result.at("/tags/1").asText()).isEqualTo("Reviewed");
    }

    @Test
    public void test_get_document_without_tags_returns_an_empty_list() throws Exception {
        serveAs("local", "foo");
        when(indexer.get("foo", "doc1", "doc1")).thenReturn(doc("hello world"));
        when(indexer.getExtractedText("foo", "doc1", null, 0, 11, null))
                .thenReturn(new ExtractedText("hello world", 0, 11, 11));

        JsonNode result = payload(call("local", "get_document", "{\"project\":\"foo\",\"id\":\"doc1\"}"));

        assertThat(result.get("tags").isArray()).isTrue();
        assertThat(result.get("tags").size()).isEqualTo(0);
    }

    @Test
    public void test_list_tags_returns_the_buckets_in_order() throws Exception {
        serveAs("local", "foo");
        when(repository.getTagCounts(eq(Project.project("foo")), eq(50))).thenReturn(
                List.of(new Repository.Aggregate<>("invoice", 12), new Repository.Aggregate<>("contract", 3)));

        JsonNode tags = payload(call("local", "list_tags", "{\"project\":\"foo\"}"));

        assertThat(tags.size()).isEqualTo(2);
        assertThat(tags.at("/0/tag").asText()).isEqualTo("invoice");
        assertThat(tags.at("/0/count").asLong()).isEqualTo(12);
        assertThat(tags.at("/1/tag").asText()).isEqualTo("contract");
    }

    @Test
    public void test_list_tags_passes_the_size_through() throws Exception {
        serveAs("local", "foo");
        when(repository.getTagCounts(eq(Project.project("foo")), eq(5))).thenReturn(List.of());

        call("local", "list_tags", "{\"project\":\"foo\",\"size\":5}");

        verify(repository).getTagCounts(eq(Project.project("foo")), eq(5));
    }

    @Test
    public void test_list_tags_returns_the_stored_casing_verbatim() throws Exception {
        serveAs("local", "foo");
        when(repository.getTagCounts(eq(Project.project("foo")), eq(50))).thenReturn(
                List.of(new Repository.Aggregate<>("Invoice", 1)));

        JsonNode tags = payload(call("local", "list_tags", "{\"project\":\"foo\"}"));

        assertThat(tags.at("/0/tag").asText()).isEqualTo("Invoice");
    }

    @Test
    public void test_list_tags_on_a_project_without_tags_is_empty() throws Exception {
        serveAs("local", "foo");
        when(repository.getTagCounts(eq(Project.project("foo")), eq(50))).thenReturn(List.of());

        JsonNode tags = payload(call("local", "list_tags", "{\"project\":\"foo\"}"));

        assertThat(tags.isArray()).isTrue();
        assertThat(tags.size()).isEqualTo(0);
    }

    @Test
    public void test_list_tags_on_ungranted_project_is_forbidden() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "list_tags", "{\"project\":\"bar\"}");

        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: bar");
        verifyOnlyTheProjectLookupReachedTheRepository();
    }

    @Test
    public void test_list_tags_size_above_500_is_invalid() throws Exception {
        serveAs("local", "foo");

        assertThat(call("local", "list_tags", "{\"project\":\"foo\",\"size\":501}").at("/error/code").asInt())
                .isEqualTo(-32602);
        verifyOnlyTheProjectLookupReachedTheRepository();
    }

    @Test
    public void test_list_tags_rejects_project_with_a_comma_as_forbidden() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "list_tags", "{\"project\":\"foo,bar\"}");

        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("forbidden: foo,bar");
    }

    @Test
    public void test_search_documents_reports_a_missing_index_as_not_found() throws Exception {
        serveAs("local", "foo");
        org.elasticsearch.client.ResponseException missing = elasticsearchError(404);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenThrow(missing);

        JsonNode response = call("local", "search_documents", "{\"project\":\"foo\",\"query\":\"leak\"}");

        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(response.at("/result/content/0/text").asText()).isEqualTo("not found: foo");
        assertThat(response.toString()).excludes("elasticsearch:9200");
    }

    // The agent sends next_query back as query, so wrapping it again each round would grow the query without
    // bound. The filter is idempotent, and so is the query that already carries it.
    @Test
    public void test_the_continuation_query_is_not_wrapped_twice_when_sent_back() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "gte"));
        String continuation = "(content:passeport) AND NOT (tags:\\\"passeport\\\")";

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"" + continuation + "\",\"tags\":[\"passeport\"],\"confirmed\":true}"));

        assertThat(result.get("next_query").asText()).isEqualTo("(content:passeport) AND NOT (tags:\"passeport\")");
    }

    // One confirmed call writes one batch, not the whole match set, so the count alone would promise more than
    // the next call delivers.
    @Test
    public void test_the_confirmation_says_how_many_the_next_call_writes() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":9000,\"relation\":\"eq\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":" + tagList(20) + "}"));

        assertThat(result.get("matched").asInt()).isEqualTo(9000);
        assertThat(result.get("message").asText()).contains("first 5000");
    }

    @Test
    public void test_the_confirmation_says_the_next_call_takes_everything_when_it_fits() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":12,\"relation\":\"eq\"},\"hits\":[]}}");

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"]}"));

        assertThat(result.get("message").asText()).contains("all of them");
    }

    // A label the write would refuse is refused before the first pass answers, so no count is reported for an
    // operation that can only fail.
    @Test
    public void test_tag_documents_rejects_an_over_long_tag_before_counting() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents", "{\"project\":\"foo\",\"query\":\"content:a\",\"tags\":[\""
                                                           + "t".repeat(65) + "\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("tag longer than 64 characters");
        verify(indexer, never()).executeRaw(eq("POST"), eq("foo/_search?preference=local"), any());
    }

    // In query mode a retry re-resolves the query, and the documents the index already changed have dropped out
    // of it, so the by-id promise that a retry reconciles does not hold here.
    @Test
    public void test_a_failed_tag_by_query_write_does_not_promise_a_retry_reconciles() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":1,\"relation\":\"eq\"},\"hits\":[{\"_id\":\"doc1\"}]}}");
        when(indexer.tag(any(Project.class), anyList(), any(Tag[].class))).thenThrow(indexMissing());

        JsonNode response = call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:passeport\",\"tags\":[\"passeport\"],\"confirmed\":true}");

        String message = response.at("/result/content/0/text").asText();
        assertThat(response.at("/result/isError").asBoolean()).isTrue();
        assertThat(message).contains("no longer match the query").contains("doc_ids");
        assertThat(message).excludes("retry of this call will reconcile");
    }

    @Test
    public void test_a_failed_untag_by_query_write_does_not_promise_a_retry_reconciles() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":1,\"relation\":\"eq\"},"
                + "\"hits\":[{\"_id\":\"doc1\",\"_source\":{\"tags\":[\"mistake\"]}}]}}");
        when(indexer.untag(any(Project.class), anyList(), any(Tag[].class))).thenThrow(indexMissing());

        JsonNode response = call("local", "untag_documents",
                "{\"project\":\"foo\",\"query\":\"tags:mistake\",\"tags\":[\"mistake\"],\"confirmed\":true}");

        String message = response.at("/result/content/0/text").asText();
        assertThat(message).contains("no longer match the query").contains("doc_ids");
        assertThat(message).excludes("retry of this call will reconcile");
    }

    // search_documents refuses a comma-separated project; without the same guard here the first pass would count
    // across both indices and only the confirmed call would be refused.
    @Test
    public void test_tag_documents_rejects_a_comma_separated_project() throws Exception {
        serveAs("local", "foo", "bar");

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo,bar\",\"query\":\"content:a\",\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("project");
        verify(indexer, never()).executeRaw(any(), any(), any());
    }

    @Test
    public void test_tag_documents_rejects_a_blank_query() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"query\":\"   \",\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("query");
        verify(indexer, never()).executeRaw(any(), any(), any());
    }

    @Test
    public void test_tag_documents_rejects_a_query_that_is_not_a_string() throws Exception {
        serveAs("local", "foo");

        JsonNode response = call("local", "tag_documents",
                                 "{\"project\":\"foo\",\"query\":[\"content:a\"],\"tags\":[\"t\"]}");

        assertThat(response.at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(response.at("/error/message").asText()).contains("query");
    }


    // The tags field lowercases what it indexes, so tags:"Invoice" matches a document stored as "invoice" while
    // the untag script, comparing exactly, removes nothing. Repeating that batch is the loop the design calls an
    // anti-goal, so a full batch with nothing to remove stops and names the casing.
    @Test
    public void test_untag_by_query_stops_instead_of_looping_on_a_casing_mismatch() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                fullBatchSearchResponse(10000, "gte", "invoice"));

        JsonNode result = payload(call("local", "untag_documents",
                "{\"project\":\"foo\",\"query\":\"tags:Invoice\",\"tags\":[\"Invoice\"],\"confirmed\":true}"));

        assertThat(result.get("untagged").asInt()).isEqualTo(0);
        assertThat(result.get("more").asBoolean()).isFalse();
        assertThat(result.has("next_query")).isFalse();
        assertThat(result.get("message").asText()).contains("exact casing").contains("list_tags");
        verify(indexer, never()).untag(any(Project.class), anyList(), any(Tag[].class));
        verify(repository, never()).untag(any(Project.class), anyList(), any(Tag[].class));
    }

    @Test
    public void test_untag_by_query_writes_only_the_documents_carrying_the_exact_label() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":2,\"relation\":\"eq\"},\"hits\":["
                + "{\"_id\":\"doc1\",\"_source\":{\"tags\":[\"Invoice\"]}},"
                + "{\"_id\":\"doc2\",\"_source\":{\"tags\":[\"invoice\"]}}]}}");

        JsonNode result = payload(call("local", "untag_documents",
                "{\"project\":\"foo\",\"query\":\"tags:Invoice\",\"tags\":[\"Invoice\"],\"confirmed\":true}"));

        verify(indexer).untag(eq(new Project("foo")), eq(List.of("doc1")), any(Tag[].class));
        verify(repository).untag(eq(new Project("foo")), eq(List.of("doc1")), any(Tag[].class));
        assertThat(result.get("untagged").asInt()).isEqualTo(1);
    }

    // The mirror case for tagging: a document stored as "invoice" is still missing "Invoice", so it is written
    // rather than counted as already done.
    @Test
    public void test_tag_by_query_still_writes_a_document_whose_label_differs_in_case() throws Exception {
        serveAs("local", "foo");
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), any())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":1,\"relation\":\"eq\"},"
                + "\"hits\":[{\"_id\":\"doc1\",\"_source\":{\"tags\":[\"invoice\"]}}]}}");

        JsonNode result = payload(call("local", "tag_documents",
                "{\"project\":\"foo\",\"query\":\"content:a\",\"tags\":[\"Invoice\"],\"confirmed\":true}"));

        verify(indexer).tag(eq(new Project("foo")), eq(List.of("doc1")), any(Tag[].class));
        assertThat(result.get("tagged").asInt()).isEqualTo(1);
    }

    @Test
    public void test_the_resolve_search_asks_for_the_stored_tags() throws Exception {
        serveAs("local", "foo");
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        when(indexer.executeRaw(eq("POST"), eq("foo/_search?preference=local"), body.capture())).thenReturn(
                "{\"hits\":{\"total\":{\"value\":0,\"relation\":\"eq\"},\"hits\":[]}}");

        call("local", "untag_documents",
             "{\"project\":\"foo\",\"query\":\"tags:a\",\"tags\":[\"a\"],\"confirmed\":true}");

        assertThat(MAPPER.readTree(body.getValue()).at("/_source/0").asText()).isEqualTo("tags");
    }

    private static String tagList(int count) {
        List<String> tags = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            tags.add("\"t" + i + "\"");
        }
        return "[" + String.join(",", tags) + "]";
    }
}
