package org.example.merchant_ai_operation.websocket;

import org.example.merchant_ai_operation.security.JwtService;
import org.example.merchant_ai_operation.security.LoginPrincipal;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.util.WebUtils;
import java.util.Map;


/**
 * 店铺 WebSocket 握手拦截器。
 * beforeHandshake 校验登录身份并保存店铺 ID，afterHandshake 记录握手结果。
 */
@Component
public class ShopHandshakeInterceptor implements HandshakeInterceptor {

    private static final Logger log =  LoggerFactory.getLogger(ShopHandshakeInterceptor.class);

    private final JwtService  jwtService;
    private final String allowedOrigin;
    public ShopHandshakeInterceptor(
            JwtService jwtService,
            @Value("${app.ws.allowed-origin}") String allowedOrigin) {
        this.jwtService = jwtService;
        this.allowedOrigin = allowedOrigin;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request,
                                   ServerHttpResponse response,
                                   WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) throws Exception {
        // 1. 校验请求来源
        var origins = request.getHeaders().get("Origin");

        if (origins == null || origins.size() != 1 || !allowedOrigin.equals(origins.get(0))) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        // 2. 获取原始 Servlet 请求
        if (!(request instanceof ServletServerHttpRequest servlet)) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 3. 从 Cookie 中获取 JWT
        var cookie = WebUtils.getCookie(servlet.getServletRequest(), "morrow_session");

        String token = cookie == null ? null : cookie.getValue();

        // 4. 判断 Token 是否存在
        if (token == null || token.isBlank()) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 5. 校验 token，恢复登录身份；签名不对或已过期都会进入 catch
        LoginPrincipal principal;
        try{
            principal = jwtService.parse(token);
        }catch(Exception e){
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 6. 只有商家账号才能绑定店铺
        if (principal.tenantId() == null
                || principal.userType() == null
                || !principal.userType().startsWith("MERCHANT_")){
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        // 7. 把可信身份存入连接属性，供后续 Handler 使用
        attributes.put("tenantId", principal.tenantId());
        attributes.put("userId", principal.userId());
        attributes.put("userType", principal.userType());

        log.info("WebSocket 握手通过：userId={}, tenantId={}",
                principal.userId(), principal.tenantId());

        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request,
                               ServerHttpResponse response,
                               WebSocketHandler wsHandler,
                               @Nullable Exception exception) {

    }
}
