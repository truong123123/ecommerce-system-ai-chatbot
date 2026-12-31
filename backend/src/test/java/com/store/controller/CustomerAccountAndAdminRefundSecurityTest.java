package com.store.controller;

import com.store.config.SecurityConfig;
import com.store.dto.account.OrderStatusSummaryDto;
import com.store.entity.*;
import com.store.exception.GlobalExceptionHandler;
import com.store.repository.*;
import com.store.security.JwtAuthenticationFilter;
import com.store.security.JwtTokenProvider;
import com.store.service.CustomerAccountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({CustomerAccountController.class, AdminPaymentController.class})
@Import({SecurityConfig.class, GlobalExceptionHandler.class})
class CustomerAccountAndAdminRefundSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean private CustomerAccountService customerAccountService;
    @MockBean private PaymentTransactionRepository paymentTransactionRepository;
    @MockBean private PaymentRefundRepository paymentRefundRepository;
    @MockBean private OrderRepository orderRepository;
    @MockBean private StaffRepository staffRepository;
    @MockBean private AuditLogRepository auditLogRepository;
    @MockBean private CustomerRepository customerRepository;
    @MockBean private JwtAuthenticationFilter jwtAuthenticationFilter;
    @MockBean private JwtTokenProvider jwtTokenProvider;

    private Staff supportStaff;
    private Staff accountantStaff;
    private Order holdOrder;
    private PaymentTransaction refundPendingTxn;

    @BeforeEach
    void setUp() throws Exception {
        org.mockito.Mockito.doAnswer(invocation -> {
            jakarta.servlet.http.HttpServletRequest request = invocation.getArgument(0);
            jakarta.servlet.http.HttpServletResponse response = invocation.getArgument(1);
            jakarta.servlet.FilterChain chain = invocation.getArgument(2);
            chain.doFilter(request, response);
            return null;
        }).when(jwtAuthenticationFilter).doFilter(any(), any(), any());

        supportStaff = Staff.builder().staffId(1).email("support@store.com").role(StaffRole.support).isActive(true).build();
        accountantStaff = Staff.builder().staffId(2).email("accountant@store.com").role(StaffRole.accountant).isActive(true).build();
        holdOrder = Order.builder()
                .orderId(77L)
                .orderCode("ORD-HOLD-77")
                .status(OrderStatus.fulfillment_hold)
                .paymentMethod("VNPAY")
                .totalAmount(new BigDecimal("1900000.00"))
                .build();
        refundPendingTxn = PaymentTransaction.builder()
                .id(55L)
                .order(holdOrder)
                .paymentMethod("VNPAY")
                .provider("VNPAY")
                .amount(new BigDecimal("1900000.00"))
                .status(PaymentTransaction.STATUS_REFUND_PENDING)
                .providerTxnRef("VNP_ORD-HOLD-77")
                .build();
    }

    @Test
    @DisplayName("GET /account/orders/by-code/{orderCode} ẩn danh -> 401")
    void orderSummaryByCode_anonymous_returns401() throws Exception {
        mockMvc.perform(get("/account/orders/by-code/ORD-123"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(username = "owner@store.com", roles = {"CUSTOMER"})
    @DisplayName("GET /account/orders/by-code/{orderCode} chính chủ trả totalAmount, paymentMethod, status, không PII/mật khẩu/giá vốn")
    void orderSummaryByCode_owner_returnsSafeSummary() throws Exception {
        when(customerAccountService.getOrderSummaryByCode("owner@store.com", "ORD-OWN-1"))
                .thenReturn(OrderStatusSummaryDto.builder()
                        .orderCode("ORD-OWN-1")
                        .status("paid")
                        .statusLabel("Đã thanh toán")
                        .totalAmount(new BigDecimal("1900000.00"))
                        .paymentMethod("VNPAY")
                        .paymentStatus("PAID")
                        .receiveType("HOME_DELIVERY")
                        .orderDate(OffsetDateTime.now())
                        .build());

        String body = mockMvc.perform(get("/account/orders/by-code/ORD-OWN-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderCode").value("ORD-OWN-1"))
                .andExpect(jsonPath("$.status").value("paid"))
                .andExpect(jsonPath("$.totalAmount").value(1900000.00))
                .andExpect(jsonPath("$.paymentMethod").value("VNPAY"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.unitCost").doesNotExist())
                .andExpect(jsonPath("$.costPrice").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("passwordHash", "unitCost", "costPrice", "customerPhone", "customerEmail");
    }

    @Test
    @WithMockUser(username = "attacker@store.com", roles = {"CUSTOMER"})
    @DisplayName("GET /account/orders/by-code/{orderCode} đơn người khác -> 404")
    void orderSummaryByCode_otherUser_returns404() throws Exception {
        when(customerAccountService.getOrderSummaryByCode("attacker@store.com", "ORD-VICTIM-1"))
                .thenThrow(new IllegalArgumentException("Không tìm thấy đơn hàng."));

        mockMvc.perform(get("/account/orders/by-code/ORD-VICTIM-1"))
                .andExpect(status().isNotFound());
    }

    @Test
    @WithMockUser(username = "support@store.com", roles = {"SUPPORT"})
    @DisplayName("SUPPORT được tạo yêu cầu hoàn tiền bước 1 nhưng bị chặn 403 ở bước 2 xác nhận REFUNDED")
    void refundWorkflow_supportCanRequestButCannotConfirm() throws Exception {
        when(paymentTransactionRepository.findOrderIdById(55L)).thenReturn(Optional.of(77L));
        when(orderRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(holdOrder));
        when(paymentTransactionRepository.findByIdForUpdate(55L)).thenReturn(Optional.of(refundPendingTxn));
        when(staffRepository.findByEmailIgnoreCase("support@store.com")).thenReturn(Optional.of(supportStaff));
        when(paymentRefundRepository.saveAndFlush(any(PaymentRefund.class))).thenAnswer(inv -> {
            PaymentRefund r = inv.getArgument(0);
            r.setId(9L);
            return r;
        });

        mockMvc.perform(post("/admin/payments/55/refund-requests")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refundMethod\":\"BANK_TRANSFER\",\"reason\":\"Hết hàng sau khi thanh toán\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PROCESSING"));

        mockMvc.perform(post("/admin/payments/55/refund-requests/9/confirm")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"gatewayRefundRef\":\"UNC123\",\"evidenceNote\":\"Sao kê\",\"confirmedAmount\":1900000}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "accountant@store.com", roles = {"ACCOUNTANT"})
    @DisplayName("Không cho xác nhận REFUNDED cho VNPAY_REFUND_API khi gatewayVerified=false")
    void confirmRefund_vnpayUnverified_returns409() throws Exception {
        PaymentRefund refund = PaymentRefund.builder()
                .id(9L)
                .paymentTransaction(refundPendingTxn)
                .order(holdOrder)
                .amount(new BigDecimal("1900000.00"))
                .refundMethod(PaymentRefund.METHOD_VNPAY_REFUND_API)
                .status(PaymentRefund.STATUS_PROCESSING)
                .gatewayVerified(false)
                .requestedBy(supportStaff)
                .build();
        refundPendingTxn.setStatus(PaymentTransaction.STATUS_REFUND_PROCESSING);

        when(paymentTransactionRepository.findOrderIdById(55L)).thenReturn(Optional.of(77L));
        when(orderRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(holdOrder));
        when(paymentTransactionRepository.findByIdForUpdate(55L)).thenReturn(Optional.of(refundPendingTxn));
        when(paymentRefundRepository.findByIdAndPaymentTransactionId(9L, 55L)).thenReturn(Optional.of(refund));

        mockMvc.perform(post("/admin/payments/55/refund-requests/9/confirm")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"gatewayRefundRef\":\"VNP_REF_1\",\"evidenceNote\":\"Chưa xác nhận\",\"confirmedAmount\":1900000}"))
                .andExpect(status().isConflict());

        assertThat(refundPendingTxn.getStatus()).isEqualTo(PaymentTransaction.STATUS_REFUND_PROCESSING);
    }

    @Test
    @WithMockUser(username = "accountant@store.com", roles = {"ACCOUNTANT"})
    @DisplayName("ACCOUNTANT xác nhận hoàn tiền BANK_TRANSFER hợp lệ (khác người tạo) -> REFUNDED + đóng fulfillment_hold -> cancelled")
    void confirmRefund_validBankTransfer_marksRefundedAndCancelsHoldOrder() throws Exception {
        PaymentRefund refund = PaymentRefund.builder()
                .id(9L)
                .paymentTransaction(refundPendingTxn)
                .order(holdOrder)
                .amount(new BigDecimal("1900000.00"))
                .refundMethod(PaymentRefund.METHOD_BANK_TRANSFER)
                .status(PaymentRefund.STATUS_PROCESSING)
                .gatewayVerified(false)
                .requestedBy(supportStaff)
                .build();
        refundPendingTxn.setStatus(PaymentTransaction.STATUS_REFUND_PROCESSING);

        when(paymentTransactionRepository.findOrderIdById(55L)).thenReturn(Optional.of(77L));
        when(orderRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(holdOrder));
        when(paymentTransactionRepository.findByIdForUpdate(55L)).thenReturn(Optional.of(refundPendingTxn));
        when(paymentRefundRepository.findByIdAndPaymentTransactionId(9L, 55L)).thenReturn(Optional.of(refund));
        when(staffRepository.findByEmailIgnoreCase("accountant@store.com")).thenReturn(Optional.of(accountantStaff));
        when(staffRepository.findAll()).thenReturn(List.of(supportStaff, accountantStaff));

        // Thiếu mã UNC -> 400
        mockMvc.perform(post("/admin/payments/55/refund-requests/9/confirm")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"evidenceNote\":\"Sao kê\",\"confirmedAmount\":1900000}"))
                .andExpect(status().isBadRequest());

        // Sai số tiền -> 400
        mockMvc.perform(post("/admin/payments/55/refund-requests/9/confirm")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"gatewayRefundRef\":\"UNC-999\",\"evidenceNote\":\"Sao kê\",\"confirmedAmount\":100000}"))
                .andExpect(status().isBadRequest());

        // Hợp lệ -> 200
        mockMvc.perform(post("/admin/payments/55/refund-requests/9/confirm")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"gatewayRefundRef\":\"UNC-999\",\"evidenceNote\":\"Đã đối soát sao kê VCB ngày 27/12\",\"confirmedAmount\":1900000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        assertThat(refundPendingTxn.getStatus()).isEqualTo(PaymentTransaction.STATUS_REFUNDED);
        assertThat(holdOrder.getStatus()).isEqualTo(OrderStatus.cancelled);
        verify(auditLogRepository).save(any(AuditLog.class));
    }

    @Test
    @WithMockUser(username = "support@store.com", roles = {"SUPPORT"})
    @DisplayName("createRefundRequest từ chối VNPAY_REFUND_API (không phân biệt hoa thường) -> 400")
    void createRefundRequest_vnpayRefundApi_returns400() throws Exception {
        mockMvc.perform(post("/admin/payments/55/refund-requests")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refundMethod\":\"VNPAY_REFUND_API\",\"reason\":\"Yêu cầu hoàn qua cổng\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Phương thức VNPAY_REFUND_API hiện chưa được hỗ trợ. Chỉ chấp nhận BANK_TRANSFER hoặc CASH_STORE."));

        mockMvc.perform(post("/admin/payments/55/refund-requests")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refundMethod\":\"vnpay_refund_api\",\"reason\":\"Yêu cầu hoàn qua cổng\"}"))
                .andExpect(status().isBadRequest());

        verify(paymentRefundRepository, never()).saveAndFlush(any(PaymentRefund.class));
        assertThat(refundPendingTxn.getStatus()).isEqualTo(PaymentTransaction.STATUS_REFUND_PENDING);
    }

    @Test
    @WithMockUser(username = "support@store.com", roles = {"SUPPORT"})
    @DisplayName("createRefundRequest chỉ chấp nhận amount bằng đúng txn.amount -> 400 nếu lệch, 201 nếu khớp")
    void createRefundRequest_requiresExactTransactionAmount() throws Exception {
        when(paymentTransactionRepository.findOrderIdById(55L)).thenReturn(Optional.of(77L));
        when(orderRepository.findByIdForUpdate(77L)).thenReturn(Optional.of(holdOrder));
        when(paymentTransactionRepository.findByIdForUpdate(55L)).thenReturn(Optional.of(refundPendingTxn));
        when(staffRepository.findByEmailIgnoreCase("support@store.com")).thenReturn(Optional.of(supportStaff));
        when(paymentRefundRepository.saveAndFlush(any(PaymentRefund.class))).thenAnswer(inv -> {
            PaymentRefund r = inv.getArgument(0);
            r.setId(10L);
            return r;
        });

        for (String badAmount : List.of("1000000", "1899999.99", "2000000", "0", "-100", "\"abc\"")) {
            mockMvc.perform(post("/admin/payments/55/refund-requests")
                            .with(csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"refundMethod\":\"BANK_TRANSFER\",\"reason\":\"Hoàn tiền\",\"amount\":" + badAmount + "}"))
                    .andExpect(status().isBadRequest());
        }

        verify(paymentRefundRepository, never()).saveAndFlush(any(PaymentRefund.class));
        assertThat(refundPendingTxn.getStatus()).isEqualTo(PaymentTransaction.STATUS_REFUND_PENDING);

        mockMvc.perform(post("/admin/payments/55/refund-requests")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refundMethod\":\"CASH_STORE\",\"reason\":\"Hoàn đủ tại quầy\",\"amount\":1900000}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.amount").value(1900000))
                .andExpect(jsonPath("$.status").value("PROCESSING"));
    }
}
