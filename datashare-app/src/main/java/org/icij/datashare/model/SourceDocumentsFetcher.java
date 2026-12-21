package org.icij.datashare.model;

import org.icij.datashare.Entity;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.SearchQuery;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import static org.icij.datashare.text.indexing.elasticsearch.ElasticsearchConfiguration.INDEX_MAX_RESULT_WINDOW;

/** Reads, from a project's documents index, the documents a chunk of entities was found in, keeping only
 *  the fields {@link org.icij.datashare.text.SourceDocuments} folds. */
class SourceDocumentsFetcher {
    // stays under index.max_result_window, so one search returns every hit of a batch
    static final int BATCH_SIZE = INDEX_MAX_RESULT_WINDOW;
    private static final String[] SOURCE_FIELDS =
            {"path", "contentType", "language", "extractionLevel", "extractionDate",
                    "metadata.tika_metadata_dcterms_created"};
    private final Indexer indexer;
    private final int batchSize;

    SourceDocumentsFetcher(Indexer indexer, int batchSize) {
        this.indexer = indexer;
        this.batchSize = batchSize;
    }

    /** The documents by id; an id missing from the index has no entry. */
    Map<String, Document> fetch(String projectId, List<ModelEntity> models) {
        List<String> ids = distinctDocumentIds(models);
        Map<String, Document> documents = new HashMap<>();
        for (int from = 0; from < ids.size(); from += batchSize) {
            int to = Math.min(from + batchSize, ids.size());
            List<String> batch = ids.subList(from, to);
            Stream<? extends Entity> found = fetchBatch(projectId, batch);
            found.forEach(document -> documents.put(document.getId(), (Document) document));
        }
        return documents;
    }

    private static List<String> distinctDocumentIds(List<ModelEntity> models) {
        Set<String> distinct = new LinkedHashSet<>();
        for (ModelEntity model : models) {
            distinct.addAll(model.documentIds());
        }
        return new ArrayList<>(distinct);
    }

    private Stream<? extends Entity> fetchBatch(String projectId, List<String> batch) {
        try {
            Map<String, Object> values = Map.of("values", batch);
            Map<String, Object> ids = Map.of("ids", values);
            String query = JsonObjectMapper.getMapper().writeValueAsString(ids);
            SearchQuery searchQuery = new SearchQuery(query);
            List<String> indices = List.of(projectId);
            Indexer.Searcher searcher = indexer.search(indices, Document.class, searchQuery);
            searcher.withSource(SOURCE_FIELDS);
            searcher.limit(batch.size());
            return searcher.execute();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
