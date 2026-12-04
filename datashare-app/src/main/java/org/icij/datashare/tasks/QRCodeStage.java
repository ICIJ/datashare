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
import org.xml.sax.SAXException;
import org.apache.tika.exception.TikaException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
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

    // createIndex on an existing index adds the mapping fields created after it, the qr codes field among them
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
            IOException, TikaException, SAXException {
        DocReference reference = DocReference.parse(entry);
        Document withoutContent = indexer.get(project.getName(), reference, SOURCE_EXCLUDES);
        if (withoutContent == null) {
            return SKIPPED;
        }
        if (!isImage(withoutContent) || isAlreadyDecoded(withoutContent)) {
            return UNCHANGED;
        }
        // read again with the content, which the saver appends to
        Document document = indexer.get(project.getName(), reference, CONTENT_EXCLUDES);
        if (document == null) {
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
                                                   SourceExtractor extractor) throws IOException, TikaException,
            SAXException {
        Optional<Path> cachedSource = extractor.cachedEmbeddedSourcePath(project, image);
        if (cachedSource.isPresent()) {
            List<String> values = QRCodeDecoder.decode(cachedSource.get());
            return saver.save(image, values);
        }
        return decodeFromRoot(project, image, saver, extractor);
    }

    // the spooled bytes are deleted once the visitor returns, so the image is decoded and saved inside it
    private static StageResult decodeFromRoot(Project project, Document image, QRCodeSaver saver,
                                              SourceExtractor extractor) throws IOException, TikaException,
            SAXException {
        AtomicReference<StageResult> saved = new AtomicReference<>();
        Set<String> ids = Set.of(image.getId());
        extractor.forEachEmbed(project, image, ids, (id, bytes) -> saved.set(decodeVisited(image, bytes, saver)));
        if (saved.get() == null) {
            throw new IllegalStateException(
                    "embed %s not found when parsing root %s".formatted(image.getId(), image.getRootDocument()));
        }
        return saved.get();
    }

    private static StageResult decodeVisited(Document image, Path bytes, QRCodeSaver saver) {
        List<String> values = QRCodeDecoder.decode(bytes);
        try {
            return saver.save(image, values);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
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
