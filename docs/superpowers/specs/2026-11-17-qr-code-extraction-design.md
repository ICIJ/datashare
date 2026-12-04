# QR code extraction design

Date: 2026-11-17, updated 2026-12-04 to match the shipped code (merges `2026-12-04-qrcodes-stage-processor-design.md`).
Repos: `extract` (extract-lib, 9.26.0) and `datashare`

## Intent

Some documents carry information only inside a QR code: a whole image that is a QR code, or a QR code inside a PDF, a Word file or an email attachment. Before this work nothing in datashare or extract-lib decoded QR codes or barcodes, and Tesseract (the only image reader) does not read them.

A journalist should be able to:

1. **Search** for a value that only exists inside a QR code (a URL, a wallet address, an ID) and find the document.
2. **See** the decoded value when reading the document.

## Goals

- Decode 2D codes found in images during indexing and add their values to the document's text.
- Work whether OCR is on or off, behind its own opt-in option.
- Offer a catch-up stage for projects already indexed, so they do not need a full reindex to get QR text on images they already hold.

## Non-goals

- 1D barcodes (EAN, Code 128, ...): high false-positive rate on text-heavy scans.
- Any client (UI) change, and any ES mapping change beyond the one field below.
- Placing the `QR code:` line at the code's position within an image's OCR text (via hOCR line boxes). Considered and deferred by Pierre: it moves decoding inside the OCR parser, forces hOCR, and shifts stored page offsets. Follow-up if users ask.
- Parsing or following the decoded values (no URL fetching, no vCard/Wi-Fi parsing).
- Catching up PDF inline images or rendered PDF pages in the QRCODES stage: they are not documents of their own, and catching them up would mean re-parsing every PDF, close to a reindex. Projects that need them reindex with `--qrCodes` (Pierre's decision, 2026-11-18).
- Grouping embeds by root in the QRCODES stage (see Part B).

## Anti-goals

- Changing what gets indexed for projects that do not turn the option on. With the option off, the index must be byte-for-byte what it is today.
- Duplicated `QR code:` lines when the catch-up stage runs twice, runs with parallel workers, or runs on documents already decoded at index time.
- Making OCR slower or less reliable. A decoding failure must never fail the document or skip its OCR.

## Decisions

### Formats

QR code, Data Matrix, Aztec and PDF417, through ZXing (`com.google.zxing:core`, pure Java, Apache 2.0). These are the 2D formats ZXing's `MultiFormatReader` supports, at no extra cost.

### Storage

Two places, both written for every decoded value:

1. **`content`**: one line per value appended after the document's existing text: `QR code: <value>`. The label stays `QR code` for every 2D format, because that is what users call them. Search and the viewer already use `content`, so this covers both goals with no client change.
2. **`metadata.tika_metadata_qr_codes`**: a multi-valued list of raw decoded values (Tika `Property` `QRCodeParserDecorator.QR_CODES`, named `qr_codes`, spewed with the usual `tika_metadata_` prefix). It records that the image was decoded, lets the catch-up stage skip already-done documents, and allows filtering later.

The field has an explicit mapping in `datashare_index_mappings.json`: `text` with the `folding` analyzer (searchable by partial value), plus a `keyword` sub-field capped with `ignore_above: 8191`. Without it, `metadata.*` is mapped dynamically with date detection on, so a first value that looks like a date would type the field as `date` and silently drop every later URL. Existing indexes get the field through `Indexer.createIndex`, which on an existing index only adds the qr codes mapping when the index lacks it (`ElasticsearchConfiguration.addQrCodesMapping`; a failure is logged as a warning).

At index time, an image with no code gets neither the line nor the metadata field. The catch-up stage, in contrast, writes an empty list to mark an image as decoded (see Part B).

### Option

- extract-lib option `qrCodes`, default `false`.
- datashare option `--qrCodes`, default off, wired on both CLI surfaces: JOpt (`DatashareCliOptions` + `DatashareCli`) and picocli (`PipelineOptions`, `Boolean`, `arity = "1"`). It reaches the `Extractor` through `IndexTask` the same way `ocrStrategy` does. No JOpt `defaultsTo` and no picocli `defaultValue`: an absent flag emits no key, so a `qrCodes=true` set in a `-s` settings file is kept.

## Approaches

| | Approach | Trade-off | Picked |
|---|---|---|---|
| A | Parser decorator in extract-lib, decoding images during INDEX | Covers standalone images, images inside documents and rendered PDF pages; existing projects need a reindex | Yes, first |
| B | Datashare catch-up stage over image documents already in the index | No reindex; cannot see PDF images, which are never documents of their own | Yes, second |
| - | Reuse a Tika barcode parser | Tika ships none | Dropped |
| - | Post-process OCR output | Ties QR decoding to OCR being on, against the decision above | Dropped |

Pierre picked both: A first, then B, sharing one decoder class from extract-lib.

## Part A: extract-lib (shipped in 9.24.0)

### Decoder

`org.icij.extract.qrcode.QRCodeDecoder.decode(Path)` returns the decoded strings, empty when none. It never throws on undecodable or unreadable images: it returns empty and logs at debug level.

- ZXing multi-code reader with `TRY_HARDER`, so several codes in one image are all returned, in reading order (top to bottom, then left to right), deduplicated, blank values dropped.
- Control characters in a value are replaced with spaces.
- Large scans are subsampled on read to at most 16 million pixels (`MAX_PIXELS`), without a full-resolution ARGB copy and without AWT graphics. Transparent pixels read as white.
- Images under 21 pixels on a side are skipped.
- Every page of a multi-page image is decoded; codes from earlier pages are kept when a later page fails, and a TIFF whose pages loop back stops.
- An `Error` thrown by an ImageIO plugin does not kill the image parse.

### Hook

`Extractor.enableQrCodes()` (called when `qrCodes` is on) wraps parsers with `QRCodeParserDecorator`, applied with `replaceParser` like `CacheParserDecorator`:

- every Tika image parser (`AbstractImageParser` subclasses: PNG, JPEG, GIF, BMP, TIFF, WebP, ...);
- the PDF, transcoding and OCR parsers, so rendered PDF pages and transcoded formats are decoded too;
- with OCR off, a decode-only parser for the types the transcoding parser handled (JBIG2, PCX, JPEG2000, ...).

The decorator spools the input to a `TikaInputStream` file, decodes it, then delegates to the wrapped parser (metadata, plus OCR when on). When values are found, it adds them to the metadata and writes one `<p>QR code: <value></p>` per value just before `</body>`, so text and HTML output both keep them inside the body. The lines are still written when the wrapped parser fails after decoding, and on an OCR cache hit (which replays text without `</body>`). The decorator stays above the OCR cache decorator, because a cache hit restores the text but not the metadata. A nested decorator on the same parse does nothing, so values are not decoded twice.

### PDF images

- **Inline images**: with `qrCodes` on, inline images are extracted even with OCR off, as long as the strategy is `NO_OCR`. Turning OCR off forces `NO_OCR`. Inline images are never child documents: `EmbedSpawner` concatenates them into the parent's text, so their `QR code:` lines land in the PDF's own text, and their values are copied once into the PDF's own `qr_codes` metadata (`QRCodeParserDecorator.copyQrCodes`). Turning `--qrCodes` on adds no documents.
- **Rendered pages**: with a page-rendering `ocrStrategy`, codes are read on the rendered pages: every page with `OCR_AND_TEXT_EXTRACTION` and `OCR_ONLY`, only the pages it renders with `AUTO`. Their values go to the PDF's metadata through `RenderedPagesQRCodeDecorator`; a code repeated on every page (a footer) is kept once.
- **Failed embeds**: values already decoded stay on the parent when an embed parse fails.

### Release

Part A shipped in extract 9.24.0 (9.25.0 is a CI fix); 9.26.0 adds `EmbeddedDocumentExtractor.forEachEmbed` (now unused by datashare, see Part B). datashare's root `pom.xml` pins `extract.version` `9.26.0`.

## Part B: datashare QRCODES stage (catch-up)

QRCODES is a `StageProcessor` fed by ENQUEUEIDX, like ARTIFACT, LANGUAGE and CATEGORIZE. It covers standalone images and images attached to other files (zips, emails, office files).

```
datashare -P <project> stage run --stages ENQUEUEIDX,QRCODES [--searchQuery ...]
```

B does not need `--qrCodes`; running the stage is the opt-in. `--searchQuery` narrows the documents ENQUEUEIDX sends.

### Wiring

- `Stage.QRCODES(false, Payload.ID)`: not a main stage, not `runOnce`, so ENQUEUEIDX accepts it as next stage and the executors drain its queue. Running `--stages QRCODES` alone drains whatever is already queued.
- `QRCodeStage implements StageProcessor<String, Void>`, registered in `CommonMode` next to `ArtifactStage`.
- `QRCodeTask extends StageTask<String, Void>`: drain loop, workers, cancel and progress come from `StageTask`. It keeps the `qr-codes` Temporal workflow name, `TaskType.QR_CODES` and `DatashareTaskFactory.createQRCodeTask`.
- `StageRunCommand` help: `QRCODES  Add QR code values to images already indexed`.

### Per run

Once per run (`ctx.resource`): fail with `IllegalArgumentException` when the project has no index, call `indexer.createIndex` so an older index gets the qr codes mapping, and build the `SourceExtractor`.

### Per id

Each id goes through `StageItems`; any exception counts as failed and the stage moves on.

1. `indexer.get` without the content (`StageProcessor.SOURCE_EXCLUDES`). Not found: skipped.
2. `contentType` not `image/*`, or metadata already has `tika_metadata_qr_codes`: unchanged. Not skipped: `StageTask` logs skipped documents as "re-run the stage", and ENQUEUEIDX sends every document, so every PDF would be flagged.
3. Read the image again, with `content` (only `content_translated` excluded), since the saver appends to it.
4. Read the image bytes:
   - Root image: decode its file. An unreadable file throws (failed): the decoder returns no value for it, which would otherwise pass for "no code".
   - Embed with an artifact cache (`--artifactDir`): decode `SourceExtractor.cachedEmbeddedSourcePath`.
   - Embed without a cache: `SourceExtractor.getEmbeddedSource`, configured digester first, parsing stops once the image is found, as for a download, and the image is cached when `artifactDir` is set. Not found: failed.
5. Save with one conditional update, `Indexer.updateUnlessMetadataSet` (painless script, routed by `rootDocument`): when the metadata field is not set yet, it writes the values (even an empty list, so the image counts as decoded) and, when there are values, appends the `QR code:` lines to `content` and sets `contentTextLength` to the new `content.length()` (`contentLength`, the file size, is untouched). When the field is already set, a concurrent run saved first and the update is a no-op. Values written: updated, else unchanged.

### Cost and accepted trade-offs

- One id per call, several workers: an uncached embed costs one parse of its root, stopped at the image. A mailbox with thousands of uncached images is parsed up to once per image. Accepted (Pierre, 2026-12-04): ARTIFACT has the same cost, and with `artifactDir` set the next run reads the cache. Rejected alternatives: keeping a self-scrolling task sorted by root (one walk per root, but no `--searchQuery` and its own cancel/progress code), and decoding image siblings found during a walk (parallel workers would race on the same siblings).
- Sorting ENQUEUEIDX by root is a separate issue.
- Documents decoded during INDEX (Part A) are skipped by step 2. An image with no code is marked by its empty list and skipped on the next run.

## Testing

- Decoder: zero, one and several codes, reading order, duplicates, Data Matrix/Aztec/PDF417, rotated code, transparent background, large scan, multi-page images, non-image and truncated input (empty, no exception).
- extract-lib: every covered image format, a standalone QR PNG and a PDF holding a QR inline image with OCR on and off, `qrCodes` on and off (off matches today's output), a zip child on the deferred OCR path, HTML output keeps the line inside `<body>`, rendered pages per OCR strategy.
- datashare: option wiring on both CLI surfaces (absent by default, settings file kept); mapping test; `QRCodeStageIntTest` proving the stage appends once, is a no-op on a second run, skips images decoded at index time, leaves non-images unchanged, skips unknown ids, survives a missing file, a rejected update and a root that fails to parse, prepares the index once per run, rejects a project without index, reads cached embeds without parsing the root, and that `QRCodeTask` drains its queue.
- Test fixtures must be generated QR images, never real corpus files.
