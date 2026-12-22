package org.icij.datashare.model;

import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import org.elasticsearch.client.Request;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.test.ElasticsearchRule;
import org.icij.datashare.test.LogbackAppenderWrapper;
import org.icij.datashare.text.ContentTypeCategory;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Language;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.SourceDocuments;
import org.icij.datashare.text.StructuredEntity;
import org.icij.datashare.text.indexing.SearchQuery;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.elasticsearch.ElasticsearchIndexer;
import org.icij.datashare.user.User;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.text.DocumentBuilder.createDoc;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

public class EntitiesIndexRebuilderTest {
    @ClassRule public static ElasticsearchRule es = new ElasticsearchRule();
    private final ElasticsearchIndexer indexer = new ElasticsearchIndexer(es.client, new PropertiesProvider())
            .withRefresh(Refresh.True);
    private final InMemoryStatements statements = new InMemoryStatements();
    private final EntitiesIndexRebuilder rebuilder = new EntitiesIndexRebuilder(indexer, statements);

    @Before
    public void setUp() throws IOException {
        es.delete("prj", Project.entitiesIndex("prj"));
    }

    @After
    public void tearDown() throws IOException {
        es.delete("prj", Project.entitiesIndex("prj"));
    }

    @Test
    public void test_rebuild_creates_the_index_when_it_does_not_exist() throws Exception {
        statements.entities.add(entity("person-1", "Jane Doe"));

        assertThat(rebuilder.rebuild("prj")).isEqualTo(1);

        assertThat(indexer.exists(Project.entitiesIndex("prj"))).isTrue();
        assertThat(search("{\"query\":{\"match_all\":{}}}")).contains("person-1");
    }

    @Test
    public void test_the_rebuilt_entity_is_searchable_by_an_exact_property_value() throws Exception {
        statements.entities.add(entity("person-1", "Jane Doe"));
        rebuilder.rebuild("prj");

        assertThat(search("{\"query\":{\"term\":{\"properties.ftm_name\":\"Jane Doe\"}}}")).contains("person-1");
    }

    @Test
    public void test_the_rebuilt_entity_is_searchable_by_a_folded_property_value() throws Exception {
        statements.entities.add(entity("person-2", "Émile Zola"));
        rebuilder.rebuild("prj");

        assertThat(search("{\"query\":{\"match\":{\"properties.ftm_name.text\":\"emile\"}}}")).contains("person-2");
    }

    @Test
    public void test_the_rebuilt_entity_is_searchable_by_type_and_document() throws Exception {
        statements.entities.add(entity("person-1", "Jane Doe"));
        rebuilder.rebuild("prj");

        assertThat(search("{\"query\":{\"term\":{\"entityType\":\"Person\"}}}")).contains("person-1");
        assertThat(search("{\"query\":{\"term\":{\"documentIds\":\"doc-1\"}}}")).contains("person-1");
    }

    @Test
    public void test_a_second_rebuild_drops_an_entity_that_left_the_store() throws Exception {
        statements.entities.add(entity("person-1", "Jane Doe"));
        statements.entities.add(entity("person-2", "John Doe"));
        rebuilder.rebuild("prj");

        statements.entities.remove(1);
        assertThat(rebuilder.rebuild("prj")).isEqualTo(1);

        String all = search("{\"query\":{\"match_all\":{}}}");
        assertThat(all).contains("person-1");
        assertThat(all).doesNotContain("person-2");
    }

    @Test
    public void test_a_date_shaped_value_does_not_poison_a_later_non_date_value_in_the_same_property() throws Exception {
        statements.entities.add(birthDate("person-1", "1980-04-02"));
        statements.entities.add(birthDate("person-2", "circa 1980"));

        rebuilder.rebuild("prj");

        String all = search("{\"query\":{\"match_all\":{}}}");
        assertThat(all).contains("person-1");
        assertThat(all).contains("person-2");
    }

    @Test
    public void test_indexes_more_entities_than_one_chunk() throws Exception {
        IntStream.range(0, 2500).forEach(i -> statements.entities.add(entity("person-" + i, "Name " + i)));

        assertThat(rebuilder.rebuild("prj")).isEqualTo(2500);

        assertThat(search("{\"query\":{\"match_all\":{}},\"track_total_hits\":true}"))
                .contains("\"value\":2500,\"relation\":\"eq\"");
    }

