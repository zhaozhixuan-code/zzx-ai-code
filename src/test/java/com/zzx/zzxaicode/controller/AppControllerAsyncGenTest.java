package com.zzx.zzxaicode.controller;

import com.zzx.zzxaicode.exception.BusinessException;
import com.zzx.zzxaicode.exception.ErrorCode;
import com.zzx.zzxaicode.model.dto.app.AppChatGenCancelRequest;
import com.zzx.zzxaicode.model.dto.app.AppChatGenRequest;
import com.zzx.zzxaicode.model.po.User;
import com.zzx.zzxaicode.model.vo.GenerationTaskStatusVO;
import com.zzx.zzxaicode.service.AppService;
import com.zzx.zzxaicode.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 验证异步生成接口（start / status / stream / cancel）的参数校验与 Last-Event-ID 续传解析。
 */
class AppControllerAsyncGenTest {

    @Test
    void startStatusStreamCancelDelegateCorrectly() {
        var controller = new AppController();
        var appService = mock(AppService.class);
        var userService = mock(UserService.class);
        ReflectionTestUtils.setField(controller, "appService", appService);
        ReflectionTestUtils.setField(controller, "userService", userService);

        var user = new User();
        user.setId(10L);
        var request = new MockHttpServletRequest();
        when(userService.getLoginUser(request)).thenReturn(user);

        var startReq = new AppChatGenRequest();
        startReq.setAppId(88L);
        startReq.setMessage("做一个导航站");
        var started = GenerationTaskStatusVO.builder().appId(88L).taskId("t-1").status("RUNNING").build();
        when(appService.startGenerationTask(88L, "做一个导航站", user)).thenReturn(started);

        var startResp = controller.startChatGen(startReq, request);
        assertEquals(0, startResp.getCode());
        assertEquals("t-1", startResp.getData().getTaskId());

        when(appService.getGenerationStatus(88L, user)).thenReturn(started);
        var statusResp = controller.getChatGenStatus(88L, request);
        assertEquals("RUNNING", statusResp.getData().getStatus());

        when(appService.streamGenerationTask(88L, "t-1", 5L, user))
                .thenReturn(Flux.just(ServerSentEvent.<String>builder().id("6").data("{\"d\":\"ok\"}").build()));
        List<ServerSentEvent<String>> events = controller.streamChatGen(88L, "t-1", 0L, "5", request)
                .collectList().block();
        assertNotNull(events);
        assertEquals(1, events.size());
        verify(appService).streamGenerationTask(88L, "t-1", 5L, user);

        var cancelReq = new AppChatGenCancelRequest();
        cancelReq.setAppId(88L);
        cancelReq.setTaskId("t-1");
        var cancelled = GenerationTaskStatusVO.builder().appId(88L).taskId("t-1").status("CANCELLED").build();
        when(appService.cancelGenerationTask(88L, "t-1", user)).thenReturn(cancelled);
        assertEquals("CANCELLED", controller.cancelChatGen(cancelReq, request).getData().getStatus());
    }

    @Test
    void invalidParamsAreRejectedBeforeCallingService() {
        var controller = new AppController();
        var appService = mock(AppService.class);
        var userService = mock(UserService.class);
        ReflectionTestUtils.setField(controller, "appService", appService);
        ReflectionTestUtils.setField(controller, "userService", userService);

        var req = new AppChatGenRequest();
        req.setAppId(1L);
        req.setMessage("   ");
        BusinessException blankMsg = assertThrows(BusinessException.class,
                () -> controller.startChatGen(req, new MockHttpServletRequest()));
        assertEquals(ErrorCode.PARAMS_ERROR.getCode(), blankMsg.getCode());
        verifyNoInteractions(appService);
    }
}
