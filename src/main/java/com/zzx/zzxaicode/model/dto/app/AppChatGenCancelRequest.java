package com.zzx.zzxaicode.model.dto.app;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 取消正在进行的异步代码生成请求。
 */
@Data
public class AppChatGenCancelRequest implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 应用 ID
     */
    private Long appId;

    /**
     * 可选任务 ID；为空时取消该应用当前运行中的任务
     */
    private String taskId;
}
