package com.store.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityPropertiesValidatorTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(SecurityPropertiesValidator.class);

    @Test
    @DisplayName("Khởi động THẤT BẠI khi thiếu biến môi trường JWT_SECRET")
    void shouldFailStartupWhenJwtSecretIsMissing() {
        contextRunner
                .withPropertyValues("jwt.secret=")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Biến môi trường JWT_SECRET chưa được cấu hình");
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI khi JWT_SECRET có độ dài yếu (< 32 byte / 256 bit)")
    void shouldFailStartupWhenJwtSecretIsTooShort() {
        contextRunner
                .withPropertyValues("jwt.secret=too-short-secret-key-12345")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("JWT_SECRET phải có độ dài tối thiểu 32 byte");
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI khi JWT_SECRET trùng hash SHA-256 của secret/placeholder bị chặn (REDACTED_USE_ENV)")
    void shouldFailStartupWhenJwtSecretIsCompromisedDefault() {
        contextRunner
                .withPropertyValues("jwt.secret=REDACTED_USE_ENV")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("trùng với secret đã bị lộ hoặc chuỗi giữ chỗ bị chặn");
                });
    }

    @Test
    @DisplayName("Hàm so sánh hash SHA-256 kiểm tra cả chuỗi trim nguyên bản lẫn chữ thường và từ chối secret không nằm trong danh sách chặn")
    void shouldMatchCompromisedSecretBySha256HashCaseInsensitively() {
        String suspectedSampleKeyHash = "2b1fa627178e3424e20ffd0e18b7440c322ad538d3c96aef1e3f60d99951c23c";
        String nonMatchingHash = "0000000000000000000000000000000000000000000000000000000000000000";

        assertThat(SecurityPropertiesValidator.isCompromisedSecret("redacted_use_env")).isTrue();
        assertThat(SecurityPropertiesValidator.isCompromisedSecret("REDACTED_USE_ENV")).isTrue();
        assertThat(SecurityPropertiesValidator.isCompromisedSecret("  REDACTED_USE_ENV  ")).isTrue();
        assertThat(SecurityPropertiesValidator.isCompromisedSecret(null)).isFalse();
        assertThat(SecurityPropertiesValidator.isCompromisedSecret("   ")).isFalse();
        assertThat(SecurityPropertiesValidator.isCompromisedSecret("another-strong-random-secret-key-longer-than-32-bytes")).isFalse();

        assertThat(SecurityPropertiesValidator.matchesBlockedHash(suspectedSampleKeyHash, nonMatchingHash)).isTrue();
        assertThat(SecurityPropertiesValidator.matchesBlockedHash(nonMatchingHash, suspectedSampleKeyHash)).isTrue();
        assertThat(SecurityPropertiesValidator.matchesBlockedHash(suspectedSampleKeyHash.toUpperCase(Locale.ROOT), nonMatchingHash)).isTrue();
        assertThat(SecurityPropertiesValidator.matchesBlockedHash(nonMatchingHash, suspectedSampleKeyHash.toUpperCase(Locale.ROOT))).isTrue();
        assertThat(SecurityPropertiesValidator.matchesBlockedHash(nonMatchingHash, nonMatchingHash)).isFalse();
        assertThat(SecurityPropertiesValidator.matchesBlockedHash(null, suspectedSampleKeyHash)).isFalse();
        assertThat(SecurityPropertiesValidator.matchesBlockedHash(suspectedSampleKeyHash, null)).isFalse();
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI khi JWT_SECRET bị chặn có kèm khoảng trắng đầu/cuối")
    void shouldFailStartupWhenCompromisedJwtSecretHasWhitespace() {
        contextRunner
                .withPropertyValues("jwt.secret=  REDACTED_USE_ENV  ")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("trùng với secret đã bị lộ hoặc chuỗi giữ chỗ bị chặn");
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI khi JWT_SECRET chứa chuỗi giữ chỗ CHANGE_ME hoặc changeme")
    void shouldFailStartupWhenJwtSecretContainsChangeMe() {
        contextRunner
                .withPropertyValues("jwt.secret=secure_prefix_CHANGE_ME_suffix_longer_than_32_bytes")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("chuỗi giữ chỗ mẫu không an toàn");
                });
    }

    @Test
    @DisplayName("Khởi động THÀNH CÔNG khi JWT_SECRET hợp lệ (>= 32 byte)")
    void shouldSucceedStartupWhenJwtSecretIsValid() {
        contextRunner
                .withPropertyValues("jwt.secret=this-is-a-very-secure-jwt-secret-key-that-exceeds-32-bytes")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SecurityPropertiesValidator.class);
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI khi VNPAY_HASH_SECRET dùng giá trị mẫu không an toàn DEMOHASHSECRET")
    void shouldFailStartupWhenVnpayUsesDemoSecret() {
        contextRunner
                .withPropertyValues(
                        "jwt.secret=this-is-a-very-secure-jwt-secret-key-that-exceeds-32-bytes",
                        "vnpay.tmnCode=SANDBOXCODE",
                        "vnpay.hashSecret=DEMOHASHSECRET"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("VNPAY_HASH_SECRET không được dùng giá trị mẫu không an toàn DEMOHASHSECRET");
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI trên profile prod khi VNPay dùng tmnCode demo (DEMOCODE)")
    void shouldFailStartupInProdProfileWhenVnpayTmnCodeIsDemo() {
        contextRunner
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "jwt.secret=this-is-a-very-secure-jwt-secret-key-that-exceeds-32-bytes",
                        "app.cookie.secure=true",
                        "app.cors.allowed-origins=https://mystore.vn",
                        "vnpay.tmnCode=DEMOCODE",
                        "vnpay.hashSecret=PRODUCTION_SECURE_HASH_SECRET_KEY_123456"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Trên profile prod, vnpay.tmnCode không được để trống hoặc dùng giá trị demo");
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI trên profile prod khi app.cookie.secure = false")
    void shouldFailStartupInProdProfileWhenCookieSecureIsFalse() {
        contextRunner
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "jwt.secret=this-is-a-very-secure-jwt-secret-key-that-exceeds-32-bytes",
                        "app.cookie.secure=false",
                        "app.cors.allowed-origins=https://mystore.vn",
                        "vnpay.tmnCode=REALTMNCODE",
                        "vnpay.hashSecret=PRODUCTION_SECURE_HASH_SECRET_KEY_123456"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("app.cookie.secure bắt buộc phải là true");
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI trên profile prod khi app.cors.allowed-origins chứa ký tự đại diện (*)")
    void shouldFailStartupInProdProfileWhenCorsOriginsContainsWildcard() {
        contextRunner
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "jwt.secret=this-is-a-very-secure-jwt-secret-key-that-exceeds-32-bytes",
                        "app.cookie.secure=true",
                        "app.cors.allowed-origins=*",
                        "vnpay.tmnCode=REALTMNCODE",
                        "vnpay.hashSecret=PRODUCTION_SECURE_HASH_SECRET_KEY_123456"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("app.cors.allowed-origins không được chứa ký tự đại diện '*'");
                });
    }

    @Test
    @DisplayName("Khởi động THẤT BẠI trên profile prod khi app.cors.allowed-origins chứa localhost")
    void shouldFailStartupInProdProfileWhenCorsOriginsContainsLocalhost() {
        contextRunner
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "jwt.secret=this-is-a-very-secure-jwt-secret-key-that-exceeds-32-bytes",
                        "app.cookie.secure=true",
                        "app.cors.allowed-origins=http://localhost:3000",
                        "vnpay.tmnCode=REALTMNCODE",
                        "vnpay.hashSecret=PRODUCTION_SECURE_HASH_SECRET_KEY_123456"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable rootCause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
                    assertThat(rootCause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("app.cors.allowed-origins không được chứa localhost hoặc 127.0.0.1");
                });
    }

    @Test
    @DisplayName("Khởi động THÀNH CÔNG trên profile prod khi toàn bộ cấu hình bảo mật hợp lệ")
    void shouldSucceedStartupInProdProfileWhenAllConfigsValid() {
        contextRunner
                .withPropertyValues(
                        "spring.profiles.active=prod",
                        "jwt.secret=this-is-a-very-secure-jwt-secret-key-that-exceeds-32-bytes",
                        "app.cookie.secure=true",
                        "app.cors.allowed-origins=https://mystore.vn,https://admin.mystore.vn",
                        "vnpay.tmnCode=REALTMNCODE",
                        "vnpay.hashSecret=PRODUCTION_SECURE_HASH_SECRET_KEY_123456"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(SecurityPropertiesValidator.class);
                });
    }
}
