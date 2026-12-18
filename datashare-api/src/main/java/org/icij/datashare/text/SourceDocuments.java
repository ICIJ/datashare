package org.icij.datashare.text;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import static java.util.stream.Collectors.toCollection;

/** The distinct values of a set of documents, under the names the documents index gives them. */
public record SourceDocuments(Set<String> path, Set<String> dirname, Set<String> contentType, Set<Language> language, Set<Short> extractionLevel, @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX") Set<Date> extractionDate, Map<String, Set<String>> metadata) {
    private static final String CREATION_DATE = "tika_metadata_dcterms_created";

    public static SourceDocuments of(Collection<Document> documents) {
        Set<String> path = distinct(documents, document -> Objects.toString(document.getPath(), null));
        Set<String> dirname = distinct(documents, document -> Objects.toString(document.getDirname(), null));
        Set<String> contentType = distinct(documents, Document::getContentType);
        Set<Language> language = distinct(documents, Document::getLanguage);
        Set<Short> extractionLevel = distinct(documents, Document::getExtractionLevel);
        Set<Date> extractionDate = distinct(documents, Document::getExtractionDate);
        Set<String> creationDate = distinct(documents, SourceDocuments::creationDate);
        Map<String, Set<String>> metadata = Map.of(CREATION_DATE, creationDate);
        return new SourceDocuments(path, dirname, contentType, language, extractionLevel, extractionDate, metadata);
    }

    private static String creationDate(Document document) {
        Map<String, Object> metadata = document.getMetadata();
        if (metadata == null) {
            return null;
        }
        Object value = metadata.get(CREATION_DATE);
        if (value instanceof List<?> values) {
            value = values.isEmpty() ? null : values.get(0);
        }
        return Objects.toString(value, null);
    }

    private static <T> Set<T> distinct(Collection<Document> documents, Function<Document, T> value) {
        return documents.stream().map(value).filter(Objects::nonNull).collect(toCollection(LinkedHashSet::new));
    }
}
