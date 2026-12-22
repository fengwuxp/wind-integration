package com.wind.sanitize;

/**
 * HTML 片段允许保留的内容范围。所有策略都移除脚本、样式和事件属性。
 *
 * @author wuxp
 * @since 2026-12-18
 */
public enum HtmlSanitizePolicy {

    /**
     * 只保留经过 HTML 编码的文本。
     */
    NONE,

    /**
     * 保留基础排版、段落和列表。
     */
    BASIC_FORMATTING,

    /**
     * 在基础排版上增加标题、表格及通过资源地址检查的链接与图片。
     */
    RICH_CONTENT
}
