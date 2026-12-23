package org.icij.datashare.asyncsearch;

import org.icij.datashare.asynctasks.RedisCodec;
import org.redisson.api.RMapCache;
import org.redisson.api.RedissonClient;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Shared by the Datashare instances, as a search can be submitted on one and polled on another. */
public class RedisRunningSearches implements RunningSearches {
    private static final String MAP_NAME = "datashare:running-searches";
    private final RMapCache<String, RunningSearch> searches;

    public RedisRunningSearches(RedissonClient redissonClient) {
        searches = redissonClient.getMapCache(MAP_NAME, new RedisCodec<>(RunningSearch.class));
    }

    @Override
    public void add(String id, RunningSearch search) {
        searches.fastPut(id, search, TIME_TO_LIVE.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public Optional<RunningSearch> remove(String id) {
        return Optional.ofNullable(searches.remove(id));
    }
}
