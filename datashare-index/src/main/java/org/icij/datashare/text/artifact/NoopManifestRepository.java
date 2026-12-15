package org.icij.datashare.text.artifact;

/** Stands in when no artifactDir is configured: nothing is stored, so nothing is ever found. Stages that
 *  cannot work without a directory (ARTIFACT, INDEX with --artifacts) still fail on their own options
 *  check; this only keeps the optional writers from needing a null check. */
public class NoopManifestRepository implements ManifestRepository {
    @Override
    public ManifestEntry get(String projectId, String docId, String type) {
        return null;
    }

    /** True: nothing is stored, so nothing is ever present. */
    @Override
    public boolean isPayloadMissing(String projectId, String docId, ArtifactType type, ManifestEntry entry) {
        return true;
    }

    @Override
    public void put(String projectId, String docId, String type, ManifestEntry entry) {
    }
}
