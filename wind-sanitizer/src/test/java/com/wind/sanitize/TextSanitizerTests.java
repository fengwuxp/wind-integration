package com.wind.sanitize;

import com.wind.common.exception.BaseException;
import com.wind.common.exception.DefaultExceptionCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextSanitizerTests {

    @ParameterizedTest
    @ValueSource(strings = {"中文 日本語 한글 العربية café 👨‍👩‍👧‍👦 ✈️", "List<String>", "<alice@example.com>", "<b>标题</b>"})
    void testSafeTextKeepsUnicodeAndLiteralAngleBrackets(String input) {
        assertTrue(WindSanitizer.isSafeText(new StringBuilder(input)));
        assertTrue(WindSanitizer.isSafeSingleLineText(new StringBuilder(input)));
        assertDoesNotThrow(() -> WindSanitizer.assertSafeText(input));
        assertDoesNotThrow(() -> WindSanitizer.assertSafeSingleLineText(input));
    }

    @Test
    void testTextChecksRejectNullAndAllowEmptyStrings() {
        assertFalse(WindSanitizer.isSafeText(null));
        assertFalse(WindSanitizer.isSafeSingleLineText(null));
        assertTrue(WindSanitizer.isSafeText(""));
        assertTrue(WindSanitizer.isSafeSingleLineText(""));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", " \t", "\u2003"})
    void testTextAssertionsRequireNonBlankInput(String input) {
        BaseException multiline = assertThrows(BaseException.class, () -> WindSanitizer.assertSafeText(input));
        BaseException singleLine = assertThrows(BaseException.class, () -> WindSanitizer.assertSafeSingleLineText(input));
        assertSame(DefaultExceptionCode.BAD_REQUEST, multiline.getCode());
        assertSame(DefaultExceptionCode.BAD_REQUEST, singleLine.getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\tb", "a\nb", "a\rb"})
    void testSingleLineRejectsSeparators(String input) {
        assertTrue(WindSanitizer.isSafeText(input));
        assertDoesNotThrow(() -> WindSanitizer.assertSafeText(input));
        assertFalse(WindSanitizer.isSafeSingleLineText(input));
        assertThrows(BaseException.class, () -> WindSanitizer.assertSafeSingleLineText(input));
    }

    @ParameterizedTest(name = "[{index}]")
    @ValueSource(strings = {"\0", "a\u001bb", "\u007f", "\u0085", "a\ufeffb", "a\ud800", "\udc00b", "\ud800x\udc00"})
    void testInvalidUtf16BomAndControlsAlwaysRejected(String input) {
        assertFalse(WindSanitizer.isSafeText(input));
        assertFalse(WindSanitizer.isSafeSingleLineText(input));
    }

    @ParameterizedTest(name = "[{index}]")
    @ValueSource(chars = {'\u061c', '\u200e', '\u200f', '\u202a', '\u202b', '\u202c', '\u202d', '\u202e',
            '\u2066', '\u2067', '\u2068', '\u2069'})
    void testBidiControlsAlwaysRejected(char control) {
        String input = "report" + control + "txt";
        assertFalse(WindSanitizer.isSafeText(input));
        assertFalse(WindSanitizer.isSafeSingleLineText(input));
    }

    @Test
    void testBadRequestDoesNotEchoSensitiveInput() {
        String input = "sensitive-value\u202e";
        BaseException multiline = assertThrows(BaseException.class, () -> WindSanitizer.assertSafeText(input));
        BaseException singleLine = assertThrows(BaseException.class, () -> WindSanitizer.assertSafeSingleLineText(input));
        assertSame(DefaultExceptionCode.BAD_REQUEST, multiline.getCode());
        assertSame(DefaultExceptionCode.BAD_REQUEST, singleLine.getCode());
        assertFalse(multiline.getMessage().contains("sensitive-value"));
        assertFalse(singleLine.getMessage().contains("sensitive-value"));
    }

    @Test
    void testEscapeHtmlEncodesOnlyMarkupCharacters() {
        String text = "中文 👨‍👩‍👧‍👦\n{{value}}";
        assertSame(text, WindSanitizer.escapeHtml(text));
        assertEquals(text + "&amp;&lt;&gt;&quot;&#39;后缀", WindSanitizer.escapeHtml(text + "&<>\"'后缀"));
    }
}
