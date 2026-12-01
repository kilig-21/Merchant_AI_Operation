# 促销异步建单链路与库存锁范围（CODI-263）

> 对应学习任务 CODI-263：画出促销建单事务里的库存锁范围。
>
> 本文从消费者点击抢购开始，到订单创建成功或补偿完成，按“同步抢购 → 异步投递 → 异步建单 → 失败补偿”串成一条完整链路，并标注关键代码位置。
>
> 文中的 Mermaid 图在 GitHub、Notion、Typora、VS Code 预览中均可直接渲染。

---

## 1. 端到端主流程

```mermaid
flowchart TD
    A["① 前端点击抢购<br/>PromotionDetailClient.tsx:102"]
    B["② 后端抢购接口<br/>POST /api/promotions/reservations<br/>ConsumerPromotionController.java:27"]
    C["③ Redis Lua 原子预扣<br/>检查时间/限购/库存<br/>PromotionReservationService.java:77"]
    D["④ MySQL 同一事务<br/>资格 PENDING_ORDER<br/>Outbox PENDING<br/>PromotionReservationService.java:102,107"]
    E["⑤ 立即返回 reservationId"]
    F["⑥ 前端轮询资格<br/>PromotionDetailClient.tsx:63"]
    G["⑦ OutboxPublisher 扫 PENDING<br/>每 200ms 一轮<br/>OutboxPublisher.java:48-51"]
    H["⑧ RabbitMQ 交换机 → 队列<br/>RabbitMqConfig.java:130-148"]
    I["⑨ 消费者收到 Message<br/>取出 reservationId<br/>PromotionOrderCreateConsumer.java:45-62"]
    J["⑩ 建单事务开始<br/>PromotionOrderCreationService.java:48"]
    K["⑪ SELECT FOR UPDATE<br/>锁资格行<br/>:52"]
    L["⑫ UPDATE promotion_items<br/>扣库存 / 锁库存行<br/>:66"]
    M["⑬ INSERT 订单主表<br/>:76"]
    N["⑭ SELECT 活动商品 + SKU<br/>普通读，不加锁<br/>:112、:119"]
    O["⑮ INSERT 订单明细<br/>:84"]
    P["⑯ UPDATE 资格 ORDER_CREATED<br/>:87"]
    Q["⑰ COMMIT<br/>释放两个行锁<br/>:91"]
    R["⑱ basicAck<br/>消息删除<br/>Consumer:64"]
    S["⑲ 前端轮询到 ORDER_CREATED<br/>拿到 orderId"]
    T["⑳ 去支付"]

    U["ROLLBACK<br/>库存/订单/明细/资格全部撤销"]
    V["nack 重新入队<br/>Consumer:72"]
    W["写补偿记录 PENDING<br/>CompensationService:45"]
    X["Redis Lua 补偿<br/>库存 +quantity<br/>限购 -quantity"]
    Y["资格 COMPENSATED<br/>补偿记录 COMPLETED"]
    Z["basicReject 消息丢弃<br/>Consumer:117"]
    AA["补偿失败 nack<br/>Consumer:114"]
    AB["定时任务每 10s 重试<br/>PromotionCompensationRetryJob:35"]

    A --> B --> C --> D --> E --> F --> G --> H --> I --> J
    J --> K --> L --> M --> N --> O --> P --> Q --> R --> S --> T

    J -. 异常 .-> U
    U -. 瞬时异常 .-> V
    V -. 重新投递 .-> H
    U -. 永久失败 .-> W
    W --> X --> Y --> Z
    X -. 补偿失败 .-> AA
    AA -. 定时重试 .-> X

    classDef sync fill:#e8f5e9,stroke:#2e7d32,color:#1b5e20
    classDef async fill:#e3f2fd,stroke:#1565c0,color:#0d47a1
    classDef fail fill:#ffebee,stroke:#c62828,color:#b71c1c
    classDef done fill:#fff8e1,stroke:#f9a825,color:#795548

    class A,B,C,D,E,F sync
    class G,H,I,J,K,L,M,N,O,P,Q,R async
    class U,V,W,X,Y,Z,AA,AB fail
    class S,T done
```

---

## 2. 分层视图：同步 / 异步投递 / 异步建单

