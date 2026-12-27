package com.store.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.store.config.SecurityConfig;
import com.store.dto.ProductResponseDto;
import com.store.entity.*;
import com.store.exception.GlobalExceptionHandler;
import com.store.repository.ChatMessageRepository;
import com.store.repository.CustomerRepository;
import com.store.repository.OrderRepository;
import com.store.repository.StaffRepository;
import com.store.security.JwtAuthenticationFilter;
import com.store.security.JwtTokenProvider;
import com.store.service.CheckoutService;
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
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({OrderController.class, AdminSupportController.class})
@Import({SecurityConfig.class, GlobalExceptionHandler.class})
class OrderAndSensitiveDataExposureTest {

    private static final String SECRET_HASH = "$2a$10$SUPERSECRETHASHVALUE012345678901234567890123456789";
    private static final String SECRET_COST = "12345678.00";
    private static final String SECRET_UNIT_COST = "11111111.00";
    private static final String SECRET_IP_HASH = "deadbeefiphash1234567890";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private OrderRepository orderRepository;

    @MockBean
    private CheckoutService checkoutService;

    @MockBean
    private CustomerRepository customerRepository;

    @MockBean
    private StaffRepository staffRepository;

    @MockBean
    private ChatMessageRepository chatMessageRepository;

    @MockBean
    private JwtAuthenticationFilter jwtAuthenticationFilter;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    private Customer sampleCustomer;
    private Order sampleOrder;

    @BeforeEach
    void setUp() throws Exception {
        org.mockito.Mockito.doAnswer(invocation -> {
            jakarta.servlet.http.HttpServletRequest request = invocation.getArgument(0);
            jakarta.servlet.http.HttpServletResponse response = invocation.getArgument(1);
            jakarta.servlet.FilterChain chain = invocation.getArgument(2);
            chain.doFilter(request, response);
            return null;
        }).when(jwtAuthenticationFilter).doFilter(any(), any(), any());

        sampleCustomer = Customer.builder()
                .customerId(1L)
                .fullName("Nguyen Van A")
                .email("customer@store.com")
                .phone("0901234567")
                .passwordHash(SECRET_HASH)
                .loyaltyPoints(120)
                .isActive(true)
                .build();

        ProductVariant variant = ProductVariant.builder()
                .variantId(10L)
                .sku("IP16-256-BLK")
                .attributes(Map.of("color", "Black"))
                .costPrice(new BigDecimal(SECRET_COST))
                .salePrice(new BigDecimal("25000000.00"))
                .isActive(true)
                .build();

        OrderItem item = OrderItem.builder()
                .orderItemId(100L)
                .variant(variant)
                .quantity(2)
                .unitPrice(new BigDecimal("25000000.00"))
                .unitCost(new BigDecimal(SECRET_UNIT_COST))
                .lineTotal(new BigDecimal("50000000.00"))
                .productNameSnapshot("iPhone 16 Pro (IP16-256-BLK)")
                .productImageSnapshot("https://example.com/iphone.jpg")
                .originalPrice(new BigDecimal("28000000.00"))
                .salePrice(new BigDecimal("25000000.00"))
                .build();

        sampleOrder = Order.builder()
                .orderId(50L)
                .orderCode("ORD-20261227-5050")
                .customer(sampleCustomer)
                .couponId(7)
                .orderDate(OffsetDateTime.now())
                .status(OrderStatus.confirmed)
                .receiveType("STORE_PICKUP")
                .storeId(1)
                .customerName("Nguyen Van A")
                .customerPhone("0901234567")
                .customerEmail("customer@store.com")
                .paymentMethod("STORE")
                .subtotal(new BigDecimal("50000000.00"))
                .discountAmount(new BigDecimal("6000000.00"))
                .voucherDiscount(new BigDecimal("500000.00"))
                .shippingFee(BigDecimal.ZERO)
                .totalAmount(new BigDecimal("49500000.00"))
                .items(List.of(item))
                .build();
    }

