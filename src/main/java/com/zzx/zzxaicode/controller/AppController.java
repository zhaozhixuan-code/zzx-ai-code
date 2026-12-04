package com.zzx.zzxaicode.controller;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zzx.zzxaicode.annotation.AuthCheck;
import com.zzx.zzxaicode.common.BaseResponse;
import com.zzx.zzxaicode.common.DeleteRequest;
import com.zzx.zzxaicode.common.PageRequest;
import com.zzx.zzxaicode.common.ResultUtils;
import com.zzx.zzxaicode.constants.AppConstant;
import com.zzx.zzxaicode.constants.UserConstant;
import com.zzx.zzxaicode.exception.BusinessException;
import com.zzx.zzxaicode.exception.ErrorCode;
import com.zzx.zzxaicode.exception.ThrowUtils;
import com.zzx.zzxaicode.model.dto.app.*;
import com.zzx.zzxaicode.model.po.User;
import com.zzx.zzxaicode.model.vo.AppVO;
import com.zzx.zzxaicode.model.vo.GenerationTaskStatusVO;
import com.zzx.zzxaicode.ratelimter.annotation.RateLimit;
import com.zzx.zzxaicode.ratelimter.enums.RateLimitType;
import com.zzx.zzxaicode.service.ProjectDownloadService;
import com.zzx.zzxaicode.service.UserService;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import com.zzx.zzxaicode.model.po.App;
import com.zzx.zzxaicode.service.AppService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.File;
import java.io.IOException;
import com.zzx.zzxaicode.quality.QualityWorkflowService;
import com.zzx.zzxaicode.quality.workspace.*;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 应用 控制层。
 *
 * @author <a href="https://github.com/zhaozhixuan-code/">zhaozhixuan</a>
 */
@RestController
@RequestMapping("/app")
@lombok.extern.slf4j.Slf4j
public class AppController {

    @Resource
    private AppService appService;

    @Resource
    private UserService userService;


    @Resource
    private ProjectDownloadService projectDownloadService;

    @Resource private QualityWorkspaceService qualityWorkspaces;
    @Resource private QualityAppLock qualityAppLock;