```mermaid
flowchart TB
    subgraph S1["① 同步抢购（用户还在等）"]
        A1["前端点击抢购"] --> A2["POST /api/promotions/reservations"]
        A2 --> A3["Redis Lua<br/>检查时间/限购/库存<br/>原子预扣"]
        A3 --> A4["MySQL 同一事务<br/>资格 PENDING_ORDER + Outbox PENDING"]
        A4 --> A5["返回 reservationId"]
    end

    subgraph S2["② 异步投递（后台每 200ms）"]
        B1["OutboxPublisher 扫 PENDING"] --> B2["发 RabbitMQ"]
        B2 --> B3["confirm 后标记 PUBLISHED"]
    end

    subgraph S3["③ 异步建单（消费者）"]
        C1["RabbitMQ 推消息"] --> C2["消费者解析 reservationId"]
        C2 --> C3["建单事务"]
        C3 --> C4["① SELECT FOR UPDATE：锁资格行"]
        C4 --> C5["② UPDATE 扣库存：锁库存行"]
        C5 --> C6["③ INSERT 订单主表"]
        C6 --> C7["④ SELECT 活动商品（无锁）"]
        C7 --> C8["⑤ SELECT SKU（无锁）"]
        C8 --> C9["⑥ INSERT 订单明细"]
        C9 --> C10["⑦ UPDATE 资格 ORDER_CREATED"]
        C10 --> C11["COMMIT：释放两个行锁"]
        C11 --> C12["basicAck"]
    end

    A5 --> B1
    A5 -.-> F1["前端轮询资格<br/>此时 PENDING_ORDER"]
    B3 --> C1
    C12 --> G1["前端轮询到 ORDER_CREATED"]
```

---

## 3. 失败与补偿分支

```mermaid
flowchart TD
    E1["建单事务抛异常"] --> E2["ROLLBACK<br/>库存、订单、明细、资格全部撤销"]
    E2 --> E3["消费者 catch"]
    E3 --> E4{"异常类型"}
    E4 -->|瞬时异常：死锁/超时/中断| E5["basicNack<br/>重新入队"]
    E5 --> E6["RabbitMQ 稍后重新投递"]
    E6 --> E7["回到建单事务"]
    E4 -->|永久失败：库存不足/状态不对| E8{"资格是否仍为<br/>PENDING_ORDER"}
    E8 -->|否| E9["不补偿<br/>basicReject"]
    E8 -->|是| E10["新事务写补偿记录 PENDING"]
    E10 --> E11["Redis Lua 补偿<br/>库存 +quantity<br/>限购 -quantity"]
    E11 --> E12{"补偿是否成功"}
    E12 -->|是| E13["记录 COMPLETED<br/>资格 COMPENSATED<br/>basicReject"]
    E12 -->|否| E14["basicNack 重新入队"]
    E14 --> E15["定时任务每 10 秒重试 PENDING 记录"]
    E15 --> E11
```

---

## 4. 建单事务：数据库操作与锁

### 4.1 锁的持有区间

```mermaid
sequenceDiagram
    autonumber
    participant App as 建单服务
    participant DB as MySQL

    App->>DB: BEGIN（Spring 代理开启事务）
    rect rgb(255, 235, 235)
        Note over App,DB: 资格行锁与库存行锁的持有区间
        App->>DB: SELECT ... FOR UPDATE（锁资格行）
        App->>DB: UPDATE promotion_items（扣库存，锁库存行）
        App->>DB: INSERT commerce_order
        App->>DB: SELECT promotion_items（普通读，无锁）
        App->>DB: SELECT product_sku（普通读，无锁）
        App->>DB: INSERT commerce_order_item
        App->>DB: UPDATE promotion_reservations（资格行已锁）
    end
    App->>DB: COMMIT / ROLLBACK（释放两个行锁）
```

### 4.2 逐条对照

| 顺序 | 代码位置 | 操作 | 涉及表/行 | 加锁情况 |
|---|---|---|---|---|
| 1 | `PromotionOrderCreationService.java:52` | `SELECT ... FOR UPDATE` | `promotion_reservations` 的资格行 | 资格行 X 锁，持有到事务结束 |
| 2 | `PromotionOrderCreationService.java:66` | `UPDATE promotion_items` | `promotion_items` 的活动库存行 | 库存行 X 锁，持有到事务结束 |
| 3 | `PromotionOrderCreationService.java:76` | `INSERT commerce_order` | 订单主表新行 | 插入锁，不锁资格/库存行 |
| 4 | `PromotionOrderCreationService.java:112` | `SELECT promotion_items` | 活动商品行 | 普通快照读，不加锁 |
| 5 | `PromotionOrderCreationService.java:119` | `SELECT product_sku` | SKU 行 | 普通快照读，不加锁 |
| 6 | `PromotionOrderCreationService.java:84` | `INSERT commerce_order_item` | 订单明细新行 | 插入锁 |
| 7 | `PromotionOrderCreationService.java:87` | `UPDATE promotion_reservations` | 第 1 步已锁的资格行 | 复用已持有的锁 |

### 4.3 锁的关键结论

- **资格行锁**：从 `SELECT ... FOR UPDATE` 开始（`PromotionOrderCreationService.java:52`）。
- **活动库存行锁**：从 `UPDATE promotion_items` 开始（`PromotionOrderCreationService.java:66`）。
- **释放时机**：事务 `COMMIT` 或 `ROLLBACK` 完成之后，不是方法 `return` 的那一刻。
- **库存扣减之后、提交之前**：还执行了插订单主表、查活动商品、查 SKU、插订单明细、更新资格状态。

---

## 5. 三个（实际四个）事务边界

