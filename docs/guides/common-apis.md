# 存储、密钥与消息公共接口

业务需要的是读取对象、使用密钥或发送消息；供应商客户端负责把这些操作交给实际服务。Integration 把两者分开：公共 API 保存调用契约，产品适配器处理 SDK 请求和响应，应用在启动时选择实现并提供连接配置。

如果业务已经稳定使用某个 SDK，可以继续直接调用它。需要复用同一套业务代码、组合消息渠道，或让多个实现遵循相同契约时，再通过下面的接口接入。引入公共 API 本身不会创建云客户端，也不会要求某一种认证方式。

## 按业务操作选择接口

| 业务操作 | 公共契约与构件 | 实现方需要处理什么 |
| --- | --- | --- |
| 按 Bucket 和对象键读写文件 | `wind-oss-api` 的 `WindOssClient`；固定一个 Bucket 时可使用 `BucketOperationsTemplate` | 上传、下载、复制、删除、列举和元数据访问，以及客户端连接与流的生命周期 |
| 按密钥标识加解密，按名称和版本读取托管凭据 | `wind-kms-api` 的 `WindCryptoClient`、`WindCredentialsClient` | 对接密钥服务，转换请求和结果；需要 Java SPI 发现时提供 `WindKmsClientProvider` |
| 生成通知内容并交给渠道发送 | `wind-message-api` 的消息模型、`TemplateMessageFactory` 和 `MessageSender` | 将消息转换为渠道请求，并返回或传播发送结果 |

这些构件的 groupId 均为 `com.wind.integration`。先在应用导入 Integration BOM，再在调用它们的业务模块中选择依赖。例如业务要发送邮件时，添加：

```xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-message-api</artifactId>
</dependency>
```

`wind-integration-abstractions` 是聚合构建的 POM。应用应选择实际 API JAR。原先通过 `wind-integration-core` 使用消息接口的代码仍可沿用 `com.wind.integration.core.message` 包名，core 会传递引入 `wind-message-api`。[依赖管理](../getting-started/existing-project.md#版本与依赖管理) · [模块坐标](../reference/modules.md#公共接口)

## 调用与实现装配

下面的欢迎通知只接收邮件发送器。调用方决定收件人，发送器决定如何访问实际邮件服务。

```java
import com.wind.integration.core.message.MessageSender;
import com.wind.integration.core.message.definition.SimpleEmailMessage;
import java.util.Set;

public class WelcomeNotice {
    private final MessageSender<SimpleEmailMessage> sender;

    public WelcomeNotice(MessageSender<SimpleEmailMessage> sender) {
        this.sender = sender;
    }

    public void send(String receiver) {
        sender.sendMessage(SimpleEmailMessage.text("欢迎", "欢迎使用我们的服务", Set.of(receiver)));
    }
}
```

普通 Java 程序创建发送器后，将它传给 `WelcomeNotice`；Spring 应用把选定的实现注册为 Bean，再注入业务组件。两种方式都由应用提供发件账号和渠道连接。使用阿里云 DirectMail 时，可以选择仓内的[邮件适配器](alibabacloud/email.md)；已有邮件 SDK 或内部通知服务时，也可由应用实现 `MessageSender` 并沿用上面的业务调用。

需要把一条消息分发给多个渠道时，`CompositeMessageSender` 会调用每一个支持该消息类型的发送器。它不是从多个发送器中选一个：只发一封邮件时，应直接传入目标发送器。发送请求被渠道接受后，最终送达和业务重试仍由应用按渠道结果处理。

## 选择供应商或接入已有 SDK

当前仓库的现成实现包括阿里云 OSS、KMS、DirectMail，以及独立使用群机器人配置的钉钉。阿里云 Starter 为 OSS、邮件提供 Spring 装配；KMS 默认客户端通过自己的 SPI 取得身份；钉钉发送器由应用创建。[供应商实现与装配](../reference/modules.md#供应商实现与-spring-装配)

使用 MinIO、Amazon S3、SMTP 或内部服务时，当前仓库没有对应的现成适配器。可以继续保留现有 SDK 调用；若业务需要上面的统一契约，就在应用的基础设施模块实现对应接口，把 SDK 的连接参数、身份、异常和资源释放封装在该实现中。已有应用只需注入这一实现，不需要引入阿里云凭据模块。

接入后先验证一个真实操作，例如读取已知对象的元数据、加密后解回原文或向测试收件人投递一条消息。公共接口确定调用形态，具体供应商允许哪些参数、如何授权、何时释放连接，按所选实现的文档处理。[对象存储契约](../../abstractions/oss/src/main/java/com/wind/integration/oss/WindOssClient.java) · [密钥契约](../../abstractions/kms/src/main/java/com/wind/integration/kms/WindCryptoClient.java) · [消息契约](../../abstractions/message/src/main/java/com/wind/integration/core/message/MessageSender.java)
