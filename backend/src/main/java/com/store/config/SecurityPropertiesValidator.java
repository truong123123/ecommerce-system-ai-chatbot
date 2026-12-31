package com.store.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

@Component
@Slf4j
public class SecurityPropertiesValidator {

    /**
     * SHA-256 hashes (hex of exact trimmed UTF-8 or lowercase UTF-8) of compromised or placeholder JWT secrets.
     * Raw secret values must never be hardcoded in source code.
     * Add the SHA-256 digest of any previously leaked JWT secret here:
     *   printf '%s' '<old_secret>' | sha256sum
     */
    private static final Set<String> COMPROMISED_SECRET_SHA256_HASHES = Set.of(
            // SHA-256 of lowercase placeholder "redacted_use_env"
            "cbbfa58dd3ade87bc319d3336b5dd230db80236e049392e09dc815d6e6b75628",
            // SHA-256 of suspected previously leaked Spring Boot sample key
            "2b1fa627178e3424e20ffd0e18b7440c322ad538d3c96aef1e3f60d99951c23c"
    );

    @Value("${jwt.secret:}")
    private String jwtSecret;

    @Value("${vnpay.hashSecret:}")
    private String vnpayHashSecret;

    @Value("${vnpay.tmnCode:}")
    private String vnpayTmnCode;

    @Value("${app.cookie.secure:false}")
    private boolean cookieSecure;

    @Value("${app.cors.allowed-origins:http://localhost:3000,http://127.0.0.1:3000}")
    private String corsAllowedOrigins;

    @Autowired
    private Environment environment;

    @PostConstruct
    public void validateSecurityProperties() {
        validateJwtSecret();
        validateVNPayProperties();
        validateProductionRestrictions();
    }

    private void validateJwtSecret() {
        if (jwtSecret == null || jwtSecret.trim().isEmpty()) {
            throw new IllegalStateException("CẤU HÌNH BẢO MẬT KHÔNG HỢP LỆ: Biến môi trường JWT_SECRET chưa được cấu hình. Ứng dụng từ chối khởi động để tránh rủi ro bảo mật.");
        }

        String trimmed = jwtSecret.trim();
        if (isCompromisedSecret(trimmed)) {
            throw new IllegalStateException("CẤU HÌNH BẢO MẬT KHÔNG HỢP LỆ: JWT_SECRET trùng với secret đã bị lộ hoặc chuỗi giữ chỗ bị chặn. Bắt buộc phải thay thế bằng secret mới ngẫu nhiên an toàn.");
        }

        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.contains("change_me") || lower.contains("changeme")) {
            throw new IllegalStateException("CẤU HÌNH BẢO MẬT KHÔNG HỢP LỆ: JWT_SECRET chứa chuỗi giữ chỗ mẫu không an toàn ('CHANGE_ME' hoặc 'changeme').");
        }

