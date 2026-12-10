/**
 * 调用 alphafrog 既有微服务的 Dubbo 消费端统一放在本包。
 *
 * 登录态校验走 frontendApi 的 FrontendSessionService（group=frontend，protocol=tri）。
 * Agent 运行与积分走 agentApi 的 AgentDubboService（group=langchain）。
 * 生产环境 AuthValidationClient / CreditClient 的 Spring Bean 分别是
 * RemoteAuthValidationClient 与 RemoteCreditClient。
 * dubbo.consumer.check=false 已在 application.yml 全局配置，启动时不要求提供方在线。
 */
package world.willfrog.datafrog.server.client;
