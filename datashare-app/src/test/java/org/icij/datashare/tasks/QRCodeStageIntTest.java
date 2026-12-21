package org.icij.datashare.tasks;

import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import co.elastic.clients.elasticsearch._types.Refresh;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import org.icij.datashare.PipelineHelper;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.Stage;
import org.icij.datashare.asynctasks.DefaultStageContext;
import org.icij.datashare.asynctasks.StageContext;
import org.icij.datashare.asynctasks.StageRegistry;
import org.icij.datashare.asynctasks.StageResult;
import org.icij.datashare.asynctasks.Task;
import org.icij.datashare.asynctasks.TaskRepositoryMemory;
import org.icij.datashare.extract.MemoryDocumentCollectionFactory;
import org.icij.datashare.test.ElasticsearchRule;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Language;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.elasticsearch.ElasticsearchIndexer;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.datashare.user.User;
import org.icij.extract.extractor.EmbeddedDocumentExtractor.ContentNotFoundException;
import org.icij.extract.parser.QRCodeParserDecorator;
import org.icij.extract.queue.DocumentQueue;
import org.icij.spewer.FieldNames;
import org.junit.Rule;
import org.junit.Test;
import org.icij.datashare.text.artifact.FilesystemManifestRepository;
import org.icij.extract.extractor.Extractor;
import org.junit.rules.TemporaryFolder;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import static org.fest.assertions.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

public class QRCodeStageIntTest {
    private static final String QR_KEY = new FieldNames().forMetadata(QRCodeParserDecorator.QR_CODES.getName());
    private static final String QR_VALUE = "https://example.org/qr";

    @Rule public ElasticsearchRule es = new ElasticsearchRule();
    @Rule public TemporaryFolder corpus = new TemporaryFolder();
    @Rule public TemporaryFolder attachments = new TemporaryFolder();
    @Rule public TemporaryFolder artifactDir = new TemporaryFolder();

    private final MemoryDocumentCollectionFactory<String> stringQueueFactory = new MemoryDocumentCollectionFactory<>();
    private final TaskRepositoryMemory taskRepository = new TaskRepositoryMemory();
    private final ElasticsearchIndexer indexer =
            new ElasticsearchIndexer(es.client, new PropertiesProvider()).withRefresh(Refresh.True);

    @Test
    public void test_append_lines_to_empty_content() {
        assertThat(QRCodeSaver.appendQrCodeLines("", List.of("a", "b"))).isEqualTo("QR code: a\nQR code: b\n");
    }

    @Test
    public void test_append_lines_after_text() {
        assertThat(QRCodeSaver.appendQrCodeLines("hello", List.of("a"))).isEqualTo("hello\nQR code: a\n");
        assertThat(QRCodeSaver.appendQrCodeLines("hello\n", List.of("a"))).isEqualTo("hello\nQR code: a\n");
    }

    @Test(timeout = 120_000)
    public void test_appends_the_value_to_a_standalone_image() throws Exception {
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        Path plain = plainPng(corpus.getRoot().toPath().resolve("plain.png"));
        index(Map.of(), qr, plain);
        Document qrBefore = documentAt(qr);
        Document plainBefore = documentAt(plain);

        StageResult result = process(new QRCodeStage(indexer), ctx(), ref(qr), ref(plain));

        Document qrAfter = documentAt(qr);
        Document plainAfter = documentAt(plain);
        assertThat(result).isEqualTo(new StageResult(1, 1, 0, 0));
        assertThat(qrAfter.getContent()).endsWith("QR code: " + QR_VALUE + "\n");
        assertThat(qrAfter.getContentTextLength()).isEqualTo(qrAfter.getContent().length());
        assertThat(qrAfter.getMetadata().get(QR_KEY)).isEqualTo(List.of(QR_VALUE));
        assertThat(qrAfter.getContentLength()).isEqualTo(qrBefore.getContentLength());
        assertThat(plainAfter.getMetadata().get(QR_KEY)).isEqualTo(List.of());
        assertThat(plainAfter.getContent()).isEqualTo(plainBefore.getContent());
    }

