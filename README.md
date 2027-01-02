# PRAgent

RepoGuard Agent 是面向 GitHub Pull Request 的代码审查辅助系统，包含 Spring Boot 后端与 Vue 3 管理台。系统通过 RabbitMQ 异步执行审查任务，结合规则和 LLM 生成审查发现，并支持结果展示、人工确认、评论预览、GitHub 回写和本地观测。

## 核心功能

- PR 审查任务创建、重试、状态追踪和详情展示。
- 个人版待人工复核队列：在审查任务页切换“待人工复核”，按仓库、风险等条件筛选当前仍需人工决定的任务；进入详情使用既有复核与 Finding 反馈功能，写操作仍受管理员权限约束。
- GitHub open PR 选择、diff 拉取、行评论和 PR 总评回写。
- 规则审查与 LLM 审查结合，支持 fallback、结果解析、Finding 去重和风险画像。
- RabbitMQ 异步执行、发布确认、失败补偿和异常任务运维。
- 用户认证、管理员 API Key、RBAC、审计日志和敏感配置加密。
- Dashboard 指标、质量趋势、通知运维、消息队列健康和日志观测。
- 企业版租户与仓库管理台：租户切换、GitHub App installation 绑定、成员/OIDC 绑定和配额管理。

## 界面预览

“待人工复核”视图仅包含任务状态为 `PENDING_HUMAN_REVIEW`、需要人工复核且复核状态为 `PENDING` 的任务。列表和总数使用相同服务端条件，刷新或从详情返回时重新查询；已完成决定的任务不再进入队列。入口不依赖企业版，也不提供领取、分派、SLA 或批量写操作。

![总览页](assets/screenshots/overview.jpg)

![登录页](assets/screenshots/login.jpg)

![注册页](assets/screenshots/register.jpg)

## 技术栈

后端：

- Java 25
- Spring Boot 4
- MyBatis-Plus
- MySQL 8 + Flyway
- RabbitMQ
- Micrometer / Actuator
- JUnit / Mockito / Spring Test

前端：

- Node.js >= 20.19.0
- Vue 3
- Vite 7
- TypeScript
- Element Plus
- ECharts
- lucide-vue-next

## 项目结构

- `repoguard-backend/`：Spring Boot 后端，提供审查任务、配置、GitHub 集成、LLM/规则审查、评论回写和运维 API。
- `repoguard-frontend/`：Vue 3 + Vite + TypeScript 前端管理台。
- `config/`：本地和示例配置。
- `.github/workflows/`：质量检查、镜像构建和仓库治理工作流。
- `.github/workflow-catalog.txt`：CI、发布和维护入口的引用清单与时长基线。

## 环境要求

- JDK：25（Maven Enforcer 会拒绝其他主版本）
- Maven：3.9.9+（低于 4.0.0）；无需全局安装，仓库内 Wrapper 固定使用 3.10.2
- Node.js：建议使用 Node 22，最低要求 `>=20.19.0`
- Docker / Docker Compose：用于启动 MySQL、RabbitMQ 和本地观测组件

仓库根目录提供 `.nvmrc`，前端开发建议使用该版本。后端构建统一通过 Maven Wrapper 进入：

```powershell
cd repoguard-backend
java -version
.\mvnw.cmd -version
.\mvnw.cmd validate
```

macOS / Linux 使用对应入口：

```bash
cd repoguard-backend
java -version
./mvnw -version
./mvnw validate
```

## 快速启动

启动后端依赖：

```bash
cd repoguard-backend
docker compose up -d
```

启动后端：

```bash
cd repoguard-backend
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev,local
```

默认后端地址：

```text
http://localhost:8081
```

启动前端：

```bash
cd repoguard-frontend
npm install
npm run dev
```

默认前端地址：

```text
http://localhost:5173
```

前端开发服务默认通过 Vite `/api` 代理访问后端 `http://localhost:8081`。

## 常用命令

后端全量测试：

```bash
cd repoguard-backend
./mvnw test
```

后端打包：

```bash
cd repoguard-backend
./mvnw -DskipTests package
```

前端质量检查和构建：

```bash
cd repoguard-frontend
npm run quality
npm run build
```

后端 Controller 或 DTO 契约变更后，重新生成前端 OpenAPI 客户端元数据：

```bash
cd repoguard-frontend
npm run generate:api
```

仓库级代码质量检查：

```powershell
powershell -ExecutionPolicy Bypass -File scripts/production-readiness-check.ps1 -Mode quick -SkipBackendTests
```

该检查用于代码、迁移和仓库治理门禁，不代表生产环境验收。

## 配置说明

常用的非敏感运行参数包括：

- `SPRING_PROFILES_ACTIVE`
- `REPOGUARD_RUNTIME_ROLE`：`combined`、`api` 或 `worker`
- `REPOGUARD_DEPLOYMENT_MODE`：`monolith` 或 `split`
- `REPOGUARD_API_INSTANCE_COUNT`
- `REPOGUARD_RATE_LIMIT_STORE`：单实例使用 `local`，多实例使用 `database`
- `REPOGUARD_REVIEW_WORKER_CONCURRENCY`
- `WORKER_CPU_LIMIT`、`BACKEND_MEM_LIMIT`、`WORKER_MEM_LIMIT`
- `REPOGUARD_GITHUB_WEBHOOK_ALLOWED_REPOSITORIES`
- `REPOGUARD_GITHUB_WEBHOOK_ALLOWED_HEAD_BRANCHES`
- `REPOGUARD_GITHUB_CHECK_RUN_ENABLED`：启用 GitHub Checks 合并门禁（需要 GitHub App）
- `REPOGUARD_GITHUB_CHECK_RUN_NAME`：分支保护中配置的必需状态检查名称，默认 `RepoGuard PR Review`

敏感配置必须通过本地未跟踪的环境文件、文件化 Secret 或受保护的 CI Secret 注入。README 不保存真实密码、令牌、API Key、私钥、主机地址、主机指纹、备份位置或镜像仓库凭据；示例只允许使用占位符。缺少必要凭据时，应用和工作流应保持 fail-closed。

### 独立 Linux 质量检查

已有 `Repository Governance` 工作流提供默认关闭的 `linux_quality` 手动选项。需要验证未创建 PR 的候选分支时，选择该分支并开启此选项；仓库治理通过后，复用 `Pull Request Quality` 的 Ubuntu 检查，运行后端、前端、临时 MySQL/RabbitMQ 和迁移验证。也可使用 `gh workflow run repository-governance.yml --ref <候选分支> -f linux_quality=true`。该入口仅授予仓库读取权限，不传递生产 Secret，不创建 PR、推送镜像或连接生产主机；依赖差异审查仍仅在 PR 事件运行。它验证 runner 上实际执行的检查，不能替代生产调度、恢复、代理流式传输或真实业务验收。

### 生产发布前的备份与恢复检查

#### 独立的手动运维入口

在 GitHub Actions 选择 **Production Backup Operations**，仅允许在 `main` 手动运行，使用受保护的 `production` 环境及既有 SSH 主机校验。工作流沿用 `production-mysql-legacy-backups.yml` 路径，原有 `inventory` 和 `encrypt` 操作保留在互斥的独立任务中。默认操作从清点旧备份改为只读检查定时备份。该工作流没有定时触发器，不发布应用镜像、不重启应用，也不启用云端备份或 binlog 归档工作流。

- 默认操作 `status` 通过 SSH 标准输入运行当前提交的只读检查，不依赖主机安装新版脚本。它识别旧版或托管服务，分别检查两个 timer，读取最新执行记录并在共享锁内校验对应归档。输出保留份数、Unix 秒级时间、状态码和演练版本，不输出归档名称、摘要或服务参数。检查不启动备份或恢复，不写入远端脚本。
- `backup_archive=VERIFIED` 表示归档与记录中的标记、大小和摘要一致。仅当记录新鲜、未超预算、恢复演练通过、目标版本匹配且归档校验成功时才输出 `backup_snapshot=READY`。旧版服务、缺失或未启用的定时器、检查不完整均使工作流失败。即使任务失败也可查看已确认的分项结果。发现 `backup_service=legacy` 时请先核对旧单元，切勿直接覆盖。
- 首次安装前由运维在主机单独准备 `/etc/repoguard/backup-password`，由 root 持有，权限 0400 或 0600，单行 32～4096 字节，另行离线保管。不要将密码填入工作流。此入口要求现有 SSH 账户已具备 root 身份、应用目录为 `/opt/repoguard`、MySQL 容器为 `repoguard-mysql` 且健康。请勿为运行工作流放宽 SSH 或目录权限。
- 经批准后选择 `install-and-verify` 并输入 `INSTALL-BACKUP`。工作流会创建真实加密快照并按现有保留策略轮换旧快照，隔离恢复后演练当前提交的 SQL。演练和归档校验通过后才切换 `/opt/repoguard/backup-operations/current`，安装两个服务和两个 timer，启用每日备份和每小时监控。首次运行可能持续数分钟。只有工作流成功且输出 `backup_release_check=READY` 才表示本次验证通过。
- `install-and-verify` 遇到非托管同名单元、手动修改的托管单元或额外覆盖项会阻止安装，请先由运维核对。候选验证失败时不会切换单元，但可能已写入新的备份状态或归档。切换后如启用失败，请检查两个单元的状态与日志，排除原因后重试，不能假设已自动回退。旧版本目录保留供核对。请勿同时执行其他部署或备份维护。
- 已运行旧版每日备份的主机须单独批准 `upgrade-legacy`，确认词为 `UPGRADE-LEGACY`。仅接受与仓库模板完全一致、无覆盖项的旧服务和已启用且运行中的定时器。已有监控单元、正在备份或归档文件不完整时停止升级。请避开每日备份时段。
- 升级会暂停旧定时器，在 `/opt/repoguard/backup-operations/release.*/previous/` 留存原单元，并在其 `archives/` 下用同文件系统硬链接保留轮换前的归档、摘要和验证记录。继续使用原密码。新快照恢复及迁移演练通过后才切换单元。留存文件不参与自动轮换，可能长期占用磁盘，需按保留策略单独核对。
- 升级失败时脚本尝试恢复旧单元和定时器，保留新产生的归档和状态。看到 `legacy_timer_restored` 后仍需核对状态。遇到 `rollback_incomplete`、断电或强制终止时，请先人工核对原单元副本、当前链接及两个定时器，勿直接重试。
- 若备份子进程失败，工作流和只读检查会在有记录时显示 `backup_stage`、`backup_detail` 和迁移版本 `backup_migration`。例如 `restore_ready` 表示等待隔离 MySQL 就绪，`migration` 表示执行迁移。仅输出白名单值。旧版的 `backup_command_failed` 无法追溯到具体阶段。
- 隔离库就绪检查使用容器内的 TCP 回环连接。若 `backup_stage=restore_import`，`backup_codes` 依次给出解密、解压和容器导入的退出码，`backup_container` 表示失败时观测到的容器状态。上游的 141 可能由下游提前关闭管道引起，请结合其余退出码判断。原始数据库错误和 SQL 不写入备份状态。
- 恢复后数据摘要或总行数不一致时，`backup_tables` 最多列出前 10 个差异表序号。用同一快照的表清单核对，按表名的 ASCII 字节升序从 1 编号，包含空表。可在对应的隔离恢复库执行 `SELECT ROW_NUMBER() OVER (ORDER BY BINARY TABLE_NAME) AS table_no, TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' ORDER BY table_no`。若库结构已经变化，请勿用当前表序号推断旧记录。
- 逐表比较复用全库校验的逐行摘要，忽略行顺序并保留重复行。完整 INSERT 文本不同也会触发差异，不能据此断定数据已损坏。临时目录会额外存放单表排序所需的摘要及表级结果，退出时随原临时目录清理。日志不输出表名、SQL、行值或摘要。
- V105 回填的历史用量记录有一个限定的比较规则。仅当唯一差异表为 `llm_usage_call`，且记录符合原有列布局、历史调用类型、状态和 JSON 结构时，允许 `usage_json.legacyEstimatedCost` 的数字文本按精确十进制值比较。例如 `1.25000000` 与 `1.25` 相等。保留原始全库摘要，另算该表的比较摘要。没有浮点容差，金额精度损失、其他字段变化及不识别的结构仍按严格校验处理。此规则不保证恢复后 JSON 数值的 MySQL 内部类型相同。
- 演练中断可能留下缺少验证标记的加密文件和摘要。升级时仅在文件名和摘要匹配时为这类文件建立 `previous/unverified/` 硬链接，保留原文件，不计入已验证备份。原目录中的文件仍占用备份空间。缺少摘要、摘要不符或没有带验证标记的旧归档均会阻止升级。
- 只读 `status` 在共享锁内统计未验证归档及其摘要，按设备号和文件编号合并硬链接，覆盖活动目录和各版 `previous/unverified/`。仅当 `backup_inventory=OK` 时使用统计。无标记归档组数、逻辑字节、Linux 分配字节和多链接文件数分别为 `backup_unverifiedPairs`、`backup_unverifiedLogicalBytes`、`backup_unverifiedAllocatedBytes`、`backup_unverifiedSharedFiles`。共享文件占用不等于删除一个链接能释放的空间。
- `backup_timerRun=MATCHED` 表示 systemd 最近触发后 60 秒内服务启动、正常退出，且成功快照的起止时间位于该次执行内。用 `backup_timerTriggeredAtUnix` 核对计划窗口，结合 `backup_serviceExitStatus` 和归档验证判断。时间匹配无法排除同时手动触发。`FAILED` 表示匹配到失败的服务，`UNCONFIRMED` 表示证据不足。该诊断不改变 READY 判定。
- `backup_activeBytes` 和 `backup_budgetRemainingBytes` 对应活动目录的 2 GiB 逻辑预算，`backup_filesystemFreeBytes` 为文件系统可用空间。统计不复核无标记文件的内容。目录不安全、读取失败或扫描超出 4096 项时返回 `UNAVAILABLE`，不将未知占用记为零，快照就绪结论单独报告。

#### 历史备份清点与异地预算预检

两个命令都只输出脱敏 JSON，不读取环境凭证，不连接云存储，不执行恢复、清理或启用工作流。

**核查历史文件**。对保留了硬链接的静态副本运行 `python3 -I -B scripts/backup-plan.py history /absolute/path/to/copy`。副本根目录下应有 `backups/scheduled-mysql/` 和原有的 `backup-operations/release.*/previous/unverified/`。只信任自己准备的副本，扫描期间不要修改。部分复制或丢失硬链接关系会使估算偏离原主机。

- 逐个检查未验证密文与同名摘要。输出 `EMPTY` 或 `RESTORE_REQUIRED` 时退出码为 0。后者仍需隔离恢复和业务校验，不能据此提升为已验证快照。摘要不匹配、文件不完整或输入异常时退出码为 2，请保留文件核查。
- 只处理历史目录时，`unverifiedHistoryOnlyBytes` 仅统计没有活动链接或其他外部链接的分配块。若处理全部已知未验证链接，估计上限为 `unverifiedAllKnownBytes`。两者不可相加。`unverifiedExternalFiles` 表示仍有清点范围外链接的文件数。文件系统不提供块计数时省略两项字节数。打开的文件、文件系统快照和写时复制都可能降低实际释放量。只读 `status` 也会报告带 `backup_` 前缀的这些指标，不额外读取未验证密文。

**估算双目标存储费用**。把下列模拟输入保存到本机工作区外的 `plan.json`，用 `python3 -I -B scripts/backup-plan.py offsite < plan.json` 运行。PowerShell 使用 `Get-Content -Raw plan.json | python -I -B scripts/backup-plan.py offsite`。只填写配置项名称、经核实的布尔值和用量假设，切勿填写任何凭据或实际连接信息。

```json
{
  "secrets": ["DEPLOY_SSH_KEY", "DEPLOY_KNOWN_HOSTS", "REPOGUARD_BACKUP_ENCRYPTION_PASSWORD"],
  "variables": [
    "DEPLOY_HOST", "DEPLOY_USER", "DEPLOY_PATH", "REPOGUARD_BACKUP_ROLE_ARN",
    "REPOGUARD_BACKUP_BUCKET", "REPOGUARD_BACKUP_REGION", "REPOGUARD_BACKUP_KMS_KEY_ID",
    "REPOGUARD_BACKUP_REPLICA_BUCKET", "REPOGUARD_BACKUP_REPLICA_REGION", "REPOGUARD_BACKUP_REPLICA_KMS_KEY_ID"
  ],
  "independentTargets": true,
  "kmsRegionsMatch": true,
  "complianceLock": true,
  "lockDays": 30,
  "retentionDays": 31,
  "fullBytes": 1073741824,
  "binlogBytes": 536870912,
  "primaryRate": "0.025",
  "replicaRate": "0.015",
  "currency": "USD",
  "monthlyLimit": "19.84"
}
```

