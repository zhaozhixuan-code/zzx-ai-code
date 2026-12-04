import request from '@/request'

export type GenerationTaskStatus =
  | 'RUNNING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'INTERRUPTED'
  | 'IDLE'

export interface GenerationTaskStatusVO {
  taskId?: string
  appId: number | string
  status: GenerationTaskStatus
  codeGenType?: string
  userMessage?: string
  errorMessage?: string
  hasPreview?: boolean
  startedAt?: string
  finishedAt?: string
}

/** 发起后台异步代码生成任务 */
export const startCodeGen = (body: { appId: number | string; message: string }) =>
  request<{ code: number; data?: GenerationTaskStatusVO; message?: string }>('/app/chat/gen/start', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
    },
    data: body,
  })

/** 查询应用当前或最近一次代码生成任务状态 */
export const getCodeGenStatus = (appId: number | string) =>
  request<{ code: number; data?: GenerationTaskStatusVO; message?: string }>('/app/chat/gen/status', {
    method: 'GET',
    params: { appId },
  })

/** 显式停止正在运行的后台生成任务 */
export const cancelCodeGen = (body: { appId: number | string; taskId?: string }) =>
  request<{ code: number; data?: GenerationTaskStatusVO; message?: string }>('/app/chat/gen/cancel', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
    },
    data: body,
  })
