package org.icij.datashare.tasks;

import com.google.inject.Inject;
import com.google.inject.assistedinject.Assisted;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.asynctasks.CancelException;
import org.icij.datashare.asynctasks.CancellableTask;
import org.icij.datashare.asynctasks.Task;
import org.icij.datashare.asynctasks.TaskGroup;
import org.icij.datashare.asynctasks.TaskGroupType;
import org.icij.datashare.asynctasks.temporal.ActivityOpts;
import org.icij.datashare.asynctasks.temporal.TemporalSingleActivityWorkflow;
import org.icij.datashare.model.EntitiesIndexRebuilder;
import org.icij.datashare.model.EntityTypeClash;
import org.icij.datashare.model.Statement;
import org.icij.datashare.model.StatementRepository;
import org.icij.datashare.tabular.ExtractionMapping;
import org.icij.datashare.tabular.ExtractionMappingService;
import org.icij.datashare.tabular.Rows;
import org.icij.datashare.tabular.StatementBuilder;
import org.icij.datashare.tabular.TabularRowReader;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.datashare.user.User;
import org.icij.datashare.user.UserTask;
import org.icij.datashare.utils.DocumentVerifier;
import org.icij.task.DefaultTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Stream;
import static java.util.Optional.ofNullable;
import static org.icij.datashare.PropertiesProvider.DEFAULT_PROJECT_OPT;

