package com.store.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.store.dto.admin.AdminPaymentDto;
import com.store.entity.*;
import com.store.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/admin/payments")
@RequiredArgsConstructor
@Slf4j
public class AdminPaymentController {

    private final PaymentTransactionRepository paymentTransactionRepository;
    private final PaymentRefundRepository paymentRefundRepository;
    private final OrderRepository orderRepository;
    private final StaffRepository staffRepository;
    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;

    @GetMapping
    public ResponseEntity<List<AdminPaymentDto>> getAllPayments() {
        List<PaymentTransaction> list = paymentTransactionRepository.findAllByOrderByCreatedAtDesc();
        List<AdminPaymentDto> dtos = list.stream().map(pt -> {
            String customerName = null;
            String customerEmail = null;
            String orderCode = null;
            Long orderId = null;
            if (pt.getOrder() != null) {
                orderId = pt.getOrder().getOrderId();
                orderCode = pt.getOrder().getOrderCode();
                customerName = pt.getOrder().getCustomerName();
                customerEmail = pt.getOrder().getCustomerEmail();
                if (customerName == null && pt.getOrder().getCustomer() != null) {
                    customerName = pt.getOrder().getCustomer().getFullName();
                }
                if (customerEmail == null && pt.getOrder().getCustomer() != null) {
                    customerEmail = pt.getOrder().getCustomer().getEmail();
                }
            }
            return AdminPaymentDto.builder()
                    .id(pt.getId())
                    .orderId(orderId)
                    .orderCode(orderCode)
                    .customerName(customerName)
                    .customerEmail(customerEmail)
                    .paymentMethod(pt.getPaymentMethod())
                    .provider(pt.getProvider())
                    .amount(pt.getAmount())
                    .currency(pt.getCurrency())
                    .status(pt.getStatus())
                    .providerTxnRef(pt.getProviderTxnRef())
                    .providerTransactionNo(pt.getProviderTransactionNo())
                    .createdAt(pt.getCreatedAt())
                    .paidAt(pt.getPaidAt())
                    .build();
        }).collect(Collectors.toList());
        return ResponseEntity.ok(dtos);
    }

    @GetMapping("/{id}/refunds")
    @Transactional(readOnly = true)
    public ResponseEntity<?> getRefunds(@PathVariable Long id) {
        if (!paymentTransactionRepository.existsById(id)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Không tìm thấy giao dịch thanh toán #" + id));
        }
        List<Map<String, Object>> result = paymentRefundRepository
                .findByPaymentTransactionIdOrderByRequestedAtDesc(id).stream()
                .map(this::toRefundMap)
                .toList();
        return ResponseEntity.ok(result);
    }

