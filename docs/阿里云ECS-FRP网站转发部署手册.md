# 阿里云 ECS + 家用 Linux FRP 转发手册

两台服务器以 Ubuntu Server、`x86_64` 为例。阿里云 ECS 运行 `frps`，家用 Linux 运行 `frpc`。外部用浏览器或 FinalShell 连接 ECS 公网 IP 和对应的端口。

| 用途 | ECS 端口 | 家用 Linux 目标 |
| --- | --- | --- |
| FRP 连接 | `7000/tcp` | 由家用 `frpc` 主动连接 |
| 项目网站 | `5173/tcp` | `127.0.0.1:5173` |
| FinalShell SSH | `60022/tcp` | `127.0.0.1:22` |
| 第二个网站示例 | `18080/tcp` | `127.0.0.1:8080` |

首次部署执行第 1–5 节。后续每新增一个服务，重复第 4–5 节。公网测试使用 `123.57.53.59`，更换 ECS 时替换这个地址。现有 ECS SSH `22`、Nginx 和 `80/443` 无需改动。

## 1. 两台服务器安装 FRP

分别执行。ECS 第一行用 `role=frps`，家用 Linux 改成 `role=frpc`。

```bash
role=frps
uname -m
sudo apt-get update && sudo apt-get install -y curl openssl
```

确认输出 `x86_64` 后，在同一终端下载。其他架构从 FRP 发布页选对应压缩包和 SHA256。

```bash
frp_dir=$(mktemp -d) && cd "$frp_dir" &&
pwd &&
curl -fL --connect-timeout 15 --max-time 600 \
  -o frp_0.72.0_linux_amd64.tar.gz \
  https://github.com/fatedier/frp/releases/download/v0.72.0/frp_0.72.0_linux_amd64.tar.gz
```

下载超时就用管理电脑下载同一个包，通过 FinalShell 上传到 `pwd` 显示的目录。下载或上传完成后，在同一终端校验并安装。

```bash
cd "$frp_dir" &&
printf '%s\n' 'daf719b32ca2778770bb92955e231a07414d754378b9af328aa2642862479804  frp_0.72.0_linux_amd64.tar.gz' | sha256sum -c - &&
tar -xzf frp_0.72.0_linux_amd64.tar.gz &&
sudo install -m 0755 "frp_0.72.0_linux_amd64/$role" "/usr/local/bin/$role" &&
"/usr/local/bin/$role" -v
```

两台服务器都创建运行用户和配置目录。

```bash
getent passwd frp >/dev/null || sudo useradd --system --user-group --no-create-home --shell /usr/sbin/nologin frp
sudo install -d -o root -g frp -m 0750 /etc/frp
```

## 2. 写两端的基础配置

### 2.1 ECS 配置 `frps`

首次部署生成新 Token。把结果填入两端配置里的 `REPLACE_WITH_TOKEN`，不要写进仓库。已有服务迁移时保留已使用的映射端口，换 Token 时同步更新两个配置。

```bash
openssl rand -hex 32
sudo touch /etc/frp/frps.toml
sudo chown root:frp /etc/frp/frps.toml
sudo chmod 0640 /etc/frp/frps.toml
sudoedit /etc/frp/frps.toml
```

```toml
bindPort = 7000
proxyBindAddr = "0.0.0.0"
allowPorts = [{ single = 5173 }, { single = 60022 }]
auth.method = "token"
auth.token = "REPLACE_WITH_TOKEN"
transport.tls.force = true
```

```bash
sudo -u frp /usr/local/bin/frps verify -c /etc/frp/frps.toml
```

### 2.2 家用 Linux 配置 `frpc`

```bash
sudo touch /etc/frp/frpc.toml
sudo chown root:frp /etc/frp/frpc.toml
sudo chmod 0640 /etc/frp/frpc.toml
sudoedit /etc/frp/frpc.toml
```

```toml
serverAddr = "123.57.53.59"
serverPort = 7000
auth.method = "token"
auth.token = "REPLACE_WITH_TOKEN"
transport.tls.enable = true
```

```bash
sudo -u frp /usr/local/bin/frpc verify -c /etc/frp/frpc.toml
```

## 3. 开通 `7000`，设置开机自启

### 3.1 ECS 放行 `7000/tcp`

阿里云控制台 → ECS 实例 → 关联的安全组 → 入方向 → 添加「允许 / 自定义 TCP」。目的端口填 `7000/7000`，来源填家里**对外的公网出口 IPv4 `/32`**。可从家里连接 ECS 后执行 `echo "$SSH_CONNECTION"`，直连时第一列就是该连接在 ECS 看见的源 IP。

