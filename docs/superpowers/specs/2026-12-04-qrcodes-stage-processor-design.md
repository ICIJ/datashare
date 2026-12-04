# QRCODES as an ENQUEUEIDX-fed stage processor

Date: 2026-12-04. Follows `2026-11-17-qr-code-extraction-design.md` (Part B).

## Why

QRCODES runs as a one-off task that scrolls every `image/*` document of the project and spools the ids into its own queue. That duplicates what ENQUEUEIDX already does, ignores `--searchQuery`, and carries its own progress, cancel and counter code. Every other per-document catch-up stage (ARTIFACT, LANGUAGE, CATEGORIZE) is a `StageProcessor` fed by ENQUEUEIDX.

## Goals

- `datashare -P <project> stage run --stages ENQUEUEIDX,QRCODES [--searchQuery ...]` decodes the QR codes of the images among the enqueued ids.
- Same output as today: one `QR code: <value>` line per value appended to `content`, `contentTextLength` updated, values in `metadata.tika_metadata_qr_codes`.
- Drain loop, workers, cancel and progress come from `StageTask`, like ARTIFACT.

## Non-goals

- Grouping embeds by root. The processor gets one id per call (`StageTask` drains entry by entry, several workers), so an uncached embed costs one parse of its root, stopped once the image is found, as for a download. With artifactDir set the image is cached for the next run.
- Sorting ENQUEUEIDX by root: separate issue (draft `~/issue-enqueueidx-sort-by-root.md`).
- PDF inline images (unchanged: reindex with `--qrCodes`).

## Approaches

1. **StageProcessor fed by ENQUEUEIDX, one id per call (picked).** Matches ARTIFACT; deletes the spool and the custom loop. Cost: one root walk per uncached embed.
2. Keep the self-scrolling task, sorted by root. One walk per root, but stays the odd stage out, no `--searchQuery`, and keeps its own cancel/progress code. Rejected by Pierre.
3. StageProcessor that also decodes the image siblings found during a walk. Fewer walks, but parallel workers polling siblings would append the same lines twice. Rejected.

## Design

- `Stage.QRCODES(false, Payload.ID)`: no longer `runOnce`, so ENQUEUEIDX accepts it as `--nextStage` and the executors drain its queue.
- `QRCodeStage implements StageProcessor<String, Void>`, registered in `CommonMode` next to `ArtifactStage`.
- `QRCodeTask extends StageTask<String, Void>`, same shape as `ArtifactTask` (keeps the `qr-codes` Temporal workflow name, `TaskType` and factory method).
- Once per run (`ctx.resource`): check the project index exists (else `IllegalArgumentException`), call `indexer.createIndex` so an older index gets the qr codes mapping, build the `SourceExtractor`.
- Per id, through `StageItems`:
  - `indexer.get` (excluding `content_translated`); null → skipped.
  - `contentType` not `image/*` → skipped.
  - metadata already has `tika_metadata_qr_codes` → skipped.
  - root image → `QRCodeDecoder.decode(path)`; unreadable file → failed.
  - embed → cached bytes from `SourceExtractor.cachedEmbeddedSourcePath`, else `SourceExtractor.getEmbeddedSource` (configured digester first, stops at the image, fills the cache); not found → failed.
  - one conditional update (`Indexer.updateUnlessMetadataSet`) writes the values, even an empty list, so the image counts as decoded; a concurrent run that saved first wins. Values found → updated, else unchanged.
  - any exception → failed (counted by `StageItems`).
- Deleted: `ImageReferenceSpool`, `QRCodeCounters`, `QRCodeImageDecoder`, the per-root batching of `EmbeddedImageDecoder`, the task's own cancel/progress code. `QRCodeSaver` stays, returning instead of counting.
- CLI help: QRCODES no longer "runs alone"; example becomes `stage run --stages ENQUEUEIDX,QRCODES`.

## Left to the builder

- Class split inside the processor (one class vs `QRCodeStage` + `QRCodeSaver`), as long as each stays small.
- Which existing `QRCodeTaskIntTest` cases move to a `QRCodeStageTest` and which are dropped with the spool.