- `secrets` 和 `variables` 列出对两个生产工作流有效的配置名称。SSH 私钥、主机信任基线、备份加密密码必须属于 Secrets。三个布尔值分别表示已确认目标独立、各自 KMS 区域匹配和合规锁定可用。未知时填 `false`。锁定天数默认按上传脚本的 30 天填写，保留天数按实际版本生命周期填写。示例仅支持 30 至 3650 天的有限保留情景。锁定期满不会自动删除对象。
- 用每次全量和每批日志的平均密文字节数估算。每天每目标 4 份全量和 24 批日志，双目标共 56 次上传。两项单价按每 GiB 每月填写，月度存储预算使用同一币种。示例模拟稳态占用 992 GiB，其中锁定期对应 960 GiB，月存储费向上取整至 0.01 后为 19.84 USD。这是演算样例，不代表供应商报价。请求、KMS、传输、取回、重试及存量版本另计。
- `growthScenarios` 模拟每日总字节数增长 10%、25%、50% 后的稳态双副本容量和月存储费。基线未超预算但增长 10% 即超预算时，`budgetWarning` 为真。示例在增长 25% 时达到 1240 GiB 和 24.80 USD。情景仅提示风险，不改变退出码，不发送告警。
- `BLOCKED` 或无效输入返回 2。`OFFLINE_ONLY` 返回 0，仅说明声明和存储预算通过静态检查。启用前仍须单独核实真实权限、版本控制、锁定策略、双目标回读、恢复演练和总费用。

#### 按时间点恢复预检

在独立的空白 MySQL 恢复容器中使用 `scripts/restore-prod-mysql-pitr.sh`。将 `scripts/mysql-pitr-preflight.py` 放在脚本同目录，准备 Python 3、匹配版本的 mysqlbinlog、已核对来源和校验和的全量快照及同一实例的加密日志归档。预留解密文件和回放 SQL 所需的临时空间。目标 UTC 时间应晚于全量快照完成时间。

预检按 MySQL 8 源日志的事件边界核对起点，从起始日志到首次覆盖目标时间的文件必须连续。重复文件、缺段、非法成员、截断或时间未覆盖会在写库前阻断。所有选中日志通过一次 mysqlbinlog 解码和校验，再用同一会话回放，截止时间对应的事件不包含在内。回放失败需废弃该恢复实例。成功后仍应核对目标时刻前后的业务记录，脚本不验证异地副本来源或业务完整性。

异地全量和 binlog 上传使用 `scripts/upload-immutable-backup-object.sh`。两个目标都需允许读取指定版本的对象元数据。上传后按各自的 VersionId 核对对象长度、KMS 密钥、SHA-256 和合规锁定期。版本缺失或不匹配时中止，不能据此推进归档位点或清理本地快照。

保留上传日志中的对象键、SHA-256 和 `PRIMARY_OBJECT_VERSION_BASE64`、`REPLICA_OBJECT_VERSION_BASE64`。恢复时分别做 Base64 解码，按对应目标的原始版本号读取并复核摘要。同名对象可能存在多个版本。上传成功仍需通过独立的下载、解密和恢复演练。

### 灾备健康与告警

在系统设置的定时数据库备份区域查看灾备健康。管理员接口沿用只读状态目录，仅读取经筛选的数字指标。安装新版备份服务和监控单元后，备份完成时采样，每小时在共享锁内重新校验最近快照的标记、大小和 SHA-256。校验失败时监控以非零状态退出。查看 `journalctl -u repoguard-backup-monitor.service` 排查。以前安装的服务不会随控制台更新自动替换。

- 每天北京时间 20:00 计划执行备份，定时器允许 5 分钟随机延迟。除每小时检查外，监控在 20:30 再核查一次。管理台把定时执行和本地完整性分开展示。只有定时器触发、服务正常退出和快照起止时间相互匹配才显示“已匹配”。手动备份可改变最新快照，不能作为定时执行成功的依据。
- 如果超过 30 分钟仍未触发，请检查 `systemctl list-timers repoguard-mysql-backup.timer`。若显示“证据不足”，请对照 `journalctl -u repoguard-mysql-backup.service` 核实执行时间。旧版记录、系统总线不可用或后续手动快照都可能导致匹配证据不足。超过 2 小时未刷新或进入下一执行周期后，旧记录不能证明当前周期成功。
- 已启用的备份通知会报告遗漏、失败及证据异常。仅在当前周期匹配且当前快照通过完整性核查后确认定时备份恢复。旧版未提供定时证据时仍保留原有快照检查。监控检查本身不触发补备。

- 趋势保留最近 7 次成功快照。剩余天数按至少 24 小时的首尾样本和 512 MiB 预留估算。若没有净消耗或采样过期，不给出预测。
- 全量和 binlog 工作流需单独授权启用。两个存储目标都需允许下载指定版本。每次上传均回读两个版本并复核 SHA-256。全量还要在独立、无外网的临时 MySQL 容器中分别导入并校验全部业务表。失败会阻止后续清理或确认，并在 GitHub Actions 标记错误。回读会产生流量费用，运行器需能承载解密后的业务数据。
- `--ack` 同时要求本批最后一个日志文件名和密文 SHA-256，校验待确认记录与上次位点后再推进。断档或编号重置时停止，保留现有日志和确认记录，评估缺口并建立新的完整恢复基线。首次归档只能验证当前可见的日志序列。
- 工作流将脱敏结果写入主机状态目录，下次采样后显示。全量超过 8 小时、本地校验或日志归档超过 2 小时、时间点演练超过 24 小时标记过期。阈值基于当前调度周期，时间点演练按每日核查设计。环境审批、断网或工作流停用可能导致缺少回执。页面告警仅在打开或刷新时更新。
- 时间点恢复需另行执行。验证目标时刻前后的业务边界后，经授权在状态主机上执行 `python3 -I -B scripts/record-recovery-check.py pitr passed <截止时间的Unix秒数>`。失败用 `python3 -I -B scripts/record-recovery-check.py pitr failed`。仅记录经过验证的截止时间，不根据上传时间推断可恢复点。

### 归档重试与空间策略

- 上传未确认时，下一次执行校验同一密文和摘要并重用它，不切换日志。上传成功但确认中断时，对象存储仍可能保留同一密文的多个版本。恢复允许不同归档内同名且逐字节相同的日志，冲突立即停止。
- 在主机上将 `binlog-retention.py` 与归档脚本放在一起。新批次在复制前按 MySQL 日志大小、打包开销、归档目录用量及临时盘可用空间预检。默认 `BINLOG_BUDGET_BYTES=4294967296`，预留 512 MiB。预检不能阻止其他进程并发占用磁盘。
- 清理默认关闭。只在确认保留策略后给归档进程设置 `BINLOG_PRUNE_ACKNOWLEDGED=true`。在创建新归档前，仅清理确认超过七天、摘要和确认标记均匹配、尾号早于最新已确认位点的单链接文件组。历史无标记文件保留。勿把云端对象锁视为本地保留策略。
- 管理台前台每分钟刷新，标签页重新可见时立即刷新。磁盘通知服务默认不发送灾备通知。在已获准的钉钉通道上单独配置 `REPOGUARD_BACKUP_ALERTS=true`，异地及回放监控还需 `REPOGUARD_OFFSITE_ALERTS=true`。按故障集合变化通知，相同故障间隔一小时提醒。恢复通知需本地校验通过。使用 `disk-notify.py` 不带 `--apply` 先检查计划。
- 完成业务核验后可使用 `record-recovery-check.py pitr passed <截止秒> <故障秒> <恢复完成秒> <RTO目标秒> <RPO目标秒>`。前三项均为 Unix 时间，恢复耗时为恢复完成减故障发生，损失窗口为故障发生减已验证截止。最近 30 次可评估演练中，同时满足两项目标才算达标，失败计入分母，未提供时间的成功记录不计。异地全量演练还会逐表比较导入前后的行摘要，沿用 V105 成本字段兼容规则。

### 主机可用性与缺测

独立部署选项，默认不安装。适用于使用默认容器名称、独立 Worker 和本地 HTTP 80 端口的 Linux 主机。`/opt/repoguard`、`scripts` 和 `.deploy-state` 须由 root 控制。只安装本地采集器和 systemd 服务、定时器，不改应用、备份和通知服务。

在 main 上手动运行 **Production Observability Inventory**，需要 production 环境审核。`host_operation` 默认 `inventory`，保留原有巡检入口。主机监控任务与巡检互斥，须保持 `capacity_only` 关闭。首次安装选择 `install` 并填写 `INSTALL-HOST-OBSERVATION`。安装程序获取部署锁，拒绝覆盖已有脚本、单元或采样记录。首轮五项检查全部正常后启用定时器。初次安装失败时尝试撤销本次新增的文件和单元，检查失败原因后再决定是否重试。

`host_operation` 选择 `status` 时只读检查定时器和已有快照，不主动采样。首次安装后至少跨过一个五分钟时段，核对 `LastTriggerUSec` 和新快照的 `latest.slot`。从运行制品 `host-observation-<运行编号>-<尝试次数>` 下载 `host-status.json`，保留三天。若快照过期或存在告警，检查会失败并尝试保存报告。停用使用 `systemctl disable --now repoguard-host-observation.timer`。

独立日报复核不依赖个人电脑。在 main 上先确认新版采集器已安装且昨日覆盖完整，使用同一工作流选择 `install-audit` 并填写 `INSTALL-DAILY-AUDIT`，经 production 审核后首次安装。安装器要求采集器版本一致，拒绝覆盖已有单元，首轮复核正常后启用 `repoguard-host-daily-audit.timer`。失败时尝试撤销本次安装，保留原始采样与回执。使用 `audit-status` 只读核对脚本、定时器与昨日回执。停用使用 `systemctl disable --now repoguard-host-daily-audit.timer`。合并或发布镜像不会自行启用。

每天北京时间 00:17 自动复核昨日 288 个时段，06:17、12:17、18:17 补查，开机可补触发。相同日期在文件锁内去重，完整回执固定，缺测回执仅在缺口严格缩小时更新。`.deploy-state/host-daily-audit.json` 保留最近 31 天。运行 `python3 -I -B /opt/repoguard/scripts/host-daily-audit.py --date YYYY-MM-DD` 复核昨日或读取已存回执。OK 返回 0，DEGRADED 表示存在失败或未知，INCOMPLETE 列出从 0 开始的缺测序号，MISSED 表示两次复核之间漏跑且无法重建，三者均返回 2。首次运行不推算此前日期。仅检查昨日，不保证当前仍然健康，也不发送通知。

每五分钟检查 API、Worker、MySQL、RabbitMQ 的 Docker 健康状态，记录 CPU、内存、部署盘和本机 Caddy 的 `/healthz` 响应耗时。后者仅覆盖本机入口，公网端点仍由 GitHub Production Availability 独立探测。运行 `python3 -I -B /opt/repoguard/scripts/host-observation.py status` 查看当天覆盖率。保留最近 576 个时段，按北京时间在下一次采样时将前一天的统计写入 `.deploy-state/host-observation-yesterday.json`。每天应有 288 轮，未执行的时段记为缺测，不推断服务故障。容器状态不可读归为 unknown。

同项连续三轮异常时告警，恢复后清除。间断会重置连续次数。最近样本已达 15 分钟或不可读时报告采样异常。外部通知默认关闭，需在已有授权和已配置通知通道的前提下，为独立的 `repoguard-disk-notify.service` 设置 `REPOGUARD_HOST_ALERTS=true` 并运行其定时器。相同告警每小时最多提醒一次。主机彻底停机时本机无法发送告警。

管理员和平台管理员可访问 /repoguard/operations 运维中心。服务、备份和费用来自已有只读接口。主机趋势与事件导入 host-status.json，巡检导入 host-daily-audit.json，发布导入发布观察器的标准输出或 compare-release-observations.py 报告。文件仅在本地解析，刷新页面即清除，导入结果不能代替当前生产验签或恢复验证。

在管理台“消息队列健康状态”展开“主机监控日报”，可导入上述日报或 `status` 输出的 JSON 快照。只解析本地文件，快照反映导出时状态。

新版 `status` 同时返回昨日、当日及最近 1、6、24 小时的统计。滚动窗口以导出时所在的五分钟时段为末项，跨午夜仍按连续时段统计。资源图的空白代表缺测或指标未知，浏览器只对有效值试算阈值，切换窗口不会修改服务器配置。主机与管理台统一用 24 个小时的磁盘余量中位数，计算 276 对小时之间的消耗速度，取中位数估算剩余天数。仅在快照未过期、无缺测、末小时余量低于首小时且至少 75% 的小时对呈下降趋势时显示预测。备份轮换可能使短期趋势失真。旧版快照仍可查看日报。

状态快照附带近 24 小时最新 24 段异常，管理台显示首次观测、失败和未知次数及首次恢复采样。每时段按 5 分钟估算，缺测即分段。仅对同一服务相邻样本比较启动时间与镜像摘要，包含恢复时段。镜像变化是发布或回退的线索，无法据此判定根因或识别同镜像重新部署。旧采样无关联证据。

状态 JSON 的 latest.diagnostics 提供 Docker OOM 标志、退出码、重启计数和连续健康失败数，不采集探针输出。timeline.events 汇总异常及首次恢复采样内的原因、CPU ≥85%、可用内存低于 512 MiB、磁盘低于 5 GiB 等信号。context 标记是否观测到部署维护锁，可能包含其他运维操作。结合镜像变化判断发布关联，缺少证据时保留未知。重启计数随容器重建重置，退出码 137 不能单独证明 OOM。

容器状态未知时，新采集器只记录固定原因码，区分启动中、未配置健康检查、查询超时、查询失败和未识别状态。启动中不能证明发生过重启。旧版采集器和历史数据没有原因码，管理台显示“未记录原因”。只更新工作流不会替换主机采集器。

升级已有采集器时，先用 `status` 核对最新采样和定时器。获得生产升级授权后，在 main 的 **Production Observability Inventory** 选择 `host_operation=upgrade`，填写 `UPGRADE-HOST-OBSERVATION`，保持 `capacity_only` 关闭、日期留空，按环境规则单独审核。首次安装仍只用 `install`。

升级只接受仓库版本 `6f36e157`、`4824cc87` 对应的旧脚本，或与本次内容相同的脚本。它核对 systemd 单元、权限和启用状态，获取部署锁，在同一文件系统暂存候选脚本并只读验证旧快照。内容相同且状态正常时返回 `already_current`。升级时原子替换采集器，保留原单元、定时器、历史和告警设置。等待下一轮五分钟采样，五项服务正常才返回 `verified`。

替换后若验证失败、超时或收到可处理的终止信号，脚本尝试恢复原文件，输出 `rolled_back`。回退不会覆盖采样历史。若出现 `rollback_failed`、主机断电或连接中断，先核对脚本摘要、定时器与最新记录，保留脚本目录下的 `.host-upgrade.*` 备份，勿直接重装。

全天核查建议在北京时间次日 00:15 之后运行，留出调度延迟和环境审核时间。使用能访问仓库并通过 GitHub 身份验证的环境，先核对 main、发布记录与已有运行。选择 `host_operation=status`、关闭 `capacity_only`，将 `report_date` 填为前一天的北京时间日期（如 `2026-12-31`）。日期不匹配、快照过期、缺测或计数不一致时核查失败，已有报告仍会尝试上传。覆盖完整的报告也可能包含失败和未知项，需分别核对。留空则保留普通状态检查。此选项不创建定时任务，也不会自动批准审核或重试。

已下载报告可在 Linux 离线核查，无需重新连接主机。

```bash
python3 -I -B scripts/host-observation.py check-day --date 2026-12-31 < host-status.json
```

### 队列停滞排查

API 每分钟使用 RabbitMQ 被动声明读取审查队列的消费者数、就绪消息和死信数，独立查询最早的 QUEUED 任务创建时间。旧任务重新入队仍保留原创建时间。采集异常时缺失的指标不填零。

Loki 规则分别检查消费者连续两分钟为零、最老任务超过五分钟、Worker 有心跳且持续积压而无完成记录、五分钟内至少五次事务重试或恢复重排、死信净增长和观测缺失。规则文件和发布校验摘要必须同步更新。告警只提供排查线索，不自动重排任务或重启服务。

### 综合监控大屏

在管理台概览打开综合监控大屏，查看服务状态、审查任务数、任务耗时、已记费用、增量命中率与质量趋势。大屏沿用概览所选时间窗口和当前账号的数据范围。数据不完整时隐藏每 PR 均费，刷新失败时标注上次成功时间。可手动刷新，或勾选每分钟刷新。标签页隐藏、上次请求未结束时跳过轮询，按 Esc 或退出大屏停止自动刷新。

