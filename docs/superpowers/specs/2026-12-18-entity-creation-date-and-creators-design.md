# Entity creation date and creators

Issues: #2512 (creation date), #2620 (creator). Part of #2495.

## Intent

The entities list needs a "date of creation" sort (#2508) and a "Creator" filter. Both come from the statement row, so each indexed entity carries:

- `createdAt` (`date`): the earliest `written_at` of its current statements
- `creators` (`keyword`): the distinct ids of the users who wrote its current statements

## Goals

- Record the run's user on every statement row.
- Fold `written_at` and the user into `ModelEntity` and `StructuredEntity`.
- Map both fields in the entities index.

## Non-goals

- Keeping the first date or first user across a re-run (see Approaches).
- User display names: the index holds user ids.
- The client filter and sort UI.
- The FtM entity export.

## Constraints

- `replace()` is the only write path. It deletes a sheet's rows and re-inserts them in one transaction (`JooqStatementRepository.java:78`, `:107`), so every re-run stamps a fresh `written_at` and its own user.
- `EntitiesIndexRebuilder` drops and recreates the index, so a mapping change applies on the next rebuild.
- A CLI run carries `nullUser()` (`StructuredEntityExtractionTask.java:85`).

## Approaches

1. **Last run wins (picked).** Date and creators come from the rows as the latest run of each sheet wrote them. Smallest change, no change to retraction. A re-run resets the date and replaces the creators of that sheet.
2. First write sticks. Keep the date and user of a statement a re-run writes again. The write path would stop deleting rows it re-writes, which reopens the retraction design from #2204.
3. Separate origin table. Insert-if-absent per entity. Survives re-runs without touching retraction, but keeps stale history once an entity is removed.

Pierre picked 1: the sort and the filter are useful with "last extracted" semantics, and the other two cost 2 to 3 times more.

## Design

1. **Store the user.** Changelog `056`: nullable `user_id varchar(96)` on `statement`, the same type as `extraction_mapping.user_id`. `replace()` takes the run's user id and writes it on every row next to `written_at`. A CLI run (`nullUser()`) and every existing row store `null`, which means no creator.
2. **Fold.** `JooqStatementRepository.Row` reads `written_at` and `user_id`, like `model_version`. `Groups` collects them while folding, like `modelVersions`, and so does `entity()`. `ModelEntity` gains `createdAt` (earliest `written_at`) and `creators` (distinct non-null user ids, sorted).
3. **Index.** `StructuredEntity` carries both fields. `datashare_entities_index_mappings.json` adds `"createdAt": {"type": "date"}` and `"creators": {"type": "keyword"}`.
4. **Other `ModelEntity` sources.** The FtM import (`FtmTargetModel.java:126`) passes `null` and an empty set.

## Left to the builder

- The Java type of `createdAt` and how it serializes to an ES `date`.
- How `ModelEntity.from` receives the folded date and users (parameters, or a small accumulator next to `modelVersions`).
