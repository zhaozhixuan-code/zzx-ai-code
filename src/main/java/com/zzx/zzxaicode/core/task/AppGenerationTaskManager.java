package com.zzx.zzxaicode.core.task;

import cn.hutool.json.JSONUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzx.zzxaicode.exception.BusinessException;
import com.zzx.zzxaicode.exception.ErrorCode;
import com.zzx.zzxaicode.model.enums.ChatHistoryMessageTypeEnum;
import com.zzx.zzxaicode.model.enums.CodeGenTypeEnum;
import com.zzx.zzxaicode.model.vo.GenerationTaskStatusVO;
import com.zzx.zzxaicode.quality.QualityWorkflowService;
import com.zzx.zzxaicode.quality.model.QualityTaskSnapshot;
import com.zzx.zzxaicode.quality.model.QualityTaskStatus;
import com.zzx.zzxaicode.service.ChatHistoryService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 单体应用后台异步生成任务管理器：将模型/质量生成流与浏览器 SSE 连接解耦，
 * 支持页面刷新重连重放、心跳保活与显式停止生成。
 */
@Component
@Slf4j
public class AppGenerationTaskManager {

    private static final String STATUS_RUNNING = "RUNNING";
    private static final String STATUS_SUCCEEDED = "SUCCEEDED";
    private static final String STATUS_FAILED = "FAILED";
    private static final String STATUS_CANCELLED = "CANCELLED";
    private static final Duration TASK_RETENTION = Duration.ofMinutes(5);
    private static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    private static final int MAX_VISIBLE_CONTENT_CHARS = 256 * 1024;

