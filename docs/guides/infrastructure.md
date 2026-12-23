# 基础设施组件接入

`wind-infra-commons` 把应用提供的事务管理器、锁工厂、消息发送器和 KMS 客户端接到 Wind 的公共接口。应用决定业务处理顺序，组件封装每一步的资源取得、调用和释放。

## 从一次业务处理看组件关系

以订单发货为例，业务流程先识别订单，再修改状态，最后生成通知。需要跨节点限制同一订单并发处理时，以订单 ID 构造锁键。数据库状态与事件记录放在同一事务回调内提交。提交成功后再调用通知发送入口，避免把已回滚的状态发给用户。若要求进程重启后仍能送达，业务在事务内保存待发送记录，由后续任务投递。

锁决定谁能同时进入处理逻辑，事务决定哪些数据库修改一起提交，模板工厂把业务事实转换为消息，渠道发送器完成外部调用。成功获得锁后仍需校验订单状态，防止前一次处理完成后再次执行业务动作。事务提交和渠道接受各有自己的成功时刻，调用方根据业务需要记录和处理两者之间的失败。

序号和 KMS 凭据服务于流程的输入。序号为对象提供标识，按名取密为访问外部资源提供凭据内容。应用启动时装配这些依赖，在业务调用时取得具体值。下面按互斥、事务、通知、凭据和取号的使用任务说明配置方式。

## 引入模块

项目已导入 Integration BOM 时，添加以下依赖。应用在启动阶段装配实际需要的组件。[模块 POM](../../extends/infra-commons/pom.xml) · [模块参考](../reference/modules.md)

```xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-infra-commons</artifactId>
</dependency>
```

## 让同一资源的任务互斥执行

假设多个节点都会处理订单，要求同一订单在同一时刻只有一个处理者。使用同一套 Redis 和同一锁名规则构造 `LockTemplate`。以下 Spring 配置使用应用已有的 `RedissonClient`。

```java
import com.wind.integration.infrastructure.locks.LockTemplate;
import com.wind.integration.infrastructure.redisson.RedissonWindLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;

@Bean
LockTemplate orderLocks(RedissonClient redis) {
    return new LockTemplate(name -> new RedissonWindLock(redis, name));
}
```

在业务方法中调用 `locks.tryLock(() -> processOrder(orderId), "order:" + orderId, 2, 30)`。此处 `processOrder` 是应用自己的处理方法。最多等待 2 秒，获得锁后固定租期为 30 秒。四参数的 `Runnable` 和 `Supplier<T>` 重载都按秒计时，有返回值的回调可直接取得结果。`Runnable` 的五参数重载可显式传入 `TimeUnit`。如果业务执行可能超过租期，应重新确定租期或缩短临界区，避免另一个节点提前进入。

争锁超时会抛出 `BaseException`，回调不会执行。等待被中断时，模板恢复线程中断标记后抛出异常。一旦工厂返回锁对象，退出时总会调用 `unlock()`。自定义工厂应能处理获取失败后的释放调用。`RedissonWindLock` 先检查当前线程是否持锁。相同业务键的并发执行受到约束，前一个任务释放锁后，后一个任务仍可再次处理同一资源。[锁模板](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/locks/LockTemplate.java) · [Redisson 适配](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/redisson/RedissonWindLock.java)

## 为一组数据库写入划定事务

传入管理目标数据源的 `PlatformTransactionManager`，将需要一起提交的操作放入同一回调。假设订单只能从待发货（`READY_TO_SHIP`）变为已发货（`SHIPPED`）。应用提供事务管理器 `manager`、使用同一数据源的 `JdbcTemplate jdbc`、订单编号 `orderId` 和发货事件类型 `eventType`。

```java
var transactions = new ProgrammaticTransactionTemplate(manager);
transactions.execute(() -> {
    int updated = jdbc.update("UPDATE orders SET status = ? WHERE id = ? AND status = ?",
            "SHIPPED", orderId, "READY_TO_SHIP");
    if (updated != 1) {
        throw new IllegalStateException("订单不存在或当前状态不允许发货");
    }
    jdbc.update("INSERT INTO order_events (order_id, event_type) VALUES (?, ?)", orderId, eventType);
});
```

