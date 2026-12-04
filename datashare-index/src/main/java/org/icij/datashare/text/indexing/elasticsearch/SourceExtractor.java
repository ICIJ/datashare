package org.icij.datashare.text.indexing.elasticsearch;

import org.apache.tika.exception.TikaException;
import org.apache.tika.parser.DigestingParser;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.parser.digestutils.CommonsDigester;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.cli.DatashareCliOptions;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Hasher;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.nlp.DocumentMetadataConstants;
import org.icij.extract.cleaner.MetadataCleaner;
import org.icij.extract.document.DigestIdentifier;
import org.icij.extract.document.DocumentFactory;
import org.icij.extract.document.Identifier;
import org.icij.extract.document.TikaDocument;
import org.icij.extract.document.TikaDocumentSource;
import org.icij.extract.extractor.EmbeddedDocumentExtractor;
import org.icij.extract.extractor.EmbeddedDocumentExtractor.ContentNotFoundException;
import org.icij.extract.extractor.UpdatableDigester;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.SAXException;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import static org.icij.datashare.PropertiesProvider.DEFAULT_PROJECT_OPT;

public class SourceExtractor {
    Logger LOGGER = LoggerFactory.getLogger(SourceExtractor.class);
    private final PropertiesProvider propertiesProvider;
    private final boolean filterMetadata;
    private final MetadataCleaner metadataCleaner = new MetadataCleaner();

    public SourceExtractor(PropertiesProvider propertiesProvider) {
        this(propertiesProvider, false);
    }

    public SourceExtractor(PropertiesProvider propertiesProvider, boolean filterMetadata) {
        this.propertiesProvider = propertiesProvider;
        this.filterMetadata = filterMetadata;
    }

    public InputStream getSource(final Document document) throws FileNotFoundException {
        return getSource(document.getProject(), document);
    }

    // isRootDocument() is where the rootId and the extraction level are required to agree, so a document
    // whose labels disagree takes the embedded path below and fails loudly rather than having a whole
    // container's bytes cached under its digest and stamped complete (see Document#isRootDocument).
    public InputStream getSource(final Project project, final Document document) throws FileNotFoundException {
        if (document.isRootDocument()) {
            if (filterMetadata) {
                try {
                    return new ByteArrayInputStream(
                            metadataCleaner.clean(new FileInputStream(document.getPath().toFile())).getContent());
                } catch (IOException e) {
                    throw new ExtractException("content cleaner error ", e);
                }
            } else {
                // TikaInputStream, not a plain FileInputStream: a stream Tika cannot map back to a path is
                // spooled to java.io.tmpdir in full by every parser that needs random access (PDF, OOXML,
                // PST/OST), so a multi-GB root means a multi-GB temp write per document per worker.
                return openForTika(document.getPath());
            }
        } else {
            LOGGER.info(
                    "Extracting embedded document " + Identifier.shorten(document.getId(), 4) + " from root document " +
                    document.getPath());
            return getEmbeddedSource(project, document);
        }
    }

    // FileNotFoundException for any open failure, as the FileInputStream this replaced threw, so the
    // callers mapping it to a 404 keep behaving as they did.
    private static InputStream openForTika(Path path) throws FileNotFoundException {
        try {
            return TikaInputStream.get(path);
        } catch (IOException openFailure) {
            FileNotFoundException notFound = new FileNotFoundException(path.toString());
            notFound.initCause(openFailure);
            throw notFound;
        }
    }

    public InputStream getEmbeddedSource(final Project project, final Document document) {
        Hasher hasher = Hasher.valueOf(document.getId().length());
        boolean useOcr = useOcr(document);
        int i = 0;
        List<DigestingParser.Digester> digesters = buildDigesters(project, document);
        Throwable lastFailure = null;

        // Try each digester to find embedded doc and ensure we
        // used every available digesters to find it.
        for (DigestingParser.Digester digester : digesters) {
            Identifier identifier = new DigestIdentifier(hasher.toString(), Charset.defaultCharset());
            String tikaVersionField = document.getField(DocumentMetadataConstants.TIKA_VERSION);
            String tikaVersion = (String) document.getMetadata().get(tikaVersionField);
            TikaDocument rootDocument =
                    new DocumentFactory().withIdentifier(identifier).create(document.getPath(), tikaVersion);

            try {
                EmbeddedDocumentExtractor embeddedExtractor =
                        new EmbeddedDocumentExtractor(digester, hasher.toString(), getArtifactPath(project), useOcr);
                TikaDocumentSource source = embeddedExtractor.extract(rootDocument, document.getId());
                InputStream inputStream = source.get();
                if (filterMetadata) {
                    return new ByteArrayInputStream(metadataCleaner.clean(inputStream).getContent());
                }
                return inputStream;
            } catch (RuntimeException | SAXException | TikaException | IOException ex) {
                lastFailure = ex;
                LOGGER.debug(
                        "Extract attempt {}/{} for embedded document {}/{} failed (algorithm={}, digester={}, project={})",
                        ++i, digesters.size(), document.getId(), document.getRootDocument(), hasher,
                        digester.getClass().getSimpleName(), document.getProject(), ex);
            }
        }

        // Every digester failed: this is expected to degrade to a 404 (ContentNotFoundException)
        // even when the last failure was a genuine runtime defect (not just "not found"), so log
        // it loudly here (once, with the real cause) instead of leaving it invisible at DEBUG.
        if (lastFailure != null) {
            String digesterNames = digesters.stream().map(digester -> digester.getClass().getSimpleName())
                                            .collect(Collectors.joining(","));
            LOGGER.warn(
                    "could not extract embedded document {} from root {} in project {} after trying {} digester scheme(s) ({}); last failure: {}",
                    document.getId(), document.getRootDocument(), document.getProject(), digesters.size(),
                    digesterNames, lastFailure.toString(), lastFailure);
        }
        throw new ContentNotFoundException(document.getRootDocument(), document.getId());
    }