    @Test
    public void test_rebuild_fails_when_a_bulk_write_is_rejected() throws Exception {
        statements.entities.add(entity("person-1", "Jane Doe"));
        Indexer rejecting = spy(indexer);
        doReturn(false).when(rejecting).bulkAdd(anyString(), anyList());

        EntitiesIndexRebuilder rebuilder = new EntitiesIndexRebuilder(rejecting, statements);
        BulkAddRejected rejected = assertThrows(BulkAddRejected.class, () -> rebuilder.rebuild("prj"));

        assertThat(rejected.indexName).isEqualTo(Project.entitiesIndex("prj"));
        assertThat(rejected.entityCount).isEqualTo(1);
    }

    @Test
    public void test_rebuild_refuses_a_null_project_id() {
        try {
            rebuilder.rebuild(null);
            fail("should have refused a null project id");
        } catch (IllegalArgumentException e) {
            assertThat(e.getMessage()).contains("null");
        } catch (IOException e) {
            fail("should have refused the id before reaching elasticsearch");
        }
    }

    @Test
    public void test_rebuild_refuses_a_project_id_that_is_not_a_project_name() {
        try {
            rebuilder.rebuild("*");
            fail("should have refused a wildcard project id");
        } catch (IllegalArgumentException e) {
            assertThat(e.getMessage()).contains("*");
        } catch (IOException e) {
            fail("should have refused the id before reaching elasticsearch");
        }
    }

    @Test
    public void test_a_type_clash_is_refused_before_the_index_is_dropped() throws Exception {
        statements.entities.add(entity("person-1", "Jane Doe"));
        rebuilder.rebuild("prj");
        statements.clashes.add("e-1");

        EntityTypeClash clash = assertThrows(EntityTypeClash.class, () -> rebuilder.rebuild("prj"));

        assertThat(clash.entityIds).containsOnly("e-1");
        assertThat(search("{\"query\":{\"match_all\":{}}}")).contains("person-1");
    }

    @Test
    public void test_rebuild_repairs_an_index_created_with_the_wrong_mappings() throws Exception {
        Request create = new Request("PUT", "/" + Project.entitiesIndex("prj"));
        create.setJsonEntity("{\"mappings\":{\"properties\":{\"id\":{\"type\":\"integer\"}}}}");
        ((RestClientTransport) es.client._transport()).restClient().performRequest(create);
        statements.entities.add(entity("person-1", "Jane Doe"));

        assertThat(rebuilder.rebuild("prj")).isEqualTo(1);

        assertThat(search("{\"query\":{\"term\":{\"properties.ftm_name\":\"Jane Doe\"}}}")).contains("person-1");
    }

    // a "properties.*" default_field would pass this and still blow the 1024-clause limit in production
    @Test
    public void test_the_rebuilt_entity_is_searchable_without_naming_a_field() throws Exception {
        statements.entities.add(entity("person-1", "Jane Doe"));
        rebuilder.rebuild("prj");

        assertThat(search("{\"query\":{\"query_string\":{\"query\":\"jane OR nobody\"}}}")).contains("person-1");
        assertThat(search("{\"query\":{\"query_string\":{\"query\":\"Person\"}}}")).contains("person-1");
        assertThat(search("{\"query\":{\"query_string\":{\"query\":\"doc-1\"}}}")).contains("person-1");
    }

    @Test
    public void test_the_rebuilt_entities_sort_by_creation_date() throws Exception {
        statements.entities.add(written("person-new", new Date(2_000_000L), "alice"));
        statements.entities.add(written("person-old", new Date(1_000_000L), "alice"));
        rebuilder.rebuild("prj");

        String sorted = search("{\"query\":{\"match_all\":{}},\"sort\":[{\"createdAt\":\"asc\"}]}");

        assertThat(sorted.indexOf("person-old")).isGreaterThan(-1);
        assertThat(sorted.indexOf("person-old")).isLessThan(sorted.indexOf("person-new"));
    }

