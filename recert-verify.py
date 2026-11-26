#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
维修后再认证（feature-4）端到端验证脚本 —— 仅用 Python 标准库。

完整核对题意：
  维护单结清 -> 机台待校准 -> 校准固定一组参数修订 -> 领用/投入验证片 ->
  安排测试台（每轮 15 分钟、1~3 片）-> 结果回执（幂等）-> 三片判定 ->
  质量签发带失效条件凭证 -> 生产派工/开工必须引用有效凭证。

三个指定样例：
  A. 三片均合格（一次投三片）：1 轮 3 槽 / 15 分钟取齐 / 耗片 3 / 最早恢复 +15min
  B. 首片颗粒数=8（逐片）：立即停止，仅耗 1 片；核对可再次送测范围与重测耗片
  C. 第二轮前校准被修改：旧校准验证全部失效、旧结果不能签发；须在新校准下重新三片

并覆盖：
  - 逐片三片全合格 = 3 轮 45 分钟、缺结果不是通过
  - 重复结果回执只核销同一验证片一次；异号回执 409
  - 测试启动后取消：停止后续投片、不还片、测试台仍被占用（重叠排轮 409）
  - 维护单重新打开：旧凭证失效、新派工 409、在制批次转质量待处置（加工履历保留）
  - 校准调整后：旧凭证不可用于新开工（旧 CONFIRMED 炉次开工被拒并 INVALIDATED）
  - 角色边界（工程师不能签发凭证；未登录 401）、OpenAPI 含再认证路径

用法：
  python3 recert-verify.py                 # 默认 http://127.0.0.1:8080
  FAB_BASE=http://host:8080 python3 recert-verify.py
可重复执行：每次用时间戳后缀创建独占炉管/测试台/验证片。
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime

BASE = os.environ.get("FAB_BASE", "http://127.0.0.1:8080").rstrip("/")
SFX = datetime.now().strftime("%m%d%H%M%S")

