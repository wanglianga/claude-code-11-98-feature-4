-- ============================================================================
-- 晶圆批次派工与开炉执行服务 - PostgreSQL 14+ schema
-- 所有时间列使用 timestamptz，接口一律 ISO-8601（可带偏移，支持跨日窗口）。
-- 并发安全不依赖 btree_gist（部分发行版未附带），而由：
--   1) furnace / lot 行级 SELECT ... FOR UPDATE
--   2) 事务内时间区间重叠校验
--   3) 活跃批次绑定的部分唯一索引
-- 共同保证。
-- ============================================================================

-- 业务单号统一序列（前缀在应用层拼接）
CREATE SEQUENCE IF NOT EXISTS biz_no_seq START 1000;

-- ----------------------------------------------------------------------------
-- 账号 / 会话（轻量 Token，角色：SCHEDULER / EQUIPMENT / QUALITY / ADMIN）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS app_user (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    display_name  VARCHAR(128) NOT NULL,
    role          VARCHAR(32)  NOT NULL,
    actor_no      VARCHAR(64)  NOT NULL UNIQUE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS user_session (
    token        VARCHAR(128) PRIMARY KEY,
    username     VARCHAR(64) NOT NULL,
    display_name VARCHAR(128),
    role         VARCHAR(32) NOT NULL,
    actor_no     VARCHAR(64) NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_session_expires ON user_session (expires_at);

-- ----------------------------------------------------------------------------
-- 配方 / 炉管 / 炉管支持配方 / 设备
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS recipe (
    id               BIGSERIAL PRIMARY KEY,
    recipe_code      VARCHAR(64)  NOT NULL UNIQUE,
    name             VARCHAR(128) NOT NULL,
    duration_minutes INTEGER      NOT NULL CHECK (duration_minutes > 0),
    description      VARCHAR(500),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS furnace (
    id               BIGSERIAL PRIMARY KEY,
    furnace_no       VARCHAR(64)  NOT NULL UNIQUE,
    name             VARCHAR(128) NOT NULL,
    capacity_wafers  INTEGER      NOT NULL CHECK (capacity_wafers > 0),
    enabled          BOOLEAN      NOT NULL DEFAULT TRUE,
    -- 资格版本：维护窗等“炉管侧资格”每次变化 +1，用于旧确认指令失效判定
    qual_version     BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS furnace_recipe (
    furnace_id BIGINT NOT NULL REFERENCES furnace (id),
    recipe_id  BIGINT NOT NULL REFERENCES recipe (id),
    PRIMARY KEY (furnace_id, recipe_id)
);

CREATE TABLE IF NOT EXISTS equipment (
    id           BIGSERIAL PRIMARY KEY,
    equipment_no VARCHAR(64)  NOT NULL UNIQUE,
    name         VARCHAR(128) NOT NULL,
    furnace_id   BIGINT       REFERENCES furnace (id),
    enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 生产订单 / 工艺路线 / 工序
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS production_order (
    id           BIGSERIAL PRIMARY KEY,
    order_no     VARCHAR(64)  NOT NULL UNIQUE,
    product_code VARCHAR(64)  NOT NULL,
    product_name VARCHAR(255),
    total_wafers INTEGER      NOT NULL DEFAULT 0,
    -- RELEASED / IN_PROGRESS / COMPLETED
    status       VARCHAR(24)  NOT NULL DEFAULT 'RELEASED',
    due_at       TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS route (
    id           BIGSERIAL PRIMARY KEY,
    route_no     VARCHAR(64)  NOT NULL UNIQUE,
    product_code VARCHAR(64),
    name         VARCHAR(255) NOT NULL,
    version      INTEGER      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS route_step (
    id                   BIGSERIAL PRIMARY KEY,
    route_id             BIGINT       NOT NULL REFERENCES route (id),
    seq                  INTEGER      NOT NULL,
    step_code            VARCHAR(64)  NOT NULL,
    step_name            VARCHAR(128) NOT NULL,
    -- 该工序要求的炉管配方；派工合炉以相同配方为前提
    required_recipe_code VARCHAR(64),
    -- 从上工序实际结束到本工序最晚实际开工允许的等候时长（分钟）
    wait_limit_minutes   INTEGER      NOT NULL DEFAULT 1440,
    UNIQUE (route_id, seq)
);

-- ----------------------------------------------------------------------------
-- 批次（晶圆批 / Lot）
--   prev_actual_end_at + wait_limit_minutes => 当前工序最晚实际开工时刻
--   dispatch_status 与 quality_state 是两条互相独立的状态轴
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS lot (
    id                   BIGSERIAL PRIMARY KEY,
    lot_no               VARCHAR(64)  NOT NULL UNIQUE,
    order_id             BIGINT       REFERENCES production_order (id),
    route_id             BIGINT       REFERENCES route (id),
    wafer_count          INTEGER      NOT NULL CHECK (wafer_count > 0),
    current_step_seq     INTEGER      NOT NULL,
    -- 前序实际结束时刻；首工序取就绪/释放时刻
    prev_actual_end_at   TIMESTAMPTZ  NOT NULL,
    -- 当前工序允许等候时长（分钟）
    wait_limit_minutes   INTEGER      NOT NULL,
    -- READY / CONFIRMED / IN_RUN / PAUSED_HELD / COMPLETED / SCRAPPED
    dispatch_status      VARCHAR(24)  NOT NULL DEFAULT 'READY',
    -- OK / FROZEN（质量冻结是独立状态，不覆盖派工状态）
    quality_state        VARCHAR(16)  NOT NULL DEFAULT 'OK',
    qual_version         BIGINT       NOT NULL DEFAULT 0,
    open_hold_count      INTEGER      NOT NULL DEFAULT 0,
    rework_count         INTEGER      NOT NULL DEFAULT 0,
    completed_at         TIMESTAMPTZ,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_lot_dispatch_status ON lot (dispatch_status);
CREATE INDEX IF NOT EXISTS idx_lot_order ON lot (order_id);

-- ----------------------------------------------------------------------------
-- 批次工序履历：每次“进入工序”（含同名返工）都新建一行，history_no 独立
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS lot_history (
    id                  BIGSERIAL PRIMARY KEY,
    history_no          VARCHAR(40)  NOT NULL UNIQUE,
    lot_id              BIGINT       NOT NULL REFERENCES lot (id),
    attempt_no          INTEGER      NOT NULL DEFAULT 1,
    step_seq            INTEGER      NOT NULL,
    step_code           VARCHAR(64),
    step_name           VARCHAR(128) NOT NULL,
    rework              BOOLEAN      NOT NULL DEFAULT FALSE,
    -- ENTERED / IN_PROCESS / COMPLETED
    status              VARCHAR(24)  NOT NULL,
    furnace_run_no      VARCHAR(64),
    planned_start_at    TIMESTAMPTZ,
    actual_start_at     TIMESTAMPTZ,
    actual_end_at       TIMESTAMPTZ,
    start_receipt_no    VARCHAR(80),
    complete_receipt_no VARCHAR(80),
    result_note         VARCHAR(500),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_lot_history_lot ON lot_history (lot_id, id);

-- ----------------------------------------------------------------------------
-- 炉次（Furnace Run）：一次确认/执行的一炉
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS furnace_run (
    id                   BIGSERIAL PRIMARY KEY,
    run_no               VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id           BIGINT       NOT NULL REFERENCES furnace (id),
    recipe_code          VARCHAR(64)  NOT NULL,
    planned_start        TIMESTAMPTZ  NOT NULL,
    planned_end          TIMESTAMPTZ  NOT NULL,
    actual_start         TIMESTAMPTZ,
    actual_end           TIMESTAMPTZ,
    -- CONFIRMED / CLAIMED / RUNNING / COMPLETED / CANCELLED / RESCHEDULED / INVALIDATED
    status               VARCHAR(24)  NOT NULL,
    -- IMMEDIATE / WAIT_COMPATIBLE / MANUAL
    strategy             VARCHAR(32),
    scheduler_actor_no   VARCHAR(64),
    scheduler_name       VARCHAR(128),
    confirmed_at         TIMESTAMPTZ,
    equipment_id         BIGINT       REFERENCES equipment (id),
    equipment_no         VARCHAR(64),
    claimed_by           VARCHAR(128),
    claimed_at           TIMESTAMPTZ,
    started_by           VARCHAR(128),
    start_receipt_no     VARCHAR(80)  UNIQUE,
    started_at           TIMESTAMPTZ,
    completed_by         VARCHAR(128),
    complete_receipt_no  VARCHAR(80)  UNIQUE,
    completed_at         TIMESTAMPTZ,
    -- 确认时刻的资格指纹；开工前任一资格变化 => 指纹不符 => 拒绝旧指令
    qual_token           VARCHAR(128),
    replaced_by_run_no   VARCHAR(64),
    invalid_reason       VARCHAR(1000),
    note                 VARCHAR(500),
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version              BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_run_furnace ON furnace_run (furnace_id, planned_start);
CREATE INDEX IF NOT EXISTS idx_run_status ON furnace_run (status);

-- ----------------------------------------------------------------------------
-- 炉次-批次组成
-- binding_active=TRUE 表示该批次仍被这一炉占用（已确认/在炉/暂停在炉）。
-- 部分唯一索引从数据库层杜绝“一个批次同时装进两炉”。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS furnace_run_lot (
    id                 BIGSERIAL PRIMARY KEY,
    run_id             BIGINT       NOT NULL REFERENCES furnace_run (id),
    lot_id             BIGINT       NOT NULL REFERENCES lot (id),
    wafer_count        INTEGER      NOT NULL,
    lot_deadline       TIMESTAMPTZ  NOT NULL,
    -- 相对计划开工还剩多少等候余量（分钟，deadline - planned_start）
    wait_margin_minutes BIGINT      NOT NULL,
    -- BOUND / PROCESSING / PAUSED_HELD / COMPLETED / RELEASED
    status             VARCHAR(24)  NOT NULL,
    -- 质量处置决定：RELEASE / CONCESSION / REWORK / SCRAP
    disposition        VARCHAR(24),
    binding_active     BOOLEAN      NOT NULL DEFAULT TRUE,
    UNIQUE (run_id, lot_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_active_lot_binding
    ON furnace_run_lot (lot_id) WHERE binding_active;
CREATE INDEX IF NOT EXISTS idx_run_lot_lot ON furnace_run_lot (lot_id);

-- ----------------------------------------------------------------------------
-- 机台维护窗（独立状态：SCHEDULED / IN_PROGRESS / COMPLETED / CANCELLED）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS maintenance_window (
    id          BIGSERIAL PRIMARY KEY,
    maint_no    VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id  BIGINT       NOT NULL REFERENCES furnace (id),
    start_at    TIMESTAMPTZ  NOT NULL,
    end_at      TIMESTAMPTZ  NOT NULL,
    reason      VARCHAR(500),
    status      VARCHAR(24)  NOT NULL DEFAULT 'SCHEDULED',
    created_by  VARCHAR(128),
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_maint_furnace_time
    ON maintenance_window (furnace_id, start_at);

-- ----------------------------------------------------------------------------
-- 质量处置单：冻结（开工前）/ 炉内暂停（运行中），独立状态流
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS quality_hold (
    id               BIGSERIAL PRIMARY KEY,
    hold_no          VARCHAR(64)  NOT NULL UNIQUE,
    lot_id           BIGINT       NOT NULL REFERENCES lot (id),
    run_id           BIGINT       REFERENCES furnace_run (id),
    run_lot_id       BIGINT       REFERENCES furnace_run_lot (id),
    -- PRE_START_FREEZE / IN_RUN_PAUSE
    hold_type        VARCHAR(24)  NOT NULL,
    reason           VARCHAR(500) NOT NULL,
    -- OPEN / RESOLVED
    status           VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    -- RELEASE / CONCESSION / REWORK / SCRAP
    disposition      VARCHAR(24),
    created_by       VARCHAR(128),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_by      VARCHAR(128),
    resolved_at      TIMESTAMPTZ,
    resolution_note  VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_hold_lot ON quality_hold (lot_id, status);

-- ----------------------------------------------------------------------------
-- 异常待办（争抢冲突、重复装炉、旧指令失效、质量阻塞等）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS exception_todo (
    id              BIGSERIAL PRIMARY KEY,
    todo_no         VARCHAR(64)  NOT NULL UNIQUE,
    type            VARCHAR(48)  NOT NULL,
    severity        VARCHAR(16)  NOT NULL DEFAULT 'ERROR',
    title           VARCHAR(255) NOT NULL,
    detail          VARCHAR(2000),
    ref_type        VARCHAR(24),
    ref_no          VARCHAR(64),
    -- OPEN / RESOLVED
    status          VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_at     TIMESTAMPTZ,
    resolved_by     VARCHAR(128),
    resolution_note VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_todo_status ON exception_todo (status, created_at);

-- ----------------------------------------------------------------------------
-- 试排留痕（请求/结果 JSON 全量保存，便于解释与再确认）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS schedule_trial (
    id                 BIGSERIAL PRIMARY KEY,
    trial_no           VARCHAR(64)  NOT NULL UNIQUE,
    scheduler_actor_no VARCHAR(64),
    mode               VARCHAR(32),
    request_json       TEXT,
    result_json        TEXT,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 人工改排记录（旧炉次 -> 新炉次，独立留痕）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS reschedule_record (
    id                BIGSERIAL PRIMARY KEY,
    change_no         VARCHAR(64)  NOT NULL UNIQUE,
    old_run_no        VARCHAR(64)  NOT NULL,
    new_run_no        VARCHAR(64),
    furnace_no        VARCHAR(64),
    change_detail     VARCHAR(2000),
    reason            VARCHAR(500),
    created_by        VARCHAR(128),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ============================================================================
-- 维修后再认证（Recertification）
--   维护单结清 -> 机台待校准 -> 校准(固定一组参数修订, 形成校准修订) ->
--   领用/投入验证片 -> 安排测试台轮次(每轮15分钟, 1~3片) -> 回执颗粒数/膜厚 ->
--   同一校准状态下三片全部合格 -> 质量签发带失效条件的放行凭证 -> 派工引用有效凭证。
--   调整参数(新校准修订)或重开维护单 => 旧验证结果/旧凭证全部不可用于新开工；
--   已在运行的批次不抹掉，转质量待处置（IN_RUN_PAUSE hold）。
-- 下列表均为新增；对既有表只做 ADD COLUMN IF NOT EXISTS 的增量变更。
-- ============================================================================

-- 炉管再认证状态轴：
--   NOT_REQUIRED(未发生需再认证的结清维护, 默认, 不强制凭证) /
--   PENDING_CALIBRATION / CALIBRATED / VERIFYING / AWAITING_CERT /
--   CERTIFIED / MAINTENANCE_REOPENED / CERTIFICATE_REVOKED
ALTER TABLE furnace ADD COLUMN IF NOT EXISTS recert_state   VARCHAR(32) NOT NULL DEFAULT 'NOT_REQUIRED';
ALTER TABLE furnace ADD COLUMN IF NOT EXISTS active_case_no VARCHAR(64);

-- 确认时刻引用/快照的放行凭证号；开工前再次复核其仍然有效
ALTER TABLE furnace_run ADD COLUMN IF NOT EXISTS certificate_no VARCHAR(64);

-- 维护单重新打开次数（结清后再开 +1）
ALTER TABLE maintenance_window ADD COLUMN IF NOT EXISTS reopen_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE maintenance_window ADD COLUMN IF NOT EXISTS settled_at TIMESTAMPTZ;

-- ----------------------------------------------------------------------------
-- 测试台：每轮固定 15 分钟、每轮可同时测 1~3 片（capacity_slots=3）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS test_bench (
    id             BIGSERIAL PRIMARY KEY,
    bench_no       VARCHAR(64)  NOT NULL UNIQUE,
    name           VARCHAR(128) NOT NULL,
    capacity_slots INTEGER      NOT NULL DEFAULT 3 CHECK (capacity_slots BETWEEN 1 AND 3),
    round_minutes  INTEGER      NOT NULL DEFAULT 15 CHECK (round_minutes > 0),
    enabled        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 验证片（单片管理，便于精确核对耗片 / 可再次送测范围）
--   IN_STOCK -> ISSUED(领用未投入) -> TESTING(已投入, 不可回收) -> USED(结果核销)
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS verify_wafer (
    id          BIGSERIAL PRIMARY KEY,
    wafer_no    VARCHAR(64)  NOT NULL UNIQUE,
    wafer_type  VARCHAR(64)  NOT NULL DEFAULT 'VP-STD',
    -- IN_STOCK / ISSUED / TESTING / USED
    status      VARCHAR(16)  NOT NULL DEFAULT 'IN_STOCK',
    furnace_no  VARCHAR(64),
    case_no     VARCHAR(64),
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    issued_at   TIMESTAMPTZ,
    invested_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_vwafer_status ON verify_wafer (status);
CREATE INDEX IF NOT EXISTS idx_vwafer_case ON verify_wafer (case_no);

-- ----------------------------------------------------------------------------
-- 再认证办理单：一次“维护结清 -> 校准 -> 验证 -> 放行”的聚合
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS recert_case (
    id                        BIGSERIAL PRIMARY KEY,
    case_no                   VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id                BIGINT       NOT NULL REFERENCES furnace (id),
    furnace_no                VARCHAR(64)  NOT NULL,
    maint_no                  VARCHAR(64),
    -- PENDING_CALIBRATION / CALIBRATED / VERIFYING / AWAITING_CERT / CERTIFIED /
    -- REOPENED / CANCELLED
    status                    VARCHAR(24)  NOT NULL DEFAULT 'PENDING_CALIBRATION',
    status_reason             VARCHAR(1000),
    recovery_limit_minutes    INTEGER      NOT NULL DEFAULT 120,
    settled_at                TIMESTAMPTZ  NOT NULL DEFAULT now(),
    recovery_deadline_at      TIMESTAMPTZ,
    current_calibration_id    BIGINT,
    active_certificate_id     BIGINT,
    created_by                VARCHAR(128),
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at                TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_recert_case_furnace ON recert_case (furnace_id, id DESC);

-- ----------------------------------------------------------------------------
-- 校准记录 = 一个校准状态修订，固定一组参数修订（params_json 全量保存）。
-- 同一炉管 revision_no 递增；新修订产生即把旧修订置 SUPERSEDED，其验证全部失效。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS calibration (
    id             BIGSERIAL PRIMARY KEY,
    calibration_no VARCHAR(64)  NOT NULL UNIQUE,
    case_id        BIGINT       NOT NULL REFERENCES recert_case (id),
    furnace_id     BIGINT       NOT NULL REFERENCES furnace (id),
    revision_no    INTEGER      NOT NULL,
    params_json    TEXT         NOT NULL,
    param_summary  VARCHAR(1000),
    -- CURRENT / SUPERSEDED
    status         VARCHAR(16)  NOT NULL DEFAULT 'CURRENT',
    calibrated_by  VARCHAR(128),
    calibrated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (furnace_id, revision_no)
);

-- ----------------------------------------------------------------------------
-- 验证组：判定“同一校准状态下三片是否全部合格”的单位（目标 3 片）。
--   OPEN/TESTING -> PASSED / FAILED；校准被调整 => INVALIDATED；取消 => CANCELLED
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS verification_set (
    id                BIGSERIAL PRIMARY KEY,
    set_no            VARCHAR(64)  NOT NULL UNIQUE,
    case_id           BIGINT       NOT NULL REFERENCES recert_case (id),
    furnace_id        BIGINT       NOT NULL REFERENCES furnace (id),
    calibration_id    BIGINT       NOT NULL REFERENCES calibration (id),
    strategy          VARCHAR(16)  NOT NULL DEFAULT 'SEQUENTIAL', -- PARALLEL / SEQUENTIAL
    target_count      INTEGER      NOT NULL DEFAULT 3,
    -- OPEN / TESTING / PASSED / FAILED / INVALIDATED / CANCELLED
    status            VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    verdict_json      TEXT,
    fail_reason       VARCHAR(1000),
    created_by        VARCHAR(128),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    judged_at         TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_vset_calib ON verification_set (calibration_id);

-- ----------------------------------------------------------------------------
-- 测试台轮次：一轮固定时长（默认 15 分钟），含 1~3 个测试槽位（slot）。
-- 状态 TESTING / COMPLETED / CANCELLED；已启动轮次即使业务取消也不删除，
-- 其计划区间继续占用测试台。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS test_round (
    id                BIGSERIAL PRIMARY KEY,
    round_no          VARCHAR(64)  NOT NULL UNIQUE,
    set_id            BIGINT       NOT NULL REFERENCES verification_set (id),
    case_id           BIGINT       NOT NULL REFERENCES recert_case (id),
    bench_id          BIGINT       NOT NULL REFERENCES test_bench (id),
    bench_no          VARCHAR(64)  NOT NULL,
    round_index       INTEGER      NOT NULL DEFAULT 1,
    round_minutes     INTEGER      NOT NULL DEFAULT 15,
    planned_start     TIMESTAMPTZ  NOT NULL,
    planned_end       TIMESTAMPTZ  NOT NULL,
    -- TESTING / COMPLETED / CANCELLED
    status            VARCHAR(16)  NOT NULL DEFAULT 'TESTING',
    created_by        VARCHAR(128),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_tround_bench_time ON test_round (bench_id, planned_start);
CREATE INDEX IF NOT EXISTS idx_tround_set ON test_round (set_id);

-- ----------------------------------------------------------------------------
-- 测试槽位 = 某片验证片在某轮中的位置与测量结果。
-- result_receipt_no 唯一：同一结果回执重传只核销同一验证片一次。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS test_slot (
    id                  BIGSERIAL PRIMARY KEY,
    slot_no             VARCHAR(64)  NOT NULL UNIQUE,
    round_id            BIGINT       NOT NULL REFERENCES test_round (id),
    set_id              BIGINT       NOT NULL REFERENCES verification_set (id),
    wafer_id            BIGINT       NOT NULL REFERENCES verify_wafer (id),
    wafer_no            VARCHAR(64)  NOT NULL,
    slot_index          INTEGER      NOT NULL DEFAULT 1,
    -- PLACED / RESULTED
    status              VARCHAR(16)  NOT NULL DEFAULT 'PLACED',
    particle_count      INTEGER,
    thickness_nm        NUMERIC(7,3),
    pass_flag           BOOLEAN,
    result_receipt_no   VARCHAR(80)  UNIQUE,
    result_by           VARCHAR(128),
    result_at           TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (round_id, slot_index),
    UNIQUE (wafer_id)
);
CREATE INDEX IF NOT EXISTS idx_tslot_set ON test_slot (set_id);

-- ----------------------------------------------------------------------------
-- 放行凭证（质量签发，带失效条件）。
--   VALID / EXPIRED / REVOKED / INVALIDATED
-- 校准调整或维护单重开都会把相关 VALID 凭证立即置 INVALIDATED。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS release_certificate (
    id                 BIGSERIAL PRIMARY KEY,
    certificate_no     VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id         BIGINT       NOT NULL REFERENCES furnace (id),
    furnace_no         VARCHAR(64)  NOT NULL,
    case_id            BIGINT       REFERENCES recert_case (id),
    calibration_id     BIGINT       REFERENCES calibration (id),
    set_id             BIGINT       REFERENCES verification_set (id),
    set_no             VARCHAR(64),
    status             VARCHAR(16)  NOT NULL DEFAULT 'VALID',
    valid_from         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at         TIMESTAMPTZ  NOT NULL,
    validity_minutes   BIGINT       NOT NULL DEFAULT 1440,
    expiry_condition   VARCHAR(2000),
    issued_by          VARCHAR(128),
    issued_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    invalidated_at     TIMESTAMPTZ,
    invalidated_by     VARCHAR(128),
    invalid_reason     VARCHAR(1000),
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_cert_furnace ON release_certificate (furnace_id, status);
