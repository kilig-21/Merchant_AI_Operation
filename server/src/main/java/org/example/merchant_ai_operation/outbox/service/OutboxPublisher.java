package org.example.merchant_ai_operation.outbox.service;

import lombok.extern.slf4j.Slf4j;
import org.example.merchant_ai_operation.config.RabbitMqConfig;
import org.example.merchant_ai_operation.outbox.entity.OutboxEvent;
import org.example.merchant_ai_operation.outbox.mapper.OutboxEventMapper;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 有界批量发布：先发送整批，再等整批确认；失败、超时、退回的事件保留 PENDING。
 * MQ 已接收但数据库标记失败时可能重复发送，消费者仍必须保持幂等。
 */
@Component
@Slf4j
public class OutboxPublisher {
    private final OutboxEventMapper outboxEventMapper;
    private final RabbitTemplate rabbitTemplate;
    private final int batchSize;
    private final long confirmTimeoutMillis;

    public OutboxPublisher(
            OutboxEventMapper outboxEventMapper,
            RabbitTemplate rabbitTemplate,
            @Value("${app.outbox.batch-size:200}") int batchSize,
            @Value("${app.outbox.confirm-timeout-ms:5000}") long confirmTimeoutMillis) {
        if (batchSize < 1 || batchSize > 1000 || confirmTimeoutMillis < 1) {
            throw new IllegalArgumentException("Outbox 批量大小须为 1~1000，确认超时须大于 0");
        }
        this.outboxEventMapper = outboxEventMapper;
        this.rabbitTemplate = rabbitTemplate;
        this.batchSize = batchSize;
        this.confirmTimeoutMillis = confirmTimeoutMillis;
    }

    // fixedDelay 从上一批处理结束起计算；单批有界，不创建无限后台线程。
    @Scheduled(fixedDelayString = "${app.outbox.publish-delay-ms:200}")
    public void publishPendingEvents() {
        try {
            List<OutboxEvent> events = outboxEventMapper.selectPendingEvents(batchSize);
            if (events.isEmpty()) {
                return;
            }
            List<Publication> publications = new ArrayList<>();
            for (OutboxEvent event : events) {
                try {
                    publications.add(send(event));
                } catch (RuntimeException e) {
                    log.error("Outbox 发送失败，保留待重试，eventId={}", event.getEventId(), e);
                }
            }
            waitForBatch(publications);

            List<OutboxEvent> confirmed = new ArrayList<>();
            for (Publication publication : publications) {
                var future = publication.correlation().getFuture();
                if (!future.isDone() || future.isCompletedExceptionally() || future.isCancelled()) {
                    continue;
                }
                CorrelationData.Confirm confirm = future.getNow(null);
                // Broker ack alone is insufficient: mandatory messages may be returned as unroutable.
                if (confirm != null && confirm.ack() && publication.correlation().getReturned() == null) {
                    confirmed.add(publication.event());
                } else {
                    log.warn("Outbox 未成功路由或收到 nack，保留待重试，eventId={}",
                            publication.event().getEventId());
                }
            }
            if (!confirmed.isEmpty()) {
                int updated = outboxEventMapper.markPublishedBatch(confirmed);
                log.info("Outbox 批量发布：扫描={}，确认={}，更新={}", events.size(), confirmed.size(), updated);
            }
        } catch (Exception e) {
            // Database failure after publish leaves events pending; replay needs consumer idempotency.
            log.error("Outbox 批量发布失败，未标记的事件将在后续扫描重试", e);
        }
    }

    private Publication send(OutboxEvent event) {
        EventDestination destination = resolveDestination(event);
        CorrelationData correlation = new CorrelationData(event.getEventId());
        rabbitTemplate.convertAndSend(destination.exchange(), destination.routingKey(), event.getPayload(),
                message -> {
                    message.getMessageProperties().setMessageId(event.getEventId());
                    message.getMessageProperties().setType(event.getEventType());
                    message.getMessageProperties().setContentType("application/json");
                    message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                    return message;
                }, correlation);
        return new Publication(event, correlation);
    }

    private void waitForBatch(List<Publication> publications) {
        CompletableFuture<?>[] futures = publications.stream()
                .map(publication -> publication.correlation().getFuture())
                .toArray(CompletableFuture<?>[]::new);
        try {
            // One timeout for the whole batch, not five seconds per event.
            CompletableFuture.allOf(futures).get(confirmTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            log.warn("Outbox 批次存在未确认事件，已确认部分仍可落库，其余保留待重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Outbox 等待确认被中断，未确认事件保留待重试");
        }
    }

    private EventDestination resolveDestination(OutboxEvent event) {
        return switch (event.getEventType()) {
            case "ORDER_CREATED" -> new EventDestination(RabbitMqConfig.ORDER_EXCHANGE, RabbitMqConfig.ORDER_CREATED_KEY);
            case "PROMOTION_ORDER_CREATE" -> new EventDestination(RabbitMqConfig.PROMOTION_EXCHANGE, RabbitMqConfig.PROMOTION_ORDER_CREATE_KEY);
            default -> throw new IllegalArgumentException("不支持的 Outbox 事件类型：" + event.getEventType());
        };
    }

    private record Publication(OutboxEvent event, CorrelationData correlation) { }
    private record EventDestination(String exchange, String routingKey) { }
}
