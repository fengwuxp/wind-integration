# 存储、密钥与消息公共接口

业务需要的是读取对象、使用密钥或发送消息；供应商客户端负责把这些操作交给实际服务。Integration 把两者分开：公共 API 保存调用契约，产品适配器处理 SDK 请求和响应，应用在启动时选择实现并提供连接配置。

如果业务已经稳定使用某个 SDK，可以继续直接调用它。需要复用同一套业务代码、组合消息渠道，或让多个实现遵循相同契约时，再通过下面的接口接入。引入公共 API 本身不会创建云客户端，也不会要求某一种认证方式。

## 对象、密钥与凭据分别是什么

对象存储保存图片、音视频、文档、日志、备份和训练数据等非结构化内容。一个对象由数据、元数据和对象键组成，Bucket 是对象所属的存储空间；应用用 Bucket 与 key 一起定位对象，例如 `reports/2026/summary.csv`。静态网站资源也可存入对象存储，其公开访问、缓存和域名由部署配置决定。

阿里云的产品名是 OSS，其他供应商有 Amazon S3、Google Cloud Storage、Azure Blob Storage。容量、冗余、服务端加密、HTTPS、访问策略等由所选服务及配置提供；Wind 的客户端和固定桶模板封装对象操作，供应商适配的可用范围见下文。[OSS 操作与限制](alibabacloud/oss.md#读写对象存储)

密钥服务和凭据托管处理两类不同的数据：

| 能力 | 应用交付与取得的内容 | 常见用途 |
| --- | --- | --- |
| KMS 加解密 | 加密时指定密钥 ID，解密时按所选服务的要求提交密文和上下文。密钥材料保留在云端 | 敏感字段和业务文本保护；存储加密、签名及信封加密须另按平台能力接入 |
| Secrets Manager 凭据读取 | 按凭据名称取得数据库密码、API Token、支付渠道密钥或证书内容 | 启动时配置资源连接，或在业务调用前取得所需凭据 |

密钥生成、启停、轮换、HSM／软件保护、对称／非对称算法、数据密钥、签名、审计和访问策略属于密钥平台的管理范围。凭据服务还可能提供版本和自动轮换；是否启用、轮换后应用如何更新连接或证书，需由应用与部署方案明确。审计覆盖和合规结果取决于实际产品、权限及运行配置，不能仅由引入客户端推定。

不同平台分别提供 AWS KMS／Secrets Manager、阿里云 KMS／凭据管理、Azure Key Vault、Google Secret Manager 等服务。Wind 当前公共接口聚焦加解密与读取凭据，现成适配为阿里云；其他服务或更广的生命周期能力由应用选择 SDK 或实现相应接口。[KMS 调用与启动身份](alibabacloud/kms.md)

## 按业务操作选择接口

| 业务操作 | 公共契约与构件 | 实现方需要处理什么 |
| --- | --- | --- |
| 按 Bucket 和对象键读写文件 | `wind-oss-api` 的 `WindOssClient`；固定一个 Bucket 时可使用 `BucketOperationsTemplate` | 上传（含显式指定标准 `Content-Type` 的重载；不支持时保留默认实现抛出 `UnsupportedOperationException`，不退回文件名推断）、下载、复制、删除、列举和元数据访问，以及客户端连接与流的生命周期 |
| 加解密业务数据，按名称读取托管凭据。能否指定版本取决于服务和凭据类型 | `wind-kms-api` 的 `WindCryptoClient`、`WindCredentialsClient` | 对接密钥服务，转换请求和结果；需要 Java SPI 发现时提供 `WindKmsClientProvider` |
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
