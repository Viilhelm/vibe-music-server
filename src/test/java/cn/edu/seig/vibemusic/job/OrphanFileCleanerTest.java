package cn.edu.seig.vibemusic.job;

import cn.edu.seig.vibemusic.mapper.ArtistMapper;
import cn.edu.seig.vibemusic.mapper.BannerMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.mapper.UserMapper;
import cn.edu.seig.vibemusic.model.entity.Artist;
import cn.edu.seig.vibemusic.model.entity.Banner;
import cn.edu.seig.vibemusic.model.entity.Playlist;
import cn.edu.seig.vibemusic.model.entity.Song;
import cn.edu.seig.vibemusic.model.entity.User;
import cn.edu.seig.vibemusic.service.impl.MinioServiceImpl;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.ConnectException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 孤儿文件清理：只删受管目录里、足够旧、没有被任何数据引用的文件；情况不对时一个都不删。
 * MinioService 用真实实现（负责把地址换算成对象名），只 mock MinioClient 和 Mapper。
 */
class OrphanFileCleanerTest {

    private static final String BUCKET = "vibe-music-data";
    /** 库里的地址是上传时的 localhost，配置的 endpoint 是 127.0.0.1：主机对不上也要认得出 */
    private static final String STORED = "http://localhost:9000/" + BUCKET + "/";
    private static final Instant NOW = Instant.parse("2026-06-01T03:30:00Z");
    private static final Duration OLD = Duration.ofDays(3);

    private final MinioClient minioClient = mock(MinioClient.class);
    private final SongMapper songMapper = mock(SongMapper.class);
    private final ArtistMapper artistMapper = mock(ArtistMapper.class);
    private final PlaylistMapper playlistMapper = mock(PlaylistMapper.class);
    private final BannerMapper bannerMapper = mock(BannerMapper.class);
    private final UserMapper userMapper = mock(UserMapper.class);
    /** 存储桶里的文件：对象名 -> 多久之前上传的 */
    private final Map<String, Duration> bucket = new LinkedHashMap<>();
    private final List<String> listedPrefixes = new ArrayList<>();
    private OrphanFileCleaner cleaner;

    @BeforeEach
    void setUp() {
        MinioServiceImpl minioService = new MinioServiceImpl(minioClient);
        ReflectionTestUtils.setField(minioService, "bucketName", BUCKET);
        ReflectionTestUtils.setField(minioService, "endpoint", "http://127.0.0.1:9000");
        cleaner = cleaner(minioService, true);
        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenAnswer(invocation -> {
            ListObjectsArgs args = invocation.getArgument(0);
            assertThat(args.bucket()).isEqualTo(BUCKET);
            assertThat(args.recursive()).isTrue();
            listedPrefixes.add(args.prefix());
            List<Result<Item>> results = new ArrayList<>();
            bucket.forEach((name, age) -> {
                if (name.startsWith(args.prefix())) {
                    results.add(new Result<>(item(name, age)));
                }
            });
            return results;
        });
    }

