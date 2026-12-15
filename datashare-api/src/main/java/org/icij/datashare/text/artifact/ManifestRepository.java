package org.icij.datashare.text.artifact;

import java.io.IOException;

/** Reads/writes a document's manifest.json, keyed by project and document id. A process-wide service: it
 *  holds no project. Persistence-layer contract: implementations own concurrency and atomicity. Kept in
 *  datashare-api so alternative backends (e.g. a DB) can implement it without depending on
 *  datashare-index. */
public interface ManifestRepository {
    ManifestEntry get(String projectId, String docId, String type) throws IOException;

    void put(String projectId, String docId, String type, ManifestEntry entry) throws IOException;

    /** Whether the payload an entry advertises is absent from the store, which is what makes a recorded
     *  entry untrustworthy. Lives here because only the repository knows where the payload is. */
    boolean isPayloadMissing(String projectId, String docId, ArtifactType type, ManifestEntry entry);
}
