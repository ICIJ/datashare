package org.icij.datashare.mode;

import com.google.inject.Guice;
import com.google.inject.Injector;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.asyncsearch.AsyncSearchStore;
import org.icij.datashare.asyncsearch.MemoryAsyncSearchStore;
import org.icij.datashare.asynctasks.TaskManager;
import org.icij.datashare.asynctasks.TaskModifier;
import org.icij.datashare.asynctasks.TaskSupplier;
import org.icij.datashare.cli.AuthMode;
import org.icij.datashare.cli.Mode;
import org.icij.datashare.cli.QueueType;
import org.icij.datashare.cli.AuthUsersProvider;
import org.icij.datashare.policies.Authorizer;
import net.codestory.http.security.Users;
import org.icij.datashare.session.UsersIdProviderCache;
import org.icij.datashare.session.UsersIdProviderRedisCache;
import org.icij.datashare.session.UsersInDb;
import org.icij.datashare.session.UsersInRedis;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.icij.datashare.extract.MemoryDocumentCollectionFactory;
import java.util.HashMap;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.fest.assertions.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_BUS_TYPE;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_PARALLELISM;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_QUEUE_TYPE;
import static org.icij.datashare.cli.DatashareCliOptions.REDIS_POOL_SIZE_OVERHEAD;

