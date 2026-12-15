package org.icij.datashare.tasks;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.icij.datashare.PropertiesProvider;
import static org.icij.datashare.PropertiesProvider.mapToRecord;
import org.icij.datashare.Stage;
import org.icij.datashare.asynctasks.StageContext;
import org.icij.datashare.asynctasks.StageProcessor;
import org.icij.datashare.asynctasks.StageResult;
import static org.icij.datashare.cli.DatashareCliOptions.ARTIFACT_DIR_OPT;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.artifact.Artifact;
import org.icij.datashare.text.artifact.ArtifactContext;
import org.icij.datashare.text.artifact.ArtifactProducer;
import org.icij.datashare.text.artifact.ArtifactRegistry;
import org.icij.datashare.text.artifact.ArtifactLocation;
import org.icij.datashare.text.artifact.ManifestRepository;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.extract.extractor.ExtractorOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ArtifactStage implements StageProcessor<String, Void> {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());
    private final Indexer indexer;
    private final ManifestRepository manifests;
    private final ArtifactLocation location;
    private final Function<Map<String, Object>, SourceExtractor> extractorFactory;

    public ArtifactStage(Indexer indexer, ManifestRepository manifests, ArtifactLocation location) {
        this(indexer, manifests, location, options -> new SourceExtractor(new PropertiesProvider(options)));
    }

    /** For tests */
    ArtifactStage(Indexer indexer, ManifestRepository manifests, ArtifactLocation location,
                  Function<Map<String, Object>, SourceExtractor> extractorFactory) {
        this.indexer = indexer;
        this.manifests = manifests;
        this.location = location;
        this.extractorFactory = extractorFactory;
    }

    @Override
    public StageResult process(List<String> docRefs, StageContext<Void> ctx) {
        // everything that depends on the options only is built once per run, not once per queue entry
        RunSetup setup = ctx.resource(RunSetup.class, () -> setup(ctx));
        ArtifactOptions artifactOptions = setup.options();
        ArtifactProducer producer = setup.producer();

        return new StageItems(logger, ctx).forEach(docRefs, docRef -> {
            Document doc = indexer.get(artifactOptions.projectName(), DocReference.parse(docRef), SOURCE_EXCLUDES);
            if (doc == null) {
                return new StageResult(0, 0, 1, 0);
            }
            Path docArtifactDir = ArtifactPath.dir(setup.projectRoot(), doc.getId());
            return producer.run(setup.selected(),
                                new ArtifactContext(setup.project(), doc, docArtifactDir, setup.extractor()),
                                artifactOptions.force()) ? new StageResult(1, 0, 0, 0) : new StageResult(0, 0, 0, 1);
        });
    }

    private record RunSetup(ArtifactOptions options, Project project, Path projectRoot, List<Artifact> selected, ArtifactProducer producer, SourceExtractor extractor) {}

    private RunSetup setup(StageContext<Void> ctx) {
        ArtifactOptions artifactOptions = mapToRecord(ArtifactOptions.class, ctx.options());
        Path artifactDir = location.dir().orElseThrow(() -> new IllegalArgumentException(
                String.format("cannot process artifact task with empty %s", ARTIFACT_DIR_OPT)));
        ArtifactRegistry registry = ArtifactRegistry.withDefaults(mapToRecord(ExtractorOptions.class, ctx.options()));
        List<Artifact> selected = artifactOptions.artifacts().isEmpty() ? registry.select((String) null) :
                                  registry.select(artifactOptions.artifacts());
        // isCancelled reads the calling thread, so the one producer shared by the workers stays correct
        Path projectRoot = ArtifactPath.projectRoot(artifactDir, artifactOptions.projectName());
        ArtifactProducer producer = new ArtifactProducer(manifests, ctx::isCancelled, ctx.taskId());
        return new RunSetup(artifactOptions, Project.project(artifactOptions.projectName()), projectRoot, selected,
                            producer, extractorFactory.apply(withArtifactDir(ctx.options(), artifactDir)));
    }

    // The extractor reads its artifactDir from the options it is given: override whatever the task args
    // carry, so the args cannot point it somewhere other than the directory the manifests are written to.
    private static Map<String, Object> withArtifactDir(Map<String, Object> options, Path artifactDir) {
        Map<String, Object> overlaid = new HashMap<>(options);
        overlaid.put(ARTIFACT_DIR_OPT, artifactDir.toString());
        return overlaid;
    }

    @Override
    public Stage stage() {
        return Stage.ARTIFACT;
    }

    @Override
    public Class<String> itemType() {
        return String.class;
    }
}