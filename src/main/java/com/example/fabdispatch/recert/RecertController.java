package com.example.fabdispatch.recert;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 设备工程师“维修后再认证”办理接口，以及质量人员放行凭证签发接口。
 * 写操作对设备角色(EQUIPMENT/ENGINEER)与 ADMIN 开放；凭证签发/撤销仅 QUALITY/ADMIN。
 */
@Tag(name = "08-维修后再认证：校准/验证片/测试台/放行凭证")
@RestController
@RequestMapping("/api/recertification")
public class RecertController {

    private final RecertificationService service;

    public RecertController(RecertificationService service) {
        this.service = service;
    }

    @Operation(summary = "认证规则阈值（3 片 / 颗粒≤5 / 膜厚98~102 / 每轮15分钟）")
    @GetMapping("/rules")
    public Map<String, Object> rules() {
        return service.rules();
    }

    @Operation(summary = "总览：机台再认证状态 + 库存 + 测试台 + 规则")
    @GetMapping("/overview")
    public Map<String, Object> overview(@RequestParam(required = false) String furnaceNo) {
        return service.overview(furnaceNo);
    }

    // ------------------------------------------------------------ 办理单

    @Operation(summary = "办理单列表（可按 furnaceNo 过滤）")
    @GetMapping("/cases")
    public List<Map<String, Object>> cases(@RequestParam(required = false) String furnaceNo) {
        return service.listCases(furnaceNo);
    }

    @Operation(summary = "办理单详情：校准/验证组/轮次/凭证/最早恢复时点/投放规划")
    @GetMapping("/cases/{caseNo}")
    public Map<String, Object> caseDetail(@PathVariable String caseNo) {
        return service.caseDetail(caseNo);
    }

