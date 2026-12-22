package com.wind.sanitize;

import org.jspecify.annotations.Nullable;

/**
 * 检查文本中的控制符和代理项，转义 HTML 文本中的特殊字符。
 *
 * @author wuxp
 * @since 2026-12-18
 */
final class TextSanitizerSupport {

    private TextSanitizerSupport() {
        throw new AssertionError();
    }

    static boolean isSafeText(@Nullable CharSequence text) {
        return hasSafeCharacters(text, "\t\n\r");
    }

    static boolean isSafeSingleLineText(@Nullable CharSequence text) {
        return hasSafeCharacters(text, "");
    }

    private static boolean hasSafeCharacters(@Nullable CharSequence text, String allowedControls) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isSurrogate(ch)) {
                if (i + 1 >= text.length() || !Character.isSurrogatePair(ch, text.charAt(i + 1))) {
                    return false;
                }
                i++;
                continue;
            }
            if (Character.isISOControl(ch) && allowedControls.indexOf(ch) < 0) {
                return false;
            }
            if (ch == '\ufeff' || isBidiControl(ch)) {
                return false;
            }
        }
        return true;
    }

    static String escapeHtml(String text) {
        StringBuilder output = null;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            String entity = switch (text.charAt(i)) {
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '"' -> "&quot;";
                case '\'' -> "&#39;";
                default -> null;
            };
            if (entity == null) {
                continue;
            }
            if (output == null) {
                output = new StringBuilder(text.length());
            }
            output.append(text, start, i).append(entity);
            start = i + 1;
        }
        if (output == null) {
            return text;
        }
        return output.append(text, start, text.length()).toString();
    }

    private static boolean isBidiControl(char ch) {
        return ch == '\u061c' || ch == '\u200e' || ch == '\u200f'
                || (ch >= '\u202a' && ch <= '\u202e')
                || (ch >= '\u2066' && ch <= '\u2069');
    }
}
