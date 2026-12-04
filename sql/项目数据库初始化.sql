-- AI 零代码应用生成平台：单体项目数据库初始化
-- 适用：MySQL 8.0+，全新数据库初始化。
-- 结构依据：sql/create_table.sql、sql/quality_check.sql，以及单体实体和 JDBC 存储代码。
-- 库表均使用 IF NOT EXISTS；已有表会被跳过，不会校正旧表字段或补齐旧表索引。
-- 本文件只创建库表，不包含业务数据、默认账号或历史升级/删除操作。
-- 新库执行本文件即可，无需再执行上述两份建表脚本或历史群聊移除脚本。
-- Session 和模型上下文使用 Redis，不需要额外的 MySQL 表。

SET NAMES utf8mb4;

-- 一、创建并选择业务数据库
CREATE DATABASE IF NOT EXISTS `zzx_ai_code`
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;

USE `zzx_ai_code`;

-- 二、用户表：保存账号、密码摘要、资料和角色。
CREATE TABLE IF NOT EXISTS `user`
(
    `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT 'id',
    `userAccount`  VARCHAR(256) NOT NULL COMMENT '账号',
    `userPassword` VARCHAR(512) NOT NULL COMMENT '密码摘要',
    `userName`     VARCHAR(256) NULL COMMENT '用户昵称',
    `userAvatar`   VARCHAR(1024) NULL COMMENT '用户头像',
    `userProfile`  VARCHAR(512) NULL COMMENT '用户简介',
    `userRole`     VARCHAR(256) NOT NULL DEFAULT 'user' COMMENT '用户角色：user/admin',
    `editTime`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '编辑时间',
    `createTime`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updateTime`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `isDelete`     TINYINT      NOT NULL DEFAULT 0 COMMENT '是否删除：0-否，1-是',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_userAccount` (`userAccount`),
    INDEX `idx_userName` (`userName`)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '用户';

-- 三、应用表：保存生成需求、生成类型、所属用户和部署信息。
-- 保留原建表脚本的自增能力；应用代码也可显式写入分配的 ID。
CREATE TABLE IF NOT EXISTS `app`
(
    `id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT 'id',
    `appName`      VARCHAR(256) NULL COMMENT '应用名称',
    `cover`        VARCHAR(512) NULL COMMENT '应用封面',
    `initPrompt`   TEXT         NULL COMMENT '应用初始化的 prompt',
    `codeGenType`  VARCHAR(64)  NULL COMMENT '代码生成类型（枚举）',
    `deployKey`    VARCHAR(64)  NULL COMMENT '部署标识',
    `deployedTime` DATETIME     NULL COMMENT '部署时间',
    `priority`     INT          NOT NULL DEFAULT 0 COMMENT '优先级',
    `userId`       BIGINT       NOT NULL COMMENT '创建用户id',
    `editTime`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '编辑时间',
    `createTime`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updateTime`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `isDelete`     TINYINT      NOT NULL DEFAULT 0 COMMENT '是否删除：0-否，1-是',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_deployKey` (`deployKey`),
    INDEX `idx_appName` (`appName`),
    INDEX `idx_userId` (`userId`)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '应用';

-- 四、对话历史表：保存用户可见的应用对话，模型完整上下文另存于 Redis。
-- idx_single_chat 直接随表创建，避免重复执行独立 ADD INDEX 语句。
CREATE TABLE IF NOT EXISTS `chat_history`
(
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT 'id',
    `message`     TEXT        NOT NULL COMMENT '消息',
    `messageType` VARCHAR(32) NOT NULL COMMENT 'user/ai',
    `appId`       BIGINT      NOT NULL COMMENT '应用id',
    `userId`      BIGINT      NOT NULL COMMENT '创建用户id',
    `createTime`  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updateTime`  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `isDelete`    TINYINT     NOT NULL DEFAULT 0 COMMENT '是否删除：0-否，1-是',
    PRIMARY KEY (`id`),
    INDEX `idx_appId` (`appId`),
    INDEX `idx_createTime` (`createTime`),
    INDEX `idx_appId_createTime` (`appId`, `createTime`),
    INDEX `idx_single_chat` (`appId`, `userId`, `createTime`)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '对话历史';

-- 五、质量检查任务表：保存任务状态及完整 JSON 快照。
-- 质量检查默认开启，应用启动时读取本实例未结束任务，因此应在启动前建表。
CREATE TABLE IF NOT EXISTS `quality_task`
(
    `task_id`     VARCHAR(36)  NOT NULL COMMENT '服务端生成的任务 UUID',
    `app_id`      BIGINT       NOT NULL COMMENT '应用id',
    `user_id`     BIGINT       NOT NULL COMMENT '发起用户id',
    `instance_id` VARCHAR(100) NOT NULL COMMENT '执行任务的实例标识',
    `status`      VARCHAR(20)  NOT NULL COMMENT 'RUNNING/SUCCEEDED/FAILED/CANCELLED/INTERRUPTED',
    `started_at`  TIMESTAMP(3) NOT NULL COMMENT '任务开始时间，毫秒精度',
    `payload`     LONGTEXT     NOT NULL COMMENT '质量任务快照 JSON',
    `isDelete`    TINYINT      NOT NULL DEFAULT 0 COMMENT '是否删除：0-否，1-是',
    PRIMARY KEY (`task_id`),
    INDEX `idx_quality_app_started` (`app_id`, `started_at`),
    INDEX `idx_quality_instance_status` (`instance_id`, `status`)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '质量检查任务';

-- 六、质量检查轮次表：按任务和检查轮次保存报告 JSON。
-- 关联关系沿用业务代码维护，不额外引入外键或级联删除。
CREATE TABLE IF NOT EXISTS `quality_round`
(
    `task_id`     VARCHAR(36) NOT NULL COMMENT '所属质量任务 UUID',
    `check_round` INT         NOT NULL COMMENT '检查轮次',
    `payload`     LONGTEXT    NOT NULL COMMENT '本轮质量报告 JSON',
    `isDelete`    TINYINT     NOT NULL DEFAULT 0 COMMENT '是否删除：0-否，1-是',
    PRIMARY KEY (`task_id`, `check_round`)
) ENGINE = InnoDB DEFAULT CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '质量检查轮次';
