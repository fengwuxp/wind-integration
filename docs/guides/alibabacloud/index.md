# 阿里云接入：认证与产品选择

本页适用于已经选择阿里云 OSS、KMS 或 DirectMail 的应用，说明身份从哪里取得、哪些产品共用身份，以及客户端如何装配。钉钉群机器人使用自己的 token 和加签密钥，可直接阅读[钉钉接入](dingtalk.md)。其他供应商的接入方式见[公共接口](../common-apis.md)。

[选择认证模式](#选择认证模式) · [Spring 共享身份](#在-spring-boot-使用共享身份) · [产品独立身份](#一个产品使用独立身份) · [普通 Java](#在普通-java-中明确选择身份) · [参数与生命周期](#配置参数) · [产品指南](#产品接入) · [旧工程迁移](#认证配置迁移)

## 身份与资源如何配合

部署环境提供 AK、实例角色或 OIDC 等源身份。凭据客户端取得当前凭据，产品客户端用它签名请求，云端再按 RAM 和资源策略判断是否允许访问。因此，客户端创建成功后，还需在目标环境调用一次资源，确认取证、网络和授权都已接通。

多个产品使用同一身份时，可以复用一个 `com.aliyun.credentials.Client`。它们仍分别配置 endpoint、Bucket、密钥 ID 或发件账号。账号、角色或授权范围不同，就使用独立凭据实例。同一产品访问多个地域或资源的装配方式，放在各产品页。

| 装配场景 | 身份如何进入请求 |
| --- | --- |
| Spring Boot 中的 OSS、邮件 | 产品没有局部认证字段时，共用默认凭据 Bean；填写局部认证组时独立创建 |
| 显式创建的 KMS 客户端 | 将相同 Client 传给 `withCredential`，即可与其他产品共用身份 |
| 配置加载阶段的 KMS SPI | 独立取得初始身份，创建 Spring KMS Bean 不会替换它；顺序见[KMS 指南](kms.md#cre-启动阶段的依赖顺序) |
| 钉钉群机器人 | 每条消息携带目标群的 token 和 secret，不使用阿里云凭据 |

Wind Security 和业务应用检查用户能否发起业务操作；应用的云身份决定能访问哪些云资源。部署方配置角色信任、Token 挂载、网络及资源策略。

## 选择认证模式

按运行环境能够提供的身份选择一种模式。表中的快捷方法属于 `AlibabaCloudCredentialsFactory`，显式选择模式失败时不会换用其他身份。

| 模式 | 初始条件与入口 | 更新方式 |
| --- | --- | --- |
| `access_key` | 完整 AK/SK；`accessKey(ak, sk)` | 应用轮换并重新装配 |
| `sts` | 同次签发的 AK/SK/Token；通过 `create(Config)` 或 `fromProperties` 传入 | 固定三件套，到期后由应用更换，不能自行续签 |
| `ram_role_arn` | 源 AK/SK、目标角色及其信任授权；`ramRoleArn(ak, sk, roleArn)`。源 STS 还需 Token | SDK 刷新目标角色会话；源身份到期后仍需应用更新 |
| `ecs_ram_role` | ECS 已绑定角色，实例元数据服务可达；`ecsRamRole()` 或指定角色名 | SDK 从元数据取证并刷新 |
| `oidc_role_arn` | 角色、OIDC 提供商、可持续轮换的 Token 文件及 STS 网络；`oidcRoleArn()` | 平台轮换源 Token，SDK 重读文件换取 STS |
| `credentials_uri` | 可信临时凭据 HTTP 服务；`credentialsUri(uri)` | SDK 按响应有效期重新请求；服务须返回 2xx、`Code=Success` 及完整凭据和有效期字段 |

### 六种认证模式的 Spring 配置

每个代码块都是独立的 `application.properties` 示例，同一个部署环境选用其中一组。`wind.alibaba.credentials` 为共享身份前缀。仅某个产品使用独立身份时，将所选组的前缀整体替换为 `wind.oss.alibaba` 或 `wind.message.email.alibaba`。

**长期 AK/SK**

```properties
wind.alibaba.credentials.type=access_key
wind.alibaba.credentials.access-key=${CLOUD_ACCESS_KEY_ID}
wind.alibaba.credentials.secret-key=${CLOUD_ACCESS_KEY_SECRET}
```

**已签发的静态 STS 三元组**

```properties
wind.alibaba.credentials.type=sts
wind.alibaba.credentials.access-key=${CLOUD_TEMP_ACCESS_KEY_ID}
wind.alibaba.credentials.secret-key=${CLOUD_TEMP_ACCESS_KEY_SECRET}
wind.alibaba.credentials.security-token=${CLOUD_SECURITY_TOKEN}
```

**源 AK 扮演 RAM 角色**。源身份是 STS 时，另外配置同次签发的 `security-token`；源身份到期前需重新装配。

```properties
wind.alibaba.credentials.type=ram_role_arn
wind.alibaba.credentials.access-key=${CLOUD_SOURCE_ACCESS_KEY_ID}
wind.alibaba.credentials.secret-key=${CLOUD_SOURCE_ACCESS_KEY_SECRET}
wind.alibaba.credentials.role-arn=${CLOUD_TARGET_ROLE_ARN}
```

**ECS 实例角色**。实例已绑定角色时，SDK 可通过元数据发现角色名。以下示例将元数据访问限定为 IMDSv2，省略第二行则使用 SDK 默认策略。

```properties
wind.alibaba.credentials.type=ecs_ram_role
wind.alibaba.credentials.disable-imdsv1=true
```

**OIDC 工作负载身份**。部署平台提供角色、OIDC 提供商和挂载文件路径。ACK/RRSA 已注入这三个标准环境变量时，只需保留 type 一行。

```properties
wind.alibaba.credentials.type=oidc_role_arn
wind.alibaba.credentials.role-arn=${ALIBABA_CLOUD_ROLE_ARN}
wind.alibaba.credentials.oidc-provider-arn=${ALIBABA_CLOUD_OIDC_PROVIDER_ARN}
wind.alibaba.credentials.oidc-token-file-path=${ALIBABA_CLOUD_OIDC_TOKEN_FILE}
```

**外部临时凭据服务**

```properties
wind.alibaba.credentials.type=credentials_uri
wind.alibaba.credentials.credentials-uri=${CLOUD_CREDENTIALS_URI}
```

## 在 Spring Boot 使用共享身份

各构件的 groupId 都是 `com.wind.integration`，版本由 `wind-integration-dependencies` BOM 管理。在应用启动模块添加 Starter，再按[产品表](#产品接入)加入实现 JAR。只有 `wind-alibabacloud-credentials` 时，可以使用 Java 工厂，但不会产生 Spring 自动配置 Bean。[BOM 配置](../../getting-started/existing-project.md#版本与依赖管理)

```xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-alibabacloud-spring-boot-starter</artifactId>
</dependency>
```

例如 ACK 已通过 ServiceAccount 注入 OIDC 身份和 Token 文件，OSS 与邮件共用角色时，可使用下面的配置。只保留已引入产品的参数，变量由运行环境提供。

```properties
wind.alibaba.credentials.type=oidc_role_arn
wind.oss.alibaba.endpoint=${OSS_ENDPOINT}
wind.oss.default-bucket-name=${OSS_BUCKET}
wind.message.email.alibaba.endpoint=${MAIL_ENDPOINT}
app.mail.sender=${MAIL_SENDER}
```

OSS 和邮件取得同一个 `alibabaCloudDefaultCredential`。endpoint 属于产品连接参数；邮件还需注册[发件账号 Supplier](email.md#spring-boot-装配)。默认桶名非空白时可获得绑定 Bucket 的模板，省略时仍可直接使用 OSS 客户端。

默认凭据延迟创建，实际使用时必须有有效来源。Spring 属性全空不会自动进入工厂的环境默认策略；使用 OIDC 时明确设置 `type=oidc_role_arn`。应用可注册同名的官方 Client 替换默认凭据 Bean，其他名称或 `@Primary` 不会替换这个按名称取得的实例。

KMS 要共用该身份时，在应用配置类中显式注入同一个 Bean，并配置 `app.kms.endpoint`。引入 `wind-kms-alibabacloud` 后，可以这样装配：

```java
import com.wind.integration.alibaba.AlibabaCloudKmsCryptoClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;

@Bean
AlibabaCloudKmsCryptoClient sharedKms(
        @Qualifier("alibabaCloudDefaultCredential") com.aliyun.credentials.Client credential,
        @Value("${app.kms.endpoint}") String endpoint) {
    return AlibabaCloudKmsCryptoClient.withCredential(credential,
            new com.aliyun.teaopenapi.models.Config().setEndpoint(endpoint));
}
```

调用方注入此 Bean 才会使用共享身份。另行调用 KMS `defaults()` 或通过默认 SPI 取客户端，仍走[KMS 自己的身份路径](kms.md#显式身份与默认-spi-的选择)。

## 一个产品使用独立身份

例如 OSS 使用 ACK 公共角色，邮件暂用另一账号签发的静态 STS，在公共配置之外填写完整的邮件认证组：

```properties
wind.alibaba.credentials.type=oidc_role_arn
wind.oss.alibaba.endpoint=${OSS_ENDPOINT}
wind.oss.default-bucket-name=${OSS_BUCKET}

wind.message.email.alibaba.endpoint=${MAIL_ENDPOINT}
wind.message.email.alibaba.type=sts
wind.message.email.alibaba.access-key=${MAIL_STS_ACCESS_KEY_ID}
wind.message.email.alibaba.secret-key=${MAIL_STS_ACCESS_KEY_SECRET}
wind.message.email.alibaba.security-token=${MAIL_STS_SECURITY_TOKEN}
app.mail.sender=${MAIL_SENDER}
```

邮件的三项 STS 值应来自同次签发；发件账号仍按邮件页注册。邮件创建独立凭据，OSS 继续共用默认实例。两种产品都提供完整局部身份时，默认凭据可以保持未创建状态。

局部身份按整组选择，不逐字段继承。任何认证字段非 null 都会触发局部选择，包括空白字符串、显式 `disable-imdsv1=false`、仅填写凭据超时或 `sts-endpoint`。仅设置 endpoint 才会自然继承公共身份。切换 profile 或迁回共享身份时，应从所有生效配置来源移除旧认证字段。

## 在普通 Java 中明确选择身份

引入 `wind-alibabacloud-credentials` 及所需产品 JAR，创建一个凭据实例，再传入产品的 `withCredential`。下面是装配方法内的片段，环境已提供 OIDC 所需的两个 ARN、Token 文件路径、三个产品端点和发件账号。

```java
import com.wind.integration.alibaba.credentials.AlibabaCloudCredentialsFactory;
import com.wind.integration.oss.alibaba.AlibabaCloudOssClient;
import com.wind.integration.message.email.alibabacloud.AlibabaCloudEmailMessageSender;
import com.wind.integration.alibaba.AlibabaCloudKmsCryptoClient;
import com.aliyun.teaopenapi.models.Config;

var credential = AlibabaCloudCredentialsFactory.oidcRoleArn();
var oss = AlibabaCloudOssClient.withCredential(credential, System.getenv("OSS_ENDPOINT"),
        AlibabaCloudOssClient.getDefaultClientConfiguration());
var email = AlibabaCloudEmailMessageSender.withCredential(credential,
        new Config().setEndpoint(System.getenv("MAIL_ENDPOINT")),
        () -> System.getenv("MAIL_SENDER"));
var kms = AlibabaCloudKmsCryptoClient.withCredential(credential,
        new Config().setEndpoint(System.getenv("KMS_ENDPOINT")));
```

产品独立身份时，分别调用工厂创建 Client，再传给各自产品即可。反复调用工厂即使参数相同也会创建不同实例，共享缓存与刷新状态需要复用同一个 Client。

也可创建 `AlibabaCloudCredentialsProperties` 后调用 `fromProperties`。直接传入官方 `com.aliyun.credentials.models.Config` 时，使用 `create` 并明确 `type`，例如 `AuthConstant.STS`；源 STS 扮演角色时选 `RAM_ROLE_ARN`，同时提供 AK/SK/Token 和目标 `roleArn`。

传给产品的 Tea `Config` 只放 endpoint、超时等连接参数。`withCredential` 会复制配置，若同时混入 AK/SK/Token、Bearer Token 或另一个 credential，创建时会失败。OSS 的关闭与下载流释放、产品调用方式见各自指南。

## 配置参数

`AlibabaCloudCredentialsProperties` 的字段初值均为 null。`fromProperties` 只有在 `type == null` 时才推断静态类型：存在 `securityToken` 选 `sts`，否则存在 AK/SK 字段选 `access_key`；都没有时需明确类型。空串属于已配置值，残缺配置会失败。

| Properties 属性 | SDK Config 对应参数与用途 |
| --- | --- |
| `type` | 六种凭据来源之一 |
| `accessKey`、`secretKey`、`securityToken` | `accessKeyId`、`accessKeySecret`、`securityToken` |
| `roleArn`、`oidcProviderArn`、`oidcTokenFilePath` | 同名参数，选择角色与 OIDC 身份 |
| `roleSessionName`、`roleSessionExpiration` | 会话名称及有效期，有效期单位为秒 |
| `policy`、`externalId` | 会话权限限制、AssumeRole 外部身份标识 |
| `roleName`、`disableIMDSv1` | ECS 角色名、是否禁止降级到 IMDSv1 |
| `credentialsUri` | 外部凭据服务 URI |
| `stsEndpoint` | `STSEndpoint`，角色换证端点 |
| `connectTimeout`、`readTimeout` | `connectTimeout`、`timeout`，凭据请求超时，单位毫秒 |

凭据超时与产品 HTTP 超时分别设置。`AlibabaCloudProductProperties` 另外持有 endpoint；`hasCredentials()` 只判断是否配置了认证字段，不验证身份有效性。创建后修改原配置不会切换已有客户端的身份。

当前使用 `credentials-java 1.0.3`，参数须满足以下限制：

- `policy` 仅用于 RAM/OIDC 角色；`externalId` 仅用于 RAM 角色。角色 ARN、OIDC 字段、ECS 角色名、URI 也只能用于相应模式。
- OIDC、ECS、URI 模式不能混入 AK/SK/Token；工厂拒绝 `default` 类型、空白或未知类型，以及 `bearerToken`、`publicKeyId`、`privateKeyFile`。
- SDK 不消费 `Config.proxy`、`host`、`enableIMDSv2`，工厂拒绝显式设置。禁止 IMDSv1 降级使用 `disableIMDSv1=true`。
- IMDSv2 Token 时长固定为 `21600` 秒，设置 `metadataTokenDuration` 不会改变它；工厂未对该字段额外校验。

### OIDC Token 文件与 STS 端点

显式 `roleArn`、`oidcProviderArn` 非空时优先；为 null 时由 SDK 读取其进程内覆盖值或环境变量。URI 等模式允许的缺省参数也交给 SDK 解析。Token 文件路径由工厂单独确定：显式 `oidcTokenFilePath` → 真实环境变量 `ALIBABA_CLOUD_OIDC_TOKEN_FILE` → `/etc/secrets/alibaba_cloud_credential`。

只有 null 才回退，空白路径会失败，SDK 的进程内路径覆盖不替换所选路径。创建客户端不会读取 Token 或换证，首次取证和后续刷新由 SDK 读取原始 Token 并调用 STS；平台负责挂载与轮换文件。

换证端点可用 `sts-endpoint` 或 `Config.setSTSEndpoint(...)` 指定。未设置时，SDK 可按 `ALIBABA_CLOUD_STS_REGION` 与 `ALIBABA_CLOUD_VPC_ENDPOINT_ENABLED` 生成端点，例如 `cn-hangzhou` 和 `true` 对应 `sts-vpc.cn-hangzhou.aliyuncs.com`。SDK 不直接读取 `ALIBABA_CLOUD_STS_ENDPOINT`，使用该环境变量时需显式映射。此端点与产品 endpoint 分别配置。

### 使用环境默认策略

普通 Java 的 `AlibabaCloudCredentialsFactory.defaults()`、OSS 和邮件的默认入口采用以下顺序：

1. 读取真实环境变量 `ALIBABA_CLOUD_ROLE_ARN`、`ALIBABA_CLOUD_OIDC_PROVIDER_ARN`。两者完整且非空白时使用 OIDC；仅设置一项或存在空白值时失败。
2. 两个 ARN 均未设置时，读取 `ALIBABA_CLOUD_ACCESS_KEY_ID`、`ALIBABA_CLOUD_ACCESS_KEY_SECRET`。有 `ALIBABA_CLOUD_SECURITY_TOKEN` 时选择 STS，三项须完整且非空白；没有 Token 时使用完整 AK/SK。
3. 全部缺失时报错，不继续搜索 JVM 属性、CLI 配置、AK 文件或 ECS。

需要自己处理“未配置 OIDC”的分支时，`findOidcRoleArnFromEnvironment()` 仅在两个 ARN 都未设置时返回空结果，不读取环境 AK/STS。它和 `defaults()` 的环境分支均不接受 SDK 进程内覆盖值替换已选身份。

KMS 默认路径优先读取默认加密 AK 文件，确认文件缺失后才检查 OIDC；文件存在但读取或解密失败不会降级。详细顺序见[KMS 指南](kms.md#显式身份与默认-spi-的选择)。

### 读取加密 AK 文件

应用已有文件凭据时，可调用 `withCredentialFile(decryptor::decrypt)`，或用 `withCredentialFile(path, decryptor::decrypt)` 指定路径。默认文件为 `/etc/secrets/alibaba_cloud_credential`。工厂按 UTF-8 读取并 trim 整份密文，交给应用的解密回调，再取前两条非空白行作为 AK/SK。行内字符不裁剪，多余行忽略，不解释为 STS Token。

文件只在创建时读取一次，修改文件后需重新创建客户端。读取失败保留 I/O 原因，格式错误或解密失败直接抛出；明文文件可显式使用 `UnaryOperator.identity()`，不会自动改按明文重试。公共工厂只接收回调，KMS 解密 SPI 由 KMS 模块使用。

原始 OIDC Token 与加密 AK 文件不能混用。Token 占用默认 AK 路径时，KMS 自动入口会先把它当作 AK 文件；应显式选择 OIDC，或将 Token 另行挂载并设置路径。文件内容、解密结果及凭据对象不写日志；凭据 Properties 的 `toString()` 只输出 type，产品 Properties 另输出 endpoint。

### 共享、刷新与生命周期

应用在装配时创建并持有 Client。SDK 续期只更新当前身份的临时凭据，切换身份或模式需重新装配。静态 AK/STS 由应用轮换；动态来源的刷新失败行为也不同，OIDC 会传播异常，ECS 的 `ALLOW` 策略可能继续返回旧缓存。

工厂采用 ECS 官方提供者的同步刷新模式，不创建后台刷新任务。官方 credential Client 没有关闭入口；OSS 客户端应在应用退出时关闭，每次下载后关闭流。邮件和 KMS 的 Wind 包装未暴露关闭方法。

自行适配 SDK 时，每次用一次 `getCredential()` 取得完整凭据，避免固定启动时的动态值或分次取到不同会话。工厂校验失败抛 `BaseException`，SDK 解析和取证异常保留原类型；实际调用时还需处理取证失败。

## 自动配置如何退让

| 自动 Bean 或配置 | 实际条件 | 多实例场景的处理 |
| --- | --- | --- |
| `alibabaCloudDefaultCredential` | 按此名称退让，延迟创建 | 可注册同名官方 Client 替代。其他名称的 credential 可并存 |
| `alibabaCloudCredentialsProperties` | 按此名称退让 | 应用提供所选模式需要的字段，或自行绑定配置 |
| `windAlibabaCloudOssProperties`、`windAlibabaCloudEmailProperties` | 各自按名称退让，类型同为 `AlibabaCloudProductProperties` | 注入时使用具体名称，避免按类型选择歧义 |
| `alibabaCloudOssClient` | 容器中存在任意 `WindOssClient` 就退让 | 增加一个自建 OSS Bean 后，原默认客户端需显式装配 |
| `alibabaCloudEmailMessageSender` | 需要发件账号 Supplier，缺少同名 Bean 且缺少该发送器类型才创建 | 任意自建同类型发送器都会使自动发送器退让，所有所需实例明确注册 |
| `defaultWindBucketTemplate` | Bucket 属性非空白且存在 `WindOssClient`，按类型注入客户端 | 多客户端时省略默认桶属性并显式装配模板，或用 `@Primary` 指定唯一默认客户端 |

默认桶模板没有“已存在模板就退让”的条件。增加自定义模板本身不会关闭它。多个发件账号 Supplier 也不能让自动配置创建多个发送器，默认参数须能唯一注入。增加第二个实例时，需一起核对原默认 Bean 的消费者。[OSS 自动配置](../../../wind-alibabacloud/spring-boot-starter/src/main/java/com/wind/integration/alibaba/configuration/AlibabaCloudOssAutoConfiguration.java) · [邮件自动配置](../../../wind-alibabacloud/spring-boot-starter/src/main/java/com/wind/integration/alibaba/configuration/AlibabaCloudEmailAutoConfiguration.java)

替换同名产品配置 Bean 时，应用自行提供 endpoint 与所选模式的身份字段，或在自己的 Bean 上声明配置绑定。Starter 原工厂方法上的 `@ConfigurationProperties` 不会自动应用到这个替代 Bean。

## 认证配置迁移

使用 `wind-oss-spring-boot-starter` 的应用，先将其替换为 `wind-alibabacloud-spring-boot-starter`，再按[产品表](#产品接入)显式添加 OSS、邮件等实际使用的实现依赖。产品模块是 Starter 的 optional 依赖，仅替换 Starter 不会自动引入它们。

先用原身份和原 endpoint 跑通新版本，再切换到 OIDC 等来源。迁入公共身份时，把产品前缀下整组认证字段移到 `wind.alibaba.credentials.*`，保留产品 endpoint、Bucket 和发件账号。单独修改属性不会替换代码中固定创建的客户端。

### 旧配置与创建入口对照

`wind.oss.alibaba.enabled` 已不再控制自动装配。应用提供自建客户端时按 Bean 条件退让，产品是否进入自动配置还取决于相应实现 JAR 是否存在。试用过中间版本的项目需要同步迁移下列前缀，旧的 `wind.alibaba.cloud.*` 和 `spring.alibaba.cloud.*` 已不再读取。

| 原入口 | 当前入口 |
| --- | --- |
| `wind.alibaba.cloud.credentials.*` / `spring.alibaba.cloud.credentials.*` | `wind.alibaba.credentials.*` |
| `wind.alibaba.cloud.oss.*` / `spring.alibaba.cloud.oss.*` | `wind.oss.alibaba.*`，默认桶名除外 |
| `wind.alibaba.cloud.oss.default-bucket-name` / `spring.alibaba.cloud.oss.default-bucket-name` | `wind.oss.default-bucket-name` |
| `wind.alibaba.cloud.dm.*` / `spring.alibaba.cloud.dm.*` | `wind.message.email.alibaba.*` |

旧类型和创建入口也需修改应用源码后重新编译。

| 旧用法 | 当前用法 |
| --- | --- |
| `AlibabaCloudOssProperties` / `AlibabaCloudEmailProperties` | `AlibabaCloudProductProperties`，Spring 注入按产品 Bean 名称限定 |
| 旧 OSS Properties 的 URL、默认连接配置方法 | `AlibabaCloudOssClient` 同名工具方法 |
| `new AlibabaCloudOssClient(ossClient)` | `defaults(...)` 或 `withCredential(...)` 工厂入口，并保留原连接参数 |
| `AlibabaCloudCredentialUtils` 的凭据工厂方法 | 按所需来源使用 `AlibabaCloudCredentialsFactory`；KMS 无参默认入口的选择顺序见 [KMS 身份规则](kms.md#显式身份与默认-spi-的选择) |
| 全局 `setCredentialEncryptor(...)` | 显式读取加密 AK 文件时传入解密函数；默认 KMS 文件路径登记 `WindKmsClientCredentialsDecryptor` SPI，见 [文件凭据](#读取加密-ak-文件) |
| 旧 `AlibabaCloudKmsCredentialsProvider` | 默认按名取密由 `wind-infra-commons` 的 `DefaultKmsCredentialsProvider` 对接 KMS Provider SPI，见 [CRE 装配](kms.md#cre-启动阶段的依赖顺序) |
| `new AlibabaCloudEmailMessageSender(sendAccount, properties)` | `AlibabaCloudEmailMessageSender.fromProperties(properties, () -> sendAccount)` |
| `new AlibabaCloudEmailMessageSender(accountSupplier, properties)` | `AlibabaCloudEmailMessageSender.fromProperties(properties, accountSupplier)` |

邮件自动装配需要 `AlibabaCloudEmailAccountSupplier`。已有动态 `Supplier<String>` 可以用 `oldSupplier::get` 适配；普通 Java 创建入口仍接受 `Supplier<String>`。原邮件 Properties 类没有内置 Spring 前缀，迁移时先核对应用自己的绑定位置。

### 切换凭据与验证回退

优先保持 `spring.profiles.active` 的完整值不变，单独切换凭据配置和 Secret 引用。使用默认[环境隔离规则和插入监听器](../mybatis-flex.md#insert-listeners)时，从 `prod,ak` 改为 `prod,ack` 会同时改变查询条件和新记录的环境值。旧记录可能查不到，切回后也可能看不到切换期间写入的记录。

采用 [Middleware 的 Logback 模板](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/kafka-logging.md#配置-logback)时，日志配置文件也按完整值选择。内置文件仅对应 `dev`、`sit`、`pre`、`prod` 四个单独的值。使用组合值时需显式指定要加载的日志配置文件。

1. 核对所有生效配置来源，移除旧身份字段。按键合并时，高优先级配置中省略的字段仍可能沿用旧值。Nacos 不同分组使用相同 Data ID 时，还要检查[属性源是否被整份替换](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/nacos-config.md#同名属性的覆盖顺序)。重新装配客户端，分别检查产品身份、KMS 默认 SPI 与普通 Java 默认入口的实际凭据来源。
2. 在验证环境检查首次资源调用和动态凭据刷新。启用环境隔离时，查询同一条已有记录，再插入测试记录并核对环境列和回读结果。确认日志按预期输出。
3. 演练回退时，恢复匹配的构建产物、完整身份配置和 Secret 引用，重新核对资源访问、记录可见性和日志。若必须变更 profile，先确定新旧环境值下的数据迁移和回退办法。

## 产品接入

下列构件的 `groupId` 均为 `com.wind.integration`。使用 Spring 自动装配 OSS、邮件客户端或默认凭据时，引入[阿里云 Starter](#在-spring-boot-使用共享身份)。在普通 Java 中创建客户端，或在 Spring 中自行创建凭据和客户端 Bean 时，引入所需的产品和凭据模块即可。钉钉机器人使用群配置，无需阿里云凭据。

| 产品与构件 | 产品页说明 |
| --- | --- |
| [OSS](oss.md) · `wind-oss-alibabacloud` | Bucket 与对象键、签名地域、上传下载、流和客户端释放、多账号与多地域 |
| [DirectMail](email.md) · `wind-message-emial-albabacloud` | 发件账号 Supplier、发送文本或 HTML 邮件、多账号装配；构件名保留现有拼写 |
| [KMS](kms.md) · `wind-kms-alibabacloud` | 加解密编码、托管凭据、显式客户端与启动 SPI 的身份选择 |
| [钉钉机器人](dingtalk.md) · `wind-message-dingtalk` | 按目标群选择 token 和加签密钥，发送文本或 Markdown |

## 身份边界与接入验证

| 现象 | 先核对 |
| --- | --- |
| 找不到产品或模板 Bean | 产品 JAR、邮件账号 Supplier、默认桶名、已有 Bean 的退让条件 |
| 创建时提示凭据残缺 | 产品下是否残留局部认证字段，Tea 连接配置是否混入第二套身份 |
| 首次请求才取证失败 | Token 文件及轮换、角色信任、STS 端点与网络 |
| 已取得凭据，资源操作仍被拒绝 | 产品 endpoint、目标资源、RAM 与资源策略及云端请求 ID |
| 消息调用成功但用户未收到 | 渠道接受记录和最终投递结果，再决定是否重发 |

仓内测试覆盖 Spring 装配、模拟端点下的取证刷新和请求、钉钉签名。真实账号权限和资源访问需在应用目标环境验证。[Starter 测试](../../../wind-alibabacloud/spring-boot-starter/src/test/java/com/wind/integration/alibaba/configuration) · [凭据测试](../../../wind-alibabacloud/credentials/src/test/java/com/wind/integration/alibaba/credentials) · [钉钉签名测试](../../../wind-alibabacloud/dingtalk/src/test/java/com/wind/integration/message/dingtalk/DingTalkRobotMessageSenderTests.java)
