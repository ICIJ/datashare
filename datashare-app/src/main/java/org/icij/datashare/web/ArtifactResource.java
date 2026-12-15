package org.icij.datashare.web;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import net.codestory.http.Context;
import net.codestory.http.annotations.Get;
import net.codestory.http.annotations.Prefix;
import net.codestory.http.constants.HttpStatus;
import net.codestory.http.payload.Payload;
import org.icij.datashare.Entity;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.cli.DatashareCliOptions;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.artifact.ArtifactReader;
import org.icij.datashare.text.artifact.ArtifactType;
import org.icij.datashare.text.artifact.ManifestRepository;
import org.icij.datashare.text.artifact.ManifestEntry;
import org.icij.datashare.text.artifact.StructureSearch;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import org.icij.datashare.utils.DocumentSourceAccess;
import org.icij.datashare.utils.PayloadFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static java.lang.Boolean.parseBoolean;
import static java.util.Collections.unmodifiableMap;
import static java.util.Optional.ofNullable;
import static org.icij.datashare.text.Document.asDocument;
import static org.icij.datashare.web.errors.ForbiddenException.requireGranted;

/** Serves per-document artifacts from artifactDir, driven by each document's manifest.json.
 *  Derived types (page, structure) are strict-store: only a COMPLETE entry is served, anything
 *  else is a 404. `raw` goes through the same gate as /documents/src, because a root document's
 *  raw entry is EMPTY by design and strict gating would 404 every root document. */
@Singleton
@Prefix("/api")
public class ArtifactResource {
    private static final Logger LOGGER = LoggerFactory.getLogger(ArtifactResource.class);
    // Extensions are fixed by type (convention §71). One ordered map, so adding a format is one
    // edit: its key set is the ?format= whitelist, the disk-probe order and the error-message order.
    private static final String MARKDOWN = "md";
    private static final String XHTML = "xhtml";
    private static final Map<String, String> STRUCTURE_CONTENT_TYPES = structureContentTypes();
    private final Indexer indexer;
    private final PropertiesProvider propertiesProvider;
    private final DocumentSourceAccess sources;
    private final ManifestRepository manifests;

    @Inject
    public ArtifactResource(Indexer indexer, PropertiesProvider propertiesProvider, DocumentSourceAccess sources,
                            ManifestRepository manifests) {
        this.indexer = indexer;
        this.manifests = manifests;
        this.propertiesProvider = propertiesProvider;
        this.sources = sources;
    }

