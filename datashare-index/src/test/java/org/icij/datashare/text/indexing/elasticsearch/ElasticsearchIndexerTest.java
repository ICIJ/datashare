package org.icij.datashare.text.indexing.elasticsearch;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.Script;
import co.elastic.clients.elasticsearch.core.GetRequest;
import co.elastic.clients.elasticsearch.core.UpdateRequest;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import org.apache.http.ConnectionClosedException;
import org.apache.http.util.EntityUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.elasticsearch.client.Response;
import org.icij.datashare.json.JsonObjectMapper;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.icij.datashare.Entity;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.test.ElasticsearchRule;
import org.icij.datashare.text.ContentTypeCategory;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.DocumentBuilder;
import org.icij.datashare.text.Duplicate;
import org.icij.datashare.text.Language;
import org.icij.datashare.text.NamedEntity;
import org.icij.datashare.text.indexing.ExtractedText;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.text.indexing.SearchQuery;
import org.icij.datashare.text.indexing.SearchedText;
import org.junit.Before;
import org.junit.After;
import org.junit.ClassRule;
import org.junit.Test;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.text.Document.Status.DONE;
import static org.icij.datashare.text.Document.Status.INDEXED;
import static org.icij.datashare.text.DocumentBuilder.createDoc;
import static org.icij.datashare.text.Language.ENGLISH;
import static org.icij.datashare.text.Language.FRENCH;
import static org.icij.datashare.text.NamedEntity.Category.ORGANIZATION;
import static org.icij.datashare.text.NamedEntity.Category.PERSON;
import static org.icij.datashare.text.NamedEntity.create;
import static org.icij.datashare.text.Project.project;
import static org.icij.datashare.text.Tag.tag;
import static org.icij.datashare.text.indexing.ScrollQueryBuilder.createScrollQuery;
import static org.icij.datashare.text.nlp.Pipeline.Type.CORENLP;
import static org.icij.datashare.text.nlp.Pipeline.Type.OPENNLP;
import static org.icij.datashare.text.nlp.Pipeline.Type.SPACY;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

public class ElasticsearchIndexerTest {
    static final String KEEP_ALIVE = "60000ms";
    @ClassRule
    public static ElasticsearchRule es = new ElasticsearchRule(3);
    private final ElasticsearchIndexer indexer = new ElasticsearchIndexer(es.client, new PropertiesProvider()).withRefresh(Refresh.True);

    @After
    public void tearDown() throws Exception {
        es.removeAll();
    }

    // both hooks, not just @After: a run killed before the teardown leaves the index behind and
    // createEntitiesIndex would then answer false
    @Before
    public void setUpEntities() throws IOException {
        es.delete("prj-entities", "prj-entities.entities");
    }

    @After
    public void tearDownEntities() throws IOException {
        es.delete("prj-entities", "prj-entities.entities");
    }

    @Test
    public void test_get_unknown_document() {
        Document doc = indexer.get(es.getIndexName(), "unknown");
        assertThat(doc).isNull();
    }

    @Test
    public void test_get_by_reference_with_and_without_routing() throws IOException {
        Document root = createDoc("root").build();
        Document embedded = createDoc("embedded").withParentId(root.getId()).withRootId(root.getId()).build();
        indexer.bulkAdd(es.getIndexName(), asList(root, embedded));

        assertThat(indexer.get(es.getIndexName(), DocReference.parse("root"))).isEqualTo(root);
        assertThat(indexer.get(es.getIndexName(), DocReference.parse("embedded|root"))).isEqualTo(embedded);
    }

    @Test
    public void test_get_unknown_reference_is_null() {
        assertThat(indexer.get(es.getIndexName(), DocReference.parse("unknownId"))).isNull();
    }

    @Test
    public void test_bulk_add() throws IOException {
        Document doc1 = createDoc("doc1").build();
        assertThat(indexer.bulkAdd(es.getIndexName(), asList(doc1, createDoc("doc2").build()))).isTrue();

        assertThat(((Document) indexer.get(es.getIndexName(), "doc1"))).isEqualTo(doc1);
        assertThat(((Document) indexer.get(es.getIndexName(), "doc2"))).isNotNull();
    }

    @Test
    public void test_bulk_add_with_root_document() throws IOException {
        Document root = createDoc("root").build();
        assertThat(indexer.bulkAdd(es.getIndexName(), asList(createDoc("doc1").withParentId(root.getId()).withRootId(root.getId()).build(), createDoc("doc2").withParentId(root.getId()).withRootId(root.getId()).build()))).isTrue();

        assertThat(((Document) indexer.get(es.getIndexName(), "doc1")).getRootDocument()).isEqualTo(root.getId());
        assertThat(((Document) indexer.get(es.getIndexName(), "doc2")).getRootDocument()).isEqualTo(root.getId());
        assertThat(Objects.requireNonNull(es.client.get(GetRequest.of(d -> d.index(es.getIndexName()).id("doc1")), Document.class).source()).getRootDocument()).isEqualTo(root.getId());
        assertThat(Objects.requireNonNull(es.client.get(GetRequest.of(d -> d.index(es.getIndexName()).id("doc1")), Document.class).source()).getRootDocument()).isEqualTo(root.getId());
    }

    @Test
    public void test_bulk_add_named_entities() throws IOException {
        Document doc = createDoc("id").build();
        indexer.add(es.getIndexName(), doc);
        NamedEntity ne1 = create(PERSON, "John Doe", singletonList(12L), "doc.txt", "root", CORENLP, Language.FRENCH);
        NamedEntity ne2 = create(ORGANIZATION, "AAA", singletonList(123L), "doc.txt", "root", CORENLP, Language.FRENCH);

        assertThat(indexer.bulkAdd(es.getIndexName(), CORENLP, asList(ne1, ne2), doc)).isTrue();

        assertThat(((Document) indexer.get(es.getIndexName(), doc.getId())).getStatus()).isEqualTo(Document.Status.DONE);
        assertThat(((Document) indexer.get(es.getIndexName(), doc.getId())).getNerTags()).containsOnly(CORENLP);
        assertThat((NamedEntity) indexer.get(es.getIndexName(), ne1.getId(), doc.getId())).isNotNull();
        assertThat((NamedEntity) indexer.get(es.getIndexName(), ne2.getId(), doc.getId())).isNotNull();
    }

    @Test
    public void test_bulk_add_should_add_ner_pipeline_once_and_for_empty_list() throws IOException {
        Document doc = createDoc("id").with(INDEXED).with(OPENNLP).build();
        indexer.add(es.getIndexName(), doc);

        assertThat(indexer.bulkAdd(es.getIndexName(), OPENNLP, emptyList(), doc)).isTrue();

        co.elastic.clients.elasticsearch.core.GetResponse<Document> resp = es.client.get(co.elastic.clients.elasticsearch.core.GetRequest.of(d -> d.index(es.getIndexName()).id(doc.getId())), Document.class);
        assertThat(Objects.requireNonNull(resp.source()).getStatus()).isEqualTo(DONE);
        assertThat(resp.source().getNerTags()).containsOnly(OPENNLP);
    }

