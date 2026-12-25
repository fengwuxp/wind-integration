# 阿里云 OSS 对象存储

OSS 访问由身份、endpoint、签名地域及 Bucket/object key 共同确定。`WindOssClient` 提供对象操作，`BucketOperationsTemplate` 将固定 Bucket 绑定到一个客户端。身份选择与共享规则见[认证与鉴权](index.md)。

## Spring Boot 装配

在启动模块引入 `wind-alibabacloud-spring-boot-starter` 和 `wind-oss-alibabacloud`，按认证文档配置公共或产品独立身份，再设置 OSS endpoint。需要默认桶模板时提供桶名。

业务模块依赖与版本管理见[已有应用的接入配置](../../getting-started/existing-project.md#添加实现与装配依赖)，旧 Starter 和创建入口见[迁移对照](index.md#认证配置迁移)。

```properties
wind.oss.alibaba.endpoint=${OSS_ENDPOINT}
wind.oss.default-bucket-name=${OSS_BUCKET}
```

自动配置创建一个默认 `WindOssClient`，默认桶名非空白时再创建 `BucketOperationsTemplate`。V4 签名或多个地域需要显式装配并设置 region，示例见下文。已有同类型客户端会让自动配置退让。[自动配置规则](index.md#自动配置如何退让)

## 读写对象存储

以下代码在有 OIDC 工作负载身份的普通 Java 任务中，使用 V4 签名下载对象。`OSS_REGION` 填写 Bucket 所在地域，例如 `cn-hangzhou`，`OSS_ENDPOINT` 填写该资源对应的访问端点。`objectKey` 为桶内键，`output` 为调用方持有的输出流。

```java
import com.aliyun.oss.common.comm.SignVersion;
import com.wind.integration.alibaba.credentials.AlibabaCloudCredentialsFactory;
import com.wind.integration.oss.alibaba.AlibabaCloudOssClient;

var credential = AlibabaCloudCredentialsFactory.oidcRoleArn();
var config = AlibabaCloudOssClient.getDefaultClientConfiguration();
config.setSignatureVersion(SignVersion.V4);

try (var oss = AlibabaCloudOssClient.withCredential(
        credential, System.getenv("OSS_ENDPOINT"), System.getenv("OSS_REGION"), config);
     var data = oss.downloadFile(System.getenv("OSS_BUCKET"), objectKey)) {
    data.transferTo(output);
}
```

默认 OSS 连接配置的最大连接数为 256，每次调用 `getDefaultClientConfiguration()` 返回新配置对象。长生命周期服务复用客户端，每次下载后关闭数据流，退出时关闭客户端释放连接池。Spring 创建的客户端由容器关闭，共享凭据继续归应用持有。V4 需要签名版本与地域，显式传入 region 可覆盖 SDK 无法从 endpoint 识别地域的情况。

其他操作也复用同一客户端，由调用方提供 Bucket 和原始对象键：

| 要做什么 | 调用与结果 |
| --- | --- |
| 管理存储桶 | `createBucket` 先检查桶是否存在，再决定是否创建；`deleteBucket` 删除指定桶，`isBucketExists` 查询桶是否存在。桶管理通过客户端调用。 |
| 上传对象 | `uploadFile` 向指定 key 覆盖写入，随后读取元数据并返回 `WindOssFile`。已通过内容检测确定媒体类型时，调用 `uploadFile(bucket, key, inputStream, contentType, metadata)`（或桶模板对应四参重载）写入标准 HTTP `Content-Type`，`contentType` 不能为空白；`metadata` 仅传递用户自定义元数据。未实现显式 `contentType` 的自定义客户端会抛出 `UnsupportedOperationException`，不会静默退回按文件名推断。[服务端上传类型校验](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/web-server.md#校验上传文件类型与后缀) |
| 下载或删除对象 | `downloadFile` 返回需关闭的输入流；`deleteFile` 删除指定 key。 |
| 按前缀列举 | `listFiles(bucket, prefix, maxKeys)` 返回一页对象键，不自动翻页，也不返回续页 Token。`maxKeys` 按原值传给 SDK，允许范围由 OSS 服务决定，不能用重复的同参调用遍历下一页。 |
| 复制对象 | `copyFile(bucket, objectKey, destBucket)` 在目标桶保留同名 key；四参数重载可另给 `destKey`。复制后源对象仍保留。 |
| 读取对象信息 | `statFile` 返回统一的 `WindOssFile`。公共接口没有对象是否存在的布尔方法；`isBucketExists` 仅检查桶。 |
| 读取原生元数据 | `getFileMetadata` 在阿里云实现中返回 SDK 的 `com.aliyun.oss.model.ObjectMetadata`，不是用户元数据 Map；需要跨供应商调用时优先使用 `statFile` 的结果。 |

`BucketOperationsTemplate` 将上述对象操作的源 Bucket 固定，调用时省略该桶名；复制时仍需指定目标桶。模板不创建存储桶，也不管理客户端的关闭。

`statFile` 返回的 `key` 和 `name` 都是完整对象键，`metadata` 是用户元数据；`size`、`contentType`、`eTag` 等来自 OSS 响应。`hash` 只是响应中的 Content-MD5，可能为空，适配器不会自行计算；`lastModified` 按应用运行时的系统时区转换。当前适配器不填充 `originalName` 和 `gmtCreate`，不能把它们作为已取得的原始文件名与创建时间。

上传后的元数据读取失败时，对象可能已写入，先确认对象状态再决定是否重传。对象读取失败也不能一概解释为不存在，应按异常类型和服务端错误区分对象缺失、权限不足及连接故障；SDK 异常不会全部转换为 `WindOSSException`。

`getFileUrl` 与 `getFileInternalUrl` 按标准 OSS 域名规则拼接 HTTPS 地址，对原始对象键编码并保留路径斜杠。地址不含预签名授权，私有对象仍需处理访问授权。CNAME、CDN、自定义域名或端口的访问地址不能靠这两个方法推导，应由应用按实际地址规则生成。[OSS 适配器](../../../wind-alibabacloud/oss/src/main/java/com/wind/integration/oss/alibaba/AlibabaCloudOssClient.java)

## 同一个产品使用多个账号、地域或资源

同一身份、同一 endpoint 和签名地域下的多个 Bucket 可以复用一个 OSS 客户端。每次调用传入桶名，或为各桶创建一个模板。跨身份或跨地域时显式创建多个客户端，并在消费端指定目标。

下面以两组独立 AK、两个地域和两个 Bucket 为例。所有 `app.*` 属性都是示例应用自行定义的前缀。将配置类放入应用扫描范围，按实际账号替换环境变量。这个场景省略 `wind.oss.default-bucket-name`，每个 Bucket 都由下面的 Bean 明确绑定。

~~~properties
app.archive.access-key=${ARCHIVE_ACCESS_KEY_ID}
app.archive.secret-key=${ARCHIVE_ACCESS_KEY_SECRET}
app.archive.endpoint=${ARCHIVE_OSS_ENDPOINT}
app.archive.region=${ARCHIVE_OSS_REGION}
app.archive.bucket=${ARCHIVE_OSS_BUCKET}

app.reports.access-key=${REPORTS_ACCESS_KEY_ID}
app.reports.secret-key=${REPORTS_ACCESS_KEY_SECRET}
app.reports.endpoint=${REPORTS_OSS_ENDPOINT}
app.reports.region=${REPORTS_OSS_REGION}
app.reports.bucket=${REPORTS_OSS_BUCKET}
~~~

~~~java
import com.aliyun.credentials.Client;
import com.aliyun.oss.common.comm.SignVersion;
import com.wind.integration.alibaba.credentials.AlibabaCloudCredentialsFactory;
import com.wind.integration.oss.BucketOperationsTemplate;
import com.wind.integration.oss.DefaultBucketOperationsTemplate;
import com.wind.integration.oss.WindOssClient;
import com.wind.integration.oss.alibaba.AlibabaCloudOssClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class MultipleOssConfiguration {
    @Bean("archiveCredential")
    Client archiveCredential(@Value("${app.archive.access-key}") String ak,
                             @Value("${app.archive.secret-key}") String sk) {
        return AlibabaCloudCredentialsFactory.accessKey(ak, sk);
    }

    @Bean("reportsCredential")
    Client reportsCredential(@Value("${app.reports.access-key}") String ak,
                             @Value("${app.reports.secret-key}") String sk) {
        return AlibabaCloudCredentialsFactory.accessKey(ak, sk);
    }

    @Bean(name = "archiveOss", destroyMethod = "close")
    AlibabaCloudOssClient archiveOss(@Qualifier("archiveCredential") Client credential,
                                    @Value("${app.archive.endpoint}") String endpoint,
                                    @Value("${app.archive.region}") String region) {
        var connection = AlibabaCloudOssClient.getDefaultClientConfiguration();
        connection.setSignatureVersion(SignVersion.V4);
        return AlibabaCloudOssClient.withCredential(credential, endpoint, region, connection);
    }

    @Bean(name = "reportsOss", destroyMethod = "close")
    AlibabaCloudOssClient reportsOss(@Qualifier("reportsCredential") Client credential,
                                    @Value("${app.reports.endpoint}") String endpoint,
                                    @Value("${app.reports.region}") String region) {
        var connection = AlibabaCloudOssClient.getDefaultClientConfiguration();
        connection.setSignatureVersion(SignVersion.V4);
        return AlibabaCloudOssClient.withCredential(credential, endpoint, region, connection);
    }

    @Bean("archiveBucket")
    BucketOperationsTemplate archiveBucket(@Qualifier("archiveOss") WindOssClient client,
                                            @Value("${app.archive.bucket}") String bucket) {
        return new DefaultBucketOperationsTemplate(client, bucket);
    }

    @Bean("reportsBucket")
    BucketOperationsTemplate reportsBucket(@Qualifier("reportsOss") WindOssClient client,
                                            @Value("${app.reports.bucket}") String bucket) {
        return new DefaultBucketOperationsTemplate(client, bucket);
    }
}
~~~

业务类用 `@Qualifier("archiveBucket") BucketOperationsTemplate archive` 或 `@Qualifier("reportsBucket") BucketOperationsTemplate reports` 注入所需模板。若两个桶共用身份，可把第二个客户端的 credential 参数改为 `@Qualifier("archiveCredential")` 并删除第二个凭据 Bean。若 endpoint 和签名地域也相同，两个模板直接共用一个 OSS Bean 即可。

邮件发送器和 KMS 客户端的多实例装配见各产品页。新增 OSS Bean 前检查默认客户端消费者，并按具体名称注入。[自动配置规则](index.md#自动配置如何退让)
