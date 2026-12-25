# Wind Integration · 阁道 开发者 Wiki

Wind Integration 为后端应用提供共享业务模型、计算组件，以及存储、密钥和消息等外部系统的接口与适配器。接入条件取决于选用的能力：金额运算和流程路径计算可以在普通 Java 代码中完成；指标查询需要业务数据源；访问云服务还需要所选供应商的客户端、身份和资源。当前文档对应 4.1 分支，使用 JDK 25。[项目首页](../README.md) · [开始选模块](getting-started/existing-project.md)

<a id="能力如何进入应用"></a>

## 先确定需要哪一类能力

| 需要完成的工作 | 接入条件 | 从哪里开始 |
| --- | --- | --- |
| 校验净化不可信文本／HTML、表达金额、计算流程路径、定义或求值指标 | 引入所需 Java 模块。输入净化、金额运算和路径计算不需要云账号；执行指标查询时由应用提供事实映射和数据源，保存流程与快照时还需应用的存储及事务 | [共享能力接入](getting-started/existing-project.md#直接使用共享能力) |
| 让业务通过统一接口读写对象、使用密钥或发送消息 | 引入公共 API，并由应用传入具体实现。已有供应商 SDK 可以继续直接使用；需要统一调用契约时再适配 | [公共接口与实现装配](guides/common-apis.md) |
| 使用本仓库已有的供应商适配 | 先确认实际服务与支持范围，再提供其身份、端点及资源。普通 Java 显式创建客户端，Spring 应用可使用该供应商的装配方式 | [当前供应商与构件](reference/modules.md#供应商实现与-spring-装配) |

公共 API 定义业务能调用的操作，供应商模块将调用转换为具体服务请求，Starter 再把配置和客户端接入 Spring 容器。选用金额或流程模块不会要求应用引入阿里云依赖；只有已经选择阿里云产品的应用，才进入其认证及产品指南。

## 按任务阅读

| 要完成的任务 | 文档 |
| --- | --- |
| 管理依赖，确定直接使用组件还是装配外部客户端 | [接入已有应用](getting-started/existing-project.md) |
| 校验不可信文本控制符、净化富文本 HTML 片段，或检查前端资源与跳转 URI | [校验与净化不可信文本、HTML 及跳转地址](guides/sanitizer.md) |
| 用金额及币种表示值，查各共享模块的运行条件 | [共享业务模型与计算](reference/modules.md#共享业务模型与计算) |
| 定义指标、映射业务字段、查询并计算结果 | [指标指南](guides/metrics.md) |
| 按业务条件计算审批参与路径 | [流程设计与接入](guides/workflow.md) |
| 读写 Excel、批量导入导出或生成多 Sheet 文档 | [读取、导入与导出 Excel](guides/excel.md) |
| 接入 Socket.IO 聊天会话、消息与跨节点路由 | 新服务推荐 [Wind Socket.IO · 河鼓](https://github.com/fengwuxp/wind-socketio)；存量 `wind-im` 维护见[接入即时消息会话](guides/instant-messaging.md) |
| 统一存储、密钥或消息调用，接入已有 SDK | [公共接口](guides/common-apis.md) |
| 已选择阿里云 OSS、KMS 或 DirectMail | [统一认证与产品选择](guides/alibabacloud/index.md) · [OSS](guides/alibabacloud/oss.md) · [KMS](guides/alibabacloud/kms.md) · [DirectMail](guides/alibabacloud/email.md) |
| 向钉钉群发送机器人通知 | [钉钉群机器人](guides/alibabacloud/dingtalk.md) |
| 使用业务锁、事务回调、模板消息或共享序号 | [基础设施组件](guides/infrastructure.md) |
| 给查询加行级约束，或在插入时填充归属字段 | [MyBatis-Flex 扩展](guides/mybatis-flex.md) · [数据隔离](guides/data-isolation.md) · [插入监听器](guides/mybatis-flex.md#insert-listeners) · [验证与排障](reference/data-isolation-diagnostics.md) |
| 查 Maven 坐标或从源码构建验证 | [模块参考](reference/modules.md) · [开发与验证](contributing.md) |

## Wind 项目如何组合

| 项目 | 负责的内容 | 开发者入口 |
| --- | --- | --- |
| Middleware · 天枢 | 服务启动与 HTTP 通用处理、配置加载、Trace、i18n、日志、通用类型及 Nacos、Sentinel、RocketMQ 适配 | [Wind Middleware · 天枢 开发者 Wiki](https://github.com/fengwuxp/wind-middleware/blob/main/docs/README.md) · [项目全景](https://github.com/fengwuxp/wind-middleware/blob/main/docs/reference/wind-projects.md) |
| Security · 天关 | 用户认证、JWT、验证码、MFA、权限和访问控制契约 | [Wind Security · 天关 开发者 Wiki](https://github.com/fengwuxp/wind-security/blob/main/docs/README.md) |
| Integration · 阁道 | 外部系统接入、基础设施、数据隔离，以及输入净化、指标、流程、金额、Office 和存量 IM 等共享应用能力 | 本 Wiki |
| Job · 璇玑 / Funds · 玉衡 / Socket.IO · 河鼓 / Payment · 市楼 | 无注册中心分布式调度、嵌入式账户与复式记账、Socket.IO v5 实时通信与支付渠道插件 | [代际选型与各自入口](https://github.com/fengwuxp/wind-middleware/blob/main/docs/reference/wind-projects.md#代际演进与选型路标) |

各项目的源码与文档入口分别位于对应仓库：[Wind Middleware · 天枢](https://github.com/fengwuxp/wind-middleware) · [Wind Security · 天关](https://github.com/fengwuxp/wind-security) · [Wind Integration · 阁道](https://github.com/fengwuxp/wind-integration) · [Wind Job · 璇玑](https://github.com/fengwuxp/wind-job) · [Wind Funds · 玉衡](https://github.com/fengwuxp/wind-funds) · [Wind Socket.IO · 河鼓](https://github.com/fengwuxp/wind-socketio) · [Wind Payment Plugin · 市楼](https://github.com/fengwuxp/wind-payment-plugin)。

Integration 根 POM 继承 Middleware 的构建与依赖约定，并导入 Security BOM 管理版本。运行依赖随所选模块确定，例如 IM 引入 Security 认证组件。BOM 版本管理和应用实际加载的 JAR 需分别核对。[根 POM](../pom.xml) · [IM 依赖](../wind-im/pom.xml)

### 配置中心和托管凭据

Middleware 负责读取配置及执行 `@{CRE('orders-db', 'password')}` 表达式，`WindCredentialsProvider` 接口也归 Middleware。Integration 的 `DefaultKmsCredentialsProvider` 通过 KMS 实现读取托管凭据。配置中心的 Group、Data ID 和共享规则查 Middleware 的[配置加载指南](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/nacos-config.md)，KMS 的访问身份、默认 SPI 和端点查本项目指南。用于获取 KMS 凭据的初始身份应由运行环境独立提供，避免用尚未取得的凭据初始化同一个 KMS 客户端。[KMS 接入](guides/alibabacloud/kms.md#使用-kms-加解密和读取托管凭据)

### 验证码和消息投递

Security 决定验证码的生成、存储、有效期、验证次数和校验结果。应用把需要投递的内容交给 Integration 的消息发送器，并选择渠道、收件人和发送身份。渠道接受请求和用户收到通知是不同阶段，应用按所需送达保证保存发送记录和处理结果。[消息接口](guides/common-apis.md#调用与实现装配) · [已有渠道实现](reference/modules.md#供应商实现与-spring-装配)

### 权限判断和 SQL 隔离

Security 协助应用确认主体和功能权限，宿主的 IAM 与业务域确定本次可读范围。Integration 的[查询插件](guides/data-isolation.md#最小接入)将可读范围加入 SELECT 条件。应用另行校验写入权限和目标归属，[插入监听器](guides/mybatis-flex.md#insert-listeners)按当前归属填充实体。例如用户可读 A、B 两个工作空间，在 A 创建记录时仍按 A 填充。

应用在请求或任务入口绑定可信上下文，退出时恢复，并在实际 Mapper、SQL 和缓存路径[核对隔离结果](reference/data-isolation-diagnostics.md#接入时验证什么)。

## 服务开发与版本选择

创建与启动服务见 Middleware 的[快速开始](https://github.com/fengwuxp/wind-middleware/blob/main/docs/getting-started/quickstart.md)；请求上下文和消息翻译分别见[请求追踪](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/request-tracing.md)与[国际化](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/i18n.md)。Integration 的能力接入继续按本 Wiki 的模块指南进行。

旧项目若仍使用 `com.wind.configcenter` 或 `com.wind.configcenter.core` 作为 Nacos 构件的 groupId，升级本分支时应改用 `com.wind.middleware`，具体依赖见 Middleware 的[配置加载指南](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/nacos-config.md)。依赖声明以所选源码版本的 POM 为准，Integration 的供应商配置使用对应版本指南中的前缀。