锁可以限制并发，释放后重复请求仍能进入。把前置状态写进 `UPDATE` 条件，只有恰好一行发生状态变更时才写入事件。再次提交已发货的订单会更新零行，示例抛出异常并跳过事件写入。若写入事件失败，订单状态也随事务回滚。

`ProgrammaticTransactionTemplate` 位于 `com.wind.integration.infrastructure.dal`。默认传播行为为 `REQUIRED`，调用方已有事务时，回调参与该事务。需要让一项写入独立提交时，可用 `execute(callback, Propagation.REQUIRES_NEW)`。它在外层回滚后仍可能保留，适用于有独立提交要求的记录。[H2 事务示例](../../tests/src/test/java/com/wind/integration/infrastructure/dal/ProgrammaticTransactionTemplateTests.java)

`Supplier<T>` 正常完成并请求提交后返回结果。回调或提交抛出异常时，模板尝试回滚。提供 `execute(supplier, fallback)` 时，随后调用 `fallback` 并返回其结果。未提供降级回调时重新抛出原异常。获取事务本身失败会直接抛给调用方。[事务模板实现](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/dal/ProgrammaticTransactionTemplate.java)

## 按业务模板发送通知

应用负责注册渠道发送器和模板工厂。业务描述符通过工厂名选择工厂，再把模板标识、业务数据和额外变量交给它生成具体消息。下面以应用已创建的邮件发送器 `emailSender` 和实现了 `TemplateMessageDescriptor` 的订单通知描述符 `notice` 为例。

```java
import com.wind.integration.core.message.CompositeMessageSender;
import com.wind.integration.core.message.TemplateMessageFactory;
import com.wind.integration.core.message.definition.SimpleEmailMessage;
import com.wind.integration.infrastructure.message.TemplateMessageSender;
import java.util.List;
import java.util.Map;
import java.util.Set;

TemplateMessageFactory<String> orderEmails = (templateId, orderId, variables) ->
        List.of(SimpleEmailMessage.text(templateId, "订单 " + orderId + " 已发货",
                Set.of((String) variables.get("recipient"))));
TemplateMessageSender.of(new CompositeMessageSender(List.of(emailSender)), List.of(orderEmails));

// notice.getFactoryName() 返回 orderEmails.getName()，getTemplateId() 返回业务约定的模板标识。
TemplateMessageSender.send(notice, "A123", Map.of("recipient", "buyer@example.com"));
```

上例用工厂实例取得名称。要把名称写入长期配置，可在具名工厂类中重写 `getName()` 返回稳定标识。业务描述符的实现及双方的配对方式可参考[可运行的消息测试](../../tests/src/test/java/com/wind/integration/infrastructure/message/TemplateMessageSenderTests.java)。

`of` 替换当前类加载器中的发送器配置，工厂名称必须唯一。先发送后装配、或描述符引用了未知工厂，同步调用都会失败。`send` 在调用线程内执行，默认批量发送会逐条调用发送器，中途抛错时前面的投递可能已经完成。`asyncSend(descriptor, data, variables)` 将相同流程交给进程内线程池，返回类型为 `void`。需要投递结果的调用方可使用同步入口，进程重启后仍须送达的场景需由业务持久化待发送记录。[发送入口](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/message/TemplateMessageSender.java) · [发送器接口](../../abstractions/message/src/main/java/com/wind/integration/core/message/MessageSender.java)

## 按名称读取 KMS 托管凭据

