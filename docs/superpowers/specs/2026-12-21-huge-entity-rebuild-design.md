# Keep a huge entity from failing the entities rebuild (#2637)

## Intent

An entity found in a very large number of documents (around 300k) can exceed Elasticsearch's 100 MB request limit on its own, because its `documentIds`, `sourceDocuments.path` and `sourceDocuments.dirname` all grow with it. Its bulk is rejected (`EntitiesIndexRebuilder.java:112`) and the rebuild leaves the index half filled. The rebuild must finish instead.

## Goals

- The rebuild never fails because of one entity's source documents.
- Every entity smaller than the budget keeps exactly what it has today, minus `path`.

## Non-goals

- An entity whose `documentIds` alone exceed the 50 MB budget. It still fails the rebuild with `BulkAddRejected`, as today. Follow-up.
- Partial source documents (a cap on each set).

## Anti-goals

- A filter that silently returns a wrong answer. An entity is either fully described or not described at all.

## Approaches

1. **Skip by measured size (picked).** `bulkAddUnderBudget` already measures each entity's JSON. An entity whose JSON alone exceeds the budget is rebuilt without source documents. Exact, one place.
2. **Skip by document count.** Skip the fetch for an entity with more than N `documentIds`. Rejected: N is a guess at bytes, and an entity with long dirnames can still exceed the budget below N.
3. **Cap each set at N values.** Rejected: a filter on a value past the cap misses the entity without anyone knowing.

## Design

- **Drop `sourceDocuments.path`.** The client's path filter queries `dirname.tree` and never `path` (`datashare-client/src/store/filters/documents/DocumentFilterPath.js:35`), and `path` is the field that grows fastest (one value per document). Remove it from `SourceDocuments` and from `datashare_entities_index_mappings.json`. `SourceDocumentsFetcher` keeps fetching `path`, because `Document.getDirname` is computed from it. Every rebuild drops and re-creates the entities index, so this needs no migration.
- **Skip an oversized entity's source documents.** In `EntitiesIndexRebuilder.bulkAddUnderBudget`, when one entity's size is over `bulkBytes`, replace it with the same entity without source documents, log a warning that names the entity id and its document count, and use the new size. This entity is still listed when no filter is set, and no source-document filter matches it.

## Left to the builder

- Whether "without source documents" means a `null` `sourceDocuments` or empty sets. Both leave every source-document filter unmatched.
- The test: an entity over a small `bulkBytes` (through the package-private constructor) gets indexed without source documents, and its neighbours keep theirs.
