# Entity Source Documents Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every entity in `<project>.entities` carries a `sourceDocuments` object holding the path, file type, dates, language and extraction level of all its source documents, so the client filters entities without resolving document ids (#2631).

**Architecture:** The entities mapping gains a `sourceDocuments` object whose fields mirror the documents index. `EntitiesIndexRebuilder`, the only writer of that index, fetches the source documents of each chunk of entities from the project's documents index and folds their values into each entity before the bulk write. A new `SourceDocuments` record carried by `StructuredEntity` gives the indexed JSON its shape.

**Tech Stack:** Java 21 records, Jackson, Elasticsearch 8 (mappings and settings as JSON resources), JUnit 4 with fest-assert, Maven.

**Spec:** `docs/superpowers/specs/2026-12-18-entity-source-documents-design.md`

## Global Constraints

- Branch `feat/2631-entity-source-documents`, stacked on PR #2633 (`feat/issues-2620-2512`). Never rebase onto `main` alone.
- Field names mirror the documents index under the `sourceDocuments.` prefix: `path`, `dirname`, `dirname.tree`, `contentType`, `language`, `extractionLevel`, `extractionDate`, `metadata.tika_metadata_dcterms_created`.
- No migration and no new setting: a rebuild of the entities index fills the field.
- Not in scope: refreshing the copy when a document is re-indexed, `nested` documents, `path.parts` and any documents subfield not listed above.
- A document id missing from the documents index contributes nothing and does not fail the rebuild.
- Code style: one operation per line (no nested call chains), zero comments unless they carry a non-obvious why.
- Maven in this worktree: copy `datashare-devenv.properties` from `/home/dev/Repositories/datashare/` first (jOOQ codegen fails without it), always pass `-o -Dmaven.gitcommitid.skip=true -Dsurefire.failIfNoSpecifiedTests=false`, never drop `-am`, separate test classes with commas, and read the `Tests run:` line (exit code alone can be a fake green). Run Maven in the background with output to `~/Scratch/logs/datashare/2026-12-18-<topic>.log`.
- `Assert.assertThrows` does not compile in `datashare-index` tests: use try / `fail()` / catch there.
- Commit through the `icij:commit` skill. No Claude credit in commits.

## Review Focus

1. A project whose documents index does not exist: the rebuild still indexes every entity, with no source document values. Test in Task 3.
2. A document whose `tika_metadata_dcterms_created` is not a date: the entity is still indexed and its other source fields stay filterable. Test in Task 1 (the mapping is what decides).
3. A chunk of entities pointing at more documents than one fetch batch: every document is fetched. Test in Task 3.
4. A document with no language and no metadata: the entity is indexed, no `null` lands in the arrays. Tests in Task 2 and Task 3.
5. Datashare running on Windows: the entities index tokenizes `dirname.tree` on `\`, like the documents index. Test in Task 1.

## File Structure

- `datashare-index/src/main/resources/datashare_entities_index_mappings.json`: gains `sourceDocuments`.
- `datashare-index/src/main/resources/datashare_entities_index_settings.json`: gains `path_analyzer` and `path_tokenizer`.
- `datashare-index/src/main/resources/datashare_entities_index_settings_windows.json` (new): same file with `\` as delimiter.
- `datashare-index/.../elasticsearch/ElasticsearchConfiguration.java` and `ElasticsearchIndexer.java`: pick the Windows settings for the entities index.
- `datashare-api/src/main/java/org/icij/datashare/text/SourceDocuments.java` (new): the folded values of a set of documents.
- `datashare-api/src/main/java/org/icij/datashare/text/StructuredEntity.java`: carries a `SourceDocuments`.
- `datashare-app/src/main/java/org/icij/datashare/model/EntitiesIndexRebuilder.java`: fetches and folds.

---

### Task 1: Map `sourceDocuments` in the entities index

**Files:**
- Modify: `datashare-index/src/main/resources/datashare_entities_index_mappings.json`
- Modify: `datashare-index/src/main/resources/datashare_entities_index_settings.json`
- Create: `datashare-index/src/main/resources/datashare_entities_index_settings_windows.json`
- Modify: `datashare-index/src/main/java/org/icij/datashare/text/indexing/elasticsearch/ElasticsearchConfiguration.java:50`
- Modify: `datashare-index/src/main/java/org/icij/datashare/text/indexing/elasticsearch/ElasticsearchIndexer.java:701-705`
- Test: `datashare-index/src/test/java/org/icij/datashare/text/indexing/elasticsearch/ElasticsearchIndexerTest.java`
- Test: `datashare-index/src/test/java/org/icij/datashare/text/indexing/elasticsearch/ElasticsearchConfigurationTest.java`

**Interfaces:**
- Consumes: nothing.
- Produces: the index fields listed in Global Constraints, and `ElasticsearchConfiguration.ENTITIES_SETTINGS_RESOURCE_NAME_WINDOWS` (package-private `String`).

- [ ] **Step 1: Copy `datashare-devenv.properties` into the worktree**

Run: `cp /home/dev/Repositories/datashare/datashare-devenv.properties .`
Expected: `git status --short` stays empty (the file is gitignored).

- [ ] **Step 2: Write the failing tests**

In `ElasticsearchIndexerTest`, next to `test_create_entities_index_maps_a_namespaced_property` (the class already deletes `prj-entities.entities` around each test):

```java
private static final String ENTITY_WITH_SOURCE_DOCUMENTS = """
        {"entityId":"person-1","sourceDocuments":{
          "path":["/data/leak/emails/a.pdf"],
          "dirname":["/data/leak/emails"],
          "contentType":["application/pdf"],
          "language":["FRENCH"],
          "extractionLevel":[1],
          "extractionDate":["2020-07-08T12:13:14.000Z"],
          "metadata":{"tika_metadata_dcterms_created":["2019-03-04T05:06:07Z","not a date"]}}}""";

