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
import cn.edu.seig.vibemusic.service.MinioService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * 清理孤儿文件：MinIO 里还在、但数据库里已经没有任何记录引用的文件。
 * <p>
 * 删数据、换图片时会在事务提交后顺手删掉旧文件，但下面几种情况仍会留下孤儿文件，所以需要定期对账：
 * <ul>
 *   <li>文件先上传、数据库后写，数据库写失败时上传的文件就没人引用了</li>
 *   <li>提交后删文件时 MinIO 刚好不可用</li>
 *   <li>修复之前遗留的文件（删歌手不删歌曲文件、删用户不删头像等）</li>
 * </ul>
 * 删文件不可恢复，所以这里宁可少删也不误删：
 * <ul>
 *   <li>只看程序自己上传文件的那几个目录，存储桶里的其他东西一概不碰</li>
 *   <li>先列文件、再查数据库，列完之后才写进数据库的引用也能被看到</li>
 *   <li>太新的文件跳过（默认 24 小时），因为它可能刚上传、数据库还没来得及写</li>
 *   <li>如果大部分文件都像孤儿，多半是配置或数据出了问题（比如换了存储桶名），直接放弃，一个都不删</li>
 * </ul>
 */
@Slf4j
@Component
public class OrphanFileCleaner {

    /** 程序上传文件用到的目录，见各处 minioService.uploadFile 的第二个参数 */
    static final List<String> MANAGED_FOLDERS = List.of("songCovers/", "songs/", "artists/", "playlists/", "banners/", "users/");

    /** 报告里最多列出多少个孤儿文件名 */
    static final int MAX_LISTED = 100;

    private final MinioClient minioClient;
    private final MinioService minioService;
    private final SongMapper songMapper;
    private final ArtistMapper artistMapper;
    private final PlaylistMapper playlistMapper;
    private final BannerMapper bannerMapper;
    private final UserMapper userMapper;
    private final String bucketName;
    private final Duration minAge;
    private final double maxDeleteRatio;
    private final boolean enabled;
    private final Clock clock;
    private final ReentrantLock running = new ReentrantLock();

    @Autowired
    public OrphanFileCleaner(MinioClient minioClient, MinioService minioService,
                             SongMapper songMapper, ArtistMapper artistMapper, PlaylistMapper playlistMapper,
                             BannerMapper bannerMapper, UserMapper userMapper,
                             @Value("${minio.bucket}") String bucketName,
                             @Value("${orphan-cleanup.min-age:24h}") Duration minAge,
                             @Value("${orphan-cleanup.max-delete-ratio:0.5}") double maxDeleteRatio,
                             @Value("${orphan-cleanup.enabled:true}") boolean enabled) {
        this(minioClient, minioService, songMapper, artistMapper, playlistMapper, bannerMapper, userMapper,
                bucketName, minAge, maxDeleteRatio, enabled, Clock.systemUTC());
    }

    OrphanFileCleaner(MinioClient minioClient, MinioService minioService,
                      SongMapper songMapper, ArtistMapper artistMapper, PlaylistMapper playlistMapper,
                      BannerMapper bannerMapper, UserMapper userMapper,
                      String bucketName, Duration minAge, double maxDeleteRatio, boolean enabled, Clock clock) {
        this.minioClient = minioClient;
        this.minioService = minioService;
        this.songMapper = songMapper;
        this.artistMapper = artistMapper;
        this.playlistMapper = playlistMapper;
        this.bannerMapper = bannerMapper;
        this.userMapper = userMapper;
        this.bucketName = bucketName;
        this.minAge = minAge;
        this.maxDeleteRatio = maxDeleteRatio;
        this.enabled = enabled;
        this.clock = clock;
    }

    /** 定时清理，默认每天凌晨 3:30。出错只记日志，不影响下一次 */
    @Scheduled(cron = "${orphan-cleanup.cron:0 30 3 * * *}")
    public void scheduledCleanup() {
        if (!enabled) {
            return;
        }
        try {
            cleanup(false);
        } catch (Exception e) {
            log.error("孤儿文件清理失败，这次一个都没删", e);
        }
    }

    /**
     * 找出并删除孤儿文件
     *
     * @param dryRun true 时只找不删
     */
    public OrphanCleanupReport cleanup(boolean dryRun) {
        if (!running.tryLock()) {
            return OrphanCleanupReport.aborted(dryRun, "已经有一次清理在运行");
        }
        try {
            return doCleanup(dryRun);
        } finally {
            running.unlock();
        }
    }

