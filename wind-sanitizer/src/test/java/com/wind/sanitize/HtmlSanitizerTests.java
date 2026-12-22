package com.wind.sanitize;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HtmlSanitizerTests {

    @Test
    void testRichContentKeepsTablesLinksAndImages() {
        String html = """
                <h2>标题</h2><p>正文</p><ul><li>条目</li></ul>
                <table><thead><tr><th colspan="2">金额</th></tr></thead>
                <tbody><tr><td rowspan="3">合计</td><td>100</td></tr></tbody></table>
                <a href="https://example.com" title="详情">链接</a>
                <img src="/images/a.png" alt="示例" title="图" width="640" height="480">
                """;
        String result = WindSanitizer.sanitizeHtml(html);
        assertThat(result).isEqualTo(WindSanitizer.sanitizeHtml(html, HtmlSanitizePolicy.RICH_CONTENT))
                .contains("<h2>标题</h2>", "<p>正文</p>", "<ul><li>条目</li></ul>", "<table>", "<thead>", "<tbody>",
                        "<th colspan=\"2\">金额</th>", "<td rowspan=\"3\">合计</td>", "<a ", "href=\"https://example.com\"",
                        "title=\"详情\"", "rel=\"noopener noreferrer nofollow\"", "<img ", "src=\"/images/a.png\"", "alt=\"示例\"",
                        "title=\"图\"", "width=\"640\"", "height=\"480\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"_blank", "_BLanK"})
    void testRichContentAllowsBlankTargetAndForcesLinkRelations(String target) {
        String html = "<a href=\"https://example.com\" target=\"" + target + "\">外链</a>";
        assertThat(WindSanitizer.sanitizeHtml(html, HtmlSanitizePolicy.RICH_CONTENT))
                .contains("href=\"https://example.com\"", "target=\"_blank\"", "rel=\"noopener noreferrer nofollow\"", "外链</a>");
    }

    @Test
    void testRichContentStripsCustomTargetAndReplacesUntrustedRel() {
        String html = "<a href=\"/a\" target=\"customFrame\" rel=\"opener\">站内</a>";
        assertThat(WindSanitizer.sanitizeHtml(html))
                .contains("href=\"/a\"", "rel=\"noopener noreferrer nofollow\"", "站内</a>")
                .doesNotContain("target=", "rel=\"opener\"");
    }

    @Test
    void testRichContentForcesLinkRelationsEvenWithoutHref() {
        String html = "<a title=\"说明\" target=\"_blank\">文本</a>";
        assertThat(WindSanitizer.sanitizeHtml(html))
                .contains("title=\"说明\"", "target=\"_blank\"", "rel=\"noopener noreferrer nofollow\"", "文本</a>");
    }

    @Test
    void testBasicFormattingKeepsOnlyTextLayout() {
        String html = "<h1>标题</h1><p><span><b>粗体</b></span></p><ol><li><em>一</em></li></ol>"
                + "<a href='/details'>详情</a><img src='/a.png'><table><tr><td>表格</td></tr></table>";
        assertThat(WindSanitizer.sanitizeHtml(html, HtmlSanitizePolicy.BASIC_FORMATTING))
                .isEqualTo("标题<p><span><b>粗体</b></span></p><ol><li><em>一</em></li></ol>详情表格");
    }

    @Test
    void testStripHtmlTagsKeepsHtmlEncodingAndDropsScriptAndStyleBodies() {
        String html = "<p>甲&amp;乙</p><script>secret()</script><style>body{color:red}</style><b>&lt;示例&gt;</b>";
        assertThat(WindSanitizer.stripHtmlTags(html)).isEqualTo(WindSanitizer.sanitizeHtml(html, HtmlSanitizePolicy.NONE))
                .isEqualTo("甲&amp;乙&lt;示例&gt;");
    }

    @Test
    void testSanitizeRemovesActiveContentAndUnexpectedAttributes() {
        String html = """
                <script>secret()</script><style>body{color:red}</style>
                <svg onload="alert(1)"></svg><iframe srcdoc="<script>bad()</script>"></iframe>
                <object data="ignored"></object><embed src="/a"><math></math><form></form>
                <p style="background:url(javascript:alert(1))">正文</p>
                <a href="/local" onclick="alert(1)" target="_self">站内</a>
                <img src="http://example.com/test.png" onerror="alert(1)" width="auto" height="-2">
                <table><tr><td colspan="abc" rowspan="2.5">文本</td></tr></table>
                <scr<script>ipt>示例</scr<script>ipt>
                """;
        for (HtmlSanitizePolicy policy : HtmlSanitizePolicy.values()) {
            String result = WindSanitizer.sanitizeHtml(html, policy);
            assertThat(result).contains("正文", "站内", "文本")
                    .doesNotContain("<scr", "secret()", "alert(", "<style", "color:red", "style=", "<svg", "onload",
                            "<iframe", "srcdoc", "<object", "<embed", "<math", "<form", "onclick", "target=",
                            "onerror", "width=", "height=", "colspan=", "rowspan=");
            if (policy == HtmlSanitizePolicy.RICH_CONTENT) {
                assertThat(result).contains("href=\"/local\"", "src=\"http://example.com/test.png\"");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "jav&#x61;script:alert(1)", "java&#x09;script:alert(1)",
            "data:image/png;base64,AAAA", "vbscript:msgbox(1)", "//evil.example", "https://user:pass@example.com"})
    void testRichContentRejectsUnsafeLinksAndImages(String uri) {
        String html = "<a href='" + uri + "'>链接</a><img src='" + uri + "'>";
        assertThat(WindSanitizer.sanitizeHtml(html)).contains("链接").doesNotContain("href=", "src=");
    }

    @Test
    void testHtmlToPlainTextDecodesEntitiesOnceAndIgnoresExecutableBodies() {
        String html = "<p>A&B，1 < 2，&lt;script&gt;示例&lt;/script&gt;</p><script>bad()</script><style>bad</style>";
        assertThat(WindSanitizer.htmlToPlainText(html)).isEqualTo("A&B，1 < 2，<script>示例</script>");
        assertThat(WindSanitizer.htmlToPlainText("&amp;lt;")).isEqualTo("&lt;");
        String script = "const x = 'hello'; console.log(x);";
        assertThat(WindSanitizer.htmlToPlainText(script)).isEqualTo(script);
    }

    @Test
    void testEmptyHtmlReturnsOriginalString() {
        String html = new String();
        assertThat(WindSanitizer.sanitizeHtml(html)).isSameAs(html);
        assertThat(WindSanitizer.htmlToPlainText(html)).isSameAs(html);
    }

    @Test
    void testHtmlEntryPointsRejectNullArguments() {
        assertThrows(NullPointerException.class, () -> WindSanitizer.sanitizeHtml(null));
        assertThrows(NullPointerException.class, () -> WindSanitizer.sanitizeHtml(null, HtmlSanitizePolicy.NONE));
        assertThrows(NullPointerException.class, () -> WindSanitizer.sanitizeHtml("", null));
        assertThrows(NullPointerException.class, () -> WindSanitizer.stripHtmlTags(null));
        assertThrows(NullPointerException.class, () -> WindSanitizer.htmlToPlainText(null));
        assertThrows(NullPointerException.class, () -> WindSanitizer.escapeHtml(null));
    }
}
