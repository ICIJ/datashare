package org.icij.datashare;

import java.lang.reflect.RecordComponent;
import org.icij.datashare.json.JsonObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import static java.lang.Character.toUpperCase;
import static java.lang.Integer.parseInt;
import static java.lang.System.getenv;
import static java.util.Arrays.stream;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toMap;

public class PropertiesProvider {
    private static final String DEFAULT_DATASHARE_PROPERTIES_FILE_NAME = "datashare.properties";
    private static final String PREFIX = "DS_DOCKER_";
    public static final String ALLOW_INSECURE_ADDON_URL_INSTALL_OPT = "allowInsecureAddonUrlInstall";
    public static final String EXPERIMENTAL_OPT = "experimental";
    /** Options set at launch only (command line or DS_DOCKER_* env var): never read from nor saved to the settings file. */
    public static final Set<String> LAUNCH_ONLY_OPTS = Set.of(ALLOW_INSECURE_ADDON_URL_INSTALL_OPT);
    public static final String SET_NAME_OPTION = "filterSet";
    public static final String SYNC_MODELS_OPTION = "syncModels";
    public static final String DATA_DIR_OPT = "dataDir";
    public static final String DEFAULT_PROJECT_OPT = "defaultProject";
    public static final String DIGEST_PROJECT_NAME_OPT = "digestProjectName";
    public static final String EXTENSIONS_DIR_OPT = "extensionsDir";
    public static final String PLUGINS_DIR_OPT = "pluginsDir";
    public static final String QUEUE_NAME_OPT = "queueName";
    public static final String QUEUE_CAPACITY_OPT = "queueCapacity";
    public static final int DEFAULT_QUEUE_CAPACITY = (int) 1e6;
    public static final String SESSION_TTL_SECONDS_OPT = "sessionTtlSeconds";
    public static final int DEFAULT_SESSION_TTL_SECONDS = 43200;
    public static final List<String> QUEUE_HASH_PROPERTIES = List.of(DATA_DIR_OPT);
    public static final String QUEUE_SEPARATOR = ":";
    public static final String REPORT_NAME_OPT = "reportName";
    public static final String RESUME_OPT = "resume";
    public static final String SETTINGS_OPT = "settings";
    public static final String BIND_HOST_OPT = "bind";
    public static final String TCP_LISTEN_PORT_OPT = "tcpListenPort";
    public static final String TEMPORAL_ADDRESS_OPT = "temporalAddress";
    public static final String TEMPORAL_NAMESPACE_OPT = "temporalNamespace";
    private final Logger logger = LoggerFactory.getLogger(getClass());
    private final Path settingsPath;
    private volatile Properties cachedProperties;

    public PropertiesProvider() {
        this((String) null);
    }

    public PropertiesProvider(String fileName) {
        this.settingsPath = getFilePath(fileName);
    }

    public PropertiesProvider(final Properties properties) {
        this.cachedProperties = properties;
        settingsPath = null;
    }

    public PropertiesProvider(final Map<String, Object> hashMap) {
        cachedProperties = fromMap(hashMap);
        settingsPath = null;
    }

    public static Map<String, Object> propertiesToMap(final Properties properties) {
        return properties.entrySet().stream().collect(
                Collectors.toMap(e -> String.valueOf(e.getKey()), Map.Entry::getValue, (prev, next) -> next,
                                 HashMap::new));
    }

    public Properties getProperties() {
        if (cachedProperties == null) {
            synchronized (this) {
                if (cachedProperties == null) {
                    Properties localProperties = loadFileProperties();
                    LAUNCH_ONLY_OPTS.stream().filter(localProperties::containsKey).forEach(opt -> logger.warn(
                            "ignoring {} from {}: it can only be set with --{} or a DS_DOCKER_* env var", opt,
                            settingsPath, opt));
                    localProperties.keySet().removeAll(LAUNCH_ONLY_OPTS);
                    loadEnvVariables(localProperties);
                    cachedProperties = localProperties;
                    logger.info("properties set to {}", cachedProperties);
                }
            }
        }
        return cachedProperties;
    }

    /**
     * The settings file's own contents, without the DS_DOCKER_* fold-in {@link #getProperties()} adds.
     * A caller that ranks the operator's file against its own defaults needs the file alone: the env
     * vars are a separate, higher tier, and letting them ride along here promotes them silently.
     * Launch-only options ({@link #LAUNCH_ONLY_OPTS}) are removed: a settings file cannot set them.
     */
    public Properties getFileProperties() {
        Properties fileProperties = loadFileProperties();
        fileProperties.keySet().removeAll(LAUNCH_ONLY_OPTS);
        return fileProperties;
    }