    @Test
    public void test_the_rebuilt_entity_is_searchable_by_creator() throws Exception {
        statements.entities.add(written("person-1", new Date(1_000_000L), "alice", "bob"));
        statements.entities.add(written("person-2", new Date(1_000_000L), "carol"));
        rebuilder.rebuild("prj");

        String found = search("{\"query\":{\"term\":{\"creators\":\"bob\"}}}");

        assertThat(found).contains("person-1");
        assertThat(found).doesNotContain("person-2");
    }

    @Test
    public void test_an_entity_without_creation_date_is_still_indexed_and_sorted_last() throws Exception {
        statements.entities.add(entity("person-undated", "Jane Doe"));
        statements.entities.add(written("person-dated", new Date(1_000_000L)));

        assertThat(rebuilder.rebuild("prj")).isEqualTo(2);

        String sorted = search("{\"query\":{\"match_all\":{}},\"sort\":[{\"createdAt\":\"asc\"}]}");
        assertThat(sorted.indexOf("person-dated")).isGreaterThan(-1);
        assertThat(sorted.indexOf("person-dated")).isLessThan(sorted.indexOf("person-undated"));
    }

    @Test
    public void test_the_rebuilt_entity_is_filterable_by_its_source_document_properties() throws Exception {
        addDocument(pdf("doc-1"));
        statements.entities.add(found("person-1", "doc-1"));
        rebuilder.rebuild("prj");

        assertThat(search(term("sourceDocuments.dirname", "\"/data/leak/emails\""))).contains("person-1");
        assertThat(search(term("sourceDocuments.dirname.tree", "\"/data/leak\""))).contains("person-1");
        assertThat(search(term("sourceDocuments.contentType", "\"application/pdf\""))).contains("person-1");
        assertThat(search(term("sourceDocuments.contentTypeCategory", "\"DOCUMENT\""))).contains("person-1");
        assertThat(search(term("sourceDocuments.language", "\"FRENCH\""))).contains("person-1");
        assertThat(search(term("sourceDocuments.extractionLevel", "1"))).contains("person-1");
        assertThat(search(term("sourceDocuments.extractionDate", "\"2020-07-08T12:13:14.000Z\""))).contains("person-1");
        assertThat(search(term("sourceDocuments.metadata.tika_metadata_dcterms_created", "\"2019-03-04T05:06:07Z\"")))
                .contains("person-1");
    }

    @Test
    public void test_an_entity_found_in_two_documents_holds_the_values_of_both() throws Exception {
        addDocument(pdf("doc-1"));
        addDocument(createDoc("doc-2").with(Path.of("/data/leak/notes/doc-2.txt")).build());
        statements.entities.add(found("person-1", "doc-1", "doc-2"));
        statements.entities.add(found("person-2", "doc-2"));
        rebuilder.rebuild("prj");

        String inPdf = search(term("sourceDocuments.contentType", "\"application/pdf\""));
        String inText = search(term("sourceDocuments.contentType", "\"text/plain\""));

        assertThat(inPdf).contains("person-1");
        assertThat(inPdf).doesNotContain("person-2");
        assertThat(inText).contains("person-1");
        assertThat(inText).contains("person-2");
    }

    @Test
    public void test_a_document_never_categorized_leaves_the_category_out() throws Exception {
        addDocument(createDoc("doc-2").with(Path.of("/data/leak/notes/doc-2.txt")).build());
        statements.entities.add(found("person-2", "doc-2"));
        rebuilder.rebuild("prj");

        assertThat(search("{\"query\":{\"exists\":{\"field\":\"sourceDocuments.contentTypeCategory\"}}}"))
                .doesNotContain("person-2");
    }

    @Test
    public void test_a_document_missing_from_the_index_contributes_nothing() throws Exception {
        addDocument(pdf("doc-1"));
        statements.entities.add(found("person-1", "doc-1", "doc-gone"));

        assertThat(rebuilder.rebuild("prj")).isEqualTo(1);

        assertThat(search(term("sourceDocuments.language", "\"FRENCH\""))).contains("person-1");
    }

