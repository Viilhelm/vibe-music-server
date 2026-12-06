package cn.edu.seig.vibemusic.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 评论点赞记录（tb_comment_like）。
 * (user_id, comment_id) 上有唯一索引：一个用户对一条评论只能点赞一次。
 */
@Mapper
public interface CommentLikeMapper {

    /**
     * 记录一次点赞。已经点过赞时不插入。
     *
     * @return 1 表示这次是新点赞，0 表示之前已经点过
     */
    int insertIgnore(@Param("userId") Long userId, @Param("commentId") Long commentId);

    /**
     * 删除点赞记录。
     *
     * @return 1 表示取消成功，0 表示本来就没有点赞
     */
    int deleteLike(@Param("userId") Long userId, @Param("commentId") Long commentId);
}