在 ECS 查看 `sudo ufw status numbered`。UFW 已激活时，补上同一条规则。

```bash
read -r -p '家里公网出口 IPv4/32：' home_source
sudo ufw allow in proto tcp from "$home_source" to any port 7000
sudo ufw status numbered
```

ECS 使用其他主机防火墙时，在实际使用的防火墙中放行。家里公网出口变化时，更新两层 `7000` 规则。已有更宽的允许规则须单独核对。

### 3.2 两台服务器配置 systemd

分别执行。ECS 用 `role=frps`，家用 Linux 用 `role=frpc`。已有同名 unit 时先执行 `sudo systemctl cat "$role"` 核对 `ExecStart`，确认它读取第 2 节的配置后跳过创建 unit 的代码块。

```bash
role=frps
```

```bash
sudo tee "/etc/systemd/system/$role.service" >/dev/null <<EOF
[Unit]
Description=FRP $role
Wants=network-online.target
After=network-online.target

[Service]
User=frp
Group=frp
NoNewPrivileges=true
ExecStart=/usr/local/bin/$role -c /etc/frp/$role.toml
UnsetEnvironment=HTTP_PROXY HTTPS_PROXY ALL_PROXY http_proxy https_proxy all_proxy
Restart=on-failure
RestartSec=5s

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
```

**先启动 ECS。** 先用 `sudo ss -ltnp 'sport = :7000'` 检查原测试进程。若旧手工启动的 `frps` 正在占用端口，在旧终端按 `Ctrl+C` 停止。旧终端找不到时，核实 PID 后用 `sudo kill -TERM 实际PID`，再确认端口已释放。

```bash
sudo systemctl enable frps && sudo systemctl restart frps
sudo systemctl is-active frps
sudo ss -ltnp 'sport = :7000'
```

**再启动家用 Linux 的客户端。**

```bash
sudo systemctl enable frpc && sudo systemctl restart frpc
sudo journalctl -u frpc -n 30 --no-pager
```

看到 `login to server success` 后继续。

## 4. 启动并验证本地服务

按要转发的服务选一项。已有项目先用它自己的启动命令在家用 Linux 上启动，再用 `ss` 和对应协议的客户端检查。第二个网站的本地检查示例为 `curl --noproxy '*' -fsS http://127.0.0.1:8080/`。

### 4.1 网站示例（本地 `5173`）

以下是 `zzx-ai-code` 单体开发联调命令。把 `$HOME/zzx-ai-code` 换成实际项目路径。先准备 JDK 21、Node.js 22.12+（22 系列）、MySQL、Redis 和项目的 `local` 配置。若 MySQL、Redis 由本机 Ubuntu 软件包安装，先执行 `sudo systemctl start mysql.service redis-server.service`。

在家用 Linux 的终端 1 启动后端。

```bash
cd "$HOME/zzx-ai-code" &&
bash ./mvnw spring-boot:run -Dspring-boot.run.profiles=local '-Dspring-boot.run.arguments=--server.address=127.0.0.1'
```

在终端 2 启动前端。首次部署或锁文件变动时，在该目录先执行 `npm ci`。

```bash
cd "$HOME/zzx-ai-code/zzx-ai-code-frontend" &&
NODE_OPTIONS=--dns-result-order=ipv4first VITE_API_BASE_URL=/api npm run dev -- --host 127.0.0.1 --port 5173 --strictPort
```

保持前两个终端运行，在终端 3 检查，两个请求均应返回 `ok`。

```bash
curl --noproxy '*' -fsS --max-time 5 http://127.0.0.1:8123/api/health/
curl --noproxy '*' -fsS --max-time 5 http://127.0.0.1:5173/api/health/
```

联调只映射 Vite 的 `5173`，由 Vite 代理 `/api`。正式公开网站时，把映射的本地端口改为正式 Web 服务的监听端口。

### 4.2 SSH 示例（本地 `22`）

在**家用 Linux 本机或局域网**安装并启动 SSH。保留本机控制台，方便验证新的认证配置。

```bash
sudo apt-get update && sudo apt-get install -y openssh-server
if systemctl is-enabled --quiet ssh.socket; then
  sudo systemctl enable --now ssh.socket
else
  sudo systemctl enable --now ssh.service
fi
sudo ss -ltnp 'sport = :22'
hostname -I
```

在可信的管理电脑生成密钥。已有可用密钥时跳过生成。以下以 Windows PowerShell 为例。