    @Test
    public void test_a_project_without_a_documents_index_still_gets_its_entities() throws Exception {
        statements.entities.add(found("person-1", "doc-1"));

        assertThat(rebuilder.rebuild("prj")).isEqualTo(1);

        assertThat(search("{\"query\":{\"match_all\":{}}}")).contains("person-1");
        assertThat(search("{\"query\":{\"exists\":{\"field\":\"sourceDocuments.dirname\"}}}")).doesNotContain("person-1");
    }

    @Test
    public void test_source_documents_are_fetched_beyond_one_batch() throws Exception {
        for (int i = 0; i < 5; i++) {
            addDocument(createDoc("doc-" + i).with(Path.of("/data/leak/dir-" + i + "/doc-" + i + ".pdf")).build());
        }
        statements.entities.add(found("person-1", "doc-0", "doc-1", "doc-2", "doc-3", "doc-4"));
        int documentBatchSize = 2;
        new EntitiesIndexRebuilder(indexer, statements, documentBatchSize, EntitiesIndexRebuilder.BULK_BYTES,
                                   EntitiesIndexRebuilder.MAX_SOURCE_DOCUMENTS).rebuild("prj");

        for (int i = 0; i < 5; i++) {
            assertThat(search(term("sourceDocuments.dirname", "\"/data/leak/dir-" + i + "\""))).contains("person-1");
        }
    }

    @Test
    public void test_an_entity_over_the_byte_budget_is_indexed_without_its_source_documents() throws Exception {
        addDocument(pdf("doc-a"));
        addDocument(pdf("doc-b"));
        String[] bigDocuments = new String[3];
        for (int i = 0; i < 3; i++) {
            String directory = "/data/leak/" + "x".repeat(2000) + "-" + i;
            addDocument(createDoc("big-" + i).with(Path.of(directory + "/big-" + i + ".txt")).build());
            bigDocuments[i] = "big-" + i;
        }
        statements.entities.add(found("person-before", "doc-a"));
        statements.entities.add(found("person-big", bigDocuments));
        statements.entities.add(found("person-after", "doc-b"));
        long budget = 4 * 1024;
        Indexer counting = spy(indexer);

        int written = new EntitiesIndexRebuilder(counting, statements, SourceDocumentsFetcher.BATCH_SIZE, budget,
                                                 EntitiesIndexRebuilder.MAX_SOURCE_DOCUMENTS).rebuild("prj");

        assertThat(written).isEqualTo(3);
        verify(counting, times(1)).bulkAdd(anyString(), anyList());
        String inPdf = search(term("sourceDocuments.contentType", "\"application/pdf\""));
        assertThat(inPdf).contains("person-before");
        assertThat(inPdf).contains("person-after");
        assertThat(search(term("sourceDocuments.contentType", "\"text/plain\""))).doesNotContain("person-big");
        assertThat(search(term("documentIds", "\"big-2\""))).contains("person-big");
    }

    @Test
    public void test_entities_that_fit_the_budget_one_at_a_time_go_in_one_bulk_each() throws Exception {
        long oneAndAHalfEntities = threeSameSizeEntities() * 3 / 2;
        Indexer counting = spy(indexer);

        int written = rebuilder(counting, oneAndAHalfEntities).rebuild("prj");

        assertThat(written).isEqualTo(3);
        verify(counting, times(3)).bulkAdd(anyString(), anyList());
        assertThat(search("{\"query\":{\"match_all\":{}},\"track_total_hits\":true}"))
                .contains("\"value\":3,\"relation\":\"eq\"");
    }

    @Test
    public void test_entities_that_fit_the_budget_two_at_a_time_share_a_bulk() throws Exception {
        long twoAndAHalfEntities = threeSameSizeEntities() * 5 / 2;
        Indexer counting = spy(indexer);

        int written = rebuilder(counting, twoAndAHalfEntities).rebuild("prj");

        assertThat(written).isEqualTo(3);
        verify(counting, times(2)).bulkAdd(anyString(), anyList());
    }

