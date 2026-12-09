package world.willfrog.datafrog.server.task;

import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.util.JsonFormat;
import org.apache.dubbo.config.annotation.DubboService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunStatusMessage;
import world.willfrog.datafrog.idl.CreateGenerationTaskRequest;
import world.willfrog.datafrog.idl.CreateGenerationTaskResponse;
import world.willfrog.datafrog.idl.DubboGenerationTaskServiceTriple.GenerationTaskServiceImplBase;
import world.willfrog.datafrog.idl.GenerationTaskStatus;
import world.willfrog.datafrog.idl.GetGenerationTaskRequest;
import world.willfrog.datafrog.idl.GetGenerationTaskResponse;
import world.willfrog.datafrog.server.client.AgentRunClient;
import world.willfrog.datafrog.server.client.AuthValidationClient;
import world.willfrog.datafrog.server.client.CreditClient;
import world.willfrog.datafrog.server.objectdata.domain.SemanticRef;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectRow;
import world.willfrog.datafrog.server.objectdata.service.DataObjectRegistryService;
import world.willfrog.datafrog.server.objectdata.service.ObjectStoreExceptions;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 生成任务受理与受控运行。
 *
 * create 处理顺序：登录态校验 → 规格解析校验 →
 * 幂等去重（排在余额校验前：余额是否足够是创建那一刻的判断，不该挡合法重试）→ 余额校验 →
 * 写任务表（ACCEPTED）→ 预扣记录 → 拉起受控运行（成功置 RUNNING，未拉起置 FAILED 并全额回补）。
 * 同对象互斥由部分唯一索引承载：插入冲突时先对阻塞任务做一次惰性推进再重试一次，
 * 仍冲突返回 GENERATION_IN_PROGRESS，不设后台巡检。
 *
 * 规格 JSON 的平台侧键名约定（与主仓库 context_json 扩展字段契约对齐后写死于此）：
 * instruction（行为边界，非空必填）、output_format（输出格式，选填）、
 * timeout_seconds（时限，必填，60 到 86400 秒）、model（模型名，选填；非空时按阶段
 * 覆盖服务端默认模型，合法性由主仓库允许名单在运行侧校验，本服务不维护名单）。
 */
@DubboService(group = "datafrog")
@Service
public class GenerationTaskServiceImpl extends GenerationTaskServiceImplBase {

    private static final Logger log = LoggerFactory.getLogger(GenerationTaskServiceImpl.class);

    // 受理参数写为常量（本期不接热配置；预留配置键 datafrog.task.*，接入热配置时平移）。
    static final int SURCHARGE_CREDITS = TaskCreditSupport.SURCHARGE_CREDITS;
    static final int PRECHARGE_CREDITS = TaskCreditSupport.PRECHARGE_CREDITS;
    /** ACCEPTED 态任务的拉起宽限：超过此时长仍未写 run_id 视为创建途中进程死亡，惰性置失败终态并回补。 */
    static final long LAUNCH_GRACE_SECONDS = 120;

    static final long MIN_TIMEOUT_SECONDS = 60;
    static final long MAX_TIMEOUT_SECONDS = 86400;

