package org.icij.datashare.web;

import com.fasterxml.jackson.core.type.TypeReference;
import net.codestory.http.*;
import net.codestory.http.errors.BadRequestException;
import net.codestory.http.filters.basic.BasicAuthFilter;
import net.codestory.rest.Response;
import net.codestory.rest.RestAssert;
import net.codestory.rest.ShouldChain;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.asynctasks.Group;
import org.icij.datashare.asynctasks.Task;
import org.icij.datashare.asynctasks.TaskFilters;
import org.icij.datashare.asynctasks.TaskAlreadyExists;
import org.icij.datashare.asynctasks.TaskManager;
import org.icij.datashare.asynctasks.TaskManagerMemory;
import org.icij.datashare.asynctasks.TaskRepositoryMemory;
import org.icij.datashare.asynctasks.bus.amqp.TaskCreation;
import org.icij.datashare.batch.BatchSearch;
import org.icij.datashare.batch.BatchDownload;
import org.icij.datashare.batch.BatchSearchRecord;
import org.icij.datashare.batch.BatchSearchRepository;
import org.icij.datashare.cli.Mode;
import org.icij.datashare.db.JooqRepository;
import org.icij.datashare.extension.PipelineRegistry;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.nlp.EmailPipeline;
import org.icij.datashare.policies.*;
import org.icij.datashare.session.DatashareUser;
import org.icij.datashare.session.LocalUserFilter;
import org.icij.datashare.session.ScopedUser;
import net.codestory.http.security.Users;
import org.icij.datashare.tasks.*;
import org.icij.datashare.test.DatashareTimeRule;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.ProjectProxy;
import org.icij.datashare.text.nlp.AbstractModels;
import org.icij.datashare.user.User;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;
import org.jetbrains.annotations.NotNull;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

import java.io.IOException;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;

import static java.lang.String.format;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.fest.assertions.Assertions.assertThat;
import static org.fest.assertions.MapAssert.entry;
import static org.icij.datashare.CollectionUtils.asSet;
import static org.icij.datashare.PropertiesProvider.DATA_DIR_OPT;
import static org.icij.datashare.PropertiesProvider.REPORT_NAME_OPT;
import static org.icij.datashare.asynctasks.Task.State.RUNNING;
import static org.icij.datashare.cli.DatashareCliOptions.BATCH_DOWNLOAD_DIR_OPT;
import static org.icij.datashare.cli.DatashareCliOptions.TASK_MANAGER_POLLING_INTERVAL_OPT;
import static org.icij.datashare.session.DatashareUser.singleUser;
import static org.icij.datashare.text.Project.project;
import static org.icij.datashare.user.User.local;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.mockito.MockitoAnnotations.openMocks;

public class TaskResourceTest extends AbstractProdWebServerTest {
    // matches the name field only: a ScanTask id also appears inside the IndexTask args
    private static final String SCAN_TASK_NAME_FIELD = "\"name\":\"org.icij.datashare.tasks.ScanTask\"";
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();
    @Rule
    public DatashareTimeRule time = new DatashareTimeRule("2021-07-07T12:23:34Z");
    @Mock
    JooqRepository jooqRepository;
    @Mock
    BatchSearchRepository batchSearchRepository;

    private static final TestTaskUtils.DatashareTaskFactoryForTest taskFactory = mock(TestTaskUtils.DatashareTaskFactoryForTest.class);
    private static final TaskRepositoryMemory taskRepository = new TaskRepositoryMemory();
    private static final TaskManagerMemory taskManager = new TaskManagerMemory(taskFactory, taskRepository, new PropertiesProvider(Map.of(TASK_MANAGER_POLLING_INTERVAL_OPT, "500")), new CountDownLatch(1));

    private static AutoCloseable mocks;
    private TaskFinder taskFinder;
    Authorizer authorizer;
    @Mock
    CasbinRuleAdapter adapter;
    @Mock
    Users users;

    @Before
    public void setUp() {
        mocks = openMocks(this);
        this.taskFinder = new TaskFinder(taskManager, batchSearchRepository);
        when(jooqRepository.getProjects()).thenReturn(new ArrayList<>());
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(new ArrayList<>());
        PipelineRegistry pipelineRegistry = new PipelineRegistry(getDefaultPropertiesProvider());
        pipelineRegistry.register(EmailPipeline.class);
        LocalUserFilter localUserFilter = new LocalUserFilter(getDefaultPropertiesProvider(), jooqRepository);
        configure(routes -> routes
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(localUserFilter)
        );
        TestTaskUtils.init(taskFactory);
    }

    @After
    public void tearDown() throws Exception {
        taskManager.stopTasks(new TaskFilters());
        taskManager.awaitTermination(2, SECONDS);
        taskManager.clear();
        taskRepository.clear();
        mocks.close();
    }

    @Test
    public void test_get_task_with_different_user() throws IOException {
        String taskIdOfOtherUser = taskManager.startTask(TestSleepingTask.class, User.localUser("differentUser"), new HashMap<>());
        taskManager.stopTask(taskIdOfOtherUser);
        // The test setup will make the request come from local user different from "differentUser"
        get("/api/task/"+taskIdOfOtherUser).should().respond(403);
    }

