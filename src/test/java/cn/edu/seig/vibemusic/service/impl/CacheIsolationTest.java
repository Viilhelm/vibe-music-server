package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.cache.CacheEvictor;
import cn.edu.seig.vibemusic.cache.InMemoryUserFavoriteListCache;
import cn.edu.seig.vibemusic.cache.MusicCatalogCache;
import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.enumeration.RoleEnum;
import cn.edu.seig.vibemusic.mapper.ArtistMapper;
import cn.edu.seig.vibemusic.mapper.CommentMapper;
import cn.edu.seig.vibemusic.mapper.GenreMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistBindingMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.mapper.StyleMapper;
import cn.edu.seig.vibemusic.mapper.UserFavoriteMapper;
import cn.edu.seig.vibemusic.model.dto.SongDTO;
import cn.edu.seig.vibemusic.model.vo.ArtistDetailVO;
import cn.edu.seig.vibemusic.model.vo.SongVO;
import cn.edu.seig.vibemusic.result.PageResult;
import cn.edu.seig.vibemusic.service.IArtistService;
import cn.edu.seig.vibemusic.service.ISongService;
import cn.edu.seig.vibemusic.service.IUserFavoriteService;
import cn.edu.seig.vibemusic.service.MinioService;
import cn.edu.seig.vibemusic.util.JwtUtil;
import cn.edu.seig.vibemusic.util.ThreadLocalUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static cn.edu.seig.vibemusic.cache.UserFavoriteListCache.ListType.SONGS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证"公共数据共享缓存、用户数据按人隔离"：
 * 一个用户的收藏状态或收藏列表不会通过缓存出现在另一个用户（或游客）的响应里。
 * <p>
 * 只启动缓存相关的 Bean，数据库访问全部 mock，不依赖 MySQL / Redis。
 * 缓存用 ConcurrentMapCacheManager：它按引用保存对象，如果业务代码直接修改了从缓存里拿到的对象，这里能暴露出来。
 */
@SpringJUnitConfig(CacheIsolationTest.Config.class)
class CacheIsolationTest {

    private static final long ALICE = 1L;
    private static final long BOB = 2L;

    @Configuration
    @EnableCaching
    @Import({MusicCatalogCache.class, FavoriteStatusHelper.class, CacheEvictor.class, JwtUtil.class,
            SongServiceImpl.class, ArtistServiceImpl.class, UserFavoriteServiceImpl.class})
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
    private UserFavoriteMapper userFavoriteMapper;
    @MockBean
    private PlaylistBindingMapper playlistBindingMapper;
    @MockBean
    private CommentMapper commentMapper;
    @MockBean
    private StyleMapper styleMapper;
    @MockBean
    private GenreMapper genreMapper;
    @MockBean
    private MinioService minioService;
    // 与 RedisConfig 中的 Bean 同名：SongServiceImpl 注入的是原始类型 RedisTemplate，靠名字区分 StringRedisTemplate
    @MockBean(name = "redisTemplate")
    private RedisTemplate<Object, Object> redisTemplate;
    @MockBean
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private ISongService songService;
    @Autowired
    private IArtistService artistService;
    @Autowired
    private IUserFavoriteService userFavoriteService;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private InMemoryUserFavoriteListCache favoriteListCache;
    @Autowired
    private JwtUtil jwtUtil;

    @BeforeEach
    void setUp() {
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
        favoriteListCache.clear();
        // 所有 token 都视为未登出
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(true);
        // alice 收藏了歌曲 1，bob 收藏了歌曲 2
        when(userFavoriteMapper.getFavoriteSongIdsByUserId(ALICE)).thenReturn(List.of(1L));
        when(userFavoriteMapper.getFavoriteSongIdsByUserId(BOB)).thenReturn(List.of(2L));
    }

    @AfterEach
    void clearLoginUser() {
        ThreadLocalUtil.remove();
    }

    @Test
    void songList_eachUserSeesOwnLikeStatus_whileSongDataIsQueriedOnce() {
        when(songMapper.getSongsWithArtist(any(), any(), any(), any()))
                .thenAnswer(invocation -> songPage(1L, 2L, 3L));
        SongDTO query = new SongDTO();
        query.setPageNum(1);
        query.setPageSize(10);

        List<SongVO> aliceResponse = songService.getAllSongs(query, loggedIn(ALICE)).getData().getItems();
        Map<Long, Integer> bob = likeStatus(songService.getAllSongs(query, loggedIn(BOB)).getData().getItems());
        Map<Long, Integer> guest = likeStatus(songService.getAllSongs(query, guest()).getData().getItems());
        // 模拟并发：alice 的响应还没序列化完，bob 和游客的请求就到了。
        // 如果业务代码直接修改了缓存里的对象，alice 已经拿到的响应会被后面的请求改掉
        Map<Long, Integer> aliceAfterOthers = likeStatus(aliceResponse);
        Map<Long, Integer> aliceAgain = likeStatus(songService.getAllSongs(query, loggedIn(ALICE)).getData().getItems());

        assertThat(aliceAfterOthers).isEqualTo(Map.of(1L, 1, 2L, 0, 3L, 0));
        assertThat(bob).isEqualTo(Map.of(1L, 0, 2L, 1, 3L, 0));
        assertThat(guest).isEqualTo(Map.of(1L, 0, 2L, 0, 3L, 0));
        assertThat(aliceAgain).isEqualTo(aliceAfterOthers);
        // 歌曲数据本身仍然只查一次数据库，其余请求都命中缓存
        verify(songMapper, times(1)).getSongsWithArtist(any(), any(), any(), any());
    }

