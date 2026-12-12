package cn.edu.seig.vibemusic.util;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.exceptions.SignatureVerificationException;
import com.auth0.jwt.exceptions.TokenExpiredException;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 签名密钥来自配置：仓库里公开过的旧密钥签出的令牌不再有效，太短的密钥不允许启动，
 * 没配置时每次启动用随机密钥。
 */
class JwtUtilTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef"; // 正好 32 字节
    private static final String OLD_PUBLIC_KEY = "VIBE_MUSIC";
    private static final Map<String, Object> ALICE = Map.of("role", "ROLE_USER", "userId", 148);

    private final JwtUtil jwtUtil = new JwtUtil(SECRET);

    @Test
    void tokenRoundTrips() {
        String token = jwtUtil.generateToken(ALICE);

        assertThat(jwtUtil.parseToken(token)).containsEntry("role", "ROLE_USER").containsEntry("userId", 148);
    }

    @Test
    void tokenSignedWithTheOldPublicKey_isRejected() {
        String forged = sign(OLD_PUBLIC_KEY, ALICE, inOneHour());

        assertThatThrownBy(() -> jwtUtil.parseToken(forged)).isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    void tokenSignedWithAnotherKey_isRejected() {
        String other = new JwtUtil("another-secret-that-is-at-least-32-bytes").generateToken(ALICE);

        assertThatThrownBy(() -> jwtUtil.parseToken(other)).isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    void expiredToken_isRejected() {
        String expired = sign(SECRET, ALICE, new Date(System.currentTimeMillis() - 1000));

        assertThatThrownBy(() -> jwtUtil.parseToken(expired)).isInstanceOf(TokenExpiredException.class);
    }

    @Test
    void malformedToken_failsWithAVerificationException_soCallersCanTreatItAsLoggedOut() {
        assertThatThrownBy(() -> jwtUtil.parseToken("not-a-jwt")).isInstanceOf(JWTVerificationException.class);
    }

    @Test
    void theOldPublicKey_cannotBeConfiguredAnyMore() {
        assertThatThrownBy(() -> new JwtUtil(OLD_PUBLIC_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("至少需要 32 字节");
    }

    @Test
    void keyLength_isCountedInBytes_32IsTheMinimum() {
        assertThatThrownBy(() -> new JwtUtil(SECRET.substring(1))).isInstanceOf(IllegalStateException.class);
        assertThatCode(() -> new JwtUtil(SECRET)).doesNotThrowAnyException();
        // 11 个汉字 = 33 字节（UTF-8），可以
        assertThatCode(() -> new JwtUtil("一二三四五六七八九十百")).doesNotThrowAnyException();
    }

    @Test
    void withoutAConfiguredKey_eachStartUsesItsOwnRandomKey() {
        for (String missing : new String[]{null, "", "   "}) {
            JwtUtil first = new JwtUtil(missing);
            JwtUtil second = new JwtUtil(missing);
            String token = first.generateToken(ALICE);

            assertThat(first.parseToken(token)).containsEntry("userId", 148);
            assertThatThrownBy(() -> second.parseToken(token)).isInstanceOf(SignatureVerificationException.class);
            assertThatThrownBy(() -> first.parseToken(sign(OLD_PUBLIC_KEY, ALICE, inOneHour())))
                    .isInstanceOf(SignatureVerificationException.class);
        }
    }

    private static String sign(String key, Map<String, Object> claims, Date expiresAt) {
        return JWT.create().withClaim("claims", claims).withExpiresAt(expiresAt).sign(Algorithm.HMAC256(key));
    }

    private static Date inOneHour() {
        return new Date(System.currentTimeMillis() + 3_600_000);
    }
}