    @Test
    @WithMockUser(username = "admin@store.com", roles = {"ADMIN"})
    @DisplayName("GET /orders trả DTO giữ nguyên trường frontend cần và KHÔNG lộ passwordHash, unitCost, costPrice")
    void getAllOrders_asAdmin_returnsDtoWithoutSensitiveFields() throws Exception {
        when(orderRepository.findAllByOrderByOrderDateDesc()).thenReturn(List.of(sampleOrder));

        MvcResult result = mockMvc.perform(get("/orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].orderId").value(50))
                .andExpect(jsonPath("$[0].orderCode").value("ORD-20261227-5050"))
                .andExpect(jsonPath("$[0].status").value("confirmed"))
                .andExpect(jsonPath("$[0].customerName").value("Nguyen Van A"))
                .andExpect(jsonPath("$[0].customer.fullName").value("Nguyen Van A"))
                .andExpect(jsonPath("$[0].customer.passwordHash").doesNotExist())
                .andExpect(jsonPath("$[0].items[0].productNameSnapshot").value("iPhone 16 Pro (IP16-256-BLK)"))
                .andExpect(jsonPath("$[0].items[0].variant.sku").value("IP16-256-BLK"))
                .andExpect(jsonPath("$[0].items[0].unitCost").doesNotExist())
                .andExpect(jsonPath("$[0].items[0].variant.costPrice").doesNotExist())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .doesNotContain("passwordHash", "unitCost", "costPrice", SECRET_HASH, SECRET_COST, SECRET_UNIT_COST);
    }

    @Test
    @WithMockUser(username = "customer@store.com", roles = {"CUSTOMER"})
    @DisplayName("GET /orders/{id} chính chủ trả DTO KHÔNG lộ passwordHash, unitCost, costPrice")
    void getOrderById_asOwner_returnsDtoWithoutSensitiveFields() throws Exception {
        when(customerRepository.findByEmailIgnoreCase("customer@store.com")).thenReturn(Optional.of(sampleCustomer));
        when(orderRepository.findByIdWithItems(50L)).thenReturn(Optional.of(sampleOrder));

        MvcResult result = mockMvc.perform(get("/orders/50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderCode").value("ORD-20261227-5050"))
                .andExpect(jsonPath("$.customer.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.items[0].unitCost").doesNotExist())
                .andExpect(jsonPath("$.items[0].variant.costPrice").doesNotExist())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .doesNotContain("passwordHash", "unitCost", "costPrice", SECRET_HASH, SECRET_COST, SECRET_UNIT_COST);
    }