### 审查阶段耗时

在本地通过 `python3 -I -B scripts/review-stage-report.py events.json` 汇总单个租户和仓库的脱敏事件。示例输入如下。

```json
{"scope":"scope1","startMs":1700000000000,"endMs":1700003600000,"events":[
  {"scope":"scope1","task":"t1","event":"e1","stage":"model","finishedMs":1700000010000,"durationMs":900,"result":"ok","retry":false}
]}
```

使用同一范围的匿名标识，task 内每次调用使用独立 event，重复投递沿用原编号。按完成时间左闭右开选取，最多 31 天、50000 条、16 MiB。stage 依次为 webhook、create、queue、diff_fetch、rules、model、db_write、comment、notification。可从已有执行记录映射 diffFetchMs、persistMs 和 queuedAt 到 startedAt 的差值。规则、模型、外部投递等须使用独立调用记录，不能把 reviewMs 拆成虚构样本。result 为 ok 或 failed，retry 标明本次是否重试。输出按调用次数统计最近秩分位数、失败率和重试率，缺少数据时为 null。并行调用耗时不可直接相加。该工具不会自动采集或上传事件。

可选自动采集默认关闭。在隔离环境的 API 和 Worker 以相同 JVM 参数 `-Drepoguard.stage.scope=1/team/demo` 选择一个租户和仓库，大小写必须一致。仅处理已确定任务归属的调用。将可信应用标准输出中的 STAGE_V1 原始行在本地汇集到 events.log，按毫秒时间窗生成可导入运维中心的报告。

```bash
python3 -I -B scripts/review-stage-report.py events.log --capture 1/team/demo --start-ms 1700000000000 --end-ms 1700003600000
```

事件行使用范围和任务摘要，不含请求正文或 MDC。原始日志可能包含其他敏感信息，不要上传。重复行按事件编号去重，冲突或混入其他范围即拒绝。Webhook 时长从 PR 处理器入口到创建前，创建含触发服务，仅记录新建成功的任务。排队按已认领执行记录统计，规则与模型沿用调用计时，写库与获取代码沿用 Worker 阶段。重试指后续执行批次或通知重投，评论按单次批次调用计，不推断内部重试。无租户上下文、缺失记录和未关联任务不计入；未采到数据不代表没有失败。

### 审查预算与并发

Worker 获取并核对 diff 后、进入审查前，按任务、状态、持有者和执行批次校验并续期一次。已过期的执行不能续期，模型调用阻塞时也不会后台无限续期。恢复扫描仍受 `REPOGUARD_REVIEW_EXECUTION_TIMEOUT_MS` 限制。前两次连续执行超时允许重新入队，第三次超时转为失败并记录 `EXECUTION_RECOVERY_EXHAUSTED`，需排查后人工重试。消息发布重试次数单独计算。

`REPOGUARD_LLM_VERIFICATION_MAX_CANDIDATES` 由一次审查的全部分片共享，默认 4。分片初审按完成顺序补位。初审结束后，待复核问题按评分后的严重程度从高到低依次复核。同级按原分片及问题顺序处理，最终报告保留输入顺序。调用失败仍占用名额，超限或剩余时间不足时保留观察结果。慢分片可能压缩复核时间。复核名额不限制初审调用数或单次调用费用。

增量初审默认关闭。每个 Worker 最多在内存中保存 128 个分片的初审候选（可包含代码证据），写入 10 分钟后过期。进程重启或请求分配到其他 Worker 时可能没有命中。

Webhook 任务在创建时按租户、组织、仓库、PR 和提交合并。增量初审对数据库迁移、敏感路径、运行配置及交付流水线强制重新请求。只有 Java 源文本的 CRLF 与 LF 视作等价，补丁、提示词、其他语言和依赖变化仍会使指纹失效。普通单区块大文件按变更行前后各 40 行限制上下文，高风险路径保留原窗口。已有高危候选仍强制复核。

`incremental_lookup` 区分未命中、同提交和绕过，`incremental_publish` 标出候选不完整、用量未知、输出不安全或许可撤销。容量和过期淘汰记录在 `incremental_eviction`。并发相同键的初审记录 `incremental_concurrent_load`，各自执行授权与预算检查。仪表盘的复用估算不合并供应商折扣。V111 添加任务、租户、月份及状态索引。查询先选最多 2,001 个符合条件的任务，再按任务汇总调用，首 2,000 个用于展示，额外一行用于提示截断。升级前需完成 V111 的备份恢复验证。

**可选灰度保护** 默认不启用。外部评估程序需每五分钟内原子更新一次授权的同范围聚合报告。示例仅用于离线检查，时间戳须替换为观测时的 Unix 秒。费用为同币种微单位的总额。

有脱敏逐例数据时，运行 `python3 -I -B scripts/incremental-guard.py pairs.json --aggregate-to report.json` 自动生成保护脚本可读取的报告。每个文件只含同一租户、仓库、模型、币种和样本范围，使用独立的输出文件。顶层字段为 `tenant`、`repository`、`model`、`currency`、`cohort`、`observedAt`、`tenantViolations`、`newConfirmedHighRiskMisses` 和两个数组 `full`、`incremental`。每行重复前五个范围字段，另含唯一的脱敏 `caseId`、布尔值 `parsed` 和 `fallback`、正整数 `latencyMs`、非负整数 `costMicros`。两组按样本标识配对，顺序可不同。上限为 8 MiB、每组一万条。

输出包含两组解析率、兜底率、最近秩 P95、平均费用、总费用差和判定，不保存逐例标识。仅 `manualReviewCandidate=true` 时可进入人工扩量评估。输入不匹配或过期时保留旧文件且不刷新时间，判定触发保护时仍写入报告并返回退出码 2。聚合模式与 `--enforce` 互斥，不修改许可。样本时效和风险标注须由可信来源提供，离线回放不得用作生产证据。

```json
{
  "observedAt": 0,
  "tenantViolations": 0,
  "newConfirmedHighRiskMisses": 0,
  "full": {"tenant":"sample","repository":"owner/repo","cohort":"sample-v1","model":"offline","currency":"CNY","samples":30,"parsed":30,"fallback":0,"p95Ms":100,"costMicros":3000},
  "incremental": {"tenant":"sample","repository":"owner/repo","cohort":"sample-v1","model":"offline","currency":"CNY","samples":30,"parsed":30,"fallback":0,"p95Ms":100,"costMicros":2000}
}
```

运行 `python3 -I -B scripts/incremental-guard.py REPORT.json` 只输出判定。直接导入时两组必须包含相同的 tenant、repository、cohort、model 和 currency，各字段为 1 至 128 个可打印字符且首尾无空白。缺少范围的旧报告须重新生成。任何租户越界或新增已确认高危漏报立即触发。两组各满 30 个样本后，解析率下降或兜底率上升超过 5 个百分点、P95 上升超过 30%、平均费用上升超过 20% 均触发。报告无效、缺失或过期也触发。

仅在独立授权后安装 `config/systemd/repoguard-incremental-guard.{service,timer}`。约定 root 控制的 `/run/repoguard` 包含 `incremental-report.json` 与 `incremental.permit`。Worker 须配置下文许可路径并只读挂载所在目录。每分钟检查一次，触发时将许可改名为 `incremental.blocked`，后续初审回到全量。人工核实后才可恢复许可，程序不会自动重新开放。守护进程停机期间无法撤销许可，未接入可信报告前保持灰度关闭。

Worker 启动参数示例仅供隔离验证，所有 Worker 应使用相同配置。

```text
--repoguard.review.pipeline.incremental-enabled=true
--repoguard.review.pipeline.incremental-rollout=7/acme/demo=10,7/acme/other=0
--repoguard.review.pipeline.incremental-permit-file=/run/repoguard/incremental.permit
```

- 旧版只设置总开关的配置将回到全量审查。名单格式为 `租户ID/组织/仓库=百分比`，范围 0 至 100，仓库名忽略大小写。未列出的仓库不参与，重复或无效条目会导致启动失败。按租户、仓库和 PR 编号稳定分组，同一 PR 的新提交保持分组。小样本实际比例会波动。
- 许可文件可选。建议使用受运维账号控制、Worker 可见的本地绝对路径。配置后，每次查找和写入缓存时都要求常规文件存在，不跟随末级符号链接。移除各 Worker 的许可文件可暂停后续复用。已取出的候选和正在执行的调用不受影响，恢复许可后未过期的缓存仍可命中。彻底关闭时移除总开关并重启所有 Worker。
- 建议先选一个仓库，按 10%、25%、50%、100% 分阶段验证。管理台对所选窗口最近两段等长时间按任务量加权，奇数天舍弃最早一天。每段至少 30 个任务，解析率下降、兜底率或部分补位率上升至少 5 个百分点时在页面提醒。该趋势覆盖整个租户，无法直接归因于灰度。出现退化时先暂停并核对分组及误报漏报，不自动扩量或外发通知。
- 在“离线对比两个模型”中勾选“同模型前后对比”，导入同一模型、同批样本的全量和增量脱敏报告。核对文件名，可交换基准组与候选组。对比前确认价格、采样与版本口径一致。零费用或零 Token 不计算相对变化。候选组误报或漏报增加、可比的精确率、召回率或锚点命中率下降时显示提醒。

仅 GitHub Webhook 触发的多分片审查可以跨提交复用。要求租户、仓库、PR、分片补丁与源文件、提示词上下文、模型和策略一致。缺少源文件、上下文受限、结果声明关联文件或用量不完整时重新初审。命中时仍检查模型发布状态，重新评分并按当前预算复核高风险问题，规则审查照常执行。提示词摘要中的 `reusedChunks` 表示省去的分片初审次数，复核仍计入用量。

后端测试 `LlmIncrementalReviewTest` 用固定响应回放两次提交，对照全量审查检查已修复、新增和保留的问题、风险等级、复核次数及 Token 用量。该回放验证处理逻辑，真实模型准确率和费用仍需用同一数据集的评估报告比较。

`IncrementalQualityGateTest` 读取 `repoguard-backend/src/test/resources/review-quality/incremental-replay.json`，按每组的前后两个版本分别执行全量审查和增量审查。原始样本至少 100 组、200 个版本，包含至少 52 组仅依赖文件变化的场景，覆盖跨租户、权限、异步幂等、回退和并发。修复和回归方向分别验证，跨文件依赖变化时禁止复用。每组 `truth` 的两位分别表示两个版本是否应有发现。`provider` 独立记录固定响应，`-` 表示无候选，`V` 表示复核通过，`R` 表示复核剔除。PR 检查要求回放无跳过、无误报或漏报、结果与全量一致、复核不减少，且至少节省 50 次初审调用。CI 摘要中的 Token 来自固定样本，不作为模型上线或计费依据。

另由 `ReplayScenarios` 的 16 个边界检查模板各生成 25 个参数组合，覆盖修复和回归，共增加 800 个版本。总计 Java 300、TypeScript 与 JavaScript 200、Python 150、SQL 150、Shell 与 Docker 100、YAML 与 Actions 100。新增代码是单行变更片段，辅助文件记录包含端点的上界。严重性和响应由样本预设，参数组合不能视为独立的真实缺陷，回放通过仅证明流程与标签一致。

同一测试另用测试依赖 JTokkit 对回放实际构造的系统、用户、复核提示词和固定响应分别离线分词。默认使用 gpt-4 对应编码，可传 `-Dreplay.model=gpt-4` 选择库支持的模型。用 `-Dreplay.inputPerMillion` 与 `-Dreplay.outputPerMillion` 指定同一货币的每百万输入、输出单价，缺任一项时费用为 NA。查看 `target/optimization-acceptance/prompt-pairs.csv` 和 `prompt-summary.csv`。报告按语言和预设风险分组。耗时含本地分词，字符数按 Unicode 码点计，不含消息封装及工具元数据。无联网推理，估算费用不能用作账单。

回放对每个版本分别执行四种方案：`full` 使用原始提示词全量审查，`incremental` 仅启用复用，`concise` 仅压缩提示词，`combined` 同时应用两者。精简指令只在测试中使用，保留原始输出结构、脱敏上下文、Diff 和高危复核。固定响应只能验证流程和分词量，不能证明修改指令后真实模型仍能发现同样的问题。

在 `repoguard-backend` 执行 `./mvnw -Dtest=IncrementalQualityGateTest test`，Windows 使用 `.\mvnw.cmd`。查看 `target/optimization-acceptance/prompt-savings.csv`。调用次数包含初审与复核，节省量以同批全量审查为基准。组合收益以实测差值计算，压缩与复用存在重叠，不能将两项节省直接相加。未提供完整单价时保留 Token 差值，费用列为 NA。

复用指纹与发给模型的内容一样，按首次出现顺序去除完全相同的上下文片段。路径相同但证据不同的片段仍分别参与判断。

仅当 Worker 成功保存完整审查结果后才写入候选缓存。无效新增行、未知严重性或置信度、部分降级结果不能写入。即使相关文件因展示预算没有进入提示词，已识别的关联上下文和关联变更文件源码仍参与缓存判断。

管理台概览的“审查效率与费用”沿用质量趋势时间窗口。按创建日取最近 2,000 条已结束且有调用记录或已完成模型审查的任务，超出时标明截断。按任务最终模型、仓库各列出任务数前 10 项。耗时为任务总秒数，P50、P95 用最近秩法。PR 按仓库和编号去重。

调用次数包含该任务历次尝试的非历史迁移账目。费用仅累计已结算且有价格的人民币估算值。若存在待确认、无价格或无账目任务（包括可能完全复用的任务），相关均费显示为未知。缓存命中率为命中数除以命中与未命中之和，同一提交重审及不符合复用条件的分片单列。节省 Token 和金额以命中分片上次初审的用量及当前配置价格推算，缺价格时不显示金额，不抵扣实际用量。

复核请求未返回用量时，报告费用来源带 `_PARTIAL` 标记。明确未发出的请求不视为用量缺失。已返回完整用量的响应即使判定解析失败仍计入估算。任务费用上限与租户月度预算继续按调用账本执行。

#### 手工配置与发布检查

正式发布要求部署主机上已有一份最近 30 小时内完成、通过隔离恢复和迁移演练的定时备份。部署账户需要能读取受保护的备份目录、锁文件和归档。不要放宽备份目录权限。未接入定时备份、首次空库安装或部署账户无权读取时，发布会停止，请在采用此工作流前确认运行条件。

1. 先在主机安装本版本的三个备份脚本和下方的 systemd 服务。将待发布版本的完整 Flyway SQL 目录放在只允许管理员修改的独立目录中，例如 `/opt/repoguard/migration-rehearsal`。切换版本时不要混入其他版本的 SQL。
2. 通过 `systemctl edit repoguard-mysql-backup.service` 配置以下覆盖项。生效后每次运行都使用隔离 MySQL 验证新快照并演练迁移，需预留额外内存、磁盘和时间。默认每日任务只做归档验证，不能提供发布所需的恢复凭证。

   ```ini
   [Service]
   Environment=REPOGUARD_BACKUP_REHEARSAL=true
   Environment=MIGRATION_DIR=/opt/repoguard/migration-rehearsal
   ```

3. 经运维授权后运行一次备份服务，确认完成。以 V110 为例，执行 `python3 /opt/repoguard/scripts/scheduled-mysql-backup.py check-release --schema 110`。只有输出 `backup_release_check=READY` 且退出码为 0 才通过。检查在共享锁内核对最新执行记录、恢复结果、演练目标版本、归档标记、大小和 SHA-256。失败、运行中、存储超限、旧格式记录或归档不一致都会阻断发布。版本号相同不能证明迁移文件内容相同，已发布 SQL 仍须保持不可变。
4. Release Images 在上传部署资产前从已验证的发布清单读取目标版本并执行检查。`deploy-prod.sh` 在启动服务变更前再次检查。手动指定旧版本发布也会检查目标版本，部署失败后脚本内部的自动回滚不会重复检查。仅构建镜像和 `PREFLIGHT_ONLY=true` 不读取生产备份。检查不会创建备份、启动恢复或验证异地副本。

需要持续告警时安装 `deploy/systemd/repoguard-backup-monitor.{service,timer}`，启用对应 timer。每小时检查执行记录，失败、过期、超时、缺失或未通过恢复演练时服务退出 2。通过 `journalctl -u repoguard-backup-monitor.service` 查看 `backup_monitor=` 固定状态码，监控系统可订阅该单元的失败事件。监控不解密或重算归档，不发送外部通知。管理后台显示最近一次备份记录中的演练结果，最终发布判断仍以服务器检查为准。

