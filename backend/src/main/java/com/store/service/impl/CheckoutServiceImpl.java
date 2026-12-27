package com.store.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.store.dto.checkout.*;
import com.store.entity.*;
import com.store.payment.VNPayService;
import com.store.repository.*;
import com.store.service.CheckoutService;
import com.store.service.OrderStatusTransitionPolicy;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class CheckoutServiceImpl implements CheckoutService {

    private final OrderRepository orderRepository;
    private final CustomerAddressRepository customerAddressRepository;
    private final ProductVariantRepository productVariantRepository;
    private final InventoryRepository inventoryRepository;
    private final WarehouseRepository warehouseRepository;
    private final FlashSaleItemRepository flashSaleItemRepository;
    private final FlashSaleUserPurchaseRepository flashSaleUserPurchaseRepository;
    private final CouponRepository couponRepository;
    private final VoucherUsageRepository voucherUsageRepository;
    private final InventoryReservationRepository inventoryReservationRepository;
    private final OrderInvoiceInfoRepository orderInvoiceInfoRepository;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final CheckoutIdempotencyRepository checkoutIdempotencyRepository;
    private final SystemSettingRepository systemSettingRepository;
    private final CartRepository cartRepository;
    private final CartItemRepository cartItemRepository;
    private final AuditLogRepository auditLogRepository;
    private final VNPayService vnPayService;
    private final JdbcTemplate jdbcTemplate;
    private final PlatformTransactionManager transactionManager;
    private final EntityManager entityManager;
    private final ObjectMapper objectMapper;

    private static final BigDecimal DEFAULT_FREE_SHIPPING_THRESHOLD = new BigDecimal("300000");
    private static final BigDecimal DEFAULT_SHIPPING_FEE = new BigDecimal("30000");

    private BigDecimal getFreeShippingThreshold() {
        return systemSettingRepository.findBySettingKey("free_shipping_threshold")
                .map(s -> new BigDecimal(s.getValue()))
                .orElse(DEFAULT_FREE_SHIPPING_THRESHOLD);
    }

    private BigDecimal getStandardShippingFee() {
        return systemSettingRepository.findBySettingKey("standard_shipping_fee")
                .map(s -> new BigDecimal(s.getValue()))
                .orElse(DEFAULT_SHIPPING_FEE);
    }

    private String calculateSha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("Lỗi tính hash SHA-256", e);
        }
    }

    public static boolean isOnlinePayment(String method) {
        if (method == null) return false;
        String m = method.trim().toLowerCase();
        return !m.equals("cod") && !m.equals("store") && !m.equals("cash");
    }

    @Override
    @Transactional(readOnly = true)
    public CheckoutPreviewDto preview(Customer customer, List<Long> variantIds, List<Integer> quantities) {
        if (variantIds == null || variantIds.isEmpty()) {
            throw new IllegalArgumentException("Vui lòng chọn ít nhất một sản phẩm.");
        }

        // 1. Thông tin khách hàng
        CheckoutPreviewDto.CustomerInfo customerInfo = null;
        CheckoutPreviewDto.AddressPreview addressPreview = null;
        if (customer != null) {
            String tier = "S-NULL";
            if (customer.getLoyaltyPoints() != null && customer.getLoyaltyPoints() > 500) {
                tier = "T-Student";
            }

            customerInfo = CheckoutPreviewDto.CustomerInfo.builder()
                    .customerId(customer.getCustomerId())
                    .fullName(customer.getFullName())
                    .email(customer.getEmail())
                    .phone(customer.getPhone())
                    .membershipTier(tier)
                    .loyaltyPoints(customer.getLoyaltyPoints())
                    .build();

            // 2. Địa chỉ mặc định
            Optional<CustomerAddress> defaultAddr = customerAddressRepository.findByCustomerCustomerIdAndIsDefaultTrue(customer.getCustomerId());
            if (defaultAddr.isPresent()) {
                CustomerAddress a = defaultAddr.get();
                addressPreview = CheckoutPreviewDto.AddressPreview.builder()
                        .addressId(a.getAddressId())
                        .receiverName(a.getReceiverName())
                        .receiverPhone(a.getReceiverPhone())
                        .province(a.getProvince())
                        .district(a.getDistrict())
                        .ward(a.getWard())
                        .streetAddress(a.getStreetAddress())
                        .build();
            }
        }

        // 3. Danh sách sản phẩm
        List<CheckoutPreviewDto.ItemPreview> itemPreviews = new ArrayList<>();
        BigDecimal subtotal = BigDecimal.ZERO;
        BigDecimal directDiscount = BigDecimal.ZERO;

        for (int i = 0; i < variantIds.size(); i++) {
            Long vId = variantIds.get(i);
            int qty = (quantities != null && quantities.size() > i && quantities.get(i) != null) ? quantities.get(i) : 1;

            ProductVariant variant = productVariantRepository.findWithProductAndImagesById(vId)
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy biến thể sản phẩm #" + vId));

            Product product = variant.getProduct();
            BigDecimal salePrice = variant.getSalePrice() != null ? variant.getSalePrice() : BigDecimal.ZERO;
            BigDecimal originalPrice = salePrice.multiply(new BigDecimal("1.15")).setScale(0, RoundingMode.HALF_UP);

            // Kiểm tra xem có trong Flash Sale đang active không
            // Quy tắc: Giá hiển thị ở giỏ hàng/thanh toán do BACKEND quyết định: nếu sản phẩm thuộc slot đang ACTIVE và còn suất thì áp giá Flash Sale
            // Mỗi SĐT/tài khoản chỉ mua tối đa 1 sản phẩm cùng loại
            boolean isFlashSale = false;
            Optional<FlashSaleItem> fsOpt = flashSaleItemRepository.findActiveFlashSaleItemByProductId(product.getProductId());
            if (fsOpt.isPresent()) {
                FlashSaleItem fsi = fsOpt.get();
                int remaining = (fsi.getTotalStock() != null ? fsi.getTotalStock() : 0)
                        - (fsi.getSoldCount() != null ? fsi.getSoldCount() : 0)
                        - (fsi.getReservedQuantity() != null ? fsi.getReservedQuantity() : 0);

                boolean userAlreadyBought = false;
                if (customer != null) {
                    int bought = flashSaleUserPurchaseRepository.countPurchasedByCustomerOrPhone(
                            fsi.getId(), product.getProductId(), customer.getCustomerId(), customer.getPhone());
                    int reserved = inventoryReservationRepository.getReservedQuantityForUserOrPhoneAndFlashSaleItem(
                            fsi.getId(), customer.getCustomerId(), customer.getPhone());
                    if (bought > 0 || reserved > 0) {
                        userAlreadyBought = true;
                    }
                }

                if (remaining >= qty && !userAlreadyBought && qty <= 1) {
                    salePrice = fsi.getSalePrice();
                    originalPrice = fsi.getOriginalPrice();
                    isFlashSale = true;
                }
            }

            BigDecimal discountPerItem = originalPrice.subtract(salePrice).max(BigDecimal.ZERO);
            BigDecimal lineTotal = salePrice.multiply(BigDecimal.valueOf(qty));

            Integer availableStock = inventoryRepository.getAvailableStockByVariantId(vId);
            boolean inStock = availableStock != null && availableStock >= qty;

            String imageUrl = (product.getImages() != null && !product.getImages().isEmpty())
                    ? product.getImages().get(0).getUrl()
                    : "https://images.unsplash.com/photo-1510557880182-3d4d3cba35a5?w=400";

            itemPreviews.add(CheckoutPreviewDto.ItemPreview.builder()
                    .variantId(vId)
                    .productId(product.getProductId())
                    .name(product.getName() + " (" + variant.getSku() + ")")
                    .sku(variant.getSku())
                    .imageUrl(imageUrl)
                    .quantity(qty)
                    .salePrice(salePrice)
                    .originalPrice(originalPrice)
                    .discountAmount(discountPerItem)
                    .lineTotal(lineTotal)
                    .inStock(inStock)
                    .isFlashSale(isFlashSale)
                    .build());

            if (inStock) {
                subtotal = subtotal.add(lineTotal);
                directDiscount = directDiscount.add(discountPerItem.multiply(BigDecimal.valueOf(qty)));
            }
        }

        BigDecimal threshold = getFreeShippingThreshold();
        BigDecimal stdFee = getStandardShippingFee();
        boolean isFreeShipping = subtotal.compareTo(threshold) >= 0;
        BigDecimal shippingFee = isFreeShipping || subtotal.compareTo(BigDecimal.ZERO) == 0 ? BigDecimal.ZERO : stdFee;
        BigDecimal totalAmount = subtotal.add(shippingFee);

        CheckoutPreviewDto.PricingSummary pricing = CheckoutPreviewDto.PricingSummary.builder()
                .totalItems(itemPreviews.size())
                .subtotal(subtotal)
                .directDiscount(directDiscount)
                .voucherDiscount(BigDecimal.ZERO)
                .shippingFee(shippingFee)
                .totalAmount(totalAmount)
                .totalSavings(directDiscount)
                .isFreeShipping(isFreeShipping)
                .build();

        return CheckoutPreviewDto.builder()
                .customer(customerInfo)
                .items(itemPreviews)
                .pricing(pricing)
                .defaultAddress(addressPreview)
                .freeShippingThreshold(threshold)
                .standardShippingFee(stdFee)
                .idempotencyKey(UUID.randomUUID().toString())
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public CheckoutCalculateDto calculate(Customer customer, CheckoutCalculateRequest request) {
        BigDecimal subtotal = BigDecimal.ZERO;
        BigDecimal directDiscount = BigDecimal.ZERO;
        int totalItems = 0;

        for (CheckoutCalculateRequest.ItemRequest item : request.getItems()) {
            ProductVariant variant = productVariantRepository.findWithProductAndImagesById(item.getVariantId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy biến thể #" + item.getVariantId()));

            int qty = item.getQuantity() != null && item.getQuantity() > 0 ? item.getQuantity() : 1;
            totalItems += qty;

            BigDecimal salePrice = variant.getSalePrice() != null ? variant.getSalePrice() : BigDecimal.ZERO;
            BigDecimal originalPrice = salePrice.multiply(new BigDecimal("1.15")).setScale(0, RoundingMode.HALF_UP);

            // Flash Sale check
            // Quy tắc: Chỉ áp dụng khi online, còn suất, và mỗi tài khoản/SĐT tối đa 1 sản phẩm
            Optional<FlashSaleItem> fsOpt = flashSaleItemRepository.findActiveFlashSaleItemByProductId(variant.getProduct().getProductId());
            if (fsOpt.isPresent()) {
                FlashSaleItem fsi = fsOpt.get();
                int remaining = (fsi.getTotalStock() != null ? fsi.getTotalStock() : 0)
                        - (fsi.getSoldCount() != null ? fsi.getSoldCount() : 0)
                        - (fsi.getReservedQuantity() != null ? fsi.getReservedQuantity() : 0);

                boolean userAlreadyBought = false;
                if (customer != null) {
                    int bought = flashSaleUserPurchaseRepository.countPurchasedByCustomerOrPhone(
                            fsi.getId(), variant.getProduct().getProductId(), customer.getCustomerId(), customer.getPhone());
                    int reserved = inventoryReservationRepository.getReservedQuantityForUserOrPhoneAndFlashSaleItem(
                            fsi.getId(), customer.getCustomerId(), customer.getPhone());
                    if (bought > 0 || reserved > 0) {
                        userAlreadyBought = true;
                    }
                }

                boolean isOnline = request.getPaymentMethod() == null || isOnlinePayment(request.getPaymentMethod());

                if (remaining >= qty && !userAlreadyBought && qty <= 1 && isOnline) {
                    salePrice = fsi.getSalePrice();
                    originalPrice = fsi.getOriginalPrice();
                }
            }

            BigDecimal discountPerItem = originalPrice.subtract(salePrice).max(BigDecimal.ZERO);
            BigDecimal lineTotal = salePrice.multiply(BigDecimal.valueOf(qty));

            subtotal = subtotal.add(lineTotal);
            directDiscount = directDiscount.add(discountPerItem.multiply(BigDecimal.valueOf(qty)));
        }

        // Voucher discount
        BigDecimal voucherDiscount = BigDecimal.ZERO;
        CheckoutCalculateDto.AppliedVoucher appliedVoucher = null;

        if (request.getCouponCode() != null && !request.getCouponCode().trim().isEmpty()) {
            Optional<Coupon> couponOpt = couponRepository.findByCodeIgnoreCase(request.getCouponCode().trim());
            if (couponOpt.isPresent()) {
                Coupon coupon = couponOpt.get();
                OffsetDateTime now = OffsetDateTime.now();

                boolean isTimeValid = (coupon.getStartsAt() == null || now.isAfter(coupon.getStartsAt()))
                        && (coupon.getEndsAt() == null || now.isBefore(coupon.getEndsAt()));
                boolean isUsageValid = (coupon.getUsageLimit() == null || (coupon.getUsedCount() + coupon.getReservedCount()) < coupon.getUsageLimit());
                boolean isMinOrderValid = (coupon.getMinOrderValue() == null || subtotal.compareTo(coupon.getMinOrderValue()) >= 0);

                if (isTimeValid && isUsageValid && isMinOrderValid) {
                    if (coupon.getType() == DiscountType.fixed) {
                        voucherDiscount = coupon.getValue().min(subtotal);
                    } else if (coupon.getType() == DiscountType.percent) {
                        BigDecimal pct = coupon.getValue().divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP);
                        voucherDiscount = subtotal.multiply(pct).setScale(0, RoundingMode.HALF_UP);
                        if (coupon.getMaxDiscount() != null) {
                            voucherDiscount = voucherDiscount.min(coupon.getMaxDiscount());
                        }
                    }
                    appliedVoucher = CheckoutCalculateDto.AppliedVoucher.builder()
                            .code(coupon.getCode())
                            .discount(voucherDiscount)
                            .description("Đã áp dụng mã " + coupon.getCode())
                            .build();
                }
            }
        }

        // Phí vận chuyển
        BigDecimal threshold = getFreeShippingThreshold();
        boolean isStorePickup = "STORE_PICKUP".equalsIgnoreCase(request.getReceiveType());
        boolean isFreeShipping = isStorePickup || subtotal.compareTo(threshold) >= 0;
        BigDecimal shippingFee = isFreeShipping || subtotal.compareTo(BigDecimal.ZERO) == 0 ? BigDecimal.ZERO : getStandardShippingFee();

        BigDecimal totalAmount = subtotal.subtract(voucherDiscount).add(shippingFee).max(BigDecimal.ZERO);
        BigDecimal totalSavings = directDiscount.add(voucherDiscount);

        return CheckoutCalculateDto.builder()
                .totalItems(totalItems)
                .subtotal(subtotal)
                .directDiscount(directDiscount)
                .voucherDiscount(voucherDiscount)
                .shippingFee(shippingFee)
                .totalAmount(totalAmount)
                .totalSavings(totalSavings)
                .isFreeShipping(isFreeShipping)
                .freeShippingThreshold(threshold)
                .appliedVoucher(appliedVoucher)
                .build();
    }

    @Override
    @Transactional
    public CheckoutSubmitResponse submitCheckout(Customer customer, String idempotencyKey, CheckoutSubmitRequest request, String ipAddress) {
        if (idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
            idempotencyKey = UUID.randomUUID().toString();
        }
        idempotencyKey = idempotencyKey.trim();

        // 1. Idempotency Check: Compute SHA-256 hash of request payload
        String requestJson;
        try {
            requestJson = objectMapper.writeValueAsString(request);
        } catch (Exception e) {
            requestJson = request.toString();
        }
        String requestHash = calculateSha256(requestJson);
        OffsetDateTime idempotencyExpires = OffsetDateTime.now().plusHours(24);

        int inserted = checkoutIdempotencyRepository.insertOnConflictDoNothing(
                customer.getCustomerId(),
                idempotencyKey,
                requestHash,
                idempotencyExpires
        );

        if (inserted == 0) {
            // Key already exists! Check status and hash
            CheckoutIdempotency existing = checkoutIdempotencyRepository
                    .findByCustomerCustomerIdAndIdempotencyKey(customer.getCustomerId(), idempotencyKey)
                    .orElse(null);

            if (existing != null) {
                if (!existing.getRequestHash().equals(requestHash)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency-Key đã được sử dụng cho một đơn hàng khác.");
                }
                if ("PROCESSING".equals(existing.getStatus())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Đơn hàng đang được xử lý, vui lòng không nhấn nhiều lần.");
                }
                if ("COMPLETED".equals(existing.getStatus()) && existing.getResponseSnapshot() != null) {
                    try {
                        return objectMapper.readValue(existing.getResponseSnapshot(), CheckoutSubmitResponse.class);
                    } catch (Exception e) {
                        log.warn("Lỗi đọc response_snapshot của idempotency, tiến hành xử lý lại", e);
                    }
                }
            }
        }

        // 2. PostgreSQL Advisory Lock (L1a: customerId, L1b: phoneHash) to serialize concurrent requests
        entityManager.createNativeQuery("SELECT pg_advisory_xact_lock(:cId)")
                .setParameter("cId", customer.getCustomerId())
                .getSingleResult();

        String normalizedPhone = request.getCustomerPhone();
        if (normalizedPhone == null || normalizedPhone.isBlank()) {
            normalizedPhone = customer.getPhone();
        }
        if (normalizedPhone != null && !normalizedPhone.isBlank()) {
            normalizedPhone = normalizedPhone.trim();
            entityManager.createNativeQuery("SELECT pg_advisory_xact_lock(:pHash)")
                    .setParameter("pHash", (long) normalizedPhone.hashCode())
                    .getSingleResult();
        }

        // 3. Giới hạn tối đa 3 đơn STORE đang giữ hàng (CONFIRMED) của user
        boolean isStorePickup = "STORE_PICKUP".equalsIgnoreCase(request.getReceiveType());
        if (isStorePickup) {
            Number activeStoreOrders = (Number) entityManager.createNativeQuery(
                    "SELECT COUNT(*) FROM orders WHERE customer_id = :cId AND receive_type = 'STORE_PICKUP' AND status = 'confirmed'")
                    .setParameter("cId", customer.getCustomerId())
                    .getSingleResult();

            if (activeStoreOrders != null && activeStoreOrders.intValue() >= 3) {
                throw new IllegalStateException("Quý khách đang có 3 đơn hàng chờ nhận tại cửa hàng. Vui lòng nhận máy hoặc hủy bớt trước khi tạo thêm đơn mới.");
            }
        }

        // 4. Deadlock Prevention: Sắp xếp các item theo variantId ASC
        List<CheckoutSubmitRequest.ItemRequest> sortedItems = new ArrayList<>(request.getItems());
        sortedItems.sort(Comparator.comparing(CheckoutSubmitRequest.ItemRequest::getVariantId));

        // 4.1 Chống double-checkout cùng 1 giỏ hàng khi đổi Idempotency-Key (đã xác nhận Mua ngay luôn thêm vào cart_items trước)
        Cart userCart = cartRepository.findByCustomerCustomerId(customer.getCustomerId()).orElse(null);
        Map<Long, Integer> requestedQtyByVariant = new LinkedHashMap<>();
        for (CheckoutSubmitRequest.ItemRequest item : sortedItems) {
            int q = item.getQuantity() != null && item.getQuantity() > 0 ? item.getQuantity() : 1;
            requestedQtyByVariant.merge(item.getVariantId(), q, Integer::sum);
        }
        if (userCart == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Giỏ hàng đã thay đổi hoặc đơn hàng vừa được tạo trước đó. Vui lòng tải lại giỏ hàng.");
        }
        Map<Long, Integer> cartQtyByVariant = cartItemRepository.findByIdCartId(userCart.getCartId()).stream()
                .collect(Collectors.toMap(ci -> ci.getVariant().getVariantId(), CartItem::getQuantity, Integer::sum));
        for (Map.Entry<Long, Integer> entry : requestedQtyByVariant.entrySet()) {
            int availableInCart = cartQtyByVariant.getOrDefault(entry.getKey(), 0);
            if (availableInCart < entry.getValue()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Giỏ hàng đã thay đổi hoặc đơn hàng vừa được tạo trước đó. Vui lòng tải lại giỏ hàng.");
            }
        }

        // 5. Xác định kho xuất hàng
        Integer targetWarehouseId = null;
        if (isStorePickup) {
            if (request.getStoreId() == null) {
                throw new IllegalArgumentException("Vui lòng chọn cửa hàng để nhận máy.");
            }
            targetWarehouseId = request.getStoreId();
        } else {
            // HOME_DELIVERY: Thuật toán định tuyến kho
            String province = request.getShippingAddress() != null ? request.getShippingAddress().getProvince() : null;
            targetWarehouseId = determineWarehouseForDelivery(sortedItems, province);
        }

        // 6. Reserve Tồn kho & Flash Sale
        BigDecimal subtotal = BigDecimal.ZERO;
        BigDecimal directDiscount = BigDecimal.ZERO;
        List<OrderItem> orderItems = new ArrayList<>();
        List<InventoryReservation> reservations = new ArrayList<>();

        for (CheckoutSubmitRequest.ItemRequest item : sortedItems) {
            ProductVariant variant = productVariantRepository.findWithProductAndImagesById(item.getVariantId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy sản phẩm #" + item.getVariantId()));

            int qty = item.getQuantity() != null && item.getQuantity() > 0 ? item.getQuantity() : 1;
            Product product = variant.getProduct();

            BigDecimal salePrice = variant.getSalePrice() != null ? variant.getSalePrice() : BigDecimal.ZERO;
            BigDecimal originalPrice = salePrice.multiply(new BigDecimal("1.15")).setScale(0, RoundingMode.HALF_UP);

            Long flashSaleItemId = null;
            Optional<FlashSaleItem> fsOpt = flashSaleItemRepository.findActiveFlashSaleItemByProductId(product.getProductId());
            if (fsOpt.isPresent()) {
                FlashSaleItem fsi = fsOpt.get();
                // 1. Quy tắc: Chỉ áp dụng khi thanh toán online thành công
                boolean isOnline = isOnlinePayment(request.getPaymentMethod());
                if (!isOnline) {
                    throw new IllegalArgumentException("Sản phẩm Flash Sale '" + product.getName() + "' chỉ áp dụng khi thanh toán online (VNPAY, Chuyển khoản, Thẻ). Quý khách vui lòng chọn phương thức thanh toán online.");
                }

                // 2. Quy tắc: Mỗi SĐT / tài khoản chỉ mua tối đa 1 sản phẩm cùng loại trong Flash Sale
                if (qty > 1) {
                    throw new IllegalArgumentException("Sản phẩm Flash Sale '" + product.getName() + "' chỉ được mua tối đa 1 sản phẩm trên mỗi tài khoản / số điện thoại.");
                }

                String phone = normalizedPhone;

                // Kiểm tra đã mua hoặc đang giữ chỗ chưa (trong cùng transaction)
                int purchased = flashSaleUserPurchaseRepository.countPurchasedByCustomerOrPhone(
                        fsi.getId(), product.getProductId(), customer != null ? customer.getCustomerId() : null, phone);
                int reserved = inventoryReservationRepository.getReservedQuantityForUserOrPhoneAndFlashSaleItem(
                        fsi.getId(), customer != null ? customer.getCustomerId() : null, phone);

                if (purchased > 0 || reserved > 0) {
                    throw new IllegalArgumentException("Số điện thoại hoặc tài khoản của bạn đã mua hoặc đang có đơn giữ chỗ sản phẩm Flash Sale '" + product.getName() + "'. Mỗi số điện thoại / tài khoản chỉ được mua tối đa 1 sản phẩm.");
                }

                // Atomic conditional reserve Flash Sale item chống oversell
                int fsUpdated = flashSaleItemRepository.atomicReserveQuantity(fsi.getId(), qty);
                if (fsUpdated == 0) {
                    throw new IllegalStateException("Rất tiếc! Suất ưu đãi Flash Sale cho sản phẩm '" + product.getName() + "' đã hết hoặc vừa được khách hàng khác giữ chỗ.");
                }

                flashSaleItemId = fsi.getId();
                salePrice = fsi.getSalePrice();
                originalPrice = fsi.getOriginalPrice();
            }

            // Atomic reserve kho
            int invUpdated = inventoryRepository.atomicReserveStock(variant.getVariantId(), targetWarehouseId, qty);
            if (invUpdated == 0) {
                // Hết hàng tại kho
                String storeName = warehouseRepository.findById(targetWarehouseId).map(Warehouse::getName).orElse("Kho xuất");
                throw new IllegalStateException("Sản phẩm '" + product.getName() + "' không đủ số lượng tồn tại " + storeName);
            }

            BigDecimal discountPerItem = originalPrice.subtract(salePrice).max(BigDecimal.ZERO);
            BigDecimal lineTotal = salePrice.multiply(BigDecimal.valueOf(qty));

            subtotal = subtotal.add(lineTotal);
            directDiscount = directDiscount.add(discountPerItem.multiply(BigDecimal.valueOf(qty)));

            String imageUrl = (product.getImages() != null && !product.getImages().isEmpty())
                    ? product.getImages().get(0).getUrl()
                    : "https://images.unsplash.com/photo-1510557880182-3d4d3cba35a5?w=400";

            OrderItem oi = OrderItem.builder()
                    .variant(variant)
                    .quantity(qty)
                    .unitPrice(salePrice)
                    .unitCost(variant.getCostPrice() != null ? variant.getCostPrice() : BigDecimal.ZERO)
                    .productNameSnapshot(product.getName() + " (" + variant.getSku() + ")")
                    .productImageSnapshot(imageUrl)
                    .originalPrice(originalPrice)
                    .salePrice(salePrice)
                    .flashSaleItemId(flashSaleItemId)
                    .build();

            orderItems.add(oi);
        }

        // 7. Lock Coupon (PESSIMISTIC_WRITE) và Reserve Voucher
        BigDecimal voucherDiscount = BigDecimal.ZERO;
        Coupon lockedCoupon = null;

        if (request.getCouponCode() != null && !request.getCouponCode().trim().isEmpty()) {
            Optional<Coupon> couponOpt = couponRepository.findByCodeIgnoreCaseWithLock(request.getCouponCode().trim());
            if (couponOpt.isPresent()) {
                Coupon c = couponOpt.get();
                OffsetDateTime now = OffsetDateTime.now();

                boolean isTimeValid = (c.getStartsAt() == null || now.isAfter(c.getStartsAt()))
                        && (c.getEndsAt() == null || now.isBefore(c.getEndsAt()));
                boolean isUsageValid = (c.getUsageLimit() == null || (c.getUsedCount() + c.getReservedCount()) < c.getUsageLimit());
                boolean isMinOrderValid = (c.getMinOrderValue() == null || subtotal.compareTo(c.getMinOrderValue()) >= 0);

                long userUsageCount = voucherUsageRepository.countUsageByCouponAndCustomer(c.getCouponId(), customer.getCustomerId());
                int maxPerUser = c.getMaxUsagePerUser() != null ? c.getMaxUsagePerUser() : 1;

                if (isTimeValid && isUsageValid && isMinOrderValid && userUsageCount < maxPerUser) {
                    lockedCoupon = c;
                    if (c.getType() == DiscountType.fixed) {
                        voucherDiscount = c.getValue().min(subtotal);
                    } else if (c.getType() == DiscountType.percent) {
                        BigDecimal pct = c.getValue().divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP);
                        voucherDiscount = subtotal.multiply(pct).setScale(0, RoundingMode.HALF_UP);
                        if (c.getMaxDiscount() != null) {
                            voucherDiscount = voucherDiscount.min(c.getMaxDiscount());
                        }
                    }
                    c.setReservedCount(c.getReservedCount() + 1);
                    couponRepository.save(c);
                } else {
                    throw new IllegalStateException("Mã giảm giá không hợp lệ, đã hết lượt hoặc chưa đạt giá trị đơn tối thiểu.");
                }
            }
        }

        // 8. Tính phí vận chuyển & tổng tiền
        BigDecimal threshold = getFreeShippingThreshold();
        boolean isFreeShipping = isStorePickup || subtotal.compareTo(threshold) >= 0;
        BigDecimal shippingFee = isFreeShipping || subtotal.compareTo(BigDecimal.ZERO) == 0 ? BigDecimal.ZERO : getStandardShippingFee();
        BigDecimal totalAmount = subtotal.subtract(voucherDiscount).add(shippingFee).max(BigDecimal.ZERO);

        // 9. Sinh mã đơn hàng và thời gian hết hạn
        String dateStr = OffsetDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        String randomStr = String.format("%04d", new Random().nextInt(10000));
        String orderCode = "ORD-" + dateStr + "-" + randomStr;

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime expiresAt = isStorePickup ? now.plusHours(24) : now.plusMinutes(15);
        OrderStatus initialStatus = isStorePickup ? OrderStatus.confirmed : OrderStatus.pending_payment;

        // 10. Tạo đơn hàng (Order)
        Warehouse chosenWarehouse = warehouseRepository.findById(targetWarehouseId).orElse(null);

        Order order = Order.builder()
                .orderCode(orderCode)
                .customer(customer)
                .couponId(lockedCoupon != null ? lockedCoupon.getCouponId() : null)
                .orderDate(now)
                .status(initialStatus)
                .receiveType(isStorePickup ? "STORE_PICKUP" : "HOME_DELIVERY")
                .storeId(isStorePickup ? targetWarehouseId : null)
                .shippingProvince(request.getShippingAddress() != null ? request.getShippingAddress().getProvince() : (chosenWarehouse != null ? chosenWarehouse.getProvince() : null))
                .shippingDistrict(request.getShippingAddress() != null ? request.getShippingAddress().getDistrict() : (chosenWarehouse != null ? chosenWarehouse.getDistrict() : null))
                .shippingWard(request.getShippingAddress() != null ? request.getShippingAddress().getWard() : null)
                .shippingStreet(request.getShippingAddress() != null ? request.getShippingAddress().getStreet() : (chosenWarehouse != null ? chosenWarehouse.getAddress() : null))
                .customerName(request.getCustomerName())
                .customerPhone(request.getCustomerPhone())
                .customerEmail(request.getCustomerEmail())
                .needInvoice(request.isNeedInvoice())
                .paymentMethod(request.getPaymentMethod())
                .subtotal(subtotal)
                // discount_amount chỉ dành cho giảm giá cấp đơn không phải voucher; chênh lệch giá niêm yết đã lưu ở order_items.original_price/sale_price
                .discountAmount(BigDecimal.ZERO)
                .voucherDiscount(voucherDiscount)
                .shippingFee(shippingFee)
                .totalAmount(totalAmount)
                .note(request.getNote())
                .channel("web")
                .expiresAt(expiresAt)
                .updatedAt(now)
                .build();

        Order savedOrder = orderRepository.save(order);

        // Lưu OrderItems
        for (OrderItem oi : orderItems) {
            oi.setOrder(savedOrder);
        }
        savedOrder.setItems(orderItems);
        orderRepository.saveAndFlush(savedOrder);
        // Đồng bộ lại giá trị do trigger V5 tính toán (subtotal / total_amount)
        entityManager.refresh(savedOrder);

        // Lưu InventoryReservation
        for (OrderItem oi : orderItems) {
            InventoryReservation res = InventoryReservation.builder()
                    .order(savedOrder)
                    .variant(oi.getVariant())
                    .warehouse(chosenWarehouse)
                    .flashSaleItemId(oi.getFlashSaleItemId())
                    .quantity(oi.getQuantity())
                    .status("RESERVED")
                    .expiresAt(expiresAt)
                    .build();
            inventoryReservationRepository.save(res);
        }

        // Lưu VoucherUsage
        if (lockedCoupon != null) {
            VoucherUsage vu = VoucherUsage.builder()
                    .coupon(lockedCoupon)
                    .customer(customer)
                    .order(savedOrder)
                    .discountAmount(voucherDiscount)
                    .status("RESERVED")
                    .expiresAt(expiresAt)
                    .build();
            voucherUsageRepository.save(vu);
        }

        // Lưu Hóa đơn công ty nếu có
        if (request.isNeedInvoice() && request.getInvoiceInfo() != null) {
            OrderInvoiceInfo inv = OrderInvoiceInfo.builder()
                    .order(savedOrder)
                    .taxCode(request.getInvoiceInfo().getTaxCode())
                    .companyName(request.getInvoiceInfo().getCompanyName())
                    .companyAddress(request.getInvoiceInfo().getCompanyAddress())
                    .companyEmail(request.getInvoiceInfo().getCompanyEmail())
                    .build();
            orderInvoiceInfoRepository.save(inv);
        }

        // Lưu PaymentTransaction
        String provider = request.getPaymentMethod();
        String providerTxnRef;
        if ("STORE".equalsIgnoreCase(provider)) {
            providerTxnRef = "STORE_" + orderCode + "_" + System.currentTimeMillis() + "_" + String.format("%04X", new Random().nextInt(0xFFFF));
        } else {
            providerTxnRef = "VNP_" + orderCode + "_1_" + System.currentTimeMillis();
        }

        PaymentTransaction txn = PaymentTransaction.builder()
                .order(savedOrder)
                .paymentMethod(request.getPaymentMethod())
                .provider(provider)
                .amount(totalAmount)
                .currency("VND")
                .status("INITIATED")
                .providerTxnRef(providerTxnRef)
                .requestPayload(requestJson)
                .expiredAt(expiresAt)
                .build();
        paymentTransactionRepository.save(txn);

        // Xóa các sản phẩm đã mua khỏi giỏ hàng
        try {
            Optional<Cart> cartOpt = cartRepository.findByCustomerCustomerId(customer.getCustomerId());
            if (cartOpt.isPresent()) {
                Cart cart = cartOpt.get();
                for (CheckoutSubmitRequest.ItemRequest item : sortedItems) {
                    cartItemRepository.deleteByIdCartIdAndIdVariantId(cart.getCartId(), item.getVariantId());
                }
            }
        } catch (Exception e) {
            log.warn("Không thể xóa sản phẩm khỏi giỏ hàng sau khi checkout:", e);
        }

        // Sinh payment URL nếu là VNPAY
        String paymentUrl = null;
        if ("VNPAY".equalsIgnoreCase(provider)) {
            paymentUrl = vnPayService.createPaymentUrl(
                    savedOrder.getOrderCode(),
                    providerTxnRef,
                    totalAmount.longValue(),
                    ipAddress != null ? ipAddress : "127.0.0.1"
            );
        }

        CheckoutSubmitResponse response = CheckoutSubmitResponse.builder()
                .orderId(savedOrder.getOrderId())
                .orderCode(savedOrder.getOrderCode())
                .status(savedOrder.getStatus().name())
                .totalAmount(savedOrder.getTotalAmount())
                .paymentMethod(savedOrder.getPaymentMethod())
                .paymentUrl(paymentUrl)
                .qrPayload(null)
                .expiresAt(savedOrder.getExpiresAt())
                .message(isStorePickup ? "Đặt giữ hàng tại cửa hàng thành công!" : "Khởi tạo đơn hàng thành công, vui lòng thanh toán.")
                .build();

        // Cập nhật Idempotency record sang COMPLETED
        try {
            String respJson = objectMapper.writeValueAsString(response);
            CheckoutIdempotency idemp = checkoutIdempotencyRepository
                    .findByCustomerCustomerIdAndIdempotencyKey(customer.getCustomerId(), idempotencyKey)
                    .orElse(null);
            if (idemp != null) {
                idemp.setOrderId(savedOrder.getOrderId());
                idemp.setStatus("COMPLETED");
                idemp.setResponseSnapshot(respJson);
                checkoutIdempotencyRepository.save(idemp);
            }
        } catch (Exception e) {
            log.warn("Lỗi lưu snapshot idempotency:", e);
        }

        log.info("Khách hàng {} tạo đơn {} thành công. Mã đơn: {}, Tổng tiền: {}",
                customer.getEmail(), savedOrder.getOrderId(), savedOrder.getOrderCode(), savedOrder.getTotalAmount());

        return response;
    }

    private Integer determineWarehouseForDelivery(List<CheckoutSubmitRequest.ItemRequest> items, String province) {
        List<Warehouse> activeWarehouses = warehouseRepository.findAll().stream()
                .filter(w -> Boolean.TRUE.equals(w.getIsActive()))
                .collect(Collectors.toList());

        // TẦNG 1: Cùng tỉnh/thành
        if (province != null && !province.trim().isEmpty()) {
            String pQuery = province.trim().toLowerCase();
            for (Warehouse w : activeWarehouses) {
                if (w.getProvince() != null && w.getProvince().toLowerCase().contains(pQuery)) {
                    if (isWarehouseHasStockForAll(w.getWarehouseId(), items)) {
                        return w.getWarehouseId();
                    }
                }
            }
        }

        // TẦNG 2: Kho tổng vùng (Regional Hub)
        String region = mapProvinceToRegion(province);
        for (Warehouse w : activeWarehouses) {
            if (Boolean.TRUE.equals(w.getIsRegionalHub()) && region.equalsIgnoreCase(w.getRegion())) {
                if (isWarehouseHasStockForAll(w.getWarehouseId(), items)) {
                    return w.getWarehouseId();
                }
            }
        }

        // TẦNG 3: Kho bất kỳ có đủ hàng
        for (Warehouse w : activeWarehouses) {
            if (isWarehouseHasStockForAll(w.getWarehouseId(), items)) {
                return w.getWarehouseId();
            }
        }

        // Mặc định kho tổng 1 nếu không xác định được
        return activeWarehouses.isEmpty() ? 1 : activeWarehouses.get(0).getWarehouseId();
    }

    private boolean isWarehouseHasStockForAll(Integer warehouseId, List<CheckoutSubmitRequest.ItemRequest> items) {
        for (CheckoutSubmitRequest.ItemRequest item : items) {
            Optional<Integer> stockOpt = inventoryRepository.getAvailableStockByVariantIdAndWarehouseId(item.getVariantId(), warehouseId);
            int available = stockOpt.orElse(0);
            if (available < (item.getQuantity() != null ? item.getQuantity() : 1)) {
                return false;
            }
        }
        return true;
    }

    private String mapProvinceToRegion(String province) {
        if (province == null) return "SOUTH";
        String p = province.toLowerCase();
        if (p.contains("hà nội") || p.contains("hải phòng") || p.contains("bắc ninh") || p.contains("thái nguyên")) {
            return "NORTH";
        }
        if (p.contains("đà nẵng") || p.contains("huế") || p.contains("quảng nam") || p.contains("khánh hòa")) {
            return "CENTRAL";
        }
        return "SOUTH";
    }

    @Override
    @Transactional
    public boolean handlePaymentSuccess(String providerTxnRef, String gatewayTxnNo, String callbackPayload) {
        // Global Lock Ordering: đọc orderId không khóa -> L2 (Order) -> L3 (PaymentTransaction) -> L4 -> L5 (Coupon)
        Long orderId = paymentTransactionRepository.findOrderIdByProviderTxnRef(providerTxnRef).orElse(null);
        if (orderId == null) {
            log.warn("Không tìm thấy giao dịch thanh toán với provider_txn_ref = {}", providerTxnRef);
            return false;
        }

        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            log.warn("Không tìm thấy đơn hàng #{} cho giao dịch {}", orderId, providerTxnRef);
            return false;
        }

        PaymentTransaction txn = paymentTransactionRepository.findByProviderTxnRefForUpdate(providerTxnRef).orElse(null);
        if (txn == null) {
            log.warn("Không tìm thấy giao dịch thanh toán với provider_txn_ref = {}", providerTxnRef);
            return false;
        }

        String txnStatus = txn.getStatus();
        if (PaymentTransaction.STATUS_SUCCESS.equalsIgnoreCase(txnStatus)
                || PaymentTransaction.STATUS_REFUND_PENDING.equalsIgnoreCase(txnStatus)
                || PaymentTransaction.STATUS_REFUND_PROCESSING.equalsIgnoreCase(txnStatus)
                || PaymentTransaction.STATUS_REFUNDED.equalsIgnoreCase(txnStatus)) {
            log.info("Giao dịch {} đã được xử lý trước đó với trạng thái {} (Idempotent)", providerTxnRef, txnStatus);
            return true;
        }

        Long txnId = txn.getId();
        Long customerId = order.getCustomer() != null ? order.getCustomer().getCustomerId() : null;
        String orderCode = order.getOrderCode();
        OffsetDateTime now = OffsetDateTime.now();

        // Chặn IPN thành công biến đơn đã hủy / hoàn trả thành paid -> chuyển giao dịch sang REFUND_PENDING + cảnh báo admin
        if (order.getStatus() == OrderStatus.cancelled || order.getStatus() == OrderStatus.returned) {
            String prevStatus = order.getStatus().name();
            log.warn("Đơn hàng #{} đang ở trạng thái {}, nhưng nhận IPN thanh toán thành công! Chuyển giao dịch {} sang REFUND_PENDING.",
                    orderId, prevStatus, providerTxnRef);
            txn.setStatus(PaymentTransaction.STATUS_REFUND_PENDING);
            txn.setProviderTransactionNo(gatewayTxnNo);
            txn.setCallbackPayload(callbackPayload);
            txn.setPaidAt(now);
            paymentTransactionRepository.saveAndFlush(txn);

            writeOrderAuditLog(orderId, prevStatus, prevStatus,
                    "IPN_SUCCESS_ON_" + prevStatus.toUpperCase(),
                    "txnRef=" + providerTxnRef + ", gatewayTxnNo=" + gatewayTxnNo);
            createUrgentOrderTicket(orderId, customerId,
                    "Cần hoàn tiền đơn " + orderCode + " (đã thanh toán sau khi hủy)",
                    "Nhận IPN thanh toán thành công (" + providerTxnRef + " / " + gatewayTxnNo
                            + ") cho đơn hàng đang ở trạng thái " + prevStatus
                            + ". Giao dịch đã được chuyển sang REFUND_PENDING, vui lòng kiểm tra và hoàn tiền.");
            return true;
        }

        boolean reConsumeReleasedVoucher = false;
        // Kiểm tra xem đơn hàng có bị EXPIRED do IPN đến trễ không
        if (order.getStatus() == OrderStatus.expired) {
            log.warn("Đơn hàng #{} đã hết hạn (EXPIRED), IPN đến trễ! Đang thử re-reserve tồn kho...", orderId);
            boolean reReserved = attemptReReserve(orderId, now);
            // Reload và khóa lại đúng thứ tự L2 -> L3 sau khi @Modifying(clearAutomatically = true) xóa persistence context
            order = orderRepository.findByIdForUpdate(orderId).orElseThrow();
            txn = paymentTransactionRepository.findByIdForUpdate(txnId).orElseThrow();
            if (!reReserved) {
                // Đã thu tiền nhưng hết hàng: KHÔNG trừ kho âm, KHÔNG tạo reservation giả
                order.setStatus(OrderStatus.fulfillment_hold);
                order.setUpdatedAt(now);
                orderRepository.saveAndFlush(order);

                txn.setStatus(PaymentTransaction.STATUS_REFUND_PENDING);
                txn.setProviderTransactionNo(gatewayTxnNo);
                txn.setCallbackPayload(callbackPayload);
                txn.setPaidAt(now);
                paymentTransactionRepository.saveAndFlush(txn);

                writeOrderAuditLog(orderId, OrderStatus.expired.name(), OrderStatus.fulfillment_hold.name(),
                        "IPN_LATE_OUT_OF_STOCK",
                        "txnRef=" + providerTxnRef + ", gatewayTxnNo=" + gatewayTxnNo);
                createUrgentOrderTicket(orderId, customerId,
                        "KHẨN: Đơn " + orderCode + " đã thu tiền nhưng hết hàng (fulfillment_hold)",
                        "Đơn hàng hết hạn và đã nhận IPN VNPay thành công (" + providerTxnRef + " / " + gatewayTxnNo
                                + ") nhưng kho không đủ để giữ lại hàng. Đơn đã chuyển sang fulfillment_hold và giao dịch ở REFUND_PENDING.");
                log.error("Re-reserve thất bại do hết hàng. Chuyển đơn #{} sang fulfillment_hold và giao dịch sang REFUND_PENDING.", orderId);
                return true;
            }
            reConsumeReleasedVoucher = true;
        }

        // Cập nhật PaymentTransaction sang SUCCESS
        txn.setStatus(PaymentTransaction.STATUS_SUCCESS);
        txn.setProviderTransactionNo(gatewayTxnNo);
        txn.setCallbackPayload(callbackPayload);
        txn.setPaidAt(now);
        paymentTransactionRepository.saveAndFlush(txn);

        // Cập nhật Order sang PAID
        order.setStatus(OrderStatus.paid);
        order.setUpdatedAt(now);
        orderRepository.saveAndFlush(order);

        // Consume Tồn kho, Flash Sale (L4) và Voucher (L5)
        consumeOrderReservations(orderId, now, reConsumeReleasedVoucher);

        log.info("Đơn hàng #{} đã chuyển sang trạng thái PAID và consume toàn bộ tồn kho thành công.", orderId);
        return true;
    }

    private void consumeOrderReservations(Long orderId, OffsetDateTime now, boolean reConsumeReleasedVoucher) {
        List<InventoryReservation> reservations = inventoryReservationRepository.findByOrderOrderIdAndStatus(orderId, "RESERVED");
        List<ReservationSnapshot> snapshots = reservations.stream()
                .map(res -> new ReservationSnapshot(
                        res.getId(),
                        res.getVariant().getVariantId(),
                        res.getWarehouse().getWarehouseId(),
                        res.getQuantity(),
                        res.getFlashSaleItemId(),
                        res.getStatus()
                ))
                .sorted(Comparator.comparing(ReservationSnapshot::variantId)
                        .thenComparing(ReservationSnapshot::warehouseId))
                .toList();

        Order orderRef = orderRepository.findById(orderId).orElse(null);
        Long customerId = (orderRef != null && orderRef.getCustomer() != null) ? orderRef.getCustomer().getCustomerId() : null;

        // L4a: FlashSaleItem sorted by id ASC
        List<ReservationSnapshot> flashSnapshots = snapshots.stream()
                .filter(s -> s.flashSaleItemId() != null)
                .sorted(Comparator.comparing(ReservationSnapshot::flashSaleItemId))
                .toList();
        for (ReservationSnapshot s : flashSnapshots) {
            int fsUpdated = flashSaleItemRepository.atomicConsumeQuantity(s.flashSaleItemId(), s.quantity());
            if (fsUpdated == 0) {
                throw new IllegalStateException("Không thể trừ suất Flash Sale #" + s.flashSaleItemId()
                        + " (đơn #" + orderId + ").");
            }
            FlashSaleItem fsItem = flashSaleItemRepository.findById(s.flashSaleItemId()).orElse(null);
            Order managedOrder = orderRepository.getReferenceById(orderId);
            Customer managedCustomer = customerId != null ? entityManager.getReference(Customer.class, customerId) : null;
            FlashSaleUserPurchase fsup = FlashSaleUserPurchase.builder()
                    .item(fsItem)
                    .customer(managedCustomer)
                    .order(managedOrder)
                    .quantity(s.quantity())
                    .purchasedAt(now)
                    .build();
            flashSaleUserPurchaseRepository.saveAndFlush(fsup);
        }

        // L4b: Inventory sorted by (variantId, warehouseId) ASC
        for (ReservationSnapshot s : snapshots) {
            int updated = inventoryRepository.atomicConsumeStock(s.variantId(), s.warehouseId(), s.quantity());
            if (updated == 0) {
                throw new IllegalStateException("Không thể trừ tồn kho giữ chỗ cho biến thể #" + s.variantId()
                        + " tại kho #" + s.warehouseId() + " (đơn #" + orderId + ").");
            }
            InventoryReservation res = inventoryReservationRepository.findById(s.reservationId()).orElseThrow();
            res.setStatus("CONSUMED");
            res.setUpdatedAt(now);
            inventoryReservationRepository.saveAndFlush(res);
        }

        // L5: Lock Coupon trước khi cập nhật usedCount / reservedCount
        Optional<VoucherUsage> vuOpt = voucherUsageRepository.findByOrderOrderId(orderId);
        if (vuOpt.isPresent()) {
            VoucherUsage vu = vuOpt.get();
            Integer couponId = vu.getCoupon() != null ? vu.getCoupon().getCouponId() : null;
            if (couponId != null) {
                Coupon c = couponRepository.findByIdWithLock(couponId).orElse(null);
                if (c != null) {
                    if ("RESERVED".equals(vu.getStatus())) {
                        vu.setStatus("CONSUMED");
                        voucherUsageRepository.save(vu);
                        c.setUsedCount(c.getUsedCount() + 1);
                        c.setReservedCount(Math.max(0, c.getReservedCount() - 1));
                        couponRepository.save(c);
                    } else if (reConsumeReleasedVoucher && "RELEASED".equals(vu.getStatus())) {
                        boolean hasQuota = c.getUsageLimit() == null || (c.getUsedCount() + c.getReservedCount()) < c.getUsageLimit();
                        if (hasQuota) {
                            vu.setStatus("CONSUMED");
                            voucherUsageRepository.save(vu);
                            c.setUsedCount(c.getUsedCount() + 1);
                            couponRepository.save(c);
                        } else {
                            log.warn("IPN đến trễ cho đơn #{} nhưng voucher {} đã hết lượt (usageLimit={}); giữ VoucherUsage ở RELEASED để kế toán đối soát.",
                                    orderId, c.getCode(), c.getUsageLimit());
                        }
                    }
                }
            }
        }
    }

    @Override
    @Transactional
    public Order transitionOrderStatus(Long orderId, OrderStatus newStatus) {
        // L2: Lock Order trước mọi bảng khác
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn hàng với mã ID: " + orderId));

        OrderStatus previousStatus = order.getStatus();
        if (previousStatus == newStatus) {
            return orderRepository.findByIdWithItems(orderId).orElse(order);
        }

        String paymentMethod = order.getPaymentMethod();
        OrderStatusTransitionPolicy.validate(previousStatus, newStatus, paymentMethod);

        OffsetDateTime now = OffsetDateTime.now();
        Long customerId = order.getCustomer() != null ? order.getCustomer().getCustomerId() : null;
        String orderCode = order.getOrderCode();

        // L3: Lock PaymentTransactions (id ASC) trước L4/L5
        List<PaymentTransaction> lockedTxns = paymentTransactionRepository.findByOrderIdForUpdate(orderId);

        order.setStatus(newStatus);
        order.setUpdatedAt(now);
        orderRepository.saveAndFlush(order);

        boolean shouldConsume = newStatus == OrderStatus.paid
                || newStatus == OrderStatus.processing
                || newStatus == OrderStatus.shipped
                || newStatus == OrderStatus.completed
                || (newStatus == OrderStatus.confirmed
                    && (previousStatus == OrderStatus.pending_payment || previousStatus == OrderStatus.pending));

        if (shouldConsume) {
            // Cập nhật giao dịch thanh toán thủ công (STORE / BANK_QR / COD) từ INITIATED sang SUCCESS
            if (paymentMethod == null || !"VNPAY".equalsIgnoreCase(paymentMethod.trim())) {
                for (PaymentTransaction t : lockedTxns) {
                    if (PaymentTransaction.STATUS_INITIATED.equalsIgnoreCase(t.getStatus())
                            || "PENDING".equalsIgnoreCase(t.getStatus())) {
                        t.setStatus(PaymentTransaction.STATUS_SUCCESS);
                        t.setPaidAt(now);
                        t.setCallbackPayload("MANUAL_STATUS_" + newStatus.name().toUpperCase());
                        paymentTransactionRepository.saveAndFlush(t);
                    }
                }
            }
            consumeOrderReservations(orderId, now, false);
        } else if (newStatus == OrderStatus.cancelled || newStatus == OrderStatus.returned) {
            // Nếu đơn đã thu tiền thành công -> KHÔNG tự đánh dấu REFUNDED, chuyển sang REFUND_PENDING + cảnh báo
            boolean flaggedRefund = false;
            for (PaymentTransaction t : lockedTxns) {
                if (PaymentTransaction.STATUS_SUCCESS.equalsIgnoreCase(t.getStatus())) {
                    t.setStatus(PaymentTransaction.STATUS_REFUND_PENDING);
                    paymentTransactionRepository.saveAndFlush(t);
                    flaggedRefund = true;
                }
            }
            if (flaggedRefund) {
                writeOrderAuditLog(orderId, previousStatus.name(), newStatus.name(),
                        "CANCEL_OR_RETURN_PAID_ORDER",
                        "Chuyển giao dịch SUCCESS sang REFUND_PENDING");
                createUrgentOrderTicket(orderId, customerId,
                        "Cần hoàn tiền đơn " + orderCode + " (" + newStatus.name() + ")",
                        "Đơn hàng đã thanh toán thành công được chuyển từ " + previousStatus
                                + " sang " + newStatus + ". Giao dịch đã chuyển sang REFUND_PENDING để kế toán xác nhận hoàn tiền.");
            }
            releaseOrderReservationsLocked(orderId, now);
        }

        return orderRepository.findByIdWithItems(orderId)
                .or(() -> orderRepository.findById(orderId))
                .orElseThrow();
    }

    @Override
    @Transactional
    public boolean handlePaymentFailure(String providerTxnRef, String callbackPayload) {
        // Global Lock Ordering: L2 (Order) -> L3 (PaymentTransaction) -> L4 -> L5
        Long orderId = paymentTransactionRepository.findOrderIdByProviderTxnRef(providerTxnRef).orElse(null);
        if (orderId == null) {
            log.warn("Không tìm thấy giao dịch thanh toán: {}", providerTxnRef);
            return false;
        }

        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        PaymentTransaction txn = paymentTransactionRepository.findByProviderTxnRefForUpdate(providerTxnRef).orElse(null);
        if (txn == null) {
            log.warn("Không tìm thấy giao dịch thanh toán: {}", providerTxnRef);
            return false;
        }

        String txnStatus = txn.getStatus();
        if (PaymentTransaction.STATUS_SUCCESS.equalsIgnoreCase(txnStatus)
                || PaymentTransaction.STATUS_REFUND_PENDING.equalsIgnoreCase(txnStatus)
                || PaymentTransaction.STATUS_REFUND_PROCESSING.equalsIgnoreCase(txnStatus)
                || PaymentTransaction.STATUS_REFUNDED.equalsIgnoreCase(txnStatus)) {
            log.info("Giao dịch {} đang ở trạng thái {}, không thể đánh dấu thất bại", providerTxnRef, txnStatus);
            return true;
        }

        OffsetDateTime now = OffsetDateTime.now();
        txn.setStatus(PaymentTransaction.STATUS_FAILED);
        txn.setCallbackPayload(callbackPayload);
        paymentTransactionRepository.saveAndFlush(txn);

        if (order != null && (order.getStatus() == OrderStatus.pending_payment
                || order.getStatus() == OrderStatus.confirmed
                || order.getStatus() == OrderStatus.pending)) {
            order.setStatus(OrderStatus.cancelled);
            order.setUpdatedAt(now);
            orderRepository.saveAndFlush(order);

            // Hoàn lại suất Flash Sale, tồn kho và voucher (đã giữ L2 Order)
            releaseOrderReservationsLocked(order.getOrderId(), now);
            log.info("Giao dịch thất bại: Đã giải phóng giữ chỗ cho đơn hàng #{}", order.getOrderId());
        }
        return true;
    }

    @Override
    @Transactional
    public void handleOrderCancellation(Long orderId) {
        releaseOrderReservations(orderId);
    }

    @Override
    @Transactional
    public void releaseOrderReservations(Long orderId) {
        if (orderRepository.findByIdForUpdate(orderId).isEmpty()) {
            return;
        }
        releaseOrderReservationsLocked(orderId, OffsetDateTime.now());
    }

    /**
     * Phải được gọi khi transaction đã giữ L2 lock trên orders(orderId).
     */
    private void releaseOrderReservationsLocked(Long orderId, OffsetDateTime now) {
        List<InventoryReservation> reservations = inventoryReservationRepository.findByOrderOrderId(orderId);
        List<ReservationSnapshot> snapshots = reservations.stream()
                .map(res -> new ReservationSnapshot(
                        res.getId(),
                        res.getVariant().getVariantId(),
                        res.getWarehouse().getWarehouseId(),
                        res.getQuantity(),
                        res.getFlashSaleItemId(),
                        res.getStatus()
                ))
                .sorted(Comparator.comparing(ReservationSnapshot::variantId)
                        .thenComparing(ReservationSnapshot::warehouseId))
                .toList();

        // L4a: FlashSaleItem sorted by id ASC
        List<ReservationSnapshot> flashSnapshots = snapshots.stream()
                .filter(s -> s.flashSaleItemId() != null)
                .sorted(Comparator.comparing(ReservationSnapshot::flashSaleItemId))
                .toList();
        for (ReservationSnapshot s : flashSnapshots) {
            if ("RESERVED".equals(s.status())) {
                flashSaleItemRepository.atomicReleaseQuantity(s.flashSaleItemId(), s.quantity());
            } else if ("CONSUMED".equals(s.status())) {
                flashSaleItemRepository.atomicRefundSoldQuantity(s.flashSaleItemId(), s.quantity());
            }
        }

        // L4b: Inventory sorted by (variantId, warehouseId) ASC
        for (ReservationSnapshot s : snapshots) {
            if ("RESERVED".equals(s.status())) {
                inventoryRepository.atomicReleaseStock(s.variantId(), s.warehouseId(), s.quantity());
                InventoryReservation res = inventoryReservationRepository.findById(s.reservationId()).orElseThrow();
                res.setStatus("CANCELLED");
                res.setUpdatedAt(now);
                inventoryReservationRepository.saveAndFlush(res);
            } else if ("CONSUMED".equals(s.status())) {
                inventoryRepository.atomicRestoreStock(s.variantId(), s.warehouseId(), s.quantity());
                InventoryReservation res = inventoryReservationRepository.findById(s.reservationId()).orElseThrow();
                res.setStatus("CANCELLED");
                res.setUpdatedAt(now);
                inventoryReservationRepository.saveAndFlush(res);
            }
        }

        // Xóa purchase record nếu có
        try {
            flashSaleUserPurchaseRepository.deleteByOrderOrderId(orderId);
        } catch (Exception e) {
            log.warn("Không thể xóa flash_sale_user_purchase cho đơn hàng #" + orderId, e);
        }

        // L5: Hoàn Voucher có khóa Coupon
        Optional<VoucherUsage> vuOpt = voucherUsageRepository.findByOrderOrderId(orderId);
        if (vuOpt.isPresent()) {
            VoucherUsage vu = vuOpt.get();
            Integer couponId = vu.getCoupon() != null ? vu.getCoupon().getCouponId() : null;
            if (couponId != null) {
                Coupon c = couponRepository.findByIdWithLock(couponId).orElse(null);
                if (c != null) {
                    if ("RESERVED".equals(vu.getStatus())) {
                        vu.setStatus("RELEASED");
                        voucherUsageRepository.save(vu);
                        c.setReservedCount(Math.max(0, c.getReservedCount() - 1));
                        couponRepository.save(c);
                    } else if ("CONSUMED".equals(vu.getStatus())) {
                        vu.setStatus("CANCELLED");
                        voucherUsageRepository.save(vu);
                        c.setUsedCount(Math.max(0, c.getUsedCount() - 1));
                        couponRepository.save(c);
                    }
                }
            }
        }
    }

    private boolean attemptReReserve(Long orderId, OffsetDateTime now) {
        List<InventoryReservation> existingReservations = inventoryReservationRepository.findByOrderOrderId(orderId);
        OffsetDateTime newExpiresAt = now.plusMinutes(15);

        if (!existingReservations.isEmpty()) {
            List<ReservationSnapshot> targets = existingReservations.stream()
                    .filter(res -> "EXPIRED".equals(res.getStatus()) || "CANCELLED".equals(res.getStatus()))
                    .map(res -> new ReservationSnapshot(
                            res.getId(),
                            res.getVariant().getVariantId(),
                            res.getWarehouse().getWarehouseId(),
                            res.getQuantity(),
                            res.getFlashSaleItemId(),
                            res.getStatus()
                    ))
                    .sorted(Comparator.comparing(ReservationSnapshot::variantId)
                            .thenComparing(ReservationSnapshot::warehouseId))
                    .toList();

            // L4a: FlashSaleItem sorted by flashSaleItemId ASC
            List<ReservationSnapshot> fsReservedSoFar = new ArrayList<>();
            List<ReservationSnapshot> flashTargets = targets.stream()
                    .filter(t -> t.flashSaleItemId() != null)
                    .sorted(Comparator.comparing(ReservationSnapshot::flashSaleItemId))
                    .toList();
            for (ReservationSnapshot target : flashTargets) {
                int fsUpdated = flashSaleItemRepository.atomicReserveQuantity(target.flashSaleItemId(), target.quantity());
                if (fsUpdated == 0) {
                    rollbackFlashSaleReReserved(fsReservedSoFar);
                    return false;
                }
                fsReservedSoFar.add(target);
            }

            // L4b: Inventory sorted by (variantId, warehouseId) ASC
            List<ReservationSnapshot> invReservedSoFar = new ArrayList<>();
            for (ReservationSnapshot target : targets) {
                int updated = inventoryRepository.atomicReserveStock(target.variantId(), target.warehouseId(), target.quantity());
                if (updated == 0) {
                    rollbackInventoryReReserved(invReservedSoFar);
                    rollbackFlashSaleReReserved(fsReservedSoFar);
                    return false;
                }
                invReservedSoFar.add(target);
            }

            for (ReservationSnapshot entry : invReservedSoFar) {
                InventoryReservation res = inventoryReservationRepository.findById(entry.reservationId()).orElseThrow();
                res.setStatus("RESERVED");
                res.setExpiresAt(newExpiresAt);
                res.setUpdatedAt(now);
                inventoryReservationRepository.saveAndFlush(res);
            }
            return true;
        }

        // Fallback nếu đơn cũ không có bản ghi inventory_reservation
        Order order = orderRepository.findByIdWithItems(orderId).orElse(null);
        if (order == null || order.getItems() == null || order.getItems().isEmpty()) {
            return false;
        }
        Integer fallbackWarehouseId = order.getStoreId() != null ? order.getStoreId() : 1;
        List<ReservationSnapshot> itemTargets = order.getItems().stream()
                .map(oi -> new ReservationSnapshot(
                        null,
                        oi.getVariant().getVariantId(),
                        fallbackWarehouseId,
                        oi.getQuantity(),
                        oi.getFlashSaleItemId(),
                        "EXPIRED"
                ))
                .sorted(Comparator.comparing(ReservationSnapshot::variantId)
                        .thenComparing(ReservationSnapshot::warehouseId))
                .toList();

        List<ReservationSnapshot> fsReservedSoFar = new ArrayList<>();
        List<ReservationSnapshot> flashTargets = itemTargets.stream()
                .filter(t -> t.flashSaleItemId() != null)
                .sorted(Comparator.comparing(ReservationSnapshot::flashSaleItemId))
                .toList();
        for (ReservationSnapshot target : flashTargets) {
            int fsUpdated = flashSaleItemRepository.atomicReserveQuantity(target.flashSaleItemId(), target.quantity());
            if (fsUpdated == 0) {
                rollbackFlashSaleReReserved(fsReservedSoFar);
                return false;
            }
            fsReservedSoFar.add(target);
        }

        List<ReservationSnapshot> invReservedSoFar = new ArrayList<>();
        for (ReservationSnapshot target : itemTargets) {
            int updated = inventoryRepository.atomicReserveStock(target.variantId(), target.warehouseId(), target.quantity());
            if (updated == 0) {
                rollbackInventoryReReserved(invReservedSoFar);
                rollbackFlashSaleReReserved(fsReservedSoFar);
                return false;
            }
            invReservedSoFar.add(target);
        }

        for (ReservationSnapshot entry : invReservedSoFar) {
            InventoryReservation res = InventoryReservation.builder()
                    .order(orderRepository.getReferenceById(orderId))
                    .variant(entityManager.getReference(ProductVariant.class, entry.variantId()))
                    .warehouse(entityManager.getReference(Warehouse.class, entry.warehouseId()))
                    .flashSaleItemId(entry.flashSaleItemId())
                    .quantity(entry.quantity())
                    .status("RESERVED")
                    .expiresAt(newExpiresAt)
                    .updatedAt(now)
                    .build();
            inventoryReservationRepository.saveAndFlush(res);
        }
        return true;
    }

    private void rollbackInventoryReReserved(List<ReservationSnapshot> reservedSoFar) {
        for (ReservationSnapshot entry : reservedSoFar) {
            inventoryRepository.atomicReleaseStock(entry.variantId(), entry.warehouseId(), entry.quantity());
        }
    }

    private void rollbackFlashSaleReReserved(List<ReservationSnapshot> reservedSoFar) {
        for (ReservationSnapshot entry : reservedSoFar) {
            flashSaleItemRepository.atomicReleaseQuantity(entry.flashSaleItemId(), entry.quantity());
        }
    }

    private record ReservationSnapshot(
            Long reservationId,
            Long variantId,
            Integer warehouseId,
            Integer quantity,
            Long flashSaleItemId,
            String status
    ) {}

    @Override
    public void cleanupExpiredOrders() {
        TransactionTemplate requiresNewTx = new TransactionTemplate(transactionManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        OffsetDateTime now = OffsetDateTime.now();

        // 1. Lấy danh sách orderId ứng viên hết hạn (sort ASC), xử lý TỪNG đơn trong 1 transaction riêng
        //    tuân thủ L2 (Order) -> L4 (FlashSaleItem -> Inventory ASC) -> L5 (Coupon ASC)
        List<Long> candidateOrderIds = requiresNewTx.execute(status ->
                inventoryReservationRepository.findByStatusAndExpiresAtBefore("RESERVED", now).stream()
                        .map(res -> res.getOrder() != null ? res.getOrder().getOrderId() : null)
                        .filter(Objects::nonNull)
                        .distinct()
                        .sorted()
                        .toList()
        );

        if (candidateOrderIds != null) {
            for (Long orderId : candidateOrderIds) {
                try {
                    requiresNewTx.executeWithoutResult(status -> cleanupSingleExpiredOrder(orderId, now));
                } catch (Exception e) {
                    log.error("Lỗi khi dọn dẹp đơn hàng hết hạn #{}: {}", orderId, e.getMessage());
                }
            }
        }

        // 2. Dọn voucher_usage mồ côi (chưa gắn reservation RESERVED) -> khóa L5 Coupon ASC
        requiresNewTx.executeWithoutResult(status -> {
            List<VoucherUsage> expiredVouchers = voucherUsageRepository.findByStatusAndExpiresAtBefore("RESERVED", now).stream()
                    .sorted(Comparator.comparing(vu -> vu.getCoupon().getCouponId()))
                    .toList();
            for (VoucherUsage vu : expiredVouchers) {
                Long vuOrderId = vu.getOrder() != null ? vu.getOrder().getOrderId() : null;
                boolean stillHasReservedStock = vuOrderId != null
                        && !inventoryReservationRepository.findByOrderOrderIdAndStatus(vuOrderId, "RESERVED").isEmpty();
                if (stillHasReservedStock) {
                    continue;
                }
                Integer couponId = vu.getCoupon() != null ? vu.getCoupon().getCouponId() : null;
                if (couponId == null) {
                    continue;
                }
                Coupon c = couponRepository.findByIdWithLock(couponId).orElse(null);
                if (c != null && "RESERVED".equals(vu.getStatus())) {
                    vu.setStatus("RELEASED");
                    voucherUsageRepository.save(vu);
                    c.setReservedCount(Math.max(0, c.getReservedCount() - 1));
                    couponRepository.save(c);
                }
            }
            checkoutIdempotencyRepository.deleteExpiredRecords(now);
        });
    }

    private void cleanupSingleExpiredOrder(Long orderId, OffsetDateTime now) {
        // L2: Lock Order trước khi kiểm tra & nhả giữ chỗ
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            return;
        }
        if (order.getStatus() != OrderStatus.pending_payment && order.getStatus() != OrderStatus.confirmed) {
            return;
        }

        List<InventoryReservation> expiredReservations = inventoryReservationRepository
                .findByOrderOrderIdAndStatus(orderId, "RESERVED").stream()
                .filter(res -> res.getExpiresAt() != null && res.getExpiresAt().isBefore(now))
                .toList();
        if (expiredReservations.isEmpty()) {
            return;
        }

        List<ExpiredReservationSnapshot> snapshots = expiredReservations.stream()
                .map(res -> new ExpiredReservationSnapshot(
                        res.getId(),
                        orderId,
                        res.getVariant().getVariantId(),
                        res.getWarehouse().getWarehouseId(),
                        res.getQuantity(),
                        res.getFlashSaleItemId()
                ))
                .sorted(Comparator.comparing(ExpiredReservationSnapshot::variantId)
                        .thenComparing(ExpiredReservationSnapshot::warehouseId))
                .toList();

        // L4a: FlashSaleItem ASC
        List<ExpiredReservationSnapshot> flashSnapshots = snapshots.stream()
                .filter(s -> s.flashSaleItemId() != null)
                .sorted(Comparator.comparing(ExpiredReservationSnapshot::flashSaleItemId))
                .toList();
        for (ExpiredReservationSnapshot s : flashSnapshots) {
            flashSaleItemRepository.atomicReleaseQuantity(s.flashSaleItemId(), s.quantity());
        }

        // L4b: Inventory (variantId, warehouseId) ASC
        for (ExpiredReservationSnapshot s : snapshots) {
            inventoryRepository.atomicReleaseStock(s.variantId(), s.warehouseId(), s.quantity());
            InventoryReservation res = inventoryReservationRepository.findById(s.reservationId()).orElseThrow();
            res.setStatus("EXPIRED");
            res.setUpdatedAt(now);
            inventoryReservationRepository.saveAndFlush(res);
        }

        order = orderRepository.findByIdForUpdate(orderId).orElseThrow();
        if (order.getStatus() == OrderStatus.pending_payment || order.getStatus() == OrderStatus.confirmed) {
            order.setStatus(OrderStatus.expired);
            order.setUpdatedAt(now);
            orderRepository.saveAndFlush(order);
        }

        // L5: Lock Coupon trước khi giảm reservedCount
        voucherUsageRepository.findByOrderOrderId(orderId).ifPresent(vu -> {
            if ("RESERVED".equals(vu.getStatus()) && vu.getCoupon() != null) {
                Coupon c = couponRepository.findByIdWithLock(vu.getCoupon().getCouponId()).orElse(null);
                if (c != null) {
                    vu.setStatus("RELEASED");
                    voucherUsageRepository.save(vu);
                    c.setReservedCount(Math.max(0, c.getReservedCount() - 1));
                    couponRepository.save(c);
                }
            }
        });
    }

    private void writeOrderAuditLog(Long orderId, String oldStatus, String newStatus, String reason, String detail) {
        try {
            String oldJson = objectMapper.writeValueAsString(Map.of("status", oldStatus));
            String newJson = objectMapper.writeValueAsString(Map.of(
                    "status", newStatus,
                    "reason", reason,
                    "detail", detail != null ? detail : ""
            ));
            auditLogRepository.save(AuditLog.builder()
                    .tableName("orders")
                    .recordId(String.valueOf(orderId))
                    .action("UPDATE")
                    .oldData(oldJson)
                    .newData(newJson)
                    .createdAt(OffsetDateTime.now())
                    .build());
        } catch (Exception e) {
            log.warn("Không thể ghi audit_logs cho đơn #{}: {}", orderId, e.getMessage());
        }
    }

    private void createUrgentOrderTicket(Long orderId, Long customerId, String subject, String description) {
        if (customerId == null) {
            return;
        }
        try {
            String safeSubject = subject != null && subject.length() > 200 ? subject.substring(0, 200) : subject;
            jdbcTemplate.update(
                    "INSERT INTO public.support_tickets (customer_id, order_id, subject, description, status, priority) " +
                    "VALUES (?, ?, ?, ?, 'open'::public.ticket_status, 'urgent'::public.ticket_priority)",
                    customerId, orderId, safeSubject, description
            );
        } catch (Exception e) {
            log.warn("Không thể tạo support_ticket cảnh báo cho đơn #{}: {}", orderId, e.getMessage());
        }
    }

    private record ExpiredReservationSnapshot(
            Long reservationId,
            Long orderId,
            Long variantId,
            Integer warehouseId,
            Integer quantity,
            Long flashSaleItemId
    ) {}
}
