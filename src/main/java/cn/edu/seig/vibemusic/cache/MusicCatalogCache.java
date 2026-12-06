package cn.edu.seig.vibemusic.cache;

import cn.edu.seig.vibemusic.mapper.ArtistMapper;
import cn.edu.seig.vibemusic.mapper.CommentMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.model.dto.SongDTO;
import cn.edu.seig.vibemusic.model.vo.ArtistDetailVO;
import cn.edu.seig.vibemusic.model.vo.CommentVO;
import cn.edu.seig.vibemusic.model.vo.PlaylistDetailVO;
import cn.edu.seig.vibemusic.model.vo.SongDetailVO;
import cn.edu.seig.vibemusic.model.vo.SongVO;
import cn.edu.seig.vibemusic.result.PageResult;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 歌曲、歌手、歌单的公共数据缓存。
 * <p>
 * 这里缓存的内容对所有用户都相同，<b>不能包含任何与当前用户有关的字段</b>（例如收藏状态 likeStatus）。
 * 收藏状态由 {@code FavoriteStatusHelper} 在读取缓存之后按当前用户单独计算。
 * <p>
 * 单独成类是因为 {@code @Cacheable} 基于 Spring 代理实现，同一个类里的方法互相调用不会经过缓存。
 * <p>
 * 列表和详情放在不同的缓存区域（见 {@link CacheNames}），失效规则集中在 {@link CacheEvictor}：
 * 详情按 ID 精确失效，列表在数据变化时整体失效。
 */
@Component
public class MusicCatalogCache {

    @Autowired
    private SongMapper songMapper;
    @Autowired
    private ArtistMapper artistMapper;
    @Autowired
    private PlaylistMapper playlistMapper;
    @Autowired
    private CommentMapper commentMapper;

    /**
     * 分页查询歌曲列表（不含收藏状态）
     */
    @Cacheable(cacheNames = CacheNames.SONG_LIST,
            key = "'user:' + #songDTO.pageNum + '-' + #songDTO.pageSize + '-' + #songDTO.songName + '-' + #songDTO.artistName + '-' + #songDTO.album")
    public PageResult<SongVO> getSongPage(SongDTO songDTO) {
        Page<SongVO> page = new Page<>(songDTO.getPageNum(), songDTO.getPageSize());
        IPage<SongVO> songPage = songMapper.getSongsWithArtist(page, songDTO.getSongName(), songDTO.getArtistName(), songDTO.getAlbum());
        return new PageResult<>(songPage.getTotal(), songPage.getRecords());
    }

    /**
     * 歌曲详情（不含收藏状态和评论），歌曲不存在时返回 null
     */
    @Cacheable(cacheNames = CacheNames.SONG_DETAIL, key = "#songId")
    public SongDetailVO getSongDetail(Long songId) {
        return songMapper.getSongDetailById(songId);
    }

    /**
     * 歌手详情及其歌曲（不含收藏状态），歌手不存在时返回 null
     */
    @Cacheable(cacheNames = CacheNames.ARTIST_DETAIL, key = "#artistId")
    public ArtistDetailVO getArtistDetail(Long artistId) {
        return artistMapper.getArtistDetailById(artistId);
    }

    /**
     * 歌单详情及其歌曲（不含收藏状态和评论），歌单不存在时返回 null
     */
    @Cacheable(cacheNames = CacheNames.PLAYLIST_DETAIL, key = "#playlistId")
    public PlaylistDetailVO getPlaylistDetail(Long playlistId) {
        return playlistMapper.getPlaylistDetailById(playlistId);
    }

    /**
     * 歌曲的评论列表
     */
    @Cacheable(cacheNames = CacheNames.SONG_COMMENTS, key = "#songId")
    public List<CommentVO> getSongComments(Long songId) {
        return commentMapper.getSongComments(songId);
    }

    /**
     * 歌单的评论列表
     */
    @Cacheable(cacheNames = CacheNames.PLAYLIST_COMMENTS, key = "#playlistId")
    public List<CommentVO> getPlaylistComments(Long playlistId) {
        return commentMapper.getPlaylistComments(playlistId);
    }
}
