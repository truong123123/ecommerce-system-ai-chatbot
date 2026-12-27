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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class OrderTotalsViewsAndConcurrencyIntegrationTest {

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
    @Autowired private OrderItemRepository orderItemRepository;
    @Autowired private CouponRepository couponRepository;
    @Autowired private VoucherUsageRepository voucherUsageRepository;
    @Autowired private PaymentTransactionRepository paymentTransactionRepository;
    @Autowired private CartRepository cartRepository;
    @Autowired private CartItemRepository cartItemRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private org.springframework.transaction.PlatformTransactionManager txManager;

    private String suffix;
    private Customer customerA;
    private Customer customerB;
    private ProductVariant variant1;
    private ProductVariant variant2;
    private Warehouse warehouse;

    @BeforeEach
    void setUp() {
        suffix = System.nanoTime() + "_" + new Random().nextInt(10000);

        customerA = createCustomer("a_" + suffix + "@store.com");
        customerB = createCustomer("b_" + suffix + "@store.com");

        Category cat = categoryRepository.saveAndFlush(Category.builder()
                .name("Cat " + suffix).slug("cat-" + suffix).sortOrder(1).isActive(true).build());
        Product prod = productRepository.saveAndFlush(Product.builder()
                .category(cat).name("Prod " + suffix).slug("prod-" + suffix).specs("{}").isActive(true).build());

        variant1 = productVariantRepository.saveAndFlush(ProductVariant.builder()
                .product(prod).sku("SKU1-" + suffix).attributes("{\"color\":\"Black\"}")
                .costPrice(new BigDecimal("600000.00")).salePrice(new BigDecimal("1000000.00")).isActive(true).build());
        variant2 = productVariantRepository.saveAndFlush(ProductVariant.builder()
                .product(prod).sku("SKU2-" + suffix).attributes("{\"color\":\"White\"}")
                .costPrice(new BigDecimal("300000.00")).salePrice(new BigDecimal("500000.00")).isActive(true).build());

        warehouse = warehouseRepository.saveAndFlush(Warehouse.builder()
                .name("WH " + suffix).address("123 Le Loi").province("TP. Hồ Chí Minh")
                .district("Quận 1").region("SOUTH").isActive(true).isStore(true).isRegionalHub(true).build());

        inventoryRepository.saveAndFlush(Inventory.builder()
                .id(new InventoryId(warehouse.getWarehouseId(), variant1.getVariantId()))
                .warehouse(warehouse).variant(variant1).quantity(20).reservedQty(0).build());
        inventoryRepository.saveAndFlush(Inventory.builder()
                .id(new InventoryId(warehouse.getWarehouseId(), variant2.getVariantId()))
                .warehouse(warehouse).variant(variant2).quantity(20).reservedQty(0).build());
    }

    private Customer createCustomer(String email) {
        return customerRepository.saveAndFlush(Customer.builder()
                .email(email).fullName("Test " + email)
                .phone("09" + String.format("%08d", Math.abs(email.hashCode()) % 100000000))
                .passwordHash("$2a$10$DUMMYHASHFORCONCURRENCYTEST012345678901234567890")
                .isActive(true).build());
    }

    private void addToCart(Customer c, ProductVariant v, int qty) {
        Cart cart = cartRepository.findByCustomerCustomerId(c.getCustomerId())
                .orElseGet(() -> cartRepository.saveAndFlush(Cart.builder()
                        .customer(c).createdAt(OffsetDateTime.now()).updatedAt(OffsetDateTime.now()).build()));
        cartItemRepository.saveAndFlush(CartItem.builder()
                .id(new CartItemId(cart.getCartId(), v.getVariantId()))
                .cart(cart).variant(v).quantity(qty).build());
    }

    private CheckoutSubmitRequest vnpayRequest(Customer c, ProductVariant v, int qty, String couponCode) {
        return CheckoutSubmitRequest.builder()
                .receiveType("HOME_DELIVERY")
                .shippingAddress(CheckoutSubmitRequest.ShippingAddressRequest.builder()
                        .province("TP. Hồ Chí Minh").district("Quận 1").ward("P1").street("123 St").build())
                .customerName(c.getFullName()).customerPhone(c.getPhone()).customerEmail(c.getEmail())
                .paymentMethod("VNPAY").couponCode(couponCode)
                .items(List.of(CheckoutSubmitRequest.ItemRequest.builder().variantId(v.getVariantId()).quantity(qty).build()))
                .build();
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
            Map.Entry<String, String> e = it.next();
            hashData.append(e.getKey()).append('=').append(URLEncoder.encode(e.getValue(), StandardCharsets.US_ASCII));
            if (it.hasNext()) hashData.append('&');
        }
        params.put("vnp_SecureHash", vnPayService.hmacSHA512("TEST_HASH_SECRET_KEY_FOR_TESTS_ONLY", hashData.toString()));
        return params;
    }

    private Inventory getInv(ProductVariant v) {
        return inventoryRepository.findById(new InventoryId(warehouse.getWarehouseId(), v.getVariantId())).orElseThrow();
    }

    @Test
    @DisplayName("Trigger V5: INSERT, UPDATE qty, UPDATE unit_price, DELETE, chuyển order_id A->B và cập nhật đồng thời không deadlock")
    void triggerV5_handlesAllDmlAndCrossOrderMoveWithoutDeadlock() throws Exception {
        Order orderA = orderRepository.saveAndFlush(Order.builder()
                .orderCode("ORD-TRG-A-" + suffix).customer(customerA).status(OrderStatus.pending)
                .subtotal(BigDecimal.ZERO).discountAmount(BigDecimal.ZERO)
                .voucherDiscount(new BigDecimal("100000.00")).shippingFee(new BigDecimal("30000.00"))
                .totalAmount(BigDecimal.ZERO).build());
        Order orderB = orderRepository.saveAndFlush(Order.builder()
                .orderCode("ORD-TRG-B-" + suffix).customer(customerB).status(OrderStatus.pending)
                .subtotal(BigDecimal.ZERO).discountAmount(new BigDecimal("50000.00"))
                .voucherDiscount(BigDecimal.ZERO).shippingFee(BigDecimal.ZERO)
                .totalAmount(BigDecimal.ZERO).build());

        // INSERT
        OrderItem itemA = orderItemRepository.saveAndFlush(OrderItem.builder()
                .order(orderA).variant(variant1).quantity(2)
                .unitPrice(new BigDecimal("1000000.00")).unitCost(new BigDecimal("600000.00")).build());
        OrderItem itemB = orderItemRepository.saveAndFlush(OrderItem.builder()
                .order(orderB).variant(variant2).quantity(1)
                .unitPrice(new BigDecimal("500000.00")).unitCost(new BigDecimal("300000.00")).build());

        Order a1 = orderRepository.findById(orderA.getOrderId()).orElseThrow();
        assertThat(a1.getSubtotal()).isEqualByComparingTo("2000000.00");
        assertThat(a1.getTotalAmount()).isEqualByComparingTo("1930000.00"); // 2M - 100k + 30k

        // UPDATE quantity & unit_price
        jdbcTemplate.update("UPDATE order_items SET quantity = 3, unit_price = 900000 WHERE order_item_id = ?", itemA.getOrderItemId());
        Order a2 = orderRepository.findById(orderA.getOrderId()).orElseThrow();
        assertThat(a2.getSubtotal()).isEqualByComparingTo("2700000.00");
        assertThat(a2.getTotalAmount()).isEqualByComparingTo("2630000.00");

        // UPDATE chuyển order_id từ A sang B -> tính lại cả 2 đơn
        jdbcTemplate.update("UPDATE order_items SET order_id = ? WHERE order_item_id = ?", orderB.getOrderId(), itemA.getOrderItemId());
        Order a3 = orderRepository.findById(orderA.getOrderId()).orElseThrow();
        Order b3 = orderRepository.findById(orderB.getOrderId()).orElseThrow();
        assertThat(a3.getSubtotal()).isEqualByComparingTo("0.00");
        assertThat(a3.getTotalAmount()).isEqualByComparingTo("0.00");
        assertThat(b3.getSubtotal()).isEqualByComparingTo("3200000.00"); // 500k + 2.7M
        assertThat(b3.getTotalAmount()).isEqualByComparingTo("3150000.00"); // 3.2M - 50k

        // UPDATE trực tiếp voucher_discount / shipping_fee trên orders -> sync_order_total_before_write
        jdbcTemplate.update("UPDATE orders SET voucher_discount = 150000, shipping_fee = 20000 WHERE order_id = ?", orderB.getOrderId());
        Order b4 = orderRepository.findById(orderB.getOrderId()).orElseThrow();
        assertThat(b4.getTotalAmount()).isEqualByComparingTo("3020000.00"); // 3.2M - 50k - 150k + 20k

        // Cạnh tranh chuyển ngược chiều A->B và B->A đồng thời -> không deadlock
        jdbcTemplate.update("UPDATE order_items SET order_id = ? WHERE order_item_id = ?", orderA.getOrderId(), itemA.getOrderItemId());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        TransactionTemplate tt = new TransactionTemplate(txManager);
        Future<?> f1 = pool.submit(() -> tt.executeWithoutResult(s -> {
            await(start);
            jdbcTemplate.update("UPDATE order_items SET order_id = ? WHERE order_item_id = ?", orderB.getOrderId(), itemA.getOrderItemId());
        }));
        Future<?> f2 = pool.submit(() -> tt.executeWithoutResult(s -> {
            await(start);
            jdbcTemplate.update("UPDATE order_items SET order_id = ? WHERE order_item_id = ?", orderA.getOrderId(), itemB.getOrderItemId());
        }));
        start.countDown();
        f1.get(15, TimeUnit.SECONDS);
        f2.get(15, TimeUnit.SECONDS);
        pool.shutdown();

        BigDecimal sumOrders = orderRepository.findById(orderA.getOrderId()).orElseThrow().getSubtotal()
                .add(orderRepository.findById(orderB.getOrderId()).orElseThrow().getSubtotal());
        assertThat(sumOrders).isEqualByComparingTo("3200000.00");

        // DELETE
        jdbcTemplate.update("DELETE FROM order_items WHERE order_item_id = ?", itemB.getOrderItemId());
        BigDecimal afterDelete = orderRepository.findById(orderA.getOrderId()).orElseThrow().getSubtotal()
                .add(orderRepository.findById(orderB.getOrderId()).orElseThrow().getSubtotal());
        assertThat(afterDelete).isEqualByComparingTo("2700000.00");
    }

    @Test
    @DisplayName("Reporting views: không nhân đôi doanh thu/tiền thực thu khi 1 đơn có nhiều order_items và nhiều payment_transactions")
    void reportingViews_doNotDoubleCountMultipleItemsAndTransactions() {
        // Dọn dữ liệu đơn có sẵn để assert số tuyệt đối chính xác trong container test
        jdbcTemplate.update("DELETE FROM payment_refunds");
        jdbcTemplate.update("DELETE FROM payment_transactions");
        jdbcTemplate.update("DELETE FROM support_tickets");
        jdbcTemplate.update("DELETE FROM checkout_idempotency");
        jdbcTemplate.update("DELETE FROM inventory_reservation");
        jdbcTemplate.update("DELETE FROM voucher_usage");
        jdbcTemplate.update("DELETE FROM order_items");
        jdbcTemplate.update("DELETE FROM orders");

        Order completed = orderRepository.saveAndFlush(Order.builder()
                .orderCode("ORD-VIEW-1-" + suffix).customer(customerA).status(OrderStatus.completed)
                .orderDate(OffsetDateTime.now())
                .discountAmount(BigDecimal.ZERO).voucherDiscount(new BigDecimal("100000.00"))
                .shippingFee(BigDecimal.ZERO).subtotal(BigDecimal.ZERO).totalAmount(BigDecimal.ZERO).build());
        // 2 dòng hàng: subtotal = 1,000,000 + 500,000 = 1,500,000; cogs = 600,000 + 300,000 = 900,000; total = 1,400,000
        orderItemRepository.saveAndFlush(OrderItem.builder()
                .order(completed).variant(variant1).quantity(1)
                .unitPrice(new BigDecimal("1000000.00")).unitCost(new BigDecimal("600000.00")).build());
        orderItemRepository.saveAndFlush(OrderItem.builder()
                .order(completed).variant(variant2).quantity(1)
                .unitPrice(new BigDecimal("500000.00")).unitCost(new BigDecimal("300000.00")).build());

        // 3 giao dịch trên cùng 1 đơn: FAILED, SUCCESS, REFUND_PENDING
        paymentTransactionRepository.saveAndFlush(PaymentTransaction.builder()
                .order(completed).paymentMethod("VNPAY").provider("VNPAY").amount(new BigDecimal("1400000.00"))
                .status("FAILED").providerTxnRef("T1_" + suffix).build());
        paymentTransactionRepository.saveAndFlush(PaymentTransaction.builder()
                .order(completed).paymentMethod("VNPAY").provider("VNPAY").amount(new BigDecimal("1400000.00"))
                .status("SUCCESS").providerTxnRef("T2_" + suffix).paidAt(OffsetDateTime.now()).build());
        paymentTransactionRepository.saveAndFlush(PaymentTransaction.builder()
                .order(completed).paymentMethod("VNPAY").provider("VNPAY").amount(new BigDecimal("200000.00"))
                .status("REFUND_PENDING").providerTxnRef("T3_" + suffix).build());

        // 1 đơn confirmed chưa thu tiền (KHÔNG được cộng vào revenue_today!)
        Order unpaidConfirmed = orderRepository.saveAndFlush(Order.builder()
                .orderCode("ORD-VIEW-2-" + suffix).customer(customerB).status(OrderStatus.confirmed)
                .orderDate(OffsetDateTime.now())
                .discountAmount(BigDecimal.ZERO).voucherDiscount(BigDecimal.ZERO)
                .shippingFee(BigDecimal.ZERO).subtotal(BigDecimal.ZERO).totalAmount(BigDecimal.ZERO).build());
        orderItemRepository.saveAndFlush(OrderItem.builder()
                .order(unpaidConfirmed).variant(variant1).quantity(1)
                .unitPrice(new BigDecimal("1000000.00")).unitCost(new BigDecimal("600000.00")).build());

        // v_monthly_revenue không nhân đôi dù đơn có 2 dòng hàng
        Map<String, Object> monthly = jdbcTemplate.queryForMap("SELECT * FROM v_monthly_revenue LIMIT 1");
        assertThat((BigDecimal) monthly.get("revenue")).isEqualByComparingTo("1400000.00");
        assertThat((BigDecimal) monthly.get("gross_profit")).isEqualByComparingTo("500000.00"); // (400k+200k) - 100k voucher

        // v_dashboard_today.revenue_today chỉ tính đơn đã thực thu
        Map<String, Object> today = jdbcTemplate.queryForMap("SELECT * FROM v_dashboard_today LIMIT 1");
        assertThat((BigDecimal) today.get("revenue_today")).isEqualByComparingTo("1400000.00");

        // v_order_financial_summary không nhân đôi dù 2 items x 3 txns
        Map<String, Object> summary = jdbcTemplate.queryForMap("SELECT * FROM v_order_financial_summary LIMIT 1");
        assertThat((BigDecimal) summary.get("sales_revenue_completed")).isEqualByComparingTo("1400000.00");
        assertThat((BigDecimal) summary.get("collected_cash")).isEqualByComparingTo("1400000.00");
        assertThat((BigDecimal) summary.get("refund_pending_amount")).isEqualByComparingTo("200000.00");
        assertThat((BigDecimal) summary.get("gross_profit_after_discount")).isEqualByComparingTo("500000.00");
    }

    @Test
    @DisplayName("Cạnh tranh #1: 2 khách hàng cùng dùng lượt cuối voucher (usageLimit=1) -> đúng 1 thành công")
    void concurrency_twoUsersLastVoucherSlot_onlyOneSucceeds() throws Exception {
        Coupon lastCoupon = couponRepository.saveAndFlush(Coupon.builder()
                .code("LAST_" + suffix).type(DiscountType.fixed).value(new BigDecimal("100000.00"))
                .minOrderValue(new BigDecimal("500000.00")).usageLimit(1).usedCount(0).reservedCount(0)
                .maxUsagePerUser(1).isActive(true)
                .startsAt(OffsetDateTime.now().minusDays(1)).endsAt(OffsetDateTime.now().plusDays(1)).build());

        addToCart(customerA, variant1, 1);
        addToCart(customerB, variant1, 1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();

        Future<?> f1 = pool.submit(() -> {
            await(start);
            try {
                checkoutService.submitCheckout(customerA, "lc-a-" + suffix, vnpayRequest(customerA, variant1, 1, lastCoupon.getCode()), "127.0.0.1");
                ok.incrementAndGet();
            } catch (Exception e) {
                fail.incrementAndGet();
            }
        });
        Future<?> f2 = pool.submit(() -> {
            await(start);
            try {
                checkoutService.submitCheckout(customerB, "lc-b-" + suffix, vnpayRequest(customerB, variant1, 1, lastCoupon.getCode()), "127.0.0.1");
                ok.incrementAndGet();
            } catch (Exception e) {
                fail.incrementAndGet();
            }
        });
        start.countDown();
        f1.get(15, TimeUnit.SECONDS);
        f2.get(15, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(ok.get()).isEqualTo(1);
        assertThat(fail.get()).isEqualTo(1);
        Coupon after = couponRepository.findById(lastCoupon.getCouponId()).orElseThrow();
        assertThat(after.getUsedCount() + after.getReservedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Cạnh tranh #2 & #3: 2 IPN VNPay gửi đồng thời + replay lặp nhiều lần -> 1 lần 00, còn lại 02, trừ kho 1 lần")
    void concurrency_twoConcurrentIpnsAndReplays_deductsOnce() throws Exception {
        addToCart(customerA, variant1, 2);
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customerA, "conc-ipn-" + suffix, vnpayRequest(customerA, variant1, 2, null), "127.0.0.1");
        PaymentTransaction txn = paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(resp.getOrderId()).get(0);
        Map<String, String> params = signVnPayParams(txn.getProviderTxnRef(), resp.getTotalAmount(), "00", "TXNC1");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<String> r1 = pool.submit(() -> {
            await(start);
            return paymentController.handleVnPayIpn(params).getBody().get("RspCode");
        });
        Future<String> r2 = pool.submit(() -> {
            await(start);
            return paymentController.handleVnPayIpn(params).getBody().get("RspCode");
        });
        start.countDown();
        List<String> codes = List.of(r1.get(15, TimeUnit.SECONDS), r2.get(15, TimeUnit.SECONDS));
        pool.shutdown();

        assertThat(codes).containsExactlyInAnyOrder("00", "02");

        // Replay thêm 3 lần nữa
        for (int i = 0; i < 3; i++) {
            ResponseEntity<Map<String, String>> replay = paymentController.handleVnPayIpn(params);
            assertThat(replay.getBody()).containsEntry("RspCode", "02");
        }
        assertThat(getInv(variant1).getQuantity()).isEqualTo(18);
        assertThat(getInv(variant1).getReservedQty()).isEqualTo(0);
    }

    @Test
    @DisplayName("Cạnh tranh #4: 2 request checkout cùng giỏ hàng (khác Idempotency-Key) -> đúng 1 đơn thành công, 1 bị 409 Conflict")
    void concurrency_twoCheckoutsSameCartDifferentKeys_onlyOneSucceeds() throws Exception {
        addToCart(customerA, variant1, 1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger conflict = new AtomicInteger();

        for (String key : List.of("cart-key-1-" + suffix, "cart-key-2-" + suffix)) {
            pool.submit(() -> {
                await(start);
                try {
                    checkoutService.submitCheckout(customerA, key, vnpayRequest(customerA, variant1, 1, null), "127.0.0.1");
                    ok.incrementAndGet();
                } catch (org.springframework.web.server.ResponseStatusException ex) {
                    if (ex.getStatusCode().value() == 409) conflict.incrementAndGet();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();

        assertThat(ok.get()).isEqualTo(1);
        assertThat(conflict.get()).isEqualTo(1);
        assertThat(getInv(variant1).getReservedQty()).isEqualTo(1);
    }

    @Test
    @DisplayName("Cạnh tranh #5: IPN thành công chạy đồng thời cleanupExpiredOrders -> nhất quán, không deadlock, không kẹt RESERVED")
    void concurrency_ipnRacingWithCleanupExpiredOrders_staysConsistent() throws Exception {
        addToCart(customerA, variant1, 2);
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customerA, "race-exp-" + suffix, vnpayRequest(customerA, variant1, 2, null), "127.0.0.1");
        OffsetDateTime past = OffsetDateTime.now().minusMinutes(5);
        for (InventoryReservation r : inventoryReservationRepository.findByOrderOrderId(resp.getOrderId())) {
            r.setExpiresAt(past);
            inventoryReservationRepository.saveAndFlush(r);
        }
        PaymentTransaction txn = paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(resp.getOrderId()).get(0);
        Map<String, String> params = signVnPayParams(txn.getProviderTxnRef(), resp.getTotalAmount(), "00", "TXNRACEEXP");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<?> f1 = pool.submit(() -> {
            await(start);
            checkoutService.cleanupExpiredOrders();
        });
        Future<?> f2 = pool.submit(() -> {
            await(start);
            paymentController.handleVnPayIpn(params);
        });
        start.countDown();
        f1.get(15, TimeUnit.SECONDS);
        f2.get(15, TimeUnit.SECONDS);
        pool.shutdown();

        Order afterOrder = orderRepository.findById(resp.getOrderId()).orElseThrow();
        Inventory afterInv = getInv(variant1);
        assertThat(afterOrder.getStatus()).isEqualTo(OrderStatus.paid);
        assertThat(afterInv.getQuantity()).isEqualTo(18);
        assertThat(afterInv.getReservedQty()).isEqualTo(0);
        assertThat(inventoryReservationRepository.findByOrderOrderIdAndStatus(resp.getOrderId(), "RESERVED")).isEmpty();
    }

    @Test
    @DisplayName("Cạnh tranh #6: Admin hủy đơn đồng thời với xác nhận thanh toán IPN -> không bao giờ cancelled mà txn SUCCESS")
    void concurrency_adminCancelRacingWithIpnSuccess_staysConsistent() throws Exception {
        addToCart(customerA, variant1, 2);
        CheckoutSubmitResponse resp = checkoutService.submitCheckout(
                customerA, "race-cancel-" + suffix, vnpayRequest(customerA, variant1, 2, null), "127.0.0.1");
        PaymentTransaction txn = paymentTransactionRepository.findByOrderOrderIdOrderByCreatedAtDesc(resp.getOrderId()).get(0);
        Map<String, String> params = signVnPayParams(txn.getProviderTxnRef(), resp.getTotalAmount(), "00", "TXNRACEC");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<?> f1 = pool.submit(() -> {
            await(start);
            checkoutService.transitionOrderStatus(resp.getOrderId(), OrderStatus.cancelled);
        });
        Future<?> f2 = pool.submit(() -> {
            await(start);
            paymentController.handleVnPayIpn(params);
        });
        start.countDown();
        f1.get(15, TimeUnit.SECONDS);
        f2.get(15, TimeUnit.SECONDS);
        pool.shutdown();

        Order afterOrder = orderRepository.findById(resp.getOrderId()).orElseThrow();
        PaymentTransaction afterTxn = paymentTransactionRepository.findById(txn.getId()).orElseThrow();
        Inventory afterInv = getInv(variant1);

        // Bất biến cốt lõi: dù hủy thắng hay IPN thắng, sau khi cả 2 kết thúc đơn là cancelled,
        // tồn kho hoàn về đủ 20 (reserved 0) và giao dịch PHẢI ở REFUND_PENDING (không bao giờ SUCCESS bỏ quên!)
        assertThat(afterOrder.getStatus()).isEqualTo(OrderStatus.cancelled);
        assertThat(afterTxn.getStatus()).isEqualTo(PaymentTransaction.STATUS_REFUND_PENDING);
        assertThat(afterInv.getQuantity()).isEqualTo(20);
        assertThat(afterInv.getReservedQty()).isEqualTo(0);
    }

    private void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}
