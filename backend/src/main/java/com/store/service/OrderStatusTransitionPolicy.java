package com.store.service;

import com.store.entity.OrderStatus;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Ma trận chuyển trạng thái đơn hàng chuẩn dựa trên enum OrderStatus thực tế.
 * Lưu ý: Enum hiện tại không có "delivered"; luồng đi shipped -> completed / returned.
 */
public final class OrderStatusTransitionPolicy {

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(OrderStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(OrderStatus.pending, EnumSet.of(
                OrderStatus.confirmed,
                OrderStatus.paid,
                OrderStatus.cancelled
        ));
        ALLOWED_TRANSITIONS.put(OrderStatus.pending_payment, EnumSet.of(
                OrderStatus.confirmed,
                OrderStatus.paid,
                OrderStatus.cancelled,
                OrderStatus.expired
        ));
        ALLOWED_TRANSITIONS.put(OrderStatus.confirmed, EnumSet.of(
                OrderStatus.paid,
                OrderStatus.processing,
                OrderStatus.cancelled,
                OrderStatus.expired
        ));
        ALLOWED_TRANSITIONS.put(OrderStatus.paid, EnumSet.of(
                OrderStatus.processing,
                OrderStatus.shipped,
                OrderStatus.completed,
                OrderStatus.cancelled,
                OrderStatus.returned
        ));
        ALLOWED_TRANSITIONS.put(OrderStatus.processing, EnumSet.of(
                OrderStatus.shipped,
                OrderStatus.completed,
                OrderStatus.cancelled,
                OrderStatus.returned
        ));
        ALLOWED_TRANSITIONS.put(OrderStatus.shipped, EnumSet.of(
                OrderStatus.completed,
                OrderStatus.returned
        ));
        ALLOWED_TRANSITIONS.put(OrderStatus.completed, EnumSet.of(
                OrderStatus.returned
        ));
        // fulfillment_hold chỉ được đóng sang cancelled hoặc returned sau quy trình xử lý/hoàn tiền thủ công
        ALLOWED_TRANSITIONS.put(OrderStatus.fulfillment_hold, EnumSet.of(
                OrderStatus.cancelled,
                OrderStatus.returned
        ));
        // Các trạng thái terminal không được phép chuyển ngược về trạng thái hoạt động
        ALLOWED_TRANSITIONS.put(OrderStatus.cancelled, EnumSet.noneOf(OrderStatus.class));
        ALLOWED_TRANSITIONS.put(OrderStatus.expired, EnumSet.noneOf(OrderStatus.class));
        ALLOWED_TRANSITIONS.put(OrderStatus.returned, EnumSet.noneOf(OrderStatus.class));
    }

    private OrderStatusTransitionPolicy() {
    }

    public static boolean isAllowed(OrderStatus from, OrderStatus to, String paymentMethod) {
        if (from == null || to == null) {
            return false;
        }
        if (from == to) {
            return true;
        }
        Set<OrderStatus> targets = ALLOWED_TRANSITIONS.getOrDefault(from, Set.of());
        if (!targets.contains(to)) {
            return false;
        }
        // Chặn xác nhận tay đơn VNPAY đang pending_payment (bắt buộc qua IPN có chữ ký hợp lệ)
        if (from == OrderStatus.pending_payment
                && (to == OrderStatus.confirmed || to == OrderStatus.paid)
                && paymentMethod != null
                && "VNPAY".equalsIgnoreCase(paymentMethod.trim())) {
            return false;
        }
        return true;
    }

    public static void validate(OrderStatus from, OrderStatus to, String paymentMethod) {
        if (!isAllowed(from, to, paymentMethod)) {
            if (from == OrderStatus.pending_payment
                    && (to == OrderStatus.confirmed || to == OrderStatus.paid)
                    && paymentMethod != null
                    && "VNPAY".equalsIgnoreCase(paymentMethod.trim())) {
                throw new IllegalStateException(
                        "Đơn hàng VNPAY đang chờ thanh toán không thể tự xác nhận tay. Trạng thái sẽ tự cập nhật qua IPN hợp lệ."
                );
            }
            throw new IllegalStateException(
                    "Không thể chuyển trạng thái đơn hàng từ " + from + " sang " + to + "."
            );
        }
    }

    public static Set<OrderStatus> allowedTargets(OrderStatus from, String paymentMethod) {
        Set<OrderStatus> result = EnumSet.noneOf(OrderStatus.class);
        for (OrderStatus candidate : ALLOWED_TRANSITIONS.getOrDefault(from, Set.of())) {
            if (isAllowed(from, candidate, paymentMethod)) {
                result.add(candidate);
            }
        }
        return result;
    }
}
