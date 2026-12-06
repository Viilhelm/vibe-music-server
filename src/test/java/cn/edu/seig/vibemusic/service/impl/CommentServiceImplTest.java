package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.cache.CacheEvictor;
import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.mapper.CommentLikeMapper;
import cn.edu.seig.vibemusic.mapper.CommentMapper;
import cn.edu.seig.vibemusic.model.entity.Comment;
import cn.edu.seig.vibemusic.util.ThreadLocalUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 点赞 / 取消点赞的业务规则。并发下的正确性（不丢失、不死锁）需要真实数据库，单元测试只验证规则本身。
 */
@ExtendWith(MockitoExtension.class)
class CommentServiceImplTest {

    private static final long USER = 7L;
    private static final long COMMENT = 100L;

    @Mock
    private CommentMapper commentMapper;
    @Mock
    private CommentLikeMapper commentLikeMapper;
    @Mock
    private CacheEvictor cacheEvictor;
    @InjectMocks
    private CommentServiceImpl commentService;

    private final Comment comment = new Comment().setCommentId(COMMENT).setSongId(1L).setLikeCount(5L);

    @BeforeEach
    void loginAndLockableComment() {
        ThreadLocalUtil.set(Map.<String, Object>of(JwtClaimsConstant.USER_ID, USER));
        when(commentMapper.selectByIdForUpdate(COMMENT)).thenReturn(comment);
    }

    @AfterEach
    void logout() {
        ThreadLocalUtil.remove();
    }

    @Test
    void firstLike_isRecordedAndCounted() {
        when(commentLikeMapper.insertIgnore(USER, COMMENT)).thenReturn(1);

        assertThat(commentService.likeComment(COMMENT).getCode()).isZero();

        verify(commentMapper).incrementLikeCount(COMMENT);
        verify(cacheEvictor).commentChanged(comment);
    }

    @Test
    void repeatedLike_succeedsWithoutCountingAgain() {
        when(commentLikeMapper.insertIgnore(USER, COMMENT)).thenReturn(0);

        assertThat(commentService.likeComment(COMMENT).getCode()).isZero();

        verify(commentMapper, never()).incrementLikeCount(anyLong());
        verify(cacheEvictor, never()).commentChanged(any());
    }

    @Test
    void like_locksTheCommentRowBeforeRecordingTheLike() {
        when(commentLikeMapper.insertIgnore(USER, COMMENT)).thenReturn(1);

        commentService.likeComment(COMMENT);

        // 先加行锁再插入点赞记录，否则外键检查的共享锁会让并发点赞互相死锁
        InOrder order = inOrder(commentMapper, commentLikeMapper);
        order.verify(commentMapper).selectByIdForUpdate(COMMENT);
        order.verify(commentLikeMapper).insertIgnore(USER, COMMENT);
        order.verify(commentMapper).incrementLikeCount(COMMENT);
    }

    @Test
    void cancel_withoutHavingLiked_changesNothing() {
        when(commentLikeMapper.deleteLike(USER, COMMENT)).thenReturn(0);

        assertThat(commentService.cancelLikeComment(COMMENT).getCode()).isZero();

        verify(commentMapper, never()).decrementLikeCount(anyLong());
        verify(cacheEvictor, never()).commentChanged(any());
    }

    @Test
    void cancel_afterLiking_isUncounted() {
        when(commentLikeMapper.deleteLike(USER, COMMENT)).thenReturn(1);

        commentService.cancelLikeComment(COMMENT);

        InOrder order = inOrder(commentMapper, commentLikeMapper);
        order.verify(commentMapper).selectByIdForUpdate(COMMENT);
        order.verify(commentLikeMapper).deleteLike(USER, COMMENT);
        order.verify(commentMapper).decrementLikeCount(COMMENT);
        verify(cacheEvictor).commentChanged(comment);
    }

    @Test
    void likingAMissingComment_recordsNothing() {
        when(commentMapper.selectByIdForUpdate(COMMENT)).thenReturn(null);

        assertThat(commentService.likeComment(COMMENT).getCode()).isNotZero();

        verify(commentLikeMapper, never()).insertIgnore(anyLong(), anyLong());
    }
}
