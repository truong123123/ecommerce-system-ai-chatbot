package com.store.service;

import com.store.entity.OrderStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderStatusTransitionPolicyTest {

    @Test
    @DisplayName("Chặn xác nhận tay đơn VNPAY đang pending_payment (bắt buộc qua IPN)")
    void pendingPayment_vnpay_blocksManualConfirmAndPaid() {
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.pending_payment, OrderStatus.confirmed, "VNPAY")).isFalse();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.pending_payment, OrderStatus.paid, "VNPAY")).isFalse();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.pending_payment, OrderStatus.cancelled, "VNPAY")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.pending_payment, OrderStatus.expired, "VNPAY")).isTrue();

        assertThatThrownBy(() -> OrderStatusTransitionPolicy.validate(OrderStatus.pending_payment, OrderStatus.paid, "VNPAY"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Cho phép xác nhận tay đơn BANK_QR và STORE")
    void bankQrAndStore_allowExpectedForwardTransitions() {
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.pending_payment, OrderStatus.confirmed, "BANK_QR")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.pending_payment, OrderStatus.paid, "BANK_QR")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.confirmed, OrderStatus.paid, "STORE")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.paid, OrderStatus.processing, "VNPAY")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.processing, OrderStatus.shipped, "VNPAY")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.shipped, OrderStatus.completed, "VNPAY")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.completed, OrderStatus.returned, "VNPAY")).isTrue();
    }

    @Test
    @DisplayName("fulfillment_hold chỉ cho phép đóng sang cancelled hoặc returned")
    void fulfillmentHold_onlyAllowsCancelledOrReturned() {
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.fulfillment_hold, OrderStatus.cancelled, "VNPAY")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.fulfillment_hold, OrderStatus.returned, "VNPAY")).isTrue();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.fulfillment_hold, OrderStatus.paid, "VNPAY")).isFalse();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.fulfillment_hold, OrderStatus.processing, "VNPAY")).isFalse();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.fulfillment_hold, OrderStatus.shipped, "VNPAY")).isFalse();
        assertThat(OrderStatusTransitionPolicy.isAllowed(OrderStatus.fulfillment_hold, OrderStatus.completed, "VNPAY")).isFalse();
    }

    @Test
    @DisplayName("Trạng thái terminal (cancelled, expired, returned) không được quay lại bất kỳ trạng thái nào khác")
    void terminalStatuses_cannotTransitionBack() {
        for (OrderStatus terminal : new OrderStatus[]{OrderStatus.cancelled, OrderStatus.expired, OrderStatus.returned}) {
            assertThat(OrderStatusTransitionPolicy.isAllowed(terminal, terminal, "VNPAY")).isTrue();
            for (OrderStatus target : OrderStatus.values()) {
                if (target != terminal) {
                    assertThat(OrderStatusTransitionPolicy.isAllowed(terminal, target, "STORE")).isFalse();
                    assertThat(OrderStatusTransitionPolicy.isAllowed(terminal, target, "VNPAY")).isFalse();
                }
            }
        }
    }
}
