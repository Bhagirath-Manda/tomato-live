package com.tomato.live;

import com.tomato.live.common.ApiException;
import com.tomato.live.domain.OrderStateMachine;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderStateMachineTest {

    @Test
    void allowsHappyPathWhenPaymentSucceeded() {
        assertDoesNotThrow(() -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.ACCEPTED, PaymentStatus.SUCCEEDED));
        assertDoesNotThrow(() -> OrderStateMachine.validateTransition(
                OrderStatus.ACCEPTED, OrderStatus.READY, PaymentStatus.SUCCEEDED));
        assertDoesNotThrow(() -> OrderStateMachine.validateTransition(
                OrderStatus.READY, OrderStatus.PICKED_UP, PaymentStatus.SUCCEEDED));
        assertDoesNotThrow(() -> OrderStateMachine.validateTransition(
                OrderStatus.PICKED_UP, OrderStatus.DELIVERED, PaymentStatus.SUCCEEDED));
    }

    @Test
    void rejectsAcceptBeforePaymentSucceeds() {
        ApiException ex = assertThrows(ApiException.class, () -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.ACCEPTED, PaymentStatus.PENDING));
        assertEquals("PAYMENT_REQUIRED", ex.getCode());

        ApiException failed = assertThrows(ApiException.class, () -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.ACCEPTED, PaymentStatus.FAILED));
        assertEquals("PAYMENT_REQUIRED", failed.getCode());
    }

    @Test
    void rejectsSkippedAndTerminalTransitions() {
        assertFalse(OrderStateMachine.canTransition(OrderStatus.PLACED, OrderStatus.READY));
        assertFalse(OrderStateMachine.canTransition(OrderStatus.PLACED, OrderStatus.PICKED_UP));
        assertFalse(OrderStateMachine.canTransition(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        assertFalse(OrderStateMachine.canTransition(OrderStatus.DELIVERED, OrderStatus.CANCELLED));
        assertFalse(OrderStateMachine.canTransition(OrderStatus.CANCELLED, OrderStatus.ACCEPTED));

        ApiException ex = assertThrows(ApiException.class, () -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.READY, PaymentStatus.SUCCEEDED));
        assertEquals("INVALID_STATE_TRANSITION", ex.getCode());
    }

    @Test
    void allowsCancellationBeforePickupOnly() {
        assertTrue(OrderStateMachine.canTransition(OrderStatus.PLACED, OrderStatus.CANCELLED));
        assertTrue(OrderStateMachine.canTransition(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        assertTrue(OrderStateMachine.canTransition(OrderStatus.READY, OrderStatus.CANCELLED));
        assertFalse(OrderStateMachine.canTransition(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
    }
}
