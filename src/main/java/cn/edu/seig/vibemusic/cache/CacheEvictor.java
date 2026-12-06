package cn.edu.seig.vibemusic.cache;

import cn.edu.seig.vibemusic.mapper.CommentMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistBindingMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.mapper.UserFavoriteMapper;
import cn.edu.seig.vibemusic.model.entity.Comment;
import cn.edu.seig.vibemusic.model.entity.PlaylistBinding;
import cn.edu.seig.vibemusic.model.entity.Song;
import cn.edu.seig.vibemusic.model.entity.UserFavorite;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static cn.edu.seig.vibemusic.cache.UserFavoriteListCache.ListType.PLAYLISTS;
import static cn.edu.seig.vibemusic.cache.UserFavoriteListCache.ListType.SONGS;

/**
 * 缓存失效规则：某类数据变化后哪些缓存要失效，全部集中在这里。
 * <p>
 * 原则：
 * <ol>
 *   <li>详情缓存按 ID 精确删除；</li>
 *   <li>分页列表缓存整体清空：改动可能出现在任意一页，新增 / 删除还会让后面的页整体错位。
 *       只有管理端的增删改会触发，频率很低；</li>
 *   <li>收藏列表只清相关用户的。</li>
 * </ol>
 * 用法：先写数据库，成功后再调用这里删缓存。在事务里调用时，删除会推迟到事务提交之后执行：
 * 提交前删的话，并发的读请求可能读到旧数据并重新写回缓存，而且事务回滚时缓存也白删了。
 * 删除操作要在删库<b>之前</b>先用 {@code xxxImpact()} 收集受影响的 ID：
 * 外键都是级联删除，删完就查不到"这首歌在哪些歌单里、被谁收藏了"。
 * <p>
 * 数据依赖关系（谁的数据会出现在哪些缓存里）：
 * <pre>
 *   评论           → 所属歌曲或歌单的评论缓存（评论和详情分开缓存，详情不受影响）
 *   用户名 / 头像   → 该用户评论过的歌曲、歌单的评论缓存（评论里显示评论者的用户名和头像）
 *   收藏 / 取消收藏 → 该用户的收藏列表
 *   歌曲           → 歌曲列表、该歌曲详情、所属歌手的详情、包含它的歌单详情、收藏了它的用户的收藏列表
 *   歌手名         → 该歌手每首歌出现的地方（按该歌手的全部歌曲处理）；删除歌手会级联删除这些歌曲
 *   歌手其他信息    → 歌手列表、该歌手详情
 *   歌单           → 歌单列表、该歌单详情、收藏了它的用户的收藏列表
 * </pre>
 * 删除歌曲 / 歌单时不需要删它的评论缓存：详情查不到时直接返回，不会再读评论缓存，等它过期即可。
 */
@Component
public class CacheEvictor {

    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private UserFavoriteListCache userFavoriteListCache;
    @Autowired
    private SongMapper songMapper;
    @Autowired
    private PlaylistBindingMapper playlistBindingMapper;
    @Autowired
    private UserFavoriteMapper userFavoriteMapper;
    @Autowired
    private CommentMapper commentMapper;

    /**
     * 一组歌曲变化时受影响的缓存
     */
    public record SongImpact(Set<Long> songIds, Set<Long> artistIds, Set<Long> playlistIds, Set<Long> favoritedBy) {

        /** 修改歌曲时换了歌手：新歌手的详情也要失效 */
        public SongImpact withArtist(Long artistId) {
            Set<Long> artists = new HashSet<>(artistIds);
            if (artistId != null) {
                artists.add(artistId);
            }
            return new SongImpact(songIds, artists, playlistIds, favoritedBy);
        }
    }

    /**
     * 一组歌单变化时受影响的缓存
     */
    public record PlaylistImpact(Set<Long> playlistIds, Set<Long> favoritedBy) {
    }