| 事务 | 代码位置 | 内容 | 失败后的处理 |
|---|---|---|---|
| 抢购事务 | `PromotionReservationService.java:67` | 写资格 + 写 Outbox | 调用补偿服务回滚 Redis，再抛出 |
| 建单事务 | `PromotionOrderCreationService.java:48` | 锁资格、扣库存、建订单、更新资格 | 整体回滚，消费者 nack 或补偿 |
| 补偿记录事务 | `PromotionCompensationService.java:45`（`REQUIRES_NEW`） | 写 `promotion_compensation_records` | 补偿记录保持 PENDING，定时任务重试 |
| 补偿执行事务 | `PromotionCompensationService.java:78`（`REQUIRES_NEW`） | 执行 Redis Lua 并更新状态 | 消息 nack，补偿记录保持 PENDING |

---

## 6. 状态变化

| 对象 | 正常路径 | 失败路径 |
|---|---|---|
| Redis 活动库存 / 用户已购 | 抢购时预扣 | 补偿时加回 / 减回 |
| `promotion_reservations` | `PENDING_ORDER` → `ORDER_CREATED` | → `COMPENSATED` |
| `outbox_events` | `PENDING` → `PUBLISHED` | 保持 `PENDING`，下次扫描重试 |
| `promotion_compensation_records` | `PENDING` → `COMPLETED` | 保持 `PENDING`，定时任务重试 |
| RabbitMQ 消息 | `basicAck` 删除 | 瞬时异常 `nack` 重入队；永久失败补偿后 `reject` |

---

## 7. 代码位置索引

| 阶段 | 代码位置 | 动作 |
|---|---|---|
| 抢购入口 | `ConsumerPromotionController.java:27-31` | `POST /api/promotions/reservations` |
| Redis 预扣 | `PromotionReservationService.java:77`；`scripts/promotion_reserve.lua` | Lua 原子检查并预扣库存 |
| 资格 + Outbox | `PromotionReservationService.java:102、107、224-255` | 同一本地事务写资格和 Outbox |
| 抢购失败补偿 | `PromotionReservationService.java:110-120` | MySQL 失败时回滚 Redis 预扣 |
| Outbox 投递 | `OutboxPublisher.java:48-51、90-102、119-125` | 扫 PENDING → 发 MQ → 标记 PUBLISHED |
| MQ 声明 | `RabbitMqConfig.java:20-24、130-148` | 交换机、队列、绑定 |
| 消费入口 | `PromotionOrderCreateConsumer.java:43-62` | 解析 Message，取 reservationId |
| 瞬时重试 | `PromotionOrderCreateConsumer.java:121-134` | 最多 3 次，间隔 100/200ms |
| 建单事务 | `PromotionOrderCreationService.java:48-91` | 锁资格、扣库存、建订单、更新资格 |
| 成功签收 | `PromotionOrderCreateConsumer.java:64` | `basicAck` |
| 瞬时异常 | `PromotionOrderCreateConsumer.java:70-74` | `basicNack` 重新入队 |
| 永久失败补偿 | `PromotionOrderCreateConsumer.java:89-117` | 查资格 → 写补偿 → `basicReject` |
| 补偿实现 | `PromotionCompensationService.java:45、78、88、151-186`；`scripts/promotion_compensate.lua` | 写补偿记录 + Redis 回滚 |
| 补偿兜底 | `PromotionCompensationRetryJob.java:35-51` | 每 10 秒重试 PENDING 记录 |

---

## 8. CODI-263 验收答案

1. **活动库存行从何时加锁？**
   从 `PromotionOrderCreationService.java:66` 的 `UPDATE promotion_items` 开始。
   这一行之前的 `SELECT ... FOR UPDATE` 锁的是资格行，不是库存行。

2. **到何时释放？**
   到建单事务 `COMMIT` 或 `ROLLBACK` 完成之后。
   方法 `return` 时锁还没释放，Spring 代理随后才提交或回滚。

3. **库存扣减之后、事务提交之前，还做了什么？**
   按顺序：
   - `:76` 插入订单主表 `commerce_order`；
   - `:112` 查活动商品 `promotion_items`（普通读，不加锁）；
   - `:119` 查 SKU `product_sku`（普通读，不加锁）；
   - `:84` 插入订单明细 `commerce_order_item`；
   - `:87` 更新资格状态为 `ORDER_CREATED`，并绑定订单 id。

---

## 9. 一句话总结

> 抢购接口先用 Redis Lua 原子预扣，再在同一 MySQL 事务里写资格和 Outbox；OutboxPublisher 异步投递到 RabbitMQ；消费者建单时先用 `SELECT ... FOR UPDATE` 锁资格行，再用 `UPDATE promotion_items` 锁库存行，随后插订单、查商品和 SKU、插明细、更新资格，全部成功才提交并释放锁。任何一步失败都会回滚；永久失败再通过补偿记录和 Redis Lua 把预扣的库存和限购还回去。