    @Operation(description = "Fetches the number of persisted plain-text pages for a document.",
            parameters = {@Parameter(name = "project", description = "the project id", in = ParameterIn.PATH),
                    @Parameter(name = "id", description = "the document id", in = ParameterIn.PATH),
                    @Parameter(name = "routing", description = "routing key if not a root document",
                            in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "JSON {\"pages\": N}")
    @ApiResponse(responseCode = "403", description = "forbidden if the user doesn't have access to the project")
    @ApiResponse(responseCode = "404",
            description = "if the document, artifactDir, or a complete page artifact is not found")
    @Get("/:project/artifacts/page/:id?routing=:routing")
    public Payload pageManifest(final String project, final String id, final String routing,
                                final Context context) throws IOException {
        requireGranted(context, project);
        return manifest(project, id, routing, ArtifactType.PAGE, List.of());
    }

    @Operation(description = "Fetches one persisted plain-text page of a document.",
            parameters = {@Parameter(name = "project", description = "the project id", in = ParameterIn.PATH),
                    @Parameter(name = "id", description = "the document id", in = ParameterIn.PATH),
                    @Parameter(name = "page", description = "1-based page number", in = ParameterIn.PATH),
                    @Parameter(name = "routing", description = "routing key if not a root document",
                            in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "the page as text/plain")
    @ApiResponse(responseCode = "403", description = "forbidden if the user doesn't have access to the project")
    @ApiResponse(responseCode = "404", description = "if the document, the artifact, or the page is not found")
    @Get("/:project/artifacts/page/:id/:page?routing=:routing")
    public Payload pageContent(final String project, final String id, final String page, final String routing,
                               final Context context) throws IOException {
        requireGranted(context, project);
        return payload(project, id, page, routing, ArtifactType.PAGE, "txt", "text/plain;charset=UTF-8");
    }

    @Operation(description = "Fetches the number of structure pages for a document and the formats available on disk.",
            parameters = {@Parameter(name = "project", description = "the project id", in = ParameterIn.PATH),
                    @Parameter(name = "id", description = "the document id", in = ParameterIn.PATH),
                    @Parameter(name = "routing", description = "routing key if not a root document",
                            in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "JSON {\"pages\": N, \"formats\": [\"md\", \"xhtml\"]}")
    @ApiResponse(responseCode = "403", description = "forbidden if the user doesn't have access to the project")
    @ApiResponse(responseCode = "404",
            description = "if the document, artifactDir, or a complete structure artifact is not found")
    @Get("/:project/artifacts/structure/:id?routing=:routing")
    public Payload structureManifest(final String project, final String id, final String routing,
                                     final Context context) throws IOException {
        requireGranted(context, project);
        return manifest(project, id, routing, ArtifactType.STRUCTURE, STRUCTURE_CONTENT_TYPES.keySet());
    }

    @Operation(description = "Fetches one structure page of a document, as Markdown (default) or XHTML.",
            parameters = {@Parameter(name = "project", description = "the project id", in = ParameterIn.PATH),
                    @Parameter(name = "id", description = "the document id", in = ParameterIn.PATH),
                    @Parameter(name = "page", description = "1-based page number", in = ParameterIn.PATH),
                    @Parameter(name = "routing", description = "routing key if not a root document",
                            in = ParameterIn.QUERY),
                    @Parameter(name = "format", description = "md (default) or xhtml", in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "the page as text/markdown or application/xhtml+xml")
    @ApiResponse(responseCode = "400", description = "if format is not one of md, xhtml")
    @ApiResponse(responseCode = "403", description = "forbidden if the user doesn't have access to the project")
    @ApiResponse(responseCode = "404",
            description = "if the document, the artifact, the page, or that format is not found")
    @Get("/:project/artifacts/structure/:id/:page?routing=:routing&format=:format")
    public Payload structurePage(final String project, final String id, final String page, final String routing,
                                 final String format, final Context context) throws IOException {
        // Membership gates before format validation, same as every other route here: a non-member
        // must see 403 regardless of what else is wrong with the request.
        requireGranted(context, project);
        String extension = structureExtension(format);
        if (extension == null) {
            // A bad format is a request error: 404 on this route means "no such page".
            return unsupportedFormat(format);
        }
        Payload payload = payload(project, id, page, routing, ArtifactType.STRUCTURE, extension,
                                  STRUCTURE_CONTENT_TYPES.get(extension));
        // The on-disk XHTML is written pre-sanitized by the structure producer; this is the serving
        // side's defense in depth for a payload written by another producer.
        return XHTML.equals(extension) ? payload.withHeader("Content-Security-Policy", "default-src 'none'; sandbox") :
               payload;
    }

    @Operation(description = "Counts a query's occurrences in a document's Markdown structure pages, per page. " +
                             "Markdown only: the XHTML the page route serves is markup, so counting over it reports tag " +
                             "names, class names and link targets as occurrences of the user's term. Counts the document's " +
                             "original language: structure pages are rendered from the source bytes, so unlike " +
                             "/documents/searchContent this route has no targetLanguage and never counts a translation.",
            parameters = {@Parameter(name = "project", description = "the project id", in = ParameterIn.PATH),
                    @Parameter(name = "id", description = "the document id", in = ParameterIn.PATH),
                    @Parameter(name = "query", description = "the term to count, matched literally",
                            in = ParameterIn.QUERY),
                    @Parameter(name = "routing", description = "routing key if not a root document",
                            in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "JSON {\"count\": N, \"pages\": P, \"scanned\": S, " +
                                                     "\"hits\": [{\"page\": P, \"count\": N}]}. scanned below pages means the artifact lost pages " +
                                                     "between its manifest and disk, so the counts are a floor rather than a total.")
    @ApiResponse(responseCode = "400", description = "if the query is blank")
    @ApiResponse(responseCode = "403", description = "forbidden if the user doesn't have access to the project")
    @ApiResponse(responseCode = "404", description = "if the document, the artifact, or its markdown is not found")
    // The verb before the id, as /documents/searchContent/:id has it, so this cannot collide with the
    // :page route. Under that route's shape it would win only on a tie-break: fluent-http's UriParser
    // orders on the count of :params across the whole pattern, query string included, and both hold
    // five. A sixth would sort this second, :page would match "search", and every search would 404.
    //
    // Past the four-parameter limit, as every route here is: fluent-http binds the URL template's
    // params positionally, so the count is set by the URL and not by this signature. Bundling them
    // would only move the binding problem into a factory.
    @Get("/:project/artifacts/structure/search/:id?query=:query&routing=:routing")
    public Payload structureSearch(final String project, final String id, final String query, final String routing,
                                   final Context context) throws IOException {
        requireGranted(context, project);
        if (query == null || query.isBlank()) {
            // Not the 404 /documents/searchContent gives an empty query: a missing parameter is a
            // malformed request, and a whitespace query would scan every page to match every space.
            return PayloadFormatter.error("a non-blank query is required", HttpStatus.BAD_REQUEST);
        }
        return search(project, id, routing, query);
    }

    @Operation(
            description = "Fetches a document's raw (embedded or source) bytes. Same access rules as /documents/src: project membership, the project's download restriction, and the root-document size limit.",
            parameters = {@Parameter(name = "project", description = "the project id", in = ParameterIn.PATH),
                    @Parameter(name = "id", description = "the document id", in = ParameterIn.PATH),
                    @Parameter(name = "routing", description = "routing key if not a root document",
                            in = ParameterIn.QUERY),
                    @Parameter(name = "inline", description = "if true, serve without the attachment disposition",
                            in = ParameterIn.QUERY)})
    @ApiResponse(responseCode = "200", description = "the raw bytes, with the document's content type")
    @ApiResponse(responseCode = "403",
            description = "forbidden if the user doesn't have access to the project or downloads are restricted")
    @ApiResponse(responseCode = "404", description = "if no document is found or its bytes cannot be read")
    @ApiResponse(responseCode = "413",
            description = "if the root document is too large and no raw artifact is cached for this embedded document")
    @Get("/:project/artifacts/raw/:id?routing=:routing&inline=:inline")
    public Payload raw(final String project, final String id, final String routing, final String inline,
                       final Context context) {
        boolean serveInline = parseBoolean(inline);
        return sources.gated(project, id, routing, context,
                             document -> sources.source(document, project, serveInline, false));
    }

    // Built per request because artifactDir is read from the properties on each one; the reader holds no
    // other state. Call after docId() has confirmed artifactDir is set.
    private ArtifactReader reader() {
        return new ArtifactReader(manifests,
                                  Path.of(propertiesProvider.get(DatashareCliOptions.ARTIFACT_DIR_OPT).orElseThrow()));
    }

    // Resolves the id of an existing document (the key of its artifact dir), for a route that has already
    // checked project membership. Returns null when the document is unknown or artifactDir is unset
    // (both 404). The document is always resolved through the indexer first, so a URL cannot probe
    // arbitrary digests or another project's data.
    private String docId(final String project, final String id, final String routing) {
        String root = ofNullable(routing).orElse(id);
        Entity entity = indexer.get(project, id, root, List.of("content", "content_translated"));
        Document document = asDocument(entity);
        if (document == null) {
            return null;
        }
        Optional<String> artifactDir = propertiesProvider.get(DatashareCliOptions.ARTIFACT_DIR_OPT);
        if (artifactDir.isEmpty()) {
            // Without artifactDir every artifact route answers 404 for every document, which reads
            // exactly like "this document has no artifacts": say so once per request instead.
            LOGGER.warn("{} is unset, so no artifact can be served for document {} of project {}",
                        DatashareCliOptions.ARTIFACT_DIR_OPT, id, project);
            return null;
        }
        return document.getId();
    }

    private static Map<String, String> structureContentTypes() {
        Map<String, String> contentTypes = new LinkedHashMap<>();
        contentTypes.put(MARKDOWN, "text/markdown;charset=UTF-8");
        contentTypes.put(XHTML, "application/xhtml+xml;charset=UTF-8");
        return unmodifiableMap(contentTypes);
    }

    // The extension a ?format= value asks for, defaulted, or null when it is not one this resource
    // serves. The page route's whitelist alone: the search route takes no ?format= and counts the
    // Markdown deliberately, since counting over the XHTML would report tag names, class names and
    // link targets as occurrences of the user's term (see structureSearch).
    private static String structureExtension(final String format) {
        String extension = ofNullable(format).filter(value -> !value.isBlank()).orElse(MARKDOWN);
        return STRUCTURE_CONTENT_TYPES.containsKey(extension) ? extension : null;
    }

    private static Payload unsupportedFormat(final String format) {
        return PayloadFormatter.error("unsupported format '" + format + "'; supported formats: " +
                                      String.join(", ", STRUCTURE_CONTENT_TYPES.keySet()), HttpStatus.BAD_REQUEST);
    }

    private Payload manifest(final String project, final String id, final String routing, final ArtifactType type,
                             final Collection<String> formats) throws IOException {
        String docId = docId(project, id, routing);
        if (docId == null) {
            return Payload.notFound();
        }
        ArtifactReader reader = reader();
        ManifestEntry entry = reader.servableEntry(project, docId, type);
        Integer pages = entry == null ? null : reader.servableTotal(project, docId, type, entry);
        if (pages == null) {
            return Payload.notFound();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pages", pages);
        if (!formats.isEmpty()) {
            body.put("formats", reader.formats(project, docId, type, entry, formats));
        }
        return PayloadFormatter.json(body);
    }

    private Payload payload(final String project, final String id, final String page, final String routing,
                            final ArtifactType type, final String extension, final String contentType) throws
            IOException {
        String docId = docId(project, id, routing);
        if (docId == null) {
            return Payload.notFound();
        }
        ArtifactReader reader = reader();
        ManifestEntry entry = reader.servableEntry(project, docId, type);
        if (entry == null) {
            return Payload.notFound();
        }
        byte[] bytes = reader.page(project, docId, type, entry, parsePageNumber(page), extension);
        if (bytes == null) {
            return Payload.notFound();
        }
        // Every artifact payload is text derived from an ingested document, served from this origin:
        // a browser that sniffs its way to another type could execute a malicious document.
        return new Payload(contentType, bytes).withHeader("X-Content-Type-Options", "nosniff");
    }

    // Same (project, id, routing) shape as manifest() and payload(), so all three routes read alike.
    private Payload search(final String project, final String id, final String routing, final String query) throws
            IOException {
        String docId = docId(project, id, routing);
        if (docId == null) {
            return Payload.notFound();
        }
        StructureSearch.Hits hits = new StructureSearch(reader(), project, docId, MARKDOWN).search(query);
        return hits == null ? Payload.notFound() : PayloadFormatter.json(hits);
    }

    private static int parsePageNumber(String page) {
        try {
            return Integer.parseInt(page);
        } catch (NumberFormatException notANumber) {
            // 0 is out of range for the reader, so a non-numeric page shares the out-of-range 404.
            return 0;
        }
    }
}
