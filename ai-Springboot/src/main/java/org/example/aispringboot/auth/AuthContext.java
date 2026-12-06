/*
 * AuthContext 当前请求的用户。
 *
 * AuthFilter 解析出 token 后写进 ThreadLocal，Controller 里直接读，
 * 不用每个方法都塞一个 HttpServletRequest 参数。
 *
 * 只在请求线程上有意义：Controller 返回 StreamingResponseBody 后，
 * 真正写流的是容器线程池里的另一个线程，所以鉴权必须在方法体里先做完。
 */
package org.example.aispringboot.auth;

public final class AuthContext {

    private static final ThreadLocal<String> CURRENT_USER = new ThreadLocal<>();
    private static final ThreadLocal<String> CURRENT_ROLE = new ThreadLocal<>();

    private AuthContext() {
    }

    public static void set(String userId, String role) {
        CURRENT_USER.set(userId);
        CURRENT_ROLE.set(role);
    }

    /** 未登录返回 null，不要在这里抛异常，匿名访问由具体接口决定放不放行 */
    public static String userId() {
        return CURRENT_USER.get();
    }

    /**
     * 当前角色，未登录返回 null。
     * 注意：这是 token 里带的快照，只用于「界面展示要不要显示入口」这类判断；
     * 真正的权限边界要查库确认（见 AdminController.requireAdmin）。
     */
    public static String role() {
        return CURRENT_ROLE.get();
    }

    public static void clear() {
        CURRENT_USER.remove();
        CURRENT_ROLE.remove();
    }
}
