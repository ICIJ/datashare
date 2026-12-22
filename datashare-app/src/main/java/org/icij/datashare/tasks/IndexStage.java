package org.icij.datashare.tasks;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.icij.datashare.PipelineHelper;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.Stage;
import org.icij.datashare.asynctasks.StageContext;
import org.icij.datashare.asynctasks.StageProcessor;
import org.icij.datashare.asynctasks.StageResult;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.artifact.Artifact;
import org.icij.datashare.text.artifact.ArtifactRegistry;
import org.icij.datashare.text.artifact.ArtifactType;
import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import org.icij.datashare.text.artifact.ManifestRepository;
import org.icij.datashare.text.artifact.NoopManifestRepository;
import org.apache.commons.io.function.IOConsumer;
import org.icij.datashare.text.artifact.ArtifactProducer;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.LanguageGuesser;
import org.icij.datashare.text.indexing.elasticsearch.ElasticsearchSpewer;
import org.icij.datashare.text.indexing.elasticsearch.IndexOptions;
import org.icij.extract.document.DocumentFactory;
import org.icij.extract.extractor.ExtractionStatus;
import org.icij.extract.extractor.Extractor;
import org.icij.extract.report.ReportMap;
import org.icij.extract.report.Reporter;
import org.icij.spewer.FieldNames;
import org.icij.task.Options;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.icij.datashare.PropertiesProvider.REPORT_NAME_OPT;
import static org.icij.datashare.cli.DatashareCliOptions.ARTIFACTS_OPT;

/**
 * Extracts each path and indexes it, then emits the reference of each indexed document. It holds the services of the
 * process; what depends on the run (the options, the extractor, the spewer and the index they write to) is built on
 * first use and kept by the {@link StageContext}, so it lives as long as the executor decides: one batch for an
 * activity, the whole run for a queue task. Idempotent: a re-run overwrites the document.
 * <p>
 * Per-path failures are counted: one corrupt document must not fail a batch, which Temporal would retry forever.
 * What cannot be set up (the index) is thrown.
 */
public class IndexStage implements StageProcessor<Path, String> {
    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final Indexer indexer;
    private final LanguageGuesser languageGuesser;
    private final BiFunction<DocumentFactory, Options<String>, Extractor> extractorFactory;
    private final Function<String, ReportMap> mapFactory;
    private final ManifestRepository manifests;
    private final ArtifactPath location;

    /** What the options of a run say, parsed once per context. */
    private record Config(PropertiesProvider properties, IndexOptions indexOptions, ArtifactOptions artifactOptions) {}

    public IndexStage(Indexer indexer, LanguageGuesser languageGuesser) {
        this(indexer, languageGuesser, Extractor::new);
    }

    /** @param extractorFactory builds the extractor from the options, a seam for tests */
    public IndexStage(Indexer indexer, LanguageGuesser languageGuesser,
                      BiFunction<DocumentFactory, Options<String>, Extractor> extractorFactory) {
        this(indexer, languageGuesser, extractorFactory, null);
    }

    public IndexStage(Indexer indexer, LanguageGuesser languageGuesser,
                      BiFunction<DocumentFactory, Options<String>, Extractor> extractorFactory,
                      Function<String, ReportMap> mapFactory) {
        // no location: a run that asks for --artifacts fails loudly, so this default is never a silent drop
        this(indexer, languageGuesser, extractorFactory, mapFactory, new NoopManifestRepository(), ArtifactPath.none());
    }

    /** @param manifests where the raw entry of --artifacts is recorded; a no-op repository records nothing
     *  @param location the process's artifactDir, which --artifacts requires */
    public IndexStage(Indexer indexer, LanguageGuesser languageGuesser,
                      BiFunction<DocumentFactory, Options<String>, Extractor> extractorFactory,
                      Function<String, ReportMap> mapFactory, ManifestRepository manifests, ArtifactPath location) {
        this.manifests = manifests;
        this.location = location;
        this.indexer = indexer;
        this.languageGuesser = languageGuesser;
        this.extractorFactory = extractorFactory;
        this.mapFactory = mapFactory;
    }

    @Override
    public Stage stage() {
        return Stage.INDEX;
    }

    @Override
    public Class<Path> itemType() {
        return Path.class;
    }

    @Override
    public StageResult process(List<Path> batch, StageContext<String> ctx) {
        Extractor extractor = ctx.resource(Extractor.class, () -> newExtractor(ctx));
        ElasticsearchSpewer spewer = ctx.resource(ElasticsearchSpewer.class, () -> newSpewer(extractor, ctx));
        Reporter reporter = reporter(ctx);
        return new StageItems(logger, ctx).forEach(batch, path -> {
            ExtractionStatus status =
                    reporter == null ? extractor.extract(path, spewer) : extractor.extract(path, spewer, reporter);
            return switch (status) {
                case SUCCESS -> new StageResult(1, 0, 0, 0);
                case SKIPPED -> new StageResult(0, 0, 1, 0);
                default -> {
                    logger.error("failed to extract/index {}: {}", path, status);
                    yield new StageResult(0, 0, 0, 1);
                }
            };
        });
    }

