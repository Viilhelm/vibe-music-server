package cn.edu.seig.vibemusic.cache;

import cn.edu.seig.vibemusic.mapper.ArtistMapper;
import cn.edu.seig.vibemusic.mapper.PlaylistMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.model.dto.SongDTO;
import cn.edu.seig.vibemusic.model.vo.ArtistDetailVO;
import cn.edu.seig.vibemusic.model.vo.PlaylistDetailVO;
import cn.edu.seig.vibemusic.model.vo.SongDetailVO;
import cn.edu.seig.vibemusic.model.vo.SongVO;
import cn.edu.seig.vibemusic.result.PageResult;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

/**
 * 歌曲、歌手、歌单的公共数据缓存。
 * <p>
 * 这里缓存的内容对所有用户都相同，<b>不能包含任何与当前用户有关的字段</b>（例如收藏状态 likeStatus）。
 * 收藏状态由 {@code FavoriteStatusHelper} 在读取缓存之后按当前用户单独计算。
 * <p>
 * 单独成类是因为 {@code @Cacheable} 基于 Spring 代理实现，同一个类里的方法互相调用不会经过缓存。
 * <p>
 * key 都带有前缀（list: / detail:），避免同一个缓存区里不同查询的 key 相互撞上。
 * 缓存名沿用原来的 songCache / artistCache / playlistCache，
 * 所以管理端增删改歌曲、评论等操作上已有的 {@code @CacheEvict} 仍然会清掉这里的数据。
 */
@Component
public class MusicCatalogCache {

    @Autowired
    private SongMapper songMapper;
    @Autowired
    private ArtistMapper artistMapper;
    @Autowired
    private PlaylistMapper playlistMapper;

    /**
     * 分页查询歌曲列表（不含收藏状态）
     */
    @Cacheable(cacheNames = "songCache",
            key = "'list:' + #songDTO.pageNum + '-' + #songDTO.pageSize + '-' + #songDTO.songName + '-' + #songDTO.artistName + '-' + #songDTO.album")
    public PageResult<SongVO> getSongPage(SongDTO songDTO) {
        Page<SongVO> page = new Page<>(songDTO.getPageNum(), songDTO.getPageSize());
        IPage<SongVO> songPage = songMapper.getSongsWithArtist(page, songDTO.getSongName(), songDTO.getArtistName(), songDTO.getAlbum());
        return new PageResult<>(songPage.getTotal(), songPage.getRecords());
    }

    /**
     * 歌曲详情（不含收藏状态），歌曲不存在时返回 null
     */
    @Cacheable(cacheNames = "songCache", key = "'detail:' + #songId")
    public SongDetailVO getSongDetail(Long songId) {
        return songMapper.getSongDetailById(songId);
    }

    /**
     * 歌手详情及其歌曲（不含收藏状态），歌手不存在时返回 null
     */
    @Cacheable(cacheNames = "artistCache", key = "'detail:' + #artistId")
    public ArtistDetailVO getArtistDetail(Long artistId) {
        return artistMapper.getArtistDetailById(artistId);
    }

    /**
     * 歌单详情及其歌曲（不含收藏状态），歌单不存在时返回 null
     */
    @Cacheable(cacheNames = "playlistCache", key = "'detail:' + #playlistId")
    public PlaylistDetailVO getPlaylistDetail(Long playlistId) {
        return playlistMapper.getPlaylistDetailById(playlistId);
    }
}