### 服务器定时数据库备份

`deploy/systemd/repoguard-mysql-backup.{service,timer}` 提供独立于操作电脑的日常加密 MySQL 逻辑备份。默认不安装、不启用；生产启用须先完成备份与恢复预检。需要 Linux、systemd（支持 `LoadCredential`）、Python 3.8+、Docker、Bash 和 OpenSSL。将三个生产脚本 `scripts/scheduled-mysql-backup.py`、`scripts/backup-prod-mysql.sh`、`scripts/backup-data-digest.py` 安装到单元配置中的同一脚本目录，创建单元指定的备份父目录，并用受保护的运维通道配置 `LoadCredential` 指向的密钥文件（仅 root 可读，至少32字节）。密钥必须另行离线保管，不写入命令行、Git 或日志。

启用 `VERIFY_RESTORE=true` 的完整恢复验证在迁移演练之前，对比已加密备份快照与隔离恢复库的数据行集合、行数和表名；重复行保留计数，无主键表允许行顺序不同，备份之后的正常业务写入不参与比较。数据校验只支持脚本固定的单行 `mysqldump` 格式、字母数字下划线表名和不超过64 MiB的单条导出行；格式不支持或数据不同会直接失败。临时排序文件只保存带密钥的行摘要，仍需预留排序磁盘空间。普通应用发布同时安装这两个底层备份脚本；应用镜像回退保留本次执行版本的运维脚本，不恢复旧备份校验逻辑。日常定时任务使用 `VERIFY_RESTORE=false`，不启动隔离恢复容器，也不执行该数据对比。

恢复数据校验按顺序返回固定错误码：`restored_data_digest_algorithm_mismatch` 表示摘要算法不同，`restored_snapshot_row_count_mismatch` 表示与加密快照行数不同，`restored_manifest_row_count_mismatch` 表示与备份行数清单不同，`restored_snapshot_table_count_mismatch` 表示表数不同；这些检查通过后，`restored_snapshot_data_mismatch` 才表示行内容摘要不同。任何一项失败都不生成成功凭证，不能据此采用该备份或继续部署。先保留失败归档，在隔离环境定位原因；不要忽略差异或直接重跑生产备份。

经审批启用 timer 后，每天北京时间20:00加最多5分钟随机延迟执行；服务器停机错过的计划在恢复后补执行一次。失败15分钟后重试，1小时内最多启动3次。独立目录和互斥锁隔离调度产物；仅在新备份完成解密/gzip验证和 SHA256 核对后清理旧的已验证副本，保留最多7份、目标总量2 GiB。单份超出预算时保留最新副本并报告超预算，后续运行停止，需人工处理；不会为腾出空间删除唯一备份。服务资源限制不限制 MySQL 容器内的 dump，因此首次启用仍需检查业务负载。

在服务器运行 `python3 /opt/repoguard/scripts/scheduled-mysql-backup.py status` 查看最近执行记录；可用 `--max-age-hours 30` 设置记录新鲜度（1～168小时，默认30小时）。输出 JSON，最近成功且未超存储预算时退出0，16分钟以内的运行中记录退出1，失败、过期、超时未结束、缺失或无效记录退出2。查询只读取有界状态文件，不读取密钥或解密备份，也不检查进程存活、timer 是否启用、归档当前完整性或恢复能力；`SUCCESS_RECORDED` 仅表示记录成功。结合 `systemctl status repoguard-mysql-backup.timer repoguard-mysql-backup.service` 和 `journalctl -u repoguard-mysql-backup.service` 诊断实际调度与中断，失败不会自动发送外部通知。电脑上线后使用已有 OpenSSH 别名补拉当前保留的已验证加密副本：

```text
python scripts/scheduled-mysql-backup.py pull --host <已配置SSH别名> --destination <本地加密备份目录>
```

拉取要求已登记的主机指纹和非交互认证。远端目录清单最多64 KiB，单次清单的归档总量最多2 GiB；下载过程中限制写入量，超量、超时或连接失败时终止，校验长度与 SHA256 后才发布本地文件。目标目录应使用支持硬链接的本地文件系统（如 NTFS、ext4），不通过符号链接或目录联接访问；原子发布拒绝覆盖下载期间由其他进程创建的目标，不支持硬链接时直接失败。相同副本跳过，冲突副本和已有元数据拒绝覆盖；仅清理本次创建的临时文件，已有 `.partial` 文件需人工核查后处理。离线时间超过服务器保留窗口的旧备份不能补回。停止调度使用 `systemctl disable --now repoguard-mysql-backup.timer`；需要中止当前运行时另行停止 service，停止操作不会删除已完成副本。

日常产物仅包含数据库逻辑快照，不包含配置、Secret、消息队列或上传卷，不提供 PITR，也不执行恢复容器。完整一致备份、同版本全栈恢复演练和异地副本必须分别维护。

需要保留 JSON 原生数值、DECIMAL、日期等二进制表示时，可单独使用 `scripts/mysql-physical-backup.py` 执行 MySQL 8.0 本地 CLONE、加密物理归档和隔离恢复。逻辑导出后重新解析 JSON 可能改变数值或原生类型；不要通过舍入或忽略差异来放宽恢复校验。物理入口不替换日常 timer 或发布流程，也不自动安装插件。启用前需审批并确认 CLONE 插件已 ACTIVE、账户具备 BACKUP_ADMIN、业务库集合与默认单库限制或显式审阅摘要一致、全部业务表使用 InnoDB，且没有加密表空间或数据目录以外的表空间。它会复制 MySQL 系统表和账户认证数据，归档及临时目录应按数据库密钥同等保护。

将 `mysql-physical-backup.py` 与 `loki_snapshot.py` 放在同一脚本目录，使用 Linux root 执行。密钥文件须 root 所有、0600、32～4096字节且不是链接；运行目录须是 `/opt/repoguard/backups` 下尚不存在的绝对路径，其父目录须已创建、root 所有且禁止组或其他用户写入。不要在命令参数中提供密码：

```text
python3 /opt/repoguard/scripts/mysql-physical-backup.py --mysql-container <MySQL容器名> --database <业务库名> --directory /opt/repoguard/backups/<唯一运行目录> --key-file <受保护的密钥文件>
```

默认仍拒绝额外业务库。本地 CLONE 复制整个实例；确需备份多个业务库时，须先明确批准完整数据库集合，再通过 `--expected-schema-set-sha256 <已审阅的集合摘要>` 绑定，不能只把指定库名当作物理备份范围。集合排除 `mysql/sys/information_schema/performance_schema`，包含所有其余库，最多16个，库名只允许字母、数字和下划线。摘要为按库名排序的 JSON 字符串数组（无空白，分隔符为 `,` 和 `:`）UTF-8 字节的 SHA256。源端在克隆前后、恢复端在验收时均须匹配同一集合；所有业务库的表都执行检查，额外空库允许保留。摘要仅绑定范围，不代替生产备份及插件安装授权，也不会自动安装插件。

入口要求 MySQL 原始数据不超过2 GiB，并预留至少原始数据四倍加512 MiB的可用磁盘及640 MiB可用内存。源实例保持运行；CLONE 完成后，把独占暂存副本归属设为同一镜像的 MySQL 用户，目录0700、文件0600，再将静止物理文件加密为有界 tar/gzip 归档。解密到全新目录，逐文件比较 SHA256、归档所有权和模式。仅使用源实例的确切镜像ID启动无网络、无端口、384 MiB/0.5 CPU的恢复实例，禁用复制启动、binlog和事件调度，并检查业务表。恢复完成后清理本次实例及明文目录；已加密归档和私有 `receipt.json` 保留。只有 receipt 的 `restoreVerified`、`physicalFilesVerified`、`ownedResourcesCleaned` 全为 true 才能采用。源端 CLONE 超时或结果未知时不重试、不删除可能仍在写入的克隆目录，记录失败并等待受控核对。物理副本依赖同版本及兼容平台，不代替配置、消息队列、文件卷备份或 PITR。

系统设置页提供仅系统管理员可见的备份状态卡片。接口 `GET /api/v1/system/backup-status` 默认返回未配置；不允许租户管理员、审查员或只读用户读取主机级元数据。启用前由运维创建 `/opt/repoguard/backup-status`（root 所有、0755、禁止组和其他用户写入）；systemd 单元将执行状态的受限投影写入此目录，文件0644，只包含时间、状态、份数、大小及固定原因码，不包含备份路径、归档哈希或密钥。投影失败不会中止数据库备份，页面会显示缺失或旧记录。

在已审核的部署配置中显式叠加 `docker-compose.backup-status.yml`，仅向 API 只读挂载上述状态目录；每次部署均需保留该覆盖配置。不要把备份或密钥目录挂进应用。该覆盖文件设置 `REPOGUARD_BACKUP_STATUS_FILE`；直接运行后端时也可将其指向已发布的绝对状态文件路径，以 `REPOGUARD_BACKUP_STATUS_MAX_AGE_HOURS` 调整1～168小时的新鲜度。页面只在打开及人工刷新时查询，不触发备份操作；状态成功不代表已验证恢复。关闭该集成只需移除状态文件配置和只读挂载，不删除备份。

### 可选审查进度推送

后端设置 `REPOGUARD_REVIEW_PROGRESS_STREAM_ENABLED=true`，前端构建设置 `VITE_REVIEW_PROGRESS_STREAM=true`，可启用任务详情 SSE 进度更新；两个开关默认关闭。端点为 `GET /api/v1/reviews/{id}/events`，使用普通用户 Bearer 会话和现有租户请求头，不接受 URL 凭据或长期管理员 Key。

正式镜像通过手动 `Release Images` 的 `frontend_progress_stream=true` 构建前端 SSE 变体；普通推送和省略该输入时仍关闭。变体版本追加 `-sse`，签名清单记录构建选项并核对前端镜像标签；复用源清单时必须选择相同选项，默认镜像与 SSE 变体不能混用。仅构建时保持 `deploy=false`；实际生产发布及后端开关启用仍需单独授权和线上验收。回滚使用原已批准清单，保留原镜像的构建选项。

事件仅携带任务标识和持久化 timeline 游标，客户端收到后读取既有状态接口；中间事件可合并，不用于审计回放。每次连接均重新同步当前状态，`Last-Event-ID` 不能跳过鉴权。API 每5秒重新检查账号、会话、租户成员资格和任务存在性；停用账号或撤销权限后最迟受账号缓存5秒及采样周期影响关闭连接。

默认每实例最多16连接、每用户最多2连接，同一租户和任务共享5秒采样快照，新订阅立即重同步；每个订阅者独立验证会话及租户权限。采样与发送使用独立执行器，发送线程数和队列容量均受实例连接上限约束，每连接最多保留一个待发送的合并通知，发送前再次检查会话。可通过后端配置 `repoguard.review.progress-stream` 下的 `max-connections`、`per-user` 和 `sample-interval-ms` 调整上限与采样周期，容量调整应先经过测量。最长连接120秒，正常110秒轮换。服务重启或历史归档后从持久化当前状态恢复或回退轮询；浏览器隐藏、断网、20秒无数据或连续3次短连接失败时释放连接并使用现有页面感知轮询。代理需允许 SSE 并尊重 `X-Accel-Buffering: no`；前端构建及后端开关应配套启用。Worker 不持有流连接，不修改 RabbitMQ 消费事务。

Dashboard 快照默认新鲜期5秒，硬过期120秒；新鲜期内复用快照，过新鲜期合并后台刷新，硬过期同步加载。配置项为 `repoguard.async.dashboard-snapshot-fresh-seconds`、`dashboard-snapshot-max-stale-seconds` 和 `dashboard-snapshot-failure-backoff-millis`（默认1000毫秒）。刷新失败采用带抖动的指数退避，最多30秒；显式失效与租户边界仍立即生效。新鲜期设为0可恢复每次命中尝试刷新。指标前缀为 `repoguard.dashboard.snapshot`。

运维保留清理每次全局调用和每次租户调用分别共享总预算：`repoguard.operational-data-retention.max-rows-per-run` 默认10000行、`max-run-millis` 默认30000毫秒；原有单表批数限制继续生效。各表轮转处理，在批次边界检查时间预算，单批删除与审计事务超时5秒；已经执行的批次不由总预算强制中断。续跑位置有界保存，过期后按日期轮转起点。此预算不代表遍历所有租户的整个调度过程只需30秒。预览查询保留既有5秒只读事务限制。

租户日志清理在候选子查询取 `LIMIT` 前显式限制租户，外层删除再次限制租户；其他租户的旧记录不占用本租户的候选窗口。通知事件仍需没有投递记录才可删除。

比较结果物化在同一任务锁和事务内每100条刷新一次JDBC批次，逐条确认受影响行数为1；版本条件未匹配、驱动返回未知计数或任一批失败时整体回滚。已经物化的相同结果不重复写入，成功写入后事务内的后续查询读取新结果。`repoguard.review.comparison.batch-writes-enabled=false` 可恢复原逐条写入策略；新模式保留现有当前attempt检查、租户条件及比较代次条件。事务完成、锁获取和物化/写入规模指标使用 `repoguard.review.comparison` 前缀。

前端性能上报按事件所属导航分组；会话或租户切换会清空缓冲并取消在途上报，迟到请求不进入新会话的观测。普通API与原生长任务仅覆盖应用启动后6秒，区域渲染观测可在此后继续，不能据此计算全天请求失败率。`cancelled` 与 `failed` 分开；缓冲溢出和发送失败通过前端观测模块的交付统计计数，不自动无限重试，也不把缺失数据补零。

### 离线 Diff 预审与代码所有者建议

先用项目要求的 JDK/Maven 打包后端，在有 Python 3.8+、Git 和同版本 Java 的电脑执行：

```text
python scripts/repoguard-review.py --repo <仓库目录> --base origin/main --backend-jar <后端可执行jar>
python scripts/repoguard-review.py --repo <仓库目录> --base origin/main --staged --backend-jar <后端可执行jar> --format sarif --output <新的报告文件>
python scripts/repoguard-review.py --repo <仓库目录> --base origin/main --include-untracked --full-context --backend-jar <后端可执行jar> --format json
```

默认比较基础分支与 HEAD 的 merge-base 到已跟踪工作区的差异，包含提交、暂存和未暂存修改；`--staged` 比较 merge-base 到索引。`--include-untracked` 可额外扫描未被 Git 忽略的新文件，不能与 `--staged` 同用。按 Git 50% 相似度识别重命名，报告保留新旧路径，CODEOWNERS 建议覆盖两者；未识别的移动仍表现为删除和新增。删除文件只保留差异上下文；二进制、子模块和其他纯元数据变化列为未完成范围。

`--full-context` 为已有上下文感知规则加载同一索引或工作区中的完整文件，默认仍只传 diff。文件内容留在本机且不写入报告，不宣称来自远端提交；扫描仍限于变更行，不能替代完整 PR 审查。工作区内容读取支持 Windows 和具有 `/proc/self/fd` 的 Linux，拒绝符号链接、Windows 重解析点和越出仓库的文件句柄；无法读取请求的上下文时报告缺口并退出2。浅克隆缺少基础提交时直接提示失败，不联网补取；detached HEAD 只要能解析基础提交即可使用。每次最多200个文件、单文件内容或 patch 各256 KiB、diff 加完整上下文共2 MiB；限制超出或采集中检测到改动时拒绝生成成功结论。

默认策略下，请求范围内没有变更时直接输出 `LOCAL_NO_CHANGES`，不读取在线凭据、不启动 Java、不上传 diff；`executionSkipped=true`、`productionPolicyVerified=false`，不表示验证过生产策略。显式 `--policy` 的离线请求仍由 Java 校验策略。差异按批次读取并重新核对整批原始输出，保留重命名、路径、单文件/总量和 HEAD/文件列表/完整上下文一致性检查。

CLI 启动独立的 Java 主类，复用服务端14个内置规则检测器及结果去重逻辑，不启动 Spring 应用、数据库、MQ 或模型调用。默认策略是显式标记的离线 OBSERVE 基线（MEDIUM 严重级别、80置信度），不等同生产仓库策略。可用 `--policy <JSON文件>` 提供本地 `ReviewRuleSettings` 数组，要求内置规则 ID、检测器版本和配置版本有效；不支持声明式规则、不自动下载生产配置，输出始终标明生产策略未验证。