    private Properties loadFileProperties() {
        Properties fileProperties = new Properties();
        if (settingsPath == null) {
            return fileProperties;
        }
        try (InputStream propertiesStream = new FileInputStream(settingsPath.toFile())) {
            logger.info("reading properties from {}", settingsPath);
            fileProperties.load(propertiesStream);
        } catch (IOException e) {
            logger.warn("no {} file found, using default values", settingsPath);
        }
        return fileProperties;
    }

    /**
     * The DS_DOCKER_* tier alone, as the camelCased keys {@link #getProperties()} folds over the file.
     * A caller ranking the operator's file against its own defaults needs this tier separately: it sits
     * above the file, so substituting the file's value without it silently demotes the env var.
     */
    public static Properties getEnvProperties() {
        Properties envProperties = new Properties();
        envProperties.putAll(getenv().entrySet().stream().filter(entry -> entry.getKey().startsWith(PREFIX)).collect(
                toMap(k -> camelCasify(k.getKey().replace(PREFIX, "")), Map.Entry::getValue)));
        return envProperties;
    }

    private void loadEnvVariables(Properties properties) {
        Properties envVars = getEnvProperties();
        logger.info("adding properties from env vars {}", envVars);
        properties.putAll(envVars);
    }

    private static String camelCasify(String str) {
        String[] stringParts = str.toLowerCase().split("_");
        return stringParts[0] +
               stream(stringParts).skip(1).map(s -> toUpperCase(s.charAt(0)) + s.substring(1)).collect(joining());
    }

    public Optional<String> get(final String propertyName) {
        return getProperties().getProperty(propertyName) == null ? Optional.empty() :
               Optional.of((getProperties().getProperty(propertyName)));
    }

