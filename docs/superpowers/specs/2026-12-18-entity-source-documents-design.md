# Index the source document properties on each entity (#2631)

## Intent

The entities filters need a "Source document" section (path, file type, creation date, language, indexing date, extraction level). An indexed entity only carries `documentIds`, and filtering from the client by document ids breaks above the 65,536 terms limit of Elasticsearch. So each indexed entity carries a copy of these properties, mapped like in the documents index, and the client filters and counts entities directly.

## Goals

- Every entity in `<project>-entities` holds a `sourceDocuments` object with the properties of all its source documents.
- The field names mirror the documents index under the `sourceDocuments.` prefix, so a client filter only gains a prefix.
- The project needs no migration or new setting: a rebuild of the entities index fills the field.

## Non-goals

- Keeping the copy fresh when a document is re-indexed: values refresh on the next rebuild only.
- `nested` documents: two filters combined can match two different documents of the same entity. Accepted for now.
- `path.parts` and the other documents subfields the issue does not list.

## Approaches

1. **Copy at rebuild time (picked).** `EntitiesIndexRebuilder` fetches the source documents of each chunk and attaches their properties before the bulk write. It is the only writer of the entities index, so this is the single place to change.
2. **Elasticsearch enrich pipeline.** Rejected: an enrich processor returns at most 128 matches, so an entity found in more documents silently loses values.
3. **Client resolves document ids first.** Rejected: this is the 65,536 terms limit the issue exists to avoid.

## Design

- **Mapping** (`datashare_entities_index_mappings.json`): a `sourceDocuments` object holding
  - `path`: `keyword`
  - `dirname`: `keyword` with the `tree` subfield (`text`, `path_analyzer`, `fielddata: true`), as in `datashare_index_mappings.json:69`
  - `contentType`, `language`: `keyword`
  - `extractionLevel`: `integer`
  - `extractionDate`: `date`, format `date_time`, as in `datashare_index_mappings.json:47`
  - `metadata.tika_metadata_dcterms_created`: explicit `date`, since the entities mapping is not dynamic
- **Settings**: the entities index gains `path_analyzer` and `path_tokenizer`. The documents index keeps a Windows variant with `\` as delimiter (`ElasticsearchConfiguration.java:142`), so the entities settings get the same Linux and Windows pair, picked the same way.
- **Rebuild**: for each chunk of entities in `EntitiesIndexRebuilder.index`, collect the distinct document ids, fetch those documents from the project's documents index with only the listed fields, and fold them into each entity's `sourceDocuments`. Document ids are fetched in batches that stay under the terms limit, since a chunk of 1,000 entities can point at more documents than that.
- **Values**: each field holds the distinct values across the entity's source documents. A document id missing from the documents index contributes nothing and does not fail the rebuild.

## Builder's calls (mine, open to correction)

- How the fields reach the bulk write (a new `StructuredEntity` component or a wrapper) is left to the plan, as long as the indexed JSON matches the mapping.
- `metadata.tika_metadata_dcterms_created` uses `ignore_malformed: true`: Tika dates come from file metadata, and one malformed value must not reject a whole bulk chunk.
- The fetch uses the existing searcher (`ids` query plus `withSource(...)`) rather than adding a multi-get to `Indexer`.

## Base

Stacked on PR #2633 (`feat/issues-2620-2512`), which edits the same `StructuredEntity` record, mapping and rebuilder test.
