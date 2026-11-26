package com.example.fabdispatch.recert;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.common.Times;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.todo.TodoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 维修后再认证领域服务。
 *
 * <p>核心规则（虚构认证规则，阈值可经配置覆盖但默认严格按题意）：
 * <ul>
 *   <li>同一校准修订下，必须有 3 片验证片都具备完整结果；缺结果不算通过；</li>
 *   <li>每片须 particle_count &le; 5 且 98 &le; thickness_nm &le; 102（含边界）；</li>
 *   <li>任一不合格 => 该验证组 FAILED，停止放行，需另开新组重测（已耗片不回收）；</li>
 *   <li>产生新校准修订（调整参数）=> 旧校准下全部验证组/结果失效、旧凭证 INVALIDATED；</li>
 *   <li>维护单重开 => 旧凭证 INVALIDATED、未开工指令被资格/凭证复核拦截，
 *       已在运行批次转质量待处置（保留实际加工履历）。</li>
 * </ul>
 */
@Service
public class RecertificationService {

    private final MasterDataDao dao;
    private final Ids ids;
    private final TodoService todoService;
    private final ObjectMapper objectMapper;

    public final int particleMax;
    public final BigDecimal thicknessMin;
    public final BigDecimal thicknessMax;
    public final int requiredPass;
    public final int roundMinutes;
    public final int benchCapacity;
    private final long certValidityMinutes;
    private final int defaultRecoveryLimitMinutes;

    public RecertificationService(MasterDataDao dao, Ids ids, TodoService todoService,
                                  ObjectMapper objectMapper,
                                  @Value("${app.recert.particle-max:5}") int particleMax,
                                  @Value("${app.recert.thickness-min:98}") double thicknessMin,
                                  @Value("${app.recert.thickness-max:102}") double thicknessMax,
                                  @Value("${app.recert.required-pass:3}") int requiredPass,
                                  @Value("${app.recert.round-minutes:15}") int roundMinutes,
                                  @Value("${app.recert.bench-capacity:3}") int benchCapacity,
                                  @Value("${app.recert.cert-validity-minutes:1440}") long certValidityMinutes,
                                  @Value("${app.recert.default-recovery-limit-minutes:120}") int recoveryLimit) {
        this.dao = dao;
        this.ids = ids;
        this.todoService = todoService;
        this.objectMapper = objectMapper;
        this.particleMax = particleMax;
        this.thicknessMin = BigDecimal.valueOf(thicknessMin);
        this.thicknessMax = BigDecimal.valueOf(thicknessMax);
        this.requiredPass = requiredPass;
        this.roundMinutes = roundMinutes;
        this.benchCapacity = benchCapacity;
        this.certValidityMinutes = certValidityMinutes;
        this.defaultRecoveryLimitMinutes = recoveryLimit;
    }

    private static Timestamp ts(OffsetDateTime t) {
        return t == null ? null : Timestamp.from(t.toInstant());
    }

    private static Long lng(Object o) {
        return o == null ? null : ((Number) o).longValue();
    }

    // ================================================================== 规则/总览

