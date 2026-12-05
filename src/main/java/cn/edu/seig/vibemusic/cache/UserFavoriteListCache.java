package cn.edu.seig.vibemusic.cache;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 用户收藏列表缓存：每个用户的每类收藏列表存成一个 Redis Hash。
 * <pre>
 *   key   = favorite:songs:{userId}      （或 favorite:playlists:{userId}）
 *   field = 分页和搜索条件，例如 1-20-null-null-null
 *   value = 这一页的查询结果
 * </pre>
 * 用户收藏或取消收藏后，他的所有分页结果都可能变化（总数、页内顺序），需要一起失效。
 * 放在一个 Hash 里，失效就是一次 DEL，复杂度 O(1)，也不会影响其他用户的缓存。
 * <p>
 * 没有用 Spring Cache 的 {@code @CacheEvict(allEntries = true)}：它只能按缓存区域整体清空，
 * 想只清一个用户就得按 key 前缀扫描整个 Redis。
 */
@Component
public class UserFavoriteListCache {

    /** 正常情况下数据变化时会主动失效，这里的过期时间只是兜底 */
    private static final Duration TTL = Duration.ofHours(6);

    public enum ListType {
        SONGS("favorite:songs:"),
        PLAYLISTS("favorite:playlists:");

        private final String keyPrefix;

        ListType(String keyPrefix) {
            this.keyPrefix = keyPrefix;
        }

        String key(Long userId) {
            return keyPrefix + userId;
        }
    }

    private final RedisTemplate<String, Object> jsonRedisTemplate;

    @Autowired
    public UserFavoriteListCache(RedisTemplate<String, Object> jsonRedisTemplate) {
        this.jsonRedisTemplate = jsonRedisTemplate;
    }

    /**
     * @return 缓存的结果，未命中时返回 null
     */
    @SuppressWarnings("unchecked")
    public <T> T get(ListType type, Long userId, String queryKey) {
        return (T) jsonRedisTemplate.opsForHash().get(type.key(userId), queryKey);
    }

    public void put(ListType type, Long userId, String queryKey, Object value) {
        String key = type.key(userId);
        jsonRedisTemplate.opsForHash().put(key, queryKey, value);
        jsonRedisTemplate.expire(key, TTL);
    }

    /**
     * 清掉某个用户这一类收藏列表的所有分页缓存
     */
    public void evict(ListType type, Long userId) {
        jsonRedisTemplate.delete(type.key(userId));
    }
}
