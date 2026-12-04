package com.zzx.zzxaicode.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.IORuntimeException;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.zzx.zzxaicode.ai.common.CodeGenTypeRouter;
import com.zzx.zzxaicode.constants.AppConstant;
import com.zzx.zzxaicode.core.AiCodeGeneratorFacade;
import com.zzx.zzxaicode.core.builder.VueProjectBuilder;
import com.zzx.zzxaicode.core.handler.StreamHandlerExecutor;
import com.zzx.zzxaicode.core.task.AppGenerationTaskManager;
import com.zzx.zzxaicode.exception.BusinessException;
import com.zzx.zzxaicode.exception.ErrorCode;
import com.zzx.zzxaicode.exception.ThrowUtils;
import com.zzx.zzxaicode.model.dto.app.AppAddRequest;
import com.zzx.zzxaicode.model.dto.app.AppQueryRequest;
import com.zzx.zzxaicode.model.enums.ChatHistoryMessageTypeEnum;
import com.zzx.zzxaicode.model.enums.CodeGenTypeEnum;
import com.zzx.zzxaicode.model.po.App;
import com.zzx.zzxaicode.mapper.AppMapper;
import com.zzx.zzxaicode.model.po.User;
import com.zzx.zzxaicode.model.vo.AppVO;
import com.zzx.zzxaicode.model.vo.GenerationTaskStatusVO;
import com.zzx.zzxaicode.model.vo.UserVO;
import com.zzx.zzxaicode.monitor.MonitorContext;
import com.zzx.zzxaicode.monitor.MonitorContextHolder;
import com.zzx.zzxaicode.quality.QualityTaskStore;
import com.zzx.zzxaicode.quality.model.QualityTaskSnapshot;
import com.zzx.zzxaicode.service.AppService;
import com.zzx.zzxaicode.service.ChatHistoryService;
import com.zzx.zzxaicode.service.ScreenshotService;
import com.zzx.zzxaicode.service.UserService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import com.zzx.zzxaicode.quality.workspace.*;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 应用 服务层实现。
 *
 * @author <a href="https://github.com/zhaozhixuan-code/">zhaozhixuan</a>
 */
@Service
@Slf4j
public class AppServiceImpl extends ServiceImpl<AppMapper, App> implements AppService {

    // TODO 线上取消注释
    // @Value("${code.deploy-host}")
    // private String deployHost;

    // 用户服务
    @Resource
    private UserService userService;

    // AI 生成代码门面类
    @Resource
    private AiCodeGeneratorFacade aiCodeGeneratorFacade;

    // 聊天记录服务
    @Resource
    private ChatHistoryService chatHistoryService;

    // 流处理器执行器
    @Resource
    private StreamHandlerExecutor streamHandlerExecutor;

    // Vue 项目构建器
    @Resource
    private VueProjectBuilder vueProjectBuilder;

    // 截图服务
    @Resource
    private ScreenshotService screenshotService;

    @Resource
    private CodeGenTypeRouter codeGenTypeRouter;

    @Resource private QualityWorkspaceService qualityWorkspaces;
    @Resource private QualityAppLock qualityAppLock;
    @Resource private AppGenerationTaskManager appGenerationTaskManager;
    @Resource private QualityTaskStore qualityTaskStore;

    /**
     * 获取 AI 生成代码
     *
     * @param appId     应用ID
     * @param message   消息
     * @param loginUser 登录用户
     * @return 生成结果流，监控标签在组装时由模型适配器捕获
     */
    @Override
    public Flux<String> chatToGenCode(Long appId, String message, User loginUser) {
        ThrowUtils.throwIf(message == null || message.isEmpty(), ErrorCode.PARAMS_ERROR, "消息不能为空");
        App app = validateGenAccess(appId, loginUser);
        CodeGenTypeEnum genType = CodeGenTypeEnum.getEnumByValue(app.getCodeGenType());
        ThrowUtils.throwIf(genType == null, ErrorCode.PARAMS_ERROR, "代码生成类型不能为空");
        // Vue 的输入由质量任务在获得应用资格后保存，避免竞争失败的请求污染历史。
        if (genType != CodeGenTypeEnum.VUE_PROJECT) {
            chatHistoryService.addChatMessage(appId, message, ChatHistoryMessageTypeEnum.USER.getValue(), loginUser.getId());
        }
        return assembleGenerationStream(appId, message, loginUser, genType);
    }

