package com.concordia.cloudcowork.core.shared.cache;

import java.util.Optional;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

public interface LookupCache {
    <T> Optional<T> get(String key, Class<T> type, Supplier<Optional<T>> database);

    /** 在数据库事务提交后重新读取数据库，只更新已经存在的缓存。 */
    <T> void refreshAfterCommit(String key, Supplier<Optional<T>> database);

    /** database 只收到仍有缓存的 key，用于一次批量查库而不是每个节点各查一次。 */
    <T> void refreshAllAfterCommit(List<String> keys, Function<List<String>, Map<String, T>> database);
    void evictAllAfterCommit(List<String> keys);
}
