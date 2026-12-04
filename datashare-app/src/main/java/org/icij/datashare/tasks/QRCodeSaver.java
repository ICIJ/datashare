package org.icij.datashare.tasks;

import org.icij.datashare.text.Document;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.extract.parser.QRCodeParserDecorator;
import org.icij.spewer.FieldNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Saves the decoded values of an image document: one {@code QR code: <value>} line each in its content, the list in its metadata. */
class QRCodeSaver {
    static final String QR_CODES_METADATA_FIELD =
            new FieldNames().forMetadata(QRCodeParserDecorator.QR_CODES.getName());
    private static final String QR_CODE_LINE_PREFIX = "QR code: ";
    private static final Logger LOGGER = LoggerFactory.getLogger(QRCodeSaver.class);
    private final Indexer indexer;
    private final String projectName;
    private final QRCodeCounters counters;

    QRCodeSaver(Indexer indexer, String projectName, QRCodeCounters counters) {
        this.indexer = indexer;
        this.projectName = projectName;
        this.counters = counters;
    }

    void save(Document document, List<String> values) {
        if (values.isEmpty()) {
            counters.countWithoutCode();
            return;
        }
        Map<String, Object> fields = qrCodeFields(document, values);
        updateDocument(document, fields);
    }

    static String appendQrCodeLines(String content, List<String> values) {
        StringBuilder builder = new StringBuilder(contentEndingWithNewLine(content));
        values.forEach(value -> builder.append(QR_CODE_LINE_PREFIX).append(value).append('\n'));
        return builder.toString();
    }

    private static String contentEndingWithNewLine(String content) {
        if (content.isEmpty() || content.endsWith("\n")) {
            return content;
        }
        return content + "\n";
    }

    private static Map<String, Object> qrCodeFields(Document document, List<String> values) {
        String content = appendQrCodeLines(document.getContent(), values);
        int contentTextLength = content.length();
        Map<String, Object> metadata = Map.of(QR_CODES_METADATA_FIELD, values);
        return Map.of("content", content, "contentTextLength", contentTextLength, "metadata", metadata);
    }

    // The Elasticsearch client throws unchecked exceptions (ElasticsearchException) on a rejected update: the
    // document counts as failed and the run goes on, the summary asks for a re-run.
    private void updateDocument(Document document, Map<String, Object> fields) {
        try {
            indexer.update(projectName, document.getId(), fields, document.getRootDocument());
            counters.countUpdated();
        } catch (IOException | RuntimeException e) {
            LOGGER.error("cannot save QR codes of document {} in project {}, counting it as failed", document.getId(),
                         projectName, e);
            counters.countFailed(1);
        }
    }
}
