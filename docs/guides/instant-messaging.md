# 接入即时消息会话

一个聊天窗口对应业务会话，用户可能同时通过浏览器和移动端连接，也可能连接到不同服务节点。`wind-im` 提供 Socket.IO 接入、会话连接登记、消息存储调用和投递适配。应用负责会话成员、可信身份、消息持久化、撤回资格以及离线恢复。

[应用依赖](#应用先准备哪些能力) · [JWT 握手](#握手时校验设备和令牌) · [服务端入口](#显式注册可信事件入口) · [前端连接](#前端连接同一个-namespace) · [事件与 ACK](#事件和-ack-分别说明什么) · [离线与跨节点](#会话连接离线与跨节点) · [接入验收](#接入验收的边界)

> **选型提示**：新建实时通信与 IM 服务推荐优先采用面向 JDK 25 虚拟线程与 Spring Boot 4 的 [Wind Socket.IO · 天津](https://github.com/fengwuxp/wind-socketio)（`com.wind.socketio`，原生实现 Socket.IO v5，旨在统一替代 `netty-socketio`、`wind-websocket` 与 `wind-im`）。本页用于维护已接入 `wind-im` 的存量应用。[代际选型路标](https://github.com/fengwuxp/wind-middleware/blob/main/docs/reference/wind-projects.md#代际演进与选型路标)

本文使用 Wind Integration `4.1.0-SNAPSHOT` 和 JDK 25。传输基于 `com.socketio4j:netty-socketio-core`，当前版本由项目 revision 管理。`wind-websocket` 提供会话与消息契约，`wind-im` 连接 Socket.IO、Redisson 和应用 SPI。使用 Socket.IO 客户端，不能用普通 WebSocket 客户端直接替代其事件协议。

## 从连接到消息处理

| 标识 | 含义与归属 |
| --- | --- |
| `sessionId` | 应用已创建的聊天会话 ID，与 Socket.IO namespace 不同 |
| `connectionId` | 服务端为每次连接生成的 UUID；重连是新连接 |
| `clientId` | 应用用来识别客户端实例的值；匿名模式中还被当作用户 ID |
| 消息 `id` | 业务消息标识，用于持久化和重复提交处理，不等于连接 ID |

连接过程是：认证监听器校验 Token → 把可信用户信息写到连接 → 连接监听器读取 sessionId、clientId、设备与语言 → 会话服务确认成员资格 → 登记连接 → 发送加入通知。断开时移除本机连接及共享连接描述；连接处理异常会记录并断开。

连接中的“正在连接、已连接、已断开、出错”描述运行过程，不是模块提供的一套持久任务状态。业务会话另有 ACTIVE、SUSPENDED、ARCHIVED、DELETED 状态，能否连接或发送还需入口按业务规则检查。

默认聊天与撤回 Handler 复用 `SessionMessageValidator` 校验消息对象、标识、发送者、时间及对应命令结构。聊天正文再交给 `MessageContentSanitizer` 检查，然后将返回的新消息传给发送器；撤回指令校验后按原值转发。Handler 不查询成员资格或 ACTIVE 状态，不重建身份、时间和序号。身份与连接绑定、会话访问和业务撤回资格仍由宿主入口及业务 SPI 保证。

TEXT 是纯文本，默认保留 `a<b`、`List<String>`、字面实体及脚本源码，不将其作为 HTML 解析；空白内容和非法附件地址仍会拒绝。接收端必须通过 `textContent` 或框架文本插值显示正文，禁止将正文作为 HTML、脚本或模板执行。附件仅校验 HTTP(S) 或相对资源引用，不改写签名 URL；资源访问权限、metadata/variables 的业务键和取值由消费应用验证，不能依靠递归 HTML 转义取得信任。

确实接收 HTML 时，显式选择 `sanitizeHtml`（返回安全 HTML 片段）或 `sanitizeHtmlToPlainText`（去掉标记并按 HTML 语义解码实体，不保留排版，也不应重复转换）。`escapeForHtmlText` 使用 Commons Text 保留原文并编码 HTML 文本位置所需字符。严格策略拒绝使用 `assertAllowedContent`，不把它作为普通 TEXT 消息的默认入口。普通 HTTP 接口或业务模块需要独立校验文本控制符、净化富文本 HTML 片段或检查跳转地址时，可直接引入 [`wind-sanitizer`](sanitizer.md)。

内部路由检查公共信封、内外层会话一致性和非空接收人，状态通知要求 SYSTEM 主体。设备字段沿用现有连接查询方法的校验。宿主还须认证调用节点并核对接收人的业务访问权限。状态通知由业务完成状态更新后产生，客户端不能用它发起状态变更。

## 应用先准备哪些能力

在已导入 Integration BOM 的应用启动模块加入：

```xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-im</artifactId>
</dependency>
```

当前 `WindWebSocketConfiguration` 是普通配置类，使用条件 Bean 串联组件；条件判断还受配置解析顺序影响，导入它并在应用中声明工厂不保证服务器与 Runner 都已创建。下面采用显式装配，直接组合已有公共组件。不要再通过组件扫描或 `@Import` 加载 `WindWebSocketConfiguration`；已有工程若扫描 `com.wind`，需在扫描配置中排除该类，避免重复创建会话注册器、服务器或 Runner。应用仍需提供以下真实业务实现。

| 应用提供的 Bean/资源 | 需要兑现的职责 |
| --- | --- |
| `WindChatSessionService` | 会话存在、描述、成员查询及状态更新；数据来自真实业务存储 |
| `WindChatMessageRepository` | 保存消息，维护消息 ID 的作用域、重复提交规则与持久化结果；不是内置数据库 |
| `WindChatMessageRevokeCommandHandler` | 查明原消息归属、允许撤回的主体与时间、更新记录，并定义重复撤回的处理结果；仅有指令不代表允许撤回 |
| `AuthenticationTokenCodecService` | 适用于 Socket.IO 入口的 Token 校验与用户解析；不要只验证 JWT 结构而漏会话状态 |
| `RedissonClient` | 默认连接登记依赖的 Redis；采用默认实现时单节点也需要它 |
| `RestClient` | 默认连接工厂构造跨节点 HTTP 代理所需的客户端；有多个同类型 Bean 时明确注入选择 |
| 服务器装配入口 | 本例显式创建 SocketIOServer、namespace 与 Runner，并挂上认证、连接及消息监听器 |

撤回 SPI 没有内置去重。每次重试仍须核查主体和原消息归属。对已获授权的重复撤回，应用可复用已完成的结果或拒绝重复执行，避免重复改变业务状态。客户端需结合 ACK、失败事件和可信查询确认最终状态。

会话与成员需在客户端加入前由应用建立，连接监听器不会替应用创建业务会话。业务 SPI 还要负责租户与权限范围，不能把客户端传入的 sessionId 当作访问许可。

### 握手时校验设备和令牌

`JwtTokenAuthTokenListener` 接受原始 Token 字符串或 `{token: String}`，将文本原样交给 `AuthenticationTokenCodecService`。默认 JWT 服务可移除 Bearer 前缀。认证成功后，监听器将可信的 userId 和 username 写入连接。复用 HTTP 登录签发的访问令牌时，先对照 [Security 的设备分区与设备绑定](https://github.com/fengwuxp/wind-security/blob/main/docs/guides/authentication.md#设备分区与设备绑定)检查两项条件。

| 校验项 | Socket.IO 入口需要保证什么 |
| --- | --- |
| 令牌状态与设备类型 | 内置 Caffeine 默认在同一进程共用一个设备分区。开启按类型分区后，HTTP 入口根据 `Wind-Device-Type` 或推断值选分区，非 Servlet 入口取 `UNKNOWN`。若签发时使用其他分区，需在握手时适配状态查询，按签发时的分区和用户键校验令牌 |
| 设备实例决定指纹是否匹配 | 签发时 `Wind-Device-Id` 非空白，JWT 就带有 `device_fp`。解析前，应用须把握手携带的原设备标识绑定到当前 `WindTracer` 的 `Wind-Device-Id` 变量。缺失或摘要不匹配会拒绝认证 |

下文的 `auth` 只发送 Token，适用于握手时能查到有效令牌映射且未绑定设备实例的场景。HTTP 和 IM 部署在不同进程时，需共享令牌状态。`query` 里的 `clientDeviceType` 只用于 IM 多端策略，`WEB` 不会选择 JWT 分区。`clientId` 也不会自动写入 `Wind-Device-Id`。

使用已绑定设备的令牌时，客户端和服务端应约定握手字段。应用可自定义认证监听器，读取并绑定本次握手的设备标识，再调用带状态校验的令牌服务，退出时恢复上下文。每次重连都要执行同样的校验。仅向 `auth` 增加字段或在消息处理阶段补写标识，无法完成握手校验。

匿名监听器要求 clientId 非空，并把它作为匿名用户标识。聊天与匿名场景应分别选择 namespace 和会话规则。

## 显式注册可信事件入口

默认消息处理器只负责基础消息检查，不代替宿主的可信身份绑定与业务授权。下面示例在应用入口绑定连接身份与会话，再调用默认处理器；应用 SPI 继续负责消息归属、撤回资格和持久化不变量。

将完整配置类保存到应用扫描范围内的 `src/main/java/com/example/im/ImSocketConfiguration.java`。它依赖上表中的真实业务 Bean；没有这些实现时应让应用配置明确失败，不用内存占位实现制造已接通的结果。

```java
package com.example.im;

import com.corundumstudio.socketio.AckMode;
import com.corundumstudio.socketio.SocketIOClient;
import com.corundumstudio.socketio.SocketIOServer;
import com.wind.integration.im.WindImConstants;
import com.wind.integration.im.WindSocketIOServerRunner;
import com.wind.integration.im.DefaultSessionMessageSender;
import com.wind.integration.im.connection.DefaultSocketClientClientConnectionFactory;
import com.wind.integration.im.connection.DefaultWindSocketConnectionListener;
import com.wind.integration.im.lifecycle.DefaultSocketioDisconnectListener;
import com.wind.integration.im.session.DefaultWindSocketSessionRegistry;
import com.wind.integration.im.spi.WindChatMessageRepository;
import com.wind.integration.im.spi.WindChatMessageRevokeCommandHandler;
import com.wind.integration.im.handler.DefaultChatMessageHandler;
import com.wind.integration.im.handler.DefaultRevokeMessageCommandHandler;
import com.wind.integration.im.lifecycle.DefaultSocketioConnectListener;
import com.wind.integration.im.lifecycle.JwtTokenAuthTokenListener;
import com.wind.integration.im.spi.WindChatSessionService;
import com.wind.security.authentication.AuthenticationTokenCodecService;
import com.wind.websocket.WindWebSocketMetadataNames;
import com.wind.websocket.chat.ImmutableChatMessage;
import com.wind.websocket.command.ImmutableMessageRevokeCommand;
import com.wind.websocket.core.WindSessionMessageActor;
import com.wind.websocket.core.WindSocketClientClientConnectionFactory;
import com.wind.websocket.core.WindSocketSessionRegistry;
import com.wind.websocket.core.WindSocketSessionStatus;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;

@Configuration(proxyBeanMethods = false)
public class ImSocketConfiguration {
    @Bean
    WindSocketClientClientConnectionFactory imConnectionFactory(RestClient restClient) {
        return new DefaultSocketClientClientConnectionFactory(restClient);
    }

    @Bean
    WindSocketSessionRegistry imSessions(RedissonClient redis, WindChatSessionService sessions,
                                         WindSocketClientClientConnectionFactory connections) {
        return new DefaultWindSocketSessionRegistry(redis, sessions, connections);
    }

    @Bean
    SocketIOServer imSocketServer(AuthenticationTokenCodecService tokens, WindChatSessionService sessions,
                                  WindSocketSessionRegistry registry, WindSocketClientClientConnectionFactory connections,
                                  WindChatMessageRepository repository, WindChatMessageRevokeCommandHandler revokeHandler) {
        var config = new com.corundumstudio.socketio.Configuration();
        config.setHostname("0.0.0.0");
        config.setPort(8081);
        config.setBossThreads(1);
        config.setWorkerThreads(Runtime.getRuntime().availableProcessors() * 2);
        config.setAckMode(AckMode.MANUAL);
        var server = new SocketIOServer(config);
        var namespace = server.addNamespace("/chat");
        var lifecycle = new DefaultWindSocketConnectionListener(registry);
        var sender = new DefaultSessionMessageSender(registry, repository, revokeHandler);
        var messages = new DefaultChatMessageHandler(sender);
        var revocations = new DefaultRevokeMessageCommandHandler(sender);
        namespace.addAuthTokenListener(new JwtTokenAuthTokenListener(tokens));
        namespace.addConnectListener(new DefaultSocketioConnectListener(lifecycle, connections));
        namespace.addDisconnectListener(new DefaultSocketioDisconnectListener(lifecycle, connections));
        namespace.addEventListener(WindImConstants.CHAT_MESSAGE_SENT_EVENT, ImmutableChatMessage.class,
                (client, message, ack) -> {
                    try {
                        Assert.notNull(message.getSender(), "缺少发送者");
                        Assert.isTrue(message.getSender().isUser(), "客户端只可提交用户消息");
                        String userId = requireActiveMember(client, message.getSessionId(), message.getSenderId(), sessions);
                        Assert.hasText(message.getId(), "缺少消息标识");
                        Assert.notEmpty(message.getBody(), "消息内容不能为空");
                        var accepted = new ImmutableChatMessage(message.getId(), null,
                                WindSessionMessageActor.ofUser(userId), message.getSessionId(), message.getBody(),
                                LocalDateTime.now(), null, message.getMetadata());
                        messages.onData(client, accepted, ack);
                    } catch (RuntimeException rejected) {
                        client.disconnect();
                    }
                });
        namespace.addEventListener(WindImConstants.CHAT_MESSAGE_REVOKE_EVENT, ImmutableMessageRevokeCommand.class,
                (client, command, ack) -> {
                    try {
                        String userId = requireActiveMember(client, command.sessionId(), command.revokeUserId(), sessions);
                        Assert.hasText(command.messageId(), "缺少被撤回消息标识");
                        revocations.onData(client, new ImmutableMessageRevokeCommand(
                                command.messageId(), command.sessionId(), userId, LocalDateTime.now()), ack);
                    } catch (RuntimeException rejected) {
                        client.disconnect();
                    }
                });
        return server;
    }

    @Bean
    WindSocketIOServerRunner imSocketRunner(SocketIOServer server) {
        return new WindSocketIOServerRunner(server);
    }

    private static String requireActiveMember(SocketIOClient client, String sessionId,
                                              String claimedUserId, WindChatSessionService sessions) {
        String userId = client.get(WindWebSocketMetadataNames.USER_ID_NAME);
        String connectedSessionId = client.get(WindImConstants.SESSION_ID_VARIABLE_NAME);
        Assert.hasText(userId, "连接未认证");
        Assert.isTrue(userId.equals(claimedUserId), "消息身份与连接不符");
        Assert.isTrue(sessionId != null && sessionId.equals(connectedSessionId), "消息会话与连接不符");
        Assert.isTrue(sessions.sessionExistUser(sessionId, userId), "用户不在会话中");
        Assert.isTrue(sessions.getSession(sessionId).getStatus() == WindSocketSessionStatus.ACTIVE, "会话不可发送消息");
        return userId;
    }
}
```

本例在 `/chat` 注册 `chat.message.sent` 和 `chat.message.revoked`，并设置手动 ACK。应用还须按产品规则校验消息 ID、内容类型、长度和附件引用，处理重复提交。撤回 SPI 必须核查原消息所属会话和操作者资格。

发送和撤回在应用入口校验失败时都会断开连接，不发送 ACK。此时还没调用默认 Handler，撤回方也收不到 `chat.message.revoke.failed`。进入默认 Handler 后，聊天处理同步失败会断开连接，撤回处理同步失败会发出该失败事件，两者均不返回成功 ACK。

当前 `ImmutableChatMessage.fromUserId` 是兼容旧字段，存在时会覆盖 `sender` 的有效身份；新客户端只传 sender。示例中的应用入口重建消息时清除旧字段并使用已认证用户。`sequenceId` 的分配、同一会话的消息顺序和历史查询由应用实现，模块不会自动生成可靠的消息序号。

本例沿用模块配置的默认值：`0.0.0.0:8081`、bossThreads=1、workerThreads=CPU数×2，部署时按实际地址、端口和负载调整。Runner 在 CommandLineRunner 阶段 start，在销毁时 stop。模块另提供 `WindSocketIOServerFactory` 扩展入口，使用条件配置方式时仍需确认所有 Bean 与监听器已经实际注册；本例的显式装配避免依赖这个解析顺序。[服务器装配](../../wind-im/src/main/java/com/wind/integration/im/configuration/WindWebSocketConfiguration.java)

## 前端连接同一个 namespace

使用支持 retries 与 ackTimeout 的 Socket.IO 4.x 客户端（4.6.0 或更新版本），在应用前端工程加入依赖：

```sh
yarn add socket.io-client@^4.6.0
```

开发代理配置示例采用 Vite 的 server.proxy 结构，目标端口与上面的服务器一致：

```js
export default {
  server: {
    proxy: {
      "/socket.io": {
        target: "http://127.0.0.1:8081",
        ws: true,
        changeOrigin: false
      }
    }
  }
};
```

`/socket.io` 是 Socket.IO 的传输 path，`/chat` 是 namespace。前端通过同源代理访问时，浏览器仍连接自己的站点；生产由实际网关处理 TLS、路径与长连接，代理配置本身不提供认证。

以下片段适用于[只传 Token 即可完成认证的握手](#握手时校验设备和令牌)。`accessToken`、`currentUserId`、`sessionId` 来自应用当前认证及会话选择，`clientId` 是应用为本客户端保存的稳定标识。全局 `retries: 3` 同时作用于带 ACK 的发送和撤回事件。启用前，消息仓库需按消息 ID 处理重复保存，撤回处理器也需具备上述重复执行语义，接收端还需[识别重复广播](#事件和-ack-分别说明什么)。任一项未具备时，先去掉全局 `retries`。

下面的 `auth` 保存建连时的访问令牌。同一分区、同一用户键重新签发访问令牌后，内置存储会替换旧令牌 ID。客户端应在下次握手前更新 `auth` 中的令牌，避免自动重连时沿用旧值。

```js
import { io } from "socket.io-client";

const socket = io("/chat", {
  path: "/socket.io",
  transports: ["websocket"],
  reconnection: true,
  reconnectionDelay: 2000,
  retries: 3,
  ackTimeout: 5000,
  auth: { token: accessToken },
  query: { sessionId, clientId, clientDeviceType: "WEB", locale: "zh-CN" }
});

socket.on("connect", () => console.log("传输已连接"));
socket.on("chat.session.joined", result => console.log("会话加入结果", result));
socket.on("chat.message.sent", message => console.log("收到消息", message));
socket.on("chat.message.revoked", command => console.log("消息已撤回", command.messageId));
socket.on("chat.message.revoke.failed", error => console.error("撤回失败", error));
socket.on("chat.session.status.changed", command => console.log("会话状态变化", command.status));
socket.on("connect_error", error => console.error("连接失败", error.message));
socket.on("disconnect", reason => console.log("已断开", reason));

// 在页面已确认加入会话后，由用户操作调用，不在每次重连回调中自动发送。
function sendText(content) {
  const message = {
    id: crypto.randomUUID(),
    sender: { id: currentUserId, name: null, type: "USER" },
    sessionId,
    body: [{ contentType: "TEXT", content, variables: {} }],
    metadata: {}
  };
  socket.emit("chat.message.sent", message, (error, messageId) => {
    if (error) console.error("未取得处理 ACK，需查明是否已经保存", message.id);
    else console.log("服务端处理 ACK", messageId);
  });
}

function revokeMessage(messageId) {
  socket.emit("chat.message.revoked", { messageId, sessionId, revokeUserId: currentUserId },
    (error, acknowledgedId) => {
      if (error) console.error("未取得撤回处理 ACK", messageId);
      else console.log("撤回处理 ACK", acknowledgedId);
    });
}
```

reconnection 处理断线重连；retries 配合 ackTimeout 处理一条入站事件的 ACK 等待，retries=3 最多尝试发送四次。重连不等于重新入库一次新业务消息，页面刷新也会丢失客户端未完成的待发状态。未收到 ACK 可能是保存或撤回已生效后连接中断；先按原消息 ID 查明结果，不能立即换一个消息 ID 重发或把撤回认定为未执行。[Socket.IO 客户端选项](https://socket.io/docs/v4/client-options/) · [投递语义](https://socket.io/docs/v4/delivery-guarantees/)

## 事件和 ACK 分别说明什么

| 服务端事件 | 当前内容与含义 |
| --- | --- |
| `chat.session.joined` | 连接回调在登记流程后发送字符串 `join success`；不是完整历史同步完成通知 |
| `chat.message.sent` | 下发 `ImmutableChatMessage`，包含消息 ID、sender、sessionId、body、创建时间等 |
| `chat.message.revoked` | 下发消息 ID、会话 ID、撤回用户和时间组成的指令 |
| `chat.message.revoke.failed` | 默认撤回处理器同步失败时发出错误码对象；客户端按应用协议展示 |
| `chat.session.status.changed` | 会话激活或挂起操作广播状态变更指令，不代表客户端已执行完状态切换 |

body 可以表达 TEXT、IMAGE、VIDEO、AUDIO、FILE。枚举存在不等于模块已提供附件上传、内容校验或播放能力，相关引用和访问权限由应用维护。

默认消息处理器在同步发送器返回后主动 ACK 消息 ID。默认发送器先调用仓库的 `save` 或撤回 SPI，再查询会话、发起广播，不等待广播 Future。会话查询失败时，保存或撤回可能已经生效，发送方却收不到 ACK。收到 ACK 也只能确认同步流程已返回，接收方确认与已读状态需应用另行处理。

**仓库只保存一条消息，接收端仍可能收到多次广播。** 首次广播后 ACK 丢失，客户端会按重试配置重发。即使仓库识别出重复消息并跳过写入，只要 `save` 正常返回，默认发送器仍会再次尝试广播。撤回 SPI 复用已有结果并正常返回时也一样。

应用应在接收端按会话 ID、原消息 ID 和事件类型去重，再更新消息列表、未读数和通知。发送事件取 `id`，撤回事件取 `messageId`。两者引用同一条消息，若只按消息 ID 去重，正常的撤回也会被忽略。

组合发送器会调用所有 support 匹配的发送器，并非只取第一个；默认实现接受 USER、ROBOT。SYSTEM 若没有对应实现可能无人处理而方法仍返回，不能根据 ACK 反推有处理者。本例把客户端身份限制为 USER，应用自定义发送器时仍需核对匹配和去重。

本例设置 `AckMode.MANUAL`，由处理器主动应答。改用自动 ACK 时，处理器内部捕获异常后，监听器仍可能正常返回并触发底层库应答。收到 ACK 时要结合应答模式和内容判断结果。

## 会话连接、离线与跨节点

默认连接策略按“同一用户、同一会话、同一设备类型”处理。枚举名容易产生反向理解，应以实际行为选择。

| 策略 | 当前实际行为 |
| --- | --- |
| DEFAULT | 添加连接，不主动互踢 |
| MULTI_DEVICE | 同会话同设备类型的共享描述符被新连接替换，不同设备共存；旧本地连接不会因此自动关闭 |
| SINGLE_DEVICE_KICK_NEW | 关闭能在本机找到的旧连接，使用新连接；远端旧连接未找到时只记录警告 |
| SINGLE_DEVICE_KICK_OLD | 保留旧描述符，拒绝并关闭同设备类型的新连接 |

连接登记不会仅因会话状态为 SUSPENDED 自动拒绝；状态通知也不是访问控制。本例在每次入站消息时重新检查 ACTIVE 和成员资格，真实业务仍需处理检查与保存之间的变化。连接被拒绝或关闭时，应观察最终连接状态，不能仅凭 `join success` 判断某项多端策略已完整兑现。

真实连接对象保存在本机 Map；Redis 的 `SOCKET_USER_CONNECTIONS` 保存用户到连接描述符列表，描述符包含会话、设备和节点地址。默认代码对列表读改写，不提供跨节点原子更新或自动过期，进程异常退出可能留下陈旧描述符。不同租户或环境若共用 Redis，还需明确键与用户标识的隔离方式。

广播先查会话成员，再查其连接：本机找到则发 Socket.IO 事件，否则构造远端 HTTP 代理。当前远端代理固定使用 `http://节点地址:8080`，路由路径来自 `/inc/basic/im/route/message`、`revoked-message` 和 `session-status`；它与 Socket.IO 的 8081 是不同端口。现有 URL 拼接还可能产生双斜线，应核对部署路由而非直接推定跨节点可用。

跨节点通信需要显式扫描或导入 `WindImMessageRouteController`，并提供节点间可达的地址。隐藏接口的注解不会执行鉴权。

消息转发涉及用户数据，按[内网 API 分级](https://github.com/fengwuxp/wind-middleware/blob/main/docs/development/internal-apis.md#按操作后果选择等级)应采用 `secure` 级别的保护。现有路径位于 `basic` 下，只匹配 `/inc/secure/**` 的验签规则不会覆盖这些路由。

- 只允许授权节点从内部入口调用。发送端对实际请求加签，接收端验签并检查节点身份、接口权限和接收人的会话权限。两端还需处理重放与重复投递。
- 核对两端[参与签名的路径](https://github.com/fengwuxp/wind-middleware/blob/main/docs/guides/request-signing.md#两端必须得到相同的签名文本)，尤其留意双斜线和代理重写。调整路径时同步修改调用端、控制器和入口规则。
- 签名不加密消息正文。默认代理使用 HTTP，部署时还需用 TLS 等方式保护节点间传输。

默认远端发送会捕获异常写日志，存活检查固定返回 true。本地发送也没有接收端 ACK，部分错误会被捕获。Future 正常结束和内部 HTTP 返回都不构成终端送达证明。[连接与路由实现](../../wind-im/src/main/java/com/wind/integration/im/connection/) · [内部路由](../../wind-im/src/main/java/com/wind/integration/im/controller/WindImMessageRouteController.java)

离线时没有连接可投递，模块不会在重连后自动补发历史。消息仓库接口只声明 save；历史查询可由应用实现 `WindSocketSessionMessageQueryService`，其二参重载默认每页 100 条，应用实现须按发送顺序倒序返回。断线补拉位置、持久化顺序号、未读与已读、撤回后的历史展示都由应用协议定义。

`DataListenerTraceWrapper` 是可选事件包装器，只有注册时显式包裹监听器才参与执行；本页入口例未依赖它。Trace 不代表业务身份、消息序号或收件确认。

## 接入验收的边界

用实际签发的令牌验证首次连接和重连。同一用户键和分区换发访问令牌后，用新令牌重连应成功，使用已被替换或已撤销的令牌应失败。启用按设备类型分区后，再验证错误分区无法通过校验。

对带 `device_fp` 的令牌，保持令牌及其映射有效，分别携带原设备标识、省略标识和换用其他标识。只有第一种情况应通过。未绑定设备的令牌仍须经过签名、有效期和状态校验。

用真实业务 SPI 验证合法用户能加入已有会话，非法成员不能登记。确认消息按真实主体和会话保存，身份不匹配的入站消息不进入仓库，重复消息 ID 不产生重复业务结果。分别触发入口拒绝和撤回 SPI 失败，核对连接状态、失败事件和 ACK。

启用全局重试前，在测试环境分别核对存储、广播和接收端结果。

1. 首次发送已保存且接收端已收到消息时，模拟发送方丢失 ACK，按原会话、消息 ID 和内容重发。核对仓库只有一条记录，分别统计接收端收到的事件和展示的消息。即使收到两次 `chat.message.sent`，也应只展示一条消息，未读数和通知只更新一次。
2. 正常撤回同一条消息，确认接收端处理 `chat.message.revoked` 并显示撤回状态。模拟 ACK 丢失后重试撤回，应用应复用结果或安全拒绝，同一撤回只生效一次。无权主体或错误会话再次提交时仍应被拒绝。
3. 分别模拟保存或撤回生效后会话查询失败，按原请求重试。核对业务副作用没有重复，客户端能结合 ACK、失败事件和可信查询判定最终状态。

随后分别验证发送者 ACK、接收端事件、断线补拉、多端冲突、异常断开后的连接清理，以及跨节点内部路由。单节点回调或 Mock Redis 的成功不能替代这些结果。

跨节点联调时，让发送者和接收者连接不同节点，分别验证节点未认证、签名无效、接收人无会话权限三种请求均在转发前被拒绝。再通过实际前端、反向代理、Socket.IO 服务、Redis 和内部 HTTP 路由发送正常消息，按消息 ID 对照持久化结果与接收端事件，确认断线或重试后的最终状态。

[返回 Wiki](../README.md)