    @Test
    @WithMockUser(username = "other@store.com", roles = {"CUSTOMER"})
    @DisplayName("GET /orders/{id} người khác bị chặn 403 Forbidden (IDOR)")
    void getOrderById_asOtherCustomer_returns403() throws Exception {
        Customer other = Customer.builder().customerId(99L).email("other@store.com").build();
        when(customerRepository.findByEmailIgnoreCase("other@store.com")).thenReturn(Optional.of(other));
        when(orderRepository.findByIdWithItems(50L)).thenReturn(Optional.of(sampleOrder));

        mockMvc.perform(get("/orders/50"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "admin@store.com", roles = {"ADMIN"})
    @DisplayName("PUT /orders/{id}/status gọi CheckoutService.transitionOrderStatus và trả DTO KHÔNG lộ dữ liệu nhạy cảm")
    void updateOrderStatus_callsTransitionAndReturnsSafeDto() throws Exception {
        sampleOrder.setStatus(OrderStatus.paid);
        when(orderRepository.findByIdWithItems(50L)).thenReturn(Optional.of(sampleOrder));
        when(checkoutService.transitionOrderStatus(50L, OrderStatus.paid)).thenReturn(sampleOrder);

        MvcResult result = mockMvc.perform(put("/orders/50/status")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"paid\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("paid"))
                .andExpect(jsonPath("$.customer.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.items[0].unitCost").doesNotExist())
                .andExpect(jsonPath("$.items[0].variant.costPrice").doesNotExist())
                .andReturn();

        verify(checkoutService).transitionOrderStatus(50L, OrderStatus.paid);
        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("passwordHash", "unitCost", "costPrice", SECRET_HASH, SECRET_COST, SECRET_UNIT_COST);
    }

    @Test
    @WithMockUser(username = "support@store.com", roles = {"SUPPORT"})
    @DisplayName("GET /admin/support/chats/{sessionId} và POST reply trả DTO KHÔNG lộ passwordHash hay ipHash")
    void adminSupportChat_returnsDtoWithoutSensitiveFields() throws Exception {
        UUID sessionId = UUID.randomUUID();
        ChatMessage userMsg = ChatMessage.builder()
                .id(1L)
                .sessionId(sessionId)
                .customer(sampleCustomer)
                .role("user")
                .content("Còn hàng iPhone không?")
                .ipHash(SECRET_IP_HASH)
                .createdAt(OffsetDateTime.now())
                .build();

        when(chatMessageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId)).thenReturn(List.of(userMsg));
        when(chatMessageRepository.save(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            m.setId(2L);
            return m;
        });

        MvcResult getResult = mockMvc.perform(get("/admin/support/chats/" + sessionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(1))
                .andExpect(jsonPath("$[0].content").value("Còn hàng iPhone không?"))
                .andExpect(jsonPath("$[0].customerName").value("Nguyen Van A"))
                .andExpect(jsonPath("$[0].customer").doesNotExist())
                .andExpect(jsonPath("$[0].ipHash").doesNotExist())
                .andReturn();

        assertThat(getResult.getResponse().getContentAsString())
                .doesNotContain("passwordHash", "ipHash", SECRET_HASH, SECRET_IP_HASH);

        MvcResult replyResult = mockMvc.perform(post("/admin/support/chats/" + sessionId + "/reply")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Dạ còn hàng ạ!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").value("Dạ còn hàng ạ!"))
                .andExpect(jsonPath("$.customer").doesNotExist())
                .andExpect(jsonPath("$.ipHash").doesNotExist())
                .andReturn();

        assertThat(replyResult.getResponse().getContentAsString())
                .doesNotContain("passwordHash", "ipHash", SECRET_HASH, SECRET_IP_HASH);
    }

    @Test
    @DisplayName("Serialize trực tiếp entities & ProductResponseDto không chứa passwordHash, unitCost, costPrice, ipHash")
    void directSerialization_entitiesAndProductDto_excludeSensitiveFields() throws Exception {
        Staff staff = Staff.builder()
                .staffId(1)
                .fullName("Admin")
                .email("admin@store.com")
                .role(StaffRole.admin)
                .passwordHash(SECRET_HASH)
                .build();

        String customerJson = objectMapper.writeValueAsString(sampleCustomer);
        String staffJson = objectMapper.writeValueAsString(staff);
        String orderJson = objectMapper.writeValueAsString(sampleOrder);
        String productDtoJson = objectMapper.writeValueAsString(ProductResponseDto.builder()
                .id(1L)
                .name("Test")
                .variants(List.of(ProductResponseDto.VariantDto.builder()
                        .variantId(10L)
                        .sku("SKU-1")
                        .salePrice(new BigDecimal("1000000"))
                        .isActive(true)
                        .build()))
                .build());
        String chatMsgJson = objectMapper.writeValueAsString(ChatMessage.builder()
                .id(1L)
                .sessionId(UUID.randomUUID())
                .customer(sampleCustomer)
                .role("user")
                .content("hi")
                .ipHash(SECRET_IP_HASH)
                .build());

        assertThat(customerJson).doesNotContain("passwordHash", SECRET_HASH);
        assertThat(staffJson).doesNotContain("passwordHash", SECRET_HASH);
        assertThat(orderJson).doesNotContain("passwordHash", "unitCost", "costPrice", SECRET_HASH, SECRET_COST, SECRET_UNIT_COST);
        assertThat(productDtoJson).doesNotContain("costPrice");
        assertThat(chatMsgJson).doesNotContain("passwordHash", "ipHash", SECRET_HASH, SECRET_IP_HASH);
    }
}
