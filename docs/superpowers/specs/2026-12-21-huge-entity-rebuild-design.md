# Keep a huge entity from failing the entities rebuild (#2637)

## Intent

An entity found in a very large number of documents (around 300k) can exceed Elasticsearch's 100 MB request limit on its own, because its `documentIds`, `sourceDocuments.path` and `sourceDocuments.dirname` all grow with it. Its bulk is rejected (`EntitiesIndexRebuilder.java:112`) and the rebuild leaves the index half filled. The rebuild must finish instead.

## Goals

- The rebuild never fails because of one entity's source documents.
- Every entity smaller than the budget and found in at most 100,000 documents keeps exactly what it has today, minus `path`.

## Non-goals

- Indexing an entity whose JSON is still over the 50 MB budget without its source documents (its `documentIds` alone are too big). It is left out of the index with an error log naming it, so the rebuild still finishes.
- Partial source documents (a cap on each set).

## Anti-goals

- A filter that silently returns a wrong answer. An entity is either fully described or not described at all.

## Approaches

1. **Skip by measured size (picked).** `bulkAddUnderBudget` already measures each entity's JSON. An entity whose JSON alone exceeds the budget is rebuilt without source documents. Exact, one place.
2. **Skip by document count (picked, on top of 1).** Skip the fetch for an entity with more than N `documentIds`. Not enough alone, since N is a guess at bytes and an entity with long dirnames can still exceed the budget below N. Kept as a heap bound: without it, the rebuild holds every fetched document of a 300k-document entity in memory before measuring it. The same cap closes a chunk once its entities reach N documents, since one fetch holds the documents of the whole chunk.
3. **Cap each set at N values.** Rejected: a filter on a value past the cap misses the entity without anyone knowing.

## Design

- **Drop `sourceDocuments.path`.** The client's path filter queries `dirname.tree` and never `path` (`datashare-client/src/store/filters/documents/DocumentFilterPath.js:35`), and `path` is the field that grows fastest (one value per document). Remove it from `SourceDocuments` and from `datashare_entities_index_mappings.json`. `SourceDocumentsFetcher` keeps fetching `path`, because `Document.getDirname` is computed from it. Every rebuild drops and re-creates the entities index, so this needs no migration.
- **Skip an oversized entity's source documents.** In `EntitiesIndexRebuilder.bulkAddUnderBudget`, when one entity's size is over `bulkBytes`, replace it with the same entity without source documents, log a warning that names the entity id and its document count, and use the new size. This entity is still listed when no filter is set, and no source-document filter matches it.
- **Skip the fetch past 100,000 documents.** `EntitiesIndexRebuilder.MAX_SOURCE_DOCUMENTS = 100_000` (ten fetch batches). An entity found in more documents is not fetched at all and is indexed without source documents, with a warning that names it, its document count and the cap.
- **Leave out an entity still over the budget.** When an entity is still over `bulkBytes` once its source documents are gone, it is skipped with an error log that names it. A chunk made only of skipped entities sends no bulk.

## Left to the builder

- Whether "without source documents" means a `null` `sourceDocuments` or empty sets. Both leave every source-document filter unmatched.
- The test: an entity over a small `bulkBytes` (through the package-private constructor) gets indexed without source documents, and its neighbours keep theirs.
