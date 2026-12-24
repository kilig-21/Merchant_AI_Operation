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
import org.springframework.web.util.UriComponentsBuilder;
import java.util.Map;


/**
 * 拦截器interceptor
* */
@Component
public class ShopHandshakeInterceptor implements HandshakeInterceptor {
    //日志
    private static final Logger log =  LoggerFactory.getLogger(ShopHandshakeInterceptor.class);

    private final JwtService jwtService;
    public ShopHandshakeInterceptor(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request,
                                   ServerHttpResponse response,
                                   WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) throws Exception {
        //1:从握手URL的查询参数里取出token
        String token = UriComponentsBuilder.fromUri(request.getURI())
                .build()
                .getQueryParams()
                .getFirst("token");

        //2.没带token = 拒绝握手
        if(token == null || token.isBlank()){
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 3. 校验 token，恢复登录身份；签名不对或已过期都会进入 catch
        LoginPrincipal principal;
        try{
            principal = jwtService.parse(token);
        }catch(Exception e){
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 4. 只有商家账号才能绑定店铺
        if (principal.tenantId() == null
                || principal.userType() == null
                || !principal.userType().startsWith("MERCHANT_")){
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        // 5. 把可信身份存入连接属性，供后续 Handler 使用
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