    // Builds the ordered list of digesters getEmbeddedSource() tries to locate an embedded
    // document: no-project digester, project-scoped digester and, only when the extra
    // "legacy" conditions hold, the defaultProject-keyed digester kept for retro-compatibility.
    // Package-private so it can be unit tested without driving a real Tika extraction.
    List<DigestingParser.Digester> buildDigesters(final Project project, final Document document) {
        Hasher hasher = Hasher.valueOf(document.getId().length());
        List<DigestingParser.Digester> digesters = new ArrayList<>();
        // Digester without the project name
        digesters.add(new CommonsDigester(20 * 1024 * 1024, hasher.toStringWithoutDash()));
        // Digester with the project name
        digesters.add(new UpdatableDigester(project.getId(), hasher.toString()));
        // Digester with the project name set on "defaultProject" for retro-compatibility
        if (mightUseLegacyDigester(document)) {
            digesters.add(new UpdatableDigester(getDefaultProject(), hasher.toString()));
        }
        return digesters;
    }

    public TikaDocument extractEmbeddedSources(final Project project, Document document) throws TikaException,
            IOException, SAXException {
        Hasher hasher = Hasher.valueOf(document.getId().length());
        // Must stay consistent with the read path's primary digesters (see buildDigesters/
        // getEmbeddedSource): under a stable config this digester is always one of the two
        // non-legacy digesters tried on read, so ids written here are always resolvable.
        // If noDigestProject/project config drifts between artifact-write time and download
        // time, the written cache key won't match the indexed id anymore, but downloads still
        // succeed via getEmbeddedSource's multi-digester fallback (incl. the legacy digester)
        // and EmbeddedDocumentExtractor's live-parse fallback on a cache miss - drift only
        // costs a wasted cache entry + re-parse, it doesn't lose the content.
        DigestingParser.Digester digester = writeDigester(project, hasher);

        Identifier identifier = new DigestIdentifier(hasher.toString(), Charset.defaultCharset());
        TikaDocument tikaDocument = new DocumentFactory().withIdentifier(identifier).create(document.getPath());
        EmbeddedDocumentExtractor embeddedExtractor =
                new EmbeddedDocumentExtractor(digester, hasher.toString(), getArtifactPath(project), useOcr(document));
        embeddedExtractor.extractAll(tikaDocument);
        return tikaDocument;
    }

    /**
     * Walks the root of {@code embedded} once per digester until every id in {@code ids} is visited, so an
     * embed indexed under another digester configuration is still found. Visits only those ids, each once.
     */
    public void forEachEmbed(final Project project, final Document embedded, final Set<String> ids,
                             final BiConsumer<String, Path> visitor) throws TikaException, IOException, SAXException {
        List<DigestingParser.Digester> builtDigesters = buildDigesters(project, embedded);
        List<DigestingParser.Digester> digesters = configuredDigesterFirst(builtDigesters);
        Set<String> missing = new HashSet<>(ids);
        BiConsumer<String, Path> missingOnly = (id, bytes) -> visitIfMissing(missing, id, bytes, visitor);
        for (DigestingParser.Digester digester : digesters) {
            if (missing.isEmpty()) {
                return;
            }
            walkRoot(embedded, digester, missingOnly);
        }
    }

    // buildDigesters puts the no-project digester first. The configured one goes first instead: the other ones only
    // match embeds indexed under another configuration.
    private List<DigestingParser.Digester> configuredDigesterFirst(List<DigestingParser.Digester> digesters) {
        if (!noDigestProject()) {
            Collections.swap(digesters, 0, 1);
        }
        return digesters;
    }

