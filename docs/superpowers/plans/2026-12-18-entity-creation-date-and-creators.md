# Entity creation date and creators Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every indexed structured entity carries `createdAt` (earliest `written_at` of its current statements) and `creators` (distinct ids of the users who wrote them).

**Architecture:** The run's user id is stored on each `statement` row next to `written_at`. `JooqStatementRepository` reads both columns and collects them while it folds a group, the way it already collects `model_version`. `ModelEntity` and `StructuredEntity` carry the two fields to the entities index, which maps them as `date` and `keyword`.

**Tech Stack:** Java 21 records, jOOQ (codegen from the live `dsbuild` database), Liquibase, Jackson (`JsonObjectMapper`), Elasticsearch, JUnit 4 + fest-assert.

**Spec:** `docs/superpowers/specs/2026-12-18-entity-creation-date-and-creators-design.md`

## Global Constraints

- Last run wins: `replace()` stays the only write path and its delete-then-insert is not touched. A re-run resets the date and replaces the creators of that sheet.
- Changelog `056`: nullable `user_id varchar(96)` on `statement`, the same type as `extraction_mapping.user_id`.
- A CLI run (`nullUser()`, whose `id` is `null`) and every existing row store `null`, which means no creator.
- `creators` holds user ids, distinct, non-null, sorted. No display names.
- Index mapping adds exactly `"createdAt": {"type": "date"}` and `"creators": {"type": "keyword"}`.
- Out of scope: the client filter and sort UI, the FtM entity export, keeping a first date or first user across re-runs.
- Code style: one operation per line, no nested call chains, no comments unless they state a non-obvious why.
- TDD: each task shows its failing test output before any production code is written. A Java test that does not compile counts as RED, quote the compiler error.
- Commit through the `icij:commit` skill. No Claude credit in commit messages.
- Run `make format` and `make lint` before the last commit of each task.

## Decisions the spec left to the builder

- `createdAt` is a `java.util.Date`. `JsonObjectMapper` writes a `Date` as epoch milliseconds, which the default ES `date` format (`strict_date_optional_time||epoch_millis`) accepts. An `Instant` would go through `JavaTimeModule` as decimal seconds, which ES would misread.
- `ModelEntity.from` receives the folded date and users as two more caller-owned collections next to `modelVersions`, filled while the statements are iterated and read once the fold is over.
- `ModelEntity` keeps a 6-argument constructor that passes `null` and an empty set. `FtmTargetModel.java:126` and the 27 test call sites keep compiling unchanged, and the FtM import gets the `null` and empty set the spec asks for.

## Setup (once, before Task 1)

- [ ] Copy the gitignored devenv file into the worktree, or jOOQ codegen fails with "No JDBC Connection configured":

```bash
cp /home/dev/Repositories/datashare/datashare-devenv.properties .
```

- [ ] Check the services are up: `docker start devenv_postgres_1 devenv_elasticsearch_1 devenv_redis_1`

Every `mvn` command below needs `-Dmaven.gitcommitid.skip=true` (T3 worktree) and `-Dsurefire.failIfNoSpecifiedTests=false`, never drops `-am`, and separates test classes with commas. Run them in the background with output to `~/Scratch/logs/datashare/2026-12-18-<topic>.log` and poll.

## Review Focus

1. A statement row written before changelog `056`, or by a CLI run: the entity is indexed with an empty `creators`, and `createdAt` still set. Pinned in Task 2 (`test_a_run_without_user_gives_the_entity_no_creator`).
2. An entity fed by two sheets where only one is re-run: `createdAt` stays the older sheet's date and `creators` keeps the older sheet's user. Pinned in Task 2 (`test_rerunning_one_sheet_keeps_the_date_and_creator_of_the_other`).
3. An entity whose statements come from an FtM import (`createdAt` null): the rebuild still indexes it and it survives a sort on `createdAt`. Pinned in Task 4 (`test_an_entity_without_creation_date_is_still_indexed_and_sorted_last`).
4. The date round trip through the database: `written_at` is a zone-less `datetime` written in the JVM default zone, so it must be read back in the same zone or `createdAt` shifts by the UTC offset. Pinned in Task 2 by asserting `createdAt` equals `time.now()`.
5. The same user writing two sheets of one entity: `creators` lists the id once. Pinned in Task 1 (`test_from_keeps_each_creator_once_in_natural_order`).

