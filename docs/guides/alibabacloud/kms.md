# 阿里云 KMS 加解密与托管凭据

`WindCryptoClient` 按密钥标识加解密，`WindCredentialsClient` 按名称和版本读取托管凭据。阿里云适配由 `wind-kms-alibabacloud` 提供。应用可以显式装配客户端，也可以在配置加载阶段经 Java SPI 取得默认客户端。

显式装配先按[认证与鉴权](index.md)选择身份。下面保留默认 KMS 路径的独立身份选择规则，Spring 产品 Bean 与启动 SPI 的作用时机分别说明。

## 使用 KMS 加解密和读取托管凭据

显式传入身份可以让 KMS 和其他客户端共享角色。当前适配器原样传递 `kms20160120` API 的 Plaintext 字段：加密输入需要 Base64 编码，解密返回后由调用方解码。加解密使用同一份上下文。下面以一个新文本说明完整过程；已有调用方如果已经编码，不要再次编码。[Encrypt 参数](https://help.aliyun.com/en/kms/key-management-service/developer-reference/api-kms-2016-01-20-encrypt) · [官方客户端解密示例](https://help.aliyun.com/zh/oss/developer-reference/client-side-encryption-4)

在运行环境提供 OIDC 身份、`KMS_ENDPOINT`、目标密钥 `KMS_KEY_ID` 和已有托管凭据名 `KMS_SECRET_NAME`。以下是应用方法内的调用片段，`recovered` 应为原来的“报表就绪”。

```java
import com.wind.integration.alibaba.credentials.AlibabaCloudCredentialsFactory;
import com.wind.integration.alibaba.AlibabaCloudKmsCryptoClient;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

var credential = AlibabaCloudCredentialsFactory.oidcRoleArn();
var connection = new com.aliyun.teaopenapi.models.Config().setEndpoint(System.getenv("KMS_ENDPOINT"));
var kms = AlibabaCloudKmsCryptoClient.withCredential(credential, connection);
String keyId = System.getenv("KMS_KEY_ID");
String secretName = System.getenv("KMS_SECRET_NAME");
String plaintext = "报表就绪";
String encodedPlaintext = Base64.getEncoder().encodeToString(plaintext.getBytes(StandardCharsets.UTF_8));
Map<String, Object> context = Map.of("purpose", "archive");
String ciphertext = kms.encrypt(keyId, encodedPlaintext, context);
String recovered = new String(Base64.getDecoder().decode(kms.decrypt(ciphertext, context)), StandardCharsets.UTF_8);
String secretValue = kms.getCredentialsAsText(secretName);
```

托管凭据的 `secretValue` 沿读取接口直接返回，不能因为加解密示例使用 Base64 就一并解码它。当前包装未统一加解密的编码处理，旧业务及历史密文应按原调用约定验证。

`WindCryptoClient` 承担加解密，`WindCredentialsClient` 按凭据名称读取内容。指定版本或需要完整返回值时调用 `getCredentials(secretName, version)`。`decrypt(keyId, ciphertext, context)` 的阿里云实现使用密文和上下文发起请求，调用方传入的 keyId 不参与解密校验。KMS 操作失败沿 `WindKmsException` 传播。[KMS 客户端](../../../wind-alibabacloud/kms/src/main/java/com/wind/integration/alibaba/AlibabaCloudKmsCryptoClient.java)

KMS 显式凭据优先。无参 `defaults()` 及默认 SPI 路径独立于 Spring 配置，先检查 `/etc/secrets/alibaba_cloud_credential`。文件存在或无法确认其缺失时，进入加密 AK 文件路径，调用应用通过 Java SPI 登记的 `WindKmsClientCredentialsDecryptor`。应用实现该接口，并在 `META-INF/services/com.wind.integration.kms.WindKmsClientCredentialsDecryptor` 文件中登记实现类的全限定名。读取、解密或格式失败直接报错。解密结果前两条非空白行分别为 AK 和 SK，客户端创建时读取一次。使用其他文件时可通过 `AlibabaCloudCredentialsFactory.withCredentialFile(path, decryptor::decrypt)` 创建凭据，再传给 KMS 的 `withCredential`。[文件凭据格式与更新方式](index.md#读取加密-ak-文件)

仅当默认 AK 文件缺失时，自动模式才检查两个 OIDC ARN：齐全且非空白时选择 OIDC，只设置一项或存在空白值时报错；两项均未设置时沿用原文件分支的缺失错误。OIDC Token 若挂载在默认 AK 路径，会被自动模式当作加密 AK 文件；应显式选择 OIDC，或把 Token 分开挂载并设置 `ALIBABA_CLOUD_OIDC_TOKEN_FILE`。要自动选择 OIDC，默认 AK 路径须不存在；保留 AK 文件时通过显式配置选择 OIDC。

未显式设置 KMS endpoint 时，先用 `ALIBABA_CLOUD_K_ID` 构造实例 VPC 地址，再查 `ALIBABA_CLOUD_K_ENDPOINT`。两项均优先取同名 JVM 系统属性，其次为环境变量。

### 显式身份与默认 SPI 的选择

| 入口 | 身份来源 | Spring 共享身份是否参与 |
| --- | --- | --- |
| `withCredential(credential, connection)` | 调用方持有的官方 Client | 将共享 Bean 传入即可复用 |
| `withCredentialConfig(credentialConfig, connection)` | 根据显式配置新建 Client | 独立创建实例，适合固定选择某个来源 |
| 无参 `defaults()`、默认 `WindKmsClientProvider` | 默认加密 AK 文件优先，确认文件缺失后再检查 OIDC | 采用独立启动路径 |
| `KmsTextEncryptor.defaults()/withChunk()` 与默认凭据提供者 | 通过 ServiceLoader 选择 KMS Provider | Spring KMS Bean 不会覆盖这个发现机制 |

例如默认路径已有原始 OIDC Token 时，可以显式指定来源，避免进入加密 AK 文件分支。两类 Config 分别代表“认证”和“产品连接”。

~~~java
var identity = new com.aliyun.credentials.models.Config()
        .setType("oidc_role_arn")
        .setRoleArn(System.getenv("ALIBABA_CLOUD_ROLE_ARN"))
        .setOidcProviderArn(System.getenv("ALIBABA_CLOUD_OIDC_PROVIDER_ARN"))
        .setOidcTokenFilePath(System.getenv("ALIBABA_CLOUD_OIDC_TOKEN_FILE"));
var connection = new com.aliyun.teaopenapi.models.Config()
        .setEndpoint(System.getenv("KMS_ENDPOINT"))
        .setConnectTimeout(3000)
        .setReadTimeout(10000);
var kms = AlibabaCloudKmsCryptoClient.withCredentialConfig(identity, connection);
~~~

`new KmsTextEncryptor(kms)` 可以固定使用指定实例。这个包装器直接转发字符串，使用当前阿里云客户端时，调用方仍需在加密前做 UTF-8 → Base64 转换，在解密后做 Base64 → UTF-8 转换，文本往返与前面的完整示例相同。包装器还从 JVM 系统属性 `wind.kms.db.encrypt.id` 读取密钥 ID，应在该类加载之前配置。用于数据库字段等要求普通文本输入输出的场景时，由应用将编码转换封装在实际提供的 `TextEncryptor` 中。

默认 SPI 使用第一个发现的实现，不能靠 Spring 的 `@Primary` 或增加一个 Bean 名称改变选择。确需替换启动期提供者时，应用应控制运行类路径上的 SPI 实现与登记文件。

### CRE 启动阶段的依赖顺序

宿主应用已有 Middleware 的配置加载与函数求值入口时，在启动模块加入下面两个依赖。`wind-infra-commons` 登记默认 `WindCredentialsProvider`，`wind-kms-alibabacloud` 登记阿里云 KMS Provider。版本由 Integration BOM 管理。加密 AK 文件模式还需应用提供凭据解密 SPI。

~~~xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-infra-commons</artifactId>
</dependency>
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-kms-alibabacloud</artifactId>
</dependency>
~~~

配置中的 `@{CRE('database', 'password')}` 由 Middleware 解析。默认调用链先经 Java SPI 取得 `WindCredentialsProvider`，再由 Integration 的默认实现找到 KMS Provider，读取名为 database 的托管凭据并取其中的 password 字段。该阶段可能早于产品 Bean 创建。

上例要求 database 凭据内容是包含字符串 password 字段的 JSON 对象，例如 `{"password":"example-value"}`。纯文本凭据使用单参数 `@{CRE('database')}` 取得原始内容。[凭据提供者装配](../infrastructure.md#按名称读取-kms-托管凭据)

正确的启动顺序是部署环境先提供 KMS 的初始身份及端点，或者提供可独立解密的 AK 文件，然后 CRE 读取业务密钥，最后绑定业务数据源或产品配置。用于取得 KMS 身份的同一个 AK、文件解密材料或必要连接配置，若又依赖这个 KMS 的 CRE 结果，就会形成启动循环。

当前 Middleware 的配置求值器会记录表达式执行异常并保留原字符串。排查时应确认目标属性已经变成所需值，而非仍含 `@{CRE(...)}`。属性绑定或首次资源访问可能随后失败。引导 KMS 的凭据和启动后使用的业务凭据分别准备。[默认凭据桥接](../../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/kms/DefaultKmsCredentialsProvider.java) · [KMS Provider 发现](../../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/kms/KmsTextEncryptor.java)

## 多个账号或 KMS 实例

为不同身份或 endpoint 分别创建命名 KMS Bean，在每个 `withCredential` 调用中传入对应 credential 和连接配置。相同身份可复用 credential，各实例保留自己的 endpoint。消费端通过 `@Qualifier` 选择目标客户端，文本加密器通过 `new KmsTextEncryptor(client)` 显式绑定。普通 Spring Bean 的选择不影响前文的默认 SPI。
