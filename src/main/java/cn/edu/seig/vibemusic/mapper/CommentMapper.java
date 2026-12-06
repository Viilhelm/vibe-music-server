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

    /**
     * 查询评论并锁住这一行（SELECT ... FOR UPDATE），直到事务结束。
     * 同一条评论的点赞 / 取消点赞因此排队执行，见 CommentServiceImpl#likeComment。
     */
    Comment selectByIdForUpdate(Long commentId);

    /** 点赞数 +1，由数据库原子执行 */
    int incrementLikeCount(Long commentId);

    /** 点赞数 -1，由数据库原子执行，不会减到负数 */
    int decrementLikeCount(Long commentId);
}
