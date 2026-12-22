package org.icij.datashare.text.artifact;

import org.icij.datashare.PropertiesProvider;
import org.icij.extract.extractor.ExtractorOptions;
import org.junit.Test;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import static org.fest.assertions.Assertions.assertThat;

public class ArtifactRegistryTest {
    static class FakeArtifact implements Artifact {
        final ArtifactType type;

        FakeArtifact(ArtifactType type) {
            this.type = type;
        }

        public ArtifactType type() {
            return type;
        }

        public java.util.Map<String, Object> fingerprint() {
            return java.util.Map.of("type", type.token());
        }

        public boolean isPayloadMissing(java.nio.file.Path dir, ManifestEntry entry) {
            return true;
        }

        public ManifestEntry produce(ArtifactContext c) {
            return ManifestEntry.empty(fingerprint());
        }
    }

    private List<String> types(List<Artifact> a) {
        return a.stream().map(artifact -> artifact.type().token()).collect(Collectors.toList());
    }

    private ArtifactRegistry registry() {
        return new ArtifactRegistry(List.of(new FakeArtifact(ArtifactType.RAW), new FakeArtifact(ArtifactType.STRUCTURE)));
    }

    @Test
    public void test_an_unknown_ocr_strategy_degrades_to_no_ocr_as_extract_does() {
        ArtifactRegistry defaults = ArtifactRegistry.withDefaults(new PropertiesProvider(Map.of("ocrStrategy", "NOPE")).toRecord(ExtractorOptions.class));
        assertThat(defaults.select("structure").get(0).fingerprint().get("ocrStrategy")).isEqualTo("NO_OCR");
    }

    @Test
    public void test_bare_returns_all() {
        assertThat(types(registry().select((String) null))).containsOnly("raw", "structure");
        assertThat(types(registry().select(""))).containsOnly("raw", "structure");
        assertThat(types(registry().select("   "))).containsOnly("raw", "structure");
        assertThat(types(registry().select("true"))).containsOnly("raw", "structure");
    }

    @Test
    public void test_csv_subset_case_insensitive() {
        assertThat(types(registry().select(" RAW "))).containsOnly("raw");
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_comma_only_throws() {
        registry().select(",");
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_double_comma_throws() {
        registry().select(",,");
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_unknown_token_throws() {
        registry().select("raw,bogus");
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_known_type_without_registered_producer_throws() {
        // structure is a known type, but this process only wired a raw producer, so it cannot be asked to produce it.
        new ArtifactRegistry(List.of(new FakeArtifact(ArtifactType.RAW))).select("structure");
    }

    @Test
    public void test_the_whole_catalog_runs_by_default() {
        // raw first, so structure and page on an embedded document read bytes raw's production cached.
        assertThat(types(ArtifactRegistry.withDefaults(new PropertiesProvider().toRecord(ExtractorOptions.class)).select((String) null)))
                .isEqualTo(List.of("raw", "structure", "page"));
        assertThat(types(ArtifactRegistry.withDefaults(new PropertiesProvider().toRecord(ExtractorOptions.class)).select("true")))
                .isEqualTo(List.of("raw", "structure", "page"));
        assertThat(types(ArtifactRegistry.withDefaults(new PropertiesProvider().toRecord(ExtractorOptions.class)).select("raw,structure")))
                .isEqualTo(List.of("raw", "structure"));
    }

    @Test
    public void test_default_catalog_can_be_narrowed_to_one_type() {
        assertThat(types(ArtifactRegistry.withDefaults(new PropertiesProvider().toRecord(ExtractorOptions.class)).select("page")))
                .isEqualTo(List.of("page"));
    }
}
