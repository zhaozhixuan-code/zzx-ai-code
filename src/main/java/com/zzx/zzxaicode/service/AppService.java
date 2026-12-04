package com.zzx.zzxaicode.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.IService;
import com.zzx.zzxaicode.model.dto.app.AppAddRequest;
import com.zzx.zzxaicode.model.dto.app.AppQueryRequest;
import com.zzx.zzxaicode.model.po.App;
import com.zzx.zzxaicode.model.po.User;
import com.zzx.zzxaicode.model.vo.AppVO;
import com.zzx.zzxaicode.model.vo.GenerationTaskStatusVO;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.util.List;

/**
 * 应用 服务层。
 *
 * @author <a href="https://github.com/zhaozhixuan-code/">zhaozhixuan</a>
 */
public interface AppService extends IService<App> {

    /**
     * 获取 AI 生成代码
     *
     * @param appId     应用ID
     * @param message   消息
     * @param loginUser 登录用户
     * @return 生成结果流
     */
    Flux<String> chatToGenCode(Long appId, String message, User loginUser);

    /**
     * 启动后台异步代码生成任务（与 SSE 连接解耦）。
     *
     * @param appId     应用 ID
     * @param message   用户需求
     * @param loginUser 登录用户
     * @return 任务初始状态
     */
    GenerationTaskStatusVO startGenerationTask(Long appId, String message, User loginUser);

    /**
     * 查询应用当前或最近生成任务状态。
     *
     * @param appId     应用 ID
     * @param loginUser 登录用户
     * @return 任务状态与预览就绪情况
     */
    GenerationTaskStatusVO getGenerationStatus(Long appId, User loginUser);

    /**
     * 订阅指定任务的 SSE 事件流（支持重放与断点续传）。
     *
     * @param appId     应用 ID
     * @param taskId    任务 ID
     * @param afterSeq  已接收序号，大于此序号的事件将被推送
     * @param loginUser 登录用户
     * @return SSE 事件流
     */
    Flux<ServerSentEvent<String>> streamGenerationTask(Long appId, String taskId, long afterSeq, User loginUser);

    /**
     * 显式停止正在运行的异步生成任务。
     *
     * @param appId     应用 ID
     * @param taskId    可选任务 ID
     * @param loginUser 登录用户
     * @return 取消后的任务状态
     */
    GenerationTaskStatusVO cancelGenerationTask(Long appId, String taskId, User loginUser);

    /**
     * 创建应用
     *
     * @param appAddRequest 应用创建请求
     * @param loginUser     登录用户
     * @return 应用 ID
     */
    Long createApp(AppAddRequest appAddRequest, User loginUser);

    /**
     * 获取 AppVO
     *
     * @param app
     * @return
     */
    AppVO getAppVO(App app);

    /**
     * 构造应用查询条件
     *
     * @param appQueryRequest
     * @return
     */
    QueryWrapper<App> getQueryWrapper(AppQueryRequest appQueryRequest);

    /**
     * 获取应用封装列表
     *
     * @param appList
     * @return
     */
    List<AppVO> getAppVOList(List<App> appList);

    /**
     * 应用部署
     *
     * @param appId     应用 ID
     * @param loginUser 登录用户
     * @return 部署返回的 URL 路径
     */
    String deployApp(Long appId, User loginUser);

    /**
     * 生成应用截图
     *
     * @param appId        应用 ID
     * @param appDeployUrl 应用部署 URL
     */
    void generateAppScreenshot(Long appId, String appDeployUrl);
}
