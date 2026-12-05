package cn.edu.seig.vibemusic.cache;

/**
 * 缓存区域名称。
 * <p>
 * 列表和详情分成不同的区域：分页列表在数据变化时只能整体清掉（改动可能落在任何一页，
 * 新增 / 删除还会让后面的页整体错位），详情则可以按 ID 精确删除。
 * 放在同一个区域里的话，清列表时会把所有详情一起清掉。
 */
public final class CacheNames {

    /** 歌曲分页列表（用户端 key 前缀 user:，管理端 key 前缀 admin:） */
    public static final String SONG_LIST = "songList";
    /** 歌曲详情（含评论），key = songId */
    public static final String SONG_DETAIL = "songDetail";

    /** 歌手分页列表、全部歌手名 */
    public static final String ARTIST_LIST = "artistList";
    /** 歌手详情（含歌曲列表），key = artistId */
    public static final String ARTIST_DETAIL = "artistDetail";

    /** 歌单分页列表 */
    public static final String PLAYLIST_LIST = "playlistList";
    /** 歌单详情（含歌曲和评论），key = playlistId */
    public static final String PLAYLIST_DETAIL = "playlistDetail";

    private CacheNames() {
    }
}
