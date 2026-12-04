package org.icij.datashare.text.indexing.elasticsearch;

import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_OCR_MIN_CONFIDENCE;

import co.elastic.clients.elasticsearch._types.Refresh;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.parser.DigestingParser;
import org.apache.tika.parser.digestutils.CommonsDigester;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.test.ElasticsearchRule;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.DocumentBuilder;
import org.icij.datashare.text.Hasher;
import org.icij.datashare.text.Language;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.extract.document.DocumentFactory;
import org.icij.extract.document.EmbeddedTikaDocument;
import org.icij.extract.document.TikaDocument;
import org.icij.extract.extractor.EmbeddedDocumentExtractor;
import org.icij.extract.extractor.Extractor;
import org.icij.extract.extractor.UpdatableDigester;
import org.icij.spewer.FieldNames;
import org.icij.task.Options;
import org.junit.ClassRule;
import org.junit.Ignore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static java.nio.file.Paths.get;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.cli.DatashareCliOptions.ARTIFACT_DIR_OPT;
import static org.icij.datashare.cli.DatashareCliOptions.NO_DIGEST_PROJECT_OPT;
import static org.icij.datashare.text.Project.project;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

public class SourceExtractorTest {
    @Rule public TemporaryFolder tmpDir = new TemporaryFolder();
    @ClassRule
    public static ElasticsearchRule es = new ElasticsearchRule();

    @Test(expected = FileNotFoundException.class)
    public void test_file_not_found() throws IOException {
        File file = tmpDir.newFile("foo.bar");
        Document document = DocumentBuilder.createDoc(project("project"), file.toPath()).build();
        assertThat(file.delete()).isTrue();
        new SourceExtractor(getPropertiesProvider()).getSource(document);
    }

