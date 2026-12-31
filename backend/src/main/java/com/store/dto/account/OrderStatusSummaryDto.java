package com.store.dto.account;

import lombok.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OrderStatusSummaryDto {
    private String orderCode;
    private String status;
    private String statusLabel;
    private BigDecimal totalAmount;
    private String paymentMethod;
    private String paymentStatus;
    private String receiveType;
    private OffsetDateTime orderDate;
    private OffsetDateTime expiresAt;
}
