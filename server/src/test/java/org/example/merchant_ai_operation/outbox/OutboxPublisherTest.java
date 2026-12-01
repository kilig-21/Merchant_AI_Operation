package org.example.merchant_ai_operation.outbox;

import org.example.merchant_ai_operation.outbox.entity.OutboxEvent;
import org.example.merchant_ai_operation.config.RabbitMqConfig;
import org.example.merchant_ai_operation.outbox.mapper.OutboxEventMapper;
import org.example.merchant_ai_operation.outbox.service.OutboxPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {
    @Mock OutboxEventMapper mapper;
    @Mock RabbitTemplate template;
    OutboxPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new OutboxPublisher(mapper, template, 200, 20);
    }

    private OutboxEvent event(long id) {
        OutboxEvent event = new OutboxEvent();
        event.setId(id);
        event.setEventId("event-" + id);
        event.setEventType("PROMOTION_ORDER_CREATE");
        event.setPayload("{}");
        return event;
    }

    @Test
    void sendsWholeBatchBeforeWaitingForConfirmations() {
        var events = List.of(event(1), event(2));
        when(mapper.selectPendingEvents(200)).thenReturn(events);
        List<CorrelationData> outstanding = new ArrayList<>();
        doAnswer(invocation -> {
            outstanding.add(invocation.getArgument(4));
            // No event can be confirmed until both have actually been sent.
            if (outstanding.size() == 2) {
                outstanding.forEach(cd -> cd.getFuture().complete(new CorrelationData.Confirm(true, null)));
            }
            return null;
        }).when(template).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class), any(CorrelationData.class));

        publisher.publishPendingEvents();

        verify(mapper).markPublishedBatch(events);
        verify(mapper, never()).markPublished(anyLong(), anyString());
    }

    @Test
    void brokerAckWithUnroutableReturnMustRemainPending() {
        when(mapper.selectPendingEvents(200)).thenReturn(List.of(event(1)));
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(4);
            cd.setReturned(new ReturnedMessage(new Message("{}".getBytes(StandardCharsets.UTF_8)),
                    312, "NO_ROUTE", "exchange", "routing-key"));
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(template).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class), any(CorrelationData.class));

        publisher.publishPendingEvents();

        verify(mapper, never()).markPublishedBatch(anyList());
    }

    @Test
    void onlyConfirmedMessagesAreMarkedWhenBatchContainsNackTimeoutAndException() {
        var events = List.of(event(1), event(2), event(3), event(4));
        when(mapper.selectPendingEvents(200)).thenReturn(events);
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(4);
            switch (cd.getId()) {
                case "event-1" -> cd.getFuture().complete(new CorrelationData.Confirm(true, null));
                case "event-2" -> cd.getFuture().complete(new CorrelationData.Confirm(false, "nack"));
                case "event-3" -> cd.getFuture().completeExceptionally(new IllegalStateException("connection lost"));
                default -> { } // No confirmation: retry after the single batch deadline.
            }
            return null;
        }).when(template).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class), any(CorrelationData.class));

        publisher.publishPendingEvents();

        verify(mapper).markPublishedBatch(List.of(events.getFirst()));
    }

    @Test
    void sendFailureDoesNotBlockOtherMessagesInBatch() {
        var events = List.of(event(1), event(2));
        when(mapper.selectPendingEvents(200)).thenReturn(events);
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(4);
            if (cd.getId().equals("event-1")) throw new IllegalStateException("send failed");
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(template).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class), any(CorrelationData.class));

        publisher.publishPendingEvents();

        verify(mapper).markPublishedBatch(List.of(events.get(1)));
    }

    @Test
    void databaseMarkFailureCanReplayTheSameEventsOnNextScan() {
        var events = List.of(event(1));
        when(mapper.selectPendingEvents(200)).thenReturn(events);
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(4);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(template).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class), any(CorrelationData.class));
        when(mapper.markPublishedBatch(events)).thenThrow(new IllegalStateException("database down")).thenReturn(1);

        publisher.publishPendingEvents();
        publisher.publishPendingEvents();

        verify(mapper, times(2)).markPublishedBatch(events);
        verify(template, times(2)).convertAndSend(anyString(), anyString(), any(), any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void ordinaryOrderEventsKeepTheirRouteAndPersistentMessageMetadata() {
        var event = event(1);
        event.setEventType("ORDER_CREATED");
        when(mapper.selectPendingEvents(200)).thenReturn(List.of(event));
        doAnswer(invocation -> {
            MessagePostProcessor processor = invocation.getArgument(3);
            Message message = processor.postProcessMessage(new Message(new byte[0]));
            assertEquals("event-1", message.getMessageProperties().getMessageId());
            assertEquals("ORDER_CREATED", message.getMessageProperties().getType());
            assertEquals(MessageDeliveryMode.PERSISTENT, message.getMessageProperties().getDeliveryMode());
            CorrelationData cd = invocation.getArgument(4);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(template).convertAndSend(eq(RabbitMqConfig.ORDER_EXCHANGE), eq(RabbitMqConfig.ORDER_CREATED_KEY),
                any(), any(MessagePostProcessor.class), any(CorrelationData.class));

        publisher.publishPendingEvents();

        verify(mapper).markPublishedBatch(List.of(event));
    }

    @Test
    void rejectsUnboundedOrInvalidSettings() {
        assertThrows(IllegalArgumentException.class, () -> new OutboxPublisher(mapper, template, 1001, 5000));
        assertThrows(IllegalArgumentException.class, () -> new OutboxPublisher(mapper, template, 0, 5000));
        assertThrows(IllegalArgumentException.class, () -> new OutboxPublisher(mapper, template, 200, 0));
    }
}
