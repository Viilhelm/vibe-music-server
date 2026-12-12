package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.cache.CacheEvictor;
import cn.edu.seig.vibemusic.cache.InMemoryUserFavoriteListCache;
import cn.edu.seig.vibemusic.cache.MusicCatalogCache;
import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.mapper.ArtistMapper;
import cn.edu.seig.vibemusic.mapper.BannerMapper;
import cn.edu.seig.vibemusic.mapper.CommentMapper;
import cn.edu.seig.vibemusic.mapper.GenreMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistBindingMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.mapper.StyleMapper;
import cn.edu.seig.vibemusic.mapper.UserFavoriteMapper;
import cn.edu.seig.vibemusic.mapper.UserMapper;
import cn.edu.seig.vibemusic.model.dto.SongAddDTO;
import cn.edu.seig.vibemusic.model.dto.SongUpdateDTO;
import cn.edu.seig.vibemusic.model.entity.Artist;
import cn.edu.seig.vibemusic.model.entity.Banner;
import cn.edu.seig.vibemusic.model.entity.Comment;
import cn.edu.seig.vibemusic.model.entity.Genre;
import cn.edu.seig.vibemusic.model.entity.Playlist;
import cn.edu.seig.vibemusic.model.entity.PlaylistBinding;
import cn.edu.seig.vibemusic.model.entity.Song;
import cn.edu.seig.vibemusic.model.entity.Style;
import cn.edu.seig.vibemusic.model.entity.User;
import cn.edu.seig.vibemusic.model.entity.UserFavorite;
import cn.edu.seig.vibemusic.result.Result;
import cn.edu.seig.vibemusic.service.EmailService;
import cn.edu.seig.vibemusic.service.IArtistService;
import cn.edu.seig.vibemusic.service.IBannerService;
import cn.edu.seig.vibemusic.service.IPlaylistService;
import cn.edu.seig.vibemusic.service.ISongService;
import cn.edu.seig.vibemusic.service.IUserService;
import cn.edu.seig.vibemusic.service.MinioService;
import cn.edu.seig.vibemusic.util.JwtUtil;
import cn.edu.seig.vibemusic.util.ThreadLocalUtil;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.ConnectException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 写操作的一致性：
 * <ul>
 *   <li>多步写入（歌曲 + 风格映射）在一个事务里，中途失败整体回滚；</li>
 *   <li>MinIO 文件在数据库改完（事务提交）之后才删：库没改成功文件就不能动，文件删失败也不能让已经成功的库操作报错。</li>
 * </ul>
 * 数据库全部 mock，事务由一个只记录 begin/commit/rollback 的事务管理器驱动；
 * MinioService 用真实实现，只 mock 底层 MinioClient，以便看到真正发出的删除请求和它相对数据库写入的顺序。
 */
@SpringJUnitConfig(TransactionalWriteTest.Config.class)
@TestPropertySource(properties = {"minio.endpoint=http://minio:9000", "minio.bucket=vibe-music"})
class TransactionalWriteTest {

    private static final String FILES = "http://minio:9000/vibe-music/";
    private static final long ALICE = 1L;
    private static final long BOB = 2L;

    @Configuration
    @EnableTransactionManagement
    @Import({MusicCatalogCache.class, FavoriteStatusHelper.class, CacheEvictor.class, MinioServiceImpl.class, JwtUtil.class,
            SongServiceImpl.class, ArtistServiceImpl.class, PlaylistServiceImpl.class, BannerServiceImpl.class,
            UserServiceImpl.class})
    static class Config {
        @Bean
        RecordingTransactionManager transactionManager() {
            return new RecordingTransactionManager();
        }

        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }

