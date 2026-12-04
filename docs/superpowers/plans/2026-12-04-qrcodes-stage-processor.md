# QRCODES Stage Processor Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn QRCODES into a `StageProcessor<String, Void>` fed by ENQUEUEIDX, like ARTIFACT, and delete the self-scrolling task code.

**Architecture:** `QRCodeStage` decodes one queued document reference per call through `StageItems`; `QRCodeTask` becomes a plain `StageTask<String, Void>` (drain loop, workers, cancel, progress); `Stage.QRCODES` consumes `Payload.ID` so ENQUEUEIDX accepts it as next stage. `QRCodeSaver` returns a `StageResult` instead of counting.

**Tech Stack:** Java 21, Maven, JUnit 4 + fest-assert + Mockito, Elasticsearch (`ElasticsearchRule`), extract-lib `QRCodeDecoder`.

**Spec:** `docs/superpowers/specs/2026-12-04-qrcodes-stage-processor-design.md`

## Global Constraints

- Output unchanged: one `QR code: <value>` line per value appended to `content`, `contentTextLength` updated, values in `metadata.tika_metadata_qr_codes` (`QRCodeSaver.QR_CODES_METADATA_FIELD`).
- Keep the `qr-codes` Temporal workflow name, `TaskType.QR_CODES` and `DatashareTaskFactory.createQRCodeTask`.
- Read documents with source excludes `List.of("content_translated")`, NOT `StageProcessor.SOURCE_EXCLUDES` (that one drops `content`, which the saver appends to).
- **Spec deviation (flagged to Pierre):** non-image and already-decoded documents count as `unchanged`, not `skipped`. `StageTask.logSummary` (`StageTask.java:197`) logs every skipped document as "re-run the QRCODES stage for them"; ENQUEUEIDX sends every document, so `skipped` would flag every PDF. `skipped` stays for "id not in the index" only, like ARTIFACT and LANGUAGE.
- Failures are exceptions thrown from the `StageItems` work lambda; `StageItems` logs and counts them. No catch in the stage.
- Test command prefix (call it `MVN_TEST` below): `mvn -pl datashare-app -am test -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.gitcommitid.skip=true`. Check the `Tests run:` line, not the exit code. Comma-separate classes in `-Dtest`.

## Review Focus

1. A text document (PDF, email) enqueued by ENQUEUEIDX: counted `unchanged`, no ERROR "re-run" line. Pinned by `test_a_non_image_document_is_unchanged` (Task 2).
2. Two parallel workers on two embeds of the same root: each walks the root once with its own one-id set, no double lines. Pinned by `test_each_uncached_embed_walks_its_root` (Task 3).
3. A project whose index predates the qr codes mapping: `createIndex` runs once per run, not per id. Pinned by `test_prepares_the_index_once_per_run` (Task 2).
4. Running `--stages QRCODES` alone (no ENQUEUEIDX) must not fail validation: it drains whatever is queued. Pinned by `test_accepts_qrcodes_after_enqueueidx` plus the dropped "runs alone" rule (Task 1).
5. A rejected Elasticsearch update: counted failed, the next id still processed. Pinned by `test_an_index_error_on_one_document_does_not_stop_the_stage` (Task 2).

---

### Task 1: QRCODES consumes ids and chains after ENQUEUEIDX

**Files:**
- Modify: `datashare-api/src/main/java/org/icij/datashare/Stage.java:16`
- Modify: `datashare-api/src/main/java/org/icij/datashare/PipelineHelper.java:37-44`
- Modify: `datashare-cli/src/main/java/org/icij/datashare/cli/command/StageRunCommand.java:23,33`
- Test: `datashare-api/src/test/java/org/icij/datashare/PipelineHelperTest.java:129-134`
- Test: `datashare-app/src/test/java/org/icij/datashare/tasks/EnqueueFromIndexStageTest.java`

**Interfaces:**
- Produces: `Stage.QRCODES` with `Payload.ID`, `runsOnce() == false`; `Stage.consuming(Payload.ID)` contains `QRCODES`.

- [ ] **Step 1: Write the failing tests**

Replace `test_rejects_qrcodes_together_with_another_stage` in `PipelineHelperTest`:

```java
@Test
public void test_accepts_qrcodes_after_enqueueidx() {
    assertThat(new PipelineHelper(new PropertiesProvider(new HashMap<>() {{
        put("stages", "ENQUEUEIDX,QRCODES");
    }})).stages).containsExactly(Stage.ENQUEUEIDX, Stage.QRCODES);
}
```

