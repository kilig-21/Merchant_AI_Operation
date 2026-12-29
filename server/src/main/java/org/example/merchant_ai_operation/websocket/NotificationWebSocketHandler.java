package org.example.merchant_ai_operation.websocket;

import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;

@Component
public class NotificationWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(NotificationWebSocketHandler.class);
    private final ShopSessionRegistry registry;

    public NotificationWebSocketHandler(ShopSessionRegistry registry) {
        this.registry = registry;
    }

    /**
     * 连接建立成功：按握手阶段解析出的 tenantId 登记这条连接
     * */
    @Override
    public void afterConnectionEstablished(@NonNull WebSocketSession session)
            throws Exception {

        Long tenantId = (Long) session.getAttributes().get("tenantId");

        // 理论上握手拦截器已经拦住了无身份连接，这里再兜底一次
        if (tenantId == null) {
            log.warn("连接缺少 tenantId，主动关闭：sessionId={}", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }

        registry.register(tenantId, session);

        log.info("连接建立：sessionId={}, tenantId={}",
                session.getId(), tenantId);
    }

    /**
     * 收到客户端文本消息：目前只打日志并回一条确认
     * */
    @Override
    protected void handleTextMessage(@NonNull WebSocketSession session,
                                     @NonNull TextMessage message) throws IOException {

        Long tenantId = (Long) session.getAttributes().get("tenantId");
        String content = message.getPayload();

        log.info("收到客户端消息：sessionId={}, tenantId={}, content={}",
                session.getId(), tenantId, content);

        session.sendMessage(new TextMessage("已收到：" + content));
    }

    /**
     *  连接关闭：从注册表里移除
     *  */
    @Override
    public void afterConnectionClosed(@NonNull WebSocketSession session,
                                      @NonNull CloseStatus status) throws Exception {

        Long tenantId = (Long) session.getAttributes().get("tenantId");
        if (tenantId != null) {
            registry.unregisterIfCurrent(tenantId, session);
        }

        log.info("连接关闭：sessionId={}, tenantId={}, status={}",
                session.getId(), tenantId, status);
    }

    /**
     * WebSocket 传输层出错时回调：注销该连接并尝试关闭会话。
     *
     * @param session   出错的 WebSocket 连接
     * @param exception 传输异常
     * @throws IOException 关闭会话失败时抛出
    * */
    @Override
    public void handleTransportError(@NonNull WebSocketSession session,
                                     @NonNull Throwable exception) throws IOException {
        Long tenantId = (Long) session.getAttributes().get("tenantId");

        if (tenantId != null) {
            registry.unregisterIfCurrent(tenantId, session);
        }

        if (session.isOpen()) {
            session.close(CloseStatus.SERVER_ERROR);
        }
    }
}