    private static void visitIfMissing(Set<String> missing, String id, Path bytes, BiConsumer<String, Path> visitor) {
        if (missing.remove(id)) {
            visitor.accept(id, bytes);
        }
    }

    private void walkRoot(Document embedded, DigestingParser.Digester digester, BiConsumer<String, Path> visitor) throws
            TikaException, IOException, SAXException {
        Hasher hasher = Hasher.valueOf(embedded.getId().length());
        TikaDocument rootDocument = rootTikaDocument(embedded, hasher);
        EmbeddedDocumentExtractor embeddedExtractor =
                new EmbeddedDocumentExtractor(digester, hasher.toString(), null, useOcr(embedded));
        embeddedExtractor.forEachEmbed(rootDocument, visitor);
    }

    private static TikaDocument rootTikaDocument(Document embedded, Hasher hasher) {
        Identifier identifier = new DigestIdentifier(hasher.toString(), Charset.defaultCharset());
        String tikaVersionField = embedded.getField(DocumentMetadataConstants.TIKA_VERSION);
        String tikaVersion = (String) embedded.getMetadata().get(tikaVersionField);
        DocumentFactory documentFactory = new DocumentFactory().withIdentifier(identifier);
        return documentFactory.create(embedded.getPath(), tikaVersion);
    }

    private DigestingParser.Digester writeDigester(final Project project, final Hasher hasher) {
        if (noDigestProject()) {
            return new CommonsDigester(20 * 1024 * 1024, hasher.toStringWithoutDash());
        }
        return new UpdatableDigester(project.getId(), hasher.toString());
    }

    // Embedded documents produced by the OCR pipeline (e.g. inline images extracted from PDFs)
    // only exist when extraction runs with OCR enabled. Re-extracting with OCR off never
    // regenerates them, so their digest is never matched (on demand) and they are never written
    // to the artifact cache (when pre-caching). Mirror the OCR-awareness the pages endpoints
    // already use (DocumentResource#getOcrParser) and enable OCR when the document was originally
    // produced by an OCR parser.
    private static boolean useOcr(Document document) {
        return document.getOcrParser() != null;
    }

    public boolean hasCachedEmbeddedSource(final Project project, final Document document) {
        return cachedEmbeddedSourceLength(project, document) > 0;
    }

    /** Byte count of the cached raw artifact for an embedded document, or -1 when there is no
     *  usable cache entry. extract-lib writes the raw payload uncompressed, so this is exactly
     *  the number of bytes a cache-hit read serves. */
    public long cachedEmbeddedSourceLength(final Project project, final Document document) {
        Optional<Path> rawPayload = cachedEmbeddedSourcePath(project, document);
        return rawPayload.map(payload -> payload.toFile().length()).orElse(-1L);
    }

    /** The cached raw payload of an embedded document, empty when there is no usable cache entry. */
    public Optional<Path> cachedEmbeddedSourcePath(final Project project, final Document document) {
        Path artifactPath = getArtifactPath(project);
        if (artifactPath == null) {
            return Optional.empty();
        }
        Path documentArtifactDir = ArtifactPath.dir(artifactPath, document.getId());
        Path rawPayload = documentArtifactDir.resolve(ArtifactPath.RAW_FILE);
        Path rawSidecar = documentArtifactDir.resolve(ArtifactPath.RAW_SIDECAR_FILE);
        // Readable, not merely present: the files are written 0600 by whichever process produced
        // them, and an unreadable artifact sends extract-lib back to a live parse of the root.
        if (!Files.isReadable(rawPayload) || !Files.isReadable(rawSidecar)) {
            return Optional.empty();
        }
        // Non-empty too: extract-lib records a zero-byte payload for embeds whose bytes it could
        // not read, and serving those as a cache hit would return an empty 200 where the size
        // limit used to return 413.
        boolean isEmpty = rawPayload.toFile().length() == 0;
        return isEmpty ? Optional.empty() : Optional.of(rawPayload);
    }

    private Path getArtifactPath(Project project) {
        return propertiesProvider.get(DatashareCliOptions.ARTIFACT_DIR_OPT)
                                 .map(dir -> ArtifactPath.projectRoot(Path.of(dir), project.name)).orElse(null);
    }

    private boolean noDigestProject() {
        return Boolean.parseBoolean(propertiesProvider.get(DatashareCliOptions.NO_DIGEST_PROJECT_OPT).orElse("true"));
    }

    private boolean mightUseLegacyDigester(Document document) {
        return document.getExtractionLevel() > 0 && !document.getProject().name.equals(getDefaultProject());
    }

    private String getDefaultProject() {
        return this.propertiesProvider.get(DEFAULT_PROJECT_OPT).orElse("local-datashare");
    }
}