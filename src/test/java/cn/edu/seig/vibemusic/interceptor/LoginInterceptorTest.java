package cn.edu.seig.vibemusic.interceptor;

import cn.edu.seig.vibemusic.config.RolePermissionManager;
import cn.edu.seig.vibemusic.config.WebConfig;
import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;
import cn.edu.seig.vibemusic.constant.MessageConstant;
import cn.edu.seig.vibemusic.util.JwtUtil;
import cn.edu.seig.vibemusic.util.ThreadLocalUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 登录拦截器只对“没登录 / 令牌无效 / 没权限”返回 401/403；
 * 服务端故障（Redis 不可用）和容器的错误页 /error 都不能被它变成 401/403。
 */
class LoginInterceptorTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> tokens = mock(ValueOperations.class);
    private final RolePermissionManager permissions = mock(RolePermissionManager.class);
    private final LoginInterceptor interceptor = new LoginInterceptor();
    private final JwtUtil jwtUtil = new JwtUtil("test-secret-that-is-at-least-32-bytes-long");

    private final String adminToken = jwtUtil.generateToken(Map.of(JwtClaimsConstant.ROLE, "ROLE_ADMIN", JwtClaimsConstant.USER_ID, 1));

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(interceptor, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(interceptor, "rolePermissionManager", permissions);
        ReflectionTestUtils.setField(interceptor, "jwtUtil", jwtUtil);
        when(redis.opsForValue()).thenReturn(tokens);
    }

    @AfterEach
    void tearDown() {
        ThreadLocalUtil.remove();
    }

    @Test
    void validTokenWithPermission_passes() throws Exception {
        when(tokens.get(adminToken)).thenReturn(adminToken);
        when(permissions.hasPermission("ROLE_ADMIN", "/admin/getAllUsersCount")).thenReturn(true);

        assertThat(interceptor.preHandle(request("/admin/getAllUsersCount", adminToken), new MockHttpServletResponse(), null)).isTrue();
    }

    @Test
    void noToken_is401() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request("/admin/getAllUsersCount", null), response, null)).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).isEqualTo(MessageConstant.NOT_LOGIN);
    }

    @Test
    void tokenNotInRedis_is401SessionExpired() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request("/admin/getAllUsersCount", adminToken), response, null)).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).isEqualTo(MessageConstant.SESSION_EXPIRED);
    }

    @Test
    void forgedToken_is401SessionExpired() throws Exception {
        String forged = adminToken.substring(0, adminToken.length() - 2) + "xx";
        when(tokens.get(forged)).thenReturn(forged);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request("/admin/getAllUsersCount", forged), response, null)).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).isEqualTo(MessageConstant.SESSION_EXPIRED);
    }

    @Test
    void validTokenWithoutPermission_is403() throws Exception {
        when(tokens.get(adminToken)).thenReturn(adminToken);
        when(permissions.hasPermission(anyString(), anyString())).thenReturn(false);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request("/admin/getAllUsersCount", adminToken), response, null)).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
    }

    @Test
    void redisOutage_isNotReportedAsAnExpiredSession_butPropagatesAsAServerError() throws Exception {
        when(tokens.get(any())).thenThrow(new RedisConnectionFailureException("Unable to connect to Redis"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        // 异常抛给 DispatcherServlet，由 GlobalExceptionHandler 返回 500
        assertThatThrownBy(() -> interceptor.preHandle(request("/admin/getAllUsersCount", adminToken), response, null))
                .isInstanceOf(RedisConnectionFailureException.class);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).isEmpty();
    }

    @Test
    void containerErrorPage_isNotIntercepted_butEverythingElseStillIs() {
        WebConfig webConfig = new WebConfig();
        ReflectionTestUtils.setField(webConfig, "loginInterceptor", interceptor);
        ExposedRegistry registry = new ExposedRegistry();
        webConfig.addInterceptors(registry);
        MappedInterceptor mapped = (MappedInterceptor) registry.interceptors().get(0);

        assertThat(mapped.matches(pathOnly("/error"))).isFalse();
        assertThat(mapped.matches(pathOnly("/song/getAllSongs"))).isFalse();
        assertThat(mapped.matches(pathOnly("/admin/getAllUsersCount"))).isTrue();
        assertThat(mapped.matches(pathOnly("/user/updateUserAvatar"))).isTrue();
        assertThat(mapped.matches(pathOnly("/errors"))).isTrue();
    }

    private static MockHttpServletRequest request(String path, String token) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        if (token != null) {
            request.addHeader("Authorization", token);
        }
        return request;
    }

    private static MockHttpServletRequest pathOnly(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        ServletRequestPathUtils.parseAndCache(request);
        return request;
    }

    /** InterceptorRegistry 只在子类里暴露注册结果 */
    private static class ExposedRegistry extends InterceptorRegistry {
        List<Object> interceptors() {
            return getInterceptors();
        }
    }
}