    private OrphanFileCleaner cleaner(MinioServiceImpl minioService, boolean enabled) {
        return new OrphanFileCleaner(minioClient, minioService, songMapper, artistMapper, playlistMapper, bannerMapper,
                userMapper, BUCKET, Duration.ofHours(24), 0.5, enabled, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void deletesOnlyOldUnreferencedFiles_andRecognisesReferencesWhateverTheHost() throws Exception {
        songs(new Song().setCoverUrl(STORED + "songCovers/kept.jpg")
                        .setAudioUrl("http://127.0.0.1:9000/" + BUCKET + "/songs/Aaron Carter - Fool's Gold.mp3"),
                new Song().setCoverUrl("").setAudioUrl(""),
                null);  // 查出来的列全是 NULL 时 MyBatis 给的是 null
        when(artistMapper.selectList(any())).thenReturn(List.of(new Artist().setAvatar("https://cdn.example.com/minio/" + BUCKET + "/artists/a.jpg")));
        when(playlistMapper.selectList(any())).thenReturn(List.of(new Playlist().setCoverUrl(STORED + "playlists/p.jpg")));
        // 指向别的存储桶：认不出来，也保护不了同名文件
        when(bannerMapper.selectList(any())).thenReturn(List.of(new Banner().setBannerUrl("http://localhost:9000/other-bucket/banners/b.jpg")));
        // URL 编码过的地址也要算引用
        when(userMapper.selectList(any())).thenReturn(Arrays.asList(null, new User().setUserAvatar(STORED + "users/b%20c.jpg"), null));

        bucket.put("songCovers/kept.jpg", OLD);
        bucket.put("songs/Aaron Carter - Fool's Gold.mp3", OLD);
        bucket.put("artists/a.jpg", OLD);
        bucket.put("playlists/p.jpg", OLD);
        bucket.put("users/b c.jpg", OLD);
        bucket.put("songCovers/orphan.jpg", OLD);
        bucket.put("songs/orphan.mp3", OLD);
        bucket.put("banners/b.jpg", OLD);
        bucket.put("users/just-uploaded.jpg", Duration.ofMinutes(5));   // 可能刚上传、数据库还没写
        bucket.put("backups/do-not-touch.sql", OLD);                    // 不是程序上传的目录

        OrphanCleanupReport report = cleaner.cleanup(false);

        assertThat(removedObjects()).containsExactlyInAnyOrder("songCovers/orphan.jpg", "songs/orphan.mp3", "banners/b.jpg");
        assertThat(listedPrefixes).containsExactlyElementsOf(OrphanFileCleaner.MANAGED_FOLDERS);
        assertThat(report.scanned()).isEqualTo(9);
        assertThat(report.skippedRecent()).isEqualTo(1);
        assertThat(report.unrecognized()).isEqualTo(1);
        assertThat(report.orphanCount()).isEqualTo(3);
        assertThat(report.orphans()).containsExactlyInAnyOrder("songCovers/orphan.jpg", "songs/orphan.mp3", "banners/b.jpg");
        assertThat(report.deleted()).isEqualTo(3);
        assertThat(report.failed()).isZero();
        assertThat(report.aborted()).isFalse();
    }

    @Test
    void filesAreListedBeforeReferencesAreLoaded_withOnlyTheUrlColumns() {
        cleaner.cleanup(true);

        // 先列文件再查库：列完之后才写进数据库的新文件也能被看到，不会被当成孤儿
        InOrder order = inOrder(minioClient, songMapper, userMapper);
        order.verify(minioClient, times(OrphanFileCleaner.MANAGED_FOLDERS.size())).listObjects(any(ListObjectsArgs.class));
        order.verify(songMapper).selectList(any());
        order.verify(userMapper).selectList(any());

        // 歌曲表有歌词等大字段，对账时只查地址列
        assertThat(sqlSelectOf(songMapper)).isEqualTo("cover_url,audio_url");
        assertThat(sqlSelectOf(artistMapper)).isEqualTo("avatar");
        assertThat(sqlSelectOf(playlistMapper)).isEqualTo("cover_url");
        assertThat(sqlSelectOf(bannerMapper)).isEqualTo("banner_url");
        assertThat(sqlSelectOf(userMapper)).isEqualTo("user_avatar");
    }

    @Test
    void dryRun_reportsOrphansButDeletesNothing() throws Exception {
        songs(new Song().setCoverUrl(STORED + "songCovers/kept.jpg").setAudioUrl(STORED + "songs/kept.mp3"));
        bucket.put("songCovers/kept.jpg", OLD);
        bucket.put("songs/kept.mp3", OLD);
        bucket.put("songs/orphan.mp3", OLD);

        OrphanCleanupReport report = cleaner.cleanup(true);

        assertThat(report.dryRun()).isTrue();
        assertThat(report.orphans()).containsExactly("songs/orphan.mp3");
        assertThat(report.deleted()).isZero();
        verify(minioClient, never()).removeObject(any());
    }

    @Test
    void whenMostFilesLookOrphaned_nothingIsDeleted() throws Exception {
        // 例如数据库里的地址都指向了别的存储桶：几乎所有文件都像孤儿，多半是配置出了问题
        songs(new Song().setCoverUrl("http://localhost:9000/other-bucket/songCovers/a.jpg")
                .setAudioUrl("http://localhost:9000/other-bucket/songs/a.mp3"));
        when(userMapper.selectList(any())).thenReturn(List.of(new User().setUserAvatar(STORED + "users/u.jpg")));
        bucket.put("songCovers/a.jpg", OLD);
        bucket.put("songs/a.mp3", OLD);
        bucket.put("users/u.jpg", OLD);

        OrphanCleanupReport report = cleaner.cleanup(false);

        assertThat(report.aborted()).isTrue();
        assertThat(report.abortReason()).contains("放弃");
        assertThat(report.orphanCount()).isEqualTo(2);
        assertThat(report.deleted()).isZero();
        verify(minioClient, never()).removeObject(any());
    }

    @Test
    void recentFilesDoNotDiluteTheBrake() throws Exception {
        // 旧文件全都像孤儿（配置出错），再加一堆刚上传的：按全部文件算只有 3/13，但能判断的旧文件 3/3 全是孤儿，必须放弃
        songs(new Song().setCoverUrl("http://localhost:9000/other-bucket/songCovers/a.jpg"));
        bucket.put("songCovers/a.jpg", OLD);
        bucket.put("songs/a.mp3", OLD);
        bucket.put("users/u.jpg", OLD);
        for (int i = 0; i < 10; i++) {
            bucket.put("songs/new-" + i + ".mp3", Duration.ofMinutes(1));
        }

        OrphanCleanupReport report = cleaner.cleanup(false);

        assertThat(report.aborted()).isTrue();
        verify(minioClient, never()).removeObject(any());
    }

    @Test
    void justUnderTheBrake_cleansUpNormally() throws Exception {
        // 4 个旧文件里 2 个孤儿，正好一半，不算超过
        songs(new Song().setCoverUrl(STORED + "songCovers/a.jpg").setAudioUrl(STORED + "songs/a.mp3"));
        bucket.put("songCovers/a.jpg", OLD);
        bucket.put("songs/a.mp3", OLD);
        bucket.put("songs/orphan-1.mp3", OLD);
        bucket.put("songs/orphan-2.mp3", OLD);

        OrphanCleanupReport report = cleaner.cleanup(false);

        assertThat(report.aborted()).isFalse();
        assertThat(removedObjects()).containsExactly("songs/orphan-1.mp3", "songs/orphan-2.mp3");
    }

    @Test
    void oneFailedDelete_doesNotStopTheOthers() throws Exception {
        songs(new Song().setCoverUrl(STORED + "songCovers/a.jpg").setAudioUrl(STORED + "songs/a.mp3"),
                new Song().setCoverUrl(STORED + "songCovers/b.jpg").setAudioUrl(STORED + "songs/b.mp3"));
        bucket.put("songCovers/a.jpg", OLD);
        bucket.put("songs/a.mp3", OLD);
        bucket.put("songCovers/b.jpg", OLD);
        bucket.put("songs/b.mp3", OLD);
        bucket.put("songCovers/orphan-1.jpg", OLD);
        bucket.put("songCovers/orphan-2.jpg", OLD);
        doThrow(new ConnectException("Connection refused")).doNothing().when(minioClient).removeObject(any());

        OrphanCleanupReport report = cleaner.cleanup(false);

        assertThat(removedObjects()).containsExactly("songCovers/orphan-1.jpg", "songCovers/orphan-2.jpg");
        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.deleted()).isEqualTo(1);
    }

    @Test
    void ifListingFails_nothingIsDeleted() throws Exception {
        bucket.put("songs/orphan.mp3", OLD);
        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenAnswer(invocation -> {
            ListObjectsArgs args = invocation.getArgument(0);
            return args.prefix().equals("songs/")
                    ? List.of(new Result<Item>(new ConnectException("Connection reset")))
                    : List.of(new Result<>(item(args.prefix() + "orphan", OLD)));
        });

        assertThatThrownBy(() -> cleaner.cleanup(false)).isInstanceOf(IllegalStateException.class).hasMessageContaining("songs/");
        verify(minioClient, never()).removeObject(any());
    }

    @Test
    void aSecondRunWhileOneIsInProgress_isRefused() throws Exception {
        AtomicReference<OrphanCleanupReport> concurrent = new AtomicReference<>();
        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenAnswer(invocation -> {
            if (concurrent.get() == null) {
                concurrent.set(CompletableFuture.supplyAsync(() -> cleaner.cleanup(false)).get());
            }
            return List.of();
        });

        OrphanCleanupReport first = cleaner.cleanup(false);

        assertThat(first.aborted()).isFalse();
        assertThat(concurrent.get().aborted()).isTrue();
        assertThat(concurrent.get().abortReason()).contains("已经有一次清理在运行");
    }

    @Test
    void scheduledRun_logsErrorsInsteadOfThrowing_andDoesNothingWhenDisabled() {
        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenThrow(new IllegalStateException("MinIO down"));
        cleaner.scheduledCleanup();   // 不抛异常
        verify(minioClient, atLeast(1)).listObjects(any(ListObjectsArgs.class));

        MinioClient untouched = mock(MinioClient.class);
        new OrphanFileCleaner(untouched, null, songMapper, artistMapper, playlistMapper, bannerMapper, userMapper,
                BUCKET, Duration.ofHours(24), 0.5, false, Clock.systemUTC()).scheduledCleanup();
        verifyNoInteractions(untouched);
    }

    // ================================================================ 工具

    private void songs(Song... songs) {
        when(songMapper.selectList(any())).thenReturn(Arrays.asList(songs));
    }

    private static Item item(String name, Duration age) {
        Item item = mock(Item.class);
        when(item.objectName()).thenReturn(name);
        when(item.isDir()).thenReturn(false);
        when(item.lastModified()).thenReturn(ZonedDateTime.ofInstant(NOW.minus(age), ZoneOffset.UTC));
        return item;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String sqlSelectOf(com.baomidou.mybatisplus.core.mapper.BaseMapper<?> mapper) {
        ArgumentCaptor<QueryWrapper> wrapper = ArgumentCaptor.forClass(QueryWrapper.class);
        verify((com.baomidou.mybatisplus.core.mapper.BaseMapper) mapper).selectList(wrapper.capture());
        return wrapper.getValue().getSqlSelect();
    }

    private List<String> removedObjects() throws Exception {
        ArgumentCaptor<RemoveObjectArgs> removed = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(minioClient, atLeast(0)).removeObject(removed.capture());
        removed.getAllValues().forEach(args -> assertThat(args.bucket()).isEqualTo(BUCKET));
        return removed.getAllValues().stream().map(RemoveObjectArgs::object).toList();
    }
}