public class CommonModeTest {
    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void test_no_digest_project_drops_the_digest_project_name_of_the_settings_file() throws IOException {
        // PropertiesProvider.save() writes digestProjectName, so a file saved from the UI carries one.
        Path settings = tmp.newFile("datashare.properties").toPath();
        Files.writeString(settings, "noDigestProject=true\ndigestProjectName=local-datashare\n");

        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
            put("settings", settings.toString());
        }});

        assertThat(mode.propertiesProvider.get("noDigestProject").orElse(null)).isEqualTo("true");
        assertThat(mode.propertiesProvider.get("digestProjectName").isPresent()).isFalse();
    }

    @Test
    public void test_the_digest_project_name_of_the_settings_file_is_kept_with_the_digest_project() throws IOException {
        Path settings = tmp.newFile("datashare.properties").toPath();
        Files.writeString(settings, "noDigestProject=false\ndigestProjectName=my-project\n");

        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
            put("settings", settings.toString());
        }});

        assertThat(mode.propertiesProvider.get("digestProjectName").orElse(null)).isEqualTo("my-project");
    }

    @Test
    public void test_has_redis_property() {
        CommonMode modeWithRedis = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("busType", QueueType.REDIS.name());
        }});

        CommonMode modeWithoutRedis = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
        }});

        assertThat(CommonMode.getQueueType(modeWithRedis.propertiesProvider,"busType", DEFAULT_BUS_TYPE)).isEqualTo(QueueType.REDIS);
        assertThat(CommonMode.getQueueType(modeWithoutRedis.propertiesProvider,"queueType", DEFAULT_QUEUE_TYPE)).isEqualTo(QueueType.MEMORY);
    }

    @Test
    public void test_experimental_defaults_to_false() {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
        }});

        assertThat(mode.properties().getProperty("experimental")).isEqualTo("false");
    }

    @Test
    public void test_experimental_default_does_not_override_a_set_value() {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("experimental", "true");
        }});

        assertThat(mode.get(PropertiesProvider.class).isExperimental()).isTrue();
    }

    @Test
    public void test_invalid_experimental_stops_the_launch() {
        IllegalArgumentException invalid = assertThrows(IllegalArgumentException.class,
                () -> CommonMode.create(new HashMap<>() {{
                    put("mode", Mode.LOCAL.name());
                    put("experimental", "yes");
                }}));

        assertThat(invalid.getMessage()).isEqualTo("experimental must be true or false, got: yes");
    }

    @Test
    public void test_invalid_allow_insecure_addon_url_install_stops_the_launch() {
        IllegalArgumentException invalid = assertThrows(IllegalArgumentException.class,
                () -> CommonMode.create(new HashMap<>() {{
                    put("mode", Mode.LOCAL.name());
                    put("allowInsecureAddonUrlInstall", "1");
                }}));

        assertThat(invalid.getMessage()).contains("allowInsecureAddonUrlInstall must be true or false, got: 1");
    }

    @Test
    public void test_close_invokes_registered_closeables() throws Exception {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
        }});
        AtomicInteger closedCount = new AtomicInteger(0);

        mode.addCloseable(closedCount::incrementAndGet);
        mode.addCloseable(closedCount::incrementAndGet);
        mode.close();

        assertThat(closedCount.get()).isEqualTo(2);
    }

    @Test
    public void test_close_continues_closing_remaining_closeables_when_one_throws() throws Exception {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
        }});
        AtomicBoolean closedAfterFailure = new AtomicBoolean(false);

        mode.addCloseable(() -> closedAfterFailure.set(true));
        mode.addCloseable(() -> { throw new IOException("boom"); });
        mode.close();

        assertThat(closedAfterFailure.get()).isTrue();
    }

    @Test
    public void test_tasks_instances() {
        Injector injector = Guice.createInjector(CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
        }}));
        assertThat(injector.getInstance(TaskManager.class)).isSameAs(injector.getInstance(TaskModifier.class));
        assertThat(injector.getInstance(TaskManager.class)).isSameAs(injector.getInstance(TaskSupplier.class));
    }
    @Test
    public void test_check_queue_type_with_default_value() {
        Properties props = new Properties(){{
            put("busType", "REDIS");
            put("queueType", "amqp");
            put("otherProp", "badValueQueueType");}};

        QueueType normalQueueType =  CommonMode.getQueueType(new PropertiesProvider(props),"busType", QueueType.MEMORY);
        assertThat(normalQueueType).isEqualTo(QueueType.REDIS);

        QueueType caseInsensitiveQueueType =  CommonMode.getQueueType(new PropertiesProvider(props),"queueType", QueueType.MEMORY);
        assertThat(caseInsensitiveQueueType).isEqualTo(QueueType.AMQP);

        QueueType defaultQueueType =  CommonMode.getQueueType(new PropertiesProvider(props),"propertyNotSet",QueueType.MEMORY);
        assertThat(defaultQueueType).isEqualTo(QueueType.MEMORY);
    }

    @Test(expected = IllegalArgumentException.class)
    public void test_throw_exception_when_queue_type_is_not_enum_value() {
        Properties props = new Properties(){{ put("otherProp", "badValueQueueType");}};

        CommonMode.getQueueType(new PropertiesProvider(props),"otherProp", QueueType.AMQP);
    }

    @Test
    public void test_has_queue_capacity_property_in_memory() throws Exception {
        CommonMode modeInMemory = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
            put("queueCapacity", "10");
        }});
        assertThat(modeInMemory.propertiesProvider.queueCapacity()).isEqualTo(10);
    }

    @Test
    public void test_has_default_queue_capacity_when_property_not_set_in_memory() throws Exception {
        CommonMode modeInMemoryNoCapacitySet = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
        }});
        assertThat(modeInMemoryNoCapacitySet.propertiesProvider.queueCapacity()).isEqualTo(1000000);
    }

    @Test
    public void test_bad_users_class_uses_default() {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("authUsersProvider", "org.icij.UnknownClass");
        }});
        assertThat(mode.get(Users.class)).isInstanceOf(UsersInDb.class);
    }

    @Test
    public void test_class_for_maps_every_users_provider() {
        assertThat(CommonMode.classFor(AuthUsersProvider.DATABASE)).isEqualTo(UsersInDb.class);
        assertThat(CommonMode.classFor(AuthUsersProvider.REDIS)).isEqualTo(UsersInRedis.class);
    }

    @Test
    public void test_users_provider_label_database() {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("authUsersProvider", "database");
        }});
        assertThat(mode.get(Users.class)).isInstanceOf(UsersInDb.class);
    }

    @Test
    public void test_users_provider_label_redis() {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
            put("authUsersProvider", "redis");
        }});
        assertThat(mode.get(Users.class)).isInstanceOf(UsersInRedis.class);
    }

    @Test
    public void test_users_provider_default_is_database() {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
        }});
        assertThat(mode.get(Users.class)).isInstanceOf(UsersInDb.class);
    }
    @Test
    public void test_users_id_provider_cache_depends_on_auth_mode() {
        assertThat(usersIdProviderCacheFor(AuthMode.OAUTH))
                .isInstanceOf(UsersIdProviderRedisCache.class);
        assertThat(usersIdProviderCacheFor(AuthMode.YES_COOKIE))
                .isInstanceOf(UsersIdProviderRedisCache.class);
        assertThat(usersIdProviderCacheFor(AuthMode.FORM))
                .isSameAs(UsersIdProviderCache.NO_CACHE);
    }

    @Test
    public void test_no_cache_users_id_provider_default_behavior() {
        assertThat(UsersIdProviderCache.NO_CACHE.find("login")).isNull();
        assertThat(UsersIdProviderCache.NO_CACHE.find("login", "password")).isNull();
        assertThat(UsersIdProviderCache.NO_CACHE.saveOrUpdate(null)).isTrue();
    }

    private UsersIdProviderCache usersIdProviderCacheFor(AuthMode authMode) {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
            put("auth", authMode.toString());
        }});
        return mode.get(UsersIdProviderCache.class);
    }

    @Test
    public void test_legacy_users_provider_class_name_still_resolves() {
        CommonMode mode = CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("authUsersProvider", "org.icij.datashare.session.UsersInDb");
        }});
        assertThat(mode.get(Users.class)).isInstanceOf(UsersInDb.class);
    }

    @Test
    public void test_async_search_store_is_memory_in_memory_mode() {
        Injector injector = Guice.createInjector(CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("queueType", QueueType.MEMORY.name());
        }}));
        assertThat(injector.getInstance(AsyncSearchStore.class)).isInstanceOf(MemoryAsyncSearchStore.class);
    }

    @Test
    public void test_redis_pool_size_defaults_to_parallelism_plus_overhead() {
        Properties props = new Properties() {{ put("parallelism", "9"); }};
        assertThat(CommonMode.redisPoolSize(new PropertiesProvider(props))).isEqualTo(9 + REDIS_POOL_SIZE_OVERHEAD);
    }

    @Test
    public void test_redis_pool_size_explicit_value_wins_when_above_floor() {
        Properties props = new Properties() {{ put("parallelism", "9"); put("redisPoolSize", "20"); }};
        assertThat(CommonMode.redisPoolSize(new PropertiesProvider(props))).isEqualTo(20);
    }

    @Test
    public void test_redis_pool_size_is_floored_when_explicit_value_below_worker_count() {
        Properties props = new Properties() {{ put("parallelism", "9"); put("redisPoolSize", "6"); }};
        assertThat(CommonMode.redisPoolSize(new PropertiesProvider(props))).isEqualTo(9 + REDIS_POOL_SIZE_OVERHEAD);
    }

    @Test
    public void test_redis_pool_size_falls_back_to_default_parallelism_when_unset() {
        assertThat(CommonMode.redisPoolSize(new PropertiesProvider(new Properties())))
                .isEqualTo(DEFAULT_PARALLELISM + REDIS_POOL_SIZE_OVERHEAD);
    }

    @Test
    public void test_redis_pool_size_backward_compatible_with_single_worker() {
        Properties props = new Properties() {{ put("parallelism", "1"); }};
        assertThat(CommonMode.redisPoolSize(new PropertiesProvider(props))).isEqualTo(5);
    }

    @Test
    public void test_authorizer_injectable_in_memory_mode() {
        Injector injector = Guice.createInjector(CommonMode.create(new HashMap<>() {{
            put("mode", Mode.LOCAL.name());
            put("busType", QueueType.MEMORY.name());
        }}));
        Authorizer authorizer = injector.getInstance(Authorizer.class);
        assertThat(authorizer).isNotNull();
        assertThat(injector.getInstance(Authorizer.class)).isSameAs(authorizer);
    }

    @Test
    public void test_the_report_map_is_for_the_queue_side_only() {
        MemoryDocumentCollectionFactory<Path> factory = new MemoryDocumentCollectionFactory<>();

        assertThat(CommonMode.reportMapFactory(QueueType.TEMPORAL, factory)).isNull();
        for (QueueType queueType : QueueType.values()) {
            if (queueType != QueueType.TEMPORAL) {
                assertThat(CommonMode.reportMapFactory(queueType, factory)).isNotNull();
            }
        }
    }

    @Test
    public void test_task_manager_defaults_to_memory() {
        assertThat(CommonMode.getTaskManagerType(new PropertiesProvider(new Properties()))).isEqualTo(QueueType.MEMORY);
    }

    @Test
    public void test_task_manager_property_selects_the_task_manager() {
        Properties props = new Properties() {{ put("taskManager", "REDIS"); }};

        assertThat(CommonMode.getTaskManagerType(new PropertiesProvider(props))).isEqualTo(QueueType.REDIS);
    }

    @Test
    public void test_legacy_batch_queue_type_property_still_selects_the_task_manager() {
        Properties props = new Properties() {{ put("batchQueueType", "REDIS"); }};

        assertThat(CommonMode.getTaskManagerType(new PropertiesProvider(props))).isEqualTo(QueueType.REDIS);
    }

    @Test
    public void test_task_manager_property_wins_over_the_legacy_batch_queue_type() {
        Properties props = new Properties() {{
            put("taskManager", "REDIS");
            put("batchQueueType", "AMQP");
        }};

        assertThat(CommonMode.getTaskManagerType(new PropertiesProvider(props))).isEqualTo(QueueType.REDIS);
    }
}
