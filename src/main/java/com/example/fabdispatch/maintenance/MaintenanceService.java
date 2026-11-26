package com.example.fabdispatch.maintenance;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.recert.RecertificationService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class MaintenanceService {

    private final MasterDataDao dao;
    private final Ids ids;
    private final RecertificationService recertification;

    public MaintenanceService(MasterDataDao dao, Ids ids, RecertificationService recertification) {
        this.dao = dao;
        this.ids = ids;
        this.recertification = recertification;
    }

    public record MaintenanceRequest(String furnaceNo, OffsetDateTime startAt, OffsetDateTime endAt,
                                    String reason) {
    }

    @Transactional
    public Map<String, Object> create(MaintenanceRequest req, Actor actor) {
        if (req == null || req.furnaceNo() == null || req.startAt() == null || req.endAt() == null) {
            throw ApiException.badRequest("INVALID_MAINTENANCE", "furnaceNo/startAt/endAt 均必填");
        }
        if (!req.endAt().isAfter(req.startAt())) {
            throw ApiException.badRequest("BAD_TIME_RANGE", "endAt 必须晚于 startAt");
        }
        var f = dao.requireFurnace(req.furnaceNo());
        String maintNo = ids.next("MT");
        dao.jdbc().update("INSERT INTO maintenance_window(maint_no, furnace_id, start_at, end_at, reason, " +
                        "status, created_by) VALUES (?,?,?,?,?, 'SCHEDULED', ?)",
                maintNo, f.id(),
                java.sql.Timestamp.from(req.startAt().toInstant()),
                java.sql.Timestamp.from(req.endAt().toInstant()),
                req.reason(), actor.displayName());
        // 炉管侧资格版本 +1：试排后新增维护，会使已确认指令的 qual_token 失效
        dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", f.id());
        return detail(maintNo);
    }

    /**
     * 通用状态流转。除原有四态外，兼容用 REOPENED / OPEN 表达“重新打开维护单”：
     * 从 COMPLETED 转到 IN_PROGRESS/REOPENED/OPEN 会触发再认证失效与在制批次质量待处置。
     */
    @Transactional
    public Map<String, Object> changeStatus(String maintNo, String targetStatus, Actor actor) {
        String status = targetStatus == null ? "" : targetStatus.trim().toUpperCase();
        if ("OPEN".equals(status) || "REOPEN".equals(status)) {
            status = "REOPENED";
        }
        if (!List.of("SCHEDULED", "IN_PROGRESS", "COMPLETED", "CANCELLED", "REOPENED").contains(status)) {
            throw ApiException.badRequest("BAD_STATUS",
                    "status 仅支持 SCHEDULED / IN_PROGRESS / COMPLETED / CANCELLED / REOPENED");
        }
        var rows = dao.jdbc().queryForList("SELECT * FROM maintenance_window WHERE maint_no=? FOR UPDATE", maintNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MAINT_NOT_FOUND", "维护单不存在: " + maintNo);
        }
        Map<String, Object> row = rows.get(0);
        long furnaceId = ((Number) row.get("furnace_id")).longValue();
        String oldStatus = (String) row.get("status");
        String furnaceNo = furnaceNo(furnaceId);

        boolean reopening = "COMPLETED".equals(oldStatus)
                && ("IN_PROGRESS".equals(status) || "REOPENED".equals(status));
        if (reopening) {
            return reopen(maintNo, new com.example.fabdispatch.recert.RecertDtos.ReopenMaintenanceRequest(
                    "通过状态流转重新打开为 " + status), actor);
        }

        if ("COMPLETED".equals(status)) {
            OffsetDateTime settleAt = OffsetDateTime.now();
            dao.jdbc().update("UPDATE maintenance_window SET status='COMPLETED', settled_at=COALESCE(settled_at,?) " +
                    "WHERE maint_no=?", java.sql.Timestamp.from(settleAt.toInstant()), maintNo);
            dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", furnaceId);
            String caseNo = recertification.onMaintenanceSettled(furnaceId, furnaceNo, maintNo,
                    settleAt, null, actor.displayName());
            Map<String, Object> d = new LinkedHashMap<>(detail(maintNo));
            d.put("recertCaseNo", caseNo);
            d.put("furnaceRecertState", "PENDING_CALIBRATION");
            return d;
        }

        dao.jdbc().update("UPDATE maintenance_window SET status=? WHERE maint_no=?", status, maintNo);
        dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", furnaceId);
        return detail(maintNo);
    }

    /** 维护单结清：结清后机台进入待校准并生成再认证办理单（幂等）。 */
    @Transactional
    public Map<String, Object> settle(String maintNo,
                                       com.example.fabdispatch.recert.RecertDtos.SettleMaintenanceRequest req,
                                       Actor actor) {
        var rows = dao.jdbc().queryForList("SELECT * FROM maintenance_window WHERE maint_no=? FOR UPDATE", maintNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MAINT_NOT_FOUND", "维护单不存在: " + maintNo);
        }
        Map<String, Object> row = rows.get(0);
        long furnaceId = ((Number) row.get("furnace_id")).longValue();
        String furnaceNo = furnaceNo(furnaceId);
        OffsetDateTime settleAt = req != null && req.settledAt() != null ? req.settledAt() : OffsetDateTime.now();
        Integer limit = req == null ? null : req.recoveryLimitMinutes();

        dao.jdbc().update("UPDATE maintenance_window SET status='COMPLETED', settled_at=? WHERE maint_no=?",
                java.sql.Timestamp.from(settleAt.toInstant()), maintNo);
        dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", furnaceId);
        String caseNo = recertification.onMaintenanceSettled(furnaceId, furnaceNo, maintNo,
                settleAt, limit, actor.displayName());

        Map<String, Object> out = new LinkedHashMap<>(detail(maintNo));
        out.put("settled", true);
        out.put("recertCaseNo", caseNo);
        out.put("furnaceRecertState", "PENDING_CALIBRATION");
        out.put("nextStep", "设备工程师记录校准 -> 投放验证片 -> 质量签发凭证 -> 调度引用凭证派工");
        return out;
    }

    /** 重新打开已结清维护单：旧凭证不可用于新开工，在制批次转质量待处置。 */
    @Transactional
    public Map<String, Object> reopen(String maintNo,
                                       com.example.fabdispatch.recert.RecertDtos.ReopenMaintenanceRequest req,
                                       Actor actor) {
        var rows = dao.jdbc().queryForList("SELECT * FROM maintenance_window WHERE maint_no=? FOR UPDATE", maintNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MAINT_NOT_FOUND", "维护单不存在: " + maintNo);
        }
        Map<String, Object> row = rows.get(0);
        String oldStatus = (String) row.get("status");
        if (!"COMPLETED".equals(oldStatus) && !"REOPENED".equals(oldStatus)) {
            throw ApiException.conflict("MAINTENANCE_NOT_SETTLED",
                    "只有已结清(COMPLETED)的维护单需要/可以重新打开，当前状态: " + oldStatus);
        }
        long furnaceId = ((Number) row.get("furnace_id")).longValue();
        String furnaceNo = furnaceNo(furnaceId);
        String reason = req == null || req.reason() == null || req.reason().isBlank()
                ? "设备工程师复检发现遗留问题，重新打开维护单" : req.reason();

        if (!"REOPENED".equals(oldStatus)) {
            dao.jdbc().update("UPDATE maintenance_window SET status='REOPENED', " +
                    "reopen_count=reopen_count+1 WHERE maint_no=?", maintNo);
            dao.jdbc().update("UPDATE furnace SET qual_version=qual_version+1 WHERE id=?", furnaceId);
        }
        Map<String, Object> effect = recertification.applyMaintenanceReopened(
                furnaceId, furnaceNo, maintNo, reason, actor);
        Map<String, Object> out = new LinkedHashMap<>(detail(maintNo));
        out.put("reopened", true);
        out.putAll(effect);
        return out;
    }

    private String furnaceNo(long furnaceId) {
        return dao.jdbc().queryForObject("SELECT furnace_no FROM furnace WHERE id=?", String.class, furnaceId);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String furnaceNo) {
        if (furnaceNo != null && !furnaceNo.isBlank()) {
            return dao.jdbc().queryForList(
                    "SELECT m.maint_no AS \"maintNo\", f.furnace_no AS \"furnaceNo\", " +
                            "m.start_at AS \"startAt\", m.end_at AS \"endAt\", m.reason, m.status, " +
                            "m.reopen_count AS \"reopenCount\", m.settled_at AS \"settledAt\", " +
                            "m.created_by AS \"createdBy\", m.created_at AS \"createdAt\" " +
                            "FROM maintenance_window m JOIN furnace f ON f.id=m.furnace_id " +
                            "WHERE f.furnace_no=? ORDER BY m.start_at", furnaceNo);
        }
        return dao.jdbc().queryForList(
                "SELECT m.maint_no AS \"maintNo\", f.furnace_no AS \"furnaceNo\", " +
                        "m.start_at AS \"startAt\", m.end_at AS \"endAt\", m.reason, m.status, " +
                        "m.reopen_count AS \"reopenCount\", m.settled_at AS \"settledAt\", " +
                        "m.created_by AS \"createdBy\", m.created_at AS \"createdAt\" " +
                        "FROM maintenance_window m JOIN furnace f ON f.id=m.furnace_id " +
                        "ORDER BY m.start_at DESC LIMIT 200");
    }

    public Map<String, Object> detail(String maintNo) {
        return dao.jdbc().queryForMap(
                "SELECT m.maint_no AS \"maintNo\", f.furnace_no AS \"furnaceNo\", " +
                        "m.start_at AS \"startAt\", m.end_at AS \"endAt\", m.reason, m.status, " +
                        "m.reopen_count AS \"reopenCount\", m.settled_at AS \"settledAt\", " +
                        "m.created_by AS \"createdBy\" " +
                        "FROM maintenance_window m JOIN furnace f ON f.id=m.furnace_id " +
                        "WHERE m.maint_no=?", maintNo);
    }
}
