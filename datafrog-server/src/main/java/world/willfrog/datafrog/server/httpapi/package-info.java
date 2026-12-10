/**
 * HTTP REST 对外入口。
 *
 * 本包是适配层：只做鉴权、参数翻译、错误映射，不产生新的状态规则。
 * 业务规则全部在下层 bean 里：数据对象走 rpc.DataObjectServiceImpl 的
 * ResultInfo（ok + 可机读错误码 + message 的信封）契约，生成任务走
 * task.GenerationTaskServiceImpl 的 error_code 字符串契约；本包进程内直调
 * 这些 bean，不经 Dubbo。
 *
 * 本包已含生成任务审核、数据对象新鲜度与可用性详单、语义查询。
 * 登录态过滤器对 /api/data-platform/v1/** 前缀统一生效。
 */
package world.willfrog.datafrog.server.httpapi;