Add to `EnqueueFromIndexStageTest`, same shape as `test_next_stage_option_overrides_the_stages_chain`:

```java
@Test
public void test_qrcodes_is_a_valid_next_stage() throws Exception {
    indexDocs(1);
    StageResult result = stage.process(List.of(), ctx(Map.of("stages", "ENQUEUEIDX,QRCODES")));
    assertThat(result.updated()).isEqualTo(1);
}
```

- [ ] **Step 2: Run to verify they fail**

Run: `$MVN_TEST -Dtest=PipelineHelperTest,EnqueueFromIndexStageTest`
Expected: `test_accepts_qrcodes_after_enqueueidx` fails with `IllegalArgumentException: QRCODES runs alone`; `test_qrcodes_is_a_valid_next_stage` fails with `--nextStage QRCODES has no task draining its queue`.

- [ ] **Step 3: Implement**

- `Stage.java`: `QRCODES(false, Payload.ID)`.
- `PipelineHelper.java`: the "runs alone" loop keeps `Stage.ENTITIES` only; write it as a single `if` on `Stage.ENTITIES` (no one-element list).
- `StageRunCommand.java`: help line becomes `"  QRCODES        Add QR code values to images already indexed"`; example becomes `"  datashare -P my-project stage run --stages ENQUEUEIDX,QRCODES"`.

- [ ] **Step 4: Run to verify they pass**

Run: `$MVN_TEST -Dtest=PipelineHelperTest,EnqueueFromIndexStageTest,StageRunCommandTest`
Expected: all pass, `Failures: 0, Errors: 0`.

- [ ] **Step 5: Commit** (via `icij:commit`)

`feat(tasks): let ENQUEUEIDX feed the QRCODES stage`

---

### Task 2: QRCodeStage decodes standalone images, QRCodeTask becomes a StageTask

**Files:**
- Create: `datashare-app/src/main/java/org/icij/datashare/tasks/QRCodeStage.java`
- Modify: `datashare-app/src/main/java/org/icij/datashare/tasks/QRCodeSaver.java`
- Rewrite: `datashare-app/src/main/java/org/icij/datashare/tasks/QRCodeTask.java` (same shape as `ArtifactTask.java`)
- Modify: `datashare-app/src/main/java/org/icij/datashare/mode/CommonMode.java:564` (register `new QRCodeStage(indexer)` after `ArtifactStage`)
- Delete: `ImageReferenceSpool.java`, `QRCodeCounters.java`, `QRCodeImageDecoder.java`, `EmbeddedImageDecoder.java` (all in `datashare-app/src/main/java/org/icij/datashare/tasks/`)
- Test: `git mv QRCodeTaskIntTest.java QRCodeStageIntTest.java` (same directory), then rewrite its cases.

**Interfaces:**
- Produces:
  - `public class QRCodeStage implements StageProcessor<String, Void>`; `public QRCodeStage(Indexer indexer)`. `stage()` = `Stage.QRCODES`, `itemType()` = `String.class`.
  - `QRCodeSaver(Indexer indexer, String projectName)`; `StageResult save(Document document, List<String> values) throws IOException` returns `(1,0,0,0)` after the update, `(0,1,0,0)` when `values` is empty. Update exceptions propagate. `appendQrCodeLines` unchanged.
  - `QRCodeTask(DocumentCollectionFactory<String> factory, StageRegistry registry, UpstreamGate.Factory gateFactory, @Assisted Task<Long> taskView, @Assisted Function<Double, Void> updateCallback)`, extends `StageTask<String, Void>` with `Stage.QRCODES`; keeps `@TemporalSingleActivityWorkflow(name = "qr-codes", activityOptions = @ActivityOpts(timeout = "P7D"))` and `@TaskGroup(TaskGroupType.Java)`.

**Per-run setup** (`ctx.resource(SourceExtractor.class, ...)`, no record): if `!indexer.exists(project)` throw `IllegalArgumentException("project %s has no index")`; call `indexer.createIndex(project)`; return `new SourceExtractor(new PropertiesProvider(ctx.options()))`. Wrap the checked `IOException` in `UncheckedIOException`. Project name = `ctx.project().getName()`. Build the `QRCodeSaver` per `process` call.

