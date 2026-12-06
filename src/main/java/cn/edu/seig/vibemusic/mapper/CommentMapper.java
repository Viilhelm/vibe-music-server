package cn.edu.seig.vibemusic.mapper;

import cn.edu.seig.vibemusic.model.entity.Comment;
import cn.edu.seig.vibemusic.model.vo.CommentVO;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author sunpingli
 * @since 2025-01-09
 */
@Mapper
public interface CommentMapper extends BaseMapper<Comment> {

    /** 歌曲的评论，按发表顺序 */
    List<CommentVO> getSongComments(Long songId);

    /** 歌单的评论，按发表顺序 */
    List<CommentVO> getPlaylistComments(Long playlistId);
}
