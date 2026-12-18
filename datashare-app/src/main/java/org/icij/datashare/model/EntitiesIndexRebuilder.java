package org.icij.datashare.model;

import org.icij.datashare.Entity;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.SourceDocuments;
import org.icij.datashare.text.StructuredEntity;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.SearchQuery;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** Rebuilds a project's entities index from the statement store, which is the system of record: the
 *  index is a disposable projection and this is the only thing that writes it. */
public class EntitiesIndexRebuilder {
    private static final int CHUNK_SIZE = 1_000;
    // stays under both index.max_terms_count (65,536) and index.max_result_window (10,000),
    // so one search returns every hit of a batch
    private static final int DOCUMENT_BATCH_SIZE = 10_000;
    // half of Elasticsearch's default http.max_content_length (100mb), leaving room for the bulk action lines
    static final long BULK_BYTES = 50L * 1024 * 1024;
    private static final String[] SOURCE_FIELDS =
            {"path", "contentType", "language", "extractionLevel", "extractionDate",
                    "metadata.tika_metadata_dcterms_created"};
    private final Indexer indexer;
    private final StatementRepository statements;
    private final int documentBatchSize;
    private final long bulkBytes;

    public EntitiesIndexRebuilder(Indexer indexer, StatementRepository statements) {
        this(indexer, statements, DOCUMENT_BATCH_SIZE, BULK_BYTES);
    }

    EntitiesIndexRebuilder(Indexer indexer, StatementRepository statements, int documentBatchSize, long bulkBytes) {
        this.indexer = indexer;
        this.statements = statements;
        this.documentBatchSize = documentBatchSize;
        this.bulkBytes = bulkBytes;
    }

    /** Drops the index and refills it, so an entity that left the store leaves the index too, and
     *  returns how many entities were indexed. Dropping rather than emptying repairs an index created
     *  before the entity mappings existed, which holds the document ones and rejects every entity, and
     *  re-creating it is what gives a project older than the entities index one at all. */
    public int rebuild(String projectId) throws IOException {
        if (projectId == null || !Project.NAME_PATTERN.matcher(projectId).matches()) {
            // an unvalidated id reaches a _delete_by_query URL path, where "*" is a whole-cluster wipe
            throw new IllegalArgumentException("Bad format for project id : '" + projectId + "'");
        }
        List<String> clashing = statements.typeClashes(projectId);
        if (!clashing.isEmpty()) {
            throw new EntityTypeClash(projectId, clashing);
        }
        String indexName = Project.entitiesIndex(projectId);
        boolean hasDocuments = indexer.exists(projectId);
        indexer.deleteIndex(indexName);
        indexer.createEntitiesIndex(projectId);
        try {
            return statements.entities(projectId, entities -> index(projectId, hasDocuments, entities.iterator()));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private int index(String projectId, boolean hasDocuments, Iterator<ModelEntity> entities) {
        String indexName = Project.entitiesIndex(projectId);
        int written = 0;
        while (entities.hasNext()) {
            List<ModelEntity> models = new ArrayList<>(CHUNK_SIZE);
            while (models.size() < CHUNK_SIZE && entities.hasNext()) {
                models.add(entities.next());
            }
            Map<String, Document> documents = hasDocuments ? fetchDocuments(projectId, models) : Map.of();
            List<StructuredEntity> chunk = new ArrayList<>();
            long chunkBytes = 0;
            for (ModelEntity model : models) {
                StructuredEntity entity = withSourceDocuments(model, documents);
                int entityBytes = sizeOf(entity);
                if (!chunk.isEmpty() && chunkBytes + entityBytes > bulkBytes) {
                    written += bulkAdd(indexName, chunk);
                    chunk = new ArrayList<>();
                    chunkBytes = 0;
                }
                chunk.add(entity);
                chunkBytes += entityBytes;
            }
            written += bulkAdd(indexName, chunk);
        }
        return written;
    }

    private int bulkAdd(String indexName, List<StructuredEntity> chunk) {
        try {
            if (!indexer.bulkAdd(indexName, chunk)) {
                String message = "bulk add rejected in " + indexName + " for a chunk of " + chunk.size() + " entities";
                throw new UncheckedIOException(new IOException(message));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return chunk.size();
    }

    private static int sizeOf(StructuredEntity entity) {
        try {
            byte[] json = JsonObjectMapper.getMapper().writeValueAsBytes(entity);
            return json.length;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static StructuredEntity withSourceDocuments(ModelEntity model, Map<String, Document> documents) {
        List<Document> found = model.documentIds().stream().map(documents::get).filter(Objects::nonNull).toList();
        SourceDocuments sourceDocuments = SourceDocuments.of(found);
        StructuredEntity entity = StructuredEntity.from(model);
        return entity.withSourceDocuments(sourceDocuments);
    }

    private Map<String, Document> fetchDocuments(String projectId, List<ModelEntity> models) {
        Set<String> distinct = new LinkedHashSet<>();
        for (ModelEntity model : models) {
            distinct.addAll(model.documentIds());
        }
        List<String> ids = new ArrayList<>(distinct);
        Map<String, Document> documents = new HashMap<>();
        for (int from = 0; from < ids.size(); from += documentBatchSize) {
            int to = Math.min(from + documentBatchSize, ids.size());
            List<String> batch = ids.subList(from, to);
            Stream<? extends Entity> found = fetchBatch(projectId, batch);
            found.forEach(document -> documents.put(document.getId(), (Document) document));
        }
        return documents;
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
