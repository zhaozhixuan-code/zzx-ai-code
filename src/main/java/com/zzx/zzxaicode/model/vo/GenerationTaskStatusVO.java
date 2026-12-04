package com.zzx.zzxaicode.model.vo;

import com.zzx.zzxaicode.quality.model.QualityTaskSnapshot;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;
import java.time.Instant;

/**
 * 应用异步代码生成任务状态视图，供页面刷新恢复与任务订阅使用。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GenerationTaskStatusVO implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 服务端任务 ID；无历史/活跃任务时可为空
     */
    private String taskId;

    /**
     * 应用 ID
     */
    private Long appId;

    /**
     * 任务状态：RUNNING / SUCCEEDED / FAILED / CANCELLED / INTERRUPTED / IDLE
     */
    private String status;

    /**
     * 代码生成类型
     */
    private String codeGenType;

    /**
     * 本轮用户输入消息
     */
    private String userMessage;

    /**
     * 失败或中断原因
     */
    private String errorMessage;

    /**
     * 是否存在可展示的预览产物
     */
    private Boolean hasPreview;

    /**
     * 任务开始时间
     */
    private Instant startedAt;

    /**
     * 任务结束时间
     */
    private Instant finishedAt;

    /**
     * 最近一次质量任务快照（Vue 工程）
     */
    private QualityTaskSnapshot qualityTask;
}
