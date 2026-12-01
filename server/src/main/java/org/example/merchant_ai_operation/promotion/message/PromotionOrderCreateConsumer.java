package org.example.merchant_ai_operation.promotion.message;

import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import com.rabbitmq.client.Channel;
import org.example.merchant_ai_operation.config.RabbitMqConfig;
import org.example.merchant_ai_operation.promotion.compensation.entity.PromotionCompensationRecord;
import org.example.merchant_ai_operation.promotion.compensation.service.PromotionCompensationService;
import org.example.merchant_ai_operation.promotion.dto.PromotionOrderCreateEvent;
import org.example.merchant_ai_operation.promotion.entity.PromotionReservation;
import org.example.merchant_ai_operation.promotion.mapper.PromotionReservationMapper;
import org.example.merchant_ai_operation.promotion.service.PromotionOrderCreationService;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.dao.TransientDataAccessException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Component
@Slf4j
public class PromotionOrderCreateConsumer {

    private final ObjectMapper objectMapper;
    private final PromotionOrderCreationService promotionOrderCreationService;
    private final PromotionReservationMapper promotionReservationMapper;
    private final PromotionCompensationService promotionCompensationService;

    public PromotionOrderCreateConsumer(
            ObjectMapper objectMapper,
            PromotionOrderCreationService promotionOrderCreationService,
            PromotionReservationMapper promotionReservationMapper,
            PromotionCompensationService promotionCompensationService
    ) {
        this.objectMapper = objectMapper;
        this.promotionOrderCreationService = promotionOrderCreationService;
        this.promotionReservationMapper = promotionReservationMapper;
        this.promotionCompensationService = promotionCompensationService;
    }

    //监听队列
    @RabbitListener(queues = RabbitMqConfig.PROMOTION_ORDER_CREATE_QUEUE,
            concurrency = "${app.promotion.order-consumer-concurrency:2}")
    public void handlePromotionOrderCreate(Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        PromotionOrderCreateEvent event = null;

        try {
            String payload = new String(message.getBody(), StandardCharsets.UTF_8);

            //readValue先转化为对象好做事
            event = objectMapper.readValue(
                    payload,
                    PromotionOrderCreateEvent.class
            );

            if (event.reservationId() == null || event.reservationId().isBlank()) {
                throw new IllegalArgumentException("促销建单消息缺少 reservationId");
            }

            createWithTransientRetry(event.reservationId());

            //返回回去,就是消息处理完了
            channel.basicAck(deliveryTag, false);
        } catch (Exception e) {
            log.error("促销建单失败，reservationId={}", event == null ? null : event.reservationId(), e);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (e instanceof TransientDataAccessException || e instanceof InterruptedException) {
                // Database deadlocks/timeouts should not permanently cancel a valid qualification.
                channel.basicNack(deliveryTag, false, true);
                return;
            }

            /* 链路:
            * 建单失败
            → 根据 reservationId 查资格
            → 确认资格仍是 PENDING_ORDER
            → 新事务写入 PENDING 补偿记录
            → RabbitMQ 消息 reject
            * */

            try {
                //先查是否有资格
                if (event != null
                        && event.reservationId() != null
                        && !event.reservationId().isBlank()
                ) {
                    //确认有资格就写进补偿记录->继续补偿
                    PromotionReservation reservation = promotionReservationMapper
                            .selectByReservationIdForUpdate(
                                    event.reservationId()
                            );

                    if (reservation != null
                            && "PENDING_ORDER".equals(reservation.getStatus())//只有资格仍然是 PENDING_ORDER，才登记补偿
                    ) {
                        String reason = e.getMessage() == null
                                ? e.getClass().getSimpleName()
                                : e.getMessage();

                        //先看记录->写进记录表
                        PromotionCompensationRecord record =
                                promotionCompensationService
                                        .createPendingOrderCreateFailure(
                                                reservation,
                                                reason
                                        );
                        //执行补偿脚本
                        promotionCompensationService.executePendingCompensation(record);
                    }
                }
            } catch (RuntimeException compensationFailure) {
                // Never leave a delivery indefinitely unacknowledged when compensation fails.
                log.error("促销补偿失败，消息重新入队，reservationId={}",
                        event == null ? null : event.reservationId(), compensationFailure);
                channel.basicNack(deliveryTag, false, true);
                return;
            }
            channel.basicReject(deliveryTag, false);
        }
    }

    private void createWithTransientRetry(String reservationId) throws InterruptedException {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                // Each call crosses the transactional service proxy and gets a fresh transaction.
                promotionOrderCreationService.createOrderFromReservation(reservationId);
                return;
            } catch (TransientDataAccessException e) {
                if (attempt == 3) {
                    throw e;
                }
                Thread.sleep(100L * attempt);
            }
        }
    }
}