    private static final String ERR_UNAUTHENTICATED = "UNAUTHENTICATED";
    private static final String ERR_INVALID_SPEC = "INVALID_SPEC";
    private static final String ERR_CREDIT_INSUFFICIENT = "CREDIT_INSUFFICIENT";
    private static final String ERR_IN_PROGRESS = "GENERATION_IN_PROGRESS";
    private static final String ERR_LAUNCH_FAILED = "GENERATION_LAUNCH_FAILED";
    private static final String ERR_RUN_FAILED = "GENERATION_RUN_FAILED";
    private static final String ERR_TASK_TIMEOUT = "TASK_TIMEOUT";
    private static final String ERR_TASK_NOT_FOUND = "TASK_NOT_FOUND";
    /** 后端故障（读余额、读运行状态等基础设施错误），与业务拒绝分开。 */
    private static final String ERR_INTERNAL = "INTERNAL";
    private static final String ERR_AUTH_UNAVAILABLE = "AUTH_VALIDATION_UNAVAILABLE";
    private static final String ERR_PRODUCT_INVALID = "GENERATION_PRODUCT_INVALID";
    private static final String ERR_REGISTRATION_FAILED = "GENERATION_REGISTRATION_FAILED";
    private static final String ARTIFACT_TYPE_RUN_OUTPUT = "run_output";
    private static final ZoneId EAST_EIGHT = ZoneId.of("Asia/Shanghai");
    private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern MS_HEADER = Pattern.compile(".*(时间戳|_ms|毫秒|timestamp).*", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_HEADER = Pattern.compile(".*(日期|date|trade_date|交易日).*", Pattern.CASE_INSENSITIVE);

    private final TaskCreditSupport taskCreditSupport;
    private final CreditClient creditClient;
    private final AgentRunClient agentRunClient;
    private final GenerationTaskMapper taskMapper;
    private final ProductionResultValidator productionResultValidator;
    private final GenerationProductStore generationProductStore;
    private final DataObjectRegistryService registryService;
    private final DataObjectMapper dataObjectMapper;

    public GenerationTaskServiceImpl(AuthValidationClient authValidationClient,
                                     CreditClient creditClient,
                                     AgentRunClient agentRunClient,
                                     GenerationTaskMapper taskMapper,
                                     ProductionResultValidator productionResultValidator,
                                     GenerationProductStore generationProductStore,
                                     DataObjectRegistryService registryService) {
        this(new TaskCreditSupport(authValidationClient, creditClient, agentRunClient),
                creditClient, agentRunClient, taskMapper, productionResultValidator,
                generationProductStore, registryService, null);
    }

    public GenerationTaskServiceImpl(AuthValidationClient authValidationClient,
                                     CreditClient creditClient,
                                     AgentRunClient agentRunClient,
                                     GenerationTaskMapper taskMapper,
                                     ProductionResultValidator productionResultValidator,
                                     GenerationProductStore generationProductStore,
                                     DataObjectRegistryService registryService,
                                     DataObjectMapper dataObjectMapper) {
        this(new TaskCreditSupport(authValidationClient, creditClient, agentRunClient),
                creditClient, agentRunClient, taskMapper, productionResultValidator,
                generationProductStore, registryService, dataObjectMapper);
    }

    public GenerationTaskServiceImpl(TaskCreditSupport taskCreditSupport,
                                     CreditClient creditClient,
                                     AgentRunClient agentRunClient,
                                     GenerationTaskMapper taskMapper,
                                     ProductionResultValidator productionResultValidator,
                                     GenerationProductStore generationProductStore,
                                     DataObjectRegistryService registryService) {
        this(taskCreditSupport, creditClient, agentRunClient, taskMapper, productionResultValidator,
                generationProductStore, registryService, null);
    }

    @Autowired
    public GenerationTaskServiceImpl(TaskCreditSupport taskCreditSupport,
                                     CreditClient creditClient,
                                     AgentRunClient agentRunClient,
                                     GenerationTaskMapper taskMapper,
                                     ProductionResultValidator productionResultValidator,
                                     GenerationProductStore generationProductStore,
                                     DataObjectRegistryService registryService,
                                     DataObjectMapper dataObjectMapper) {
        this.taskCreditSupport = taskCreditSupport;
        this.creditClient = creditClient;
        this.agentRunClient = agentRunClient;
        this.taskMapper = taskMapper;
        this.productionResultValidator = productionResultValidator;
        this.generationProductStore = generationProductStore;
        this.registryService = registryService;
        this.dataObjectMapper = dataObjectMapper;
    }

    @Override
    public CreateGenerationTaskResponse createGenerationTask(CreateGenerationTaskRequest request) {
        // 第一跳：登录态校验。createRun 服务端不校验调用方身份，防伪造责任在本服务这一侧。
        AuthValidationClient.AuthValidationResult auth;
        try {
            auth = taskCreditSupport.validateSession(request.getSessionToken());
        } catch (TaskCreditSupport.AuthUnavailableException e) {
            return createError(ERR_AUTH_UNAVAILABLE, "auth validation did not respond");
        }
        if (!auth.isValid()) {
            return createError(ERR_UNAUTHENTICATED, "session token invalid: " + auth.getMessage());
        }
        String userId = auth.getUserId();

        // 规格解析校验。
        if (request.getTargetObjectName().isBlank()) {
            return createError(ERR_INVALID_SPEC, "target_object_name is blank");
        }
        if (request.getClientRequestId().isBlank()) {
            return createError(ERR_INVALID_SPEC, "client_request_id is blank");
        }
        Struct spec;
        try {
            Struct.Builder builder = Struct.newBuilder();
            JsonFormat.parser().ignoringUnknownFields().merge(request.getSpecJson(), builder);
            spec = builder.build();
        } catch (Exception e) {
            return createError(ERR_INVALID_SPEC, "spec_json is not valid JSON object: " + e.getMessage());
        }
        String instruction = spec.getFieldsOrDefault("instruction", com.google.protobuf.Value.getDefaultInstance())
                .getStringValue();
        if (instruction.isBlank()) {
            return createError(ERR_INVALID_SPEC, "spec_json.instruction is blank");
        }
        double timeoutRaw = spec.getFieldsOrDefault("timeout_seconds", com.google.protobuf.Value.getDefaultInstance())
                .getNumberValue();
        long timeoutSeconds = (long) timeoutRaw;
        if (timeoutRaw != timeoutSeconds || timeoutSeconds < MIN_TIMEOUT_SECONDS || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
            return createError(ERR_INVALID_SPEC,
                    "spec_json.timeout_seconds must be an integer in [" + MIN_TIMEOUT_SECONDS + ", " + MAX_TIMEOUT_SECONDS + "]");
        }

        // 可选 model 键：透传为 createRun 的 stage_config_json，按阶段覆盖服务端默认模型；
        // 只写模型名，endpoint 沿用服务端默认。规格可以填写费用较低的模型，供测试降低消耗。
        String stageConfigJson = null;
        if (spec.getFieldsMap().containsKey("model")) {
            String model = spec.getFieldsOrThrow("model").getStringValue();
            if (model.isBlank()) {
                return createError(ERR_INVALID_SPEC, "spec_json.model must be a non-blank string");
            }
            stageConfigJson = buildStageConfigJson(model);
        }

        // 幂等去重（在余额校验之前）：命中直接返回已有任务，不新建也不重复计费。
        GenerationTaskEntity existing = taskMapper.findByClientRequestId(userId, request.getClientRequestId());
        if (existing != null) {
            return CreateGenerationTaskResponse.newBuilder()
                    .setTaskId(existing.getId())
                    .setStatus(toProtoStatus(existing.getStatus()))
                    .setDeduplicated(true)
                    .build();
        }

        // 余额校验：剩余积分需覆盖预扣额。读失败是后端故障，不映射成余额不足。
        int remaining;
        try {
            remaining = creditClient.getRemainingCredits(userId);
        } catch (Exception e) {
            log.warn("get remaining credits failed: user={} err={}", userId, e.toString());
            return createError(ERR_INTERNAL, "failed to read remaining credits");
        }
        if (remaining < PRECHARGE_CREDITS) {
            return createError(ERR_CREDIT_INSUFFICIENT,
                    "remaining credits " + remaining + " < precharge " + PRECHARGE_CREDITS);
        }

        // 写任务表（ACCEPTED，规格快照）。唯一索引冲突时区分去重竞态命中与同对象互斥。
        GenerationTaskEntity task = new GenerationTaskEntity();
        task.setId(UUID.randomUUID().toString());
        task.setUserId(userId);
        task.setTargetObjectName(request.getTargetObjectName());
        task.setSpecJson(request.getSpecJson());
        task.setClientRequestId(request.getClientRequestId());
        task.setStatus(GenerationTaskStateMachine.ACCEPTED);
        task.setCreditCharged(PRECHARGE_CREDITS);
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException e) {
            CreateGenerationTaskResponse conflict = handleInsertConflict(task);
            if (conflict != null) {
                return conflict;
            }
            // conflict 为空表示惰性推进后重试插入已成功，继续走预扣与拉起运行。
        }

        CreateGenerationTaskResponse debitFailed = debitOrMarkFailed(task, userId);
        if (debitFailed != null) {
            return debitFailed;
        }

        // 拉起受控运行；幂等键填任务编号，防止重试造成重复运行。
        try {
            AgentRunMessage run = taskCreditSupport.createRun(userId, instruction, request.getSpecJson(),
                    task.getId(), stageConfigJson);
            taskMapper.updateRunning(task.getId(), GenerationTaskStateMachine.RUNNING, run.getId());
            return CreateGenerationTaskResponse.newBuilder()
                    .setTaskId(task.getId())
                    .setStatus(GenerationTaskStatus.RUNNING)
                    .build();
        } catch (Exception e) {
            log.warn("createRun failed, task marked FAILED with full refund: task={} err={}", task.getId(), e.toString());
            finalizeTerminal(task, GenerationTaskStateMachine.FAILED, ERR_LAUNCH_FAILED,
                    "createRun failed: " + e.getMessage(), null, 0);
            // 任务行已落库（FAILED 且预扣全额回补），应答带上 task_id 方便调用方查询与核对。
            return CreateGenerationTaskResponse.newBuilder()
                    .setTaskId(task.getId())
                    .setStatus(GenerationTaskStatus.FAILED)
                    .setErrorCode(ERR_LAUNCH_FAILED)
                    .setErrorMessage("failed to launch agent run: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 组装 createRun 的 stage_config_json：planning 与 execution 两阶段用同一个模型，只覆盖
     * 模型名，endpoint 与其余阶段参数由服务端按本地默认补齐（合并规则是逐字段以运行自带值优先）。
     */
    private String buildStageConfigJson(String model) {
        Struct.Builder stages = Struct.newBuilder();
        for (String stageName : new String[]{"planning", "execution"}) {
            stages.putFields(stageName, com.google.protobuf.Value.newBuilder()
                    .setStructValue(Struct.newBuilder()
                            .putFields("modelName", com.google.protobuf.Value.newBuilder()
                                    .setStringValue(model).build()))
                    .build());
        }
        try {
            return JsonFormat.printer().print(stages.build());
        } catch (Exception e) {
            // 构造内容全在本方法内、动态取值只有一个字符串，打印实际不会失败；防御性降级为无覆盖。
            log.warn("build stage_config_json failed, run uses server default model: err={}", e.toString());
            return null;
        }
    }

    /**
     * 插入冲突处理：先分辨是去重竞态命中还是同对象互斥。互斥时对阻塞任务做一次
     * 惰性推进（已终态或已超时则置终态释放互斥），再重试一次插入；仍冲突报 GENERATION_IN_PROGRESS。
     * 返回 null 表示重试插入已成功，调用方继续走预扣与拉起运行。
     */
    private CreateGenerationTaskResponse handleInsertConflict(GenerationTaskEntity task) {
        GenerationTaskEntity dedupHit = taskMapper.findByClientRequestId(task.getUserId(), task.getClientRequestId());
        if (dedupHit != null) {
            return CreateGenerationTaskResponse.newBuilder()
                    .setTaskId(dedupHit.getId())
                    .setStatus(toProtoStatus(dedupHit.getStatus()))
                    .setDeduplicated(true)
                    .build();
        }
        GenerationTaskEntity blocker = taskMapper.findActiveByTargetObjectName(task.getTargetObjectName());
        if (blocker != null) {
            advanceBlockingTask(blocker);
        }
        try {
            taskMapper.insert(task);
            return null;
        } catch (DuplicateKeyException e2) {
            return createError(ERR_IN_PROGRESS,
                    "another generation task is active for target object " + task.getTargetObjectName());
        }
    }

    /**
     * 惰性推进阻塞任务：RUNNING 的读运行状态，运行已终态或超规格时限则置终态；
     * ACCEPTED 的超拉起宽限则置失败终态（与查询路径共用同一段判定）。
     */
    private void advanceBlockingTask(GenerationTaskEntity blocker) {
        try {
            if (GenerationTaskStateMachine.RUNNING.equals(blocker.getStatus()) && blocker.getRunId() != null) {
                AgentRunStatusMessage runStatus = agentRunClient.getRunStatus(blocker.getUserId(), blocker.getRunId());
                settleByRunStatus(blocker, runStatus);
            } else {
                advanceAcceptedIfStale(blocker);
            }
        } catch (Exception ex) {
            log.warn("lazy advance of blocking task failed: task={} err={}", blocker.getId(), ex.toString());
        }
    }

    /**
     * ACCEPTED 死任务的惰性推进：超过拉起宽限仍未写 run_id，视为创建途中进程死亡，
     * 置 FAILED（GENERATION_LAUNCH_FAILED）并全额回补预扣。互斥冲突路径与查询路径共用。
     */
    private void advanceAcceptedIfStale(GenerationTaskEntity task) {
        if (!GenerationTaskStateMachine.ACCEPTED.equals(task.getStatus())
                || task.getCreatedAt() == null
                || task.getCreatedAt().plusSeconds(LAUNCH_GRACE_SECONDS).isAfter(GenerationTaskStateMachine.nowUtc())) {
            return;
        }
        finalizeTerminal(task, GenerationTaskStateMachine.FAILED, ERR_LAUNCH_FAILED,
                "accepted but never launched within grace " + LAUNCH_GRACE_SECONDS + "s", null, 0);
    }

    @Override
    public GetGenerationTaskResponse getGenerationTask(GetGenerationTaskRequest request) {
        AuthValidationClient.AuthValidationResult auth;
        try {
            auth = taskCreditSupport.validateSession(request.getSessionToken());
        } catch (TaskCreditSupport.AuthUnavailableException e) {
            return getQueryError(ERR_INTERNAL, "auth validation did not respond");
        }
        if (!auth.isValid()) {
            return getQueryError(ERR_UNAUTHENTICATED, "session token invalid: " + auth.getMessage());
        }
        GenerationTaskEntity task = taskMapper.findById(request.getTaskId());
        // 属主校验：任务只对本主可见，查别人的任务与查不存在的任务同一应答。
        if (task == null || !auth.getUserId().equals(task.getUserId())) {
            return getQueryError(ERR_TASK_NOT_FOUND, "task not found: " + request.getTaskId());
        }

        // 非终态任务做惰性推进：ACCEPTED 超宽限置失败终态；RUNNING 读运行实态，
        // 运行已终态或超规格时限则置终态并结算。
        String runStatusJson = "";
        if (!GenerationTaskStateMachine.isTerminal(task.getStatus())) {
            if (GenerationTaskStateMachine.RUNNING.equals(task.getStatus()) && task.getRunId() != null) {
                try {
                    AgentRunStatusMessage runStatus = agentRunClient.getRunStatus(task.getUserId(), task.getRunId());
                    if (isRunTerminal(runStatus.getStatus()) || isTaskTimedOut(task)) {
                        settleByRunStatus(task, runStatus);
                    } else {
                        runStatusJson = JsonFormat.printer().print(runStatus);
                    }
                } catch (Exception e) {
                    log.warn("getRunStatus failed, task left as-is: task={} err={}", task.getId(), e.toString());
                }
            } else {
                advanceAcceptedIfStale(task);
            }
            task = taskMapper.findById(task.getId());
        }

        return GetGenerationTaskResponse.newBuilder()
                .setTaskId(task.getId())
                .setStatus(toProtoStatus(task.getStatus()))
                .setRunId(task.getRunId() == null ? "" : task.getRunId())
                .setIncomplete(Boolean.TRUE.equals(task.getIncomplete()))
                .setErrorCode(task.getErrorCode() == null ? "" : task.getErrorCode())
                .setErrorMessage(task.getErrorMessage() == null ? "" : task.getErrorMessage())
                .setRunStatusJson(runStatusJson)
                .setCreditCharged(task.getCreditCharged() == null ? 0 : task.getCreditCharged())
                .setCreditSettled(task.getCreditSettled() == null ? 0 : task.getCreditSettled())
                .setCreatedAtEpoch(task.getCreatedAt() == null ? 0 : task.getCreatedAt().toEpochSecond())
                .setFinishedAtEpoch(task.getFinishedAt() == null ? 0 : task.getFinishedAt().toEpochSecond())
                .build();
    }

    /**
     * 按运行实态给 RUNNING 任务置终态并结算（结算三档，按已消耗结算）：
     * 运行成功且产物全部校验通过时实结 = 已消耗 + 附加费；运行失败、部分成功或产物未过校验按已消耗实结；
     * 超规格时限置 TASK_TIMEOUT，按状态摘要里已消耗实结，并尽力取消运行（不再继续烧积分）。
     * 已消耗的权威源是 getStatus 返回的 total_credits_consumed，与主仓库结算管线同源；
     * 不用 getRunCost（货币口径不是积分）。运行仍在进行且未超时则不动作。
     * COMPLETED/PARTIAL 会先拉取附件、用 ProductionResultValidator 校验并写入 GenerationProductStore，
     * 批准前不调用对象登记。
     */
    private void settleByRunStatus(GenerationTaskEntity task, AgentRunStatusMessage runStatus) {
        int consumed = runStatus.getTotalCreditsConsumed();
        String runState = runStatus.getStatus();
        if ("COMPLETED".equals(runState) || "PARTIAL".equals(runState)) {
            ProductIngestResult ingest = ingestRunProducts(task);
            if ("COMPLETED".equals(runState) && ingest.cleanSuccess()) {
                finalizeTerminal(task, GenerationTaskStateMachine.SUCCEEDED, null, null, runStatus,
                        consumed + SURCHARGE_CREDITS, false);
            } else if (ingest.validatedCount() > 0) {
                finalizeTerminal(task, GenerationTaskStateMachine.FAILED_INCOMPLETE, ERR_PRODUCT_INVALID,
                        productIncompleteMessage(runState, ingest), runStatus, consumed, true);
            } else {
                finalizeTerminal(task, GenerationTaskStateMachine.FAILED, ERR_PRODUCT_INVALID,
                        productIncompleteMessage(runState, ingest), runStatus, consumed, true);
            }
        } else if ("FAILED".equals(runState) || "CANCELED".equals(runState) || "EXPIRED".equals(runState)) {
            finalizeTerminal(task, GenerationTaskStateMachine.FAILED, ERR_RUN_FAILED,
                    "agent run terminated with status " + runState, runStatus, consumed, false);
        } else if (isTaskTimedOut(task)) {
            // 先取消运行再置终态：任务置终后平台不再结算，不能让运行继续烧积分。
            // 取消是尽力动作，失败记日志不阻塞置终（运行侧还有 EXPIRED 机制）。
            try {
                agentRunClient.cancelRun(task.getUserId(), task.getRunId());
            } catch (Exception e) {
                log.warn("cancelRun on timeout failed (task finalization proceeds): task={} run={} err={}",
                        task.getId(), task.getRunId(), e.toString());
            }
            finalizeTerminal(task, GenerationTaskStateMachine.FAILED, ERR_TASK_TIMEOUT,
                    "run exceeded spec timeout", runStatus, consumed, false);
        }
    }

    /**
     * 先核对状态迁移，再把「标终态、结算、成功才写实结」交给支撑类。
     */
    private void finalizeTerminal(GenerationTaskEntity task, String status, String errorCode, String errorMessage,
                                  AgentRunStatusMessage runStatus, int settledCredits) {
        finalizeTerminal(task, status, errorCode, errorMessage, runStatus, settledCredits, false);
    }

    private void finalizeTerminal(GenerationTaskEntity task, String status, String errorCode, String errorMessage,
                                  AgentRunStatusMessage runStatus, int settledCredits, boolean incomplete) {
        if (!GenerationTaskStateMachine.canTransition(task.getStatus(), status)) {
            log.warn("illegal transition skipped: task={} from={} to={}", task.getId(), task.getStatus(), status);
            return;
        }
        int charged = task.getCreditCharged() == null ? 0 : task.getCreditCharged();
        String runId = runStatus == null ? null : runStatus.getId();
        taskCreditSupport.markTerminalThenSettle(new GenerationTerminalWriter(task),
                task.getUserId(), task.getId(), charged, settledCredits,
                status, runId, errorCode, errorMessage, incomplete);
    }

    /**
     * 预扣失败或无响应时把已插入的任务标成 FAILED，不拉起运行，也不调用结算。
     */
    private CreateGenerationTaskResponse debitOrMarkFailed(GenerationTaskEntity task, String userId) {
        CreditClient.CreditChangeResult debitResult =
                taskCreditSupport.debit(userId, PRECHARGE_CREDITS, task.getId());
        if (debitResult != null && debitResult.isOk()) {
            return null;
        }
        String code = TaskCreditSupport.mapDebitFailureCode(debitResult);
        String message = debitResult == null ? "credit debit failed" : debitResult.getMessage();
        failWithoutSettle(task, code, message);
        return CreateGenerationTaskResponse.newBuilder()
                .setTaskId(task.getId())
                .setStatus(GenerationTaskStatus.FAILED)
                .setErrorCode(code)
                .setErrorMessage(message)
                .build();
    }

    private void failWithoutSettle(GenerationTaskEntity task, String errorCode, String errorMessage) {
        if (!GenerationTaskStateMachine.canTransition(task.getStatus(), GenerationTaskStateMachine.FAILED)) {
            log.warn("illegal transition skipped: task={} from={} to={}",
                    task.getId(), task.getStatus(), GenerationTaskStateMachine.FAILED);
            return;
        }
        taskCreditSupport.markFailedWithoutSettle(new GenerationTerminalWriter(task),
                GenerationTaskStateMachine.FAILED, errorCode, errorMessage);
    }

    /** 生成任务表的终态写入：字段落到 GenerationTaskMapper。 */
    private final class GenerationTerminalWriter implements TaskCreditSupport.TerminalWriter {
        private final GenerationTaskEntity task;

        private GenerationTerminalWriter(GenerationTaskEntity task) {
            this.task = task;
        }

        @Override
        public int updateTerminal(String status, String runId, String errorCode, String errorMessage,
                                  boolean incomplete) {
            task.setStatus(status);
            if (runId != null) {
                task.setRunId(runId);
            }
            task.setIncomplete(incomplete);
            task.setErrorCode(errorCode);
            task.setErrorMessage(errorMessage);
            task.setCreditSettled(0);
            task.setFinishedAt(GenerationTaskStateMachine.nowUtc());
            return taskMapper.updateTerminal(task);
        }

        @Override
        public void updateCreditSettled(String taskId, int amount) {
            taskMapper.updateCreditSettled(taskId, amount);
            task.setCreditSettled(amount);
        }
    }

    private boolean isRunTerminal(String runStatus) {
        return "COMPLETED".equals(runStatus) || "PARTIAL".equals(runStatus)
                || "FAILED".equals(runStatus) || "CANCELED".equals(runStatus) || "EXPIRED".equals(runStatus);
    }

    /** 惰性超时判定所需的规格时限从任务表的规格快照读；快照在受理时已校验，解析失败按未超时处理。 */
    private boolean isTaskTimedOut(GenerationTaskEntity task) {
        try {
            Struct.Builder builder = Struct.newBuilder();
            JsonFormat.parser().ignoringUnknownFields().merge(task.getSpecJson(), builder);
            long timeoutSeconds = (long) builder.getFieldsOrDefault("timeout_seconds",
                    com.google.protobuf.Value.getDefaultInstance()).getNumberValue();
            return GenerationTaskStateMachine.isTimedOut(task, timeoutSeconds, GenerationTaskStateMachine.nowUtc());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 管理员审核。APPROVE 把校验通过的产物登记为属主私有对象；REJECT 保持任务终态、不登记。
     * 第一次 APPROVE 登记完成后，后续 APPROVE 或 REJECT 都返回已登记对象的编号，不再重复登记。
     * 尚未登记时 REJECT 不写对象，之后仍可 APPROVE。登录与管理员名单由 HTTP 层先做。
     */
    public ReviewGenerationTaskResponse reviewGenerationTask(String taskId, String decision) {
        GenerationTaskEntity task = taskMapper.findById(taskId);
        if (task == null) {
            return reviewError(ERR_TASK_NOT_FOUND, "task not found: " + taskId);
        }
        if (!GenerationTaskStateMachine.isTerminal(task.getStatus())) {
            return reviewError(ERR_IN_PROGRESS, "generation task is not terminal: " + task.getStatus());
        }
        String normalized = decision == null ? "" : decision.trim().toUpperCase(Locale.ROOT);
        if (!"APPROVE".equals(normalized) && !"REJECT".equals(normalized)) {
            return reviewError(ERR_INVALID_SPEC, "decision must be APPROVE or REJECT");
        }
        List<DataObjectRow> registered = dataObjectMapper.listByGenTask(task.getId());
        if (registered != null && !registered.isEmpty()) {
            String objectId = registered.get(0).id() == null ? "" : registered.get(0).id();
            return new ReviewGenerationTaskResponse(task.getId(), task.getStatus(), normalized, objectId, "", "");
        }
        if ("REJECT".equals(normalized)) {
            return new ReviewGenerationTaskResponse(task.getId(), task.getStatus(), "REJECT", "", "", "");
        }
        List<GenerationProductEntity> validated = generationProductStore.listValidated(task.getId());
        if (validated.isEmpty()) {
            return reviewError(ERR_PRODUCT_INVALID, "no validated generation product to register");
        }
        byte[] csv = generationProductStore.concatValidatedCsv(task.getId());
        if (csv == null || csv.length == 0) {
            return reviewError(ERR_PRODUCT_INVALID, "validated generation product is empty");
        }
        DataObjectRegistryService.RegisterCommand cmd;
        try {
            cmd = buildRegisterCommand(task, csv);
        } catch (IllegalArgumentException e) {
            return reviewError(ERR_INVALID_SPEC, e.getMessage());
        }
        try {
            DataObjectRegistryService.CardView card = registryService.register(cmd);
            String objectId = card == null || card.object() == null ? "" : card.object().id();
            return new ReviewGenerationTaskResponse(task.getId(), task.getStatus(), "APPROVE", objectId, "", "");
        } catch (ObjectStoreExceptions.ConventionViolationException e) {
            return reviewError(ERR_INVALID_SPEC, e.getMessage());
        } catch (ObjectStoreExceptions.InvalidArgumentException e) {
            return reviewError(ERR_INVALID_SPEC, e.getMessage());
        } catch (Exception e) {
            List<DataObjectRow> afterConflict = dataObjectMapper.listByGenTask(task.getId());
            if (afterConflict != null && !afterConflict.isEmpty()) {
                String objectId = afterConflict.get(0).id() == null ? "" : afterConflict.get(0).id();
                return new ReviewGenerationTaskResponse(task.getId(), task.getStatus(), normalized, objectId, "", "");
            }
            log.warn("generation review register failed: task={} err={}", task.getId(), e.toString());
            return reviewError(ERR_REGISTRATION_FAILED, "register failed: " + e.getMessage());
        }
    }

    public record ReviewGenerationTaskResponse(String taskId, String status, String decision, String objectId,
                                               String errorCode, String errorMessage) {
    }

    private static ReviewGenerationTaskResponse reviewError(String code, String message) {
        return new ReviewGenerationTaskResponse("", "", "", "", code, message);
    }


    private ProductIngestResult ingestRunProducts(GenerationTaskEntity task) {
        int total = 0;
        int validated = 0;
        try {
            for (AgentArtifactMessage artifact : agentRunClient.listRunArtifacts(task.getUserId(), task.getRunId())) {
                if (!isRunOutputCsv(artifact)) {
                    continue;
                }
                total++;
                byte[] bytes = agentRunClient.downloadArtifact(task.getUserId(), artifact.getArtifactId());
                boolean ok = productionResultValidator.validate(bytes);
                generationProductStore.put(task.getId(), String.valueOf(total), bytes, ok);
                if (ok) {
                    validated++;
                }
            }
        } catch (Exception e) {
            log.warn("ingest generation products failed: task={} run={} err={}",
                    task.getId(), task.getRunId(), e.toString());
        }
        return new ProductIngestResult(total, validated);
    }

    private static boolean isRunOutputCsv(AgentArtifactMessage artifact) {
        String type = artifact.getType() == null ? "" : artifact.getType();
        if (!ARTIFACT_TYPE_RUN_OUTPUT.equals(type)) {
            return false;
        }
        String contentType = artifact.getContentType() == null ? "" : artifact.getContentType();
        String name = artifact.getName() == null ? "" : artifact.getName();
        return contentType.toLowerCase(Locale.ROOT).contains("csv")
                || name.toLowerCase(Locale.ROOT).endsWith(".csv");
    }

    private static String productIncompleteMessage(String runState, ProductIngestResult ingest) {
        return "run status " + runState + " with " + ingest.validatedCount()
                + " validated of " + ingest.totalCount() + " csv artifacts";
    }

    private DataObjectRegistryService.RegisterCommand buildRegisterCommand(GenerationTaskEntity task, byte[] csv) {
        Struct spec = parseSpec(task.getSpecJson());
        String description = firstNonBlank(specString(spec, "description"), task.getTargetObjectName());
        String coverageScope = firstNonBlank(specString(spec, "coverage_scope"), specString(spec, "coverageScope"),
                "user-generated");
        String frequency = firstNonBlank(specString(spec, "frequency"), "single_period");
        List<String> primaryKey = specStringList(spec, "primary_key");
        if (primaryKey.isEmpty()) {
            primaryKey = specStringList(spec, "primaryKey");
        }
        if (primaryKey.isEmpty()) {
            primaryKey = firstCsvHeader(csv);
        }
        if (primaryKey.isEmpty()) {
            throw new IllegalArgumentException("spec_json.primary_key is blank and csv has no header");
        }
        List<SemanticRef> semanticRefs = specSemanticRefs(spec);
        if (semanticRefs.isEmpty()) {
            throw new IllegalArgumentException("spec_json.semantic_refs is required to register");
        }
        CoverageBounds coverage = coverageFromSpecOrCsv(spec, csv);
        return new DataObjectRegistryService.RegisterCommand(
                task.getTargetObjectName(),
                description,
                "user",
                task.getUserId(),
                "private",
                semanticRefs,
                coverageScope,
                frequency,
                "agent",
                task.getId(),
                specStringList(spec, "inputs"),
                primaryKey,
                blankToNull(specString(spec, "adjustment")),
                blankToNull(specString(spec, "ccy")),
                "csv",
                "none",
                coverage.start(),
                coverage.end(),
                csv,
                List.of(),
                null,
                null);
    }

    private static Struct parseSpec(String specJson) {
        try {
            Struct.Builder builder = Struct.newBuilder();
            JsonFormat.parser().ignoringUnknownFields().merge(specJson == null ? "{}" : specJson, builder);
            return builder.build();
        } catch (Exception e) {
            throw new IllegalArgumentException("spec_json is not valid JSON object: " + e.getMessage());
        }
    }

    private static CoverageBounds coverageFromSpecOrCsv(Struct spec, byte[] csv) {
        String start = firstNonBlank(specString(spec, "coverage_start"), specString(spec, "coverageStart"));
        String end = firstNonBlank(specString(spec, "coverage_end"), specString(spec, "coverageEnd"));
        if (ISO_DATE.matcher(start).matches() && ISO_DATE.matcher(end).matches()) {
            return new CoverageBounds(start, end);
        }
        CoverageBounds fromCsv = coverageFromCsv(csv);
        if (fromCsv != null) {
            return fromCsv;
        }
        throw new IllegalArgumentException("coverage_start and coverage_end must be YYYY-MM-DD");
    }

    private static CoverageBounds coverageFromCsv(byte[] csv) {
        if (csv == null || csv.length == 0) {
            return null;
        }
        String[] lines = new String(csv, StandardCharsets.UTF_8).split("\\R", -1);
        if (lines.length < 2) {
            return null;
        }
        String[] headers = lines[0].split(",", -1);
        String min = null;
        String max = null;
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].isBlank()) {
                continue;
            }
            String[] cols = lines[i].split(",", -1);
            for (int c = 0; c < headers.length && c < cols.length; c++) {
                String header = headers[c].trim();
                String value = cols[c].trim();
                String day = null;
                if (DATE_HEADER.matcher(header).matches() && ISO_DATE.matcher(value).matches()) {
                    day = value;
                } else if (MS_HEADER.matcher(header).matches() && !DATE_HEADER.matcher(header).matches()) {
                    day = eastEightDay(value);
                }
                if (day == null) {
                    continue;
                }
                if (min == null || day.compareTo(min) < 0) {
                    min = day;
                }
                if (max == null || day.compareTo(max) > 0) {
                    max = day;
                }
            }
        }
        if (min == null || max == null) {
            return null;
        }
        return new CoverageBounds(min, max);
    }

    private static String eastEightDay(String millisText) {
        try {
            long millis = Long.parseLong(millisText);
            return Instant.ofEpochMilli(millis).atZone(EAST_EIGHT).toLocalDate().toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static List<String> firstCsvHeader(byte[] csv) {
        if (csv == null || csv.length == 0) {
            return List.of();
        }
        String[] lines = new String(csv, StandardCharsets.UTF_8).split("\\R", 2);
        if (lines.length == 0 || lines[0].isBlank()) {
            return List.of();
        }
        String first = lines[0].split(",", -1)[0].trim();
        return first.isEmpty() ? List.of() : List.of(first);
    }

    private static String specString(Struct spec, String key) {
        if (spec == null || !spec.containsFields(key)) {
            return "";
        }
        return spec.getFieldsOrThrow(key).getStringValue().trim();
    }

    private static List<String> specStringList(Struct spec, String key) {
        if (spec == null || !spec.containsFields(key)) {
            return List.of();
        }
        Value value = spec.getFieldsOrThrow(key);
        if (value.hasListValue()) {
            List<String> out = new ArrayList<>();
            for (Value item : value.getListValue().getValuesList()) {
                String text = item.getStringValue().trim();
                if (!text.isEmpty()) {
                    out.add(text);
                }
            }
            return out;
        }
        String text = value.getStringValue().trim();
        return text.isEmpty() ? List.of() : List.of(text);
    }

    private static List<SemanticRef> specSemanticRefs(Struct spec) {
        Value value = null;
        if (spec.containsFields("semantic_refs")) {
            value = spec.getFieldsOrThrow("semantic_refs");
        } else if (spec.containsFields("semanticRefs")) {
            value = spec.getFieldsOrThrow("semanticRefs");
        }
        if (value == null || !value.hasListValue()) {
            return List.of();
        }
        ListValue list = value.getListValue();
        List<SemanticRef> out = new ArrayList<>();
        for (Value item : list.getValuesList()) {
            if (!item.hasStructValue()) {
                continue;
            }
            Struct ref = item.getStructValue();
            String name = specString(ref, "name");
            int version = (int) ref.getFieldsOrDefault("version", Value.getDefaultInstance()).getNumberValue();
            if (!name.isBlank() && version > 0) {
                out.add(new SemanticRef(name, version));
            }
        }
        return out;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private record ProductIngestResult(int totalCount, int validatedCount) {
        boolean cleanSuccess() {
            return totalCount > 0 && validatedCount == totalCount;
        }
    }

    private record CoverageBounds(String start, String end) {
    }

    private static GenerationTaskStatus toProtoStatus(String status) {
        return switch (status) {
            case GenerationTaskStateMachine.ACCEPTED -> GenerationTaskStatus.ACCEPTED;
            case GenerationTaskStateMachine.RUNNING -> GenerationTaskStatus.RUNNING;
            case GenerationTaskStateMachine.SUCCEEDED -> GenerationTaskStatus.SUCCEEDED;
            case GenerationTaskStateMachine.FAILED -> GenerationTaskStatus.FAILED;
            case GenerationTaskStateMachine.FAILED_INCOMPLETE -> GenerationTaskStatus.FAILED_INCOMPLETE;
            default -> GenerationTaskStatus.GENERATION_TASK_STATUS_UNSPECIFIED;
        };
    }

    private static CreateGenerationTaskResponse createError(String code, String message) {
        return CreateGenerationTaskResponse.newBuilder().setErrorCode(code).setErrorMessage(message).build();
    }

    private static GetGenerationTaskResponse getQueryError(String code, String message) {
        return GetGenerationTaskResponse.newBuilder().setQueryErrorCode(code).setQueryErrorMessage(message).build();
    }
}