    @Operation(summary = "直接发起再认证办理单（通常由维护单结清自动生成）")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "SCHEDULER", "ADMIN"})
    @PostMapping("/cases")
    public Map<String, Object> createCase(@RequestBody RecertDtos.CreateCaseRequest req) {
        return service.createCase(req, ActorContext.require());
    }

    @Operation(summary = "取消办理：测试启动后仅停止后续投片，不还片、不释放测试中测试台")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "EQUIPMENT_ENGINEER", "ADMIN"})
    @PostMapping("/cases/{caseNo}/cancel")
    public Map<String, Object> cancel(@PathVariable String caseNo,
                                       @RequestBody(required = false) RecertDtos.CancelRequest req) {
        return service.cancelCase(caseNo, req, ActorContext.require());
    }

    // ------------------------------------------------------------ 校准

    @Operation(summary = "记录校准（固定一组参数修订，形成新校准修订；新修订使此前验证全部失效）")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "EQUIPMENT_ENGINEER", "ADMIN"})
    @PostMapping("/cases/{caseNo}/calibrations")
    public Map<String, Object> calibrate(@PathVariable String caseNo,
                                         @RequestBody(required = false) RecertDtos.CalibrationRequest req) {
        return service.addCalibration(caseNo, req, ActorContext.require());
    }

    // ------------------------------------------------------------ 验证片库存/领用

    @Operation(summary = "验证片库存汇总（IN_STOCK/ISSUED/TESTING/USED，投入片不可回收）")
    @GetMapping("/stock/summary")
    public Map<String, Object> stockSummary() {
        return service.stockSummary();
    }

    @Operation(summary = "验证片单片列表（可按 status 过滤）")
    @GetMapping("/stock/wafers")
    public List<Map<String, Object>> wafers(@RequestParam(required = false) String status) {
        return service.listWafers(status);
    }

    @Operation(summary = "验证片入库（显式 waferNos 或 quantity+prefix）")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "EQUIPMENT_ENGINEER", "ADMIN"})
    @PostMapping("/stock/wafers")
    public Map<String, Object> addWafers(@RequestBody RecertDtos.AddWafersRequest req) {
        return service.addWafers(req, ActorContext.require());
    }

    @Operation(summary = "领用验证片到办理单（领用未投入仍可送测；投入后不可回收）")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "EQUIPMENT_ENGINEER", "ADMIN"})
    @PostMapping("/stock/issue")
    public Map<String, Object> issue(@RequestBody RecertDtos.IssueWafersRequest req) {
        return service.issueWafers(req, ActorContext.require());
    }

    // ------------------------------------------------------------ 投放 / 结果

    @Operation(summary = "投放验证片并安排测试台轮次（PARALLEL 一次3片 / SEQUENTIAL 每次1片）")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "EQUIPMENT_ENGINEER", "ADMIN"})
    @PostMapping("/cases/{caseNo}/placements")
    public Map<String, Object> place(@PathVariable String caseNo,
                                      @RequestBody(required = false) RecertDtos.PlacementRequest req) {
        return service.place(caseNo, req == null ? new RecertDtos.PlacementRequest(
                null, "SEQUENTIAL", null, 1, null, null, null) : req, ActorContext.require());
    }

    @Operation(summary = "查询验证组判定（3片/颗粒/膜厚/缺结果）")
    @GetMapping("/sets/{setNo}")
    public Map<String, Object> setDetail(@PathVariable String setNo) {
        return service.getSet(setNo);
    }

    @Operation(summary = "重新计算并返回验证组判定")
    @PostMapping("/sets/{setNo}/judge")
    public Map<String, Object> judge(@PathVariable String setNo) {
        return service.judgeSet(setNo);
    }

    @Operation(summary = "接收一轮测量结果；相同 receiptNo 重传只核销同一验证片一次")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "EQUIPMENT_ENGINEER", "ADMIN"})
    @PostMapping("/rounds/{roundNo}/results")
    public Map<String, Object> results(@PathVariable String roundNo,
                                        @RequestBody RecertDtos.ResultRequest req) {
        return service.receiveResults(roundNo, req, ActorContext.require());
    }

    // ------------------------------------------------------------ 测试台

    @Operation(summary = "测试台列表")
    @GetMapping("/benches")
    public List<Map<String, Object>> benches() {
        return service.listBenches();
    }

    public record CreateBenchRequest(String benchNo, String name, Integer capacitySlots, Integer roundMinutes) {
    }

    @Operation(summary = "新建测试台（每轮 1~3 槽、轮次时长可配，默认 3 槽/15 分钟）")
    @RequireRoles({"ENGINEER", "EQUIPMENT", "ADMIN"})
    @PostMapping("/benches")
    public Map<String, Object> createBench(@RequestBody CreateBenchRequest req) {
        return service.createBench(req.benchNo(), req.name(), req.capacitySlots(), req.roundMinutes(),
                ActorContext.require());
    }

    @Operation(summary = "测试台占用/轮次（可传 from/to ISO 时间窗）")
    @GetMapping("/benches/{benchNo}/occupancy")
    public Map<String, Object> occupancy(@PathVariable String benchNo,
                                          @RequestParam(required = false) OffsetDateTime from,
                                          @RequestParam(required = false) OffsetDateTime to) {
        return service.benchOccupancy(benchNo, from, to);
    }

    // ------------------------------------------------------------ 放行凭证（质量）

    @Operation(summary = "放行凭证列表（可按 furnaceNo 过滤）")
    @GetMapping("/certificates")
    public List<Map<String, Object>> certificates(@RequestParam(required = false) String furnaceNo) {
        return service.listCertificates(furnaceNo);
    }

    @Operation(summary = "凭证详情（含 currentlyUsable 动态有效性）")
    @GetMapping("/certificates/{certNo}")
    public Map<String, Object> certificate(@PathVariable String certNo) {
        return service.certView(certNo);
    }

    @Operation(summary = "质量签发带失效条件的放行凭证；旧校准结果/未三片全合格一律拒绝")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/certificates")
    public Map<String, Object> issueCertificate(@RequestBody RecertDtos.CertificateRequest req) {
        return service.issueCertificate(req, ActorContext.require());
    }

    @Operation(summary = "质量撤销凭证")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping("/certificates/{certNo}/revoke")
    public Map<String, Object> revoke(@PathVariable String certNo,
                                       @RequestBody(required = false) RecertDtos.RevokeRequest req) {
        return service.revokeCertificate(certNo, req, ActorContext.require());
    }
}
