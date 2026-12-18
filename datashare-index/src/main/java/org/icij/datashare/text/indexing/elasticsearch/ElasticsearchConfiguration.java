package org.icij.datashare.text.indexing.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.indices.ExistsRequest;
import co.elastic.clients.elasticsearch.indices.GetFieldMappingResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.http.Header;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpRequestInterceptor;
import org.apache.http.HttpResponseInterceptor;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.json.JsonObjectMapper;
import org.icij.extract.parser.QRCodeParserDecorator;
import org.icij.spewer.FieldNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import static com.google.common.io.ByteStreams.toByteArray;
import static java.lang.String.format;
import static org.apache.commons.lang3.SystemUtils.IS_OS_WINDOWS;
import static org.apache.http.HttpHost.create;

public class ElasticsearchConfiguration {
    // index.max_result_window: the Elasticsearch default, which the index settings do not override. A search cannot
    // answer for a hit beyond it, so neither a page nor a batch can reach past it.
    public static final int INDEX_MAX_RESULT_WINDOW = 10_000;
    static final String MAPPING_RESOURCE_NAME = "datashare_index_mappings.json";
    public static final String QR_CODES_FIELD = new FieldNames().forMetadata(QRCodeParserDecorator.QR_CODES.getName());
    static final String SETTINGS_RESOURCE_NAME = "datashare_index_settings.json";
    static final String SETTINGS_RESOURCE_NAME_WINDOWS = "datashare_index_settings_windows.json";
    static final String ENTITIES_MAPPING_RESOURCE_NAME = "datashare_entities_index_mappings.json";
    static final String ENTITIES_SETTINGS_RESOURCE_NAME = "datashare_entities_index_settings.json";
    static final String ENTITIES_SETTINGS_RESOURCE_NAME_WINDOWS = "datashare_entities_index_settings_windows.json";
    static Logger LOGGER = LoggerFactory.getLogger(ElasticsearchConfiguration.class);
    static protected final int DEFAULT_SEARCH_FROM = 0;
    static protected final int DEFAULT_SEARCH_SIZE = 10000;
    static protected final int DEFAULT_TIMEOUT_INSEC = 10;
    public static final String INDEX_ADDRESS_PROP = "elasticsearchAddress";
    public static final String INDEX_NAME_PROP = "indexName";
    public static final String INDEX_JOIN_FIELD_NAME_PROP = "indexJoinFieldName";
    public static final String INDEX_TYPE_FIELD_NAME_PROP = "indexTypeFieldName";
    public static final String ELASTICSEARCH_MAX_IDLE_CONNECTION_TIME_OPT = "elasticsearchMaxIdleConnectionTime";
    public static final String DEFAULT_ADDRESS = "http://localhost:9200";
    public static final String ES_CLUSTER_NAME = "datashare";
    private static final String ES_COMPATIBLE_JSON_PREFIX = "application/vnd.elasticsearch+json";
    static final String ES_DOCUMENT_TYPE = "Document";
    static final String ES_DUPLICATE_TYPE = "Duplicate";
    static final String ES_CONTENT_FIELD = "content";
    private static final String DEFAULT_INDEX_JOIN_FIELD = "join";
    static final String DEFAULT_PARENT_DOC_FIELD = "parentDocument";
    private static final String DEFAULT_DOC_TYPE_FIELD = "type";
    final String indexJoinField;
    final String docTypeField;
    Refresh refreshPolicy = Refresh.False;
    final int shards = 1;
    final int replicas = 1;

    ElasticsearchConfiguration(PropertiesProvider propertiesProvider) {
        indexJoinField = propertiesProvider.get(INDEX_JOIN_FIELD_NAME_PROP).orElse(DEFAULT_INDEX_JOIN_FIELD);
        docTypeField = propertiesProvider.get(INDEX_TYPE_FIELD_NAME_PROP).orElse(DEFAULT_DOC_TYPE_FIELD);
    }

