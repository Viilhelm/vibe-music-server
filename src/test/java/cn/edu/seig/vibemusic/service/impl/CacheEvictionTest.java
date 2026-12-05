package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.cache.CacheEvictor;
import cn.edu.seig.vibemusic.cache.CacheNames;
import cn.edu.seig.vibemusic.cache.InMemoryUserFavoriteListCache;
import cn.edu.seig.vibemusic.cache.MusicCatalogCache;
import cn.edu.seig.vibemusic.mapper.ArtistMapper;
import cn.edu.seig.vibemusic.mapper.CommentMapper;
import cn.edu.seig.vibemusic.mapper.GenreMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistBindingMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.mapper.StyleMapper;
import cn.edu.seig.vibemusic.mapper.UserFavoriteMapper;
import cn.edu.seig.vibemusic.model.dto.ArtistUpdateDTO;
import cn.edu.seig.vibemusic.model.dto.SongUpdateDTO;
import cn.edu.seig.vibemusic.model.entity.Artist;
import cn.edu.seig.vibemusic.model.entity.Comment;
import cn.edu.seig.vibemusic.model.entity.Playlist;
import cn.edu.seig.vibemusic.model.entity.PlaylistBinding;
import cn.edu.seig.vibemusic.model.entity.Song;
import cn.edu.seig.vibemusic.model.entity.UserFavorite;
import cn.edu.seig.vibemusic.service.IArtistService;
import cn.edu.seig.vibemusic.service.ICommentService;
import cn.edu.seig.vibemusic.service.IPlaylistService;
import cn.edu.seig.vibemusic.service.ISongService;
import cn.edu.seig.vibemusic.service.MinioService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.List;

import static cn.edu.seig.vibemusic.cache.UserFavoriteListCache.ListType.PLAYLISTS;
import static cn.edu.seig.vibemusic.cache.UserFavoriteListCache.ListType.SONGS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.when;

/**
 * 验证缓存按粒度失效：一次写操作只删掉展示了这份数据的缓存，其余缓存保持命中。
 * <p>
 * 每个用例先往各缓存区域放入"相关"和"无关"两类条目，执行一次写操作，再检查哪些还在。
 * 数据库访问全部 mock。
 */
@SpringJUnitConfig(CacheEvictionTest.Config.class)
class CacheEvictionTest {

    private static final long ALICE = 1L;
    private static final long BOB = 2L;

    /** 被修改的歌曲 1 属于歌手 7，在歌单 5 里，被 alice 收藏；歌曲 2、歌手 9、歌单 6、bob 都与它无关 */
    private static final long SONG = 1L, OTHER_SONG = 2L;
    private static final long ARTIST = 7L, OTHER_ARTIST = 9L;
    private static final long PLAYLIST = 5L, OTHER_PLAYLIST = 6L;

    @Configuration
    @EnableCaching
    @Import({MusicCatalogCache.class, FavoriteStatusHelper.class, CacheEvictor.class,
            SongServiceImpl.class, ArtistServiceImpl.class, PlaylistServiceImpl.class, CommentServiceImpl.class})
    static class Config {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }

