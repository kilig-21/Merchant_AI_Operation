package org.example.merchant_ai_operation.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ShopSessionRegistry {
    public record Delivery(int sent, int failed) {}

    private static final Logger log = LoggerFactory.getLogger(ShopSessionRegistry.class);

    // 店铺ID -> (连接ID -> WebSocketSession)
    private final Map<Long, Map<String, WebSocketSession>> sessionsByTenant = new ConcurrentHashMap<>();

    // 连接建立时：把这条连接登记到所属店铺名下
    public void register(Long tenantId, WebSocketSession session) {
        sessionsByTenant
                .computeIfAbsent(tenantId, id -> new ConcurrentHashMap<>())
                .put(session.getId(), session);

        log.info("连接注册：tenantId={}, sessionId={}", tenantId, session.getId());
    }

    // 连接关闭时：把这条连接从店铺名下移除
    public void unregister(Long tenantId, String sessionId) {
        Map<String, WebSocketSession> sessions = sessionsByTenant.get(tenantId);
        if (sessions == null) {
            return;
        }

        sessions.remove(sessionId);

        // 如果这个店铺已经没有任何连接，把外层条目也删掉，避免一直占内存
        if (sessions.isEmpty()) {
            sessionsByTenant.remove(tenantId);
        }

        log.info("连接移除：tenantId={}, sessionId={}", tenantId, sessionId);
    }

    // 给某个店铺的所有在线连接推送文本消息
    public Delivery sendDetailed(Long tenantId, String payload) {
        Map<String, WebSocketSession> sessions = sessionsByTenant.get(tenantId);
        if (sessions == null || sessions.isEmpty()) {
            log.info("通知投递：tenantId={} 没有在线连接", tenantId);
            return new Delivery(0, 0);
        }

        int sent = 0;
        int failed = 0;
        for (WebSocketSession session : sessions.values()) {
            if (!session.isOpen()) {
                continue;
            }
            try {
                session.sendMessage(new TextMessage(payload));
                sent++;
            } catch (IOException | IllegalStateException e) {
                failed++;
                log.warn("WebSocket 消息发送失败，tenantId={}", tenantId, e);
            }
        }

        log.info("通知投递：tenantId={}，连接数={}，成功发送={}",
                tenantId, sessions.size(), sent);

        return new Delivery(sent, failed);
    }

    //一个薄封装一个记录会送了几次的方法
    public int sendToTenant(Long tenantId, String payload) {
        return sendDetailed(tenantId, payload).sent();
    }
}
