# 阿里云 DirectMail 邮件发送

邮件发送器将 `SimpleEmailMessage` 中的正文与收件人转换为 DirectMail 请求。访问身份用于调用云 API，发件账号 Supplier 在每次发送时提供发信地址。服务端接受请求后，实际送达状态由邮件渠道回执确认。

## Spring Boot 装配

启动模块引入 `wind-alibabacloud-spring-boot-starter` 和 `wind-message-emial-albabacloud`。先按[认证文档](index.md)配置公共或邮件独立身份，在应用配置中提供产品端点和发件账号。

```properties
wind.message.email.alibaba.endpoint=${MAIL_ENDPOINT}
app.mail.sender=${MAIL_SENDER}
```

在应用已扫描的配置类中提供发件账号。`app.mail.sender` 是示例应用自己的配置。

```java
import com.wind.integration.message.email.alibabacloud.AlibabaCloudEmailAccountSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

@Bean
AlibabaCloudEmailAccountSupplier mailAccount(@Value("${app.mail.sender}") String sender) {
    return () -> sender;
}
```

只有账号 Supplier 可注入且应用没有自建同类发送器时，Starter 才会创建默认邮件发送器。[自动配置规则](index.md#自动配置如何退让)

## 普通 Java 发送邮件

准备应用自己的 AK/SK、邮件端点和已配置的发件账号。以下方法体从环境变量读取配置，创建客户端并发送纯文本邮件。`MAIL_RECIPIENT` 为应用选定的测试收件地址。需要 HTML 正文时使用 `SimpleEmailMessage.html`。

```java
import com.wind.integration.alibaba.credentials.AlibabaCloudCredentialsFactory;
import com.wind.integration.core.message.definition.SimpleEmailMessage;
import com.wind.integration.message.email.alibabacloud.AlibabaCloudEmailMessageSender;

import java.util.Set;
import java.util.function.Supplier;

var credential = AlibabaCloudCredentialsFactory.accessKey(
        System.getenv("CLOUD_ACCESS_KEY_ID"), System.getenv("CLOUD_ACCESS_KEY_SECRET"));
var connection = new com.aliyun.teaopenapi.models.Config()
        .setEndpoint(System.getenv("MAIL_ENDPOINT"))
        .setConnectTimeout(3000)
        .setReadTimeout(10000);
Supplier<String> account = () -> System.getenv("MAIL_SENDER");
var sender = AlibabaCloudEmailMessageSender.withCredential(credential, connection, account);

sender.sendMessage(SimpleEmailMessage.text(
        "报表就绪", "本期报表已生成。", Set.of(System.getenv("MAIL_RECIPIENT"))));
```

每次发送都会调用一次 `account.get()`。已有 DirectMail SDK 客户端时，可通过 `new AlibabaCloudEmailMessageSender(sdkClient, account)` 装配；使用产品属性时调用 `fromProperties(properties, account)`，提供完整身份和邮件 endpoint。Spring 应用注入本页装配的发送器后使用相同的 `sendMessage` 入口。

传给 `withCredential` 的 Tea `Config` 只填写 endpoint、超时等连接参数，方法会复制配置。混入 AK/SK/Token 或另一个 credential 会在创建时失败。发送失败时，`BaseException` 的 cause 保留 SDK 的 `TeaException` 和请求 ID，发送器自身没有额外重试。DirectMail 接受请求后的最终投递状态需要结合邮件服务回执确认。

## 多个账号或发件地址

多个邮件账号同样显式注册命名发送器，并在每个 `withCredential` 调用中绑定自己的发件账号 Supplier。仅发件地址不同且身份和权限相同时，可以复用 credential；多个发送器仍需由消费端用 `@Qualifier` 选定。

例如两个邮件发送器共用 Spring 的默认身份，但使用各自的发信地址。配置 `app.notice-mail.endpoint`、`app.notice-mail.sender`、`app.receipt-mail.endpoint`、`app.receipt-mail.sender` 后，将以下方法放进应用配置类。它们替代单个自动发送器，各自持有发件账号，无需再注册默认的发件账号 Supplier。

~~~java
import org.springframework.beans.factory.annotation.Qualifier;

@Bean("noticeMail")
AlibabaCloudEmailMessageSender noticeMail(
        @Qualifier("alibabaCloudDefaultCredential") com.aliyun.credentials.Client credential,
        @Value("${app.notice-mail.endpoint}") String endpoint,
        @Value("${app.notice-mail.sender}") String sender) {
    return AlibabaCloudEmailMessageSender.withCredential(credential,
            new com.aliyun.teaopenapi.models.Config().setEndpoint(endpoint), () -> sender);
}

@Bean("receiptMail")
AlibabaCloudEmailMessageSender receiptMail(
        @Qualifier("alibabaCloudDefaultCredential") com.aliyun.credentials.Client credential,
        @Value("${app.receipt-mail.endpoint}") String endpoint,
        @Value("${app.receipt-mail.sender}") String sender) {
    return AlibabaCloudEmailMessageSender.withCredential(credential,
            new com.aliyun.teaopenapi.models.Config().setEndpoint(endpoint), () -> sender);
}
~~~

调用方注入 `@Qualifier("noticeMail") AlibabaCloudEmailMessageSender noticeMail`。若回执邮件需要独立身份，先注册相应 credential Bean，再改该方法参数的限定名称。两组发送器的端点和发件账号都须在所选身份的产品权限内。