    /** The reporter of the run's report map, or null when the run names none. Closed with the context: it flushes there. */
    private Reporter reporter(StageContext<String> ctx) {
        Optional<String> reportName = config(ctx).properties().get(REPORT_NAME_OPT);
        if (reportName.isEmpty()) {
            return null;
        }
        if (mapFactory == null) {
            logger.warn("--reportName {} is set but this process has no report map: it is ignored", reportName.get());
            return null;
        }
        return ctx.resource(Reporter.class, () -> {
            logger.info("report map enabled with name set to {}", reportName.get());
            return new Reporter(mapFactory.apply(reportName.get()));
        });
    }

    private Config config(StageContext<String> ctx) {
        return ctx.resource(Config.class, () -> {
            PropertiesProvider properties = new PropertiesProvider(ctx.options());
            IndexOptions indexOptions = IndexOptions.of(properties);
            warnIfParseTimeoutDisabled(indexOptions);
            return new Config(properties, indexOptions, properties.toRecord(ArtifactOptions.class));
        });
    }

    private Extractor newExtractor(StageContext<String> ctx) {
        IndexOptions indexOptions = config(ctx).indexOptions();
        return extractorFactory.apply(new DocumentFactory().configure(indexOptions.documentFactory().toOptions()),
                                      indexOptions.extractor().toOptions());
    }

    private ElasticsearchSpewer newSpewer(Extractor extractor, StageContext<String> ctx) {
        Config config = config(ctx);
        IndexOptions indexOptions = config.indexOptions();
        ElasticsearchSpewer spewer = new ElasticsearchSpewer(new FieldNames(), indexer, languageGuesser, indexOptions,
                                                             config.artifactOptions().projectName(),
                                                             indexOptions.languageDetection().ocrMinConfidence(),
                                                             manifestRecorder(config, extractor, ctx.taskId()));
        try {
            spewer.createIndexIfNotExists();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        spewer.onIndexed(document -> ctx.emit(List.of(DocReference.fromDocument(document).toQueueEntry())));
        return spewer;
    }

    /** The recorder for a run that opted in to --artifacts, null otherwise. */
    private IOConsumer<Document> manifestRecorder(Config config, Extractor extractor, String taskId) {
        ArtifactOptions artifactOptions = config.artifactOptions();
        return artifactProjectRoot(artifactOptions).<IOConsumer<Document>>map(projectRoot -> {
            List<Artifact> selected = ArtifactRegistry.withDefaults(config.indexOptions().extractor())
                                                      .select(config.properties().get(ARTIFACTS_OPT).orElse(null));
            boolean artifactStageRuns = new PipelineHelper(config.properties()).stages.contains(Stage.ARTIFACT);
            boolean rawSelected = selected.stream().anyMatch(artifact -> artifact.type() == ArtifactType.RAW);
            // Only raw falls out of the streaming parse (see Artifact#entryForWrittenPayload): a selection naming any
            // other type reads as a promise this stage does not keep, so say so rather than drop it in
            // silence. Silent when ARTIFACT is coming, since the run does produce them then: a warning
            // that fires on a correct run is one nobody reads. Once per run, not per document.
            List<String> notAtIndexTime = selected.stream().map(Artifact::type).filter(type -> type != ArtifactType.RAW)
                                                  .map(ArtifactType::token).toList();
            if (!notAtIndexTime.isEmpty() && !artifactStageRuns) {
                logger.warn("--artifacts selects {}, which the INDEX stage does not produce, and ARTIFACT is not in " +
                            "--stages: {}", notAtIndexTime, rawSelected ? "only the 'raw' entry will be recorded." :
                                                            "this stage records nothing and writes no embedded payload; add 'raw' to " +
                                                            "--artifacts to keep the embedded-download cache.");
            }
            // extract-lib spools every embedded document's bytes here during the parse. This payload is
            // not manifest-only: SourceExtractor.hasCachedEmbeddedSource also reads it straight off disk
            // to let DocumentVerifier serve an oversized embed past embeddedDocumentDownloadMaxSize. A
            // selection that skips it here trades that cache away, and a large embed 413s instead.
            if (rawSelected || artifactStageRuns) {
                extractor.setEmbedOutputPath(projectRoot);
            }
            Project project = Project.project(artifactOptions.projectName());
            ArtifactProducer producer = new ArtifactProducer(manifests, () -> false, taskId);
            return document -> producer.recordWritten(selected, project, document,
                                                      location.docDir(project.getName(), document.getId()),
                                                      artifactOptions.force());
        }).orElse(null);
    }

    /** The artifact project root for a run that opted in via --artifacts, or empty when it did not. Throws
     *  IllegalArgumentException when --artifacts is set without an artifactDir. Call from the RUN path (not the
     *  constructor): a throw here is reported as a clean task error, whereas a throw from a reflectively-constructed
     *  task becomes a requeue-forever NackException. */
    private Optional<Path> artifactProjectRoot(ArtifactOptions artifactOptions) {
        if (artifactOptions.artifacts().isEmpty()) {
            return Optional.empty();
        }
        Path dir = location.artifactDir()
                           .orElseThrow(() -> new IllegalArgumentException("--artifacts requires --artifactDir"));
        return Optional.of(ArtifactPath.of(dir).projectRoot(artifactOptions.projectName()));
    }

    private void warnIfParseTimeoutDisabled(IndexOptions indexOptions) {
        Duration parseTimeout = indexOptions.extractor().parseTimeout();
        if (parseTimeout != null && (parseTimeout.isZero() || parseTimeout.isNegative())) {
            logger.warn("parseTimeout is set to {}: the parse timeout is DISABLED. " +
                        "A pathological document can hang a worker indefinitely.", parseTimeout);
        }
    }
}
