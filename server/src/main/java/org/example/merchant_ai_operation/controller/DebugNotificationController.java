package org.example.merchant_ai_operation.controller;

import jakarta.validation.Valid;
import org.example.merchant_ai_operation.common.ApiResponse;
import org.example.merchant_ai_operation.common.BizException;
import org.example.merchant_ai_operation.websocket.ShopSessionRegistry;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;

/**
 * 只在 dev profile 下注册的调试接口：向指定店铺的在线 WebSocket 连接推送一条模拟通知。
 */
@RestController
@RequestMapping("/api/debug/ws")
@Profile("dev")
public class DebugNotificationController {

    private final ShopSessionRegistry sessionRegistry;
    private final ObjectMapper objectMapper;

    public DebugNotificationController(ShopSessionRegistry sessionRegistry,
                                       ObjectMapper objectMapper) {
        this.sessionRegistry = sessionRegistry;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/notify")
    public ApiResponse<Map<String, Object>> notifyShop(
            @Valid @RequestBody DebugNotificationRequest request) {

        String message = (request.message() == null || request.message().isBlank())
                ? "您有一笔新订单，请及时处理"
                : request.message();

        String payload;
        try {
            payload = objectMapper.writeValueAsString(Map.of(
                    "type", "ORDER_NOTIFICATION",
                    "orderNo", request.orderNo(),
                    "message", message,
                    "tenantId", request.tenantId(),
                    "sentAt", Instant.now().toString()
            ));
        } catch (JacksonException e) {
            throw new BizException("模拟通知序列化失败");
        }

        // 只按服务端传入的 tenantId 查连接，不读取请求里的任何其他身份字段
        int sent = sessionRegistry.sendToTenant(request.tenantId(), payload);

        return ApiResponse.ok(Map.of(
                "tenantId", request.tenantId(),
                "orderNo", request.orderNo(),
                "sentConnections", sent
        ));
    }
}
