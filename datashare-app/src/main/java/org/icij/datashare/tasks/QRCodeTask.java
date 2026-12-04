package org.icij.datashare.tasks;

import com.google.inject.Inject;
import com.google.inject.assistedinject.Assisted;
import org.icij.datashare.FatalStageException;
import org.icij.datashare.PipelineHelper;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.Stage;
import org.icij.datashare.asynctasks.CancelException;
import org.icij.datashare.asynctasks.CancellableTask;
import org.icij.datashare.asynctasks.Task;
import org.icij.datashare.asynctasks.TaskGroup;
import org.icij.datashare.asynctasks.TaskGroupType;
import org.icij.datashare.asynctasks.temporal.ActivityOpts;
import org.icij.datashare.asynctasks.temporal.TemporalSingleActivityWorkflow;
import org.icij.datashare.extract.DocumentCollectionFactory;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.datashare.user.User;
import org.icij.datashare.user.UserTask;
import org.icij.extract.queue.DocumentQueue;
import org.icij.task.DefaultTask;
import java.io.IOException;
import java.util.function.Function;
import static java.lang.Integer.parseInt;
import static org.icij.datashare.PropertiesProvider.DEFAULT_PROJECT_OPT;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_DEFAULT_PROJECT;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_SCROLL_DURATION;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_SCROLL_SIZE;
import static org.icij.datashare.cli.DatashareCliOptions.SCROLL_DURATION_OPT;
import static org.icij.datashare.cli.DatashareCliOptions.SCROLL_SIZE_OPT;

/**
 * Decodes the QR codes of image documents already in a project's index and appends one
 * {@code QR code: <value>} line per value to their content, for projects indexed without --qrCodes.
 */
@TemporalSingleActivityWorkflow(name = "qr-codes", activityOptions = @ActivityOpts(timeout = "P7D"))
@TaskGroup(TaskGroupType.Java)
public class QRCodeTask extends DefaultTask<Long> implements UserTask, CancellableTask {
    private final User user;
    private final String projectName;
    private final Indexer indexer;
    private final Function<Double, Void> updateCallback;
    private final String scrollDuration;
    private final int scrollSize;
    private final ImageReferenceSpool spool;
    private final SourceExtractor sourceExtractor;
    private final Project project;
    private volatile Thread taskThread;
    private volatile boolean isCancelRequested;
    private volatile boolean shouldRequeue;

    @Inject
    public QRCodeTask(DocumentCollectionFactory<String> factory, Indexer indexer, @Assisted Task<Long> taskView,
                      @Assisted Function<Double, Void> updateCallback) {
        this(factory, indexer, SourceExtractor::new, taskView, updateCallback);
    }

    // Five parameters: the four of the Guice constructor, plus the source extractor that the tests replace with a spy.
    QRCodeTask(DocumentCollectionFactory<String> factory, Indexer indexer,
               Function<PropertiesProvider, SourceExtractor> sourceExtractorFactory, Task<Long> taskView,
               Function<Double, Void> updateCallback) {
        PropertiesProvider propertiesProvider = new PropertiesProvider(taskView.args);
        this.user = taskView.getUser();
        this.projectName = (String) taskView.args.getOrDefault(DEFAULT_PROJECT_OPT, DEFAULT_DEFAULT_PROJECT);
        this.indexer = indexer;
        this.updateCallback = updateCallback;
        this.scrollDuration = propertiesProvider.get(SCROLL_DURATION_OPT).orElse(DEFAULT_SCROLL_DURATION);
        this.scrollSize = scrollSize(propertiesProvider);
        DocumentQueue<String> queue = imageReferenceQueue(factory, propertiesProvider, projectName);
        this.spool = new ImageReferenceSpool(queue, indexer, projectName);
        this.sourceExtractor = sourceExtractorFactory.apply(propertiesProvider);
        this.project = Project.project(projectName);
    }

    @Override
    public Long call() throws Exception {
        taskThread = Thread.currentThread();
        QRCodeCounters counters = new QRCodeCounters();
        QRCodeImageDecoder imageDecoder = new QRCodeImageDecoder(indexer, sourceExtractor, project, counters);
        prepareProjectIndex();
        long total = spool.fill(scrollDuration, scrollSize);
        decodeSpooledImages(imageDecoder, total);
        counters.logSummary(projectName);
        return counters.decodedCount();
    }

    @Override
    public void cancel(boolean requeue) {
        shouldRequeue = requeue;
        isCancelRequested = true;
        Thread thread = taskThread;
        if (thread != null) {
            thread.interrupt();
        }
    }

    @Override
    public User getUser() {
        return user;
    }

    private static int scrollSize(PropertiesProvider propertiesProvider) {
        String defaultScrollSize = String.valueOf(DEFAULT_SCROLL_SIZE);
        String scrollSize = propertiesProvider.get(SCROLL_SIZE_OPT).orElse(defaultScrollSize);
        return parseInt(scrollSize);
    }

    // each run clears its queue first, so a run on another project must not share it
    private static DocumentQueue<String> imageReferenceQueue(DocumentCollectionFactory<String> factory,
                                                             PropertiesProvider propertiesProvider,
                                                             String projectName) {
        PipelineHelper pipelineHelper = new PipelineHelper(propertiesProvider);
        String stageQueueName = pipelineHelper.getQueueNameFor(Stage.QRCODES);
        String queueName = stageQueueName + ":" + projectName;
        return factory.createQueue(queueName, String.class);
    }

    // createIndex on an existing index adds the mapping fields created after it, the qr codes field among them
    private void prepareProjectIndex() throws IOException {
        if (!indexer.exists(projectName)) {
            throw new FatalStageException("project %s has no index".formatted(projectName));
        }
        indexer.createIndex(projectName);
    }

    private void decodeSpooledImages(QRCodeImageDecoder imageDecoder, long total) {
        long processedCount = 0;
        for (DocReference reference = spool.next(); reference != null; reference = spool.next()) {
            throwIfCancelled();
            imageDecoder.decode(reference);
            processedCount++;
            reportProgress(processedCount, total);
        }
        imageDecoder.finish();
        throwIfCancelled();
    }

    private void reportProgress(long processedCount, long total) {
        boolean isPageDone = processedCount % scrollSize == 0;
        if (!isPageDone && processedCount != total) {
            return;
        }
        double progress = (double) processedCount / total;
        updateCallback.apply(progress);
    }

    private void throwIfCancelled() {
        boolean isInterrupted = Thread.interrupted();
        if (isInterrupted || isCancelRequested) {
            throw new CancelException(shouldRequeue);
        }
    }
}