---

### Task 1: `ModelEntity` and `StructuredEntity` carry `createdAt` and `creators`

**Files:**
- Modify: `datashare-api/src/main/java/org/icij/datashare/model/ModelEntity.java`
- Modify: `datashare-api/src/main/java/org/icij/datashare/text/StructuredEntity.java`
- Test: `datashare-api/src/test/java/org/icij/datashare/model/ModelEntityTest.java`
- Test: `datashare-api/src/test/java/org/icij/datashare/text/StructuredEntityTest.java`

**Interfaces:**
- Produces:
  - `record ModelEntity(String model, String id, String type, Set<String> modelVersions, Set<String> documentIds, Map<String, List<String>> properties, Date createdAt, Set<String> creators)`. `createdAt` may be null, `creators` may not.
  - `ModelEntity(String model, String id, String type, Set<String> modelVersions, Set<String> documentIds, Map<String, List<String>> properties)`: delegates with `null` and `Set.of()`.
  - `static ModelEntity from(Iterable<Statement> statements, Set<String> modelVersions, SortedSet<Date> writtenAt, Set<String> userIds)`: `createdAt` is `writtenAt.first()`, or null when the set is empty. Both collections are read after the statements were iterated.
  - `static ModelEntity from(Iterable<Statement> statements, Set<String> modelVersions)`: kept, delegates with two empty sets.
  - `record StructuredEntity(String entityId, String model, String entityType, Set<String> modelVersions, Set<String> documentIds, Map<String, List<String>> properties, Date createdAt, Set<String> creators)`.

- [ ] **Step 1: Write the failing tests**

