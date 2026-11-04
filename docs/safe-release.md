# 完整验收与项目级安全发布

## 为什么不能只看 BUILD SUCCESS

本机缺少 Docker 时，一部分测试会跳过。完整验收必须在 Docker 可用环境执行：

```bash
./scripts/run-maven-verify.sh -Dfincore.test.require-database=true clean verify
java scripts/VerifyTestReports.java
```

第二道门禁检查关键集成套件是否存在，且没有跳过、失败或错误。只跑单元测试可以用于开发反馈，不能据此发布。CI 自动保留 JUnit 报告与本次验证的 JAR。

2026-09-03 的 [CI 证据](https://github.com/soldierking04d/fincore-reliability-lab/actions/runs/33762357631)：92 项执行、0 跳过，包括合约 13 项数据库验收。小规模并发/回滚测试不等于生产吞吐认证。

2026-09-06 的历史公网版本使用提交 `79c3032` 的
[CI 33974519478](https://github.com/soldierking04d/fincore-reliability-lab/actions/runs/33974519478)，
完整执行 152 项测试且无失败、错误或跳过；部署版本和公网验收见
[质量加固版发布验收](release-acceptance-2026-09-06.md)。此前 V7 首次上线记录仍保留在
[第一阶段发布验收](release-acceptance-2026-09-03.md)，但不再代表当前线上代码。

## 前后端版本一致性门禁（2026-11-04 起）

标准生产入口仍是 `scripts/deploy/deploy-tencent-cloud.sh`，它调用已接入强制门禁的 `deploy-app-release.sh`。完整发布必须同时交付同一 GitHub main 提交的后端与网页；没有“后端不变，自动改成页面发布”的降级路径。临时手工复制页面不属于此发布流程，也不能报告为完整发布。

`fincore-ci` 新增 `release-bundle` 工作，等待原有五项检查成功。它下载**同一次 CI**验收的 JAR、JUnit 报告和四份恢复证据，核验归档后从当前提交中的网站源码 ZIP 安装锁定依赖，实际运行网站测试、类型检查、生产构建与静态导出。统一制品名为 `fincore-release-bundle`，包括 JAR、完整网页和资料、Dockerfile、版本凭据，以及覆盖全部输入的 SHA-256 清单。

在已登录 GitHub CLI 的开发机准备发行包，不把登录凭据上传服务器：

```bash
# RUN_ID 是目标 main 的成功 fincore-ci 运行编号；输出必须是尚不存在的新目录。
python3 scripts/deploy/verify-release.py prepare --run RUN_ID --output /绝对路径/新发行目录
```

准备工具保留 GitHub 返回的**原始制品 ZIP**和仅含 artifact ID 的收据，并校验、解压全部内容。将整个目录传到服务器私有目录；保持 CI 输入不变。服务器的部署脚本、`verify-release.py` 与兼容性助手须来自同一经审查提交，之后使用固定入口：

```bash
sudo bash /opt/fincore-reliability-lab/scripts/deploy/deploy-tencent-cloud.sh /绝对路径/新发行目录
```

发布前门禁读取 GitHub 公开 API，核对当前 main、仓库、工作流路径、push/main、完整提交号、成功状态、执行轮次、artifact ID、有效期及官方 ZIP 摘要。它还逐字节校验解压输入、清单覆盖和前后端来源；仅手改 `release.json`、换入旧 JAR、缺失 JS/手册、重用旧 CI 制品都不能通过。网络或证据缺失时退出失败，不启动修改。

镜像从现有精确运行基镜像离线替换 CI JAR，写入 `org.opencontainers.image.revision` 与 `io.fincore.jar.sha256`。实际 Compose 配置来源、持久卷与运行覆盖全部保留，仅持久更新本项目 app 的精确镜像 ID；其他容器不重建。网页按完整资源清单安装，保留历史哈希资源，首页与版本信息最后替换。

发布后门禁同时核对真实容器的项目身份、不可变镜像 ID、提交标签和 `/app/app.jar` 实际 SHA-256，并从 HTTPS 下载首页、全部 JS/CSS/字体/手册及版本凭据，与 CI 字节逐一匹配；收尾再读 GitHub main。全部通过后才写 `DEPLOYED`，回执保存在 `/opt/fincore-backups/<releaseId>/preflight.json` 与 `postflight.json`。如果 main 在发布期间更新，本次不能标成“最新完整发布”。

上线核验失败触发回退原应用、镜像锁和**所有本次覆盖的网页文件**，并删除本次新增文件；数据库不自动恢复。回退状态与备份保留，不把回退也报告为发布成功。旧应用须兼容现有 V8/V9 资金模型，未知兼容性时停止接单。该门禁只做读取，不触发真实钱包、模型调用或资金写场景；健康、资金链路及容量证据仍按各自验收范围记录。

### 页脚运行版本与发布时间

页脚从不可缓存的 `/deployment.json` 读取上线凭据。部署开始先发布 `publishing`；前后端、实际 JAR 与全部 HTTPS 资源通过后验后，才生成 `verified`，并记录真正的发布时间、核验时间和对应 CI 的具体执行轮次。该文件由部署生成，不能混入 CI 静态资源包；失败回退恢复旧应用对应的凭据，旧应用未恢复时保持未核验。

前端自身提交号由 CI 构建环境 `VITE_FINCORE_COMMIT` 写入页面构建。旧浏览器载入的页面不会冒用服务器的新前端版本：不匹配时提示刷新。请求失败、发布中或凭据无效时，不继续显示旧的绿色通过；CI 链接指向已部署制品的确切 run/attempt。发布时间使用服务器上线时刻，展示为北京时间，不使用 CI 构建时间或浏览器打开时间。

## 发行包契约

发行包包含 `app.jar`、`web/index.html` 与对应 `_next` 资源、`Dockerfile.release`、`.dockerignore`、
`release.json` 和覆盖所有输入文件的 `SHA256SUMS`。不得包含私钥、Token、开发缓存或数据库备份。

`release.json` 至少记录 releaseId、backendCommit、frontendCommit、ciUrl、databaseVersion 和
tests 的 total/failed/errors/skipped。后端 JAR 来自该 commit 的成功 CI；前端从已通过测试和生产构建的同一提交导出，不手改压缩脚本。

第二阶段升级到 V8，增加委托预占和成交在途。旧 V7 应用不理解这些资金状态，不能在迁移后盲目回退。
当前发行门禁要求 V8、至少 113 项且无跳过的完整测试，包含真实 Kafka 交割、固定 HTTP 并发、
Broker 暂停故障恢复、数据库还原及 Kafka 持久卷重建套件。四份运行证据缺少任一份也不能发行。
此前 V7 发布记录保留为历史证据。

## 安全部署顺序

1. 检查发行包摘要、完整测试、已有健康状态和项目身份，持有发布锁。
2. 保存数据库备份、首页资源备份、旧应用镜像 ID 和其他容器 ID/启动时间。
3. 使用本机已有运行环境构建精确版本镜像；只替换 FinCore `app`，使用 `--no-deps`、`--no-build`、`--pull never`。
4. Nginx 只重载配置以重新解析应用地址，不重启容器；等待应用健康和 V8 成功。
5. 静态资源先到位，首页最后原子替换，旧资源保留。发布说明暴露在同一公网域的 `/release.json`。
6. 比较其他容器 ID/启动时间，确保 PostgreSQL、Kafka、Caddy、监控及同机其他项目均未重启。

发行失败且前后应用均兼容 V8 时，脚本尝试退回旧应用和首页并记录 `ROLLED_BACK_CHECK_HEALTH`，仍须继续验证健康。
若 V8 已生效而旧应用只支持 V7，脚本停止本项目应用接单并记录 `FAILED_REQUIRES_V8_COMPATIBLE_APP`，
保留所有数据，等待 V8 兼容修复版。不能以启动不认识预占的旧版恢复表面可用性。
数据库备份仅在明确恢复决策下使用，不自动覆盖发布后交易，不删除 V7/V8 表或列。

回退材料和核验回执保存在 `/opt/fincore-backups/<releaseId>/`，不可公开提供下载。基础镜像保留本机 ID，未配置自动清理旧镜像或备份。

## 真实展示与边界

网页真实模式仅接受完整业务报告，包含必要检查、runId 和结果时间；HTTP 200、动画结束或检查条目数量都不能代替成功。
不自动重试写场景。超时属于“结果未知”，后台可能已执行，不伪装为失败回滚或成功。

监控独立读取应用 CPU、业务 HTTP QPS、JVM 堆和数据库连接，失效/缺失时显示缺数。回放曲线与实测分开，价格教学曲线不宣称来自外部真实行情。

V8 限价现货资金闭环见[第二阶段实现](spot-funds-closure.md)。隔离运行证据见
[容量与恢复验收](recovery-capacity-evidence.md)。仍待后续专项实施：手续费和真实资金通道、
完整强平/保险/ADL、多 Broker 容灾和持续容量测试。
