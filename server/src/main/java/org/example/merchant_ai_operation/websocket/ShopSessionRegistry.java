package org.example.merchant_ai_operation.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.CloseStatus;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ShopSessionRegistry {
    public record Delivery(int sent, int failed) {}

    private static final Logger log = LoggerFactory.getLogger(ShopSessionRegistry.class);

    /**
     * 店铺ID -> (连接ID -> WebSocketSession)
     * */
    private final Map<Long, Map<String, WebSocketSession>> sessionsByTenant = new ConcurrentHashMap<>();

    /**
     * 注册连接
     *  */
    public void register(Long tenantId, WebSocketSession session) {
        sessionsByTenant.compute(tenantId,(id,sessions) -> {
            if(sessions == null){
                sessions = new ConcurrentHashMap<>();
            }
            sessions.put(session.getId(),session);
            return sessions;
        });
    }

    /**
     * 注销连接
     * */
    public void unregister(Long tenantId, String sessionId) {
        sessionsByTenant.computeIfPresent(tenantId, (id, sessions) -> {
            sessions.remove(sessionId);

            return sessions.isEmpty() ? null : sessions;
        });
    }

    /**
     * 仅当连接仍是当前登记的连接时，才执行注销
     */
    public void unregisterIfCurrent(Long tenantId, WebSocketSession session) {
        sessionsByTenant.computeIfPresent(tenantId, (id, sessions) -> {
            if (sessions.get(session.getId()) == session) {
                sessions.remove(session.getId());
            }

            return sessions.isEmpty() ? null : sessions;
        });
    }

    /**
     * 统计当前店铺的在线连接数量
     * */
    public int countByTenant(Long tenantId) {
        Map<String, WebSocketSession> sessions = sessionsByTenant.get(tenantId);

        return sessions == null ? 0 : sessions.size();
    }

    /**
     * 给某个店铺的所有在线连接推送文本消息
     * */
    public Delivery sendDetailed(Long tenantId, String payload) {
        Map<String, WebSocketSession> sessions = sessionsByTenant.get(tenantId);
        if (sessions == null || sessions.isEmpty()) {
            log.info("通知投递：tenantId={} 没有在线连接", tenantId);
            return new Delivery(0, 0);
        }

        int sent = 0;
        int failed = 0;

        for (WebSocketSession session : sessions.values()) {

            //清理已经关闭的连接
            if (!session.isOpen()) {
                unregisterIfCurrent(tenantId, session);
                continue;
            }
            try {
                session.sendMessage(new TextMessage(payload));
                sent++;
            } catch (IOException | IllegalStateException e) {
                failed++;

                unregisterIfCurrent(tenantId,session);

                log.warn("发送失败 tenantId={}, sessionId={}",
                        tenantId, session.getId(), e);

                closeAfterSendFailure(session);
            }
        }

        log.info("通知投递 tenantId={}, 当前登记={}, 成功={}, 失败={}",
                tenantId, countByTenant(tenantId), sent, failed);

        return new Delivery(sent, failed);
    }

    /**
     * 一个薄封装一个记录会送了几次的方法
     * */
    public int sendToTenant(Long tenantId, String payload) {
        return sendDetailed(tenantId, payload).sent();
    }

    //发送失败后尝试关闭连接
    private void closeAfterSendFailure(WebSocketSession session) {
        try {
            if (session.isOpen()) {
                session.close(CloseStatus.SERVER_ERROR);
            }
        } catch (IOException | IllegalStateException e) {
            log.warn("关闭失败 sessionId={}", session.getId(), e);
        }
    }
}
