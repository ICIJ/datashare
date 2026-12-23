# Async search duration metrics

Issue: https://github.com/ICIJ/datashare/issues/2545 (search part only)
Status: implemented

## Intent

Know how long document searches take, as one duration per search however many
polls it needed, aggregated across searches in Prometheus. Elasticsearch's own
time comes first, then the time the user waited, including those who gave up.

## Goals

- Step 1: Elasticsearch's time for each finished async search.
- Step 2: the user's wait, for finished and for cancelled searches.
- Correct totals when several Datashare instances are scraped.

## Non-goals

- The generic response time of every HTTP endpoint (rest of #2545, separate PR).
- Plain `_search` requests, so OpenSearch deployments get no search metric yet.
- Browser-side timing, dashboards and alerts.

## Anti-goals

- No user or query text in labels: they leak private data and multiply series.
- A metrics problem must never fail or change a search response.

## How it works today

The client submits to `<indices>/_async_search`, then polls `_async_search/<id>`
until `is_running` is false. It sends a DELETE to clean up a finished search and
also to cancel a running one. Every call goes through `IndexResource`: `esPost`
for the submit, `asyncSearchStatus` for polls and deletes. The finished response
holds `start_time_in_millis` and `completion_time_in_millis`.

## Approaches

- A. In the backend, from the timestamps in the response. One repo, no new
  endpoint. Misses network time, rendering and closed tabs. **Picked.**
- B. In the browser, sent to a new endpoint. Closest to what the user feels, but
  changes two repos, needs an endpoint taking untrusted numbers, and misses API users.
- Timing HTTP requests in a filter: rejected, each poll lasts about 1s, so a 40s
  search would look like many fast requests.

For A, the code first lived in `IndexResource` and `AsyncSearchStore`. It was moved to a
filter on 2026-12-23, as measuring was mixed with the access checks. The filter reads the
timestamps in the responses. It does not time the HTTP requests.

## Where the code lives

- `SearchMetricsFilter` watches the submits, polls and DELETEs, and never changes a response.
  `CommonMode.createWebConfiguration` installs it once, only when `metricsPort` is set.
- `RunningSearches` remembers the projects and start time of the searches whose outcome is
  not known yet, for 10 minutes: in memory, or in Redis when the queues are not in memory.
- `SearchMetrics` holds the meters and writes the log line.
- `AsyncSearchState` reads the few response fields needed.
- `IndexResource` and `AsyncSearchStore` know nothing about metrics.

## Step 1: Elasticsearch's time

| Metric | Type | Recorded when |
|---|---|---|
| `datashare_search_submitted_total` | counter | a submit is accepted by Elasticsearch |
| `datashare_search_duration_seconds` | histogram | a submit or poll response has `is_running: false` |

- Value: `completion_time_in_millis - start_time_in_millis`. Both come from
  Elasticsearch, so clock differences do not matter.
- Buckets: 100ms, 250ms, 500ms, 1s, 2.5s, 5s, 10s, 30s, 60s, 120s, 300s
  (300s is the client's maximum wait).
- Missing or unreadable timing fields: log at debug, record nothing.

Submitted minus finished approximates the searches cancelled, failed or expired.

## Project label

All three metrics carry `project`, decided on 2026-12-23 (it reverses an earlier rule).

- One project searched: its name. An entities index counts as its base project.
- Several projects searched: their distinct names, sorted and joined with a comma, as in
  `A,B`. The search counts once, under that combination.
- Each value in use costs about 46 series. Under 100 projects exist today, but they allow
  thousands of combinations. Their number is not limited for now, as few are expected in
  practice. Each instance keeps those used since it started.
- Only projects granted to the user reach Elasticsearch, so no other name can appear.
- Project names become readable by anyone who can reach the metrics port, which has no
  login. That port must only be reachable by Prometheus.
- A project's series appear with its first search after a restart, all of them at once.

## Step 2: the user's wait

`datashare_search_wait_seconds{project, outcome="finished"|"cancelled"}`, same buckets.

- Finished: now minus `start_time_in_millis`, when the finished response is returned.
- Cancelled: now minus the start time, on a DELETE of a search not seen finished.
- Each search gets one outcome. `RunningSearches.remove` is atomic, and only the caller
  that gets the search records its outcome. A cleanup DELETE finds nothing to remove.
- A DELETE removes the search before it reaches Elasticsearch: cancelling makes a pending
  poll return a truncated result marked as finished, which must not be recorded. If the
  DELETE is refused or fails, the search is put back.
- If `RunningSearches` fails, nothing is recorded and the response is unchanged.
- The Datashare and Elasticsearch clocks must agree. Negative values are recorded as 0.

## One log line per search

Metrics only give totals per project. To find which search was slow, `SearchMetrics`
also logs one INFO line when it records an outcome, so only with `metricsPort`:

    search finished project=A,B duration=913ms wait=916ms
    search cancelled project=A wait=3090ms

It holds project names, but no user or query text.

## Known limits

- `increase()` can miss a project's first search after a restart, as its series start then.
- Many different combinations would mean many series. If that happens, cap them.
- `increase()` can also miss a search submitted on one instance and finished on another
  that had not seen the project yet.
- A search that fails in Elasticsearch counts as submitted, but has no duration and no wait.
- A response nested more than 20 levels deep cannot be read by our JSON mapper: that search is not timed.
- A search lasting more than 10 minutes is not timed. The client stops waiting after 5.
- If a DELETE fails while a poll is answered, that search may be missed, or measured with a
  truncated result when Elasticsearch had cancelled it anyway.
- Searches already running when the first instance with this version starts are not timed.
- Closing the tab, or cancelling during the first second, sends no DELETE: such a
  search is counted as submitted but its wait is not timed.

## Tests

- Finished on submit, finished on a later poll, still running, missing fields.
- Cancel versus cleanup DELETE, and a DELETE that is refused or fails.
- The search response is unchanged when recording fails, and there is no filter when metrics are off.
- End to end: run a search and read the metrics from `/metrics`.

## Left to the builder

Nothing: see "Where the code lives".