    @Test
    public void test_an_entity_over_the_budget_without_its_source_documents_is_skipped() throws Exception {
        statements.entities.add(entity("person-small", "Jane Doe"));
        String hugeName = "x".repeat(8 * 1024);
        statements.entities.add(entity("person-huge", hugeName));
        long budget = 4 * 1024;
        Indexer counting = spy(indexer);

        int written = rebuilder(counting, budget).rebuild("prj");

        assertThat(written).isEqualTo(1);
        String all = search("{\"query\":{\"match_all\":{}}}");
        assertThat(all).contains("person-small");
        assertThat(all).doesNotContain("person-huge");
    }

    @Test
    public void test_a_chunk_of_only_skipped_entities_sends_no_bulk() throws Exception {
        String hugeName = "x".repeat(8 * 1024);
        statements.entities.add(entity("person-huge", hugeName));
        long budget = 4 * 1024;
        Indexer counting = spy(indexer);

        int written = rebuilder(counting, budget).rebuild("prj");

        assertThat(written).isEqualTo(0);
        verify(counting, never()).bulkAdd(anyString(), anyList());
    }

    @Test
    public void test_an_entity_over_the_document_cap_is_indexed_without_fetching_its_documents() throws Exception {
        addDocument(pdf("doc-a"));
        addDocument(pdf("doc-b"));
        addDocument(pdf("doc-c"));
        statements.entities.add(found("person-many", "doc-a", "doc-b", "doc-c"));
        int maxSourceDocuments = 2;
        Indexer counting = spy(indexer);
        EntitiesIndexRebuilder capped = new EntitiesIndexRebuilder(counting, statements,
                SourceDocumentsFetcher.BATCH_SIZE, EntitiesIndexRebuilder.BULK_BYTES, maxSourceDocuments);

        int written = capped.rebuild("prj");

        assertThat(written).isEqualTo(1);
        verify(counting, never()).search(anyList(), eq(Document.class), any(SearchQuery.class));
        assertThat(search(term("documentIds", "\"doc-c\""))).contains("person-many");
        assertThat(search(term("sourceDocuments.contentType", "\"application/pdf\""))).doesNotContain("person-many");
    }

    @Test
    public void test_an_entity_at_the_document_cap_keeps_its_source_documents() throws Exception {
        addDocument(pdf("doc-a"));
        addDocument(pdf("doc-b"));
        statements.entities.add(found("person-two", "doc-a", "doc-b"));
        int maxSourceDocuments = 2;
        EntitiesIndexRebuilder capped = new EntitiesIndexRebuilder(indexer, statements,
                SourceDocumentsFetcher.BATCH_SIZE, EntitiesIndexRebuilder.BULK_BYTES, maxSourceDocuments);

        capped.rebuild("prj");

        assertThat(search(term("sourceDocuments.contentType", "\"application/pdf\""))).contains("person-two");
    }

    @Test
    public void test_a_chunk_closes_once_its_entities_reach_the_document_cap() throws Exception {
        addDocument(pdf("doc-a"));
        addDocument(pdf("doc-b"));
        addDocument(pdf("doc-c"));
        statements.entities.add(found("person-a", "doc-a"));
        statements.entities.add(found("person-b", "doc-b"));
        statements.entities.add(found("person-c", "doc-c"));
        int maxSourceDocuments = 2;
        Indexer counting = spy(indexer);
        EntitiesIndexRebuilder capped = new EntitiesIndexRebuilder(counting, statements,
                SourceDocumentsFetcher.BATCH_SIZE, EntitiesIndexRebuilder.BULK_BYTES, maxSourceDocuments);

        capped.rebuild("prj");

        verify(counting, times(2)).search(anyList(), eq(Document.class), any(SearchQuery.class));
        String inPdf = search(term("sourceDocuments.contentType", "\"application/pdf\""));
        assertThat(inPdf).contains("person-a");
        assertThat(inPdf).contains("person-c");
    }

