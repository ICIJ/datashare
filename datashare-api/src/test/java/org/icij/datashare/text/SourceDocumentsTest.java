package org.icij.datashare.text;

import org.icij.datashare.json.JsonObjectMapper;
import org.junit.Test;

import java.nio.file.Path;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.text.DocumentBuilder.createDoc;

public class SourceDocumentsTest {
    private final Document pdf = createDoc("doc-1").with(Path.of("/data/leak/emails/a.pdf"))
            .ofContentType("application/pdf").with(ContentTypeCategory.DOCUMENT).with(Language.FRENCH).withExtractionLevel((short) 1)
            .extractedAt(new Date(1_594_210_394_000L))
            .with(Map.of("tika_metadata_dcterms_created", "2019-03-04T05:06:07Z")).build();
    private final Document bare = createDoc("doc-2").with(Path.of("/data/leak/notes/b.txt")).with((Language) null)
            .extractedAt(new Date(1_594_210_394_000L)).build();

    @Test
    public void test_folds_the_distinct_values_of_every_document() {
        SourceDocuments folded = SourceDocuments.of(List.of(pdf, bare));

        assertThat(folded.path()).containsOnly("/data/leak/emails/a.pdf", "/data/leak/notes/b.txt");
        assertThat(folded.dirname()).containsOnly("/data/leak/emails", "/data/leak/notes");
        assertThat(folded.contentType()).containsOnly("application/pdf", "text/plain");
        assertThat(folded.contentTypeCategory()).containsOnly(ContentTypeCategory.DOCUMENT);
        assertThat(folded.extractionLevel()).containsOnly((short) 0, (short) 1);
        assertThat(folded.extractionDate()).containsOnly(new Date(1_594_210_394_000L));
    }

    @Test
    public void test_a_document_without_language_or_metadata_adds_no_null() {
        SourceDocuments folded = SourceDocuments.of(List.of(pdf, bare));

        assertThat(folded.language()).containsOnly(Language.FRENCH);
        assertThat(folded.metadata().get("tika_metadata_dcterms_created")).containsOnly("2019-03-04T05:06:07Z");
    }

    @Test
    public void test_a_list_valued_creation_date_folds_every_value() {
        List<String> dates = List.of("2019-05-03T12:00:00Z", "2019-06-04T13:00:00Z");
        Document listed = createDoc("doc-3").with(Path.of("/data/leak/c.pdf"))
                .with(Map.of("tika_metadata_dcterms_created", dates)).build();

        SourceDocuments folded = SourceDocuments.of(List.of(listed));

        assertThat(folded.metadata().get("tika_metadata_dcterms_created"))
                .containsOnly("2019-05-03T12:00:00Z", "2019-06-04T13:00:00Z");
    }

    @Test
    public void test_no_document_folds_to_empty_values() {
        SourceDocuments folded = SourceDocuments.of(List.of());

        assertThat(folded.path()).isEmpty();
        assertThat(folded.metadata().get("tika_metadata_dcterms_created")).isEmpty();
    }

    @Test
    public void test_serializes_like_the_documents_index() throws Exception {
        SourceDocuments folded = SourceDocuments.of(List.of(pdf));

        String written = JsonObjectMapper.getMapper().writeValueAsString(folded);
        Map<String, Object> json = JsonObjectMapper.getMapper().readValue(written, Map.class);

        assertThat(json.get("path")).isEqualTo(List.of("/data/leak/emails/a.pdf"));
        assertThat(json.get("contentTypeCategory")).isEqualTo(List.of("DOCUMENT"));
        assertThat(json.get("language")).isEqualTo(List.of("FRENCH"));
        assertThat(json.get("extractionLevel")).isEqualTo(List.of(1));
        assertThat(json.get("extractionDate")).isEqualTo(List.of("2020-07-08T12:13:14.000Z"));
        assertThat(json.get("metadata")).isEqualTo(Map.of("tika_metadata_dcterms_created", List.of("2019-03-04T05:06:07Z")));
    }
}
