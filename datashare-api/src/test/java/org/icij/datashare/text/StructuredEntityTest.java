package org.icij.datashare.text;

import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.model.ModelEntity;
import org.junit.Test;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.fest.assertions.Assertions.assertThat;

public class StructuredEntityTest {
    private final ModelEntity bareKeyedSource = new ModelEntity("ftm", "person-1", "Person",
            Set.of("4.10.2"), Set.of("doc-1", "doc-2"),
            Map.of("name", List.of("Jane Doe", "J. Doe"), "birthDate", List.of("1980-04-02")));

    private final ModelEntity datedSource = new ModelEntity("ftm", "person-1", "Person", Set.of("4.10.2"),
            Set.of("doc-1"), Map.of("name", List.of("Jane Doe")), new Date(1_594_210_394_000L), Set.of("bob", "alice"));

    @Test
    public void test_projects_every_field_of_the_model_entity() {
        StructuredEntity entity = StructuredEntity.from(bareKeyedSource);

        assertThat(entity.entityId()).isEqualTo("person-1");
        assertThat(entity.getId()).isEqualTo("ftm_person-1");
        assertThat(entity.model()).isEqualTo("ftm");
        assertThat(entity.modelVersions()).containsOnly("4.10.2");
        assertThat(entity.entityType()).isEqualTo("Person");
        assertThat(entity.documentIds()).containsOnly("doc-1", "doc-2");
        assertThat(entity.properties().get("ftm_name")).containsExactly("Jane Doe", "J. Doe");
        assertThat(entity.properties().get("ftm_birthDate")).containsExactly("1980-04-02");
    }

    @Test
    public void test_the_index_type_is_the_class_name() {
        assertThat(JsonObjectMapper.getType(StructuredEntity.from(bareKeyedSource))).isEqualTo("StructuredEntity");
    }

    @Test
    public void test_serializes_the_namespaced_properties_as_written() {
        Map<String, Object> json = JsonObjectMapper.getJson(StructuredEntity.from(bareKeyedSource));

        assertThat(json.get("model")).isEqualTo("ftm");
        assertThat(json.get("entityId")).isEqualTo("person-1");
        // the namespaced id lives in the _id alone, like NamedEntity's and Document's
        assertThat(json.keySet()).excludes("id");
        assertThat(((Map<?, ?>) json.get("properties")).get("ftm_birthDate")).isEqualTo(List.of("1980-04-02"));
    }

    @Test
    public void test_reads_back_the_document_it_wrote() {
        Map<String, Object> json = JsonObjectMapper.getJson(StructuredEntity.from(bareKeyedSource));

        StructuredEntity read = JsonObjectMapper.getObject(json, StructuredEntity.class);

        assertThat(read).isEqualTo(StructuredEntity.from(bareKeyedSource));
    }

    @Test
    public void test_projects_the_creation_date_and_the_creators() {
        StructuredEntity entity = StructuredEntity.from(datedSource);

        assertThat(entity.createdAt()).isEqualTo(new Date(1_594_210_394_000L));
        assertThat(entity.creators()).containsOnly("alice", "bob");
    }

    @Test
    public void test_serializes_the_creation_date_as_epoch_milliseconds() {
        Map<String, Object> json = JsonObjectMapper.getJson(StructuredEntity.from(datedSource));

        assertThat(json.get("createdAt")).isEqualTo(1_594_210_394_000L);
        assertThat(json.get("creators")).isEqualTo(List.of("alice", "bob"));
    }

    @Test
    public void test_reads_back_a_dated_document() {
        Map<String, Object> json = JsonObjectMapper.getJson(StructuredEntity.from(datedSource));

        assertThat(JsonObjectMapper.getObject(json, StructuredEntity.class)).isEqualTo(StructuredEntity.from(datedSource));
    }

    @Test
    public void test_serializes_the_source_documents_under_their_own_key() {
        SourceDocuments none = SourceDocuments.of(List.of());
        StructuredEntity entity = StructuredEntity.from(bareKeyedSource).withSourceDocuments(none);

        Map<String, Object> json = JsonObjectMapper.getJson(entity);

        assertThat(entity.sourceDocuments()).isEqualTo(none);
        assertThat(entity.entityId()).isEqualTo("person-1");
        assertThat(((Map<?, ?>) json.get("sourceDocuments")).get("path")).isEqualTo(List.of());
    }
}