**Per id** (inside `new StageItems(logger, ctx).forEach(...)`):
1. `indexer.get(project, DocReference.parse(entry), List.of("content_translated"))`; null → `(0,0,1,0)`.
2. `contentType` null or not starting with `image/` → `(0,1,0,0)`.
3. metadata contains `QR_CODES_METADATA_FIELD` → `(0,1,0,0)`.
4. Root image: if `!Files.isReadable(path)` throw `NoSuchFileException(path)` (the decoder returns no value for an unreadable file, which would pass for "no code"); else `saver.save(doc, QRCodeDecoder.decode(path))`.

- [ ] **Step 1: Write the failing tests**

In `QRCodeStageIntTest`, keep the fixture helpers (`png`, `plainPng`, `eml`, `mailWithTwoCodes`, `index`, `documentAt`, `qrLines`, `documentsWithMetadataKey`, `assertDecoded`) and the two `appendQrCodeLines` tests. Drop the spool, scroll, progress, cancel, two-projects and called-twice tests (StageTask owns those). Add helpers:

```java
private StageResult process(QRCodeStage stage, StageContext<Void> ctx, String... refs)
private String ref(Path file)  // DocReference.fromDocument(documentAt(file)).toQueueEntry()
private StageContext<Void> ctx()  // new DefaultStageContext<>("taskId", Project.project(es.getIndexName()), Map.of("defaultProject", es.getIndexName()), out -> {})
```

Tests (assertions are the contract):

```java
test_appends_the_value_to_a_standalone_image
    // qr.png + plain.png: result == new StageResult(1, 1, 0, 0); qr content endsWith "QR code: " + QR_VALUE + "\n";
    // contentTextLength == content.length(); metadata QR_KEY == List.of(QR_VALUE); contentLength unchanged;
    // plain has no QR_KEY and same content
test_a_second_run_changes_nothing
    // process twice: qrLines(qr) == 1; second result == new StageResult(0, 1, 0, 0)
test_skips_a_document_already_decoded_at_index_time
    // indexed with qrCodes=true: content unchanged, qrLines == 1, result == new StageResult(0, 1, 0, 0)
test_a_non_image_document_is_unchanged
    // the eml root of mailWithTwoCodes: result == new StageResult(0, 1, 0, 0), no QR_KEY on it
test_an_unknown_id_is_skipped
    // List.of("unknownId", ref(qr)): result == new StageResult(1, 0, 1, 0)
test_a_missing_file_does_not_stop_the_stage
    // qr + moved (deleted after indexing): result == new StageResult(1, 0, 0, 1); qr decoded; moved untouched
test_an_index_error_on_one_document_does_not_stop_the_stage
    // spy indexer throws RuntimeException on update(rejectedId): result == new StageResult(1, 0, 0, 1)
test_prepares_the_index_once_per_run
    // spy indexer, two process() calls on the same ctx: verify(spy, times(1)).createIndex(es.getIndexName())
test_a_project_without_index_is_rejected
    // ctx on Project.project("no-such-index"): assertThrows(IllegalArgumentException.class, ...)
test_the_task_drains_its_queue
    // put ref(qr) in stringQueueFactory.createQueue("extract:queue:qrcodes", String.class);
    // new QRCodeTask(stringQueueFactory, new StageRegistry().register(new QRCodeStage(indexer)),
    //     new UpstreamGate.Factory(taskRepository), taskView, progress -> null).call() == 1L; qr decoded
```

- [ ] **Step 2: Run to verify they fail**

Run: `$MVN_TEST -Dtest=QRCodeStageIntTest`
Expected: compilation failure, `cannot find symbol: class QRCodeStage` (and the new `QRCodeTask` constructor). Show this output to Pierre before Step 3.

- [ ] **Step 3: Implement** `QRCodeStage`, the `QRCodeSaver` change, the `QRCodeTask` rewrite, the `CommonMode` registration and the four deletions as described above. Each operation on its own line, no nested calls. In this task a non-root image goes through the root path (it fails as unreadable or decodes nothing); Task 3 replaces that.

- [ ] **Step 4: Run to verify they pass**

Run: `$MVN_TEST -Dtest=QRCodeStageIntTest,TaskTypeTest,CommonModeTest`
Expected: all pass, `Tests run:` > 0 for each class.

- [ ] **Step 5: Commit** (via `icij:commit`)

`refactor(tasks): decode QR codes in a stage processor fed by ENQUEUEIDX`

