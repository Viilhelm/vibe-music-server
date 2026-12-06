package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.cache.CacheEvictor;
import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.constant.MessageConstant;
import cn.edu.seig.vibemusic.mapper.CommentLikeMapper;
import cn.edu.seig.vibemusic.mapper.CommentMapper;
import cn.edu.seig.vibemusic.model.dto.CommentPlaylistDTO;
import cn.edu.seig.vibemusic.model.dto.CommentSongDTO;
import cn.edu.seig.vibemusic.model.entity.Comment;
import cn.edu.seig.vibemusic.result.Result;
import cn.edu.seig.vibemusic.service.ICommentService;
import cn.edu.seig.vibemusic.util.ThreadLocalUtil;
import cn.edu.seig.vibemusic.util.TypeConversionUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author sunpingli
 * @since 2025-01-09
 */
@Service
public class CommentServiceImpl extends ServiceImpl<CommentMapper, Comment> implements ICommentService {

    @Autowired
    private CommentMapper commentMapper;
    @Autowired
    private CommentLikeMapper commentLikeMapper;
    @Autowired
    private CacheEvictor cacheEvictor;

    /**
     * 添加歌曲评论
     *
     * @param commentSongDTO 歌曲评论DTO
     * @return Result
     */
    @Override
    public Result addSongComment(CommentSongDTO commentSongDTO) {
        Map<String, Object> map = ThreadLocalUtil.get();
        Object userIdObj = map.get(JwtClaimsConstant.USER_ID);
        Long userId = TypeConversionUtil.toLong(userIdObj);

        Comment comment = new Comment();
        comment.setUserId(userId).setSongId(commentSongDTO.getSongId())
                .setContent(commentSongDTO.getContent()).setType(0)
                .setCreateTime(LocalDateTime.now()).setLikeCount(0L);

        if (commentMapper.insert(comment) == 0) {
            return Result.error(MessageConstant.ADD + MessageConstant.FAILED);
        }

        // 只影响这首歌的评论缓存，歌曲详情不受影响
        cacheEvictor.songCommentsChanged(commentSongDTO.getSongId());
        return Result.success(MessageConstant.ADD + MessageConstant.SUCCESS);
    }

    /**
     * 添加歌单评论
     *
     * @param commentPlaylistDTO 歌单评论DTO
     * @return Result
     */
    @Override
    public Result addPlaylistComment(CommentPlaylistDTO commentPlaylistDTO) {
        Map<String, Object> map = ThreadLocalUtil.get();
        Object userIdObj = map.get(JwtClaimsConstant.USER_ID);
        Long userId = TypeConversionUtil.toLong(userIdObj);

        Comment comment = new Comment();
        comment.setUserId(userId).setPlaylistId(commentPlaylistDTO.getPlaylistId())
                .setContent(commentPlaylistDTO.getContent()).setType(1)
                .setCreateTime(LocalDateTime.now()).setLikeCount(0L);

        if (commentMapper.insert(comment) == 0) {
            return Result.error(MessageConstant.ADD + MessageConstant.FAILED);
        }

        // 只影响这个歌单的评论缓存，歌单详情不受影响
        cacheEvictor.playlistCommentsChanged(commentPlaylistDTO.getPlaylistId());
        return Result.success(MessageConstant.ADD + MessageConstant.SUCCESS);
    }

    /**
     * 点赞评论
     *
     * @param commentId 评论ID
     * @return Result
     */
    @Override
    @Transactional
    public Result likeComment(Long commentId) {
        Long userId = ThreadLocalUtil.getUserId();
        // 先锁住评论这一行，同一条评论的点赞 / 取消点赞排队执行。
        // 不先锁会死锁：插入点赞记录时，外键检查会给这条评论加共享锁，
        // 两个并发请求都持有共享锁后，再去更新点赞数时都要等对方释放，形成死锁
        Comment comment = commentMapper.selectByIdForUpdate(commentId);
        if (comment == null) {
            return Result.error(MessageConstant.NOT_FOUND);
        }

        // 一人只能点赞一次：已经点过时不插入，点赞数也不变（重复请求直接返回成功）
        if (commentLikeMapper.insertIgnore(userId, commentId) == 1) {
            commentMapper.incrementLikeCount(commentId);
            cacheEvictor.commentChanged(comment);
        }
        return Result.success(MessageConstant.SUCCESS);
    }

    /**
     * 取消点赞评论
     *
     * @param commentId 评论ID
     * @return Result
     */
    @Override
    @Transactional
    public Result cancelLikeComment(Long commentId) {
        Long userId = ThreadLocalUtil.getUserId();
        // 和点赞一样先锁住评论这一行
        Comment comment = commentMapper.selectByIdForUpdate(commentId);
        if (comment == null) {
            return Result.error(MessageConstant.NOT_FOUND);
        }

        // 只有确实点过赞才减，没点过时什么都不做
        if (commentLikeMapper.deleteLike(userId, commentId) == 1) {
            commentMapper.decrementLikeCount(commentId);
            cacheEvictor.commentChanged(comment);
        }
        return Result.success(MessageConstant.SUCCESS);
    }

    /**
     * 删除评论
     *
     * @param commentId 评论ID
     * @return Result
     */
    @Override
    public Result deleteComment(Long commentId) {
        Map<String, Object> map = ThreadLocalUtil.get();
        Object userIdObj = map.get(JwtClaimsConstant.USER_ID);
        Long userId = TypeConversionUtil.toLong(userIdObj);

        Comment comment = commentMapper.selectById(commentId);
        if (comment == null) {
            return Result.error(MessageConstant.NOT_FOUND);
        }
        if (!Objects.equals(comment.getUserId(), userId)) {
            return Result.error(MessageConstant.NO_PERMISSION);
        }

        if (commentMapper.deleteById(commentId) == 0) {
            return Result.error(MessageConstant.DELETE + MessageConstant.FAILED);
        }

        cacheEvictor.commentChanged(comment);
        return Result.success(MessageConstant.DELETE + MessageConstant.SUCCESS);
    }
}
