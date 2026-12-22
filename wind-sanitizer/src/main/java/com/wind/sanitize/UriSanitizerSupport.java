package com.wind.sanitize;

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 检查资源引用和跳转目标，不解码或重写原地址。资源引用通过校验并不授予服务端访问权限。
 *
 * @author wuxp
 * @since 2026-12-18
 */
final class UriSanitizerSupport {

    private static final Pattern HTML_ENTITY = Pattern.compile("&#|&(?:colon|sol|bsol|tab|newline);", Pattern.CASE_INSENSITIVE);

    private UriSanitizerSupport() {
        throw new AssertionError();
    }

    static boolean isSafeResourceUri(@Nullable String uri) {
        return parseUri(uri) != null;
    }

    static boolean isSafeHttpsResourceUri(@Nullable String uri) {
        URI resource = parseUri(uri);
        return resource != null && "https".equalsIgnoreCase(resource.getScheme());
    }

    static boolean isSafeRedirectUri(@Nullable String uri, Set<String> allowedOrigins) {
        Set<String> normalizedOrigins = normalizeOrigins(allowedOrigins);
        URI target = parseUri(uri);
        if (target == null) {
            return false;
        }
        if (!target.isAbsolute()) {
            return target.getRawPath().startsWith("/");
        }
        return normalizedOrigins.contains(originOf(target));
    }

    static Set<String> normalizeOrigins(Collection<String> allowedOrigins) {
        if (allowedOrigins instanceof NormalizedOrigins normalized) {
            return normalized;
        }
        if (allowedOrigins.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new HashSet<>();
        for (String value : allowedOrigins) {
            URI origin = parseUri(value);
            if (origin == null || !origin.isAbsolute() || !isOriginOnly(origin)) {
                throw new IllegalArgumentException("跳转白名单包含无效的源");
            }
            normalized.add(originOf(origin));
        }
        return new NormalizedOrigins(normalized);
    }

    private static boolean isOriginOnly(URI uri) {
        if (!uri.getRawPath().isEmpty() || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return false;
        }
        // URI 将空端口与未指定端口都表示为 -1，白名单中拒绝只有冒号的配置。
        return uri.getPort() <= 65535 && !uri.getRawAuthority().endsWith(":");
    }

    private static @Nullable URI parseUri(@Nullable String value) {
        if (value == null || value.isBlank() || value.startsWith("//") || value.indexOf('\\') >= 0) {
            return null;
        }
        if (!TextSanitizerSupport.isSafeSingleLineText(value) || HTML_ENTITY.matcher(value).find()) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isWhitespace(ch) || Character.isSpaceChar(ch)) {
                return null;
            }
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ignored) {
            // 解析异常含原始地址，不能向外传递签名或凭据。
            return null;
        }
        if (!uri.isAbsolute()) {
            return uri;
        }
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            return null;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank() || uri.getRawUserInfo() != null) {
            return null;
        }
        return uri;
    }

    private static String originOf(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String origin = scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        int defaultPort = "https".equals(scheme) ? 443 : 80;
        if (port == -1 || port == defaultPort) {
            return origin;
        }
        return origin + ":" + port;
    }

    /**
     * 已校验的不可变白名单，供重复跳转校验直接匹配，避免每次重新解析所有源。
     *
     * @author wuxp
     * @since 2026-12-18
     */
    private static final class NormalizedOrigins extends AbstractSet<String> {

        private final Set<String> values;

        private NormalizedOrigins(Set<String> origins) {
            values = Set.copyOf(origins);
        }

        @Override
        public Iterator<String> iterator() {
            return values.iterator();
        }

        @Override
        public int size() {
            return values.size();
        }

        @Override
        public boolean contains(@Nullable Object value) {
            return values.contains(value);
        }
    }
}