    public boolean isExperimental() {
        String value = get(EXPERIMENTAL_OPT).orElse("");
        if (value.isEmpty()) {
            return false;
        }
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException(EXPERIMENTAL_OPT + " must be true or false, got: " + value);
        }
        return Boolean.parseBoolean(value);
    }

    public PropertiesProvider mergeWith(final Properties properties) {
        putAllIfIsAbsent(getProperties(), properties);
        logger.info("merged properties (without override) with {}", properties);
        return this;
    }

    public PropertiesProvider overrideWith(final Properties properties) {
        logger.info("overriding properties with {}", properties);
        getProperties().putAll(properties);
        return this;
    }

    public PropertiesProvider overrideWith(final PropertiesProvider propertiesProvider) {
        return this.overrideWith(propertiesProvider.getProperties());
    }

    public PropertiesProvider overrideQueueNameWithHash() {
        Map<String, String> map = Map.of(QUEUE_NAME_OPT, queueNameWithHash());
        return new PropertiesProvider(createOverriddenWith(map));
    }

    public PropertiesProvider overrideQueueNameWithHash(String defaultProject) {
        Properties properties = createOverriddenWith(Map.of(DEFAULT_PROJECT_OPT, defaultProject));
        PropertiesProvider propertiesProvider = new PropertiesProvider(properties);
        return propertiesProvider.overrideQueueNameWithHash();
    }

    public Properties createOverriddenWith(Map<String, String> map) {
        Properties overriddenProperties = (Properties) getProperties().clone();
        overriddenProperties.putAll(map);
        return overriddenProperties;
    }

    public Properties createMerged(Properties properties) {
        Properties mergedProperties = (Properties) getProperties().clone();
        putAllIfIsAbsent(mergedProperties, properties);
        return mergedProperties;
    }

    public Map<String, Object> getFilteredProperties(String... excludedKeyPatterns) {
        return getProperties().entrySet().stream().filter(e -> stream(excludedKeyPatterns).noneMatch(
                                      s -> Pattern.matches(s, (String) e.getKey())))
                              .collect(toMap(e -> (String) e.getKey(), Map.Entry::getValue));
    }

    public Map<String, Object> getIncludedProperties(String... includedKeys) {
        return getProperties().entrySet().stream().filter(e -> stream(includedKeys).anyMatch(s -> s.equals(e.getKey())))
                              .collect(toMap(e -> (String) e.getKey(), Map.Entry::getValue));
    }

    public void save() throws IOException {
        logger.info("writing properties to file {}", settingsPath);
        if (settingsPath == null) {
            throw new SettingsNotFound();
        }
        Properties toSave = new Properties();
        toSave.putAll(getFilteredProperties(
                Stream.concat(Stream.of("user.*"), LAUNCH_ONLY_OPTS.stream().map(Pattern::quote))
                      .toArray(String[]::new)));
        try (OutputStream out = new FileOutputStream(settingsPath.toFile())) {
            toSave.store(out, "Datashare properties");
        }
    }

    public static Properties fromMap(Map<String, Object> map) {
        if (map == null)
            return null;
        Properties properties = new Properties();
        properties.putAll(map);
        return properties;
    }

    public Object setProperty(String key, String value) {
        return getProperties().setProperty(key, value);
    }

    public List<String> queueHashProperties() {
        return QUEUE_HASH_PROPERTIES.stream().map(p -> get(p).orElse("-")).map(String::hashCode).map(String::valueOf)
                                    .collect(Collectors.toList());
    }

    public String queueHash() {
        String defaultProject = get(DEFAULT_PROJECT_OPT).orElse("-");
        return Stream.concat(Stream.of(defaultProject), queueHashProperties().stream())
                     .collect(Collectors.joining(QUEUE_SEPARATOR));
    }

    public String queueNameWithHash() {
        return queueName() + QUEUE_SEPARATOR + queueHash();
    }

    public String queueName() {
        return get(QUEUE_NAME_OPT).orElse("extract:queue");
    }

    public int queueCapacity() throws IllegalArgumentException {
        int qC = parseInt(get(QUEUE_CAPACITY_OPT).orElse(String.valueOf(DEFAULT_QUEUE_CAPACITY)));
        if (qC < 1) {
            throw new IllegalArgumentException("Queue capacity must be a positive integer");
        }
        return qC;
    }

    /**
     * Session lifetime shared by every session store, user cache and auth cookie. Rejected below 1 because Redis
     * {@code EXPIRE key 0} deletes a session right after login, which no reader would notice on its own.
     */
    public int sessionTtlSeconds() {
        String defaultTtl = String.valueOf(DEFAULT_SESSION_TTL_SECONDS);
        String ttlValue = get(SESSION_TTL_SECONDS_OPT).orElse(defaultTtl);
        int ttl = parseInt(ttlValue);
        if (ttl < 1) {
            throw new IllegalArgumentException(SESSION_TTL_SECONDS_OPT + " must be at least 1, got " + ttl);
        }
        return ttl;
    }

    private void putAllIfIsAbsent(Properties dest, Properties propertiesToMerge) {
        for (Map.Entry entry : propertiesToMerge.entrySet()) {
            dest.putIfAbsent(entry.getKey(), entry.getValue());
        }
    }

    private Path getFilePath(String fileName) {
        Path path;
        if (fileName == null) {
            URL url =
                    Thread.currentThread().getContextClassLoader().getResource(DEFAULT_DATASHARE_PROPERTIES_FILE_NAME);
            if (url == null)
                return null;
            path = Paths.get(url.getPath());
        } else {
            path = Paths.get(fileName);
        }
        return isFileReadable(path) ? path : null;
    }

    boolean isFileReadable(final Path filePath) {
        if (filePath.toFile().exists()) {
            if (!filePath.toFile().canWrite()) {
                logger.warn("{} is not writable. The settings file won't be able to be saved", filePath);
            }
            return true;
        } else {
            try {
                filePath.toFile().createNewFile();
                filePath.toFile().delete();
                return true;
            } catch (IOException e) {
                logger.warn("{} is not writable. The settings file won't be able to be saved", filePath);
                return false;
            }
        }
    }

    public <T extends Record> T toRecord(Class<T> recordClass) {
        String[] recordKeys =
                stream(recordClass.getRecordComponents()).map(RecordComponent::getName).toArray(String[]::new);
        return mapToRecord(recordClass, getIncludedProperties(recordKeys));
    }

    public static <T extends Record> T mapToRecord(Class<T> recordClass, Map<String, Object> map) {
        return JsonObjectMapper.getMapper().convertValue(map, recordClass);
    }

    public static class SettingsNotFound extends RuntimeException {
        SettingsNotFound() {
            super("cannot find settings file");
        }
    }
}