    @Test(expected = EmbeddedDocumentExtractor.ContentNotFoundException.class)
    public void test_content_not_found() {
        Document document = DocumentBuilder.createDoc(project("project"), get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .with("it has been parsed")
                .with(Language.FRENCH)
                .with(Charset.defaultCharset())
                .ofContentType("message/rfc822")
                .with(new HashMap<>())
                .with(Document.Status.INDEXED)
                .withContentLength(45L).build();
        new SourceExtractor(getPropertiesProvider()).getEmbeddedSource(project("project"), document);
    }

    // A RuntimeException from a digest attempt (e.g. an IndexOutOfBoundsException from a parse
    // defect) must degrade to "try next digester", same as the checked extraction exceptions,
    // instead of escaping getEmbeddedSource() and surfacing as a 500 at the HTTP layer.
    @Test(expected = EmbeddedDocumentExtractor.ContentNotFoundException.class)
    public void test_content_not_found_after_digest_runtime_exception() {
        Document document = DocumentBuilder.createDoc(project("project"), get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .with("it has been parsed")
                .with(Language.FRENCH)
                .with(Charset.defaultCharset())
                .ofContentType("message/rfc822")
                .with(new HashMap<>())
                .with(Document.Status.INDEXED)
                .withContentLength(45L).build();
        SourceExtractor extractor = new SourceExtractor(getPropertiesProvider()) {
            @Override
            List<DigestingParser.Digester> buildDigesters(Project project, Document document) {
                return List.of((is, metadata, context) -> { throw new IndexOutOfBoundsException("boom"); });
            }
        };

        extractor.getEmbeddedSource(project("project"), document);
    }

    // The runtime-exception path above degrades to ContentNotFoundException on purpose, but that
    // must not make a genuine bug invisible: a loud WARN carrying the doc id and the real cause
    // has to be logged before the 404-mapped exception is thrown, otherwise the failure is
    // undiagnosable in production logs (only visible at DEBUG per attempt). LOGGER is
    // package-private on SourceExtractor precisely so this test (same package) can swap in a
    // mock and assert on what actually got logged, with no extra logging test dependency needed.
    @Test(expected = EmbeddedDocumentExtractor.ContentNotFoundException.class)
    public void test_content_not_found_logs_last_failure_loudly() {
        Document document = DocumentBuilder.createDoc(project("project"), get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .with("it has been parsed")
                .with(Language.FRENCH)
                .with(Charset.defaultCharset())
                .ofContentType("message/rfc822")
                .with(new HashMap<>())
                .with(Document.Status.INDEXED)
                .withContentLength(45L).build();
        SourceExtractor extractor = new SourceExtractor(getPropertiesProvider()) {
            @Override
            List<DigestingParser.Digester> buildDigesters(Project project, Document document) {
                return List.of((is, metadata, context) -> { throw new IllegalStateException("boom"); });
            }
        };
        Logger mockLogger = mock(Logger.class);
        extractor.LOGGER = mockLogger;

        try {
            extractor.getEmbeddedSource(project("project"), document);
        } finally {
            boolean loggedLoudly = mockingDetails(mockLogger).getInvocations().stream()
                    .filter(invocation -> invocation.getMethod().getName().equals("warn"))
                    .anyMatch(invocation -> {
                        String rendered = Arrays.stream(invocation.getArguments())
                                .map(String::valueOf).collect(Collectors.joining(" | "));
                        return rendered.contains(document.getId()) && rendered.contains("boom");
                    });
            assertThat(loggedLoudly).isTrue();
        }
    }

    @Test
    public void test_get_source_for_root_doc() throws IOException {
        Document document = DocumentBuilder.createDoc(project("project"),get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .with("it has been parsed")
                .with(Language.FRENCH)
                .with(Charset.defaultCharset())
                .ofContentType("message/rfc822")
                .with(new HashMap<>())
                .with(Document.Status.INDEXED)
                .withContentLength(45L).build();

        InputStream source = new SourceExtractor(getPropertiesProvider()).getSource(document);
        assertThat(source).isNotNull();
        assertThat(getBytes(source)).hasSize(70574);
    }

    @Test
    public void test_get_source_for_root_doc_keeps_the_path_so_tika_does_not_spool_it() throws IOException {
        // A stream Tika cannot map back to a path is copied to java.io.tmpdir in full by every parser that
        // needs random access, so a multi-GB root means a multi-GB temp write per document per worker.
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Document document = DocumentBuilder.createDoc(project("project"), path)
                .ofContentType("message/rfc822").build();

        try (InputStream source = new SourceExtractor(getPropertiesProvider()).getSource(document)) {
            assertThat(source).isInstanceOf(TikaInputStream.class);
            assertThat(((TikaInputStream) source).getPath().toString()).isEqualTo(path.toString());
        }
    }

    @Test
    public void test_get_source_treats_a_document_as_embedded_when_the_two_root_labels_disagree() throws Exception {
        // rootId == id says root, extractionLevel says embedded. Trusting rootId alone would hand back the
        // whole container's bytes as this document's own source, stored under its digest and stamped
        // complete; the embedded lookup fails loudly instead, which a re-run can act on.
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Document document = DocumentBuilder.createDoc(project("project"), path)
                .ofContentType("message/rfc822").withExtractionLevel((short) 1).build();
        // Document is where the two labels are required to agree, so this branch is not decided here.
        assertThat(document.isRootDocument()).isFalse();

        try {
            new SourceExtractor(getPropertiesProvider()).getSource(document);
            org.junit.Assert.fail("expected the embedded lookup to fail rather than serve the root bytes");
        } catch (EmbeddedDocumentExtractor.ContentNotFoundException expected) {
            // the root's content is never served under an embedded document's id
        }
    }

    @Test
    public void test_get_source_for_doc_and_pdf_with_without_metadata() throws IOException {
        Document document = DocumentBuilder.createDoc(project("project"),get(getClass().getResource("/docs/office_document.doc").getPath()))
                .with((String) null)
                .with(Language.ENGLISH)
                .with(Charset.defaultCharset())
                .ofContentType("application/msword")
                .with(new HashMap<>())
                .with(Document.Status.INDEXED)
                .withContentLength(0L).build();

        InputStream inputStreamWithMetadata = new SourceExtractor(getPropertiesProvider(), false).getSource(document);
        InputStream inputStreamWithoutMetadata = new SourceExtractor(getPropertiesProvider(), true).getSource(document);
        assertThat(inputStreamWithMetadata).isNotNull();
        assertThat(inputStreamWithoutMetadata).isNotNull();
        assertThat(getBytes(inputStreamWithMetadata).length).isEqualTo(9216);
        assertThat(getBytes(inputStreamWithoutMetadata).length).isNotEqualTo(9216);
    }

    @Test
    public void test_get_source_for_embedded_doc() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> stringProperties = Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", es.getIndexName(),
            "defaultProject", es.getIndexName());

        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, stringProperties, path, stringProperties);

        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), doc.getEmbeds().get(0).getId(), doc.getId());

