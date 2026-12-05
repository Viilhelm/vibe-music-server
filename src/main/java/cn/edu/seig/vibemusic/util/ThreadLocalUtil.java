package cn.edu.seig.vibemusic.util;

import cn.edu.seig.vibemusic.constant.JwtClaimsConstant;

import java.util.Map;

/**
 * ThreadLocal 工具类
 */
@SuppressWarnings("all")
public class ThreadLocalUtil {

    // 提供ThreadLocal对象,
    private static final ThreadLocal THREAD_LOCAL = new ThreadLocal();

    // 根据键获取值
    public static <T> T get() {
        return (T) THREAD_LOCAL.get();
    }

    // 存储键值对
    public static void set(Object value) {
        THREAD_LOCAL.set(value);
    }

    // 获取当前登录用户的 ID（由登录拦截器写入），未登录或不是普通用户时返回 null
    public static Long getUserId() {
        Map<String, Object> claims = get();
        if (claims == null || claims.get(JwtClaimsConstant.USER_ID) == null) {
            return null;
        }
        return TypeConversionUtil.toLong(claims.get(JwtClaimsConstant.USER_ID));
    }

    // 清除ThreadLocal 防止内存泄漏
    public static void remove() {
        THREAD_LOCAL.remove();
    }
}