    @Test
    public void test_bulk_add_for_embedded_doc() throws IOException {
        Path path = Paths.get("mail.eml");
        Document parent = createDoc("id")
                .with(path)
                .with("content")
                .with(Language.FRENCH)
                .ofContentType("message/rfc822")
                .with(new HashMap<>())
                .with(INDEXED)
                .withContentLength(321L)
                .build();
        Document child = createDoc("childId")
                .with(path)
                .with("mail body")
                .with(Language.FRENCH)
                .ofContentType("text/plain")
                .with(new HashMap<>())
                .with(INDEXED)
                .withContentLength(123L)
                .withRootId("id")
                .withParentId("id")
                .withExtractionLevel((short)1)
                .build();

        indexer.add(es.getIndexName(),parent);
        indexer.add(es.getIndexName(),child);
        NamedEntity ne1 = create(PERSON, "Jane Daffodil", singletonList(12L), parent.getId(), "root", CORENLP, Language.FRENCH);

        assertThat(indexer.bulkAdd(es.getIndexName(),CORENLP, singletonList(ne1), child)).isTrue();

        Document doc = indexer.get(es.getIndexName(), child.getId(), parent.getId());
        assertThat(doc.getNerTags()).containsOnly(CORENLP);
        assertThat(doc.getStatus()).isEqualTo(Document.Status.DONE);
        NamedEntity actual = indexer.get(es.getIndexName(), ne1.getId(), doc.getRootDocument());
        assertThat(actual).isNotNull();
        assertThat(actual.getRootDocument()).isEqualTo(doc.getRootDocument());
    }

    @Test
    public void test_update_named_entity() throws IOException {
        Document parent = createDoc("id")
                .with(Paths.get("doc.txt"))
                .with("content Madeline")
                .with(Language.FRENCH)
                .ofContentType("text/plain")
                .with(new HashMap<>())
                .with(DONE)
                .withContentLength(123L)
                .build();
        NamedEntity ne = create(PERSON, "Madeline", singletonList(8L), parent.getId(), "root", CORENLP, Language.ENGLISH);
        indexer.add(es.getIndexName(), parent);
        indexer.add(es.getIndexName(), ne);

        ne.hide();
        indexer.update(es.getIndexName(), ne);

        NamedEntity neFromES = indexer.get(es.getIndexName(), ne.getId(), parent.getId());
        assertThat(neFromES.isHidden()).isTrue();
    }

    @Test
    public void test_update_fields_with_routing_updates_an_embedded_document() throws IOException {
        Document root = createDoc("routingUpdateRoot").build();
        indexer.add(es.getIndexName(), root);
        indexer.add(es.getIndexName(), createDoc("routingUpdateChild")
                .withParentId(root.getId()).withRootId(root.getId())
                .with(Language.ENGLISH).build());

        indexer.update(es.getIndexName(), "routingUpdateChild",
                Map.of("language", Language.FRENCH.name()), root.getId());

        Document updated = (Document) indexer.get(es.getIndexName(), "routingUpdateChild", root.getId());
        assertThat(updated.getLanguage()).isEqualTo(Language.FRENCH);
        assertThat(updated.getRootDocument()).isEqualTo(root.getId());
    }

    @Test
    public void test_update_unless_metadata_set_sets_the_metadata_and_fields_once() throws IOException {
        Document root = createDoc("onceRoot").build();
        indexer.add(es.getIndexName(), root);
        indexer.add(es.getIndexName(), createDoc("onceChild").withParentId(root.getId()).withRootId(root.getId())
                                                            .with("before").build());

        boolean first = indexer.updateUnlessMetadataSet(es.getIndexName(), "onceChild", root.getId(), "marker",
                                                        List.of("a"), Map.of("content", "first"));
        boolean second = indexer.updateUnlessMetadataSet(es.getIndexName(), "onceChild", root.getId(), "marker",
                                                         List.of("b"), Map.of("content", "second"));

        Document updated = (Document) indexer.get(es.getIndexName(), "onceChild", root.getId());
        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(updated.getContent()).isEqualTo("first");
        assertThat(updated.getMetadata().get("marker")).isEqualTo(List.of("a"));
    }

    @Test
    public void test_search_no_results() throws IOException {
        List<? extends Entity> lst = indexer.search(singletonList(es.getIndexName()), Document.class).execute().collect(toList());
        assertThat(lst).isEmpty();
    }

    @Test
    public void test_search_with_multiple_indices() throws IOException {
        Document doc = createDoc("id")
                .with(Paths.get("doc.txt"))
                .with("content")
                .with(Language.FRENCH)
                .with("application/pdf")
                .with(INDEXED).build();
        indexer.add(es.getIndexNames()[1], doc);
        indexer.add(es.getIndexNames()[2], doc);

        List<? extends Entity> lst = indexer.search(asList(es.getIndexNames()[1], es.getIndexNames()[2]), Document.class).execute().toList();
        assertThat(lst.size()).isEqualTo(2);
    }

    @Test
    public void test_document_with_id_exists()  throws IOException {
        Document doc = createDoc("id")
                .with(Paths.get("doc.txt"))
                .with("content")
                .with(Language.FRENCH)
                .with("application/pdf")
                .with(INDEXED).build();
        indexer.add(es.getIndexName(), doc);

        Boolean exists = indexer.exists(es.getIndexName(), "id");
        assertThat(exists).isTrue();
    }

    @Test
    public void test_document_with_id_doesnt_exist()  throws IOException {
        Boolean exists = indexer.exists(es.getIndexName(), "id");
        assertThat(exists).isFalse();
    }

    @Test
    public void test_document_with_same_id_and_path_exists()  throws IOException {
        Document doc = createDoc("id")
                .with(Paths.get("doc.txt"))
                .with("content")
                .with(Language.FRENCH)
                .with("application/pdf")
                .with(INDEXED).build();
        indexer.add(es.getIndexName(), doc);

        Boolean exists = indexer.exists(es.getIndexName(), "id", Paths.get("doc.txt"));
        assertThat(exists).isTrue();
    }

    @Test
    public void test_document_with_same_id_and_different_path_doesnt_exist()  throws IOException {
        Document doc = createDoc("id")
                .with(Paths.get("doc.txt"))
                .with("content")
                .with(Language.FRENCH)
                .with("application/pdf")
                .with(INDEXED).build();
        indexer.add(es.getIndexName(), doc);

        Boolean exists = indexer.exists(es.getIndexName(), "id", Paths.get("report.txt"));
        assertThat(exists).isFalse();
    }

    @Test
    public void test_index_exists() throws IOException {
        Boolean exists = indexer.exists(es.getIndexName());
        assertThat(exists).isTrue();
    }

    @Test
    public void test_index_doesnt_exist() throws IOException {
        Boolean exists = indexer.exists("non_existing_index");
        assertThat(exists).isFalse();
    }

    @Test
    public void test_duplicate() throws IOException {
        indexer.add(es.getIndexName(), new Duplicate(Paths.get("duplicate"), "docId"));
        assertThat(indexer.search(singletonList(es.getIndexName()), Duplicate.class)).isNotNull();
    }

