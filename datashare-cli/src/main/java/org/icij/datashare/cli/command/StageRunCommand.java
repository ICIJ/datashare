package org.icij.datashare.cli.command;

import org.icij.datashare.PipelineHelper;
import org.icij.datashare.cli.Mode;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import java.util.Properties;
import static org.icij.datashare.cli.DatashareCliOptions.MODE_OPT;

@Command(name = "run", mixinStandardHelpOptions = true,
        description = {"Run one or more document processing pipeline stages.", "",
                "Available stages (in pipeline order):", "  SCAN           Scan filesystem for documents",
                "  SCANIDX        Mark already-indexed files so INDEX skips them",
                "  SCANQUERY      Enqueue the indexed files a query selects, to extract them again",
                "  DEDUPLICATE    Drop paths enqueued more than once",
                "  INDEX          Extract and index document content",
                "  ENQUEUEIDX     Enqueue already-indexed document IDs for further processing",
                "  CATEGORIZE     Enrich indexed documents with a contentTypeCategory field derived from their contentType",
                "  NLP            Run named-entity recognition on indexed documents",
                "  ARTIFACT       Generate document artifacts (thumbnails, etc.)",
                "  ENTITIES       Save a tabular extraction mapping and build the entities it describes (runs alone)",
                "  QRCODES        Add QR code values to images already indexed", "", "Examples:",
                "  datashare stage run --stages SCAN,INDEX",
                "  datashare stage run --stages SCAN,INDEX,NLP --nlpPipeline OPENNLP",
                "  datashare stage run --stages ENQUEUEIDX,CATEGORIZE",
                "  datashare stage run --stages ENQUEUEIDX --nextStage ARTIFACT",
                "  datashare stage run --stages INDEX --resume",
                "  datashare stage run --stages SCANIDX,INDEX --reportName extract:report",
                "  datashare stage run --stages SCANQUERY,DEDUPLICATE,INDEX --searchQuery \"language:WELSH\" " +
                "--ocrLanguage cym",
                "  datashare -P my-project stage run --stages ENTITIES --mappingFile companies.json",
                "  datashare -P my-project stage run --stages ENQUEUEIDX,QRCODES --searchQuery " +
                "\"contentType:image* AND NOT _exists_:metadata.tika_metadata_qr_codes\"",
                "  datashare --dataDir /data/docs -P my-project stage run --stages SCAN,INDEX,NLP"})
public class StageRunCommand implements Runnable, DatashareSubcommand {
    @Option(names = {"--stages"}, required = true,
            description = "Comma-separated list of stages to run (e.g. SCAN,INDEX,NLP)")
    String stages;
    @Mixin
    PipelineOptions pipelineOptions = new PipelineOptions();

    @Override
    public void run() {
        // Properties will be collected by DatashareCommand
    }

    @Override
    public Properties getSubcommandProperties() {
        Properties props = pipelineOptions.toProperties();
        DatashareOptions.put(props, MODE_OPT, Mode.CLI);
        DatashareOptions.put(props, PipelineHelper.STAGES_OPT, stages);
        return props;
    }
}
