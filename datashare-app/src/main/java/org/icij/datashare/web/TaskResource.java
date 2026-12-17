package org.icij.datashare.web;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.SchemaProperty;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import net.codestory.http.Context;
import net.codestory.http.Part;
import net.codestory.http.Query;
import net.codestory.http.annotations.*;
import net.codestory.http.constants.HttpStatus;
import net.codestory.http.errors.BadRequestException;
import net.codestory.http.errors.ForbiddenException;
import net.codestory.http.errors.HttpException;
import net.codestory.http.errors.NotFoundException;
import net.codestory.http.payload.Payload;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.asynctasks.*;
import org.icij.datashare.batch.*;
import org.icij.datashare.cli.Mode;
import org.icij.datashare.extract.OptionsWrapper;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.policies.Authorizer;
import org.icij.datashare.policies.Role;
import org.icij.datashare.policies.TaskPolicy;
import org.icij.datashare.policies.TaskPolicyChecker;
import org.icij.datashare.session.DatashareUser;
import org.icij.datashare.session.ScopedUser;
import org.icij.datashare.tasks.*;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.ProjectProxy;
import org.icij.datashare.user.User;
import org.icij.datashare.utils.ModeVerifier;
import org.icij.datashare.utils.PayloadFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import static java.lang.Boolean.*;
import static java.lang.Integer.parseInt;
import static java.nio.file.Paths.get;
import static java.util.Arrays.stream;
import static java.util.Optional.ofNullable;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static net.codestory.http.payload.Payload.*;
import static org.apache.commons.lang3.SystemUtils.IS_OS_WINDOWS;
import static org.icij.datashare.CollectionUtils.asSet;
import static org.icij.datashare.PropertiesProvider.*;
import static org.icij.datashare.cli.DatashareCliOptions.*;
import static org.icij.datashare.text.nlp.AbstractModels.syncModels;

@Singleton
@Prefix("/api/task")
public class TaskResource {
    public static final Set<String> PAGINATION_FIELDS = WebQueryPagination.fields();
    public static final Set<String> TASK_FILTER_FIELDS =
            Stream.concat(Arrays.stream(QueryParameterExtractor.Fields.values()).map(Enum::name), Stream.of("user"))
                  .collect(Collectors.toSet());
    private final DatashareTaskFactory taskFactory;
    private final TaskManager taskManager;
    private final TaskFinder taskFinder;
    private final PropertiesProvider propertiesProvider;
    private final BatchSearchRepository batchSearchRepository;
    private final TaskPolicyChecker taskPolicyChecker;
    private final TaskSpecRegistry taskSpecRegistry;
    private final ModeVerifier modeVerifier;
    private final int MAX_BATCH_SIZE = 60000;
    private static final Logger logger = LoggerFactory.getLogger(TaskResource.class);

    @Inject
    public TaskResource(final DatashareTaskFactory taskFactory, final TaskManager taskManager,
                        final PropertiesProvider propertiesProvider, final BatchSearchRepository batchSearchRepository,
                        final TaskFinder taskFinder, final TaskPolicyChecker taskPolicyChecker,
                        final TaskSpecRegistry taskSpecRegistry) {
        this.taskFactory = taskFactory;
        this.taskManager = taskManager;
        this.propertiesProvider = propertiesProvider;
        this.batchSearchRepository = batchSearchRepository;
        this.modeVerifier = new ModeVerifier(propertiesProvider);
        this.taskFinder = taskFinder;
        this.taskPolicyChecker = taskPolicyChecker;
        this.taskSpecRegistry = taskSpecRegistry;
    }