`wind-infra-commons` 通过 Java SPI 登记了 `WindCredentialsProvider` 的默认实现，首次读取时取得 `WindKmsClientProvider` 提供的凭据客户端。应用需在运行时引入一个可用的 KMS 实现。例如，添加 `com.wind.integration:wind-kms-alibabacloud` 并配置有权读取目标凭据的身份和 KMS 端点。阿里云默认 KMS 客户端的身份选择和端点解析见[阿里云 KMS 接入](alibabacloud/kms.md#使用-kms-加解密和读取托管凭据)。

```java
import com.wind.core.WindCredentialsProvider;
import java.util.ServiceLoader;

WindCredentialsProvider credentials = ServiceLoader.load(WindCredentialsProvider.class)
        .findFirst().orElseThrow();
String secretText = credentials.getCredentials("orders-db");
```

`orders-db` 是示例托管凭据名。默认提供者在首次读取时创建并持有客户端，每次调用按名称读取内容，不缓存凭据值。CRE 求值后已绑定到业务对象的值不会随云端轮换自动更新，应用需负责重新取值和资源更新。需要指定版本或取得凭据详情时，使用 `WindCredentialsClient.getCredentials(name, version)`。运行时找不到 `WindKmsClientProvider` 会在首次取客户端时抛出 `IllegalStateException`。[凭据提供者](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/kms/DefaultKmsCredentialsProvider.java) · [版本读取接口](../../abstractions/kms/src/main/java/com/wind/integration/kms/WindCredentialsClient.java)

`KmsTextEncryptor.defaults()` 取得默认 SPI 的加解密客户端，构造器也接受已有的 `WindCryptoClient`。通过 JVM 属性 `-Dwind.kms.db.encrypt.id=<key-id>` 指定加密密钥标识；未设置该属性时读取同名环境变量，不从 Spring 配置取值。密钥 ID 在类加载时读取一次，首次 CRE 取密也可能触发该类加载，因此应在启动前设置。它将输入字符串直接交给客户端，并直接返回解密结果。

使用当前阿里云实现时，加密前要把 UTF-8 明文编码成 Base64，解密后再解码为原文。`KmsTextEncryptor` 本身没有补上这两步，普通中文、日期文本和数据库字段需要由应用在调用边界完成转换。需要一个接受和返回普通文本的 `TextEncryptor` 时，应在应用提供的实现中封装该转换，再接到字段处理器。现有数据应沿原调用约定验证往返和历史密文读取。[完整文本往返示例](alibabacloud/kms.md#使用-kms-加解密和读取托管凭据) · [文本包装实现](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/kms/KmsTextEncryptor.java)

### 处理分片文本

`KmsTextEncryptor.withChunk()` 在默认客户端外加一层分片。输入按 UTF-8 字节计算，默认每片不超过 6143 字节，并避免截断多字节字符；每片分别加密，密文以一个空格连接。解密时由同一分片包装器按空格拆开、逐片解密后拼接。保存和传输时需保留这个分隔格式，不能将整串分片密文交给一次远端解密请求。[分片实现](../../abstractions/kms/src/main/java/com/wind/integration/kms/ChunkingWindCryptoClient.java)

分片层没有 Base64 编解码。当前阿里云适配要求每次请求的 Plaintext 都符合 Base64 约定；把长明文整体编码后交给默认分片器，会按 6143 字节切开，无法保证每片仍可独立正确解码。因此，上面的短文本往返方式不能直接用作阿里云长文本分片方案；现有分片数据需沿原来的逐片编码与解码约定验证。

## 多个实例共享分时段序号

`RedissonTemporalSequenceSupport` 为 `TemporalSequenceFactory` 提供 Redis 计数来源。编号格式、计数器选择和公共 API 见 [Middleware 序号生成指南](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/sequence-generation.md)。这里假设应用已经提供连接目标 Redis 的 `RedissonClient` Bean；仅添加 `wind-infra-commons` 不会自动启用这个计数器。

在应用扫描范围内创建下面的配置类。Redis 需支持组件使用的条件过期命令，当前要求 Redis 7.0 或以上。多个实例使用相同的数据源、逻辑数据库和键映射；Redis 连接与权限由现有客户端配置提供。

```java
package com.example.sequence;

import com.wind.integration.infrastructure.redisson.RedissonTemporalSequenceSupport;
import com.wind.sequence.SequenceGenerator;
import com.wind.sequence.WindSequenceType;
import com.wind.sequence.time.TemporalSequenceFactory;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class RedisSequenceConfiguration {
    private static final WindSequenceType ORDER = WindSequenceType.immutable("ORDER", "ORD", 6);

    @Bean
    RedissonTemporalSequenceSupport temporalSequenceSupport(RedissonClient redis) {
        return new RedissonTemporalSequenceSupport(redis);
    }

    @Bean
    SequenceGenerator orderNumbers(RedissonTemporalSequenceSupport support) {
        return TemporalSequenceFactory.day(ORDER);
    }
}
```

业务服务按 Bean 名注入 `orderNumbers` 后调用：

```java
String number = orderNumbers.next();
```

`orderNumbers` 的工厂参数保证计数适配器先完成创建。适配器构造时会替换当前类加载器中 `TemporalSequenceFactory` 的静态计数器，影响该工厂的各类时间序列；同一应用应只在启动装配时选定计数来源，不能按请求或租户反复构造。所有业务取号都须发生在这一步之后，否则可能先使用默认内存计数器。

类型名 `ORDER` 参与 Redis 键，前缀 `ORD` 和六位计数宽度用于拼装最终编号，二者不进入 Redis 键。例如，在 2026 年 11 月 25 日首次按天取号时，逻辑键为 `DAY@20261125_ORDER`，编号为 `ORD20261125000001`。若为 Redisson 配置了 `EnvIsolationNameMapper`，物理键还会加上环境前缀，例如 `dev@DAY@20261125_ORDER`；该映射也会作用于此客户端使用的其他 Redis 对象。[环境键映射](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/redisson/EnvIsolationNameMapper.java)

年、月、日、时、分、秒分别使用自己的时间桶；日期和 Redis 键的时间段均依据节点的系统默认时区。各实例需要一致的时区、稳定的类型名和键映射。应用进程重启后，只有对应 Redis 键仍然保留时才能继续原计数；同一时间桶的键被删除、提前过期、淘汰或数据丢失后，下一次 INCR 会重新从 1 开始。

### 计数成功与 TTL 是两件事

一次取号先执行 `incrementAndGet()`。INCR 失败直接抛错；成功取得的数值小于等于 1，或是 **512 的倍数**时，再异步提交 `expireIfNotSetAsync`。普通取号不查询 TTL，也不等待过期命令完成。

目标 TTL 覆盖该本地时间段最后一次结束后的一秒，以便夏令时回拨时重复出现的时段继续沿用同一键。条件过期只为尚无 TTL 的键补设，**已有 TTL 保持原值，不会被延长或纠正**。提交过期命令时抛出的异常会记录 WARN；异步结果没有在这里等待或回调处理，后续失败也不改变已经返回的序号。若补设失败且此后取号量未达到下一次检查时机，键可能长期没有过期时间。排查应查看实际键值和剩余 TTL，不能从取号成功推断 TTL 已成功写入。

取号不参与业务事务回滚：号已取出而后续处理失败、格式宽度不足或请求响应丢失，都可能留下间隔。Redis 原子递增也不等于完整编号的全部唯一性条件已经满足。当前时间前缀先读取一次时钟，Redis 适配器生成键时又读取一次；跨时间桶边界可能使用前一段前缀和后一段计数。要求严格唯一的业务字段仍应有最终唯一约束，并验证周期切换、节点时钟偏差及 Redis 恢复行为。[周期与唯一性边界](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/sequence-generation.md#周期与唯一性的边界)

接入测试应让两个客户端在相同类型、时间桶和键映射下取号，核对它们共享递增；应用重启后继续取号，并检查实际 TTL 和编号格式。仓内的定向测试使用 Redisson 替身验证边界时间、补设时机与失败行为，不能代替目标 Redis 上的命令、共享状态和故障恢复验证。[序列适配](../../extends/infra-commons/src/main/java/com/wind/integration/infrastructure/redisson/RedissonTemporalSequenceSupport.java) · [时间边界测试](../../tests/src/test/java/com/wind/integration/infrastructure/redisson/RedissonTemporalSequenceSupportTests.java)