    @Test
    public void test_get_task_for_published_batch_search_owned_by_different_user() {
        BatchSearchRecord publishedRecord = new BatchSearchRecord(
                UUID.randomUUID().toString(), List.of("project"), "name", "description",
                123, 123, new Date(), BatchSearchRecord.State.SUCCESS, "/",
                User.localUser("differentUser"), 0, true, null, null);
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of(publishedRecord));
        get("/api/task/" + publishedRecord.uuid).should().respond(200);
    }

    @Test
    public void test_get_task_result_with_different_user() throws IOException {
        String taskIdOfOtherUser = taskManager.startTask(TestSleepingTask.class, User.localUser("differentUser"), new HashMap<>());
        taskManager.stopTask(taskIdOfOtherUser);
        get("/api/task/" + taskIdOfOtherUser + "/result").should().respond(403);
    }

    @Test
    public void test_get_task_result_for_published_batch_search_owned_by_different_user() {
        BatchSearchRecord publishedRecord = new BatchSearchRecord(
                UUID.randomUUID().toString(), List.of("project"), "name", "description",
                123, 123, new Date(), BatchSearchRecord.State.SUCCESS, "/",
                User.localUser("differentUser"), 0, true, null, null);
        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of(publishedRecord));
        get("/api/task/" + publishedRecord.uuid + "/result").should().respond(200);
    }

    @Test
    public void test_get_tasks_with_correct_id() throws IOException {
        String dummyTaskId = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());
        get("/api/task").should()
                .respond(200)
                .contain("\"id\":\"" + dummyTaskId + "\"")
                .contain("\"state\":\"RUNNING\"");
        put("/api/task/stop/" + dummyTaskId).should()
                .respond(200)
                .contain("true");
        get("/api/task").should()
                .respond(200)
                .contain("\"id\":\"" + dummyTaskId + "\"")
                .contain("\"state\":\"CANCELLED\"");
    }

    @Test
    public void test_get_tasks() {
        String subpath = getClass().getResource("/docs/doc.txt").getPath().substring(1);
        String body = "{\"options\":{\"reportName\": \"foo\"}}";
        post("/api/task/batchUpdate/index/" + subpath, body).should().haveType("application/json");

        get("/api/task?args.dataDir=docs").should().contain("ScanTask").not().contain("IndexTask");
        get("/api/task").should().haveType("application/json").contain("IndexTask").contain("ScanTask");
        get("/api/task?name=Index").should().contain("IndexTask").not().contain(SCAN_TASK_NAME_FIELD);
    }

    @Test
    public void test_get_tasks_filtered_on_multiple_names_or_type() {
        String subpath = getClass().getResource("/docs/doc.txt").getPath().substring(1);
        String body = "{\"options\":{\"reportName\": \"foo\"}}";
        post("/api/task/batchUpdate/index/" + subpath, body).should().haveType("application/json");

        get("/api/task").should().haveType("application/json").contain("IndexTask").contain("ScanTask");
        get("/api/task?name=scan|index").should().contain("ScanTask").contain("IndexTask");
        get("/api/task?type=scan|index").should().contain("ScanTask").contain("IndexTask");
    }

    @Test
    public void test_get_tasks_with_unknown_type() {
        get("/api/task?type=foo").should().respond(400).haveType("application/json").contain("TaskType.FOO");
    }

    @Test
    public void test_get_tasks_including_batch_search_runner_proxy() {
        List<ProjectProxy> projects = List.of(project("project"));
        BatchSearchRecord batchSearchRecord = new BatchSearchRecord(projects, "name", "description", 123, new Date(), "/");

        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of(batchSearchRecord));

        get("/api/task").should().contain("BatchSearchRunnerProxy");
    }

    @Test
    public void test_get_tasks_including_filtered_batch_search_runner_proxy() {
        List<ProjectProxy> projects = List.of(project("project"));
        BatchSearchRecord batchSearchRecord = new BatchSearchRecord(projects, "foo", "bar", 123, new Date(), "/");

        when(batchSearchRepository.getRecords(any(), any())).thenReturn(List.of(batchSearchRecord));

        get("/api/task").should().contain("BatchSearchRunnerProxy");
        get("/api/task?args.batchRecord.name=foo").should().contain("BatchSearchRunnerProxy");
        get("/api/task?args.batchRecord.name=oo").should().contain("BatchSearchRunnerProxy");
    }

    @Test
    public void test_get_tasks_paginated_with_zero_tasks() {
        get("/api/task?size=10").should().haveType("application/json")
                .contain("\"count\":0")
                .contain("\"total\":0")
                .contain("\"from\":0")
                .contain("\"size\":10");
    }

    @Test
    public void test_get_tasks_paginated_with_two_tasks() {
        String subpath = getClass().getResource("/docs/doc.txt").getPath().substring(1);
        String body = "{\"options\":{\"reportName\": \"foo\"}}";
        post("/api/task/batchUpdate/index/" + subpath, body).should().haveType("application/json");

        get("/api/task?size=4").should().haveType("application/json")
                .contain("\"count\":2")
                .contain("\"total\":2")
                .contain("\"from\":0")
                .contain("\"size\":4");
    }

    @Test
    public void test_get_tasks_paginated_with_four_tasks_from_first_page() {
        String subpath = getClass().getResource("/docs/doc.txt").getPath().substring(1);
        String body = "{\"options\":{\"reportName\": \"foo\"}}";
        post("/api/task/batchUpdate/index/" + subpath, body).should().haveType("application/json");
        post("/api/task/batchUpdate/index/" + subpath, body).should().haveType("application/json");

        get("/api/task?size=2").should().haveType("application/json")
                .contain("\"count\":2")
                .contain("\"total\":4")
                .contain("\"from\":0")
                .contain("\"size\":2");
    }

    @Test
    public void test_get_tasks_paginated_with_four_tasks_from_second_page() {
        String subpath = getClass().getResource("/docs/doc.txt").getPath().substring(1);
        String body = "{\"options\":{\"reportName\": \"foo\"}}";
        post("/api/task/batchUpdate/index/" + subpath, body).should().haveType("application/json");
        post("/api/task/batchUpdate/index/" + subpath, body).should().haveType("application/json");

        get("/api/task?size=2&from=2").should().haveType("application/json")
                .contain("\"count\":2")
                .contain("\"total\":4")
                .contain("\"from\":2")
                .contain("\"size\":2");
    }

    @Test
    public void test_get_tasks_filter() {
        String subpath = getClass().getResource("/docs/doc.txt").getPath().substring(1);
        String bodyFoo = "{\"options\":{\"defaultProject\": \"foo\"}}";
        String bodyBar = "{\"options\":{\"defaultProject\": \"bar\"}}";
        post("/api/task/batchUpdate/index/" + subpath, bodyFoo).should().haveType("application/json");
        post("/api/task/batchUpdate/index/" + subpath, bodyBar).should().haveType("application/json");

        get("/api/task?size=1").should().contain("\"count\":1").contain("\"total\":4");
        get("/api/task?size=1&args.defaultProject=foo").should().contain("\"count\":1").contain("\"total\":2");
        get("/api/task?size=1&args.defaultProject=bar").should().contain("\"count\":1").contain("\"total\":2");
        get("/api/task?size=1&args.defaultProject=ice").should().contain("\"count\":0").contain("\"total\":0");
    }

    @Test
    public void test_get_tasks_filter_case_insensitive() {
        String subpath = getClass().getResource("/docs/doc.txt").getPath().substring(1);
        String bodyFoo = "{\"options\":{\"defaultProject\": \"foo\"}}";
        String bodyBar = "{\"options\":{\"defaultProject\": \"bar\"}}";
        post("/api/task/batchUpdate/index/" + subpath, bodyFoo).should().haveType("application/json");
        post("/api/task/batchUpdate/index/" + subpath, bodyBar).should().haveType("application/json");

        get("/api/task?size=1").should().contain("\"count\":1").contain("\"total\":4");
        get("/api/task?size=1&args.defaultProject=FOO")
                .should()
                .contain("\"count\":1")
                .contain("\"total\":2")
                .contain("\"defaultProject\":\"foo\"");
    }

    @Test
    public void test_get_all_tasks_filter() {
        post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1),
                "{\"options\":{\"reportName\": \"foo\"}}").should().haveType("application/json");

        get("/api/task/all").should().haveType("application/json").contain("IndexTask").contain("ScanTask");
        get("/api/task/all?name=Index").should().contain("IndexTask").not().contain(SCAN_TASK_NAME_FIELD);
        get("/api/task/all?args.dataDir=docs").should().contain("ScanTask").not().contain("IndexTask");
    }

    @Test
    public void test_get_all_tasks_paginated() throws Exception {
        post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1),
                "{\"options\":{\"reportName\": \"foo1\"}}").should().haveType("application/json");
        post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/embedded_doc.eml").getPath().substring(1),
                "{\"options\":{\"reportName\": \"foo2\"}}").should().haveType("application/json");

        List<Map<String, Object>> jsonTasks = JsonObjectMapper.readValue(get("/api/task/all").response().content(), new TypeReference<>() {});
        assertThat(jsonTasks).hasSize(4);

        List<Map<String, Object>> twoFirst = JsonObjectMapper.readValue(get("/api/task/all?size=2").response().content(), new TypeReference<>() {});
        assertThat(twoFirst).hasSize(2);
        List<Map<String, Object>> twoLast = JsonObjectMapper.readValue(get("/api/task/all?size=2&from=2").response().content(), new TypeReference<>() {});
        assertThat(twoLast).hasSize(2);
        assertThat(twoFirst).isNotEqualTo(twoLast);
    }

    @Test
    public void test_get_all_tasks_sorted() throws Exception {
        post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1),
                "{\"options\":{\"reportName\": \"foo\"}}").should().haveType("application/json");
        assertThat(JsonObjectMapper.readValue(get("/api/task/all").response().content(), new TypeReference<List<Map<String, Object>>>() {}).stream()
                .map(t -> t.get("name")).toList()).isEqualTo(List.of("org.icij.datashare.tasks.IndexTask", "org.icij.datashare.tasks.ScanTask"));
        assertThat(JsonObjectMapper.readValue(get("/api/task/all?order=desc").response().content(), new TypeReference<List<Map<String, Object>>>() {}).stream()
                .map(t -> t.get("name")).toList()).isEqualTo(List.of("org.icij.datashare.tasks.ScanTask", "org.icij.datashare.tasks.IndexTask"));
    }

    @Test
    public void test_index_file() throws IOException, InterruptedException {
        RestAssert response = post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1), "{}");

        ShouldChain responseBody = response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        responseBody.should().contain(format(taskNames.get(0)));
        responseBody.should().contain(taskNames.get(1));

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args).excludes(entry("reportName", "extract:report:map"));
    }

    @Test
    public void test_index_file_with_post_option() throws IOException, InterruptedException {
        String path = getClass().getResource("/docs/doc.txt").getPath();
        String body = String.format("{ \"options\":{\"path\": \"%s\"}} }", path);
        RestAssert response = post("/api/task/batchUpdate/index", body);

        ShouldChain responseBody = response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        responseBody.should().contain(format(taskNames.get(0)));
        responseBody.should().contain(taskNames.get(1));

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args).excludes(entry("reportName", "extract:report:map"));
    }

    @Test
    public void test_index_file_forbidden_in_server_mode() {
        configure(routes -> {
            PropertiesProvider propertiesProvider = new PropertiesProvider(Map.of("mode", Mode.SERVER.name()));
            TaskResource taskResource = new TaskResource(taskFactory, taskManager, propertiesProvider, batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry());
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", singleUser(local()));
            routes.filter(basicAuthFilter).add(taskResource);
        });

        String path = "/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1);
        RestAssert response = post(path, "{}").withPreemptiveAuthentication("local", "pass");
        response.should().respond(403);
    }

    @Test
    public void test_index_forbidden_in_server_mode() {
        configure(routes -> {
            PropertiesProvider propertiesProvider = new PropertiesProvider(Map.of("mode", Mode.SERVER.name()));
            TaskResource taskResource = new TaskResource(taskFactory, taskManager, propertiesProvider, batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry());
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", singleUser(local()));
            routes.filter(basicAuthFilter).add(taskResource);
        });

        String path = "/api/task/batchUpdate/index";
        RestAssert response = post(path, "{}").withPreemptiveAuthentication("local", "pass");
        response.should().respond(403);
    }


    @Test
    public void test_index_file_without_filter_should_not_pass_report_map_to_task() throws IOException {
        String body = "{\"options\":{\"reportName\": \"foo\"}}";
        post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1), body).should().haveType("application/json");

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args).excludes(entry("reportName", "foo"));
    }

    @Test
    public void test_index_file_and_filter() throws IOException, InterruptedException {
        String body = "{\"options\":{\"filter\": true}}";
        RestAssert response = post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1), body);

        ShouldChain responseBody = response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        responseBody.should().contain(taskNames.get(0));
        responseBody.should().contain(taskNames.get(1));

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args).includes(entry("reportName", "extract:report:local-datashare"));
    }

    @Test
    public void test_index_file_and_filter_with_custom_report_map() throws IOException, InterruptedException {
        String body = "{\"options\":{\"filter\": true, \"defaultProject\": \"foo\"}}";
        RestAssert response = post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1), body);

        ShouldChain responseBody = response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        responseBody.should().contain(taskNames.get(0));
        responseBody.should().contain(taskNames.get(1));

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args).includes(entry("reportName", "extract:report:foo"));
    }

    @Test
    public void test_index_file_and_filter_with_custom_queue() throws IOException, InterruptedException {
        String body = "{\"options\":{\"filter\": true, \"defaultProject\": \"foo\"}}";
        RestAssert response = post("/api/task/batchUpdate/index/" + getClass().getResource("/docs/doc.txt").getPath().substring(1), body);

        ShouldChain responseBody = response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        responseBody.should().contain(taskNames.get(0));
        responseBody.should().contain(taskNames.get(1));
    }

    @Test
    public void test_index_directory() throws IOException, InterruptedException {
        RestAssert response = post("/api/task/batchUpdate/index/file/" + getClass().getResource("/docs/").getPath().substring(1), "{}");

        ShouldChain responseBody = response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        responseBody.should().contain(taskNames.get(0));
        responseBody.should().contain(taskNames.get(1));
    }

    @Test(timeout = 2000)
    public void test_index_and_scan_default_directory() throws IOException {
        RestAssert response = post("/api/task/batchUpdate/index/file", "{}");
        Map<String, Object> properties = getDefaultProperties();
        properties.put("foo", "bar");

        response.should().respond(200).haveType("application/json");
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args).
                includes(entry("dataDir", "/default/data/dir"));
    }

    @Test
    public void test_index_and_scan_directory_with_options() throws IOException {
        String path = Objects.requireNonNull(getClass().getResource("/docs")).getPath();
        String filePath = path.substring(1);
        String body = "{\"options\":{\"foo\":\"baz\",\"key\":\"val\"}}";
        RestAssert response = post("/api/task/batchUpdate/index/" + filePath, body);

        response.should().haveType("application/json");
        Map<String, Object> defaultProperties = getDefaultProperties();
        defaultProperties.put("foo", "baz");
        defaultProperties.put("key", "val");
        defaultProperties.put("user", User.local());
        defaultProperties.remove(REPORT_NAME_OPT);
        // the index stage is gated on the scan task it follows
        defaultProperties.put(UpstreamGate.UPSTREAM_TASK_ID, findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().id);

        assertThat(taskManager.getTasks().toList()).hasSize(2);
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args.get(DATA_DIR_OPT)).isEqualTo(path);

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args).isEqualTo(defaultProperties);
    }

    @Test
    public void test_index_and_scan_directory_with_options_including_filepath() throws IOException {
        String path = Objects.requireNonNull(getClass().getResource("/docs")).getPath();
        String body = String.format("{\"options\":{\"foo\":\"baz\",\"path\":\"%s\"}}", path);
        RestAssert response = post("/api/task/batchUpdate/index", body);

        response.should().haveType("application/json");
        Map<String, Object> defaultProperties = getDefaultProperties();
        defaultProperties.put("foo", "baz");
        defaultProperties.put("path", path);
        defaultProperties.put("user", User.local());
        defaultProperties.remove(REPORT_NAME_OPT);
        defaultProperties.put(UpstreamGate.UPSTREAM_TASK_ID, findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().id);

        assertThat(taskManager.getTasks().toList()).hasSize(2);
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args.get(DATA_DIR_OPT)).isEqualTo(path);

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args).isEqualTo(defaultProperties);
    }

    @Test
    public void test_index_queue_with_options() throws IOException {
        String body = "{\"options\":{\"key1\":\"val1\",\"key2\":\"val2\"}}";
        RestAssert response = post("/api/task/batchUpdate/index", body);
        response.should().haveType("application/json");

        Map<String, Object> defaultProperties = getDefaultProperties();
        defaultProperties.put("key1", "val1");
        defaultProperties.put("key2", "val2");
        defaultProperties.put("user", User.local());

        List<Task<?>> tasks = taskManager.getTasks().toList();
        assertThat(tasks).hasSize(1);
        assertThat(tasks.get(0).name).isEqualTo("org.icij.datashare.tasks.IndexTask");

        assertThat(tasks.get(0).args).isEqualTo(defaultProperties);
    }

    @Test
    public void test_scan_with_options() throws IOException, InterruptedException {
        String path = getClass().getResource("/docs").getPath();
        RestAssert response = post("/api/task/batchUpdate/scan/" + path.substring(1),
                "{\"options\":{\"key\":\"val\",\"foo\":\"qux\"}}");

        ShouldChain responseBody = response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        assertThat(taskNames.size()).isEqualTo(1);
        responseBody.should().contain(taskNames.get(0));
        Map<String, Object> defaultProperties = getDefaultProperties();
        defaultProperties.put("key", "val");
        defaultProperties.put("foo", "qux");
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args).
                includes(entry("key", "val"), entry("foo", "qux"), entry(DATA_DIR_OPT, path));
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask")).isNotNull();
    }

    @Test
    public void test_scan_forbidden_in_server_mode() {
        configure(routes -> {
            PropertiesProvider propertiesProvider = new PropertiesProvider(Map.of("mode", Mode.SERVER.name()));
            TaskResource taskResource = new TaskResource(taskFactory, taskManager, propertiesProvider, batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry());
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", singleUser(local()));
            routes.filter(basicAuthFilter).add(taskResource);
        });

        String path = "/api/task/batchUpdate/scan/" + getClass().getResource("/docs").getPath().substring(1);
        RestAssert response = post(path, "{}").withPreemptiveAuthentication("local", "pass");
        response.should().respond(403);
    }

    @Test
    public void test_scan_queue_is_created_correctly() throws IOException, InterruptedException {
        String body = "{\"options\":{\"filter\": true, \"defaultProject\": \"foo\"}}";
        String path = Objects.requireNonNull(getClass().getResource("/docs/")).getPath();
        RestAssert response = post("/api/task/batchUpdate/scan/" + path.substring(1), body);
        response.should().haveType("application/json");
        taskManager.awaitTermination(1, SECONDS);

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args).
                includes(entry("queueName", "extract:queue:foo:1725215461"));
    }

    @Test
    public void test_digest_project_name_is_created_correctly() throws IOException, InterruptedException {
        String body = "{\"options\":{\"filter\": true, \"defaultProject\": \"foo\"}}";
        String path = Objects.requireNonNull(getClass().getResource("/docs/")).getPath();
        RestAssert response = post("/api/task/batchUpdate/scan/" + path.substring(1), body);
        response.should().haveType("application/json");
        taskManager.awaitTermination(1, SECONDS);

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args).
                includes(entry("digestProjectName", "foo"));
    }

    @Test
    public void test_digest_project_name_is_not_set_with_no_digest_project() throws IOException, InterruptedException {
        PropertiesProvider propertiesProvider = new PropertiesProvider(Map.of("noDigestProject", "true", "digestProjectName", "local-datashare"));
        configure(routes -> routes
                .add(new TaskResource(taskFactory, taskManager, propertiesProvider, batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(new LocalUserFilter(propertiesProvider, jooqRepository)));
        String body = "{\"options\":{\"filter\": true, \"defaultProject\": \"foo\"}}";
        String path = Objects.requireNonNull(getClass().getResource("/docs/")).getPath();
        RestAssert response = post("/api/task/batchUpdate/scan/" + path.substring(1), body);
        response.should().haveType("application/json");
        taskManager.awaitTermination(1, SECONDS);

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args.keySet()).
                excludes("digestProjectName");
    }

    @Test
    public void test_scan_queue_is_created_correctly_and_options_ignored() throws IOException, InterruptedException {
        String body = "{\"options\":{\"filter\": true, \"defaultProject\": \"foo\", \"queueName\": \"bar\"}}";
        String path = Objects.requireNonNull(getClass().getResource("/docs/")).getPath();
        RestAssert response = post("/api/task/batchUpdate/scan/" + path.substring(1), body);
        response.should().haveType("application/json");
        taskManager.awaitTermination(1, SECONDS);

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ScanTask").get().args).
                includes(entry("queueName", "extract:queue:foo:1725215461"));
    }

    @Test
    public void test_findNames_should_create_resume() throws IOException, InterruptedException {
        RestAssert response = post("/api/task/findNames/EMAIL", "{\"options\":{\"waitForNlpApp\": false}}");

        response.should().haveType("application/json");

        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();
        assertThat(taskNames.size()).isEqualTo(2);

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.EnqueueFromIndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ExtractNlpTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ExtractNlpTask").get().args).includes(entry("nlpPipeline", "EMAIL"),
                // gated on the enqueuing task, otherwise a "find names" click can report DONE
                // having processed nothing while doc refs are still being enqueued
                entry(UpstreamGate.UPSTREAM_TASK_ID, findTask(taskManager, "org.icij.datashare.tasks.EnqueueFromIndexTask").get().id));
    }

    @Test
    public void test_findNames_forbidden_in_server_mode() {
        configure(routes -> {
            PropertiesProvider propertiesProvider = new PropertiesProvider(Map.of("mode", Mode.SERVER.name()));
            TaskResource taskResource = new TaskResource(taskFactory, taskManager, propertiesProvider, batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry());
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", singleUser(local()));
            routes.filter(basicAuthFilter).add(taskResource);
        });

        RestAssert response = post("/api/task/findNames/EMAIL", "{}")
                .withPreemptiveAuthentication("local", "pass");
        response.should().respond(403);
    }

    @Test
    public void test_findNames_with_options_should_merge_with_property_provider() throws IOException {
        RestAssert response = post("/api/task/findNames/EMAIL", "{\"options\":{\"waitForNlpApp\": false, \"key\":\"val\",\"foo\":\"loo\"}}");
        response.should().haveType("application/json");

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.EnqueueFromIndexTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ExtractNlpTask")).isNotNull();
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ExtractNlpTask").get().args).
                includes(
                        entry("nlpPipeline", "EMAIL"),
                        entry("key", "val"),
                        entry("foo", "loo"));
    }

    @Test
    public void test_findNames_with_resume_false_should_not_launch_resume_task() throws IOException {
        RestAssert response = post("/api/task/findNames/EMAIL", "{\"options\":{\"resume\":\"false\", \"waitForNlpApp\": false}}");
        response.should().haveType("application/json");

        verify(taskFactory, never()).createEnqueueFromIndexTask(eq(null), any());
        // no producer to wait for: a standalone NLP run keeps exiting on its first empty poll
        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ExtractNlpTask").get().args.containsKey(UpstreamGate.UPSTREAM_TASK_ID)).isFalse();
    }

    @Test
    public void test_findNames_ignores_a_client_supplied_upstream_task_id() throws IOException {
        // honouring it would let a caller gate the NLP task on any task they keep alive, pinning a
        // worker for as long as they want: the launcher is the only thing allowed to set this key
        RestAssert response = post("/api/task/findNames/EMAIL", "{\"options\":{\"resume\":\"false\", \"waitForNlpApp\": false, \"upstreamTaskId\":\"forged\"}}");
        response.should().haveType("application/json");

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.ExtractNlpTask").get().args.containsKey(UpstreamGate.UPSTREAM_TASK_ID)).isFalse();
    }

    @Test
    public void test_index_queue_ignores_a_client_supplied_upstream_task_id() throws IOException {
        RestAssert response = post("/api/task/batchUpdate/index", "{\"options\":{\"upstreamTaskId\":\"forged\"}}");
        response.should().haveType("application/json");

        assertThat(findTask(taskManager, "org.icij.datashare.tasks.IndexTask").get().args.containsKey(UpstreamGate.UPSTREAM_TASK_ID)).isFalse();
    }

    @Test
    public void test_findNames_with_sync_models_false() {
        AbstractModels.syncModels(true);
        RestAssert response = post("/api/task/findNames/EMAIL", "{\"options\":{\"syncModels\":\"false\", \"waitForNlpApp\": false}}");
        response.should().haveType("application/json");

        assertThat(AbstractModels.isSync()).isFalse();
    }

    @Test
    public void test_batch_download() throws Exception {
        Response response = post("/api/task/batchDownload", "{\"options\":{ \"projectIds\":[\"test-datashare\"], \"query\": \"*\" }}").response();

        assertThat(response.contentType()).startsWith("application/json");
        TaskResource.TaskResponse taskResponse = JsonObjectMapper.readValue(response.content(), TaskResource.TaskResponse.class);
        assertThat(taskManager.getTask(taskResponse.taskId())).isNotNull();
    }

    @Test
    public void test_batch_download_multiple_projects() throws Exception {
        Response response = post("/api/task/batchDownload", "{\"options\":{ \"projectIds\":[\"project1\", \"project2\"], \"query\": \"*\" }}").response();

        assertThat(response.contentType()).startsWith("application/json");
        TaskResource.TaskResponse taskResponse = JsonObjectMapper.readValue(response.content(), TaskResource.TaskResponse.class);
        assertThat(taskManager.getTask(taskResponse.taskId())).isNotNull();
    }

    @Test
    public void test_batch_download_uri() throws Exception {
        Response response = post("/api/task/batchDownload", "{\"options\":{ \"projectIds\":[\"test-datashare\"], \"query\": \"*\", \"uri\": \"/an%20url-encoded%20uri\" }}").response();

        assertThat(response.contentType()).startsWith("application/json");
        TaskResource.TaskResponse taskResponse = JsonObjectMapper.readValue(response.content(), TaskResource.TaskResponse.class);
        assertThat(taskManager.getTask(taskResponse.taskId())).isNotNull();
    }

    @Test
    public void test_batch_download_json_query()  throws Exception {
        Response response = post("/api/task/batchDownload", "{\"options\":{ \"projectIds\":[\"test-datashare\"], \"query\": {\"match_all\":{}} }}").response();

        assertThat(response.contentType()).startsWith("application/json");
        TaskResource.TaskResponse taskResponse = JsonObjectMapper.readValue(response.content(), TaskResource.TaskResponse.class);
        assertThat(taskManager.getTask(taskResponse.taskId())).isNotNull();
    }

    @Test
    public void test_batch_download_ignores_client_download_dir_and_encryption() throws Exception {
        Path clientDir = tmp.getRoot().toPath().resolve("client-dir");
        Response response = post("/api/task/batchDownload", format("{\"options\":{ \"projectIds\":[\"test-datashare\"], \"query\": \"*\", \"batchDownloadDir\": \"%s\", \"batchDownloadEncrypt\": \"true\" }}", clientDir)).response();

        TaskResource.TaskResponse taskResponse = JsonObjectMapper.readValue(response.content(), TaskResource.TaskResponse.class);
        BatchDownload batchDownload = (BatchDownload) taskManager.getTask(taskResponse.taskId()).args.get("batchDownload");
        assertThat(batchDownload.filename.getParent().toString()).isEqualTo((String) getDefaultProperties().get(BATCH_DOWNLOAD_DIR_OPT));
        assertThat(batchDownload.encrypted).isFalse();
        assertThat(Files.exists(clientDir)).isFalse();
    }

    @Test
    public void test_clean_tasks() throws IOException, InterruptedException {
        post("/api/task/batchUpdate/index/file/" + getClass().getResource("/docs/doc.txt").getPath().substring(1), "{}").response();
        taskManager.awaitTermination(1, SECONDS);
        List<String> taskNames = taskManager.getTasks().map(t -> t.id).toList();

        ShouldChain responseBody = post("/api/task/clean", "{}").should().haveType("application/json");

        responseBody.should().contain(taskNames.get(0));
        responseBody.should().contain(taskNames.get(1));
        assertThat(taskManager.getTasks().findAny());
    }

    @Test
    public void test_clean_tasks_done_only() throws IOException {
        String runningTask = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());
        String stoppedTask = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());

        taskManager.stopTask(stoppedTask);

        post("/api/task/clean", "{}").should().haveType("application/json");
        assertThat(taskManager.getTasks().toList()).hasSize(1);
        assertThat(taskManager.getTasks().map(Task::getId).map(String::new).toList().contains(runningTask)).isTrue();
    }

    @Test
    public void test_clean_task_filter() throws IOException, InterruptedException {
        //Will create one Scan and one Index Task
        post("/api/task/batchUpdate/index/file/" + getClass().getResource("/docs/doc.txt").getPath().substring(1), "{}").response();
        awaitTasksExist(2, 2000, 100);

        ShouldChain responseBody = post("/api/task/clean?name=Scan", "{}").should().haveType("application/json");

        responseBody.should().contain("ScanTask");
        responseBody.should().not().contain("IndexTask");
        assertThat(taskManager.getTasks().toList()).hasSize(1);
    }


    @Test
    public void test_clean_task_with_admin_policy() throws Exception {
        authorizer = new Authorizer(adapter);
        String projectId = "test-datashare";
        Project project = project(projectId);
        DatashareUser notJohn = new DatashareUser("notJohn");

        String dummyTaskId = taskManager.startTask(TestTask.class, notJohn, new HashMap<>(Map.of(PropertiesProvider.DEFAULT_PROJECT_OPT, projectId)));
        taskManager.awaitTermination(1, SECONDS);

        // Setup user
        DatashareUser john = new DatashareUser("john");
        john.addProject(projectId);
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project);
        when(users.find(john.id)).thenReturn(john);
        TaskPolicyAnnotation taskPolicyAnnotation = new TaskPolicyAnnotation(authorizer, taskManager);

        configure(routes -> routes
                .registerAroundAnnotation(TaskPolicy.class, taskPolicyAnnotation)
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(new BasicAuthFilter("/", "icij", DatashareUser.users("john", "notJohn")))
        );

        // MEMBER cannot clean
        delete("/api/task/clean/" + dummyTaskId).withPreemptiveAuthentication("john", "").should().respond(403);
        authorizer.updateRoleForUserInProject(john, Role.PROJECT_ADMIN, Domain.DEFAULT, project);
        delete("/api/task/clean/" + dummyTaskId).withPreemptiveAuthentication("john", "").should().respond(200);
    }

    @Test
    public void test_clean_task_as_owner() throws Exception {
        authorizer = new Authorizer(adapter);
        String projectId = "test-datashare";
        Project project = project(projectId);
        DatashareUser owner = new DatashareUser("owner");
        owner.addProject(projectId);
        authorizer.addRoleForUserInProject(owner, Role.PROJECT_MEMBER, Domain.DEFAULT, project);
        when(users.find(owner.id)).thenReturn(owner);

        String dummyTaskId = taskManager.startTask(TestTask.class, owner, new HashMap<>(Map.of(PropertiesProvider.DEFAULT_PROJECT_OPT, projectId)));
        taskManager.awaitTermination(1, SECONDS);

        TaskPolicyAnnotation taskPolicyAnnotation = new TaskPolicyAnnotation(authorizer, taskManager);

        configure(routes -> routes
                .registerAroundAnnotation(TaskPolicy.class, taskPolicyAnnotation)
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(new BasicAuthFilter("/", "icij", DatashareUser.users("owner")))
        );

        // MEMBER cannot clean but as owner it's ok
        delete("/api/task/clean/" + dummyTaskId).withPreemptiveAuthentication("owner", "").should().respond(200);
    }

    @Test
    public void test_stop_task_with_admin_policy() throws Exception {
        authorizer = new Authorizer(adapter);
        String projectId = "test-datashare";
        Project project = project(projectId);
        DatashareUser notJohn = new DatashareUser("notJohn");

        String dummyTaskId = taskManager.startTask(TestSleepingTask.class, notJohn, new HashMap<>(Map.of(PropertiesProvider.DEFAULT_PROJECT_OPT, projectId)));

        DatashareUser john = new DatashareUser("john");
        john.addProject(projectId);
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project);
        when(users.find(john.id)).thenReturn(john);
        TaskPolicyAnnotation taskPolicyAnnotation = new TaskPolicyAnnotation(authorizer, taskManager);

        configure(routes -> routes
                .registerAroundAnnotation(TaskPolicy.class, taskPolicyAnnotation)
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(new BasicAuthFilter("/", "icij", DatashareUser.users("john", "notJohn")))
        );

        // MEMBER cannot stop a task created by someone else
        put("/api/task/stop/" + dummyTaskId).withPreemptiveAuthentication("john", "").should().respond(403);
        authorizer.updateRoleForUserInProject(john, Role.PROJECT_ADMIN, Domain.DEFAULT, project);
        put("/api/task/stop/" + dummyTaskId).withPreemptiveAuthentication("john", "").should().respond(200);
    }

    @Test
    public void test_stop_task_as_owner() throws Exception {
        authorizer = new Authorizer(adapter);
        String projectId = "test-datashare";
        Project project = project(projectId);
        DatashareUser owner = new DatashareUser("owner");
        owner.addProject(projectId);
        authorizer.addRoleForUserInProject(owner, Role.PROJECT_MEMBER, Domain.DEFAULT, project);
        when(users.find(owner.id)).thenReturn(owner);

        String dummyTaskId = taskManager.startTask(TestSleepingTask.class, owner, new HashMap<>(Map.of(PropertiesProvider.DEFAULT_PROJECT_OPT, projectId)));

        TaskPolicyAnnotation taskPolicyAnnotation = new TaskPolicyAnnotation(authorizer, taskManager);

        configure(routes -> routes
                .registerAroundAnnotation(TaskPolicy.class, taskPolicyAnnotation)
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(new BasicAuthFilter("/", "icij", DatashareUser.users("owner")))
        );

        // MEMBER cannot stop other's tasks but as owner it's ok
        put("/api/task/stop/" + dummyTaskId).withPreemptiveAuthentication("owner", "").should().respond(200);
    }

    @Test
    public void test_clean_done_tasks_with_admin_policy() throws Exception {
        authorizer = new Authorizer(adapter);
        String projectId = "test-datashare";
        Project project = project(projectId);

        taskManager.startTask(TestTask.class, User.local(), new HashMap<>(Map.of(PropertiesProvider.DEFAULT_PROJECT_OPT, projectId)));
        taskManager.awaitTermination(1, SECONDS);

        DatashareUser john = new DatashareUser("john");
        john.addProject(projectId);
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project);
        when(users.find(john.id)).thenReturn(john);
        TaskPolicyAnnotation taskPolicyAnnotation = new TaskPolicyAnnotation(authorizer, taskManager);

        configure(routes -> routes
                .registerAroundAnnotation(TaskPolicy.class, taskPolicyAnnotation)
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(new BasicAuthFilter("/", "icij", DatashareUser.users("john")))
        );

        // PROJECT_MEMBER on a specific project cannot clean all done tasks (requires domain-level DOMAIN_ADMIN)
        post("/api/task/clean", "{}").withPreemptiveAuthentication("john", "").should().respond(403);
        // DOMAIN_ADMIN on wildcard project grants domain-level access for singleTask=false endpoint
        authorizer.addRoleForUserInDomain(john, Role.DOMAIN_ADMIN, Domain.DEFAULT);
        post("/api/task/clean", "{}").withPreemptiveAuthentication("john", "").should().respond(200);
    }

    @Test
    public void test_clean_done_tasks_forbidden_without_wildcard_role() throws Exception {
        authorizer = new Authorizer(adapter);
        String projectId = "test-datashare";
        Project project = project(projectId);

        taskManager.startTask(TestTask.class, User.local(), new HashMap<>(Map.of(PropertiesProvider.DEFAULT_PROJECT_OPT, projectId)));
        taskManager.awaitTermination(1, SECONDS);

        DatashareUser john = new DatashareUser("john");
        john.addProject(projectId);
        // PROJECT_ADMIN on a specific project (not *) is insufficient for singleTask=false wildcard check
        authorizer.addRoleForUserInDomain(john, Role.PROJECT_ADMIN, Domain.DEFAULT);
        when(users.find(john.id)).thenReturn(john);
        TaskPolicyAnnotation taskPolicyAnnotation = new TaskPolicyAnnotation(authorizer, taskManager);

        configure(routes -> routes
                .registerAroundAnnotation(TaskPolicy.class, taskPolicyAnnotation)
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter(new BasicAuthFilter("/", "icij", DatashareUser.users("john")))
        );

        // Even DOMAIN_ADMIN on a specific project is denied — singleTask=false requires wildcard access
        post("/api/task/clean", "{}").withPreemptiveAuthentication("john", "").should().respond(403);
    }


    @Test
    public void test_cannot_clean_unknown_task() {
        delete("/api/task/clean/UNKNOWN_TASK_NAME").should().respond(404);
    }

    @Test
    public void test_clean_task_preflight() throws IOException, InterruptedException {
        String dummyTaskId = taskManager.startTask(TestTask.class, User.local(), new HashMap<>());
        taskManager.awaitTermination(1, SECONDS);
        options("/api/task/clean/" + dummyTaskId).should().respond(200);
    }

    @Test
    public void test_cannot_clean_running_task() throws Exception {
        String dummyTaskId = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());
        assertEventuallyHaveState(dummyTaskId, RUNNING, 10000, 100);
        delete("/api/task/clean/" + dummyTaskId).should().respond(403);
        assertThat(taskManager.getTasks().toList()).hasSize(1);
    }

    @Test
    public void test_stop_task() throws IOException, InterruptedException {
        String dummyTaskId = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());
        put("/api/task/stop/" + dummyTaskId).should().respond(200).contain("true");

        assertEventuallyHaveState(dummyTaskId, Task.State.CANCELLED, 10000, 100);
        get("/api/task/all").should().respond(200).contain("\"state\":\"CANCELLED\"");
    }

    @Test
    public void test_stop_unknown_task() {
        put("/api/task/stop/foobar").should().respond(404);
    }

    @Test
    public void test_stop_all() throws IOException, InterruptedException {
        String t1Id = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());
        String t2Id = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());
        put("/api/task/stop").should().respond(200).
                contain(t1Id + "\":true").
                contain(t2Id + "\":true");

        assertEventuallyHaveState(t1Id, Task.State.CANCELLED, 1000, 200);
        assertEventuallyHaveState(t2Id, Task.State.CANCELLED, 1000, 200);
    }

    @Test
    public void test_stop_all_filters() throws IOException, InterruptedException {
        String t1Id = taskManager.startTask(TestSleepingTask.class, User.local(), new HashMap<>());
        String t2Id = taskManager.startTask(TestAnotherSleepingTask.class, User.local(), new HashMap<>());
        put("/api/task/stop?name=Another").should().respond(200).contain(t2Id + "\":true");

        assertEventuallyHaveState(t1Id, RUNNING, 1000, 50);
        assertEventuallyHaveState(t2Id, Task.State.CANCELLED, 1000, 50);

        put("/api/task/stop?name=Sleeping").should().respond(200).contain(t1Id + "\":true");
        assertEventuallyHaveState(t1Id, Task.State.CANCELLED, 1000, 50);
    }

    @Test
    public void test_stop_all_filters_running_tasks() throws IOException, InterruptedException {
        taskManager.startTask(TestTask.class, User.local(), new HashMap<>());
        taskManager.awaitTermination(1, SECONDS);

        put("/api/task/stop").should().respond(200).contain("{}");
    }

    @Test
    public void test_clear_done_tasks() throws IOException, InterruptedException {
        taskManager.startTask(TestTask.class, User.local(), new HashMap<>());
        taskManager.awaitTermination(1, SECONDS);

        put("/api/task/stop").should().respond(200).contain("{}");

        assertThat(taskManager.clearDoneTasks()).hasSize(1);
        assertThat(taskManager.getTasks().toList()).hasSize(0);
    }

    @Test
    public void test_create_new_task_not_same_id_for_url_and_json() {
        put("/api/task/my_url_task_id", """
            {"@type":"Task","id":"my_json_task_id","name":"name",
            "arguments": {"user":{"@type":"org.icij.datashare.user.User", "id":"local","name":null,"email":null,"provider":"local","details":{"uid":"local","groups_by_applications":{"datashare":["local-datashare"]}}
            }}}""")
                .should().respond(400)
                .should().haveType("application/json")
                .should().contain("{\"message\":");
    }

    @Test
    public void test_create_new_task_with_empty_json() {
        put("/api/task/my_url_task_id", """
                {"@type":"Task"}""")
                .should().respond(400)
                .should().haveType("application/json")
                .should().contain("{\"message\":");
    }

    @Test
    public void test_create_new_task() {
        put("/api/task/my_json_task_id", String.format("""
            {"@type":"Task","id":"my_json_task_id","name":"%s",
            "arguments": {"user":{"@type":"org.icij.datashare.user.User", "id":"local","name":null,"email":null,"provider":"local","details":{"uid":"local","groups_by_applications":{"datashare":["local-datashare"]}}
            }}}""", TaskCreation.class.getName()))
                .should().respond(201);
    }

    @Test
    public void test_create_new_task_with_group() {
        put("/api/task/my_json_task_id?group=Python", String.format("""
            {"@type":"Task","id":"my_json_task_id","name":"%s",
            "arguments": {"user":{"@type":"org.icij.datashare.user.User", "id":"local","name":null,"email":null,"provider":"local","details":{"uid":"local","groups_by_applications":{"datashare":["local-datashare"]}}
            }}}""", TaskCreation.class.getName()))
                .should().respond(201);
    }

    @Test
    public void test_create_new_task_is_owned_by_the_current_user() throws Exception {
        put("/api/task/my_spoofed_task_id", String.format("""
            {"@type":"Task","id":"my_spoofed_task_id","name":"%s",
            "args": {"user":{"@type":"org.icij.datashare.user.User", "id":"victim","name":null,"email":null,"provider":"local","details":{"uid":"victim","groups_by_applications":{"datashare":["local-datashare"]}}
            }}}""", TaskCreation.class.getName()))
                .should().respond(201);

        assertThat(taskManager.getTask("my_spoofed_task_id").getUser().id).isEqualTo("local");
    }

    @Test
    public void test_create_new_task_with_plain_list_and_object_args() throws Exception {
        put("/api/task/plain_id", """
            {"id":"plain_id","name":"my.python.task",
            "args":{"defaultProject":"local-datashare","docs":["d1","d2"],"config":{"model":"m"}}}""")
                .should().respond(201);

        Task<?> task = taskManager.getTask("plain_id");
        assertThat(task.args.get("docs")).isInstanceOf(List.class);
        assertThat((List<?>) task.args.get("docs")).isEqualTo(List.of("d1", "d2"));
        assertThat(task.args.get("config")).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) task.args.get("config")).get("model")).isEqualTo("m");
    }

    @Test
    public void test_create_new_task_from_python_client_body() {
        put("/api/task/py_id", """
            {"@type":"Task","id":"py_id","name":"my.python.task",
            "args":{"defaultProject":"local-datashare","docs":["d1"]},"state":"CREATED"}""")
                .should().respond(201);
    }

    @Test
    public void test_create_new_task_without_args() {
        put("/api/task/no_args_id", """
            {"id":"no_args_id","name":"my.python.task"}""")
                .should().respond(201);
    }

    @Test
    public void test_create_new_task_with_batch_download_returns_400() throws Exception {
        BatchDownload batchDownload = new BatchDownload(List.of(project("local-datashare")), local(), "*");
        put("/api/task/my_batch_download_id", JsonObjectMapper.writeValueAsString(
                new Task<>("my_batch_download_id", BatchDownloadRunner.class.getName(), local(), Map.of("batchDownload", batchDownload))))
                .should().respond(400);
    }

    @Test
    public void test_create_new_task_with_batch_search_returns_400() throws Exception {
        BatchSearchRecord batchRecord = new BatchSearchRecord(List.of(project("local-datashare")), "name", "description", 1, new Date(), "/");
        put("/api/task/my_batch_search_id", JsonObjectMapper.writeValueAsString(
                new Task<>("my_batch_search_id", BatchSearchRunner.class.getName(), local(), Map.of("batchRecord", batchRecord))))
                .should().respond(400);
    }

    private void configureServerMode() {
        configureServerMode(TaskPolicyChecker.ALLOW_ALL);
    }

    private void configureServerMode(TaskPolicyChecker taskPolicyChecker) {
        configureServerMode(taskPolicyChecker, singleUser(local()));
    }

    private void configureServerMode(TaskPolicyChecker taskPolicyChecker, Users user) {
        configure(routes -> {
            PropertiesProvider propertiesProvider = new PropertiesProvider(Map.of("mode", Mode.SERVER.name(), "defaultProject", "default-p"));
            TaskResource taskResource = new TaskResource(taskFactory, taskManager, propertiesProvider, batchSearchRepository, taskFinder, taskPolicyChecker, new TaskSpecRegistry());
            routes.filter(new BasicAuthFilter("/", "icij", user)).add(taskResource);
        });
    }

    private static String specTaskJson(String id, Map<String, Object> args) throws Exception {
        return JsonObjectMapper.writeValueAsString(Map.of("id", id, "name", "test.spec", "args", args));
    }

    private void configureWithSpec(TaskPolicyChecker taskPolicyChecker) {
        configureWithSpec(taskPolicyChecker, taskManager);
    }

    private void configureWithSpec(TaskPolicyChecker taskPolicyChecker, TaskManager manager) {
        TaskSpecRegistry registry = new TaskSpecRegistry();
        registry.register(new TaskSpec() {
            @Override
            public String name() {
                return "test.spec";
            }

            @Override
            public Optional<String> group() {
                return Optional.of("Python");
            }

            @Override
            public List<String> projects(Map<String, Object> args) {
                return args.get("project") instanceof String project ? List.of(project) : List.of();
            }

            @Override
            public Map<String, Object> prepare(Map<String, Object> args, User user) throws InvalidTaskArgs {
                if (args.containsKey("user")) {
                    throw new InvalidTaskArgs("user in args");
                }
                if (!args.containsKey("lang")) {
                    throw new InvalidTaskArgs("missing lang");
                }
                Map<String, Object> prepared = new HashMap<>(args);
                prepared.put("prepared", true);
                if (args.containsKey("dropProject")) {
                    prepared.remove("project");
                }
                return prepared;
            }
        });
        configure(routes -> routes
                .add(new TaskResource(taskFactory, manager, getDefaultPropertiesProvider(), batchSearchRepository, new TaskFinder(manager, batchSearchRepository), taskPolicyChecker, registry))
                .filter(new LocalUserFilter(getDefaultPropertiesProvider(), jooqRepository)));
    }

    private static String taskJson(String id, String name, Map<String, Object> args) throws Exception {
        return JsonObjectMapper.writeValueAsString(new Task<>(id, name, local(), args));
    }

    private void configureWithUser(DatashareUser user) {
        configure(routes -> routes
                .add(new TaskResource(taskFactory, taskManager, getDefaultPropertiesProvider(), batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter((uri, context, next) -> {
                    context.setCurrentUser(user);
                    return next.get();
                }));
    }

    @Test
    public void test_scoped_user_cannot_create_task_on_project_outside_scope() throws Exception {
        DatashareUser cecile = new DatashareUser(User.localUser("cecile", "p1", "p2"));
        configureWithUser(new ScopedUser(cecile, List.of("p1")));

        put("/api/task/outside_id", taskJson("outside_id", "my.python.task", Map.of("defaultProject", "p2")))
                .should().respond(403).contain("{\"error\":\"insufficient role\"}");

        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_scoped_user_cannot_create_task_without_project() throws Exception {
        DatashareUser cecile = new DatashareUser(User.localUser("cecile", "p1", "p2"));
        configureWithUser(new ScopedUser(cecile, List.of("p1")));

        put("/api/task/no_project_id", taskJson("no_project_id", "my.python.task", Map.of("key", "val"))).should().respond(403);

        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_scoped_user_cannot_create_task_with_project_arg_outside_scope() throws Exception {
        DatashareUser cecile = new DatashareUser(User.localUser("cecile", "p1", "p2"));
        configureWithUser(new ScopedUser(cecile, List.of("p1")));
        Map<String, Object> args = Map.of("defaultProject", "p1", "project", "p2");

        put("/api/task/outside_id", taskJson("outside_id", "my.python.task", args)).should().respond(403);

        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_task_started_by_scoped_user_stores_unscoped_user() throws Exception {
        DatashareUser cecile = new DatashareUser(User.localUser("cecile", "p1", "p2"));
        configureWithUser(new ScopedUser(cecile, List.of("p1")));

        put("/api/task/inside_id", taskJson("inside_id", "my.python.task", Map.of("defaultProject", "p1"))).should().respond(201);

        Task<?> stored = taskManager.getTask("inside_id");
        assertThat(stored.getUser().getClass()).isEqualTo(DatashareUser.class);
    }

    @Test
    public void test_scoped_user_cannot_read_result_of_task_outside_scope() throws Exception {
        DatashareUser cecile = new DatashareUser(User.localUser("cecile", "p1", "p2"));
        String taskId = taskManager.startTask(TestSleepingTask.class, cecile, new HashMap<>(Map.of("defaultProject", "p2")));
        taskManager.stopTask(taskId);
        configureWithUser(new ScopedUser(cecile, List.of("p1")));

        get("/api/task/" + taskId + "/result").should().respond(403);
    }

    private static String batchSearchMultipartBody() {
        return "--AaB03x\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\nmy batch search\r\n"
                + "--AaB03x\r\nContent-Disposition: form-data; name=\"csvFile\"; filename=\"search.csv\"\r\n"
                + "Content-Type: text/csv\r\n\r\nquery one\r\n--AaB03x--\r\n";
    }

    @Test
    public void test_scoped_user_cannot_start_batch_search_on_project_outside_scope() throws Exception {
        configureWithUser(new ScopedUser(new DatashareUser(User.localUser("cecile", "p1", "p2")), List.of("p1")));

        postRaw("/api/task/batchSearch/p2", "multipart/form-data;boundary=AaB03x",
                batchSearchMultipartBody())
                .should().respond(403).contain("{\"error\":\"insufficient role\"}");

        verify(batchSearchRepository, never()).save(any());
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_scoped_user_can_start_batch_search_on_project_in_scope() throws Exception {
        configureWithUser(new ScopedUser(new DatashareUser(User.localUser("cecile", "p1", "p2")), List.of("p1")));
        when(batchSearchRepository.save(any())).thenReturn(true);

        postRaw("/api/task/batchSearch/p1", "multipart/form-data;boundary=AaB03x",
                batchSearchMultipartBody())
                .should().respond(200);
    }

    @Test
    public void test_scoped_user_cannot_copy_batch_search_outside_scope() throws Exception {
        BatchSearch outside = new BatchSearch(List.of(project("p2")), "name", "description", asSet("query 1"), null, local());
        when(batchSearchRepository.get(any(User.class), eq(outside.uuid))).thenReturn(outside);
        configureWithUser(new ScopedUser(new DatashareUser(User.localUser("cecile", "p1", "p2")), List.of("p1")));

        post("/api/task/batchSearch/copy/" + outside.uuid, "{\"name\": \"copy\"}").should().respond(404);

        verify(batchSearchRepository, never()).save(any());
    }

    @Test
    public void test_copied_batch_search_belongs_to_the_user_who_copied_it() throws Exception {
        BatchSearch source = new BatchSearch(List.of(project("p1")), "name", "description", asSet("query 1"), null, local(), true);
        when(batchSearchRepository.get(any(User.class), eq(source.uuid))).thenReturn(source);
        when(batchSearchRepository.save(any())).thenReturn(true);
        configureWithUser(new ScopedUser(new DatashareUser(User.localUser("cecile", "p1", "p2")), List.of("p1")));

        post("/api/task/batchSearch/copy/" + source.uuid, "{\"name\": \"copy\"}").should().respond(200);

        ArgumentCaptor<BatchSearch> saved = ArgumentCaptor.forClass(BatchSearch.class);
        verify(batchSearchRepository).save(saved.capture());
        assertThat(saved.getValue().user.id).isEqualTo("cecile");
    }

    @Test
    public void test_user_cannot_copy_private_batch_search_of_another_user() throws Exception {
        BatchSearch alices = new BatchSearch(List.of(project("p1")), "name", "description", asSet("query 1"), null, new DatashareUser(User.localUser("alice", "p1")));
        when(batchSearchRepository.get(any(User.class), eq(alices.uuid))).thenReturn(alices);
        configureWithUser(new DatashareUser(User.localUser("bob", "p1")));

        post("/api/task/batchSearch/copy/" + alices.uuid, "{\"name\": \"copy\"}").should().respond(404);

        verify(batchSearchRepository, never()).save(any());
    }

    @Test
    public void test_user_cannot_copy_published_batch_search_on_project_not_granted() throws Exception {
        BatchSearch published = new BatchSearch(List.of(project("p2")), "name", "description", asSet("query 1"), null, new DatashareUser(User.localUser("alice", "p2")), true);
        when(batchSearchRepository.get(any(User.class), eq(published.uuid))).thenReturn(published);
        configureWithUser(new DatashareUser(User.localUser("bob", "p1")));

        post("/api/task/batchSearch/copy/" + published.uuid, "{\"name\": \"copy\"}").should().respond(404);

        verify(batchSearchRepository, never()).save(any());
    }

    @Test
    public void test_user_copying_published_batch_search_owns_the_copy() throws Exception {
        BatchSearch published = new BatchSearch(List.of(project("p1")), "name", "description", asSet("query 1"), null, new DatashareUser(User.localUser("alice", "p1")), true);
        when(batchSearchRepository.get(any(User.class), eq(published.uuid))).thenReturn(published);
        when(batchSearchRepository.save(any())).thenReturn(true);
        configureWithUser(new DatashareUser(User.localUser("bob", "p1")));

        post("/api/task/batchSearch/copy/" + published.uuid, "{\"name\": \"copy\"}").should().respond(200);

        ArgumentCaptor<BatchSearch> saved = ArgumentCaptor.forClass(BatchSearch.class);
        verify(batchSearchRepository).save(saved.capture());
        assertThat(saved.getValue().user.id).isEqualTo("bob");
    }

    @Test
    public void test_scoped_user_cannot_start_batch_download_on_project_outside_scope() throws Exception {
        configureWithUser(new ScopedUser(new DatashareUser(User.localUser("cecile", "p1", "p2")), List.of("p1")));

        post("/api/task/batchDownload", "{\"options\":{ \"projectIds\":[\"p2\"], \"query\": \"*\" }}")
                .should().respond(403).contain("{\"error\":\"insufficient role\"}");

        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_task_names_lists_the_pipeline_tasks() {
        assertThat(DatashareTaskFactory.TASK_NAMES).contains(
                ScanTask.class.getName(), IndexTask.class.getName(), ScanIndexTask.class.getName(),
                ExtractNlpTask.class.getName(), EnqueueFromIndexTask.class.getName(), ArtifactTask.class.getName());
        assertThat(DatashareTaskFactory.TASK_NAMES.contains(null)).isFalse();
    }

    @Test
    public void test_create_scan_task_forbidden_in_server_mode() throws Exception {
        configureServerMode();
        put("/api/task/scan_id", taskJson("scan_id", ScanTask.class.getName(),
                Map.of("dataDir", "/", "defaultProject", "victimproject")))
                .withPreemptiveAuthentication("local", "pass").should().respond(403);
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_any_pipeline_task_forbidden_in_server_mode() throws Exception {
        configureServerMode();
        int i = 0;
        for (String name : DatashareTaskFactory.TASK_NAMES) {
            String id = "pipeline_task_" + i++;
            put("/api/task/" + id, taskJson(id, name, Map.of("defaultProject", "victimproject")))
                    .withPreemptiveAuthentication("local", "pass").should().respond(403);
        }
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_batch_task_still_returns_400_in_server_mode() throws Exception {
        configureServerMode();
        BatchDownload batchDownload = new BatchDownload(List.of(project("local-datashare")), local(), "*");
        put("/api/task/my_batch_download_id", taskJson("my_batch_download_id", BatchDownloadRunner.class.getName(),
                Map.of("batchDownload", batchDownload)))
                .withPreemptiveAuthentication("local", "pass").should().respond(400);
    }

    @Test
    public void test_create_task_without_project_in_server_mode_uses_default_project_for_member() throws Exception {
        authorizer = new Authorizer(adapter);
        DatashareUser john = new DatashareUser("john");
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project("default-p"));
        configureServerMode(new TaskPolicyAnnotation(authorizer, taskManager), DatashareUser.users("john"));

        put("/api/task/python_id?group=Python", taskJson("python_id", "my.python.task", Map.of("key", "val")))
                .withPreemptiveAuthentication("john", "").should().respond(201);

        assertThat(taskManager.getTask("python_id").args).includes(entry("key", "val"));
        assertThat(taskManager.getTask("python_id").args.keySet()).excludes("project", "defaultProject");
    }

    @Test
    public void test_create_task_without_project_in_server_mode_requires_role_on_default_project() throws Exception {
        authorizer = new Authorizer(adapter);
        DatashareUser john = new DatashareUser("john");
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project("p1"));
        configureServerMode(new TaskPolicyAnnotation(authorizer, taskManager), DatashareUser.users("john"));

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("key", "val")))
                .withPreemptiveAuthentication("john", "").should().respond(403).contain("{\"error\":\"insufficient role\"}");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_task_with_project_in_server_mode_for_member_returns_201() throws Exception {
        authorizer = new Authorizer(adapter);
        DatashareUser john = new DatashareUser("john");
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project("p1"));
        configureServerMode(new TaskPolicyAnnotation(authorizer, taskManager), DatashareUser.users("john"));

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("project", "p1")))
                .withPreemptiveAuthentication("john", "").should().respond(201);
    }

    @Test
    public void test_create_task_with_project_in_server_mode_without_role_returns_403() throws Exception {
        authorizer = new Authorizer(adapter);
        DatashareUser john = new DatashareUser("john");
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project("default-p"));
        configureServerMode(new TaskPolicyAnnotation(authorizer, taskManager), DatashareUser.users("john"));

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("project", "p1")))
                .withPreemptiveAuthentication("john", "").should().respond(403).contain("{\"error\":\"insufficient role\"}");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_task_with_list_project_in_server_mode_returns_400() throws Exception {
        authorizer = new Authorizer(adapter);
        DatashareUser john = new DatashareUser("john");
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project("default-p"));
        configureServerMode(new TaskPolicyAnnotation(authorizer, taskManager), DatashareUser.users("john"));

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("project", List.of("secret"))))
                .withPreemptiveAuthentication("john", "").should().respond(400).contain("task args project should be a project name");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_task_with_object_project_in_server_mode_returns_400() throws Exception {
        authorizer = new Authorizer(adapter);
        DatashareUser john = new DatashareUser("john");
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project("default-p"));
        configureServerMode(new TaskPolicyAnnotation(authorizer, taskManager), DatashareUser.users("john"));

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("project", Map.of("id", "secret"))))
                .withPreemptiveAuthentication("john", "").should().respond(400);
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_task_with_blank_default_project_returns_400() throws Exception {
        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("defaultProject", " ")))
                .should().respond(400).contain("task args defaultProject should be a project name");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_task_requires_role_on_project_and_default_project() throws Exception {
        authorizer = new Authorizer(adapter);
        DatashareUser john = new DatashareUser("john");
        authorizer.addRoleForUserInProject(john, Role.PROJECT_MEMBER, Domain.DEFAULT, project("p1"));
        configureServerMode(new TaskPolicyAnnotation(authorizer, taskManager), DatashareUser.users("john"));

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("project", "p1", "defaultProject", "p2")))
                .withPreemptiveAuthentication("john", "").should().respond(403);
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_task_without_project_in_server_mode_checks_member_role() throws Exception {
        List<Role> roles = new ArrayList<>();
        List<List<String>> projects = new ArrayList<>();
        TaskPolicyChecker checker = new TaskPolicyChecker() {
            @Override
            public boolean isAllowed(DatashareUser user, Task<Serializable> task, TaskPolicy policy) {
                return true;
            }

            @Override
            public boolean canCreate(DatashareUser user, Collection<String> projectIds, Role role) {
                roles.add(role);
                projects.add(List.copyOf(projectIds));
                return true;
            }
        };
        configureServerMode(checker);

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("key", "val")))
                .withPreemptiveAuthentication("local", "pass").should().respond(201);

        assertThat(roles).containsExactly(Role.PROJECT_MEMBER);
        assertThat(projects).containsExactly(List.of("default-p"));
    }

    @Test
    public void test_create_task_without_project_in_server_mode_for_api_key_scoped_to_other_project_returns_403() throws Exception {
        DatashareUser cecile = new DatashareUser(User.localUser("cecile", "p1", "default-p"));
        configure(routes -> routes
                .add(new TaskResource(taskFactory, taskManager,
                        new PropertiesProvider(Map.of("mode", Mode.SERVER.name(), "defaultProject", "default-p")),
                        batchSearchRepository, taskFinder, TaskPolicyChecker.ALLOW_ALL, new TaskSpecRegistry()))
                .filter((uri, context, next) -> {
                    context.setCurrentUser(new ScopedUser(cecile, List.of("p1")));
                    return next.get();
                }));

        put("/api/task/python_id", taskJson("python_id", "my.python.task", Map.of("key", "val")))
                .should().respond(403);
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_task_without_project_in_local_mode_returns_201() throws Exception {
        put("/api/task/python_id?group=Python", taskJson("python_id", "my.python.task", Map.of("key", "val")))
                .should().respond(201);
    }

    @Test
    public void test_create_spec_task_stores_prepared_args_and_group() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/test.spec-1", specTaskJson("test.spec-1", Map.of("project", "local-datashare", "lang", "en")))
                .should().respond(201);

        assertThat(taskManager.getTask("test.spec-1").args).includes(entry("prepared", true));
        assertThat(taskRepository.getTaskGroup("test.spec-1")).isEqualTo(new Group("Python"));
    }

    @Test
    public void test_create_spec_task_drops_the_user_sent_by_the_client() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/test.spec-1", specTaskJson("test.spec-1",
                Map.of("project", "local-datashare", "lang", "en", "user", Map.of("id", "mallory"))))
                .should().respond(201);

        assertThat(taskManager.getTask("test.spec-1").getUser()).isEqualTo(local());
    }

    @Test
    public void test_create_spec_task_with_invalid_args_returns_400() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/test.spec-1", specTaskJson("test.spec-1", Map.of("project", "local-datashare")))
                .should().respond(400).contain("missing lang");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_spec_task_with_wrong_id_prefix_returns_400() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/other-1", specTaskJson("other-1", Map.of("project", "local-datashare", "lang", "en")))
                .should().respond(400).contain("task id should start with test.spec-");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_spec_task_without_project_returns_400() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/test.spec-1", specTaskJson("test.spec-1", Map.of("lang", "en")))
                .should().respond(400);
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_spec_task_storing_another_project_returns_400() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/test.spec-1", specTaskJson("test.spec-1",
                Map.of("project", "local-datashare", "defaultProject", "secret", "lang", "en")))
                .should().respond(400).contain("task args should only name the projects [local-datashare], got [secret, local-datashare]");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_spec_task_storing_a_list_project_returns_400() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/test.spec-1", specTaskJson("test.spec-1",
                Map.of("project", "local-datashare", "defaultProject", List.of("secret"), "lang", "en")))
                .should().respond(400).contain("task args defaultProject should be a project name");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_spec_task_storing_no_project_returns_400() throws Exception {
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL);

        put("/api/task/test.spec-1", specTaskJson("test.spec-1",
                Map.of("project", "local-datashare", "lang", "en", "dropProject", true)))
                .should().respond(400).contain("task args should only name the projects [local-datashare], got []");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_spec_task_checks_role_before_args() throws Exception {
        configureWithSpec(mock(TaskPolicyChecker.class));

        put("/api/task/test.spec-1", specTaskJson("test.spec-1", Map.of("project", "local-datashare")))
                .should().respond(403);
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_spec_task_twice_returns_200_and_one_task() throws Exception {
        TaskRepositoryMemory strictRepository = new TaskRepositoryMemory() {
            @Override
            public <V extends java.io.Serializable> void insert(Task<V> task, Group group) throws IOException {
                if (containsKey(task.id)) {
                    throw new TaskAlreadyExists(task.id);
                }
                super.insert(task, group);
            }
        };
        TaskManagerMemory strictManager = new TaskManagerMemory(taskFactory, strictRepository,
                new PropertiesProvider(Map.of(TASK_MANAGER_POLLING_INTERVAL_OPT, "500")), new CountDownLatch(1));
        configureWithSpec(TaskPolicyChecker.ALLOW_ALL, strictManager);
        String body = specTaskJson("test.spec-1", Map.of("project", "local-datashare", "lang", "en"));

        put("/api/task/test.spec-1", body).should().respond(201);
        put("/api/task/test.spec-1", body).should().respond(200);

        assertThat(strictManager.getTasks().toList()).hasSize(1);
        strictManager.stopTasks(new TaskFilters());
        strictManager.awaitTermination(2, SECONDS);
    }

    @Test
    public void test_create_task_without_name_returns_400() throws Exception {
        Map<String, Object> body =
                new HashMap<>(JsonObjectMapper.deserialize(taskJson("no_name_id", "placeholder", Map.of("key", "val"))));
        body.remove("name");
        put("/api/task/no_name_id", JsonObjectMapper.serialize(body)).should().respond(400)
                .contain("body should contain a task name");
        assertThat(taskManager.getTasks().toList()).isEmpty();
    }

    @Test
    public void test_create_scan_task_allowed_in_local_mode() throws Exception {
        put("/api/task/scan_id", taskJson("scan_id", ScanTask.class.getName(), Map.of("dataDir", "/default/data/dir")))
                .should().respond(201);
    }

    @Test
    public void test_task_list_by_unsupported_filter_should_return_400() {
        get("/api/task/all?filter=foo").should().respond(400);
    }

    @NotNull
    private Map<String, Object> getDefaultProperties() {
        HashMap<String, Object> map = new HashMap<>() {{
            put("dataDir", "/default/data/dir");
            put("foo", "bar");
            put("batchDownloadDir", "app/tmp");
            put("defaultProject", "local-datashare");
            put("queueName", "extract:queue");
            put("reportName", "extract:report:local-datashare");
            put("digestProjectName", "local-datashare");
        }};
        // Override the queueName with
        map.put("queueName", new PropertiesProvider(PropertiesProvider.fromMap(map)).queueNameWithHash());
        return map;
    }

    @NotNull
    private PropertiesProvider getDefaultPropertiesProvider() {
        return new PropertiesProvider(getDefaultProperties());
    }

    private Optional<Task<?>> findTask(TaskManagerMemory taskManager, String expectedName) throws IOException {
        return taskManager.getTasks().filter(t -> expectedName.equals(t.name)).findFirst();
    }

    private void awaitTasksExist(int numberOfTasks, int timeoutMs, int pollIntervalMs) throws IOException, InterruptedException {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (taskManager.getTasks().count() == numberOfTasks) {
                return;
            }
            Thread.sleep(pollIntervalMs);
        }
        String msg = "Failed to get "+ numberOfTasks + " existing tasks in the task manager in less than " + timeoutMs + "ms";
        throw new AssertionError(msg);
    }

    private void assertEventuallyHaveState(String taskId, Task.State expectedState, int timeoutMs, int pollIntervalMs)
        throws IOException, InterruptedException {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (TaskResourceTest.taskManager.getTask(taskId).getState() == expectedState) {
                return;
            }
            Thread.sleep(pollIntervalMs);
        }
        String msg = "failed to get state " + expectedState + " for task " + taskId + " in less than " + timeoutMs + "ms";
        throw new AssertionError(msg);
    }
}
