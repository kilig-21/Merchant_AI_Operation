package org.example.merchant_ai_operation.controller;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 开发环境模拟通知请求体。
 */
public record DebugNotificationRequest(
        @NotNull(message = "tenantId 不能为空")
        Long tenantId,

        @NotBlank(message = "orderNo 不能为空")
        String orderNo,

        String message
) {
}
