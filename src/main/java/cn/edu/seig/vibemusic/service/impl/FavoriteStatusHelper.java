package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.enumeration.LikeStatusEnum;
import cn.edu.seig.vibemusic.enumeration.RoleEnum;
import cn.edu.seig.vibemusic.mapper.UserFavoriteMapper;
import cn.edu.seig.vibemusic.model.entity.UserFavorite;
import cn.edu.seig.vibemusic.model.vo.SongVO;
import cn.edu.seig.vibemusic.util.JwtUtil;
import cn.edu.seig.vibemusic.util.TypeConversionUtil;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 计算"当前用户"的收藏状态。
 * <p>
 * 歌曲、歌手、歌单的公共数据由 {@code MusicCatalogCache} 缓存，所有用户共用一份；
 * 收藏状态因人而异，不能放进共享缓存，每次请求都在读取缓存之后由这里单独查询并填充。
 */
@Component
public class FavoriteStatusHelper {

    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    @Autowired
    private UserFavoriteMapper userFavoriteMapper;
    @Autowired
    private JwtUtil jwtUtil;

    /**
     * 解析请求里的登录用户。
     * 歌曲列表、详情等接口允许游客访问，没有经过登录拦截器，所以需要在这里自己校验 token。
     *
     * @return 普通用户的 ID；游客、管理员、token 无效或已登出时返回 null
     */
    public Long getLoginUserId(HttpServletRequest request) {
        String token = request.getHeader("Authorization");
        if (token != null && token.startsWith("Bearer ")) {
            token = token.substring(7);
        }
        if (token == null || token.isEmpty()) {
            return null;
        }
        // 与登录拦截器保持一致：Redis 里没有这个 token，说明已登出或已过期
        if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(token))) {
            return null;
        }
        try {
            Map<String, Object> claims = jwtUtil.parseToken(token);
            if (!RoleEnum.USER.getRole().equals(claims.get(JwtClaimsConstant.ROLE))) {
                return null;
            }
            return TypeConversionUtil.toLong(claims.get(JwtClaimsConstant.USER_ID));
        } catch (JWTVerificationException e) {
            return null;
        }
    }

    /**
     * 用户收藏的全部歌曲 ID，userId 为 null（未登录）时返回空集合
     */
    public Set<Long> getFavoriteSongIds(Long userId) {
        if (userId == null) {
            return Collections.emptySet();
        }
        return new HashSet<>(userFavoriteMapper.getFavoriteSongIdsByUserId(userId));
    }

    public boolean isFavoriteSong(Long userId, Long songId) {
        return userId != null && userFavoriteMapper.selectCount(new QueryWrapper<UserFavorite>()
                .eq("user_id", userId)
                .eq("type", 0)
                .eq("song_id", songId)) > 0;
    }

    public boolean isFavoritePlaylist(Long userId, Long playlistId) {
        return userId != null && userFavoriteMapper.selectCount(new QueryWrapper<UserFavorite>()
                .eq("user_id", userId)
                .eq("type", 1)
                .eq("playlist_id", playlistId)) > 0;
    }

    /**
     * 复制歌曲列表并填充收藏状态。
     * <p>
     * 返回新对象而不是修改入参：入参来自缓存，现在的 Redis 缓存每次读取都会反序列化出新对象，直接改不会出错；
     * 但如果以后加上本地缓存（例如 Caffeine），读到的就是缓存里的同一个对象，直接修改会把当前用户的状态写回共享缓存。
     */
    public List<SongVO> withLikeStatus(List<SongVO> songs, Set<Long> favoriteSongIds) {
        if (songs == null) {
            return null;
        }
        return songs.stream()
                .map(song -> {
                    SongVO copy = new SongVO();
                    BeanUtils.copyProperties(song, copy);
                    copy.setLikeStatus(likeStatus(favoriteSongIds.contains(song.getSongId())));
                    return copy;
                })
                .collect(Collectors.toList());
    }

    public static Integer likeStatus(boolean liked) {
        return liked ? LikeStatusEnum.LIKE.getId() : LikeStatusEnum.DEFAULT.getId();
    }
}
