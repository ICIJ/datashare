package org.icij.datashare.text.artifact;

import java.io.IOException;

/** Reads/writes a document's manifest.json, keyed by document id within the project the repository was
 *  built for. Persistence-layer contract: implementations own concurrency and atomicity. Kept in
 *  datashare-api so alternative backends (e.g. a DB) can implement it without depending on
 *  datashare-index. */
public interface ManifestRepository {
    ManifestEntry get(String docId, String type) throws IOException;

    void put(String docId, String type, ManifestEntry entry) throws IOException;
}
