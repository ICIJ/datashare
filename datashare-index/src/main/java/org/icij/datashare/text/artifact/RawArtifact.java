package org.icij.datashare.text.artifact;

import org.icij.datashare.text.Document;
import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import org.apache.tika.exception.TikaException;
import org.xml.sax.SAXException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/** The raw/source-bytes artifact. extract-lib still writes the raw/raw.json bytes via
 *  SourceExtractor.extractEmbeddedSources; this class orchestrates that and records the entry. */
public class RawArtifact extends AbstractArtifact {
    private static final ArtifactType TYPE = ArtifactType.RAW;
    // Bump this when the raw extraction logic changes, so already-cached entries are
    // recognised as stale (skip-if-current compares the whole task input by value).
    private static final int VERSION = 1;

    public RawArtifact() {
        super(TYPE);
    }

    @Override
    public Map<String, Object> fingerprint() {
        return TYPE.fingerprint(VERSION);
    }

    @Override
    protected ManifestEntry extract(ArtifactContext context) throws ArtifactException {
        Document document = context.document();
        ManifestEntry entry = entryFor(document);
        try {
            // extract-lib writes the raw/raw.json bytes for the embedded subtree as a side effect.
            context.sources().extractEmbeddedSources(context.project(), document);
        } catch (IOException | TikaException | SAXException extractionFailure) {
            // The walk writes as it goes, so it can fail further along the root's tree with this
            // document's own bytes already written: those bytes are the artifact, and classifying
            // another node's failure onto this one records "no payload" over a payload that is there,
            // permanently. A root advertises no payload of its own, so nothing on disk answers for it.
            if (document.isRootDocument() || isPayloadMissing(context.docArtifactDir(), entry)) {
                throw classify(context, extractionFailure);
            }
            return entry;
        }
        // extractAll can return normally without ever writing THIS polled document's bytes: a parse
        // failure the resilient parser swallows, a mid-walk abort, an OCR-off image... A silent miss
        // must fail loudly (nbFailed, re-runnable) instead of being recorded as produced.
        if (isPayloadMissing(context.docArtifactDir(), entry)) {
            throw new ArtifactException("raw extraction produced no bytes for " + document.getId(), null);
        }
        return entry;
    }

    // Both or neither: SourceExtractor serves the cache only when both are readable, so a pair
    // half written by a JVM death is unservable.
    @Override
    protected boolean payloadMissing(Path docArtifactDir, ManifestEntry entry) {
        return !Files.exists(docArtifactDir.resolve(ArtifactPath.RAW_FILE)) ||
               !Files.exists(docArtifactDir.resolve(ArtifactPath.RAW_SIDECAR_FILE));
    }

    // Nothing to discard: the raw pair is the on-disk cache SourceExtractor serves, not this run's output.
    @Override
    protected void discardPayload(Path docArtifactDir) {
    }

    @Override
    protected ArtifactException classify(ArtifactContext context, Exception failure) {
        Throwable unreadable = unreadableCause(failure);
        return unreadable != null ? new UnreadableContentException(context.document().getId(), unreadable) :
               super.classify(context, failure);
    }

    /** Build the raw manifest entry for an already-extracted document, without touching the
     *  filesystem. Shared by produce() and ArtifactProducer#recordWritten at INDEX time so both stages emit
     *  the same entry. A root's source is the on-disk original (no payload here), so it records
     *  an empty entry; an embedded node records its single-file payload. Root means what
     *  {@link Document#isRootDocument()} means, so a document whose labels disagree is not recorded as
     *  processed-with-no-payload while {@code SourceExtractor} reads it down the embedded path. */
    @Override
    public Optional<ManifestEntry> entryForWrittenPayload(Document document) {
        return Optional.of(entryFor(document));
    }

    public ManifestEntry entryFor(Document document) {
        if (document.isRootDocument()) {
            return ManifestEntry.empty(fingerprint());
        }
        return ManifestEntry.singleFile(fingerprint(), document.getContentType(), document.getName());
    }
}
