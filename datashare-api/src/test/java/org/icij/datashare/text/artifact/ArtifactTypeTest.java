package org.icij.datashare.text.artifact;

import org.junit.Test;

import java.util.Map;

import static org.fest.assertions.Assertions.assertThat;

public class ArtifactTypeTest {
    @Test
    public void test_token_is_stable_lowercase_name() {
        assertThat(ArtifactType.RAW.token()).isEqualTo("raw");
        assertThat(ArtifactType.STRUCTURE.token()).isEqualTo("structure");
    }

    @Test
    public void test_task_input_is_type_token_and_version() {
        assertThat(ArtifactType.RAW.fingerprint(1)).isEqualTo(Map.of("type", "raw", "version", 1));
        assertThat(ArtifactType.STRUCTURE.fingerprint(2)).isEqualTo(Map.of("type", "structure", "version", 2));
    }

    @Test
    public void test_from_token_is_case_insensitive_and_trimmed() {
        assertThat(ArtifactType.fromToken("raw")).isEqualTo(ArtifactType.RAW);
        assertThat(ArtifactType.fromToken("  RAW  ")).isEqualTo(ArtifactType.RAW);
        assertThat(ArtifactType.fromToken("Structure")).isEqualTo(ArtifactType.STRUCTURE);
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_from_token_rejects_unknown() {
        ArtifactType.fromToken("bogus");
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_from_token_rejects_null() {
        ArtifactType.fromToken(null);
    }

    @Test
    public void test_tokens_lists_all_known_types() {
        assertThat(ArtifactType.tokens()).contains("raw").contains("structure");
    }

    @Test
    public void test_page_token_is_singular_matching_the_serving_route() {
        assertThat(ArtifactType.PAGE.token()).isEqualTo("page");
        assertThat(ArtifactType.fromToken("page")).isEqualTo(ArtifactType.PAGE);
        assertThat(ArtifactType.fromToken(" PAGE ")).isEqualTo(ArtifactType.PAGE);
        assertThat(ArtifactType.tokens()).contains("page");
    }
}
