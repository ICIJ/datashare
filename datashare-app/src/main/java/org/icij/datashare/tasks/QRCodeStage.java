package org.icij.datashare.tasks;

import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.Stage;
import org.icij.datashare.asynctasks.StageContext;
import org.icij.datashare.asynctasks.StageProcessor;
import org.icij.datashare.asynctasks.StageResult;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.extract.qrcode.QRCodeDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Decodes the QR codes of the image documents among the queued ids and appends one {@code QR code: <value>} line per
 * value to their content, for projects indexed without --qrCodes.
 */
public class QRCodeStage implements StageProcessor<String, Void> {
    private static final List<String> CONTENT_EXCLUDES = List.of("content_translated");
    private static final StageResult SKIPPED = new StageResult(0, 0, 1, 0);
    private static final StageResult UNCHANGED = new StageResult(0, 1, 0, 0);
    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final Indexer indexer;
    private final Function<Map<String, Object>, SourceExtractor> extractorFactory;

    public QRCodeStage(Indexer indexer) {
        this(indexer, options -> new SourceExtractor(new PropertiesProvider(options)));
    }

    /** For tests */
    QRCodeStage(Indexer indexer, Function<Map<String, Object>, SourceExtractor> extractorFactory) {
        this.indexer = indexer;
        this.extractorFactory = extractorFactory;
    }

    @Override
    public StageResult process(List<String> entries, StageContext<Void> ctx) {
        String projectName = ctx.project().getName();
        SourceExtractor extractor = ctx.resource(SourceExtractor.class, () -> prepareRun(projectName, ctx.options()));
        QRCodeSaver saver = new QRCodeSaver(indexer, projectName);
        Project project = ctx.project();
        return new StageItems(logger, ctx).forEach(entries, entry -> decode(project, entry, saver, extractor));
    }

    // createIndex on an existing index adds the qr codes field when the index lacks it
    private SourceExtractor prepareRun(String projectName, Map<String, Object> options) {
        try {
            if (!indexer.exists(projectName)) {
                throw new IllegalArgumentException("project %s has no index".formatted(projectName));
            }
            indexer.createIndex(projectName);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return extractorFactory.apply(options);
    }

    private StageResult decode(Project project, String entry, QRCodeSaver saver, SourceExtractor extractor) throws
            IOException {
        DocReference reference = DocReference.parse(entry);
        Document withoutContent = indexer.get(project.getName(), reference, SOURCE_EXCLUDES);
        if (withoutContent == null) {
            logger.warn("document {} not found in {}, skipped", entry, project.getName());
            return SKIPPED;
        }
        if (!isImage(withoutContent) || isAlreadyDecoded(withoutContent)) {
            return UNCHANGED;
        }
        // read again with the content, which the saver appends to
        Document document = indexer.get(project.getName(), reference, CONTENT_EXCLUDES);
        if (document == null) {
            logger.warn("document {} not found in {}, skipped", entry, project.getName());
            return SKIPPED;
        }
        if (document.isRootDocument()) {
            return decodeRootImage(document, saver);
        }
        return decodeEmbeddedImage(project, document, saver, extractor);
    }

    private static boolean isImage(Document document) {
        String contentType = document.getContentType();
        return contentType != null && contentType.startsWith("image/");
    }

    private static boolean isAlreadyDecoded(Document document) {
        Map<String, Object> metadata = document.getMetadata();
        return metadata != null && metadata.containsKey(QRCodeSaver.QR_CODES_METADATA_FIELD);
    }

    // the decoder returns no value for a file it cannot read, which would pass for an image without a code
    private static StageResult decodeRootImage(Document image, QRCodeSaver saver) throws IOException {
        Path path = image.getPath();
        if (!Files.isReadable(path)) {
            throw new NoSuchFileException(path.toString());
        }
        List<String> values = QRCodeDecoder.decode(path);
        return saver.save(image, values);
    }

    private static StageResult decodeEmbeddedImage(Project project, Document image, QRCodeSaver saver,
                                                   SourceExtractor extractor) throws IOException {
        Optional<Path> cachedSource = extractor.cachedEmbeddedSourcePath(project, image);
        if (cachedSource.isPresent()) {
            List<String> values = QRCodeDecoder.decode(cachedSource.get());
            return saver.save(image, values);
        }
        List<String> values = decodeExtracted(project, image, extractor);
        return saver.save(image, values);
    }

    // getEmbeddedSource stops parsing the root once it finds the image, and caches it when artifactDir is set
    private static List<String> decodeExtracted(Project project, Document image, SourceExtractor extractor) throws
            IOException {
        Path spooled = Files.createTempFile("qrcode-", null);
        try {
            try (InputStream source = extractor.getEmbeddedSource(project, image)) {
                Files.copy(source, spooled, StandardCopyOption.REPLACE_EXISTING);
            }
            return QRCodeDecoder.decode(spooled);
        } finally {
            Files.deleteIfExists(spooled);
        }
    }

    @Override
    public Stage stage() {
        return Stage.QRCODES;
    }

    @Override
    public Class<String> itemType() {
        return String.class;
    }
}
