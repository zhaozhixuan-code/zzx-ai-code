# Pi Agent 提交审查与部署手册

## Pi Agent 如何审查提交

1. 推送到 `master` 后，GitHub Actions 在审查开关开启时运行。脚本用 `git rev-list` 找到本次推送的提交，再用 `git show` 逐个读取改动，范围包含 `review/`、`.github/` 和文档。
2. Pi 只接收 Git diff，文件读取和 Shell 等工具处于关闭状态。提示词要求模型只报告本次提交新增、能从 diff 确认的问题，并给出文件位置和修复建议。
3. Pi 向模型网关发送严格的 JSON Schema，要求返回 `problem`（问题）、`suggestion`（修复建议）和 `urgency`（紧急程度）。紧急程度为 `P0`、`P1`、`P2` 或「无」。
4. 脚本把结果整理为「分支、提交人、出现的问题、建议如何修复、紧急程度」，记录在 Actions 日志中，并在启用通知时发到飞书。遇到 diff 超限、模型请求失败或报告无法解析等情况，「出现的问题」会写明具体原因。

## 第一步：准备服务器

- 系统用 Ubuntu 22.04 或 24.04。
- 安装 Python 3.10 或以上、`git`、`bash`、`curl`、`tar`、`ca-certificates`。
- Node.js `22.22.1` 和 Pi Agent `1.5.2` 由工作流安装。
- 工作流在 Runner 本机缓存 Pi Agent 依赖。缓存缺失、依赖文件变动或 Node.js 环境变化时会重新安装。
- 确认服务器能访问 GitHub、依赖下载源、模型接口和飞书。

## 第二步：克隆项目，准备 Runner 用户

用 `root` 登录服务器，执行以下命令。

```bash
cd /opt
git clone https://github.com/zhaozhixuan-code/zzx-ai-code.git
cd /opt/zzx-ai-code

if ! id ai-review-runner >/dev/null 2>&1; then
  useradd --system --user-group --create-home \
    --home-dir /var/lib/ai-review-runner --shell /bin/bash ai-review-runner
fi
install -d -o ai-review-runner -g ai-review-runner -m 0750 /opt/ai-commit-review-runner
```

项目已克隆时，直接进入已有项目目录。下面用 `ai-review-runner` 运行作业，也可以沿用已有的普通账号，操作时换成该账号和它的主目录。Runner 接到作业后会自动检出项目里的 `review/` 审查脚本。

## 第三步：配置 Pi 和飞书

切换到 Runner 用户，创建配置目录。

```bash
sudo -u ai-review-runner -H bash
umask 077
mkdir -p ~/.pi/agent ~/.config/ai-commit-review
chmod 0700 ~/.pi/agent ~/.config/ai-commit-review
```

用 `vi ~/.pi/agent/models.json` 填入模型网关、API Key 和模型 ID。网关使用 `/v1/responses` 时，填 `openai-responses`。使用 `/v1/chat/completions` 时，填 `openai-completions`。所用网关和模型需支持对应接口的 `json_schema` 结构化输出。

```json
{
  "providers": {
    "review-gateway": {
      "baseUrl": "https://gateway.example.com/v1",
      "api": "openai-responses",
      "apiKey": "填实际 API Key",
      "models": [{ "id": "填实际模型 ID" }]
    }
  }
}
```

用 `vi ~/.pi/agent/settings.json` 选择上面注册的模型。

```json
{
  "defaultProvider": "review-gateway",
  "defaultModel": "填与 models.json 一致的模型 ID"
}
```

打开要收消息的飞书群，添加**自定义机器人**并启用**签名校验**。已有机器人可直接沿用。用 `vi ~/.config/ai-commit-review/feishu.json` 填入配置。

```json
{
  "webhook_url": "填完整的飞书机器人 Webhook",
  "signing_secret": "填签名密钥"
}
```

换服务器时，可直接迁移旧机 Runner 的 `settings.json`、`models.json`、已有的 `auth.json` 和 `feishu.json`。旧机设置过 `PI_CODING_AGENT_DIR` 时，从该目录取 Pi 配置。复制到上面的对应目录后，文件归 Runner 用户所有，权限设为 `0600`。自定义网关原来用环境变量取 Key 时，可以直接把新机 `models.json` 的 `apiKey` 填为实际值。机器人开了 IP 白名单时，把新机的出站公网 IP 加进去。

## 第四步：注册 Runner

1. 打开 GitHub 仓库的 **Settings → Actions → Runners → New self-hosted runner**，选择 **Linux** 和服务器架构。
2. 在上一步的 Runner 用户终端运行 `cd /opt/ai-commit-review-runner`，按 GitHub 页面 **Download** 部分执行下载、校验和解压命令。
3. 复制页面 **Configure** 命令里的 `--token` 参数值。运行下面的命令，提示输入时粘贴令牌。换服务器时给新 Runner 取一个与旧 Runner 不同的名字。

   ```bash
   read -r -s -p '输入 Runner 注册令牌: ' runner_token
   printf '\n'
   ./config.sh --unattended \
     --url https://github.com/zhaozhixuan-code/zzx-ai-code \
     --token "$runner_token" \
     --name zzx-ai-review-new \
     --labels ai-commit-review \
     --no-default-labels
   unset runner_token
   ```

4. 注册成功后执行 `exit` 回到 `root` 终端，然后安装服务。

   ```bash
   cd /opt/ai-commit-review-runner
   ./svc.sh install ai-review-runner
   ```

## 第五步：启动 Runner，打开审查开关

换服务器时，等旧 Runner 空闲，在**旧机**的 Runner 安装目录执行 `./svc.sh stop`。然后在**新机**用 `root` 执行以下命令。

```bash
cd /opt/ai-commit-review-runner
./svc.sh start
./svc.sh status
```

打开 GitHub 仓库的 **Settings → Actions → Runners**，确认新 Runner 在线且带 `ai-commit-review` 标签。再打开 **Settings → Secrets and variables → Actions → Variables**，确认以下三个仓库变量均为 `true`。

- `AI_REVIEW_RUN_MODEL`
- `AI_REVIEW_MASTER_ENABLED`
- `AI_REVIEW_SEND_FEISHU`

## 第六步：验证自动审查

1. 等待下一次包含文件改动的正常推送进入 `master`，在 GitHub **Actions → AI commit review** 打开自动启动的作业。
2. 在 **Review commits and send Feishu report** 检查提交审查状态。正常投递显示 `飞书已接收报告（code=0）`，在飞书群核对分支、提交人、出现的问题、建议如何修复和紧急程度。
3. 迁移验收通过后，可在 GitHub **Runners** 页面移除旧 Runner。需要回退时，先停新 Runner，再启动旧 Runner。