    @Test
    public void test_search_with_status() throws IOException {
        Document doc = createDoc("id").with(INDEXED).build();
        indexer.add(es.getIndexName(), doc);

        List<? extends Entity> lst = indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(INDEXED).execute().toList();
        assertThat(lst.size()).isEqualTo(1);
        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).execute().count()).isEqualTo(0);
    }

    @Test
    public void test_search_with_json_query() throws IOException {
        Document doc = createDoc("id").build();
        indexer.add(es.getIndexName(), doc);

        String queryBody = "{\"bool\":{\"must\":[{\"match_all\":{}},{\"bool\":{\"should\":[{\"query_string\":{\"query\":\"*\"}}]}},{\"match\":{\"type\":\"Document\"}}]}}";
        List<? extends Entity> lst = indexer.search(singletonList(es.getIndexName()),Document.class, new SearchQuery(queryBody)).execute().toList();
        assertThat(lst.size()).isEqualTo(1);
    }

    @Test
    public void test_search_with_a_template_json_query_phrase_matches() throws IOException {
        Document doc = createDoc("id").with("content with john doe").build();
        indexer.add(es.getIndexName(), doc);
        String queryBody = "{\"bool\":{\"must\":[{\"match_all\":{}},{\"bool\":{\"should\":[{\"query_string\":{\"query\":\"<query>\"}}]}},{\"match\":{\"type\":\"Document\"}}]}}";
        String queryToSearch = "john AND doe";

        List<? extends Entity> searchWithPhraseMatch = indexer.search(singletonList(es.getIndexName()),Document.class, new SearchQuery(queryBody)).
                with(0, true).execute(queryToSearch).toList();
        assertThat(searchWithPhraseMatch.size()).isEqualTo(0);

        List<? extends Entity> searchWithoutPhraseMatch = indexer.search(singletonList(es.getIndexName()),Document.class, new SearchQuery(queryBody)).
                with(0, false).execute(queryToSearch).toList();
        assertThat(searchWithoutPhraseMatch.size()).isEqualTo(1);
    }

    @Test
    public void test_search_with_a_template_json_query_fuzziness() throws IOException {
        Document doc1 = createDoc("id1").with("bar").build();
        Document doc2 = createDoc("id2").with("baz").build();
        indexer.add(es.getIndexName(), doc1);
        indexer.add(es.getIndexName(), doc2);
        String queryBody = "{\"bool\":{\"must\":[{\"match_all\":{}},{\"bool\":{\"should\":[{\"query_string\":{\"query\":\"<query>\"}}]}},{\"match\":{\"type\":\"Document\"}}]}}";
        String queryToSearch = "bar";

        List<? extends Entity> searchWithFuzziness0 = indexer.search(singletonList(es.getIndexName()),Document.class, new SearchQuery(queryBody)).
                with(0, false).execute(queryToSearch).toList();
        assertThat(searchWithFuzziness0.size()).isEqualTo(1);

        List<? extends Entity> searchWithFuzziness1 = indexer.search(singletonList(es.getIndexName()),Document.class, new SearchQuery(queryBody)).
                with(1, false).execute(queryToSearch).toList();
        assertThat(searchWithFuzziness1.size()).isEqualTo(2);
    }

    @Test
    public void test_search_with_a_template_json_query_containing_double_quotes() throws IOException {
        Document doc = createDoc("id").with("content with john doe").build();
        indexer.add(es.getIndexName(), doc);
        String queryBody = "{\"bool\":{\"must\":[{\"match_all\":{}},{\"bool\":{\"should\":[{\"query_string\":{\"query\":\"<query>\"}}]}},{\"match\":{\"type\":\"Document\"}}]}}";

        // a query containing double quotes must not break JSON substitution into the template
        List<? extends Entity> results = indexer.search(singletonList(es.getIndexName()), Document.class, new SearchQuery(queryBody))
                .execute("content:\"john doe\"").toList();

        assertThat(results.size()).isEqualTo(1);
    }

    @Test
    public void test_scroll_with_a_template_json_query_containing_double_quotes() throws IOException {
        Document doc = createDoc("id").with("content with john doe").build();
        indexer.add(es.getIndexName(), doc);
        String queryBody = "{\"bool\":{\"must\":[{\"match_all\":{}},{\"bool\":{\"should\":[{\"query_string\":{\"query\":\"<query>\"}}]}},{\"match\":{\"type\":\"Document\"}}]}}";

        // batch search goes through the scroll path with a raw query string (here containing double quotes)
        Indexer.Searcher searcher = indexer.search(singletonList(es.getIndexName()), Document.class, new SearchQuery(queryBody));
        List<? extends Entity> results = searcher.scroll("1m", "content:\"john doe\"").toList();
        searcher.clearScroll();

        assertThat(results.size()).isEqualTo(1);
    }

    @Test
    public void test_update_tagged_document_does_not_push_tag_objects_into_keyword_field() throws IOException {
        Document doc = createDoc("id").build();
        indexer.add(es.getIndexName(), doc);
        indexer.tag(project(es.getIndexName()), doc.getId(), doc.getId(), tag("bank_statements"));

        // simulate CategorizeTask: fetch the tagged doc, enrich it, then update the whole document
        Document tagged = indexer.get(es.getIndexName(), doc.getId());
        Document enriched = DocumentBuilder.from(tagged).with(ContentTypeCategory.fromContentType(tagged.getContentType())).build();
        indexer.update(es.getIndexName(), enriched);

        assertThat(((Document) indexer.get(es.getIndexName(), doc.getId())).getTags()).containsOnly(tag("bank_statements"));
    }

    @Test
    public void test_tag_document() throws IOException {
        Document doc = createDoc("id").build();
        indexer.add(es.getIndexName(), doc);

        assertThat(indexer.tag(project(es.getIndexName()), doc.getId(), doc.getId(), tag("foo"), tag("bar"))).isTrue();
        assertThat(indexer.tag(project(es.getIndexName()), doc.getId(), doc.getId(), tag("foo"))).isFalse();

        List<? extends Entity> lst = indexer.search(singletonList(es.getIndexName()), Document.class).with(tag("foo"), tag("bar")).execute().toList();
        assertThat(lst.size()).isEqualTo(1);
        assertThat(((Document)lst.get(0)).getTags()).containsOnly(tag("foo"), tag("bar"));
    }

    @Test
    public void test_tag_document_without_tags_field_for_backward_compatibility() throws IOException {
        Document doc = createDoc("id").build();
        indexer.add(es.getIndexName(), doc);
        removeTagsField(doc.getId());

        assertThat(indexer.tag(project(es.getIndexName()), doc.getId(), doc.getId(), tag("tag"))).isTrue();
    }

    // Mirror of the tag case above: a document indexed before the tags field existed has no tags in its source,
    // and the untag script must not blow up on it.
    @Test
    public void test_untag_document_without_tags_field_for_backward_compatibility() throws IOException {
        Document doc = createDoc("untagged_without_tags_field").build();
        indexer.add(es.getIndexName(), doc);
        removeTagsField(doc.getId());

        assertThat(indexer.untag(project(es.getIndexName()), doc.getId(), doc.getId(), tag("tag"))).isFalse();
    }

    @Test
    public void test_group_untag_documents_without_tags_field_for_backward_compatibility() throws IOException {
        indexer.add(es.getIndexName(), createDoc("legacy").build());
        indexer.add(es.getIndexName(), createDoc("tagged").build());
        removeTagsField("legacy");
        indexer.tag(project(es.getIndexName()), "tagged", "tagged", tag("foo"));

        assertThat(indexer.untag(project(es.getIndexName()), asList("legacy", "tagged"), tag("foo"))).isTrue();
        assertThat(((Document) indexer.get(es.getIndexName(), "tagged")).getTags()).isEmpty();
    }

    private void removeTagsField(String id) throws IOException {
        es.client.update(UpdateRequest.of(r -> r.index(es.getIndexName()).id(id).refresh(Refresh.True).
                script(Script.of(s -> s.lang("painless").source("ctx._source.remove(\"tags\")")))), Document.class);
    }

    @Test(expected = ElasticsearchException.class)
    public void test_tag_unknown_document() throws IOException {
        indexer.tag(project(es.getIndexName()), "unknown", "routing", tag("foo"), tag("bar"));
    }

    @Test
    public void test_untag_document() throws IOException {
        Document doc = createDoc("id").build();

        indexer.add(es.getIndexName(), doc);
        indexer.tag(project(es.getIndexName()), doc.getId(), doc.getId(), tag("foo"), tag("bar"), tag("bar"), tag("baz"));

        assertThat(indexer.untag(project(es.getIndexName()), doc.getId(),doc.getId(), tag("baz"), tag("foo"))).isTrue();
        assertThat(((Document)indexer.get(es.getIndexName(), doc.getId())).getTags()).containsOnly(tag("bar"));
        assertThat(indexer.untag(project(es.getIndexName()), doc.getId(),doc.getId(), tag("foo"))).isFalse();

        assertThat(indexer.untag(project(es.getIndexName()), doc.getId(),doc.getId(), tag("bar"))).isTrue();
        assertThat(((Document)indexer.get(es.getIndexName(), doc.getId())).getTags()).isEmpty();
    }

   @Test
    public void test_group_tag_untag_documents() throws IOException {
        Document doc1 = createDoc("id1").build();
        Document doc2 = createDoc("id2").build();
        indexer.add(es.getIndexName(), doc1);
        indexer.add(es.getIndexName(), doc2);

        assertThat(indexer.tag(project(es.getIndexName()), asList("id1", "id2"), tag("foo"), tag("bar"))).isTrue();
        assertThat(((Document)indexer.get(es.getIndexName(), "id1")).getTags()).containsOnly(tag("foo"), tag("bar"));
        assertThat(((Document)indexer.get(es.getIndexName(), "id2")).getTags()).containsOnly(tag("foo"), tag("bar"));

        assertThat(indexer.untag(project(es.getIndexName()), asList("id1", "id2"), tag("foo"), tag("bar"))).isTrue();
        assertThat(((Document)indexer.get(es.getIndexName(), "id1")).getTags()).isEmpty();
        assertThat(((Document)indexer.get(es.getIndexName(), "id2")).getTags()).isEmpty();
    }

    @Test
    public void test_search_with_field_value() throws Exception {
        indexer.add(es.getIndexName(), create(PERSON, "Joe Foo", singletonList(2L), "docId", "root", CORENLP, Language.FRENCH));
        indexer.add(es.getIndexName(), create(PERSON, "John Doe", singletonList(12L), "docId", "root", CORENLP, Language.FRENCH));
        indexer.add(es.getIndexName(), create(PERSON, "John Doe", singletonList(24L), "doc2Id", "root", CORENLP, Language.FRENCH));

        assertThat(indexer.search(singletonList(es.getIndexName()), NamedEntity.class).thatMatchesFieldValue("mentionNorm", "john doe").execute().count()).isEqualTo(2);
        assertThat(indexer.search(singletonList(es.getIndexName()), NamedEntity.class).thatMatchesFieldValue("offsets", 24).execute().count()).isEqualTo(1);
    }

    @Test
    public void test_search_with_and_without_NLP_tags() throws IOException {
        Document doc = createDoc("id").with(DONE).with(CORENLP, OPENNLP).build();
        indexer.add(es.getIndexName(),doc);

        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).without(CORENLP).execute().count()).isEqualTo(0);
        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).without(CORENLP, OPENNLP).execute().count()).isEqualTo(0);

        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).without(SPACY).execute().count()).isEqualTo(1);
        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).with(CORENLP).execute().count()).isEqualTo(1);
        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).with(OPENNLP).execute().count()).isEqualTo(1);
        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).with(CORENLP, OPENNLP).execute().count()).isEqualTo(1);
        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).ofStatus(DONE).with(CORENLP, SPACY).execute().count()).isEqualTo(1);
    }

    @Test
    public void test_search_with_and_without_NLP_tags_no_tags() throws IOException {
        Document doc = createDoc("id").with(INDEXED).build();
        indexer.add(es.getIndexName(),doc);

        assertThat((int) indexer.search(singletonList(es.getIndexName()), Document.class).without().execute().count()).isEqualTo(1);
    }

    @Test
    public void test_search_source_filtering() throws IOException {
        Document doc = createDoc("id").ofContentType("application/pdf").build();
        indexer.add(es.getIndexName(),doc);

        Document actualDoc = (Document) indexer.search(singletonList(es.getIndexName()),Document.class).withSource("contentType").execute().toList().get(0);
        assertThat(actualDoc.getContentType()).isEqualTo("application/pdf");
        assertThat(actualDoc.getId()).isEqualTo(doc.getId());
        assertThat(actualDoc.getContent()).isEmpty();
    }

    @Test
    public void test_search_source_false() throws IOException {
        Document doc = createDoc("id").ofContentType("application/pdf").build();
        indexer.add(es.getIndexName(),doc);

        Document actualDoc = (Document) indexer.search(singletonList(es.getIndexName()),Document.class).withSource(false).execute().toList().get(0);
        assertThat(actualDoc.getId()).isNotNull();
    }

    @Test
    public void test_scroll_with_doc_values_reads_the_field_without_loading_the_source() throws IOException {
        Document doc = createDoc("id").with("some content").build();
        indexer.add(es.getIndexName(), doc);

        Indexer.Searcher searcher = indexer.search(singletonList(es.getIndexName()), Document.class).withDocValues("path");
        Document actualDoc = (Document) searcher.scroll(KEEP_ALIVE).toList().get(0);
        searcher.clearScroll();

        assertThat(actualDoc.getPath().toString()).isEqualTo(doc.getPath().toString());
        assertThat(actualDoc.getContent()).isEmpty();
    }

    @Test
    public void test_search_size_limit() throws IOException {
        for (int i = 0 ; i < 20; i++) {
            Document doc = createDoc("id" + i).build();
            indexer.add(es.getIndexName(),doc);
        }
        assertThat(indexer.search(singletonList(es.getIndexName()),Document.class).limit(5).execute().count()).isEqualTo(5);
        assertThat(indexer.search(singletonList(es.getIndexName()),Document.class).execute().count()).isEqualTo(20);
    }

    @Test
    public void test_search_with_scroll() throws IOException {
        for (int i = 0 ; i < 12; i++) {
            Document doc = createDoc("id" + i).build();
            indexer.add(es.getIndexName(),doc);
        }

        Indexer.Searcher searcher = indexer.search(singletonList(es.getIndexName()), Document.class).limit(5);
        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(5);
        assertThat(searcher.totalHits()).isEqualTo(12);
        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(5);
        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(2);
        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(0);
        searcher.clearScroll();
    }

    @Test
    public void test_scroll_with_json_query() throws IOException {
        for (int i = 0; i < 12; i++) {
            Document doc = createDoc("id" + i).build();
            indexer.add(es.getIndexName(), doc);
        }
        Indexer.Searcher searcher = indexer.search(singletonList(es.getIndexName()), Document.class,
                new SearchQuery("{\"bool\":{\"must\":[{\"match\":{\"type\":\"Document\"}}]}}")).limit(6);

        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(6);
        assertThat(searcher.totalHits()).isEqualTo(12);
        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(6);
        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(0);
        searcher.clearScroll();
    }
    @Test
    public void test_scroll_with_json_query_template() throws IOException {
        for (int i = 0; i < 12; i++) {
            Document doc = createDoc("id" + i).build();
            indexer.add(es.getIndexName(), doc);
        }
        Indexer.Searcher searcher = indexer.search(singletonList(es.getIndexName()), Document.class,
                new SearchQuery("{\"bool\":{\"must\":[{\"query_string\":{\"query\":\"<query>\"}}, {\"match\":{\"type\":\"Document\"}}]}}"))
                .limit(12);

        assertThat(searcher.scroll(KEEP_ALIVE, "id*").count()).isEqualTo(12);
        assertThat(searcher.totalHits()).isEqualTo(12);

        try {
            searcher.scroll(createScrollQuery().withStringQuery("other query").build());
            fail("should throw IllegalStateException");
        } catch (IllegalStateException ilex) {
            assertThat(ilex.getMessage()).isEqualTo("cannot change query when scroll is pending");
        }

        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(0);
        searcher.clearScroll();
    }

    @Test(expected = ElasticsearchException.class)
    public void test_scroll_with_json_query_template_and_wrong_query() throws IOException {
        Document doc = createDoc("id").build();
        indexer.add(es.getIndexName(), doc);

        Indexer.Searcher searcher = indexer.search(singletonList(es.getIndexName()), Document.class,
                        new SearchQuery("{\"bool\":{\"must\":[{\"query_string\":{\"query\":\"<query>\"}}, {\"match\":{\"type\":\"Document\"}}]}}"));

        // the query is now JSON-escaped into the template, so a malformed Lucene query (unbalanced
        // quote) no longer breaks JSON parsing but is rejected by Elasticsearch's query parser
        searcher.scroll(KEEP_ALIVE, "\"id*");

        searcher.clearScroll();
    }

    @Test(expected = IllegalStateException.class)
    public void test_searcher_scroll_is_not_usable_after_clear() throws IOException {
        Indexer.Searcher searcher = indexer.search(singletonList(es.getIndexName()), Document.class).limit(5);
        assertThat(searcher.scroll(KEEP_ALIVE).count()).isEqualTo(0);

        searcher.clearScroll();

        searcher.scroll(KEEP_ALIVE);
    }

    @Test
    public void test_bulk_update() throws IOException {
        Document doc = createDoc("id").build();
        indexer.add(es.getIndexName(), doc);
        NamedEntity ne1 = create(PERSON, "John Doe", singletonList(12L), doc.getId(), "root", CORENLP, Language.FRENCH);
        NamedEntity ne2 = create(ORGANIZATION, "AAA", singletonList(123L), doc.getId(), "root", CORENLP, Language.FRENCH);
        indexer.bulkAdd(es.getIndexName(), CORENLP, asList(ne1, ne2), doc);

        ne1.hide();
        ne2.hide();
        assertThat(indexer.bulkUpdate(es.getIndexName(), asList(ne1, ne2))).isTrue();

        Object[] namedEntities = indexer.search(singletonList(es.getIndexName()), NamedEntity.class).execute().toArray();
        assertThat(namedEntities.length).isEqualTo(2);
        assertThat(((NamedEntity)namedEntities[0]).isHidden()).isTrue();
        assertThat(((NamedEntity)namedEntities[1]).isHidden()).isTrue();
    }

    @Test
    public void test_query_like_js_front_finds_document_from_its_child_named_entity() throws Exception {
        Document doc = createDoc("id").with("content with john doe").build();
        indexer.add(es.getIndexName(), doc);
        NamedEntity ne1 = create(PERSON, "John Doe", singletonList(12L), doc.getId(), "root", CORENLP, Language.FRENCH);
        indexer.bulkAdd(es.getIndexName(), CORENLP, singletonList(ne1), doc);

        Object[] documents = indexer.search(singletonList(es.getIndexName()), Document.class, new SearchQuery("john")).withoutSource("content").execute().toArray();

        assertThat(documents.length).isEqualTo(1);
        assertThat(((Document)documents[0]).getId()).isEqualTo("id");
        assertThat(((Document)documents[0]).getContent()).isEmpty();
    }

    @Test
    public void test_execute_raw_search() throws Exception {
        Document doc = createDoc("id").with("my content").with(OPENNLP).build();
        indexer.add(es.getIndexName(), doc);
        assertThat(indexer.executeRaw("POST", es.getIndexName() + "/_search", "{\"query\":{\"match_all\":{}}}")).contains("my content");
        assertThat(indexer.executeRaw("POST", es.getIndexName() + "/_search", "{\"query\":{\"match\":{\"content\":\"foo\"}}}")).doesNotContain("my content");
    }

    @Test
    public void test_execute_raw_with_head() throws Exception {
        assertThat(indexer.executeRaw("HEAD", es.getIndexName(), "")).isNull();
        assertThat(indexer.executeRaw("HEAD", es.getIndexName(), null)).isNull();
    }

    @Test
    public void test_execute_raw_with_options() throws Exception {
        assertThat(indexer.executeRaw("OPTIONS", es.getIndexName(), "").split(",")).containsOnly("PUT","HEAD","DELETE","GET");
        assertThat(indexer.executeRaw("OPTIONS", es.getIndexName(), null).split(",")).containsOnly("PUT","HEAD","DELETE","GET");
    }

    @Test
    public void test_es_index_status() {
        assertThat(indexer.getHealth()).isTrue();
    }

    @Test
    public void test_es_index_status_connection_closed() throws IOException {
        ElasticsearchIndexer indexerSpy = spy(indexer);
        when(indexerSpy.ping()).thenThrow(new ConnectionClosedException());
        assertThat(indexerSpy.getHealth()).isFalse();
    }

    @Test
    public void test_search_query_with_operator_and_phrase_match() throws Exception {
        Document doc = createDoc("id").with("content with john doe").build();
        indexer.add(es.getIndexName(), doc);

        assertThat(indexer.search(singletonList(es.getIndexName()),Document.class, new SearchQuery("john AND doe")).with( 0, true).execute().toArray()).isEmpty();
        assertThat(indexer.search(singletonList(es.getIndexName()),Document.class, new SearchQuery("john AND doe")).with( 0, false).execute().toArray()).hasSize(1);
    }

    @Test
    public void test_get_slice_of_document_content() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);

        ExtractedText actual = indexer.getExtractedText(es.getIndexName(), "id", null, 0, 10, null);
        assertThat(actual.content).isEqualTo("content wi");
        assertThat(actual.content.length()).isEqualTo(10);
        assertThat(actual.maxOffset).isEqualTo(21);
    }
    @Test
    public void test_get_slice_of_document_content_with_offset() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);

        ExtractedText actual = indexer.getExtractedText(es.getIndexName(), "id", null, 10, 10, null);
        assertThat(actual.content).isEqualTo("th john do");
        assertThat(actual.content.length()).isEqualTo(10);
    }
    @Test
    public void test_get_slice_of_document_content_with_maxOffset() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);

        ExtractedText actual = indexer.getExtractedText(es.getIndexName(), "id", null, 20, 1, null);
        assertThat(actual.content).isEqualTo("e");
        assertThat(actual.content.length()).isEqualTo(1);
    }
    @Test
    public void test_get_slice_of_document_content_with_no_limit() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);

        ExtractedText actual = indexer.getExtractedText(es.getIndexName(), "id", null, 21, 0, null);
        assertThat(actual.content).isEqualTo("");
        assertThat(actual.content.length()).isEqualTo(0);
    }
    @Test(expected = IndexOutOfBoundsException.class)
    public void test_get_slice_of_document_content_with_negative_limit() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);
        indexer.getExtractedText(es.getIndexName(), "id", null, -10, 1, null);
    }
    @Test(expected = IndexOutOfBoundsException.class)
    public void test_get_slice_of_document_content_with_negative_start() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);
        indexer.getExtractedText(es.getIndexName(), "id", null, 1, -10, null);
    }
    @Test(expected = IndexOutOfBoundsException.class)
    public void test_get_slice_of_document_content_with_oversize() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);

        indexer.getExtractedText(es.getIndexName(), "id", null, 0, 22, null);
    }
    @Test(expected = IndexOutOfBoundsException.class)
    public void test_get_slice_of_document_content_with_out_of_range_limit() throws Exception {
        Document doc = createDoc("id").with("content with john doe").withContentLength(34L).build();
        indexer.add(es.getIndexName(), doc);

        indexer.getExtractedText(es.getIndexName(), "id", null, 10, 18, null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_get_slice_of_document_not_found() throws Exception {
        indexer.getExtractedText(es.getIndexName(), "id", null, 10, 18, null);
    }
    @Test(expected = IllegalArgumentException.class)
    public void test_get_slice_of_translated_document_not_found() throws Exception {
        Map<String, String> english = new HashMap<>(){{
            put("content","hello world");
            put("target_language","ENGLISH");
        }};
        List<Map<String,String>> translated_content = new ArrayList<>() {{add(english);}};

        Document doc = createDoc("id").with("bonjour monde").with(FRENCH).with(translated_content).withContentLength(13L).build();
        indexer.add(es.getIndexName(), doc);

        indexer.getExtractedText(es.getIndexName(), "id", null, 10, 18, "unknown");
    }

    @Test
    public void test_get_slice_of_translated_document_that_exists() throws Exception {
        Map<String, String> english = new HashMap<>(){{
            put("content","content with john doe");
            put("target_language","ENGLISH");
        }};
        List<Map<String,String>> contentTranslated = new ArrayList<>(){{add(english);}} ;
        Document doc = createDoc("id").with("contenu avec john doe").with(FRENCH).with(contentTranslated).withContentLength(21L).build();
        indexer.add(es.getIndexName(), doc);

        ExtractedText actual = indexer.getExtractedText(es.getIndexName(), "id", null, 0, 7, "ENGLISH");
        assertThat(actual.content).isEqualTo("content");
        assertThat(actual.content.length()).isEqualTo(7);
    }
    @Test
    public void test_search_occurrences_of_query_in_content_of_existing_document() throws Exception {
        Document doc = createDoc("id").with("this content contains content containing john doe").withContentLength(49L).build();
        indexer.add(es.getIndexName(), doc);

        SearchedText actual = indexer.searchTextOccurrences(es.getIndexName(), "id", "cont",null);
        assertThat(actual.query).isEqualTo("cont");
        assertThat(actual.count).isEqualTo(4);
        assertArrayEquals(actual.offsets, new int[]{5,13,22,30});
    }
    @Test
    public void test_search_occurrences_of_query_in_document_with_null_content_returns_no_offsets() throws Exception {
        Document doc = createDoc("id").with("this content contains content containing john doe").withContentLength(49L).build();
        indexer.add(es.getIndexName(), doc);
        UpdateRequest<Object, Object> nullifyContentRequest = UpdateRequest.of(r -> r.index(es.getIndexName()).
                id(doc.getId()).refresh(Refresh.True).
                script(Script.of(s -> s.lang("painless").source("ctx._source.content = null").params(new HashMap<>()))));
        es.client.update(nullifyContentRequest, Document.class);

        SearchedText actual = indexer.searchTextOccurrences(es.getIndexName(), "id", "cont",null);
        assertThat(actual.count).isEqualTo(0);
        assertArrayEquals(actual.offsets, new int[]{});
    }
    @Test
    public void test_search_occurrences_of_query_with_diacritics() throws Exception {
        Document doc = createDoc("id").with("contigüe et accentué s'est tueTuE").withContentLength(38L).build();
        indexer.add(es.getIndexName(), doc);

        SearchedText actual = indexer.searchTextOccurrences(es.getIndexName(), "id", "tué",null);
        assertThat(actual.query).isEqualTo("tué");
        assertThat(actual.count).isEqualTo(3);
        assertArrayEquals(new int[]{17,27,30},actual.offsets);
    }

    @Test
    public void test_search_occurrences_of_query_with_diacritics_long() throws Exception {
        String text= "L’en-½tête UDP n’a pas de notion\nMethod...tete de numérotation tête";
        Document doc = createDoc("id").with(text).withContentLength(86L).build();
        indexer.add(es.getIndexName(), doc);

        SearchedText actual = indexer.searchTextOccurrences(es.getIndexName(), "id", "tête",null);
        assertThat(actual.query).isEqualTo("tête");
        assertThat(actual.count).isEqualTo(3);
        assertArrayEquals(new int[]{6, 42, 63},actual.offsets);
    }

    @Test
    public void test_search_occurrences_of_query_in_content_of_existing_document_ignoring_case() throws Exception {
        Document doc = createDoc("id").with("this content contains content containing john doe").withContentLength(49L).build();
        indexer.add(es.getIndexName(), doc);

        SearchedText actual = indexer.searchTextOccurrences(es.getIndexName(), "id", "CONT",null);
        assertThat(actual.query).isEqualTo("CONT");
        assertThat(actual.count).isEqualTo(4);
        assertArrayEquals(actual.offsets, new int[]{5,13,22,30});
    }
    @Test
    public void test_search_occurrences_of_query_in_translated_content_of_existing_document() throws Exception {
        Map<String, String> french = new HashMap<>(){{
            put("content","ce contenu contient du contenu contenant john doe");
            put("target_language","FRENCH");
        }};
        List<Map<String,String>> contentTranslated = new ArrayList<>(){{add(french);}};
        Document doc = createDoc("id").with("this content contains content containing john doe")
                .withContentLength(49L)
                .with(ENGLISH).with(contentTranslated).build();
        indexer.add(es.getIndexName(), doc);

        SearchedText actual = indexer.searchTextOccurrences(es.getIndexName(), "id", "cont","FRENCH");
        assertThat(actual.query).isEqualTo("cont");
        assertThat(actual.count).isEqualTo(4);
        assertThat(actual.targetLanguage).isEqualTo("FRENCH");
        assertArrayEquals(actual.offsets, new int[]{3,11,23,31});
    }
    @Test
    public void test_retrieve_script_from_resource_file() throws IOException {
        String filename= "extractedText.painless.java";
        String res= ElasticsearchIndexer.getScriptStringFromFile(filename);
        assertThat(res.length()).isEqualTo(1784);
        assertThat(res).isEqualTo(ElasticsearchIndexer.getMemoizeScript().get(filename));
    }

    @Test(expected = FileNotFoundException.class)
    public void test_retrieve_script_from_unknown_resource_file() throws IOException {
        String filename= "unknown.painless.java";
        ElasticsearchIndexer.getScriptStringFromFile(filename);
    }

    @Test
    public void test_count_returns_zero_for_empty_index() throws IOException {
        String index = ElasticsearchRule.generateIndexName();
        indexer.createIndex(index);
        try {
            assertThat(indexer.count(index)).isEqualTo(0L);
        } finally {
            es.delete(index);
        }
    }

    @Test
    public void test_count_returns_document_count() throws IOException {
        String index = ElasticsearchRule.generateIndexName();
        indexer.createIndex(index);
        try {
            Document d1 = createDoc("id1").build();
            Document d2 = createDoc("id2").build();
            indexer.bulkAdd(index, asList(d1, d2));
            assertThat(indexer.count(index)).isEqualTo(2L);
        } finally {
            es.delete(index);
        }
    }

    @Test
    public void test_count_excludes_named_entities_and_only_counts_documents() throws IOException {
        String index = ElasticsearchRule.generateIndexName();
        indexer.createIndex(index);
        try {
            Document doc = createDoc("id").build();
            indexer.add(index, doc);
            NamedEntity ne1 = create(PERSON, "John Doe", singletonList(12L), "doc.txt", "root", CORENLP, Language.FRENCH);
            NamedEntity ne2 = create(ORGANIZATION, "AAA", singletonList(123L), "doc.txt", "root", CORENLP, Language.FRENCH);
            indexer.bulkAdd(index, CORENLP, asList(ne1, ne2), doc);

            assertThat(indexer.count(index)).isEqualTo(1L);
        } finally {
            es.delete(index);
        }
    }

    @Test
    public void test_count_returns_zero_for_missing_index() throws IOException {
        // A missing ES index returns 0 (with a warn logged). The warn itself
        // is observability, not contract -- this test only locks the value.
        String index = ElasticsearchRule.generateIndexName();
        assertThat(indexer.count(index)).isEqualTo(0L);
    }

    @Test
    public void test_search_by_path_parts_returns_documents_with_matching_path_components() throws IOException {
        Document doc1 = createDoc("doc1")
                .with(Paths.get("/home/dev/foo.mp3"))
                .with("content1")
                .with(Language.ENGLISH)
                .with("audio/mpeg")
                .with(INDEXED)
                .build();
        Document doc2 = createDoc("doc2")
                .with(Paths.get("/home/foo/dev.mp3"))
                .with("content2")
                .with(Language.ENGLISH)
                .with("audio/mpeg")
                .with(INDEXED)
                .build();
        Document doc3 = createDoc("doc3")
                .with(Paths.get("/home/dev/bar.mp3"))
                .with("content3")
                .with(Language.ENGLISH)
                .with("audio/mpeg")
                .with(INDEXED)
                .build();

        indexer.add(es.getIndexName(), doc1);
        indexer.add(es.getIndexName(), doc2);
        indexer.add(es.getIndexName(), doc3);

        List<? extends Entity> results = indexer.search(singletonList(es.getIndexName()), Document.class, new SearchQuery("foo")).execute().toList();

        assertThat(results.size()).isEqualTo(2);
        List<String> resultIds = results.stream().map(Entity::getId).collect(toList());
        assertThat(resultIds).contains("doc1", "doc2");
        assertThat(resultIds).excludes("doc3");
    }

    @Test
    public void test_malformed_metadata_date_does_not_fail_the_document() throws Exception {
        // GIVEN a metadata date field first mapped as `date` from a valid value
        indexer.add(es.getIndexName(), createDoc("sigdate-valid")
                .with(Map.<String, Object>of("tika_metadata_signature_date", "2023-05-30T12:35:06Z"))
                .build());

        // WHEN a later document has a malformed (comma-joined) value for that same date field
        indexer.add(es.getIndexName(), createDoc("sigdate-malformed")
                .with(Map.<String, Object>of("tika_metadata_signature_date",
                        "2023-05-30T12:35:06Z,2024-06-20T06:39:27Z"))
                .build());

        // THEN the document is still indexed (before the fix this threw
        // mapper_parsing_exception and dropped the whole document)
        assertThat((Document) indexer.get(es.getIndexName(), "sigdate-malformed")).isNotNull();
    }

    @Test
    public void test_create_entities_index_maps_a_namespaced_property() throws Exception {
        assertThat(indexer.createEntitiesIndex("prj-entities")).isTrue();

        RestClient restClient = ((RestClientTransport) es.client._transport()).restClient();
        String mapping = EntityUtils.toString(restClient.performRequest(
                new Request("GET", "/prj-entities.entities/_mapping")).getEntity());

        assertThat(mapping).contains("dynamic_templates");
        assertThat(mapping).contains("entity_properties");
    }

    private static final String ENTITY_WITH_SOURCE_DOCUMENTS = """
            {"entityId":"person-1","sourceDocuments":{
              "path":["/data/leak/emails/a.pdf"],
              "dirname":["/data/leak/emails"],
              "contentType":["application/pdf"],
              "contentTypeCategory":["DOCUMENT"],
              "language":["FRENCH"],
              "extractionLevel":[1],
              "extractionDate":["2020-07-08T12:13:14.000Z"],
              "metadata":{"tika_metadata_dcterms_created":["2019-03-04T05:06:07Z","not a date"]}}}""";

    @Test
    public void test_the_entities_index_filters_on_every_source_document_field() throws Exception {
        indexer.createEntitiesIndex("prj-entities");
        indexer.executeRaw("PUT", "prj-entities.entities/_doc/1?refresh=true", ENTITY_WITH_SOURCE_DOCUMENTS);

        assertThat(searchEntities(term("sourceDocuments.path", "\"/data/leak/emails/a.pdf\""))).doesNotContain("person-1");
        assertThat(searchEntities(term("sourceDocuments.dirname", "\"/data/leak/emails\""))).contains("person-1");
        assertThat(searchEntities(term("sourceDocuments.dirname.tree", "\"/data/leak\""))).contains("person-1");
        assertThat(searchEntities(term("sourceDocuments.contentType", "\"application/pdf\""))).contains("person-1");
        assertThat(searchEntities(term("sourceDocuments.contentTypeCategory", "\"DOCUMENT\""))).contains("person-1");
        assertThat(searchEntities(term("sourceDocuments.language", "\"FRENCH\""))).contains("person-1");
        assertThat(searchEntities(term("sourceDocuments.extractionLevel", "1"))).contains("person-1");
        assertThat(searchEntities(range("sourceDocuments.extractionDate", "2020-07-01T00:00:00.000Z"))).contains("person-1");
        assertThat(searchEntities(range("sourceDocuments.metadata.tika_metadata_dcterms_created", "2019-01-01")))
                .contains("person-1");
    }

    @Test
    public void test_the_entities_index_counts_entities_per_directory() throws Exception {
        indexer.createEntitiesIndex("prj-entities");
        indexer.executeRaw("PUT", "prj-entities.entities/_doc/1?refresh=true", ENTITY_WITH_SOURCE_DOCUMENTS);

        String counted = searchEntities(
                "{\"size\":0,\"aggs\":{\"dirs\":{\"terms\":{\"field\":\"sourceDocuments.dirname.tree\"}}}}");

        assertThat(counted).contains("\"key\":\"/data/leak\",\"doc_count\":1");
    }

    private String searchEntities(String body) throws IOException {
        return indexer.executeRaw("POST", "prj-entities.entities/_search", body);
    }

    private static String term(String field, String jsonValue) {
        return "{\"query\":{\"term\":{\"" + field + "\":" + jsonValue + "}}}";
    }

    private static String range(String field, String from) {
        return "{\"query\":{\"range\":{\"" + field + "\":{\"gte\":\"" + from + "\"}}}}";
    }

    @Test
    public void test_create_index_adds_the_qr_codes_mapping_to_an_existing_index() throws Exception {
        String index = ElasticsearchRule.generateIndexName();
        RestClient restClient = ((RestClientTransport) es.client._transport()).restClient();
        Request create = new Request("PUT", "/" + index);
        create.setJsonEntity("{" + FOLDING_SETTINGS + "}");
        restClient.performRequest(create);
        try {
            assertThat(indexer.createIndex(index)).isFalse();

            JsonNode qrCodes = qrCodesMapping(restClient, index);
            assertThat(qrCodes.at("/type").asText()).isEqualTo("text");
        } finally {
            es.delete(index);
        }
    }

    @Test
    public void test_create_index_keeps_an_existing_conflicting_qr_codes_mapping() throws Exception {
        String index = ElasticsearchRule.generateIndexName();
        RestClient restClient = ((RestClientTransport) es.client._transport()).restClient();
        Request create = new Request("PUT", "/" + index);
        create.setJsonEntity("{" + FOLDING_SETTINGS + ",\"mappings\":{\"properties\":{\"metadata\":" +
                             "{\"properties\":{\"tika_metadata_qr_codes\":{\"type\":\"date\"}}}}}}");
        restClient.performRequest(create);
        try {
            assertThat(indexer.createIndex(index)).isFalse();

            JsonNode qrCodes = qrCodesMapping(restClient, index);
            assertThat(qrCodes.at("/type").asText()).isEqualTo("date");
        } finally {
            es.delete(index);
        }
    }

    @Test
    public void test_create_index_on_a_read_only_index_is_a_no_op() throws Exception {
        String index = ElasticsearchRule.generateIndexName();
        RestClient restClient = ((RestClientTransport) es.client._transport()).restClient();
        Request create = new Request("PUT", "/" + index);
        create.setJsonEntity("{" + FOLDING_SETTINGS + "}");
        restClient.performRequest(create);
        Request block = new Request("PUT", "/" + index + "/_block/read_only");
        restClient.performRequest(block);
        try {
            assertThat(indexer.createIndex(index)).isFalse();

            assertThat(qrCodesMapping(restClient, index).isMissingNode()).isTrue();
        } finally {
            Request unblock = new Request("PUT", "/" + index + "/_settings");
            unblock.setJsonEntity("{\"index.blocks.read_only\":false}");
            restClient.performRequest(unblock);
            es.delete(index);
        }
    }

    private static final String FOLDING_SETTINGS =
            "\"settings\":{\"analysis\":{\"analyzer\":{\"folding\":{\"type\":\"custom\"," +
            "\"tokenizer\":\"standard\",\"filter\":[\"lowercase\",\"asciifolding\"]}}}}";

    private static JsonNode qrCodesMapping(RestClient restClient, String index) throws IOException {
        Response response = restClient.performRequest(new Request("GET", "/" + index + "/_mapping"));
        String body = EntityUtils.toString(response.getEntity());
        JsonNode mapping = JsonObjectMapper.getMapper().readTree(body);
        return mapping.at("/" + index + "/mappings/properties/metadata/properties/tika_metadata_qr_codes");
    }

    @Test
    public void test_create_entities_index_twice_is_a_no_op() throws Exception {
        assertThat(indexer.createEntitiesIndex("prj-entities")).isTrue();

        assertThat(indexer.createEntitiesIndex("prj-entities")).isFalse();
    }

    // "dynamic": false rather than "strict": indexJoinFieldName and indexTypeFieldName are
    // configurable, so a deployment that renames either must not have every write refused
    @Test
    public void test_the_entities_index_ignores_an_unmapped_top_level_field() throws Exception {
        indexer.createEntitiesIndex("prj-entities");

        RestClient restClient = ((RestClientTransport) es.client._transport()).restClient();
        Request request = new Request("PUT", "/prj-entities.entities/_doc/e-1");
        request.setJsonEntity("{\"surprise\": \"value\"}");
        restClient.performRequest(request);

        String mapping = EntityUtils.toString(restClient.performRequest(
                new Request("GET", "/prj-entities.entities/_mapping")).getEntity());
        assertThat(mapping).excludes("surprise");
    }

    @Test
    public void test_create_index_creates_the_entities_index_too() throws Exception {
        assertThat(indexer.createIndex("prj-entities")).isTrue();

        assertThat(indexer.exists("prj-entities.entities")).isTrue();
        assertThat(indexer.createEntitiesIndex("prj-entities")).isFalse();
    }

    @Test
    public void test_create_index_on_an_existing_index_stays_a_no_op() throws Exception {
        ElasticsearchConfiguration.createIndex(es.client, "prj-entities");

        assertThat(indexer.createIndex("prj-entities")).isFalse();
        // without the created gate, IndexTask's no-op call would reach out for the entities index too
        assertThat(indexer.exists("prj-entities.entities")).isFalse();
    }

    @Test
    public void test_create_index_of_an_entities_name_uses_the_entity_mappings() throws Exception {
        assertThat(indexer.createIndex("prj-entities.entities")).isTrue();

        RestClient restClient = ((RestClientTransport) es.client._transport()).restClient();
        String mapping = EntityUtils.toString(restClient.performRequest(
                new Request("GET", "/prj-entities.entities/_mapping")).getEntity());
        assertThat(mapping).contains("entity_properties");
        assertThat(indexer.exists("prj-entities.entities.entities")).isFalse();
    }

    @Test
    public void test_delete_index_drops_the_mappings_so_they_can_be_replaced() throws Exception {
        indexer.createIndex("prj-entities.entities");

        assertThat(indexer.deleteIndex("prj-entities.entities")).isTrue();

        assertThat(indexer.exists("prj-entities.entities")).isFalse();
        assertThat(indexer.deleteIndex("prj-entities.entities")).isFalse();
    }
}
