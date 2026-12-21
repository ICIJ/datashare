# Huge Entity Rebuild Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The entities rebuild finishes even when one entity's source documents would exceed the bulk byte budget (#2637).

**Architecture:** Drop `sourceDocuments.path` (unused by the client, fastest growing field). In `EntitiesIndexRebuilder.bulkAddUnderBudget`, an entity whose own JSON is over `bulkBytes` is replaced by the same entity with `sourceDocuments = null`, logged, and re-measured before the flush decision. An entity still over `bulkBytes` after that is skipped with an error log. An entity found in more than `MAX_SOURCE_DOCUMENTS` documents is not fetched at all.

**Tech Stack:** Java 17 records, Jackson, Elasticsearch 8 (ElasticsearchRule), JUnit 4, fest-assert, Mockito.

**Spec:** `docs/superpowers/specs/2026-12-21-huge-entity-rebuild-design.md`

## Global Constraints

- Budget stays `EntitiesIndexRebuilder.BULK_BYTES = 50L * 1024 * 1024` (`EntitiesIndexRebuilder.java:22`). One new constant, `MAX_SOURCE_DOCUMENTS = 100_000` (Task 3), no new config.
- "Without source documents" means `sourceDocuments == null` (decided here; the spec leaves it open). `null` already round-trips (`StructuredEntityTest.java:79`).
- `SourceDocumentsFetcher.SOURCE_FIELDS` keeps `"path"`: `Document.getDirname` is derived from it (`Document.java:176`).
- No migration: every rebuild drops and re-creates the entities index.
- Implementation branch: `fix/2637-huge-entity-rebuild`, created from this branch before the first commit.
- Worktree setup: copy the gitignored `datashare-devenv.properties` from the main checkout into the worktree, and have ES running (`docker start devenv_elasticsearch_1` if `elasticsearch:9200` is unknown).
- Test command shape (always `-am`, test classes comma-separated, never `+`):
  `mvn -pl <module> -am test -Dtest=A,B -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true > ~/Scratch/logs/datashare/2026-12-21-2637.log 2>&1`
  Run it in the background and poll the log.
- Commit through the `icij:commit` skill, not raw `git commit`. One operation per line, zero comments unless they carry a non-obvious why.
- Before pushing: `make format` then `make lint`.

## Review Focus

1. **An entity whose `documentIds` alone exceed the budget.** After stripping it is still over budget, so Task 3 skips it with an error log naming it. Reviewer checks the log names the entity and that a chunk of only skipped entities sends no bulk.
2. **Two over-budget entities in a row, or one first or last in a chunk.** Each must be stripped and flushed without dropping a neighbour. The Task 2 test puts the big entity between two neighbours; reviewer checks the re-measured size, not the stale one, drives the flush check.
3. **Over-budget entity in a project without a documents index.** Its `sourceDocuments` are already empty; it still gets stripped to `null` and logs a warning. Harmless, spec silent. `test_a_chunk_is_split_into_several_bulks_past_the_byte_budget` (bulkBytes = 1) strips all three entities after Task 2; Task 3 then skips them, so Task 3 replaces it with two packing tests sized from a measured entity.
4. **A reader of `StructuredEntity.sourceDocuments()` that assumes non-null.** No main-code reader exists today (grep `sourceDocuments` in `src/main`: only `StructuredEntity`, `EntitiesIndexRebuilder`). Reviewer re-greps.
5. **A client filter on `sourceDocuments.path`.** The client queries `dirname.tree` only (`datashare-client/src/store/filters/documents/DocumentFilterPath.js:35`, per the spec). Reviewer greps the client for `sourceDocuments.path` before merge.

---

### Task 1: Drop `sourceDocuments.path`

**Files:**
- Modify: `datashare-api/src/main/java/org/icij/datashare/text/SourceDocuments.java:14,22,30`
- Modify: `datashare-index/src/main/resources/datashare_entities_index_mappings.json:40`
- Test: `datashare-api/src/test/java/org/icij/datashare/text/SourceDocumentsTest.java`
- Test: `datashare-api/src/test/java/org/icij/datashare/text/StructuredEntityTest.java`
- Test: `datashare-index/src/test/java/org/icij/datashare/text/indexing/elasticsearch/ElasticsearchIndexerTest.java`
- Test: `datashare-app/src/test/java/org/icij/datashare/model/EntitiesIndexRebuilderTest.java`