支持终端摘要、JSON、SARIF；报告不包含原始 diff 或凭据。默认发现问题仍退出0，`--fail-on MEDIUM` 等参数显式开启本地严重级别门禁后命中退出1；执行失败或范围不完整退出2。`--output` 在目标目录写入并同步完整临时文件后原子发布，不覆盖已有报告；并发写入同一路径时只有一个发布者成功。目标文件已存在时，在扫描或上传前拒绝执行。文本报告将终端及双向控制字符显示为转义文本；JSON/SARIF 使用 ASCII 转义，解析后保留原始字段值。执行错误仅输出受控错误码和处理建议；JSON/SARIF 模式在 stderr 输出 JSON 诊断，成功报告仍写入 stdout 或指定文件。在线错误区分凭据拒绝、权限、限额、版本冲突、服务不可用和 TLS 验证失败，保持不自动重试、不转发凭据及 HTTPS 验证。预审不创建正式任务、不发布评论或 Check Run，不进入质量准入样本或绩效统计。

CODEOWNERS 只从指定基础分支读取，按 `.github/CODEOWNERS`、根目录、`docs/CODEOWNERS` 顺序选第一个文件。支持大小写敏感路径、`*`、`?`、`**`、目录规则、后匹配覆盖及空所有者清除；不支持的转义/否定/字符组规则会给出行号提示。文件最多128 KiB、2000行；解析问题仅影响推荐，不阻止规则预审。输出最多3个按覆盖文件数排列的外部身份及每条路径的匹配依据、未覆盖列表，不验证 GitHub 写权限或映射租户成员，不自动分派。语义依据：[GitHub CODEOWNERS 文档](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/customizing-your-repository/about-code-owners)。

### 在线 Diff 预审

在线模式上传本地 diff，由服务端使用当前仓库基础策略和平台规则执行预审；无需本地 Java。API 默认关闭，通过 `REPOGUARD_PREFLIGHT_ENABLED=true` 显式开启，要求 Schema V104、可用加密密钥和调度角色。个人版只接受已配置仓库；企业版要求活动租户及仓库绑定。它不创建正式审查任务、不分配模型版本、不发送评论或 Check Run，结果不计入质量准入和绩效统计。

已登录用户向 `POST /api/v1/preflight/credentials` 提交 `{"repository":"owner/repo","llmAllowed":false}`，获得最多600秒、绑定用户会话、租户和仓库的专用凭据。该凭据只允许预审，不允许访问普通业务 API；账号停用、会话版本变化或成员权限撤销后立即失效。凭据必须经私有输入传入 CLI，不放入命令行、环境变量、Git 或报告：

~~~text
python scripts/repoguard-review.py --repo <仓库目录> --base origin/main --api-url https://<API域名> --repository owner/repo --preflight-token-stdin --format json
~~~

向标准输入提供一行短期凭据后关闭输入流。自动化可使用操作系统管道传入私有内存中的凭据；普通登录令牌、管理员 API Key 和 CI 上传令牌不会被接受。仅允许具有有效证书的 HTTPS origin；禁止重定向和 HTTP 重试，完整传输最多45秒。请求最多200个文件、3 MiB，响应最多2 MiB；在线模式不接受本地策略或完整工作区上下文，范围缺口直接失败。

默认只扫描规则。模型预审还要求 `REPOGUARD_PREFLIGHT_LLM_ENABLED=true`、管理员签发 `llmAllowed=true` 的凭据、CLI 显式指定 `--llm`，以及完整的服务端模型配置和已知非负价格。原质量门禁继续生效；每次共享硬预算最多32,000 token 和0.10配置价格单位，仓库更低的成本上限优先。每租户滚动24小时最多20次新请求，其中模型请求最多5次；跨节点依靠数据库事务串行准入，节点内最多一个执行中请求。

每个凭据只接受一个新载荷，正文 SHA256 是幂等键。相同用户、租户和正文在摘要有效期内返回加密缓存；执行中、失败或摘要过期时拒绝重做，避免不确定结果重复计费。服务端不保存原始 diff，只保存经过字段投影和脱敏的加密摘要（15分钟）以及去重元数据（24小时），由有租约的后台任务限量清理。报告包含请求和策略版本指纹；规则配置在执行期间变化时失败。预审结果只证明本次上传范围，不能代替正式 PR 审查或模型真实效果验收。

### 在线 CODEOWNERS 复核推荐

该入口仅装配于 `enterprise-experimental` API，默认关闭。开启前应具备真实仓库的合法读取权限、至少 30 次可追溯的人工分派或领取记录，以及可计算的接受率和 SLA 数据。设置 `REPOGUARD_CODEOWNERS_ROUTING_ENABLED=true` 与 `REPOGUARD_CODEOWNERS_MAPPING_FILE`；映射文件必须是 API 进程可读的绝对规范路径、普通文件，不能经过符号链接，内容不超过 256 KiB。映射由运维配置，HTTP 调用者不能上传映射或自授所有者权限。

映射文件是 JSON 数组，按租户 ID 和完整仓库名隔离；外部身份必须精确匹配，并映射到系统用户 ID。例如：

```json
[{"tenantId":7,"repository":"owner/repo","owners":{"@owner/backend":[11,12],"reviewer@example.com":[13]}}]
```

任务详情页的推荐入口仅对管理员、租户管理员和复核成员开放，适用于当前批次的待人工复核任务。点击“查看推荐”后，系统从 PR 的不可变 base 提交按 `.github/CODEOWNERS`、根目录、`docs/CODEOWNERS` 顺序读取规则，最多展示 3 位候选人、匹配依据、覆盖范围及未覆盖路径。候选人必须仍为当前活动租户的有效复核成员；外部所有者文本不会直接成为系统用户名。

“接受推荐并分派”需要用户明确点击。服务端重新查询候选人、校验提交与批次，在事务中检查成员资格，并以任务版本和原分派状态约束更新；过期推荐或并发分派变化返回冲突。推荐查询不自动写入分派，不发布 GitHub 评论，也不代替仓库的必需审查策略。查询和接受接口分别为 `GET /api/v1/review-workflow/tasks/{taskId}/codeowners` 和 `POST /api/v1/review-workflow/tasks/{taskId}/codeowners/accept`，响应禁止浏览器缓存。

企业版任务详情也提供独立的“人工选择复核成员”入口，不依赖推荐开关。可按用户名开头查找当前租户的有效复核成员，每次最多显示 20 位；只有选择成员并点击“确认分派”才写入。确认携带任务批次、提交和原分派版本，服务端按成员 ID 重新检查并锁定资格，版本或资格变化时需刷新后重新选择。该入口不会展示账号邮箱或凭据，个人版不装配。成员查询和确认分别使用 `GET /api/v1/review-workflow/tasks/{taskId}/assignment-options` 与 `POST /api/v1/review-workflow/tasks/{taskId}/assignment/confirm`，响应禁止缓存。

