# 模块参考

下表列出当前 Maven reactor 中供应用使用的 JAR。它们的 `groupId` 均为 `com.wind.integration`。在应用的 `dependencyManagement` 中导入 `wind-integration-dependencies` BOM 后，可以按表中实际的 `artifactId` 声明依赖并省略版本。本仓库当前开发版本为 `4.1.0-SNAPSHOT`。[版本清单](../../dependencies/pom.xml) · [根 POM](../../pom.xml)

<a id="存储密钥和消息"></a>

## 公共接口

在业务模块声明需要的 API，再由应用传入或装配实现。API 约定调用形态，外部服务的身份和连接要求由实现确定。[接口与装配关系](../guides/common-apis.md)

| artifactId | 使用条件 |
| --- | --- |
| [wind-oss-api](../../abstractions/oss/pom.xml) | 通过统一接口上传、读取和管理对象。应用提供所选实现的客户端 |
| [wind-kms-api](../../abstractions/kms/pom.xml) | 对业务数据加解密，或按名称读取托管凭据。版本选择取决于服务和凭据类型。应用直接提供客户端，或按需要登记 SPI |
| [wind-message-api](../../abstractions/message/pom.xml) | 使用邮件等消息模型、模板和发送契约。发送器由应用选择 |

## 供应商实现与 Spring 装配

以下构件只在应用选择对应服务时引入。普通 Java 显式创建客户端；Spring 装配依赖各产品提供的条件，添加一个公共 API 不会自动加载所有实现。当前没有 MinIO、Amazon S3 或通用 SMTP 适配器，应用可使用自己的 SDK 或实现公共契约。

| artifactId | 使用条件与装配方式 |
| --- | --- |
| [wind-alibabacloud-credentials](../guides/alibabacloud/index.md) | 已选择阿里云身份来源时创建凭据客户端，供一个或多个产品 SDK 使用 |
| [wind-oss-alibabacloud](../../wind-alibabacloud/oss/pom.xml) | 使用阿里云 OSS；配置其身份、endpoint 和目标 Bucket |
| [wind-kms-alibabacloud](../../wind-alibabacloud/kms/pom.xml) | 使用阿里云 KMS 加解密或读取凭据，包含默认 KMS Provider 的 SPI 登记 |
| [wind-message-emial-albabacloud](../../wind-alibabacloud/email/pom.xml) | 通过 DirectMail 发送邮件，需配置阿里云身份、邮件 endpoint 和发件账号。坐标保留现有拼写 |
| [wind-message-dingtalk](../../wind-alibabacloud/dingtalk/pom.xml) | 向钉钉群发送机器人消息，使用目标群的 token 与加签密钥 |
| [wind-alibabacloud-spring-boot-starter](../../wind-alibabacloud/spring-boot-starter/pom.xml) | 在 Spring 中绑定阿里云身份并装配 OSS、邮件；产品实现是可选依赖，由应用分别添加。KMS 默认 SPI 与钉钉有各自的装配入口 |

选择阿里云后，从[产品总览](../guides/alibabacloud/index.md)确定具体接入步骤。使用其他服务时，按[接入已有 SDK](../guides/common-apis.md#选择供应商或接入已有-sdk)处理。

## 应用基础设施

| artifactId | 在什么情况下使用 |
| --- | --- |
| [wind-integration-core](../../core/pom.xml) | 服务之间共享租户、工作空间隔离模型与上下文，或使用任务、工作流参与者等公共契约。该构件传递引入 `wind-message-api`。 |
| [wind-operator](../../wind-operator/pom.xml) | 构造操作者身份和操作主体类型，匹配当前应用。 |
| [wind-infra-commons](../guides/infrastructure.md) | 按业务键加锁、为回调划定事务、组装模板消息、读取 KMS 凭据，或用 Redis 为多个实例共享分时段序号。 |
| [mybatis-flex-extends](../guides/mybatis-flex.md) | 通过拦截器限制查询范围，通过监听器在插入时填充归属字段。更新和删除由应用校验目标归属。 |

`wind-infra-commons` 使用 Wind Middleware 的 `WindLock`、`TemporalSequenceFactory` 等类型。应用接入 Integration 的 Redisson 适配即可复用这些契约。Spring Boot 服务骨架、请求追踪、配置中心等基础能力由 Middleware 提供。[基础设施模块依赖](../../extends/infra-commons/pom.xml)

<a id="文档指标与业务模型"></a>

## 共享业务模型与计算

输入净化、金额、流程路径和指标的模型及计算组件可在普通 Java 代码中调用。指标取数、流程实例保存以及 IM 运行仍需要各自的应用资源，具体条件如下。

| artifactId | 在什么情况下使用 |
| --- | --- |
| [wind-sanitizer](../guides/sanitizer.md) | 校验不可信文本控制符、前端资源引用与跳转目标，转义 HTML 文本或按白名单策略净化富文本 HTML 片段。 |
| [wind-office-core](../../office/core/pom.xml) | 定义文档任务、状态及格式化契约；使用流程见 [Excel 指南](../guides/excel.md)。 |
| [wind-office-excel](../guides/excel.md) | Excel 与 CSV 读写、导入导出任务、动态列和多 Sheet 渲染。 |
| [wind-metrics](../guides/metrics.md) | 定义指标、生成统计 SQL、计算结果。宿主应用提供事实表映射、查询执行与快照存储。 |
| [wind-money](../../wind-money/pom.xml) | 在内存中表示金额与币种，进行同币种运算和精度转换。涉及资金账户、复式记账、留置冻结与清结算时接入 [Wind Funds · 玉衡](https://github.com/fengwuxp/wind-funds)。 |
| [wind-im](../guides/instant-messaging.md) | 存量维护：接入 `netty-socketio` 聊天会话、消息与路由；新建实时通信与 IM 服务推荐使用 [Wind Socket.IO · 河鼓](https://github.com/fengwuxp/wind-socketio)。 |
| [wind-workflow](../guides/workflow.md) | 根据定义和业务变量解析路径，无需云客户端。应用负责候选人解析、任务推进和实例保存。 |

## 构建与旧工程迁移

`wind-integration` 是根聚合 POM。`wind-integration-abstractions`、`wind-extends`、`wind-office` 和 `wind-alibabacloud` 在 reactor 中聚合子模块。`wind-integration-dependencies` 是 BOM。`wind-integration-tests` 集中验证跨模块用例，POM 中设置了 `maven.deploy.skip=true`。按单个构件及其依赖构建时，可以在仓库根目录运行 `mvn -pl :wind-infra-commons -am package`。[模块声明](../../pom.xml) · [测试模块](../../tests/pom.xml)

4.1 已移出旧父 POM `wind-oss`、`wind-kms` 和 `wind-message`。旧工程若在 `<parent>` 中引用这些坐标，需更新父 POM 或改为导入 BOM，再按实际能力声明 JAR。OSS、KMS 的 API 坐标仍是 `wind-oss-api` 和 `wind-kms-api`。消息类型保留原有的 Java 包名，独立运行时需有 `wind-message-api` JAR。[迁移说明](../../README.md)
