package org.icij.datashare.tasks;

import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.Stage;
import org.icij.datashare.asynctasks.StageContext;
import org.icij.datashare.asynctasks.StageProcessor;
import org.icij.datashare.asynctasks.StageResult;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.extract.qrcode.QRCodeDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Decodes the QR codes of the image documents among the queued ids and appends one {@code QR code: <value>} line per
 * value to their content, for projects indexed without --qrCodes.
 */
public class QRCodeStage implements StageProcessor<String, Void> {
    private static final List<String> SOURCE_EXCLUDES = List.of("content_translated");
    private static final StageResult SKIPPED = new StageResult(0, 0, 1, 0);
    private static final StageResult UNCHANGED = new StageResult(0, 1, 0, 0);
    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final Indexer indexer;

    public QRCodeStage(Indexer indexer) {
        this.indexer = indexer;
    }

    @Override
    public StageResult process(List<String> entries, StageContext<Void> ctx) {
        String projectName = ctx.project().getName();
        ctx.resource(SourceExtractor.class, () -> prepareRun(projectName, ctx.options()));
        QRCodeSaver saver = new QRCodeSaver(indexer, projectName);
        return new StageItems(logger, ctx).forEach(entries, entry -> decode(projectName, entry, saver));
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
        PropertiesProvider properties = new PropertiesProvider(options);
        return new SourceExtractor(properties);
    }

    private StageResult decode(String projectName, String entry, QRCodeSaver saver) throws IOException {
        DocReference reference = DocReference.parse(entry);
        Document document = indexer.get(projectName, reference, SOURCE_EXCLUDES);
        if (document == null) {
            return SKIPPED;
        }
        if (!isImage(document) || isAlreadyDecoded(document)) {
            return UNCHANGED;
        }
        return decodeRootImage(document, saver);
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

    @Override
    public Stage stage() {
        return Stage.QRCODES;
    }

    @Override
    public Class<String> itemType() {
        return String.class;
    }
}