    public static ElasticsearchClient createESClient(final PropertiesProvider propertiesProvider) {
        System.setProperty("es.set.netty.runtime.available.processors", "false");
        try {
            URL indexUrl = new URL(propertiesProvider.get(INDEX_ADDRESS_PROP).orElse(DEFAULT_ADDRESS));
            HttpHost httpHost =
                    create(format("%s://%s:%d", indexUrl.getProtocol(), indexUrl.getHost(), indexUrl.getPort()));

            RestClientBuilder.HttpClientConfigCallback clientConfigCallback = httpAsyncClientBuilder -> {
                httpAsyncClientBuilder.disableAuthCaching();
                httpAsyncClientBuilder.setConnectionReuseStrategy((response, context) -> true);
                httpAsyncClientBuilder.setKeepAliveStrategy((response, context) -> {
                    // Load Balancer in production and staging closes TCP connections after 350s, so avoid keeping them
                    // idling for longer.
                    // Else ElasticSearchClient throws an IOException : Connection reset when trying to reuse the
                    // connection after the LB closed it
                    return propertiesProvider.get(ELASTICSEARCH_MAX_IDLE_CONNECTION_TIME_OPT).map(Long::valueOf)
                                             .orElse(349000L);
                });
                httpAsyncClientBuilder.addInterceptorLast((HttpResponseInterceptor) (response, context) ->
                        // This header is expected from the client, versions of ES server below 7.14 don't provide it
                        // i.e : https://www.elastic.co/guide/en/elasticsearch/reference/7.17/release-notes-7.14.0.html
                        response.addHeader("X-Elastic-Product", "Elasticsearch"));
                // OpenSearch rejects the Elasticsearch compatibility media type with a 406
                httpAsyncClientBuilder.addInterceptorLast((HttpRequestInterceptor) (request, context) -> {
                    usePlainJson(request, "Content-Type");
                    usePlainJson(request, "Accept");
                });
                if (indexUrl.getUserInfo() != null) {
                    String[] userInfo = indexUrl.getUserInfo().split(":");
                    LOGGER.info("using credentials from url (user={})", userInfo[0]);
                    final CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
                    credentialsProvider.setCredentials(AuthScope.ANY,
                                                       new UsernamePasswordCredentials(userInfo[0], userInfo[1]));

                    httpAsyncClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
                }
                return httpAsyncClientBuilder;
            };

            RestClientTransport transport = new RestClientTransport(RestClient.builder(httpHost)
                                                                              .setRequestConfigCallback(
                                                                                      requestConfigBuilder -> requestConfigBuilder.setConnectTimeout(
                                                                                              5000).setSocketTimeout(
                                                                                              60000))
                                                                              .setHttpClientConfigCallback(
                                                                                      clientConfigCallback).build(),
                                                                    new JacksonJsonpMapper(
                                                                            JsonObjectMapper.getMapper()));
            return new ElasticsearchClient(transport);
        } catch (MalformedURLException e) {
            throw new RuntimeException(e);
        }
    }

    private static void usePlainJson(HttpRequest request, String headerName) {
        Header header = request.getFirstHeader(headerName);
        if (header != null && header.getValue().startsWith(ES_COMPATIBLE_JSON_PREFIX)) {
            request.setHeader(headerName, "application/json");
        }
    }

    public static boolean createIndex(ElasticsearchClient client, String indexName) {
        String settingsResource = IS_OS_WINDOWS ? SETTINGS_RESOURCE_NAME_WINDOWS : SETTINGS_RESOURCE_NAME;
        return createIndex(client, indexName, MAPPING_RESOURCE_NAME, settingsResource);
    }

    public static boolean createEntitiesIndex(ElasticsearchClient client, String indexName) {
        String settingsResource =
                IS_OS_WINDOWS ? ENTITIES_SETTINGS_RESOURCE_NAME_WINDOWS : ENTITIES_SETTINGS_RESOURCE_NAME;
        return createIndex(client, indexName, ENTITIES_MAPPING_RESOURCE_NAME, settingsResource);
    }

