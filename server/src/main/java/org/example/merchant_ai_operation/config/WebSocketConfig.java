package org.example.merchant_ai_operation.config;

import org.springframework.beans.factory.annotation.Value;
import org.example.merchant_ai_operation.websocket.EchoWebSocketHandler;
import org.example.merchant_ai_operation.websocket.NotificationWebSocketHandler;
import org.example.merchant_ai_operation.websocket.ShopHandshakeInterceptor;
import org.jspecify.annotations.NonNull;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 *WebSocketConfig主要是登记：哪个地址 → 哪个 handler
* */
@Configuration
@EnableWebSocket
/* @EnableWebSocket:启动WebSocket协议支持 */
public class WebSocketConfig implements WebSocketConfigurer {

    @Value("${app.ws.allowed-origin}")
    private String allowedOrigin;
    private final EchoWebSocketHandler echoWebSocketHandler;
    private final NotificationWebSocketHandler notificationWebSocketHandler;
    private final ShopHandshakeInterceptor shopHandshakeInterceptor;

    /**
     * WebSocket连接配置设定
     * */
    public WebSocketConfig(EchoWebSocketHandler echoWebSocketHandler,
                           NotificationWebSocketHandler notificationWebSocketHandler,
                           ShopHandshakeInterceptor shopHandshakeInterceptor) {
        this.echoWebSocketHandler = echoWebSocketHandler;
        this.notificationWebSocketHandler = notificationWebSocketHandler;
        this.shopHandshakeInterceptor = shopHandshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(@NonNull WebSocketHandlerRegistry registry) {
        // 昨天的调试回显端点，保留
        registry.addHandler(echoWebSocketHandler, "/api/debug/echo");

        // 今天的店铺通知端点：握手必须先经过身份拦截器
        registry.addHandler(notificationWebSocketHandler, "/api/ws/notifications")
                .addInterceptors(shopHandshakeInterceptor)
                .setAllowedOrigins(allowedOrigin);
    }
}
