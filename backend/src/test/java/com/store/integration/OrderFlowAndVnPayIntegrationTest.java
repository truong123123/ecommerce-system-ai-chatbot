package com.store.integration;

import com.store.controller.PaymentController;
import com.store.dto.checkout.CheckoutSubmitRequest;
import com.store.dto.checkout.CheckoutSubmitResponse;
import com.store.entity.*;
import com.store.payment.VNPayService;
import com.store.repository.*;
import com.store.service.CheckoutService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class OrderFlowAndVnPayIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("store_dev")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        if (postgres != null && postgres.isRunning()) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", postgres::getUsername);
            registry.add("spring.datasource.password", postgres::getPassword);
            registry.add("spring.flyway.enabled", () -> "true");
        }
    }

    @Autowired private CheckoutService checkoutService;
    @Autowired private PaymentController paymentController;
    @Autowired private VNPayService vnPayService;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private CategoryRepository categoryRepository;
    @Autowired private ProductRepository productRepository;
    @Autowired private ProductVariantRepository productVariantRepository;
    @Autowired private WarehouseRepository warehouseRepository;
    @Autowired private InventoryRepository inventoryRepository;
    @Autowired private InventoryReservationRepository inventoryReservationRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private CouponRepository couponRepository;
    @Autowired private VoucherUsageRepository voucherUsageRepository;
    @Autowired private PaymentTransactionRepository paymentTransactionRepository;
    @Autowired private CartRepository cartRepository;
    @Autowired private CartItemRepository cartItemRepository;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Customer customer;
    private ProductVariant variant;
    private Warehouse primaryWarehouse;
    private Warehouse nonPrimaryWarehouse;
    private Coupon singleUseCoupon;
    private String suffix;

    @BeforeEach
    void setUp() {
        suffix = System.nanoTime() + "_" + new Random().nextInt(10000);

        customer = customerRepository.save(Customer.builder()
                .email("flow_" + suffix + "@store.com")
                .fullName("Flow Test Customer")
                .phone("09" + String.format("%08d", new Random().nextInt(100000000)))
                .passwordHash("$2a$10$DUMMYHASHFORINTEGRATIONTEST012345678901234567890")
                .isActive(true)
                .build());

        Category category = categoryRepository.save(Category.builder()
                .name("Cat " + suffix)
                .slug("cat-" + suffix)
                .sortOrder(1)
                .isActive(true)
                .build());

        Product product = productRepository.save(Product.builder()
                .category(category)
                .name("Phone " + suffix)
                .slug("phone-" + suffix)
                .specs("{}")
                .isActive(true)
                .build());

        variant = productVariantRepository.save(ProductVariant.builder()
                .product(product)
                .sku("SKU-" + suffix)
                .attributes("{\"color\":\"Black\"}")
                .costPrice(new BigDecimal("800000.00"))
                .salePrice(new BigDecimal("1000000.00"))
                .isActive(true)
                .build());

        // Đảm bảo có 1 kho phụ khác warehouseId = 1 để kiểm chứng attemptReReserve không hardcode kho 1
        primaryWarehouse = warehouseRepository.save(Warehouse.builder()
                .name("Store Primary " + suffix)
                .address("123 Le Loi")
                .province("TP. Hồ Chí Minh")
                .district("Quận 1")
                .region("SOUTH")
                .isActive(true)
                .isStore(true)
                .isRegionalHub(true)
                .build());

        nonPrimaryWarehouse = warehouseRepository.save(Warehouse.builder()
                .name("Warehouse North " + suffix)
                .address("456 Cau Giay")
                .province("Hà Nội")
                .district("Cầu Giấy")
                .region("NORTH")
                .isActive(true)
                .isStore(false)
                .isRegionalHub(true)
                .build());

        assertThat(nonPrimaryWarehouse.getWarehouseId()).isNotEqualTo(1);

        inventoryRepository.save(Inventory.builder()
                .id(new InventoryId(primaryWarehouse.getWarehouseId(), variant.getVariantId()))
                .warehouse(primaryWarehouse)
                .variant(variant)
                .quantity(10)
                .reservedQty(0)
                .build());

        singleUseCoupon = couponRepository.save(Coupon.builder()
                .code("VOUCH_" + suffix)
                .type(DiscountType.fixed)
                .value(new BigDecimal("100000.00"))
                .minOrderValue(new BigDecimal("500000.00"))
                .usageLimit(1)
                .usedCount(0)
                .reservedCount(0)
                .maxUsagePerUser(1)
                .isActive(true)
                .startsAt(OffsetDateTime.now().minusDays(1))
                .endsAt(OffsetDateTime.now().plusDays(1))
                .build());
    }

    private void ensureCartItem(Customer targetCustomer, int qty) {
        Cart cart = cartRepository.findByCustomerCustomerId(targetCustomer.getCustomerId())
                .orElseGet(() -> cartRepository.saveAndFlush(Cart.builder()
                        .customer(targetCustomer)
                        .createdAt(OffsetDateTime.now())
                        .updatedAt(OffsetDateTime.now())
                        .build()));
        cartItemRepository.findByIdCartIdAndIdVariantId(cart.getCartId(), variant.getVariantId())
                .ifPresentOrElse(
                        ci -> {
                            ci.setQuantity(qty);
                            cartItemRepository.saveAndFlush(ci);
                        },
                        () -> cartItemRepository.saveAndFlush(CartItem.builder()
                                .id(new CartItemId(cart.getCartId(), variant.getVariantId()))
                                .cart(cart)
                                .variant(variant)
                                .quantity(qty)
                                .build())
                );
    }

    private CheckoutSubmitRequest buildRequest(String receiveType, String paymentMethod, Integer storeId, String province, String couponCode, int qty) {
        ensureCartItem(customer, qty);
        CheckoutSubmitRequest.ShippingAddressRequest address = "HOME_DELIVERY".equals(receiveType)
                ? CheckoutSubmitRequest.ShippingAddressRequest.builder()
                .province(province)
                .district("Quận 1")
                .ward("Phường 1")
                .street("123 Test St")
                .build()
                : null;

        return CheckoutSubmitRequest.builder()
                .receiveType(receiveType)
                .storeId(storeId)
                .shippingAddress(address)
                .customerName(customer.getFullName())
                .customerPhone(customer.getPhone())
                .customerEmail(customer.getEmail())
                .paymentMethod(paymentMethod)
                .couponCode(couponCode)
                .items(List.of(CheckoutSubmitRequest.ItemRequest.builder()
                        .variantId(variant.getVariantId())
                        .quantity(qty)
                        .build()))
                .build();
    }

    private void backdateExpiry(Long orderId) {
        OffsetDateTime past = OffsetDateTime.now().minusMinutes(5);
        for (InventoryReservation r : inventoryReservationRepository.findByOrderOrderId(orderId)) {
            r.setExpiresAt(past);
            inventoryReservationRepository.saveAndFlush(r);
        }
        voucherUsageRepository.findByOrderOrderId(orderId).ifPresent(vu -> {
            vu.setExpiresAt(past);
            voucherUsageRepository.saveAndFlush(vu);
        });
    }

    private Map<String, String> signVnPayParams(String txnRef, BigDecimal amount, String responseCode, String txnNo) {
        Map<String, String> params = new TreeMap<>();
        params.put("vnp_TmnCode", vnPayService.getVnpTmnCode());
        params.put("vnp_Amount", amount.multiply(BigDecimal.valueOf(100)).toBigInteger().toString());
        params.put("vnp_TxnRef", txnRef);
        params.put("vnp_ResponseCode", responseCode);
        params.put("vnp_TransactionNo", txnNo);
        params.put("vnp_OrderInfo", "Thanh toan " + txnRef);

        StringBuilder hashData = new StringBuilder();
        for (Iterator<Map.Entry<String, String>> it = params.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, String> entry = it.next();
            hashData.append(entry.getKey()).append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.US_ASCII));
            if (it.hasNext()) {
                hashData.append('&');
            }
        }
        params.put("vnp_SecureHash", vnPayService.hmacSHA512("TEST_HASH_SECRET_KEY_FOR_TESTS_ONLY", hashData.toString()));
        return params;
    }

    private Inventory getInv(Warehouse w) {
        return inventoryRepository.findById(new InventoryId(w.getWarehouseId(), variant.getVariantId())).orElseThrow();
    }

    @Test
    @DisplayName("STORE + voucher: gán couponId, xác nhận paid trừ kho & voucher, scheduler không nhả hàng, hủy sau paid hoàn lại kho & voucher")
    void storeOrder_payThenExpireThenCancel_keepsAndRestoresStockAndVoucher() {
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "store-pay-" + suffix,
                buildRequest("STORE_PICKUP", "STORE", primaryWarehouse.getWarehouseId(), null, singleUseCoupon.getCode(), 2),
                "127.0.0.1"
        );

        Order created = orderRepository.findById(resp.getOrderId()).orElseThrow();
        assertThat(created.getCouponId()).isEqualTo(singleUseCoupon.getCouponId());
        assertThat(created.getStatus()).isEqualTo(OrderStatus.confirmed);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(10);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(2);
        Coupon afterCheckout = couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow();
        assertThat(afterCheckout.getUsedCount()).isEqualTo(0);
        assertThat(afterCheckout.getReservedCount()).isEqualTo(1);

        // Staff đánh dấu đơn đã thanh toán
        Order paid = checkoutService.transitionOrderStatus(created.getOrderId(), OrderStatus.paid);
        assertThat(paid.getStatus()).isEqualTo(OrderStatus.paid);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(8);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        Coupon afterPaid = couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow();
        assertThat(afterPaid.getUsedCount()).isEqualTo(1);
        assertThat(afterPaid.getReservedCount()).isEqualTo(0);
        assertThat(voucherUsageRepository.findByOrderOrderId(created.getOrderId()).orElseThrow().getStatus()).isEqualTo("CONSUMED");
        assertThat(inventoryReservationRepository.findByOrderOrderId(created.getOrderId()).get(0).getStatus()).isEqualTo("CONSUMED");
        assertThat(paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(created.getOrderId()).get(0).getStatus()).isEqualTo("SUCCESS");

        // Chạy scheduler sau thời điểm expiresAt -> đơn đã bán không bị nhả hàng hay voucher
        backdateExpiry(created.getOrderId());
        checkoutService.cleanupExpiredOrders();

        assertThat(orderRepository.findById(created.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.paid);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(8);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getUsedCount()).isEqualTo(1);

        // Hủy đơn đã thanh toán -> hoàn lại tồn kho (quantity 8 -> 10) và lượt voucher (usedCount 1 -> 0)
        checkoutService.transitionOrderStatus(created.getOrderId(), OrderStatus.cancelled);
        assertThat(orderRepository.findById(created.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.cancelled);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(10);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getUsedCount()).isEqualTo(0);
        assertThat(voucherUsageRepository.findByOrderOrderId(created.getOrderId()).orElseThrow().getStatus()).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("STORE + voucher: hết hạn giữ chỗ trước khi thanh toán -> scheduler nhả kho & voucher")
    void storeOrder_expires_releasesStockAndVoucher() {
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "store-exp-" + suffix,
                buildRequest("STORE_PICKUP", "STORE", primaryWarehouse.getWarehouseId(), null, singleUseCoupon.getCode(), 1),
                "127.0.0.1"
        );

        backdateExpiry(resp.getOrderId());
        checkoutService.cleanupExpiredOrders();

        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.expired);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(10);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        Coupon afterExpire = couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow();
        assertThat(afterExpire.getUsedCount()).isEqualTo(0);
        assertThat(afterExpire.getReservedCount()).isEqualTo(0);
        assertThat(voucherUsageRepository.findByOrderOrderId(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo("RELEASED");
        assertThat(inventoryReservationRepository.findByOrderOrderId(resp.getOrderId()).get(0).getStatus()).isEqualTo("EXPIRED");
    }

    @Test
    @DisplayName("BANK_QR + voucher: xác nhận tay (pending_payment -> confirmed) trừ kho & voucher, scheduler không nhả hàng")
    void bankQrOrder_manualConfirm_deductsStockAndVoucherAndSurvivesScheduler() {
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "bankqr-conf-" + suffix,
                buildRequest("HOME_DELIVERY", "BANK_QR", null, "TP. Hồ Chí Minh", singleUseCoupon.getCode(), 2),
                "127.0.0.1"
        );

        Order created = orderRepository.findById(resp.getOrderId()).orElseThrow();
        assertThat(created.getCouponId()).isEqualTo(singleUseCoupon.getCouponId());
        assertThat(created.getStatus()).isEqualTo(OrderStatus.pending_payment);

        // Staff xác nhận chuyển khoản tay bằng cách chuyển sang confirmed
        Order confirmed = checkoutService.transitionOrderStatus(created.getOrderId(), OrderStatus.confirmed);
        assertThat(confirmed.getStatus()).isEqualTo(OrderStatus.confirmed);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(8);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getUsedCount()).isEqualTo(1);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getReservedCount()).isEqualTo(0);
        assertThat(paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(created.getOrderId()).get(0).getStatus()).isEqualTo("SUCCESS");

        // Chạy scheduler -> không bị chuyển expired hay nhả hàng
        backdateExpiry(created.getOrderId());
        checkoutService.cleanupExpiredOrders();
        assertThat(orderRepository.findById(created.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.confirmed);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(8);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getUsedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("BANK_QR + voucher: hủy trước khi xác nhận -> nhả kho & voucher")
    void bankQrOrder_cancelledBeforeConfirm_releasesStockAndVoucher() {
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "bankqr-cancel-" + suffix,
                buildRequest("HOME_DELIVERY", "BANK_QR", null, "TP. Hồ Chí Minh", singleUseCoupon.getCode(), 2),
                "127.0.0.1"
        );

        checkoutService.transitionOrderStatus(resp.getOrderId(), OrderStatus.cancelled);

        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.cancelled);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(10);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        Coupon afterCancel = couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow();
        assertThat(afterCancel.getUsedCount()).isEqualTo(0);
        assertThat(afterCancel.getReservedCount()).isEqualTo(0);
        assertThat(voucherUsageRepository.findByOrderOrderId(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo("RELEASED");
    }

    @Test
    @DisplayName("VNPAY + voucher: returnUrl chứa đúng orderCode, IPN đánh dấu voucher CONSUMED, không dùng lại được và scheduler không nhả")
    void vnpayOrder_withVoucher_marksVoucherUsedAndBlocksReuse() {
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "vnp-voucher-" + suffix,
                buildRequest("HOME_DELIVERY", "VNPAY", null, "TP. Hồ Chí Minh", singleUseCoupon.getCode(), 2),
                "127.0.0.1"
        );

        // Kiểm tra return URL trong paymentUrl chứa orderCode=ORD-... chứ không phải VNP_...
        String rawQuery = URI.create(resp.getPaymentUrl()).getRawQuery();
        String returnUrl = Arrays.stream(rawQuery.split("&"))
                .filter(p -> p.startsWith("vnp_ReturnUrl="))
                .map(p -> URLDecoder.decode(p.substring("vnp_ReturnUrl=".length()), StandardCharsets.US_ASCII))
                .findFirst().orElseThrow();
        assertThat(returnUrl).contains("orderCode=" + resp.getOrderCode());
        assertThat(returnUrl).doesNotContain("orderCode=VNP_");

        Order created = orderRepository.findById(resp.getOrderId()).orElseThrow();
        assertThat(created.getCouponId()).isEqualTo(singleUseCoupon.getCouponId());
        assertThat(created.getDiscountAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(created.getVoucherDiscount()).isEqualByComparingTo(new BigDecimal("100000.00"));
        assertThat(created.getTotalAmount()).isEqualByComparingTo(resp.getTotalAmount());

        PaymentTransaction txn = paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(created.getOrderId()).get(0);
        assertThat(created.getTotalAmount()).isEqualByComparingTo(txn.getAmount());
        ResponseEntity<Map<String, String>> ipnRes = paymentController.handleVnPayIpn(
                signVnPayParams(txn.getProviderTxnRef(), created.getTotalAmount(), "00", "TXN001")
        );
        assertThat(ipnRes.getBody()).containsEntry("RspCode", "00");

        assertThat(orderRepository.findById(created.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.paid);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(8);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        Coupon afterPaid = couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow();
        assertThat(afterPaid.getUsedCount()).isEqualTo(1);
        assertThat(afterPaid.getReservedCount()).isEqualTo(0);
        assertThat(voucherUsageRepository.findByOrderOrderId(created.getOrderId()).orElseThrow().getStatus()).isEqualTo("CONSUMED");

        // Chạy scheduler sau khi hết hạn -> voucher và tồn kho không bị nhả
        backdateExpiry(created.getOrderId());
        checkoutService.cleanupExpiredOrders();
        assertThat(orderRepository.findById(created.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.paid);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(8);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getUsedCount()).isEqualTo(1);

        // Không được dùng lại voucher đã dùng hết lượt
        assertThatThrownBy(() -> checkoutService.submitCheckout(
                customer, "vnp-reuse-" + suffix,
                buildRequest("HOME_DELIVERY", "VNPAY", null, "TP. Hồ Chí Minh", singleUseCoupon.getCode(), 1),
                "127.0.0.1"
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("VNPAY IPN đến trễ sau khi đơn EXPIRED: attemptReReserve đúng kho gốc, chuyển reservation về RESERVED rồi trừ kho")
    void vnpayOrder_expiredThenLateIpn_reReservesOriginalWarehouseAndConsumesStock() {
        // Xóa tồn kho kho primary, chỉ để tồn kho tại nonPrimaryWarehouse (Hà Nội, id != 1)
        inventoryRepository.deleteById(new InventoryId(primaryWarehouse.getWarehouseId(), variant.getVariantId()));
        inventoryRepository.saveAndFlush(Inventory.builder()
                .id(new InventoryId(nonPrimaryWarehouse.getWarehouseId(), variant.getVariantId()))
                .warehouse(nonPrimaryWarehouse)
                .variant(variant)
                .quantity(5)
                .reservedQty(0)
                .build());

        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "vnp-late-" + suffix,
                buildRequest("HOME_DELIVERY", "VNPAY", null, "Hà Nội", null, 2),
                "127.0.0.1"
        );

        backdateExpiry(resp.getOrderId());
        checkoutService.cleanupExpiredOrders();
        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.expired);
        assertThat(getInv(nonPrimaryWarehouse).getQuantity()).isEqualTo(5);
        assertThat(getInv(nonPrimaryWarehouse).getReservedQty()).isEqualTo(0);
        assertThat(inventoryReservationRepository.findByOrderOrderId(resp.getOrderId()).get(0).getStatus()).isEqualTo("EXPIRED");

        PaymentTransaction txn = paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(resp.getOrderId()).get(0);
        ResponseEntity<Map<String, String>> ipnRes = paymentController.handleVnPayIpn(
                signVnPayParams(txn.getProviderTxnRef(), resp.getTotalAmount(), "00", "TXNLATE01")
        );
        assertThat(ipnRes.getBody()).containsEntry("RspCode", "00");

        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.paid);
        assertThat(paymentTransactionRepository.findById(txn.getId()).orElseThrow().getStatus()).isEqualTo(PaymentTransaction.STATUS_SUCCESS);
        // Quan trọng: reservedQty phải về 0 và quantity giảm 5 -> 3 (không bị kẹt reserved mãi!)
        assertThat(getInv(nonPrimaryWarehouse).getQuantity()).isEqualTo(3);
        assertThat(getInv(nonPrimaryWarehouse).getReservedQty()).isEqualTo(0);
        assertThat(inventoryReservationRepository.findByOrderOrderId(resp.getOrderId()).get(0).getStatus()).isEqualTo("CONSUMED");
    }

    @Test
    @DisplayName("VNPAY IPN thành công đến sau khi đơn đã CANCELLED: KHÔNG chuyển paid, giao dịch chuyển REFUND_PENDING, không trừ kho/voucher")
    void vnpayOrder_cancelledThenSuccessIpn_marksRefundPendingAndKeepsCancelled() {
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "vnp-cancel-ipn-" + suffix,
                buildRequest("HOME_DELIVERY", "VNPAY", null, "TP. Hồ Chí Minh", singleUseCoupon.getCode(), 2),
                "127.0.0.1"
        );

        checkoutService.transitionOrderStatus(resp.getOrderId(), OrderStatus.cancelled);
        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.cancelled);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(10);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);

        // Chặn mở lại đơn đã hủy bằng PUT status
        assertThatThrownBy(() -> checkoutService.transitionOrderStatus(resp.getOrderId(), OrderStatus.paid))
                .isInstanceOf(IllegalStateException.class);

        // IPN thành công đến sau khi đã hủy
        PaymentTransaction txn = paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(resp.getOrderId()).get(0);
        Map<String, String> params = signVnPayParams(txn.getProviderTxnRef(), resp.getTotalAmount(), "00", "TXNCANCEL01");
        ResponseEntity<Map<String, String>> ipnRes = paymentController.handleVnPayIpn(params);
        assertThat(ipnRes.getBody()).containsEntry("RspCode", "00");

        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.cancelled);
        assertThat(paymentTransactionRepository.findById(txn.getId()).orElseThrow().getStatus()).isEqualTo(PaymentTransaction.STATUS_REFUND_PENDING);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(10);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getUsedCount()).isEqualTo(0);
        assertThat(couponRepository.findById(singleUseCoupon.getCouponId()).orElseThrow().getReservedCount()).isEqualTo(0);

        // Replay IPN lần 2 phải idempotent (RspCode 02)
        ResponseEntity<Map<String, String>> ipnReplay = paymentController.handleVnPayIpn(params);
        assertThat(ipnReplay.getBody()).containsEntry("RspCode", "02");
    }

    @Test
    @DisplayName("VNPAY IPN đến trễ sau khi EXPIRED và đã hết hàng: chuyển fulfillment_hold + REFUND_PENDING + AuditLog + SupportTicket urgent")
    void vnpayOrder_expiredAndOutOfStockThenLateIpn_marksFulfillmentHoldAndRefundPending() {
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customer, "vnp-oos-" + suffix,
                buildRequest("HOME_DELIVERY", "VNPAY", null, "TP. Hồ Chí Minh", null, 2),
                "127.0.0.1"
        );

        backdateExpiry(resp.getOrderId());
        checkoutService.cleanupExpiredOrders();
        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.expired);

        // Giả lập kho đã bán hết bởi khách khác
        Inventory inv = getInv(primaryWarehouse);
        inv.setQuantity(0);
        inv.setReservedQty(0);
        inventoryRepository.saveAndFlush(inv);

        PaymentTransaction txn = paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(resp.getOrderId()).get(0);
        ResponseEntity<Map<String, String>> ipnRes = paymentController.handleVnPayIpn(
                signVnPayParams(txn.getProviderTxnRef(), resp.getTotalAmount(), "00", "TXNOOS01")
        );
        assertThat(ipnRes.getBody()).containsEntry("RspCode", "00");

        assertThat(orderRepository.findById(resp.getOrderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.fulfillment_hold);
        assertThat(paymentTransactionRepository.findById(txn.getId()).orElseThrow().getStatus()).isEqualTo(PaymentTransaction.STATUS_REFUND_PENDING);
        assertThat(getInv(primaryWarehouse).getQuantity()).isEqualTo(0);
        assertThat(getInv(primaryWarehouse).getReservedQty()).isEqualTo(0);
        // Không tạo reservation giả
        assertThat(inventoryReservationRepository.findByOrderOrderIdAndStatus(resp.getOrderId(), "RESERVED")).isEmpty();
        // Có AuditLog & support_ticket urgent cảnh báo admin
        assertThat(auditLogRepository.findByTableNameOrderByCreatedAtDesc("orders"))
                .anyMatch(a -> String.valueOf(resp.getOrderId()).equals(a.getRecordId())
                        && a.getNewData().contains("fulfillment_hold"));
        Integer ticketCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM public.support_tickets WHERE order_id = ? AND priority = 'urgent' AND status = 'open'",
                Integer.class, resp.getOrderId());
        assertThat(ticketCount).isEqualTo(1);
    }
}