    /**
     * 启动后台异步代码生成任务，生成生命周期与 SSE 客户端连接解耦。
     *
     * @param appId     应用 ID
     * @param message   用户需求
     * @param loginUser 登录用户
     * @return 任务初始状态
     */
    @Override
    public GenerationTaskStatusVO startGenerationTask(Long appId, String message, User loginUser) {
        ThrowUtils.throwIf(StrUtil.isBlank(message), ErrorCode.PARAMS_ERROR, "消息不能为空");
        App app = validateGenAccess(appId, loginUser);
        CodeGenTypeEnum genType = CodeGenTypeEnum.getEnumByValue(app.getCodeGenType());
        ThrowUtils.throwIf(genType == null, ErrorCode.PARAMS_ERROR, "代码生成类型不能为空");

        GenerationTaskStatusVO status = appGenerationTaskManager.startTask(
                appId,
                loginUser.getId(),
                genType.getValue(),
                message,
                () -> assembleGenerationStream(appId, message, loginUser, genType),
                () -> {
                    if (genType != CodeGenTypeEnum.VUE_PROJECT) {
                        chatHistoryService.addChatMessage(appId, message, ChatHistoryMessageTypeEnum.USER.getValue(), loginUser.getId());
                    }
                }
        );
        status.setHasPreview(hasPreview(appId, genType));
        return status;
    }

    /**
     * 查询应用当前或最近生成任务状态。
     *
     * @param appId     应用 ID
     * @param loginUser 登录用户
     * @return 任务状态视图
     */
    @Override
    public GenerationTaskStatusVO getGenerationStatus(Long appId, User loginUser) {
        App app = validateGenAccess(appId, loginUser);
        CodeGenTypeEnum genType = CodeGenTypeEnum.getEnumByValue(app.getCodeGenType());
        boolean previewReady = hasPreview(appId, genType);
        GenerationTaskStatusVO latest = appGenerationTaskManager.getLatestTask(appId);
        QualityTaskSnapshot qualityTask = genType == CodeGenTypeEnum.VUE_PROJECT && qualityTaskStore != null
                ? qualityTaskStore.latest(appId)
                : null;
        if (latest != null) {
            latest.setHasPreview(previewReady);
            if (latest.getQualityTask() == null && qualityTask != null) {
                latest.setQualityTask(qualityTask);
            }
            return latest;
        }
        String fallbackStatus = qualityTask != null ? qualityTask.status().name() : "IDLE";
        return GenerationTaskStatusVO.builder()
                .taskId(qualityTask != null ? qualityTask.taskId() : null)
                .appId(appId)
                .status(fallbackStatus)
                .codeGenType(app.getCodeGenType())
                .errorMessage(qualityTask != null && !"SUCCEEDED".equals(fallbackStatus) ? qualityTask.message() : null)
                .hasPreview(previewReady)
                .startedAt(qualityTask != null ? qualityTask.startedAt() : null)
                .finishedAt(qualityTask != null ? qualityTask.finishedAt() : null)
                .qualityTask(qualityTask)
                .build();
    }

    /**
     * 订阅指定任务的 SSE 流（支持重放和基于 seq 的断点续传）。
     *
     * @param appId     应用 ID
     * @param taskId    任务 ID
     * @param afterSeq  客户端已收到的最大序号
     * @param loginUser 登录用户
     * @return SSE 事件流
     */
    @Override
    public Flux<ServerSentEvent<String>> streamGenerationTask(Long appId, String taskId, long afterSeq, User loginUser) {
        validateGenAccess(appId, loginUser);
        ThrowUtils.throwIf(StrUtil.isBlank(taskId), ErrorCode.PARAMS_ERROR, "任务 ID 不能为空");
        return appGenerationTaskManager.subscribe(appId, taskId, Math.max(0L, afterSeq));
    }

