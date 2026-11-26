# 晶圆批次派工与开炉执行服务（fab-dispatch）

面向生产调度员、机台操作端、**设备工程师**、质量人员的派工 / 合炉 / 开炉执行后端。覆盖
**试排 → 确认 → 设备领取 → 开工回执 → 完工回执推进路由** 的完整办理边界，并处理维护窗、
质量冻结 / 炉内暂停 / 处置、人工改排、并发争抢、回执重传、跨日等候窗口与异常待办。

本版本（feature-4）新增完整的 **维修后再认证** 闭环：维护单结清 → 机台待校准 →
校准固定一组参数修订 → 领用 / 投入验证片 → 安排测试台（每轮 15 分钟、1~3 片）→
结果回执（幂等）→ 同一校准下三片判定 → 质量签发带失效条件的放行凭证 →
**生产派工 / 开工必须引用有效凭证**；并处理校准改参失效、维护单重开、在制批次转质量待处置、
取消投片与测试台占用等边界。

技术栈：**Java 21 字节码 / JDK 25 实测运行、Spring Boot 3.5、Spring JDBC、PostgreSQL 14+（开发实测 18.1）、springdoc-openapi 2.8**。
纯后端 API + 一个零构建的设备模拟单页；OpenAPI 3 文档与 Swagger UI 齐备。

---

## 1. 一分钟启动

### 方式 A：Docker Compose（一键，推荐验收环境）

```bash
docker compose up --build
```

- PostgreSQL 18：容器 `fab-dispatch-db`，宿主机端口 **5433** → 容器 5432
- 应用：<http://localhost:8080>
- 首次启动自动建表（`schema.sql`，幂等）并写入虚构订单 / 路线 / 批次 / 炉管 / 设备 / 账号

> 当前开发容器内没有 docker 守护进程，因此 Compose 文件未在本容器实际构建；
> 已用下方“方式 B”对应用与 PostgreSQL 做了完整真实验证。Dockerfile 为标准
> `maven:3.9-eclipse-temurin-21` 构建 + `eclipse-temurin:21-jre` 运行的多阶段镜像。

### 方式 B：本地直接运行（本工作区的实际验证方式）

工作区已预装 JDK 25、Maven 3.9、PostgreSQL 18。默认配置连接：

```
jdbc:postgresql://127.0.0.1:5432/dispatch98   用户/密码 ccdev/ccdev
```

如库不存在，先建库（当前工作区已建好）：

```bash
PGPASSWORD=ccdev /opt/postgresql-18/bin/psql -h 127.0.0.1 -U ccdev -d ccdev \
  -c 'CREATE DATABASE dispatch98;'
```

启动（二选一）：

```bash
# 1) Maven 开发运行
/opt/maven/bin/mvn spring-boot:run

# 2) 打包后用 JDK 25 运行（已实测）
/opt/maven/bin/mvn -DskipTests package
/opt/jdk-25/bin/java -jar target/fab-dispatch-1.0.0.jar
```

也可用环境变量覆盖数据源：`FAB_DB_URL` / `FAB_DB_USER` / `FAB_DB_PASSWORD`。

启动后：

| 入口 | 地址 |
| --- | --- |
| 设备模拟控制台（同时含调度 / 质量 / 查询页签） | <http://localhost:8080/> |
| Swagger UI | <http://localhost:8080/swagger-ui/index.html> |
| OpenAPI 3 JSON | <http://localhost:8080/v3/api-docs> |

---

## 2. 测试账号

| 角色 | 账号 | 密码 | 权限边界 |
| --- | --- | --- | --- |
| 调度员甲 | `scheduler` | `scheduler123` | 试排、确认、改排、取消、维护窗 |
| 调度员乙（争抢同一炉时段用） | `scheduler2` | `scheduler123` | 同上 |
| 机台操作端 | `operator` | `operator123` | 领取、开工 / 完工回执、维护状态 |
| 设备工程师（再认证办理） | `engineer` | `engineer123` | 维护结清 / 重开、校准、验证片领用投放、测试台、结果回执 |
| 质量人员 | `quality` | `quality123` | 冻结、炉内暂停、处置、**放行凭证签发 / 撤销**、待办处理 |
| 管理员 | `admin` | `admin123` | 全部接口 + 建炉管等主数据 |

