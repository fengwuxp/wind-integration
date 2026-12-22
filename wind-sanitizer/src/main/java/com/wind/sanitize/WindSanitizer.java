package com.wind.sanitize;

import com.wind.common.exception.BaseException;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Set;

/**
 * 校验不可信文本和 URI，并按输出上下文编码文本或净化 HTML 片段。
 * 文本通过字符校验后仍需按目标上下文转义。
 * 资源引用校验仅用于浏览器或客户端渲染，拒绝 javascript:、data: 等伪协议和 HTML 字符实体混淆，保留签名 URL 原文。
 * 不检查私网或回环 IP，绝不能用于服务端出站 HTTP 请求的防 SSRF 校验。
 *
 * @author wuxp
 * @since 2026-12-18
 */
public final class WindSanitizer {

    private WindSanitizer() {
        throw new AssertionError();
    }

    /**
     * 允许制表符、换行符和回车符，拒绝其他 ISO 控制字符、BOM、双向文本控制符和未配对的 UTF-16 代理项。
     * 仅检查字符，不将尖括号等文本解析为 HTML。
     *
     * @param text 待检查文本
     * @return 空串合法，null 或含非法字符时返回 false
     */
    public static boolean isSafeText(@Nullable CharSequence text) {
        return TextSanitizerSupport.isSafeText(text);
    }

    /**
     * 在 {@link #isSafeText(CharSequence)} 基础上拒绝制表符、换行符和回车符，适用于单行标题、昵称和标识符。
     *
     * @param text 待检查文本
     * @return 空串合法，null 或含非法字符时返回 false
     */
    public static boolean isSafeSingleLineText(@Nullable CharSequence text) {
        return TextSanitizerSupport.isSafeSingleLineText(text);
    }

    /**
     * 要求文本非空白且符合 {@link #isSafeText(CharSequence)}。
     *
     * @param text 待检查文本
     * @throws BaseException 文本为 null、空白或含非法字符
     */
    public static void assertSafeText(@Nullable String text) {
        assertNotBlank(text);
        if (!isSafeText(text)) {
            throw BaseException.badRequest("文本包含非法字符");
        }
    }

    /**
     * 要求文本非空白且符合 {@link #isSafeSingleLineText(CharSequence)}。
     *
     * @param text 待检查文本
     * @throws BaseException 文本为 null、空白或含非法字符
     */
    public static void assertSafeSingleLineText(@Nullable String text) {
        assertNotBlank(text);
        if (!isSafeSingleLineText(text)) {
            throw BaseException.badRequest("单行文本包含非法字符");
        }
    }

    private static void assertNotBlank(@Nullable String text) {
        if (text == null || text.isBlank()) {
            throw BaseException.badRequest("文本不能为空");
        }
    }

    /**
     * 按 {@link HtmlSanitizePolicy#RICH_CONTENT} 净化 HTML。
     *
     * @param untrustedHtml 不可信 HTML 片段
     * @return 允许保留富文本的 HTML 片段
     * @throws NullPointerException untrustedHtml 为 null
     */
    public static String sanitizeHtml(String untrustedHtml) {
        return OwaspHtmlPolicies.sanitizeFragment(untrustedHtml, HtmlSanitizePolicy.RICH_CONTENT);
    }

    /**
     * 按指定白名单净化 HTML。使用返回的片段时不可再解码或拼入脚本、样式及属性上下文。
     *
     * @param untrustedHtml 不可信 HTML 片段
     * @param policy 允许保留的内容范围
     * @return 经过净化的 HTML 片段
     * @throws NullPointerException untrustedHtml 或 policy 为 null
     */
    public static String sanitizeHtml(String untrustedHtml, HtmlSanitizePolicy policy) {
        return OwaspHtmlPolicies.sanitizeFragment(untrustedHtml, policy);
    }

    /**
     * 按 {@link HtmlSanitizePolicy#NONE} 移除所有标签，保留 HTML 文本编码。
     *
     * @param untrustedHtml 不可信 HTML 片段
     * @return 仅含文本的 HTML 片段
     * @throws NullPointerException untrustedHtml 为 null
     */
    public static String stripHtmlTags(String untrustedHtml) {
        return OwaspHtmlPolicies.sanitizeFragment(untrustedHtml, HtmlSanitizePolicy.NONE);
    }

    /**
     * 提取可见文本，移除脚本和样式正文，按 HTML 语义只解码一层实体。段落和换行标签不转成换行符。
     *
     * @param untrustedHtml 不可信 HTML 片段
     * @return 可能包含字面标签的纯文本，不可直接拼入 HTML
     * @throws NullPointerException untrustedHtml 为 null
     */
    public static String htmlToPlainText(String untrustedHtml) {
        return OwaspHtmlPolicies.toPlainText(untrustedHtml);
    }

    /**
     * 将纯文本中的 HTML 特殊字符编码为实体，保留换行和 Unicode 字符。
     *
     * @param text 待输出的纯文本
     * @return HTML 文本，未发生转义时返回原串
     * @throws NullPointerException text 为 null
     */
    public static String escapeHtml(String text) {
        return TextSanitizerSupport.escapeHtml(text);
    }