    /**
     * 显式取消正在运行的后台生成任务。
     *
     * @param appId     应用 ID
     * @param taskId    可选任务 ID
     * @param loginUser 登录用户
     * @return 取消后的任务状态
     */
    @Override
    public GenerationTaskStatusVO cancelGenerationTask(Long appId, String taskId, User loginUser) {
        App app = validateGenAccess(appId, loginUser);
        GenerationTaskStatusVO cancelled = appGenerationTaskManager.cancelTask(appId, taskId);
        cancelled.setHasPreview(hasPreview(appId, CodeGenTypeEnum.getEnumByValue(app.getCodeGenType())));
        return cancelled;
    }

    private App validateGenAccess(Long appId, User loginUser) {
        ThrowUtils.throwIf(appId == null || appId <= 0, ErrorCode.PARAMS_ERROR, "应用 ID 不能为空");
        ThrowUtils.throwIf(loginUser == null, ErrorCode.NOT_LOGIN_ERROR, "用户未登录");
        App app = this.getById(appId);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在");
        ThrowUtils.throwIf(!loginUser.getId().equals(app.getUserId()), ErrorCode.NO_AUTH_ERROR, "无权限访问该应用");
        return app;
    }

    private Flux<String> assembleGenerationStream(Long appId, String message, User loginUser, CodeGenTypeEnum genType) {
        MonitorContextHolder.setContext(
                MonitorContext.builder()
                        .userId(String.valueOf(loginUser.getId()))
                        .appId(String.valueOf(appId))
                        .build()
        );
        try {
            Flux<String> codeStream = aiCodeGeneratorFacade.generateAndSaveCodeStream(message, genType, appId, loginUser.getId());
            return streamHandlerExecutor.doExecute(codeStream, chatHistoryService, appId, loginUser, genType);
        } finally {
            // ThreadLocal 必须由设置它的调用线程清理；流结束回调可能在其他线程运行。
            MonitorContextHolder.clearContext();
        }
    }

    private boolean hasPreview(long appId, CodeGenTypeEnum genType) {
        if (genType == null) {
            return false;
        }
        try {
            if (genType == CodeGenTypeEnum.VUE_PROJECT) {
                if (qualityWorkspaces == null) {
                    return false;
                }
                Path published = qualityWorkspaces.publishedSource(appId);
                return Files.isRegularFile(published.resolve("dist/index.html"));
            }
            Path indexFile = Path.of(AppConstant.CODE_OUTPUT_ROOT_DIR, genType.getValue() + "_" + appId, "index.html");
            return Files.isRegularFile(indexFile);
        } catch (IOException error) {
            return false;
        }
    }


    /**
     * 创建应用
     *
     * @param appAddRequest 应用创建请求
     * @param loginUser     登录用户
     * @return 应用 ID
     */
    @Override
    public Long createApp(AppAddRequest appAddRequest, User loginUser) {
        // 参数校验
        String initPrompt = appAddRequest.getInitPrompt();
        ThrowUtils.throwIf(StrUtil.isBlank(initPrompt), ErrorCode.PARAMS_ERROR, "初始化 prompt 不能为空");
        // 构造入库对象
        App app = new App();
        BeanUtil.copyProperties(appAddRequest, app);
        app.setUserId(loginUser.getId());
        // 应用名称暂时为 initPrompt 前 12 位
        app.setAppName(initPrompt.substring(0, Math.min(initPrompt.length(), 12)));
        // 使用 AI 智能选择代码生成类型
        CodeGenTypeEnum selectedCodeGenType = codeGenTypeRouter.routeCodeGenType(initPrompt);
        app.setCodeGenType(selectedCodeGenType.getValue());
        // 插入数据库
        boolean result = this.save(app);
        ThrowUtils.throwIf(!result, ErrorCode.OPERATION_ERROR);
        log.info("应用创建成功，ID: {}, 类型: {}", app.getId(), selectedCodeGenType.getValue());
        return app.getId();
    }


