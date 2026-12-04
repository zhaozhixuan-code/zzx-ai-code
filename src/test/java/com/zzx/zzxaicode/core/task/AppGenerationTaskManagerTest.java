package com.zzx.zzxaicode.core.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zzx.zzxaicode.exception.BusinessException;
import com.zzx.zzxaicode.exception.ErrorCode;
import com.zzx.zzxaicode.quality.QualityWorkflowService;
import com.zzx.zzxaicode.service.ChatHistoryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 验证后台异步任务托管、断线不中断、重放续传、并发互斥与显式取消行为。
 */
class AppGenerationTaskManagerTest {

    private AppGenerationTaskManager manager;

    @AfterEach
    void tearDown() {
        if (manager != null) {
            manager.shutdown();
        }
    }

    @Test
    void subscriberDisconnectDoesNotCancelUpstreamAndReplaysAllEvents() throws Exception {
        var history = mock(ChatHistoryService.class);
        manager = new AppGenerationTaskManager(history, new ObjectMapper().registerModule(new JavaTimeModule()));

        Sinks.Many<String> upstream = Sinks.many().unicast().onBackpressureBuffer();
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        CountDownLatch completedLatch = new CountDownLatch(1);

        var status = manager.startTask(
                100L,
                1L,
                "html",
                "做一个计算器",
                () -> upstream.asFlux()
                        .doOnCancel(() -> upstreamCancelled.set(true))
                        .doOnComplete(completedLatch::countDown),
                null
        );

        upstream.tryEmitNext("chunk-1");
        upstream.tryEmitNext("chunk-2");

        // 模拟前端刷新前只收到第一条就断开订阅
        var firstSub = manager.subscribe(100L, status.getTaskId(), 0).take(1).collectList().block(Duration.ofSeconds(3));
        assertNotNull(firstSub);
        assertEquals(1, firstSub.size());
        assertFalse(upstreamCancelled.get());

        // 断开后后台继续输出并完成
        upstream.tryEmitNext("chunk-3");
        upstream.tryEmitComplete();
        assertTrue(completedLatch.await(3, TimeUnit.SECONDS));
        assertFalse(upstreamCancelled.get());

        // 刷新后重连从头重放全部已产出事件并收到 done
        List<ServerSentEvent<String>> replayed = manager.subscribe(100L, status.getTaskId(), 0)
                .collectList().block(Duration.ofSeconds(3));
        assertNotNull(replayed);
        assertEquals(4, replayed.size());
        assertEquals("{\"d\":\"chunk-1\"}", replayed.get(0).data());
        assertEquals("{\"d\":\"chunk-2\"}", replayed.get(1).data());
        assertEquals("{\"d\":\"chunk-3\"}", replayed.get(2).data());
        assertEquals("done", replayed.get(3).event());

        // 按 seq 断点续传仅获取 seq > 2 的剩余事件
        List<ServerSentEvent<String>> resumed = manager.subscribe(100L, status.getTaskId(), 2)
                .collectList().block(Duration.ofSeconds(3));
        assertNotNull(resumed);
        assertEquals(2, resumed.size());
        assertEquals("{\"d\":\"chunk-3\"}", resumed.get(0).data());
        assertEquals("done", resumed.get(1).event());
    }

    @Test
    void concurrentStartOnSameAppIsRejected() {
        var history = mock(ChatHistoryService.class);
        manager = new AppGenerationTaskManager(history, new ObjectMapper().registerModule(new JavaTimeModule()));

        Sinks.Many<String> upstream = Sinks.many().unicast().onBackpressureBuffer();
        manager.startTask(101L, 1L, "html", "first", upstream::asFlux, null);

        BusinessException conflict = assertThrows(BusinessException.class, () ->
                manager.startTask(101L, 1L, "html", "second", () -> Flux.just("x"), null));
        assertEquals(ErrorCode.OPERATION_ERROR.getCode(), conflict.getCode());
    }

    @Test
    void explicitCancelDisposesUpstreamAndSavesCancelledHistory() throws Exception {
        var history = mock(ChatHistoryService.class);
        manager = new AppGenerationTaskManager(history, new ObjectMapper().registerModule(new JavaTimeModule()));

        Sinks.Many<String> upstream = Sinks.many().unicast().onBackpressureBuffer();
        CountDownLatch cancelledLatch = new CountDownLatch(1);
        var status = manager.startTask(
                102L,
                2L,
                "html",
                "做一个看板",
                () -> upstream.asFlux().doOnCancel(cancelledLatch::countDown),
                null
        );

        upstream.tryEmitNext("已生成部分内容");
        // 等待后台线程消费第一条事件
        Thread.sleep(100);

        var cancelled = manager.cancelTask(102L, status.getTaskId());
        assertEquals("CANCELLED", cancelled.getStatus());
        assertTrue(cancelledLatch.await(3, TimeUnit.SECONDS));
        verify(history).addChatMessage(eq(102L), contains("[已停止生成]"), eq("ai"), eq(2L));

        List<ServerSentEvent<String>> events = manager.subscribe(102L, status.getTaskId(), 0)
                .collectList().block(Duration.ofSeconds(3));
        assertNotNull(events);
        assertEquals("business-error", events.getLast().event());
        assertTrue(events.stream().noneMatch(e -> "done".equals(e.event())));
    }