        byte[] secretBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException("CẤU HÌNH BẢO MẬT KHÔNG HỢP LỆ: JWT_SECRET phải có độ dài tối thiểu 32 byte (256-bit). Độ dài hiện tại: " + secretBytes.length + " bytes.");
        }

        log.info("Xác thực cấu hình bảo mật thành công: JWT_SECRET hợp lệ ({} bytes).", secretBytes.length);
    }

    static boolean isCompromisedSecret(String candidate) {
        if (candidate == null) {
            return false;
        }
        String trimmed = candidate.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        String exactHash = sha256Hex(trimmed);
        String lowerHash = sha256Hex(trimmed.toLowerCase(Locale.ROOT));
        return matchesBlockedHash(exactHash, lowerHash);
    }

    static boolean matchesBlockedHash(String exactHash, String lowerHash) {
        if (exactHash == null || lowerHash == null) {
            return false;
        }
        byte[] exactBytes = exactHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        byte[] lowerBytes = lowerHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        boolean matched = false;
        for (String blockedHash : COMPROMISED_SECRET_SHA256_HASHES) {
            byte[] blockedBytes = blockedHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            boolean exactMatch = MessageDigest.isEqual(exactBytes, blockedBytes);
            boolean lowerMatch = MessageDigest.isEqual(lowerBytes, blockedBytes);
            matched |= exactMatch | lowerMatch;
        }
        return matched;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Thuật toán SHA-256 không khả dụng trên JVM hiện tại.", e);
        }
    }

    private void validateVNPayProperties() {
        boolean hasTmn = vnpayTmnCode != null && !vnpayTmnCode.trim().isEmpty();
        boolean hasHash = vnpayHashSecret != null && !vnpayHashSecret.trim().isEmpty();

        if ((hasTmn && !hasHash) || (!hasTmn && hasHash)) {
            throw new IllegalStateException("CẤU HÌNH BẢO MẬT KHÔNG HỢP LỆ: Cần cấu hình đồng bộ cả VNPAY_TMN_CODE và VNPAY_HASH_SECRET.");
        }

        if (hasHash && "DEMOHASHSECRET".equalsIgnoreCase(vnpayHashSecret.trim())) {
            throw new IllegalStateException("CẤU HÌNH BẢO MẬT KHÔNG HỢP LỆ: VNPAY_HASH_SECRET không được dùng giá trị mẫu không an toàn DEMOHASHSECRET.");
        }
    }

    private void validateProductionRestrictions() {
        if (environment == null) return;
        boolean isProd = Arrays.stream(environment.getActiveProfiles())
                .anyMatch(p -> p.equalsIgnoreCase("prod") || p.equalsIgnoreCase("production"));

        if (isProd) {
            if (!cookieSecure) {
                throw new IllegalStateException("CẤU HÌNH SẢN XUẤT KHÔNG HỢP LỆ: Trên profile prod, app.cookie.secure bắt buộc phải là true để đảm bảo cookie phiên được truyền qua kết nối an toàn (HTTPS).");
            }

            if (corsAllowedOrigins == null || corsAllowedOrigins.trim().isEmpty()) {
                throw new IllegalStateException("CẤU HÌNH SẢN XUẤT KHÔNG HỢP LỆ: Trên profile prod, app.cors.allowed-origins không được để trống.");
            }

            if (corsAllowedOrigins.contains("*")) {
                throw new IllegalStateException("CẤU HÌNH SẢN XUẤT KHÔNG HỢP LỆ: Trên profile prod, app.cors.allowed-origins không được chứa ký tự đại diện '*' khi sử dụng cookie xác thực.");
            }

            String lowerCors = corsAllowedOrigins.toLowerCase();
            if (lowerCors.contains("localhost") || lowerCors.contains("127.0.0.1")) {
                throw new IllegalStateException("CẤU HÌNH SẢN XUẤT KHÔNG HỢP LỆ: Trên profile prod, app.cors.allowed-origins không được chứa localhost hoặc 127.0.0.1.");
            }

            if (vnpayTmnCode == null || vnpayTmnCode.trim().isEmpty()
                    || "DEMOCODE".equalsIgnoreCase(vnpayTmnCode.trim())
                    || vnpayTmnCode.toLowerCase(Locale.ROOT).contains("change_me")
                    || vnpayTmnCode.toLowerCase(Locale.ROOT).contains("changeme")) {
                throw new IllegalStateException("CẤU HÌNH SẢN XUẤT KHÔNG HỢP LỆ: Trên profile prod, vnpay.tmnCode không được để trống hoặc dùng giá trị demo.");
            }
            if (vnpayHashSecret == null || vnpayHashSecret.trim().isEmpty()
                    || "DEMOHASHSECRET".equalsIgnoreCase(vnpayHashSecret.trim())
                    || vnpayHashSecret.toLowerCase(Locale.ROOT).contains("change_me")
                    || vnpayHashSecret.toLowerCase(Locale.ROOT).contains("changeme")) {
                throw new IllegalStateException("CẤU HÌNH SẢN XUẤT KHÔNG HỢP LỆ: Trên profile prod, vnpay.hashSecret không được để trống hoặc dùng giá trị demo.");
            }
        }
    }
}
