package cn.edu.seig.vibemusic.service.impl;

import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.enumeration.RoleEnum;
import cn.edu.seig.vibemusic.mapper.PlaylistMapper;
import cn.edu.seig.vibemusic.mapper.SongMapper;
import cn.edu.seig.vibemusic.mapper.UserFavoriteMapper;
import cn.edu.seig.vibemusic.model.vo.PlaylistVO;
import cn.edu.seig.vibemusic.model.vo.SongVO;
import cn.edu.seig.vibemusic.result.Result;
import cn.edu.seig.vibemusic.util.JwtUtil;
import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/**
 * 首页推荐（歌曲、歌单）是公开接口，不经过登录拦截器，由接口自己识别用户。
 * 只有“签名有效、还在 Redis 里（没登出）、角色是普通用户”的令牌才按该用户推荐，其余一律当游客，而且不能报错。
 */
class RecommendationLoginTest {

    private static final long ALICE = 148L;
    private static final JwtUtil JWT_UTIL = new JwtUtil("0123456789abcdef0123456789abcdef");
    private static final List<SongVO> RANDOM_SONGS = List.of(new SongVO());
    private static final List<PlaylistVO> RANDOM_PLAYLISTS = List.of(new PlaylistVO());

    private final StringRedisTemplate loginTokens = mock(StringRedisTemplate.class);
    private final UserFavoriteMapper userFavoriteMapper = mock(UserFavoriteMapper.class);
    private final SongMapper songMapper = mock(SongMapper.class);
    private final PlaylistMapper playlistMapper = mock(PlaylistMapper.class);
    private final SongServiceImpl songService = new SongServiceImpl();
    private final PlaylistServiceImpl playlistService = new PlaylistServiceImpl();

    @BeforeEach
    void wire() {
        FavoriteStatusHelper helper = new FavoriteStatusHelper();
        setField(helper, "stringRedisTemplate", loginTokens);
        setField(helper, "userFavoriteMapper", userFavoriteMapper);
        setField(helper, "jwtUtil", JWT_UTIL);

        setField(songService, "songMapper", songMapper);
        setField(songService, "userFavoriteMapper", userFavoriteMapper);
        setField(songService, "favoriteStatusHelper", helper);
        setField(songService, "redisTemplate", mock(RedisTemplate.class));
        setField(playlistService, "playlistMapper", playlistMapper);
        setField(playlistService, "userFavoriteMapper", userFavoriteMapper);
        setField(playlistService, "favoriteStatusHelper", helper);

        when(songMapper.getRandomSongsWithArtist()).thenReturn(RANDOM_SONGS);
        when(playlistMapper.getRandomPlaylists(10)).thenReturn(RANDOM_PLAYLISTS);
    }

    @Test
    void aliceLoggedIn_getsRecommendationsBuiltFromHerFavorites() {
        String token = userToken(ALICE);
        when(loginTokens.hasKey(token)).thenReturn(true);

        songService.getRecommendedSongs(request(token));
        playlistService.getRecommendedPlaylists(request(token));

        verify(userFavoriteMapper).getFavoriteSongIdsByUserId(ALICE);
        verify(userFavoriteMapper).getFavoritePlaylistIdsByUserId(ALICE);
    }

    static Stream<Arguments> tokensThatMustCountAsAGuest() {
        Map<String, Object> alice = Map.of(JwtClaimsConstant.ROLE, RoleEnum.USER.getRole(), JwtClaimsConstant.USER_ID, ALICE);
        String forgedWithOldPublicKey = JWT.create().withClaim("claims", alice)
                .withExpiresAt(new Date(System.currentTimeMillis() + 3_600_000)).sign(Algorithm.HMAC256("VIBE_MUSIC"));
        String admin = JWT_UTIL.generateToken(Map.of(JwtClaimsConstant.ROLE, RoleEnum.ADMIN.getRole(), JwtClaimsConstant.ADMIN_ID, 1));
        return Stream.of(
                // 就算伪造的令牌被塞进了 Redis，签名也过不了
                Arguments.of("forged with the old public key", forgedWithOldPublicKey, true),
                Arguments.of("logged out (signature fine, gone from Redis)", userToken(ALICE), false),
                Arguments.of("malformed", "not-a-jwt", true),
                Arguments.of("admin token", admin, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tokensThatMustCountAsAGuest")
    void anythingButAValidUserSession_getsTheGuestRecommendations(String description, String token, boolean inRedis) {
        when(loginTokens.hasKey(token)).thenReturn(inRedis);

        Result<List<SongVO>> songs = songService.getRecommendedSongs(request(token));
        Result<List<PlaylistVO>> playlists = playlistService.getRecommendedPlaylists(request(token));

        assertThat(songs.getCode()).isZero();
        assertThat(songs.getData()).isSameAs(RANDOM_SONGS);
        assertThat(playlists.getCode()).isZero();
        assertThat(playlists.getData()).isSameAs(RANDOM_PLAYLISTS);
        verify(userFavoriteMapper, never()).getFavoriteSongIdsByUserId(any());
        verify(userFavoriteMapper, never()).getFavoritePlaylistIdsByUserId(any());
    }

    private static String userToken(long userId) {
        return JWT_UTIL.generateToken(Map.of(JwtClaimsConstant.ROLE, RoleEnum.USER.getRole(), JwtClaimsConstant.USER_ID, userId));
    }

    private static MockHttpServletRequest request(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }
}