    @Test
    public void test_an_entity_over_the_document_cap_and_the_budget_does_not_claim_to_drop_its_source_documents()
            throws Exception {
        String[] longIds = new String[3];
        for (int i = 0; i < 3; i++) {
            longIds[i] = "d".repeat(2000) + "-" + i;
        }
        statements.entities.add(found("person-huge", longIds));
        long budget = 4 * 1024;
        int maxSourceDocuments = 2;
        LogbackAppenderWrapper logs = new LogbackAppenderWrapper();

        try {
            new EntitiesIndexRebuilder(indexer, statements, SourceDocumentsFetcher.BATCH_SIZE, budget,
                                       maxSourceDocuments).rebuild("prj");

            assertThat(logs.logs().stream().noneMatch(log -> log.contains("dropping its source documents"))).isTrue();
        } finally {
            logs.reset();
        }
    }

    private long threeSameSizeEntities() throws IOException {
        ModelEntity first = entity("person-1", "Jane Doe");
        statements.entities.add(first);
        statements.entities.add(entity("person-2", "John Doe"));
        statements.entities.add(entity("person-3", "Joan Doe"));
        SourceDocuments noDocuments = SourceDocuments.of(List.of());
        StructuredEntity indexed = StructuredEntity.from(first, noDocuments);
        byte[] json = JsonObjectMapper.getMapper().writeValueAsBytes(indexed);
        return json.length;
    }

    private EntitiesIndexRebuilder rebuilder(Indexer indexer, long bulkBytes) {
        return new EntitiesIndexRebuilder(indexer, statements, SourceDocumentsFetcher.BATCH_SIZE, bulkBytes,
                                          EntitiesIndexRebuilder.MAX_SOURCE_DOCUMENTS);
    }

    private void addDocument(Document document) throws IOException {
        indexer.createIndex("prj");
        indexer.add("prj", document);
    }

    private static Document pdf(String id) {
        return createDoc(id).with(Path.of("/data/leak/emails/" + id + ".pdf")).ofContentType("application/pdf")
                .with(ContentTypeCategory.DOCUMENT).with(Language.FRENCH).withExtractionLevel((short) 1)
                .extractedAt(new Date(1_594_210_394_000L))
                .with(Map.of("tika_metadata_dcterms_created", "2019-03-04T05:06:07Z")).build();
    }

    private static ModelEntity found(String id, String... documentIds) {
        return new ModelEntity("ftm", id, "Person", Set.of("4.10.2"), Set.of(documentIds), Map.of("name", List.of(id)));
    }

    private static String term(String field, String jsonValue) {
        return "{\"query\":{\"term\":{\"" + field + "\":" + jsonValue + "}}}";
    }

    private String search(String query) throws IOException {
        return indexer.executeRaw("POST", Project.entitiesIndex("prj") + "/_search", query);
    }

    private static ModelEntity written(String id, Date createdAt, String... creators) {
        return new ModelEntity("ftm", id, "Person", Set.of("4.10.2"), Set.of("doc-1"), Map.of("name", List.of(id)),
                               createdAt, Set.of(creators));
    }

    private static ModelEntity bareKeyed(String id, String property, String value) {
        return new ModelEntity("ftm", id, "Person", Set.of("4.10.2"), Set.of("doc-1"),
                Map.of(property, List.of(value)));
    }

    private static ModelEntity entity(String id, String name) {
        return bareKeyed(id, "name", name);
    }

    private static ModelEntity birthDate(String id, String value) {
        return bareKeyed(id, "birthDate", value);
    }

    private static class InMemoryStatements implements StatementRepository {
        private final List<ModelEntity> entities = new ArrayList<>();
        private final List<String> clashes = new ArrayList<>();

        @Override
        public int save(String projectId, String runId, Stream<Statement> statements) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteBySheet(String projectId, String documentId, String sheet) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Replaced replace(String projectId, String runId, User user, String documentId, String sheet,
                                Stream<Statement> statements, boolean verbatimIds,
                                Runnable beforeCommit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <R> R entities(String projectId, Function<Stream<ModelEntity>, R> consumer) {
            return consumer.apply(entities.stream());
        }

        @Override
        public List<String> typeClashes(String projectId) {
            return clashes;
        }

        @Override
        public Optional<ModelEntity> entity(String projectId, String entityId) {
            return entities.stream().filter(e -> e.id().equals(entityId)).findFirst();
        }
    }
}