```powershell
ssh-keygen -t ed25519
Get-Content "$HOME\.ssh\id_ed25519.pub"
```

在家用 Linux 上，用将来登录的**普通用户**执行。粘贴上一步输出的公钥。

```bash
install -d -m 0700 "$HOME/.ssh"
touch "$HOME/.ssh/authorized_keys"
chmod 0600 "$HOME/.ssh/authorized_keys"
read -r -p '粘贴一整行 SSH 公钥：' ssh_pub
printf '\n%s\n' "$ssh_pub" >> "$HOME/.ssh/authorized_keys"
unset ssh_pub
```

用 FinalShell 连接家用 Linux 的**内网 IP、端口 `22`**，使用这个普通用户和对应私钥。密钥登录成功后，在家用 Linux 配置仅允许公钥认证。

```bash
sudoedit /etc/ssh/sshd_config.d/00-frp-publickey-only.conf
```

```text
PubkeyAuthentication yes
AuthenticationMethods publickey
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
```

在家用 Linux 上以目标普通用户执行，检查经 FRP 到达 SSH 时的回环地址所匹配的配置。

```bash
sudo sshd -t && sudo systemctl reload ssh.service
sudo sshd -T -C "user=$(id -un),host=localhost,addr=127.0.0.1,laddr=127.0.0.1,lport=22" |
  grep -E '^(pubkeyauthentication|authenticationmethods|passwordauthentication|kbdinteractiveauthentication|permitrootlogin) '
sudo ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
```

确认 `authenticationmethods publickey`、`pubkeyauthentication yes`，其余三项为 `no`。再开一个局域网 FinalShell 会话复测，记下主机指纹。通过后再开公网端口。

## 5. 添加 TCP 映射并验收

网站、SSH 和新增项目都走这一节。每次选择一行填写配置。

| `name` | `localPort` | `remotePort` |
| --- | ---: | ---: |
| `zzx-ai-code-web` | `5173` | `5173` |
| `home-linux-ssh` | `22` | `60022` |
| `site-2` | `8080` | `18080` |

### 5.1 ECS 检查端口和 `allowPorts`

以下以新增第二个网站为例。做其他映射时把 `18080` 换成表里的 `remotePort`。

```bash
remote_port=18080
sudo ss -ltnp "sport = :$remote_port"
sudo grep '^allowPorts[[:space:]]*=' /etc/frp/frps.toml
```

新增端口应未被占用。旧笔记本仍占用 `5173` 时，先到旧客户端终端按 `Ctrl+C` 停止。若端口已在 `allowPorts` 中，直接进入 5.2。

```bash
sudoedit /etc/frp/frps.toml
```

编辑现有的 `allowPorts` 行，保留旧端口。例如追加 `18080` 后为：

```toml
allowPorts = [{ single = 5173 }, { single = 60022 }, { single = 18080 }]
```

只在配置改变后执行。重启会短暂中断已有转发。

```bash
sudo -u frp /usr/local/bin/frps verify -c /etc/frp/frps.toml &&
sudo systemctl restart frps &&
sudo systemctl is-active frps
```

### 5.2 家用 Linux 添加代理

```bash
sudoedit /etc/frp/frpc.toml
```

按表填写这三个字段，追加到文件末尾。已有同名项就编辑原项。代理名和 ECS 对外端口都必须唯一。

```toml
[[proxies]]
name = "site-2"
type = "tcp"
localIP = "127.0.0.1"
localPort = 8080
remotePort = 18080
```

```bash
sudo -u frp /usr/local/bin/frpc verify -c /etc/frp/frpc.toml &&
sudo systemctl restart frpc
sudo journalctl -u frpc -n 30 --no-pager
```

首次配置或调整 SSH 映射时，从家用 Linux 本机或局域网执行。重启 `frpc` 后，已有 FinalShell 公网会话需要重新连接。日志应显示对应代理 `start proxy success`。

### 5.3 先从 ECS 本机验证，再放行公网

ECS 任选**本次新增服务**对应的命令。网站应返回预期内容。SSH 指纹应与第 4.2 节家用 Linux 本机输出一致。

```bash
curl --noproxy '*' -fsS --max-time 5 http://127.0.0.1:5173/api/health/
curl --noproxy '*' -fsS --max-time 5 http://127.0.0.1:18080/
ssh-keyscan -T 5 -t ed25519 -p 60022 127.0.0.1 2>/dev/null | ssh-keygen -lf -
```

