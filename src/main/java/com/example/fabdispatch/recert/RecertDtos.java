package com.example.fabdispatch.recert;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 维修后再认证相关请求 DTO 集合。时间均可带偏移、可显式传入，便于确定性核对
 * “15 分钟一轮 / 并行 15 分钟、逐片 45 分钟”等恢复时点，而不必真实等待。
 */
public final class RecertDtos {

    private RecertDtos() {
    }

    /** 直接发起再认证办理单（也可由维护单结清自动发起）。 */
    public record CreateCaseRequest(
            String furnaceNo,
            String maintNo,
            Integer recoveryLimitMinutes,
            OffsetDateTime settledAt,
            String reason
    ) {
    }

    /** 校准：固定一组参数修订；不传 parameters 时使用内置固定参数组。 */
    public record CalibrationRequest(
            Map<String, Object> parameters,
            OffsetDateTime calibratedAt,
            String note
    ) {
    }

    /** 验证片入库：显式 waferNos，或按 quantity + prefix 生成。 */
    public record AddWafersRequest(
            List<String> waferNos,
            Integer quantity,
            String prefix,
            String waferType
    ) {
    }

    /** 领用验证片到某办理单（领用未投入仍可再次送测；投入后不可回收）。 */
    public record IssueWafersRequest(
            String caseNo,
            List<String> waferNos,
            Integer quantity
    ) {
    }

    /**
     * 投放 / 安排测试台轮次。
     * PARALLEL 一次投 3 片（一轮 3 槽，15 分钟取齐）；
     * SEQUENTIAL 每次投 1 片（全合格需三轮 45 分钟，首片失败只耗 1 片）。
     */
    public record PlacementRequest(
            String calibrationNo,
            String strategy,
            List<String> waferNos,
            Integer waferCount,
            String benchNo,
            OffsetDateTime startAt,
            Boolean newVerificationSet
    ) {
    }

    /** 单条测量结果；receiptNo 为该片结果回执，重传同号只核销一次。 */
    public record SlotResult(
            String slotNo,
            String waferNo,
            String receiptNo,
            Integer particleCount,
            BigDecimal thicknessNm
    ) {
    }

    /** 一轮结果回执：可带公共 receiptNo（行内未各自带号时使用）与 resultAt。 */
    public record ResultRequest(
            String receiptNo,
            OffsetDateTime resultAt,
            List<SlotResult> results
    ) {
    }

    /** 质量签发放行凭证。 */
    public record CertificateRequest(
            String caseNo,
            String furnaceNo,
            String verificationSetNo,
            String calibrationNo,
            Long validityMinutes,
            OffsetDateTime expiresAt,
            String note
    ) {
    }

    public record RevokeRequest(String reason) {
    }

    public record CancelRequest(String reason) {
    }

    /** 维护单结清请求。 */
    public record SettleMaintenanceRequest(
            OffsetDateTime settledAt,
            Integer recoveryLimitMinutes,
            String note
    ) {
    }

    /** 维护单重新打开请求。 */
    public record ReopenMaintenanceRequest(String reason) {
    }
}