PASS = 0
FAIL = 0
FAILURES = []
EVIDENCE = []


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  \033[32m[PASS]\033[0m {name}")
    else:
        FAIL += 1
        FAILURES.append((name, detail))
        print(f"  \033[31m[FAIL]\033[0m {name}  {detail}")


def evidence(line):
    EVIDENCE.append(line)
    print(f"  \033[36m[EVIDENCE]\033[0m {line}")


def call(method, path, token=None, body=None, timeout=30):
    url = BASE + path
    data = None
    headers = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            obj = json.loads(raw)
        except Exception:
            obj = {"raw": raw}
        return e.code, obj
    except Exception as e:
        return 0, {"errorCode": "TRANSPORT_ERROR", "message": repr(e)}


def login(u, p):
    st, d = call("POST", "/api/auth/login", body={"username": u, "password": p})
    assert st == 200 and d.get("token"), f"登录 {u} 失败: {st} {d}"
    return d["token"]


def pdt(s):
    return datetime.fromisoformat(str(s).replace("Z", "+00:00"))


def minutes_between(a, b):
    return round((pdt(b) - pdt(a)).total_seconds() / 60.0)


# ---------- 业务构造助手 ----------

def new_furnace(admin, tag):
    no = f"F-RC-{tag}-{SFX}"
    st, d = call("POST", "/api/master/furnaces", admin,
                 {"furnaceNo": no, "name": no, "capacityWafers": 25, "supportedRecipes": ["OX20"]})
    assert st == 200, f"建炉管失败 {st} {d}"
    return no


def new_bench(admin, tag):
    no = f"TB-{tag}-{SFX}"
    st, d = call("POST", "/api/recertification/benches", admin,
                 {"benchNo": no, "name": no, "capacitySlots": 3, "roundMinutes": 15})
    assert st == 200, f"建测试台失败 {st} {d}"
    return no


def new_wafers(eng, tag, n):
    nos = [f"VP-{tag}-{SFX}-{i}" for i in range(1, n + 1)]
    st, d = call("POST", "/api/recertification/stock/wafers", eng, {"waferNos": nos})
    assert st == 200 and d.get("created") == n, f"建验证片失败 {st} {d}"
    return nos


def new_lot(sch, tag, ready_iso, wait=300, wafers=5):
    no = f"L-RC-{tag}-{SFX}"
    st, d = call("POST", "/api/master/lots", sch,
                 {"lotNo": no, "waferCount": wafers, "recipeCode": "OX20",
                  "prevActualEndAt": ready_iso, "waitLimitMinutes": wait})
    assert st == 200, f"建批次失败 {st} {d}"
    return no


def setup_case(admin, sch, eng, tag, day, limit=120, hour=9):
    """建炉管+维护单+结清，返回 dict。结清后机台 PENDING_CALIBRATION。"""
    fn = new_furnace(admin, tag)
    settle = f"{day}T{hour:02d}:00:00+08:00"
    win_s = f"{day}T{hour - 1:02d}:00:00+08:00"
    win_e = settle
    st, d = call("POST", "/api/maintenances", sch,
                 {"furnaceNo": fn, "startAt": win_s, "endAt": win_e, "reason": f"{tag} 维修"})
    assert st == 200, f"建维护单失败 {st} {d}"
    mt = d["maintNo"]
    st, d = call("POST", f"/api/maintenances/{mt}/settle", eng,
                 {"settledAt": settle, "recoveryLimitMinutes": limit})
    assert st == 200 and d.get("recertCaseNo"), f"结清失败 {st} {d}"
    check(f"[{tag}] 维护单结清 -> 机台待校准并生成办理单",
          d.get("furnaceRecertState") == "PENDING_CALIBRATION" and d.get("recertCaseNo"),
          str(d)[:200])
    return {"furnace": fn, "maint": mt, "case": d["recertCaseNo"], "settle": settle}


def calibrate(eng, case, tag=""):
    st, d = call("POST", f"/api/recertification/cases/{case}/calibrations", eng, {})
    assert st == 200 and d.get("calibrationNo"), f"校准失败 {st} {d}"
    check(f"[{tag}] 校准形成固定参数组与修订号 rev{d.get('revisionNo')}",
          st == 200 and isinstance(d.get("parameters"), dict) and len(d["parameters"]) >= 4,
          str(d)[:200])
    return d


def place(eng, case, body):
    return call("POST", f"/api/recertification/cases/{case}/placements", eng, body)


def pass_results(eng, round_no, slots, receipt_prefix, values=None):
    """values: 可选 [(particle, thickness), ...]，默认边界内全合格（含 5 / 98 / 102 边界）。"""
    res = []
    default_vals = [(5, 98.0), (0, 102.0), (3, 100.0)]
    for i, s in enumerate(slots):
        p, t = (values[i] if values else default_vals[i % 3])
        res.append({"slotNo": s["slotNo"], "receiptNo": f"{receipt_prefix}-{i}",
                    "particleCount": p, "thicknessNm": t})
    return call("POST", f"/api/recertification/rounds/{round_no}/results", eng, {"results": res})


def wafer_status_map(eng):
    st, d = call("GET", "/api/recertification/stock/wafers?status=ALL", eng)
    assert st == 200
    return {w["waferNo"]: w["status"] for w in d}


def confirm(sch, fn, start_iso, lots, cert=None):
    body = {"runs": [{"furnaceNo": fn, "plannedStart": start_iso, "lotNos": lots}]}
    if cert:
        body["certificateNo"] = cert
    return call("POST", "/api/scheduling/confirmations", sch, body)


def issue_cert(qa, set_no, validity=1440):
    return call("POST", "/api/recertification/certificates", qa,
                {"verificationSetNo": set_no, "validityMinutes": validity})


def latest_set_no(eng, case):
    st, d = call("GET", f"/api/recertification/cases/{case}", eng)
    assert st == 200
    return d["verificationSets"][-1]["setNo"], d


def main():
    print(f"== 再认证验证  目标 {BASE}  后缀 {SFX} ==")

    # ------------------------------------------------------------ 0. 认证/角色/规则
    print("\n[0] 登录、角色边界、规则与 OpenAPI")
    eng = login("engineer", "engineer123")
    op = login("operator", "operator123")
    qa = login("quality", "quality123")
    sch = login("scheduler", "scheduler123")
    admin = login("admin", "admin123")
    st, d = call("POST", "/api/auth/login",
                 body={"username": "engineer", "password": "engineer123"})
    check("设备工程师 engineer/engineer123 可登录且角色 ENGINEER",
          st == 200 and d["actor"]["role"] == "ENGINEER", str(d.get("actor")))

    st, _ = call("GET", "/api/recertification/cases")
    check("未登录访问再认证接口返回 401", st == 401, f"status={st}")

    st, rules = call("GET", "/api/recertification/rules", eng)
    check("规则：3 片 / 颗粒≤5 / 膜厚98~102 / 每轮15 分钟",
          st == 200 and rules.get("requiredPassWafers") == 3
          and rules.get("particleCountMaxInclusive") == 5
          and float(rules.get("thicknessMinInclusive")) == 98.0
          and float(rules.get("thicknessMaxInclusive")) == 102.0
          and rules.get("testRoundMinutes") == 15, str(rules))

    st, api = call("GET", "/v3/api-docs")
    paths = api.get("paths", {}) if st == 200 else {}
    check("OpenAPI 含再认证凭证/校准/投放路径且可匿名访问",
          st == 200 and any("/api/recertification/certificates" in p for p in paths)
          and any("calibrations" in p for p in paths), f"status={st}")

    # 工程师不能签发凭证（用一个不存在的组也应先过角色拦截 => 403）
    st, d = call("POST", "/api/recertification/certificates", eng,
                 {"verificationSetNo": "VFS-NOPE"})
    check("设备工程师签发凭证被拒 403 ROLE_FORBIDDEN",
          st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN", f"{st} {d.get('errorCode')}")

    # ------------------------------------------------------------ 1. 无凭证不能派工
    print("\n[1] 维护只结清不等于可生产：无有效凭证确认派工被拒")
    ctx0 = setup_case(admin, sch, eng, "GATE", "2027-03-10")
    lot0 = new_lot(sch, "GATE", "2027-03-10T09:05:00+08:00")
    st, d = confirm(sch, ctx0["furnace"], "2027-03-10T10:00:00+08:00", [lot0])
    check("结清维护但未再认证：确认派工 409 CERTIFICATE_REQUIRED",
          st == 409 and d.get("errorCode") == "CERTIFICATE_REQUIRED", f"{st} {d.get('errorCode')}")

    # ------------------------------------------------------------ 样例 A：三片全合格（并行15分钟）
    print("\n[A] 样例一：一次投三片，全部合格（15 分钟取齐，耗片 3）")
    a = setup_case(admin, sch, eng, "PASS3", "2027-03-11")
    calibrate(eng, a["case"], "A")
    bench_a = new_bench(admin, "A")
    waf_a = new_wafers(eng, "A", 3)
    start_a = "2027-03-11T09:10:00+08:00"
    st, pl = place(eng, a["case"], {"strategy": "PARALLEL", "waferNos": waf_a,
                                    "benchNo": bench_a, "startAt": start_a})
    check("一次投放三片：200 且一轮三槽", st == 200 and len(pl.get("slots", [])) == 3
          and pl.get("roundMinutes") == 15, f"{st} {str(pl)[:200]}")
    check("并行投放响应：计划结束=开始+15 分钟、三片均标记不可回收",
          st == 200 and minutes_between(start_a, pl["plannedEnd"]) == 15
          and pl.get("waferReturnable") is False
          and sorted(pl.get("consumedWaferNos", [])) == sorted(waf_a), str(pl)[:220])
    rn_a = pl["roundNo"]
    st, occ = call("GET", f"/api/recertification/benches/{bench_a}/occupancy", eng)
    check("测试台占用：恰好 1 轮且 3 槽",
          st == 200 and len(occ["rounds"]) == 1 and occ["rounds"][0]["slotCount"] == 3,
          str(occ)[:200])

    st, rr = pass_results(eng, rn_a, pl["slots"], f"RCP-A-{SFX}")
    v = rr.get("verdict", {})
    check("边界值 颗粒[5,0,3]/膜厚[98,102,100] 均合格 => PASSED（含 5 与 98/102 边界）",
          st == 200 and v.get("verdict") == "PASSED" and v.get("pass") == 3
          and v.get("fail") == 0 and v.get("missingResults") == 0, str(v))

    # 重复结果回执幂等：把三条中的第一条原样重发
    first_res = [{"slotNo": pl["slots"][0]["slotNo"],
                  "receiptNo": f"RCP-A-{SFX}-0", "particleCount": 5, "thicknessNm": 98.0}]
    st, dup = call("POST", f"/api/recertification/rounds/{rn_a}/results", eng, {"results": first_res})
    check("重复结果回执：200 且 duplicate=true，只核销同一验证片一次",
          st == 200 and dup.get("duplicate") is True and dup["results"][0].get("duplicate") is True,
          f"{st} {str(dup)[:200]}")
    wm = wafer_status_map(eng)
    check("三片均已核销为 USED（重复回执未产生第二次核销效果）",
          all(wm[w] == "USED" for w in waf_a), str({w: wm[w] for w in waf_a}))

    set_a, detail_a = latest_set_no(eng, a["case"])
    check("办理单最早恢复时点 = 投放开始 +15 分钟",
          detail_a.get("earliestRecoveryAt") is not None
          and minutes_between(start_a, detail_a["earliestRecoveryAt"]) == 15,
          str(detail_a.get("earliestRecoveryAt")))
    check("规划给出 PARALLEL 15 分钟 / SEQUENTIAL 45 分钟",
          detail_a["planning"]["parallel"]["earliestRecoveryMinutes"] == 15
          and detail_a["planning"]["sequential"]["earliestRecoveryMinutes"] == 45,
          str(detail_a["planning"])[:200])

    st, cert_a_d = issue_cert(qa, set_a)
    check("质量签发带失效条件凭证：VALID 且 currentlyUsable",
          st == 200 and cert_a_d.get("status") == "VALID"
          and cert_a_d.get("currentlyUsable") is True
          and "失效" in (cert_a_d.get("expiryCondition") or ""), f"{st} {str(cert_a_d)[:220]}")
    cert_a = cert_a_d["certificateNo"]

    lot_a = new_lot(sch, "PASS3", "2027-03-11T09:05:00+08:00")
    st, cd = confirm(sch, a["furnace"], "2027-03-11T10:00:00+08:00", [lot_a], cert=cert_a)
    run_a = cd.get("runNos", [None])[0]
    check("引用有效凭证确认派工成功，炉次快照 certificateNo",
          st == 200 and cd.get("confirmed") and run_a, f"{st} {str(cd)[:200]}")
    if run_a:
        st, rd = call("GET", f"/api/scheduling/runs/{run_a}", sch)
        check("炉次详情回读 certificateNo 与签发凭证一致",
              st == 200 and rd.get("certificateNo") == cert_a, str(rd.get("certificateNo")))
    evidence(f"样例A：{a['furnace']} 并行三片一轮15分钟全合格，耗片3，凭证 {cert_a}，最早 09:25 恢复")

    # ------------------------------------------------------------ 样例 B：首片颗粒=8
    print("\n[B] 样例二：逐片验证，首片颗粒数 8 -> 立即停止，仅耗 1 片，核对再送测范围")
    b = setup_case(admin, sch, eng, "FAIL8", "2027-03-12")
    calibrate(eng, b["case"], "B")
    bench_b = new_bench(admin, "B")
    wb1, wb2, wb3, wb4 = new_wafers(eng, "B", 4)
    # 领用前三片（领用未投入）
    st, d = call("POST", "/api/recertification/stock/issue", eng,
                 {"caseNo": b["case"], "waferNos": [wb1, wb2, wb3]})
    check("领用三片成功（ISSUED，尚未投入仍可送测）", st == 200 and d.get("issued") == 3, f"{st} {d}")

    start_b1 = "2027-03-12T09:10:00+08:00"
    st, p1 = place(eng, b["case"], {"strategy": "SEQUENTIAL", "waferNos": [wb1],
                                    "benchNo": bench_b, "startAt": start_b1})
    check("逐片投放首片：一轮一槽", st == 200 and len(p1.get("slots", [])) == 1, f"{st} {str(p1)[:200]}")
    st, rb1 = call("POST", f"/api/recertification/rounds/{p1['roundNo']}/results", eng,
                   {"results": [{"slotNo": p1["slots"][0]["slotNo"], "receiptNo": f"RCP-B1-{SFX}",
                                 "particleCount": 8, "thicknessNm": 100.0}]})
    check("首片颗粒数 8 (>5)：该片不合格且整组 FAILED",
          st == 200 and rb1["results"][0].get("pass") is False
          and rb1["verdict"].get("verdict") == "FAILED"
          and rb1["verdict"].get("fail") == 1, str(rb1)[:240])

    wm = wafer_status_map(eng)
    check("耗片核对：仅首片 wb1 已投入/核销，wb2/wb3 仍 ISSUED（可再次送测），wb4 仍 IN_STOCK",
          wm[wb1] == "USED" and wm[wb2] == "ISSUED" and wm[wb3] == "ISSUED"
          and wm[wb4] == "IN_STOCK", str({k: wm[k] for k in (wb1, wb2, wb3, wb4)}))

    st, d = place(eng, b["case"], {"waferNos": [wb2], "benchNo": bench_b,
                                   "startAt": "2027-03-12T09:25:00+08:00"})
    check("失败后向原验证组继续投片被拒 409 VERIFICATION_SET_FAILED（任一不合格即停止放行）",
          st == 409 and d.get("errorCode") == "VERIFICATION_SET_FAILED", f"{st} {d.get('errorCode')}")

    st, d = place(eng, b["case"], {"newVerificationSet": True, "waferNos": [wb1],
                                   "benchNo": bench_b, "startAt": "2027-03-12T09:30:00+08:00"})
    check("失败片不可再次投入：409 WAFER_ALREADY_INVESTED",
          st == 409 and d.get("errorCode") == "WAFER_ALREADY_INVESTED", f"{st} {d.get('errorCode')}")

    # 可再次送测范围：未投入的 wb2/wb3 + 库存 wb4，另开新组并行三片
    st, p2 = place(eng, b["case"], {"newVerificationSet": True,
                                    "waferNos": [wb2, wb3, wb4], "benchNo": bench_b,
                                    "startAt": "2027-03-12T09:30:00+08:00"})
    check("另开新组重测：可再次送测范围=未投入的 wb2/wb3(已领用) + wb4(库存)，200 三槽",
          st == 200 and len(p2.get("slots", [])) == 3, f"{st} {str(p2)[:200]}")
    st, rr2 = pass_results(eng, p2["roundNo"], p2["slots"], f"RCP-B2-{SFX}")
    check("重测三片全合格 => 新组 PASSED（门槛仍为三片全合格，未降低）",
          st == 200 and rr2["verdict"].get("verdict") == "PASSED", str(rr2.get("verdict")))
    wm = wafer_status_map(eng)
    check("样例B总耗片=4：失败首片 + 重测三片；未投入片被复用而非浪费",
          all(wm[w] == "USED" for w in (wb1, wb2, wb3, wb4)), "")
    evidence(f"样例B：首片颗粒8仅耗 {wb1}；可再送测 wb2/wb3(未投入)+wb4；重测三片合格，累计耗片4")

    # ------------------------------------------------------------ 样例 C：第二轮前校准被修改
    print("\n[C] 样例三：逐片首轮合格后、第二轮前修改校准 -> 旧验证全失效")
    c = setup_case(admin, sch, eng, "CALCHG", "2027-03-13")
    cal1 = calibrate(eng, c["case"], "C-rev1")
    bench_c = new_bench(admin, "C")
    wc = new_wafers(eng, "C", 5)
    start_c1 = "2027-03-13T09:10:00+08:00"
    st, pc1 = place(eng, c["case"], {"strategy": "SEQUENTIAL", "waferNos": [wc[0]],
                                     "benchNo": bench_c, "startAt": start_c1})
    assert st == 200, pc1
    st, rc1 = call("POST", f"/api/recertification/rounds/{pc1['roundNo']}/results", eng,
                   {"results": [{"slotNo": pc1["slots"][0]["slotNo"], "receiptNo": f"RCP-C1-{SFX}",
                                 "particleCount": 2, "thicknessNm": 100.0}]})
    set_c_old, _ = latest_set_no(eng, c["case"])
    check("校准修改前：首轮合格但仅 1/3，判定 INCOMPLETE（缺结果不是通过）",
          rc1["verdict"].get("verdict") == "INCOMPLETE"
          and rc1["verdict"].get("missingResults") == 2, str(rc1.get("verdict")))

    # 第二轮之前调整参数 -> 新校准修订
    st, cal2 = call("POST", f"/api/recertification/cases/{c['case']}/calibrations", eng,
                    {"parameters": {"temperatureOffsetC": 3.0, "gasFlowSccm": 210,
                                    "pressureTorr": 1.02, "powerW": 1250, "note": "第二轮前微调"}})
    check("调整参数生成 rev2，并把旧验证组列入 invalidatedVerificationSetNos",
          st == 200 and cal2.get("revisionNo") == cal1.get("revisionNo", 1) + 1
          and set_c_old in cal2.get("invalidatedVerificationSetNos", []), str(cal2)[:240])

    st, oldset_view = call("GET", f"/api/recertification/sets/{set_c_old}", eng)
    check("旧验证组状态 INVALIDATED", st == 200 and oldset_view.get("status") == "INVALIDATED",
          str(oldset_view.get("status")))

    st, d = place(eng, c["case"], {"waferNos": [wc[1]], "benchNo": bench_c,
                                   "startAt": "2027-03-13T09:25:00+08:00"})
    check("向旧校准验证组投第二轮被拒 409 VERIFICATION_SET_INVALIDATED",
          st == 409 and d.get("errorCode") == "VERIFICATION_SET_INVALIDATED", f"{st} {d.get('errorCode')}")

    st, d = issue_cert(qa, set_c_old)
    check("放行人员用旧校准结果提交被拒 409 STALE_CALIBRATION_RESULTS",
          st == 409 and d.get("errorCode") == "STALE_CALIBRATION_RESULTS", f"{st} {d.get('errorCode')}")

    # 旧片 wc0 已耗；wc1..wc4 仍可用；在新校准下重新三片
    wm = wafer_status_map(eng)
    check("校准修改后耗片范围：仅 wc0 已投入(USED)，wc1..wc4 未投入可用于新校准",
          wm[wc[0]] == "USED" and all(wm[w] in ("IN_STOCK", "ISSUED") for w in wc[1:]),
          str({w: wm[w] for w in wc}))

    start_c2 = "2027-03-13T09:40:00+08:00"
    st, pc2 = place(eng, c["case"], {"newVerificationSet": True,
                                     "waferNos": [wc[1], wc[2], wc[3]], "benchNo": bench_c,
                                     "startAt": start_c2})
    check("新校准 rev2 下另开新组投三片成功", st == 200 and len(pc2.get("slots", [])) == 3,
          f"{st} {str(pc2)[:200]}")
    st, rc2 = pass_results(eng, pc2["roundNo"], pc2["slots"], f"RCP-C2-{SFX}")
    check("新校准下三片全合格 => PASSED", rc2["verdict"].get("verdict") == "PASSED", str(rc2.get("verdict")))
    set_c_new, detail_c = latest_set_no(eng, c["case"])
    st, cert_c = issue_cert(qa, set_c_new)
    check("新校准结果可签发凭证", st == 200 and cert_c.get("status") == "VALID", f"{st} {str(cert_c)[:200]}")
    check("新校准下最早恢复时点按新组一轮 15 分钟重算（09:40 -> 09:55）",
          minutes_between(start_c2, detail_c["earliestRecoveryAt"]) == 15,
          str(detail_c.get("earliestRecoveryAt")))
    evidence(f"样例C：rev2 使旧组 {set_c_old} 失效、旧结果拒签；仅耗 wc0，新组用 wc1/wc2/wc3 重验合格")

    # ------------------------------------------------------------ 样例 D：逐片三片全合格 45 分钟 + 缺结果
    print("\n[D] 逐片三片全合格：三轮 45 分钟；缺结果不是通过；未齐三片不能签发")
    dctx = setup_case(admin, sch, eng, "SEQ45", "2027-03-14")
    calibrate(eng, dctx["case"], "D")
    bench_d = new_bench(admin, "D")
    waf_d = new_wafers(eng, "D", 3)
    base_d = "2027-03-14T09:00:00+08:00"
    rounds = []
    for i in range(3):
        # 09:00 / 09:15 / 09:30（边界相接不构成测试台区间重叠）
        minute = 15 * i
        t = f"2027-03-14T09:{minute:02d}:00+08:00"
        st, p = place(eng, dctx["case"], {"strategy": "SEQUENTIAL", "waferNos": [waf_d[i]],
                                          "benchNo": bench_d, "startAt": t})
        assert st == 200, (st, p)
        st, rr = call("POST", f"/api/recertification/rounds/{p['roundNo']}/results", eng,
                      {"results": [{"slotNo": p["slots"][0]["slotNo"],
                                    "receiptNo": f"RCP-D-{SFX}-{i}",
                                    "particleCount": 1 + i, "thicknessNm": 99.0 + i * 0.5}]})
        rounds.append((p, rr))
        if i < 2:
            check(f"第 {i + 1} 片后仍未通过（缺 {2 - i} 个结果）",
                  rr["verdict"].get("verdict") == "INCOMPLETE"
                  and rr["verdict"].get("missingResults") == 2 - i, str(rr["verdict"]))
        else:
            check("第三片后 PASSED", rr["verdict"].get("verdict") == "PASSED", str(rr["verdict"]))

    set_d, detail_d = latest_set_no(eng, dctx["case"])
    dset = next(s for s in detail_d["verificationSets"] if s["setNo"] == set_d)
    check("逐片方案产生 3 个独立轮次、每轮 1 槽",
          len(dset["rounds"]) == 3 and all(r["slotCount"] == 1 for r in dset["rounds"]),
          str([(r["roundIndex"], r["slotCount"]) for r in dset["rounds"]]))
    check("逐片全合格最早恢复 = 首次投片 +45 分钟",
          minutes_between(base_d, detail_d["earliestRecoveryAt"]) == 45,
          str(detail_d["earliestRecoveryAt"]))

    # 未齐三片不能签发：对一个只投 1 片且暂不回报结果的新组
    wx = new_wafers(eng, "DINC", 1)
    st, pinc = place(eng, dctx["case"], {"newVerificationSet": True, "waferNos": wx,
                                        "benchNo": bench_d, "startAt": "2027-03-14T10:00:00+08:00"})
    assert st == 200, pinc
    inc_set, _ = latest_set_no(eng, dctx["case"])
    st, d = issue_cert(qa, inc_set)
    check("缺结果/不足三片：签发被拒 409 VERIFICATION_NOT_PASSED（缺结果不是通过）",
          st == 409 and d.get("errorCode") == "VERIFICATION_NOT_PASSED", f"{st} {d.get('errorCode')}")

    st, cert_d = issue_cert(qa, set_d)
    assert st == 200, cert_d
    cert_d_no = cert_d["certificateNo"]
    evidence(f"样例D：逐片三轮 09:00/09:15/09:30 -> 09:45 取齐，全程 45 分钟，凭证 {cert_d_no}")

    # ------------------------------------------------------------ E. 重开维护单：在制批次质量待处置
    print("\n[E] 维护单重新打开：旧凭证失效、新派工被拒、在制批次转质量待处置")
    lot_run = new_lot(sch, "RUN", "2027-03-14T08:30:00+08:00")
    st, cd = confirm(sch, dctx["furnace"], "2027-03-14T10:30:00+08:00", [lot_run], cert=cert_d_no)
    run_e = cd.get("runNos", [None])[0]
    check("持 D 凭证确认炉次成功", st == 200 and run_e, f"{st} {str(cd)[:200]}")
    st, _ = call("POST", f"/api/equipment/runs/{run_e}/claim", op, {})
    check("设备领取炉次", st == 200, f"{st}")
    start_rcpt = f"RCS-E-{SFX}"
    st, sd = call("POST", f"/api/equipment/runs/{run_e}/start", op, {"receiptNo": start_rcpt})
    check("炉次开工成功（凭证当时有效），批次 IN_RUN", st == 200, f"{st} {str(sd)[:160]}")
    st, ld = call("GET", f"/api/lots/{lot_run}", sch)
    check("开工后批次 IN_RUN", ld.get("dispatchStatus") == "IN_RUN", str(ld.get("dispatchStatus")))

    st, ro = call("POST", f"/api/maintenances/{dctx['maint']}/reopen", eng,
                  {"reason": "复检发现密封不良，重新打开维修"})
    check("工程师重开维护单 200，旧凭证列入 invalidatedCertificateNos",
          st == 200 and cert_d_no in ro.get("invalidatedCertificateNos", [])
          and ro.get("heldLotNos") == [lot_run], f"{st} {str(ro)[:260]}")
    hold_no = (ro.get("qualityHoldNos") or [None])[0]

    st, cd2 = call("GET", f"/api/recertification/certificates/{cert_d_no}", qa)
    check("旧凭证状态 INVALIDATED 且 currentlyUsable=false",
          cd2.get("status") == "INVALIDATED" and cd2.get("currentlyUsable") is False,
          f"{cd2.get('status')}/{cd2.get('currentlyUsable')}")

    st, ld = call("GET", f"/api/lots/{lot_run}", sch)
    check("已在运行批次不被抹掉：dispatchStatus=PAUSED_HELD（质量待处置）",
          ld.get("dispatchStatus") == "PAUSED_HELD", str(ld.get("dispatchStatus")))

    st, comp = call("POST", f"/api/equipment/runs/{run_e}/complete", op,
                    {"receiptNo": f"RCC-E-BLOCK-{SFX}"})
    check("质量待处置未解除：完工回执被拒 409 QUALITY_DISPOSITION_PENDING",
          st == 409 and comp.get("errorCode") == "QUALITY_DISPOSITION_PENDING",
          f"{st} {comp.get('errorCode')}")

    st, hist = call("GET", f"/api/lots/{lot_run}/history", op)
    kept = [h for h in hist if h.get("startReceiptNo") == start_rcpt]
    check("实际加工履历保留（仍能查到开工回执对应的履历行，未被抹掉）",
          st == 200 and len(kept) == 1, f"rows={len(kept)}")

    lot_new = new_lot(sch, "NEW", "2027-03-15T09:00:00+08:00")
    st, d = confirm(sch, dctx["furnace"], "2027-03-15T10:00:00+08:00", [lot_new])
    check("重开后旧校准凭证不可用于新开工：新派工 409 CERTIFICATE_REQUIRED",
          st == 409 and d.get("errorCode") == "CERTIFICATE_REQUIRED", f"{st} {d.get('errorCode')}")

    # 质量处置 RELEASE 后，在制批次可继续并完工（实际加工延续，不抹掉）
    if hold_no:
        st, dsp = call("POST", f"/api/quality/holds/{hold_no}/disposition", qa,
                       {"decision": "RELEASE", "note": "复核尺寸合格，让步继续"})
        check("质量对待处置单 RELEASE 成功", st == 200 and dsp.get("decision") == "RELEASE",
              f"{st} {str(dsp)[:160]}")
        st, comp2 = call("POST", f"/api/equipment/runs/{run_e}/complete", op,
                         {"receiptNo": f"RCC-E-OK-{SFX}"})
        check("处置后完工成功，实际加工得以保留推进", st == 200 and comp2.get("duplicate") is False,
              f"{st} {str(comp2)[:160]}")
    evidence(f"重开 {dctx['maint']}：凭证 {cert_d_no} 失效；在制批 {lot_run} 转 PAUSED_HELD/"
             f"{hold_no}，履历保留，RELEASE 后完工；新派工仍被拒")

    # ------------------------------------------------------------ F. 校准调整使旧凭证不能用于开工
    print("\n[F] 已签发凭证后调整校准：旧凭证失效，已确认未开工炉次开工被拒并作废")
    fctx = setup_case(admin, sch, eng, "STALE", "2027-03-16")
    calibrate(eng, fctx["case"], "F-rev1")
    bench_f = new_bench(admin, "F")
    waf_f = new_wafers(eng, "F", 3)
    st, pf = place(eng, fctx["case"], {"strategy": "PARALLEL", "waferNos": waf_f,
                                       "benchNo": bench_f, "startAt": "2027-03-16T09:10:00+08:00"})
    assert st == 200, pf
    st, rf = pass_results(eng, pf["roundNo"], pf["slots"], f"RCP-F-{SFX}")
    assert rf["verdict"]["verdict"] == "PASSED", rf
    set_f, _ = latest_set_no(eng, fctx["case"])
    st, cert_f = issue_cert(qa, set_f)
    assert st == 200, cert_f
    cert_f_no = cert_f["certificateNo"]

    lot_f = new_lot(sch, "STALE", "2027-03-16T09:05:00+08:00")
    st, cd = confirm(sch, fctx["furnace"], "2027-03-16T10:00:00+08:00", [lot_f], cert=cert_f_no)
    run_f = cd.get("runNos", [None])[0]
    check("持旧校准凭证确认炉次成功（尚未开工）", st == 200 and run_f, f"{st} {str(cd)[:160]}")

    st, cal2f = call("POST", f"/api/recertification/cases/{fctx['case']}/calibrations", eng,
                     {"parameters": {"temperatureOffsetC": 4.2}})
    check("开工前调整参数产生新校准并使旧凭证失效",
          st == 200 and cert_f_no in cal2f.get("invalidatedCertificateNos", []), str(cal2f)[:220])

    st, _ = call("POST", f"/api/equipment/runs/{run_f}/claim", op, {})
    check("炉次仍可领取（占用逻辑不变）", st == 200, f"{st}")
    st, sf = call("POST", f"/api/equipment/runs/{run_f}/start", op, {"receiptNo": f"RCS-F-{SFX}"})
    check("旧校准对应凭证不可用于新开工：start 409（CERTIFICATE_INVALIDATED/STALE_CALIBRATION）",
          st == 409 and sf.get("errorCode") in ("CERTIFICATE_INVALIDATED",
                                                 "CERTIFICATE_STALE_CALIBRATION", "STALE_INSTRUCTION"),
          f"{st} {sf.get('errorCode')}")
    st, rd = call("GET", f"/api/scheduling/runs/{run_f}", sch)
    st2, lf = call("GET", f"/api/lots/{lot_f}", sch)
    check("旧炉次 INVALIDATED 且未开工批次释放回 READY（不产生实际加工）",
          rd.get("status") == "INVALIDATED" and lf.get("dispatchStatus") == "READY",
          f"{rd.get('status')}/{lf.get('dispatchStatus')}")

    # QA 用旧的已 PASSED 组重新提交 -> 明确 STALE_CALIBRATION_RESULTS
    st, d = issue_cert(qa, set_f)
    check("用旧校准下曾全合格的组重新签发 => 409 STALE_CALIBRATION_RESULTS",
          st == 409 and d.get("errorCode") == "STALE_CALIBRATION_RESULTS", f"{st} {d.get('errorCode')}")
    evidence(f"场景F：调参后凭证 {cert_f_no} 失效；{run_f} 开工被拒 INVALIDATED，批 {lot_f} 回 READY")

    # ------------------------------------------------------------ G. 取消规则 + 测试台占用 + 异号回执
    print("\n[G] 测试启动后取消：停止后续投片 / 不还片 / 不释放测试台；异号回执 409")
    g = setup_case(admin, sch, eng, "CANCEL", "2027-03-17")
    calibrate(eng, g["case"], "G")
    bench_g = new_bench(admin, "G")
    wg1, wg2, wg3 = new_wafers(eng, "G", 3)
    g_start = "2027-03-17T09:00:00+08:00"
    st, pg = place(eng, g["case"], {"waferNos": [wg1], "benchNo": bench_g, "startAt": g_start})
    assert st == 200, pg
    round_g = pg["roundNo"]

    st, cc = call("POST", f"/api/recertification/cases/{g['case']}/cancel", eng,
                  {"reason": "生产计划取消本次认证投放"})
    check("取消办理单成功", st == 200 and cc.get("status") == "CANCELLED", f"{st} {str(cc)[:160]}")

    st, d = place(eng, g["case"], {"newVerificationSet": True, "waferNos": [wg2],
                                   "benchNo": bench_g, "startAt": "2027-03-17T09:20:00+08:00"})
    check("取消后后续投片停止：409（CASE_CANCELLED/RECERT_CASE_CANCELLED）",
          st == 409 and d.get("errorCode") in ("RECERT_CASE_CANCELLED", "CASE_CANCELLED"),
          f"{st} {d.get('errorCode')}")

    wm = wafer_status_map(eng)
    check("已投入验证片不归还：wg1=TESTING（未回报），未投入 wg2/wg3 仍 IN_STOCK",
          wm[wg1] == "TESTING" and wm[wg2] == "IN_STOCK" and wm[wg3] == "IN_STOCK",
          str({k: wm[k] for k in (wg1, wg2, wg3)}))

    # 测试台不释放：另一办理单在同一测试台排与之重叠的轮次 -> BENCH_SLOT_CONFLICT
    g2 = setup_case(admin, sch, eng, "CANCEL2", "2027-03-18")
    calibrate(eng, g2["case"], "G2")
    w2 = new_wafers(eng, "G2", 1)
    st, d = place(eng, g2["case"], {"waferNos": w2, "benchNo": bench_g,
                                    "startAt": "2027-03-17T09:05:00+08:00"})
    check("取消不释放仍在测测试台：重叠时段排轮 409 BENCH_SLOT_CONFLICT",
          st == 409 and d.get("errorCode") == "BENCH_SLOT_CONFLICT", f"{st} {d.get('errorCode')}")

    # 已启动轮次仍可回报结果以核销验证片；重复回执只核销一次；异号回执 409
    res_g = [{"slotNo": pg["slots"][0]["slotNo"], "receiptNo": f"RCP-G-{SFX}",
              "particleCount": 2, "thicknessNm": 100.0}]
    st, rg = call("POST", f"/api/recertification/rounds/{round_g}/results", eng, {"results": res_g})
    check("取消后在测轮次仍可接收结果（核销已用验证片）", st == 200, f"{st} {str(rg)[:160]}")
    st, dg = call("POST", f"/api/recertification/rounds/{round_g}/results", eng, {"results": res_g})
    check("相同结果回执重传 duplicate=true（不重复核销）",
          st == 200 and dg.get("duplicate") is True, f"{st} {str(dg)[:160]}")
    st, bad = call("POST", f"/api/recertification/rounds/{round_g}/results", eng,
                   {"results": [{"slotNo": pg["slots"][0]["slotNo"],
                                 "receiptNo": f"RCP-G-DIFF-{SFX}",
                                 "particleCount": 2, "thicknessNm": 100.0}]})
    check("同一验证片用不同回执再报结果被拒 409 RESULT_ALREADY_RECORDED",
          st == 409 and bad.get("errorCode") == "RESULT_ALREADY_RECORDED", f"{st} {bad.get('errorCode')}")
    wm = wafer_status_map(eng)
    check("回执后 wg1=USED（只核销一次）", wm[wg1] == "USED", wm[wg1])
    evidence("取消场景：后续投片被停；wg1 未还并最终 USED；测试台重叠排轮被拒；回执幂等/异号409")

    # ------------------------------------------------------------ H. 一轮最多 3 片
    print("\n[H] 测试台每轮可同时测 1~3 片：投 4 片被拒")
    h = setup_case(admin, sch, eng, "FOUR", "2027-03-19")
    calibrate(eng, h["case"], "H")
    bench_h = new_bench(admin, "H")
    w4 = new_wafers(eng, "H", 4)
    st, d = place(eng, h["case"], {"waferNos": w4, "benchNo": bench_h,
                                   "startAt": "2027-03-19T09:00:00+08:00"})
    check("一轮投 4 片被拒 400 BAD_PLACEMENT_COUNT",
          st == 400 and d.get("errorCode") == "BAD_PLACEMENT_COUNT", f"{st} {d.get('errorCode')}")

    # ------------------------------------------------------------ I. 按数量领用/自动选片 + 通用状态流转
    print("\n[I] 按数量领用/自动选片（SKIP LOCKED 分支）与通用 status 结清/重开")
    ix = setup_case(admin, sch, eng, "AUTO", "2027-03-21")
    calibrate(eng, ix["case"], "I")
    bench_i = new_bench(admin, "I")
    new_wafers(eng, "I", 5)
    st, d = call("POST", "/api/recertification/stock/issue", eng,
                 {"caseNo": ix["case"], "quantity": 3})
    check("按 quantity=3 自动领用（不指定 waferNos）成功",
          st == 200 and d.get("issued") == 3, f"{st} {str(d)[:200]}")
    st, pa = place(eng, ix["case"], {"strategy": "SEQUENTIAL", "waferCount": 1,
                                      "benchNo": bench_i,
                                      "startAt": "2027-03-21T09:10:00+08:00"})
    check("不指定 waferNos：自动选本单已领用片投 1 片成功",
          st == 200 and len(pa.get("slots", [])) == 1, f"{st} {str(pa)[:200]}")
    st, ri = call("POST", f"/api/recertification/rounds/{pa['roundNo']}/results", eng,
                  {"results": [{"slotNo": pa["slots"][0]["slotNo"],
                                "receiptNo": f"RCP-I1-{SFX}",
                                "particleCount": 2, "thicknessNm": 100.0}]})
    check("自动选片首片结果可核销且合格",
          st == 200 and ri["results"][0].get("pass") is True, f"{st} {str(ri)[:160]}")
    st, pb = place(eng, ix["case"], {"newVerificationSet": True, "strategy": "PARALLEL",
                                      "benchNo": bench_i,
                                      "startAt": "2027-03-21T09:30:00+08:00"})
    check("新组 PARALLEL 自动凑齐 3 片（2 片本单已领用 + 1 片库存）",
          st == 200 and len(pb.get("slots", [])) == 3, f"{st} {str(pb)[:200]}")
    st, rb = pass_results(eng, pb["roundNo"], pb["slots"], f"RCP-I2-{SFX}")
    check("自动凑片三片全合格 => PASSED",
          rb.get("verdict", {}).get("verdict") == "PASSED", str(rb.get("verdict")))

    fn_j = new_furnace(admin, "STAT")
    day_j = "2027-03-22"
    st, mj = call("POST", "/api/maintenances", sch,
                  {"furnaceNo": fn_j, "startAt": day_j + "T08:00:00+08:00",
                   "endAt": day_j + "T09:00:00+08:00", "reason": "状态流转结清/重开"})
    assert st == 200, mj
    mt_j = mj["maintNo"]
    st, sj = call("POST", f"/api/maintenances/{mt_j}/status", eng, {"status": "COMPLETED"})
    check("通用 status=COMPLETED 也会结清：生成 recertCaseNo 且机台 PENDING_CALIBRATION",
          st == 200 and sj.get("recertCaseNo")
          and sj.get("furnaceRecertState") == "PENDING_CALIBRATION", f"{st} {str(sj)[:220]}")
    st, rj = call("POST", f"/api/maintenances/{mt_j}/status", eng, {"status": "REOPENED"})
    check("通用 status=REOPENED 触发重开效果（200 且 reopened/status=REOPENED）",
          st == 200 and (rj.get("reopened") is True or rj.get("status") == "REOPENED"),
          f"{st} {str(rj)[:220]}")

    # ------------------------------------------------------------ 汇总
    print("\n================ 再认证验证结论 ================")
    for e in EVIDENCE:
        print("  - " + e)
    print(f"\n断言通过 {PASS}，失败 {FAIL}")
    if FAIL:
        print("失败项：")
        for n, d in FAILURES:
            print(f"  - {n} | {d}")
        sys.exit(1)
    print("ALL RECERT CHECKS PASSED")


if __name__ == "__main__":
    main()