    @Test
    void qualityEventsUpdateStatusSnapshotAndEvictAfterRetention() throws Exception {
        var history = mock(ChatHistoryService.class);
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        manager = new AppGenerationTaskManager(history, mapper, Duration.ofMillis(120));

        String qualityRunningJson = "{\"taskId\":\"q-1\",\"appId\":103,\"status\":\"RUNNING\",\"stage\":\"GENERATING\",\"repairAttempts\":0,\"maxRepairAttempts\":2,\"message\":\"正在生成\",\"reports\":[],\"repairs\":[]}";
        String qualitySucceededJson = "{\"taskId\":\"q-1\",\"appId\":103,\"status\":\"SUCCEEDED\",\"stage\":\"SUCCEEDED\",\"repairAttempts\":0,\"maxRepairAttempts\":2,\"message\":\"质量检查通过\",\"reports\":[],\"repairs\":[]}";
        var status = manager.startTask(
                103L,
                3L,
                "vue_project",
                "vue app",
                () -> Flux.just(
                        QualityWorkflowService.EVENT_PREFIX + qualityRunningJson,
                        "hello",
                        QualityWorkflowService.EVENT_PREFIX + qualitySucceededJson
                ),
                null
        );

        List<ServerSentEvent<String>> events = manager.subscribe(103L, status.getTaskId(), 0)
                .collectList().block(Duration.ofSeconds(3));
        assertNotNull(events);
        assertEquals("quality", events.getFirst().event());
        assertEquals("done", events.getLast().event());
        assertNotNull(manager.getLatestTask(103L));
        assertEquals("SUCCEEDED", manager.getLatestTask(103L).getStatus());
        assertNotNull(manager.getLatestTask(103L).getQualityTask());

        Thread.sleep(250);
        assertNull(manager.getLatestTask(103L));
    }

    @Test
    void qualityFailureBeforeNormalCompletionMarksTaskFailedAndSkipsDone() {
        var history = mock(ChatHistoryService.class);
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        manager = new AppGenerationTaskManager(history, mapper);

        String qualityFailedJson = "{\"taskId\":\"q-2\",\"appId\":104,\"status\":\"FAILED\",\"stage\":\"FAILED\",\"repairAttempts\":2,\"maxRepairAttempts\":2,\"message\":\"构建检查未通过\",\"reports\":[],\"repairs\":[]}";
        var status = manager.startTask(
                104L,
                4L,
                "vue_project",
                "vue app",
                () -> Flux.just(QualityWorkflowService.EVENT_PREFIX + qualityFailedJson),
                null
        );

        List<ServerSentEvent<String>> events = manager.subscribe(104L, status.getTaskId(), 0)
                .collectList().block(Duration.ofSeconds(3));
        assertNotNull(events);
        assertEquals("quality", events.getFirst().event());
        assertEquals("business-error", events.getLast().event());
        assertTrue(events.stream().noneMatch(e -> "done".equals(e.event())));

        var latest = manager.getLatestTask(104L);
        assertNotNull(latest);
        assertEquals("FAILED", latest.getStatus());
        assertEquals("构建检查未通过", latest.getErrorMessage());
    }

    @Test
    void qualityCancelledBeforeNormalCompletionMarksTaskCancelledAndSkipsDone() {
        var history = mock(ChatHistoryService.class);
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        manager = new AppGenerationTaskManager(history, mapper);

        String qualityCancelledJson = "{\"taskId\":\"q-3\",\"appId\":105,\"status\":\"CANCELLED\",\"stage\":\"CANCELLED\",\"repairAttempts\":0,\"maxRepairAttempts\":2,\"message\":\"任务已取消\",\"reports\":[],\"repairs\":[]}";
        var status = manager.startTask(
                105L,
                5L,
                "vue_project",
                "vue app",
                () -> Flux.just(QualityWorkflowService.EVENT_PREFIX + qualityCancelledJson),
                null
        );

        List<ServerSentEvent<String>> events = manager.subscribe(105L, status.getTaskId(), 0)
                .collectList().block(Duration.ofSeconds(3));
        assertNotNull(events);
        assertEquals("quality", events.getFirst().event());
        assertEquals("business-error", events.getLast().event());
        assertTrue(events.stream().noneMatch(e -> "done".equals(e.event())));

        var latest = manager.getLatestTask(105L);
        assertNotNull(latest);
        assertEquals("CANCELLED", latest.getStatus());
        assertEquals("任务已取消", latest.getErrorMessage());
    }
}
