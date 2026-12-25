# MyBatis-Flex 查询与字段处理

本模块封装 Wind 项目中常用的 MyBatis-Flex 操作：查询分页、MySQL 条件、树对象处理、字段转换与加密、插入字段填充，以及数据读取隔离。

| 要做的事 | 入口 |
| --- | --- |
| 把 Wind 查询请求转换为分页结果 | [查询与分页](#query) |
| 构造 FIND_IN_SET 或全文搜索条件 | [MySQL 查询函数](#mysql-functions) |
| 查询子树、补父名称、把树拉平 | [树对象处理](#tree) |
| 插入时填充租户、环境、工作空间和测试标记 | [插入监听器](#insert-listeners) |
| 保存 Locale、字符串密文或日期密文 | [字段转换与加密](#type-handlers) |
| 按租户、工作空间等维度过滤查询 | [数据读取隔离](data-isolation.md) |
| 部署检查、排障和运行测试 | [接入验证与排障](../reference/data-isolation-diagnostics.md) |

<a id="module"></a>
## 模块边界与接入

本模块沿用 MyBatis-Flex 的 Mapper、实体元数据和监听机制。读隔离在 MyBatis Executor 执行前介入，业务负责提供身份与授权范围。

### 职责与边界

| 层次 | 负责什么 |
| --- | --- |
| 应用层 | 计算权限、绑定请求上下文、定义事务边界、校验写入归属，管理数据库索引和加密密钥 |
| 公共模型与上下文 | Wind 依赖提供 WindQuery、分页类型和 TreeResources；core 提供隔离归属接口、DataIsolationContextHolder 和 DataIsolationQueryIgnoreHolder |
| 本模块公开接口 | 提供查询和树 helper、字段 TypeHandler、插入监听器、读隔离插件及范围配置 |
| 插件内部实现 | SelectIsolationRewriter 改写 SQL，MybatisFlexReadParameters 适配 Flex 参数，接入方无需直接调用 |

各能力按需使用，查询 helper 不依赖读隔离插件。组件不创建业务事务，数据一致性沿用应用的事务和数据库隔离级别。

### 引入与初始化

```xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>mybatis-flex-extends</artifactId>
</dependency>
```

版本由宿主 Wind BOM/依赖管理确定。本分支使用 JDK 25 正式版 ScopedValue，构建与运行均须使用 JDK 25 或更高版本，见[构建与测试](../reference/data-isolation-diagnostics.md#构建与测试)。当前依赖基线为 MyBatis 3.5.19、MyBatis-Flex 1.11.5 和 JSQLParser 5.4。MyBatis-Flex Starter 按应用的 Spring Boot 版本选择；仓内集成测试使用 Spring Boot 4.1.3、Flex Boot 4 Starter 和 H2 2.4.240。

各能力按需接入：静态 helper 直接调用；TypeHandler 配在需要转换的字段上；插入监听器挂到实体或 Flex 全局配置；读隔离插件单独注册。仅添加依赖不会自动启用这些行为。

<a id="query"></a>
## 查询与分页

### 常用接口

`MybatisQueryHelper` 把 Wind 的查询契约接到 Flex。它创建或修改 QueryWrapper，实际查询通过调用方提供的 Mapper 方法执行。页码与游标的选择、请求和结果模型见 [Middleware 分页与游标指南](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/pagination-and-cursors.md)，本节说明 Flex 执行与转换的接法。

| 方法 | 行为 |
| --- | --- |
| `of(PageBasedQuery)` | 创建 Flex Page，大小取 querySize 与 maxQuerySize 的较小值 |
| `from(WindQuery[, tableAlias])` | 根据排序字段和方向创建 QueryWrapper，不自动填业务 WHERE、FROM 或分页 |
| `getQueryOrderBy(...)` | 转为 QueryOrderBy 数组；字段/方向缺失或长度不匹配时返回空数组 |
| `convert(Page, query, converter/records)` | 将 Flex Page 转成 Wind Pagination |
| `convert([total,] List, cursorQuery, converter)` | 将已查询列表转成 CursorPagination；不访问数据库，省略 total 时使用 -1 |
| `cursorConditionWithNumId/WithTextId(column, query)` | 为指定列构造数值或文本游标比较条件 |
| `query(wrapper)` / `query(wrapper, entityType, resultType)` | 创建 WindQueryExecutor；带 Class 参数的重载只辅助类型表达，不会自动转换对象 |

`DEFAULT_TABLE_ALIAS` 的值为 `t`。传给 from 的别名只用于排序表达式，FROM 中的别名仍由调用方配置。排序字段应来自项目定义的 QueryOrderField，不能直接信任请求传入的字段或 SQL 片段。

### 页码分页

在应用的查询方法中设置回调：

```java
import com.mybatisflex.core.BaseMapper;
import com.mybatisflex.core.query.QueryWrapper;
import com.wind.common.query.supports.AbstractPageQuery;
import com.wind.common.query.supports.Pagination;
import com.wind.mybatis.flex.MybatisQueryHelper;

import java.util.function.Function;

public final class PaginationExample {

    public static <E, R> Pagination<R> queryPage(
            BaseMapper<E> mapper, AbstractPageQuery<?> options, Function<E, R> converter) {
        QueryWrapper wrapper = MybatisQueryHelper.from(options);
        // 在此追加本次查询的业务条件。
        return MybatisQueryHelper.<E, R>query(wrapper)
                .counter(mapper::selectCountByQuery)
                .resultQueryFunc(mapper::selectListByQuery)
                .converter(converter)
                .pagination(options);
    }
}
```

实际转换可以传入已有 MapStruct Converter；实体直接作为内部结果时使用 Function.identity()。查询回调的方法名为 `resultQueryFunc`。

执行器根据 shouldCountTotal/shouldQueryResult 决定是否统计和取数。统计得到零行后直接返回空分页。count 使用克隆的 QueryWrapper 并清除排序，取数则给原 wrapper 追加 limit。超出 maxQuerySize 会报错，不同于 of(PageBasedQuery) 的取较小值行为。

需要统计时必须提供 counter，resultQueryFunc 总是必填；需要取数时也必须提供 converter。resultEnricher 在转换之后收到结果列表，可补充 DTO 属性；列表来自 Stream.toList()，不适合在回调中增删元素。

### 游标分页

下面片段用于始终按数值 `id DESC` 展示的订单列表。`options` 是本次新建、仅按 `id` 排序的 `AbstractCursorQuery`，已接收至多一个 `prevCursor` 或 `nextCursor`；`orderMapper` 是 `BaseMapper<OrderEntity>`，`converter` 将实体转换为保留原 `id` 的 `OrderDTO`。向前翻页先改变 options 的执行方向，再创建 wrapper，让游标比较方向与 SQL 排序一致。

```java
import com.mybatisflex.core.query.QueryWrapper;
import com.wind.common.query.cursor.CursorPagination;
import com.wind.common.query.supports.QueryOrderType;
import com.wind.common.query.supports.QueryType;
import com.wind.mybatis.flex.MybatisQueryHelper;

options.setOrderTypes(new QueryOrderType[]{
        options.getPrevCursor() == null ? QueryOrderType.DESC : QueryOrderType.ASC});
options.setQueryType(QueryType.QUERY_RESET);
QueryWrapper wrapper = MybatisQueryHelper.from(options);
// 在此追加与本次游标对应的业务筛选条件。
CursorPagination<OrderDTO> page = MybatisQueryHelper.<OrderEntity, OrderDTO>query(wrapper)
        .resultQueryFunc(orderMapper::selectListByQuery)
        .converter(converter)
        .cursor(options);
```

执行器固定使用数值 `id` 构造边界，并按 querySize 取数；转换后的 DTO 也须保留 Wind 游标生成所需的 id。它不是任意字段或复合键的通用游标实现，不要把 `gmt_create, id` 组合排序直接等同于完整的复合游标谓词。

执行器和 `DefaultCursorQueryOptions.prev(...)` 都不替调用方反转排序。只改 wrapper 的 ORDER BY、未同步 options.orderTypes，会让比较符号与排序方向不一致。`cursor()` 返回前通过 `CursorPagination.withQuery` 反转向前查询的记录，恢复展示方向。单独调用 `MybatisQueryHelper.convert(List, query, converter)` 使用的是 `CursorPagination.of`，不会反转记录，调用方须先整理好展示顺序。需要文本列时，单独使用 cursorConditionWithTextId 构造条件，再显式查询并转换结果；文本按数据库字符串规则比较，字符串数字不一定按数值排序。

当前执行器不额外读取一条记录来探测下一页。末页恰好有 querySize 条时，即使已统计总数，仍可能返回 `hasNext=true`；继续请求得到空页是允许的结束路径。总数与游标的公共含义见 [Middleware 结果说明](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/pagination-and-cursors.md#总数与空结果怎样解释)。

当前实现还有一项限制：queryType 为 `COUNT_TOTAL` 时调用 `cursor(options)`，虽会执行 counter，但空记录进入公共结果工厂后会丢弃已算出的 total，返回 `total=-1`、`querySize=0`、`queryType=QUERY_RESET`；`QUERY_BOTH` 查到空页时也会如此。需要总数时，可像本例一样用 `QUERY_RESET` 取记录，另用不含游标边界和分页的相同业务筛选调用 `orderMapper.selectCountByQuery(...)`，单独保留并交付总数，不从空游标页读取它。这是当前实现限制，不代表统计结果本来未知。

query(options) 会根据 AbstractPageQuery/AbstractCursorQuery 分派，其他 WindQuery 实现会报错。执行器和 QueryWrapper 都是一次查询的可变对象，不应作为跨请求共享对象反复使用。count 与列表是两次查询，是否共享一致快照取决于业务事务。

<a id="mysql-functions"></a>
## MySQL 查询函数

### FIND_IN_SET

`MybatisQueryMethodHelper` 返回可组合的 QueryCondition，查询值通过参数绑定传入。

```java
QueryCondition one = MybatisQueryMethodHelper.findInSet(tagsColumn, "MEMBER");
QueryCondition excluded = MybatisQueryMethodHelper.notFindInSet(tagsColumn, "TEST");
QueryCondition any = MybatisQueryMethodHelper.findInSetCondition(
        tagsColumn, Set.of("MEMBER", "OPENAPI"));
wrapper.and(any);
```

集合版本以 OR 组合，表示匹配任意一个值。**空集合返回空条件，会省略这一过滤项**，不表示无可见数据；权限范围为空时应提前返回空结果或交由 DataIsolationScope 处理。

单值支持 String 和 Enum。Enum 取 name()，null Enum 返回空条件；String 重载会将 null 作为参数传入，按数据库 NULL 语义处理。

旧 `findInSet(QueryColumn, Set<String>)` 返回拼接后的 String，已标记废弃且限制字符。新代码使用 findInSetCondition。旧方法对空集合返回 `( )`，迁移时一并检查空集合分支。

### 全文搜索

对同一标题和关键词，以下两种写法任选其一。自然语言模式使用 `matchFullText`。

```java
wrapper.and(MybatisQueryMethodHelper.matchFullText(titleColumn, keyword));
```

需要布尔模式时，将上面一行替换为以下调用。

```java
wrapper.and(MybatisQueryMethodHelper.matchFullTextWithBoolean(titleColumn, keyword));
```

自然语言模式与布尔模式均绑定关键词。null 或空白关键词返回空条件。布尔模式默认将包含操作符的关键词包成短语，并替换换行、制表符；需要保留 MySQL 布尔操作符时显式传入第三个参数 true。

列参数应来自可信实体字段定义，并携带表名。函数读取 QueryColumn 的表名和列名，使用 MySQL 反引号输出，不适用于任意表达式或用户输入标识符。示例中的 tagsColumn/titleColumn 应由调用方传入项目生成的字段引用或固定元数据。

接口支持单列全文搜索。实际使用需配置匹配的 FULLTEXT 索引、分词器并验证检索效果；函数 helper 只构造 SQL，不创建索引。参考 [MySQL 全文搜索](https://dev.mysql.com/doc/refman/8.0/en/fulltext-search.html)和 [FIND_IN_SET](https://dev.mysql.com/doc/refman/8.0/en/string-functions.html#function_find-in-set)。

<a id="tree"></a>
## 树对象处理

### 查询树和补充父节点信息

```java
MybatisTreeObjectHelper.fillChildren(roots, mapper, converter);
MybatisTreeObjectHelper.buildTree(roots, mapper, converter);
MybatisTreeObjectHelper.fillParentName(children, mapper);
```

| 方法 | 输入与结果 |
| --- | --- |
| fillChildren | 批量查询 roots 的直接子节点，写回 children，并填充子节点的 parentName |
| buildTree | 从已提供的根节点开始逐层查询，直到没有子节点；不会替调用方查询根节点 |
| fillParentName | 收集 parentId，批量查询父节点，再写回 parentName |
| flattenTree | 只处理内存中的一棵树，不访问 Mapper |

查询依赖固定数据库字段 parent_id。树对象实现 TreeResources，Mapper 实体实现 WindResources；children 和 parentName 通过同名字段反射写入。fillChildren 没有子节点时写空列表，已有 children 会被替换；参与父名称映射的节点 ID 应唯一、name 应非空。

buildTree 按层查询，一层一次批量查询，树很深或很宽时仍需控制数据规模。数据应是无环树，节点 ID 唯一；实现没有循环检测、深度上限或子节点排序。需要固定展示顺序时，在查询或结果处理中明确排序。读隔离插件启用后，每一层 Mapper 查询也受其范围约束。

### 拉平树

```java
List<TreeResources<Long>> rows = MybatisTreeObjectHelper.flattenTree(root);
```

flattenTree 接受非空根节点，返回包含根节点的深度优先前序列表，保持每个 children 列表原顺序。它用 WindDeepCopyUtils 复制整棵树一次，再遍历副本，将每个节点的 children 设为 null；原树和节点的可变属性不受修改。

遍历开销随节点数线性增长，整体开销还包括深拷贝的对象图。节点与属性必须可被 WindDeepCopyUtils 复制，children 应为可写的同名字段，树中不得有环或 null 子节点。输入是森林时，逐个根调用；多个根之间的重复节点由调用方处理。

<a id="insert-listeners"></a>
## 插入监听器

四个监听器通过 Flex 的 AbstractInsertListener 检查实体是否实现对应接口：

| 监听器 | 实体须实现的接口 | 写入内容 |
| --- | --- | --- |
| TenantIsolationFieldInsertListener | SettableTenantIsolationObject | DataIsolationContextHolder.getTenantId()，未绑定时保留实体值 |
| EnvIsolationFieldInsertListener | EnvIsolationObject | DataIsolationContextHolder.requireEnv()，缺失、空字符串或仅空白时拒绝写入 |
| TestDataIsolationFieldInsertListener | SettableTestDataIsolationObject | DataIsolationContextHolder.isTestData()，未绑定时为 false |
| WorkspaceIsolationFieldInsertListener | SettableWorkspaceIsolationObject | DataIsolationContextHolder.getWorkspaceId()，未绑定时保留实体值 |

环境隔离使用 `spring.profiles.active` 的完整属性值，`DataIsolationContextHolder.getEnv()` 通过 `ServiceInfoUtils.getSpringProfilesActive()` 读取，读插件和插入监听器共用这一来源。该值不会拆分多个 profile，例如 `dev,local` 会作为一个环境字符串；手动设置 active profiles 或采用默认 profile 时，也应确认这个属性实际可读。在 trace 中绑定 ENVIRONMENT 不会覆盖它。

租户、工作空间和测试数据的查询隔离分别识别 `TenantIsolationObject`、`WorkspaceIsolationObject` 和 `TestDataIsolationObject`。需要插入时填充的实体应实现表中的 Settable 子接口，并装配对应监听器；子接口同时满足查询隔离的识别条件。只有 setter 而未实现子接口的对象不会被这些监听器填充。迁移已有实体时，需要同时调整接口声明和全局监听器注册；仅保留原读取接口会停止对应的自动填充。`wind-integration-core` 另提供 `UserIsolationObject` 与 `SettableUserIsolationObject` 供显式 `USER` 读隔离或应用自定义填充复用；本模块未内置用户归属插入监听器，创建人或拥有者字段由业务写入路径显式赋值。

租户监听器直接调用 `SettableTenantIsolationObject.setTenantId`；使用 Lombok `@Setter` 的 tenantId 字段可自动提供该方法。物理列可用 `@Column` 重命名；采用其他 Java 属性存储租户时，由 getTenantId/setTenantId 委托到该属性，读取规则另按[配置字段与允许范围](data-isolation.md#配置字段与允许范围)配置。当前租户上下文仍采用 Long 兼容约定。

可以挂到实体的 onInsert：

```java
@Table(value = "t_order", onInsert = {
        TenantIsolationFieldInsertListener.class,
        EnvIsolationFieldInsertListener.class,
        TestDataIsolationFieldInsertListener.class,
        WorkspaceIsolationFieldInsertListener.class
})
public class OrderEntity implements SettableTenantIsolationObject<Long>, EnvIsolationObject,
        SettableTestDataIsolationObject, SettableWorkspaceIsolationObject<String> {
    // 保留业务字段，并实现各接口的 getter/setter。
}
```

或在现有 Flex 初始化入口中全局注册到目标接口，选择一种装配方式即可：

```java
FlexGlobalConfig globalConfig = FlexGlobalConfig.getDefaultConfig();
globalConfig.registerInsertListener(new TenantIsolationFieldInsertListener(), SettableTenantIsolationObject.class);
globalConfig.registerInsertListener(new EnvIsolationFieldInsertListener(), EnvIsolationObject.class);
globalConfig.registerInsertListener(new TestDataIsolationFieldInsertListener(), SettableTestDataIsolationObject.class);
globalConfig.registerInsertListener(new WorkspaceIsolationFieldInsertListener(), SettableWorkspaceIsolationObject.class);
```

注册应在业务写入前完成，具体生命周期沿用项目的 MyBatisFlexCustomizer。onInsert 和全局配置方式参考 [Flex 实体监听器](https://github.com/mybatis-flex/mybatis-flex/blob/main/docs/zh/core/table.md)。

查询忽略只作用于读取。Flex 实体插入仍执行已注册的监听器。手写 XML 或注解 INSERT、直接 JDBC 和 UPDATE/DELETE 由业务写入路径自行处理。

退役 Flex 原生租户能力时，可用 TenantIsolationFieldInsertListener 承接实体插入的租户填充，无需启用 TenantFactory 或 `@Column(tenantId = true)`。更新、删除仍须由业务用例校验并限定目标归属。

插入时，已绑定的租户或工作空间会覆盖实体中的对应字段。缺少某一维度的上下文时，该字段保留原值，包括 null。要求记录必须有归属的写入用例，应绑定可信上下文或校验预填归属，并用数据库必填约束防止空值落库。默认读取在该维度未绑定时返回空结果。

`TestDataIsolationObject.isTestData()` 保留默认 false 的行为；实际存储测试标记的实体应返回自身字段值，使用 Lombok `@Getter` 可生成对应方法。

<a id="type-handlers"></a>
## 字段转换与加密

### Locale

LocaleTypeHandler 将 Locale 写成语言标签，例如 zh-CN，读取时调用 Locale.forLanguageTag；SQL NULL 返回 null。

```java
@Column(typeHandler = LocaleTypeHandler.class)
private Locale locale;
```

也可以在项目现有 TypeHandler 扫描/注册中注册 LocaleTypeHandler，它声明了 MappedTypes(Locale.class)。字段级配置影响范围更明确。语言标签转换不负责业务允许值校验。

### 字符串与日期加密

StringEncryptTypeHandler 写入时加密字符串，读取时解密。LocalDateEncryptTypeHandler 先格式化为 yyyy-MM-dd 再加密，读取时解密并还原日期；数据库列应保存密文字符串，而不是 DATE。

```java
@Column(typeHandler = StringEncryptTypeHandler.class)
private String contactNumber;

@Column(typeHandler = LocalDateEncryptTypeHandler.class)
private LocalDate birthday;
```

两个处理器共用 AbstractEncryptBaseTypeHandler 中的 TextEncryptor。应用在使用这些字段前完成初始化：

```java
AbstractEncryptBaseTypeHandler.setTextEncryptor(textEncryptor);
```

textEncryptor 由应用的密码模块提供；这里不选择算法或保存密钥。未初始化会报 `TextEncryptor not init`。Spring 初始化的一个写法是：

```java
import com.wind.mybatis.encrypt.AbstractEncryptBaseTypeHandler;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.encrypt.TextEncryptor;

@Configuration(proxyBeanMethods = false)
public class FieldEncryptionConfiguration {

    @Bean
    public InitializingBean initializeFieldEncryption(TextEncryptor textEncryptor) {
        return () -> AbstractEncryptBaseTypeHandler.setTextEncryptor(textEncryptor);
    }
}
```

初始化期间如有其他 Bean 提前访问数据库，需要建立相应启动依赖，不能仅凭声明顺序判断先后。处理器使用同一类加载器内的共享静态引用，不按工厂或租户隔离；应用不应在请求中反复替换它。

字段加密的使用边界：

- 密文长度由 TextEncryptor 决定，按实际输出规划列长度，并保留历史数据的解密能力。
- 读取时会把数据库返回值直接传给 decrypt，包括 null；所选 TextEncryptor 不接受 null 时，SQL NULL 会读失败。可空字段须验证这一行为。
- 日期密文解开后仍须是约定格式，明文旧数据和密文不能直接混用。
- 不承诺密文支持等值、LIKE、范围或排序。查询能力取决于实际加密方案，不能通过固定随机量换取可查询性。
- 本模块不提供密钥轮换、多密钥路由、脱敏展示或密码哈希；密钥来源、算法与迁移由密码模块负责。

加密实现与安全属性参考 [Spring Security Crypto 文档](https://docs.spring.io/spring-security/reference/features/integrations/cryptography.html)。项目应按实际依赖版本与所选 TextEncryptor 做往返、空值、历史数据和密钥变更验证。

## 数据隔离与接入验证

查询范围、上下文生命周期、关系约束和缓存边界见[数据隔离](data-isolation.md)。实际查询覆盖与测试命令见[诊断参考](../reference/data-isolation-diagnostics.md)。

## 源码索引

- 查询与树：[MybatisQueryHelper](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/MybatisQueryHelper.java)、[MybatisQueryMethodHelper](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/MybatisQueryMethodHelper.java)、[MybatisTreeObjectHelper](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/MybatisTreeObjectHelper.java)。
- 插入监听：[TenantIsolationFieldInsertListener](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/TenantIsolationFieldInsertListener.java)、[EnvIsolationFieldInsertListener](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/EnvIsolationFieldInsertListener.java)、[TestDataIsolationFieldInsertListener](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/TestDataIsolationFieldInsertListener.java)、[WorkspaceIsolationFieldInsertListener](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/WorkspaceIsolationFieldInsertListener.java)。
- 类型处理：[LocaleTypeHandler](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/convert/LocaleTypeHandler.java)、[AbstractEncryptBaseTypeHandler](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/encrypt/AbstractEncryptBaseTypeHandler.java)、[StringEncryptTypeHandler](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/encrypt/StringEncryptTypeHandler.java)、[LocalDateEncryptTypeHandler](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/encrypt/LocalDateEncryptTypeHandler.java)。
- 读隔离：[DataIsolationQueryInterceptor](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/plugin/DataIsolationQueryInterceptor.java)、[SelectIsolationRewriter](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/plugin/SelectIsolationRewriter.java)、[RelationIsolationPredicate](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/plugin/RelationIsolationPredicate.java)、[MybatisFlexReadParameters](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/flex/MybatisFlexReadParameters.java)。
- 隔离策略：[DataIsolationStrategy](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/isolation/DataIsolationStrategy.java)、[FieldDataIsolationStrategy](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/isolation/FieldDataIsolationStrategy.java)。
- 隔离范围：[DataIsolationScope](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/isolation/DataIsolationScope.java)。
- 公共维度与上下文：[DataIsolationDimensions](../../core/src/main/java/com/wind/integration/core/enums/DataIsolationDimensions.java)、[DataIsolationContextHolder](../../core/src/main/java/com/wind/integration/core/context/DataIsolationContextHolder.java)、[DataIsolationQueryIgnoreHolder](../../core/src/main/java/com/wind/integration/core/context/DataIsolationQueryIgnoreHolder.java)。
- 测试：[模块测试](../../extends/mybatis-flex-extends/src/test/java/com/wind/mybatis)、[隔离集成测试](../../tests/src/test/java/com/wind/mybatis)。