    @Test(timeout = 120_000)
    public void test_a_second_run_changes_nothing() throws Exception {
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        index(Map.of(), qr);

        process(new QRCodeStage(indexer), ctx(), ref(qr));
        StageResult secondRun = process(new QRCodeStage(indexer), ctx(), ref(qr));

        assertThat(qrLines(documentAt(qr))).isEqualTo(1);
        assertThat(secondRun).isEqualTo(new StageResult(0, 1, 0, 0));
    }

    @Test(timeout = 120_000)
    public void test_a_concurrent_decode_does_not_append_the_lines_twice() throws Exception {
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        index(Map.of(), qr);
        Document notYetDecoded = documentAt(qr);
        process(new QRCodeStage(indexer), ctx(), ref(qr));
        ElasticsearchIndexer staleIndexer = spy(indexer);
        doReturn(notYetDecoded).when(staleIndexer).get(anyString(), any(DocReference.class), anyList());

        StageResult secondRun = process(new QRCodeStage(staleIndexer), ctx(), ref(qr));

        assertThat(qrLines(documentAt(qr))).isEqualTo(1);
        assertThat(secondRun).isEqualTo(new StageResult(0, 1, 0, 0));
    }

    @Test(timeout = 120_000)
    public void test_skips_a_document_already_decoded_at_index_time() throws Exception {
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        index(Map.of("qrCodes", "true"), qr);
        String contentBefore = documentAt(qr).getContent();

        StageResult result = process(new QRCodeStage(indexer), ctx(), ref(qr));

        Document after = documentAt(qr);
        assertThat(result).isEqualTo(new StageResult(0, 1, 0, 0));
        assertThat(after.getContent()).isEqualTo(contentBefore);
        assertThat(qrLines(after)).isEqualTo(1);
    }

    @Test(timeout = 120_000)
    public void test_a_non_image_document_is_unchanged() throws Exception {
        Path mail = mailWithTwoCodes("mail.eml", "one", "two");
        index(Map.of(), mail);

        StageResult result = process(new QRCodeStage(indexer), ctx(), ref(mail));

        assertThat(result).isEqualTo(new StageResult(0, 1, 0, 0));
        assertThat(documentAt(mail).getMetadata().containsKey(QR_KEY)).isFalse();
    }

    @Test(timeout = 120_000)
    public void test_a_non_image_document_is_read_without_its_content() throws Exception {
        Path mail = mailWithTwoCodes("mail.eml", "one", "two");
        index(Map.of(), mail);
        ElasticsearchIndexer spiedIndexer = spy(indexer);

        process(new QRCodeStage(spiedIndexer), ctx(), ref(mail));

        verify(spiedIndexer, never()).get(anyString(), any(DocReference.class), eq(List.of("content_translated")));
    }

    @Test(timeout = 120_000)
    public void test_an_unknown_id_is_skipped() throws Exception {
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        index(Map.of(), qr);

        StageResult result = process(new QRCodeStage(indexer), ctx(), "unknownId", ref(qr));

        assertThat(result).isEqualTo(new StageResult(1, 0, 1, 0));
    }

    @Test(timeout = 120_000)
    public void test_a_missing_file_does_not_stop_the_stage() throws Exception {
        Path moved = png(corpus.getRoot().toPath().resolve("moved.png"), "https://example.org/moved");
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        index(Map.of(), moved, qr);
        Document movedBefore = documentAt(moved);
        Files.delete(moved);

        StageResult result = process(new QRCodeStage(indexer), ctx(), ref(moved), ref(qr));

        assertThat(result).isEqualTo(new StageResult(1, 0, 0, 1));
        assertThat(documentAt(qr).getContent()).endsWith("QR code: " + QR_VALUE + "\n");
        assertThat(documentAt(moved).getMetadata().containsKey(QR_KEY)).isFalse();
        assertThat(documentAt(moved).getContent()).isEqualTo(movedBefore.getContent());
    }

