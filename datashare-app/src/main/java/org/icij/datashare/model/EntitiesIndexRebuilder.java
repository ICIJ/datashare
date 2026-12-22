package org.icij.datashare.model;

import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.SourceDocuments;
import org.icij.datashare.text.StructuredEntity;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Rebuilds a project's entities index from the statement store, which is the system of record: the
 *  index is a disposable projection and this is the only thing that writes it. */
public class EntitiesIndexRebuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger(EntitiesIndexRebuilder.class);
    private static final int CHUNK_SIZE = 1_000;
    // half of Elasticsearch's default http.max_content_length (100mb), leaving room for the bulk action lines
    static final long BULK_BYTES = 50L * 1024 * 1024;
    // ten fetch batches: bounds the documents one entity, and one chunk, holds in the heap before they are folded
    static final int MAX_SOURCE_DOCUMENTS = 100_000;
    private final Indexer indexer;
    private final StatementRepository statements;
    private final SourceDocumentsFetcher sourceDocuments;
    private final long bulkBytes;
    private final int maxSourceDocuments;

    public EntitiesIndexRebuilder(Indexer indexer, StatementRepository statements) {
        this(indexer, statements, SourceDocumentsFetcher.BATCH_SIZE, BULK_BYTES, MAX_SOURCE_DOCUMENTS);
    }

    EntitiesIndexRebuilder(Indexer indexer, StatementRepository statements, int documentBatchSize, long bulkBytes,
                           int maxSourceDocuments) {
        this.indexer = indexer;
        this.statements = statements;
        this.sourceDocuments = new SourceDocumentsFetcher(indexer, documentBatchSize);
        this.bulkBytes = bulkBytes;
        this.maxSourceDocuments = maxSourceDocuments;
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
            return statements.entities(projectId, entities -> {
                try {
                    return index(projectId, hasDocuments, entities.iterator());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private int index(String projectId, boolean hasDocuments, Iterator<ModelEntity> entities) throws IOException {
        String indexName = Project.entitiesIndex(projectId);
        int written = 0;
        while (entities.hasNext()) {
            List<ModelEntity> models = nextChunk(entities);
            List<StructuredEntity> chunk = withSourceDocuments(projectId, hasDocuments, models);
            written += bulkAddUnderBudget(indexName, chunk);
        }
        return written;
    }

    private List<ModelEntity> nextChunk(Iterator<ModelEntity> entities) {
        List<ModelEntity> models = new ArrayList<>(CHUNK_SIZE);
        long documents = 0;
        while (models.size() < CHUNK_SIZE && documents < maxSourceDocuments && entities.hasNext()) {
            ModelEntity model = entities.next();
            models.add(model);
            documents += model.documentIds().size();
        }
        return models;
    }

    private List<StructuredEntity> withSourceDocuments(String projectId, boolean hasDocuments,
                                                       List<ModelEntity> models) throws IOException {
        List<ModelEntity> fetchable = new ArrayList<>();
        for (ModelEntity model : models) {
            if (!isOverDocumentCap(model)) {
                fetchable.add(model);
            }
        }
        Map<String, Document> documents = hasDocuments ? sourceDocuments.fetch(projectId, fetchable) : Map.of();
        List<StructuredEntity> entities = new ArrayList<>(models.size());
        for (ModelEntity model : models) {
            entities.add(withSourceDocuments(model, documents));
        }
        return entities;
    }

    private int bulkAddUnderBudget(String indexName, List<StructuredEntity> entities) throws IOException {
        int written = 0;
        List<StructuredEntity> bulk = new ArrayList<>();
        long bulkSize = 0;
        for (StructuredEntity entity : entities) {
            int entityBytes = sizeOf(entity);
            if (entityBytes > bulkBytes && entity.sourceDocuments() != null) {
                entity = entity.withoutSourceDocuments();
                LOGGER.warn(
                        "entity {} found in {} documents is over the {} bytes bulk budget: dropping its source documents",
                        entity.entityId(), entity.documentIds().size(), bulkBytes);
                entityBytes = sizeOf(entity);
            }
            // safe to leave out: the statement store keeps the entity and the next rebuild tries it again
            if (entityBytes > bulkBytes) {
                LOGGER.error(
                        "entity {} is over the {} bytes bulk budget even without its source documents: skipping it",
                        entity.entityId(), bulkBytes);
                continue;
            }
            if (!bulk.isEmpty() && bulkSize + entityBytes > bulkBytes) {
                written += bulkAdd(indexName, bulk);
                bulk = new ArrayList<>();
                bulkSize = 0;
            }
            bulk.add(entity);
            bulkSize += entityBytes;
        }
        return written + bulkAdd(indexName, bulk);
    }

    private int bulkAdd(String indexName, List<StructuredEntity> chunk) throws IOException {
        if (chunk.isEmpty()) {
            return 0;
        }
        if (!indexer.bulkAdd(indexName, chunk)) {
            throw new BulkAddRejected(indexName, chunk.size());
        }
        return chunk.size();
    }

    private boolean isOverDocumentCap(ModelEntity model) {
        return model.documentIds().size() > maxSourceDocuments;
    }

    private static int sizeOf(StructuredEntity entity) throws IOException {
        byte[] json = JsonObjectMapper.getMapper().writeValueAsBytes(entity);
        return json.length;
    }

    private StructuredEntity withSourceDocuments(ModelEntity model, Map<String, Document> documents) {
        if (isOverDocumentCap(model)) {
            LOGGER.warn("entity {} found in {} documents is over the {} documents cap: skipping its source documents",
                        model.id(), model.documentIds().size(), maxSourceDocuments);
            return StructuredEntity.from(model, null);
        }
        List<Document> found = new ArrayList<>();
        for (String documentId : model.documentIds()) {
            Document document = documents.get(documentId);
            if (document != null) {
                found.add(document);
            }
        }
        SourceDocuments sourceDocuments = SourceDocuments.of(found);
        return StructuredEntity.from(model, sourceDocuments);
    }
}