    /**
     * 删除应用时关联删除对话历史
     *
     * @param id 应用 ID
     * @return
     */
    @Override
    @Transactional
    public boolean removeById(Serializable id) {
        // 校验参数
        ThrowUtils.throwIf(id == null, ErrorCode.PARAMS_ERROR, "应用 ID 不能为空");
        Long appId = Long.valueOf(id.toString());
        ThrowUtils.throwIf(appId <= 0, ErrorCode.PARAMS_ERROR, "应用 ID 不能为空");
        // 删除关联的对话历史
        chatHistoryService.deleteByAppId(appId);
        // 删除应用
        return super.removeById(appId);
    }

    /**
     * 获取 AppVO
     *
     * @param app
     * @return
     */
    @Override
    public AppVO getAppVO(App app) {
        if (app == null) {
            return null;
        }
        AppVO appVO = new AppVO();
        BeanUtil.copyProperties(app, appVO);
        // 关联查询用户信息
        Long userId = app.getUserId();
        if (userId != null) {
            User user = userService.getById(userId);
            UserVO userVO = userService.getUserVO(user);
            appVO.setUser(userVO);
        }
        return appVO;
    }


    /**
     * 构造应用查询条件
     *
     * @param appQueryRequest
     * @return
     */
    @Override
    public QueryWrapper<App> getQueryWrapper(AppQueryRequest appQueryRequest) {
        if (appQueryRequest == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请求参数为空");
        }
        Long id = appQueryRequest.getId();
        String appName = appQueryRequest.getAppName();
        String cover = appQueryRequest.getCover();
        String initPrompt = appQueryRequest.getInitPrompt();
        String codeGenType = appQueryRequest.getCodeGenType();
        String deployKey = appQueryRequest.getDeployKey();
        Integer priority = appQueryRequest.getPriority();
        Long userId = appQueryRequest.getUserId();
        String sortField = appQueryRequest.getSortField();
        String sortOrder = appQueryRequest.getSortOrder();
        // 空查询项不参与过滤。
        return new QueryWrapper<App>()
                .eq(id != null, "id", id)
                .like(StrUtil.isNotBlank(appName), "appName", appName)
                .like(StrUtil.isNotBlank(cover), "cover", cover)
                .like(StrUtil.isNotBlank(initPrompt), "initPrompt", initPrompt)
                .eq(StrUtil.isNotBlank(codeGenType), "codeGenType", codeGenType)
                .eq(StrUtil.isNotBlank(deployKey), "deployKey", deployKey)
                .eq(priority != null, "priority", priority)
                .eq(userId != null, "userId", userId)
                .orderBy(StrUtil.isNotBlank(sortField), "ascend".equals(sortOrder), sortField);
    }

