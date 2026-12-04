package org.icij.datashare.tasks;

import org.icij.datashare.asynctasks.StageResult;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.ElasticsearchConfiguration;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Saves the decoded values of an image document: one {@code QR code: <value>} line each in its content, the list in
 * its metadata. An empty list is saved too, so the image counts as decoded.
 */
class QRCodeSaver {
    static final String QR_CODES_METADATA_FIELD = ElasticsearchConfiguration.QR_CODES_FIELD;
    private static final String QR_CODE_LINE_PREFIX = "QR code: ";
    private static final StageResult UPDATED = new StageResult(1, 0, 0, 0);
    private static final StageResult UNCHANGED = new StageResult(0, 1, 0, 0);
    private final Indexer indexer;
    private final String projectName;

    QRCodeSaver(Indexer indexer, String projectName) {
        this.indexer = indexer;
        this.projectName = projectName;
    }

    StageResult save(Document document, List<String> values) throws IOException {
        Map<String, Object> fields = contentFields(document, values);
        boolean updated = indexer.updateUnlessMetadataSet(projectName, document.getId(), document.getRootDocument(),
                                                          QR_CODES_METADATA_FIELD, values, fields);
        if (!updated || values.isEmpty()) {
            return UNCHANGED;
        }
        return UPDATED;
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

    private static Map<String, Object> contentFields(Document document, List<String> values) {
        if (values.isEmpty()) {
            return Map.of();
        }
        String content = appendQrCodeLines(document.getContent(), values);
        int contentTextLength = content.length();
        return Map.of("content", content, "contentTextLength", contentTextLength);
    }
}
