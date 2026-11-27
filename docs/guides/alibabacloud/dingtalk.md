# 钉钉群机器人

启动模块引入 `com.wind.integration:wind-message-dingtalk`，由应用创建发送器并选择目标群配置。阿里云各产品的认证模式见[统一认证](index.md)，钉钉机器人按本页的群 token 和加签密钥装配。

钉钉使用目标群机器人的 token 和加签密钥，应用自行载入这两项配置。发送时生成签名，使用 Spring `RestClient` 发起请求，HTTP 或机器人业务响应失败会抛出异常。HTTP 日志中含 token、签名的请求 URL 需要脱敏。下面的两个空列表表示本次通知不点名用户，最后一个参数控制是否提醒全群。

`wind.alibaba.credentials.*` 的六种模式服务于阿里云 SDK 身份，钉钉发送器从每条消息读取目标机器人的 token 和 secret。多个群可以复用同一个发送器，应用为每条通知选择对应的一对群配置，两个值需属于同一机器人。

```java
import com.wind.integration.message.dingtalk.DingTalkRobotMessage;
import com.wind.integration.message.dingtalk.DingTalkRobotMessageSender;
import org.springframework.web.client.RestClient;
import java.util.List;

var robot = new DingTalkRobotMessageSender(RestClient.create());
var message = DingTalkRobotMessage.text(
        System.getenv("DINGTALK_ROBOT_ACCESS_TOKEN"), System.getenv("DINGTALK_ROBOT_SECRET"),
        "报表就绪", "本期报表已生成。", List.of(), List.of(), false);
robot.sendMessage(message);
```

末尾两个列表依次填写要 @ 的用户 ID 和手机号，最后一个参数控制是否 @ 所有人。发送 Markdown 消息可使用 `DingTalkRobotMessage.markdown(...)`。

发信出现超时时，调用方可能无法判断对方是否已接受通知。需要重试或确保业务消息只处理一次时，应用负责保存发送意图、关联标识与处理结果。Integration 负责把消息转成各渠道请求、返回或传播调用结果。[邮件适配器](../../../wind-alibabacloud/email/src/main/java/com/wind/integration/message/email/alibabacloud/AlibabaCloudEmailMessageSender.java) · [钉钉适配器](../../../wind-alibabacloud/dingtalk/src/main/java/com/wind/integration/message/dingtalk/DingTalkRobotMessageSender.java)
