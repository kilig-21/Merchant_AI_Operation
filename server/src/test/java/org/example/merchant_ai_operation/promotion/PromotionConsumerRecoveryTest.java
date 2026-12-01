package org.example.merchant_ai_operation.promotion;

import com.rabbitmq.client.Channel;
import org.example.merchant_ai_operation.common.BizException;
import org.example.merchant_ai_operation.promotion.compensation.entity.PromotionCompensationRecord;
import org.example.merchant_ai_operation.promotion.compensation.service.PromotionCompensationService;
import org.example.merchant_ai_operation.promotion.entity.PromotionReservation;
import org.example.merchant_ai_operation.promotion.mapper.PromotionReservationMapper;
import org.example.merchant_ai_operation.promotion.message.PromotionOrderCreateConsumer;
import org.example.merchant_ai_operation.promotion.service.PromotionOrderCreationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.dao.CannotAcquireLockException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PromotionConsumerRecoveryTest {
    @Mock PromotionOrderCreationService orders;
    @Mock PromotionReservationMapper reservations;
    @Mock PromotionCompensationService compensation;
    @Mock Channel channel;
    PromotionOrderCreateConsumer consumer;
    Message message;

    @BeforeEach
    void setUp() {
        consumer = new PromotionOrderCreateConsumer(new ObjectMapper(), orders, reservations, compensation);
        message = new Message("{\"reservationId\":\"r-1\"}".getBytes(StandardCharsets.UTF_8));
        message.getMessageProperties().setDeliveryTag(17L);
    }

    @Test
    void deadlockRetriesFreshTransactionBeforeAcknowledging() throws Exception {
        doThrow(new CannotAcquireLockException("deadlock")).doNothing().when(orders).createOrderFromReservation("r-1");
        consumer.handlePromotionOrderCreate(message, channel);
        verify(orders, times(2)).createOrderFromReservation("r-1");
        verify(channel).basicAck(17L, false);
        verifyNoInteractions(compensation);
    }

    @Test
    void exhaustedTransientFailureRequeuesRatherThanCancellingQualification() throws Exception {
        doThrow(new CannotAcquireLockException("database unavailable")).when(orders).createOrderFromReservation("r-1");
        consumer.handlePromotionOrderCreate(message, channel);
        verify(orders, times(3)).createOrderFromReservation("r-1");
        verify(channel).basicNack(17L, false, true);
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
        verifyNoInteractions(compensation);
    }

    private PromotionCompensationRecord pendingCompensation() {
        doThrow(new BizException(409, "permanent failure")).when(orders).createOrderFromReservation("r-1");
        PromotionReservation reservation = new PromotionReservation();
        reservation.setReservationId("r-1");
        reservation.setStatus("PENDING_ORDER");
        when(reservations.selectByReservationIdForUpdate("r-1")).thenReturn(reservation);
        PromotionCompensationRecord record = new PromotionCompensationRecord();
        when(compensation.createPendingOrderCreateFailure(eq(reservation), anyString())).thenReturn(record);
        return record;
    }

    @Test
    void compensationFailureExplicitlyRequeuesDelivery() throws Exception {
        var record = pendingCompensation();
        doThrow(new IllegalStateException("Redis unavailable")).when(compensation).executePendingCompensation(record);
        consumer.handlePromotionOrderCreate(message, channel);
        verify(channel).basicNack(17L, false, true);
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
    }

    @Test
    void permanentFailureIsRejectedOnlyAfterCompensationCompletes() throws Exception {
        var record = pendingCompensation();
        consumer.handlePromotionOrderCreate(message, channel);
        var sequence = inOrder(compensation, channel);
        sequence.verify(compensation).createPendingOrderCreateFailure(any(), anyString());
        sequence.verify(compensation).executePendingCompensation(record);
        sequence.verify(channel).basicReject(17L, false);
    }
}
