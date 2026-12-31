# SteadTrack 部署手册

| 项 | 内容 |
|---|---|
| 文档名 | 2026-12-07-SteadTrack-部署手册.md |
| 版本 | v1.0 |
| 日期 | 2026-12-07 |
| 适用版本 | v1.0（M0–M2，P0–P7） |
| 依据 | 架构设计 §9、`docker-compose.yml`、`deploy/` |

本手册描述**首次部署**与**升级部署**的完整步骤。运维日常操作见《运维手册》。

---

## 1. 前置条件

| 项 | 要求 |
|---|---|
| 宿主 OS | Linux 或 Windows 10/11（Docker Desktop） |
| Docker Engine | 29.x 及以上 |
| Docker Compose | v2.20+（本项目实测 v5.8.1；`mem_limit` 需要 v2 语法） |
| 磁盘 | ≥ 10 GB（镜像 ~460 MB + 数据卷 + 备份） |
| 内存 | ≥ 4 GB 可用给 Docker |
| 端口 | 宿主 `443` 与 `80` 可绑定；若被占用见 §6 |
| 域名 | 生产需受信任 CA 证书；本地验收可用自签 |

---

## 2. 首次部署

### 2.1 准备目录与文件

```bash
cd /path/to/steadtrack
cp .env.example .env
chmod 600 .env
```

仓库需包含：

```
docker-compose.yml
deploy/nginx/nginx.conf
deploy/nginx/conf.d/steadtrack.conf
deploy/backup/backup.sh
deploy/backup/entrypoint.sh
deploy/certs/fullchain.pem
deploy/certs/privkey.pem
```

### 2.2 生成环境变量

按 `.env.example` 中的命令生成三项必填值，写入 `.env`：

| 变量 | 生成方式 | 说明 |
|---|---|---|
| `POSTGRES_PASSWORD` | `openssl rand -base64 24` | 数据库 `steadtrack` 用户密码 |
| `JWT_SECRET` | `openssl rand -base64 48` | HS256 密钥，≥ 32 字节 |
| `ADMIN_PASSWORD_HASH` | BCrypt 哈希，见下 | 种子管理员密码；缺失会导致 Flyway 迁移失败（有意 fail-fast） |

生成 `ADMIN_PASSWORD_HASH`（示例，明文 `Admin@12345`）：

```bash
htpasswd -bnBC 12 "" 'Admin@12345' | tr -d ':\n' | sed 's/^$2y$/$2a$/'
# 或用 Java / Python bcrypt 生成 $2a$12$... 形式的 60 字符哈希
```

**注意**：`ADMIN_PASSWORD_HASH` 含 `$`，在 `.env` 中必须用**单引号**包裹：

```dotenv
ADMIN_PASSWORD_HASH='$2a$12$xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx'
```

可选变量：

| 变量 | 默认 | 说明 |
|---|---|---|
| `TAG` | `latest` | 镜像标签；生产用不可变 tag（如 `v1.0.0`） |
| `STEADTRACK_PUBLIC_BASE_URL` | `https://steadtrack.example.com` | 站点公开访问基址；执行器接入链接未取到请求 Host 时回退使用 |
| `STEADTRACK_DOCMOST_BASE_URL` | `https://docmost.example.com` | Docmost 外链来源基址（白名单源） |
| `STEADTRACK_DOCMOST_TOKEN` | 空 | Docmost 只读 Token；仅通过环境变量注入 |
| `STEADTRACK_STATS_REBUILD_MONTHS` | `24` | 统计回溯月数 |
| `BACKUP_KEEP_DAYS` | `14` | 日备份保留天数（周备份固定 8 周） |
| `SPRING_PROFILES_ACTIVE` | `prod` | 生产不要改成 dev（dev 会关闭 Secure Cookie） |

### 2.3 准备 TLS 证书

文件名固定为 `fullchain.pem` 与 `privkey.pem`，放入 `deploy/certs/`。

生产：使用受信任 CA 签发的证书。

本地验收（自签，仅测试）：

```bash
cd deploy/certs
openssl req -x509 -nodes -newkey rsa:2048 -days 365 \
  -keyout privkey.pem -out fullchain.pem \
  -subj "/CN=localhost"
```

### 2.4 构建镜像

若宿主可访问 Docker Hub：

```bash
docker compose build
```

若 Docker Hub 不可达（本机实测不可达），先从镜像源拉基础镜像并打 canonical tag：

