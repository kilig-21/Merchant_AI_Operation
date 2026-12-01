# 促销资格抢购与异步建单压测

分支：`codex/promotion-load-test`。原始基线来自 integration 提交 `a2f816e`，已先测原始实现。随后按用户要求调整 Outbox：默认每批 200 条、批次结束后等待 200ms；整批先发送，再统一等待确认，成功路由且收到 ack 的事件批量标记为已发布。数据库连接池保持原配置，比较结果使用新活动。

万人测试还暴露了补偿异常信息超过 `reason VARCHAR(255)` 时消息未确认的问题。修复包括：按 Unicode 字符数限制落库摘要、保留完整错误日志；临时数据库异常最多尝试三次新事务，间隔 100/200ms，仍失败则消息重新入队；补偿失败也明确重新入队。建单消费者默认 2 个，由 `PROMOTION_ORDER_CONSUMER_CONCURRENCY` 配置。保留原有资格行锁和状态幂等检查。促销订单号改为 `PROMO` + 32 位 UUID（总长 37，符合现有 40 字符字段），降低高吞吐时短随机后缀碰撞的风险。

Docker Desktop 中会出现独立分组 **merchant-load-test**，包含 MySQL、Redis、RabbitMQ、server。k6 仅在测试时临时启动。所有发布端口仅绑定本机，数据卷独立；其他项目的服务可以继续运行。

| 服务 | 本机地址 | 容器内部端口 |
|---|---|---|
| 后端 | http://127.0.0.1:28080 | 8080 |
| MySQL | 127.0.0.1:23307，数据库 `ai_commerce_load_test` | 3306 |
| Redis | 127.0.0.1:26379 | 6379 |
| RabbitMQ | 127.0.0.1:25673 | 5672 |
| RabbitMQ 管理页面 | http://127.0.0.1:25674 | 15672 |

在项目根目录执行下列命令。需要 Docker Desktop、JDK 21、Maven、Python；Python 只使用标准库，无需安装 k6 到本机。首次启动会下载 JRE/k6 镜像及缺少的 Maven 依赖。

## 首轮 20 人验收

```powershell
python loadtest/manage.py start
python loadtest/manage.py prepare --users 20 --stock 20
python loadtest/manage.py run --window-seconds 2 --poll --retry
```

`start` 构建当前后端，初始化随机测试专用凭证，再启动隔离服务。Flyway 自动建立所有表。

`prepare` 通过真实注册接口获得测试密码的 BCrypt 哈希，批量建立 10,000 个不同消费者账号及一个测试商家，只为选中的用户通过真实登录接口取得 Token；随后新建 SKU，通过真实商家接口创建、预热活动。每一轮都有新的 SKU、活动和幂等键，不复用上轮库存。准备阶段不计入抢购吞吐量。

`run` 每个消费者发一次抢购请求；`--retry` 对成功用户使用原 key 重试，验证返回相同资格，再换一个 key 验证限购；`--poll` 按页面行为立即查询一次，再每两秒查询，默认最多 10 次。任何 HTTP 200 中的业务错误也会记为失败；仅将明确的售罄响应作为预期结果。发压后自动对账，异常时返回非零退出码。

准备不同活动时可使用 `--reuse-logins` 复用先前通过真实登录取得、尚未过期的 Token；否则重新登录。账号身份仍独立，活动和请求 key 始终新建。

## 扩大人数

每轮必须重新执行 `prepare`，再执行 `run`。已经运行的活动不能再次用于容量测试。

```powershell
# 100 人全部建单，先只测抢购与后台收敛
python loadtest/manage.py prepare --users 100 --stock 100
python loadtest/manage.py run --window-seconds 10

# 万人争抢 1,000 件，最多产生 1,000 张订单
python loadtest/manage.py prepare --users 10000 --stock 1000 --login-workers 8
python loadtest/manage.py run --window-seconds 10 --wait 900

# 万人全部获得资格，验证一万张订单的实际建单能力
python loadtest/manage.py prepare --users 10000 --stock 10000 --login-workers 8
python loadtest/manage.py run --window-seconds 10 --wait 900

# 查询叠加应另建一轮活动，再添加 --poll
# 一秒突发应另建活动，并用 --window-seconds 1 --vus 10000
```

