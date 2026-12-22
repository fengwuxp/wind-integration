package com.wind.sanitize;

import org.owasp.html.AttributePolicy;
import org.owasp.html.ElementPolicy;
import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.HtmlStreamEventReceiver;
import org.owasp.html.PolicyFactory;

import java.util.List;
import java.util.regex.Pattern;

import static org.owasp.html.HtmlSanitizer.sanitize;

/**
 * 首次处理 HTML 时建立可复用的白名单，隔离 OWASP 策略及解析事件。
 *
 * @author wuxp
 * @since 2026-12-18
 */
final class OwaspHtmlPolicies {

    private static final Pattern DIGITS = Pattern.compile("[0-9]+");

    private static final AttributePolicy RESOURCE_URI = (element, attribute, value) ->
            UriSanitizerSupport.isSafeResourceUri(value) ? value : null;

    private static final AttributePolicy LINK_TARGET = (element, attribute, value) ->
            "_blank".equalsIgnoreCase(value) ? "_blank" : null;

    // requireRelsOnLinks 仅处理带 href 的链接。属性过滤后仍保留的锚点也需要固定的 rel。
    private static final ElementPolicy LINK = (element, attributes) -> {
        if (attributes.isEmpty()) {
            return null;
        }
        attributes.add("rel");
        attributes.add("noopener noreferrer nofollow");
        return element;
    };

    private static final PolicyFactory NONE = new HtmlPolicyBuilder().toFactory();

    private static final PolicyFactory BASIC_FORMATTING = basicFormatting().toFactory();

    private static final PolicyFactory RICH_CONTENT = basicFormatting()
            .allowElements("h1", "h2", "h3", "h4", "h5", "h6", "table", "thead", "tbody", "tfoot", "tr", "th", "td", "img")
            .allowAttributes("colspan", "rowspan").matching(DIGITS).onElements("th", "td")
            .allowUrlProtocols("http", "https")
            .allowElements(LINK, "a")
            .allowAttributes("href").matching(RESOURCE_URI).onElements("a")
            .allowAttributes("target").matching(LINK_TARGET).onElements("a")
            .allowAttributes("src").matching(RESOURCE_URI).onElements("img")
            .allowAttributes("title").onElements("a", "img")
            .allowAttributes("alt").onElements("img")
            .allowAttributes("width", "height").matching(DIGITS).onElements("img")
            .toFactory();

    private OwaspHtmlPolicies() {
        throw new AssertionError();
    }

    private static HtmlPolicyBuilder basicFormatting() {
        return new HtmlPolicyBuilder()
                .allowElements("b", "i", "u", "s", "em", "strong", "code", "pre", "blockquote", "br", "p", "span",
                        "ul", "ol", "li", "sub", "sup")
                .allowWithoutAttributes("span");
    }

    static String sanitizeFragment(String html, HtmlSanitizePolicy policy) {
        PolicyFactory factory = switch (policy) {
            case NONE -> NONE;
            case BASIC_FORMATTING -> BASIC_FORMATTING;
            case RICH_CONTENT -> RICH_CONTENT;
        };
        if (html.isEmpty()) {
            return html;
        }
        return factory.sanitize(html);
    }

    static String toPlainText(String html) {
        if (html.isEmpty()) {
            return html;
        }
        StringBuilder result = new StringBuilder(html.length());
        sanitize(html, NONE.apply(new TextReceiver(result)));
        return result.toString();
    }

    /**
     * 只收集解析器已解码的文本，避免再次解码实体。
     *
     * @author wuxp
     * @since 2026-12-18
     */
    private static final class TextReceiver implements HtmlStreamEventReceiver {

        private final StringBuilder output;

        private TextReceiver(StringBuilder output) {
            this.output = output;
        }

        @Override
        public void openDocument() {
        }

        @Override
        public void closeDocument() {
        }

        @Override
        public void openTag(String elementName, List<String> attrs) {
        }

        @Override
        public void closeTag(String elementName) {
        }

        @Override
        public void text(String text) {
            output.append(text);
        }
    }
}
