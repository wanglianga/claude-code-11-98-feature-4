package com.example.fabdispatch.maintenance;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import com.example.fabdispatch.recert.RecertDtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Tag(name = "07-机台维护窗 / 结清 / 重新打开")
@RestController
@RequestMapping("/api/maintenances")
public class MaintenanceController {

    private final MaintenanceService maintenanceService;

    public MaintenanceController(MaintenanceService maintenanceService) {
        this.maintenanceService = maintenanceService;
    }

    @Operation(summary = "维护窗列表（可按 furnaceNo 过滤）")
    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String furnaceNo) {
        return maintenanceService.list(furnaceNo);
    }

    @Operation(summary = "新增维护窗（会提升炉管资格版本，试排后新增可阻止旧确认/开工）")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping
    public Map<String, Object> create(@RequestBody MaintenanceService.MaintenanceRequest req) {
        return maintenanceService.create(req, ActorContext.require());
    }

    public record StatusRequest(String status) {
    }

    @Operation(summary = "维护单状态流转：SCHEDULED/IN_PROGRESS/COMPLETED/CANCELLED/REOPENED；"
            + "结清(COMPLETED)后机台进入待校准，COMPLETED->IN_PROGRESS/REOPENED 会触发再认证失效")
    @RequireRoles({"SCHEDULER", "EQUIPMENT", "ENGINEER", "ADMIN"})
    @PostMapping("/{maintNo}/status")
    public Map<String, Object> status(@PathVariable String maintNo, @RequestBody StatusRequest req) {
        return maintenanceService.changeStatus(maintNo, req == null ? null : req.status(), ActorContext.require());
    }

    @Operation(summary = "维护单结清：机台进入待校准并生成再认证办理单（含恢复时限）")
    @RequireRoles({"EQUIPMENT", "ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/{maintNo}/settle")
    public Map<String, Object> settle(@PathVariable String maintNo,
                                       @RequestBody(required = false) RecertDtos.SettleMaintenanceRequest req) {
        return maintenanceService.settle(maintNo, req, ActorContext.require());
    }

    @Operation(summary = "设备工程师重新打开维护单：旧校准凭证不可用于新开工，在制批次转质量待处置")
    @RequireRoles({"EQUIPMENT", "ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/{maintNo}/reopen")
    public Map<String, Object> reopen(@PathVariable String maintNo,
                                       @RequestBody(required = false) RecertDtos.ReopenMaintenanceRequest req) {
        return maintenanceService.reopen(maintNo, req, ActorContext.require());
    }
}