    private final ChatHistoryService chatHistoryService;
    private final ObjectMapper objectMapper;
    private final Duration retention;
    private final ConcurrentHashMap<Long, GenerationTask> tasksByApp = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, GenerationTask> tasksById = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleanupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "gen-task-cleanup");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 构造默认保留时长的任务管理器。
     *
     * @param chatHistoryService 对话历史服务，用于显式取消时记录可见状态
     * @param objectMapper       JSON 序列化器，用于解析质量事件快照
     */
    @Autowired
    public AppGenerationTaskManager(ChatHistoryService chatHistoryService, ObjectMapper objectMapper) {
        this(chatHistoryService, objectMapper, TASK_RETENTION);
    }

    /**
     * 供测试指定任务保留时长的构造函数。
     *
     * @param chatHistoryService 对话历史服务
     * @param objectMapper       JSON 序列化器
     * @param retention          终态任务内存保留时长
     */
    AppGenerationTaskManager(ChatHistoryService chatHistoryService, ObjectMapper objectMapper, Duration retention) {
        this.chatHistoryService = chatHistoryService;
        this.objectMapper = objectMapper;
        this.retention = retention;
    }

    /**
     * 启动一个后台异步生成任务；同一应用存在运行中任务时拒绝并发启动。
     *
     * @param appId          应用 ID
     * @param userId         用户 ID
     * @param codeGenType    代码生成类型
     * @param userMessage    用户需求
     * @param streamSupplier 上游生成流提供器，在调用线程同步组装以便捕获监控上下文和校验输入
     * @param beforeSubscribe 占位成功后、订阅前执行的准备动作（如写入普通模式用户消息）
     * @return 任务初始状态视图
     */
    public GenerationTaskStatusVO startTask(long appId,
                                            long userId,
                                            String codeGenType,
                                            String userMessage,
                                            Supplier<Flux<String>> streamSupplier,
                                            Runnable beforeSubscribe) {
        String taskId = UUID.randomUUID().toString();
        GenerationTask task = new GenerationTask(taskId, appId, userId, codeGenType, userMessage, Instant.now());

        GenerationTask existing = tasksByApp.compute(appId, (key, current) -> {
            if (current != null && STATUS_RUNNING.equals(current.status)) {
                return current;
            }
            return task;
        });
        if (existing != task) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "当前应用正在生成，请稍后重试");
        }
        tasksById.put(taskId, task);

        Flux<String> upstream;
        try {
            upstream = streamSupplier.get();
            if (beforeSubscribe != null) {
                beforeSubscribe.run();
            }
        } catch (RuntimeException error) {
            tasksByApp.remove(appId, task);
            tasksById.remove(taskId, task);
            throw error;
        }

        Disposable subscription = upstream
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        chunk -> onChunk(task, chunk),
                        error -> onError(task, error),
                        () -> onComplete(task)
                );
        task.bindUpstream(subscription);
        return task.toStatusVO(null);
    }

    /**
     * 订阅指定任务的 SSE 流；先重放 seq > afterSeq 的已产生事件，再持续推送实时事件并附带心跳。
     * 客户端断开连接仅取消当前订阅者，不会停止后台生成任务。
     *
     * @param appId    应用 ID
     * @param taskId   任务 ID
     * @param afterSeq 客户端已收到的最大事件序号（0 表示从头重放）
     * @return SSE 事件流
     */
    public Flux<ServerSentEvent<String>> subscribe(long appId, String taskId, long afterSeq) {
        GenerationTask task = tasksById.get(taskId);
        if (task == null || task.appId != appId) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "生成任务不存在或已过期");
        }
        return task.subscribe(afterSeq);
    }

    /**
     * 查询内存中的最新任务状态（可能为空，表示无活跃或近期已结束任务）。
     *
     * @param appId 应用 ID
     * @return 最新任务视图或 null
     */
    public GenerationTaskStatusVO getLatestTask(long appId) {
        GenerationTask task = tasksByApp.get(appId);
        return task == null ? null : task.toStatusVO(null);
    }

    /**
     * 显式取消正在运行的后台生成任务，并记录停止状态到对话历史。
     *
     * @param appId  应用 ID
     * @param taskId 可选任务 ID；为空时取消当前应用运行中任务
     * @return 取消后的任务状态视图
     */
    public GenerationTaskStatusVO cancelTask(long appId, String taskId) {
        GenerationTask task = taskId != null && !taskId.isBlank()
                ? tasksById.get(taskId)
                : tasksByApp.get(appId);
        if (task == null || task.appId != appId) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "未找到可取消的生成任务");
        }
        String cancelledContent = task.cancel();
        if (cancelledContent != null) {
            try {
                chatHistoryService.addChatMessage(appId, cancelledContent,
                        ChatHistoryMessageTypeEnum.AI.getValue(), task.userId);
            } catch (RuntimeException error) {
                log.warn("记录取消历史失败，appId={}, taskId={}", appId, task.taskId, error);
            }
            scheduleEviction(task);
        }
        return task.toStatusVO(null);
    }

    /**
     * 应用关闭时取消所有未完成任务并停止清理线程池。
     */
    @PreDestroy
    public void shutdown() {
        for (GenerationTask task : tasksByApp.values()) {
            if (STATUS_RUNNING.equals(task.status)) {
                task.cancel();
            }
        }
        cleanupScheduler.shutdownNow();
    }

    private void onChunk(GenerationTask task, String chunk) {
        if (chunk == null) {
            return;
        }
        if (chunk.startsWith(QualityWorkflowService.EVENT_PREFIX)) {
            String payload = chunk.substring(QualityWorkflowService.EVENT_PREFIX.length());
            QualityTaskSnapshot snapshot = parseQualitySnapshot(payload);
            task.emitQuality(payload, snapshot);
            return;
        }
        task.emitMessage(chunk);
    }

    private void onComplete(GenerationTask task) {
        if (task.complete()) {
            scheduleEviction(task);
        }
    }

    private void onError(GenerationTask task, Throwable error) {
        log.warn("后台生成任务失败，appId={}, taskId={}", task.appId, task.taskId, error);
        int code = error instanceof BusinessException business
                ? business.getCode()
                : ErrorCode.SYSTEM_ERROR.getCode();
        String reason = error instanceof BusinessException
                ? error.getMessage()
                : "生成执行异常，请查看质量报告";
        if (task.fail(code, reason)) {
            scheduleEviction(task);
        }
    }

    private QualityTaskSnapshot parseQualitySnapshot(String payload) {
        if (objectMapper == null) {
            return null;
        }
        try {
            return objectMapper.readValue(payload, QualityTaskSnapshot.class);
        } catch (Exception error) {
            log.debug("解析质量快照失败: {}", error.getMessage());
            return null;
        }
    }

    private void scheduleEviction(GenerationTask task) {
        long delayMillis = Math.max(0L, retention.toMillis());
        if (cleanupScheduler.isShutdown()) {
            return;
        }
        cleanupScheduler.schedule(() -> {
            tasksByApp.remove(task.appId, task);
            tasksById.remove(task.taskId, task);
        }, delayMillis, TimeUnit.MILLISECONDS);
    }

    private record GenerationEvent(long seq, String event, String data) {
        ServerSentEvent<String> toSse() {
            var builder = ServerSentEvent.<String>builder()
                    .id(String.valueOf(seq))
                    .data(data);
            if (event != null && !event.isEmpty()) {
                builder.event(event);
            }
            return builder.build();
        }
    }

    private static final class GenerationTask {
        final String taskId;
        final long appId;
        final long userId;
        final String codeGenType;
        final String userMessage;
        final Instant startedAt;
        final Object emitGate = new Object();
        final Sinks.Many<GenerationEvent> sink = Sinks.many().replay().all();
        final StringBuilder visibleContent = new StringBuilder();

        volatile String status = STATUS_RUNNING;
        volatile String errorMessage;
        volatile Instant finishedAt;
        volatile QualityTaskSnapshot latestQualityTask;
        volatile Disposable upstream;
        volatile boolean cancelRequested;
        long nextSeq = 0L;

        GenerationTask(String taskId, long appId, long userId, String codeGenType, String userMessage, Instant startedAt) {
            this.taskId = taskId;
            this.appId = appId;
            this.userId = userId;
            this.codeGenType = codeGenType;
            this.userMessage = userMessage;
            this.startedAt = startedAt;
        }

        void bindUpstream(Disposable subscription) {
            boolean shouldDispose;
            synchronized (emitGate) {
                this.upstream = subscription;
                shouldDispose = cancelRequested;
            }
            if (shouldDispose && subscription != null) {
                subscription.dispose();
            }
        }

        void emitMessage(String chunk) {
            synchronized (emitGate) {
                if (!STATUS_RUNNING.equals(status)) {
                    return;
                }
                if (visibleContent.length() < MAX_VISIBLE_CONTENT_CHARS) {
                    int remaining = MAX_VISIBLE_CONTENT_CHARS - visibleContent.length();
                    visibleContent.append(chunk, 0, Math.min(chunk.length(), remaining));
                }
                String jsonData = JSONUtil.toJsonStr(Map.of("d", chunk));
                sink.tryEmitNext(new GenerationEvent(++nextSeq, null, jsonData));
            }
        }

        void emitQuality(String payload, QualityTaskSnapshot snapshot) {
            synchronized (emitGate) {
                if (!STATUS_RUNNING.equals(status)) {
                    return;
                }
                if (snapshot != null) {
                    this.latestQualityTask = snapshot;
                }
                sink.tryEmitNext(new GenerationEvent(++nextSeq, "quality", payload));
            }
        }

        boolean complete() {
            synchronized (emitGate) {
                if (!STATUS_RUNNING.equals(status)) {
                    return false;
                }
                if (latestQualityTask != null && latestQualityTask.status() != QualityTaskStatus.SUCCEEDED) {
                    String snapshotMsg = latestQualityTask.message();
                    boolean hasMsg = snapshotMsg != null && !snapshotMsg.isBlank();
                    if (latestQualityTask.status() == QualityTaskStatus.CANCELLED) {
                        return finishWithError(STATUS_CANCELLED, ErrorCode.OPERATION_ERROR.getCode(),
                                hasMsg ? snapshotMsg : "已停止生成");
                    }
                    String reason = hasMsg && latestQualityTask.status() != QualityTaskStatus.RUNNING
                            ? snapshotMsg : "质量任务未确认成功";
                    return finishWithError(STATUS_FAILED, ErrorCode.OPERATION_ERROR.getCode(), reason);
                }
                if (CodeGenTypeEnum.VUE_PROJECT.getValue().equals(codeGenType) && latestQualityTask == null) {
                    return finishWithError(STATUS_FAILED, ErrorCode.OPERATION_ERROR.getCode(), "质量任务未确认成功");
                }
                status = STATUS_SUCCEEDED;
                finishedAt = Instant.now();
                sink.tryEmitNext(new GenerationEvent(++nextSeq, "done", ""));
                sink.tryEmitComplete();
                return true;
            }
        }

        boolean fail(int code, String reason) {
            synchronized (emitGate) {
                return finishWithError(STATUS_FAILED, code, reason);
            }
        }

        private boolean finishWithError(String terminalStatus, int code, String reason) {
            if (!STATUS_RUNNING.equals(status)) {
                return false;
            }
            status = terminalStatus;
            errorMessage = reason;
            finishedAt = Instant.now();
            String payload = JSONUtil.toJsonStr(Map.of("code", code, "message", reason));
            sink.tryEmitNext(new GenerationEvent(++nextSeq, "business-error", payload));
            sink.tryEmitComplete();
            return true;
        }

        /**
         * 若任务仍在运行，将其标记为 CANCELLED 并停止事件流；返回需要写入对话历史的文本（非运行时返回 null）。
         */
        String cancel() {
            Disposable toDispose;
            String recordedHistory;
            synchronized (emitGate) {
                if (!STATUS_RUNNING.equals(status)) {
                    return null;
                }
                cancelRequested = true;
                status = STATUS_CANCELLED;
                errorMessage = "已停止生成";
                finishedAt = Instant.now();
                toDispose = this.upstream;
                String prefix = visibleContent.toString();
                recordedHistory = prefix.isBlank() ? "[已停止生成]" : prefix + "\n\n[已停止生成]";
                String payload = JSONUtil.toJsonStr(Map.of(
                        "code", ErrorCode.OPERATION_ERROR.getCode(),
                        "message", "已停止生成"
                ));
                sink.tryEmitNext(new GenerationEvent(++nextSeq, "business-error", payload));
                sink.tryEmitComplete();
            }
            if (toDispose != null) {
                toDispose.dispose();
            }
            return recordedHistory;
        }

        Flux<ServerSentEvent<String>> subscribe(long afterSeq) {
            Flux<ServerSentEvent<String>> events = sink.asFlux()
                    .filter(event -> event.seq() > afterSeq)
                    .map(GenerationEvent::toSse);
            Sinks.One<Void> stopHeartbeat = Sinks.one();
            Flux<ServerSentEvent<String>> trackedEvents = events
                    .doFinally(signal -> stopHeartbeat.tryEmitEmpty());
            Flux<ServerSentEvent<String>> heartbeat = Flux.interval(HEARTBEAT_INTERVAL)
                    .map(ignored -> ServerSentEvent.<String>builder().comment("keep-alive").build())
                    .takeUntilOther(stopHeartbeat.asMono());
            return Flux.merge(trackedEvents, heartbeat);
        }

        GenerationTaskStatusVO toStatusVO(Boolean hasPreview) {
            return GenerationTaskStatusVO.builder()
                    .taskId(taskId)
                    .appId(appId)
                    .status(status)
                    .codeGenType(codeGenType)
                    .userMessage(userMessage)
                    .errorMessage(errorMessage)
                    .hasPreview(hasPreview)
                    .startedAt(startedAt)
                    .finishedAt(finishedAt)
                    .qualityTask(latestQualityTask)
                    .build();
        }
    }
}