重命名同时匹配新旧路径的 base 规则；同一候选人的文件数、风险和 Finding 按实际变更去重，页面保留旧路径及其关联变更的依据。旧路径由 [GitHub PR 文件列表](https://docs.github.com/en/rest/pulls/pulls#list-pull-requests-files) 补取，读取前后校验 PR 版本，远端文件集合必须与当前批次一致。只保留路径元数据，不加载文件上下文；最多读取 3 页、200 个实际变更文件和 512 KiB 的路径元数据，60 秒单调时间预算超限后回退。

规则文件最多 128 KiB、2000 行；支持的 glob 子集和离线 CLI 一致，含重命名前路径的唯一匹配路径最多 200 个，所有者标识最长 255 字符。无法解析、缺失配置、没有合格成员、预算超限或缺少重命名前路径时显示原因并保留人工分派。运维映射的解析缓存最多 8 个租户/仓库/内容指纹条目，60 秒单调时间过期；每次仍重新读取映射文件、任务版本和成员资格，不缓存最终候选人。关闭开关后立即停止推荐查询与接受分派。


需要使用文件化 Secret 时，应用支持以 `*_FILE` 形式传入路径，例如：

- `MYSQL_ROOT_PASSWORD_FILE`
- `MYSQL_PASSWORD_FILE`
- `REPOGUARD_SECURITY_ENCRYPTION_KEY_FILE`
- `REPOGUARD_SECURITY_ENCRYPTION_SALT_FILE`
- `REPOGUARD_AUTH_TOKEN_SECRET_FILE`
- `REPOGUARD_ADMIN_API_KEY_FILE`
- `REPOGUARD_GITHUB_WEBHOOK_SECRET_FILE`

不要把这些变量的实际值写入 Git、命令参数、Shell 历史、容器镜像或日志。

GitHub Checks 合并门禁：

1. GitHub App 需要 `Checks: Read and write`、`Pull requests: Read and write`、`Contents: Read` 和 `Metadata: Read` 权限，并订阅 `pull_request`、`check_run` webhook。
2. 设置 `REPOGUARD_GITHUB_CHECK_RUN_ENABLED=true`，并确保租户仓库绑定到该 App installation；系统会按 `queued → in_progress → completed` 顺序写入 Check Run。
3. 在 GitHub 分支保护规则中，将 `REPOGUARD_GITHUB_CHECK_RUN_NAME`（默认 `RepoGuard PR Review`）设为必需状态检查。BLOCK Finding 会产生 failure annotation，人工复核期间为 `action_required`；Check Run 页面自带的 Re-run 会触发新一轮审查。

企业版租户与 RBAC：

1. 将前端 edition 设置为 `enterprise-experimental`，登录后平台管理员从“租户与仓库”进入控制台；所有写操作继续受服务端角色和乐观版本校验保护。
2. `PLATFORM_ADMIN` 管理租户控制面，`TENANT_ADMIN` 管理租户成员，`RULE_ADMIN` 管理规则，`REVIEWER` 执行审查，`READ_ONLY` 只读；`ADMIN`/`VIEWER` 作为兼容角色保留。
3. 顶部租户切换器把选择写入 `X-RepoGuard-Tenant` 请求头，不把租户标识放入 URL；启用 `REPOGUARD_TENANCY_ENABLED=true` 后，服务端只接受当前用户拥有的租户成员关系。

仓库级语义上下文：

1. LLM 审查会从变更文件提取类型/文件名符号，在 GitHub 默认分支树中确定性检索同目录调用方、实现/接口、测试和运行配置，并将命中内容作为关联上下文。
2. 检索使用受限的 Caffeine 缓存和内容/文件/时间预算，不执行仓库代码；GitHub 未配置、默认分支不可用或请求失败时自动降级为仅使用 PR 变更上下文。
3. 可通过 `REPOGUARD_LLM_SEMANTIC_INDEX_ENABLED`、`REPOGUARD_LLM_SEMANTIC_INDEX_MAX_FILES`、`REPOGUARD_LLM_SEMANTIC_INDEX_MAX_FILE_BYTES`、`REPOGUARD_LLM_SEMANTIC_INDEX_MAX_TOTAL_BYTES`、`REPOGUARD_LLM_SEMANTIC_INDEX_TIMEOUT_MS` 和缓存大小/TTL 变量调整预算。当前实现只做符号和路径检索，向量检索留待后续评估。

GitHub suggestion 一键修复：

1. 只有定位到变更行的 finding 才允许生成建议；`fixExample` 必须是完整替换代码块（例如 ```java ... ```）或 `suggestion:` 前缀，最多 5 行、4,000 字符，普通自然语言会被拒绝。
2. 评论中会显示原生 `suggestion` 代码块和“请先确认”提示，作者可在 GitHub 页面确认后应用；系统不会自动提交作者分支，也不会为不完整证据创建修复 PR。
3. 删除文件、PR 总评、已发布/非 actionable finding 和包含嵌套代码围栏或控制字符的内容不会生成可应用建议。

LLM 评测与模型发布中心：

1. 企业管理员可在 `/api/v1/config/review-calibration/release-center` 查看按租户隔离的影子版本、灰度版本、当前版本、历史质量对比和当月 token/费用预算；版本只接收数据集 ID、版本和 SHA-256 指纹等聚合证据，不保存原始 prompt 或模型响应。
2. 通过 `/shadow` 登记候选版本，只有 precision ≥ 90%、recall ≥ 80%、锚定率 ≥ 95%、重复率/解析失败率 ≤ 5%、p95 ≤ 15 秒且数据集质量门禁通过后，才能按 1–99% 灰度或 100% 全量发布；同一租户同一 `releaseKey` 会幂等更新。
3. 灰度路由使用审查任务 ID 的确定性桶分配，重试不会改变模型；运行时发现质量指标不安全或月度预算耗尽会自动回滚/停用 LLM 并回退规则审查。租户配额中的 `monthlyLlmTokenBudget` 与 `monthlyLlmCostBudget` 为 0 表示不设上限。

可选费用路由通过 Spring 属性 `repoguard.review.economy-release` 指定已审核的 CANARY 发布键，默认留空。只有当前租户下匹配该键和提供方的新任务使用以下规则。已有分配仍优先，月度预算、发布撤销、原有灰度比例和高风险复核仍生效。

- 仅修改 Markdown 文档时优先本地规则。仅修改 CSS 样式时，候选必须通过质量门槛，与 ACTIVE 使用同一提供方、相同评估数据指纹且实测平均费用更低，才允许在既有流量桶内选用。没有可比费用时保留标准路由。
- 两类改动都要求未截断、有补丁、最多 3 个文件且每个文件增删合计不超过 40 行。涉及身份、支付或锁等敏感路径，以及混合改动、普通代码和不完整输入均不进入低价分支。应将已验证的强模型设为 ACTIVE。此设置不创建发布或修改价格，需另外验证实际账单。
   发布中心和运行指标查询只读。后台按 `repoguard.review.llm-release-metrics-cron` 自动协调并采集最近一个完整小时的指标，默认每小时第 5 分钟执行；空闲版本在下次正常调度中协调，默认周期一小时，排队、租约竞争或执行失败会延后处理。新流量分配时仍即时检查质量与预算，安全撤销在实际调用准入前再次检查。部署应启用 scheduler 角色并监控调度失败；首次采集前运行指标列表可能为空。
4. 受控数据集清单可使用 `PROVISIONAL_REAL_PR` 运行单仓库、20～49 个真实 PR 的小样本验收；仍须完成授权、脱敏、人工复核、固定/滚动分片和 SHA-256 指纹。报告会标记为 `PROVISIONAL`，可查看、比较和导出，但不能注册 Shadow 或晋级 Canary/Active。正式 `REAL_PR` 门禁仍要求 2～3 个仓库和 50～100 个样本。

普通模型回滚停止该版本的新流量分配，已经绑定版本的任务仍按原版本重试。遇到模型安全事件，ADMIN / PLATFORM_ADMIN 可在发布中心执行“安全撤销”，或调用 `POST /api/v1/config/review-calibration/release-center/{releaseId}/safety-revoke` 并提交 `reason`。撤销不可恢复到同一发布键：排队及重试任务保留原绑定并降级规则审查，发送前再次检查；已经准入的在途请求继续记录结果和实际用量，既有结果、版本与审计证据保留。恢复服务须注册新的发布键并重新通过质量门禁。

运行角色边界：

- `combined` 同时提供 HTTP API、RabbitMQ 消费者和受数据库保护的定时任务。
- `api` 只提供 HTTP API；`worker` 负责消息消费和后台任务。
- `monolith` 必须搭配 `combined`；`split` 必须使用 `api` + `worker`。
- 横向扩展 API 前必须确认共享限流、数据库连接和缓存失效策略已经启用。

隔离 MySQL 并发演练使用同一逻辑分钟、跨实例轮转和每客户端 20 ms 间隔。10、25 个并发客户端各运行 30 秒，50、100 个各运行 60 秒，分别使用 2、2、3、4 个独立 API 上下文。10 和 100 个客户端争用同一键，另两组各用独立键。concurrent-limit.csv 记录实际重叠峰值、放行数、P50/P95/P99、最大延迟、连接池累计耗时、全局锁等待和死锁差值。检查总计数和每键限额，不能将并发客户端数当成实际吞吐量。

100 客户端场景独立运行三轮。limit-median.txt 记录各指标中位数，每分钟少于 40000 次、P95 超过 200 ms 或 P99 超过 350 ms 时输出 review=true，供人工复核。另用两个相邻逻辑分钟各执行 5000 次热点和 5000 次不同键请求。计数偏差、数据库失败与死锁仍直接阻止通过。

共享限流可按 repoguard.security.shared_rate_limit.phase.duration 的 queue、transaction_start、upsert、read 查看 P95/P99。transaction_start 是进入事务回调前的总耗时，可能包含连接获取。连接池整体等待另看 hikaricp.connections.acquire，不要与事务耗时相加。队列超时和淘汰分别计入 repoguard.security.shared_rate_limit.queue.timeouts 与 repoguard.security.shared_rate_limit.queue.evictions。

MySQL 集成演练对单实例和双实例分别以 5、10 RPS 各测三轮，沿用每轮 P95、P99 均低于一秒的断言。每轮仅 5 或 10 个样本，尾延迟易受单次抖动影响。CI 的 optimization-mysql 制品包含 rate-limit.csv，记录各轮最慢请求、超过 100 ms 的请求数、窗口写入及计数读取总耗时、连接池获取累计耗时和 MySQL 全局行锁等待增量。计时单位见列名，NA 表示指标缺失或计数器重置。连接池和行锁计数可能包含同一时段的其他操作，不直接推断某次请求的原因。

共享限流默认使用 `local`。选择 `REPOGUARD_RATE_LIMIT_STORE=database` 时，认证请求仅在同一事务中递增和读取当前窗口计数；数据库或提交失败仍拒绝请求。过期窗口由 `worker`/`combined` 的全局租约任务清理，API 角色不执行清理。

后台清理默认每60秒运行，每批500行、每轮最多10批；只删除早于当前分钟减2的窗口。`REPOGUARD_RATE_LIMIT_CLEANUP_ENABLED=false` 可停止清理。`REPOGUARD_RATE_LIMIT_CLEANUP_INTERVAL_MS`、`REPOGUARD_RATE_LIMIT_CLEANUP_BATCH_SIZE`、`REPOGUARD_RATE_LIMIT_CLEANUP_MAX_BATCHES_PER_RUN` 和 `REPOGUARD_RATE_LIMIT_CLEANUP_MAX_RUN_MS` 可调整间隔和预算。默认3秒预算用于停止启动新批次，每条删除语句及事务另有2秒超时；它不是整轮执行的硬截止时间。

观测 `repoguard.security.shared_rate_limit.cleanup.deleted_rows`、`cleanup.backlog`、`cleanup.failed` 及 `cleanup.duration`。`backlog` 记录触及批数/时间上限的轮次，不表示剩余行数。清理失败不改变有效计数，认证计数失败仍记录 `repoguard.security.shared_rate_limit.fail_closed`。

受控出口可选配置：进程环境变量 `REPOGUARD_OUTBOUND_HTTP_PROXY` 接受 `http://gateway:3128` 形式，只允许显式端口，不接受凭据、路径、查询或片段。配置后 GitHub、模型、通知及使用注入客户端的 SCM 请求都经过同一网关；代理不可用时拒绝发送，继续使用 JDK 的 TLS 校验和禁重定向设置。空值沿用默认部署。该变量需要重启进程生效，应用的主机、端口和解析地址允许列表仍须配置。[JDK HTTP 代理设置](https://docs.oracle.com/en/java/javase/25/docs/api/java.net.http/java/net/http/HttpClient.Builder.html#proxy(java.net.ProxySelector))。

Compose 可使用 `docker-compose.prod.yml` 加 `docker-compose.egress.yml`，API / Worker 只加入 `internal` 网络，网关连接内部和出口网络。需要 Docker Compose 2.33.1 及以上；须提供固定摘要的、经审核的 Squid 6/7 镜像 `REPOGUARD_EGRESS_PROXY_IMAGE`，并设置该镜像实际的非 root UID:GID `REPOGUARD_EGRESS_PROXY_UID_GID`，并核对 `deploy/egress/squid.conf` 中的域名；TLS 通过 CONNECT 端到端校验，MySQL / RabbitMQ 继续走内部网络。该模式只支持允许域名的公共 HTTPS 443；自定义域名须同时更新应用和网关策略，私网 HTTP 服务不自动获得出口许可。`internal` 网络的隔离语义见 [Docker 网络文档](https://docs.docker.com/reference/compose-file/networks/#internal)，网关规则见 [Squid ACL](https://www.squid-cache.org/Doc/config/acl/)。

Kubernetes 可渲染 `deploy/kubernetes/egress-proxy` 的 Kustomize 配置；先在 `egress` 命名空间配置受控网关服务，并给命名空间和网关 Pod 都设置 `networking.repoguard.io/egress-gateway=true`。补丁替换原有公网 HTTPS 许可，保留 DNS / MySQL / RabbitMQ，不单独叠加另一个许可策略。使用支持 NetworkPolicy 的 CNI，并检查其他策略是否额外放行；规则为累加语义。[Kubernetes 网络策略](https://kubernetes.io/docs/concepts/services-networking/network-policies/)。

启用前须在隔离环境验证配置渲染、允许域名、未授权公网/私网、混合 DNS 地址、解析变化、代理不可用及禁止直连绕过。把配置解析或应用级测试单独作为部署证据；网络层有效性需要真实容器或 CNI 验收。切换现有线上网络前保留原配置及维护窗口，停止发送 Worker 后切换；回退先停止发送，再恢复原编排及代理设置。

### 发布审计导出

发布中心提供 CSV 和 JSON 导出，每次最多 1000 条。CSV 使用带 BOM 的 UTF-8 编码，面向电子表格查看：字段始终加双引号并转义内嵌引号，控制字符转为空格，可能触发公式的前缀（含全角形式及前导空白）在引号内增加制表符。此策略针对 Excel 查看场景，不保证其他软件或重新保存后的解释行为；程序导入应使用保留原始值的 JSON。导出不会改写原始审计或事件哈希，文件内容摘要按实际导出内容计算。

## 本地日志观测

本地可以使用 Loki、Alloy 和 Grafana 查看 RepoGuard 日志。管理员密码只在当前 Shell 中临时设置，不要写入 README 或仓库文件：

```bash
export DOCKER_SOCKET_GID="$(stat -c '%g' /var/run/docker.sock)"
read -r -s GRAFANA_ADMIN_PASSWORD
export GRAFANA_ADMIN_PASSWORD
docker compose -f docker-compose.observability.yml up -d
```

Grafana 地址：

```text
http://localhost:3000
```

默认账号：`admin`

如果后端通过 Maven 或 IDE 本地启动，可将日志写入仓库根目录的 `logs/backend`：

```powershell
cd repoguard-backend
$env:REPOGUARD_LOG_PATH = "../logs/backend"
.\mvnw.cmd spring-boot:run
```

## 镜像发布与回滚

发布前执行 `python3 -I -B .github/checks/operations_preflight.py host-status.json evidence.json manifest.json`。默认仅模拟，SIMULATION_ONLY 不代表已验签。加 `--verify` 才调用 gh 验证来源工作流、提交和运行批次，成功返回 READY。任何阻塞返回 2，不连接生产、不改变原部署门槛。预检针对同版本数据库，升级迁移需另行复核。内存预警线取 512 MiB，磁盘沿用 8 GiB。实测证据由操作人从可信运行汇总，工具无法证明手填数据真实性。

发布后使用 `python3 -I -B .github/checks/operations_acceptance.py host-status.json evidence.json manifest.json quality.json` 统一验收。quality.json 取自本版观察器标准输出，需含 observedSlot、当前版本和 1、6、24 小时完整报告。向下方预检证据追加 services 对象，使用同次只读核查的 repoguard-backend、repoguard-backend-worker、repoguard-frontend 三个容器名为键，值为 `healthy <完整提交>`。每次使用新鲜证据，不能用目标版本替代实测版本。

默认离线且不认定签名有效。显式加 `--verify` 才通过 GitHub CLI 验证清单，仍需自行保证主机和运行记录来源可信。退出码 0 READY 表示全部通过，1 WARNING 表示指标退化待人工复核，2 BLOCKED 表示存在硬性阻断，3 INSUFFICIENT_EVIDENCE 表示缺证、未验签或观察期未满。发生多个问题时阻断优先，其次是证据不足。仅输出报告，不会审批、部署或回退。

证据 JSON 示例（替换 Unix 秒、备份恢复状态、Docker 状态、各挂载点最小剩余字节、当前与演练数据库版本、发布编号及版本信息）：

```json
{"observedAt":0,"backup":"READY","restoreVerified":true,"dockerReady":true,"minimumAvailableBytes":8589934592,"schema":112,"rehearsedSchema":112,"runId":1,"mainSha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","version":"v1"}
```

用 `python3 -I -B scripts/compare-release-observations.py before.json after.json evidence.json` 离线比较两个主机 status 快照。每个文件最多 4 MiB。选择等长、完整且导出时最新时段已采样的窗口，避开切换时段。两侧按同一租户、仓库与筛选条件导出全部终态任务，每侧至少 20 次成功，最多 10000 条。证据文件结构如下，示例只列一条任务，使用时需补齐。

```json
{
  "hours": 1,
  "cutoverSlot": 6000012,
  "before": {
    "scope": "sample-a", "revision": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "startSlot": 6000000,
    "reviews": [{"id": "task-001", "slot": 6000001, "success": true, "durationMs": 35000}]
  },
  "after": {
    "scope": "sample-a", "revision": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "startSlot": 6000013,
    "reviews": [{"id": "task-002", "slot": 6000015, "success": true, "durationMs": 32000}]
  }
}
```

`hours` 可选 1、6、24，`startSlot` 取快照对应窗口的同名字段。切换和任务完成时间均取 Unix 秒除以 300 后向下取整。使用跨窗口唯一的匿名任务编号，版本和范围由导出方提供，工具无法独立验证。输出各指标前后值与差值，百分比的差值为百分点。网关或成功审查 P95 上升至少 20%、最低可用内存下降至少 20%、CPU 峰值上升至少 10 个百分点、任一服务探测或审查失败率上升时返回 1。无提示返回 0，缺测、未知状态或证据不合格返回 2。仅供人工复核，流量结构变化也可能影响结果，不触发回退。

可选的发布观察器使用 scripts/release-observer.py 和 config/systemd/repoguard-release-observer.{timer,service}。默认关闭，安装需独立授权。要求已有五分钟主机采样、同目录的 host-observation.py 与 compare-release-observations.py、Docker 及本机 MySQL 客户端。由管理员为 mysql 的 repoguard-observer 登录路径配置仅能读取 repoguard.review_task 必要列的本地账号，时间按北京时间解释。在仅 root 可写的 /etc/repoguard/release-observer.env 设置 REVIEW_SCOPE=租户数字编号/组织/仓库。单机仅观察一个范围，范围改变时拒绝混用历史。

观察器在每轮主机采样两分钟后读取 API、Worker 和前端容器提交标签，将最新 601 个时段保存在 .deploy-state/release-observer.json。发现版本切换后避开过渡时段，在 1、6、24 小时窗口闭合后查询窗口内开始且完成的任务，排除已被取代和未开始任务。仅保留汇总，不保存任务编号或凭据。任一窗口证据不足标为 INSUFFICIENT_EVIDENCE，退化标为 REVIEW_ROLLBACK，提醒人工核查，不自动回退。切换前需预留相同长度的观察期，连续发布会重置观察。定时器不会因合并自动安装。

手动部署完成服务切换后，工作流再次检查备份恢复版本、API、Worker 和前端的健康及镜像提交，并从运行器访问公网首页、存活和就绪接口。摘要显示切换前后的可用磁盘和内存。数据库沿用部署脚本的 Flyway 最低版本检查。若失败出现在 Post-cutover checks 之后，新版本可能已上线，需人工核对线上版本和异常项，不会自动重试或回退。

按完成时间单独统计跨窗口任务的数量、失败数及最长耗时，不混入发布前后延迟样本。查询连接失败或超时仍保存主机采样，在接下来的两个采样周期最多补查两次。缺测、混版、样本不足或查询超限均保留原因，不补造数据。history 只保留最近十次切换的汇总，warnings 标出需要人工核对的退化指标。

普通 PR 只进入 `Pull Request Quality` CI 主链路；应用镜像发布仅由 `main`/`master`、`v*` 标签或手动 `Release Images` 触发，`PRAgent-test` 推送不会发布镜像。生产部署默认关闭，不会因构建或测试自动连接服务器；需要时由维护者在 GitHub Actions 中手动启用，并在受保护环境配置凭据。各维护工作流的手动/定时入口和调用关系见 `.github/workflow-catalog.txt`。

手动启用部署时应遵循以下边界：

1. 使用已通过质量门禁并附可信发布清单的镜像，生产按目标仓库 `@sha256` 部署。
2. 服务器、镜像仓库、SSH 和备份凭据只从受保护的 Secret/Environment 读取。
3. 主机密钥必须离线核验并启用严格校验，禁止运行时自动信任未知主机。
4. 回滚只选择已验证的旧镜像，不删除数据库或消息队列数据卷。
5. 任一凭据、镜像或健康检查缺失时立即停止，保持 fail-closed。

构建成功后保存签名的源发布清单，绑定 Git SHA、Release Images 的 run/attempt、源镜像 digest、平台镜像 ID、扫描/SBOM 结果和 schema 要求。普通手动发布优先复用同一 SHA 的已验证构建；`release_run_id` 可明确指定源构建。复用前校验 GitHub artifact attestations 的仓库、工作流、Git SHA、ref 和运行身份。

受信分支及版本标签的源发布在隔离环境中按签名清单的后端摘要验证增量策略、API、Worker、MySQL、RabbitMQ 和消费者启停。验证通过后才可进入手动生产审核，部署前重新验签并比对清单的 SHA-256。已批准的历史回退沿用原有目标清单校验，避免要求旧镜像支持新探针。Repository Governance 的 `released_image_probe` 复测最近一次成功的 main 推送发布。

推广到 ACR 后重新读取目标 digest 并核对平台镜像 ID；源、目标 manifest digest 可以不同。受保护的生产环境批准后保存签名的目标清单。手动回滚需同时指定 `deploy_existing_tag` 和该版本成功部署的 `release_run_id`，按清单中的目标 digest 拉取；标签被改写不会改变选定镜像。缺少可信清单、过期制品或未成功的源运行会拒绝部署。GitHub 清单制品保留90天，长期留存应保存签名清单及其验证材料。

部署主机需提供 Python 3 标准库运行环境。`deploy-prod.sh` 在拉取前验证清单 SHA256、批准运行及目标仓库，拉取后核对预期 SHA/版本/镜像 ID，启动后验证 Compose MySQL 的 Flyway schema。API 仍先执行迁移，Worker 后启动；自动故障回滚保留已运行镜像的不可变 ID。应用回滚不会撤销数据库迁移，涉及不兼容数据变更时需独立恢复方案。

首次采用清单发布时，应先记录当前运行版本、镜像 ID 和配置备份，并验证旧应用对扩展后 schema 的兼容性。首次部署失败可尝试自动恢复先前运行镜像；成功部署后，尚无批准清单的历史版本不能通过 `deploy_existing_tag` 手动回滚，需要另行审阅的恢复方案。普通分支的手动构建仍执行质量与镜像扫描，但仅 main/master 和版本标签生成可复用的可信源清单。

本项目按个人项目范围维护，不做生产环境验收；生产工作流保持默认关闭，代码和 CI 门禁不构成线上部署证明。

### 可选 Loki 安全候选交付

`Production Observability Image Security` 默认只验证镜像与配置。手动设置 `build_loki_candidate=true` 可从固定官方源码和修复依赖构建候选，要求 HIGH/CRITICAL 为零，并验证现有配置，以及384MiB/0.50CPU下运行指标规则的实际加载、持久日志升级和回退。设置 `archive_loki_candidate=true` 还会保存同一受检镜像，由独立 runner 核对归档校验和、镜像 ID、SBOM 和持久化证据后实际加载，归档与证据保留7天。

只有在 `main` 手动设置 `publish_loki_candidate=true` 才会发布候选源镜像；该选项包含前述全部验证。发布作业加载经过验证的原镜像归档，不重新构建，再按不可变 digest 回读并核对镜像 ID，生成镜像来源证明、SBOM 证明及签名的 `loki-source-manifest`，清单保留90天。PR、push 和其他分支不能发布；该工作流不连接生产或修改 Compose 中的镜像。

发布前使用正式客户端 `python3 scripts/loki-release.py fetch --repository <owner/repo> --source-sha <main-sha> --run-id <source-run-id> --output <new-directory>` 下载源清单，并独立核验清单、镜像来源和 CycloneDX SBOM 签名。客户端要求手动 main 来源、全部源门禁成功、精确工作流/SHA/run/attempt及托管 runner，输出目录必须不存在，保留验签原件供发布审批。

在目标机执行该工具的 `preflight` 子命令时，显式提供上述源身份、清单路径、清单 SHA256 和 run attempt。只读预检核对当前 Loki/Alloy、实际 Compose 文件、数据卷、运行规则、资源上限及备份密钥权限。`verify_loki_recovery=true` 可手动运行托管隔离恢复门禁，实际验证加密卷快照、原卷保留、日志和真实 Alloy 游标的升级/回退；此门禁不连接生产。

已经运行 Loki 3.7.8 与 Alloy 的目标机使用 `Production Loki Security Release`，默认动作是只读 `preflight`。显式提供受检源的完整 SHA 和运行编号；工作流独立验签后按当前漏洞库执行零 HIGH/CRITICAL 扫描。`upgrade` 和 `rollback` 仅允许 main、受保护 production 环境及对应的 `UPGRADE_LOKI_SECURITY` / `ROLLBACK_LOKI_SECURITY` 确认口令；回退还需提供原生产 release ID。

升级流程持有现有部署锁，短暂停止 Alloy/Loki，以既有 root0600 密码文件生成一致的加密快照，在新卷恢复并逐文件校验，再隔离验证历史心跳日志和运行规则。切换只更改 Loki 镜像和两份活跃数据卷引用，保留原卷、快照及既有资源限制。失败时以旧二进制和恢复后的活跃卷、游标回退，保留候选运行期间已接收的日志。生产结果保留源身份和实际 Compose 覆盖文件路径并签名；后续 Compose 运维须保留该覆盖文件，当前文件列表也可从容器标签读取。升级和回退不会清理原卷或备份。

Loki 生产升级复用应用发布使用的生产镜像仓库和凭据。托管 runner 取得受检 GHCR 镜像后，通过有尺寸上限、逐块及整体摘要校验的 SSH 传输发送到目标机，再镜像到现有生产仓库。生产目标清单单独签署，要求目标与源的配置 digest 相同，并绑定 main 提交、工作流及运行编号；不同仓库的清单 digest 可以不同。服务器准备镜像时只访问生产仓库，拉取和身份核验分别记录阶段及超时，均在停止服务之前完成。

原始签名来源、生产目标清单和实际生产结果分别保留核验。后续只读预检从当前 Compose 覆盖文件对应的 root0600 日志恢复目标映射并校验身份；回退沿用原运行的可信目标记录，不重新镜像。每次传输仅创建本运行自有的临时目录，失败时保留分块及校验资料，不清理旧镜像、原卷或备份。


使用候选前先下载该运行的源清单，并使用 `gh attestation verify` 绑定预期仓库、`.github/workflows/production-observability-security.yml`、精确源码 SHA、`refs/heads/main` 和托管 runner，另外核对证明中的 run/attempt；不能仅凭标签或任务成功采用镜像。生产切换仍需单独备份 Loki 数据、检查配置和资源、准备批准的原 digest 及回退步骤，再按签名清单中的镜像 digest 操作。

### GitHub 发布维护窗口

需要限制 GitHub 回写的升级，应先单独安装并验证支持维护门禁的 Caddyfile，再开启发布窗口；安装边缘配置本身也属于需审批的生产变更。门禁使用现有 Caddy `/data` 持久卷中的 `/data/repoguard-maintenance/publication-blocked` 标记，默认不存在，不改变正常路由。标记存在时，HTTP/HTTPS 的 GitHub 评论发布及核验/关闭 POST 返回带 `Retry-After: 60` 的503；GET、健康检查和其他写入不受此门禁影响。标记只供运维控制，不对外提供开关接口。HTTP跳转由既有显式canonical规则处理，自动证书管理保持启用。

在部署根目录、确认获批后启用；与部署共用锁，避免切换过程中被提前解除：

```sh
flock -n .deploy.lock docker exec repoguard-caddy sh -ec \
  'umask 077; mkdir -p /data/repoguard-maintenance; : > /data/repoguard-maintenance/publication-blocked'
```

该门禁不会终止在途请求，也不会阻止 Worker 恢复已有发布批次。发布前另行核验并排空在途/恢复批次；未排空则停止切换。不得直接请求真实发布接口来测试门禁，可用无凭据的无效任务路径 `/api/v1/reviews/0/github-comments` 检查503及 `X-RepoGuard-Publication-Maintenance: true`。

需要保持维护状态的 `Release Images` 必须显式设置 `publication_maintenance_required=true`。部署脚本只验证已开启的门禁，不自动开启或解除：服务改变前核对实际503、持久卷及候选 Compose 的卷身份，代理重建和最终后检再次核验；应用失败回退保留候选的维护 Caddyfile，避免恢复旧边缘配置导致入口重开。重建后不能确认门禁时停止 Caddy并报告失败。该模式依赖同一 Caddy 数据卷，不要在维护窗口改名、替换或删除此卷。

整条部署已成功、独立后检完成且兼容回退基线明确后，才按批准的操作解除：

```sh
flock -n .deploy.lock docker exec repoguard-caddy sh -ec \
  'rm -f /data/repoguard-maintenance/publication-blocked'
```

解除不需要重建代理。失败时保持标记；仅恢复健康不能证明旧应用理解新的发布状态，兼容性不明时不得开放发布者。

## API 入口

主要后端接口前缀为 `/api/v1`：

- `/api/v1/auth/**`：注册、登录、刷新、当前用户、登出。
- `/api/v1/dashboard/**`：总览统计、趋势、风险分布、通知摘要。
- `/api/v1/reviews/**`：审查任务列表、详情、手动触发、重试、评论预览与回写。
- `/api/v1/github/webhooks`：GitHub `pull_request` 自动触发审查，`check_run.rerequested` 支持页面重新运行。
- `/api/v1/config/**`：系统设置、集成配置、连接测试和密钥重加密。
- `/api/v1/message-queue/**`：RabbitMQ 健康、异常任务和重新入队。
- `/api/v1/users/**`：用户管理。
- `/actuator/health`、`/actuator/info`、`/actuator/metrics`：健康检查和指标。

API 响应通常使用统一 `ApiResponse` 包装。业务错误优先使用稳定 `ErrorCode`。

评论回写历史保留原 `/reviews/{id}/github-comments/publications` 完整内嵌明细契约。新界面使用 `/publications/batches` 获取摘要及 `itemsTotal/hasMore`，展开后通过 `/publications/{batchId}/items?afterId=0&pageSize=20` 按游标加载；明细每页最多100条。先发布包含新接口及覆盖索引迁移的后端，再发布前端。

## LLM 费用估算

新配置的输入、输出单价统一使用人民币（CNY）/百万 tokens；费用上限也使用人民币。
请按实际模型、地域和输入长度核对供应商报价，不要把美元价格直接填入人民币字段。
费用由输入、输出用量乘对应单价估算，不是供应商账单；固定单价不自动适配阶梯、Batch、免费额度或账户折扣。
缓存输入单价可单独配置，留空表示未知，显式 `0` 表示缓存输入免费。兼容 Chat Completions 的 `usage.prompt_tokens_details.cached_tokens` 属于 `prompt_tokens` 的子集，普通输入为总输入减缓存输入；缺失或无效的缓存量保留为未知，按完整输入保守计价。
新调用保存当次单价、计价版本、CNY 币种和估算来源快照；配置变更不会重算历史费用。缓存单价未知时按完整输入保守估算，预算预留不预先假定缓存命中或优惠。
输入、输出单价均为正数且用量拆分完整时才产生可确认的调用估算；未配置、缺失和历史聚合的 0 不代表免费。
失败或取消后，未知用量的调用可能保留保守预算预留，不得将其当作实际扣费。
未配置价格时不能建立有限费用预算的预留，调用会在发送前被拒绝；配置 `0` 仍表示无限月度预算。Token 预留包含序列化请求与输出上限，供应商超出该约定时报量会被完整记账并阻止后续调用。
历史不可变评估报告保留原始金额，不换算、不回填；原来使用其他币种的部署必须先隔离旧统计口径，不能混合汇总。

`REPOGUARD_LLM_MAX_TASK_COST` 设置每个持久化审查任务的累计人民币估算费用上限，默认 `0` 不限制。
例如设置为 `5` 后，同一任务的分片、HTTP 重试、高风险复核及跨月任务重试共用额度；发送前按保守用量预留，失败或未知响应的预留不会因重试清零。
同一任务存在未计价或历史待核对调用时拒绝继续发送；其他任务的历史未知金额不会被伪造为本任务费用。月度限额仍独立生效。
评估和预检中的非持久化任务沿用各自运行级预算。所有发送 API/Worker 必须使用同一配置，不能依赖未升级或不同限额的实例共同保证额度。
DashScope/Qwen 的 `qwen3.7-plus` 及日期快照请求使用 `max_completion_tokens` 限制推理与最终回答总量，并在发送前额外预留官方约定可能偏差的 10 个输出 token；结构化格式降级仍保留该限制。其他模型保留既有输出参数。详见[供应商接口说明](https://help.aliyun.com/en/model-studio/qwen-api-via-openai-chat-completions)。
该限额按配置单价核算，启用前必须核对模型、地域及人民币报价；它不是供应商账单或独立的供应商账户扣费限制。供应商实际用量超出预留约定时仍完整记账并拒绝后续调用。

月度预算按新调用的 UTC 月份核算，每次真实 HTTP 尝试单独预留、结算，任务重试及结果保留期不会清除用量账本。余额包含已结算估算和未确认请求的保守预留。历史回填只将明确 CNY 的费用快照加入人民币余额；币种未知或不同的原始金额保留为对账证据。

启用账本版本前暂停所有发送 Worker，并完成迁移后再一起切换；旧 Worker 无法参与原子预算，不能混版保证有限预算。既有租户在迁移 UTC 月份保留历史核对记录，因为已清理或中断的调用不能由保留任务重建。有限预算在该记录核对完成前拒绝新调用，后续 UTC 月份从完整账本开始核算。

管理员可通过 `GET /api/v1/config/llm-usage/pending?limit=50` 查看当前租户待核对记录（最多 100 条），再使用 `POST /api/v1/config/llm-usage/reconcile` 提交最终证据。接口限 ADMIN / PLATFORM_ADMIN，沿用认证、租户和 CSRF 保护。请求包含 `callKey`、`idempotencyKey`、`accountedTokens`、CNY `accountedCost`、`evidenceReference`、`reason` 和必须为 `true` 的 `finalEvidence`；证据引用只填账单或工单编号，不填凭据或提示词。

记录超过100条时，使用 `GET /api/v1/config/llm-usage/pending/page?limit=50&month=2026-10&status=LEGACY`。`month`（UTC月份，YYYY-MM）、`status`（RESERVED、UNKNOWN、LEGACY）均可省略；LEGACY只返回仍有未知历史或未计价证据的记录。响应包含 `items`、`hasMore`、`nextCursor`，下一页携带该游标和相同筛选条件；更改筛选或租户时重新从首页读取。记录按时间和调用键升序，游标行完成对账或被移除后仍可继续；它不是一致性快照，遍历期间早于当前游标新增的记录需重新查询。原列表接口响应不变，分页不会修改账本或自动释放预留。

同一幂等键和同一证据返回原结果，不重复调整余额；不同证据会拒绝。供应商已确认的结算不可覆盖，一小时内的在途预留不可释放；不确定记录不会自动按时间归零。历史核对记录填写迁移截止点仍未计入账本的差额，不能把整月账单重复加到已回填用量上。操作人、原始证据、差额和原因保存在追加审计中，原定价快照不变。

## 运行指标与容量管理

API 每60秒读取待核对调用的聚合数量和最早时间，数据库查询超时为3秒。指标不包含租户、调用键、模型或提示词标签；查询失败保留上次证据，并更新失败计数，`snapshot.last.success` 用于判断新鲜度。可以用 `repoguard.observability.llm-usage-metrics-enabled=false` 关闭聚合采集。Worker另记录消息 `queuedAt` 到消费开始的等待时间；缺失时间不计样本，未来时间按零等待计。现有任务耗时、失败、外部重试、缓存和 JVM 指标继续复用。

运行面板复用已有 Loki、Alloy 和 Grafana。在观测栈现有 Compose 文件后叠加 `config/observability/docker-compose.runtime-metrics.yml`；应用每60秒输出固定目录的数值快照，Worker只读取进程内指标，账本查询仍只在API进行。数值包含角色和固定维度，不包含租户、任务、模型、仓库、提示词或凭据。无需新增容器、端口、指标网桥或远端写入凭据，沿用现有168小时日志保留规则和观测栈资源限制。已有远端Prometheus导出配置仍可按原说明单独使用。

Grafana继续通过已有SSH入口访问。`RepoGuard Runtime Baseline` 显示API/Worker心跳、账本数量与年龄、预算拒绝、消息等待、任务耗时/失败、重试、整体缓存命中率及堆内存。Loki的只读本地规则由运维维护，Grafana显示正常、pending和firing状态；`alertmanager_url`为空，不配置外部接收器。规则覆盖心跳缺失、账本快照过期、长期未知用量、持续预算拒绝和足够样本的队列等待。心跳缺失也可能来自采集链路中断，需结合服务健康判断。历史LEGACY记录单独展示；无业务活动时等待、耗时及缓存面板可能没有样本。先积累可比基线再判断收益。移除该覆盖文件即可停止新增规则，保留现有日志数据卷。

磁盘维护使用 `python3 scripts/prune-prod-images.py --root /opt/repoguard` 先输出只读清理计划。仅候选已标记main版本、具有完整提交身份且全部引用属于清单中RepoGuard仓库的镜像；默认至少14天，保留最近3个提交、所有运行/停止容器引用和全部本地发布清单，每批最多20个。计划中的未压缩大小只是上界，不等于可释放的实际磁盘空间。

确认计划后，通过 `--apply-plan <计划文件> --expected-sha256 <已核验的计划SHA256>` 执行。执行前须逐项验证不可变镜像仍可从仓库取得；无法验证时，先保存加密归档到独立位置，并验证解密、压缩校验和和镜像清单。工具不会自行检查远端仓库或生成归档。计划30分钟内有效，执行前重新比对完整范围，每项删除前再次校验保护，持有与默认部署流程相同的 `.deploy.lock`，从不强制删除。自定义部署锁的环境应先统一锁路径。该工具不删除容器、数据卷、备份、构建缓存或其他项目镜像；保留无标签和身份不完整镜像供人工核查。执行后检查实际磁盘及服务健康，不依赖Docker共享层的reclaimable估算。

宿主机自动容量管理由 `scripts/disk-maintenance.py` 提供。发布流程在镜像分片传输前和 Compose 拉取前检查部署目录、Docker、containerd 及临时目录所在文件系统；任一可用空间低于8 GiB时，仅在策略明确启用后尝试一次受限清理，仍不足则拒绝新发布，保留当前运行服务。自定义部署锁必须先统一到部署根目录的 `.deploy.lock`。

部署通过版本、schema及健康检查后记录配对的前后端成功版本，只保留最近三个成功记录。首次采用时不凭镜像时间或历史清单推断部署成功；累计三个不同的成功发布版本前不会自动删除应用镜像。历史发布清单继续保留，自动策略不会让每份历史清单永久保护本地镜像；已有人工审核工具仍保持保护全部清单的原行为。需要长期留在本机的版本以完整提交SHA加入 `pinnedRevisions`。

启用前把 `config/disk-maintenance-policy.example.json` 复制到部署目录 `.deploy-state/disk-maintenance-policy.json`，保持root所有、0600权限，先维持 `enabled=false` 并检查 `python3 scripts/disk-maintenance.py --root /opt/repoguard plan` 的输出。自动回收仅候选超过7天、身份完整且全部引用属于本项目仓库的main镜像，每次最多20个，保护所有运行/停止容器引用、最近三个成功发布版本和固定提交。每个候选需有不可变仓库引用且远端清单检查通过；网络失败、无法从仓库恢复或仅有可变标签的镜像保留供人工核查。删除不使用force，并保留无标签父镜像。`pruneBuildCache=true` 单独允许回收超过168小时未使用的Docker构建缓存，保留1GB缓存预算；构建缓存属于宿主机共享资源，此项也需审批。

检查计划、固定回滚范围并批准后，才能把策略的 `enabled` 改为 `true`，安装并启用 `config/systemd/repoguard-disk-cleanup.service` 和同名timer。每天北京时间03:30加最多5分钟随机延迟执行，错过后补执行一次；与部署共用锁，锁冲突时本次失败并保留镜像，下一次再试。发布后的清理失败只报告维护失败，不回滚健康的应用。该流程不删除容器、数据卷、业务数据或备份。关闭策略并停用timer即可停止新增清理；已删除镜像需要从仓库重新拉取。

磁盘采样另由 `repoguard-disk-check.service/timer` 每分钟执行。安装前创建root所有、0755的 `/opt/repoguard/disk-status`，日志保留最多3份、每份约1MiB；采样只包含文件系统路径、数值与级别。审批后在观测栈现有文件列表末尾叠加 `config/observability/docker-compose.host-disk.yml`，该覆盖文件明确使用 `/etc/alloy` 目录加载两个采集配置，并沿用现有Loki和本地ruler；同时把 `config/observability/host-disk-rules/repoguard-host-disk.yml` 安装到活动规则目录的 `fake/repoguard-host-disk.yml`，默认规则目录不预装该文件。磁盘规则覆盖80%或可用低于10 GiB的持续10分钟预警、90%或低于5 GiB的持续5分钟紧急告警，以及采样中断告警。`check` 不会发送外部通知；现有ruler的外部接收器为空时仅显示规则状态，通知目标必须另行配置、验证和授权，不能把规则存在当作通知已送达。回退时停止两个timer，移除宿主机磁盘覆盖文件及对应规则，保留原有观测栈覆盖文件、日志和数据卷。

钉钉磁盘告警由可选的 `scripts/disk-notify.py` 转发现有Loki规则状态，无需额外容器。把 `config/disk-notification.example.json` 复制为 `/opt/repoguard/.deploy-state/disk-notification.json`，由root所有并设为0600，填入已授权复用的机器人Webhook及签名密钥，确认后设置 `enabled=true`；真实地址和密钥不能进入Git。配置保留来源绑定ID，后续在审查通知中更换机器人或轮换签名密钥时，应同步此私密配置。运行 `python3 scripts/disk-notify.py --root /opt/repoguard` 只预演，`--apply --test` 向配置的机器人发送明确标注的通道测试。验证接收后安装 `config/systemd/repoguard-disk-notify.service/timer` 并启用timer，每分钟检查磁盘规则。只发送已达到持续时间的firing告警、状态变化和恢复通知；相同预警最多每4小时提醒一次，紧急告警最多每小时提醒一次，同一磁盘的紧急告警抑制重复预警。Loki不可达或规则异常时任务失败，不把查询失败当作恢复；投递失败保留上次状态，后续轮询重试。可用 `systemctl status repoguard-disk-notify.service` 查看结果，停用timer并关闭私密配置即可停止外发。

## 指定样本诊断

在质量评估工作台分别导出两个模型的 JSON 聚合报告，展开“离线对比两个模型”，同时选择两份文件（每份最多 1 MiB）。文件只在浏览器内解析，点击“清除”移除结果。请使用来源可信、授权有效的脱敏报告，离线状态无法查询后续撤权。两份报告须使用相同数据集、版本、样本指纹、样本数、预期发现数和评估状态。准确率按 1 −（误报样本数 + 漏报样本数）/ 样本数计算。累计耗时为各样本耗时之和，费用为原报告估算值。对比前请核实版本和价格口径，结果不参与发布审批。

在质量评估工作台开启“指定样本诊断”，输入受控数据集中的样本 ID（逗号或换行分隔），再设置并发、token、人民币估算费用和时长预算。接口沿用评估运行请求，传入非空 `sampleIds` 数组开启诊断；省略该字段仍执行正式评估。样本 ID 去重后最多 100 个，必须属于当前已授权数据集，不接受文件路径。

诊断只调度选中的样本。结果展示逐样本状态、失败分类和已记录用量，失败或取消不计入成功数；运行结束不代表每条样本都成功。诊断不生成质量报告，不能用于模型晋升。未知费用显示未计价，运行合计可能包含中断请求的保守预算预留，不能当作供应商账单。

运行 ID 可用于重新查询或取消；重启后保留已落库摘要，超过原执行期限的中断运行标记失败，不自动重放付费请求。关闭诊断入口或回退应用时保留新增的可空字段，不回填历史报告、不删除已发布迁移。

反馈与评估运行的载荷保留：

- 管理员可先调用 `GET /api/v1/config/data-retention/payload-preview` 查看当前租户候选数量、最老时间和载荷字节上界；预览不执行清理。
- `REPOGUARD_FEEDBACK_PAYLOAD_PURGE_ENABLED`、`REPOGUARD_EVALUATION_RUN_PAYLOAD_PURGE_ENABLED` 默认均为 `false`；对应 `*_PAYLOAD_RETENTION_DAYS` 默认90天，最少30天。启用前应审阅预览范围，保存备份并验证隔离恢复。
- 清理只处理过期终态载荷：反馈的备注/操作者和未引用报告的评估运行目录/操作者/逐样本诊断。`retention_protected=true` 的记录、运行中的任务、可重试 FAILED 反馈、报告引用及关联抑制审计范围均排除。
- delivery/comment/run_key、终态、汇总及诊断样本选择保留为持久去重凭据，不删除整行。清理后旧事件和旧运行键仍返回已有结果，不重新发布或调用模型；清理不会减少去重行数。
- 清理复用租户定时任务租约、短批事务及审计；每批最多配置的 batch-size，每轮最多 max-batches-per-run。关闭开关即停止新增清理，已清理载荷只能从备份恢复，应用回退不能恢复载荷。

## GitHub 评论反馈

在现有 Webhook 上订阅 `pull_request_review_comment`，配置签名和明确的仓库白名单，并在 API/Worker 同时设置 `REPOGUARD_GITHUB_FEEDBACK_ENABLED=true`。默认关闭；签名关闭或白名单为空时保持不可用。集成凭据需要能读取 PR 评论和仓库成员权限。

第一版仅处理已发布行评论下的新回复：`/repoguard false-positive 原因`、`/repoguard ignore 原因`。不处理普通讨论、编辑事件、机器人、PR 总结评论或修复命令。后台读取 GitHub 核验写权限、原评论与当前 head，再校验当前 attempt；过期、重复或已有更新反馈的事件会被忽略。误报复用现有抑制提案流程，不自动激活。

V112 为新建的误报抑制提案记录来源发现。管理台与 GitHub 共用同一事务流程，重复标记误报只更新反馈，改判时仅撤回本租户该发现仍待批准的关联提案并写入审计。人工创建的提案、历史未关联数据和已批准规则由管理员单独复核。未知规则、含通配符或不安全的路径只记录反馈。升级前应评估新增索引的耗时与空间，旧版应用可保留新增的可空列。

集成配置页可查看最近反馈处理状态并重试失败事件。每轮最多处理 10 条，失败间隔 60 秒、最多 5 次；成功事件不能重放。关闭开关即停止接收和处理，历史诊断仍可读。新增表只保存命令元数据、脱敏原因与正文指纹，不保存原始 Webhook 或 GitHub 响应；本功能不向 GitHub 自动回复。

## CI SARIF 接入向导

管理员可在当前任务详情打开“接入 CI 扫描结果”，查看仓库、PR、当前 attempt、绑定 commit 和最近 20 条成功上传记录。记录限定当前 attempt 与 commit，显示实际导入批次是否已被替换；失败请求需查看 CI 的 HTTP 响应。

沿用已有 CodeQL 或 Semgrep 扫描，将单个 run 的 SARIF 2.1.0 JSON 保存为 `codeql.sarif` 或 `semgrep.sarif`，再复制 GitHub Actions、GitLab CI 或通用 Shell 上传片段。运行环境需要 Python 3、Git、对应 PR head commit 和访问 RepoGuard 的网络权限。JSON 上限为 2,000,000 字节；片段从报告读取扫描器名称/版本，并拒绝 HTTP 重定向。

SARIF 导出包含当前审查的 findings，按扫描器名称与版本分组。默认最多 10,000 条 finding、8 MiB UTF-8 SARIF 文档，超过任一上限会返回明确错误，结果不会被截断。查询前也会检查待加载的消息、路径和规则标识文本总字节数，使用同一字节上限。可通过 `REPOGUARD_SARIF_EXPORT_MAX_FINDINGS`（1 至 100,000）和 `REPOGUARD_SARIF_EXPORT_MAX_DOCUMENT_BYTES`（1,024 至 33,554,432）调整；API 响应封装不计入文档字节预算。小规格实例建议保持默认或降低上限。

每次导入最多 20 个 run、5,000 个 result。普通导入与 CI 上传都会在解析完成后重新核对任务、attempt 和 commit；准备期间任务被重试时返回冲突，需要重新获取绑定。报告批次、finding、旧批次替代状态及 CI 上传记录在同一事务中提交，任一步写入失败都会整体回滚。

第一版用于手动接入验收：报告生成后获取 10 分钟短期凭证，再启动读取已有报告的上传作业，或下载报告后运行通用片段。凭证通过 `REPOGUARD_CI_CREDENTIAL` secret 注入，上传后删除临时 secret；不可作为长期定时任务凭证。真实凭证不会进入片段、页面正文或浏览器存储，复制、关闭向导、刷新绑定或过期后清除页面持有的值。重试相同报告时保持 `SARIF_SCAN_RUN` 不变；任务重试或 commit 更新后需要重新获取绑定与凭证。

企业版人工分派及机器人分派仅接受当前租户内启用的审查成员（ADMIN、PLATFORM_ADMIN、TENANT_ADMIN 或 REVIEWER 成员角色）。停用账号、失效租户、非成员及只读/规则管理成员不能接收分派；用户名采用系统记录中的规范名称。清空分派不要求原接收者仍有效，便于回收失效成员的任务。

企业版人工复核超时后，升级扫描只选择仍待复核、未到升级上限且已过冷却期的任务。升级间隔默认 30 分钟，可通过 `REPOGUARD_HUMAN_REVIEW_ESCALATION_INTERVAL_MINUTES`（1 至 10,080）调整；升级上限仍默认为 3。扫描周期与业务升级间隔独立，重新分派、完成复核或状态变化后，旧候选不会触发升级。

企业版通知按超时复核、执行失败、高风险和 LLM 降级分别查询待处理候选，较早任务不会因新增普通任务而消失。超时任务按 SLA 顺序优先显示，系统配置提醒保留展示位置，其余类型轮流补齐；同一任务只显示优先级最高的一条提醒。复核已完成、已被替代或已重试的任务按当前状态退出对应待处理类别；标记已读只改变阅读状态。通知最多展示 12 条，`total` 表示本次展示条数，完整任务和待复核列表可从通知底部进入。

企业日报/周报在当前租户内一次聚合最近1/7天的任务，时间范围包含 `from`、不包含 `to`。完成数包括 `COMPLETED` 和 `APPROVED`；高风险数包括 `HIGH` 和 `CRITICAL`；待人工复核且 SLA 截止时间不晚于同一 `to` 的任务计入超时。空范围返回0，报表不加载完整任务实体。个人版仍受原有企业版条件开关保护。

当前 Schema 期望版本为 V110。V110 为新审查尝试保存可空的 Worker 提交号，历史记录保留未知值。V103保留评论历史游标索引、可空用量费用快照和默认关闭的载荷清理；V105新增持久月度账本及历史核对记录，V106新增独立安全撤销；V107新增可空的结构化失败快照，新失败使用结构化分类，历史任务继续兼容读取，不回填历史分类。V108增加旧时间线失败事件索引，V109增加任务与发现指纹的历史比较索引；两者保留原字段、原索引与旧写入兼容。API迁移所有者完成升级后再启动非迁移角色，按上述账本说明保留未知历史证据；迁移不重算历史费用，不删除历史记录。

## 审查对比与语义上下文运行边界

审查对比 GET 只读取和计算，不物化比较状态；GitHub 回写门禁显式物化当前 attempt，并在任务行锁和比较版本条件下更新。浏览旧 attempt 不覆盖当前结果。默认基线直接查询前一次成功 attempt，不受最近100次记录限制。查询只加载两个目标 attempt，以及候选指纹匹配的更早记录；位置无关匹配在本次计算内预先建立索引。每个目标 attempt 超过5000条发现时明确拒绝昂贵比较。未建立指纹的旧历史最多兼容计算200条，超出时返回 `LEGACY_HISTORY_NOT_INDEXED` 与不可比较结果，避免把不完整历史描述为新问题或已修复。历史记录不由 GET 回填。

仓库语义上下文先解析参考分支的 commit SHA，再用相同 SHA 获取树和文件。报告摘要保存分支与 commit；分支推进后不复用旧快照。缓存隔离当前租户、集成、凭据摘要、仓库、commit、规范化符号、变更路径和选择策略，键和指标不保存原始凭据。即使缓存命中，也重新执行集成授权与 GitHub 元数据/commit 查询；瞬时内容失败不保留成功缓存的完整TTL。

`repoguard.review.llm-context.semantic-index-timeout-ms` 覆盖元数据、commit、树、文件及重试的共同时间预算，默认3000ms。语义文件读取采用单文件与剩余总字节预算的较小值，在读取时截断超大正文；增强失败会明确降级。缓存采用字符串与对象开销的近似权重，预算为原最大条目数乘总内容预算、上限256MiB；估算不是JVM堆实测。Caffeine 的 `repository_semantic` 缓存指标记录命中、加载和淘汰。

租户缓存失效继续由每个副本独立消费，不增加全副本互斥锁。`repoguard.cache.invalidation.scan.duration` 统计跨调度的完整扫描周期，`initialize.duration` 统计初始化时间，`scanned_rows` 区分初始化与轮询，`observed_tenants` 提供本地版本数。上述指标都带 `repoguard.cache.invalidation.` 前缀。一次扫描至少需要 `ceil(租户数/(batch-size*max-batches-per-poll))` 次调度，整批边界可能多一次空页，另计SQL耗时；一次批次耗尽只是容量信号。告警应依据完整周期与业务失效延迟要求制定。

前端性能上报保留 `success`、`failed`，增加 `cancelled`。主动取消仍向调用方传递异常，但单独计数，不触发API耗时阈值告警；请求超时、网络错误和契约错误仍计失败。使用 `repoguard.frontend.api.waterfall.request` 指标时，失败率定义为 `failed/(success+failed)`，取消量单独按 `result=cancelled` 查询。现有Loki仪表盘增加取消总数与失败率面板，统计范围是所选时间内的前端采样批次；旧日志或零分母显示无样本，不补零。查询采用[官方LogQL数值聚合语法](https://grafana.com/docs/loki/latest/query/metric_queries/)。API与渲染相关性只使用最近成功响应，避免取消旧请求后关联错误数据。发布时先升级接收新枚举的后端，再更新前端。

## 开发规范

- 代码和配置中的凭据必须使用占位符；真实密钥、令牌、连接信息和本地日志不得提交。
- 只提交根目录 `README.md` 作为项目说明；其他 Markdown 和测试辅助脚本保持本地忽略。
- 后端代码使用 Maven Wrapper，前端代码使用仓库锁定的 Node.js 版本。
- OpenAPI 契约变更必须同步生成元数据和对应的后端/前端测试。
- 生产部署默认不执行；需要时必须由维护者手动启用并使用受保护凭据。

## License

This project is licensed under the MIT License. See [LICENSE](./LICENSE) for details.

## 人工反馈统计

审查任务页向管理员展示近 30 天最近最多 1000 条反馈的观察统计，按 RULE 与 LLM 分开展示有效、误报、人工确认修复和忽略数量，以及最近 20 条可追溯明细。只纳入当前执行、有效 PR 版本和有确认人的反馈；同一仓库、PR、版本和发现指纹去重，评估及缺少依据的记录排除。界面明确标记排除数量和样本截断，不代表全量统计；单来源不足 30 条显示“数据不足”，不推算质量百分比或节省收益。

## 两期质量报告

在仪表盘的“人工反馈与标注质量对比”中选择本地 JSON 文件。只导入同一租户、相同口径、等长相邻周期的脱敏汇总。每个维度和名称组合只能出现一次，支持 model、repository、rule，最多 500 组、1 MiB。示例数据为虚构数据。

```json
[{
  "dimension": "model",
  "name": "sample",
  "previous": {"findings": 10, "valid": 2, "fixed": 1, "falsePositive": 1, "ignored": 2},
  "current": {"findings": 12, "valid": 3, "fixed": 2, "falsePositive": 1, "ignored": 1, "costYuan": 1.25, "labeled": 10, "missed": 1}
}]
```

每个发现按最后状态互斥计数，findings 含未反馈项。有效发现含 valid 和 fixed，采纳按 fixed 占有效发现的比例估算。仅在有独立人工真值集时同时填写真实问题总数 labeled 与漏报数 missed。费用 costYuan 使用该组完整的人民币成本，多条规则共用一次调用且无法分摊时省略。浏览器不核验数据来源和时间范围，不上传或持久化报告。

## 磁盘增长归因

在 Linux 主机的部署目录执行 `python3 -I -B scripts/disk-maintenance.py attribute`，可选 `--simulate-mib 1024` 模拟部署盘释放空间。默认只读，不删除文件、不发送告警。沿用容量检查的分盘预警，模拟值不会替代实测值。Docker 镜像为整机共享层汇总估值，容器日志为 RepoGuard 容器当前和轮转日志，系统日志取 /var/log，备份取部署目录的 backups，数据库取 MySQL 数据卷。目录使用分配块，可能跨不同文件系统或重叠，禁止直接相加。

获授权后每天同一时段执行 `attribute --save`，在 .deploy-state/disk-attribution.json 按北京时间保留 31 个自然日的每日最后一份汇总。changeBytes 按恰好 7 天、30 天前的快照计算正负变化，缺少快照或探测失败显示 null。扫描有超时，建议避开备份高峰，未加入每分钟定时器。