    /**
     * 仅用于浏览器或客户端渲染，允许非双斜杠开头的相对引用及有主机、无用户信息的 HTTP(S) 绝对地址。
     * 拒绝 javascript:、data: 等伪协议和 HTML 字符实体混淆，保留签名 URL 原文。
     * 不检查私网或回环 IP，绝不能用于服务端出站 HTTP 请求的防 SSRF 校验。
     *
     * @param uri 原始资源引用
     * @return 非空且符合资源引用规则时返回 true
     */
    public static boolean isSafeResourceUri(@Nullable String uri) {
        return UriSanitizerSupport.isSafeResourceUri(uri);
    }

    /**
     * 仅用于浏览器或客户端渲染，要求资源引用符合 {@link #isSafeResourceUri(String)} 且为 HTTPS 绝对地址。
     * 拒绝 javascript:、data: 等伪协议和 HTML 字符实体混淆，保留签名 URL 原文。
     * 不检查私网或回环 IP，绝不能用于服务端出站 HTTP 请求的防 SSRF 校验。
     *
     * @param uri 原始资源引用
     * @return 非空且符合 HTTPS 资源引用规则时返回 true
     */
    public static boolean isSafeHttpsResourceUri(@Nullable String uri) {
        return UriSanitizerSupport.isSafeHttpsResourceUri(uri);
    }

    /**
     * 仅用于浏览器或客户端渲染，要求资源引用符合 {@link #isSafeResourceUri(String)}。
     * 拒绝 javascript:、data: 等伪协议和 HTML 字符实体混淆，保留签名 URL 原文。
     * 不检查私网或回环 IP，绝不能用于服务端出站 HTTP 请求的防 SSRF 校验。
     *
     * @param uri 原始资源引用
     * @throws BaseException 资源引用为空或不符合规则
     */
    public static void assertSafeResourceUri(@Nullable String uri) {
        if (!isSafeResourceUri(uri)) {
            throw BaseException.badRequest("资源地址不安全");
        }
    }

    /**
     * 仅用于浏览器或客户端渲染，要求资源引用符合 {@link #isSafeHttpsResourceUri(String)}。
     * 拒绝 javascript:、data: 等伪协议和 HTML 字符实体混淆，保留签名 URL 原文。
     * 不检查私网或回环 IP，绝不能用于服务端出站 HTTP 请求的防 SSRF 校验。
     *
     * @param uri 原始资源引用
     * @throws BaseException 资源引用为空或不符合 HTTPS 规则
     */
    public static void assertSafeHttpsResourceUri(@Nullable String uri) {
        if (!isSafeHttpsResourceUri(uri)) {
            throw BaseException.badRequest("HTTPS 资源地址不安全");
        }
    }

    /**
     * 只允许以单个斜杠开头的站内路径。
     *
     * @param uri 原始跳转地址
     * @return 非空且符合站内路径规则时返回 true
     */
    public static boolean isSafeRedirectUri(@Nullable String uri) {
        return isSafeRedirectUri(uri, Set.of());
    }

    /**
     * 允许以单个斜杠开头的站内路径，或与白名单中某个源完全匹配的 HTTP(S) 绝对地址。比较时忽略默认端口。
     *
     * @param uri 原始跳转地址
     * @param allowedOrigins 允许的 HTTP(S) 源，空集合禁止所有绝对地址
     * @return 地址符合跳转策略时返回 true
     * @throws NullPointerException allowedOrigins 为 null
     * @throws IllegalArgumentException 白名单含 null 或非法源
     */
    public static boolean isSafeRedirectUri(@Nullable String uri, Set<String> allowedOrigins) {
        return UriSanitizerSupport.isSafeRedirectUri(uri, allowedOrigins);
    }

    /**
     * 要求跳转目标为站内路径。
     *
     * @param uri 原始跳转地址
     * @throws BaseException 跳转地址不是安全的站内路径
     */
    public static void assertSafeRedirectUri(@Nullable String uri) {
        assertSafeRedirectUri(uri, Set.of());
    }

    /**
     * 按站内路径规则和来源白名单检查跳转目标。
     *
     * @param uri 原始跳转地址
     * @param allowedOrigins 允许的 HTTP(S) 源
     * @throws BaseException 地址不符合指定跳转策略
     * @throws NullPointerException allowedOrigins 为 null
     * @throws IllegalArgumentException 白名单含 null 或非法源
     */
    public static void assertSafeRedirectUri(@Nullable String uri, Set<String> allowedOrigins) {
        if (!isSafeRedirectUri(uri, allowedOrigins)) {
            throw BaseException.badRequest("跳转地址不安全");
        }
    }

    /**
     * 预先校验跳转白名单，统一协议、主机大小写并省略默认端口。可在多次跳转校验中复用返回值。
     *
     * @param allowedOrigins 仅含协议、主机和可选端口的 HTTP(S) 源
     * @return 去重后的不可变白名单
     * @throws NullPointerException allowedOrigins 为 null
     * @throws IllegalArgumentException 白名单含 null 或非法源
     */
    public static Set<String> normalizeRedirectOrigins(Collection<String> allowedOrigins) {
        return UriSanitizerSupport.normalizeOrigins(allowedOrigins);
    }
}