    @Test(timeout = 120_000)
    public void test_an_index_error_on_one_document_does_not_stop_the_stage() throws Exception {
        Path rejected = png(corpus.getRoot().toPath().resolve("rejected.png"), "https://example.org/rejected");
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        index(Map.of(), rejected, qr);
        String rejectedId = documentAt(rejected).getId();
        ElasticsearchIndexer failingIndexer = spy(indexer);
        doThrow(new RuntimeException("es_rejected_execution_exception")).when(failingIndexer)
                .updateUnlessMetadataSet(eq(es.getIndexName()), eq(rejectedId), anyString(), anyString(), any(),
                                         anyMap());

        StageResult result = process(new QRCodeStage(failingIndexer), ctx(), ref(rejected), ref(qr));

        assertThat(result).isEqualTo(new StageResult(1, 0, 0, 1));
        assertThat(documentAt(qr).getContent()).endsWith("QR code: " + QR_VALUE + "\n");
        assertThat(documentAt(rejected).getMetadata().containsKey(QR_KEY)).isFalse();
    }

    @Test(timeout = 120_000)
    public void test_prepares_the_index_once_per_run() throws Exception {
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        Path plain = plainPng(corpus.getRoot().toPath().resolve("plain.png"));
        index(Map.of(), qr, plain);
        ElasticsearchIndexer spiedIndexer = spy(indexer);
        QRCodeStage stage = new QRCodeStage(spiedIndexer);
        StageContext<Void> ctx = ctx();

        process(stage, ctx, ref(qr));
        process(stage, ctx, ref(plain));

        verify(spiedIndexer, times(1)).createIndex(es.getIndexName());
    }

    @Test(timeout = 120_000)
    public void test_a_project_without_index_is_rejected() {
        Map<String, Object> options = Map.of("defaultProject", "no-such-index");
        StageContext<Void> ctx = new DefaultStageContext<>("taskId", Project.project("no-such-index"), options,
                                                            out -> {});

        assertThrows(IllegalArgumentException.class, () -> process(new QRCodeStage(indexer), ctx, "anyId"));
    }

    @Test(timeout = 120_000)
    public void test_the_task_drains_its_queue() throws Exception {
        Path qr = png(corpus.getRoot().toPath().resolve("qr.png"), QR_VALUE);
        index(Map.of(), qr);
        Map<String, Object> args = new HashMap<>(Map.of("defaultProject", es.getIndexName()));
        String queueName = new PipelineHelper(new PropertiesProvider(args)).getQueueNameFor(Stage.QRCODES);
        stringQueueFactory.createQueue(queueName, String.class).add(ref(qr));
        StageRegistry registry = new StageRegistry().register(new QRCodeStage(indexer));
        Task<Long> taskView = new Task<>(QRCodeTask.class.getName(), User.local(), args);
        QRCodeTask task = new QRCodeTask(stringQueueFactory, registry, new UpstreamGate.Factory(taskRepository),
                                         taskView, progress -> null);

        Long processed = task.call();

        assertThat(processed).isEqualTo(1L);
        assertThat(documentAt(qr).getContent()).endsWith("QR code: " + QR_VALUE + "\n");
    }

    @Test(timeout = 120_000)
    public void test_an_uncached_embed_is_extracted_once_into_the_artifact_cache() throws Exception {
        Path mail = mailWithTwoCodes("mail.eml", "one", "two");
        index(Map.of(), mail);
        Map<String, Object> artifactArgs = Map.of("artifactDir", artifactDir.getRoot().toString());
        SourceExtractor extractor = spy(new SourceExtractor(new PropertiesProvider(new HashMap<>(artifactArgs))));
        QRCodeStage stage = new QRCodeStage(indexer, options -> extractor);

        process(stage, ctx(), embedRefs().toArray(String[]::new));

        assertDecoded("one");
        assertDecoded("two");
        verify(extractor, times(2)).getEmbeddedSource(any(), any());
        Project project = Project.project(es.getIndexName());
        List<Document> cached = allDocuments().stream()
                                              .filter(doc -> !doc.isRootDocument())
                                              .filter(doc -> extractor.cachedEmbeddedSourcePath(project, doc).isPresent())
                                              .toList();
        assertThat(cached).hasSize(2);
    }

