# 阿里云 KMS 加解密与托管凭据

`wind-kms-alibabacloud` 提供两类客户端。`WindCryptoClient` 加密时指定密钥 ID，解密时传入密文并沿用加密时的上下文。阿里云实现不校验解密调用中传入的 `keyId`。`WindCredentialsClient` 按名称读取托管凭据，部分凭据类型还可指定版本。

显式装配客户端时，先按[认证与鉴权](index.md)选择身份。在配置加载阶段通过 Java SPI 获取默认客户端时，KMS 会独立选择初始身份。

## 使用 KMS 加解密和读取托管凭据

显式传入身份可以让 KMS 和其他客户端共享角色。当前适配器原样传递 `kms20160120` API 的 Plaintext 字段：加密输入需要 Base64 编码，解密返回后由调用方解码。加解密使用同一份上下文。下面以一个新文本说明完整过程；已有调用方如果已经编码，不要再次编码。[Encrypt 参数](https://help.aliyun.com/en/kms/key-management-service/developer-reference/api-kms-2016-01-20-encrypt) · [官方客户端解密示例](https://help.aliyun.com/zh/oss/developer-reference/client-side-encryption-4)

在运行环境提供 OIDC 身份。下面的应用代码自行读取三个环境变量，`KMS_ENDPOINT` 指定服务端点，`KMS_KEY_ID` 指定加密密钥，`KMS_SECRET_NAME` 指定已有托管凭据名。默认 SPI 不读取这三个示例变量。把 `import` 放在文件顶部，其余语句放在应用方法内。调用完成后，`recovered` 应为原来的“报表就绪”。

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

`WindCryptoClient` 的 `options` 参数在阿里云实现中作为 `EncryptionContext` 传递，用于加解密上下文，不用于选择算法或填充模式。`decrypt(keyId, ciphertext, context)` 使用密文和上下文发起请求，调用方传入的 keyId 不参与解密校验。[KMS 客户端](../../../wind-alibabacloud/kms/src/main/java/com/wind/integration/alibaba/AlibabaCloudKmsCryptoClient.java)

指定版本或需要凭据详情时调用 `getCredentials(secretName, version)`。这里的 version 对应阿里云 `VersionId`，不能传入 `ACSCurrent`、`ACSPrevious` 等阶段标签；省略版本时，服务按默认阶段 `ACSCurrent` 读取。托管 RDS、RAM、ECS 凭据会忽略 `VersionId`，当前 Wind 接口也没有阶段选择参数。返回的 `KmsSecretDetailsDTO` 中，version 是服务返回的版本 ID，content 是原样返回的 `SecretData`，raw 是阿里云 `GetSecretValueResponseBody`。需要区分 text/binary 或读取阶段等服务专有信息时，可从 raw 取得；包装器不按凭据类型自动转换内容。[凭据读取接口](../../../abstractions/kms/src/main/java/com/wind/integration/kms/WindCredentialsClient.java) · [凭据详情](../../../abstractions/kms/src/main/java/com/wind/integration/kms/model/dto/KmsSecretDetailsDTO.java)

KMS 请求中的异常会包装为 `WindKmsException`，原异常保留在 cause 中。包装异常的请求 ID 可能为未知值，不能据此保证取得云端 requestId；排查时还需查看原始异常及实际调用记录。初始化日志使用凭据提供者占位或 AK 尾四位标识，并输出 endpoint；排查时避免记录完整身份材料和凭据内容。[异常定义](../../../abstractions/kms/src/main/java/com/wind/integration/kms/WindKmsException.java)

KMS 显式凭据优先。无参 `defaults()` 及默认 SPI 路径独立于 Spring 配置，先检查 `/etc/secrets/alibaba_cloud_credential`。文件存在或无法确认其缺失时，进入加密 AK 文件路径，调用应用通过 Java SPI 登记的 `WindKmsClientCredentialsDecryptor`。应用实现该接口，并在 `META-INF/services/com.wind.integration.kms.WindKmsClientCredentialsDecryptor` 文件中登记实现类的全限定名。读取、解密或格式失败直接报错。解密结果前两条非空白行分别为 AK 和 SK，客户端创建时读取一次。使用其他文件时可通过 `AlibabaCloudCredentialsFactory.withCredentialFile(path, decryptor::decrypt)` 创建凭据，再传给 KMS 的 `withCredential`。[文件凭据格式与更新方式](index.md#读取加密-ak-文件)

仅当默认 AK 文件缺失时，自动模式才检查两个 OIDC ARN：齐全且非空白时选择 OIDC，只设置一项或存在空白值时报错；两项均未设置时仍进入文件分支；缺少解密 SPI 会先报错，找到 SPI 后才读取文件。OIDC Token 若挂载在默认 AK 路径，会被自动模式当作加密 AK 文件；应显式选择 OIDC，或把 Token 分开挂载并设置 `ALIBABA_CLOUD_OIDC_TOKEN_FILE`。要自动选择 OIDC，默认 AK 路径须不存在；保留 AK 文件时通过显式配置选择 OIDC。

使用加密 AK 文件或 OIDC 都需要 KMS 端点。显式装配时优先使用连接配置中非空白的 `endpoint`。使用默认 SPI，或连接配置中的端点缺失或空白时，客户端先读取实例 ID `ALIBABA_CLOUD_K_ID`，非空白时用它构造实例 VPC 地址，缺失或空白时才取 `ALIBABA_CLOUD_K_ENDPOINT`。每项都优先读取同名 JVM 系统属性，未设置时再读环境变量。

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

`new KmsTextEncryptor(kms)` 可以固定使用指定实例。这个包装器直接转发字符串，使用当前阿里云客户端时，调用方仍需在加密前做 UTF-8 → Base64 转换，在解密后做 Base64 → UTF-8 转换，文本往返与前面的完整示例相同。包装器在类加载时读取一次 `wind.kms.db.encrypt.id`，优先取 JVM 系统属性，再取同名环境变量，不读取 Spring 配置。首次 CRE 取密也可能触发这个类的加载，因此应在启动前设置；后续修改属性不会更新已捕获的密钥 ID。用于数据库字段等要求普通文本输入输出的场景时，由应用将编码转换封装在实际提供的 `TextEncryptor` 中。长文本分片另见[分片格式与编码边界](../infrastructure.md#处理分片文本)。

默认 SPI 使用并保存第一个发现的 Provider，不能靠 Spring 的 `@Primary` 或增加一个 Bean 名称改变选择。默认凭据桥接在首次取密时创建并持有自己的客户端；直接调用 `AlibabaCloudKmsCryptoClient.defaults()` 仍会每次创建客户端，不是全局单例。确需替换启动期提供者时，应用应控制运行类路径上的 SPI 实现与登记文件。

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

上例要求 database 凭据内容是包含字符串 password 字段的 JSON 对象，例如 `{"password":"example-value"}`。第二参数按 JSON 顶层字段名取值，不解析嵌套路径。纯文本凭据使用单参数 `@{CRE('database')}` 取得原始内容。[凭据提供者装配](../infrastructure.md#按名称读取-kms-托管凭据)

使用默认 SPI 时，部署环境先准备可独立解密的加密 AK 文件或 OIDC 身份，并提供 KMS 实例 ID 或端点。CRE 据此读取业务密钥，随后应用才能绑定业务数据源或产品配置。若初始身份、文件解密材料或必要连接配置又依赖同一 KMS 的 CRE 结果，就会形成启动循环。

延迟创建只把客户端初始化推迟到首次使用。若启动配置中的 CRE 已经取密，认证或连接错误仍会发生在启动阶段，不能据此保证启动成功。当前 Middleware 的配置求值器会记录表达式执行异常并保留原字符串。排查时应确认目标属性已经变成所需值，而非仍含 `@{CRE(...)}`。属性绑定或首次资源访问可能随后失败。引导 KMS 的凭据和启动后使用的业务凭据分别准备。[默认凭据桥接](../../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/kms/DefaultKmsCredentialsProvider.java) · [KMS Provider 发现](../../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/kms/KmsTextEncryptor.java)

每次 CRE 求值都会读取凭据，默认桥接没有缓存凭据内容。求值后绑定到数据源等对象的是当次结果，云端凭据轮换不会自动更新这些对象；应用需安排重新取值与资源更新。统一缓存、调用观测或多云路由可按实际需要另行扩展，能力边界见[公共接口](../common-apis.md)。

## 多个账号或 KMS 实例

为不同身份或 endpoint 分别创建命名 KMS Bean，在每个 `withCredential` 调用中传入对应 credential 和连接配置。相同身份可复用 credential，各实例保留自己的 endpoint。消费端通过 `@Qualifier` 选择目标客户端，文本加密器通过 `new KmsTextEncryptor(client)` 显式绑定。普通 Spring Bean 的选择不影响前文的默认 SPI。不同 `KmsTextEncryptor` 实例仍共用类加载时读取的密钥 ID；需要按业务使用不同密钥时，直接调用客户端并传入相应 keyId。


## 扩展与运行

默认适配不读取环境 AK／STS 作为文件或 OIDC 失败后的兜底。需要其他身份来源时，按[统一认证入口](index.md)显式创建凭据再传入；对接 AWS、GCP 或内部密钥服务时，使用实际 SDK 实现公共接口。Vault、数据库、Nacos 或 Apollo 等凭据来源也需应用提供对应实现。

混合加密、多地域容灾、连接复用、调用次数与延迟指标、Trace 和业务审计，应按应用实际需要组合。默认提供者只复用客户端；若用 Caffeine 或 Redis 缓存凭据内容，还需明确版本、有效期、轮换失效和访问权限，这些扩展不是引入当前模块后自动获得的行为。