        @Bean
        InMemoryUserFavoriteListCache userFavoriteListCache() {
            return new InMemoryUserFavoriteListCache();
        }
    }

    /** 不连数据库的事务管理器：照常驱动事务同步（afterCommit 回调），只记录发生了什么 */
    static class RecordingTransactionManager extends AbstractPlatformTransactionManager {
        final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            events.add("begin");
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            events.add("commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            events.add("rollback");
        }
    }

    @MockBean
    private MinioClient minioClient;
    @MockBean
    private SongMapper songMapper;
    @MockBean
    private GenreMapper genreMapper;
    @MockBean
    private StyleMapper styleMapper;
    @MockBean
    private ArtistMapper artistMapper;
    @MockBean
    private PlaylistMapper playlistMapper;
    @MockBean
    private BannerMapper bannerMapper;
    @MockBean
    private UserMapper userMapper;
    @MockBean
    private PlaylistBindingMapper playlistBindingMapper;
    @MockBean
    private UserFavoriteMapper userFavoriteMapper;
    @MockBean
    private CommentMapper commentMapper;
    @MockBean
    private EmailService emailService;
    @MockBean(name = "redisTemplate")
    private RedisTemplate<Object, Object> redisTemplate;
    @MockBean
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private RecordingTransactionManager transactionManager;
    @Autowired
    private MinioService minioService;
    @Autowired
    private ISongService songService;
    @Autowired
    private IArtistService artistService;
    @Autowired
    private IPlaylistService playlistService;
    @Autowired
    private IBannerService bannerService;
    @Autowired
    private IUserService userService;

    /** CacheEvictor 用 LambdaQueryWrapper 查关联数据，需要 MyBatis-Plus 的实体元数据（正常由 Spring Boot 启动时初始化） */
    @BeforeAll
    static void initEntityMetadata() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        for (Class<?> entity : List.of(Song.class, PlaylistBinding.class, UserFavorite.class, Comment.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    @BeforeEach
    void setUp() {
        transactionManager.events.clear();
        ThreadLocalUtil.set(Map.<String, Object>of(JwtClaimsConstant.USER_ID, ALICE));
    }

    @AfterEach
    void tearDown() {
        ThreadLocalUtil.remove();
    }

    // ================================================================ 多步写入：要么全成，要么全不成

    @Test
    void updateSong_failingHalfway_rollsBackTheWholeUpdate() {
        when(songMapper.selectById(1L)).thenReturn(new Song().setSongId(1L).setArtistId(7L));
        when(songMapper.updateById(any(Song.class))).thenReturn(1);
        twoStylesWhereTheSecondInsertFails();

        assertThatThrownBy(() -> songService.updateSong(updateDto()))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 改名、删旧风格、插第一个新风格都已执行，第二个失败 -> 整个事务回滚
        verify(songMapper).updateById(any(Song.class));
        verify(genreMapper, times(2)).insert(any(Genre.class));
        assertThat(transactionManager.events).containsExactly("begin", "rollback");
    }

    @Test
    void addSong_failingHalfway_rollsBackTheInsertedSong() {
        songInsertGetsId(42L);
        twoStylesWhereTheSecondInsertFails();

        assertThatThrownBy(() -> songService.addSong(addDto()))
                .isInstanceOf(DataIntegrityViolationException.class);

        verify(songMapper).insert(any(Song.class));
        assertThat(transactionManager.events).containsExactly("begin", "rollback");
    }

    @Test
    void addSong_linksStylesToTheGeneratedId_inOneCommittedTransaction() {
        songInsertGetsId(42L);
        when(styleMapper.selectList(any())).thenReturn(List.of(new Style().setStyleId(1L), new Style().setStyleId(2L)));
        when(genreMapper.insert(any(Genre.class))).thenReturn(1);

        assertThat(songService.addSong(addDto()).getCode()).isZero();

        ArgumentCaptor<Genre> genres = ArgumentCaptor.forClass(Genre.class);
        verify(genreMapper, times(2)).insert(genres.capture());
        assertThat(genres.getAllValues()).extracting(Genre::getSongId).containsOnly(42L);
        // 不再按 歌手+歌名+专辑 反查刚插入的歌（并发添加同名歌曲时可能把风格挂到另一条上）
        verify(songMapper, never()).selectOne(any());
        assertThat(transactionManager.events).containsExactly("begin", "commit");
    }

    // ================================================================ 删除：库删掉之后才删文件

    @Test
    void deleteSong_removesFilesOnlyAfterTheRowIsDeleted() throws Exception {
        when(songMapper.selectById(1L)).thenReturn(song(1L, "songCovers/a.jpg", "songs/a.mp3"));
        when(songMapper.deleteById(1L)).thenReturn(1);

        assertThat(songService.deleteSong(1L).getCode()).isZero();

        InOrder order = inOrder(songMapper, minioClient);
        order.verify(songMapper).deleteById(1L);
        order.verify(minioClient, times(2)).removeObject(any());
        assertThat(removedObjects()).containsExactly("songCovers/a.jpg", "songs/a.mp3");
    }

    @Test
    void deleteSong_succeedsEvenWhenMinioIsDown() throws Exception {
        when(songMapper.selectById(1L)).thenReturn(song(1L, "songCovers/a.jpg", "songs/a.mp3"));
        when(songMapper.deleteById(1L)).thenReturn(1);
        doThrow(new ConnectException("Connection refused")).when(minioClient).removeObject(any());

        Result result = songService.deleteSong(1L);

        // 文件删不掉只会留下孤儿文件；删歌本身成功，而且第一个文件失败不影响尝试删第二个
        assertThat(result.getCode()).isZero();
        verify(minioClient, times(2)).removeObject(any());
    }

    @Test
    void deleteSong_keepsFilesWhenTheDatabaseDeleteFails() {
        when(songMapper.selectById(1L)).thenReturn(song(1L, "songCovers/a.jpg", "songs/a.mp3"));
        when(songMapper.deleteById(1L)).thenReturn(0);

        assertThat(songService.deleteSong(1L).getCode()).isEqualTo(1);
        verifyNoInteractions(minioClient);
    }

    @Test
    void deleteSong_keepsFilesWhenTheDatabaseIsDown() {
        when(songMapper.selectById(1L)).thenReturn(song(1L, "songCovers/a.jpg", "songs/a.mp3"));
        when(songMapper.deleteById(1L)).thenThrow(new DataAccessResourceFailureException("database down"));

        assertThatThrownBy(() -> songService.deleteSong(1L)).isInstanceOf(DataAccessResourceFailureException.class);
        verifyNoInteractions(minioClient);
    }

    @Test
    void deleteSongs_removesEveryFileAfterTheRowsAreDeleted_skippingEmptyUrls() throws Exception {
        when(songMapper.selectByIds(any())).thenReturn(List.of(
                song(1L, "songCovers/a.jpg", "songs/a.mp3"), song(2L, null, ""), song(3L, "songCovers/c.jpg", null)));
        when(songMapper.deleteByIds(any())).thenReturn(3);

        songService.deleteSongs(List.of(1L, 2L, 3L));

        InOrder order = inOrder(songMapper, minioClient);
        order.verify(songMapper).deleteByIds(any());
        order.verify(minioClient, times(3)).removeObject(any());
        assertThat(removedObjects()).containsExactly("songCovers/a.jpg", "songs/a.mp3", "songCovers/c.jpg");
    }

    @Test
    void deleteArtist_and_deleteArtists_removeAvatarsAfterTheRows() throws Exception {
        when(artistMapper.selectById(7L)).thenReturn(new Artist().setArtistId(7L).setAvatar(FILES + "artists/7.jpg"));
        when(artistMapper.deleteById(7L)).thenReturn(1);
        when(artistMapper.selectByIds(any())).thenReturn(List.of(new Artist().setArtistId(8L).setAvatar(FILES + "artists/8.jpg")));
        when(artistMapper.deleteByIds(any())).thenReturn(1);

        artistService.deleteArtist(7L);
        artistService.deleteArtists(List.of(8L));

        InOrder order = inOrder(artistMapper, minioClient);
        order.verify(artistMapper).deleteById(7L);
        order.verify(minioClient).removeObject(any());
        order.verify(artistMapper).deleteByIds(any());
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly("artists/7.jpg", "artists/8.jpg");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteArtist_alsoRemovesTheFilesOfTheSongsDeletedWithIt() throws Exception {
        // 外键级联：歌手删掉，他的歌也没了；以前歌曲的封面和音频会一直留在 MinIO 里
        when(artistMapper.selectById(7L)).thenReturn(new Artist().setArtistId(7L).setAvatar(FILES + "artists/7.jpg"));
        when(artistMapper.deleteById(7L)).thenReturn(1);
        // 封面和音频都是 NULL 的歌，MyBatis 只查这两列时返回的是 null
        when(songMapper.selectList(any(QueryWrapper.class))).thenReturn(Arrays.asList(
                song(1L, "songCovers/a.jpg", "songs/a.mp3"), null, song(2L, null, "songs/b.mp3")));

        assertThat(artistService.deleteArtist(7L).getCode()).isZero();

        InOrder order = inOrder(songMapper, artistMapper, minioClient);
        ArgumentCaptor<QueryWrapper> songQuery = ArgumentCaptor.forClass(QueryWrapper.class);
        order.verify(songMapper).selectList(songQuery.capture());
        order.verify(artistMapper).deleteById(7L);
        order.verify(minioClient, times(4)).removeObject(any());
        assertThat(songQuery.getValue().getSqlSelect()).isEqualTo("cover_url,audio_url");  // 只查地址，不查歌词
        assertThat(removedObjects()).containsExactlyInAnyOrder("songCovers/a.jpg", "songs/a.mp3", "songs/b.mp3", "artists/7.jpg");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteArtists_alsoRemovesTheFilesOfTheirSongs() throws Exception {
        when(artistMapper.selectByIds(any())).thenReturn(List.of(
                new Artist().setArtistId(7L).setAvatar(FILES + "artists/7.jpg"), new Artist().setArtistId(8L).setAvatar(null)));
        when(artistMapper.deleteByIds(any())).thenReturn(2);
        when(songMapper.selectList(any(QueryWrapper.class))).thenReturn(List.of(
                song(1L, "songCovers/a.jpg", "songs/a.mp3"), song(3L, "songCovers/c.jpg", "songs/c.mp3")));

        artistService.deleteArtists(List.of(7L, 8L));

        InOrder order = inOrder(artistMapper, minioClient);
        order.verify(artistMapper).deleteByIds(any());
        order.verify(minioClient, times(5)).removeObject(any());
        assertThat(removedObjects()).containsExactlyInAnyOrder(
                "songCovers/a.jpg", "songs/a.mp3", "songCovers/c.jpg", "songs/c.mp3", "artists/7.jpg");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteArtist_keepsAllFilesWhenTheDeleteFails() {
        when(artistMapper.selectById(7L)).thenReturn(new Artist().setArtistId(7L).setAvatar(FILES + "artists/7.jpg"));
        when(artistMapper.deleteById(7L)).thenReturn(0);
        when(songMapper.selectList(any(QueryWrapper.class))).thenReturn(List.of(song(1L, "songCovers/a.jpg", "songs/a.mp3")));

        assertThat(artistService.deleteArtist(7L).getCode()).isEqualTo(1);
        verifyNoInteractions(minioClient);
    }

    @Test
    void adminDeleteUser_removesTheAvatarAfterTheRow() throws Exception {
        // 以前管理员删用户不删头像（用户自己注销会删）
        when(userMapper.selectById(BOB)).thenReturn(new User().setUserId(BOB).setUserAvatar(FILES + "users/bob.jpg"));
        when(userMapper.deleteById(BOB)).thenReturn(1);

        assertThat(userService.deleteUser(BOB).getCode()).isZero();

        InOrder order = inOrder(userMapper, minioClient);
        order.verify(userMapper).deleteById(BOB);
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly("users/bob.jpg");
    }

    @Test
    void adminDeleteUsers_removesEveryAvatarAfterTheRows() throws Exception {
        when(userMapper.selectByIds(any())).thenReturn(List.of(
                new User().setUserId(BOB).setUserAvatar(FILES + "users/bob.jpg"), new User().setUserId(ALICE).setUserAvatar(null)));
        when(userMapper.deleteByIds(any())).thenReturn(2);

        assertThat(userService.deleteUsers(List.of(BOB, ALICE)).getCode()).isZero();

        InOrder order = inOrder(userMapper, minioClient);
        order.verify(userMapper).deleteByIds(any());
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly("users/bob.jpg");
    }

    @Test
    void adminDeleteUser_keepsTheAvatarWhenTheUserIsMissingOrTheDeleteFails() {
        when(userMapper.selectById(BOB)).thenReturn(new User().setUserId(BOB).setUserAvatar(FILES + "users/bob.jpg"));
        when(userMapper.deleteById(BOB)).thenReturn(0);
        when(userMapper.deleteByIds(any())).thenReturn(0);

        assertThat(userService.deleteUser(BOB).getCode()).isEqualTo(1);
        assertThat(userService.deleteUser(404L).getCode()).isEqualTo(1);
        assertThat(userService.deleteUsers(List.of(BOB)).getCode()).isEqualTo(1);
        verifyNoInteractions(minioClient);
    }

    @Test
    void deletePlaylist_and_deletePlaylists_removeCoversAfterTheRows() throws Exception {
        when(playlistMapper.selectById(5L)).thenReturn(new Playlist().setPlaylistId(5L).setCoverUrl(FILES + "playlists/5.jpg"));
        when(playlistMapper.deleteById(5L)).thenReturn(1);
        when(playlistMapper.selectBatchIds(any())).thenReturn(List.of(new Playlist().setPlaylistId(6L).setCoverUrl(FILES + "playlists/6.jpg")));
        when(playlistMapper.deleteBatchIds(any())).thenReturn(1);

        playlistService.deletePlaylist(5L);
        playlistService.deletePlaylists(List.of(6L));

        InOrder order = inOrder(playlistMapper, minioClient);
        order.verify(playlistMapper).deleteById(5L);
        order.verify(minioClient).removeObject(any());
        order.verify(playlistMapper).deleteBatchIds(any());
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly("playlists/5.jpg", "playlists/6.jpg");
    }

    @Test
    void deleteBanner_and_deleteBanners_removeImagesAfterTheRows() throws Exception {
        when(bannerMapper.selectById(3L)).thenReturn(new Banner().setBannerId(3L).setBannerUrl(FILES + "banners/3.jpg"));
        when(bannerMapper.deleteById(3L)).thenReturn(1);
        when(bannerMapper.selectByIds(any())).thenReturn(List.of(new Banner().setBannerId(4L).setBannerUrl(FILES + "banners/4.jpg")));
        when(bannerMapper.deleteByIds(any())).thenReturn(1);

        bannerService.deleteBanner(3L);
        bannerService.deleteBanners(List.of(4L));

        InOrder order = inOrder(bannerMapper, minioClient);
        order.verify(bannerMapper).deleteById(3L);
        order.verify(minioClient).removeObject(any());
        order.verify(bannerMapper).deleteByIds(any());
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly("banners/3.jpg", "banners/4.jpg");
    }

    @Test
    void deleteAccount_removesTheAvatarAfterTheUserRow() throws Exception {
        when(userMapper.selectById(ALICE)).thenReturn(new User().setUserId(ALICE).setUserAvatar(FILES + "users/alice.jpg"));
        when(userMapper.deleteById(ALICE)).thenReturn(1);

        assertThat(userService.deleteAccount().getCode()).isZero();

        InOrder order = inOrder(userMapper, minioClient);
        order.verify(userMapper).deleteById(ALICE);
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly("users/alice.jpg");
    }

    @Test
    void deleteAccount_keepsTheAvatarWhenTheDeleteFails() {
        when(userMapper.selectById(ALICE)).thenReturn(new User().setUserId(ALICE).setUserAvatar(FILES + "users/alice.jpg"));
        when(userMapper.deleteById(ALICE)).thenReturn(0);

        assertThat(userService.deleteAccount().getCode()).isEqualTo(1);
        verifyNoInteractions(minioClient);
    }

    // ================================================================ 换文件：新地址落库之后才删旧文件

    @Test
    void updateSongCover_removesTheOldCoverOnlyAfterTheRowPointsToTheNewOne() throws Exception {
        when(songMapper.selectById(1L)).thenReturn(song(1L, "songCovers/old.jpg", null));
        when(songMapper.updateById(any(Song.class))).thenReturn(1);

        songService.updateSongCover(1L, FILES + "songCovers/new.jpg");

        InOrder order = inOrder(songMapper, minioClient);
        order.verify(songMapper).updateById(any(Song.class));
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly("songCovers/old.jpg");
    }

    @Test
    void updateSongCover_keepsTheOldCoverWhenTheUpdateFails() {
        when(songMapper.selectById(1L)).thenReturn(song(1L, "songCovers/old.jpg", null));
        when(songMapper.updateById(any(Song.class))).thenReturn(0);

        assertThat(songService.updateSongCover(1L, FILES + "songCovers/new.jpg").getCode()).isEqualTo(1);
        verifyNoInteractions(minioClient);
    }

    @Test
    void updatingTheFileOfSomethingThatDoesNotExist_isAnErrorResult_notANullPointer() {
        assertThat(songService.updateSongCover(404L, FILES + "x.jpg").getCode()).isEqualTo(1);
        assertThat(songService.updateSongAudio(404L, FILES + "x.mp3", "3:00").getCode()).isEqualTo(1);
        assertThat(artistService.updateArtistAvatar(404L, FILES + "x.jpg").getCode()).isEqualTo(1);
        assertThat(playlistService.updatePlaylistCover(404L, FILES + "x.jpg").getCode()).isEqualTo(1);
        assertThat(bannerService.updateBanner(404L, FILES + "x.jpg").getCode()).isEqualTo(1);
        verifyNoInteractions(minioClient);
    }

    @Test
    void everyFileReplacement_removesTheOldFileAfterTheUpdate() throws Exception {
        when(songMapper.selectById(1L)).thenReturn(song(1L, null, "songs/old.mp3"));
        when(songMapper.updateById(any(Song.class))).thenReturn(1);
        when(artistMapper.selectById(7L)).thenReturn(new Artist().setArtistId(7L).setAvatar(FILES + "artists/old.jpg"));
        when(artistMapper.updateById(any(Artist.class))).thenReturn(1);
        when(playlistMapper.selectById(5L)).thenReturn(new Playlist().setPlaylistId(5L).setCoverUrl(FILES + "playlists/old.jpg"));
        when(playlistMapper.updateById(any(Playlist.class))).thenReturn(1);
        when(bannerMapper.selectById(3L)).thenReturn(new Banner().setBannerId(3L).setBannerUrl(FILES + "banners/old.jpg"));
        when(bannerMapper.updateById(any(Banner.class))).thenReturn(1);
        when(userMapper.selectById(ALICE)).thenReturn(new User().setUserId(ALICE).setUserAvatar(FILES + "users/old.jpg"));
        when(userMapper.update(any(User.class), any())).thenReturn(1);

        songService.updateSongAudio(1L, FILES + "songs/new.mp3", "3:00");
        artistService.updateArtistAvatar(7L, FILES + "artists/new.jpg");
        playlistService.updatePlaylistCover(5L, FILES + "playlists/new.jpg");
        bannerService.updateBanner(3L, FILES + "banners/new.jpg");
        userService.updateUserAvatar(FILES + "users/new.jpg");

        InOrder order = inOrder(songMapper, artistMapper, playlistMapper, bannerMapper, userMapper, minioClient);
        order.verify(songMapper).updateById(any(Song.class));
        order.verify(minioClient).removeObject(any());
        order.verify(artistMapper).updateById(any(Artist.class));
        order.verify(minioClient).removeObject(any());
        order.verify(playlistMapper).updateById(any(Playlist.class));
        order.verify(minioClient).removeObject(any());
        order.verify(bannerMapper).updateById(any(Banner.class));
        order.verify(minioClient).removeObject(any());
        order.verify(userMapper).update(any(User.class), any());
        order.verify(minioClient).removeObject(any());
        assertThat(removedObjects()).containsExactly(
                "songs/old.mp3", "artists/old.jpg", "playlists/old.jpg", "banners/old.jpg", "users/old.jpg");
    }

    // ================================================================ 在外层事务里调用时，文件等外层提交

    @Test
    void insideATransaction_filesAreRemovedOnCommit_andKeptOnRollback() throws Exception {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        when(songMapper.selectById(1L)).thenReturn(song(1L, "songCovers/a.jpg", null));
        when(songMapper.deleteById(1L)).thenReturn(1);

        // 回滚：数据库里的歌还在，文件也必须还在
        tx.executeWithoutResult(status -> {
            songService.deleteSong(1L);
            status.setRollbackOnly();
        });
        verifyNoInteractions(minioClient);

        // 提交：提交之前不删，提交之后才删
        tx.executeWithoutResult(status -> {
            minioService.deleteFilesAfterCommit(Arrays.asList(FILES + "songCovers/a.jpg", null, ""));
            verifyNoInteractions(minioClient);
        });
        assertThat(removedObjects()).containsExactly("songCovers/a.jpg");
    }

    // ================================================================ 工具

    private static Song song(long id, String cover, String audio) {
        return new Song().setSongId(id).setArtistId(7L)
                .setCoverUrl(cover == null || cover.isEmpty() ? cover : FILES + cover)
                .setAudioUrl(audio == null || audio.isEmpty() ? audio : FILES + audio);
    }

    private void songInsertGetsId(long id) {
        when(songMapper.insert(any(Song.class))).thenAnswer(invocation -> {
            invocation.<Song>getArgument(0).setSongId(id);
            return 1;
        });
    }

    /** 两个风格，插第二个风格映射时数据库报错（相当于请求在中途失败） */
    private void twoStylesWhereTheSecondInsertFails() {
        when(styleMapper.selectList(any())).thenReturn(List.of(new Style().setStyleId(1L), new Style().setStyleId(2L)));
        when(genreMapper.insert(any(Genre.class)))
                .thenReturn(1)
                .thenThrow(new DataIntegrityViolationException("injected failure"));
    }

    private static SongUpdateDTO updateDto() {
        SongUpdateDTO dto = new SongUpdateDTO();
        dto.setSongId(1L);
        dto.setArtistId(7L);
        dto.setSongName("renamed");
        dto.setStyle("A,X");
        return dto;
    }

    private static SongAddDTO addDto() {
        SongAddDTO dto = new SongAddDTO();
        dto.setArtistId(7L);
        dto.setSongName("new song");
        dto.setAlbum("album");
        dto.setStyle("A,X");
        return dto;
    }

    private List<String> removedObjects() throws Exception {
        ArgumentCaptor<RemoveObjectArgs> removed = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(minioClient, atLeast(0)).removeObject(removed.capture());
        return removed.getAllValues().stream().map(RemoveObjectArgs::object).toList();
    }
}