    @Test(timeout = 120_000)
    public void test_an_image_without_code_is_not_decoded_twice() throws Exception {
        Path plain = plainPng(corpus.getRoot().toPath().resolve("plain.png"));
        index(Map.of(), plain);
        process(new QRCodeStage(indexer), ctx(), ref(plain));
        ElasticsearchIndexer spiedIndexer = spy(indexer);

        StageResult secondRun = process(new QRCodeStage(spiedIndexer), ctx(), ref(plain));

        assertThat(secondRun).isEqualTo(new StageResult(0, 1, 0, 0));
        verify(spiedIndexer, never()).get(anyString(), any(DocReference.class), eq(List.of("content_translated")));
    }

    @Test(timeout = 120_000)
    public void test_reads_cached_embeds_without_parsing_the_root() throws Exception {
        Path mail = mailWithTwoCodes("mail.eml", "one", "two");
        Map<String, Object> artifactArgs = Map.of("artifacts", "raw", "artifactDir", artifactDir.getRoot().toString());
        index(artifactArgs, mail);
        SourceExtractor extractor = spy(new SourceExtractor(new PropertiesProvider(new HashMap<>(artifactArgs))));
        QRCodeStage stage = new QRCodeStage(indexer, options -> extractor);

        process(stage, ctx(), embedRefs().toArray(String[]::new));

        assertDecoded("one");
        assertDecoded("two");
        verify(extractor, never()).getEmbeddedSource(any(), any());
    }

    @Test(timeout = 120_000)
    public void test_a_root_that_fails_to_parse_does_not_stop_the_stage() throws Exception {
        Path broken = mailWithTwoCodes("a.eml", "one", "two");
        Path mail = mailWithTwoCodes("b.eml", "three", "four");
        index(Map.of(), broken, mail);
        Files.write(broken, new byte[0]);

        StageResult result = process(new QRCodeStage(indexer), ctx(), embedRefs().toArray(String[]::new));

        assertThat(result.failed()).isEqualTo(2);
        assertDecoded("three");
        assertDecoded("four");
    }

    @Test(timeout = 120_000)
    public void test_an_embed_the_root_does_not_yield_counts_as_failed() throws Exception {
        Path mail = mailWithTwoCodes("mail.eml", "one", "two");
        index(Map.of(), mail);
        SourceExtractor extractor = spy(new SourceExtractor(new PropertiesProvider()));
        doThrow(new ContentNotFoundException("root", "embed")).when(extractor).getEmbeddedSource(any(), any());
        QRCodeStage stage = new QRCodeStage(indexer, options -> extractor);

        StageResult result = process(stage, ctx(), embedRefs().toArray(String[]::new));

        assertThat(result).isEqualTo(new StageResult(0, 0, 0, 2));
        assertThat(documentsWithMetadataKey()).isEmpty();
    }

    private static StageResult process(QRCodeStage stage, StageContext<Void> ctx, String... refs) {
        return stage.process(List.of(refs), ctx);
    }

    private StageContext<Void> ctx() {
        Map<String, Object> options = Map.of("defaultProject", es.getIndexName());
        return new DefaultStageContext<>("taskId", Project.project(es.getIndexName()), options, out -> {});
    }

    private String ref(Path file) throws IOException {
        Document document = documentAt(file);
        return DocReference.fromDocument(document).toQueueEntry();
    }

    private List<String> embedRefs() throws IOException {
        return allDocuments().stream()
                             .filter(doc -> !doc.isRootDocument())
                             .filter(doc -> "image/png".equals(doc.getContentType()))
                             .map(doc -> DocReference.fromDocument(doc).toQueueEntry())
                             .toList();
    }

    private List<Document> documentsWithMetadataKey() throws IOException {
        return allDocuments().stream()
                             .filter(doc -> doc.getMetadata() != null && doc.getMetadata().containsKey(QR_KEY))
                             .toList();
    }

    private List<Document> allDocuments() throws IOException {
        return indexer.search(List.of(es.getIndexName()), Document.class).execute()
                      .map(Document.class::cast)
                      .toList();
    }