    public Map<String, Object> rules() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requiredPassWafers", requiredPass);
        m.put("particleCountMaxInclusive", particleMax);
        m.put("thicknessMinInclusive", thicknessMin);
        m.put("thicknessMaxInclusive", thicknessMax);
        m.put("testRoundMinutes", roundMinutes);
        m.put("benchSlotsPerRound", benchCapacity);
        m.put("parallelEarliestRecoveryMinutes", roundMinutes);
        m.put("sequentialAllPassMinutes", requiredPass * roundMinutes);
        m.put("missingResultCountsAs", "NOT_PASS");
        m.put("note", "同一校准状态下三片均须合格；任一不合格即停止放行；调整校准参数后此前验证全部失效");
        return m;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> overview(String furnaceNo) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", rules());
        out.put("stock", stockSummary());
        out.put("benches", listBenches());
        if (furnaceNo != null && !furnaceNo.isBlank()) {
            var f = dao.requireFurnace(furnaceNo);
            out.put("furnace", furnaceRecertView(f.id()));
            return out;
        }
        List<Map<String, Object>> fs = dao.jdbc().queryForList(
                "SELECT furnace_no AS \"furnaceNo\", name, recert_state AS \"recertState\", " +
                        "active_case_no AS \"activeCaseNo\", qual_version AS \"qualVersion\" " +
                        "FROM furnace ORDER BY id");
        for (Map<String, Object> row : fs) {
            Long fid = dao.jdbc().queryForObject("SELECT id FROM furnace WHERE furnace_no=?",
                    Long.class, row.get("furnaceNo"));
            var cert = fid == null ? null : findUsableCert(fid);
            row.put("usableCertificateNo", cert == null ? null : cert.get("certificate_no"));
            row.put("certificateExpiresAt", cert == null ? null : cert.get("expires_at"));
            row.put("productionAvailable", "NOT_REQUIRED".equals(row.get("recertState")) || cert != null);
        }
        out.put("furnaces", fs);
        return out;
    }

    private Map<String, Object> furnaceRecertView(long furnaceId) {
        Map<String, Object> f = dao.jdbc().queryForMap(
                "SELECT id, furnace_no AS \"furnaceNo\", name, recert_state AS \"recertState\", " +
                        "active_case_no AS \"activeCaseNo\" FROM furnace WHERE id=?", furnaceId);
        var cert = findUsableCert(furnaceId);
        f.put("usableCertificate", cert == null ? null : certView((String) cert.get("certificate_no")));
        f.put("productionAvailable",
                "NOT_REQUIRED".equals(f.get("recertState")) || cert != null);
        return f;
    }

    // ================================================================== 办理单

    @Transactional
    public Map<String, Object> createCase(RecertDtos.CreateCaseRequest req, Actor actor) {
        if (req == null || req.furnaceNo() == null || req.furnaceNo().isBlank()) {
            throw ApiException.badRequest("FURNACE_REQUIRED", "必须提供 furnaceNo");
        }
        var furnace = dao.requireFurnace(req.furnaceNo());
        lockFurnace(furnace.id());

        if (req.maintNo() != null && !req.maintNo().isBlank()) {
            var m = dao.jdbc().queryForList(
                    "SELECT furnace_id FROM maintenance_window WHERE maint_no=?", req.maintNo());
            if (m.isEmpty()) {
                throw ApiException.notFound("MAINT_NOT_FOUND", "维护单不存在: " + req.maintNo());
            }
            if (lng(m.get(0).get("furnace_id")) != furnace.id()) {
                throw ApiException.badRequest("MAINT_FURNACE_MISMATCH",
                        "维护单 " + req.maintNo() + " 不属于炉管 " + req.furnaceNo());
            }
        }
        List<Map<String, Object>> active = dao.jdbc().queryForList(
                "SELECT case_no FROM recert_case WHERE furnace_id=? AND status NOT IN ('REOPENED','CANCELLED') " +
                        "ORDER BY id DESC LIMIT 1", furnace.id());
        if (!active.isEmpty()) {
            throw ApiException.conflict("RECERT_CASE_ALREADY_OPEN",
                    "炉管 " + req.furnaceNo() + " 已有进行中的再认证办理单 "
                            + active.get(0).get("case_no") + "，请继续该单或先取消/待其终结");
        }
        OffsetDateTime settledAt = req.settledAt() != null ? req.settledAt() : OffsetDateTime.now();
        int limit = req.recoveryLimitMinutes() != null && req.recoveryLimitMinutes() > 0
                ? req.recoveryLimitMinutes() : defaultRecoveryLimitMinutes;
        String caseNo = insertCase(furnace.id(), furnace.furnaceNo(), req.maintNo(), settledAt, limit,
                actor.displayName());

        dao.jdbc().update("UPDATE furnace SET recert_state='PENDING_CALIBRATION', active_case_no=?, " +
                "qual_version=qual_version+1 WHERE id=?", caseNo, furnace.id());
        todoService.record("RECERT_REQUIRED", "WARN",
                "维护已结清，机台进入待校准/再认证",
                "炉管 " + furnace.furnaceNo() + " 维护结束后不能直接恢复生产；须完成校准、"
                        + requiredPass + " 片验证并由质量签发放行凭证。恢复时限 " + limit + " 分钟。",
                "RECERT_CASE", caseNo);
        return caseDetail(caseNo);
    }

    /** 维护单结清钩子（幂等：已有未终结办理单则直接返回其号）。 */
    @Transactional
    public String onMaintenanceSettled(long furnaceId, String furnaceNo, String maintNo,
                                       OffsetDateTime settledAt, Integer recoveryLimitMinutes,
                                       String operatorName) {
        List<Map<String, Object>> active = dao.jdbc().queryForList(
                "SELECT case_no FROM recert_case WHERE maint_no=? AND status NOT IN ('REOPENED','CANCELLED') " +
                        "ORDER BY id DESC LIMIT 1", maintNo);
        if (!active.isEmpty()) {
            return (String) active.get(0).get("case_no");
        }
        int limit = recoveryLimitMinutes != null && recoveryLimitMinutes > 0
                ? recoveryLimitMinutes : defaultRecoveryLimitMinutes;
        OffsetDateTime at = settledAt != null ? settledAt : OffsetDateTime.now();
        String caseNo = insertCase(furnaceId, furnaceNo, maintNo, at, limit, operatorName);
        dao.jdbc().update("UPDATE furnace SET recert_state='PENDING_CALIBRATION', active_case_no=? WHERE id=?",
                caseNo, furnaceId);
        todoService.record("RECERT_REQUIRED", "WARN",
                "维护单结清，机台进入待校准",
                "维护单 " + maintNo + " 已结清，炉管 " + furnaceNo + " 须再认证合格并取得放行凭证后才能派工。",
                "RECERT_CASE", caseNo);
        return caseNo;
    }

    private String insertCase(long furnaceId, String furnaceNo, String maintNo,
                              OffsetDateTime settledAt, int limit, String createdBy) {
        String caseNo = ids.next("RCC");
        OffsetDateTime deadline = settledAt.plusMinutes(limit);
        dao.jdbc().update(
                "INSERT INTO recert_case(case_no, furnace_id, furnace_no, maint_no, status, " +
                        "recovery_limit_minutes, settled_at, recovery_deadline_at, created_by) " +
                        "VALUES (?,?,?,?, 'PENDING_CALIBRATION', ?, ?, ?, ?)",
                caseNo, furnaceId, furnaceNo, maintNo, limit, ts(settledAt), ts(deadline), createdBy);
        return caseNo;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listCases(String furnaceNo) {
        String sql = "SELECT c.case_no AS \"caseNo\", c.furnace_no AS \"furnaceNo\", c.maint_no AS \"maintNo\", " +
                "c.status, c.status_reason AS \"statusReason\", " +
                "c.recovery_limit_minutes AS \"recoveryLimitMinutes\", c.settled_at AS \"settledAt\", " +
                "c.recovery_deadline_at AS \"recoveryDeadlineAt\", c.created_by AS \"createdBy\", " +
                "c.created_at AS \"createdAt\" FROM recert_case c ";
        if (furnaceNo != null && !furnaceNo.isBlank()) {
            return dao.jdbc().queryForList(sql + "WHERE c.furnace_no=? ORDER BY c.id DESC LIMIT 200", furnaceNo);
        }
        return dao.jdbc().queryForList(sql + "ORDER BY c.id DESC LIMIT 200");
    }

    @Transactional(readOnly = true)
    public Map<String, Object> caseDetail(String caseNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM recert_case WHERE case_no=?", caseNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("RECERT_CASE_NOT_FOUND", "再认证办理单不存在: " + caseNo);
        }
        Map<String, Object> c = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("caseNo", c.get("case_no"));
        m.put("furnaceNo", c.get("furnace_no"));
        m.put("maintNo", c.get("maint_no"));
        m.put("status", c.get("status"));
        m.put("statusReason", c.get("status_reason"));
        m.put("recoveryLimitMinutes", c.get("recovery_limit_minutes"));
        m.put("settledAt", c.get("settled_at"));
        m.put("recoveryDeadlineAt", c.get("recovery_deadline_at"));
        m.put("createdBy", c.get("created_by"));
        m.put("createdAt", c.get("created_at"));

        long caseId = lng(c.get("id"));
        long furnaceId = lng(c.get("furnace_id"));
        m.put("planning", planning(c));
        m.put("calibrations", dao.jdbc().queryForList(
                "SELECT calibration_no AS \"calibrationNo\", revision_no AS \"revisionNo\", " +
                        "status, param_summary AS \"paramSummary\", params_json AS \"paramsJson\", " +
                        "calibrated_by AS \"calibratedBy\", calibrated_at AS \"calibratedAt\" " +
                        "FROM calibration WHERE case_id=? ORDER BY revision_no", caseId));
        m.put("verificationSets", dao.jdbc().queryForList(
                "SELECT set_no AS \"setNo\", calibration_id AS \"calibrationId\", strategy, " +
                        "target_count AS \"targetCount\", status, fail_reason AS \"failReason\", " +
                        "verdict_json AS \"verdictJson\", created_at AS \"createdAt\", judged_at AS \"judgedAt\" " +
                        "FROM verification_set WHERE case_id=? ORDER BY id", caseId)
                .stream().peek(s -> {
                    Long calibId = lng(s.remove("calibrationId"));
                    if (calibId != null) {
                        s.put("calibrationNo", dao.jdbc().queryForObject(
                                "SELECT calibration_no FROM calibration WHERE id=?", String.class, calibId));
                    }
                    s.put("rounds", roundsOfSet((String) s.get("setNo")));
                }).toList());
        m.put("certificates", dao.jdbc().queryForList(
                "SELECT certificate_no AS \"certificateNo\", status, set_no AS \"setNo\", " +
                        "expires_at AS \"expiresAt\", issued_by AS \"issuedBy\", issued_at AS \"issuedAt\", " +
                        "invalid_reason AS \"invalidReason\" FROM release_certificate WHERE case_id=? ORDER BY id",
                caseId));
        var usable = findUsableCert(furnaceId);
        m.put("usableCertificateNo", usable == null ? null : usable.get("certificate_no"));
        m.put("productionAvailable",
                !"NOT_REQUIRED".equals(c.get("status")) && usable != null);
        m.put("earliestRecoveryAt", earliestRecovery(caseId));
        return m;
    }

    /** 已 PASSED 且属于当前校准的验证组中，最早可取齐结果/恢复生产的时刻（最后一轮计划结束）。 */
    private OffsetDateTime earliestRecovery(long caseId) {
        List<Timestamp> tsList = dao.jdbc().queryForList(
                "SELECT max(r.planned_end) FROM verification_set s " +
                        "JOIN calibration cal ON cal.id=s.calibration_id AND cal.status='CURRENT' " +
                        "JOIN test_round r ON r.set_id=s.id " +
                        "WHERE s.case_id=? AND s.status='PASSED' GROUP BY s.id",
                Timestamp.class, caseId);
        OffsetDateTime best = null;
        for (Timestamp t : tsList) {
            OffsetDateTime o = Times.odt(t);
            if (best == null || o.isBefore(best)) {
                best = o;
            }
        }
        return best;
    }

    private Map<String, Object> planning(Map<String, Object> caseRow) {
        long caseId = lng(caseRow.get("id"));
        int limit = ((Number) caseRow.get("recovery_limit_minutes")).intValue();
        Long inStock = dao.jdbc().queryForObject("SELECT count(*) FROM verify_wafer WHERE status='IN_STOCK'",
                Long.class);
        Long issuedHere = dao.jdbc().queryForObject(
                "SELECT count(*) FROM verify_wafer WHERE case_no=? AND status='ISSUED'",
                Long.class, caseRow.get("case_no"));
        long usable = (inStock == null ? 0 : inStock) + (issuedHere == null ? 0 : issuedHere);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("stockInStock", inStock);
        p.put("issuedToThisCaseUninvested", issuedHere);
        p.put("usableWafersNow", usable);
        p.put("recoveryLimitMinutes", limit);

        Map<String, Object> parallel = new LinkedHashMap<>();
        parallel.put("placeAllAtOnce", requiredPass);
        parallel.put("rounds", 1);
        parallel.put("benchMinutes", roundMinutes);
        parallel.put("earliestRecoveryMinutes", roundMinutes);
        parallel.put("wafersConsumedIfAllPass", requiredPass);
        parallel.put("wafersConsumedOnFirstFailure", requiredPass);
        parallel.put("feasible", usable >= requiredPass);
        parallel.put("meetsRecoveryLimit", roundMinutes <= limit);
        p.put("parallel", parallel);

        Map<String, Object> sequential = new LinkedHashMap<>();
        sequential.put("perRound", 1);
        sequential.put("roundsIfAllPass", requiredPass);
        sequential.put("benchMinutesIfAllPass", requiredPass * roundMinutes);
        sequential.put("earliestRecoveryMinutes", requiredPass * roundMinutes);
        sequential.put("wafersConsumedIfAllPass", requiredPass);
        sequential.put("wafersConsumedOnFirstFailure", 1);
        sequential.put("feasible", usable >= requiredPass);
        sequential.put("meetsRecoveryLimit", requiredPass * roundMinutes <= limit);
        p.put("sequential", sequential);

        String recommended;
        if (usable < requiredPass) {
            recommended = "RESTOCK_VERIFICATION_WAFER";
        } else if (limit < roundMinutes) {
            recommended = "IMPOSSIBLE_WITHIN_RECOVERY_LIMIT";
        } else if (limit < requiredPass * roundMinutes) {
            recommended = "PARALLEL";
        } else if (usable <= requiredPass) {
            // 库存仅够一次三片：逐片虽能在首片失败时只耗 1 片，但失败后需补料才能另开三片组
            recommended = "SEQUENTIAL_BUT_RESTOCK_AFTER_ANY_FAILURE";
        } else {
            recommended = "SEQUENTIAL";
        }
        p.put("recommendedStrategy", recommended);
        return p;
    }

    @Transactional
    public Map<String, Object> cancelCase(String caseNo, RecertDtos.CancelRequest req, Actor actor) {
        Map<String, Object> c = lockCaseByNo(caseNo);
        long caseId = lng(c.get("id"));
        long furnaceId = lng(c.get("furnace_id"));
        lockFurnace(furnaceId);
        String st = (String) c.get("status");
        if ("REOPENED".equals(st) || "CANCELLED".equals(st)) {
            throw ApiException.conflict("CASE_NOT_CANCELLABLE", "办理单已处于终态 " + st);
        }
        String reason = req == null ? null : req.reason();
        // 只停止后续投片：办理单/未终结验证组置 CANCELLED。
        dao.jdbc().update("UPDATE recert_case SET status='CANCELLED', status_reason=?, updated_at=now() WHERE id=?",
                "工程师取消后续投片: " + reason, caseId);
        dao.jdbc().update("UPDATE verification_set SET status='CANCELLED' WHERE case_id=? " +
                "AND status IN ('OPEN','TESTING')", caseId);
        // 已启动轮次保留 TESTING/COMPLETED，不释放测试台；已投入验证片保持 TESTING/USED，不回收。
        dao.jdbc().update("UPDATE furnace SET recert_state='PENDING_CALIBRATION' WHERE id=? " +
                "AND recert_state NOT IN ('MAINTENANCE_REOPENED')", furnaceId);
        return caseDetail(caseNo);
    }

    // ================================================================== 校准

    @Transactional
    public Map<String, Object> addCalibration(String caseNo, RecertDtos.CalibrationRequest req, Actor actor) {
        Map<String, Object> c = lockCaseByNo(caseNo);
        long caseId = lng(c.get("id"));
        long furnaceId = lng(c.get("furnace_id"));
        lockFurnace(furnaceId);
        ensureCaseOpen(c);

        int nextRev = nextRevision(furnaceId);
        Map<String, Object> params = req != null && req.parameters() != null && !req.parameters().isEmpty()
                ? new LinkedHashMap<>(req.parameters()) : defaultParams(nextRev);
        String json;
        try {
            json = objectMapper.writeValueAsString(params);
        } catch (Exception e) {
            throw ApiException.badRequest("BAD_PARAMETERS", "参数无法序列化为 JSON: " + e.getMessage());
        }
        String calibNo = ids.next("CAL");
        OffsetDateTime at = req != null && req.calibratedAt() != null ? req.calibratedAt() : OffsetDateTime.now();
        String summary = summarizeParams(params);
        dao.jdbc().update(
                "INSERT INTO calibration(calibration_no, case_id, furnace_id, revision_no, params_json, " +
                        "param_summary, status, calibrated_by, calibrated_at) " +
                        "VALUES (?,?,?,?,?,?, 'CURRENT', ?, ?)",
                calibNo, caseId, furnaceId, nextRev, json, summary, actor.displayName(), ts(at));
        Long calibId = dao.jdbc().queryForObject("SELECT id FROM calibration WHERE calibration_no=?",
                Long.class, calibNo);

        // 新修订 = 调整参数：旧校准全部 SUPERSEDED，其验证组 INVALIDATED（此前全部验证失效）
        List<String> oldSetNos = dao.jdbc().queryForList(
                "UPDATE verification_set SET status='INVALIDATED' WHERE furnace_id=? AND calibration_id<>? " +
                        "AND status NOT IN ('INVALIDATED','CANCELLED') RETURNING set_no",
                String.class, furnaceId, calibId);
        dao.jdbc().update("UPDATE calibration SET status='SUPERSEDED' WHERE furnace_id=? AND id<>?",
                furnaceId, calibId);

        Invalidation inv = invalidateQualification(furnaceId, "CALIBRATION_REVISED",
                "校准参数已调整为新修订 " + calibNo + "（rev " + nextRev + "），旧校准下全部验证与凭证失效",
                actor, null);

        dao.jdbc().update("UPDATE recert_case SET current_calibration_id=?, status='CALIBRATED', " +
                        "status_reason=NULL, updated_at=now() WHERE id=?", calibId, caseId);
        dao.jdbc().update("UPDATE furnace SET recert_state='CALIBRATED' WHERE id=?", furnaceId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("calibrationNo", calibNo);
        out.put("revisionNo", nextRev);
        out.put("parameters", params);
        out.put("paramSummary", summary);
        out.put("calibratedAt", at);
        out.put("invalidatedVerificationSetNos", oldSetNos);
        out.put("invalidatedCertificateNos", inv.certNos());
        out.put("heldLotNos", inv.heldLotNos());
        out.put("message", "新校准修订已固定；此前全部验证结果与凭证失效，需在新校准下重新完成三片验证");
        return out;
    }

    private int nextRevision(long furnaceId) {
        Integer max = dao.jdbc().queryForObject(
                "SELECT coalesce(max(revision_no),0)+1 FROM calibration WHERE furnace_id=?",
                Integer.class, furnaceId);
        return max == null ? 1 : max;
    }

    private Map<String, Object> defaultParams(int rev) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("temperatureOffsetC", 1.5);
        p.put("gasFlowSccm", 200);
        p.put("pressureTorr", 0.98);
        p.put("powerW", 1200);
        p.put("calibrationKit", "CK-OX-STD");
        p.put("revision", rev);
        return p;
    }

    private String summarizeParams(Map<String, Object> params) {
        StringBuilder sb = new StringBuilder();
        params.forEach((k, v) -> {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(k).append('=').append(v);
        });
        String s = sb.toString();
        return s.length() > 900 ? s.substring(0, 900) : s;
    }

    // ================================================================== 验证片库存/领用

    @Transactional
    public Map<String, Object> addWafers(RecertDtos.AddWafersRequest req, Actor actor) {
        if (req == null) {
            throw ApiException.badRequest("EMPTY_REQUEST", "请求体为空");
        }
        List<String> nos = new ArrayList<>();
        if (req.waferNos() != null && !req.waferNos().isEmpty()) {
            nos.addAll(req.waferNos());
        } else {
            int qty = req.quantity() == null ? 0 : req.quantity();
            if (qty <= 0 || qty > 500) {
                throw ApiException.badRequest("BAD_QUANTITY", "quantity 需在 1~500，或显式传 waferNos");
            }
            String prefix = req.prefix() == null || req.prefix().isBlank() ? "VP" : req.prefix().trim();
            for (int i = 0; i < qty; i++) {
                nos.add(prefix + "-" + ids.next("W"));
            }
        }
        String type = req.waferType() == null || req.waferType().isBlank() ? "VP-STD" : req.waferType();
        for (String no : nos) {
            try {
                dao.jdbc().update("INSERT INTO verify_wafer(wafer_no, wafer_type, status) VALUES (?,?, 'IN_STOCK')",
                        no, type);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                throw ApiException.conflict("WAFER_NO_EXISTS", "验证片编号已存在: " + no);
            }
        }
        return Map.of("created", nos.size(), "waferNos", nos, "stock", stockSummary());
    }

    public Map<String, Object> stockSummary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("inStock", countWafers("status='IN_STOCK'"));
        m.put("issued", countWafers("status='ISSUED'"));
        m.put("testing", countWafers("status='TESTING'"));
        m.put("used", countWafers("status='USED'"));
        m.put("nonReturnableInvested", countWafers("status IN ('TESTING','USED')"));
        return m;
    }

    private long countWafers(String where) {
        Long n = dao.jdbc().queryForObject("SELECT count(*) FROM verify_wafer WHERE " + where, Long.class);
        return n == null ? 0 : n;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listWafers(String status) {
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)) {
            return dao.jdbc().queryForList(
                    "SELECT wafer_no AS \"waferNo\", wafer_type AS \"waferType\", status, " +
                            "furnace_no AS \"furnaceNo\", case_no AS \"caseNo\", issued_at AS \"issuedAt\", " +
                            "invested_at AS \"investedAt\" FROM verify_wafer ORDER BY id DESC LIMIT 300");
        }
        return dao.jdbc().queryForList(
                "SELECT wafer_no AS \"waferNo\", wafer_type AS \"waferType\", status, " +
                        "furnace_no AS \"furnaceNo\", case_no AS \"caseNo\", issued_at AS \"issuedAt\", " +
                        "invested_at AS \"investedAt\" FROM verify_wafer WHERE status=? ORDER BY id DESC LIMIT 300",
                status.toUpperCase());
    }

    @Transactional
    public Map<String, Object> issueWafers(RecertDtos.IssueWafersRequest req, Actor actor) {
        if (req == null || req.caseNo() == null || req.caseNo().isBlank()) {
            throw ApiException.badRequest("CASE_NO_REQUIRED", "领用必须提供 caseNo");
        }
        Map<String, Object> c = lockCaseByNo(req.caseNo());
        long furnaceId = lng(c.get("furnace_id"));
        lockFurnace(furnaceId);
        ensureCaseOpen(c);

        List<Map<String, Object>> wafers = resolveWafersForIssue(req, req.caseNo());
        List<String> nos = new ArrayList<>();
        for (Map<String, Object> w : wafers) {
            nos.add((String) w.get("wafer_no"));
            dao.jdbc().update("UPDATE verify_wafer SET status='ISSUED', case_no=?, furnace_no=?, issued_at=now() " +
                    "WHERE id=?", req.caseNo(), c.get("furnace_no"), w.get("id"));
        }
        return Map.of("issued", nos.size(), "waferNos", nos, "caseNo", req.caseNo(),
                "note", "领用未投入的验证片仍可用于后续送测；一旦投入测试则不可回收入库",
                "stock", stockSummary());
    }

    private List<Map<String, Object>> resolveWafersForIssue(RecertDtos.IssueWafersRequest req, String caseNo) {
        if (req.waferNos() != null && !req.waferNos().isEmpty()) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (String no : req.waferNos()) {
                var rows = dao.jdbc().queryForList(
                        "SELECT id, wafer_no, status FROM verify_wafer WHERE wafer_no=? FOR UPDATE", no);
                if (rows.isEmpty()) {
                    throw ApiException.notFound("WAFER_NOT_FOUND", "验证片不存在: " + no);
                }
                if (!"IN_STOCK".equals(rows.get(0).get("status"))) {
                    throw ApiException.conflict("WAFER_NOT_AVAILABLE",
                            "验证片 " + no + " 状态 " + rows.get(0).get("status") + "，不能领用（仅 IN_STOCK 可领用）");
                }
                out.add(rows.get(0));
            }
            return out;
        }
        int qty = req.quantity() == null ? 3 : req.quantity();
        if (qty <= 0 || qty > requiredPass) {
            throw ApiException.badRequest("BAD_ISSUE_QTY", "单次领用数量需在 1~" + requiredPass);
        }
        List<Map<String, Object>> picked = dao.jdbc().queryForList(
                "SELECT id, wafer_no, status FROM verify_wafer WHERE status='IN_STOCK' " +
                        "ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED", qty);
        if (picked.size() < qty) {
            throw ApiException.conflict("INSUFFICIENT_VERIFICATION_WAFER",
                    "验证片库存不足：需要 " + qty + "，可用 IN_STOCK 仅 " + picked.size()
                            + "；请先 POST /api/recertification/stock/wafers 补料");
        }
        return picked;
    }

    // ================================================================== 投放 / 测试台轮次

    @Transactional
    public Map<String, Object> place(String caseNo, RecertDtos.PlacementRequest req, Actor actor) {
        if (req == null) {
            throw ApiException.badRequest("EMPTY_REQUEST", "请求体为空");
        }
        Map<String, Object> c = lockCaseByNo(caseNo);
        long caseId = lng(c.get("id"));
        long furnaceId = lng(c.get("furnace_id"));
        Map<String, Object> furnace = lockFurnace(furnaceId);
        ensureCaseOpen(c);

        // 1) 校准必须是当前修订
        long calibId = resolveCurrentCalibrationId(c, req.calibrationNo());

        // 2) 决定本片数量与策略
        int n = decidePlacementCount(req);
        String strategy = decideStrategy(req, n);

        // 3) 找/建验证组（统一加锁 case->set 顺序）
        long setId = resolveOrCreateSet(c, caseId, furnaceId, calibId, strategy, req.newVerificationSet(), actor);
        Map<String, Object> setRow = lockSet(setId);
        ensureSetAllowsPlacement(setRow, n);

        // 4) 解析并锁定验证片（ISSUED 本单 或 IN_STOCK 自动领用），投入即不可回收
        List<Long> waferIds = resolveWafersForPlacement(req.waferNos(), n, caseNo, c.get("furnace_no"));

        // 5) 测试台 + 15 分钟轮次 + 区间占用校验
        Map<String, Object> bench = resolveBench(req.benchNo());
        long benchId = lng(bench.get("id"));
        OffsetDateTime start = req.startAt() != null ? req.startAt() : OffsetDateTime.now();
        int mins = lng(bench.get("round_minutes")) == null ? roundMinutes
                : ((Number) bench.get("round_minutes")).intValue();
        OffsetDateTime end = start.plusMinutes(mins);
        assertBenchFree(benchId, (String) bench.get("bench_no"), start, end);

        int roundIndex = nextRoundIndex(setId);
        String roundNo = ids.next("TBR");
        dao.jdbc().update(
                "INSERT INTO test_round(round_no, set_id, case_id, bench_id, bench_no, round_index, " +
                        "round_minutes, planned_start, planned_end, status, created_by) " +
                        "VALUES (?,?,?,?,?,?,?, ?,?, 'TESTING', ?)",
                roundNo, setId, caseId, benchId, bench.get("bench_no"), roundIndex, mins,
                ts(start), ts(end), actor.displayName());
        Long roundId = dao.jdbc().queryForObject("SELECT id FROM test_round WHERE round_no=?", Long.class, roundNo);

        int baseSlot = currentSlotCount(setId);
        List<Map<String, Object>> slots = new ArrayList<>();
        List<String> invested = new ArrayList<>();
        for (int i = 0; i < waferIds.size(); i++) {
            Long wid = waferIds.get(i);
            Map<String, Object> w = dao.jdbc().queryForMap(
                    "SELECT wafer_no FROM verify_wafer WHERE id=?", wid);
            String waferNo = (String) w.get("wafer_no");
            String slotNo = ids.next("SLT");
            int slotIndex = baseSlot + i + 1;
            dao.jdbc().update(
                    "INSERT INTO test_slot(slot_no, round_id, set_id, wafer_id, wafer_no, slot_index, status) " +
                            "VALUES (?,?,?,?,?,?, 'PLACED')",
                    slotNo, roundId, setId, wid, waferNo, slotIndex);
            // 投入 = 不可回收的临界点
            dao.jdbc().update("UPDATE verify_wafer SET status='TESTING', case_no=?, furnace_no=?, invested_at=now() " +
                    "WHERE id=?", caseNo, c.get("furnace_no"), wid);
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("slotNo", slotNo);
            s.put("slotIndex", slotIndex);
            s.put("waferNo", waferNo);
            slots.add(s);
            invested.add(waferNo);
        }

        dao.jdbc().update("UPDATE verification_set SET status='TESTING' WHERE id=? AND status='OPEN'", setId);
        dao.jdbc().update("UPDATE recert_case SET status='VERIFYING', updated_at=now() WHERE id=?", caseId);
        dao.jdbc().update("UPDATE furnace SET recert_state='VERIFYING' WHERE id=?", furnaceId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("caseNo", caseNo);
        out.put("setNo", setRow.get("set_no"));
        out.put("roundNo", roundNo);
        out.put("roundIndex", roundIndex);
        out.put("benchNo", bench.get("bench_no"));
        out.put("roundMinutes", mins);
        out.put("plannedStart", start);
        out.put("plannedEnd", end);
        out.put("slots", slots);
        out.put("investedWaferNos", invested);
        out.put("consumedWaferNos", invested);
        out.put("waferReturnable", false);
        out.put("message", n + " 片已投入测试台 " + bench.get("bench_no") + "，本轮 " + mins
                + " 分钟后可取结果；验证片一经投入不可回收入库");
        return out;
    }

    private long resolveCurrentCalibrationId(Map<String, Object> c, String calibrationNoHint) {
        long caseId = lng(c.get("id"));
        if (calibrationNoHint != null && !calibrationNoHint.isBlank()) {
            var rows = dao.jdbc().queryForList(
                    "SELECT id, status, case_id FROM calibration WHERE calibration_no=?", calibrationNoHint);
            if (rows.isEmpty()) {
                throw ApiException.notFound("CALIBRATION_NOT_FOUND", "校准记录不存在: " + calibrationNoHint);
            }
            Map<String, Object> cal = rows.get(0);
            if (lng(cal.get("case_id")) != caseId) {
                throw ApiException.badRequest("CALIBRATION_CASE_MISMATCH",
                        "校准 " + calibrationNoHint + " 不属于本办理单");
            }
            if (!"CURRENT".equals(cal.get("status"))) {
                throw ApiException.conflict("CALIBRATION_SUPERSEDED",
                        "校准 " + calibrationNoHint + " 已被新修订取代；调整参数后旧验证全部失效，请使用当前校准");
            }
            return lng(cal.get("id"));
        }
        Object cur = c.get("current_calibration_id");
        if (cur == null) {
            List<Map<String, Object>> curRows = dao.jdbc().queryForList(
                    "SELECT id FROM calibration WHERE case_id=? AND status='CURRENT' ORDER BY revision_no DESC LIMIT 1",
                    caseId);
            if (curRows.isEmpty()) {
                throw ApiException.conflict("CALIBRATION_REQUIRED",
                        "请先记录校准（固定一组参数修订），再投放验证片");
            }
            return lng(curRows.get(0).get("id"));
        }
        long calibId = lng(cur);
        String status = dao.jdbc().queryForObject("SELECT status FROM calibration WHERE id=?",
                String.class, calibId);
        if (!"CURRENT".equals(status)) {
            throw ApiException.conflict("CALIBRATION_SUPERSEDED", "当前校准已被取代，请使用最新校准修订");
        }
        return calibId;
    }

    private int decidePlacementCount(RecertDtos.PlacementRequest req) {
        if (req.waferNos() != null && !req.waferNos().isEmpty()) {
            int n = req.waferNos().size();
            if (n < 1 || n > benchCapacity) {
                throw ApiException.badRequest("BAD_PLACEMENT_COUNT",
                        "每轮可同时测试 1~" + benchCapacity + " 片，收到 " + n);
            }
            return n;
        }
        if (req.waferCount() != null) {
            int n = req.waferCount();
            if (n < 1 || n > benchCapacity) {
                throw ApiException.badRequest("BAD_PLACEMENT_COUNT", "每轮片数须在 1~" + benchCapacity);
            }
            return n;
        }
        String s = req.strategy() == null ? "" : req.strategy().trim().toUpperCase();
        if ("PARALLEL".equals(s)) {
            return requiredPass;
        }
        // 默认逐片，便于“首片失败只耗一片”
        return 1;
    }

    private String decideStrategy(RecertDtos.PlacementRequest req, int n) {
        if (req.strategy() != null && !req.strategy().isBlank()) {
            String s = req.strategy().trim().toUpperCase();
            if (!List.of("PARALLEL", "SEQUENTIAL").contains(s)) {
                throw ApiException.badRequest("BAD_STRATEGY", "strategy 仅支持 PARALLEL / SEQUENTIAL");
            }
            return s;
        }
        return n >= requiredPass ? "PARALLEL" : "SEQUENTIAL";
    }

    private long resolveOrCreateSet(Map<String, Object> c, long caseId, long furnaceId, long calibId,
                                     String strategy, Boolean forceNew, Actor actor) {
        boolean newSet = Boolean.TRUE.equals(forceNew);
        if (!newSet) {
            List<Map<String, Object>> latest = dao.jdbc().queryForList(
                    "SELECT id FROM verification_set WHERE case_id=? ORDER BY id DESC LIMIT 1", caseId);
            if (!latest.isEmpty()) {
                return lng(latest.get(0).get("id"));
            }
        }
        String setNo = ids.next("VFS");
        dao.jdbc().update(
                "INSERT INTO verification_set(set_no, case_id, furnace_id, calibration_id, strategy, " +
                        "target_count, status, created_by) VALUES (?,?,?,?,?, ?, 'OPEN', ?)",
                setNo, caseId, furnaceId, calibId, strategy, requiredPass, actor.displayName());
        return dao.jdbc().queryForObject("SELECT id FROM verification_set WHERE set_no=?", Long.class, setNo);
    }

    private void ensureSetAllowsPlacement(Map<String, Object> setRow, int adding) {
        String st = (String) setRow.get("status");
        switch (st) {
            case "FAILED" -> throw ApiException.conflict("VERIFICATION_SET_FAILED",
                    "验证组 " + setRow.get("set_no") + " 已有不合格片，按规则停止放行/投片；"
                            + "请以 newVerificationSet=true 另开新组并投 " + requiredPass + " 片重新验证（已耗片不回收）");
            case "PASSED" -> throw ApiException.conflict("VERIFICATION_SET_ALREADY_PASSED",
                    "验证组 " + setRow.get("set_no") + " 已三片全合格，无需再投片，请由质量签发凭证");
            case "INVALIDATED" -> throw ApiException.conflict("VERIFICATION_SET_INVALIDATED",
                    "验证组 " + setRow.get("set_no") + " 因校准参数调整已失效；请在当前校准下以 "
                            + "newVerificationSet=true 新开验证组");
            case "CANCELLED" -> throw ApiException.conflict("VERIFICATION_SET_CANCELLED",
                    "验证组 " + setRow.get("set_no") + " 已取消，取消后停止后续投片；如需重测请新开验证组");
            default -> {
            }
        }
        Integer slots = dao.jdbc().queryForObject("SELECT count(*) FROM test_slot WHERE set_id=?",
                Integer.class, lng(setRow.get("id")));
        int have = slots == null ? 0 : slots;
        if (have + adding > requiredPass) {
            throw ApiException.conflict("VERIFICATION_SET_FULL",
                    "同一验证组只需 " + requiredPass + " 片：已投 " + have + "，本次 " + adding
                            + " 将超出；如首轮只投 1 片则继续逐片投到 3 片，失败后请新开组");
        }
    }

    private List<Long> resolveWafersForPlacement(List<String> explicitNos, int n, String caseNo, Object furnaceNo) {
        List<Long> ids = new ArrayList<>();
        if (explicitNos != null && !explicitNos.isEmpty()) {
            if (explicitNos.size() != n) {
                // n 已由 waferNos.size 决定，理论不会发生
                throw ApiException.badRequest("WAFER_COUNT_MISMATCH", "waferNos 数量与投放数不一致");
            }
            for (String no : explicitNos) {
                var rows = dao.jdbc().queryForList(
                        "SELECT id, status, case_no FROM verify_wafer WHERE wafer_no=? FOR UPDATE", no);
                if (rows.isEmpty()) {
                    throw ApiException.notFound("WAFER_NOT_FOUND", "验证片不存在: " + no
                            + "（可 POST /api/recertification/stock/wafers 入库）");
                }
                Map<String, Object> w = rows.get(0);
                String st = (String) w.get("status");
                if ("TESTING".equals(st) || "USED".equals(st)) {
                    throw ApiException.conflict("WAFER_ALREADY_INVESTED",
                            "验证片 " + no + " 已投入/核销（" + st + "），不可重复投放或回收");
                }
                if ("ISSUED".equals(st) && w.get("case_no") != null && !caseNo.equals(w.get("case_no"))) {
                    throw ApiException.conflict("WAFER_HELD_BY_OTHER_CASE",
                            "验证片 " + no + " 已领用至其它办理单 " + w.get("case_no"));
                }
                // IN_STOCK 或 ISSUED 本单均可投入
                ids.add(lng(w.get("id")));
            }
            return ids;
        }
        // 自动选片：优先本单 ISSUED 未投入，其次全局 IN_STOCK
        List<Long> issued = dao.jdbc().queryForList(
                "SELECT id FROM verify_wafer WHERE status='ISSUED' AND case_no=? ORDER BY id " +
                        "LIMIT ? FOR UPDATE SKIP LOCKED", Long.class, caseNo, n);
        ids.addAll(issued);
        if (ids.size() < n) {
            List<Long> stock = dao.jdbc().queryForList(
                    "SELECT id FROM verify_wafer WHERE status='IN_STOCK' ORDER BY id " +
                            "LIMIT ? FOR UPDATE SKIP LOCKED", Long.class, n - ids.size());
            ids.addAll(stock);
        }
        if (ids.size() < n) {
            throw ApiException.conflict("INSUFFICIENT_VERIFICATION_WAFER",
                    "可投入验证片不足：本次需 " + n + "，可从本单已领用或库存取得 " + ids.size()
                            + "；请补料后再投。注意已投入片不可回收。");
        }
        return ids;
    }

    private Map<String, Object> resolveBench(String benchNoHint) {
        if (benchNoHint != null && !benchNoHint.isBlank()) {
            var rows = dao.jdbc().queryForList("SELECT * FROM test_bench WHERE bench_no=? AND enabled=TRUE FOR UPDATE",
                    benchNoHint);
            if (rows.isEmpty()) {
                throw ApiException.notFound("BENCH_NOT_FOUND", "测试台不存在或未启用: " + benchNoHint);
            }
            return rows.get(0);
        }
        var rows = dao.jdbc().queryForList("SELECT * FROM test_bench WHERE enabled=TRUE ORDER BY id LIMIT 1 FOR UPDATE");
        if (rows.isEmpty()) {
            throw ApiException.conflict("NO_TEST_BENCH", "没有可用测试台");
        }
        return rows.get(0);
    }

    private void assertBenchFree(long benchId, String benchNo, OffsetDateTime start, OffsetDateTime end) {
        List<Map<String, Object>> overlap = dao.jdbc().queryForList(
                "SELECT round_no FROM test_round WHERE bench_id=? AND status<>'CANCELLED' " +
                        "AND planned_start < ? AND planned_end > ? LIMIT 1",
                benchId, ts(end), ts(start));
        if (!overlap.isEmpty()) {
            throw ApiException.conflict("BENCH_SLOT_CONFLICT",
                    "测试台 " + benchNo + " 在 " + start + "~" + end + " 与轮次 "
                            + overlap.get(0).get("round_no") + " 时间重叠；每轮 " + roundMinutes
                            + " 分钟，请安排到不重叠时段（已在测轮次即使取消也继续占用到本轮结束）");
        }
    }

    private int nextRoundIndex(long setId) {
        Integer n = dao.jdbc().queryForObject("SELECT coalesce(max(round_index),0)+1 FROM test_round WHERE set_id=?",
                Integer.class, setId);
        return n == null ? 1 : n;
    }

    private int currentSlotCount(long setId) {
        Integer n = dao.jdbc().queryForObject("SELECT count(*) FROM test_slot WHERE set_id=?",
                Integer.class, setId);
        return n == null ? 0 : n;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listBenches() {
        return dao.jdbc().queryForList(
                "SELECT bench_no AS \"benchNo\", name, capacity_slots AS \"capacitySlots\", " +
                        "round_minutes AS \"roundMinutes\", enabled FROM test_bench ORDER BY id");
    }

    @Transactional
    public Map<String, Object> createBench(String benchNo, String name, Integer capacitySlots,
                                            Integer roundMinutes, Actor actor) {
        if (benchNo == null || benchNo.isBlank()) {
            throw ApiException.badRequest("BENCH_NO_REQUIRED", "必须提供 benchNo");
        }
        int cap = capacitySlots == null ? benchCapacity : capacitySlots;
        if (cap < 1 || cap > 3) {
            throw ApiException.badRequest("BAD_BENCH_CAPACITY", "测试台每轮可同时测试 1~3 片");
        }
        int mins = roundMinutes == null ? this.roundMinutes : roundMinutes;
        if (mins <= 0) {
            throw ApiException.badRequest("BAD_ROUND_MINUTES", "roundMinutes 必须为正");
        }
        try {
            dao.jdbc().update("INSERT INTO test_bench(bench_no, name, capacity_slots, round_minutes) " +
                    "VALUES (?,?,?,?)", benchNo, name == null ? benchNo : name, cap, mins);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("BENCH_NO_EXISTS", "测试台编号已存在: " + benchNo);
        }
        return dao.jdbc().queryForMap(
                "SELECT bench_no AS \"benchNo\", name, capacity_slots AS \"capacitySlots\", " +
                        "round_minutes AS \"roundMinutes\", enabled FROM test_bench WHERE bench_no=?", benchNo);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> benchOccupancy(String benchNo, OffsetDateTime from, OffsetDateTime to) {
        var b = dao.jdbc().queryForList("SELECT id, bench_no, name FROM test_bench WHERE bench_no=?", benchNo);
        if (b.isEmpty()) {
            throw ApiException.notFound("BENCH_NOT_FOUND", "测试台不存在: " + benchNo);
        }
        long benchId = lng(b.get(0).get("id"));
        String sql = "SELECT r.id AS \"id\", r.round_no AS \"roundNo\", r.set_id AS \"setId\", r.status, " +
                "r.round_index AS \"roundIndex\", r.planned_start AS \"plannedStart\", " +
                "r.planned_end AS \"plannedEnd\", " +
                "(SELECT count(*) FROM test_slot s WHERE s.round_id=r.id) AS \"slotCount\", " +
                "(SELECT count(*) FROM test_slot s WHERE s.round_id=r.id AND s.status='RESULTED') " +
                "AS \"resultedCount\" FROM test_round r WHERE r.bench_id=? ";
        List<Map<String, Object>> rounds;
        if (from != null && to != null) {
            rounds = dao.jdbc().queryForList(sql + "AND r.planned_start < ? AND r.planned_end > ? " +
                    "ORDER BY r.planned_start", benchId, ts(to), ts(from));
        } else {
            rounds = dao.jdbc().queryForList(sql + "ORDER BY r.planned_start DESC LIMIT 100", benchId);
        }
        for (Map<String, Object> r : rounds) {
            Long rid = lng(r.get("id"));
            Long sid = lng(r.remove("setId"));
            r.remove("id");
            if (sid != null) {
                r.put("setNo", dao.jdbc().queryForObject("SELECT set_no FROM verification_set WHERE id=?",
                        String.class, sid));
            }
            if (rid != null) {
                r.put("slots", dao.jdbc().queryForList(
                        "SELECT slot_no AS \"slotNo\", slot_index AS \"slotIndex\", wafer_no AS \"waferNo\", " +
                                "status, particle_count AS \"particleCount\", thickness_nm AS \"thicknessNm\", " +
                                "pass_flag AS \"pass\" FROM test_slot WHERE round_id=? ORDER BY slot_index", rid));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("benchNo", benchNo);
        out.put("roundMinutes", roundMinutes);
        out.put("capacitySlots", benchCapacity);
        out.put("rounds", rounds);
        return out;
    }

    public List<Map<String, Object>> roundsOfSet(String setNo) {
        return dao.jdbc().queryForList(
                "SELECT r.round_no AS \"roundNo\", r.bench_no AS \"benchNo\", r.round_index AS \"roundIndex\", " +
                        "r.round_minutes AS \"roundMinutes\", r.planned_start AS \"plannedStart\", " +
                        "r.planned_end AS \"plannedEnd\", r.status, " +
                        "(SELECT count(*) FROM test_slot s WHERE s.round_id=r.id) AS \"slotCount\", " +
                        "(SELECT count(*) FROM test_slot s WHERE s.round_id=r.id AND s.status='RESULTED') " +
                        "AS \"resultedCount\" " +
                        "FROM test_round r JOIN verification_set vs ON vs.id=r.set_id " +
                        "WHERE vs.set_no=? ORDER BY r.round_index", setNo);
    }

    // ================================================================== 结果回执（幂等）+ 判定

    @Transactional
    public Map<String, Object> receiveResults(String roundNo, RecertDtos.ResultRequest req, Actor actor) {
        if (req == null || req.results() == null || req.results().isEmpty()) {
            throw ApiException.badRequest("RESULTS_REQUIRED",
                    "必须提供 results 列表（每项含 slotNo 或 waferNo、particleCount、thicknessNm）");
        }
        var roundRows = dao.jdbc().queryForList("SELECT * FROM test_round WHERE round_no=?", roundNo);
        if (roundRows.isEmpty()) {
            throw ApiException.notFound("ROUND_NOT_FOUND", "测试轮次不存在: " + roundNo);
        }
        Map<String, Object> round = roundRows.get(0);
        long setId = lng(round.get("set_id"));
        long caseId = lng(round.get("case_id"));
        Map<String, Object> caseRow = dao.jdbc().queryForMap("SELECT * FROM recert_case WHERE id=?", caseId);
        lockFurnace(lng(caseRow.get("furnace_id")));
        lockCaseByNo((String) caseRow.get("case_no"));
        lockSet(setId);

        OffsetDateTime resultAt = req.resultAt() != null ? req.resultAt() : OffsetDateTime.now();
        List<Map<String, Object>> lineResults = new ArrayList<>();
        boolean anyNew = false;

        for (RecertDtos.SlotResult item : req.results()) {
            Map<String, Object> slot = resolveSlot(roundNo, round, item);
            long slotId = lng(slot.get("id"));
            String slotReceipt = item.receiptNo() != null && !item.receiptNo().isBlank()
                    ? item.receiptNo().trim()
                    : (req.receiptNo() != null && !req.receiptNo().isBlank() ? req.receiptNo().trim() : null);
            if (slotReceipt == null) {
                throw ApiException.badRequest("RECEIPT_NO_REQUIRED",
                        "结果回执必须带 receiptNo（行内或顶层），用于重复回执幂等核销");
            }

            // 已核销：同号重传 => duplicate，不再产生第二次效果；异号 => 409
            String existingReceipt = (String) slot.get("result_receipt_no");
            if ("RESULTED".equals(slot.get("status")) || existingReceipt != null) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("slotNo", slot.get("slot_no"));
                line.put("waferNo", slot.get("wafer_no"));
                if (slotReceipt.equals(existingReceipt)) {
                    line.put("duplicate", true);
                    line.put("message", "重复结果回执，只核销同一验证片一次，未重复计数");
                    line.put("pass", slot.get("pass_flag"));
                    lineResults.add(line);
                    continue;
                }
                throw ApiException.conflict("RESULT_ALREADY_RECORDED",
                        "槽位 " + slot.get("slot_no") + "（验证片 " + slot.get("wafer_no")
                                + "）已用另一回执 " + existingReceipt + " 核销；同片不可用不同回执重复写结果");
            }

            // 回执号全局唯一：防止同号核销到另一片
            List<Map<String, Object>> receiptOwner = dao.jdbc().queryForList(
                    "SELECT slot_no FROM test_slot WHERE result_receipt_no=?", slotReceipt);
            if (!receiptOwner.isEmpty()) {
                throw ApiException.conflict("RECEIPT_NO_CONFLICT",
                        "结果回执号 " + slotReceipt + " 已用于槽位 "
                                + receiptOwner.get(0).get("slot_no") + "；重复回执请原样重传");
            }

            if (item.particleCount() == null || item.thicknessNm() == null) {
                throw ApiException.badRequest("RESULT_VALUE_REQUIRED",
                        "槽位 " + slot.get("slot_no") + " 缺少 particleCount 或 thicknessNm；缺结果不算通过");
            }
            boolean pass = item.particleCount() <= particleMax
                    && item.thicknessNm().compareTo(thicknessMin) >= 0
                    && item.thicknessNm().compareTo(thicknessMax) <= 0;

            dao.jdbc().update(
                    "UPDATE test_slot SET status='RESULTED', particle_count=?, thickness_nm=?, pass_flag=?, " +
                            "result_receipt_no=?, result_by=?, result_at=? WHERE id=?",
                    item.particleCount(), item.thicknessNm(), pass, slotReceipt,
                    actor.displayName(), ts(resultAt), slotId);
            dao.jdbc().update("UPDATE verify_wafer SET status='USED' WHERE id=?", slot.get("wafer_id"));
            anyNew = true;

            Map<String, Object> line = new LinkedHashMap<>();
            line.put("slotNo", slot.get("slot_no"));
            line.put("waferNo", slot.get("wafer_no"));
            line.put("receiptNo", slotReceipt);
            line.put("duplicate", false);
            line.put("particleCount", item.particleCount());
            line.put("thicknessNm", item.thicknessNm());
            line.put("pass", pass);
            if (!pass) {
                List<String> reasons = new ArrayList<>();
                if (item.particleCount() > particleMax) {
                    reasons.add("颗粒数 " + item.particleCount() + ">" + particleMax);
                }
                if (item.thicknessNm().compareTo(thicknessMin) < 0
                        || item.thicknessNm().compareTo(thicknessMax) > 0) {
                    reasons.add("膜厚 " + item.thicknessNm() + " 不在 " + thicknessMin + "~" + thicknessMax);
                }
                line.put("failReasons", reasons);
            }
            lineResults.add(line);
        }

        // 若本轮所有槽位都已结果 => 轮次 COMPLETED
        Integer unresulted = dao.jdbc().queryForObject(
                "SELECT count(*) FROM test_slot WHERE round_id=? AND status<>'RESULTED'",
                Integer.class, lng(round.get("id")));
        if (unresulted != null && unresulted == 0) {
            dao.jdbc().update("UPDATE test_round SET status='COMPLETED' WHERE id=?", round.get("id"));
        }

        Map<String, Object> verdict = evaluateAndPersistSet(setId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("roundNo", roundNo);
        out.put("duplicate", !anyNew);
        out.put("results", lineResults);
        out.put("verdict", verdict);
        return out;
    }

    private Map<String, Object> resolveSlot(String roundNo, Map<String, Object> round, RecertDtos.SlotResult item) {
        if (item.slotNo() != null && !item.slotNo().isBlank()) {
            var rows = dao.jdbc().queryForList("SELECT * FROM test_slot WHERE slot_no=? AND round_id=? FOR UPDATE",
                    item.slotNo(), round.get("id"));
            if (rows.isEmpty()) {
                throw ApiException.badRequest("SLOT_NOT_IN_ROUND",
                        "槽位 " + item.slotNo() + " 不属于轮次 " + roundNo);
            }
            return rows.get(0);
        }
        if (item.waferNo() != null && !item.waferNo().isBlank()) {
            var rows = dao.jdbc().queryForList("SELECT * FROM test_slot WHERE wafer_no=? AND round_id=? FOR UPDATE",
                    item.waferNo(), round.get("id"));
            if (rows.isEmpty()) {
                throw ApiException.badRequest("WAFER_NOT_IN_ROUND",
                        "验证片 " + item.waferNo() + " 不在轮次 " + roundNo + " 中");
            }
            return rows.get(0);
        }
        throw ApiException.badRequest("SLOT_REF_REQUIRED", "每条结果必须提供 slotNo 或 waferNo");
    }

    /** 重新计算并持久化验证组判定。 */
    @Transactional
    public Map<String, Object> judgeSet(String setNo) {
        var rows = dao.jdbc().queryForList("SELECT id FROM verification_set WHERE set_no=?", setNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("SET_NOT_FOUND", "验证组不存在: " + setNo);
        }
        long setId = lng(rows.get(0).get("id"));
        lockSet(setId);
        return evaluateAndPersistSet(setId);
    }

    private Map<String, Object> evaluateAndPersistSet(long setId) {
        String adminStatus = dao.jdbc().queryForObject("SELECT status FROM verification_set WHERE id=?",
                String.class, setId);
        boolean administrativelyClosed = "INVALIDATED".equals(adminStatus) || "CANCELLED".equals(adminStatus);
        List<Map<String, Object>> slots = dao.jdbc().queryForList(
                "SELECT slot_no, wafer_no, status, particle_count, thickness_nm, pass_flag " +
                        "FROM test_slot WHERE set_id=? ORDER BY slot_index", setId);
        int total = slots.size();
        int resulted = 0;
        int pass = 0;
        int fail = 0;
        List<String> failWafers = new ArrayList<>();
        for (Map<String, Object> s : slots) {
            if ("RESULTED".equals(s.get("status"))) {
                resulted++;
                Boolean pf = (Boolean) s.get("pass_flag");
                if (Boolean.TRUE.equals(pf)) {
                    pass++;
                } else if (Boolean.FALSE.equals(pf)) {
                    fail++;
                    failWafers.add((String) s.get("wafer_no"));
                }
            }
        }
        int pending = total - resulted;
        // “缺结果”按题目口径：距同一校准下 requiredPass 片完整结果还缺几片（不是仅指已占位未回报）
        int missing = Math.max(0, requiredPass - resulted);
        String verdict;
        String failReason = null;
        if (fail > 0) {
            verdict = "FAILED";
            failReason = "验证片 " + failWafers + " 不合格（颗粒数须≤" + particleMax
                    + "，膜厚须 " + thicknessMin + "~" + thicknessMax + "），停止放行";
        } else if (total >= requiredPass && pending == 0 && pass >= requiredPass) {
            verdict = "PASSED";
        } else {
            verdict = "INCOMPLETE";
        }

        Map<String, Object> v = new LinkedHashMap<>();
        v.put("verdict", verdict);
        v.put("requiredPassWafers", requiredPass);
        v.put("slots", total);
        v.put("resulted", resulted);
        v.put("pass", pass);
        v.put("fail", fail);
        v.put("pendingResults", pending);
        v.put("missingResults", missing);
        v.put("failWafers", failWafers);
        v.put("rule", "三片均有完整结果且全部合格才 PASSED；缺结果不是通过；任一不合格即 FAILED");
        if (administrativelyClosed) {
            // 校准调整失效 / 业务取消的组，不因补录结果而“复活”为 PASSED/FAILED
            v.put("administrativeStatus", adminStatus);
            v.put("effective", false);
        }

        String json;
        try {
            json = objectMapper.writeValueAsString(v);
        } catch (Exception e) {
            json = null;
        }

        String setNo = dao.jdbc().queryForObject("SELECT set_no FROM verification_set WHERE id=?",
                String.class, setId);
        if (administrativelyClosed) {
            dao.jdbc().update("UPDATE verification_set SET verdict_json=? WHERE id=?", json, setId);
        } else if ("FAILED".equals(verdict)) {
            dao.jdbc().update("UPDATE verification_set SET status='FAILED', fail_reason=?, verdict_json=?, " +
                    "judged_at=now() WHERE id=?", failReason, json, setId);
            Long caseId = dao.jdbc().queryForObject("SELECT case_id FROM verification_set WHERE id=?",
                    Long.class, setId);
            todoService.record("VERIFICATION_FAILED", "ERROR",
                    "验证片结果不合格，停止放行",
                    "验证组 " + setNo + "：" + failReason + "。须另开新组重测，已投入片不回收。",
                    "VERIFICATION_SET", setNo);
        } else if ("PASSED".equals(verdict)) {
            dao.jdbc().update("UPDATE verification_set SET status='PASSED', fail_reason=NULL, verdict_json=?, " +
                    "judged_at=now() WHERE id=?", json, setId);
            Long caseId = dao.jdbc().queryForObject("SELECT case_id FROM verification_set WHERE id=?",
                    Long.class, setId);
            Long furnaceId = dao.jdbc().queryForObject("SELECT furnace_id FROM verification_set WHERE id=?",
                    Long.class, setId);
            if (caseId != null) {
                dao.jdbc().update("UPDATE recert_case SET status='AWAITING_CERT', updated_at=now() WHERE id=?",
                        caseId);
            }
            if (furnaceId != null) {
                dao.jdbc().update("UPDATE furnace SET recert_state='AWAITING_CERT' WHERE id=?", furnaceId);
            }
        } else {
            dao.jdbc().update("UPDATE verification_set SET verdict_json=? WHERE id=?", json, setId);
        }
        return v;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getSet(String setNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM verification_set WHERE set_no=?", setNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("SET_NOT_FOUND", "验证组不存在: " + setNo);
        }
        Map<String, Object> s = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("setNo", s.get("set_no"));
        m.put("status", s.get("status"));
        m.put("strategy", s.get("strategy"));
        m.put("targetCount", s.get("target_count"));
        m.put("failReason", s.get("fail_reason"));
        m.put("verdictJson", s.get("verdict_json"));
        m.put("calibrationNo", dao.jdbc().queryForObject("SELECT calibration_no FROM calibration WHERE id=?",
                String.class, s.get("calibration_id")));
        m.put("rounds", roundsOfSet(setNo));
        m.put("slots", dao.jdbc().queryForList(
                "SELECT slot_no AS \"slotNo\", slot_index AS \"slotIndex\", wafer_no AS \"waferNo\", status, " +
                        "particle_count AS \"particleCount\", thickness_nm AS \"thicknessNm\", " +
                        "pass_flag AS \"pass\", result_receipt_no AS \"resultReceiptNo\" " +
                        "FROM test_slot WHERE set_id=? ORDER BY slot_index", s.get("id")));
        return m;
    }

    // ================================================================== 放行凭证

    @Transactional
    public Map<String, Object> issueCertificate(RecertDtos.CertificateRequest req, Actor actor) {
        if (req == null || req.verificationSetNo() == null || req.verificationSetNo().isBlank()) {
            throw ApiException.badRequest("SET_NO_REQUIRED",
                    "签发凭证必须提供 verificationSetNo（三片全合格的验证组）");
        }
        var setRows = dao.jdbc().queryForList("SELECT * FROM verification_set WHERE set_no=? FOR UPDATE",
                req.verificationSetNo());
        if (setRows.isEmpty()) {
            throw ApiException.notFound("SET_NOT_FOUND", "验证组不存在: " + req.verificationSetNo());
        }
        Map<String, Object> set = setRows.get(0);
        long setId = lng(set.get("id"));
        long calibId = lng(set.get("calibration_id"));
        long caseId = lng(set.get("case_id"));
        long furnaceId = lng(set.get("furnace_id"));
        lockFurnace(furnaceId);
        Map<String, Object> caseRow = lockCaseById(caseId);

        // 1) 旧结果防护优先：验证组绑定的校准必须仍是当前修订。
        //    调整参数后旧校准下的结果一律不能用于签发（即使旧组曾三片全合格）。
        String calibStatus = dao.jdbc().queryForObject("SELECT status FROM calibration WHERE id=?",
                String.class, calibId);
        if (!"CURRENT".equals(calibStatus)) {
            todoService.record("STALE_CERT_SUBMISSION", "ERROR",
                    "放行签发被拒：使用了旧校准的结果",
                    "验证组 " + req.verificationSetNo() + " 基于已失效的旧校准；调整参数后此前验证全部失效，"
                            + "必须在当前校准下重新完成三片验证。",
                    "VERIFICATION_SET", req.verificationSetNo());
            throw ApiException.conflict("STALE_CALIBRATION_RESULTS",
                    "验证组 " + req.verificationSetNo() + " 的校准已被新参数修订取代，旧结果无效，"
                            + "不能据此签发凭证；请在当前校准下重新验证三片");
        }
        // 客户端若显式传 calibrationNo，也必须与验证组所用校准一致
        if (req.calibrationNo() != null && !req.calibrationNo().isBlank()) {
            String currentCalNo = dao.jdbc().queryForObject("SELECT calibration_no FROM calibration WHERE id=?",
                    String.class, calibId);
            if (!req.calibrationNo().equals(currentCalNo)) {
                throw ApiException.conflict("STALE_CALIBRATION_RESULTS",
                        "提交的 calibrationNo " + req.calibrationNo() + " 与合格验证组所用校准 "
                                + currentCalNo + " 不一致，疑似使用旧结果");
            }
        }

        // 2) 必须真的三片全合格（缺结果/不合格都不行）
        Map<String, Object> verdict = evaluateAndPersistSet(setId);
        if (!"PASSED".equals(verdict.get("verdict")) || !"PASSED".equals(
                dao.jdbc().queryForObject("SELECT status FROM verification_set WHERE id=?", String.class, setId))) {
            todoService.record("STALE_CERT_SUBMISSION", "ERROR",
                    "放行签发被拒：验证组未达到三片全合格",
                    "质量人员尝试以验证组 " + req.verificationSetNo() + " 签发，但判定为 "
                            + verdict.get("verdict") + "（缺结果 " + verdict.get("missingResults")
                            + "，不合格 " + verdict.get("fail") + "）。",
                    "VERIFICATION_SET", req.verificationSetNo());
            throw ApiException.conflict("VERIFICATION_NOT_PASSED",
                    "验证组 " + req.verificationSetNo() + " 未达到“同一校准下三片全部合格”，判定 "
                            + verdict.get("verdict") + "；缺结果不是通过，不能签发凭证");
        }

        // 3) 维护单/办理单不得处于重开等非开放状态
        ensureCaseOpen(caseRow);
        String maintNo = (String) caseRow.get("maint_no");
        if (maintNo != null) {
            String mst = dao.jdbc().queryForObject("SELECT status FROM maintenance_window WHERE maint_no=?",
                    String.class, maintNo);
            if (mst != null && List.of("IN_PROGRESS", "REOPENED", "SCHEDULED").contains(mst)
                    && !"COMPLETED".equals(mst)) {
                throw ApiException.conflict("MAINTENANCE_REOPENED",
                        "维护单 " + maintNo + " 当前状态 " + mst + "（已重新打开/未结清），"
                                + "旧校准凭证不可用于新开工，不能签发新凭证");
            }
        }

        // 4) 作废旧凭证，签发新凭证（带失效条件）
        dao.jdbc().update("UPDATE release_certificate SET status='INVALIDATED', invalidated_at=now(), " +
                "invalid_reason='被新凭证取代' WHERE furnace_id=? AND status='VALID'", furnaceId);

        long validityMin = req.validityMinutes() != null && req.validityMinutes() > 0
                ? req.validityMinutes() : certValidityMinutes;
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime expires = req.expiresAt() != null ? req.expiresAt() : now.plusMinutes(validityMin);
        String certNo = ids.next("CERT");
        String condition = "凭证自签发至 " + expires + " 前有效；出现下列任一情形立即失效且不得用于新开工："
                + "(1)校准参数调整产生新校准修订；(2)关联维护单被重新打开；(3)质量撤销；"
                + "(4)超过有效期。已在运行批次不被抹掉，转质量待处置。";
        dao.jdbc().update(
                "INSERT INTO release_certificate(certificate_no, furnace_id, furnace_no, case_id, " +
                        "calibration_id, set_id, set_no, status, valid_from, expires_at, validity_minutes, " +
                        "expiry_condition, issued_by) VALUES (?,?,?,?,?,?,?, 'VALID', ?,?,?,?,?)",
                certNo, furnaceId, caseRow.get("furnace_no"),
                caseId, calibId, setId, req.verificationSetNo(),
                ts(now), ts(expires),
                req.expiresAt() != null ? java.time.Duration.between(now, expires).toMinutes() : validityMin,
                condition, actor.displayName());

        Long certId = dao.jdbc().queryForObject("SELECT id FROM release_certificate WHERE certificate_no=?",
                Long.class, certNo);
        dao.jdbc().update("UPDATE recert_case SET active_certificate_id=?, status='CERTIFIED', updated_at=now() WHERE id=?",
                certId, caseId);
        dao.jdbc().update("UPDATE furnace SET recert_state='CERTIFIED', active_case_no=? WHERE id=?",
                caseRow.get("case_no"), furnaceId);

        Map<String, Object> out = certView(certNo);
        out.put("message", "放行凭证已签发；生产派工/开工必须引用当前有效凭证，不能只看维护单已关闭");
        return out;
    }

    @Transactional
    public Map<String, Object> revokeCertificate(String certNo, RecertDtos.RevokeRequest req, Actor actor) {
        var rows = dao.jdbc().queryForList("SELECT * FROM release_certificate WHERE certificate_no=? FOR UPDATE",
                certNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("CERT_NOT_FOUND", "凭证不存在: " + certNo);
        }
        Map<String, Object> cert = rows.get(0);
        if (!"VALID".equals(cert.get("status"))) {
            throw ApiException.conflict("CERT_NOT_VALID", "凭证当前状态 " + cert.get("status") + "，无需撤销");
        }
        String reason = req == null || req.reason() == null ? "质量撤销" : req.reason();
        dao.jdbc().update("UPDATE release_certificate SET status='REVOKED', invalidated_at=now(), " +
                "invalidated_by=?, invalid_reason=? WHERE id=?", actor.displayName(), reason, cert.get("id"));
        dao.jdbc().update("UPDATE furnace SET recert_state='CERTIFICATE_REVOKED' WHERE id=?", cert.get("furnace_id"));
        todoService.record("CERTIFICATE_REVOKED", "ERROR", "质量撤销放行凭证",
                "凭证 " + certNo + " 被撤销：" + reason + "；该机台不得新开工。",
                "CERTIFICATE", certNo);
        return certView(certNo);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> certView(String certNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM release_certificate WHERE certificate_no=?", certNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("CERT_NOT_FOUND", "凭证不存在: " + certNo);
        }
        return certRowToView(rows.get(0));
    }

    private Map<String, Object> certRowToView(Map<String, Object> c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("certificateNo", c.get("certificate_no"));
        m.put("furnaceNo", c.get("furnace_no"));
        m.put("setNo", c.get("set_no"));
        m.put("status", c.get("status"));
        m.put("validFrom", c.get("valid_from"));
        m.put("expiresAt", c.get("expires_at"));
        m.put("validityMinutes", c.get("validity_minutes"));
        m.put("expiryCondition", c.get("expiry_condition"));
        m.put("invalidIf", List.of(
                "CALIBRATION_REVISED: 校准参数调整并产生新校准修订",
                "MAINTENANCE_REOPENED: 关联维护单被重新打开",
                "QUALITY_REVOKED: 质量人员撤销凭证",
                "EXPIRED: 超过 expiresAt 有效期"));
        m.put("issuedBy", c.get("issued_by"));
        m.put("issuedAt", c.get("issued_at"));
        m.put("invalidatedAt", c.get("invalidated_at"));
        m.put("invalidatedBy", c.get("invalidated_by"));
        m.put("invalidReason", c.get("invalid_reason"));
        var check = evaluateCert(c, lng(c.get("furnace_id")));
        m.put("currentlyUsable", check.ok());
        if (!check.ok()) {
            m.put("unusableCode", check.code());
        }
        return m;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listCertificates(String furnaceNo) {
        if (furnaceNo != null && !furnaceNo.isBlank()) {
            return dao.jdbc().queryForList(
                    "SELECT certificate_no AS \"certificateNo\", furnace_no AS \"furnaceNo\", status, " +
                            "set_no AS \"setNo\", expires_at AS \"expiresAt\", issued_by AS \"issuedBy\", " +
                            "issued_at AS \"issuedAt\", invalid_reason AS \"invalidReason\" " +
                            "FROM release_certificate WHERE furnace_no=? ORDER BY id DESC LIMIT 200", furnaceNo);
        }
        return dao.jdbc().queryForList(
                "SELECT certificate_no AS \"certificateNo\", furnace_no AS \"furnaceNo\", status, " +
                        "set_no AS \"setNo\", expires_at AS \"expiresAt\", issued_by AS \"issuedBy\", " +
                        "issued_at AS \"issuedAt\", invalid_reason AS \"invalidReason\" " +
                        "FROM release_certificate ORDER BY id DESC LIMIT 200");
    }

    // ================================================================== 派工集成

    public record CertCheck(boolean ok, String code, String message, String certificateNo) {
    }

    /** 确认派工时调用：受限机台必须解析出当前有效凭证；显式引用凭证时必须有效。返回快照凭证号。 */
    @Transactional
    public String requireCertNoForConfirm(long furnaceId, String hintCertNo) {
        Map<String, Object> f = dao.jdbc().queryForMap(
                "SELECT furnace_no, recert_state FROM furnace WHERE id=?", furnaceId);
        String furnaceNo = (String) f.get("furnace_no");
        String state = (String) f.get("recert_state");

        if (hintCertNo != null && !hintCertNo.isBlank()) {
            var rows = dao.jdbc().queryForList("SELECT * FROM release_certificate WHERE certificate_no=?",
                    hintCertNo.trim());
            CertCheck chk = rows.isEmpty()
                    ? new CertCheck(false, "CERTIFICATE_NOT_FOUND", "凭证不存在: " + hintCertNo, hintCertNo)
                    : evaluateCert(rows.get(0), furnaceId);
            if (!chk.ok()) {
                String todoNo = todoService.record("CERTIFICATE_BLOCKED_DISPATCH", "ERROR",
                        "派工引用的放行凭证无效",
                        "炉管 " + furnaceNo + " 确认派工时引用凭证 " + hintCertNo + " 校验未过："
                                + chk.message(), "CERTIFICATE", hintCertNo);
                throw ApiException.conflict(chk.code(), chk.message() + "（异常待办 " + todoNo + "）");
            }
            return hintCertNo.trim();
        }

        if ("NOT_REQUIRED".equals(state)) {
            return null;
        }
        Map<String, Object> cert = findUsableCert(furnaceId);
        if (cert == null) {
            String todoNo = todoService.record("CERTIFICATE_REQUIRED", "ERROR",
                    "再认证未完成/凭证失效，生产派工被拒",
                    "炉管 " + furnaceNo + " 当前再认证状态 " + state
                            + "，无有效放行凭证；维护单关闭不等于可生产，须完成校准+三片验证+质量签发。",
                    "FURNACE", furnaceNo);
            throw ApiException.conflict("CERTIFICATE_REQUIRED",
                    "炉管 " + furnaceNo + " 维护后再认证未完成或放行凭证已失效（状态 " + state
                            + "），不能确认派工；请先取得有效放行凭证（待办 " + todoNo + "）");
        }
        return (String) cert.get("certificate_no");
    }

    /** 开工前复核快照凭证仍有效。NOT_REQUIRED 机台直接放行。 */
    @Transactional(readOnly = true)
    public CertCheck checkCertForStart(long furnaceId, String snapshotCertNo) {
        Map<String, Object> f = dao.jdbc().queryForMap(
                "SELECT recert_state FROM furnace WHERE id=?", furnaceId);
        String state = (String) f.get("recert_state");
        if (snapshotCertNo != null && !snapshotCertNo.isBlank()) {
            var rows = dao.jdbc().queryForList("SELECT * FROM release_certificate WHERE certificate_no=?",
                    snapshotCertNo);
            if (rows.isEmpty()) {
                return new CertCheck(false, "CERTIFICATE_NOT_FOUND",
                        "开工复核：引用凭证 " + snapshotCertNo + " 不存在", snapshotCertNo);
            }
            return evaluateCert(rows.get(0), furnaceId);
        }
        if ("NOT_REQUIRED".equals(state)) {
            return new CertCheck(true, null, null, null);
        }
        Map<String, Object> cert = findUsableCert(furnaceId);
        if (cert == null) {
            return new CertCheck(false, "CERTIFICATE_REQUIRED",
                    "开工复核：炉管再认证状态 " + state + " 且无有效放行凭证", null);
        }
        return new CertCheck(true, null, null, (String) cert.get("certificate_no"));
    }

    private Map<String, Object> findUsableCert(long furnaceId) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM release_certificate WHERE furnace_id=? AND status='VALID' ORDER BY id DESC LIMIT 1",
                furnaceId);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> cert = rows.get(0);
        return evaluateCert(cert, furnaceId).ok() ? cert : null;
    }

    private CertCheck evaluateCert(Map<String, Object> cert, long expectedFurnaceId) {
        String no = (String) cert.get("certificate_no");
        if (cert == null) {
            return new CertCheck(false, "CERTIFICATE_INVALID", "凭证不存在", no);
        }
        if (lng(cert.get("furnace_id")) != expectedFurnaceId) {
            return new CertCheck(false, "CERTIFICATE_FURNACE_MISMATCH",
                    "凭证 " + no + " 不属于当前炉管", no);
        }
        String status = (String) cert.get("status");
        if ("REVOKED".equals(status)) {
            return new CertCheck(false, "CERTIFICATE_REVOKED",
                    "凭证 " + no + " 已被质量撤销：" + cert.get("invalid_reason"), no);
        }
        if ("INVALIDATED".equals(status)) {
            return new CertCheck(false, "CERTIFICATE_INVALIDATED",
                    "凭证 " + no + " 已失效：" + cert.get("invalid_reason"), no);
        }
        if ("EXPIRED".equals(status)) {
            return new CertCheck(false, "CERTIFICATE_EXPIRED", "凭证 " + no + " 已过期", no);
        }
        OffsetDateTime exp = Times.odt(cert.get("expires_at"));
        if (exp != null && exp.isBefore(OffsetDateTime.now())) {
            return new CertCheck(false, "CERTIFICATE_EXPIRED",
                    "凭证 " + no + " 已于 " + exp + " 过期", no);
        }
        Object calibId = cert.get("calibration_id");
        if (calibId != null) {
            String calStatus = dao.jdbc().queryForObject("SELECT status FROM calibration WHERE id=?",
                    String.class, lng(calibId));
            if (!"CURRENT".equals(calStatus)) {
                return new CertCheck(false, "CERTIFICATE_STALE_CALIBRATION",
                        "凭证 " + no + " 对应的校准修订已被参数调整取代，不能用于新开工", no);
            }
        }
        return new CertCheck(true, null, null, no);
    }

    // ================================================================== 失效 + 在制批次转质量待处置

    public record Invalidation(List<String> certNos, List<String> heldLotNos, List<String> holdNos) {
    }

    /**
     * 使炉管当前 VALID 凭证失效、提升资格版本，并把正在运行(IN_RUN)的批次转质量待处置。
     * 不删除/回滚任何实际加工履历。被校准调整与维护单重开共用。
     */
    @Transactional
    public Invalidation invalidateQualification(long furnaceId, String reasonCode, String reason,
                                                 Actor actor, String refMaintNo) {
        List<String> certNos = dao.jdbc().queryForList(
                "SELECT certificate_no FROM release_certificate WHERE furnace_id=? AND status='VALID' FOR UPDATE",
                String.class, furnaceId);
        if (!certNos.isEmpty()) {
            dao.jdbc().update("UPDATE release_certificate SET status='INVALIDATED', invalidated_at=now(), " +
                    "invalidated_by=?, invalid_reason=? WHERE furnace_id=? AND status='VALID'",
                    actor == null ? "SYSTEM" : actor.displayName(), reasonCode + ": " + reason, furnaceId);
            todoService.record("CERTIFICATE_INVALIDATED", "ERROR",
                    "旧校准/维护对应放行凭证已失效",
                    "炉管 id=" + furnaceId + " 凭证 " + certNos + " 因 " + reasonCode + " 失效：" + reason
                            + "。不可用于新开工。", "FURNACE", String.valueOf(furnaceId));
        }
        dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", furnaceId);

        // 正在运行的批次 => 质量待处置（镜像 QualityService.pauseInRun，保留实际加工）
        List<Map<String, Object>> running = dao.jdbc().queryForList(
                "SELECT frl.id AS frl_id, frl.run_id, fr.run_no, l.id AS lot_id, l.lot_no " +
                        "FROM furnace_run fr " +
                        "JOIN furnace_run_lot frl ON frl.run_id=fr.id AND frl.binding_active=TRUE " +
                        "JOIN lot l ON l.id=frl.lot_id " +
                        "WHERE fr.furnace_id=? AND fr.status='RUNNING' AND l.dispatch_status='IN_RUN'",
                furnaceId);
        List<String> heldLots = new ArrayList<>();
        List<String> holdNos = new ArrayList<>();
        for (Map<String, Object> b : running) {
            String lotNo = (String) b.get("lot_no");
            long lotId = lng(b.get("lot_id"));
            String holdNo = ids.next("QH");
            String holdReason = reasonCode + "：" + reason
                    + "。该批已实际加工部分保留，转质量待处置，不得抹掉履历。";
            dao.jdbc().update(
                    "INSERT INTO quality_hold(hold_no, lot_id, run_id, run_lot_id, hold_type, reason, created_by) " +
                            "VALUES (?,?,?,?, 'IN_RUN_PAUSE', ?, ?)",
                    holdNo, lotId, b.get("run_id"), b.get("frl_id"), holdReason,
                    actor == null ? "SYSTEM" : actor.displayName());
            dao.jdbc().update("UPDATE lot SET dispatch_status='PAUSED_HELD', open_hold_count=open_hold_count+1, " +
                    "qual_version=qual_version+1, updated_at=now() WHERE id=? AND dispatch_status='IN_RUN'", lotId);
            dao.jdbc().update("UPDATE furnace_run_lot SET status='PAUSED_HELD' WHERE id=?", b.get("frl_id"));
            todoService.record("LOT_PAUSED_IN_FURNACE", "ERROR",
                    "再认证资格失效，在制批次转质量待处置",
                    "批次 " + lotNo + " 在炉次 " + b.get("run_no") + " 运行中，因 " + reasonCode
                            + " 转质量待处置；实际加工已保留，须质量处置后才能继续/完工。",
                    "HOLD", holdNo);
            heldLots.add(lotNo);
            holdNos.add(holdNo);
        }
        return new Invalidation(certNos, heldLots, holdNos);
    }

    /** 维护单重新打开的领域效果：办理单 REOPENED、炉管状态、凭证失效、在制批次待处置。 */
    @Transactional
    public Map<String, Object> applyMaintenanceReopened(long furnaceId, String furnaceNo, String maintNo,
                                                         String reason, Actor actor) {
        Invalidation inv = invalidateQualification(furnaceId, "MAINTENANCE_REOPENED",
                "维护单 " + maintNo + " 被设备工程师重新打开：" + reason, actor, maintNo);
        dao.jdbc().update("UPDATE recert_case SET status='REOPENED', status_reason=?, updated_at=now() " +
                "WHERE maint_no=? AND status NOT IN ('REOPENED','CANCELLED')",
                "维护单重新打开: " + reason, maintNo);
        dao.jdbc().update("UPDATE furnace SET recert_state='MAINTENANCE_REOPENED' WHERE id=?", furnaceId);
        todoService.record("MAINTENANCE_REOPENED", "ERROR",
                "维护单重新打开，再认证/凭证冻结",
                "维护单 " + maintNo + " 重新打开，炉管 " + furnaceNo
                        + " 旧校准对应凭证不可用于新开工；未开工旧指令将被拒绝，在制批次转质量待处置。",
                "MAINT", maintNo);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("maintNo", maintNo);
        out.put("furnaceNo", furnaceNo);
        out.put("invalidatedCertificateNos", inv.certNos());
        out.put("heldLotNos", inv.heldLotNos());
        out.put("qualityHoldNos", inv.holdNos());
        out.put("note", "旧凭证已不可用于新开工；已运行批次保留加工并进入质量待处置");
        return out;
    }

    // ================================================================== 行锁/小工具

    private Map<String, Object> lockFurnace(long furnaceId) {
        var rows = dao.jdbc().queryForList("SELECT * FROM furnace WHERE id=? FOR UPDATE", furnaceId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("FURNACE_NOT_FOUND", "炉管 id=" + furnaceId + " 不存在");
        }
        return rows.get(0);
    }

    private Map<String, Object> lockCaseByNo(String caseNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM recert_case WHERE case_no=? FOR UPDATE", caseNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("RECERT_CASE_NOT_FOUND", "再认证办理单不存在: " + caseNo);
        }
        return rows.get(0);
    }

    private Map<String, Object> lockCaseById(long caseId) {
        var rows = dao.jdbc().queryForList("SELECT * FROM recert_case WHERE id=? FOR UPDATE", caseId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("RECERT_CASE_NOT_FOUND", "再认证办理单 id=" + caseId + " 不存在");
        }
        return rows.get(0);
    }

    private Map<String, Object> lockSet(long setId) {
        var rows = dao.jdbc().queryForList("SELECT * FROM verification_set WHERE id=? FOR UPDATE", setId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("SET_NOT_FOUND", "验证组 id=" + setId + " 不存在");
        }
        return rows.get(0);
    }

    private void ensureCaseOpen(Map<String, Object> c) {
        String st = (String) c.get("status");
        if ("REOPENED".equals(st)) {
            throw ApiException.conflict("RECERT_CASE_REOPENED",
                    "办理单 " + c.get("case_no") + " 因维护单重新打开已终结冻结；维护单重新结清后会生成新办理单");
        }
        if ("CANCELLED".equals(st)) {
            throw ApiException.conflict("RECERT_CASE_CANCELLED",
                    "办理单 " + c.get("case_no") + " 已取消；请重新发起再认证办理");
        }
    }
}
