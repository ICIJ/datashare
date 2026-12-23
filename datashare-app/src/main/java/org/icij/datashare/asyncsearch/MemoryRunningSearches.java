package org.icij.datashare.asyncsearch;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.util.Optional;

public class MemoryRunningSearches implements RunningSearches {
    private final Cache<String, RunningSearch> searches =
            CacheBuilder.newBuilder().expireAfterWrite(TIME_TO_LIVE).build();

    @Override
    public void add(String id, RunningSearch search) {
        searches.put(id, search);
    }

    @Override
    public Optional<RunningSearch> remove(String id) {
        return Optional.ofNullable(searches.asMap().remove(id));
    }
}
