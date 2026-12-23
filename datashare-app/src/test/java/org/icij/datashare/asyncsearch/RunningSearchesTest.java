package org.icij.datashare.asyncsearch;

import org.icij.datashare.EnvUtils;
import org.icij.extract.redis.RedissonClientFactory;
import org.icij.task.Options;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import static org.fest.assertions.Assertions.assertThat;
import static org.junit.Assume.assumeTrue;

@RunWith(Parameterized.class)
public class RunningSearchesTest {
    private static final RedissonClient REDIS = new RedissonClientFactory().withOptions(Options.from(
            Map.of("redisAddress", EnvUtils.resolveUri("redis", "redis://redis:6379"), "redisPoolSize", "5"))).create();
    private final String id = "running-" + UUID.randomUUID();

    @Parameterized.Parameters
    public static List<RunningSearches> implementations() {
        return List.of(new MemoryRunningSearches(), new RedisRunningSearches(REDIS));
    }

    @Parameterized.Parameter
    public RunningSearches searches;

    @Test
    public void test_only_the_first_remove_gets_the_search() {
        searches.add(id, new RunningSearch(List.of("a", "b"), 1000L));

        RunningSearch removed = searches.remove(id).orElseThrow();

        assertThat(removed.projects).containsExactly("a", "b");
        assertThat(removed.startedAtMillis).isEqualTo(1000L);
        assertThat(searches.remove(id)).isEqualTo(Optional.empty());
    }

    @Test
    public void test_redis_entry_expires() {
        assumeTrue(searches instanceof RedisRunningSearches);
        searches.add(id, new RunningSearch(List.of("a"), 1000L));

        long timeToLive = REDIS.getMapCache("datashare:running-searches", StringCodec.INSTANCE).remainTimeToLive(id);
        searches.remove(id);

        assertThat(timeToLive).isGreaterThan(0).isLessThanOrEqualTo(RunningSearches.TIME_TO_LIVE.toMillis());
    }

    @AfterClass
    public static void tearDown() {
        REDIS.shutdown();
    }
}