    /**
     * 获取应用封装列表
     *
     * @param appList
     * @return
     */
    @Override
    public List<AppVO> getAppVOList(List<App> appList) {
        if (CollUtil.isEmpty(appList)) {
            return new ArrayList<>();
        }
        // 批量获取用户信息，避免 N+1 查询问题
        Set<Long> userIds = appList.stream()
                .map(App::getUserId)
                .collect(Collectors.toSet());
        Map<Long, UserVO> userVOMap = userService.listByIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, userService::getUserVO));
        return appList.stream().map(app -> {
            AppVO appVO = getAppVO(app);
            UserVO userVO = userVOMap.get(app.getUserId());
            appVO.setUser(userVO);
            return appVO;
        }).collect(Collectors.toList());
    }

    /**
     * 应用部署
     *
     * @param appId     应用 ID
     * @param loginUser 登录用户
     * @return 部署返回的 URL 路径
     */
    @Override
    public String deployApp(Long appId, User loginUser) {
        // 1. 参数校验
        ThrowUtils.throwIf(appId == null || appId <= 0, ErrorCode.PARAMS_ERROR, "应用 ID 不能为空");
        ThrowUtils.throwIf(loginUser == null, ErrorCode.NOT_LOGIN_ERROR, "用户未登录");
        // 2. 查询应用信息
        App app = this.getById(appId);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在");
        // 3. 校验用户是否有权限部署该应用
        ThrowUtils.throwIf(!loginUser.getId().equals(app.getUserId()), ErrorCode.NO_AUTH_ERROR, "无权限访问该应用");
        // 部署全程持有与生成相同的租约，避免读取尚在确认或切换的源码和产物。
        try (var lease=qualityAppLock.acquire(appId)) {
        // 4. 检查是否已经有 deployKey
        String deployKey = app.getDeployKey();
        if (StrUtil.isBlank(deployKey)) {
            deployKey = RandomUtil.randomString(6);
        }
        // 5. 检查原文件目录是否存在
        String codeGenType = app.getCodeGenType();
        String sourceDirName = codeGenType + "_" + appId;
        String sourceDirPath = "vue_project".equals(codeGenType)?qualityWorkspaces.publishedSource(appId).toString()
                :AppConstant.CODE_OUTPUT_ROOT_DIR + File.separator + sourceDirName;
        File sourceDir = new File(sourceDirPath);
        if (!sourceDir.exists() || !sourceDir.isDirectory()) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "应用代码不存在，请先生成代码");
        }
        // 6. Vue 项目特殊处理，执行构建
        CodeGenTypeEnum codeGenTypeEnum = CodeGenTypeEnum.getEnumByValue(codeGenType);
        if (codeGenTypeEnum == CodeGenTypeEnum.VUE_PROJECT) {
            // 发布已确认的产物，不在宿主机重新执行生成项目，也不因部署覆盖检查证据。
            // 检查 dist 目录是否存在
            File distDir = new File(sourceDirPath, "dist");
            ThrowUtils.throwIf(!distDir.exists(), ErrorCode.SYSTEM_ERROR, "构建 Vue 项目完成，但未生成dist目录");
            // 构建完成后，需要将构建后的文件复制到部署目录
            sourceDir = distDir;
        }

        // 7. 复制文件到部署目录
        String deployDirPath = AppConstant.CODE_DEPLOY_ROOT_DIR + File.separator + deployKey;

        try {
            FileUtil.copyContent(sourceDir, new File(deployDirPath), true);
        } catch (IORuntimeException e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "部署失败：" + e.getMessage());
        }
        // 8. 更新部署的 deployKey 和 deployedTime
        App updateApp = new App();
        updateApp.setId(appId);
        updateApp.setDeployKey(deployKey);
        updateApp.setDeployedTime(LocalDateTime.now());
        boolean update = this.updateById(updateApp);
        ThrowUtils.throwIf(!update, ErrorCode.SYSTEM_ERROR, "更新应用信息失败");
        // 9. 得到可访问的 URL
        // TODO 10. 构建应用访问 URL
        // String appDeployUrl = String.format("%s/%s/", deployHost, deployKey);
        String appDeployUrl = AppConstant.CODE_DEPLOY_HOST + "/" + deployKey + "/";
        // 10. 异步生成封面截图并且更新封面
        generateAppScreenshot(appId, appDeployUrl);
        return appDeployUrl;
        } catch(IOException error) { throw new BusinessException(ErrorCode.SYSTEM_ERROR,"读取成功产物失败"); }
    }

    /**
     * 异步调用截图服务
     *
     * @param appId        应用 ID
     * @param appDeployUrl 应用部署的 URL
     */
    @Override
    public void generateAppScreenshot(Long appId, String appDeployUrl) {
        Thread.startVirtualThread(() -> {
            String screenshotUrl = screenshotService.generateAndUploadScreenshot(appDeployUrl);
            // 更新数据库
            App updateApp = new App();
            updateApp.setId(appId);
            updateApp.setCover(screenshotUrl);
            boolean update = this.updateById(updateApp);
            ThrowUtils.throwIf(!update, ErrorCode.SYSTEM_ERROR, "更新应用封面失败");
        });
    }

}
