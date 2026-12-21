package org.icij.datashare.text.indexing.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.query_dsl.FieldAndFormat;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch.core.ClearScrollRequest;
import co.elastic.clients.elasticsearch.core.ScrollRequest;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.ResponseBody;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.json.JsonException;
import java.util.Objects;
import org.apache.commons.io.function.IOSupplier;
import org.elasticsearch.client.ResponseException;
import org.icij.datashare.Entity;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.time.DatashareTime;
import org.icij.datashare.utils.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.StringReader;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import static co.elastic.clients.elasticsearch.core.SearchRequest.Builder;
import static java.util.Arrays.stream;
import static java.util.Optional.ofNullable;
import static org.icij.datashare.text.indexing.Indexer.*;
import static org.icij.datashare.text.indexing.ScrollQueryBuilder.createScrollQuery;
import static org.icij.datashare.text.indexing.elasticsearch.ElasticsearchConfiguration.DEFAULT_SEARCH_SIZE;

class ElasticsearchSearcher implements Indexer.Searcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(ElasticsearchSearcher.class);
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int MAX_ATTEMPTS = 5;
    private static final int FIRST_RETRY_DELAY_MILLIS = 1000;
    protected final List<String> indexesNames;
    protected final ElasticsearchClient client;
    protected final Class<? extends Entity> cls;
    final Builder sourceBuilder;
    private String scrollId;
    private SearchRequest scrollSearchRequest;
    private long totalHits;
    private final JsonNode jsonBoolQuery;
    private static final String TEMPLATE_QUERY = "<query>";
    protected int fuzziness = 0;
    protected boolean phraseMatches = false;

    ElasticsearchSearcher(ElasticsearchClient client, final List<String> indexesNames,
                          final Class<? extends Entity> cls, JsonNode boolQuery) {
        this.client = client;
        this.indexesNames = indexesNames;
        this.cls = cls;
        sourceBuilder = new Builder().size(DEFAULT_SEARCH_SIZE).timeout("30m");
        this.jsonBoolQuery = boolQuery;
    }

    static Stream<Hit<ObjectNode>> searchHitStream(Iterable<Hit<ObjectNode>> searchHitIterable) {
        return StreamSupport.stream(searchHitIterable.spliterator(), false);
    }

    static <T extends Entity> Stream<T> resultStream(Class<T> cls, Iterable<Hit<ObjectNode>> iterable) {
        return searchHitStream(iterable).map(hit -> hitToObject(hit, cls));
    }

    static <T extends Entity> T hitToObject(Hit<ObjectNode> searchHit, Class<T> cls) {
        Map<String, Object> source =
                searchHit.source() == null ? new HashMap<>() : JsonUtils.nodeToMap(searchHit.source());
        searchHit.fields().forEach((field, values) -> source.put(field, values.to(List.class).get(0)));
        return JsonObjectMapper.getObject(searchHit.id(), searchHit.index(), source, cls);
    }

    @Override
    public Stream<? extends Entity> execute() throws IOException {
        return getStream(this.jsonBoolQuery.toString());
    }

    @Override
    public Stream<? extends Entity> execute(String stringQuery) throws IOException {
        return getStream(substituteQuery(stringQuery));
    }

    protected Stream<? extends Entity> getStream(String queryBody) throws IOException {
        BoolQuery.Builder boolQueryBuilder = new BoolQuery.Builder().must(m -> m.withJson(new StringReader(queryBody)));
        sourceBuilder.index(indexesNames).query(q -> q.bool(boolQueryBuilder.build()));
        SearchRequest searchRequest = sourceBuilder.build();
        SearchResponse<ObjectNode> search =
                retryingTooManyRequests(() -> client.search(searchRequest, ObjectNode.class));
        return resultStream(this.cls, () -> search.hits().hits().iterator());
    }

    @Override
    public Stream<? extends Entity> scroll(String duration) throws IOException {
        return scroll(createScrollQuery().withDuration(duration).withSlices(0, 0).build());
    }

    @Override
    public Stream<? extends Entity> scroll(String duration, String stringQuery) throws IOException {
        return scroll(createScrollQuery().withDuration(duration).withStringQuery(stringQuery).withSlices(0, 0).build());
    }

    protected BoolQuery.Builder getBoolQueryBuilder(String query) throws JsonException {
        return new BoolQuery.Builder().must(m -> m.withJson(new StringReader(query)));
    }

    protected String queryAsString(String queryString) {
        if (isTemplate() && queryString != null) {
            return substituteQuery(queryString);
        } else {
            return jsonBoolQuery.toString();
        }
    }

    // Substitutes the user query into the JSON template. The <query> placeholder sits inside a JSON
    // string literal ("query":"<query>"), so the query must be JSON-escaped or any double quote it
    // contains (e.g. title:"source.zip") would break the surrounding JSON. Uses literal replace()
    // rather than replaceAll() so backslashes and $ in the query aren't treated as regex replacements.
    private String substituteQuery(String queryString) {
        String replacement = buildQueryString(queryString, fuzziness, phraseMatches);
        String jsonEscaped = new String(JsonStringEncoder.getInstance().quoteAsString(replacement));
        return jsonBoolQuery.toString().replace(TEMPLATE_QUERY, jsonEscaped);
    }

    private boolean isTemplate() {
        return jsonBoolQuery.toString().contains(TEMPLATE_QUERY);
    }

    @Override
    public Stream<? extends Entity> scroll(ScrollQuery scrollQuery) throws IOException {
        ResponseBody<ObjectNode> response;
        if (scrollSearchRequest == null) {
            BoolQuery.Builder boolQueryBuilder = getBoolQueryBuilder(queryAsString(scrollQuery.getStringQuery()));
            sourceBuilder.index(indexesNames).query(q -> q.bool(boolQueryBuilder.build()));
            if (scrollQuery.getNbSlices() > 1) {
                sourceBuilder.slice(
                        s -> s.id(String.valueOf(scrollQuery.getNumSlice())).max(scrollQuery.getNbSlices()));
            }
            scrollSearchRequest = sourceBuilder.scroll(Time.of(t -> t.time(scrollQuery.getDuration()))).build();
            response = retryingTooManyRequests(() -> client.search(scrollSearchRequest, ObjectNode.class));
            totalHits = Objects.requireNonNull(response.hits().total()).value();
        } else if (scrollQuery.getStringQuery() == null) {
            ScrollRequest scrollRequest = ScrollRequest.of(
                    s -> s.scroll(Time.of(t -> t.time(scrollQuery.getDuration()))).scrollId(
                            ofNullable(scrollId).orElseThrow(
                                    () -> new IllegalStateException("ScrollId must have been cleared"))));
            response = retryingTooManyRequests(() -> client.scroll(scrollRequest, ObjectNode.class));
        } else {
            throw new IllegalStateException("cannot change query when scroll is pending");
        }
        scrollId = response.scrollId();
        return resultStream(this.cls, () -> response.hits().hits().iterator());
    }

    // A circuit breaker 429 rejects the request before it runs, so the scroll cursor has not moved and the
    // same request can be sent again once the heap pressure drops. A 429 from a full search queue is raised
    // on the shard, which frees the scroll: its retry fails with a missing search context instead.
    // A plain search keeps no state on the server, so resending it is always safe.
    private static <T> T retryingTooManyRequests(IOSupplier<T> call) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                return call.get();
            } catch (ResponseException e) {
                if (!isTooManyRequests(e) || attempt == MAX_ATTEMPTS) {
                    throw e;
                }
                waitBeforeRetry(attempt, e);
            }
        }
    }

    private static boolean isTooManyRequests(ResponseException e) {
        return e.getResponse().getStatusLine().getStatusCode() == TOO_MANY_REQUESTS;
    }

    private static void waitBeforeRetry(int attempt, ResponseException e) {
        int delayMillis = FIRST_RETRY_DELAY_MILLIS << (attempt - 1);
        LOGGER.warn("elasticsearch rejected attempt {}/{} with too many requests, retrying in {}ms: {}", attempt,
                    MAX_ATTEMPTS, delayMillis, e.getMessage());
        try {
            DatashareTime.getInstance().sleep(delayMillis);
        } catch (InterruptedException interrupted) {
            throw interruptedWhileWaiting(interrupted, e);
        }
    }

    // Same shape as the rest client's own interrupt, a RuntimeException wrapping the InterruptedException,
    // so the task loop records a cancelled scroll as a terminal error and causedByInterrupt recognizes it.
    private static RuntimeException interruptedWhileWaiting(InterruptedException interrupted, ResponseException e) {
        Thread.currentThread().interrupt();
        RuntimeException interruptedWhileWaiting =
                new RuntimeException("interrupted while waiting to retry the request", interrupted);
        interruptedWhileWaiting.addSuppressed(e);
        return interruptedWhileWaiting;
    }

    @Override
    public Indexer.Searcher withSource(String... fields) {
        sourceBuilder.source(s -> s.filter(f -> f.includes(stream(fields).collect(Collectors.toList()))));
        return this;
    }

    @Override
    public Indexer.Searcher withDocValues(String... fields) {
        List<FieldAndFormat> docValueFields =
                stream(fields).map(field -> FieldAndFormat.of(f -> f.field(field))).toList();
        sourceBuilder.source(s -> s.fetch(false)).docvalueFields(docValueFields);
        return this;
    }

    @Override
    public Indexer.Searcher with(int fuzziness, boolean phraseMatches) {
        this.fuzziness = fuzziness;
        this.phraseMatches = phraseMatches;
        return this;
    }

    public Indexer.Searcher withoutSource(String... fields) {
        this.sourceBuilder.source(s -> s.filter(f -> f.excludes(stream(fields).collect(Collectors.toList()))));
        return this;
    }

    @Override
    public Indexer.Searcher withSource(boolean source) {
        sourceBuilder.source(s -> s.fetch(source));
        return this;
    }

    protected static String buildQueryString(String query, int fuzziness, boolean phraseMatches) {
        String queryString;
        if (phraseMatches) {
            queryString = "\"" + query + "\"" + (fuzziness == 0 ? "" : "~" + fuzziness);
        } else if (fuzziness > 0) {
            queryString = Stream.of(query.split(" ")).map(s -> s + "~" + fuzziness).collect(Collectors.joining(" "));
        } else {
            queryString = query;
        }
        return queryString;
    }

    @Override
    public Indexer.Searcher limit(int maxCount) {
        sourceBuilder.size(maxCount);
        return this;
    }

    @Override
    public Searcher sort(String field, SortOrder order) {
        sourceBuilder.sort(
                builder -> builder.field(fieldBuilder -> fieldBuilder.field(field).order(esSortOrder(order))));
        return this;
    }

    @Override
    public void clearScroll() throws IOException {
        if (scrollId == null) {
            return;
        }
        ClearScrollRequest clearScrollRequest = ClearScrollRequest.of(csr -> csr.scrollId(scrollId));
        retryingTooManyRequests(() -> client.clearScroll(clearScrollRequest));
        scrollId = null;
        totalHits = 0;
    }

    @Override
    public long totalHits() {
        return totalHits;
    }

    @Override
    public String toString() {
        return "query : " + jsonBoolQuery;
    }

    private co.elastic.clients.elasticsearch._types.SortOrder esSortOrder(SortOrder sortOrder) {
        return switch (sortOrder) {
            case ASC -> co.elastic.clients.elasticsearch._types.SortOrder.Asc;
            case DESC -> co.elastic.clients.elasticsearch._types.SortOrder.Desc;
        };
    }
}