    /**
     * 下载应用代码
     *
     * @param appId    应用ID
     * @param request  请求
     * @param response 响应
     */
    @GetMapping("/download/{appId}")
    public void downloadAppCode(@PathVariable Long appId,
                                HttpServletRequest request,
                                HttpServletResponse response) {
        // 1. 基础校验
        ThrowUtils.throwIf(appId == null || appId <= 0, ErrorCode.PARAMS_ERROR, "应用ID无效");
        // 2. 查询应用信息
        App app = appService.getById(appId);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在");
        // 3. 权限校验：只有应用创建者可以下载代码
        User loginUser = userService.getLoginUser(request);
        if (!app.getUserId().equals(loginUser.getId())) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "无权限下载该应用代码");
        }
        // 4. 构建应用代码目录路径（生成目录，非部署目录）
        String codeGenType = app.getCodeGenType();
        String sourceDirName = codeGenType + "_" + appId;
        // 下载与生成/部署共用应用资格；只读上一成功源码，不接触失败任务。
        try (var lease=qualityAppLock.acquire(appId)) {
        String sourceDirPath = "vue_project".equals(codeGenType)?qualityWorkspaces.publishedSource(appId).toString()
                :AppConstant.CODE_OUTPUT_ROOT_DIR + File.separator + sourceDirName;
        // 5. 检查代码目录是否存在
        File sourceDir = new File(sourceDirPath);
        ThrowUtils.throwIf(!sourceDir.exists() || !sourceDir.isDirectory(),
                ErrorCode.NOT_FOUND_ERROR, "应用代码不存在，请先生成代码");
        // 6. 生成下载文件名（不建议添加中文内容）
        String downloadFileName = String.valueOf(appId);
        // 7. 调用通用下载服务
        projectDownloadService.downloadProjectAsZip(sourceDirPath, downloadFileName, response);
        } catch(IOException error) { throw new BusinessException(ErrorCode.SYSTEM_ERROR,"读取成功源码失败"); }
    }


    /**
     * 应用部署
     *
     * @param appDeployRequest 应用部署请求
     * @param request          请求
     * @return 应用部署结果的 URL
     */
    @PostMapping("/deploy")
    public BaseResponse<String> deployApp(@RequestBody AppDeployRequest appDeployRequest, HttpServletRequest request) {
        ThrowUtils.throwIf(appDeployRequest == null || appDeployRequest.getAppId() == null, ErrorCode.PARAMS_ERROR);
        // 获得当前登录用户
        User loginUser = userService.getLoginUser(request);
        // 调用服务部署应用获得访问 URL
        String deployUrl = appService.deployApp(appDeployRequest.getAppId(), loginUser);
        return ResultUtils.success(deployUrl);
    }


    /**
     * 获取 AI 生成代码
     *
     * @param appId   应用 id
     * @param message 用户信息
     * @param request 请求
     * @return 生成结果流
     */
    @GetMapping(value = "/chat/gen/code", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @RateLimit(limitType = RateLimitType.USER, rate = 5, rateInterval = 60, message = "AI 对话请求过于频繁，请稍后再试")
    public Flux<ServerSentEvent<String>> chatToGenCode(@RequestParam Long appId,
                                                       @RequestParam String message,
                                                       HttpServletRequest request) {
        // 参数校验
        ThrowUtils.throwIf(appId <= 0 || StrUtil.isBlank(message), ErrorCode.PARAMS_ERROR);
        ThrowUtils.throwIf(StrUtil.isBlank(message), ErrorCode.PARAMS_ERROR, "消息不能为空");
        // 获得当前登录用户
        User loginUser = userService.getLoginUser(request);
        Flux<String> contentFlux = appService.chatToGenCode(appId, message, loginUser);
        return contentFlux.map(chunk -> {
                    if(chunk.startsWith(QualityWorkflowService.EVENT_PREFIX)) {
                        return ServerSentEvent.<String>builder().event("quality")
                                .data(chunk.substring(QualityWorkflowService.EVENT_PREFIX.length())).build();
                    }
                    // 把内容包装成JSON对象
                    Map<String, String> wrapper = Map.of("d", chunk);
                    String jsonData = JSONUtil.toJsonStr(wrapper);
                    return ServerSentEvent.<String>builder()
                            .data(jsonData)
                            .build();
                })
                .concatWith(Mono.just(
                        ServerSentEvent.<String>builder()
                                .event("done")
                                .data("")
                                .build()
                ))
                // 异步流错误不能依赖 Servlet 调用线程的异常处理器；错误事件后绝不追加 done。
                .onErrorResume(error->{
                    log.warn("生成 SSE 失败，appId={}",appId,error);
                    int code=error instanceof BusinessException business?business.getCode():ErrorCode.SYSTEM_ERROR.getCode();
                    String reason=error instanceof BusinessException?error.getMessage():"生成执行异常，请查看质量报告";
                    return Flux.just(ServerSentEvent.<String>builder().event("business-error")
                            .data(JSONUtil.toJsonStr(Map.of("code",code,"message",reason))).build());
                });
    }

    /**
     * 发起后台异步代码生成任务（与 SSE 连接生命周期解耦）。
     *
     * @param genRequest 生成请求
     * @param request    HTTP 请求
     * @return 任务初始状态
     */
    @PostMapping("/chat/gen/start")
    @RateLimit(limitType = RateLimitType.USER, rate = 5, rateInterval = 60, message = "AI 对话请求过于频繁，请稍后再试")
    public BaseResponse<GenerationTaskStatusVO> startChatGen(@RequestBody AppChatGenRequest genRequest,
                                                           HttpServletRequest request) {
        ThrowUtils.throwIf(genRequest == null || genRequest.getAppId() == null || genRequest.getAppId() <= 0,
                ErrorCode.PARAMS_ERROR, "应用 ID 无效");
        ThrowUtils.throwIf(StrUtil.isBlank(genRequest.getMessage()), ErrorCode.PARAMS_ERROR, "消息不能为空");
        User loginUser = userService.getLoginUser(request);
        return ResultUtils.success(appService.startGenerationTask(genRequest.getAppId(), genRequest.getMessage(), loginUser));
    }

    /**
     * 查询应用当前或最近一次代码生成任务状态。
     *
     * @param appId   应用 ID
     * @param request HTTP 请求
     * @return 任务状态与预览可用标识
     */
    @GetMapping("/chat/gen/status")
    public BaseResponse<GenerationTaskStatusVO> getChatGenStatus(@RequestParam Long appId,
                                                               HttpServletRequest request) {
        ThrowUtils.throwIf(appId == null || appId <= 0, ErrorCode.PARAMS_ERROR, "应用 ID 无效");
        User loginUser = userService.getLoginUser(request);
        return ResultUtils.success(appService.getGenerationStatus(appId, loginUser));
    }

    /**
     * 订阅或重连代码生成 SSE 事件流（不计入生成发起限流，支持重放和断点续传）。
     *
     * @param appId       应用 ID
     * @param taskId      任务 ID
     * @param fromSeq     已收到的最大事件序号（0 表示全量重放）
     * @param lastEventId 浏览器 EventSource 重连自动携带的 Last-Event-ID 请求头
     * @param request     HTTP 请求
     * @return SSE 事件流
     */
    @GetMapping(value = "/chat/gen/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> streamChatGen(@RequestParam Long appId,
                                                       @RequestParam String taskId,
                                                       @RequestParam(defaultValue = "0") long fromSeq,
                                                       @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
                                                       HttpServletRequest request) {
        ThrowUtils.throwIf(appId == null || appId <= 0 || StrUtil.isBlank(taskId), ErrorCode.PARAMS_ERROR);
        long afterSeq = resolveAfterSeq(fromSeq, lastEventId);
        User loginUser = userService.getLoginUser(request);
        return appService.streamGenerationTask(appId, taskId, afterSeq, loginUser);
    }

    /**
     * 显式取消正在运行的后台生成任务。
     *
     * @param cancelRequest 取消请求
     * @param request       HTTP 请求
     * @return 取消后的任务状态
     */
    @PostMapping("/chat/gen/cancel")
    public BaseResponse<GenerationTaskStatusVO> cancelChatGen(@RequestBody AppChatGenCancelRequest cancelRequest,
                                                            HttpServletRequest request) {
        ThrowUtils.throwIf(cancelRequest == null || cancelRequest.getAppId() == null || cancelRequest.getAppId() <= 0,
                ErrorCode.PARAMS_ERROR, "应用 ID 无效");
        User loginUser = userService.getLoginUser(request);
        return ResultUtils.success(appService.cancelGenerationTask(cancelRequest.getAppId(), cancelRequest.getTaskId(), loginUser));
    }

    private long resolveAfterSeq(long fromSeq, String lastEventId) {
        if (fromSeq > 0) {
            return fromSeq;
        }
        if (StrUtil.isBlank(lastEventId)) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(lastEventId.trim()));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }


    /**
     * 创建应用
     *
     * @param appAddRequest 创建应用请求
     * @param request       请求
     * @return 应用 id
     */
    @PostMapping("/add")
    public BaseResponse<Long> addApp(@RequestBody AppAddRequest appAddRequest, HttpServletRequest request) {
        ThrowUtils.throwIf(appAddRequest == null, ErrorCode.PARAMS_ERROR);
        // 参数校验
        String initPrompt = appAddRequest.getInitPrompt();
        ThrowUtils.throwIf(StrUtil.isBlank(initPrompt), ErrorCode.PARAMS_ERROR, "初始化 prompt 不能为空");
        // 获取当前登录用户
        User loginUser = userService.getLoginUser(request);
        Long appId = appService.createApp(appAddRequest, loginUser);
        return ResultUtils.success(appId);
    }

    /**
     * 更新应用（用户只能更新自己的应用名称）
     *
     * @param appUpdateRequest 更新请求
     * @param request          请求
     * @return 更新结果
     */
    @PostMapping("/update")
    public BaseResponse<Boolean> updateApp(@RequestBody AppUpdateRequest appUpdateRequest, HttpServletRequest request) {
        if (appUpdateRequest == null || appUpdateRequest.getId() == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        User loginUser = userService.getLoginUser(request);
        long id = appUpdateRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        // 仅本人可更新
        if (!oldApp.getUserId().equals(loginUser.getId())) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR);
        }
        App app = new App();
        app.setId(id);
        app.setAppName(appUpdateRequest.getAppName());
        // 设置编辑时间
        app.setEditTime(LocalDateTime.now());
        boolean result = appService.updateById(app);
        ThrowUtils.throwIf(!result, ErrorCode.OPERATION_ERROR);
        return ResultUtils.success(true);
    }


    /**
     * 删除应用（用户只能删除自己的应用）
     *
     * @param deleteRequest 删除请求
     * @param request       请求
     * @return 删除结果
     */
    @PostMapping("/delete")
    public BaseResponse<Boolean> deleteApp(@RequestBody DeleteRequest deleteRequest, HttpServletRequest request) {
        if (deleteRequest == null || deleteRequest.getId() <= 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        User loginUser = userService.getLoginUser(request);
        long id = deleteRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        // 仅本人或管理员可删除
        if (!oldApp.getUserId().equals(loginUser.getId()) && !UserConstant.ADMIN_ROLE.equals(loginUser.getUserRole())) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR);
        }
        boolean result = appService.removeById(id);
        return ResultUtils.success(result);
    }


    /**
     * 根据 id 获取应用详情
     *
     * @param id 应用 id
     * @return 应用详情
     */
    @GetMapping("/get/vo")
    public BaseResponse<AppVO> getAppVOById(long id) {
        ThrowUtils.throwIf(id <= 0, ErrorCode.PARAMS_ERROR);
        // 查询数据库
        App app = appService.getById(id);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR);
        // 获取封装类（包含用户信息）
        return ResultUtils.success(appService.getAppVO(app));
    }

    /**
     * 分页获取当前用户创建的应用列表
     *
     * @param appQueryRequest 查询请求
     * @param request         请求
     * @return 应用列表
     */
    @PostMapping("/my/list/page/vo")
    public BaseResponse<Page<AppVO>> listMyAppVOByPage(@RequestBody AppQueryRequest appQueryRequest, HttpServletRequest request) {
        ThrowUtils.throwIf(appQueryRequest == null, ErrorCode.PARAMS_ERROR);
        User loginUser = userService.getLoginUser(request);
        // 限制每页最多 20 个
        long pageSize = appQueryRequest.getPageSize();
        ThrowUtils.throwIf(pageSize > 20, ErrorCode.PARAMS_ERROR, "每页最多查询 20 个应用");
        long pageNum = appQueryRequest.getPageNum();
        // 只查询当前用户的应用
        appQueryRequest.setUserId(loginUser.getId());
        QueryWrapper<App> queryWrapper = appService.getQueryWrapper(appQueryRequest);
        Page<App> appPage = appService.page(Page.of(pageNum, pageSize), queryWrapper);
        // 数据封装
        Page<AppVO> appVOPage = new Page<>(pageNum, pageSize, appPage.getTotal());
        List<AppVO> appVOList = appService.getAppVOList(appPage.getRecords());
        appVOPage.setRecords(appVOList);
        return ResultUtils.success(appVOPage);
    }

    /**
     * 公开分页展示所有已完成部署的应用，按最近部署时间排序。
     *
     * @param pageRequest 分页参数；页号至少为 1，每页 1 至 20 个应用
     * @return 已部署应用及创建者的公开展示信息，不包含生成提示词
     * @throws BusinessException 分页参数为空或超出范围时抛出参数错误
     */
    @PostMapping("/deployed/list/page/vo")
    public BaseResponse<Page<AppVO>> listDeployedAppVOByPage(@RequestBody PageRequest pageRequest) {
        ThrowUtils.throwIf(pageRequest == null, ErrorCode.PARAMS_ERROR);
        int pageNum = pageRequest.getPageNum();
        int pageSize = pageRequest.getPageSize();
        ThrowUtils.throwIf(pageNum < 1 || pageSize < 1 || pageSize > 20,
                ErrorCode.PARAMS_ERROR, "页号至少为 1，每页查询 1 至 20 个应用");

        // 部署流程复制文件成功后会同时写入部署标识与时间；草稿和空标识不进入公开列表。
        // 固定查询与排序，不接受用户、精选优先级或客户端排序条件。
        QueryWrapper<App> queryWrapper = new QueryWrapper<App>()
                .apply("deployKey IS NOT NULL AND TRIM(deployKey) <> '' AND deployedTime IS NOT NULL")
                .orderByDesc("deployedTime", "id");
        Page<App> appPage = appService.page(Page.of(pageNum, pageSize), queryWrapper);
        Page<AppVO> appVOPage = new Page<>(pageNum, pageSize, appPage.getTotal());
        List<AppVO> appVOList = appService.getAppVOList(appPage.getRecords());
        // 首页仅展示项目元信息，不公开创建者的原始需求。
        appVOList.forEach(appVO -> appVO.setInitPrompt(null));
        appVOPage.setRecords(appVOList);
        return ResultUtils.success(appVOPage);
    }

    /**
     * 分页获取精选应用列表
     *
     * @param appQueryRequest 查询请求
     * @return 精选应用列表
     */
    @PostMapping("/good/list/page/vo")
    @Cacheable(
            value = "good_app_page",
            key = "T(com.zzx.zzxaicode.utils.CacheKeyUtils).generateKey(#appQueryRequest)",
            condition = "#appQueryRequest.pageNum <= 10"
    )
    public BaseResponse<Page<AppVO>> listGoodAppVOByPage(@RequestBody AppQueryRequest appQueryRequest) {
        ThrowUtils.throwIf(appQueryRequest == null, ErrorCode.PARAMS_ERROR);
        // 限制每页最多 20 个
        long pageSize = appQueryRequest.getPageSize();
        ThrowUtils.throwIf(pageSize > 20, ErrorCode.PARAMS_ERROR, "每页最多查询 20 个应用");
        long pageNum = appQueryRequest.getPageNum();
        // 只查询精选的应用
        appQueryRequest.setPriority(AppConstant.GOOD_APP_PRIORITY);
        QueryWrapper<App> queryWrapper = appService.getQueryWrapper(appQueryRequest);
        // 分页查询
        Page<App> appPage = appService.page(Page.of(pageNum, pageSize), queryWrapper);
        // 数据封装
        Page<AppVO> appVOPage = new Page<>(pageNum, pageSize, appPage.getTotal());
        List<AppVO> appVOList = appService.getAppVOList(appPage.getRecords());
        appVOPage.setRecords(appVOList);
        return ResultUtils.success(appVOPage);
    }

    /**
     * 管理员删除应用
     *
     * @param deleteRequest 删除请求
     * @return 删除结果
     */
    @PostMapping("/admin/delete")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    public BaseResponse<Boolean> deleteAppByAdmin(@RequestBody DeleteRequest deleteRequest) {
        if (deleteRequest == null || deleteRequest.getId() <= 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        long id = deleteRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        boolean result = appService.removeById(id);
        return ResultUtils.success(result);
    }

    /**
     * 管理员更新应用
     *
     * @param appAdminUpdateRequest 更新请求
     * @return 更新结果
     */
    @PostMapping("/admin/update")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    public BaseResponse<Boolean> updateAppByAdmin(@RequestBody AppAdminUpdateRequest appAdminUpdateRequest) {
        if (appAdminUpdateRequest == null || appAdminUpdateRequest.getId() == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        long id = appAdminUpdateRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        App app = new App();
        BeanUtil.copyProperties(appAdminUpdateRequest, app);
        // 设置编辑时间
        app.setEditTime(LocalDateTime.now());
        boolean result = appService.updateById(app);
        ThrowUtils.throwIf(!result, ErrorCode.OPERATION_ERROR);
        return ResultUtils.success(true);
    }

    /**
     * 管理员分页获取应用列表
     *
     * @param appQueryRequest 查询请求
     * @return 应用列表
     */
    @PostMapping("/admin/list/page/vo")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    public BaseResponse<Page<AppVO>> listAppVOByPageByAdmin(@RequestBody AppQueryRequest appQueryRequest) {
        ThrowUtils.throwIf(appQueryRequest == null, ErrorCode.PARAMS_ERROR);
        long pageNum = appQueryRequest.getPageNum();
        long pageSize = appQueryRequest.getPageSize();
        QueryWrapper<App> queryWrapper = appService.getQueryWrapper(appQueryRequest);
        Page<App> appPage = appService.page(Page.of(pageNum, pageSize), queryWrapper);
        // 数据封装
        Page<AppVO> appVOPage = new Page<>(pageNum, pageSize, appPage.getTotal());
        List<AppVO> appVOList = appService.getAppVOList(appPage.getRecords());
        appVOPage.setRecords(appVOList);
        return ResultUtils.success(appVOPage);
    }

    /**
     * 管理员根据 id 获取应用详情
     *
     * @param id 应用 id
     * @return 应用详情
     */
    @GetMapping("/admin/get/vo")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    public BaseResponse<AppVO> getAppVOByIdByAdmin(long id) {
        ThrowUtils.throwIf(id <= 0, ErrorCode.PARAMS_ERROR);
        // 查询数据库
        App app = appService.getById(id);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR);
        // 获取封装类
        return ResultUtils.success(appService.getAppVO(app));
    }

}
