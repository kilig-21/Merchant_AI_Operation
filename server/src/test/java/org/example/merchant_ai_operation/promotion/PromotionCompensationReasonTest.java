package org.example.merchant_ai_operation.promotion;

import org.example.merchant_ai_operation.promotion.compensation.mapper.PromotionCompensationRecordMapper;
import org.example.merchant_ai_operation.promotion.compensation.service.PromotionCompensationService;
import org.example.merchant_ai_operation.promotion.entity.PromotionReservation;
import org.example.merchant_ai_operation.promotion.mapper.PromotionReservationMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PromotionCompensationReasonTest {
    @Test
    void longUnicodeExceptionCanFitTheDatabaseColumnWithoutSplittingCharacters() {
        var mapper = mock(PromotionCompensationRecordMapper.class);
        when(mapper.insert(any())).thenReturn(1);
        var service = new PromotionCompensationService(mock(StringRedisTemplate.class),
                new DefaultRedisScript<>(), mapper, mock(PromotionReservationMapper.class));
        var reservation = new PromotionReservation();
        reservation.setReservationId("r-1");
        reservation.setQuantity(1);
        var record = service.createPendingOrderCreateFailure(reservation, "😀".repeat(300));
        assertEquals(255, record.getReason().codePointCount(0, record.getReason().length()));
        assertEquals("😀".repeat(255), record.getReason());
        verify(mapper).insert(record);
    }

    @Test
    void missingReasonStillProducesAValidNonNullRecord() {
        var mapper = mock(PromotionCompensationRecordMapper.class);
        when(mapper.insert(any())).thenReturn(1);
        var service = new PromotionCompensationService(mock(StringRedisTemplate.class),
                new DefaultRedisScript<>(), mapper, mock(PromotionReservationMapper.class));
        var reservation = new PromotionReservation();
        reservation.setQuantity(1);
        assertFalse(service.createPendingOrderCreateFailure(reservation, null).getReason().isBlank());
    }
}