```bash
M=docker.m.daocloud.io/library
for img in nginx:1.27-alpine node:22-alpine maven:3.9-eclipse-temurin-21 \
           eclipse-temurin:21-jre-alpine; do
  docker pull "$M/$img" && docker tag "$M/$img" "$img"
done
docker pull docker.m.daocloud.io/docker/dockerfile:1
docker tag docker.m.daocloud.io/docker/dockerfile:1 docker/dockerfile:1

docker compose build
```

### 2.5 启动

```bash
docker compose up -d
docker compose ps
docker compose logs -f api
```

预期：四个容器 healthy（`backup` 无 healthcheck，显示 `Up` 即可）。

### 2.6 首次验证

```bash
curl -k -i https://localhost/                          # 200，前端页面
curl -k -i https://localhost/api/v1/actuator/health     # 200，{"status":"UP"}
curl -k -i https://localhost/healthz                    # 200，ok

curl -k -X POST https://localhost/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<明文>"}'
# 期望 code=0，data.accessToken 非空
```

安全检查（必须全部有输出）：

```bash
curl -sk -D - -o /dev/null https://localhost/ | grep -iE 'content-security-policy|x-frame-options|strict-transport-security|x-content-type-options'
```

---

## 3. 升级部署

### 3.1 升级前

1. **备份**（不可跳过）：

   ```bash
   docker exec steadtrack-backup-1 sh /usr/local/bin/backup.sh
   docker exec steadtrack-backup-1 ls -la /backups | tail -3
   ```

2. 记录当前镜像 ID，用于回滚：

   ```bash
   docker image inspect steadtrack/api:local --format '{{.Id}}'
   docker image inspect steadtrack/web:local --format '{{.Id}}'
   ```

### 3.2 执行升级

```bash
docker compose build
docker compose up -d
docker compose ps
```

Flyway 在 api 启动时自动应用新迁移。**迁移不回滚**（向前兼容设计）。

### 3.3 升级后验证

```bash
curl -sk -o /dev/null -w '%{http_code}\n' https://localhost/api/v1/actuator/health
docker exec steadtrack-postgres-1 psql -U steadtrack -d steadtrack -tAc \
  "select version, success from flyway_schema_history order by installed_rank"
```

所有迁移行 `success = t` 才算通过。

---

## 4. 回滚

### 4.1 镜像回退

```bash
# 用升级前记录的 ID 重新打 tag
docker tag <旧 api image id> steadtrack/api:local
docker tag <旧 web image id> steadtrack/web:local
docker compose up -d
```

### 4.2 数据库

**数据库迁移不回滚**。若新版本引入了不兼容迁移，只能：

1. 保留当前库（供问题排查）。
2. 从备份恢复到新库，核对后再切换。

详见《运维手册》§4 恢复流程。

---

## 5. 端口冲突处理

若宿主 `80` 或 `443` 已被占用，用 override 文件替换端口映射。`ports` 默认是**追加合并**，必须用 `!override`：

```yaml
# docker-compose.verify.yml（本地验收用，不入库）
services:
  nginx:
    ports: !override
      - "8443:443"
      - "8081:80"
```

启动：

```bash
docker compose -f docker-compose.yml -f docker-compose.verify.yml up -d
```

访问地址改为 `https://localhost:8443`。

---

## 6. 常用运维命令

| 目的 | 命令 |
|---|---|
| 查看状态 | `docker compose ps` |
| 查看 api 日志 | `docker compose logs -f api` |
| 查看 nginx 日志 | `docker compose logs -f nginx` |
| 校验 nginx 配置 | `docker exec steadtrack-nginx-1 nginx -t` |
| 重载 nginx（改配置后） | `docker exec steadtrack-nginx-1 nginx -s reload` |
| 手动备份 | `docker exec steadtrack-backup-1 sh /usr/local/bin/backup.sh` |
| 停止（保留数据） | `docker compose down` |
| 停止并删数据卷（**危险**） | `docker compose down -v` |

---

## 7. 已知限制

| 项 | 说明 |
|---|---|
| 单机部署 | 无高可用；`docker compose down` 期间服务中断 |
| `mem_limit` | `docker-compose.yml` 未设置资源限制。已验证 Compose v5.8.1 接受该字段并归一化为字节，但未在运行栈启用 |
| Docker Hub | 本机不可达，需走镜像源（§2.4） |
| 自签证书 | 仅本地验收可用；生产必须受信任 CA |
| 浏览器兼容 | 已实测 Chrome 158.0.8127.37、Edge 143.0.3650.96 |
