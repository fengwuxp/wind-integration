# 数据隔离接入验证与排障

完成[数据隔离装配](../guides/data-isolation.md)后，在实际 Mapper、SqlSessionFactory 和业务入口验证以下行为。

[接入验证](#接入时验证什么) · [诊断日志](#诊断日志) · [常见问题](#常见问题) · [构建与测试](#构建与测试)

<a id="verification"></a>
## 接入验证与排障

### 接入时验证什么

每种受控资源上线前，核对它的实体、所属 SqlSessionFactory 和业务查询入口，在该工厂确认插件和规则已生效。用两个租户、两个工作空间的数据验证可见结果，并按[读写配合、缓存与性能](../guides/data-isolation.md#读写配合缓存与性能)核验实际工厂的缓存配置和授权变更后的读取结果。完整迁移租户隔离到 Wind 时确认原生 TenantFactory 未启用；保留 Flex 租户时，Wind 显式配置其他维度，并分别验证手写 SQL 和写入边界。生成 SQL 与 XML/注解 SQL 都应覆盖，不能只检查 Bean 或正常列表。

| 验证场景 | 预期结果 |
| --- | --- |
| 同一范围查询列表、详情、计数、聚合、分页、导出 | 返回记录、总数与统计使用相同边界；越界 ID 不可见 |
| 普通实体仅有 tenantId 字段或 Flex 租户注解 | 补显式 Wind 规则后，生成与手写 SQL 均隔离 |
| 同一租户内的用户甲、乙各有一条记录 | 只配租户时 `strict` 和 `validate` 可通过。追加用户字段规则后，甲的列表、分页总数和按 ID 读取只能命中甲，忽略租户也不移除普通用户字段规则 |
| 实体已经匹配租户规则，还要求独立策略覆盖 | 对每个实际工厂调用 `interceptor.validate(configuration, requiredStrategy, requiredEntities...)`。漏装策略、传入同类另一实例、缺少 BaseMapper 或任一实体未匹配该实例均应在启动时失败。校验期间不读取请求范围和分组 |
| 受 DATA 保护的实体已匹配租户规则，但当前主体没有适用授权 | 数据源须同时装配 DATA 分组。列表空、计数为 0、按 ID 读取无结果且对象校验拒绝。单次 `addCondition` 生效不能证明常规查询已受控 |
| 必要范围未准备、来源异常或输入非法 | 拒绝查询，即使存在恒真分支也一样 |
| 运营账号切换全部、指定、无权与属性缺失 | 在旧接口折叠为空集合前区分来源。缺少必要身份时拒绝。单独核对平台租户 `0` 的可见性 |
| 已登记实体的分组列表为空 | [空列表](../guides/data-isolation.md#完整字段分组)为 `FALSE`。受管单表明细返回零行。无分组的 `COUNT(*)` 返回一行，值为 `0`。其他聚合按原 SQL 计算，按租户分组计数时返回零行 |
| 分组列表包含空组 | `group.isUnrestricted()` 为真时，`ConditionGroup.anyOf(context, allowedProperties, groups)` 仍校验全部分组。策略随后省略恒真谓词，原业务条件、基础规则和其他策略继续生效 |
| 分别省略默认规则使用的上下文值 | 租户、工作空间或环境为 null 时对应范围为空。未绑定且未继承 `TEST_DATA` 时只匹配正式数据。外层为 `true` 时，内层仅切换工作空间仍只匹配测试数据 |
| 多个合法完整分支 | 保留分支内部的字段/关系配对和 AND，分支间按已裁决语义组合；基础边界与原业务条件继续 AND |
| 本次查询附加条件、分组组合及补集 | 与原读取范围取交，计数与分页一致；重复附加取 AND，`not()` 将 FALSE/UNKNOWN 视为未命中后取补集 |
| 单个/多个目标租户、嵌套上下文、异常退出、线程复用 | 只返回获准范围，退出后恢复，不残留前次身份 |
| 忽略一个或多个内置维度 | 只移除对应字段条件，普通字段和权限策略仍生效；退出后恢复 |
| 两个获准租户各有相同业务编号，仅其中一个具备成员关系 | 校验内表自身范围和内外表租户相等。正向关联只命中有关系的一条，排除时只保留另一条 |
| 关系排除的依据为空、缺失或不可用 | 确认没有排除项才可保留全部已获准对象。必要事实未知须拒绝，不能让 `NOT EXISTS` 对空子查询恒真 |
| 工单转派、部门移动、新增下级或任职到期 | 在约定的范围重算与缓存策略下反映变化，提交人含义保持不变 |
| 不支持的 SQL、范围供应失败或解析失败 | 查询失败，不回退为无隔离 SQL |
| 停用原生租户过滤后创建、修改或删除记录 | 检查租户字段填充，确认写入机制仍将 UPDATE、DELETE 限制在获准目标内 |
| 批量修改中混入同租户、不同归属的不可写目标 | 业务写入口拒绝整批并核对无变更。查询插件不限制 DML，只有 Flex 租户条件时仍可能命中同租户其他用户的数据 |
| 允许读取 A、B 两个工作空间，当前归属 A | [插入监听器](../guides/mybatis-flex.md#insert-listeners)按 A 填充适用实体。分别核对创建、更新和删除的写授权与目标归属 |

目标数据库上的插件组合、类型处理器、关系时效和查询计划由消费应用验证。字段范围能正确转换成 SQL，不代表主体资格、引用有效性或写操作已经通过授权。

### 诊断日志

排查隔离是否生效、查询为什么被拒绝时，可为下面两个类临时开启 DEBUG：

```yaml
logging:
  level:
    com.wind.mybatis.plugin.DataIsolationQueryInterceptor: DEBUG
    com.wind.mybatis.plugin.SelectIsolationRewriter: DEBUG
```

同一次查询用 `statement`（Mapper 语句 ID）定位；并发请求的关联沿用应用已有的 traceId 日志配置。

| 日志 | 用途 |
| --- | --- |
| `metadata ready` | 确认 Mapper、表、受保护实体数量及是否开启严格模式；元数据建立或刷新时记录 |
| `skipped` / `unchanged` | 区分缓存命中的非隔离查询、没有匹配策略、策略未追加条件 |
| `prepared` | 确认 SQL 文本是否改变（`sqlChanged`）、绑定参数总数及准备耗时；不把参数适配导致的 BoundSql 对象变化算作 SQL 改写 |
| `rejected` | WARN 记录拒绝阶段 `stage`、异常类型 `failureType`、直接原因类型 `causeType` 和抛出位置 `failureSite`。原异常继续向调用方抛出 |

`causeType` 只记录直接原因的全限定类名，无直接原因时为 `none`。排查 `REWRITE` 阶段的解析失败时，`java.util.concurrent.TimeoutException` 表示解析超时，`java.util.concurrent.RejectedExecutionException` 表示解析任务被拒绝。日志不记录异常消息或原因链中的 SQL。

`IsolationSqlDiagnostics.PreparationStage` 定义六个失败阶段，依次为结果映射检查（`RESULT_MAPPING`）、取得 SQL（`BOUND_SQL`）、元数据建立（`METADATA`）、SQL 改写（`REWRITE`）、语句复制（`STATEMENT_COPY`）和缓存键重建（`CACHE_KEY`）。日志仍使用 `DataIsolationQueryInterceptor` 类别。数据库执行异常由原调用链处理。

需要比较改写前后 SQL 时，将拦截器临时调整为 TRACE：

```yaml
logging:
  level:
    com.wind.mybatis.plugin.DataIsolationQueryInterceptor: TRACE
```

`Read isolation SQL` 在同一个日志事件中提供 `statement`、`sqlChanged`、`before` 和 `after`。前后内容来自本次查询已经生成的 BoundSql，不会为了记录日志再次求值动态 SQL、范围供应者或策略。SQL 未改变时复用同一份展示文本。需要逐策略和逐叶的内部诊断时，再将 SelectIsolationRewriter 调整为 TRACE，查看 `Resolving read isolation` 和 `rewritten`。

SQL 展示文本保留查询结构与绑定占位符，隐藏字面量及注释，保留简单反引号表名与列名，其他复杂引号标识符隐藏；含反斜杠转义或无法确定边界的输入保守省略。它用于结构对照，不是可复制执行的原始 SQL。每段输入最多 16,384 个字符，超出后直接省略正文，只报告长度及省略原因；展示输出也受长度限制。无法可靠处理的词法形式会省略正文，不回退输出原文。

INFO 不记录逐次查询；DEBUG 和 WARN 不输出 SQL、参数值、授权集合或异常消息/堆栈。TRACE 同样不展开参数值。隔离改写器会移除含原始 SQL 的词法和语法异常消息，保留执行器拒绝、超时或中断的根因类型。应用层和其他插件的异常日志仍需独立脱敏。新增对照诊断发生运行时异常时舍弃诊断，不改变查询结果，也不覆盖原查询异常。

准备耗时不含数据库执行和 SQL 展示处理；关闭 DEBUG 时不采集该耗时。关闭 TRACE 时不进行诊断词法扫描或展示字符串构建；仅开启 DEBUG 时会比较 SQL 文本以确定 sqlChanged。TRACE 开启后，短 SQL 的展示处理采用现有 JSQLParser 词法能力，不构建完整语法树，也不增加解析执行器或 SQL 日志缓存。

生产排查应限定实例和开启时段，完成后恢复原日志级别。日志文件的异步写入、滚动与保留期限沿应用已有日志配置；异步输出仍有队列、分配和磁盘成本。本组件不新增观测 SPI、采样器或语句白名单，SQL 诊断也不承担权限审计。

每个拦截器用 `Configuration` 弱键缓存最多 32 个重写器。每个重写器的单表计划缓存按 SQL 文本、语句 ID 和参数下标等估算权重，总权重上限为 1,048,576，闲置 30 分钟过期。排查重复解析时，先看 `metadata ready` 是否因 Mapper 数量变化或重写器被淘汰而再次出现，再核对完整 SQL 和原参数数量。不同长度的 IN 列表会产生不同的 SQL，较长的 SQL 会占用更多[缓存权重](../guides/data-isolation.md#读写配合缓存与性能)。

语句 ID 和完整 SQL 命中已登记单表计划且原参数数量匹配时，可以跳过主 SQL 解析，仍须重新求值并验证本次条件。仅无适用策略且无附加条件时记录 `cached-unmanaged-query`，求值后无需追加条件时记录 `no-added-condition`。未登记表、JOIN、子查询、UNION 和 CTE 不走该缓存。

### 常见问题

| 现象或诊断 | 优先检查 |
| --- | --- |
| 查询没有隔离 | 插件是否在实际工厂；表是否有 BaseMapper；实体是否匹配接口或显式规则 |
| `Entity has no isolation strategy or public declaration` | 为实体补隔离策略；确实无需隔离时才声明为公共实体 |
| `Query table has no isolation mapping` | 实际 SQL 是否涉及未登记表或严格模式不支持的 schema 限定名 |
| `Required entity has no protected mapper` | 当前工厂是否登记了该实体的 BaseMapper，是否有适用策略 |
| `Isolation interceptor has not registered the required strategy` | `withOrder(int)` 会返回新实例。将 `FieldDataIsolationStrategy.grouped(groupRules).withOrder(10)` 的返回值同时用于拦截器装配和 `validate` |
| `Required entity is not protected by the specified isolation strategy` | 检查当前工厂的 BaseMapper、实体类型和指定策略的静态匹配范围。其他策略匹配也无法满足这项检查 |
| 明细意外为空或计数为 0 | 核对默认租户、工作空间或环境是否为 null，再查该实体的 `EntityGroupRule` 中的 `groupsSupplier` 是否返回空列表 `List.of()` |
| 没有绑定测试标记却能读到正式数据 | 核对[上下文继承](../guides/data-isolation.md#上下文的生命周期)。默认 `TEST_DATA` 未绑定且没有继承值时取 `false`，非 Boolean 值会被拒绝 |
| 分组没有缩小可见范围 | 检查是否存在 `ConditionGroup.unrestricted()` 等空组。任一恒真分支都会使组间 OR 为真，原业务条件和基础规则仍生效 |
| `Missing isolation scope` | 自定义字段 Supplier 是否返回 null |
| `Missing or unsupported isolation column mapping` | 配置的是 Java 属性还是物理列；属性是否真实持久化 |
| `Isolation scope value type does not match property` | 按实体实际 Java 类型传入基础范围值，包括父类泛型的具体类型。String 工作空间不能传 Long |
| 单字段条件未按预期匹配 | 核对 `field.toCondition(context)` 的列映射和值类型。显式列处理器对应 `Condition.TypedValue`，优先使用当前工厂已登记的实例。分组调用 `group.toCondition(context, allowedProperties)` 时还会检查属性白名单 |
| `Encrypted column cannot be used as SQL isolation property` | 检查属性及父类字段的 `@Column(typeHandler = ...)`。选择可确定性等值匹配的隔离列 |
| `Isolation IN clause exceeds maximum parameter limit` | 单个字段最多 1000 个值。不要截断授权集合，核对上游范围生成方式与数据库参数限制 |
| `Ambiguous isolation rules` | 是否有互不包含的接口规则同时匹配同一维度 |
| `Conflicting isolation mappings for table` | 同工厂同名表的实体与规则是否一致 |
| `Isolation strategy does not support relation queries` | 内表适用策略是否明确实现 resolveRelation |
| `Unsupported isolation relation predicate` | 可信关系是否最多两层，每层是否通过独立 AND 等式关联直接父层；别名、列映射及布尔位置是否受支持；允许 NOT/IS NOT TRUE，不允许 CASE、比较或函数包裹 |
| `Query isolation conditions must be bound via QueryWrapper or FlexConsts.QUERY` | 自定义参数或其子查询携带了 addCondition。把条件附到最终查询对象，直接传 QueryWrapper 或使用 `@Param(FlexConsts.QUERY)` |
| `Query isolation conditions must be attached to the root query` | 检查投影、WHERE、HAVING、UNION、JOIN、ON 和 WITH 中的子查询。将 `addCondition` 附到最终根查询，避免在这些位置复用带条件的对象 |
| `Query isolation condition targets an entity absent from root queries` | addCondition 的精确实体是否在实际物理表叶查询中，实体与实际工厂登记是否一致 |
| `Read isolation supports single-table SELECT only` | 检查 JOIN、子查询和分页。受控原 SQL 的 WHERE 到 EXISTS 之间只允许单表达式括号、AND、OR、IS TRUE、IS NOT FALSE。比较、XOR、CASE 和函数包裹会被拒绝，独立的并列 NOT 条件可以保留 |
| `Cannot parse query` / `Unsupported parameter placement` | 脱敏 SQL、参数映射及实际插件顺序 |
| `RejectedExecutionException` / `TimeoutException` / `InterruptedException` | 共享解析池线程数为 CPU 数与 4 的较大值，队列容量 2048。分别排查池饱和、排队与解析耗时、调用方取消。中断标记保留 |
| `Unsupported SQL comment syntax` | 是否包含可执行、嵌套或歧义注释，以及未引用的 `#`；改用受支持的注释形式 |
| `Unsupported SQL statement tail` | 结尾分号之后是否还有另一条 SQL；每次只执行一条受支持查询 |
| `Unsupported SQL quoted literal` | 检查美元引号、Oracle q 引号、`U&'...'`、`U&"..."`、引号后的 `UESCAPE`、标识符或数值前缀及定界符前的奇数个反斜杠。`LIKE'A%'` 等紧凑关键字写法可正常使用 |
| 忽略后仍有过滤 | 原 WHERE、普通字段及其他策略；迁移是否残留 Flex 原生租户过滤 |
| 生成查询与手写 SQL 结果不同 | 原生 TenantFactory 是否已停用，两类查询是否使用同一工厂、上下文和 Wind 规则 |
| 新增关系或任职到期后结果未变 | 一级/二级缓存、业务缓存及范围快照是否更新 |
| 环境字段插入失败，或切换 profile 后旧记录不可见 | 比较 `spring.profiles.active` 的完整值与记录环境列。默认查询与插入共用该值，环境插入监听器拒绝缺失或空白值 |
| 分页、树或加密字段异常 | counter/converter、children/parent_id 映射、TextEncryptor 初始化与密钥 |

诊断保留 statement ID、异常类型和必要的上下文标识，不输出完整授权集合或敏感明文。发现跨归属结果时先停止受影响入口，核对实际执行 SQL 与上下文；回退使用验证过的应用、依赖和配置组合，不以关闭隔离恢复查询。

### 构建与测试

在仓库根目录先用 `mvn -version` 核对实际使用 JDK 25。当前 4.1 分支的查询忽略组件依赖正式版 ScopedValue，无须启用预览功能。JDK 21 应使用对应的兼容分支，不能仅修改 revision 将当前源码降到 4.0 构建。

```bash
WIND_MYBATIS_TESTS='MybatisQueryMethodHelperTests,MybatisTreeObjectHelperTests,TenantContextHolderTests,DataIsolationContextHolderTests,DataIsolationQueryIgnoreHolderTests,IsolationSqlDiagnosticsTests,SelectIsolationRewriterTests,SelectIsolationRelationTests,SelectIsolationExecutionTests,DataIsolationQueryInterceptorIntegrationTests,DataIsolationDefaultsIntegrationTests,DataIsolationMetadataIntegrationTests,WorkspaceIsolationIntegrationTests,DataIsolationReadWriteIntegrationTests,DynamicSqlIsolationIntegrationTests,RelationshipPermissionIntegrationTests,DataIsolationRelationIntegrationTests,FieldDataIsolationStrategyIntegrationTests,FieldDataIsolationStrategyConfigurationTests,FieldDataIsolationStrategyGroupedIntegrationTests,DataIsolationSpringIntegrationTests,DataIsolationCoverageIntegrationTests,CompositeSelectIsolationIntegrationTests,SqlCommentIsolationIntegrationTests'

mvn -o -pl tests -am clean verify \
  -Dmaven.test.skip=false -DskipTests=false -Dtest.ignore.failure=false \
  "-Dtest=$WIND_MYBATIS_TESTS" "-Dit.test=$WIND_MYBATIS_TESTS" \
  -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
```

`-o` 适用于依赖已缓存的环境；首次构建先通过项目配置的 Maven 仓库解析依赖。父 POM 在 Surefire 和 Failsafe 阶段均有测试执行，分别用 test 和 it.test 限定范围，并从两类报告核对实际数量、失败和跳过项。`verify` 生成制品，不发布。

| 测试入口 | 核对内容 |
| --- | --- |
| [上下文](../../core/src/test/java/com/wind/integration/core/context/DataIsolationContextHolderTests.java)、[查询忽略](../../core/src/test/java/com/wind/integration/core/context/DataIsolationQueryIgnoreHolderTests.java) | 嵌套、异常恢复、线程复用、传播边界及租户 Long 兼容 |
| [查询隔离](../../tests/src/test/java/com/wind/mybatis/isolation/DataIsolationQueryInterceptorIntegrationTests.java) | 查询形态、参数、插件链、缓存、分页与游标 |
| [字段策略](../../tests/src/test/java/com/wind/mybatis/plugin/FieldDataIsolationStrategyIntegrationTests.java)、[字段配置](../../tests/src/test/java/com/wind/mybatis/plugin/FieldDataIsolationStrategyConfigurationTests.java) | 显式用户规则、租户与用户组合、实体属性、并集及忽略边界 |
| [完整分组与附加条件](../../tests/src/test/java/com/wind/mybatis/plugin/FieldDataIsolationStrategyGroupedIntegrationTests.java) | 同租户关联与排除、空范围与来源缺失、补集的 NULL 语义、附加条件取交、精确实体、UNION 叶及计数分页 |
| [覆盖校验](../../tests/src/test/java/com/wind/mybatis/plugin/DataIsolationCoverageIntegrationTests.java) | 严格模式、公共声明、未知表、启动校验及普通有参构造的未受管查询兼容 |
| [注释边界](../../tests/src/test/java/com/wind/mybatis/plugin/SqlCommentIsolationIntegrationTests.java) | 原 SQL/策略条件、完整尾注释、JDBC 前拒绝及字面量兼容 |
| [复合查询](../../tests/src/test/java/com/wind/mybatis/plugin/CompositeSelectIsolationIntegrationTests.java) | 派生计数、UNION、参数顺序、不同分支的范围和拒绝形态 |
| [关系结构](../../extends/mybatis-flex-extends/src/test/java/com/wind/mybatis/plugin/SelectIsolationRelationTests.java)、[关系执行](../../tests/src/test/java/com/wind/mybatis/isolation/DataIsolationRelationIntegrationTests.java) | 可信 NOT/IS NOT TRUE、两层 EXISTS、直接父层关联、内表策略、原 SQL 限制及实际 JDBC 参数顺序 |
| [解析执行器](../../extends/mybatis-flex-extends/src/test/java/com/wind/mybatis/plugin/SelectIsolationExecutionTests.java) | 执行器复用、饱和拒绝、排队超时、中断恢复及 500 个虚拟线程并发改写的范围隔离 |
| [读写配合](../../tests/src/test/java/com/wind/mybatis/plugin/DataIsolationReadWriteIntegrationTests.java) | 租户、工作空间和测试数据的读取与赋值接口区分、插入与读取的归属来源、忽略不改变填充 |
| [Spring 装配](../../tests/src/test/java/com/wind/mybatis/spring/DataIsolationSpringIntegrationTests.java) | Starter 安装、策略集合、Mapper 扫描及并发读取 |
| [查询与树工具](../../extends/mybatis-flex-extends/src/test/java/com/wind/mybatis/flex) | MySQL 条件参数化、树拉平顺序和副本独立性 |

仓内数据库测试使用 H2。生产数据库方言、完整权限流程、真实范围供应、业务入口覆盖和容量需要在消费应用验收，不能从组件测试通过推导为全局生产准入。

<a id="source"></a>
