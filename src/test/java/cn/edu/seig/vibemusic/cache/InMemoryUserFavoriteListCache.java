package cn.edu.seig.vibemusic.cache;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 测试用：用内存 Map 代替 Redis Hash，结构和 {@link UserFavoriteListCache} 相同（key → field → value）。
 */
public class InMemoryUserFavoriteListCache extends UserFavoriteListCache {

    private final Map<String, Map<String, Object>> hashes = new ConcurrentHashMap<>();

    public InMemoryUserFavoriteListCache() {
        super(null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(ListType type, Long userId, String queryKey) {
        Map<String, Object> hash = hashes.get(type.key(userId));
        return hash == null ? null : (T) hash.get(queryKey);
    }

    @Override
    public void put(ListType type, Long userId, String queryKey, Object value) {
        hashes.computeIfAbsent(type.key(userId), k -> new HashMap<>()).put(queryKey, value);
    }

    @Override
    public void evict(ListType type, Long userId) {
        hashes.remove(type.key(userId));
    }

    /** 这个用户这一类收藏列表是否有缓存 */
    public boolean isCached(ListType type, Long userId) {
        return hashes.containsKey(type.key(userId));
    }

    public void clear() {
        hashes.clear();
    }
}