先按 100 / 500 / 1,000 / 3,000 / 5,000 / 10,000 逐级提升。在出现错误或失控积压的档位先排查。发压实际人数必须等于计划人数，`dropped_iterations` 必须为 0；发压机调度不足的结果不能作为服务端容量结论。查看 `dispatch_offset_ms` 的最大值，核对实际发出请求的时间窗口。arrival rate 的单位是消费者抢购流程，不包含额外查询或重试请求。

开启查询时默认预分配每位消费者一个 VU；不开启查询时默认最多预分配 1,000 个，最大可扩至选定人数。另有一个备用 VU 处理 k6 时间窗口末端可能调度的空迭代；空迭代不发 HTTP，单独记录 `scheduler_boundary_iterations`，最多允许一个。实际抢购请求仍须恰好等于选定消费者数。极端突发使用 `--vus` 提前预分配，避免临时扩容影响实际流量。

`--wait 900` 只延长后台观察时间，**不会放宽建单时效标准**。原始 Outbox 每批最多 100 条、批次结束后等待 5 秒，会明显限制万人建单速度。优化后的配置也必须通过真实测试，不能用理论速率替代结论。

发布参数在 `application.properties` 中，可用 `OUTBOX_PUBLISH_DELAY_MS`、`OUTBOX_BATCH_SIZE`（1~1000）、`OUTBOX_CONFIRM_TIMEOUT_MS` 调整。Docker 运行时如需覆盖默认参数，应在专用 compose 的 server environment 中增加相应变量。修改应用代码后运行 `start` 重新构建；运行记录保存实际镜像 ID 与源码指纹，未提交的代码改动也能区别于原始基线。

## 验收和结果

结果位于 `loadtest/results/<runId>/`：

- `run.json`：流量、时间、起点提交、实际镜像 ID、构建源码指纹、Docker 可用资源。
- `k6-summary.json`：实际发送、售罄、系统错误、响应 P95/P99、查询窗口成功率、重试一致性和丢弃迭代。
- `reconciliation.json`：资格、Outbox、订单、明细、限购、订单归属与价格、Redis/MySQL 库存、队列清空及建单时间。

正常场景预期成功人数为 `min(users, stock)`，每人一件。资格数、已建订单数、明细数和 Outbox 数必须等于这个值；不得存在补偿、未完成资格、重复购买、错配订单或金额错误。剩余库存必须等于初始库存减去成功件数。异步过程中库存暂时不同可以接受，最终必须对齐。

初始时效目标：抢购/售罄 P95 ≤ 500ms、P99 ≤ 1s；系统错误率 < 0.1%；建单 P99 ≤ 30s，最大 ≤ 60s。数据库建单耗时从资格落库至状态更新计算，当前表字段只有秒级精度。页面查询窗口内是否看到订单另外统计，超出窗口仍算查询体验未通过。

```powershell
python loadtest/manage.py status
# 延长观察并重新对账；不重新发送抢购
python loadtest/manage.py verify --wait 900
# 停止本压测分组，保留数据，不停止其他项目
python loadtest/manage.py stop
```

凭证在 `deploy/load-test/.env`，账号密码和 Token 在 `loadtest/.local/`，都已排除 Git；不要删除 `.env` 后继续使用原有数据卷，否则凭证不匹配。RabbitMQ 用户为 `load_test`，密码查看该文件的 `LOAD_RABBIT_PASSWORD`；MySQL root 密码是 `LOAD_MYSQL_PASSWORD`。

当前工具只访问固定隔离环境，拒绝指定任意业务 URL，并核对容器项目名和数据库连接。一次只允许一个准备/测试命令；如果进程被强制终止留下 `command.lock`，确认没有测试进程仍在运行后再移除它。

同机运行多个项目时，资源仍然共享。正式容量验收应让发压机与被测服务分开，并固定机器规格、应用参数和日志策略。`status` 可以查看运行服务；压测过程中可在 Docker Desktop 或 `docker stats` 观察本分组的 CPU/内存，在 RabbitMQ 管理页面观察队列。本工具目前覆盖正常链路、同 key 重试、换 key 限购及最终对账；13 项定向单元测试覆盖发布、普通订单路由、消息确认、临时异常重试、补偿失败及长异常摘要。完整服务故障注入需另行设计，不把正常压测结果解释为完整故障恢复验证。持续数据库/Redis 故障下的重新入队还需要专门验证退避和运维处理。
