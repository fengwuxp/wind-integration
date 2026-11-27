# Wind Integration 开发者 Wiki

Wind Integration 为后端应用提供共享业务模型、计算组件，以及存储、密钥和消息等外部系统的接口与适配器。接入条件取决于选用的能力：金额运算和流程路径计算可以在普通 Java 代码中完成；指标查询需要业务数据源；访问云服务还需要所选供应商的客户端、身份和资源。当前文档对应 4.1 分支，使用 JDK 25。[项目首页](../README.md) · [开始选模块](getting-started/existing-project.md)

<a id="能力如何进入应用"></a>

## 先确定需要哪一类能力

| 需要完成的工作 | 接入条件 | 从哪里开始 |
| --- | --- | --- |
| 表达金额、计算流程路径、定义或求值指标 | 引入所需 Java 模块。金额运算和路径计算不需要云账号；执行指标查询时由应用提供事实映射和数据源，保存流程与快照时还需应用的存储及事务 | [共享能力接入](getting-started/existing-project.md#直接使用共享能力) |
| 让业务通过统一接口读写对象、使用密钥或发送消息 | 引入公共 API，并由应用传入具体实现。已有供应商 SDK 可以继续直接使用；需要统一调用契约时再适配 | [公共接口与实现装配](guides/common-apis.md) |
| 使用本仓库已有的供应商适配 | 先确认实际服务与支持范围，再提供其身份、端点及资源。普通 Java 显式创建客户端，Spring 应用可使用该供应商的装配方式 | [当前供应商与构件](reference/modules.md#供应商实现与-spring-装配) |

公共 API 定义业务能调用的操作，供应商模块将调用转换为具体服务请求，Starter 再把配置和客户端接入 Spring 容器。选用金额或流程模块不会要求应用引入阿里云依赖；只有已经选择阿里云产品的应用，才进入其认证及产品指南。

## 按任务阅读

| 要完成的任务 | 文档 |
| --- | --- |
| 管理依赖，确定直接使用组件还是装配外部客户端 | [接入已有应用](getting-started/existing-project.md) |
| 用金额及币种表示值，查各共享模块的运行条件 | [共享业务模型与计算](reference/modules.md#共享业务模型与计算) |
| 定义指标、映射业务字段、查询并计算结果 | [指标指南](guides/metrics.md) |
| 按业务条件计算审批参与路径 | [流程设计与接入](guides/workflow.md) |
| 统一存储、密钥或消息调用，接入已有 SDK | [公共接口](guides/common-apis.md) |
| 已选择阿里云 OSS、KMS 或 DirectMail | [统一认证与产品选择](guides/alibabacloud/index.md) |
| 向钉钉群发送机器人通知 | [钉钉群机器人](guides/alibabacloud/dingtalk.md) |
| 使用业务锁、事务回调、模板消息或共享序号 | [基础设施组件](guides/infrastructure.md) |
| 在数据库查询中应用可信访问范围 | [MyBatis-Flex 扩展](guides/mybatis-flex.md) · [数据隔离](guides/data-isolation.md) |
| 查 Maven 坐标或从源码构建验证 | [模块参考](reference/modules.md) · [开发与验证](contributing.md) |

## 三个项目如何组合

| 项目 | 负责的内容 | 开发者入口 |
| --- | --- | --- |
| Middleware | 服务启动与 HTTP 通用处理、配置加载、Trace、i18n、日志、通用类型及 Nacos、Sentinel、RocketMQ、ElasticJob 适配 | 仓库内 `docs/README.md`，跨项目分工见 `docs/reference/wind-projects.md` |
| Security | 用户认证、JWT、验证码、MFA、权限和访问控制契约 | 仓库内 `docs/README.md` |
| Integration | 外部系统接入、基础设施、数据隔离，以及指标、流程、金额、Office 和 IM 等共享应用能力 | 本 Wiki |

三个项目的源码与文档入口分别位于对应仓库。[Wind Middleware](https://github.com/fengwuxp/wind-middleware) · [Wind Security](https://github.com/fengwuxp/wind-security) · [Wind Integration](https://github.com/fengwuxp/wind-integration)

Integration 根 POM 继承 Middleware 的构建与依赖约定，并导入 Security BOM 管理版本。运行依赖随所选模块确定，例如 IM 引入 Security 认证组件。BOM 版本管理和应用实际加载的 JAR 需分别核对。[根 POM](../pom.xml) · [IM 依赖](../wind-im/pom.xml)

### 配置中心和托管凭据

Middleware 负责读取配置及执行 `@{CRE('orders-db', 'password')}` 表达式，`WindCredentialsProvider` 接口也归 Middleware。Integration 的 `DefaultKmsCredentialsProvider` 通过 KMS 实现读取托管凭据。配置中心的 Group、Data ID 和共享规则查 Middleware 的 `docs/guides/nacos-config.md`，KMS 的访问身份、默认 SPI 和端点查本项目指南。用于获取 KMS 凭据的初始身份应由运行环境独立提供，避免用尚未取得的凭据初始化同一个 KMS 客户端。[KMS 接入](guides/alibabacloud/kms.md#使用-kms-加解密和读取托管凭据)

### 验证码和消息投递

Security 决定验证码的生成、存储、有效期、验证次数和校验结果。应用把需要投递的内容交给 Integration 的消息发送器，并选择渠道、收件人和发送身份。渠道接受请求和用户收到通知是不同阶段，应用按所需送达保证保存发送记录和处理结果。[消息接口](guides/common-apis.md#调用与实现装配) · [已有渠道实现](reference/modules.md#供应商实现与-spring-装配)

### 权限判断和 SQL 隔离

Security 和业务域确定可信主体及其允许访问的资源范围。Integration 的上下文和 MyBatis 扩展把这个范围应用到查询条件与字段填充。应用需在请求或任务入口建立范围，在退出时恢复上下文，并验证其 SQL、Mapper 和缓存路径都进入预期约束。[数据隔离接入](guides/data-isolation.md#最小接入)

## 语雀主题与当前文档

语雀知识库按整个 Wind 技术栈组织内容。本 Wiki 按当前 POM 与实现整理接入方式。早期文中的仓库名、坐标及示例类型需要结合对应版本核对。

| 资料 | 当前维护位置 |
| --- | --- |
| [框架介绍](https://www.yuque.com/suiyuerufeng-akjad/wind/uo9kf5s1277vi3cg)、[Features](https://www.yuque.com/suiyuerufeng-akjad/wind/frg18n25vz07swqu) | 三项目分工见本页，Integration 构件见模块参考 |
| [Quick Start](https://www.yuque.com/suiyuerufeng-akjad/wind/wua5a6g571qpmk9m) | 应用生成和启动由 Middleware 维护，已有应用接入 Integration 见本 Wiki |
| [配置中心](https://www.yuque.com/suiyuerufeng-akjad/wind/lb2kacr9ch1l70td) | Middleware 的配置加载文档；KMS 提供者见本项目基础设施指南 |
| [Wind-Tracer](https://www.yuque.com/suiyuerufeng-akjad/wind/mrzvfd5pz4e8fgd3) | Middleware 的 `docs/guides/request-tracing.md` |
| [SpringBoot 国际化](https://www.yuque.com/suiyuerufeng-akjad/wind/vzoygfi6ehphzhvh) | Middleware 的 `docs/guides/i18n.md` |

语雀的 Quick Start 和配置中心旧例中出现过 `com.wind.configcenter`、`com.wind.configcenter.core` 两种 Nacos groupId。当前 Middleware 的入门文档使用 `com.wind.middleware`。依赖声明以所选源码版本的 POM 为准，Integration 的供应商配置也应使用本项目文档给出的当前前缀。
