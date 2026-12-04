package org.icij.datashare.tasks;

import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.extract.qrcode.QRCodeDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Reads a spooled image document from the index and decodes it, unless an earlier run or the indexing already did. */
class QRCodeImageDecoder {
    private static final List<String> SOURCE_EXCLUDES = List.of("content_translated");
    private static final Logger LOGGER = LoggerFactory.getLogger(QRCodeImageDecoder.class);
    private final Indexer indexer;
    private final String projectName;
    private final QRCodeCounters counters;
    private final QRCodeSaver saver;
    private final EmbeddedImageDecoder embeddedImageDecoder;

    QRCodeImageDecoder(Indexer indexer, SourceExtractor sourceExtractor, Project project, QRCodeCounters counters) {
        this.indexer = indexer;
        this.projectName = project.getId();
        this.counters = counters;
        this.saver = new QRCodeSaver(indexer, projectName, counters);
        this.embeddedImageDecoder = new EmbeddedImageDecoder(sourceExtractor, project, saver, counters);
    }

    void decode(DocReference reference) {
        Optional<Document> image = readImage(reference);
        image.ifPresent(this::decodeImage);
    }

    /** Decodes the images still waiting for their root to be parsed. Call it after the last reference. */
    void finish() {
        embeddedImageDecoder.decodePendingRoot();
    }

    // The Elasticsearch client throws unchecked exceptions (ElasticsearchException) on a failed read: the document
    // counts as failed and the run goes on, the summary asks for a re-run.
    private Optional<Document> readImage(DocReference reference) {
        try {
            Document image = indexer.get(projectName, reference, SOURCE_EXCLUDES);
            return foundOrCountedAsFailed(image, reference);
        } catch (RuntimeException e) {
            LOGGER.error("cannot read document {} in project {}, counting it as failed", reference.id(), projectName,
                         e);
            counters.countFailed(1);
            return Optional.empty();
        }
    }

    private Optional<Document> foundOrCountedAsFailed(Document image, DocReference reference) {
        if (image == null) {
            LOGGER.error("document {} is not in project {}, counting it as failed", reference.id(), projectName);
            counters.countFailed(1);
        }
        return Optional.ofNullable(image);
    }

    private void decodeImage(Document image) {
        if (isAlreadyDecoded(image)) {
            counters.countAlreadyDecoded();
            return;
        }
        decodeNewImage(image);
    }

    private static boolean isAlreadyDecoded(Document image) {
        Map<String, Object> metadata = image.getMetadata();
        return metadata != null && metadata.containsKey(QRCodeSaver.QR_CODES_METADATA_FIELD);
    }

    private void decodeNewImage(Document image) {
        if (image.isRootDocument()) {
            decodeRootImage(image);
            return;
        }
        embeddedImageDecoder.decode(image);
    }

    private void decodeRootImage(Document image) {
        Path path = image.getPath();
        // the decoder returns no value for a file it cannot read, which would pass for an image without a code
        if (!Files.isReadable(path)) {
            LOGGER.error("cannot read {} for document {} in project {}, counting it as failed", path, image.getId(),
                         projectName);
            counters.countFailed(1);
            return;
        }
        List<String> values = QRCodeDecoder.decode(path);
        saver.save(image, values);
    }
}