@Test
public void test_the_entities_index_filters_on_every_source_document_field() throws Exception {
    indexer.createEntitiesIndex("prj-entities");
    indexer.executeRaw("PUT", "prj-entities.entities/_doc/1?refresh=true", ENTITY_WITH_SOURCE_DOCUMENTS);

    assertThat(searchEntities(term("sourceDocuments.path", "\"/data/leak/emails/a.pdf\""))).contains("person-1");
    assertThat(searchEntities(term("sourceDocuments.dirname", "\"/data/leak/emails\""))).contains("person-1");
    assertThat(searchEntities(term("sourceDocuments.dirname.tree", "\"/data/leak\""))).contains("person-1");
    assertThat(searchEntities(term("sourceDocuments.contentType", "\"application/pdf\""))).contains("person-1");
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
```

with three private helpers: `searchEntities(String body)` posting to `prj-entities.entities/_search` through `indexer.executeRaw`, `term(field, jsonValue)` returning `{"query":{"term":{"<field>":<jsonValue>}}}`, and `range(field, from)` returning `{"query":{"range":{"<field>":{"gte":"<from>"}}}}`. The `"not a date"` value in the fixture is what pins `ignore_malformed`: without it the `PUT` fails.

In `ElasticsearchConfigurationTest`:

```java
@Test
public void test_the_entities_index_splits_directories_on_the_platform_separator() throws Exception {
    JsonNode linux = entitiesBody(ElasticsearchConfiguration.ENTITIES_SETTINGS_RESOURCE_NAME);
    JsonNode windows = entitiesBody(ElasticsearchConfiguration.ENTITIES_SETTINGS_RESOURCE_NAME_WINDOWS);

    assertThat(linux.at("/settings/analysis/tokenizer/path_tokenizer/delimiter").asText()).isEqualTo("/");
    assertThat(windows.at("/settings/analysis/tokenizer/path_tokenizer/delimiter").asText()).isEqualTo("\\");
    assertThat(windows.at("/settings/analysis/tokenizer/path_tokenizer/replacement").asText()).isEqualTo("\\");
    assertThat(windows.at("/settings/analysis/analyzer/folding")).isEqualTo(linux.at("/settings/analysis/analyzer/folding"));
}
```

`entitiesBody(String settingsResource)` is a private helper reading `ElasticsearchConfiguration.createIndexBody(ENTITIES_MAPPING_RESOURCE_NAME, settingsResource)` into a `JsonNode`.

- [ ] **Step 3: Run the tests to verify they fail**

Run: `mvn -pl datashare-index -am test -Dtest='ElasticsearchIndexerTest,ElasticsearchConfigurationTest' -o -Dmaven.gitcommitid.skip=true -Dsurefire.failIfNoSpecifiedTests=false`
Expected: compilation FAILS on `ENTITIES_SETTINGS_RESOURCE_NAME_WINDOWS`. Add the constant alone, rerun, and show the three tests RED (the term queries match nothing because the mapping is `dynamic: false`, the aggregation is rejected, the Windows resource is missing).

- [ ] **Step 4: Add the mapping, the settings and the Windows pick**

In `datashare_entities_index_mappings.json`, under `properties`:

```json
"sourceDocuments": {
  "properties": {
    "path": { "type": "keyword" },
    "dirname": {
      "type": "keyword",
      "fields": {
        "tree": { "type": "text", "analyzer": "path_analyzer", "fielddata": true }
      }
    },
    "contentType": { "type": "keyword" },
    "language": { "type": "keyword" },
    "extractionLevel": { "type": "integer" },
    "extractionDate": { "type": "date", "format": "date_time" },
    "metadata": {
      "properties": {
        "tika_metadata_dcterms_created": { "type": "date", "ignore_malformed": true }
      }
    }
  }
}
```

In `datashare_entities_index_settings.json`, copy `analysis.analyzer.path_analyzer` and `analysis.tokenizer.path_tokenizer` verbatim from `datashare_index_settings.json:22-25` and `:38-45`. `datashare_entities_index_settings_windows.json` is the same file with `"delimiter": "\\"` and `"replacement": "\\"`.

`ElasticsearchConfiguration` gains `static final String ENTITIES_SETTINGS_RESOURCE_NAME_WINDOWS = "datashare_entities_index_settings_windows.json";`. `ElasticsearchIndexer.createEntitiesIndex` picks the settings resource with `IS_OS_WINDOWS`, the way `ElasticsearchConfiguration.createIndex(client, indexName)` does at line 142.

- [ ] **Step 5: Run the tests to verify they pass**

Run: the command of Step 3.
Expected: BUILD SUCCESS, `Tests run:` covers both classes with 0 failures and 0 errors.

- [ ] **Step 6: Commit**

`icij:commit` skill, message: `feat(entity): map the source document properties in the entities index`

---

### Task 2: Carry the source documents on `StructuredEntity`

**Files:**
- Create: `datashare-api/src/main/java/org/icij/datashare/text/SourceDocuments.java`
- Modify: `datashare-api/src/main/java/org/icij/datashare/text/StructuredEntity.java`
- Test: `datashare-api/src/test/java/org/icij/datashare/text/SourceDocumentsTest.java` (new)
- Test: `datashare-api/src/test/java/org/icij/datashare/text/StructuredEntityTest.java`

**Interfaces:**
- Consumes: `org.icij.datashare.text.Document` getters (`getPath()`, `getDirname()`, `getContentType()`, `getLanguage()`, `getExtractionLevel()`, `getExtractionDate()`, `getMetadata()`), `DocumentBuilder.createDoc(String id)`.
- Produces:
  - `public record SourceDocuments(Set<String> path, Set<String> dirname, Set<String> contentType, Set<Language> language, Set<Short> extractionLevel, Set<Date> extractionDate, Map<String, Set<String>> metadata)`
  - `public static SourceDocuments of(Collection<Document> documents)`
  - `StructuredEntity` gains a last record component `SourceDocuments sourceDocuments`, and `public StructuredEntity withSourceDocuments(SourceDocuments sourceDocuments)`. `StructuredEntity.from(ModelEntity)` leaves it `null`.

- [ ] **Step 1: Write the failing tests**

`SourceDocumentsTest`:

```java
private final Document pdf = createDoc("doc-1").with(Path.of("/data/leak/emails/a.pdf"))
        .ofContentType("application/pdf").with(Language.FRENCH).withExtractionLevel((short) 1)
        .extractedAt(new Date(1_594_210_394_000L))
        .with(Map.of("tika_metadata_dcterms_created", "2019-03-04T05:06:07Z")).build();
private final Document bare = createDoc("doc-2").with(Path.of("/data/leak/notes/b.txt"))
        .extractedAt(new Date(1_594_210_394_000L)).build();

@Test
public void test_folds_the_distinct_values_of_every_document() {
    SourceDocuments folded = SourceDocuments.of(List.of(pdf, bare));

    assertThat(folded.path()).containsOnly("/data/leak/emails/a.pdf", "/data/leak/notes/b.txt");
    assertThat(folded.dirname()).containsOnly("/data/leak/emails", "/data/leak/notes");
    assertThat(folded.contentType()).containsOnly("application/pdf", "text/plain");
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
public void test_no_document_folds_to_empty_values() {
    SourceDocuments folded = SourceDocuments.of(List.of());

    assertThat(folded.path()).isEmpty();
    assertThat(folded.metadata().get("tika_metadata_dcterms_created")).isEmpty();
}

@Test
public void test_serializes_like_the_documents_index() {
    Map<String, Object> json = JsonObjectMapper.getMapper().convertValue(SourceDocuments.of(List.of(pdf)), Map.class);

    assertThat(json.get("path")).isEqualTo(List.of("/data/leak/emails/a.pdf"));
    assertThat(json.get("language")).isEqualTo(List.of("FRENCH"));
    assertThat(json.get("extractionLevel")).isEqualTo(List.of(1));
    assertThat(json.get("extractionDate")).isEqualTo(List.of("2020-07-08T12:13:14.000Z"));
    assertThat(json.get("metadata")).isEqualTo(Map.of("tika_metadata_dcterms_created", List.of("2019-03-04T05:06:07Z")));
}
```

In `StructuredEntityTest`:

```java
@Test
public void test_serializes_the_source_documents_under_their_own_key() {
    SourceDocuments none = SourceDocuments.of(List.of());
    StructuredEntity entity = StructuredEntity.from(bareKeyedSource).withSourceDocuments(none);

    Map<String, Object> json = JsonObjectMapper.getJson(entity);

    assertThat(entity.sourceDocuments()).isEqualTo(none);
    assertThat(entity.entityId()).isEqualTo("person-1");
    assertThat(((Map<?, ?>) json.get("sourceDocuments")).get("path")).isEqualTo(List.of());
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -pl datashare-api -am test -Dtest='SourceDocumentsTest,StructuredEntityTest' -o -Dmaven.gitcommitid.skip=true -Dsurefire.failIfNoSpecifiedTests=false`
Expected: compilation FAILS on `SourceDocuments`. Add the record with an `of` that returns empty sets, rerun, and show `test_folds_the_distinct_values_of_every_document`, `test_a_document_without_language_or_metadata_adds_no_null` and `test_serializes_like_the_documents_index` RED.

- [ ] **Step 3: Implement `SourceDocuments.of` and the `StructuredEntity` component**

- Sets are insertion-ordered and skip `null` values. Paths are stored as `Path.toString()`.
- `extractionDate` carries `@JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX")`, the pattern `Document.java:107` uses, so the values pass the `date_time` format of the mapping.
- `metadata` always holds the single key `tika_metadata_dcterms_created`, read as the raw string from `Document.getMetadata()` (not `Document.getCreationDate()`: the documents index holds the raw value). A `null` metadata map contributes nothing.
- In `StructuredEntity`, the only `new StructuredEntity(` call site is `from`, at line 38.

- [ ] **Step 4: Run the tests to verify they pass**

Run: the command of Step 2.
Expected: BUILD SUCCESS, both classes in `Tests run:`, 0 failures, 0 errors (the existing read-back tests of `StructuredEntityTest` included).

- [ ] **Step 5: Commit**

`icij:commit` skill, message: `feat(entity): carry the source document properties on an indexed entity`

---

### Task 3: Fill `sourceDocuments` during the rebuild

**Files:**
- Modify: `datashare-app/src/main/java/org/icij/datashare/model/EntitiesIndexRebuilder.java`
- Test: `datashare-app/src/test/java/org/icij/datashare/model/EntitiesIndexRebuilderTest.java`

**Interfaces:**
- Consumes: `SourceDocuments.of(Collection<Document>)` and `StructuredEntity.withSourceDocuments(SourceDocuments)` from Task 2, the mapping of Task 1, `Indexer.exists(String indexName)`, `Indexer.search(List<String>, Class<? extends Entity>, SearchQuery)`, `Searcher.withSource(String...)`, `Searcher.limit(int)`, `Searcher.execute()`.
- Produces: package-private `EntitiesIndexRebuilder(Indexer indexer, StatementRepository statements, int documentBatchSize)`. The public two-argument constructor delegates to it with `DOCUMENT_BATCH_SIZE = 10_000`.

- [ ] **Step 1: Write the failing tests**

In `EntitiesIndexRebuilderTest`, `setUp` and `tearDown` now delete both indices: `es.delete("prj", Project.entitiesIndex("prj"))`. Add the helpers:

```java
private void addDocument(Document document) throws IOException {
    indexer.createIndex("prj");
    indexer.add("prj", document);
}

private static Document pdf(String id) {
    return createDoc(id).with(Path.of("/data/leak/emails/" + id + ".pdf")).ofContentType("application/pdf")
            .with(Language.FRENCH).withExtractionLevel((short) 1).extractedAt(new Date(1_594_210_394_000L))
            .with(Map.of("tika_metadata_dcterms_created", "2019-03-04T05:06:07Z")).build();
}

private static ModelEntity found(String id, String... documentIds) {
    return new ModelEntity("ftm", id, "Person", Set.of("4.10.2"), Set.of(documentIds), Map.of("name", List.of(id)));
}

private static String term(String field, String jsonValue) {
    return "{\"query\":{\"term\":{\"" + field + "\":" + jsonValue + "}}}";
}
```

and the tests:

```java
@Test
public void test_the_rebuilt_entity_is_filterable_by_its_source_document_properties() throws Exception {
    addDocument(pdf("doc-1"));
    statements.entities.add(found("person-1", "doc-1"));
    rebuilder.rebuild("prj");

    assertThat(search(term("sourceDocuments.path", "\"/data/leak/emails/doc-1.pdf\""))).contains("person-1");
    assertThat(search(term("sourceDocuments.dirname", "\"/data/leak/emails\""))).contains("person-1");
    assertThat(search(term("sourceDocuments.dirname.tree", "\"/data/leak\""))).contains("person-1");
    assertThat(search(term("sourceDocuments.contentType", "\"application/pdf\""))).contains("person-1");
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
    assertThat(search("{\"query\":{\"exists\":{\"field\":\"sourceDocuments.path\"}}}")).doesNotContain("person-1");
}

@Test
public void test_source_documents_are_fetched_beyond_one_batch() throws Exception {
    for (int i = 0; i < 5; i++) {
        addDocument(pdf("doc-" + i));
    }
    statements.entities.add(found("person-1", "doc-0", "doc-1", "doc-2", "doc-3", "doc-4"));
    new EntitiesIndexRebuilder(indexer, statements, 2).rebuild("prj");

    for (int i = 0; i < 5; i++) {
        assertThat(search(term("sourceDocuments.path", "\"/data/leak/emails/doc-" + i + ".pdf\""))).contains("person-1");
    }
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -pl datashare-app -am test -Dtest=EntitiesIndexRebuilderTest -o -Dmaven.gitcommitid.skip=true -Dsurefire.failIfNoSpecifiedTests=false`
Expected: compilation FAILS on the three-argument constructor. Add it (storing the batch size, nothing else), rerun, and show four tests RED: `..._filterable_by_its_source_document_properties`, `..._holds_the_values_of_both`, `..._missing_from_the_index_contributes_nothing` (it asserts on `language`) and `..._fetched_beyond_one_batch`. `..._without_a_documents_index...` only asserts the entity survives: it is green before the change and guards the implementation of Step 3.

- [ ] **Step 3: Implement the fetch and the fold in `EntitiesIndexRebuilder`**

- `rebuild` checks once whether the documents index exists (`indexer.exists(projectId)`: the documents index is named after the project). When it does not, no fetch runs and every entity gets `SourceDocuments.of(List.of())`.
- `index` builds each chunk as `ModelEntity` first, collects the distinct `documentIds()` of the chunk, fetches them, then maps each entity to `StructuredEntity.from(entity).withSourceDocuments(SourceDocuments.of(<its documents that were found>))`.
- The fetch splits the ids into batches of `documentBatchSize` and runs one search per batch:

```java
Map<String, Object> ids = Map.of("ids", Map.of("values", batch));
String query = JsonObjectMapper.getMapper().writeValueAsString(ids);
Indexer.Searcher searcher = indexer.search(List.of(projectId), Document.class, new SearchQuery(query));
searcher.withSource(SOURCE_FIELDS);
searcher.limit(batch.size());
Stream<? extends Entity> found = searcher.execute();
```

  with `SOURCE_FIELDS = {"path", "contentType", "language", "extractionLevel", "extractionDate", "metadata.tika_metadata_dcterms_created"}` (`Document` derives `dirname` from `path`). An `IOException` from the search is wrapped in `UncheckedIOException`, like the bulk write.
- `DOCUMENT_BATCH_SIZE = 10_000` carries the one comment this change needs: it stays under both `index.max_terms_count` (65,536) and `index.max_result_window` (10,000), so one search returns every hit of a batch.

- [ ] **Step 4: Run the tests to verify they pass**

Run: the command of Step 2.
Expected: BUILD SUCCESS, `Tests run:` for `EntitiesIndexRebuilderTest` with 0 failures and 0 errors, the 16 existing tests included.

- [ ] **Step 5: Format, lint and run the three touched test sets together**

Run: `make format`, then `make lint`, then
`mvn -pl datashare-app -am test -Dtest='EntitiesIndexRebuilderTest,StructuredEntityTest,SourceDocumentsTest,ElasticsearchIndexerTest,ElasticsearchConfigurationTest,StructuredEntityExtractionTaskTest,FtmDumpExtractionTest' -o -Dmaven.gitcommitid.skip=true -Dsurefire.failIfNoSpecifiedTests=false`
Expected: lint reports no drift, BUILD SUCCESS with all seven classes in the `Tests run:` lines.

- [ ] **Step 6: Commit**

`icij:commit` skill, message: `feat(entity): index the source document properties on each entity`
