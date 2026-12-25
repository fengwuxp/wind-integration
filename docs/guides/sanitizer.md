# 校验与净化不可信文本、HTML 及跳转地址

业务接口接收用户输入的标题、富文本评论、图片地址和登录回调链接时，需要分别在入站阶段拦截非法控制字符或危险协议，并在展示前按输出上下文做 HTML 实体编码或标签白名单净化。`wind-sanitizer` 提供无需 Spring 容器和云客户端即可直接调用的静态入口 `WindSanitizer`。

## 引入模块

在已按[现有项目接入](../getting-started/existing-project.md#版本与依赖管理)导入 `wind-integration-dependencies` BOM 的模块中添加依赖：

```xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-sanitizer</artifactId>
</dependency>
```

## 按输入形态与输出位置选择方法

`WindSanitizer` 为布尔判断和失败即抛异常（`BaseException` 400）分别提供 `isSafe*` 与 `assertSafe*` 方法。

| 业务场景 | 调用入口 | 处理规则 |
| --- | --- | --- |
| 单行标题、昵称、业务标识 | `isSafeSingleLineText` / `assertSafeSingleLineText` | 拒绝所有 ISO 控制字符（含 `\t`、`\n`、`\r`）、BOM（`U+FEFF`）、双向文本控制符（Bidi）及未配对的 UTF-16 代理项；`assertSafe*` 同时要求非空白 |
| 多行备注、纯文本消息 | `isSafeText` / `assertSafeText` | 在单行规则基础上允许 `\t`、`\n`、`\r`，保留尖括号等普通可见字符 |
| 将纯文本拼入 HTML 文本节点 | `escapeHtml(text)` | 将 `&`、`<`、`>`、`"`、`'` 编码为 HTML 实体，保留换行与 Unicode 字符 |
| 富文本评论、公告 HTML 片段 | `sanitizeHtml(html[, policy])` / `stripHtmlTags(html)` | 按 `HtmlSanitizePolicy` 白名单过滤元素与属性，移除 `<script>`、`<style>` 及事件属性 |
| 从富文本生成纯文本摘要 | `htmlToPlainText(html)` | 移除标签及脚本、样式正文，按 HTML 语义只解码一层字符实体；段落与 `<br>` 不转换为换行符 |
| 浏览器渲染的图片、附件链接 | `isSafeResourceUri` / `isSafeHttpsResourceUri`（及 `assertSafe*`） | 仅允许非 `//` 开头的相对路径，或带主机、无用户信息（`user:pass@`）的 HTTP(S) 绝对地址；拒绝 `javascript:`、`data:`、反斜杠、空白及 HTML 实体混淆，保留签名 URL 原文 |
| 登录成功回调、站内或跨站跳转 | `isSafeRedirectUri` / `assertSafeRedirectUri` + `normalizeRedirectOrigins` | 默认只允许单个 `/` 开头的站内路径；传入预规范化的 HTTP(S) Origin 白名单后，额外放行匹配源的绝对地址 |

## 文本、富文本与跳转校验示例

以下独立示例覆盖单行标题校验、富文本 HTML 净化、普通文本转义以及带白名单的跳转地址校验：

```java
import com.wind.sanitize.HtmlSanitizePolicy;
import com.wind.sanitize.WindSanitizer;

import java.util.List;
import java.util.Set;

public class SanitizerExample {
    private static final Set<String> TRUSTED_REDIRECT_ORIGINS =
            WindSanitizer.normalizeRedirectOrigins(List.of("https://console.example.com:443"));

    public static void main(String[] args) {
        WindSanitizer.assertSafeSingleLineText("2026 年度结算单");

        String escapedNote = WindSanitizer.escapeHtml("金额满足 a < b & c > 0");
        String safeHtml = WindSanitizer.sanitizeHtml(
                "<p>请查看<a href=\"https://files.example.com/bill.pdf?sig=1\" target=\"_blank\" onclick=\"alert(1)\">账单</a>"
                        + "<script>steal()</script></p>",
                HtmlSanitizePolicy.RICH_CONTENT);

        boolean sameSiteOk = WindSanitizer.isSafeRedirectUri("/orders/1001", TRUSTED_REDIRECT_ORIGINS);
        boolean trustedOriginOk = WindSanitizer.isSafeRedirectUri(
                "https://console.example.com/callback?state=ok", TRUSTED_REDIRECT_ORIGINS);
        boolean openRedirectRejected = WindSanitizer.isSafeRedirectUri(
                "https://evil.example.org/phish", TRUSTED_REDIRECT_ORIGINS);

        System.out.println(escapedNote);
        System.out.println(safeHtml);
        System.out.println(sameSiteOk + "," + trustedOriginOk + "," + openRedirectRejected);
    }
}
```

运行后依次输出：

- `金额满足 a &lt; b &amp; c &gt; 0`
- `<p>请查看<a href="https://files.example.com/bill.pdf?sig&#61;1" target="_blank" rel="noopener noreferrer nofollow">账单</a></p>`（属性值中的 `=` 按 HTML 实体编码为 `&#61;`，浏览器解析链接时自动还原原始签名参数）
- `true,true,false`

## HTML 白名单档位

`HtmlSanitizePolicy` 提供三档固定策略，首次调用时完成策略工厂初始化并跨请求复用：

| 策略 | 保留的标签与属性 |
| --- | --- |
| `NONE` | 移除全部标签，仅输出经过 HTML 编码的文本（`stripHtmlTags` 等价于此档） |
| `BASIC_FORMATTING` | 保留 `b`、`i`、`u`、`s`、`em`、`strong`、`code`、`pre`、`blockquote`、`br`、`p`、无属性 `span`、`ul`、`ol`、`li`、`sub`、`sup` |
| `RICH_CONTENT`（默认） | 在 `BASIC_FORMATTING` 基础上增加 `h1`–`h6`、表格标签（`table`/`thead`/`tbody`/`tfoot`/`tr`/`th`/`td` 及纯数字 `colspan`/`rowspan`）、`img`（通过资源地址校验的 `src`、`title`、`alt` 及纯数字 `width`/`height`）和 `a`（通过资源地址校验的 `href`、`target="_blank"`、`title`，并自动补充 `rel="noopener noreferrer nofollow"`；属性全部被过滤的空 `<a>` 标签不保留） |

## 使用边界

1. **字符校验不代替输出编码**：`isSafeText` 与 `isSafeSingleLineText` 只拦截控制符、Bidi 欺骗字符与损坏代理项，不会把 `<script>` 当作非法字符拒绝。纯文本输出到前端时仍须使用框架文本绑定或 `escapeHtml`。
2. **净化片段与提取纯文本不可混用**：`sanitizeHtml` 的返回值只能放入 HTML 正文容器，不可再次做实体解码，也不能拼进 `<script>`、`<style>`、事件属性或未加引号的标签属性。`htmlToPlainText` 返回的纯文本可能含有字面尖括号（例如原文中的 `&lt;script&gt;` 解码一层后变为 `<script>`），不可直接作为 HTML 渲染。
3. **资源 URI 校验绝不能充当服务端出站防 SSRF**：`isSafeResourceUri` 与 `isSafeHttpsResourceUri` 只用于浏览器或客户端渲染链接检查，**不会解析域名，也不会拦截内网、回环或云元数据 IP**。服务端使用 `RestClient`、`HttpClient` 代拉用户提供的 URL 时，必须在网络出口层另做主机白名单与私网地址阻断。
4. **跳转白名单预先规范化**：`normalizeRedirectOrigins` 只接受 `http(s)://host[:port]` 形式的纯 Origin（不能带路径、查询参数、片段或末尾空冒号），会自动统一小写并折叠 `80` / `443` 默认端口。建议在配置装载时调用一次并缓存返回的不可变集合，避免每次请求重复解析白名单。

源码与验证用例：[WindSanitizer](../../wind-sanitizer/src/main/java/com/wind/sanitize/WindSanitizer.java) · [HtmlSanitizePolicy](../../wind-sanitizer/src/main/java/com/wind/sanitize/HtmlSanitizePolicy.java) · [模块测试](../../wind-sanitizer/src/test/java/com/wind/sanitize/)。