    /**
     * Bước 1 hoàn tiền: tạo yêu cầu hoàn tiền (REFUND_PENDING -> REFUND_PROCESSING).
     * Không cho phép đánh dấu trực tiếp REFUNDED ở bước này.
     * Chỉ hỗ trợ hoàn đủ đúng số tiền giao dịch qua BANK_TRANSFER hoặc CASH_STORE.
     */
    @PostMapping("/{id}/refund-requests")
    @Transactional
    public ResponseEntity<?> createRefundRequest(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body,
            Authentication auth
    ) {
        String refundMethod = str(body.get("refundMethod")).toUpperCase(Locale.ROOT);
        String reason = str(body.get("reason"));
        if (PaymentRefund.METHOD_VNPAY_REFUND_API.equals(refundMethod)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Phương thức VNPAY_REFUND_API hiện chưa được hỗ trợ. Chỉ chấp nhận BANK_TRANSFER hoặc CASH_STORE."));
        }
        if (!Set.of(PaymentRefund.METHOD_BANK_TRANSFER, PaymentRefund.METHOD_CASH_STORE)
                .contains(refundMethod)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "refundMethod không hợp lệ (chỉ chấp nhận BANK_TRANSFER, CASH_STORE)."));
        }
        if (reason.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "Vui lòng nhập lý do hoàn tiền."));
        }

        // Global Lock Ordering: đọc orderId không khóa -> L2 (Order) -> L3 (PaymentTransaction)
        Long orderId = paymentTransactionRepository.findOrderIdById(id).orElse(null);
        if (orderId == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Không tìm thấy giao dịch thanh toán #" + id));
        }
        Order order = orderRepository.findByIdForUpdate(orderId).orElseThrow();
        PaymentTransaction txn = paymentTransactionRepository.findByIdForUpdate(id).orElseThrow();

        if (!PaymentTransaction.STATUS_REFUND_PENDING.equalsIgnoreCase(txn.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "Giao dịch không ở trạng thái REFUND_PENDING (hiện tại: " + txn.getStatus() + ")."));
        }

        BigDecimal requestedAmount = parseAmount(body.get("amount"), txn.getAmount());
        if (txn.getAmount() == null || requestedAmount == null
                || requestedAmount.compareTo(BigDecimal.ZERO) <= 0
                || requestedAmount.compareTo(txn.getAmount()) != 0) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Số tiền yêu cầu hoàn phải bằng đúng số tiền giao dịch (" + txn.getAmount() + ")."));
        }

        Staff actor = resolveStaff(auth);
        String gatewayRefundRef = str(body.get("gatewayRefundRef"));

        PaymentRefund refund = PaymentRefund.builder()
                .paymentTransaction(txn)
                .order(order)
                .amount(requestedAmount)
                .refundMethod(refundMethod)
                .status(PaymentRefund.STATUS_PROCESSING)
                .gatewayRefundRef(gatewayRefundRef.isEmpty() ? null : gatewayRefundRef)
                .gatewayVerified(false)
                .reason(reason)
                .requestedBy(actor)
                .requestedAt(OffsetDateTime.now())
                .build();
        PaymentRefund saved = paymentRefundRepository.saveAndFlush(refund);

        txn.setStatus(PaymentTransaction.STATUS_REFUND_PROCESSING);
        paymentTransactionRepository.saveAndFlush(txn);

        writeAuditLog(actor, "payment_refunds", String.valueOf(saved.getId()), "INSERT",
                Map.of("txnStatus", PaymentTransaction.STATUS_REFUND_PENDING),
                Map.of("txnStatus", PaymentTransaction.STATUS_REFUND_PROCESSING,
                        "refundMethod", refundMethod,
                        "amount", requestedAmount.toPlainString(),
                        "reason", reason));

        return ResponseEntity.status(HttpStatus.CREATED).body(toRefundMap(saved));
    }

    /**
     * Bước 2 hoàn tiền: chỉ ADMIN / ACCOUNTANT xác nhận hoàn tiền THỰC TẾ kèm bằng chứng đối soát.
     * - Với VNPAY_REFUND_API: bắt buộc gateway_verified = true (đã xác nhận từ cổng VNPay / QueryDR).
     * - Với BANK_TRANSFER / CASH_STORE: bắt buộc mã UNC/phiếu chi, ghi chú đối soát và đúng số tiền.
     */
    @PostMapping("/{id}/refund-requests/{refundId}/confirm")
    @Transactional
    public ResponseEntity<?> confirmRefund(
            @PathVariable Long id,
            @PathVariable Long refundId,
            @RequestBody Map<String, Object> body,
            Authentication auth
    ) {
        String gatewayRefundRef = str(body.get("gatewayRefundRef"));
        String evidenceNote = str(body.get("evidenceNote"));
        BigDecimal confirmedAmount = parseAmount(body.get("confirmedAmount"), null);

        if (gatewayRefundRef.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "Bắt buộc cung cấp mã giao dịch hoàn / mã UNC (gatewayRefundRef)."));
        }
        if (evidenceNote.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "Bắt buộc cung cấp ghi chú bằng chứng đối soát (evidenceNote)."));
        }
        if (confirmedAmount == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "Bắt buộc xác nhận số tiền thực hoàn (confirmedAmount)."));
        }

        // Global Lock Ordering: L2 (Order) -> L3 (PaymentTransaction)
        Long orderId = paymentTransactionRepository.findOrderIdById(id).orElse(null);
        if (orderId == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Không tìm thấy giao dịch thanh toán #" + id));
        }
        Order order = orderRepository.findByIdForUpdate(orderId).orElseThrow();
        PaymentTransaction txn = paymentTransactionRepository.findByIdForUpdate(id).orElseThrow();
        PaymentRefund refund = paymentRefundRepository.findByIdAndPaymentTransactionId(refundId, id).orElse(null);
        if (refund == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Không tìm thấy yêu cầu hoàn tiền #" + refundId));
        }

        if (!PaymentRefund.STATUS_PROCESSING.equalsIgnoreCase(refund.getStatus())
                && !PaymentRefund.STATUS_REQUESTED.equalsIgnoreCase(refund.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "Yêu cầu hoàn tiền không ở trạng thái chờ xác nhận (hiện tại: " + refund.getStatus() + ")."));
        }

        if (confirmedAmount.compareTo(refund.getAmount()) != 0 || confirmedAmount.compareTo(txn.getAmount()) > 0) {
            return ResponseEntity.badRequest()
                    .body(Map.of("message", "Số tiền xác nhận không khớp với số tiền yêu cầu hoàn (" + refund.getAmount() + ")."));
        }

        // Tuyệt đối không cho xác nhận REFUNDED với VNPAY_REFUND_API nếu chưa có xác thực thực tế từ cổng
        if (PaymentRefund.METHOD_VNPAY_REFUND_API.equalsIgnoreCase(refund.getRefundMethod())
                && !Boolean.TRUE.equals(refund.getGatewayVerified())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "Chưa có xác nhận hoàn tiền thành công từ cổng VNPay (gateway_verified=false). Không thể đánh dấu REFUNDED."));
        }

        Staff actor = resolveStaff(auth);
        boolean selfApproved = actor != null && refund.getRequestedBy() != null
                && actor.getStaffId().equals(refund.getRequestedBy().getStaffId());
        long activeStaffCount = staffRepository.findAll().stream()
                .filter(s -> Boolean.TRUE.equals(s.getIsActive()))
                .count();
        if (selfApproved && activeStaffCount > 1) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Người xác nhận hoàn tiền phải khác người tạo yêu cầu (phân tách nhiệm vụ)."));
        }

        OffsetDateTime now = OffsetDateTime.now();
        String oldTxnStatus = txn.getStatus();
        String oldOrderStatus = order.getStatus().name();

        refund.setStatus(PaymentRefund.STATUS_SUCCEEDED);
        refund.setGatewayRefundRef(gatewayRefundRef);
        refund.setEvidenceNote(evidenceNote);
        refund.setConfirmedBy(actor);
        refund.setConfirmedAt(now);
        paymentRefundRepository.saveAndFlush(refund);

        txn.setStatus(PaymentTransaction.STATUS_REFUNDED);
        paymentTransactionRepository.saveAndFlush(txn);

        if (order.getStatus() == OrderStatus.fulfillment_hold) {
            order.setStatus(OrderStatus.cancelled);
            order.setUpdatedAt(now);
            orderRepository.saveAndFlush(order);
        }

        Map<String, Object> newData = new LinkedHashMap<>();
        newData.put("txnStatus", PaymentTransaction.STATUS_REFUNDED);
        newData.put("orderStatus", order.getStatus().name());
        newData.put("refundMethod", refund.getRefundMethod());
        newData.put("gatewayRefundRef", gatewayRefundRef);
        newData.put("confirmedAmount", confirmedAmount.toPlainString());
        newData.put("evidenceNote", evidenceNote);
        newData.put("selfApproved", selfApproved);

        writeAuditLog(actor, "payment_refunds", String.valueOf(refund.getId()), "UPDATE",
                Map.of("txnStatus", oldTxnStatus, "orderStatus", oldOrderStatus),
                newData);

        return ResponseEntity.ok(toRefundMap(refund));
    }

    @PostMapping("/{id}/refund-requests/{refundId}/fail")
    @Transactional
    public ResponseEntity<?> failRefund(
            @PathVariable Long id,
            @PathVariable Long refundId,
            @RequestBody Map<String, Object> body,
            Authentication auth
    ) {
        String failureReason = str(body.get("reason"));
        if (failureReason.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "Vui lòng nhập lý do hoàn tiền thất bại."));
        }

        Long orderId = paymentTransactionRepository.findOrderIdById(id).orElse(null);
        if (orderId == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Không tìm thấy giao dịch thanh toán #" + id));
        }
        orderRepository.findByIdForUpdate(orderId).orElseThrow();
        PaymentTransaction txn = paymentTransactionRepository.findByIdForUpdate(id).orElseThrow();
        PaymentRefund refund = paymentRefundRepository.findByIdAndPaymentTransactionId(refundId, id).orElse(null);
        if (refund == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Không tìm thấy yêu cầu hoàn tiền #" + refundId));
        }

        if (!PaymentRefund.STATUS_PROCESSING.equalsIgnoreCase(refund.getStatus())
                && !PaymentRefund.STATUS_REQUESTED.equalsIgnoreCase(refund.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "Chỉ có thể đánh dấu thất bại yêu cầu đang REQUESTED hoặc PROCESSING."));
        }

        Staff actor = resolveStaff(auth);
        refund.setStatus(PaymentRefund.STATUS_FAILED);
        refund.setGatewayResponse(failureReason);
        refund.setConfirmedBy(actor);
        refund.setConfirmedAt(OffsetDateTime.now());
        paymentRefundRepository.saveAndFlush(refund);

        txn.setStatus(PaymentTransaction.STATUS_REFUND_PENDING);
        paymentTransactionRepository.saveAndFlush(txn);

        writeAuditLog(actor, "payment_refunds", String.valueOf(refund.getId()), "UPDATE",
                Map.of("txnStatus", PaymentTransaction.STATUS_REFUND_PROCESSING),
                Map.of("txnStatus", PaymentTransaction.STATUS_REFUND_PENDING, "failureReason", failureReason));

        return ResponseEntity.ok(toRefundMap(refund));
    }

    private Staff resolveStaff(Authentication auth) {
        if (auth == null || auth.getName() == null) return null;
        return staffRepository.findByEmailIgnoreCase(auth.getName()).orElse(null);
    }

    private String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private BigDecimal parseAmount(Object value, BigDecimal fallback) {
        if (value == null || String.valueOf(value).trim().isEmpty()) {
            return fallback;
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Map<String, Object> toRefundMap(PaymentRefund r) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", r.getId());
        map.put("paymentTransactionId", r.getPaymentTransaction() != null ? r.getPaymentTransaction().getId() : null);
        map.put("orderId", r.getOrder() != null ? r.getOrder().getOrderId() : null);
        map.put("amount", r.getAmount());
        map.put("refundMethod", r.getRefundMethod());
        map.put("status", r.getStatus());
        map.put("gatewayRefundRef", r.getGatewayRefundRef());
        map.put("gatewayVerified", r.getGatewayVerified());
        map.put("gatewayResponse", r.getGatewayResponse());
        map.put("reason", r.getReason());
        map.put("requestedBy", r.getRequestedBy() != null ? r.getRequestedBy().getEmail() : null);
        map.put("confirmedBy", r.getConfirmedBy() != null ? r.getConfirmedBy().getEmail() : null);
        map.put("evidenceNote", r.getEvidenceNote());
        map.put("requestedAt", r.getRequestedAt());
        map.put("confirmedAt", r.getConfirmedAt());
        return map;
    }

    private void writeAuditLog(Staff actor, String tableName, String recordId, String action,
                               Map<String, Object> oldData, Map<String, Object> newData) {
        try {
            auditLogRepository.save(AuditLog.builder()
                    .staff(actor)
                    .tableName(tableName)
                    .recordId(recordId)
                    .action(action)
                    .oldData(objectMapper.writeValueAsString(oldData))
                    .newData(objectMapper.writeValueAsString(newData))
                    .createdAt(OffsetDateTime.now())
                    .build());
        } catch (Exception e) {
            log.warn("Không thể ghi audit_logs cho {} #{}: {}", tableName, recordId, e.getMessage());
        }
    }
}
