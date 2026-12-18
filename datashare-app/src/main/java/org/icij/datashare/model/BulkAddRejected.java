package org.icij.datashare.model;

import java.io.IOException;

/** Elasticsearch refused a bulk write while rebuilding an entities index, so the index is incomplete. */
public class BulkAddRejected extends IOException {
    public final String indexName;
    public final int entityCount;

    public BulkAddRejected(String indexName, int entityCount) {
        super("bulk add rejected in %s for a chunk of %d entities".formatted(indexName, entityCount));
        this.indexName = indexName;
        this.entityCount = entityCount;
    }
}
