package org.icij.datashare.text.artifact;

import org.icij.datashare.text.Document;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/** A derived representation of a document, produced alongside it and stored under its artifact dir.
 *  Implementations write payload files only and MUST NOT touch manifest.json. */
public interface Artifact {
    /** The declared type of this artifact, from datashare's known-types vocabulary. Its
     *  {@link ArtifactType#token()} is both the --artifacts selector token AND the manifest key. */
    ArtifactType type();

    /** The config-only fingerprint of this run (e.g. {"type":..,"version":..}) compared by value
     *  for skip-if-current. MUST NOT include data (document ids, batch, queries): the same doc
     *  processed with the same config in two different batches must compare equal. Keep it compact
     *  (mirrors datashare-python TaskArgs.as_manifest_task_input). */
    Map<String, Object> fingerprint();

    /** The fingerprint to compare and to record for one document: {@link #fingerprint()} unless the
     *  payload also depends on something the document carries (the OCR that was applied to it, say).
     *  Still config, not data: an override MUST return the same value for a given document and run
     *  config, so the same doc in two different batches compares equal. */
    default Map<String, Object> fingerprint(Document document) {
        return fingerprint();
    }

    /** Whether the payload {@code entry} advertises is gone from under {@code docArtifactDir}, which makes
     *  a recorded entry untrustworthy. The artifact answers because only it knows what a complete payload
     *  is; it never reads the manifest to do so. */
    boolean isPayloadMissing(Path docArtifactDir, ManifestEntry entry);

    /** The entry for a payload another stage already wrote while it was doing its own work (INDEX spools raw
     *  bytes during its parse), or empty when this artifact cannot be described without producing it. Lets
     *  {@link ArtifactProducer#recordWritten} record it without extracting again. */
    default Optional<ManifestEntry> entryForWrittenPayload(Document document) {
        return Optional.empty();
    }

    ManifestEntry produce(ArtifactContext context) throws ArtifactException;
}