@TemporalSingleActivityWorkflow(name = "structured-entity-extraction", activityOptions = @ActivityOpts(timeout = "P1D"))
@TaskGroup(TaskGroupType.Java)
public class StructuredEntityExtractionTask extends DefaultTask<StructuredEntityExtractionResult>
        implements UserTask, CancellableTask {
    public static final String MAPPING_ID_OPT = "mappingId";
    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final Indexer indexer;
    private final StatementRepository statements;
    private final ExtractionMappingService mappings;
    private final TabularRowReader reader;
    private final DocumentVerifier verifier;
    private final Task<StructuredEntityExtractionResult> taskView;
    private final Function<Double, Void> updateCallback;
    private final String projectId;
    private final String mappingId;
    private volatile Thread taskThread;
    private volatile boolean requeue;
    private volatile boolean cancelAsked;

    @Inject
    public StructuredEntityExtractionTask(Indexer indexer, StatementRepository statements,
                                          ExtractionMappingService mappings, PropertiesProvider propertiesProvider,
                                          @Assisted Task<StructuredEntityExtractionResult> taskView,
                                          @Assisted Function<Double, Void> updateCallback) {
        this.indexer = indexer;
        this.statements = statements;
        this.mappings = mappings;
        this.reader = new TabularRowReader(new SourceExtractor(propertiesProvider));
        this.verifier = new DocumentVerifier(indexer, propertiesProvider);
        this.taskView = taskView;
        this.updateCallback = updateCallback;
        PropertiesProvider args = new PropertiesProvider(taskView.args);
        this.projectId = args.get(DEFAULT_PROJECT_OPT).filter(id -> !id.isBlank()).orElse(null);
        this.mappingId = args.get(MAPPING_ID_OPT).filter(id -> !id.isBlank()).orElse(null);
    }

    @Override
    public StructuredEntityExtractionResult call() throws Exception {
        taskThread = Thread.currentThread();
        throwIfCancelled();
        require(projectId != null, "no '" + DEFAULT_PROJECT_OPT + "' in the task arguments");
        require(mappingId != null, "no '" + MAPPING_ID_OPT + "' in the task arguments");
        // Ahead of the write rather than at rebuild time: EntitiesIndexRebuilder refuses a bad name
        // because it reaches a _delete_by_query path, but by then the statements are committed.
        require(Project.NAME_PATTERN.matcher(projectId).matches(), "bad format for project id: '" + projectId + "'");
        User user = taskView.getUser();
        // A CLI run carries nullUser(), which is granted nothing; the HTTP triggers carry a real one.
        require(user.isNull() || user.isGranted(projectId), "user '" + user.id + "' is not granted " + projectId);
        ExtractionMapping mapping = mappings.get(projectId, mappingId, user).orElseThrow(
                () -> new IllegalArgumentException("no mapping '" + mappingId + "' in " + projectId));
        // Ahead of the read rather than in the StatementBuilder: a mapping stored before the
        // ontology moved is valid on the way in and stale on the way out, and the eager readers
        // parse the whole document before the builder is ever constructed.
        mapping.requireValid();
        Project project = Project.project(projectId);
        Document document = indexer.get(projectId, mapping.documentId(),
                                        mapping.rootId() == null ? mapping.documentId() : mapping.rootId(),
                                        TabularRowReader.CONTENT_FIELDS);
        require(document != null, "no such document in " + projectId + ": " + mapping.documentId());
        require(verifier.isRootDocumentSizeAllowed(document, project),
                "the file or its parent is too large: " + mapping.documentId());

        AtomicLong read = new AtomicLong();
        StatementRepository.Replaced replaced;
        StatementBuilder builder;
        try (Rows rows = reader.rows(project, document, mapping.options())) {
            builder = new StatementBuilder(mapping, rows.sheet());
            // A source declaring its columns up front is checked before anything is read or retracted.
            // One whose records carry their own names is checked once every row went by, inside the
            // write transaction, so a typo rolls the retraction back with what the run wrote. A
            // source with no data row has no column to have seen, so it stays a clean empty run.
            if (rows.header() != null) {
                builder.requireColumns(rows.header());
            }
            Runnable requireColumnsSeen = () -> {
                if (rows.header() == null && read.get() > 0) {
                    builder.requireEveryColumnSeen();
                }
            };
            Stream<Statement> written = rows.rows().flatMap(row -> {
                throwIfCancelled();
                read.incrementAndGet();
                return builder.statements(row).stream();
            });
            // The builder's sheet, not the reader's: the builder cleans it and every statement's
            // provenance carries the cleaned one, so a retraction keyed on the raw name would name a
            // sheet nothing was written under.
            replaced = statements.replace(projectId, taskView.getId(), user.id, mapping.documentId(), builder.sheet(),
                                          written, builder.identifiesVerbatim(), requireColumnsSeen);
        }
        if (!builder.unmatchedFilters().isEmpty()) {
            logger.warn("mapping '{}': no row matched the filters of {}, so they hold nothing from this document now",
                        mappingId, builder.unmatchedFilters());
        }
        updateCallback.apply(0.5);
        // Checked again here because the row lambda is the only other cancellation point, and a
        // source with no data row never runs it: without this a cancelled run would drop and refill
        // the project's whole entities index and then report itself done.
        throwIfCancelled();
        int indexed = 0;
        List<String> clashing = List.of();
        try {
            indexed = rebuild();
        } catch (EntityTypeClash clash) {
            clashing = clash.entityIds;
            logger.warn("mapping '{}' wrote its statements but the entities index of {} was not rebuilt: {}", mappingId,
                        projectId, clash.getMessage());
        }
        throwIfCancelled();
        updateCallback.apply(1.0);
        StructuredEntityExtractionResult result =
                new StructuredEntityExtractionResult(read.get(), replaced.retracted(), replaced.written(), indexed,
                                                     builder.skipped(), clashing);
        String indexOutcome = clashing.isEmpty() ? "left " + result.indexed() + " entities in the project index" :
                              "index not rebuilt";
        logger.info("mapping '{}' read {} rows, retracted {}, wrote {}, {}, skipped {}", mappingId, result.rows(),
                    result.retracted(), result.written(), indexOutcome, result.skipped());
        return result;
    }

    @Override
    public void cancel(boolean requeue) {
        this.requeue = requeue;
        this.cancelAsked = true;
        ofNullable(taskThread).ifPresent(Thread::interrupt);
    }

    @Override
    public User getUser() {
        return taskView.getUser();
    }

    // A cancel landing while the Elasticsearch client waits on a response surfaces as whatever that
    // client throws, not as a cancellation, so the cancel is raised in its place.
    private int rebuild() throws IOException {
        try {
            return new EntitiesIndexRebuilder(indexer, statements).rebuild(projectId);
        } catch (Exception e) {
            throwIfCancelled();
            throw e;
        }
    }

    // Thread.interrupted() tests and clears: TaskWorkerLoop never clears the flag, so leaving it set
    // would start the next task on this thread already cancelled. The latch covers the window before
    // call() published taskThread, where the worker loop's interrupt has nowhere to land.
    private void throwIfCancelled() {
        boolean interrupted = Thread.interrupted();
        if (interrupted || cancelAsked) {
            throw new CancelException(requeue);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
