package org.icij.datashare.tasks;

import org.icij.datashare.asynctasks.StageResult;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.extract.parser.QRCodeParserDecorator;
import org.icij.spewer.FieldNames;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Saves the decoded values of an image document: one {@code QR code: <value>} line each in its content, the list in its metadata. */
class QRCodeSaver {
    static final String QR_CODES_METADATA_FIELD =
            new FieldNames().forMetadata(QRCodeParserDecorator.QR_CODES.getName());
    private static final String QR_CODE_LINE_PREFIX = "QR code: ";
    private final Indexer indexer;
    private final String projectName;

    QRCodeSaver(Indexer indexer, String projectName) {
        this.indexer = indexer;
        this.projectName = projectName;
    }

    StageResult save(Document document, List<String> values) throws IOException {
        if (values.isEmpty()) {
            return new StageResult(0, 1, 0, 0);
        }
        Map<String, Object> fields = qrCodeFields(document, values);
        indexer.update(projectName, document.getId(), fields, document.getRootDocument());
        return new StageResult(1, 0, 0, 0);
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
}