    private void assertDecoded(String value) throws IOException {
        List<Document> decoded = documentsWithMetadataKey().stream()
                                                           .filter(doc -> doc.getMetadata().get(QR_KEY).equals(List.of(value)))
                                                           .toList();
        assertThat(decoded).hasSize(1);
        assertThat(decoded.get(0).getContent()).endsWith("QR code: " + value + "\n");
        assertThat(decoded.get(0).isRootDocument()).isFalse();
    }

    private Path mailWithTwoCodes(String name, String first, String second) throws Exception {
        Path firstPng = png(attachments.getRoot().toPath().resolve(name + "-" + first + ".png"), first);
        Path secondPng = png(attachments.getRoot().toPath().resolve(name + "-" + second + ".png"), second);
        return eml(corpus.getRoot().toPath().resolve(name), firstPng, secondPng);
    }

    private static Path eml(Path file, Path... attachments) throws IOException {
        StringBuilder mime = new StringBuilder();
        mime.append("From: sender@example.org\r\nTo: recipient@example.org\r\nSubject: codes\r\n");
        mime.append("MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=\"BOUNDARY\"\r\n\r\n");
        mime.append("--BOUNDARY\r\nContent-Type: text/plain\r\n\r\nsee attached\r\n");
        for (Path attachment : attachments) {
            byte[] bytes = Files.readAllBytes(attachment);
            String encoded = Base64.getMimeEncoder().encodeToString(bytes);
            String name = attachment.getFileName().toString();
            mime.append("--BOUNDARY\r\nContent-Type: image/png; name=\"").append(name).append("\"\r\n");
            mime.append("Content-Disposition: attachment; filename=\"").append(name).append("\"\r\n");
            mime.append("Content-Transfer-Encoding: base64\r\n\r\n").append(encoded).append("\r\n");
        }
        mime.append("--BOUNDARY--\r\n");
        Files.writeString(file, mime.toString());
        return file;
    }

    private void index(Map<String, Object> extraArgs, Path... files) throws Exception {
        Map<String, Object> args = new HashMap<>(Map.of(
                "defaultProject", es.getIndexName(),
                "queueName", "test:queue",
                "ocr", "false"));
        args.putAll(extraArgs);
        PropertiesProvider props = new PropertiesProvider(args);
        MemoryDocumentCollectionFactory<Path> pathQueueFactory = new MemoryDocumentCollectionFactory<>();
        String indexQueueName = new PipelineHelper(props).getQueueNameFor(Stage.INDEX);
        DocumentQueue<Path> indexQueue = pathQueueFactory.createQueue(indexQueueName, Path.class);
        List.of(files).forEach(indexQueue::add);
        StageRegistry registry = new StageRegistry().register(new IndexStage(indexer, text -> Language.ENGLISH, Extractor::new, null,
                new FilesystemManifestRepository(artifactDir.getRoot().toPath()), ArtifactPath.of(artifactDir.getRoot().toPath())));
        Task<Long> taskView = new Task<>(IndexTask.class.getName(), User.local(), args);
        new IndexTask(pathQueueFactory, stringQueueFactory, registry, new UpstreamGate.Factory(taskRepository), taskView,
                      null).call();
    }

    private Document documentAt(Path file) throws IOException {
        Map<Path, Document> byPath = indexer.search(List.of(es.getIndexName()), Document.class).execute()
                                            .map(Document.class::cast)
                                            .filter(Document::isRootDocument)
                                            .collect(Collectors.toMap(Document::getPath, doc -> doc));
        return byPath.get(file);
    }

    private static long qrLines(Document document) {
        return document.getContent().lines().filter(line -> line.startsWith("QR code: ")).count();
    }

    private static Path png(Path file, String value) throws Exception {
        BitMatrix matrix = new QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 200, 200);
        BufferedImage image = new BufferedImage(matrix.getWidth(), matrix.getHeight(), BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < matrix.getWidth(); x++) {
            for (int y = 0; y < matrix.getHeight(); y++) {
                int color = matrix.get(x, y) ? 0x000000 : 0xFFFFFF;
                image.setRGB(x, y, color);
            }
        }
        ImageIO.write(image, "png", file.toFile());
        return file;
    }

    private static Path plainPng(Path file) throws IOException {
        BufferedImage image = new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(image, "png", file.toFile());
        return file;
    }
}