    private OrphanCleanupReport doCleanup(boolean dryRun) {
        // 1. 先列文件，再查引用：列完之后才写进数据库的文件也会被算作有引用
        List<Item> objects = listManagedObjects();
        References references = loadReferences();
        Set<String> referenced = references.objectNames();

        Instant cutoff = clock.instant().minus(minAge);
        int skippedRecent = 0;
        List<String> orphans = new ArrayList<>();
        for (Item item : objects) {
            if (referenced.contains(item.objectName())) {
                continue;
            }
            // 拿不到修改时间的也当成新文件跳过
            if (item.lastModified() == null || item.lastModified().toInstant().isAfter(cutoff)) {
                skippedRecent++;
                continue;
            }
            orphans.add(item.objectName());
        }

        // 2. 孤儿占比太高说明多半是配置或数据出了问题，一个都不删
        int judged = objects.size() - skippedRecent;
        if (!orphans.isEmpty() && orphans.size() > maxDeleteRatio * judged) {
            String reason = String.format("%d 个文件里有 %d 个没有被引用，超过了 %.0f%% 的上限，怀疑是配置或数据出了问题，放弃清理",
                    judged, orphans.size(), maxDeleteRatio * 100);
            log.warn("孤儿文件清理：{}", reason);
            return report(dryRun, objects, references, skippedRecent, orphans, 0, 0, true, reason);
        }

        // 3. 逐个删除，一个失败不影响其他的
        int deleted = 0;
        int failed = 0;
        if (!dryRun) {
            for (String objectName : orphans) {
                try {
                    minioClient.removeObject(RemoveObjectArgs.builder().bucket(bucketName).object(objectName).build());
                    deleted++;
                } catch (Exception e) {
                    failed++;
                    log.warn("孤儿文件删除失败，下次再试：{}", objectName, e);
                }
            }
        }
        if (references.unrecognized() > 0) {
            log.warn("孤儿文件清理：数据库里有 {} 个地址认不出是本存储桶（{}）的文件", references.unrecognized(), bucketName);
        }
        log.info("孤儿文件清理{}：扫描 {} 个，引用 {} 个，太新跳过 {} 个，孤儿 {} 个，删除 {} 个，失败 {} 个",
                dryRun ? "（只找不删）" : "", objects.size(), referenced.size(), skippedRecent, orphans.size(), deleted, failed);
        return report(dryRun, objects, references, skippedRecent, orphans, deleted, failed, false, null);
    }

    private OrphanCleanupReport report(boolean dryRun, List<Item> objects, References references, int skippedRecent,
                                       List<String> orphans, int deleted, int failed, boolean aborted, String reason) {
        List<String> listed = orphans.size() > MAX_LISTED ? orphans.subList(0, MAX_LISTED) : orphans;
        return new OrphanCleanupReport(dryRun, objects.size(), references.objectNames().size(), references.unrecognized(),
                skippedRecent, orphans.size(), List.copyOf(listed), deleted, failed, aborted, reason);
    }

    /** 受管目录下的所有文件；列不出来就抛异常，这次清理整个放弃 */
    private List<Item> listManagedObjects() {
        List<Item> objects = new ArrayList<>();
        for (String folder : MANAGED_FOLDERS) {
            Iterable<Result<Item>> results = minioClient.listObjects(
                    ListObjectsArgs.builder().bucket(bucketName).prefix(folder).recursive(true).build());
            for (Result<Item> result : results) {
                try {
                    Item item = result.get();
                    if (!item.isDir()) {
                        objects.add(item);
                    }
                } catch (Exception e) {
                    throw new IllegalStateException("列出 MinIO 文件失败：" + folder, e);
                }
            }
        }
        return objects;
    }

    /** 数据库里引用到的本存储桶文件，以及认不出的地址数 */
    private record References(Set<String> objectNames, int unrecognized) {
    }

    /**
     * 查出数据库里所有文件地址并换算成对象名。只查地址列，不加载整行。
     * 注意：查出来的列全是 NULL 时（比如没有头像的用户），MyBatis 在列表里放的是 null 而不是空对象，要跳过
     */
    private References loadReferences() {
        List<String> urls = new ArrayList<>();
        nonNull(songMapper.selectList(new QueryWrapper<Song>().select("cover_url", "audio_url")))
                .forEach(song -> {
                    urls.add(song.getCoverUrl());
                    urls.add(song.getAudioUrl());
                });
        nonNull(artistMapper.selectList(new QueryWrapper<Artist>().select("avatar"))).forEach(a -> urls.add(a.getAvatar()));
        nonNull(playlistMapper.selectList(new QueryWrapper<Playlist>().select("cover_url"))).forEach(p -> urls.add(p.getCoverUrl()));
        nonNull(bannerMapper.selectList(new QueryWrapper<Banner>().select("banner_url"))).forEach(b -> urls.add(b.getBannerUrl()));
        nonNull(userMapper.selectList(new QueryWrapper<User>().select("user_avatar"))).forEach(u -> urls.add(u.getUserAvatar()));

        Set<String> names = new HashSet<>();
        int unrecognized = 0;
        for (String url : urls) {
            if (!StringUtils.hasText(url)) {
                continue;
            }
            String name = minioService.objectNameOf(url);
            if (name == null) {
                unrecognized++;
                continue;
            }
            names.add(name);
            // 地址可能是 URL 编码过的（空格写成 %20），解码后的名字也算被引用：多保护一个文件没有坏处
            String decoded = urlDecoded(name);
            if (decoded != null) {
                names.add(decoded);
            }
        }
        return new References(names, unrecognized);
    }

    private static <T> Stream<T> nonNull(List<T> rows) {
        return rows.stream().filter(Objects::nonNull);
    }

    private static String urlDecoded(String name) {
        if (name.indexOf('%') < 0) {
            return null;
        }
        try {
            return UriUtils.decode(name, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
