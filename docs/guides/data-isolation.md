# MyBatis-Flex 数据隔离

应用在请求或任务入口提供可信访问范围，读隔离插件把该范围加入实际查询。接入依赖、JDK 和各基础能力见[MyBatis-Flex 查询与字段处理](mybatis-flex.md)。

<a id="read-isolation"></a>
## 数据隔离使用指南

`DataIsolationQueryInterceptor` 在 MyBatis 查询执行前追加行级约束。配置后，业务仍正常调用 Mapper；受支持的列表、详情、计数、聚合和游标查询使用同一套隔离规则。

查询隔离按应用显式配置的策略和规则启用，不自动选择租户或其他维度。MyBatis-Flex 继续提供 Mapper、实体映射和参数生成；保留 Flex 租户能力时，Wind 可只配置工作空间、环境、测试数据或业务范围。完整由 Wind 承担读取隔离时，需另行完成租户能力迁移与写侧承接。

本模块消费已经确定的上下文与允许范围。身份认证、功能权限、引用有效性、必要的前后置校验和写控制由权限及业务层负责。查询没有命中记录，只表示本次条件下没有结果，不能直接解释为授权通过或拒绝。

| 需求 | 使用方式 |
| --- | --- |
| 按当前租户、工作空间、环境或测试标记读取 | 从[最小接入](#最小接入)开始，配置维度规则、实体与 Mapper，再绑定上下文 |
| 实体未实现隔离接口，或改用其他持久化属性 | 按 Java 属性[配置字段与允许范围](#配置字段与允许范围) |
| 读取多个获准的租户、工作空间或其他字段值 | [字段规则](#配置字段与允许范围)提供允许集合，[上下文](#上下文的生命周期)保存当前归属 |
| 已授权操作临时放宽部分读取约束 | 在限定作用域内[忽略指定查询维度](#临时忽略查询维度) |
| 保留授权配对，区分空列表与单个空组 | 确认[完整字段分组](#完整字段分组)的组合规则，需要关联条件时使用[关系表约束](#用关系表约束读取) |
| 将业务数据权限统一应用到 Mapper 查询 | 由权限策略消费已校验范围，与基础隔离共同执行，见[数据权限查询隔离](#数据权限查询隔离) |
| 只为当前查询追加已校验范围 | [本次查询附加条件](#为本次查询附加条件)，与原业务筛选和全部隔离策略取交 |
| 插入时填充租户、环境、工作空间、测试标记 | 单独注册[插入监听器](mybatis-flex.md#insert-listeners) |
| 排查意外空结果、读到正式数据或查询被拒绝 | 核对[上下文](#上下文的生命周期)和[常见问题](../reference/data-isolation-diagnostics.md#常见问题)，再对照[诊断日志](../reference/data-isolation-diagnostics.md#诊断日志) |

保护范围以实际工厂、已登记实体和适用策略为准。统一承担读取隔离时，应使用下文的严格模式及启动校验，让未知表、未分类实体明确报错。未附加本次查询条件时，普通构造保留原有未受管查询直通行为；SQL 支持范围见[查询覆盖范围与失败行为](#查询覆盖范围与失败行为)。

### 最小接入

接入包含实体映射、显式策略配置、插件注册和入口上下文。仅添加依赖、实现隔离接口或设置上下文都不会自行启用规则。

**实体与 Mapper**

实体按需要实现隔离接口。下面的订单实现四个维度，`workspaceId` 和 `testData` 使用自定义物理列名：

```java
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.Table;
import com.wind.integration.core.model.EnvIsolationObject;
import com.wind.integration.core.model.TenantIsolationObject;
import com.wind.integration.core.model.TestDataIsolationObject;
import com.wind.integration.core.model.WorkspaceIsolationObject;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Table("t_order")
public class OrderEntity implements TenantIsolationObject<Long>,
        WorkspaceIsolationObject<String>, EnvIsolationObject, TestDataIsolationObject {

    @Id
    private Long id;
    private Long tenantId;
    @Column("organization_id")
    private String workspaceId;
    private String env;
    @Column("is_test")
    private boolean testData;
    private Long ownerId;
}
```

通过应用已有的 Mapper 扫描注册 `BaseMapper<OrderEntity>`，并确保它与插件属于同一个 `SqlSessionFactory`。插件依据实际 SQL 的表和 Mapper 实体元数据匹配规则，查询返回 DTO、Map 或计数值不会改变这种匹配。

**注册插件**

使用 MyBatis-Flex Spring Boot Starter 创建工厂时，在应用配置中声明策略和插件。以下示例启用四个默认维度。

```java
import com.wind.mybatis.isolation.FieldDataIsolationStrategy;
import com.wind.mybatis.plugin.DataIsolationQueryInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration(proxyBeanMethods = false)
public class DataIsolationConfiguration {

    @Bean
    public DataIsolationQueryInterceptor dataIsolationQueryInterceptor() {
        FieldDataIsolationStrategy fields = FieldDataIsolationStrategy.withDefaults(List.of());
        return new DataIsolationQueryInterceptor(List.of(fields));
    }
}
```

仓内 Flex Boot Starter 集成测试已覆盖 `Interceptor` Bean 的自动安装。自建工厂时，须将插件加入每个需要隔离的工厂，并保留其他插件；同一个工厂不要重复安装。

两个组件均没有无参构造。上例中的 `withDefaults(List.of())` 是显式选择以下四维约定；仅需部分维度时使用[配置字段与允许范围](#配置字段与允许范围)的显式规则构造。拦截器要求传入非空策略集合，不自动补充字段策略。

| 维度 | 实体接口 | 默认 Java 属性 | 上下文缺失时 |
| --- | --- | --- | --- |
| `TENANT` | `TenantIsolationObject` | `tenantId` | 空范围，无可见记录 |
| `WORKSPACE` | `WorkspaceIsolationObject` | `workspaceId` | 空范围，无可见记录 |
| `ENVIRONMENT` | `EnvIsolationObject` | `env` | 空范围，无可见记录 |
| `TEST_DATA` | `TestDataIsolationObject` | `testData` | 按 `false` 查询正式数据 |

用户归属 `USER` 可通过 `FieldRule.forDimension` 显式启用，`withDefaults` 不自动添加用户条件。

一个实体可以实现多个接口，但只有已配置且匹配的规则才生效，多个条件取 AND。只声明同名字段或 `@Column(tenantId = true)` 不会自动启用 Wind 规则；不采用接口约定的实体可配置[配置字段与允许范围](#配置字段与允许范围)的普通字段规则。

**接口识别流程**

`FieldRule.forDimension` 将维度映射到对应接口，例如 WORKSPACE 对应 `WorkspaceIsolationObject`。插件从实际工厂的 BaseMapper 取得实体元数据，字段策略使用规则类型的 `isAssignableFrom` 匹配实体，支持直接实现、父类继承和 Settable 子接口。匹配后，再把规则中的 Java 持久化属性解析为物理列；每次查询才读取范围并生成条件。

例如只配置工作空间规则，即使实体同时实现租户和工作空间接口，也只追加工作空间条件。接口匹配不依赖当前用户或上下文值，未命中的规则不会调用范围供应者。普通模式下未匹配策略的实体不追加常驻策略条件，但通过 addCondition 附加的本次查询条件仍会执行，也仍受[查询覆盖范围与失败行为](#查询覆盖范围与失败行为)的全局 SQL 检查约束；严格模式下需明确分类。

**在可信入口绑定上下文**

租户与工作空间来自服务端确认的业务上下文。环境取 `spring.profiles.active` 的完整值。示例先调用 `requireEnv()`，环境缺失或空白时会在查询前报错。需要隔离测试请求时，入口应明确绑定 `TEST_DATA`，避免缺省值选中正式数据。

```java
import com.wind.integration.core.context.DataIsolationContextHolder;

import java.util.Map;

import static com.wind.integration.core.enums.DataIsolationDimensions.TENANT;
import static com.wind.integration.core.enums.DataIsolationDimensions.TEST_DATA;
import static com.wind.integration.core.enums.DataIsolationDimensions.WORKSPACE;

public final class IsolationRequestExample {

    public static void execute(Long tenantId, String workspaceId,
                               boolean testData, Runnable query) {
        DataIsolationContextHolder.requireEnv();
        DataIsolationContextHolder.runWith(Map.of(
                TENANT, tenantId,
                WORKSPACE, workspaceId,
                TEST_DATA, testData), query);
    }
}
```

回调内直接执行正常 Mapper 查询。默认生成的约束相当于：

```sql
原业务条件
AND tenant_id = ?
AND organization_id = ?
AND env = ?
AND is_test = ?
```

**严格覆盖与启动校验**

完整接入时，用严格模式替换上面的普通插件 Bean。它复用当前工厂的 BaseMapper 元数据和策略匹配结果，不要求手工维护表名映射：

```java
@Bean
public DataIsolationQueryInterceptor dataIsolationQueryInterceptor(
        List<DataIsolationStrategy> strategies) {
    return DataIsolationQueryInterceptor.strict(strategies, Set.of());
}

@Bean
public SmartInitializingSingleton validateDataIsolation(
        List<SqlSessionFactory> factories, DataIsolationQueryInterceptor interceptor) {
    return () -> {
        if (factories.isEmpty()) {
            throw new IllegalStateException("缺少业务 SqlSessionFactory");
        }
        for (SqlSessionFactory factory : factories) {
            interceptor.validate(factory.getConfiguration(), OrderEntity.class);
        }
    };
}
```

示例使用 `org.springframework.beans.factory.SmartInitializingSingleton` 和 `org.apache.ibatis.session.SqlSessionFactory`；List、Set 来自 java.util。strategies 是完整策略集合，须单独声明 FieldDataIsolationStrategy 及所需业务策略 Bean。明确使用四个默认维度时，可将 `List.of(FieldDataIsolationStrategy.withDefaults(List.of()))` 传给 strict。

| 检查 | 严格模式行为 |
| --- | --- |
| 当前工厂已登记实体无适用策略 | 拒绝，除非实体在 publicEntities 中明确声明为公共对象 |
| 公共实体同时匹配隔离策略，或没有登记 Mapper | 拒绝；公共声明不能覆盖保护规则 |
| 实际 SQL 涉及未知表 | 查询拒绝，包括嵌套位置引用；不能因没有规则而直通 |
| schema 限定映射/表名、CTE | 严格模式拒绝，避免同名表及 CTE 别名被误认为已登记物理表 |
| `validate(configuration, requiredEntities...)` | 检查本实例已安装，预热静态绑定，要求指定实体已登记且至少匹配一条策略 |
| `validate(configuration, requiredStrategy, requiredEntities...)` | 还要求拦截器登记了指定策略实例，且每个实体均由该实例保护。两种校验都不读取请求范围或调用分组供应者 |

确实无需隔离的字典等实体可通过 `Set.of(PublicDictionaryEntity.class)` 声明；它们仍须有 BaseMapper。纯字面量 SELECT 不需要实体。公共声明按插件实例固定，多工厂若分类不同，应分别组装插件。requiredEntities 可直接从应用已有资源登记中提取，不必再维护一份平行清单。

当订单还必须受独立分组策略保护时，单独验证实体可能只命中租户规则。把装配到策略集合中的同一个 `orderGroups` 实例传给启动校验，在上面的工厂循环中加入以下调用。

```java
interceptor.validate(factory.getConfiguration(), orderGroups, OrderEntity.class);
```

另一份同类型实例无法替代已装配实例。每个实体都需要在当前工厂登记 BaseMapper 并匹配该策略。校验只覆盖静态匹配，仍要用同租户、不同用户的两条记录验证列表、计数和按 ID 查询，再核对权限模块的对象判断。各数据源分别验证，详见[接入验证](../reference/data-isolation-diagnostics.md#接入时验证什么)。

**与 Flex 原生租户隔离配合**

保留 Flex 租户能力时，使用 `new FieldDataIsolationStrategy(rules)` 显式配置非租户维度，保留原 TenantFactory 与租户列元数据。同一实体的租户填充选择一种来源，不重复注册 Wind 租户监听器。Flex 的租户忽略与 Wind 的维度忽略分别生效；Wind 不会因为保留原生租户就跳过 SQL 支持范围检查。

运营账号的当前租户可能是平台 `0`，可读租户却是 `101、102`。若 Flex 已按获准集合过滤，再启用 Wind 默认租户规则会把查询额外限定到 `0`。平台数据是否可见应按资源确定，不能统一给允许集合补 `0`。

迁移前，在授权来源处区分“明确允许全部”“明确无权”和“缺少必要身份或范围”。旧接口若用同一个空集合表示全部和缺失，先保留原始授权结论，再转换为字段范围。仅明确允许当前边界内全部数据时才可使用 `unrestrictedScope()`，并保留独立的边界条件。无权传空范围，必要事实未知则拒绝查询。

准备由 Wind 接管租户读取时，按以下步骤在隔离环境验证。

1. 核对各 SqlSessionFactory 中的受保护实体和查询入口，包括生成 SQL、XML/注解 SQL、计数、详情及导出。启用严格模式和启动校验；仅有 `@Column(tenantId = true)` 的实体需要补 Wind 接口或显式字段规则。
2. 为每类实体配置独立的租户、工作空间等边界，再追加业务权限策略。受 DATA 控制的资源无适用授权时，提供[空分组列表](#完整字段分组)，不能省略策略或返回恒真分支。
3. 在应用启动配置中停用 TenantFactory Bean 及 `TenantManager.setTenantFactory(...)` 等原生注册入口，确认初始化结束后原生租户工厂未启用。不要在每次请求中切换全局工厂，也不要让 Wind 重写器识别、删除旧租户条件。原有租户填充及 UPDATE/DELETE 约束须同时有明确承接，见[插入监听器](mybatis-flex.md#insert-listeners)。
4. 在原生租户过滤关闭的配置下，验证生成 SQL 与手写 SQL 的可见范围一致，并覆盖缺上下文、无 DATA、空范围、多租户切换和临时忽略。检查方法见[接入验证与排障](../reference/data-isolation-diagnostics.md)。

同一租户维度同时由两侧过滤时，条件取交集：原 SQL 已限制租户 10，Wind 再允许租户 20，结果为空。Wind 的忽略 API 不会移除原条件，应在装配时明确该维度的责任。

### 上下文的生命周期

`DataIsolationContextHolder` 保存当前归属，`DataIsolationScope` 表达某条字段规则允许读取的值。例如请求归属工作空间 A，获准读取 A、B。应用校验写入权限后，已注册的工作空间插入监听器仍按 A 填充适用实体。

| API | 用途 |
| --- | --- |
| `runWith(values, action)` / `callWith(values, action)` | 同时绑定多个维度，执行无返回值或有返回值的回调 |
| `runWithTenant` / `callWithTenantId` | 只覆盖租户 |
| `runWithWorkspace` / `callWithWorkspace` | 只覆盖工作空间 |
| `getTenantId` / `getWorkspaceId` | 读取请求归属，缺失时返回 null |
| `getEnv` | 读取 `spring.profiles.active` 的完整属性值，不拆分多个 profile，也不使用 trace 中的 ENVIRONMENT 值 |
| `requireTenantId` / `requireWorkspaceId` | 缺失时抛异常 |
| `requireEnv` | 缺失、空字符串或仅空白时抛异常 |
| `isTestData` | 缺失时返回 false，非 Boolean 值拒绝 |

嵌套绑定租户、工作空间和测试标记时，仅覆盖传入的维度，省略的维度继承外层。例如外层绑定 `TEST_DATA=true`，内层只切换工作空间，仍查询测试数据。仅当内外层均无测试标记时才默认取 `false`。正常或异常退出均恢复外层值。环境始终由应用 profile 决定。

已有 trace 时在子 span 中执行，没有 trace 时建立 root。Map 的键和值应非 null，省略维度不能清空外层身份。

租户参数虽然声明为 `Serializable`，当前为兼容 `TenantContextHolder` 仍要求 `Long`；工作空间可以使用 String 等可序列化类型。`getTenantId()` 优先读取 trace，缺失时回退旧租户 Holder。新回调会恢复进入前的旧租户值，直接调用旧 `setTenantId` 的代码仍需负责清理。

`callWith`、`callWithTenantId`、`callWithWorkspace` 沿用 WindTracer 的异常包装，受检异常转换为运行时异常并保留原因；这些方法不声明 `throws Exception`。查询忽略的 `callIgnoring` 仍声明受检异常，见[临时忽略查询维度](#临时忽略查询维度)。

请求、消息、定时任务都应在自身入口建立可信上下文。需要在线程池中延续同一上下文时，在提交任务处装饰任务：

```java
import com.wind.trace.task.ContextPropagationTaskDecorator;

executor.execute(ContextPropagationTaskDecorator.of().decorate(() -> {
    orderMapper.selectListByQuery(query);
}));
```

装饰器关联装饰时捕获的父 trace，执行任务时创建子上下文并继承父上下文变量，任务结束后恢复执行线程原上下文。它不保证在装饰时冻结归属值；需要固定任务归属时，由任务入口显式绑定已确认的值。查询忽略状态绑定在独立的 ScopedValue 作用域中，仅对创建该作用域的线程生效，不随 trace 传播；异步任务需要放宽范围时，由任务入口重新确认并显式使用忽略 API。

业务权限快照不属于这两个 Holder 的自动传播内容。延迟任务应在实际执行时重新确认主体与范围；传递了租户、工作空间不表示原授权一直有效。

### 配置字段与允许范围

根据所需的基础维度和分组选择 `FieldDataIsolationStrategy` 的构造方式。

| 构造方式 | 生效规则 |
| --- | --- |
| `FieldDataIsolationStrategy.withDefaults(customRules)` | 明确启用四个默认维度，自定义维度规则优先；普通字段规则额外追加 |
| `new FieldDataIsolationStrategy(rules)` | 仅使用显式规则，不补默认维度 |
| `FieldDataIsolationStrategy.grouped(groupRules)` | 仅使用已登记实体的完整分组，组内 AND、组间 OR |
| `FieldDataIsolationStrategy.grouped(baseRules, groupRules)` | 基础规则与完整分组取 AND，不补默认维度 |

以上入口都可链式调用 `withOrder(int)`，例如 `FieldDataIsolationStrategy.grouped(groupRules).withOrder(10)`。默认顺序为 0，值越小越先执行，同值保持传入顺序。原策略保持不变，装配拦截器和调用策略级 `validate` 时应使用同一个返回实例。

`FieldRule(entityType, property, scopeSupplier, dimension)` 中，`property` 是 **Java 持久化属性名**，由 Flex 元数据解析物理列。上例应填写 `workspaceId`，不能填写 `organization_id`。单独添加 getter 别名不会建立持久化映射。

`dimension` 可省略。标注内置维度时，目标类型必须实现该维度接口，规则参与维度覆盖与临时忽略；省略时是一条普通字段约束，不要求实现内置接口，也不受内置维度忽略影响。

**修改内置维度的读取范围**

例如，应用提供 `workspaceIsolationScopeSupplier` Bean，读取请求内已经确定的工作空间集合。以下配置替换[最小接入](#最小接入)的插件 Bean：

```java
import com.wind.mybatis.isolation.DataIsolationScope;
import com.wind.mybatis.isolation.DataIsolationStrategy.FieldRule;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy;
import com.wind.mybatis.plugin.DataIsolationQueryInterceptor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.function.Supplier;

import static com.wind.integration.core.enums.DataIsolationDimensions.WORKSPACE;

@Configuration(proxyBeanMethods = false)
public class WorkspaceIsolationConfiguration {

    @Bean
    public DataIsolationQueryInterceptor dataIsolationQueryInterceptor(
            @Qualifier("workspaceIsolationScopeSupplier") Supplier<DataIsolationScope> scopes) {
        FieldDataIsolationStrategy fields = FieldDataIsolationStrategy.withDefaults(List.of(
                FieldRule.forDimension(WORKSPACE, "workspaceId", scopes)));
        return new DataIsolationQueryInterceptor(List.of(fields));
    }
}
```

**修改实体属性名**

假设 `InvoiceEntity` 实现 `WorkspaceIsolationObject`，实际持久属性为 `organizationId`，接口 getter 委托给该属性；需要插入填充时实现 `SettableWorkspaceIsolationObject`，并让 setter 委托到同一属性。可以在全局工作空间规则之外指定实体规则：

```java
FieldDataIsolationStrategy fields = FieldDataIsolationStrategy.withDefaults(List.of(
        FieldRule.forDimension(WORKSPACE, "workspaceId", workspaceScopes),
        new FieldRule(InvoiceEntity.class, "organizationId", workspaceScopes, WORKSPACE)));
```

InvoiceEntity 选择 organizationId，其他工作空间实体选择 workspaceId。自定义规则按类型选择唯一最具体的实体、父类或接口；两个互不包含的类型同时匹配会报歧义，不能靠顺序解决。只有完全没有适用的自定义规则，才使用默认约定。

同一实体类型重复配置相同维度或属性会拒绝。覆盖的是整条 FieldRule，属性与 Supplier 一起选择；属性不存在、物理列不是简单标识符或 Supplier 失败，都不会回退默认规则。

**追加普通字段约束**

```java
FieldDataIsolationStrategy fields = FieldDataIsolationStrategy.withDefaults(List.of(
        new FieldRule(OrderEntity.class, "ownerId", ownerScopes)));
```

`ownerScopes` 是应用提供的 `Supplier<DataIsolationScope>`，读取本次可信范围。该规则与默认维度取 AND，不受内置维度忽略影响。

**按所属用户隔离**

`DataIsolationDimensions.USER` 匹配 `UserIsolationObject` 及其子接口 `SettableUserIsolationObject`。仅当实体的用户字段确实表示数据归属时才启用。用户 ID 由可信入口绑定，独立于当前登录账号和操作人。以下示例由 Flex 继续负责租户隔离。

```java
import com.wind.integration.core.context.DataIsolationContextHolder;
import com.wind.mybatis.isolation.DataIsolationScope;
import com.wind.mybatis.isolation.DataIsolationStrategy.FieldRule;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy;

import java.util.List;
import java.util.Map;

import static com.wind.integration.core.enums.DataIsolationDimensions.USER;

// 将此策略装入实际查询工厂。未绑定用户时，示例中的 of(null) 产生空范围。
FieldDataIsolationStrategy users = new FieldDataIsolationStrategy(List.of(
        FieldRule.forDimension(USER, "userId",
                () -> DataIsolationScope.of(DataIsolationContextHolder.getDataIsolationDimensionId(USER)))));

// 在请求入口绑定已核准的归属用户，回调结束后恢复外层值。
DataIsolationContextHolder.runWith(Map.of(USER, userId), query);
```

若还需 Wind 默认的租户、工作空间、环境和测试数据约束，将同一条规则传给 `withDefaults`。临时忽略 `USER` 只移除标注该维度的条件。普通 `new FieldRule(UserIsolationObject.class, "userId", userScopes)` 没有维度标记，忽略 `USER` 时仍生效。两种方式按需选用。接口本身不自动填充插入字段。

已有实体没有实现隔离接口时，可直接配置它的持久属性。例如 `LegacyOrderEntity` 保存 tenantId 和 organizationId：

```java
FieldDataIsolationStrategy fields = FieldDataIsolationStrategy.withDefaults(List.of(
        new FieldRule(LegacyOrderEntity.class, "tenantId",
                () -> DataIsolationScope.of(DataIsolationContextHolder.requireTenantId())),
        new FieldRule(LegacyOrderEntity.class, "organizationId",
                () -> DataIsolationScope.of(DataIsolationContextHolder.requireWorkspaceId()))));
```

此处用 require 方法，缺少可信归属时直接拒绝。两条普通字段规则始终取 AND，不响应内置 TENANT/WORKSPACE 忽略；需要该忽略语义时，实体须实现相应接口，并给规则标注维度。若实体已实现接口且只想改属性，使用前面的维度覆盖方式，避免无意叠加两条归属规则。

| 范围结果 | 生成条件 |
| --- | --- |
| `DataIsolationScope.of(100L)` | `column = ?` |
| `DataIsolationScope.ofValues(List.of(100L, 200L))` | `column IN (?, ?)` |
| `DataIsolationScope.of(null)` 或空集合 | `1 = 0` |
| `DataIsolationScope.UNRESTRICTED` | 本条规则不追加条件，其他规则继续执行。`unrestrictedScope()` 返回同一实例 |
| Supplier 返回 null 或抛异常 | 拒绝查询 |

默认规则取得的租户、工作空间或环境值为 null 时，`of(null)` 产生有效空范围。`TEST_DATA` 未绑定且没有继承值时取 `false`，会匹配正式数据。自定义 Supplier 直接返回 null 时缺少必要的范围结果，查询会被拒绝。

范围集合不可修改、不允许 null 元素，元素本身不做深拷贝。基础规则按实体属性的实际 Java 类型逐值校验，包括父类泛型实参和基本类型的包装类。String 属性不接受 Long 范围值。字段规则保留 `@Column` 声明的自定义 TypeHandler 及其显式 JDBC 类型，接入方须保证处理器能作确定性等值匹配。使用 `AbstractEncryptBaseTypeHandler` 子类的隔离属性在静态绑定时被拒绝。

Supplier 在每次查询中调用，应读取请求内已准备好的结果；不要在单例初始化时固定某个用户的范围，也不要在 Supplier 中再查权限库或递归调用受管 Mapper。基础规则和分组规则的单个字段 `IN` 最多接受 1000 个值，超限拒绝，不自动分批。还须核对数据库整条语句的参数上限。

平台操作获准读取多个目标租户时，可用 `FieldRule.forDimension(TENANT, "tenantId", targetTenantScopes)` 覆盖默认租户规则，让 targetTenantScopes 返回已校验的 `ofValues(...)`；保留其他维度。仅某类实体允许此范围时，使用实体级 FieldRule。目标实体未实现 TenantIsolationObject 时使用普通字段规则。账号归属、权限来源租户和目标数据租户应分别确定，不能用“忽略租户”代替一个有限的目标集合。

**正式运营和测试运营的读取范围**

若正式运营获准读取本租户的正式、测试及历史未分类数据，而测试运营只获准读取测试数据，覆盖内置的 `TEST_DATA` 读取规则。以下示例中的 `operatorAccess` 是宿主在认证后准备的可信资格。`requireTestOperator()` 对测试运营返回 true，对正式运营返回 false；身份缺失、资格未知或无权时抛异常。实体须实现 `TestDataIsolationObject` 并映射测试标记属性。

```java
FieldDataIsolationStrategy fields = FieldDataIsolationStrategy.withDefaults(List.of(
        FieldRule.forDimension(TEST_DATA, "testData", () -> {
            if (operatorAccess.requireTestOperator()) {
                return DataIsolationScope.of(true);
            }
            return DataIsolationScope.UNRESTRICTED;
        })));
```

以前面的 `OrderEntity` 为例，`testData` 映射到 `is_test`。测试运营只匹配 `is_test = true`。正式运营的查询省略测试标记条件，因此也能读到该列为 SQL NULL 的记录。两种查询都继续使用原业务条件，以及实体已配置的租户、工作空间等边界。显式请求正式数据或指定业务主体时，入口先依据该资格核验请求；测试运营指定正式数据或越界主体时直接拒绝。只有实际执行查询时才会调用规则供应者。这个读取配置与插入记录时使用的测试标记分别生效。

多个独立字段取 AND。若只允许 `(租户 A, 工作空间 X)`、`(租户 B, 工作空间 Y)`，分别配置两个 IN 集合会产生未授权的交叉组合；使用完整字段分组保留配对。

<a id="完整字段分组"></a>

**完整字段分组**

```java
import com.wind.mybatis.isolation.FieldDataIsolationStrategy;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.ConditionGroup;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.EntityGroupRule;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.FieldCondition;

import java.util.List;
import java.util.Set;

FieldDataIsolationStrategy grouped = FieldDataIsolationStrategy.grouped(List.of(
        new EntityGroupRule(OrderEntity.class, Set.of("tenantId", "workspaceId"), () -> List.of(
                new ConditionGroup(List.of(
                        FieldCondition.ofValues("tenantId", List.of(10L)),
                        FieldCondition.ofValues("workspaceId", List.of("100"))), List.of()),
                new ConditionGroup(List.of(
                        FieldCondition.ofValues("tenantId", List.of(20L)),
                        FieldCondition.ofValues("workspaceId", List.of("200"))), List.of())))));
```

沿用前面的 `OrderEntity`，工作空间值使用字符串，物理列为 `organization_id`。该示例生成 `(tenant_id = ? AND organization_id = ?) OR (tenant_id = ? AND organization_id = ?)`，参数依次为 `10L`、`"100"`、`20L`、`"200"`。本例只配置分组。下表列出已登记实体的 `groupsSupplier` 返回不同结果时的查询行为。

| 供应者返回值 | 分组结果 | 对查询的影响 |
| --- | --- | --- |
| `List.of()`，没有任何组 | `FALSE` | 没有允许的分支，受管实体的明细查询返回零行 |
| `List.of(ConditionGroup.unrestricted())`，包含一个空组 | `TRUE` | 组内没有约束。组间取 OR，其他合法分支无法再缩小范围 |
| 包含多个非空组 | 组内 AND，组间 OR | 满足任意一个完整分支即可通过分组条件 |
| 来源异常、null、未知字段或可信回调返回 null | 拒绝查询 | 即使其他分支恒真或恒假也必须拒绝 |

空列表会在该实体的查询中追加 `1 = 0`。聚合仍按原 SQL 计算。例如，无分组的单表查询 `SELECT COUNT(*) FROM t_order` 返回一行，值为 `0`。改查 `SUM(id)` 时返回一行，值为 `NULL`。按 `tenant_id` 分组计数时，没有分组结果，返回零行。

运行时供应者应读取已准备好的完整范围。分组结果始终与原业务条件、`baseRules` 和其他适用策略取交。基础边界也可用独立的 `withDefaults(...)` 策略配置。分组不响应内置维度忽略。

- `EntityGroupRule` 按实体类型精确匹配，同一实体不得重复登记。启动时只校验静态根属性白名单 `allowedProperties`，不调用 `groupsSupplier`。不同实体映射同一张表且采用精确实体分组时拒绝，不能选择某个实体的范围代替另一个。
- 每个 SQL 叶只调用一次 `groupRule.groupsSupplier().get()` 读取完整分组。UNION 各叶仍使用各自的 `QueryContext`，不缓存请求分组或生成后的别名条件。组内字段可重复，同属性的两条条件仍是 AND，不覆盖或并值。
- `FieldCondition.ofValues(property, values)` 的值集合为空时，该字段条件为 FALSE，单值为等式，多值为 IN。值不能含 null。`isNotNull(property)` 只表达字段非空，接入方须确认这足以证明所需归属或关联存在。
- 新分组字段依据真实实体字段类型绑定：类型已匹配的值直接使用；字符串引用经 Spring 转换后必须能还原为同一文本。`"001"` 映射 Long 字段失败，映射 String 字段仍为 `"001"`；不匹配的非字符串值失败。基础 `FieldRule` 不执行这种字符串转换。
- ConditionGroup.trustedConditions 接收可信 `Function<QueryContext, Condition>`，可以提供[用关系表约束读取](#用关系表约束读取)支持的完整关系叶。关系条件需使用真实外内关联，context 与选择条件若要求同一关系行，必须在一个 EXISTS 内共同表达；回调自行按已知关系字段绑定参数，不通过字段反射猜关系结构。
- `resolveRelation` 只执行 baseRules，不调用分组 Supplier，也不递归套用根资源分组。内表的租户/工作空间等基础边界仍执行；分组不代替基础边界登记。

#### 复用完整分组条件

| 调用 | 生成的条件 |
| --- | --- |
| `field.toCondition(context)` | 解析一个可信的 `FieldCondition`，使用实际表别名、列映射和字段类型。属性名由应用指定 |
| `group.toCondition(context, allowedProperties)` | 校验字段白名单，组内取 AND。空组返回 `1 = 1` |
| `ConditionGroup.anyOf(context, allowedProperties, groups)` | 按顺序校验所有组并取 OR。空列表返回 `1 = 0` |

当字段和可信条件都为空时，`group.isUnrestricted()` 返回 `true`。即使存在这样的组，也会先校验所有同级分组。策略的 `resolve` 随后省去恒真并集，保留基础规则和其他策略。

按主键限定一批订单时，在查询回调中使用当前 `context`。应用提供本批目标 `orderIds`、已登记属性集合 `allowedProperties` 和完整授权分组 `grantedGroups`。

```java
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.ConditionGroup;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.FieldCondition;

Condition targets = FieldCondition.ofValues("id", orderIds).toCondition(context);
Condition granted = ConditionGroup.anyOf(context, allowedProperties, grantedGroups);
Condition visible = targets.and(granted);
```

主键条件约束整个授权并集。上述方法只构造参数化条件，不执行查询。拦截器还会校验关系结构和占位符，并追加已配置的租户等独立基础隔离。

`Condition.and(other)`、`or(other)` 保留两侧完整分组与参数顺序。`not()` 表达“没有命中该条件”，生成 `(原条件) IS NOT TRUE`：原条件为 FALSE 或 SQL UNKNOWN 时均为真，原条件为 TRUE 时为假。因此字段为 NULL 且比较结果为 UNKNOWN 时，取补集后仍会保留该记录；这与普通 SQL NOT 不同。完整分组的编译、来源和结构校验不能因旁边有恒真或恒假条件而省略。


### 临时忽略查询维度

在已经授权的管理操作中，可临时忽略一个或多个内置维度：

```java
import com.wind.integration.core.context.DataIsolationQueryIgnoreHolder;

import static com.wind.integration.core.enums.DataIsolationDimensions.ENVIRONMENT;
import static com.wind.integration.core.enums.DataIsolationDimensions.TEST_DATA;
import static com.wind.integration.core.enums.DataIsolationDimensions.WORKSPACE;

DataIsolationQueryIgnoreHolder.runIgnoring(() -> {
    orderMapper.selectListByQuery(query);
}, ENVIRONMENT, TEST_DATA);

List<OrderEntity> rows = DataIsolationQueryIgnoreHolder.callIgnoring(
        () -> orderMapper.selectListByQuery(query), WORKSPACE);
```

回调在前，维度在后。嵌套调用合并忽略项，重复值只算一次，空参数不新增忽略项；正常或异常退出都恢复外层状态。`callIgnoring` 原样抛出 Callable 的受检异常，调用处须处理或声明 `throws Exception`。忽略集合在作用域内不可变，绑定由 ScopedValue 自动恢复；不再提供 `clear()`，旧的手动清理调用应删除。需要恢复隔离的查询放到忽略回调之外。

FieldDataIsolationStrategy 对被忽略维度跳过 Supplier 与条件生成，但仍检查实体映射。普通字段规则、其他策略和原业务 WHERE 继续生效；迁移期间残留的 Flex 原生租户条件也不会删除。忽略同样作用于关系内表上的字段策略，也不会扩大 SQL 语法支持范围。

忽略不改变当前归属，不关闭插入监听器，也不自动传播到新线程。平台线程、虚拟线程和结构化子任务都须自行显式开启忽略作用域；虽然结构化子任务会继承 ScopedValue 绑定，本组件会核对创建线程，避免把父线程的忽略状态带入子任务。需要同时读正式和测试数据时，可以在授权后忽略 TEST_DATA，或配置显式多值范围；“忽略”本身不授予访问权限。

### 隔离策略的抽象与扩展

#### 定性与职责

[DataIsolationStrategy](../../extends/mybatis-flex-extends/src/main/java/com/wind/mybatis/isolation/DataIsolationStrategy.java) 是 DAL 读取约束的扩展接口：针对适用实体，将本次可信上下文或已校验范围转换为参数化查询条件。它回答“这次读取要追加哪些行级约束”。租户归属、工作空间边界、业务数据权限都可以通过这一接口提供条件。

接口以实体元数据和查询目标为输入，没有要求资源类型、角色模型或内置隔离接口。`FieldDataIsolationStrategy` 提供基础字段 AND 和完整字段分组，也可组合已有可信关系 Condition。先复用该实现；只有其合同不能承接的读取语义才需要其他策略，不为角色或资源类型另建 SQL 编译实现。

策略属于可信应用代码。它可以生成受支持的 SQL 谓词，但不承担身份认证、功能授权、角色解析、前后置业务校验、写控制、列权限或脱敏；这些能力由各自负责的模块提供。将权限范围转成查询条件，是完整权限流程中的读取执行环节。

| 参与者 | 持有的职责 |
| --- | --- |
| 权限及业务模块 | 确认主体、动作、授权作用域和引用有效性，准备可用范围；执行必要前后置校验和写控制 |
| 上下文与范围提供者 | 提供本次归属或已解析范围，管理其生命周期，不在 SQL 拦截过程中重做授权查询 |
| `DataIsolationStrategy` 实现 | 决定适用实体，将范围解释为读取条件，明确根表与关系内表的语义 |
| `DataIsolationQueryInterceptor` 及内部重写器 | 发现实体、选择和排序策略、检查 SQL 形态、组合条件、绑定参数并处理查询缓存键 |

`DataIsolationContextHolder` 保存内置归属值；`DataIsolationQueryIgnoreHolder` 保存临时忽略的内置维度。两者都不承载业务角色与完整权限范围。自定义策略是否消费这些上下文，由自身契约决定，拦截器不会因设置了忽略状态就跳过全部策略。

#### 静态匹配与本次求值

| 方法 | 契约 |
| --- | --- |
| `supports(EntityMetadata)` | 只依据实体类型及列映射判断适用性；结果可缓存，不读取请求范围 |
| `mappingSignature(EntityMetadata)` | 同名物理表的静态映射比较依据，默认使用完整实体元数据。只有隔离语义相同才可共享签名 |
| `resolve(QueryContext)` | 为当前根表返回参数化条件；空列表不追加，异常拒绝 |
| `resolveRelation(QueryContext)` | 为可信策略生成的关系内表提供标量约束；默认拒绝，见[用关系表约束读取](#用关系表约束读取) |
| `getOrder()` | Spring Ordered 顺序，越小越早；默认 0，同值保持输入顺序 |

工厂建立实体索引时调用 supports，固定该实体适用的策略；每次读取再调用这些策略的 resolve。因此不能根据当前登录人、有无权限或临时忽略来返回 supports=false，否则请求状态会混入静态匹配结果。实体受本策略保护时应保持匹配，具体空范围或错误在求值阶段表达。

UNION 的各分支分别调用根查询策略，同一实体出现多次也会分别求值；每个 QueryContext 使用所在分支的实体及别名。供应者应读取入口准备好的同一份范围快照，不应因调用次数改变返回值。派生表外层只保留原计数、过滤和分页，隔离条件加在内层实际读取物理表的位置。

根表与内表分开求值，是因为两种查询承担不同责任。例如读取员工列表时，部门表可以只用于证明员工的部门归属；它仍须满足租户和团队边界，但不一定适用“用户可以浏览哪些部门资料”的独立权限。直接复用内表的全部根表策略会错误缩小员工范围，直接跳过内表策略又可能丢失基础边界。resolveRelation 要求每个适用策略明确声明这一行为；未实现时默认拒绝，不能把不明确的处理当作放行。

| 策略结果 | 含义 |
| --- | --- |
| `supports` 返回 false | 实体不属于本策略的保护对象，不是本次请求无权限 |
| 返回空 `List<Condition>` | 本策略在当前场景不追加条件，其他策略继续执行 |
| 返回 `Condition.of("1 = 0")` | 有效空范围，本次读取没有可见记录 |
| 返回多个 Condition | 每一项都必须成立 |
| 返回 null 或抛异常 | 查询失败，不能回退为无条件查询 |

#### 输入模型与条件组合

接口内的几个类型分别承载静态事实、查询目标和执行结果，不要求调用方统一转换成某一种 Rule：

| 类型 | 内容与用途 |
| --- | --- |
| `EntityMetadata` | 实体类型与 Java 属性到物理列的映射，用于静态适用性与字段校验 |
| `QueryContext` | statement ID、物理表、当前别名/限定名及实体元数据；`column(property)` 生成当前表的列引用 |
| `Condition` | SQL 谓词与按占位符顺序排列的参数值，是策略与执行器之间的结果契约 |
| `Condition.TypedValue(value, javaType, typeHandler, jdbcType)` | 显式指定参数的 Java 类型、处理器类型和可选 JDBC 类型。原始值可为 null |
| `FieldRule` | 可复用的字段规则值对象：目标类型、Java 属性、范围 Supplier、可选内置维度；不是所有策略的必需输入 |

普通列在 `Condition.values()` 中保留原始值。字段策略为显式声明自定义处理器的列生成 `Condition.TypedValue`。绑定时优先使用当前 MyBatis 工厂已登记的该类型处理器实例，未登记时才按 Java 类型和处理器类型创建实例。

FieldRule 本身不决定 AND/OR、覆盖或忽略，消费它的策略负责这些语义。FieldDataIsolationStrategy 的基础 FieldRule 按 AND 执行。`EntityGroupRule` 的完整分组在组内 AND、组间 OR，最后再与基础规则 AND。元数据映射及 Condition 参数列表会复制为不可修改集合，但参数对象本身不做深拷贝。

`getOrder()` 只控制策略执行顺序。各策略及其返回的多个 `Condition` 都取 AND。需要 OR 时，在同一个条件中保留完整分组。

```java
return List.of(Condition.of(
        "(" + context.column("ownerId") + " = ? OR " + context.column("id") + " = ?)",
        currentUserId, selectedOrderId));
```

最终查询为 `原业务条件 AND 基础隔离 AND (owner_id = ? OR id = ?)`。不要将两个 OR 分支拆成两个策略或两个返回元素。`Condition.sql` 由可信代码构造，业务值按占位符顺序放入 values；不能拼入前端提供的表名、属性名或 SQL。

`QueryContext.column(property)` 使用当前查询别名和实体列映射，适合生成根表列引用。参数只使用 `?`，数量须与值一致，禁止命名参数、固定索引参数和尾随语句。

#### 如何增加一个策略

先判断现有字段规则与 grouped 分组入口是否足够。属性名、允许值或独立字段约束使用 FieldRule；完整并集、重复属性交集或可信关系叶使用 grouped。仅在这些合同不能覆盖的读取语义出现时，再实现 DataIsolationStrategy。

扩展实现先用 supports 明确实体覆盖，再在 resolve 中读取本次可信范围、检查必要输入并返回条件。若实体还会出现在其他策略生成的关系内表中，须同时定义 resolveRelation；只用于根表时可以保留默认拒绝。最后通过真实 Mapper 验证正确结果、有效空范围、缺少输入、范围切换与查询缓存，不只断言生成的 SQL 字符串。

有多个策略时，在装配处显式传入完整集合：

```java
@Bean
public DataIsolationQueryInterceptor dataIsolationQueryInterceptor(
        List<DataIsolationStrategy> strategies) {
    return new DataIsolationQueryInterceptor(strategies);
}
```

应用将所需的字段策略、自定义策略分别声明为 Bean，拦截器只使用传入的完整集合。内置接口识别既可由显式 `FieldRule.forDimension` 启用，也可由 `withDefaults` 一次选择四个默认维度。原无参构造调用须迁移到这些显式入口；同一维度不要重复配置多份字段策略，否则条件会叠加。

策略通常是共享单例，配置应不可变、实现应线程安全；请求范围只在 resolve/resolveRelation 阶段获取，不保存在全局变量中。SQL 解析、参数重排和缓存键处理由插件负责，策略无需修改 BoundSql 或替换 Executor。

### 数据权限查询隔离

数据权限策略消费已经确定的资源可见范围，将约束落实到普通 Mapper 查询。业务查询无需逐处拼权限条件；权限策略保留上游已经裁决的完整分支，与独立基础边界共同执行：

```text
原业务条件
AND 租户、工作空间等基础边界
AND（同一资源、同一授权作用域内的有效权限分支并集）
```

权限模块先核对主体、应用和授权分配的工作空间，选出本次操作适用的规则。例如专属规则优先、通用规则仅兜底时，命中专属规则后就不再加入通用规则。Wind 执行上游裁决后的条件。完整分支内部可以取 AND，合法分支之间可以取 OR；不能先把各维度分别合并再组合，否则会形成原授权不存在的交叉配对。多个角色的结果应先由上游裁决，再交给权限策略；不能为每个角色安装一个策略，否则会被 AND 成交集。

查询链路分为三个责任明确的步骤：权限入口确认本次操作并准备范围；权限策略通过供应契约取得范围、转换条件；拦截器在列表、计数、聚合和分页之前执行这些约束。供应者读取已经准备好的结果，不在 resolve 中查询角色表、调用远程权限服务或重新解析部门树。查到记录仍不代表已经取得修改、删除或其他动作权限。

**常见业务场景如何落地**

| 场景 | 范围准备与查询表达 | 必须保留的边界 |
| --- | --- | --- |
| 指定租户、用户、团队、员工、发卡行或工单记录 | 校验稳定引用后，按该资源的 ID 属性生成等值/IN | 指定对象不能跨出可信目标范围；资源与实体映射由所属模块登记 |
| 本人处理或指定用户处理的工单 | 将可信用户 ID 映射到当前 handlerId | 协作人、候选人不等于当前处理人 |
| 本人提交或指定用户提交的工单 | 将实际提交账号 ID 映射到 creatorId | 代客对象、登记员工不能替换实际提交账号 |
| 指定租户内的工单 | 将合法目标租户集合映射到 tenantId | 该 DATA 分支仍与独立目标租户边界取 AND |
| 本人所在部门或指定部门的员工 | IAM 解析部门 ID 集合，权限策略生成当前任职 EXISTS；可与指定员工 ID 取 OR | 员工读取另有独立租户、当前团队约束，无 DATA 时也要执行 |
| 部门仅当前节点或包含后代 | 请求准备阶段按当前树解析 NODE_ONLY/SUBTREE，保留根引用与层级定义 | 不包含兄弟节点，不保存后代快照；下次请求重新解析才能反映树变化 |
| 无适用 DATA、多个角色贡献 DATA | 应用按资源和操作裁决。需要拒绝调用时由权限入口报错 | [分组列表为空](#完整字段分组)时分组条件为假，包含一个空组时分组条件为真。基础边界始终生效 |

这些是查询表达示例，不是产品允许配置的白名单。哪些资源、模式和维度组合合法，由权限产品及其解析入口决定；非法、退役或未知定义必须在那里拒绝，不能静默丢弃后变成无绑定。Wind 不需要为每种业务条件新增策略接口。

原业务筛选会继续取 AND。例如工单列表原先要求“我是处理人、协作人或候选人”，再加“本人提交”的 DATA 条件后，只会得到两者交集。接入方须按该列表的业务用途确认结果，插件不会自动取消原筛选。

**与应用权限模块对接**

应用权限模块确定当前主体、授权来源、作用域和 READ/WRITE 用途，业务模块提供对象归属与有效关系。读取适配将允许范围转换为完整字段分组，普通列与参数由 Wind 生成，复杂关系通过可信 Condition 回调提供。权限应在查询前准备好，SQL 拦截阶段只消费这次结果。

例如两条已裁决读取分支为“T1 的合规工单”与“T2 的充值工单”，应整体传入：

```sql
(tenant_id = ? AND ticket_type = ?) OR (tenant_id = ? AND ticket_type = ?)
```

参数保持对应分支的顺序；不能改成两个独立的 IN 集合，也不能把分支内字段分别 OR。实际条件中的列限定名由 QueryContext.column 取得，值始终参数化绑定。

以正向授权为例，`READ_ONLY` 贡献读范围，`READ_WRITE` 同时贡献读和写范围。租户 T 全部只读、其中团队 A 可读写时，T 内均可读，只有 A 可写。反过来，已有 T 全部可写，再授予 A 只读，也不会撤销原来的写权限。

单条授权若排除了某些对象，应在该分支内表达，其他有效授权仍可命中。所有授权都必须遵守的限制应在分支外取交。禁止自审等动作限制由业务在办理时核验，不应从查询列表中直接删去申请人有权查看的记录。

员工部门、工单处理人等关系，由数据所属模块登记真实字段、有效期和目标边界，并在权限准备阶段核对有效性。应用将范围供应者与策略接入实际 SqlSessionFactory 后，还需用自身的业务入口验证读取范围、写入授权和关系变化。

例如，应用采用“当前任职”模型时，可将有效区间定义为 `beginTime <= CURRENT_TIMESTAMP` 且 `endTime IS NULL OR CURRENT_TIMESTAMP < endTime`，并与员工、任职关系和部门各自的租户／团队边界共同约束。部门根节点及是否包含后代在请求准备阶段解析；查询期间读取已准备的部门集合，避免在条件回调中访问部门树。这是应用的业务约定，只用于确实要求当前任职的查询，不是 Wind 自动附加的规则。

#### 为本次查询附加条件

已有完整分组需要进一步限定某一次查询时，可用 `DataIsolationQueryInterceptor.addCondition(wrapper, entityType, conditionFactory)`。它将可信回调附在最终 QueryWrapper 上，与原业务条件及全部隔离策略取 AND；重复调用继续累加，不替换已有读取范围。

下面沿用 OrderEntity 和已登记的 orderMapper。allowedOrderIds 是权限入口已校验的 `List<Long>`，在执行期间保持不变；空列表表示本次没有允许的订单。orderMapper 必须属于安装了该拦截器的实际 SqlSessionFactory。

```java
import com.mybatisflex.core.query.QueryWrapper;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.FieldCondition;
import com.wind.mybatis.plugin.DataIsolationQueryInterceptor;

FieldCondition selected = FieldCondition.ofValues("id", allowedOrderIds);
QueryWrapper query = DataIsolationQueryInterceptor.addCondition(
        QueryWrapper.create(), OrderEntity.class, selected::toCondition);
long visibleCount = orderMapper.selectCountByQuery(query);
```

该计数仍受全部基础边界和读取策略约束，只表示本次条件下可见的记录数，不是写授权结论。回调使用实际查询的 QueryContext 生成参数化条件，不执行 I/O，也不接收外部 SQL；QueryWrapper 携带的条件随该对象保留，不应跨请求复用可变授权闭包。

- entityType 按精确实体匹配，条件应用于全部匹配的物理表叶查询，包括 UNION 中的每个匹配分支；不应用于关系内表。实体必须在当前工厂登记，且出现在实际叶查询中，否则拒绝。
- 条件附在最终根查询对象上。Flex 计数产生的单一 FROM 派生包装会保留条件。若带条件的对象也出现在投影、WHERE、HAVING、UNION 子分支、JOIN 表、ON 或 WITH 子查询中，插件会拒绝查询，命中改写缓存时也会检查。
- 参数须为 QueryWrapper，或通过 `FlexConsts.QUERY` 保存查询对象，沿用 Flex BaseMapper 参数协议。其他参数名绑定的 QueryWrapper 或其子查询携带附加条件时拒绝执行。普通自定义参数不受影响，同一根对象的 MyBatis 参数别名按对象身份去重。
- 普通模式下，已登记但没有匹配常驻策略的实体也会执行附加条件，即使相同 SQL 已缓存也会校验并执行本次条件。严格模式仍要求实体匹配策略或明确声明为公共实体，附加条件不替代分类。

### 用关系表约束读取

可信策略生成的关系条件与手写 SQL 的支持范围不同。下面以“本人负责的订单，或本人参与的订单”为例：

```java
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.ConditionGroup;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.EntityGroupRule;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.FieldCondition;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

static FieldDataIsolationStrategy orderVisibility(Supplier<Long> preparedUserIds) {
    return FieldDataIsolationStrategy.grouped(List.of(new EntityGroupRule(
            OrderEntity.class, Set.of("id", "tenantId", "ownerId"), () -> {
                Long userId = Objects.requireNonNull(preparedUserIds.get(), "缺少可信用户");
                ConditionGroup owned = new ConditionGroup(
                        List.of(FieldCondition.ofValues("ownerId", List.of(userId))), List.of());
                ConditionGroup member = new ConditionGroup(List.of(), List.of(query -> {
                    String outer = query.qualifier().replace("`", "").replace("\"", "").replace("[", "").replace("]", "");
                    String alias = "member".equalsIgnoreCase(outer) ? "member_scope" : "member";
                    return Condition.of("EXISTS (SELECT 1 FROM t_order_member " + alias
                            + " WHERE " + alias + ".order_id = " + query.column("id")
                            + " AND " + alias + ".tenant_id = " + query.column("tenantId")
                            + " AND " + alias + ".user_id = ?)", userId);
                }));
                return List.of(owned, member);
            })));
}
```

`orderVisibility` 使用 `grouped(groupRules)`，只提供 DATA 分组。订单和成员实体均须登记 BaseMapper，并分别配置基础隔离。示例中成员表为 `t_order_member`，列名来自业务模块，用户 ID 通过参数绑定。若关系还有有效期、状态或团队要求，须在同一条关系记录上核对。

**允许范围与同一归属要分别验证。** 假设租户 101、102 均可见，两边都有订单 8，只有 102 存在当前用户的成员关系。只按订单号关联会让 101 的订单也命中，因此示例还要求内外表租户相等。Wind 追加的内表不一定已有 Flex 租户条件，须为成员实体配置独立的基础字段规则。

使用 `NOT EXISTS` 前先确认必要的关系事实完整可查。若内表范围为空，子查询始终查不到行，取反后所有外层记录都满足这个条件。只有业务确认排除集合确实为空时才能这样处理。缺少必要身份、范围加载失败或无法核实关系时应抛错。供应者直接返回 `null` 会拒绝查询，`DataIsolationScope.of(null)` 却会产生空范围，不可用于表示上述失败。标量 `Condition.not()` 也会把 SQL 的 UNKNOWN 视为未命中。

插件校验关系结构后，对每一层内表的全部适用策略调用 resolveRelation，将返回条件 AND 到对应 EXISTS 的 WHERE 中。原策略参数与内表参数最后按完整 SQL 的占位符顺序绑定。根可信条件可以包含下述受控两层关系，但 resolveRelation 返回的条件仍须为标量约束，不能再次生成子查询。

| 内表策略 | 关联读取行为 |
| --- | --- |
| `FieldDataIsolationStrategy` | 只复用基础字段规则及显式忽略语义；不读取或应用完整分组 |
| 自定义策略未覆写 `resolveRelation` | 拒绝关联查询 |
| 自定义策略返回标量条件 | 条件全部 AND 到内表 WHERE |
| 自定义策略明确返回空列表 | 仅该策略在关系场景不追加条件 |
| 返回 null、抛异常，或返回条件再次含子查询 | 拒绝查询 |

例如，业务权限策略可以明确声明“内表只是参与目标资源判断的关系事实，不作为独立资源再次应用 RBAC”：

```java
@Override
public List<Condition> resolveRelation(QueryContext context) {
    return List.of();
}
```

只有该策略的责任确实如此时才采用。其他基础边界仍须执行，不能为消除异常让所有策略一律返回空。上例字段分组不应用于订单作为关系内表的场景；必须另外配置所需基础边界。

策略生成的关系条件限于：

- 最多两层 `EXISTS (SELECT 1 ...)`，允许 AND、OR、括号、NOT 及 `IS NOT TRUE` 布尔位置；第三层、CASE、比较表达式或函数中的关系子查询拒绝。
- 内表须有已登记 BaseMapper、明确且不遮蔽外层的别名；列须带表限定并匹配登记元数据，不支持跨 schema。
- 每层 WHERE 必须有独立成立的“直接父层列 = 当前内表列”条件。只在 OR 分支里出现的等式不算有效关联；第二层仅关联根表而没有关联直接父层，也会拒绝。
- 每层子查询最多一个 JOIN/INNER JOIN，且有一个 ON 条件。不支持外连接、标量子查询、UNION、CTE、分组、排序、分页或锁。

这些能力仅适用于可信策略或 addCondition 生成的条件，原业务 SQL 的 EXISTS 仍遵循下节的独立限制。插件核对的是 SQL 结构和已登记策略，不推断完整业务归属。表已登记、SQL 能执行，都不能代替关系提供者对租户、团队、有效期等必要条件的定义。

### 查询覆盖范围与失败行为

下表中的“受管表”指当前工厂有 BaseMapper 元数据、且至少一个策略适用的表。查询返回实体、DTO 或标量不改变保护对象；通过受支持查询导出数据，也使用相同约束。

| 查询形态 | 行为 |
| --- | --- |
| 受管单表的列表、详情、COUNT/SUM、DTO、别名、原 WHERE 中的 OR | 在业务条件之外追加隔离，保留原分组 |
| 单表 GROUP BY/HAVING、排序、LIMIT/OFFSET、foreach、游标 | 在聚合、分页前应用隔离，保留参数映射 |
| 单表叶查询组成的 UNION、UNION ALL、UNION DISTINCT | 每个分支独立隔离，保留去重、重复记录及外层排序/分页；其他集合运算拒绝 |
| `FROM (SELECT ...) alias` 派生包装，包括内层 UNION 和多层计数包装 | 隔离内层物理表叶查询，外层计数、过滤、聚合、排序、分页保持；派生表须有别名 |
| 可信策略生成的相关 EXISTS | 按[用关系表约束读取](#用关系表约束读取)执行内表约束 |
| 原业务 SQL 中的有限 WHERE EXISTS | 按下文规则执行，关系边界由原 SQL 提供 |
| 受管的顶层 JOIN、投影/排序等表达式子查询、CTE、INTERSECT/EXCEPT、LATERAL、SELECT INTO、PREWHERE/QUALIFY 或 LIMIT BY | 拒绝；忽略所有维度也不放宽语法限制 |
| ResultMap 的嵌套 select、懒加载，包括 discriminator 分支 | 一律拒绝，入口表未受管也一样 |
| 未登记表或所有策略均不匹配的表 | 未附加本次查询条件时，普通模式保留直通；严格模式要求已登记且匹配策略，或明确声明为公共实体 |
| INSERT、UPDATE、DELETE | 插件直通，写控制另行执行 |

原业务 SQL 的 EXISTS 只允许 SELECT 1，最多一个 JOIN/INNER JOIN。内表须在同一工厂登记且没有任何适用的 Wind 隔离策略，不支持 schema、重复别名、内部嵌套、分组、排序、分页或锁。业务负责关联条件及内表边界，此路径不会调用 `resolveRelation`。

从叶查询的 WHERE 到 EXISTS 之间，只允许单表达式括号、`AND`、`OR`、`IS TRUE` 和 `IS NOT FALSE`。例如 `WHERE NOT r.deleted AND EXISTS (SELECT 1 FROM public_records p WHERE p.id = r.id)` 可以执行，因为 NOT 只作用于并列条件。插件拒绝 `NOT EXISTS`，也拒绝用 NOT、XOR、比较、`IS NULL`、`IS FALSE`、`IS NOT TRUE`、CASE 或函数包裹 EXISTS，包括 `(EXISTS (...)) = 0` 和 `IF(EXISTS (...), 0, 1)`。

派生与 UNION 组合中的物理表叶节点都须有实体映射；混合公共与受管分支时，公共分支保留原结果，受管分支各自过滤。允许的原 SQL EXISTS 可以位于叶查询的 WHERE；不能将受管表藏在投影、外层 WHERE 子查询、排序表达式或未支持的 JOIN 中。所有原始及新增参数在改写结束后统一按 SQL 顺序绑定。

例如 `SELECT COUNT(*) FROM (SELECT id FROM t_order WHERE state = ?) orders` 会先在 t_order 查询中追加隔离，再计数；无需把 tenantId 投影到外层。UNION 两个不同实体时，各自使用自己的字段映射和策略，不能只给首个分支加条件。

以下是 `SelectIsolationRewriterTests` 中的改写示例。实体的 tenantId 映射到 tenant_id，本次允许的租户为 10：

```sql
-- 输入 SQL，参数依次为 [1, 3, 5, 0]
SELECT r.id FROM protected_records r
WHERE r.id = ? OR r.id = ?
ORDER BY r.id LIMIT ? OFFSET ?

-- 改写后的 SQL，参数依次为 [1, 3, 10, 5, 0]
SELECT r.id FROM protected_records r
WHERE (r.id = ? OR r.id = ?) AND ((r.tenant_id = ?))
ORDER BY r.id LIMIT ? OFFSET ?
```

原 OR 条件作为整体保留，租户值用占位符绑定，分页参数仍对应原值。允许多个租户时生成 `IN (?, ...)`，空范围生成 `1 = 0`，不限范围则不追加该维度条件。该测试类直接比较完整 SQL 和按占位符顺序解析出的参数值，覆盖无 WHERE、OR 与分页、多值、空范围、不限范围、UNION ALL 及派生 COUNT；集成测试另在 H2 中验证实际查询结果。

普通模式的未受管查询、严格模式的已登记公共查询，在没有附加本次查询条件时通常直通，但仍经过语法解析和全局结构检查：JSQLParser 5.4 无法解析的 SELECT、嵌套查询映射、TABLE 查询简写、管道式 FROM 查询及含 INSERT/UPDATE/DELETE 的 CTE 会报错。严格模式还拒绝所有 CTE 和未知表。已登记单表的相同语句可复用下述改写骨架。

原 SQL 和策略条件都检查完整词法 token，包括分号后的尾注释。当前拒绝 MySQL/MariaDB 可执行注释（`/*! ... */`、`/*M! ... */`）、嵌套块注释、`//` 注释、不满足空白要求的 `--text`，以及字符串和引用标识符之外的 `#`。这些形式在解析器与数据库之间可能有不同含义，不能原样放行，也不会通过删除内容来改变查询语义。公共查询、不限制范围和临时忽略同样执行此检查。

普通块注释、合法 `-- ` 行注释和优化器提示继续支持；字符串、反引号或双引号标识符中的注释标记不按注释处理。单条语句可以带结尾分号及普通尾注释；分号后出现第二条语句或其他 SQL token 会拒绝。MySQL 的 `#` 行注释应改用 `-- ` 或普通块注释，不要依赖框架猜测数据库方言。

原 SQL 和新增条件中的字符串只接受标准单引号，引用标识符只接受成对的反引号或双引号。内部同类引号须双写，紧邻定界符的奇数个反斜杠会被拒绝。普通路径中的反斜杠不受影响。跨方言文本请使用参数绑定。

- SQL 关键字可紧邻引号，例如 `LIKE'A%'`、`AND'x'='x'` 和 `` SELECT`id` FROM`t` ``。非关键字标识符和数值紧贴引号时拒绝，例如 `e'...'`、`N'...'`、`_utf8mb4'...'`。
- 拒绝 `$$...$$`、`$tag$...$tag$`、`q'[...]'`、`U&'...'`、`U&"..."` 及跟在引号内容后的 `UESCAPE`。

动态表名、分表、视图、同义词、无实体映射的标量 SQL，以及直接 JDBC、其他 ORM、存储过程不属于保护契约。表名按简单名称匹配，不支持按 schema 分权；部署时固定 schema/search path，避免同名表混淆。StatementType.STATEMENT 不在已验证范围内。

每个工厂独立建立 BaseMapper 实体索引；同实体多个 Mapper 去重，同名表映射冲突或属性错误会报错。元数据按 Mapper 数量变化刷新，不用于运行时热替换策略配置。新增受保护实体、工厂或查询入口时，应重新核对登记与策略覆盖。

### 读写配合、缓存与性能

**读取和写入使用同一归属来源**

查询插件只处理 SELECT。Flex 插入适用实体时，[已注册的插入监听器](mybatis-flex.md#insert-listeners)按当前归属填充字段。环境缺失或为空白时拒绝插入。租户、工作空间缺少对应上下文时保留实体值，业务入口负责校验预填归属。测试标记未绑定且没有继承值时填充 `false`。

写入目标由本次操作的可信上下文确定。要求归属的新增操作先核实归属，再执行插入，由 Flex 触发已注册的监听器。查询插件对 INSERT、UPDATE、DELETE 直通。修改、删除时应在实际写入条件中保留目标归属、状态和必要的版本约束，并检查影响行数。

批量操作应先确认完整、非空的目标集合，逐个或分批核对所有目标的写权限。要求整批成功时，在同一事务内执行，任一目标无权或写入结果不符就拒绝或回滚。不能用受读权限过滤后的剩余 ID 代替原目标集。

**范围变化与查询缓存**

隔离检查发生在 MyBatis 查询缓存命中前，新增条件与参数进入缓存键；六参数 Executor 查询在改写后重建 CacheKey。即使 SQL 不变，三个入口也会固定已检查的 BoundSql，避免下游插件再次生成不同的动态 SQL。不同的隔离参数可以区分缓存，但关系表变化、权限撤销或 CURRENT_TIMESTAMP 推移未必改变参数，不能自动使旧结果失效。

对于任职、成员关系、到期时间或撤权会影响可见范围的应用，建议先采用以下配置，再验证是否有必要引入结果缓存：

```yaml
mybatis-flex:
  configuration:
    local-cache-scope: statement
    cache-enabled: false
```

自建工厂时，在创建 SqlSession 前对其 Configuration 设置 `setLocalCacheScope(LocalCacheScope.STATEMENT)` 和 `setCacheEnabled(false)`。上述配置作用于整个工厂；多工厂应用须分别核对，不能只修改未被业务使用的默认工厂。

STATEMENT 限制一级缓存跨查询复用，cache-enabled=false 关闭 MyBatis 二级缓存。只关闭其中一个仍可能得到旧结果：SESSION 会话可以继续命中本地缓存；二级缓存则可能在新会话中复用旧关系判断。需要保留其他 Mapper 的二级缓存时，须保证受影响的读取不使用二级缓存，并验证关系表更新、到期及撤权的失效机制。只设 TTL 仍会留下过期前的旧权限窗口。

应用还须更新请求范围快照，并管理 Redis 等业务结果缓存；这两个 MyBatis 配置不会处理它们。元数据和单表改写骨架均不缓存查询结果或请求范围。

关闭查询缓存不改变数据库事务的快照语义。使用短生命周期 SqlSession 与适当的事务范围；长事务、已打开游标和已返回结果不会因关系变化自动撤回。要求执行时重新确认权限的操作，应在业务入口重判，不能把“每次查数据库”理解为任何时刻都能立即撤权。游标须在原授权范围内消费并关闭。

**查询成本**

原 SQL 首次解析使用模块共享的原生线程池，核心和最大线程数均为 `Math.max(4, Runtime.getRuntime().availableProcessors())`，等待队列容量为 2048。守护平台线程不继承请求上下文，空闲 60 秒可回收。Mapper 元数据刷新不重建解析池。队列满时拒绝解析，不在调用线程兜底执行，也不退回未隔离 SQL。

JSQLParser 5.4 的原 SQL 解析超时覆盖排队与执行时间；超时或调用线程中断会取消任务，中断标志保留。策略条件的 parseCondExpression 沿用同步解析方式，不承诺与原 SQL 共享同一超时。每次实际解析都独立创建 Parser 和 AST。

原参数的根属性名在每次查询中建立索引，字段和关系条件共用，避免每个新增参数重复扫描所有原参数；点号、数组下标、additionalParameters 与 Value 后缀的冲突避让保持一致。

每个拦截器用 Caffeine 缓存最多 32 个重写器，以工厂的 `Configuration` 实例为弱键。工厂仍在使用时，GC 不会单独清掉重写器。工厂释放后，缓存不会阻止其配置被回收。Mapper 数量变化时，下次查询重建重写器和计划缓存。

每个重写器按语句 ID 和完整 SQL 缓存已登记单物理表 SELECT 的不可变改写计划。计划只保留静态表绑定、别名、SQL 前后缀及原参数顺序。缓存总权重上限为 1,048,576，单项权重为 64 加上语句 ID、原 SQL、前后缀的字符数以及参数下标数组的字节数。权重用于估算缓存成本，实际条数随 SQL 长度和参数数量变化。计划连续 30 分钟未访问即过期。未登记表、JOIN、子查询、UNION 和 CTE 不进入此缓存。

命中时跳过主 SQL 解析，重新获取当前策略和附加条件，逐条检查词法、关系与绑定参数，再按最终 SQL 顺序插入隔离参数。适配后的原参数个数不符时回到完整解析。无策略且无附加条件的已登记表可原样返回。

增加 IN 值、OR 分支和 EXISTS 会增加数据库的参数与执行成本。用实际数据量核对索引和查询计划，重点覆盖关联键、归属列与范围列；H2 行为验证不能替代目标数据库的性能验证。