In `ModelEntityTest` (`statement(property, value, column)` is the file's existing helper):

```java
@Test
public void test_from_takes_the_earliest_written_date_as_creation_date() {
    Date earlier = new Date(1_000L);
    Date later = new Date(2_000L);

    ModelEntity entity = ModelEntity.from(List.of(statement("name", "Jane Doe", "full_name")), Set.of("4.10.2"),
                                          new TreeSet<>(Set.of(later, earlier)), Set.of());

    assertThat(entity.createdAt()).isEqualTo(earlier);
}

@Test
public void test_from_keeps_each_creator_once_in_natural_order() {
    Set<String> userIds = new LinkedHashSet<>(List.of("bob", "alice", "bob"));

    ModelEntity entity = ModelEntity.from(List.of(statement("name", "Jane Doe", "full_name")), Set.of("4.10.2"),
                                          new TreeSet<>(), userIds);

    assertThat(new ArrayList<>(entity.creators())).containsExactly("alice", "bob");
}

@Test
public void test_from_reads_the_dates_and_users_once_the_statements_were_iterated() {
    SortedSet<Date> writtenAt = new TreeSet<>();
    Set<String> userIds = new TreeSet<>();
    Iterable<Statement> lazy = () -> {
        writtenAt.add(new Date(1_000L));
        userIds.add("alice");
        return List.of(statement("name", "Jane Doe", "full_name")).iterator();
    };

    ModelEntity entity = ModelEntity.from(lazy, Set.of("4.10.2"), writtenAt, userIds);

    assertThat(entity.createdAt()).isEqualTo(new Date(1_000L));
    assertThat(entity.creators()).containsOnly("alice");
}

@Test
public void test_an_entity_without_row_metadata_has_no_creation_date_and_no_creator() {
    ModelEntity entity = ModelEntity.from(List.of(statement("name", "Jane Doe", "full_name")), Set.of("4.10.2"));

    assertThat(entity.createdAt()).isNull();
    assertThat(entity.creators()).isEmpty();
    assertThat(new ModelEntity("ftm", "p-1", "Person", Set.of(), Set.of(), Map.of()).creators()).isEmpty();
}

@Test
public void test_the_entity_copies_the_creators_it_was_handed() {
    ModelEntity entity = new ModelEntity("ftm", "p-1", "Person", Set.of(), Set.of(), Map.of(), null,
                                         new HashSet<>(Set.of("alice")));

    assertThrows(UnsupportedOperationException.class, () -> entity.creators().add("bob"));
    assertThrows(NullPointerException.class,
                 () -> new ModelEntity("ftm", "p-1", "Person", Set.of(), Set.of(), Map.of(), null, null));
}
```

In `StructuredEntityTest`:

```java
private final ModelEntity datedSource = new ModelEntity("ftm", "person-1", "Person", Set.of("4.10.2"),
        Set.of("doc-1"), Map.of("name", List.of("Jane Doe")), new Date(1_594_210_394_000L), Set.of("bob", "alice"));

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
```

- [ ] **Step 2: Run the tests, show the failure**

Run: `mvn -pl datashare-api -am test -Dtest=ModelEntityTest,StructuredEntityTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: compilation FAILS on `ModelEntity.from(...)` with 4 arguments, the 8-argument constructor, `createdAt()` and `creators()`. Quote the compiler output.

- [ ] **Step 3: Implement**

- `ModelEntity`: append the two components, add the 6-argument constructor and the 4-argument `from`, make the 2-argument `from` delegate. In the compact constructor: `Objects.requireNonNull(creators, "creators")`, then `creators = Collections.unmodifiableSortedSet(new TreeSet<>(creators))` (sorted, so the indexed JSON is deterministic; `Set.copyOf` would lose the order).
- `StructuredEntity`: append the two components and pass `entity.createdAt()` and `entity.creators()` in `from`.

- [ ] **Step 4: Run the tests, show them passing**

Run: `mvn -pl datashare-api -am test -Dtest=ModelEntityTest,StructuredEntityTest,FtmTargetModelTest,FtmTargetModelSerializationTest,TargetModelValidationTest,FtmJsonExporterTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: PASS, no existing test edited.

- [ ] **Step 5: Commit** (`icij:commit`): `feat(entity): carry the creation date and the creators on an entity`

---

### Task 2: Store the user on each statement and fold it with the date

**Files:**
- Create: `datashare-db/src/main/resources/liquibase/changelog/changes/056-statement-user-id.yml`
- Modify: `datashare-db/src/main/resources/liquibase/changelog/db.changelog.yml` (append the include after `055`)
- Modify: `datashare-api/src/main/java/org/icij/datashare/model/StatementRepository.java`
- Modify: `datashare-db/src/main/java/org/icij/datashare/db/JooqStatementRepository.java`
- Modify (signature only): `datashare-app/src/main/java/org/icij/datashare/tasks/StructuredEntityExtractionTask.java:127`, `datashare-app/src/test/java/org/icij/datashare/tasks/InMemoryStatementRepository.java:43`, `datashare-app/src/test/java/org/icij/datashare/tasks/StructuredEntityExtractionTaskTest.java:237,260,399`, `datashare-app/src/test/java/org/icij/datashare/model/EntitiesIndexRebuilderTest.java:227`
- Test: `datashare-db/src/test/java/org/icij/datashare/db/JooqStatementRepositoryTest.java`

**Interfaces:**
- Consumes: `ModelEntity.from(Iterable<Statement>, Set<String>, SortedSet<Date>, Set<String>)` from Task 1.
- Produces:
  - `Replaced replace(String projectId, String runId, String userId, String documentId, String sheet, Stream<Statement> statements, boolean verbatimIds, Runnable beforeCommit)`: the abstract method, `userId` nullable.
  - `default Replaced replace(String projectId, String runId, String documentId, String sheet, Stream<Statement> statements)`: unchanged signature, delegates with a `null` user.
  - `save(...)`: unchanged signature, writes a `null` user.

- [ ] **Step 1: Write the failing tests**

In `JooqStatementRepositoryTest`. Add this helper next to `statement(...)`:

```java
private static Statement statementOn(String sheet, String property, String value) {
    return Statement.of("ftm", "e-1", "Person", property, value, new Statement.Provenance("doc-1", sheet, 12L, property));
}

private void replaceAs(String userId, String sheet, Statement... statements) {
    repository.replace("prj", "run-" + userId, userId, "doc-1", sheet, Stream.of(statements), false, () -> {});
}
```

```java
@Test
public void test_replace_stores_the_user_on_every_row() {
    replaceAs("alice", "s1", statementOn("s1", "name", "Ada"), statementOn("s1", "birthDate", "1815-12-10"));

    assertThat(dbRule.dsl().select(STATEMENT.USER_ID).from(STATEMENT).fetch(STATEMENT.USER_ID))
            .containsExactly("alice", "alice");
}

@Test
public void test_an_entity_carries_the_earliest_write_date_and_every_creator() {
    replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
    time.addMilliseconds(60_000);
    replaceAs("alice", "s2", statementOn("s2", "birthDate", "1815-12-10"));

    ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

    assertThat(entity.createdAt()).isEqualTo(time.now);
    assertThat(new ArrayList<>(entity.creators())).containsExactly("alice", "bob");
}

@Test
public void test_the_streamed_entities_carry_the_date_and_the_creators_too() {
    replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
    time.addMilliseconds(60_000);
    replaceAs("alice", "s2", statementOn("s2", "birthDate", "1815-12-10"));

    List<ModelEntity> entities = repository.entities("prj", Stream::toList);

    assertThat(entities).hasSize(1);
    assertThat(entities.get(0).createdAt()).isEqualTo(time.now);
    assertThat(new ArrayList<>(entities.get(0).creators())).containsExactly("alice", "bob");
}

@Test
public void test_a_rerun_resets_the_date_and_replaces_the_creator_of_its_sheet() {
    replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
    time.addMilliseconds(60_000);
    replaceAs("alice", "s1", statementOn("s1", "name", "Ada"));

    ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

    assertThat(entity.createdAt()).isEqualTo(new Date(time.now.getTime() + 60_000));
    assertThat(entity.creators()).containsOnly("alice");
}

@Test
public void test_rerunning_one_sheet_keeps_the_date_and_creator_of_the_other() {
    replaceAs("bob", "s1", statementOn("s1", "name", "Ada"));
    time.addMilliseconds(60_000);
    replaceAs("alice", "s2", statementOn("s2", "birthDate", "1815-12-10"));
    time.addMilliseconds(60_000);
    replaceAs("carol", "s2", statementOn("s2", "birthDate", "1815-12-10"));

    ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

    assertThat(entity.createdAt()).isEqualTo(time.now);
    assertThat(new ArrayList<>(entity.creators())).containsExactly("bob", "carol");
}

@Test
public void test_a_run_without_user_gives_the_entity_no_creator() {
    replaceAs(null, "s1", statementOn("s1", "name", "Ada"));
    repository.save("prj", "run-2", Stream.of(statementOn("s2", "birthDate", "1815-12-10")));

    ModelEntity entity = repository.entity("prj", "e-1").orElseThrow();

    assertThat(entity.creators()).isEmpty();
    assertThat(entity.createdAt()).isEqualTo(time.now);
    assertThat(repository.entities("prj", Stream::toList).get(0).creators()).isEmpty();
}
```

`time.now` is the rule's fixed start (`2020-07-08T12:13:14Z`), `time.addMilliseconds` moves the mocked clock. If `addMilliseconds` turns out to mutate `time.now` in place, capture `new Date(time.now.getTime())` at the top of each test and assert against that copy.

- [ ] **Step 2: Run the tests, show the failure**

Run: `mvn -pl datashare-db -am test -Dtest=JooqStatementRepositoryTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: compilation FAILS on `STATEMENT.USER_ID` and on the 8-argument `replace`. Quote the compiler output.

- [ ] **Step 3: Add the column and regenerate jOOQ**

`056-statement-user-id.yml`: one changeSet, `id: 101`, `author: pirhoo`, no `dbms` (a nullable column without default is the one `addColumn` SQLite applies faithfully):

```yaml
databaseChangeLog:
  - changeSet:
      id: 101
      author: pirhoo
      changes:
        - addColumn:
            tableName: statement
            column:
              name: user_id
              type: varchar(96)
```

Append the include to `db.changelog.yml` after the `055` entry, same shape. Then run `make generate` (it runs `migrate` first, against the `dsbuild` database).
Expected: `STATEMENT.USER_ID` exists in `datashare-db/target/generated-sources`.

- [ ] **Step 4: Implement the write and the fold**

`StatementRepository`: add `String userId` after `runId` on the abstract `replace`, and make the 5-argument default pass `null`. Update the Javadoc of the abstract method with one sentence: the user is stored on every row written, null for a run without one.

`JooqStatementRepository`:
- `Write` becomes `record Write(String projectId, String runId, String userId, LocalDateTime now)`. `save` passes `null`, `replace` passes its `userId`.
- `row(...)` calls `row.setUserId(write.userId())`.
- `saveChunk` is not touched: only `save` can hit the conflict branch, and it always writes a `null` user.
- `READ_FIELDS` gains `STATEMENT.WRITTEN_AT` and `STATEMENT.USER_ID`.
- `Row` becomes `record Row(Statement statement, String modelVersion, Date writtenAt, String userId)`. `toRow` builds the date in the zone `now()` wrote it in:

```java
Timestamp written = Timestamp.valueOf(row.get(STATEMENT.WRITTEN_AT));
Date writtenAt = new Date(written.getTime());
```

  (a plain `Date`, not the `Timestamp`: `Timestamp.equals(Date)` is false, which would break record equality.)
- `Groups.next()` creates a `SortedSet<Date> writtenAt` and a `Set<String> userIds` (both `TreeSet`) next to `modelVersions`, hands all three to `group(...)`, and calls the 4-argument `ModelEntity.from`. The inner iterator's `next()` adds `current.writtenAt()` and, when it is not null, `current.userId()`.
- `entity(...)`: collect the same two sets from `group` the way `versions(group)` does, skipping null user ids, and call the 4-argument `from`.

`datashare-app` (signature only, so the module compiles): add the `String userId` parameter to the four test overrides listed above and pass it through to `super.replace`. In `StructuredEntityExtractionTask.java:127` pass `null` for now: Task 3 replaces it behind a failing test.

- [ ] **Step 5: Run the tests, show them passing**

Run: `mvn -pl datashare-db -am test -Dtest=JooqStatementRepositoryTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: PASS on both dialects, the pre-existing tests included.

Then: `mvn -pl datashare-app -am test-compile -Dmaven.gitcommitid.skip=true`
Expected: BUILD SUCCESS.

- [ ] **Step 6: Commit** (`icij:commit`): `feat(entity): store the run's user on statements and fold it with the write date`

---

### Task 3: The extraction task writes its user

**Files:**
- Modify: `datashare-app/src/main/java/org/icij/datashare/tasks/StructuredEntityExtractionTask.java:127`
- Modify: `datashare-app/src/test/java/org/icij/datashare/tasks/InMemoryStatementRepository.java`
- Test: `datashare-app/src/test/java/org/icij/datashare/tasks/StructuredEntityExtractionTaskTest.java`

**Interfaces:**
- Consumes: the 8-argument `StatementRepository.replace` from Task 2.
- Produces: `InMemoryStatementRepository.writers`, a `final List<String>` holding the `userId` of each `replace` call, nulls included.

- [ ] **Step 1: Write the failing test**

`InMemoryStatementRepository.replace` appends its `userId` to `writers` on entry. In `StructuredEntityExtractionTaskTest`, reuse the fixtures of `test_refuses_a_project_the_user_is_not_granted` (`source(...)`, `stored(mapping("m1"))`, a hand-built `taskView`) and the file's existing `task("m1")` helper for the user-less run. If `statements` is not an `InMemoryStatementRepository` in this class, build one locally and pass it to the task constructor.

```java
@Test
public void test_writes_the_statements_under_the_user_who_ran_the_task() throws Exception {
    source("companies.csv", "text/csv", "id,name\n1,ACME\n");
    stored(mapping("m1"));
    Task<StructuredEntityExtractionResult> taskView = new Task<>(
            StructuredEntityExtractionTask.class.getName(), User.localUser("alice", List.of("prj")),
            Map.of("defaultProject", "prj", "mappingId", "m1"));

    new StructuredEntityExtractionTask(indexer, statements, service, new PropertiesProvider(), taskView,
                                       done -> null).call();

    assertThat(statements.writers).containsExactly("alice");
}
```

The user-less (CLI) run gets no test here: it could never be RED, and Task 2 pins the null user at the repository.

If `service` refuses "alice" on the mapping (the class has an authorizer-backed variant), grant her the way the neighbouring passing tests grant their user. The assertion on `writers` does not change.

- [ ] **Step 2: Run the tests, show the failure**

Run: `mvn -pl datashare-app -am test -Dtest=StructuredEntityExtractionTaskTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: `test_writes_the_statements_under_the_user_who_ran_the_task` FAILS (got `[null]`, expected `["alice"]`).

- [ ] **Step 3: Implement**

In `call()`, pass `user.id` (the `User user` local read at line 84) as the `userId` argument of `statements.replace`.

- [ ] **Step 4: Run the tests, show them passing**

Run: same command as Step 2, plus `FtmDumpExtractionTest` in the `-Dtest` list.
Expected: PASS.

- [ ] **Step 5: Commit** (`icij:commit`): `feat(entity): record who ran a structured entity extraction`

---

### Task 4: Map `createdAt` and `creators` in the entities index

**Files:**
- Modify: `datashare-index/src/main/resources/datashare_entities_index_mappings.json`
- Test: `datashare-app/src/test/java/org/icij/datashare/model/EntitiesIndexRebuilderTest.java`

**Interfaces:**
- Consumes: the 8-argument `ModelEntity` constructor from Task 1.

- [ ] **Step 1: Write the failing tests**

Add a helper next to `bareKeyed`, then the tests (`search` returns the raw response body):

```java
private static ModelEntity written(String id, Date createdAt, String... creators) {
    return new ModelEntity("ftm", id, "Person", Set.of("4.10.2"), Set.of("doc-1"), Map.of("name", List.of(id)),
                           createdAt, Set.of(creators));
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
```

- [ ] **Step 2: Run the tests, show the failure**

Run: `mvn -pl datashare-app -am test -Dtest=EntitiesIndexRebuilderTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: the two sort tests FAIL on the search ("No mapping found for [createdAt] in order to sort on": the index is `"dynamic": "false"`), and the creator test FAILS on `contains("person-1")`.

- [ ] **Step 3: Implement**

In `datashare_entities_index_mappings.json`, add under `properties`, after `documentIds`:

```json
"createdAt": { "type": "date" },
"creators": { "type": "keyword" },
```

- [ ] **Step 4: Run the tests, show them passing**

Run: same command as Step 2.
Expected: PASS, the pre-existing tests included.

- [ ] **Step 5: Format, lint, full pass on the touched classes**

Run: `make format`, then `make lint`, then:
`mvn -pl datashare-app -am test -Dtest=ModelEntityTest,StructuredEntityTest,JooqStatementRepositoryTest,StructuredEntityExtractionTaskTest,EntitiesIndexRebuilderTest,FtmDumpExtractionTest,EntityExportResourceTest,CliAppEntitiesExportTest -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`
Expected: PASS. Separate any pre-existing environment failure from a failure this branch introduced.

- [ ] **Step 6: Commit** (`icij:commit`): `feat(entity): map the creation date and the creators in the entities index`

---

## Suggested follow-ups (not in this plan)

- Existing projects only get the two fields after their next rebuild (any extraction run triggers one). A one-off rebuild command per project would backfill `createdAt` without waiting; `creators` stays empty for rows written before `056`.
- `modelVersions` and `documentIds` are stored with `Set.copyOf`, so their JSON order is not deterministic, unlike `creators`.