        assertThat(attachedPdf).isNotNull();
        assertThat(attachedPdf.getContentType()).isEqualTo("application/pdf");
        InputStream source = new SourceExtractor(new PropertiesProvider(stringProperties)).getSource(project(es.getIndexName()), attachedPdf);
        assertThat(source).isNotNull();
        assertThat(getBytes(source)).hasSize(49779);
    }

   @Test
    public void test_get_source_for_embedded_doc_with_artifact_dir() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> stringProperties = Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", es.getIndexName(),
            ARTIFACT_DIR_OPT, tmpDir.getRoot().toString(),
            "defaultProject", es.getIndexName());
        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, stringProperties, path, stringProperties);
        EmbeddedTikaDocument embeddedTikaDocument = doc.getEmbeds().get(0);
        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), embeddedTikaDocument.getId(), doc.getId());

        InputStream source = new SourceExtractor(new PropertiesProvider(stringProperties)).getSource(project(es.getIndexName()), attachedPdf);
        assertThat(source).isNotNull();
        assertThat(tmpDir.getRoot().toPath().resolve(es.getIndexName()).toFile()).isDirectory();
        Path cachedArtifact = tmpDir.getRoot().toPath()
            .resolve(es.getIndexName())
               .resolve(embeddedTikaDocument.getId().substring(0,2))
               .resolve(embeddedTikaDocument.getId().substring(2,4))
               .resolve(embeddedTikaDocument.getId())
               .resolve("raw");
        assertThat(cachedArtifact.toFile()).isFile();
        assertThat(cachedArtifact.toFile()).hasSize(49779);
    }

    @Test
    public void test_cached_embedded_source_path_is_the_raw_payload() throws Exception {
        Document document = DocumentBuilder.createDoc("abcdef0123").build();
        Path artifactDir = ArtifactPath.dir(tmpDir.getRoot().toPath().resolve("prj"), document.getId());
        Files.createDirectories(artifactDir);
        Path raw = Files.writeString(artifactDir.resolve(ArtifactPath.RAW_FILE), "bytes");
        Files.writeString(artifactDir.resolve(ArtifactPath.RAW_SIDECAR_FILE), "{}");
        Map<String, Object> properties = Map.of(ARTIFACT_DIR_OPT, tmpDir.getRoot().toString());
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(properties));
        Optional<Path> cached = extractor.cachedEmbeddedSourcePath(project("prj"), document);

        assertThat(cached.get().toString()).isEqualTo(raw.toString());
    }

    @Test
    public void test_cached_embedded_source_path_is_empty_for_an_empty_payload() throws Exception {
        Document document = DocumentBuilder.createDoc("abcdef0123").build();
        Path artifactDir = ArtifactPath.dir(tmpDir.getRoot().toPath().resolve("prj"), document.getId());
        Files.createDirectories(artifactDir);
        Files.writeString(artifactDir.resolve(ArtifactPath.RAW_FILE), "");
        Files.writeString(artifactDir.resolve(ArtifactPath.RAW_SIDECAR_FILE), "{}");
        Map<String, Object> properties = Map.of(ARTIFACT_DIR_OPT, tmpDir.getRoot().toString());
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(properties));

        assertThat(extractor.cachedEmbeddedSourcePath(project("prj"), document).isPresent()).isFalse();
    }

    @Test
    public void test_cached_embedded_source_path_is_empty_without_artifact_dir() {
        Document document = DocumentBuilder.createDoc("abcdef0123").build();
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider());

        assertThat(extractor.cachedEmbeddedSourcePath(project("prj"), document).isPresent()).isFalse();
    }

    @Test
    public void test_for_each_embed_yields_the_indexed_embed_id() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> stringProperties = Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", es.getIndexName(),
            NO_DIGEST_PROJECT_OPT, "false",
            "defaultProject", es.getIndexName());
        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, stringProperties, path, stringProperties);
        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), doc.getEmbeds().get(0).getId(), doc.getId());
        List<String> visitedIds = new ArrayList<>();
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(stringProperties));
        Set<String> wanted = Set.of(attachedPdf.getId());

        extractor.forEachEmbed(project(es.getIndexName()), attachedPdf, wanted, (id, bytes) -> visitedIds.add(id));

        assertThat(visitedIds).isEqualTo(List.of(attachedPdf.getId()));
    }

    @Test
    public void test_for_each_embed_finds_an_embed_indexed_with_another_digester() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> indexProperties = Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", es.getIndexName(),
            NO_DIGEST_PROJECT_OPT, "false",
            "defaultProject", es.getIndexName());
        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, indexProperties, path, indexProperties);
        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), doc.getEmbeds().get(0).getId(), doc.getId());
        List<String> visitedIds = new ArrayList<>();
        PropertiesProvider walkProperties = new PropertiesProvider(Map.of("defaultProject", es.getIndexName()));
        SourceExtractor extractor = new SourceExtractor(walkProperties);
        Set<String> wanted = Set.of(attachedPdf.getId());

        extractor.forEachEmbed(project(es.getIndexName()), attachedPdf, wanted, (id, bytes) -> visitedIds.add(id));

        assertThat(visitedIds).isEqualTo(List.of(attachedPdf.getId()));
    }

    @Test
    public void test_get_source_for_embedded_doc_without_metadata() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> stringProperties = Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", es.getIndexName(),
            "defaultProject", es.getIndexName());
        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, stringProperties, path, stringProperties);

        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), doc.getEmbeds().get(0).getId(), doc.getId());

        InputStream source = new SourceExtractor(new PropertiesProvider(stringProperties), true).getSource(project(es.getIndexName()), attachedPdf);
        assertThat(source).isNotNull();
        assertThat(getBytes(source).length).isNotEqualTo(49779);
    }

    @Test
    public void test_get_source_for_embedded_doc_without_digest_project_name() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> stringProperties = Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", "",
            "defaultProject", es.getIndexName());
        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, stringProperties, path, stringProperties);

        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), doc.getEmbeds().get(0).getId(), doc.getId());

        InputStream source = new SourceExtractor(new PropertiesProvider(stringProperties)).getSource(project(es.getIndexName()), attachedPdf);
        assertThat(source).isNotNull();
        assertThat(getBytes(source)).hasSize(49779);
    }

    @Test
    public void test_get_source_for_embedded_doc_with_digest_project_name_using_legacy_value() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> stringProperties  = Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", "local-datashare",
            "artifactDir", tmpDir.newFolder("local_mode").toString(),
            "mode", "LOCAL");
        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, stringProperties, path, Map.of("defaultProject", es.getIndexName(), "digestProjectName", "local-datashare"));

        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), doc.getEmbeds().get(0).getId(), doc.getId());

        InputStream source = new SourceExtractor(new PropertiesProvider(stringProperties)).getSource(project(es.getIndexName()), attachedPdf);
        assertThat(source).isNotNull();
        assertThat(getBytes(source)).hasSize(49779);
    }

    // Legacy-keyed embeds must stay retrievable in SERVER mode too: the legacy digester is only
    // an extra fallback attempt, it must not be skipped just because we're in SERVER mode
    // (see SourceExtractor#mightUseLegacyDigester).
    @Test
    public void test_get_source_for_embedded_doc_with_digest_project_name_using_legacy_value_in_server() throws Exception {
        Path path = get(getClass().getResource("/docs/embedded_doc.eml").getPath());
        Map<String, Object> stringProperties  =  Map.of(
            "digestAlgorithm", Document.DEFAULT_DIGESTER.toString(),
            "digestProjectName", "local-datashare",
            "artifactDir", tmpDir.newFolder("server_mode").toString(),
            "mode", "SERVER");
        ElasticsearchIndexer elasticsearchIndexer = createIndexer(es.getIndexName());
        TikaDocument doc = indexDocument(elasticsearchIndexer, stringProperties, path, Map.of("defaultProject", es.getIndexName(), "digestProjectName", "local-datashare"));

        Document attachedPdf = elasticsearchIndexer.get(es.getIndexName(), doc.getEmbeds().get(0).getId(), doc.getId());

        InputStream source = new SourceExtractor(new PropertiesProvider(stringProperties)).getSource(project(es.getIndexName()), attachedPdf);
        assertThat(source).isNotNull();
        assertThat(getBytes(source)).hasSize(49779);
    }

    private static TikaDocument indexDocument(Indexer indexer, Map<String, Object> properties, Path path, Map<String, Object> spewerProperties) throws IOException {
        Options<String> options = Options.from(properties);
        DocumentFactory tikaFactory = new DocumentFactory().configure(options);
        Extractor extractor = new Extractor(tikaFactory, options);

        final TikaDocument document = extractor.extract(path);
        ElasticsearchSpewer spewer = new ElasticsearchSpewer(new FieldNames(), indexer, l -> Language.ENGLISH, IndexOptions.of(new PropertiesProvider(spewerProperties)), (String) spewerProperties.get("defaultProject"), DEFAULT_OCR_MIN_CONFIDENCE, null);
        spewer.write(document);
        return document;
    }

    private static ElasticsearchIndexer createIndexer(String defaultProject) {
        return new ElasticsearchIndexer(es.client, new PropertiesProvider(Map.of("defaultProject", defaultProject))).withRefresh(Refresh.True);
    }

    @Test
    public void test_extract_embeds_for_doc() throws Exception {
        Document document = DocumentBuilder.createDoc(project(es.getIndexName()),get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .with("it has been parsed")
                .with(Language.FRENCH)
                .with(Charset.defaultCharset())
                .ofContentType("message/rfc822")
                .with(new HashMap<>())
                .with(Document.Status.INDEXED)
                .withContentLength(45L).build();

        TikaDocument tikaDocument = new SourceExtractor(getPropertiesProvider()).extractEmbeddedSources(project(es.getIndexName()), document);
        String embeddedId = tikaDocument.getEmbeds().get(0).getId();
        assertThat(tmpDir.getRoot().toPath().resolve(es.getIndexName()).toFile()).isDirectory();
        assertThat(tmpDir.getRoot().toPath().resolve(es.getIndexName()).toFile().listFiles()).containsOnly(
                tmpDir.getRoot().toPath().resolve(es.getIndexName()).resolve(embeddedId.substring(0,2)).toFile());
    }

    @Test
    public void test_extract_embeds_for_doc_with_no_digest_project_opt() throws Exception {
        Document document = DocumentBuilder.createDoc(project(es.getIndexName()),get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .with("it has been parsed")
                .with(Language.FRENCH)
                .with(Charset.defaultCharset())
                .ofContentType("message/rfc822")
                .with(new HashMap<>())
                .with(Document.Status.INDEXED)
                .withContentLength(45L).build();

        new SourceExtractor(getPropertiesProvider(true)).extractEmbeddedSources(project(es.getIndexName()), document);
        assertThat(tmpDir.getRoot().toPath().resolve(es.getIndexName()).toFile().listFiles()).containsOnly(
                tmpDir.getRoot().toPath().resolve(es.getIndexName()).resolve("75").toFile());
    }

    @Test
    public void test_build_digesters_includes_legacy_digester_in_server_mode() {
        Document document = DocumentBuilder.createDoc(project("other-project"), get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .withExtractionLevel((short) 1).build();
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(
                "mode", "SERVER",
                "defaultProject", "local-datashare")));

        assertThat(extractor.buildDigesters(project("other-project"), document)).hasSize(3);
    }

    @Test
    public void test_build_digesters_excludes_legacy_digester_when_project_is_default_project() {
        Document document = DocumentBuilder.createDoc(project("local-datashare"), get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .withExtractionLevel((short) 1).build();
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(
                "mode", "SERVER",
                "defaultProject", "local-datashare")));

        assertThat(extractor.buildDigesters(project("local-datashare"), document)).hasSize(2);
    }

    @Test
    public void test_build_digesters_excludes_legacy_digester_when_extraction_level_is_zero() {
        Document document = DocumentBuilder.createDoc(project("other-project"), get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .withExtractionLevel((short) 0).build();
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(
                "mode", "SERVER",
                "defaultProject", "local-datashare")));

        assertThat(extractor.buildDigesters(project("other-project"), document)).hasSize(2);
    }

    @Test
    public void test_build_digesters_includes_legacy_digester_in_non_server_mode() {
        Document document = DocumentBuilder.createDoc(project("other-project"), get(getClass().getResource("/docs/embedded_doc.eml").getPath()))
                .withExtractionLevel((short) 1).build();
        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(
                "mode", "LOCAL",
                "defaultProject", "local-datashare")));

        assertThat(extractor.buildDigesters(project("other-project"), document)).hasSize(3);
    }

    private byte[] getBytes(InputStream source) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int nbTmpBytesRead;
        for(byte[] tmp = new byte[8192]; (nbTmpBytesRead = source.read(tmp)) > 0;) {
            buffer.write(tmp, 0, nbTmpBytesRead);
        }
        return buffer.toByteArray();
    }

    private PropertiesProvider getPropertiesProvider() {
        return getPropertiesProvider(false);
    }

    private PropertiesProvider getPropertiesProvider(boolean noDigestProject) {
        return new PropertiesProvider(Map.of(
                ARTIFACT_DIR_OPT, tmpDir.getRoot().toString(),
                NO_DIGEST_PROJECT_OPT, String.valueOf(noDigestProject))
        );
    }

    @Test
    public void test_has_cached_embedded_source_true_when_raw_file_exists() throws Exception {
        String embeddedId = "a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2";
        File artifactDir = tmpDir.newFolder("artifacts");
        // extract-lib's layout: <artifactDir>/<project>/<id[0:2]>/<id[2:4]>/<id>/raw
        Path rawFile = artifactDir.toPath().resolve("prj").resolve("a1").resolve("b2").resolve(embeddedId).resolve("raw");
        Files.createDirectories(rawFile.getParent());
        Files.write(rawFile, "embedded bytes".getBytes());
        Files.write(rawFile.resolveSibling("raw.json"), "{}".getBytes());
        Document embedded = DocumentBuilder.createDoc(embeddedId).with(project("prj")).build();

        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(ARTIFACT_DIR_OPT, artifactDir.toString())));

        assertThat(extractor.hasCachedEmbeddedSource(project("prj"), embedded)).isTrue();
    }

    @Test
    public void test_has_cached_embedded_source_false_when_raw_file_is_empty() throws Exception {
        String embeddedId = "a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2";
        File artifactDir = tmpDir.newFolder("artifacts_empty_raw");
        // extract-lib writes a zero-byte raw (plus sidecar) for embeds whose bytes it could not
        // read out of a container, so that must not count as a cache hit.
        Path rawFile = artifactDir.toPath().resolve("prj").resolve("a1").resolve("b2").resolve(embeddedId).resolve("raw");
        Files.createDirectories(rawFile.getParent());
        Files.createFile(rawFile);
        Files.write(rawFile.resolveSibling("raw.json"), "{}".getBytes());
        Document embedded = DocumentBuilder.createDoc(embeddedId).with(project("prj")).build();

        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(ARTIFACT_DIR_OPT, artifactDir.toString())));

        assertThat(extractor.hasCachedEmbeddedSource(project("prj"), embedded)).isFalse();
    }

    @Test
    public void test_has_cached_embedded_source_false_when_raw_file_has_no_sidecar() throws Exception {
        String embeddedId = "a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2";
        File artifactDir = tmpDir.newFolder("artifacts_no_sidecar");
        // A worker killed between the payload move and the sidecar move leaves exactly this state,
        // and extract-lib would fall back to a live parse of the root, so it is not a cache hit.
        Path rawFile = artifactDir.toPath().resolve("prj").resolve("a1").resolve("b2").resolve(embeddedId).resolve("raw");
        Files.createDirectories(rawFile.getParent());
        Files.write(rawFile, "embedded bytes".getBytes());
        Document embedded = DocumentBuilder.createDoc(embeddedId).with(project("prj")).build();

        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(ARTIFACT_DIR_OPT, artifactDir.toString())));

        assertThat(extractor.hasCachedEmbeddedSource(project("prj"), embedded)).isFalse();
    }

    @Test
    public void test_has_cached_embedded_source_false_when_dir_exists_without_raw_file() throws Exception {
        String embeddedId = "a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2";
        File artifactDir = tmpDir.newFolder("artifacts_no_raw");
        // The document dir can exist with only a manifest in it (nothing produced yet).
        Files.createDirectories(artifactDir.toPath().resolve("prj").resolve("a1").resolve("b2").resolve(embeddedId));
        Document embedded = DocumentBuilder.createDoc(embeddedId).with(project("prj")).build();

        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(ARTIFACT_DIR_OPT, artifactDir.toString())));

        assertThat(extractor.hasCachedEmbeddedSource(project("prj"), embedded)).isFalse();
    }

    @Test
    public void test_has_cached_embedded_source_false_when_no_artifact_dir_configured() {
        String embeddedId = "a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2";
        Document embedded = DocumentBuilder.createDoc(embeddedId).with(project("prj")).build();

        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of()));

        assertThat(extractor.hasCachedEmbeddedSource(project("prj"), embedded)).isFalse();
    }

    @Test
    public void test_cached_embedded_source_length_is_the_raw_file_byte_count() throws Exception {
        String embeddedId = "a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2";
        File artifactDir = tmpDir.newFolder("artifacts_length");
        Path rawFile = artifactDir.toPath().resolve("prj").resolve("a1").resolve("b2").resolve(embeddedId).resolve("raw");
        Files.createDirectories(rawFile.getParent());
        Files.write(rawFile, "embedded bytes".getBytes());
        Files.write(rawFile.resolveSibling("raw.json"), "{}".getBytes());
        Document embedded = DocumentBuilder.createDoc(embeddedId).with(project("prj")).build();

        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of(ARTIFACT_DIR_OPT, artifactDir.toString())));

        assertThat(extractor.cachedEmbeddedSourceLength(project("prj"), embedded)).isEqualTo(14L);
    }

    @Test
    public void test_cached_embedded_source_length_minus_one_when_not_cached() {
        String embeddedId = "a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2c3d4e5f6a7b8c9d0a1b2";
        Document embedded = DocumentBuilder.createDoc(embeddedId).with(project("prj")).build();

        SourceExtractor extractor = new SourceExtractor(new PropertiesProvider(Map.of()));

        assertThat(extractor.cachedEmbeddedSourceLength(project("prj"), embedded)).isEqualTo(-1L);
    }
}
