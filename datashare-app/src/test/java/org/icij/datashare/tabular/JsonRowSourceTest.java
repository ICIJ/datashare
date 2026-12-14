package org.icij.datashare.tabular;

import static org.junit.Assert.fail;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.fest.assertions.Assertions.assertThat;

public class JsonRowSourceTest {
    private final JsonRowSource source = new JsonRowSource();

    private List<Row> read(String content) throws Exception {
        try (InputStream stream = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
             Rows rows = source.rows(stream, RowSourceOptions.defaults())) {
            return rows.rows().toList();
        }
    }

    @Test
    public void test_reports_no_sheet_because_the_source_has_one_table() throws Exception {
        try (Rows rows = source.rows(
                new ByteArrayInputStream("[{\"id\":1,\"name\":\"ACME\"}]".getBytes(StandardCharsets.UTF_8)),
                RowSourceOptions.defaults())) {
            assertThat(rows.sheet()).isNull();
        }
    }

    @Test
    public void test_supports_json_content_types() {
        assertThat(source.supports("application/json")).isTrue();
        assertThat(source.supports(JsonRowSource.NDJSON_CONTENT_TYPE)).isTrue();
        assertThat(source.supports("text/csv")).isFalse();
    }

    @Test
    public void test_reads_an_array_of_objects() throws Exception {
        List<Row> rows = read("[{\"id\":1,\"name\":\"ACME\"},{\"id\":2,\"name\":\"Globex\"}]");

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).number()).isEqualTo(1L);
        assertThat(rows.get(0).values().get("name")).isEqualTo(List.of("ACME"));
        assertThat(rows.get(1).values().get("id")).isEqualTo(List.of("2"));
    }

    @Test
    public void test_reads_line_delimited_objects() throws Exception {
        List<Row> rows = read("{\"id\":1,\"name\":\"ACME\"}\n{\"id\":2,\"name\":\"Globex\"}\n");

        assertThat(rows).hasSize(2);
        assertThat(rows.get(1).values().get("name")).isEqualTo(List.of("Globex"));
    }

    @Test
    public void test_flattens_nested_objects_to_dotted_columns() throws Exception {
        List<Row> rows = read("[{\"id\":1,\"addr\":{\"city\":\"Paris\",\"zip\":\"75002\"}}]");

        assertThat(rows.get(0).values().get("addr.city")).isEqualTo(List.of("Paris"));
        assertThat(rows.get(0).values().get("addr.zip")).isEqualTo(List.of("75002"));
        assertThat(rows.get(0).values().get("addr")).isNull();
    }

    @Test
    public void test_a_scalar_array_fills_the_column_with_its_values() throws Exception {
        List<Row> rows = read("[{\"id\":1,\"tags\":[\"a\",\"b\"]}]");

        assertThat(rows.get(0).values().get("tags")).isEqualTo(List.of("a", "b"));
    }

    @Test
    public void test_an_array_nested_under_an_object_fills_its_dotted_column() throws Exception {
        List<Row> rows = read("[{\"id\":\"e1\",\"properties\":{\"name\":[\"ACME\",\"Acme SA\"]}}]");

        assertThat(rows.get(0).values().get("properties.name")).isEqualTo(List.of("ACME", "Acme SA"));
    }

    @Test
    public void test_an_empty_array_fills_nothing() throws Exception {
        List<Row> rows = read("[{\"id\":1,\"tags\":[]}]");

        assertThat(rows.get(0).values().get("tags")).isEqualTo(List.of());
    }

    @Test
    public void test_a_null_inside_an_array_reads_as_no_value_at_all() throws Exception {
        List<Row> rows = read("[{\"id\":1,\"tags\":[null,\"a\"]}]");

        assertThat(rows.get(0).values().get("tags")).isEqualTo(List.of("a"));
    }

    @Test
    public void test_a_null_inside_a_nested_array_reads_as_no_value_at_all() throws Exception {
        List<Row> rows = read("[{\"properties\":{\"name\":[null,\"ACME\"]}}]");

        assertThat(rows.get(0).values().get("properties.name")).isEqualTo(List.of("ACME"));
    }

    @Test
    public void test_an_array_of_containers_leaves_its_column_out_of_the_row() throws Exception {
        Map<String, String> columnByContent = Map.of(
                "[{\"id\":1,\"kids\":[{\"n\":1}]}]", "kids",
                "[{\"id\":1,\"pairs\":[[1,2]]}]", "pairs",
                "[{\"id\":1,\"addr\":{\"kids\":[{\"n\":1}]}}]", "addr.kids");
        for (Map.Entry<String, String> arrayValue : columnByContent.entrySet()) {
            Map<String, List<String>> values = read(arrayValue.getKey()).get(0).values();

            assertThat(values.keySet()).containsOnly("id");
        }
    }

    @Test
    public void test_a_column_left_out_for_holding_containers_is_named_on_the_row() throws Exception {
        Row row = read("[{\"id\":1,\"properties\":{\"owner\":[{\"id\":\"p1\"}],\"asset\":[[1,2]],\"name\":[\"ACME\"]}}]").get(0);

        assertThat(row.unreadable()).containsOnly("properties.owner", "properties.asset");
    }

    @Test
    public void test_null_becomes_the_empty_string() throws Exception {
        List<Row> rows = read("[{\"id\":1,\"name\":null}]");

        assertThat(rows.get(0).values().get("name")).isEqualTo(List.of(""));
    }

    @Test
    public void test_records_may_carry_different_keys() throws Exception {
        List<Row> rows = read("[{\"id\":1},{\"id\":2,\"name\":\"Globex\"}]");

        assertThat(rows.get(0).values().get("name")).isNull();
        assertThat(rows.get(1).values().get("name")).isEqualTo(List.of("Globex"));
    }

    @Test
    public void test_empty_array_is_empty_not_an_error() throws Exception {
        assertThat(read("[]")).isEmpty();
    }

    @Test
    public void test_a_record_that_is_not_an_object_fails() throws Exception {
        try {
            read("[1,2,3]");
            throw new AssertionError("expected an IllegalArgumentException");
        } catch (IllegalArgumentException failure) {
            assertThat(failure.getMessage()).contains("row 1");
        }
    }

    @Test
    public void test_a_top_level_scalar_fails() throws Exception {
        try {
            read("42");
            throw new AssertionError("expected an IllegalArgumentException");
        } catch (IllegalArgumentException failure) {
            assertThat(failure.getMessage()).contains("row 1");
        }
    }

    @Test
    public void test_content_after_the_root_array_is_refused() throws Exception {
        try {
            read("[{\"a\":1}] {\"b\":2}");
            fail("two dumps concatenated must not import the first one and report success");
        } catch (IllegalArgumentException failure) {
            assertThat(failure.getMessage()).contains("content after the end of the json array");
        }
    }

    @Test
    public void test_content_after_an_empty_root_array_is_refused() throws Exception {
        try {
            read("[]\n[{\"id\":1}]");
            fail("an empty array must not turn off the trailing-content check");
        } catch (IllegalArgumentException failure) {
            assertThat(failure.getMessage()).contains("content after the end of the json array");
        }
    }

    @Test
    public void test_a_deeply_nested_record_still_flattens() throws Exception {
        StringBuilder open = new StringBuilder("[{");
        for (int level = 0; level < 30; level++) {
            open.append("\"k").append(level).append("\":{");
        }
        String json = open + "\"leaf\":1" + "}".repeat(31) + "]";

        assertThat(read(json).get(0).values().keySet().iterator().next())
                .isEqualTo("k0.k1.k2.k3.k4.k5.k6.k7.k8.k9.k10.k11.k12.k13.k14.k15.k16.k17.k18.k19"
                        + ".k20.k21.k22.k23.k24.k25.k26.k27.k28.k29.leaf");
    }

    @Test
    public void test_an_empty_source_is_refused() throws Exception {
        for (String empty : List.of("", "   ")) {
            try {
                read(empty);
                fail("an export truncated to nothing must not import as a clean success");
            } catch (IllegalArgumentException failure) {
                assertThat(failure.getMessage()).contains("the source is empty");
            }
        }
    }

    // The reader takes a user-supplied dump, not an HTTP body, so a single field larger than
    // Jackson's 20 MB default cap has to read rather than fail the whole import.
    @Test
    public void test_reads_a_string_larger_than_jacksons_default_cap() throws Exception {
        String blob = "x".repeat(20_000_001);

        List<Row> rows = read("{\"blob\":\"" + blob + "\"}");

        assertThat(rows.get(0).values().get("blob")).isEqualTo(List.of(blob));
    }
}