    @Operation(description = """
            Gets the tasks.
            
            Filters can be added with `name=value`. For example if `name=foo` is given in the request url query,
            the tasks containing the term "foo" are going to be returned. It can contain also dotted keys for nested properties matching.""",
            parameters = {@Parameter(name = "from", description = "the offset of the list, starting from 0",
                    in = ParameterIn.QUERY),
                    @Parameter(name = "size", description = "the number of element retrieved", in = ParameterIn.QUERY),
                    @Parameter(name = "sort",
                            description = "the name of the parameter to sort on (default: modificationDate)",
                            in = ParameterIn.QUERY),
                    @Parameter(name = "name", description = "example: org.icij.datashare.tasks.BatchSearchRunner",
                            in = ParameterIn.QUERY),
                    @Parameter(name = "sort", description = "the name of the parameter to use for sort",
                            in = ParameterIn.QUERY),
                    @Parameter(name = "order", description = "desc or asc (default)", in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "returns the list of tasks", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "if task type is not valid")
    @Get()
    public Payload getTasks(Context context) throws IOException {
        WebQueryPagination pagination = getPagination(context);
        User user = (User) context.currentUser();
        try {
            Stream<Task<?>> tasks = findVisibleTasks(user, context.query().keyValues()).sorted(
                    new Task.Comparator(pagination.sort, pagination.order));
            WebResponse<Task<?>> paginatedTasks = WebResponse.fromStream(tasks, pagination.from, pagination.size);
            // Then finally, use WebResponse to take display the pagination for us
            return new Payload(paginatedTasks);
        } catch (UnknownTaskType e) {
            return new JsonPayload(400, Map.of("text", "Unknown task type: " + e.getMessage()));
        }
    }

    @Operation(description = """
            Gets all the user tasks.
            
            Filters can be added with `name=value`. For example if `name=foo` is given in the request url query,
            the tasks containing the term "foo" are going to be returned. It can contain also dotted keys for nested properties matching.
            
            For example if `args.dataDir=bar` is provided, tasks with an argument "dataDir" containing "bar" are going to be selected.
            
            Pagination/order parameters can be added:
            
            * sort: task field for sorting
            * order: order (desc/asc)
            * from: offset of the slice
            * size: number of tasks in the slice""", parameters = {
            @Parameter(name = "name", description = "as an example: pattern contained in the task name",
                    in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "returns the list of tasks", useReturnTypeSchema = true)
    @Get("/all")
    @Deprecated
    public List<Task<?>> getAllTasks(Context context) throws IOException {
        User user = (User) context.currentUser();
        Stream<Task<?>> tasks = findVisibleTasks(user, context.query().keyValues());
        return getPagination(context).paginate(tasks, p -> new Task.Comparator(p.sort, p.order)).toList();
    }

    @Operation(description = "Gets one task with its id.")
    @ApiResponse(responseCode = "200", description = "returns the task from its id", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "returns 404 if the task doesn't exist")
    @Get("/:id")
    public Task<?> getTask(@Parameter(name = "id", description = "task id", in = ParameterIn.PATH) String id,
                           Context context) throws IOException {
        return notFoundIfUnknown(() -> taskFinder.findVisibleTaskFor((User) context.currentUser(), id));
    }

    @Operation(description = "Create a task with JSON body",
            requestBody = @RequestBody(description = "the task creation body", required = true,
                    content = @Content(schema = @Schema(implementation = TaskCreationRequest.class))),
            parameters = {@Parameter(name = "group", description = "group id", in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "201", description = "the task has been created",
            content = @Content(schema = @Schema(implementation = TaskResponse.class)))
    @ApiResponse(responseCode = "200", description = "the task was already existing")
    @ApiResponse(responseCode = "400",
            description = "bad request: the task id is missing or differs from the url id, the task name is missing, the args contain a batch download or batch search, the id of a task with a spec does not start with '<name>-', the args of a task with a spec contain no project, or the args are rejected by the task spec (its message is returned)",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "403",
            description = "the task is a Datashare pipeline task and the server is not in LOCAL or EMBEDDED mode, the API key is out of scope, or the user does not have the required role on every project of the task (the role of the task spec, or project member for a task without a spec, on the default project in server mode when the args contain no project)")
    @ApiResponse(responseCode = "404", description = "returns 404 if the task doesn't exist")
    @Put("/:id")
    public Payload createTask(
            @Parameter(name = "id", description = "task id", required = true, in = ParameterIn.PATH) String id,
            Context context, TaskCreationRequest request) throws IOException {
        Group taskGroup = Optional.ofNullable(context.get("group")).map(Group::new).orElse(null);
        if (request == null || id == null || !Objects.equals(request.id(), id)) {
            return new JsonPayload(400, new ErrorResponse(
                    "body should contain a task body, URL id should be present and equal to body id"));
        }
        if (request.name() == null) {
            return new JsonPayload(400, new ErrorResponse("body should contain a task name"));
        }
        HashMap<String, Object> args = request.args() == null ? new HashMap<>() : new HashMap<>(request.args());
        if (args.containsKey("batchDownload") || args.containsKey("batchRecord")) {
            return new JsonPayload(400, new ErrorResponse(
                    "batch downloads and batch searches must be created with their dedicated endpoints"));
        }
        if (DatashareTaskFactory.TASK_NAMES.contains(request.name())) {
            modeVerifier.checkAllowedMode(Mode.LOCAL, Mode.EMBEDDED);
        }
        Optional<TaskSpec> spec = taskSpecRegistry.find(request.name());
        if (spec.isPresent()) {
            return createSpecTask(spec.get(), request, args, taskGroup, context);
        }
        Optional<String> invalidProjectKey = invalidProjectKey(args);
        if (invalidProjectKey.isPresent()) {
            return new JsonPayload(400, new ErrorResponse(notAProjectName(invalidProjectKey.get())));
        }
        Task<Serializable> task = new Task<>(request.id(), request.name(), taskUser(context), args);
        List<String> projectIds = TaskFinder.projectIdsOf(task);
        if (Mode.SERVER.name().equals(propertiesProvider.get("mode").orElse(null)) && projectIds.isEmpty()) {
            projectIds = List.of(propertiesProvider.get(DEFAULT_PROJECT_OPT).orElse(DEFAULT_DEFAULT_PROJECT));
        }
        User creator = (User) context.currentUser();
        if (isOutOfScope(creator, projectIds) ||
            !taskPolicyChecker.canCreate((DatashareUser) creator, projectIds, Role.PROJECT_MEMBER)) {
            return PayloadFormatter.error(Authorizer.INSUFFICIENT_ROLE, HttpStatus.FORBIDDEN);
        }
        try {
            return new JsonPayload(201,
                                   new TaskResponse(notFoundIfUnknown(() -> taskManager.startTask(task, taskGroup))));
        } catch (TaskAlreadyExists e) {
            return new JsonPayload(200);
        }
    }

    private Payload createSpecTask(TaskSpec spec, TaskCreationRequest request, HashMap<String, Object> args,
                                   Group queryGroup, Context context) throws IOException {
        if (!request.id().startsWith(spec.name() + "-")) {
            return new JsonPayload(400, new ErrorResponse("task id should start with " + spec.name() + "-"));
        }
        HashMap<String, Object> specArgs = new HashMap<>(args);
        specArgs.remove("user");
        List<String> projectIds = spec.projects(specArgs);
        if (projectIds.isEmpty()) {
            return new JsonPayload(400, new ErrorResponse("task args should contain a project"));
        }
        User creator = (User) context.currentUser();
        if (isOutOfScope(creator, projectIds) ||
            !taskPolicyChecker.canCreate((DatashareUser) creator, projectIds, spec.requiredRole())) {
            return PayloadFormatter.error(Authorizer.INSUFFICIENT_ROLE, HttpStatus.FORBIDDEN);
        }
        Map<String, Object> prepared;
        try {
            prepared = spec.prepare(specArgs, creator);
        } catch (InvalidTaskArgs e) {
            return new JsonPayload(400, new ErrorResponse(e.getMessage()));
        }
        Group group = spec.group().map(Group::new).orElse(queryGroup);
        Task<Serializable> task = new Task<>(request.id(), request.name(), taskUser(context), new HashMap<>(prepared));
        Optional<String> invalidProjectKey = invalidProjectKey(task.args);
        if (invalidProjectKey.isPresent()) {
            return new JsonPayload(400, new ErrorResponse(notAProjectName(invalidProjectKey.get())));
        }
        List<String> storedProjectIds = TaskFinder.projectIdsOf(task);
        if (storedProjectIds.isEmpty() || !projectIds.containsAll(storedProjectIds)) {
            return new JsonPayload(400, new ErrorResponse(
                    "task args should only name the projects %s, got %s".formatted(projectIds, storedProjectIds)));
        }
        try {
            return new JsonPayload(201, new TaskResponse(notFoundIfUnknown(() -> taskManager.startTask(task, group))));
        } catch (TaskAlreadyExists e) {
            return new JsonPayload(200);
        }
    }

    private static Optional<String> invalidProjectKey(Map<String, ?> args) {
        return Stream.of(DEFAULT_PROJECT_OPT, "project").filter(key -> args.containsKey(key))
                     .filter(key -> !isProjectName(args.get(key))).findFirst();
    }

    private static String notAProjectName(String key) {
        return "task args %s should be a project name".formatted(key);
    }

    private static boolean isProjectName(Object value) {
        return value instanceof String name && !name.isBlank();
    }

    @Operation(description = "Gets task result with its id")
    @ApiResponse(responseCode = "200", description = "returns 200 and the result")
    @ApiResponse(responseCode = "204", description = "returns 204 if there is no result")
    @ApiResponse(responseCode = "403",
            description = "returns 403 if the task belongs to another user and is not a published batch search")
    @ApiResponse(responseCode = "404", description = "returns 404 if the task doesn't exist")
    @Get("/:id/result")
    public Payload getTaskResult(@Parameter(name = "id", description = "task id", in = ParameterIn.PATH) String id,
                                 Context context) throws IOException {
        Task<?> task = notFoundIfUnknown(() -> taskFinder.findVisibleTaskFor((User) context.currentUser(), id));
        Object result = ofNullable(task.getResult()).map(TaskResult::value).orElse(null);
        if (result instanceof DownloadableResult downloadableResult) {
            Path filePath = Path.of(downloadableResult.getUri().getPath());
            String fileName = filePath.getFileName().toString();
            String contentDisposition = "attachment;filename=\"" + fileName + "\"";
            InputStream fileInputStream = Files.newInputStream(filePath);
            return new Payload(fileInputStream).withHeader("Content-Disposition", contentDisposition)
                                               .withHeader("Content-Length",
                                                           String.valueOf(downloadableResult.getSize()));
        }
        return result == null ? new Payload(204) : new Payload(result);
    }

    @Operation(description = """
            Creates a new batch search. This is a multipart form with 9 fields:
            
            name, description, csvFile, published, fileTypes, paths, fuzziness, phrase_matches, query_template.
            
            Queries with less than two characters are filtered.
            
            To make a request manually, you can create a file like:
            ```
            --BOUNDARY
            Content-Disposition: form-data; name="name"
            
            my batch search
            --BOUNDARY
            Content-Disposition: form-data; name="description"
            
            search description
            --BOUNDARY
            Content-Disposition: form-data; name="csvFile"; filename="search.csv"
            Content-Type: text/csv
            
            Obama
            skype
            test
            query three
            --BOUNDARY--
            Content-Disposition: form-data; name="published"
            
            true
            --BOUNDARY--
            ```
            
            Then curl with
            
            ```
            curl -i -XPOST localhost:8080/api/task/batchSearch/prj1,prj2 -H 'Content-Type: multipart/form-data; boundary=BOUNDARY' --data-binary @/home/dev/multipart.txt
            ```
            
            you'll maybe have to replace \\n with \\r\\n with `sed -i 's/$/^M/g' ~/multipart.txt`""",
            requestBody = @RequestBody(description = "multipart form", required = true,
                    content = @Content(mediaType = "multipart/form-data", schemaProperties = {
                            @SchemaProperty(name = "name", schema = @Schema(implementation = String.class)),
                            @SchemaProperty(name = "description", schema = @Schema(implementation = String.class)),
                            @SchemaProperty(name = "uri", schema = @Schema(implementation = String.class)),
                            @SchemaProperty(name = "csvFile", schema = @Schema(implementation = String.class)),
                            @SchemaProperty(name = "published", schema = @Schema(implementation = Boolean.class)),
                            @SchemaProperty(name = "fileTypes", schema = @Schema(implementation = List.class)),
                            @SchemaProperty(name = "tags", schema = @Schema(implementation = List.class)),
                            @SchemaProperty(name = "paths", schema = @Schema(implementation = List.class)),
                            @SchemaProperty(name = "fuzziness", schema = @Schema(implementation = Integer.class)),
                            @SchemaProperty(name = "phrase_matches",
                                    schema = @Schema(implementation = Boolean.class))})), parameters = {
            @Parameter(description = "Coma-separated list of projects", in = ParameterIn.PATH,
                    examples = @ExampleObject(value = "prj1,prj2"))})
    @ApiResponse(responseCode = "413", description = "if the CSV file is more than 60K lines")
    @ApiResponse(responseCode = "400",
            description = "if name or CSV file is missing, or name/description are empty or exceed their maximum length")
    @Post("/batchSearch/:coma_separated_projects")
    public Payload search(String comaSeparatedProjects, Context context) throws IOException {
        List<String> requestedProjectIds = List.of(comaSeparatedProjects.split(","));
        User requester = (User) context.currentUser();
        if (isOutOfScope(requester, requestedProjectIds)) {
            return PayloadFormatter.error(Authorizer.INSUFFICIENT_ROLE, HttpStatus.FORBIDDEN);
        }
        List<Part> parts = context.parts();
        String name = fieldValue("name", parts);
        String csv = fieldValue("csvFile", parts);

        if (name == null || csv == null) {
            return badRequest();
        }

        String description = fieldValue("description", parts);
        String uri = fieldValue("uri", parts);
        boolean published = "true".equalsIgnoreCase(fieldValue("published", parts)) ? TRUE : FALSE;
        List<String> fileTypes = fieldValues("fileTypes", parts);
        String queryTemplate = fieldValue("query_template", parts);
        List<String> paths = fieldValues("paths", parts);
        Optional<Part> fuzzinessPart = parts.stream().filter(p -> "fuzziness".equals(p.name())).findAny();
        int fuzziness = fuzzinessPart.isPresent() ? parseInt(fuzzinessPart.get().content()) : 0;
        Optional<Part> phraseMatchesPart = parts.stream().filter(p -> "phrase_matches".equals(p.name())).findAny();
        boolean phraseMatches = phraseMatchesPart.isPresent() ? parseBoolean(phraseMatchesPart.get().content()) : FALSE;
        LinkedHashSet<String> queries = getQueries(csv).stream()
                                                       .map(query -> (phraseMatches && query.contains("\"")) ? query :
                                                                     sanitizeDoubleQuotesInQuery(query))
                                                       .collect(Collectors.toCollection(LinkedHashSet::new));
        if (queries.size() >= MAX_BATCH_SIZE)
            return new Payload(413);

        BatchSearch batchSearch = new BatchSearch(
                stream(comaSeparatedProjects.split(",")).map(Project::project).collect(Collectors.toList()), name,
                description, queries, uri, taskUser(context), published, fileTypes, queryTemplate, paths, fuzziness,
                phraseMatches);
        boolean isSaved;
        try {
            isSaved = batchSearchRepository.save(batchSearch);
        } catch (IllegalArgumentException e) {
            return badRequest();
        }
        if (isSaved) {
            taskManager.startTask(batchSearch.uuid, BatchSearchRunner.class, taskUser(context),
                                  Map.of("batchRecord", new BatchSearchRecord(batchSearch)));
        }
        return isSaved ? new Payload("application/json", batchSearch.uuid, 200) : badRequest();
    }

    @Operation(description = "Preflight request", method = "OPTION")
    @ApiResponse(description = "returns POST")
    @Options("/batchSearch/copy/:sourcebatchid")
    public Payload optionsCopy(String sourceBatchId, Context context) {
        return ok().withAllowMethods("OPTIONS", "POST");
    }

    @Operation(
            description = "Creates a new batch search based on a previous one given its id, and enqueue it for running",
            parameters = {@Parameter(name = "sourcebatchid", in = ParameterIn.PATH, description = "source batch id")},
            requestBody = @RequestBody(description = "batch parameters", required = true,
                    content = @Content(mediaType = "application/json", examples = {
                            @ExampleObject(value = "{\"name\": \"my new batch\", \"description\":\"desc\"}")})))
    @ApiResponse(responseCode = "404", description = "if the source batch search is not found in database")
    @ApiResponse(responseCode = "200", description = "returns the id of the created batch search",
            useReturnTypeSchema = true)
    @Post("/batchSearch/copy/:sourcebatchid")
    public String copySearch(String sourceBatchId, Context context) throws IOException {
        User user = (User) context.currentUser();
        BatchSearch sourceBatchSearch = batchSearchRepository.get(user, sourceBatchId);
        if (sourceBatchSearch == null) {
            throw new NotFoundException();
        }
        User owner = taskUser(context);
        boolean ownsSource = owner.id.equals(sourceBatchSearch.user.id);
        boolean readable = ownsSource || sourceBatchSearch.published;
        List<String> sourceProjectIds = sourceBatchSearch.projects.stream().map(ProjectProxy::getId).toList();
        boolean granted = sourceProjectIds.stream().allMatch(user::isGranted);
        if (!readable || !granted || !user.scope().allowsAll(sourceProjectIds)) {
            throw new NotFoundException();
        }
        HashMap<String, String> overriddenParameters = context.extract(HashMap.class);
        BatchSearch copy = new BatchSearch(sourceBatchSearch, overriddenParameters, owner);
        boolean isSaved;
        try {
            isSaved = batchSearchRepository.save(copy);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException();
        }
        if (isSaved)
            taskManager.startTask(copy.uuid, BatchSearchRunner.class, owner,
                                  Map.of("batchRecord", new BatchSearchRecord(copy)));
        return copy.uuid;
    }

    @Operation(description = "Preflight request for batch download.")
    @ApiResponse(responseCode = "200", description = "returns 200 with OPTIONS and POST")
    @Options("/batchDownload")
    public Payload batchDownloadPreflight(final Context context) {
        return ok().withAllowMethods("OPTIONS", "POST").withAllowHeaders("Content-Type");
    }

    @Operation(description = """
            Download files from a search query.
            
             Expected parameters are:
            
            - project: string
            - query: string or elasticsearch JSON query
            
            If the query is a string it is taken as an ES query string, else it is a raw JSON query (without the query part),
            see org.elasticsearch.index.query.WrapperQueryBuilder that is used to wrap the query.
            """, requestBody = @RequestBody(description = "the json used to wrap the query", required = true,
            content = @Content(schema = @Schema(implementation = OptionsWrapper.class))))
    @ApiResponse(responseCode = "200", description = "returns 200 and the json task id",
            content = @Content(schema = @Schema(implementation = TaskResponse.class)))
    @ApiResponse(responseCode = "403", description = "returns 403 if a project is outside the API key scope")
    @Post("/batchDownload")
    public Payload batchDownload(final OptionsWrapper<Object> optionsWrapper, Context context) throws IOException {
        Map<String, Object> options = optionsWrapper.getOptions();
        Properties properties = propertiesProvider.getProperties();
        Path downloadDir = get(properties.getProperty(BATCH_DOWNLOAD_DIR_OPT, DEFAULT_BATCH_DOWNLOAD_DIR));
        if (!downloadDir.toFile().exists())
            downloadDir.toFile().mkdirs();
        String query = options.get("query") instanceof Map ? JsonObjectMapper.writeValueAsString(options.get("query")) :
                       (String) options.get("query");
        String uri = (String) options.get("uri");
        boolean batchDownloadEncrypt =
                parseBoolean(properties.getOrDefault(BATCH_DOWNLOAD_ENCRYPT_OPT, "false").toString());
        List<String> projectIds = (List<String>) options.get("projectIds");

        User downloader = (User) context.currentUser();
        if (isOutOfScope(downloader, projectIds)) {
            return PayloadFormatter.error(Authorizer.INSUFFICIENT_ROLE, HttpStatus.FORBIDDEN);
        }

        List<Project> projects = projectIds.stream().map(Project::project).collect(toList());
        User owner = taskUser(context);
        BatchDownload batchDownload = new BatchDownload(projects, owner, query, uri, downloadDir, batchDownloadEncrypt);

        String taskId = taskManager.startTask(BatchDownloadRunner.class, owner, Map.of("batchDownload", batchDownload));
        return new JsonPayload(200, new TaskResponse(taskId));
    }

    @Operation(description = "Indexes files from the queue.",
            requestBody = @RequestBody(description = "wrapper for options json", required = true,
                    content = @Content(schema = @Schema(implementation = OptionsWrapper.class))))
    @ApiResponse(responseCode = "200", description = "returns 200 and the json task id",
            content = @Content(schema = @Schema(implementation = TaskResponse.class)))
    @ApiResponse(responseCode = "500", description = "returns an error when stat task fails",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @Post("/batchUpdate/index")
    public Payload indexQueue(final OptionsWrapper<String> optionsWrapper, Context context) throws Exception {
        modeVerifier.checkAllowedMode(Mode.LOCAL, Mode.EMBEDDED);
        String path = optionsWrapper.getOptions().getOrDefault("path", null);
        if (path != null) {
            return indexPath(path, optionsWrapper, context);
        }
        Properties properties = applyProjectProperties(optionsWrapper);
        String taskId = taskManager.startTask(IndexTask.class, taskUser(context), propertiesToMap(properties));
        if (taskId != null) {
            return new JsonPayload(Map.of("taskId", taskId));
        }
        return new JsonPayload(500, Map.of("message", "unknown error"));
    }

    @Operation(description = "Indexes files in a directory (with docker, it is the mounted directory that is scanned).",
            requestBody = @RequestBody(description = "wrapper for options json", required = true,
                    content = @Content(schema = @Schema(implementation = OptionsWrapper.class))))
    @ApiResponse(responseCode = "200", description = "returns 200 and the list of tasks created",
            useReturnTypeSchema = true)
    @Post("/batchUpdate/index/file")
    public Payload indexDefault(final OptionsWrapper<String> optionsWrapper, Context context) throws Exception {
        return indexPath(propertiesProvider.get(DATA_DIR_OPT).orElse(DEFAULT_DATA_DIR), optionsWrapper, context);
    }

    @Operation(description = """
            [DEPRECATED] Use `/batchUpdate/index` with a `path` option instead.
            
            Indexes all files of a directory with the given path.
            """, requestBody = @RequestBody(description = "wrapper for options json", required = true,
            content = @Content(schema = @Schema(implementation = OptionsWrapper.class))))
    @ApiResponse(responseCode = "200", description = "returns 200 and the list of tasks created",
            content = @Content(schema = @Schema(implementation = TasksResponse.class)))
    @Post("/batchUpdate/index/:path:")
    public Payload indexPath(
            @Parameter(name = "path", description = "path of the directory", in = ParameterIn.PATH) final String path,
            final OptionsWrapper<String> optionsWrapper, Context context) throws Exception {
        modeVerifier.checkAllowedMode(Mode.LOCAL, Mode.EMBEDDED);
        TaskResponse scanResponse = scanFile(path, optionsWrapper, context);
        List<String> taskIds = new LinkedList<>();
        taskIds.add(scanResponse.taskId);
        Properties properties = applyProjectProperties(optionsWrapper);
        User user = taskUser(context);
        Task<Long> scanIndex;
        // Use a report map only if the request's body contains a "filter" attribute
        if (properties.get("filter") != null && Boolean.parseBoolean(properties.getProperty("filter"))) {
            // TODO remove taskFactory.createScanIndexTask would allow to get rid of taskfactory dependency in taskresource
            // problem for now is that if we call taskManager.startTask(ScanIndexTask.class.getName(), user, propertiesToMap(properties))
            // the task will be run as a background task that will have race conditions with indexTask report loading
            scanIndex = new Task<>(ScanIndexTask.class.getName(), user, propertiesToMap(properties));
            try {
                taskFactory.createScanIndexTask(scanIndex, (p) -> null).call();
                taskIds.add(scanIndex.id);
            } catch (UncheckedIOException e) {
                // the scan started above keeps filling the index queue: failing here would leave it
                // with no consumer, so index anyway and re-extract the paths the scan did not mark
                logger.warn("index scan failed, indexing with a partial report map", e);
            }
        } else {
            properties.remove(REPORT_NAME_OPT); // avoid use of reportMap to override ES docs
        }
        Map<String, Object> indexArgs = propertiesToMap(properties);
        // the scan is still walking the data dir: this is what keeps the index task draining
        indexArgs.put(UpstreamGate.UPSTREAM_TASK_ID, scanResponse.taskId);
        ofNullable(taskManager.startTask(IndexTask.class, user, indexArgs)).ifPresent(taskIds::add);
        return new JsonPayload(new TasksResponse(taskIds));
    }

    @Operation(description = "Scans recursively a directory with the given path.",
            requestBody = @RequestBody(description = "wrapper for options json", required = true,
                    content = @Content(schema = @Schema(implementation = OptionsWrapper.class))))
    @ApiResponse(responseCode = "200", description = "returns 200 and the created task",
            content = @Content(schema = @Schema(implementation = TaskResponse.class)))
    @ApiResponse(responseCode = "500", description = "returns 500 if startTask fails",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @Post("/batchUpdate/scan/:filePath:")
    public TaskResponse scanFile(@Parameter(name = "filePath", description = "path of the directory",
                                         in = ParameterIn.PATH) final String filePath, final OptionsWrapper<String> optionsWrapper,
                                 Context context) throws IOException {
        modeVerifier.checkAllowedMode(Mode.LOCAL, Mode.EMBEDDED);
        Path path = IS_OS_WINDOWS ? get(filePath) : get(File.separator, filePath);
        Properties properties = applyProjectProperties(optionsWrapper);
        properties.setProperty(DATA_DIR_OPT, path.toString());
        User owner = taskUser(context);
        Map<String, Object> scanArgs = propertiesToMap(properties);
        String scanTaskId = taskManager.startTask(ScanTask.class, owner, scanArgs);
        return ofNullable(scanTaskId).map(TaskResponse::new).orElseThrow(() -> new HttpException(500));
    }

    @Operation(description = "Cleans all DONE tasks.", parameters = {
            @Parameter(name = "name", description = "as an example: pattern contained in the task name",
                    in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "returns 200 and the list of removed tasks",
            useReturnTypeSchema = true)
    @TaskPolicy(role = Role.DOMAIN_ADMIN, singleTask = false)
    @Post("/clean")
    public List<Task<?>> cleanDoneTasks(final Context context) throws IOException {
        return taskManager.clearDoneTasks(taskFiltersFromContext(context));
    }

    @Operation(description = "Preflight request for task cleaning.")
    @ApiResponse(responseCode = "200", description = "returns OPTIONS and DELETE")
    @Options("/clean/:taskName:")
    public Payload cleanTaskPreflight(final String taskName) {
        return ok().withAllowMethods("OPTIONS", "DELETE");
    }

    @Operation(description = "Cancels the task with the given name.")
    @ApiResponse(responseCode = "200", description = "returns 200 with the cancellation status (true/false)",
            useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "returns 404 if the task doesn't exist")
    @Put("/stop/:taskId:")
    @TaskPolicy(role = Role.PROJECT_ADMIN, ownerRole = Role.PROJECT_MEMBER, idParam = "taskId:")
    public boolean stopTask(@Parameter(name = "taskName", description = "name of the task to cancel",
            in = ParameterIn.PATH) final String taskId) throws IOException {
        return notFoundIfUnknown(() -> taskManager.stopTask(notFoundIfUnknown(() -> taskManager.getTask(taskId)).id));
    }

    @Operation(description = "Preflight request to stop tasks.")
    @ApiResponse(responseCode = "200", description = "returns 200 with OPTIONS and PUT")
    @Options("/stop/:taskName:")
    public Payload stopTaskPreflight(final String taskName) {
        return ok().withAllowMethods("OPTIONS", "PUT");
    }

    @Operation(description = """
            [DEPRECATED] Will be removed in version 20.0.0. Use `/api/task/stop` instead.
            Cancels the running tasks. It returns a map with task name/stop statuses.
            
            If the status is false, it means that some threads have not been stopped.""", parameters = {
            @Parameter(name = "name", description = "as an example: pattern contained in the task name",
                    in = ParameterIn.QUERY)}, deprecated = true)
    @ApiResponse(responseCode = "200", description = "returns 200 and the tasks stop result map",
            useReturnTypeSchema = true)
    @TaskPolicy(role = Role.PROJECT_ADMIN)
    @Put("/stopAll")
    public Map<String, Boolean> stopAllTasks(final Context context) throws IOException {
        modeVerifier.checkAllowedMode(Mode.LOCAL, Mode.EMBEDDED);
        return taskManager.stopTasks(taskFiltersFromContext(context));
    }

    @Operation(description = """
            [DEPRECATED] Will be removed in version 20.0.0. Use `/api/task/stop`instead. 
            Preflight request to stop all tasks.""", deprecated = true)
    @ApiResponse(responseCode = "200", description = "returns 200 with OPTIONS and PUT")
    @Options("/stopAll")
    public Payload stopAllTasksPreflight() {
        return ok().withAllowMethods("OPTIONS", "PUT");
    }

    @Operation(description = """
            Cancels the running tasks. It returns a map with task name/stop statuses.
            
            If the status is false, it means that some threads have not been stopped.""", parameters = {
            @Parameter(name = "name", description = "as an example: pattern contained in the task name",
                    in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "returns 200 and the tasks stop result map",
            useReturnTypeSchema = true)
    @TaskPolicy(role = Role.PROJECT_ADMIN)
    @Put("/stop")
    public Map<String, Boolean> stopTasks(final Context context) throws IOException {
        modeVerifier.checkAllowedMode(Mode.LOCAL, Mode.EMBEDDED);
        TaskFilters filters = taskFiltersFromContext(context);
        return taskManager.stopTasks(filters);
    }

    @Operation(description = """
            [DEPRECATED] Will be removed in version 20.0.0. Use `/api/task/stop`instead.
            Preflight request to stop all tasks.""", deprecated = true)
    @ApiResponse(responseCode = "200", description = "returns 200 with OPTIONS and PUT")
    @Options("/stop")
    public Payload stopTasksPreflight() {
        return ok().withAllowMethods("OPTIONS", "PUT");
    }

    @Operation(description = """
            Find names using the given pipeline:
            
            - OPENNLP
            - CORENLP
            - SPACY
            
            This endpoint is going to find all Documents that are not tagged with the given pipeline and extract named entities for all these documents.
            """, requestBody = @RequestBody(description = "wrapper for options json", required = true,
            content = @Content(schema = @Schema(implementation = OptionsWrapper.class))))
    @ApiResponse(responseCode = "200", description = "returns 200 and the created task ids",
            content = @Content(schema = @Schema(implementation = TasksResponse.class)))
    @Post("/findNames/:pipeline")
    public Payload extractNlp(@Parameter(name = "pipeline", description = "name of the NLP pipeline to use",
                                      in = ParameterIn.PATH) final String pipelineName, final OptionsWrapper<String> optionsWrapper,
                              Context context) throws IOException {
        modeVerifier.checkAllowedMode(Mode.LOCAL, Mode.EMBEDDED);
        Properties properties = applyProjectProperties(optionsWrapper);
        properties.put(NLP_PIPELINE_OPT, pipelineName);
        syncModels(parseBoolean(properties.getProperty(SYNC_MODELS_OPTION, "true")));
        List<String> tasks = new LinkedList<>();
        Map<String, Object> nlpArgs = propertiesToMap(properties);
        if (parseBoolean(properties.getProperty(RESUME_OPT, "true"))) {
            Map<String, Object> enqueueArgs = propertiesToMap(properties);
            String enqueueTaskId = taskManager.startTask(EnqueueFromIndexTask.class, taskUser(context), enqueueArgs);
            tasks.add(enqueueTaskId);
            // without it the NLP task would exit on its first empty poll, while the enqueuing task
            // is still scrolling the index, and report DONE having processed nothing
            nlpArgs.put(UpstreamGate.UPSTREAM_TASK_ID, enqueueTaskId);
        }
        String nlpTaskId = taskManager.startTask(ExtractNlpTask.class, taskUser(context), nlpArgs);
        tasks.add(nlpTaskId);
        return new JsonPayload(new TasksResponse(tasks));
    }

    public Properties applyProjectProperties(OptionsWrapper optionsWrapper) {
        Properties properties = propertiesProvider.createOverriddenWith(optionsWrapper.getOptions());
        return TaskResource.applyProjectTo(properties);
    }

    public static Properties applyProjectTo(Properties properties) {
        Properties clone = (Properties) properties.clone();
        // Set by the launcher below, never by a client: a forged id makes the started consumer poll
        // for as long as the referenced task lives, pinning a worker for as long as the caller wants.
        clone.remove(UpstreamGate.UPSTREAM_TASK_ID);
        clone.setProperty(QUEUE_NAME_OPT, "extract:queue"); // Override any given queue name value
        clone.setProperty(REPORT_NAME_OPT, getReportMapNameFor(properties));
        if (parseBoolean(clone.getProperty(NO_DIGEST_PROJECT_OPT))) {
            clone.remove(DIGEST_PROJECT_NAME_OPT);
        } else {
            clone.setProperty(DIGEST_PROJECT_NAME_OPT, clone.getProperty(DEFAULT_PROJECT_OPT, "local-datashare"));
        }
        return new PropertiesProvider(clone).overrideQueueNameWithHash().getProperties();
    }

    public static String getReportMapNameFor(Properties properties) {
        String projectName = properties.getOrDefault(DEFAULT_PROJECT_OPT, "local-datashare").toString();
        return "extract:report:" + projectName;
    }

    // no current user when the route is mounted without an authentication filter
    private static boolean isOutOfScope(User user, Collection<String> projectIds) {
        return user != null && !user.scope().allowsAll(projectIds);
    }

    private static User taskUser(Context context) {
        User user = (User) context.currentUser();
        return ScopedUser.unscoped(user);
    }

    private static <V extends Serializable> Task<V> forbiddenIfNotSameUser(Context context, Task<V> task) {
        if (!Objects.equals(task.getUser(), context.currentUser()))
            throw new ForbiddenException();
        return task;
    }

    // JSON responses
    public record ErrorResponse(String message) {}

    public record TaskResponse(String taskId) {}

    public record TasksResponse(List<String> taskIds) {}

    private String fieldValue(String field, List<Part> parts) {
        List<String> values = fieldValues(field, parts);
        return values.isEmpty() ? null : values.get(0);
    }

    private List<String> fieldValues(String field, List<Part> parts) {
        return parts.stream().filter(p -> field.equals(p.name())).map(part -> {
            try {
                return part.content();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }).collect(Collectors.toList());
    }

    private String sanitizeDoubleQuotesInQuery(String query) {
        if (query.contains("\"\"\"")) {
            return query.substring(1, query.length() - 1).replaceAll("\"\"", "\"");
        }
        return query;
    }

    private LinkedHashSet<String> getQueries(String csv) {
        return asSet(stream(csv.split("\r?\n")).filter(q -> q.length() >= 2).toArray(String[]::new));
    }

    public interface UnknownTaskThrowingSupplier<T> {
        T get() throws IOException, UnknownTask;
    }

    private static <T> T notFoundIfUnknown(UnknownTaskThrowingSupplier<T> supplier) throws IOException {
        try {
            return supplier.get();
        } catch (UnknownTask ex) {
            throw new NotFoundException();
        }
    }

    private static WebQueryPagination getPagination(Context context) {
        Map<String, Object> paginationMap = context.query().keys().stream().filter(PAGINATION_FIELDS::contains)
                                                   .collect(toMap(Function.identity(), context::get));
        return WebQueryPagination.fromMap(paginationMap);
    }

    @Operation(description = "Cleans a specific task.")
    @ApiResponse(responseCode = "200", description = "returns 200 if the task is removed")
    @ApiResponse(responseCode = "403", description = "returns 403 if the task is still in RUNNING state")
    @ApiResponse(responseCode = "403", description = "returns 403 if the task is still in RUNNING state")
    @ApiResponse(responseCode = "404", description = "returns 404 if the task doesn't exist")
    @TaskPolicy(role = Role.PROJECT_ADMIN, ownerRole = Role.PROJECT_MEMBER)
    @Delete("/clean/:taskName:")
    public Payload cleanTask(@Parameter(name = "taskName", description = "name of the task to delete",
            in = ParameterIn.PATH) final String taskId, Context context) throws Exception {
        Task<?> task = notFoundIfUnknown(() -> taskManager.getTask(taskId));
        if (task.getState() == Task.State.RUNNING) {
            return forbidden();
        } else {
            taskManager.clearTask(task.id);
            return ok();
        }
    }

    TaskFilters taskFiltersFromContext(Context context) throws BadRequestException {
        return taskFiltersFromContext(context.query(), (User) context.currentUser(), null);
    }

    Stream<Task<?>> findVisibleTasks(User user, Map<String, String> filters) throws IOException {
        return taskFinder.findVisibleTasksFor(user, taskFilters(filters, user, Pattern.CASE_INSENSITIVE));
    }

    TaskFilters taskFiltersFromContext(Query query, User user, Integer regexFlags) throws BadRequestException {
        return taskFilters(query.keyValues(), user, regexFlags);
    }

    // TODO: this is for backwards compatibility, we should updated APIs to use TaskFilters instead
    private TaskFilters taskFilters(Map<String, String> filters, User user, Integer regexFlags) throws
            BadRequestException {
        validatedFilterKeys(filters.keySet());
        QueryParameterExtractor querySelector = new QueryParameterExtractor(filters);
        return new TaskFilters().with(user).with(querySelector.name()).withTypes(querySelector.types())
                                .withStates(querySelector.states()).with(querySelector.args()).with(regexFlags);
    }

    void validatedFilterKeys(Set<String> keys) throws BadRequestException {
        Set<String> extraKeys =
                keys.stream().filter(not(PAGINATION_FIELDS::contains)).filter(not(TASK_FILTER_FIELDS::contains))
                    // We allow nested args search
                    .filter(not(k -> k.startsWith("args."))).collect(Collectors.toSet());
        if (!extraKeys.isEmpty()) {
            String msg = "invalid task filter keys " + extraKeys.stream().sorted().toList() + ".";
            msg += " Allowed keys" + TASK_FILTER_FIELDS.stream().sorted().toList();
            logger.error(msg);
            throw new BadRequestException();
        }
    }

    private record QueryParameterExtractor(Map<String, String> filters) {
        private enum Fields {name, type, state, args}

        String name() {
            return extract(Fields.name, v -> v + ".*", null);
        }

        Set<Task.State> states() {
            // We had regexes for state matching, probably not used as such. In case they were used we expect the
            // user to provide a single state or multiple state joined with "|". This is a hack.
            return extract(Fields.state,
                           v -> stream(v.split("\\|")).map(Task.State::valueOf).collect(Collectors.toSet()), Set.of());
        }

        Set<TaskType> types() {
            return extract(Fields.type, v -> stream(v.split("\\|")).map(String::toUpperCase).map(TaskType::fromString)
                                                                   .collect(Collectors.toSet()), Set.of());
        }

        TaskFilters.ArgsFilter[] args() {
            String prefix = Fields.args.name() + ".";
            return filters.keySet().stream().filter(k -> k.startsWith(prefix))
                          .map(k -> new TaskFilters.ArgsFilter(k.substring(prefix.length()),
                                                               ".*" + filters.get(k) + ".*"))
                          .toArray(TaskFilters.ArgsFilter[]::new);
        }

        private <T> T extract(Fields field, Function<String, T> transform, T defaultValue) {
            return ofNullable(filters.get(field.name())).map(transform).orElse(defaultValue);
        }
    }
}
