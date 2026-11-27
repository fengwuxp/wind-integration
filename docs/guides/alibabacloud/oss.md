# 阿里云 OSS 对象存储

OSS 访问由身份、endpoint、签名地域及 Bucket/object key 共同确定。`WindOssClient` 提供对象操作，`BucketOperationsTemplate` 将固定 Bucket 绑定到一个客户端。身份选择与共享规则见[认证与鉴权](index.md)。

## Spring Boot 装配

在启动模块引入 `wind-alibabacloud-spring-boot-starter` 和 `wind-oss-alibabacloud`，按认证文档配置公共或产品独立身份，再设置 OSS endpoint。需要默认桶模板时提供桶名。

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

`uploadFile` 向指定 key 覆盖写入，写入后再次读取元数据并返回 `WindOssFile`。若读取元数据失败，先确认对象状态再决定是否重传。`listFiles(bucket, prefix, maxKeys)` 返回一页对象键。`getFileUrl` 生成的对象地址没有预签名授权，私有对象需另外处理访问授权。使用自定义域名时提供实际 endpoint，内网地址转换只处理 `aliyuncs.com` 的域名规则。[OSS 适配器](../../../wind-alibabacloud/oss/src/main/java/com/wind/integration/oss/alibaba/AlibabaCloudOssClient.java)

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
