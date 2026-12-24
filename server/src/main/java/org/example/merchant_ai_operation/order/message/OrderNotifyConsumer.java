package org.example.merchant_ai_operation.order.message;


import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.merchant_ai_operation.config.RabbitMqConfig;
import org.example.merchant_ai_operation.order.entity.CommerceOrder;
import org.example.merchant_ai_operation.order.mapper.CommerceOrderMapper;
import org.example.merchant_ai_operation.websocket.ShopSessionRegistry;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import com.rabbitmq.client.Channel;
import org.springframework.amqp.core.Message;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import tools.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.Map;


@Slf4j
@Component
@RequiredArgsConstructor
public class OrderNotifyConsumer {
    private final ObjectMapper objectMapper;
    private final CommerceOrderMapper commerceOrderMapper;
    private final ShopSessionRegistry sessionRegistry;

    //承载payload的record类
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record OrderNotifyMessage(
            Long orderId,
            String orderNo){}

    //监听ORDER_NOTIFY_QUEUE这个队列,有消息就调用这个方法
    @RabbitListener(
            queues = RabbitMqConfig.ORDER_NOTIFY_QUEUE,
            autoStartup = "${app.rabbitmq.order-notify.enabled:false}"
    )
    public void handleOrderNotify(Message message, Channel channel) throws IOException {

        long deliveryTag = message.getMessageProperties().getDeliveryTag();

        try {
            push(message);
        } catch (RuntimeException e) {

            log.error("订单通知处理失败，messageId={}",
                    message.getMessageProperties().getMessageId(), e);

            channel.basicReject(deliveryTag, false);
            return;
        }

        channel.basicAck(deliveryTag, false);
    }


    private void push(Message message) {

        // 将消息体转换为 JSON 字符串
        String payload = new String(
                message.getBody(), StandardCharsets.UTF_8
        );

        // 将 JSON 字符串反序列化为订单事件对象
        OrderNotifyMessage event =
                objectMapper.readValue(payload, OrderNotifyMessage.class);

        // 校验消息内容
        if (event == null || event.orderId() == null
                || event.orderNo() == null || event.orderNo().isBlank()) {
            throw new IllegalArgumentException("订单通知消息缺少订单 ID 或订单号");
        }

        // 查询订单所属店铺
        CommerceOrder order = commerceOrderMapper.selectById(event.orderId());

        if (order == null || order.getTenantId() == null
                || !event.orderNo().equals(order.getOrderNo())) {
            throw new IllegalStateException("订单不存在或订单信息不匹配");
        }

        Long tenantId = order.getTenantId();

        // 构建 WebSocket 通知消息
        String notificationJson = objectMapper.writeValueAsString(
                Map.of(
                        "type", "ORDER_NOTIFICATION",
                        "orderNo", order.getOrderNo(),
                        "message", "您有一笔新订单，请及时处理",
                        "tenantId", tenantId,
                        "sentAt", Instant.now().toString()
                )
        );

        // 推送消息并获取发送结果
        ShopSessionRegistry.Delivery result = sessionRegistry.sendDetailed(tenantId, notificationJson);

        log.info("订单通知 tenantId={}, orderNo={}, sent={}, failed={}",
                tenantId, order.getOrderNo(),
                result.sent(), result.failed());

        // 存在发送失败的连接
        if (result.failed() > 0) {
            throw new IllegalStateException("WebSocket 消息发送失败");
        }

        // 当前实例没有可发送的在线连接
        if (result.sent() == 0) {
            log.info("当前实例无可用连接，tenantId={}", tenantId);
        }
    }

}