        @Bean
        InMemoryUserFavoriteListCache userFavoriteListCache() {
            return new InMemoryUserFavoriteListCache();
        }
    }

    @MockBean
    private SongMapper songMapper;
    @MockBean
    private ArtistMapper artistMapper;
    @MockBean
    private PlaylistMapper playlistMapper;
    @MockBean
    private PlaylistBindingMapper playlistBindingMapper;
    @MockBean
    private UserFavoriteMapper userFavoriteMapper;
    @MockBean
    private CommentMapper commentMapper;
    @MockBean
    private StyleMapper styleMapper;
    @MockBean
    private GenreMapper genreMapper;
    @MockBean
    private MinioService minioService;
    @MockBean(name = "redisTemplate")
    private RedisTemplate<Object, Object> redisTemplate;
    @MockBean
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private ISongService songService;
    @Autowired
    private IArtistService artistService;
    @Autowired
    private IPlaylistService playlistService;
    @Autowired
    private ICommentService commentService;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private InMemoryUserFavoriteListCache favoriteListCache;

    /** CacheEvictor 用 LambdaQueryWrapper 查关联数据，需要 MyBatis-Plus 的实体元数据（正常由 Spring Boot 启动时初始化） */
    @BeforeAll
    static void initEntityMetadata() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        for (Class<?> entity : List.of(Song.class, PlaylistBinding.class, UserFavorite.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    @BeforeEach
    void fillEveryCache() {
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
        favoriteListCache.clear();

        put(CacheNames.SONG_LIST, "user:1-20-null-null-null");
        put(CacheNames.SONG_DETAIL, SONG, OTHER_SONG);
        put(CacheNames.ARTIST_LIST, "1-20-null-null-null");
        put(CacheNames.ARTIST_DETAIL, ARTIST, OTHER_ARTIST);
        put(CacheNames.PLAYLIST_LIST, "1-20-null-null");
        put(CacheNames.PLAYLIST_DETAIL, PLAYLIST, OTHER_PLAYLIST);
        for (long user : new long[]{ALICE, BOB}) {
            favoriteListCache.put(SONGS, user, "1-20-null-null-null", "cached");
            favoriteListCache.put(PLAYLISTS, user, "1-20-null-null", "cached");
        }

        // 歌曲 1 的关联数据（CacheEvictor 查询时返回）
        when(songMapper.selectList(any())).thenReturn(List.of(new Song().setSongId(SONG).setArtistId(ARTIST)));
        when(playlistBindingMapper.selectList(any())).thenReturn(List.of(new PlaylistBinding().setPlaylistId(PLAYLIST).setSongId(SONG)));
        when(userFavoriteMapper.selectList(any())).thenReturn(List.of(new UserFavorite().setUserId(ALICE)));
    }

    @Test
    void likingAComment_onlyEvictsThatSongsDetail() {
        when(commentMapper.selectById(100L)).thenReturn(new Comment().setCommentId(100L).setSongId(SONG).setLikeCount(0L));
        when(commentMapper.updateById(any(Comment.class))).thenReturn(1);

        commentService.likeComment(100L);

        assertThat(cached(CacheNames.SONG_DETAIL, SONG)).isFalse();
        assertThat(cached(CacheNames.SONG_DETAIL, OTHER_SONG)).isTrue();
        // 以前这一步会清空整个 songCache 和 playlistCache
        assertThat(cached(CacheNames.SONG_LIST, "user:1-20-null-null-null")).isTrue();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, PLAYLIST)).isTrue();
        assertThat(cached(CacheNames.PLAYLIST_LIST, "1-20-null-null")).isTrue();
    }

    @Test
    void updatingASong_evictsEveryCacheThatShowsIt_andNothingElse() {
        when(songMapper.selectById(SONG)).thenReturn(new Song().setSongId(SONG).setArtistId(ARTIST));
        when(songMapper.updateById(any(Song.class))).thenReturn(1);
        SongUpdateDTO dto = new SongUpdateDTO();
        dto.setSongId(SONG);
        dto.setArtistId(8L); // 换了歌手：新旧歌手的详情都要失效
        put(CacheNames.ARTIST_DETAIL, 8L);

        songService.updateSong(dto);

        assertThat(cached(CacheNames.SONG_LIST, "user:1-20-null-null-null")).isFalse();
        assertThat(cached(CacheNames.SONG_DETAIL, SONG)).isFalse();
        assertThat(cached(CacheNames.ARTIST_DETAIL, ARTIST)).isFalse();
        assertThat(cached(CacheNames.ARTIST_DETAIL, 8L)).isFalse();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, PLAYLIST)).isFalse();
        assertThat(favoriteListCache.isCached(SONGS, ALICE)).isFalse();

        assertThat(cached(CacheNames.SONG_DETAIL, OTHER_SONG)).isTrue();
        assertThat(cached(CacheNames.ARTIST_DETAIL, OTHER_ARTIST)).isTrue();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, OTHER_PLAYLIST)).isTrue();
        assertThat(cached(CacheNames.ARTIST_LIST, "1-20-null-null-null")).isTrue();
        assertThat(cached(CacheNames.PLAYLIST_LIST, "1-20-null-null")).isTrue();
        assertThat(favoriteListCache.isCached(SONGS, BOB)).isTrue();
        assertThat(favoriteListCache.isCached(PLAYLISTS, ALICE)).isTrue();
    }

    @Test
    void changingArtistAvatarOrBio_leavesSongCachesAlone() {
        when(artistMapper.selectById(ARTIST)).thenReturn(new Artist().setArtistId(ARTIST).setArtistName("A"));
        when(artistMapper.updateById(any(Artist.class))).thenReturn(1);

        artistService.updateArtist(artistUpdate("A"));

        assertThat(cached(CacheNames.ARTIST_DETAIL, ARTIST)).isFalse();
        assertThat(cached(CacheNames.ARTIST_LIST, "1-20-null-null-null")).isFalse();
        assertThat(cached(CacheNames.ARTIST_DETAIL, OTHER_ARTIST)).isTrue();
        assertThat(cached(CacheNames.SONG_LIST, "user:1-20-null-null-null")).isTrue();
        assertThat(cached(CacheNames.SONG_DETAIL, SONG)).isTrue();
        assertThat(favoriteListCache.isCached(SONGS, ALICE)).isTrue();
    }

    @Test
    void renamingAnArtist_evictsEveryPlaceTheirSongsAreShown() {
        when(artistMapper.selectById(ARTIST)).thenReturn(new Artist().setArtistId(ARTIST).setArtistName("A"));
        when(artistMapper.updateById(any(Artist.class))).thenReturn(1);

        artistService.updateArtist(artistUpdate("B"));

        assertThat(cached(CacheNames.ARTIST_DETAIL, ARTIST)).isFalse();
        assertThat(cached(CacheNames.SONG_LIST, "user:1-20-null-null-null")).isFalse();
        assertThat(cached(CacheNames.SONG_DETAIL, SONG)).isFalse();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, PLAYLIST)).isFalse();
        assertThat(favoriteListCache.isCached(SONGS, ALICE)).isFalse();
        assertThat(cached(CacheNames.SONG_DETAIL, OTHER_SONG)).isTrue();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, OTHER_PLAYLIST)).isTrue();
        assertThat(favoriteListCache.isCached(SONGS, BOB)).isTrue();
    }

    @Test
    void deletingAnArtist_findsAffectedSongsBeforeTheCascadeDelete() {
        when(artistMapper.selectById(ARTIST)).thenReturn(new Artist().setArtistId(ARTIST));
        when(artistMapper.deleteById(anyLong())).thenReturn(1);

        artistService.deleteArtist(ARTIST);

        // 外键级联删除：删完歌手，他的歌、歌单里的这些歌、收藏记录都没了，必须先查
        InOrder order = inOrder(songMapper, playlistBindingMapper, userFavoriteMapper, artistMapper);
        order.verify(songMapper, atLeastOnce()).selectList(any());
        order.verify(playlistBindingMapper).selectList(any());
        order.verify(userFavoriteMapper).selectList(any());
        order.verify(artistMapper).deleteById(anyLong());

        assertThat(cached(CacheNames.ARTIST_DETAIL, ARTIST)).isFalse();
        assertThat(cached(CacheNames.SONG_DETAIL, SONG)).isFalse();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, PLAYLIST)).isFalse();
        assertThat(favoriteListCache.isCached(SONGS, ALICE)).isFalse();
        assertThat(cached(CacheNames.ARTIST_DETAIL, OTHER_ARTIST)).isTrue();
        assertThat(cached(CacheNames.SONG_DETAIL, OTHER_SONG)).isTrue();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, OTHER_PLAYLIST)).isTrue();
        assertThat(favoriteListCache.isCached(SONGS, BOB)).isTrue();
    }

    @Test
    void deletingAPlaylist_evictsItAndTheFavoriteListsOfUsersWhoSavedIt() {
        when(playlistMapper.selectById(PLAYLIST)).thenReturn(new Playlist().setPlaylistId(PLAYLIST));
        when(playlistMapper.deleteById(anyLong())).thenReturn(1);

        playlistService.deletePlaylist(PLAYLIST);

        InOrder order = inOrder(userFavoriteMapper, playlistMapper);
        order.verify(userFavoriteMapper).selectList(any());
        order.verify(playlistMapper).deleteById(anyLong());

        assertThat(cached(CacheNames.PLAYLIST_DETAIL, PLAYLIST)).isFalse();
        assertThat(cached(CacheNames.PLAYLIST_LIST, "1-20-null-null")).isFalse();
        assertThat(favoriteListCache.isCached(PLAYLISTS, ALICE)).isFalse();
        assertThat(cached(CacheNames.PLAYLIST_DETAIL, OTHER_PLAYLIST)).isTrue();
        assertThat(favoriteListCache.isCached(PLAYLISTS, BOB)).isTrue();
        assertThat(favoriteListCache.isCached(SONGS, ALICE)).isTrue();
        assertThat(cached(CacheNames.SONG_DETAIL, SONG)).isTrue();
    }

    private static ArtistUpdateDTO artistUpdate(String name) {
        ArtistUpdateDTO dto = new ArtistUpdateDTO();
        dto.setArtistId(ARTIST);
        dto.setArtistName(name);
        return dto;
    }

    private void put(String cacheName, Object... keys) {
        for (Object key : keys) {
            cacheManager.getCache(cacheName).put(key, "cached");
        }
    }

    private boolean cached(String cacheName, Object key) {
        return cacheManager.getCache(cacheName).get(key) != null;
    }
}