---

### Task 3: QRCodeStage decodes embedded images

**Files:**
- Modify: `datashare-app/src/main/java/org/icij/datashare/tasks/QRCodeStage.java`
- Test: `datashare-app/src/test/java/org/icij/datashare/tasks/QRCodeStageIntTest.java`

**Interfaces:**
- Produces: package-private `QRCodeStage(Indexer indexer, Function<Map<String, Object>, SourceExtractor> extractorFactory)` for the spy tests (same pattern as `ArtifactStage`); the public constructor delegates with `options -> new SourceExtractor(new PropertiesProvider(options))`.
- Consumes: `SourceExtractor.cachedEmbeddedSourcePath(Project, Document): Optional<Path>`; `SourceExtractor.forEachEmbed(Project, Document embedded, Set<String> ids, BiConsumer<String, Path> visitor) throws TikaException, IOException, SAXException`; `QRCodeSaver.save` from Task 2.

**Embed path** (`!doc.isRootDocument()`): cached path present → `saver.save(doc, QRCodeDecoder.decode(cached))`. Otherwise `forEachEmbed(project, doc, Set.of(doc.getId()), visitor)`; the visitor decodes and saves inside the callback (the spooled bytes are deleted once it returns) and stores the `StageResult` in an `AtomicReference`. Still null after the walk → throw `IllegalStateException("embed %s not found when parsing root %s")`. Walk exceptions propagate (counted failed).

- [ ] **Step 1: Write the failing tests**

```java
test_each_uncached_embed_walks_its_root
    // mailWithTwoCodes("mail.eml","one","two"), spy SourceExtractor: process the two embed refs
    // assertDecoded("one"); assertDecoded("two"); verify(extractor, times(2)).forEachEmbed(any(), any(), any(), any())
    // and each call's id set has size 1 (ArgumentCaptor<Set<String>>)
test_reads_cached_embeds_without_parsing_the_root
    // indexed with artifacts=raw + artifactDir: assertDecoded("one"), ("two"); verify(extractor, never()).forEachEmbed(...)
test_a_root_that_fails_to_parse_does_not_stop_the_stage
    // a.eml emptied after indexing, b.eml intact: result.failed() == 2; assertDecoded("three"), ("four")
test_an_embed_the_walk_never_yields_counts_as_failed
    // doNothing().when(extractor).forEachEmbed(...): result == new StageResult(0, 0, 0, 2); no document has QR_KEY
```

Embed refs come from `documentsWithContentType("image/png")` (search by content type, map to `DocReference.fromDocument(doc).toQueueEntry()`); add that helper.

- [ ] **Step 2: Run to verify they fail**

Run: `$MVN_TEST -Dtest=QRCodeStageIntTest`
Expected: the four new tests fail (embeds read through the root path: no `QR_KEY`, `forEachEmbed` never called); Task 2 tests still pass. Show this output to Pierre before Step 3.

- [ ] **Step 3: Implement** the embed path in `QRCodeStage` as described above.

- [ ] **Step 4: Run to verify they pass**

Run: `$MVN_TEST -Dtest=QRCodeStageIntTest`
Expected: all pass.

- [ ] **Step 5: Commit** (via `icij:commit`)

`feat(tasks): decode QR codes of embedded images one embed at a time`

---

### Task 4: Format, lint and module suites

- [ ] **Step 1:** `make format` then `make lint`. Expected: no diff left by the formatter after commit, lint clean.
- [ ] **Step 2:** `grep -rn "ImageReferenceSpool\|QRCodeCounters\|QRCodeImageDecoder\|EmbeddedImageDecoder\|runs alone" --include='*.java' .` Expected: only the ENTITIES "runs alone" hits.
- [ ] **Step 3:** In the background: `mvn -pl datashare-app -am test -Dmaven.gitcommitid.skip=true -Dtest='!ExtensionLoaderTest,!TaskManagersIntTest,!BenchDocument,!TaskManagerAmqpTest,!CliModeWorkerAcceptanceTest,!DatashareSystemTrayTest,!BatchDownloadRunnerIntTest' -Dsurefire.failIfNoSpecifiedTests=false`. Expected: only known environment failures (see memory `reference_datashare_local_test_gotchas`); list any other failure with its base-branch comparison.
- [ ] **Step 4:** Commit formatter changes, if any, via `icij:commit`.
