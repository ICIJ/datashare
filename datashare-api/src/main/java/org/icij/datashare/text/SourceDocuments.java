package org.icij.datashare.text;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** The distinct values of a set of documents, under the names the documents index gives them. */
public record SourceDocuments(Set<String> dirname, Set<String> contentType, Set<ContentTypeCategory> contentTypeCategory, Set<Language> language, Set<Short> extractionLevel, @JsonFormat(
        shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX") Set<Date> extractionDate, Map<String, Set<String>> metadata) {
    private static final String CREATION_DATE = "tika_metadata_dcterms_created";

    /** Folds the documents an entity was found in: a missing value adds nothing rather than a null, and
     *  {@code metadata} carries only the creation date, the one metadata field the entity filters use. */
    public static SourceDocuments of(Collection<Document> documents) {
        Set<String> dirname = distinct(documents, document -> Objects.toString(document.getDirname(), null));
        Set<String> contentType = distinct(documents, Document::getContentType);
        Set<ContentTypeCategory> contentTypeCategory = distinct(documents, Document::getContentTypeCategory);
        Set<Language> language = distinct(documents, Document::getLanguage);
        Set<Short> extractionLevel = distinct(documents, Document::getExtractionLevel);
        Set<Date> extractionDate = distinct(documents, Document::getExtractionDate);
        Set<String> creationDate = distinctValues(documents, SourceDocuments::creationDates);
        Map<String, Set<String>> metadata = Map.of(CREATION_DATE, creationDate);
        return new SourceDocuments(dirname, contentType, contentTypeCategory, language, extractionLevel, extractionDate,
                                   metadata);
    }

    // extract writes an array when Tika reports several creation dates for one file, and the documents
    // index keeps them all, so every one of them has to match the entity too.
    private static List<String> creationDates(Document document) {
        Map<String, Object> metadata = document.getMetadata();
        if (metadata == null) {
            return List.of();
        }
        Object value = metadata.get(CREATION_DATE);
        if (value instanceof List<?> values) {
            List<String> dates = new ArrayList<>();
            for (Object date : values) {
                if (date != null) {
                    dates.add(date.toString());
                }
            }
            return dates;
        }
        if (value == null) {
            return List.of();
        }
        return List.of(value.toString());
    }

    private static <T> Set<T> distinct(Collection<Document> documents, Function<Document, T> value) {
        Set<T> values = new LinkedHashSet<>();
        for (Document document : documents) {
            T found = value.apply(document);
            if (found != null) {
                values.add(found);
            }
        }
        return values;
    }

    private static <T> Set<T> distinctValues(Collection<Document> documents, Function<Document, List<T>> values) {
        Set<T> distinct = new LinkedHashSet<>();
        for (Document document : documents) {
            List<T> found = values.apply(document);
            distinct.addAll(found);
        }
        return distinct;
    }
}