    @Test
    void artistDetail_guestAfterAliceSeesNoLikes() {
        when(artistMapper.getArtistDetailById(7L)).thenAnswer(invocation -> {
            ArtistDetailVO artist = new ArtistDetailVO();
            artist.setArtistId(7L);
            artist.setSongs(songs(1L, 2L));
            return artist;
        });

        List<SongVO> aliceResponse = artistService.getArtistDetail(7L, loggedIn(ALICE)).getData().getSongs();
        Map<Long, Integer> guest = likeStatus(artistService.getArtistDetail(7L, guest()).getData().getSongs());

        assertThat(guest).isEqualTo(Map.of(1L, 0, 2L, 0));
        assertThat(likeStatus(aliceResponse)).isEqualTo(Map.of(1L, 1, 2L, 0));
        verify(artistMapper, times(1)).getArtistDetailById(anyLong());
    }

    @Test
    void favoriteSongList_isCachedPerUser() {
        when(userFavoriteMapper.getUserFavoriteSongIds(ALICE)).thenReturn(List.of(1L));
        when(userFavoriteMapper.getUserFavoriteSongIds(BOB)).thenReturn(List.of(2L));
        when(songMapper.getSongsByIds(eq(ALICE), any(), any(), any(), any(), any())).thenAnswer(invocation -> songPage(1L));
        when(songMapper.getSongsByIds(eq(BOB), any(), any(), any(), any(), any())).thenAnswer(invocation -> songPage(2L));
        SongDTO query = new SongDTO();
        query.setPageNum(1);
        query.setPageSize(10);

        List<Long> alice = favoriteSongIdsAs(ALICE, query);
        List<Long> bob = favoriteSongIdsAs(BOB, query);
        List<Long> aliceAgain = favoriteSongIdsAs(ALICE, query);

        assertThat(alice).containsExactly(1L);
        assertThat(bob).containsExactly(2L);
        assertThat(aliceAgain).containsExactly(1L);
        // alice 的第二次请求命中了她自己的缓存
        verify(songMapper, times(1)).getSongsByIds(eq(ALICE), any(), any(), any(), any(), any());
    }

    @Test
    void collectingSong_onlyEvictsThatUsersFavoriteList() {
        when(userFavoriteMapper.getUserFavoriteSongIds(ALICE)).thenReturn(List.of(1L));
        when(userFavoriteMapper.getUserFavoriteSongIds(BOB)).thenReturn(List.of(2L));
        when(songMapper.getSongsByIds(eq(ALICE), any(), any(), any(), any(), any())).thenAnswer(invocation -> songPage(1L));
        when(songMapper.getSongsByIds(eq(BOB), any(), any(), any(), any(), any())).thenAnswer(invocation -> songPage(2L));
        when(userFavoriteMapper.selectCount(any())).thenReturn(0L);
        SongDTO query = new SongDTO();
        query.setPageNum(1);
        query.setPageSize(10);
        favoriteSongIdsAs(ALICE, query);
        favoriteSongIdsAs(BOB, query);

        // alice 收藏了一首新歌
        when(userFavoriteMapper.getUserFavoriteSongIds(ALICE)).thenReturn(List.of(1L, 3L));
        when(songMapper.getSongsByIds(eq(ALICE), any(), any(), any(), any(), any())).thenAnswer(invocation -> songPage(1L, 3L));
        ThreadLocalUtil.set(Map.<String, Object>of(JwtClaimsConstant.USER_ID, ALICE));
        userFavoriteService.collectSong(3L);

        assertThat(favoriteListCache.isCached(SONGS, ALICE)).isFalse();
        assertThat(favoriteListCache.isCached(SONGS, BOB)).isTrue();
        assertThat(favoriteSongIdsAs(ALICE, query)).containsExactly(1L, 3L);
        assertThat(favoriteSongIdsAs(BOB, query)).containsExactly(2L);
        // alice 重新查了一次数据库，bob 仍然命中缓存
        verify(songMapper, times(2)).getSongsByIds(eq(ALICE), any(), any(), any(), any(), any());
        verify(songMapper, times(1)).getSongsByIds(eq(BOB), any(), any(), any(), any(), any());
    }

    private List<Long> favoriteSongIdsAs(long userId, SongDTO query) {
        ThreadLocalUtil.set(Map.<String, Object>of(JwtClaimsConstant.USER_ID, userId));
        PageResult<SongVO> page = userFavoriteService.getUserFavoriteSongs(query).getData();
        return page.getItems().stream().map(SongVO::getSongId).collect(Collectors.toList());
    }

    private MockHttpServletRequest loggedIn(long userId) {
        String token = jwtUtil.generateToken(Map.of(
                JwtClaimsConstant.ROLE, RoleEnum.USER.getRole(),
                JwtClaimsConstant.USER_ID, userId));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }

    private static MockHttpServletRequest guest() {
        return new MockHttpServletRequest();
    }

    private static Page<SongVO> songPage(Long... ids) {
        Page<SongVO> page = new Page<>(1, 10);
        page.setRecords(songs(ids));
        page.setTotal(ids.length);
        return page;
    }

    private static List<SongVO> songs(Long... ids) {
        return Arrays.stream(ids).map(id -> {
            SongVO song = new SongVO();
            song.setSongId(id);
            song.setSongName("song-" + id);
            return song;
        }).collect(Collectors.toCollection(ArrayList::new));
    }

    private static Map<Long, Integer> likeStatus(List<SongVO> songs) {
        return songs.stream().collect(Collectors.toMap(SongVO::getSongId, SongVO::getLikeStatus));
    }
}
