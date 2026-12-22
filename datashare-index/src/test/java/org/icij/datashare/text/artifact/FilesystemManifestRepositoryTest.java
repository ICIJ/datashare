package org.icij.datashare.text.artifact;

import com.fasterxml.jackson.databind.JsonNode;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.fest.assertions.Assertions.assertThat;

public class FilesystemManifestRepositoryTest {
    @Rule public TemporaryFolder dir = new TemporaryFolder();
    private static final String PROJECT = "project";
    private static final String DOC = "abcdef0123";
    private ManifestRepository repository;

    @Before public void setUpRepository() {
        repository = new FilesystemManifestRepository(dir.getRoot().toPath());
    }

    private Path node() {
        return ArtifactPath.of(dir.getRoot().toPath()).docDir(PROJECT, DOC);
    }

    private ManifestEntry rawEntry() {
        return ManifestEntry.singleFile(Map.of("type", "raw", "version", 1), "application/pdf", "a.pdf").withStatus(ManifestEntryStatus.COMPLETE);
    }

    @Test
    public void test_get_returns_null_when_no_manifest() throws Exception {
        assertThat(repository.get(PROJECT, DOC, "raw")).isNull();
    }

    @Test
    public void test_put_then_get_round_trips() throws Exception {
        Path node = node();
        repository.put(PROJECT, DOC, "raw", rawEntry());
        ManifestEntry read = repository.get(PROJECT, DOC, "raw");
        assertThat(read.isComplete()).isTrue();
        assertThat(read.contentType()).isEqualTo("application/pdf");
        assertThat(read.fingerprint()).isEqualTo(Map.of("type", "raw", "version", 1));
    }

    @Test
    public void test_put_two_types_does_not_clobber() throws Exception {
        Path node = node();
        repository.put(PROJECT, DOC, "raw", rawEntry());
        repository.put(PROJECT, DOC, "structure", ManifestEntry.paginated(Map.of("type", "structure", "version", 1), 3).withStatus(ManifestEntryStatus.COMPLETE));
        assertThat(repository.get(PROJECT, DOC, "raw")).isNotNull();
        assertThat(repository.get(PROJECT, DOC, "structure").pages().total()).isEqualTo(3);
    }

    @Test
    public void test_concurrent_put_of_two_types_keeps_both() throws Exception {
        Path node = node();
        Files.createDirectories(node);
        CountDownLatch start = new CountDownLatch(1);
        Runnable a = () -> { try { start.await(); repository.put(PROJECT, DOC, "raw", rawEntry()); } catch (Exception e) { throw new RuntimeException(e); } };
        Runnable b = () -> { try { start.await(); repository.put(PROJECT, DOC, "structure", ManifestEntry.paginated(Map.of("type", "structure", "version", 1), 9).withStatus(ManifestEntryStatus.COMPLETE)); } catch (Exception e) { throw new RuntimeException(e); } };
        Thread ta = new Thread(a), tb = new Thread(b);
        ta.start(); tb.start();
        start.countDown();
        ta.join(); tb.join();
        assertThat(repository.get(PROJECT, DOC, "raw")).isNotNull();
        assertThat(repository.get(PROJECT, DOC, "structure")).isNotNull();
    }

    @Test
    public void test_manifest_is_valid_json_after_write() throws Exception {
        Path node = node();
        repository.put(PROJECT, DOC, "raw", rawEntry());
        Path manifest = node.resolve("manifest.json");
        assertThat(manifest.toFile()).isFile();
        assertThat(new String(Files.readAllBytes(manifest))).startsWith("{");
    }

    @Test
    public void test_put_preserves_an_entry_another_producer_wrote_in_another_type() throws Exception {
        // datashare-python writes entries this repository does not model, and every put() re-serialises
        // the whole manifest: the byte offsets of a docling payload are the only copy there is.
        Path node = node();
        Files.createDirectories(node);
        Files.writeString(node.resolve("manifest.json"), "{\"structure\":{\"status\":\"complete\","
                + "\"taskInput\":{\"pipeline\":\"docling\"},"
                + "\"pages\":{\"type\":\"byteRanges\",\"total\":3,\"byteRanges\":[[0,1],[1,2],[2,3]]}}}");

        repository.put(PROJECT, DOC, "raw", rawEntry());

        JsonNode structure = JsonObjectMapper.getMapper()
                .readTree(Files.readString(node.resolve("manifest.json"))).get("structure");
        assertThat(structure.get("pages").get("type").asText()).isEqualTo("byteRanges");
        assertThat(structure.get("pages").get("byteRanges").size()).isEqualTo(3);
        assertThat(structure.get("taskInput").get("pipeline").asText()).isEqualTo("docling");
        assertThat(repository.get(PROJECT, DOC, "raw")).isNotNull();
    }

    @Test
    public void test_same_doc_id_in_two_projects_does_not_collide() throws Exception {
        repository.put("one", DOC, "raw", rawEntry());
        assertThat(repository.get("one", DOC, "raw")).isNotNull();
        assertThat(repository.get("two", DOC, "raw")).isNull();
    }

    @Test
    public void test_reads_a_manifest_written_before_the_fingerprint_rename() throws Exception {
        Files.createDirectories(node());
        Files.writeString(node().resolve("manifest.json"),
                          "{\"raw\":{\"status\":\"complete\",\"taskInput\":{\"type\":\"raw\",\"version\":1}}}");

        ManifestEntry read = repository.get(PROJECT, DOC, "raw");

        assertThat(read.fingerprint()).isEqualTo(Map.of("type", "raw", "version", 1));
        assertThat(read.legacy()).isTrue();
    }

    @Test
    public void test_putting_a_legacy_entry_back_leaves_only_the_fingerprint_key() throws Exception {
        Files.createDirectories(node());
        Files.writeString(node().resolve("manifest.json"),
                          "{\"raw\":{\"status\":\"complete\",\"taskInput\":{\"type\":\"raw\",\"version\":1}}}");

        repository.put(PROJECT, DOC, "raw", repository.get(PROJECT, DOC, "raw"));

        JsonNode raw = JsonObjectMapper.getMapper().readTree(Files.readString(node().resolve("manifest.json"))).get("raw");
        assertThat(raw.has("taskInput")).isFalse();
        assertThat(raw.get("fingerprint").get("version").asInt()).isEqualTo(1);
        assertThat(repository.get(PROJECT, DOC, "raw").legacy()).isFalse();
    }
}