> 再认证的设备侧接口同时放行既有机台角色 `EQUIPMENT`（即 `operator`）与 `ENGINEER`，
> 因此用 `operator/operator123` 也能办理校准 / 投片 / 结果；凭证签发仅 `QUALITY/ADMIN`。

登录：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"scheduler","password":"scheduler123"}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')
echo "$TOKEN"
```

之后请求带 `-H "Authorization: Bearer $TOKEN"`。为方便脚本 / curl，
也支持 `-H "X-Actor-No: ACT-SCHED"` 联调头（设备工程师为 `ACT-ENG`、质量 `ACT-QA`、
管理员 `ACT-ADMIN`）；无任何登录态访问 `/api/**` 返回 401，角色不符返回 403。

---

## 3. 题目小样例（已内置为种子数据，可直接复算）

炉管 `F-OX-25`：容量 25 片，配方 `OX20`，每炉 20 分钟。
`LOT-A`、`LOT-B` 各 10 片：

- A：就绪（前序实际结束）`2026-11-27 09:00 +08:00`，允许等候 8 分钟 → 最晚开工 **09:08**
- B：就绪 `09:06`，允许等候 14 分钟 → 最晚开工 **09:20**

### 策略一：IMMEDIATE（立即开不足满载炉）

```bash
curl -s -X POST localhost:8080/api/scheduling/trials \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"furnaceNo":"F-OX-25","lotNos":["LOT-A","LOT-B"],"mode":"IMMEDIATE",
       "asOf":"2026-11-26T08:00:00+08:00"}'
```

结果：炉 1 = A，`09:00→09:20`（剩余余量 8m）；炉 2 = B，`09:20→09:40`（余量 0m）。

### 策略二：WAIT_COMPATIBLE（最早截止内等兼容批合炉）

把 `mode` 换成 `WAIT_COMPATIBLE`：

结果：**一炉 A+B，`09:06→09:26`**，A 剩余余量 2m、B 剩余余量 14m。两种都合规。

若通过 `POST /api/master/lots` 再造一个 **09:09 才就绪** 的 B′（截止仍为 09:20），
候选合炉时刻 09:09 已超过 A 的 09:08 截止，算法不会为凑满载牺牲 A：
A 仍在 09:00 单独开，B′ 排在 09:20 第二炉。端到端脚本含该断言。

---

## 4. 调度与合炉策略（可解释，不追求唯一最优）

试排接口 `POST /api/scheduling/trials` 只计算并留痕（`schedule_trial`），不产生确认炉次。

**入炉资格（全部满足才会排入）**

1. 批次 `dispatch_status=READY`：已确认 / 在炉 / `PAUSED_HELD` / 完成 / 报废均不可再派工；
2. 无未关闭质量单、`quality_state≠FROZEN`；
3. 当前工序有配方，且炉管支持该配方（同配方才能合炉）；
4. 前序已实际完工（首工序豁免；其余必须存在 `COMPLETED` 履历）；
5. 候选开工时刻已就绪：`start ≥ prevActualEndAt`；
6. 不突破最晚实际开工：`start ≤ prevActualEndAt + waitLimitMinutes`；
7. 单批不超炉容、合炉总片数不超容量；
8. 与炉管已确认 / 已领取 / 运行中炉次及 `SCHEDULED/IN_PROGRESS` 维护窗不重叠。

**算法**：每轮取截止最早的批次为锚（EDF），在兼容炉管上求可行开炉点：

- `IMMEDIATE`：炉管 + 锚批次最早可行时刻即开，按截止升序贪心装炉、小批填充余容；
- `WAIT_COMPATIBLE`：把每个兼容批次的就绪时刻作为候选开炉点（超过锚截止的等待点丢弃），
  选择装载晶圆数最多（并列比批数、再比最早时刻）的方案。

每个建议炉次输出：炉管 / 配方 / 计划起止 / 利用率 / 每批就绪、截止、
**已消耗等待分钟数与开工后剩余等待余量 `waitMarginMinutes`**，以及中文 `rationale`
解释锚定、候选比较与余量。排不进的批次进入 `unscheduled`，原因码包括
`QUALITY_FROZEN`、`LOT_PAUSED_IN_FURNACE`、`LOT_ALREADY_CONFIRMED`、
`PREDECESSOR_NOT_DONE`、`RECIPE_UNSUPPORTED`、`LOT_EXCEEDS_CAPACITY`、
`MAINTENANCE_CONFLICT`、`MISSED_DEADLINE`、`OUTSIDE_HORIZON` 等。

---

## 5. 状态机与关键一致性设计

### 批次两条独立状态轴

- 派工状态 `dispatch_status`：
  `READY → CONFIRMED → IN_RUN →（完工推进后 READY 进入下一工序）/ COMPLETED`；
  运行中质量暂停：`IN_RUN → PAUSED_HELD`，处置放行后回 `IN_RUN`，
  返工 / 报废在完工回执时落 `READY(同工序返工)` / `SCRAPPED`。
- 质量状态 `quality_state` + `quality_hold` 单：`OK ↔ FROZEN`，
  与派工状态互不覆盖。

### 炉次状态

`CONFIRMED → CLAIMED → RUNNING → COMPLETED`；
异常 / 人工分支：`RESCHEDULED`（旧炉，指向新炉）、`CANCELLED`、`INVALIDATED`
（资格变化后旧指令被开工复核拒绝）。

### 并发安全（已用真并发验证）

- 确认时统一 **先按 id 排序锁全部批次行，再按 id 排序锁全部炉管行**，避免死锁；
  后到事务在锁释放后读到新状态：批次已是 `CONFIRMED` → `LOT_DOUBLE_BOOKED`，
  同时段炉次已存在 → `FURNACE_SLOT_CONFLICT`；
- 数据库再加底层兜底：`furnace_run_lot` 上的**部分唯一索引**
  `WHERE binding_active`，从存储层杜绝一个批次同时有两个有效炉次绑定；
- 炉管时段重叠在炉管行锁内做区间校验（当前 PG 发行版无 `btree_gist`，
  故未使用排他约束；行锁 + 校验已足够并经过双线程 Barrier 并发实测）；
- 冲突时异常待办通过 `REQUIRES_NEW` 独立事务提交，外层确认回滚不影响留痕。

### “确认 ≠ 开工”“无完工回执不释放设备”

- 确认只生成 `CONFIRMED` 炉次，不写实际开工时间；
- 领取时若该炉管存在其它 `CLAIMED/RUNNING` 炉次，直接 `FURNACE_STILL_OCCUPIED`
  （即使计划结束时间已过，也不会按时间自动腾设备）；
- 占用接口以 `occupiedNow` + `currentRunNo` 表达真实占用；
  只有完工回执成功才把绑定 `binding_active=false` 并释放。

### 回执幂等

`furnace_run.start_receipt_no` / `complete_receipt_no` 为唯一列。
相同回执号重传返回 `200 {duplicate:true,...}` 与首次结果，不重复推进履历 / 路由；
同号用于它炉返回 `RECEIPT_NO_CONFLICT`；异号重复开工 / 完工返回 `409`。

### 确认到开工之间的资格漂移

确认时对“炉管 `qual_version` + 各批 `qual_version/open_hold_count/quality_state`”
计算 SHA-256 `qual_token`。新增 / 变更维护窗、质量冻结 / 暂停 / 处置都会提升对应版本。
开工时先做显式资格校验（给出 `QUALITY_CHANGED` / `MAINTENANCE_CHANGED` 精确原因），
再比对指纹：即使异常已恢复，只要确认后资格发生过变化，也返回 `STALE_INSTRUCTION`，
旧炉次置 `INVALIDATED`、批次释放为 `READY`、写异常待办，必须重新试排确认。

### 履历与返工

批次每次进入工序都新插一行 `lot_history` 并取得独立 `historyNo`。
正常完工推进到下一工序并产生下一行 `ENTERED`；质量结论为 `REWORK` 时不推进 seq，
而是为**同一工序**新建 `attempt_no+1、rework=true` 的履历行——
因此工艺路线中 seq10 与 seq30 即使都叫“氧化”，或同名返工再次进入，
都是不同 `historyNo`，不会被当成原工序的重复回执。

---

## 6. 维修后再认证（feature-4，本题新增）

维护结束的机台**不能**凭“维护单已关闭”直接恢复生产。系统把“维护结清 → 校准 →
三片验证 → 质量签发凭证 → 派工引用有效凭证”建成一条独立可核对的闭环，全部接口在
Swagger 的 `08-维修后再认证` 分组。

### 6.1 状态与聚合

- 炉管再认证状态轴 `furnace.recert_state`：
  `NOT_REQUIRED`（默认，未发生需再认证的结清维护，**既有炉管/脚本不受凭证限制**）→
  `PENDING_CALIBRATION` → `CALIBRATED` → `VERIFYING` → `AWAITING_CERT` →
  `CERTIFIED`；异常分支 `MAINTENANCE_REOPENED` / `CERTIFICATE_REVOKED`。
- 一张 **再认证办理单 `recert_case`** 串起：维护单、校准修订、验证组、测试轮次、凭证，
  并记录维修后恢复时限 `recovery_limit_minutes` 与死线。
- **校准 `calibration`**：每次记录固定一组参数修订（`params_json`），同一炉管修订号递增；
  新修订产生即把旧修订置 `SUPERSEDED`，其下所有验证组置 `INVALIDATED`、旧凭证置 `INVALIDATED`。
- **验证片 `verify_wafer`** 单片状态：`IN_STOCK → ISSUED（领用未投入）→ TESTING（已投入）→ USED（结果核销）`。
  **一经投入（TESTING/USED）不可回收入库、不可重复投入**；领用但未投入的片仍可再次送测。
- **测试台 `test_bench` + 轮次 `test_round` + 槽位 `test_slot`**：每轮固定 15 分钟、
  每轮 1~3 槽；同测试台时间区间重叠的轮次被 `BENCH_SLOT_CONFLICT` 拒绝。
- **验证组 `verification_set`** 是“同一校准下三片”的判定单位，状态
  `OPEN/TESTING/PASSED/FAILED/INVALIDATED/CANCELLED`。
- **放行凭证 `release_certificate`**：状态 `VALID/EXPIRED/REVOKED/INVALIDATED`，
  带 `expiresAt` 与结构化失效条件；炉次确认时快照 `furnace_run.certificate_no`，开工前再次复核。

### 6.2 判定规则（阈值可经 `app.recert.*` 配置覆盖）

`GET /api/recertification/rules` 返回当前阈值。默认严格按题意：

- 同一校准修订下，必须有 **3 片**都具备完整结果；`missingResults = max(0, 3 - 已有结果数)`，
  **缺结果不是通过**（`INCOMPLETE`，不能签发凭证）。
- 每片 **颗粒数 `particleCount ≤ 5`** 且 **膜厚 `thicknessNm ∈ [98,102]`（含边界）**。
- 任一片不合格 ⇒ 该验证组 `FAILED`，**立即停止放行/投片**；需 `newVerificationSet=true`
  另开干净的三片组重测（已耗片不回收，合格门槛不降低）。
- 一旦调整参数（新校准修订），**此前全部验证与凭证失效**，计数从新校准重新开始。

两种投放策略的耗片 / 测试台占用 / 最早恢复（脚本均实测断言）：

| 策略 | 投放 | 轮次/槽位 | 全合格耗时 | 首次失败耗片 | 全合格耗片 |
| --- | --- | --- | --- | --- | --- |
| `PARALLEL` 一次三片 | 1 轮 × 3 槽 | 15 分钟取齐 | **15 分钟** | **3 片** | 3 片 |
| `SEQUENTIAL` 逐片 | 3 轮 × 1 槽 | 3×15 = **45 分钟** | 首片失败仅 **1 片** | 3 片 |

办理单详情 `GET /api/recertification/cases/{caseNo}` 给出 `planning`
（库存可用片、两种策略是否可行/是否满足恢复时限、`recommendedStrategy`）与
`earliestRecoveryAt`（当前校准下 `PASSED` 组最后一轮的 `plannedEnd`）。

### 6.3 接口速览（`/api/recertification`，除标注外登录即可读）

| 步骤 | 方法与路径 | 角色 |
| --- | --- | --- |
| 规则/总览 | `GET /rules`、`GET /overview?furnaceNo=` | 登录 |
| 测试台 | `GET /benches`、`GET /benches/{benchNo}/occupancy`、`POST /benches` | 登录 / 设备+ADMIN |
| 库存 | `GET /stock/summary`、`GET /stock/wafers?status=` | 登录 |
| 验证片入库 / 领用 | `POST /stock/wafers`、`POST /stock/issue` | 设备工程师/EQUIPMENT/ADMIN |
| 办理单 | `GET /cases`、`GET /cases/{caseNo}`、`POST /cases`、`POST /cases/{caseNo}/cancel` | 读登录 / 写设备 |
| 校准 | `POST /cases/{caseNo}/calibrations` | 设备工程师/EQUIPMENT/ADMIN |
| 投放/排轮 | `POST /cases/{caseNo}/placements` | 设备工程师/EQUIPMENT/ADMIN |
| 判定 | `GET /sets/{setNo}`、`POST /sets/{setNo}/judge` | 登录 |
| 结果回执 | `POST /rounds/{roundNo}/results` | 设备工程师/EQUIPMENT/ADMIN |
| 凭证 | `GET /certificates`、`GET /certificates/{certNo}` | 登录 |
| 签发 / 撤销 | `POST /certificates`、`POST /certificates/{certNo}/revoke` | **QUALITY/ADMIN** |

维护单侧新增：`POST /api/maintenances/{maintNo}/settle`（结清→待校准并建办理单）、
`POST /api/maintenances/{maintNo}/reopen`（重开）；通用 `.../status` 也支持
`COMPLETED`（自动结清）与 `REOPENED`/`IN_PROGRESS`（从 COMPLETED 转回即触发重开效果）。

派工集成：`POST /api/scheduling/confirmations` 请求体可带 `certificateNo`
（别名 `certNo` / `releaseCertificateNo`）。对 `recert_state <> NOT_REQUIRED` 的机台：
显式凭证必须有效，不传则自动解析当前 `VALID` 凭证；都没有 ⇒ `409 CERTIFICATE_REQUIRED`。
炉次快照凭证号，`POST /api/equipment/runs/{runNo}/start` 开工前再次复核，失效 ⇒
`CERTIFICATE_INVALIDATED/EXPIRED/REVOKED/STALE_CALIBRATION`，旧炉次 `INVALIDATED`、
未开工批次释放回 `READY`。

### 6.4 三个指定样例与核对结论（`recert-verify.py` 实测）

脚本每次用时间戳后缀建独占炉管/测试台/验证片，固定 `2027-03` 的 ISO 时刻以便精确核对分钟数。

- **样例 A 三片均合格（并行）**：1 轮 3 槽，`plannedEnd = start+15min`，边界值
  颗粒 `[5,0,3]`、膜厚 `[98,102,100]` 全合格 → `PASSED`；耗片 3，测试台 1 轮占 3 槽，
  `earliestRecoveryAt = 09:25`（+15）；QA 签发后派工成功并快照凭证。
- **样例 B 首片颗粒数 8（逐片）**：首片即 `FAILED`，仅 `wb1` 耗为 `USED`；
  `wb2/wb3` 仍 `ISSUED`、`wb4` 仍 `IN_STOCK` —— 这就是**可再次送测范围**。
  原组再投 `VERIFICATION_SET_FAILED`、失败片再投 `WAFER_ALREADY_INVESTED`；
  用未投入的 `wb2/wb3 + wb4` 另开新组三片全合格，**累计耗片 4**（失败 1 + 重测 3）。
- **样例 C 第二轮前校准被修改**：首轮 1 片合格但 `INCOMPLETE(missing=2)`；
  随后产生校准 rev2，旧组进 `INVALIDATED` 且列入 `invalidatedVerificationSetNos`，
  向旧组投片 `VERIFICATION_SET_INVALIDATED`、QA 用旧结果签发 `STALE_CALIBRATION_RESULTS`；
  仅首片 `wc0` 已耗，`wc1..` 未投入片在 rev2 新组重验三片合格，恢复时点按新组重算 +15。

脚本另测：**逐片全合格 3 轮 / 45 分钟**；缺结果签发 `VERIFICATION_NOT_PASSED`；
重复结果回执 `duplicate=true` 且只核销同一片一次、异号回执 `RESULT_ALREADY_RECORDED`；
取消后 `RECERT_CASE_CANCELLED` 阻止后续投片、已投片不还（`TESTING/USED`）、
同测试台重叠排轮仍 `BENCH_SLOT_CONFLICT`、在测轮次仍可回报核销；
维护单重开使凭证 `INVALIDATED`、新派工 `CERTIFICATE_REQUIRED`、**在制 `IN_RUN` 批次转
`PAUSED_HELD` 并生成 `IN_RUN_PAUSE` 质量单（实际开工履历保留，完工先被
`QUALITY_DISPOSITION_PENDING` 拒，QA `RELEASE` 后可完工）**；
调参后旧凭证导致已确认炉次开工被拒并 `INVALIDATED`、批次回 `READY`；一轮投 4 片
`BAD_PLACEMENT_COUNT`；角色边界与 OpenAPI 路径。

### 6.5 手工 curl 走一遍（Swagger 更直观）

```bash
TOK=$(... engineer/engineer123 ...); QA=$(... quality/quality123 ...)
# 1) 建维护单并结清（或直接 POST /api/recertification/cases）
MT=$(curl -s -X POST localhost:8080/api/maintenances -H "Authorization: Bearer $TOK" \
  -H 'Content-Type: application/json' \
  -d '{"furnaceNo":"F-OX-25","startAt":"2027-03-11T08:00:00+08:00",
       "endAt":"2027-03-11T09:00:00+08:00","reason":"换密封件"}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["maintNo"])')
CASE=$(curl -s -X POST localhost:8080/api/maintenances/$MT/settle \
  -H "Authorization: Bearer $TOK" -H 'Content-Type: application/json' -d '{}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["recertCaseNo"])')
# 2) 校准 -> 3) 投三片 -> 4) 回报 -> 5) QA 签发 -> 6) 带 certificateNo 派工
curl -s -X POST localhost:8080/api/recertification/cases/$CASE/calibrations \
  -H "Authorization: Bearer $TOK" -H 'Content-Type: application/json' -d '{}'
```

---

## 7. 主要接口速览

| 域 | 方法与路径 | 角色 |
| --- | --- | --- |
| 认证 | `POST /api/auth/login`、`POST /api/auth/logout` | 公开 / 登录 |
| 主数据 | `GET /api/master/furnaces`、`/recipes`、`/equipments` | 登录 |
| | `POST /api/master/orders`、`POST /api/master/lots` | SCHEDULER/ADMIN |
| | `POST /api/master/furnaces` | ADMIN |
| 调度 | `POST /api/scheduling/trials` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/trials/{trialNo}` | 登录 |
| | `POST /api/scheduling/confirmations` | SCHEDULER/ADMIN |
| | `POST /api/scheduling/runs/{runNo}/reschedule`、`/cancel` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/runs`、`/runs/{runNo}` | 登录 |
| 设备 | `POST /api/equipment/runs/{runNo}/claim` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/start` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/complete` | EQUIPMENT/ADMIN |
| 质量 | `POST /api/quality/lots/{lotNo}/freeze`、`.../pause` | QUALITY/ADMIN |
| | `POST /api/quality/holds/{holdNo}/disposition`、`GET /api/quality/holds` | QUALITY/ADMIN / 登录 |
| 维护 | `GET/POST /api/maintenances`、`POST /api/maintenances/{maintNo}/status` | 登录 / 调度 |
| 维护再认证 | `POST /api/maintenances/{maintNo}/settle`、`.../reopen` | 设备/调度/ADMIN |
| 再认证 | `/api/recertification/cases/**`（校准/投放/取消）、`/stock/**`、`/benches/**`、`/rounds/**/results` | 设备工程师/EQUIPMENT/ADMIN |
| 放行凭证 | `POST /api/recertification/certificates`、`.../{certNo}/revoke`、`GET ...` | 签发 QUALITY/ADMIN，读登录 |
| 查询 | `GET /api/lots`、`/api/lots/{lotNo}`、`/api/lots/{lotNo}/history` | 登录 |
| | `GET /api/orders`、`/api/orders/{orderNo}/progress` | 登录 |
| | `GET /api/furnaces/occupancy`、`/api/furnaces/{furnaceNo}/occupancy` | 登录 |
| | `GET /api/todos?status=OPEN|RESOLVED|ALL`、`POST /api/todos/{todoNo}/resolve` | 登录 |
| | `GET /api/dashboard` | 登录 |

请求 / 响应均为 JSON，时间字段使用 ISO-8601 带偏移格式（如 `2026-11-27T23:50:00+08:00`），
跨日窗口按真实时刻计算。

---

## 8. 本地验证方式与真实验证结论

### 8.1 本题再认证端到端脚本（95 个断言）

先按“方式 B”启动服务（全新空库也可，`schema.sql` 幂等建表、两个 Seeder 按序写入账号 / 测试台 / 验证片），然后：

```bash
python3 recert-verify.py        # 或 ./recert-verify.sh（自动等待 engineer 账号就绪）
# FAB_BASE=http://其它主机:8080 python3 recert-verify.py
```

脚本仅用 Python 标准库、可重复执行，覆盖第 6.4 节全部样例与边界。最近一次实际执行
（对 `mvn package` 产物，JDK 25.0.1，PostgreSQL 18.1，**全新重建的 dispatch98 库**）：

```
断言通过 95，失败 0
ALL RECERT CHECKS PASSED        # 进程退出码 0
```

### 8.2 既有派工 / 执行回归脚本（64 个断言，必须保持全绿）

```bash
python3 e2e-verify.py           # 或 ./verify.sh
```

最近一次在加入再认证功能后、同一全新库上的实际执行：

```
断言通过 64，失败 0
ALL E2E CHECKS PASSED           # 进程退出码 0
```

两个脚本互不依赖、都用时间戳后缀造独占数据，可分别重复执行。

### 8.3 原有“一键端到端脚本（64 个断言）”说明

`e2e-verify.py` 仅用 Python 标准库、可重复执行（时间戳后缀造独占炉管/批次），
用双线程 Barrier 制造真并发，核对 HTTP 状态、错误码、数据库状态与查询接口。
它保障派工/执行主链路在加入再认证功能后无回归。实际观察到的关键证据（单号每次运行变化）：

- `IMMEDIATE => A 09:00~09:20(margin8), B 09:20~09:40(margin0)，两炉`
- `WAIT_COMPATIBLE => A+B 09:06~09:26 同炉，margin A=2 B=14，一炉`
- `迟到 B(09:09) 场景：A 仍 09:00 单独开，未突破 09:08 截止`
- `争抢结果：炉次 RUN… 确认成功，另一调度收到 409 FURNACE_SLOT_CONFLICT，待办已生成`
- `批次 L-DBL-… 仅绑定一台炉；并发与串行二次装炉均被 LOT_DOUBLE_BOOKED 拒绝`
- `开工回执重传幂等；无完工回执时即使过了计划结束时刻仍 occupiedNow，下一炉 claim 被拒`
- `暂停批 L-L5-… 保留炉内、不可再派工；REWORK 后生成新履历 HIS…`
- `订单 MO-E2E-… 全工序完成，进度 100%；履历 3 行，每步独立 historyNo`
- `试排后维护 -> 确认 MAINTENANCE_CONFLICT；确认后维护 -> 开工拒绝、RUN… INVALIDATED`
- `跨日窗口计算/确认/回读正确；等不到的兼容批不会突破最早截止`

脚本覆盖的核对面：

1. 未登录 401、跨角色 403、五个测试账号登录；
2. A/B 小样例两种策略的起止、组成、等待余量，以及 B 迟到反例；
3. 两位调度 Barrier 并发确认同一炉时段：恰一成一 409 + 占用只有一炉 + 待办；
4. 同一批次 Barrier 并发装两炉：恰一成一 `LOT_DOUBLE_BOOKED`，再串行试仍 409；
5. 开工回执首传 / 重传 `duplicate=true` / 异号 409，履历回执仅一行；
6. 上一炉 RUNNING 且无完工回执时，下一炉 claim 409、`occupiedNow=true`；完工后释放、重传完工幂等；
7. 炉内暂停 → `PAUSED_HELD` 且不在 READY 列表 → 未处置完工 409 → REWORK 处置 → 完工产生同 seq 新返工履历；
8. 三工序订单（seq10/30 同名“氧化”）三次炉次流转，订单 `COMPLETED`、`progressPct=100`、独立 historyNo；
9. 维护在试排后新增：确认 `MAINTENANCE_CONFLICT`；确认后再新增：开工 `MAINTENANCE_CHANGED/STALE_INSTRUCTION`、炉次 `INVALIDATED`、批次回 READY、待办；
10. 跨日 23:50 / 23:58 就绪场景：23:58 合炉、次日 00:18 结束、余量 22/40，可凭 `trialNo` 整份确认并正确回读；另一组反例验证不会为等 00:09 的批突破 00:08 截止；
11. `/v3/api-docs` 返回 3.x、Swagger UI 200；五类关键异常待办均有留痕。

此外还手工实测了脚本未展开的路径：人工改排（旧炉 `RESCHEDULED` → 新炉 `CONFIRMED` + `reschedule_record`）、
取消释放批次、冻结批次确认被 `QUALITY_FROZEN_BLOCK` 拒绝、处置 `RELEASE` 后可重新确认、
维护单状态流转，均符合预期。

### 手工验证建议顺序（Swagger 或模拟页）

1. 用 `scheduler/scheduler123` 登录 → `POST /api/scheduling/trials` 试排 LOT-A/LOT-B；
2. `POST /api/scheduling/confirmations` 传 `{"trialNo":"TRL…"}` 确认；
3. 用 `operator/operator123` 登录 → 页面“设备模拟端”依次 **领取 → 开工 → 重传开工 → 完工 → 重传完工**；
4. 加工中可换 `quality/quality123` 对批次 **暂停 → REWORK 处置**，再回设备端完工；
5. 调度页可试 **改排 / 取消**；质量页可冻结；调度 / 管理员可建维护窗后再试开工旧指令；
6. “占用/履历/进度/待办”页签核对 `occupiedNow`、`lot_history.historyNo`、订单进度与异常待办；
7. 再认证闭环用 `engineer/engineer123` 在 Swagger `08-维修后再认证` 分组按
   **settle → calibrations → placements → rounds/.../results** 办理，换 `quality` 签发凭证，
   再回调度带 `certificateNo` 派工；或直接跑 `./recert-verify.sh` 看全部样例断言。

---

## 9. 目录结构

```
.
├── pom.xml
├── Dockerfile / docker-compose.yml / settings-docker.xml
├── e2e-verify.py                 # 派工/执行主链路 64 断言回归（零三方依赖）
├── verify.sh                      # 等待服务后运行 e2e-verify.py
├── recert-verify.py               # 本题再认证 95 断言端到端验证（零三方依赖）
├── recert-verify.sh               # 等待 engineer 账号后运行 recert-verify.py
└── src/main/
    ├── resources/
    │   ├── application.yml
    │   ├── schema.sql            # 全部表/序列/部分唯一索引 + 再认证表（幂等，含 ADD COLUMN IF NOT EXISTS）
    │   └── static/index.html     # 零构建设备模拟控制台
    └── java/com/example/fabdispatch/
        ├── FabDispatchApplication.java
        ├── common/               # 异常、全局处理、Actor、鉴权注解、Ids、Times
        ├── auth/                 # 登录/Token/拦截器
        ├── data/                 # DAO、行锁、炉次视图、Views
        ├── domain/               # Lot/Furnace/Recipe/RouteStep
        ├── masterdata/           # 订单/路线/批次/炉管/配方/设备接口
        ├── seed/DataSeeder.java  # 基础虚构数据（@Order(10)，先于再认证种子）
        ├── scheduling/           # 合炉规划器、试排/确认/改排/取消（确认校验/快照凭证）
        ├── execution/            # 领取/开工/完工回执与路由推进（开工复核凭证）
        ├── quality/              # 冻结/暂停/处置
        ├── maintenance/          # 维护窗 + 结清 settle / 重开 reopen 钩子
        ├── recert/               # 【本题新增】校准/验证片库存/测试台轮次/三片判定/凭证 + 幂等参考数据种子
        ├── todo/                 # 异常待办
        └── query/                # 履历/订单进度/占用/看板
```