**Interfaces:**
- Produces: `record SourceDocuments(Set<String> dirname, Set<String> contentType, Set<Language> language, Set<Short> extractionLevel, Set<Date> extractionDate, Map<String, Set<String>> metadata)`; `SourceDocuments.of(Collection<Document>)` unchanged.

- [ ] **Step 1: Edit the tests that pin `path`**

`SourceDocumentsTest`:
- line 26: delete the `folded.path()` assertion.
- line 57: `assertThat(folded.dirname()).isEmpty();`
- line 68: `assertThat(json.containsKey("path")).isFalse();` (compiles today, fails at runtime: this is the record's RED).

`StructuredEntityTest:91`: `get("dirname")` instead of `get("path")`.

`ElasticsearchIndexerTest`:
- keep `"path"` in the `ENTITY_WITH_SOURCE_DOCUMENTS` fixture (line 1054), so the test also proves a stray field is ignored under `"dynamic": "false"`.
- line 1067: `assertThat(searchEntities(term("sourceDocuments.path", "\"/data/leak/emails/a.pdf\""))).doesNotContain("person-1");` (the mapping's RED).

`EntitiesIndexRebuilderTest`:
- line 244: delete the `sourceDocuments.path` assertion.
- line 289: `exists` on `sourceDocuments.dirname` instead of `sourceDocuments.path` (on `path` it would pass vacuously).
- `test_source_documents_are_fetched_beyond_one_batch` (lines 293-304): `pdf(id)` puts every doc in `/data/leak/emails`, so a dirname check would pass with one batch fetched. Index each doc under its own directory and assert each one:

```java
for (int i = 0; i < 5; i++) {
    addDocument(createDoc("doc-" + i).with(Path.of("/data/leak/dir-" + i + "/doc-" + i + ".pdf")).build());
}
...
for (int i = 0; i < 5; i++) {
    assertThat(search(term("sourceDocuments.dirname", "\"/data/leak/dir-" + i + "\""))).contains("person-1");
}
```

- [ ] **Step 2: Run them and show RED**

Run (background, poll the log):
`mvn -pl datashare-api,datashare-index,datashare-app -am test -Dtest=SourceDocumentsTest,StructuredEntityTest,ElasticsearchIndexerTest,EntitiesIndexRebuilderTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true -Dmaven.test.failure.ignore=true`
(`-Dmaven.test.failure.ignore=true` only for this RED run, so a failure in `datashare-api` does not skip the modules downstream.)
Expected: exactly two failures, `SourceDocumentsTest.test_serializes_like_the_documents_index` (`path` still serialized) and `ElasticsearchIndexerTest.test_the_entities_index_filters_on_every_source_document_field` (`path` still mapped). Paste both failure lines to Pierre.

- [ ] **Step 3: Remove `path` from `SourceDocuments` and the mapping**

Drop the `path` component, its `distinct(...)` line and its constructor argument in `SourceDocuments.java`. Delete `"path": { "type": "keyword" },` from the `sourceDocuments` properties in `datashare_entities_index_mappings.json`. Leave `SourceDocumentsFetcher` alone.

- [ ] **Step 4: Run the same command, expect GREEN**

Expected: all four classes PASS.

- [ ] **Step 5: Commit through `icij:commit`**

Message: `refactor(entity): drop the path of an entity's source documents`

---

### Task 2: Skip the source documents of an over-budget entity

**Files:**
- Modify: `datashare-api/src/main/java/org/icij/datashare/text/StructuredEntity.java`
- Modify: `datashare-app/src/main/java/org/icij/datashare/model/EntitiesIndexRebuilder.java:94-109`
- Test: `datashare-app/src/test/java/org/icij/datashare/model/EntitiesIndexRebuilderTest.java`

**Interfaces:**
- Consumes: `SourceDocuments` without `path` (Task 1).
- Produces: `public StructuredEntity withoutSourceDocuments()` on the `StructuredEntity` record: a copy with every component kept and `sourceDocuments` set to `null`.

- [ ] **Step 1: Write the failing test**

In `EntitiesIndexRebuilderTest`. Inflate the big entity through dirname length, not document count (each `addDocument` is a refresh round trip). The budget sits 5 to 10 times above a neighbour's size and well below the big entity's, since `sizeOf` is private.

```java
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

    int written = new EntitiesIndexRebuilder(indexer, statements, SourceDocumentsFetcher.BATCH_SIZE, budget).rebuild("prj");

    assertThat(written).isEqualTo(3);
    String inPdf = search(term("sourceDocuments.contentType", "\"application/pdf\""));
    assertThat(inPdf).contains("person-before");
    assertThat(inPdf).contains("person-after");
    assertThat(search(term("sourceDocuments.contentType", "\"text/plain\""))).doesNotContain("person-big");
    assertThat(search(term("documentIds", "\"big-2\""))).contains("person-big");
}
```

- [ ] **Step 2: Run it and show RED**

Run: `mvn -pl datashare-app -am test -Dtest=EntitiesIndexRebuilderTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: FAIL on the `text/plain` assertion: today the budget only splits bulks, so `person-big` is indexed with its source documents. Paste the failure line to Pierre.

- [ ] **Step 3: Implement**

`StructuredEntity.withoutSourceDocuments()`: one `new StructuredEntity(...)` with `null` as last argument.

`EntitiesIndexRebuilder`:
- add `private static final Logger LOGGER = LoggerFactory.getLogger(EntitiesIndexRebuilder.class);` (slf4j, as `WebApp.java:28`).
- in the loop of `bulkAddUnderBudget`, order is: measure; if `entityBytes > bulkBytes`, replace `entity` with `entity.withoutSourceDocuments()`, warn, re-measure; only then the existing flush check. Stripping after the flush check would flush on the stale size.
- warning: `LOGGER.warn("entity {} found in {} documents is over the {} bytes bulk budget: indexed without its source documents", entity.entityId(), entity.documentIds().size(), bulkBytes);`
- no log assertion: the repo has no log-capture helper (no `ListAppender` / `LogCaptor` in any test).

- [ ] **Step 4: Run it, expect GREEN**

Same command. Expected: `EntitiesIndexRebuilderTest` PASS, including the unchanged `test_a_chunk_is_split_into_several_bulks_past_the_byte_budget`.

- [ ] **Step 5: Commit through `icij:commit`**

Message: `fix(entity): index an entity over the bulk budget without its source documents`

---

### Task 3: Skip the fetch and the bulk of an entity too big for the rebuild

**Files:**
- Modify: `datashare-app/src/main/java/org/icij/datashare/model/EntitiesIndexRebuilder.java`
- Test: `datashare-app/src/test/java/org/icij/datashare/model/EntitiesIndexRebuilderTest.java`

- [x] **Cap the fetch.** Add `static final int MAX_SOURCE_DOCUMENTS = 100_000` and a `maxSourceDocuments` argument on the package-private constructor. Fetch documents only for entities at or under the cap; an entity over it is built with `null` source documents and a warning naming it, its document count and the cap.
- [x] **Skip what still does not fit.** In `bulkAddUnderBudget`, an entity still over `bulkBytes` after `withoutSourceDocuments()` is skipped with an error log naming it. `bulkAdd` returns 0 on an empty chunk instead of sending it.
- [x] **Tests.** `test_an_entity_over_the_budget_without_its_source_documents_is_skipped`, `test_a_chunk_of_only_skipped_entities_sends_no_bulk`, `test_an_entity_over_the_document_cap_is_indexed_without_fetching_its_documents`, `test_an_entity_at_the_document_cap_keeps_its_source_documents`, and the two packing tests that replace the 1-byte budget test: `test_entities_that_fit_the_budget_one_at_a_time_go_in_one_bulk_each`, `test_entities_that_fit_the_budget_two_at_a_time_share_a_bulk`.
- [x] **Commit:** `fix(entity): skip the fetch and the bulk of an entity too big for the rebuild`
