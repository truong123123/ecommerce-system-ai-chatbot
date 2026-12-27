package com.store.dto.order;

import com.store.entity.Customer;
import com.store.entity.Order;
import com.store.entity.OrderItem;
import com.store.entity.ProductVariant;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OrderDto {
    private Long orderId;
    private String orderCode;
    private OrderCustomerDto customer;
    private Long addressId;
    private Integer couponId;
    private Integer staffId;
    private OffsetDateTime orderDate;
    private String status;
    private BigDecimal subtotal;
    private BigDecimal discountAmount;
    private BigDecimal shippingFee;
    private BigDecimal totalAmount;
    private String receiveType;
    private Integer storeId;
    private String shippingProvince;
    private String shippingDistrict;
    private String shippingWard;
    private String shippingStreet;
    private String customerName;
    private String customerPhone;
    private String customerEmail;
    private Boolean needInvoice;
    private String paymentMethod;
    private BigDecimal voucherDiscount;
    private OffsetDateTime expiresAt;
    private OffsetDateTime updatedAt;
    private String note;
    private String channel;
    @Builder.Default
    private List<OrderItemDto> items = new ArrayList<>();

    public static OrderDto fromEntity(Order order) {
        if (order == null) {
            return null;
        }
        List<OrderItemDto> itemDtos = new ArrayList<>();
        if (order.getItems() != null) {
            for (OrderItem item : order.getItems()) {
                itemDtos.add(OrderItemDto.fromEntity(item));
            }
        }
        return OrderDto.builder()
                .orderId(order.getOrderId())
                .orderCode(order.getOrderCode())
                .customer(OrderCustomerDto.fromEntity(order.getCustomer()))
                .addressId(order.getAddressId())
                .couponId(order.getCouponId())
                .staffId(order.getStaffId())
                .orderDate(order.getOrderDate())
                .status(order.getStatus() != null ? order.getStatus().name() : null)
                .subtotal(order.getSubtotal())
                .discountAmount(order.getDiscountAmount())
                .shippingFee(order.getShippingFee())
                .totalAmount(order.getTotalAmount())
                .receiveType(order.getReceiveType())
                .storeId(order.getStoreId())
                .shippingProvince(order.getShippingProvince())
                .shippingDistrict(order.getShippingDistrict())
                .shippingWard(order.getShippingWard())
                .shippingStreet(order.getShippingStreet())
                .customerName(order.getCustomerName())
                .customerPhone(order.getCustomerPhone())
                .customerEmail(order.getCustomerEmail())
                .needInvoice(order.getNeedInvoice())
                .paymentMethod(order.getPaymentMethod())
                .voucherDiscount(order.getVoucherDiscount())
                .expiresAt(order.getExpiresAt())
                .updatedAt(order.getUpdatedAt())
                .note(order.getNote())
                .channel(order.getChannel())
                .items(itemDtos)
                .build();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class OrderCustomerDto {
        private Long customerId;
        private String fullName;
        private String email;
        private String phone;
        private String gender;
        private LocalDate birthDate;
        private Integer loyaltyPoints;
        private Boolean isActive;

        public static OrderCustomerDto fromEntity(Customer customer) {
            if (customer == null) {
                return null;
            }
            return OrderCustomerDto.builder()
                    .customerId(customer.getCustomerId())
                    .fullName(customer.getFullName())
                    .email(customer.getEmail())
                    .phone(customer.getPhone())
                    .gender(customer.getGender())
                    .birthDate(customer.getBirthDate())
                    .loyaltyPoints(customer.getLoyaltyPoints())
                    .isActive(customer.getIsActive())
                    .build();
        }
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class OrderItemDto {
        private Long orderItemId;
        private Integer quantity;
        private BigDecimal unitPrice;
        private BigDecimal lineTotal;
        private String productNameSnapshot;
        private String productImageSnapshot;
        private BigDecimal originalPrice;
        private BigDecimal salePrice;
        private Long flashSaleItemId;
        private OrderVariantDto variant;

        public static OrderItemDto fromEntity(OrderItem item) {
            if (item == null) {
                return null;
            }
            BigDecimal lineTotal = item.getLineTotal();
            if (lineTotal == null && item.getUnitPrice() != null && item.getQuantity() != null) {
                lineTotal = item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity()));
            }
            return OrderItemDto.builder()
                    .orderItemId(item.getOrderItemId())
                    .quantity(item.getQuantity())
                    .unitPrice(item.getUnitPrice())
                    .lineTotal(lineTotal)
                    .productNameSnapshot(item.getProductNameSnapshot())
                    .productImageSnapshot(item.getProductImageSnapshot())
                    .originalPrice(item.getOriginalPrice())
                    .salePrice(item.getSalePrice())
                    .flashSaleItemId(item.getFlashSaleItemId())
                    .variant(OrderVariantDto.fromEntity(item.getVariant()))
                    .build();
        }
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class OrderVariantDto {
        private Long variantId;
        private String sku;
        private Map<String, Object> attributes;
        private BigDecimal salePrice;
        private Boolean isActive;

        public static OrderVariantDto fromEntity(ProductVariant variant) {
            if (variant == null) {
                return null;
            }
            return OrderVariantDto.builder()
                    .variantId(variant.getVariantId())
                    .sku(variant.getSku())
                    .attributes(variant.getAttributes())
                    .salePrice(variant.getSalePrice())
                    .isActive(variant.getIsActive())
                    .build();
        }
    }
}
