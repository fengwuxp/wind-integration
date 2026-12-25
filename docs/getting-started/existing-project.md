# 在已有应用中接入 Integration

已有应用可以单独使用 Integration 的一个模块。先判断本次需要的是库内计算，还是访问外部系统，再选择依赖及装配方式。本文先说明通用步骤，最后给出选择阿里云 OSS 后的完整读取流程。新建服务与 HTTP 入口见 Wind Middleware 的 [Quick Start](https://github.com/fengwuxp/wind-middleware/blob/main/docs/getting-started/quickstart.md)。

## 选择接入方式

| 应用的情况 | 需要准备什么 | 后续步骤 |
| --- | --- | --- |
| 需要输入净化、金额运算、流程路径或指标计算 | 业务输入和相应 Java 模块；指标取数另需事实映射及数据源，流程实例由应用保存 | [直接使用共享能力](#直接使用共享能力) |
| 已经有存储、邮件等 SDK 或服务客户端 | 可以保留现有调用；需要跨实现统一接口时，由应用实现对应公共 API | [接入已有外部客户端](#接入已有外部客户端) |
| 已确定使用阿里云 OSS | 可读取的 Bucket、测试对象、endpoint，以及有相应权限的身份 | [选择阿里云 OSS 的应用](#选择阿里云-oss-的应用) |

<a id="版本与依赖"></a>

## 版本与依赖管理

当前分支使用 JDK 25 和 `4.1.0-SNAPSHOT`。先运行 `mvn -version` 确认 Java 版本，Maven 仓库应能解析同一版本线的 Wind 构件。应用沿用自己的 Maven settings。Integration 的依赖管理还引用 Middleware 和 Security 的版本约束。[本仓库版本与依赖](../../pom.xml)

保留应用已有父 POM，在 `dependencyManagement` 中导入 Integration BOM。BOM 只管理版本，下面按任务选择的 `dependencies` 才决定实际加载哪些模块。

~~~xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>com.wind.integration</groupId>
            <artifactId>wind-integration-dependencies</artifactId>
            <version>4.1.0-SNAPSHOT</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
~~~

## 直接使用共享能力

普通 Java 应用可直接调用金额、流程路径和指标计算组件，无需启动 Spring 容器或配置云身份。例如，需要表示金额并做同币种运算时，在使用它的模块添加：

~~~xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-money</artifactId>
</dependency>
~~~

`new Money(100, CurrencyIsoCode.CNY)` 表示人民币 1 元，其中金额按最小货币单位保存。`Money` 位于 `com.wind.transaction.core`，`CurrencyIsoCode` 位于 `com.wind.transaction.core.enums`。业务输入、舍入规则及交易状态由应用确定。[金额类型](../../wind-money/src/main/java/com/wind/transaction/core/Money.java)

其他共享能力也按所需模块引入。运行条件有所不同：输入净化组件直接校验文本控制符、净化 HTML 片段或检查前端资源与跳转地址；流程解析器接收定义和业务变量，返回节点路径，后续待办与审批结果由应用驱动并保存；指标组件可以校验定义、编译 SQL 和计算结果，执行真实查询时还要接入业务表及数据源。继续阅读[输入净化指南](../guides/sanitizer.md)、[流程指南](../guides/workflow.md)或[指标指南](../guides/metrics.md)，无需先完成下面的 OSS 接入。

## 接入已有外部客户端

应用已有供应商 SDK 时，可以继续使用它。如果希望业务代码只依赖统一的存储、密钥或消息契约，再引入 `wind-oss-api`、`wind-kms-api` 或 `wind-message-api`，并将现有 SDK 适配为这些接口。普通 Java 通过构造器传入实现；Spring 应用自行注册相应 Bean。[接口与实现的分工](../guides/common-apis.md)

当前仓库提供阿里云 OSS、KMS、DirectMail 和钉钉机器人适配，没有现成的 MinIO、Amazon S3 或通用 SMTP 实现。使用这些服务时，保留自己的客户端或补充适配器，身份及连接配置按实际服务确定。只有选择阿里云适配时，才使用 `wind.alibaba.credentials.*` 等属性；钉钉使用群机器人的 token 和加签密钥。

## 选择阿里云 OSS 的应用

本节适用于已有 Spring Boot 应用，且目标对象确实存储在阿里云 OSS 的情况。准备好 endpoint、Bucket 和一个已存在的测试对象，并为应用身份授予读取该对象元数据的权限。业务模块通过 `WindOssClient` 读取对象，启动模块选择阿里云实现。

### 添加实现与装配依赖

下列三个依赖均由前面的 BOM 管理版本。多模块工程把 `wind-oss-api` 放入业务模块，把实现与 Starter 放入启动模块。

~~~xml
<dependencies>
    <dependency>
        <groupId>com.wind.integration</groupId>
        <artifactId>wind-oss-api</artifactId>
    </dependency>
    <dependency>
        <groupId>com.wind.integration</groupId>
        <artifactId>wind-oss-alibabacloud</artifactId>
    </dependency>
    <dependency>
        <groupId>com.wind.integration</groupId>
        <artifactId>wind-alibabacloud-spring-boot-starter</artifactId>
    </dependency>
</dependencies>
~~~

### 配置访问身份和目标服务

下面的 `application.properties` 示例适用于由 Starter 创建默认 `WindOssClient` 且 OSS 使用共享身份的应用。示例变量由启动环境提供，所用身份需要有读取目标 Bucket 中对象元数据的权限。

~~~properties
wind.alibaba.credentials.type=access_key
wind.alibaba.credentials.access-key=${CLOUD_ACCESS_KEY_ID}
wind.alibaba.credentials.secret-key=${CLOUD_ACCESS_KEY_SECRET}
wind.oss.alibaba.endpoint=${OSS_ENDPOINT}
app.documents.bucket=${OSS_BUCKET}
~~~

Starter 检测到 OSS 适配器和 SDK、容器中缺少 `WindOssClient` 时创建默认客户端。要从产品独立身份切回共享身份，请从所有生效配置来源移除 `wind.oss.alibaba.*` 下的认证字段，只保留产品端点 `endpoint`，再重新装配客户端。空白认证字段、凭据超时或显式的 `disable-imdsv1=false` 都会让 Starter 选择产品身份，缺失字段不会从共享身份补齐。

`app.documents.bucket` 是本示例的业务属性。业务在每次调用时传入自己的 Bucket。配置 `wind.oss.default-bucket-name` 后也可注入绑定默认桶的 `BucketOperationsTemplate`。

已完成 ACK RRSA、ServiceAccount Token 挂载和 RAM 信任配置时，可将示例中的三项全局静态凭据配置替换为 `wind.alibaba.credentials.type=oidc_role_arn`，保留 OSS 端点和 Bucket。切换全局身份也会影响其他共用该身份的产品。相关字段和运行条件见[凭据配置](../guides/alibabacloud/index.md)。

### 发起第一次只读调用

将下面的类放到已有应用的组件扫描范围内。它复用容器管理的客户端，由现有业务入口调用 `describe`。

~~~java
import com.wind.integration.oss.WindOssClient;
import com.wind.integration.oss.model.WindOssFile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DocumentStorage {
    private final WindOssClient oss;
    private final String bucket;

    public DocumentStorage(WindOssClient oss,
                           @Value("${app.documents.bucket}") String bucket) {
        this.oss = oss;
        this.bucket = bucket;
    }

    public WindOssFile describe(String objectKey) {
        return oss.statFile(bucket, objectKey);
    }
}
~~~

用目标环境中已知存在的测试对象键调用 `describe`，核对返回的元数据是否对应这个对象。抛异常时依次核对对象键、Bucket、凭据来源、endpoint、资源权限和服务端请求 ID。构造客户端成功证明本地装配完成，第一次请求才能验证实际服务访问。业务接口还应检查当前调用者有权读取这个对象。

切换到共享身份时，如果新旧账号都有读取权限，仅靠一次 `describe` 成功无法分辨所用身份。按[自动装配条件](../guides/alibabacloud/index.md#自动配置如何退让)核对实际注入的客户端，确认 `windAlibabaCloudOssProperties` 的 `hasCredentials()` 为 `false`，并检查选用的共享凭据 Bean。排查时不要输出凭据内容。

需要上传下载时，沿用同一客户端。下载返回的流由每次调用关闭，长生命周期客户端由容器在退出时关闭。普通 Java 应用自行创建并释放客户端，见云产品指南。[上传下载及资源管理](../guides/alibabacloud/oss.md#读写对象存储)

<a id="常见接入问题"></a>

### OSS 接入排查

| 现象 | 定位方式 |
| --- | --- |
| 找不到 `WindOssClient` Bean | 检查启动模块是否同时带有阿里云实现 JAR、Starter 和 OSS SDK，是否排除了自动配置 |
| 启动时提示凭据字段缺失 | 检查全局和 `wind.oss.alibaba` 产品级配置。产品级出现认证字段后，会按该组身份校验完整性 |
| endpoint 已填却没有 Bucket 模板 | `BucketOperationsTemplate` 还需要非空白的 `wind.oss.default-bucket-name`，使用 `WindOssClient` 时可直接传 Bucket |
| 编译成功却报类或方法不存在 | 核对运行时依赖树中的 Wind 版本、供应商 SDK 和重复 JAR |

其他产品按各自条件接入：DirectMail 还需要发件账号 Supplier；KMS 默认 SPI 在启动早期独立取得身份；钉钉通过群机器人配置发送消息。[产品选择](../guides/alibabacloud/index.md) · [模块坐标](../reference/modules.md)

组件验证方法见[开发与验证](../contributing.md)。选择外部服务的应用还需在目标环境确认身份、网络、资源权限及实际调用结果。