    /**
     * 一组用户评论过的歌曲和歌单
     */
    public record CommentImpact(Set<Long> songIds, Set<Long> playlistIds) {
    }

    // ---------------------------------------------------------------- 评论

    public void songCommentsChanged(Long songId) {
        evict(CacheNames.SONG_COMMENTS, songId);
    }

    public void playlistCommentsChanged(Long playlistId) {
        evict(CacheNames.PLAYLIST_COMMENTS, playlistId);
    }

    /** 点赞、取消点赞、删除评论：只影响这条评论所属的歌曲或歌单的评论缓存 */
    public void commentChanged(Comment comment) {
        evict(CacheNames.SONG_COMMENTS, comment.getSongId());
        evict(CacheNames.PLAYLIST_COMMENTS, comment.getPlaylistId());
    }

    // ---------------------------------------------------------------- 用户

    /**
     * 查出这些用户评论过的歌曲和歌单。删除用户时必须在删库前调用（评论随用户级联删除）。
     */
    public CommentImpact commentsByUsers(Collection<Long> userIds) {
        Set<Long> ids = nonNull(userIds);
        if (ids.isEmpty()) {
            return new CommentImpact(Set.of(), Set.of());
        }
        List<Comment> comments = commentMapper.selectList(new LambdaQueryWrapper<Comment>()
                .select(Comment::getSongId, Comment::getPlaylistId).in(Comment::getUserId, ids));
        return new CommentImpact(column(comments, Comment::getSongId), column(comments, Comment::getPlaylistId));
    }

    /** 用户改了用户名或头像、或者被删除：他评论过的地方要重新查评论 */
    public void commentAuthorsChanged(CommentImpact impact) {
        evictAll(CacheNames.SONG_COMMENTS, impact.songIds());
        evictAll(CacheNames.PLAYLIST_COMMENTS, impact.playlistIds());
    }

    // ---------------------------------------------------------------- 收藏

    public void favoriteSongsChanged(Long userId) {
        afterCommit(() -> userFavoriteListCache.evict(SONGS, userId));
    }

    public void favoritePlaylistsChanged(Long userId) {
        afterCommit(() -> userFavoriteListCache.evict(PLAYLISTS, userId));
    }

    // ---------------------------------------------------------------- 歌曲

    /**
     * 查出这些歌曲关联的歌手、歌单和收藏用户。删除歌曲时必须在删库前调用。
     */
    public SongImpact songImpact(Collection<Long> songIds) {
        Set<Long> ids = nonNull(songIds);
        if (ids.isEmpty()) {
            return new SongImpact(Set.of(), Set.of(), Set.of(), Set.of());
        }
        Set<Long> artistIds = column(songMapper.selectList(
                new LambdaQueryWrapper<Song>().select(Song::getArtistId).in(Song::getSongId, ids)), Song::getArtistId);
        Set<Long> playlistIds = column(playlistBindingMapper.selectList(
                new LambdaQueryWrapper<PlaylistBinding>().select(PlaylistBinding::getPlaylistId).in(PlaylistBinding::getSongId, ids)), PlaylistBinding::getPlaylistId);
        Set<Long> favoritedBy = column(userFavoriteMapper.selectList(
                new LambdaQueryWrapper<UserFavorite>().select(UserFavorite::getUserId).eq(UserFavorite::getType, 0).in(UserFavorite::getSongId, ids)), UserFavorite::getUserId);
        return new SongImpact(ids, artistIds, playlistIds, favoritedBy);
    }