阿里云控制台 → ECS → 关联的安全组 → 入方向 → 添加「允许 / 自定义 TCP」。目的端口填映射端口，例如 `5173/5173`。来源按用途配置。

| 用途 | 来源 |
| --- | --- |
| 开发联调网站 `5173` | 测试设备的公网出口 IPv4 `/32` |
| 正式公开网站 | 任意 IPv4 访问时填 `0.0.0.0/0` |
| FinalShell `60022` | 有固定来源用 `/32`。需要从任意 IPv4 网络直连时，在 4.2 和本机指纹检查均通过后填 `0.0.0.0/0` |

ECS 的 UFW 已激活时，放行同一端口和来源。只执行本次新增端口的规则。

```bash
read -r -p 'ECS 映射端口：' remote_port
read -r -p '与安全组一致的来源 CIDR：' access_source
sudo ufw allow in proto tcp from "$access_source" to any port "$remote_port"
sudo ufw status numbered
```

### 5.4 从外部验收

**网站**。在外部 Windows 电脑运行以下命令。第二个网站换成 `18080` 和 `/`。验证后用浏览器打开 `http://123.57.53.59:5173/`。

```powershell
curl.exe --noproxy '*' -fsS --connect-timeout 5 --max-time 10 http://123.57.53.59:5173/api/health/
```

**SSH**。FinalShell 新建 SSH 连接，填写主机 `123.57.53.59`、端口 `60022`、家用 Linux 普通用户名，选择已授权公钥对应的私钥。首次连接核对第 4.2 节的主机指纹。每台可信管理电脑可使用自己的密钥，并按第 4.2 节登记各自公钥。

登录后执行 `hostname` 和 `whoami`，确认主机和用户。外部管理电脑只访问 `60022`。

## 6. 重启后的操作

**家用 Linux 重启。** SSH 和 `frpc` 已设为开机启动。先试 FinalShell。连接不上时，在家用 Linux 本机检查。

```bash
sudo ss -ltnp 'sport = :22'
sudo systemctl is-active frpc
sudo journalctl -u frpc -b -n 30 --no-pager
```

`frpc` 未启动时执行 `sudo systemctl start frpc`。手动运行的网站需要按第 4.1 节顺序重新启动依赖、后端和前端。依赖未变时无需重新安装。

**ECS 重启。** 登录 ECS 执行。

```bash
sudo systemctl is-active frps
sudo ss -ltnp 'sport = :7000'
```

`frps` 未启动时执行 `sudo systemctl start frps`。家用 `frpc` 会自动重连，按第 5.4 节复测即可。

## 7. 故障排查

| 现象 | 命令或检查 |
| --- | --- |
| 家用 `frpc` 连不上 `7000` | ECS 执行 `sudo ss -ltnp 'sport = :7000'` 和 `sudo ufw status numbered`。核对安全组和 UFW 是否都放行家里的当前公网出口地址。 |
| 仍然超时 | ECS 执行 `sudo timeout 30 tcpdump -ni any 'tcp port 7000'`，同时在家用 Linux 查看 `sudo journalctl -u frpc -f` 等待重连。若 ECS 收到重复 SYN、没有发出 SYN-ACK，优先核对 ECS 监听和主机防火墙。 |
| `token ... doesn't match` | 核对两端服务 `ExecStart` 指向的配置。确认 Token 一致后校验并重启改动的一端。 |
| 已登录但映射失败 | ECS 执行 `sudo journalctl -u frps -n 50 --no-pager`，核对端口占用及 `allowPorts`。家用 Linux 执行 `sudo journalctl -u frpc -n 50 --no-pager`。 |
| ECS 本机能访问，外部超时 | 核对该映射端口在阿里云安全组和 ECS 防火墙中的规则及来源 IP。 |
| FinalShell 能连上但认证失败 | 家用 Linux 执行 `sudo journalctl -u ssh.service -n 30 --no-pager`，核对用户与公钥。 |

官方文档

- [FRP 0.72.0 发布页](https://github.com/fatedier/frp/releases/tag/v0.72.0) · [TCP 映射](https://gofrp.org/en/docs/features/tcp-udp/) · [服务端配置](https://gofrp.org/en/docs/reference/server-configures/)
- [阿里云 ECS 安全组](https://www.alibabacloud.com/help/en/ecs/user-guide/security-group-rules) · [Ubuntu UFW](https://ubuntu.com/server/docs/how-to/security/firewalls/) · [Ubuntu OpenSSH](https://ubuntu.com/server/docs/how-to/security/openssh-server/)
