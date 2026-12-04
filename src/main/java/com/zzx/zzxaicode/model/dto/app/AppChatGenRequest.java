package com.zzx.zzxaicode.model.dto.app;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 发起异步代码生成请求。
 */
@Data
public class AppChatGenRequest implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 应用 ID
     */
    private Long appId;

    /**
     * 用户输入消息
     */
    private String message;
}