    /**
     * 歌手改名或删除时，按该歌手的全部歌曲计算影响范围。删除歌手时必须在删库前调用。
     */
    public SongImpact songImpactOfArtists(Collection<Long> artistIds) {
        Set<Long> ids = nonNull(artistIds);
        if (ids.isEmpty()) {
            return new SongImpact(Set.of(), Set.of(), Set.of(), Set.of());
        }
        Set<Long> songIds = column(songMapper.selectList(
                new LambdaQueryWrapper<Song>().select(Song::getSongId).in(Song::getArtistId, ids)), Song::getSongId);
        SongImpact impact = songImpact(songIds);
        Set<Long> allArtists = new HashSet<>(impact.artistIds());
        allArtists.addAll(ids);
        return new SongImpact(impact.songIds(), allArtists, impact.playlistIds(), impact.favoritedBy());
    }

    public void songAdded(Long artistId) {
        clear(CacheNames.SONG_LIST);
        evict(CacheNames.ARTIST_DETAIL, artistId);
    }

    public void songsChanged(SongImpact impact) {
        clear(CacheNames.SONG_LIST);
        evictAll(CacheNames.SONG_DETAIL, impact.songIds());
        evictAll(CacheNames.ARTIST_DETAIL, impact.artistIds());
        evictAll(CacheNames.PLAYLIST_DETAIL, impact.playlistIds());
        impact.favoritedBy().forEach(this::favoriteSongsChanged);
    }

    // ---------------------------------------------------------------- 歌手

    public void artistAdded() {
        clear(CacheNames.ARTIST_LIST);
    }

    /**
     * 歌手自身信息变化（头像、简介等，只显示在歌手列表和歌手详情里）。
     * 改名或删除还会影响歌曲相关缓存，调用方需要另外调用 {@link #songsChanged}。
     */
    public void artistsChanged(Collection<Long> artistIds) {
        clear(CacheNames.ARTIST_LIST);
        evictAll(CacheNames.ARTIST_DETAIL, artistIds);
    }

    // ---------------------------------------------------------------- 歌单

    public void playlistAdded() {
        clear(CacheNames.PLAYLIST_LIST);
    }

    /**
     * 查出收藏了这些歌单的用户。删除歌单时必须在删库前调用。
     */
    public PlaylistImpact playlistImpact(Collection<Long> playlistIds) {
        Set<Long> ids = nonNull(playlistIds);
        if (ids.isEmpty()) {
            return new PlaylistImpact(Set.of(), Set.of());
        }
        Set<Long> favoritedBy = column(userFavoriteMapper.selectList(
                new LambdaQueryWrapper<UserFavorite>().select(UserFavorite::getUserId).eq(UserFavorite::getType, 1).in(UserFavorite::getPlaylistId, ids)), UserFavorite::getUserId);
        return new PlaylistImpact(ids, favoritedBy);
    }

    public void playlistsChanged(PlaylistImpact impact) {
        clear(CacheNames.PLAYLIST_LIST);
        evictAll(CacheNames.PLAYLIST_DETAIL, impact.playlistIds());
        impact.favoritedBy().forEach(this::favoritePlaylistsChanged);
    }

    // ---------------------------------------------------------------- 内部

    private void evict(String cacheName, Long id) {
        if (id != null) {
            afterCommit(() -> cache(cacheName).evict(id));
        }
    }

    private void evictAll(String cacheName, Collection<Long> ids) {
        ids.forEach(id -> evict(cacheName, id));
    }

    /** 清空整个区域，底层是分批 SCAN（见 RedisConfig），不会长时间阻塞 Redis */
    private void clear(String cacheName) {
        afterCommit(() -> cache(cacheName).clear());
    }

    /** 当前在事务里就等提交后再执行，否则立即执行 */
    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private Cache cache(String cacheName) {
        return Objects.requireNonNull(cacheManager.getCache(cacheName), cacheName);
    }

    private static Set<Long> nonNull(Collection<Long> ids) {
        return ids == null ? Set.of() : ids.stream().filter(Objects::nonNull).collect(Collectors.toSet());
    }

    private static <T> Set<Long> column(List<T> rows, Function<T, Long> getter) {
        return rows.stream().map(getter).filter(Objects::nonNull).collect(Collectors.toSet());
    }
}
