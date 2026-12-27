package com.store.dto.admin;

import com.store.entity.ChatMessage;
import com.store.entity.Customer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AdminChatMessageDto {
    private Long id;
    private UUID sessionId;
    private Long customerId;
    private String customerName;
    private String customerEmail;
    private String role;
    private String content;
    private String toolName;
    private String model;
    private Integer latencyMs;
    private Boolean fallback;
    private OffsetDateTime createdAt;

    public static AdminChatMessageDto fromEntity(ChatMessage message) {
        if (message == null) {
            return null;
        }
        Customer cust = message.getCustomer();
        return AdminChatMessageDto.builder()
                .id(message.getId())
                .sessionId(message.getSessionId())
                .customerId(cust != null ? cust.getCustomerId() : null)
                .customerName(cust != null ? cust.getFullName() : null)
                .customerEmail(cust != null ? cust.getEmail() : null)
                .role(message.getRole())
                .content(message.getContent())
                .toolName(message.getToolName())
                .model(message.getModel())
                .latencyMs(message.getLatencyMs())
                .fallback(message.getFallback())
                .createdAt(message.getCreatedAt())
                .build();
    }
}
