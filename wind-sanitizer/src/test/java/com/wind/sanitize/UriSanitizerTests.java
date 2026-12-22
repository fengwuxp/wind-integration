package com.wind.sanitize;

import com.wind.common.exception.BaseException;
import com.wind.common.exception.DefaultExceptionCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UriSanitizerTests {

    private static final Set<String> APP_ORIGIN = Set.of("https://app.example.com");

    @ParameterizedTest
    @ValueSource(strings = {"/uploads/a.png", "uploads/a.png", "file-id", "/目录/图片%201.png", "http://cdn.example.com"})
    void testHttpsResourcesRejectRelativeReferencesAndHttp(String uri) {
        assertThat(WindSanitizer.isSafeResourceUri(uri)).isTrue();
        assertDoesNotThrow(() -> WindSanitizer.assertSafeResourceUri(uri));
        assertThat(WindSanitizer.isSafeHttpsResourceUri(uri)).isFalse();
        assertBadRequest(assertThrows(BaseException.class, () -> WindSanitizer.assertSafeHttpsResourceUri(uri)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://cdn.example.com/a/b.png?OSSAccessKeyId=1&Expires=2&Signature=abc%2Bdef%3D",
            "HTTPS://cdn.example.com/a%20b.png?name=a+b&Signature=%2f%2Babc%3D%3D",
            "https://127.0.0.1/image.png", "https://192.168.1.1/icon"})
    void testClientResourcesAcceptSignedUrlsAndLocalHosts(String url) {
        assertThat(WindSanitizer.isSafeResourceUri(url)).isTrue();
        assertDoesNotThrow(() -> WindSanitizer.assertSafeResourceUri(url));
        assertThat(WindSanitizer.isSafeHttpsResourceUri(url)).isTrue();
        assertDoesNotThrow(() -> WindSanitizer.assertSafeHttpsResourceUri(url));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t", "JaVaScRiPt:alert(1)", "java\nscript:alert(1)", "jav&#x61;script:alert(1)",
            "javascript&colon;alert(1)", "&Sol;&sol;evil.com", "/&bsol;evil", "/&Tab;foo", "/&NewLine;foo",
            "data:text/plain,a", "vbscript:alert(1)", "file:/tmp/a", "//evil.com", "///evil.com", "\\\\evil.com",
            "/\\evil.com", "https://user:pass@app.example.com", "http:opaque", "https:///path", "/bad%ZZ",
            "/a b", "/a\u00a0b", "/a\u2003b", "/a\u0000b", "/a\u202eb", "/a\u2067b", "/a\u0085b"})
    void testUnsafeInputsAreRejectedForBothUses(String input) {
        assertThat(WindSanitizer.isSafeResourceUri(input)).isFalse();
        assertThat(WindSanitizer.isSafeHttpsResourceUri(input)).isFalse();
        assertThat(WindSanitizer.isSafeRedirectUri(input)).isFalse();
        assertThat(WindSanitizer.isSafeRedirectUri(input, APP_ORIGIN)).isFalse();
    }

    @Test
    void testDefaultRedirectRequiresSingleLeadingSlash() {
        String local = "/orders/1?tab=a";
        assertThat(WindSanitizer.isSafeRedirectUri(local)).isTrue();
        assertDoesNotThrow(() -> WindSanitizer.assertSafeRedirectUri(local));
        assertThat(WindSanitizer.isSafeRedirectUri(local, APP_ORIGIN)).isTrue();
        assertDoesNotThrow(() -> WindSanitizer.assertSafeRedirectUri(local, APP_ORIGIN));
        assertThat(WindSanitizer.isSafeRedirectUri("evil.com/path")).isFalse();
        assertThat(WindSanitizer.isSafeRedirectUri("https://app.example.com/orders")).isFalse();
    }

    @Test
    void testRedirectMatchesNormalizedOriginsIncludingNonDefaultPorts() {
        String secure = "HTTPS://APP.Example.COM:443/orders?tab=a#details";
        assertThat(WindSanitizer.isSafeRedirectUri(secure, APP_ORIGIN)).isTrue();
        assertDoesNotThrow(() -> WindSanitizer.assertSafeRedirectUri(secure, APP_ORIGIN));
        Set<String> origins = Set.of("HTTP://APP.example.com:80", "https://app.example.com:8443");
        assertThat(WindSanitizer.isSafeRedirectUri("http://app.example.com/", origins)).isTrue();
        assertThat(WindSanitizer.isSafeRedirectUri("https://app.example.com:8443/", origins)).isTrue();
        assertThat(WindSanitizer.isSafeRedirectUri("https://app.example.com/", origins)).isFalse();
    }

    @Test
    void testNormalizedOriginsAreAnImmutableSnapshot() {
        List<String> configured = new ArrayList<>(APP_ORIGIN);
        configured.add("HTTPS://APP.EXAMPLE.COM:443");
        Set<String> origins = WindSanitizer.normalizeRedirectOrigins(configured);
        configured.add("https://evil.com");
        assertThat(origins).containsExactly("https://app.example.com");
        assertThrows(UnsupportedOperationException.class, () -> origins.add("https://evil.com"));
        assertThat(WindSanitizer.isSafeRedirectUri("https://app.example.com/orders", origins)).isTrue();
        assertThat(WindSanitizer.isSafeRedirectUri("https://evil.com/orders", origins)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://app.example.com.evil.com", "https://evil.com", "https://app.example.com:8443",
            "http://app.example.com", "https://app.example.com@evil.com", "https://evil.com@app.example.com"})
    void testRedirectRequiresAnExactOriginMatch(String input) {
        assertThat(WindSanitizer.isSafeRedirectUri(input, APP_ORIGIN)).isFalse();
    }

    @Test
    void testRedirectEntryPointsRejectNullOrigins() {
        assertThrows(NullPointerException.class, () -> WindSanitizer.normalizeRedirectOrigins(null));
        assertThrows(NullPointerException.class, () -> WindSanitizer.isSafeRedirectUri("/orders", null));
        assertThrows(NullPointerException.class, () -> WindSanitizer.assertSafeRedirectUri(null, null));
    }

    @Test
    void testInvalidOriginElementsDoNotLeakConfiguration() {
        List<String> origins = new ArrayList<>(APP_ORIGIN);
        origins.add(null);
        assertThat(assertThrows(IllegalArgumentException.class, () -> WindSanitizer.normalizeRedirectOrigins(origins)))
                .hasNoCause().hasMessageNotContaining("app.example.com");
        String sensitive = "https://user:private-token@app.example.com";
        assertThat(assertThrows(IllegalArgumentException.class, () -> WindSanitizer.normalizeRedirectOrigins(List.of(sensitive))))
                .hasNoCause().hasMessageNotContaining("private-token").hasMessageNotContaining("example.com");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "//example.com", "https:opaque", "file://example.com", "https://user:pass@example.com",
            "https://example.com/path", "https://example.com?q=1", "https://example.com#part", "https://example.com:65536",
            "https://example.com:", "https://example.com/%ZZ"})
    void testInvalidOriginConfigurationFailsEvenForLocalTargets(String origin) {
        Set<String> origins = Set.of("https://app.example.com", origin);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> WindSanitizer.isSafeRedirectUri("/orders", origins));
        assertThat(error).hasNoCause().hasMessageNotContaining("example.com");
    }

    @Test
    void testAssertionsHideSecretsAndParserFailures() {
        String invalid = "https://app.example.com/bad%ZZ?Signature=private-token";
        assertBadRequest(assertThrows(BaseException.class, () -> WindSanitizer.assertSafeResourceUri(invalid)));
        assertBadRequest(assertThrows(BaseException.class, () -> WindSanitizer.assertSafeRedirectUri(invalid)));
        String untrusted = "http://evil.com/?Signature=private-token";
        assertBadRequest(assertThrows(BaseException.class, () -> WindSanitizer.assertSafeHttpsResourceUri(untrusted)));
        assertBadRequest(assertThrows(BaseException.class, () -> WindSanitizer.assertSafeRedirectUri(untrusted, APP_ORIGIN)));
    }

    private static void assertBadRequest(BaseException error) {
        assertThat(error.getCode()).isEqualTo(DefaultExceptionCode.BAD_REQUEST);
        assertThat(error).hasNoCause().hasMessageNotContaining("private-token").hasMessageNotContaining("Signature")
                .hasMessageNotContaining("%ZZ").hasMessageNotContaining("http");
    }
}
