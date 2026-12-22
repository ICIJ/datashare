package org.icij.datashare.text.artifact;

import org.apache.tika.exception.TikaConfigException;
import org.apache.tika.exception.TikaException;
import org.apache.tika.exception.TikaMemoryLimitException;
import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import java.io.IOException;
import java.nio.file.Path;
import org.icij.datashare.utils.AtomicDirectorySwap;
import org.xml.sax.SAXException;

public abstract class AbstractArtifact implements Artifact {
    // The message AutoDetectParser gives a SecureContentHandler refusal (see isZipBombGuard).
    private static final String ZIP_BOMB_MESSAGE = "Zip bomb detected!";
    private final ArtifactType type;

    protected AbstractArtifact(ArtifactType type) {
        this.type = type;
    }

    @Override
    public final ArtifactType type() {
        return type;
    }

    @Override
    public final ManifestEntry produce(ArtifactContext context) throws ArtifactException {
        try {
            return extract(context);
        } catch (ArtifactConfigurationException fatal) {
            // Unchecked: the catch-all below would demote it to a per-document failure and drain the queue.
            throw fatal;
        } catch (UnreadableContentException unreadable) {
            // Recorded as processed with no payload, so the payload goes too.
            discardPayload(context.docArtifactDir());
            throw unreadable;
        } catch (ArtifactException alreadyClassified) {
            throw alreadyClassified;
        } catch (IOException failure) {
            throw classify(context, failure);
        }
    }

    /** Write the payload under context.docArtifactDir() and return the entry to record. */
    protected abstract ManifestEntry extract(ArtifactContext context) throws IOException, ArtifactException;

    /** Use {@code !exists}, not {@code notExists}: a path the filesystem will not answer for counts as absent. */
    protected abstract boolean payloadMissing(Path docArtifactDir, ManifestEntry entry);

    /** How an unclassified failure is reported: retryable unless a subclass knows better. */
    protected ArtifactException classify(ArtifactContext context, Exception failure) {
        return new ArtifactException(type.token() + " extraction failed for " + context.document().getId(), failure);
    }

    /** EMPTY advertises no payload (a root's raw source is the on-disk original), so it is never missing. */
    @Override
    public final boolean isPayloadMissing(Path docArtifactDir, ManifestEntry entry) {
        return entry.status() != ManifestEntryStatus.EMPTY && payloadMissing(docArtifactDir, entry);
    }

    /** The payload is regenerable, and one the manifest does not account for is still served by readers. */
    protected void discardPayload(Path docArtifactDir) {
        AtomicDirectorySwap.discard(ArtifactPath.payloadDir(docArtifactDir, type));
    }

    // Tika raises its limits and zip-bomb guard as the same TikaException unreadable content raises.
    static boolean isRetryable(Throwable failure) {
        return failure instanceof TikaMemoryLimitException || isZipBombGuard(failure);
    }

    /** The cause that makes {@code failure} content no parser can read, or null when another run is worth it.
     *  Read off the cause chain, since each producer wraps its parse failure differently. */
    static Throwable unreadableCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TikaConfigException) {
                return null;
            }
            if (cause instanceof TikaException || cause instanceof SAXException) {
                return isRetryable(cause) ? null : cause;
            }
        }
        return null;
    }

    // Tika converts its private SecureSAXException into a plain TikaException: only the message is left.
    private static boolean isZipBombGuard(Throwable failure) {
        return failure instanceof TikaException && ZIP_BOMB_MESSAGE.equals(failure.getMessage());
    }
}