    public static boolean createIndex(ElasticsearchClient client, String indexName, String mappingsResource,
                                      String settingsResource) {
        ExistsRequest existsRequest = ExistsRequest.of(er -> er.index(indexName));
        try {
            if (!client.indices().exists(existsRequest).value()) {
                LOGGER.info("index {} does not exist, creating one", indexName);
                RestClient restClient = ((RestClientTransport) client._transport()).restClient();
                Request request = new Request("PUT", "/" + indexName);
                request.setJsonEntity(createIndexBody(mappingsResource, settingsResource));
                restClient.performRequest(request);
                return true;
            }
        } catch (IOException e) {
            throw new ConfigurationException(e);
        }
        return false;
    }

    /**
     * Adds the qr codes field to an index created before it was mapped, and does nothing when the field is already
     * mapped. Any failure, such as a field that dynamic mapping already typed or a read-only index, only logs a
     * warning: the index keeps its mapping.
     */
    public static void addQrCodesMapping(ElasticsearchClient client, String indexName) {
        RestClient restClient = ((RestClientTransport) client._transport()).restClient();
        Request request = new Request("PUT", "/" + indexName + "/_mapping");
        try {
            if (hasQrCodesMapping(client, indexName)) {
                return;
            }
            request.setJsonEntity(qrCodesMappingBody());
            restClient.performRequest(request);
        } catch (IOException | ElasticsearchException e) {
            LOGGER.warn("index {} keeps its existing {} mapping", indexName, QR_CODES_FIELD, e);
        }
    }

    private static boolean hasQrCodesMapping(ElasticsearchClient client, String indexName) throws IOException {
        String field = "metadata." + QR_CODES_FIELD;
        GetFieldMappingResponse response =
                client.indices().getFieldMapping(request -> request.index(indexName).fields(field));
        return response.result().values().stream().anyMatch(index -> index.mappings().containsKey(field));
    }

    private static String qrCodesMappingBody() throws IOException {
        ObjectMapper mapper = JsonObjectMapper.getMapper();
        String mappingsResource = getResourceContent(MAPPING_RESOURCE_NAME);
        JsonNode mappings = mapper.readTree(mappingsResource);
        JsonNode field = mappings.at("/properties/metadata/properties/" + QR_CODES_FIELD);
        ObjectNode body = mapper.createObjectNode();
        ObjectNode properties = body.putObject("properties");
        ObjectNode metadata = properties.putObject("metadata");
        ObjectNode metadataProperties = metadata.putObject("properties");
        metadataProperties.set(QR_CODES_FIELD, field);
        return mapper.writeValueAsString(body);
    }

    static String createIndexBody(String mappingsResource, String settingsResource) throws JsonProcessingException {
        ObjectMapper mapper = JsonObjectMapper.getMapper();
        ObjectNode body = mapper.createObjectNode();
        body.set("settings", mapper.readTree(getResourceContent(settingsResource)));
        body.set("mappings", mapper.readTree(getResourceContent(mappingsResource)));
        return mapper.writeValueAsString(body);
    }

    ElasticsearchConfiguration withRefresh(Refresh refreshPolicy) {
        this.refreshPolicy = refreshPolicy;
        return this;
    }

    @Override
    public String toString() {
        return "cfg{" + "indexJoinField='" + indexJoinField + '\'' + ", docTypeField='" + docTypeField + '\'' +
               ", shards=" + shards + ", replicas=" + replicas + '}';
    }

    private static String getResourceContent(String resourceName) {
        byte[] resourceBytes;
        try {
            resourceBytes =
                    toByteArray(ElasticsearchConfiguration.class.getClassLoader().getResourceAsStream(resourceName));
        } catch (IOException e) {
            throw new ConfigurationException(e);
        }
        return new String(resourceBytes, StandardCharsets.UTF_8);
    }

    static class ConfigurationException extends RuntimeException {
        ConfigurationException(Exception source) {
            super(source);
        }
    }
}
