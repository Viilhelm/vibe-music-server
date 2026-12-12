package cn.edu.seig.vibemusic.util;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Date;
import java.util.Map;

/**
 * JWT 工具类
 * <p>
 * 签名密钥从配置 jwt.secret（环境变量 JWT_SECRET）读取，不能写在代码里：仓库是公开的，
 * 知道密钥的人可以给任何用户、任何角色签发令牌。
 * <ul>
 *   <li>配置了密钥：至少 32 字节（HS256 要求密钥不短于 256 位），太短直接启动失败；</li>
 *   <li>没配置：每次启动生成随机密钥并打警告。只适合本地开发，重启后所有登录失效，多实例之间也互不认可。</li>
 * </ul>
 */
@Slf4j
@Component
public class JwtUtil {

    /** HS256 要求密钥至少 256 位 */
    static final int MIN_SECRET_BYTES = 32;
    // 设置 JWT 的过期时间 6 小时
    private static final long EXPIRATION_TIME = 1000 * 60 * 60 * 6;

    private final Algorithm algorithm;
    private final JWTVerifier verifier;

    public JwtUtil(@Value("${jwt.secret:}") String secret) {
        this.algorithm = Algorithm.HMAC256(keyBytes(secret));
        this.verifier = JWT.require(algorithm).build();
    }

    private static byte[] keyBytes(String secret) {
        if (!StringUtils.hasText(secret)) {
            log.warn("未配置 jwt.secret（环境变量 JWT_SECRET），本次启动使用随机密钥：重启后所有登录失效，多实例部署时互不认可。"
                    + "生产环境请配置至少 {} 字节的随机密钥，例如 openssl rand -base64 48", MIN_SECRET_BYTES);
            byte[] random = new byte[MIN_SECRET_BYTES];
            new SecureRandom().nextBytes(random);
            return random;
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException("jwt.secret 太短：至少需要 " + MIN_SECRET_BYTES + " 字节，当前只有 " + bytes.length
                    + " 字节。可用 openssl rand -base64 48 生成");
        }
        return bytes;
    }

    /**
     * 生成 JWT token
     *
     * @param claims 自定义的业务数据
     * @return JWT token
     */
    public String generateToken(Map<String, Object> claims) {
        return JWT.create()
                .withClaim("claims", claims) // 自定义的业务数据
                .withExpiresAt(new Date(System.currentTimeMillis() + EXPIRATION_TIME)) // 设置过期时间
                .sign(algorithm); // 使用 HMAC256 算法签名
    }

    /**
     * 解析 JWT token
     *
     * @param token JWT token
     * @return 自定义的业务数据
     * @throws JWTVerificationException 签名不对、格式错误或已过期
     */
    public Map<String, Object> parseToken(String token) {
        return verifier.verify(token)
                .getClaim("claims")
                .asMap();
    }

}
