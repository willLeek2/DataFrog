#!/usr/bin/env python3
"""判断一条需求 09 观察记录是否符合怎么做页修订 33 的核对口径。

不发起网络请求，不连接 PostgreSQL，也不连接 Redis。
离线记录由本机 git grep / 单测结果填写；泳道记录由后续流量节点按 af-observe 查询填写。
"""

from __future__ import annotations

import json
import re
import sys
from datetime import datetime

KINDS = {
    "source_grep",
    "unit_test",
    "component_count",
    "merge_exclusion",
    "no_bailian",
    "live_run",
    "live_credit",
    "hello_probe",
}

EXCLUDED_COMMITS = frozenset(
    {
        "23768c95afeaf0c3c3e01f9a7e73920ccd21b9a4",
        "ad441a44d77a060ee51d0d132884ddb3eac6c5fc",
        "af65f62122a95e6df03c963cd3b643aeb002d6bb",
        "7c376e8eea13956481b72bc39a84df57de93788e",
    }
)

REQUIRED_ANCESTORS = frozenset(
    {
        "a67461aeb1f8dabb20195bb21f5b3980f6cc7a58",
        "0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1",
    }
)

ZHIYUAN_FINDING_IDS = frozenset(range(1, 9))

FORBIDDEN_LANE_SCOPES = frozenset({"main-beta", "stable"})

RUN_TERMINAL_STATUSES = frozenset(
    {"COMPLETED", "PARTIAL", "FAILED", "CANCELED", "EXPIRED"}
)

COMMIT_HEX = re.compile(r"^[0-9a-f]{40}$")
INT32_MAX = 2147483647


class DuplicateKeyError(ValueError):
    """JSON 对象里同一个字段出现两次。"""


def is_strict_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def is_nonneg_int(value: object) -> bool:
    return is_strict_int(value) and value >= 0


def is_int32_amount(value: object) -> bool:
    return is_strict_int(value) and 0 <= value <= INT32_MAX


def is_nonempty_str(value: object) -> bool:
    return isinstance(value, str) and value.strip() != ""


def is_test_lane_scope(value: object) -> bool:
    return (
        is_nonempty_str(value)
        and value == value.strip()
        and value.lower() not in FORBIDDEN_LANE_SCOPES
    )


def normalize_commit(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    candidate = value.strip().lower()
    if COMMIT_HEX.fullmatch(candidate):
        return candidate
    return None


def reject_json_constant(value: str) -> object:
    raise ValueError(f"非法 JSON 常量 {value}")


def object_pairs_no_duplicates(pairs: list[tuple[str, object]]) -> dict:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise DuplicateKeyError(key)
        result[key] = value
    return result


def json_safe(value: object) -> object:
    if isinstance(value, str):
        return value.encode("utf-8", "backslashreplace").decode("utf-8")
    if isinstance(value, list):
        return [json_safe(item) for item in value]
    if isinstance(value, dict):
        return {json_safe(key): json_safe(item) for key, item in value.items()}
    return value


def fail(reasons: list[str]) -> dict:
    return {"verdict": "不通过", "reasons": reasons}


def load_record(raw: bytes) -> tuple[object | None, str | None]:
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        return None, "输入必须是合法 UTF-8"
    try:
        return (
            json.loads(
                text,
                parse_constant=reject_json_constant,
                object_pairs_hook=object_pairs_no_duplicates,
            ),
            None,
        )
    except RecursionError:
        return None, "记录嵌套过深，无法解析"
    except DuplicateKeyError:
        return None, "同一字段不能出现两次"
    except (json.JSONDecodeError, ValueError, TypeError):
        return None, "记录必须是 JSON 对象"


def timestamps_contradict(record: dict) -> bool:
    if "created_at" not in record or "renewed_at" not in record:
        return False
    created_at = record.get("created_at")
    renewed_at = record.get("renewed_at")
    if not isinstance(created_at, str) or not isinstance(renewed_at, str):
        return True
    try:
        created = datetime.fromisoformat(created_at)
        renewed = datetime.fromisoformat(renewed_at)
    except ValueError:
        return True
    return created >= renewed


def judge(record: object) -> dict:
    try:
        return _judge(record)
    except RecursionError:
        return fail(["记录嵌套过深，无法解析"])
    except Exception as exc:
        return fail([f"判断过程异常: {type(exc).__name__}"])


def _judge(record: object) -> dict:
    reasons: list[str] = []
    if not isinstance(record, dict):
        return fail(["记录必须是 JSON 对象"])

    kind = record.get("kind")
    if not isinstance(kind, str) or kind not in KINDS:
        reasons.append("kind 不是约定的核对种类")
        return fail(reasons)

    if kind == "source_grep":
        pattern = record.get("pattern")
        path = record.get("path")
        if not is_nonempty_str(pattern) or not is_nonempty_str(path):
            reasons.append("pattern 与 path 必须是非空字符串")
        expected = record.get("expected_count")
        actual = record.get("actual_count")
        if not is_strict_int(expected) or not is_strict_int(actual):
            reasons.append("expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数")
        elif expected < 0 or actual < 0:
            reasons.append("expected_count 与 actual_count 必须不小于 0")
        elif actual != expected:
            reasons.append(
                f"检索命中数与预期不一致：pattern={record.get('pattern')} "
                f"expected={expected} actual={actual}"
            )

    elif kind == "unit_test":
        class_name = record.get("class_name")
        if not is_nonempty_str(class_name):
            reasons.append("class_name 必须是非空字符串")
        tests_run = record.get("tests_run")
        failures = record.get("failures")
        errors = record.get("errors")
        if not is_strict_int(tests_run) or tests_run <= 0:
            reasons.append("tests_run 必须是大于 0 的整数，不能是布尔值或浮点数")
        if not is_strict_int(failures):
            reasons.append("failures 必须是整数 0，不能是布尔值或浮点数")
        elif failures != 0:
            reasons.append("failures 必须是 0")
        if not is_strict_int(errors):
            reasons.append("errors 必须是整数 0，不能是布尔值或浮点数")
        elif errors != 0:
            reasons.append("errors 必须是 0")
        if "skipped" in record:
            skipped = record.get("skipped")
            if not is_strict_int(skipped) or skipped < 0:
                reasons.append("skipped 必须是不小于 0 的整数，不能是布尔值或浮点数")
            elif is_strict_int(tests_run) and tests_run > 0 and skipped > tests_run:
                reasons.append("skipped 不能大于 tests_run")
            elif is_strict_int(tests_run) and tests_run > 0 and skipped == tests_run:
                reasons.append("全部跳过不能判通过")

    elif kind == "component_count":
        row = record.get("data_object_row")
        version_row = record.get("data_object_version_row")
        if not is_strict_int(row) or row != 25:
            reasons.append("DataObjectRow 组件个数不是 25")
        if not is_strict_int(version_row) or version_row != 17:
            reasons.append("DataObjectVersionRow 组件个数不是 17")

    elif kind == "merge_exclusion":
        ancestors = record.get("ancestor_commits")
        if not isinstance(ancestors, list) or not ancestors:
            reasons.append("ancestor_commits 必须是非空字符串组成的列表")
        else:
            normalized: list[str] = []
            invalid = False
            for item in ancestors:
                commit = normalize_commit(item)
                if commit is None:
                    invalid = True
                    break
                normalized.append(commit)
            if invalid:
                reasons.append("ancestor_commits 每个元素必须是 40 位十六进制提交号")
            else:
                excluded_present = [item for item in normalized if item in EXCLUDED_COMMITS]
                if excluded_present:
                    reasons.append("工作副本祖先含被排除提交: " + ",".join(excluded_present))
                missing = [item for item in REQUIRED_ANCESTORS if item not in normalized]
                if missing:
                    reasons.append("工作副本缺少应合入祖先: " + ",".join(missing))
        origin = record.get("origin_v14")
        if origin != "e8b890c1ffced3312dc5216643365d51eae7841f":
            reasons.append("origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f")

    elif kind == "no_bailian":
        count = record.get("bailian_hit_count")
        if not is_strict_int(count) or count != 0:
            reasons.append("条件筛选路径命中了百炼客户端或生产密钥配置")

    elif kind == "live_run":
        lane_tag = record.get("lane_tag")
        traffic_scope = record.get("traffic_scope_id")
        request_scope = record.get("request_scope_id")
        if not is_test_lane_scope(lane_tag) or not is_test_lane_scope(traffic_scope):
            reasons.append(
                "lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable"
            )
        elif lane_tag != traffic_scope:
            reasons.append("运行行 lane_tag 与实例 AF_LANE_TRAFFIC_SCOPE_ID 不相等")
        if "request_scope_id" in record:
            if not is_test_lane_scope(request_scope):
                reasons.append("request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable")
            elif request_scope != lane_tag or request_scope != traffic_scope:
                reasons.append("请求头范围编号、运行行 lane_tag 与实例 AF_LANE_TRAFFIC_SCOPE_ID 必须三者相等")
        if record.get("renewed_at_after_created") is not True:
            reasons.append("租约行 renewed_at 没有出现晚于创建时刻的更新")
        if timestamps_contradict(record):
            reasons.append("created_at 没有早于 renewed_at")
        final_status = record.get("final_status")
        if not isinstance(final_status, str) or final_status not in RUN_TERMINAL_STATUSES:
            reasons.append("测试通道内生成或修改运行没有走到终态")

    elif kind == "live_credit":
        remaining = record.get("remaining_credits")
        total = record.get("total_credits")
        used = record.get("used_credits")
        if not all(is_strict_int(item) for item in (remaining, total, used)):
            reasons.append("remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数")
        elif remaining < 0 or total < 0 or used < 0:
            reasons.append("remaining_credits、total_credits、used_credits 必须不小于 0")
        elif remaining > INT32_MAX or total > INT32_MAX or used > INT32_MAX:
            reasons.append("remaining_credits、total_credits、used_credits 不能超过 int32 上限")
        else:
            expected_remaining = total - used
            if remaining != expected_remaining:
                reasons.append(
                    f"remaining_credits 不是总额减已用：remaining={remaining} total={total} used={used}"
                )
            if "user_table_credit" in record:
                user_table_credit = record.get("user_table_credit")
                if not is_strict_int(user_table_credit) or user_table_credit < 0:
                    reasons.append("user_table_credit 必须是不小于 0 的整数，表示用户表 credit 列")
                elif user_table_credit > INT32_MAX:
                    reasons.append("user_table_credit 不能超过 int32 上限")
                elif user_table_credit != total:
                    reasons.append("user_table_credit 必须等于 total_credits")
                elif remaining == user_table_credit and used != 0:
                    reasons.append("把用户表 credit 列当成了剩余积分")
        used_is_zero = record.get("used_is_zero")
        if used_is_zero is not True:
            reasons.append("联调账号已用不是 0")
        elif not is_strict_int(used) or used != 0:
            reasons.append("used_is_zero 为真时 used_credits 必须是 0")
        findings = record.get("zhiyuan_findings_checked")
        if (
            not isinstance(findings, list)
            or not findings
            or not all(is_strict_int(item) and 1 <= item <= 8 for item in findings)
        ):
            reasons.append("zhiyuan_findings_checked 必须是 1 到 8 的整数列表")
        elif len(findings) != len(set(findings)):
            reasons.append("zhiyuan_findings_checked 不能有重复元素")
        else:
            missing_findings = sorted(ZHIYUAN_FINDING_IDS - set(findings))
            if missing_findings:
                reasons.append("志远八项清单未逐项对照: " + ",".join(str(item) for item in missing_findings))
        if record.get("debit_error_code") != "OK":
            reasons.append("第一次真实预扣没有返回 OK")
        if record.get("settle_error_code") != "OK":
            reasons.append("第一次真实结算没有返回 OK")

    elif kind == "hello_probe":
        if record.get("dubbo_service_key") != "datafrog/world.willfrog.datafrog.idl.DataObjectService":
            reasons.append("探测键不是 DataObjectService")
        if record.get("registration_service_name") != (
            "providers:world.willfrog.datafrog.idl.DataObjectService::datafrog"
        ):
            reasons.append("注册名不是带 datafrog 分组的 DataObjectService")
        present = record.get("hello_service_present") if "hello_service_present" in record else object()
        if present is True:
            reasons.append("问候服务仍在源码或探测名单里")
        elif present is not False:
            reasons.append("hello_service_present 必须是布尔值 false")

    return {"verdict": "通过" if not reasons else "不通过", "reasons": reasons}


SELF_TEST_CASES = [
    (
        {
            "kind": "source_grep",
            "pattern": "NacosConfigBridge",
            "path": "datafrog-server/src/main",
            "expected_count": 0,
            "actual_count": 0,
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "source_grep",
            "pattern": "NacosConfigBridge",
            "path": "datafrog-server/src/main",
            "expected_count": 0,
            "actual_count": 1,
        },
        "不通过",
        ["检索命中数与预期不一致：pattern=NacosConfigBridge expected=0 actual=1"],
    ),
    (
        {
            "kind": "unit_test",
            "class_name": "LaneWebFilterTest",
            "tests_run": 5,
            "failures": 0,
            "errors": 0,
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "unit_test",
            "class_name": "LaneWebFilterTest",
            "tests_run": 5,
            "failures": 1,
            "errors": 0,
        },
        "不通过",
        ["failures 必须是 0"],
    ),
    (
        {"kind": "component_count", "data_object_row": 25, "data_object_version_row": 17},
        "通过",
        [],
    ),
    (
        {"kind": "component_count", "data_object_row": 22, "data_object_version_row": 16},
        "不通过",
        ["DataObjectRow 组件个数不是 25", "DataObjectVersionRow 组件个数不是 17"],
    ),
    (
        {
            "kind": "merge_exclusion",
            "origin_v14": "e8b890c1ffced3312dc5216643365d51eae7841f",
            "ancestor_commits": [
                "a67461aeb1f8dabb20195bb21f5b3980f6cc7a58",
                "0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1",
            ],
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "merge_exclusion",
            "origin_v14": "e8b890c1ffced3312dc5216643365d51eae7841f",
            "ancestor_commits": [
                "a67461aeb1f8dabb20195bb21f5b3980f6cc7a58",
                "23768c95afeaf0c3c3e01f9a7e73920ccd21b9a4",
            ],
        },
        "不通过",
        [
            "工作副本祖先含被排除提交: 23768c95afeaf0c3c3e01f9a7e73920ccd21b9a4",
            "工作副本缺少应合入祖先: 0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1",
        ],
    ),
    (
        {"kind": "no_bailian", "bailian_hit_count": 0},
        "通过",
        [],
    ),
    (
        {"kind": "no_bailian", "bailian_hit_count": 1},
        "不通过",
        ["条件筛选路径命中了百炼客户端或生产密钥配置"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "COMPLETED",
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "main-beta",
            "renewed_at_after_created": False,
            "final_status": "RUNNING",
        },
        "不通过",
        [
            "lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable",
            "租约行 renewed_at 没有出现晚于创建时刻的更新",
            "测试通道内生成或修改运行没有走到终态",
        ],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 27,
            "total_credits": 27,
            "used_credits": 0,
            "user_table_credit": 27,
            "used_is_zero": True,
            "zhiyuan_findings_checked": [1, 2, 3, 4, 5, 6, 7, 8],
            "debit_error_code": "OK",
            "settle_error_code": "OK",
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 27,
            "total_credits": 100,
            "used_credits": 80,
            "user_table_credit": 100,
            "used_is_zero": False,
            "zhiyuan_findings_checked": [1, 2],
            "debit_error_code": "INSUFFICIENT_CREDITS",
            "settle_error_code": "INVALID_ARGUMENT",
        },
        "不通过",
        [
            "remaining_credits 不是总额减已用：remaining=27 total=100 used=80",
            "联调账号已用不是 0",
            "志远八项清单未逐项对照: 3,4,5,6,7,8",
            "第一次真实预扣没有返回 OK",
            "第一次真实结算没有返回 OK",
        ],
    ),
    (
        {
            "kind": "hello_probe",
            "dubbo_service_key": "datafrog/world.willfrog.datafrog.idl.DataObjectService",
            "registration_service_name": "providers:world.willfrog.datafrog.idl.DataObjectService::datafrog",
            "hello_service_present": False,
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "hello_probe",
            "dubbo_service_key": "world.willfrog.datafrog.idl.HelloService",
            "registration_service_name": "providers:world.willfrog.datafrog.idl.HelloService::",
            "hello_service_present": True,
        },
        "不通过",
        [
            "探测键不是 DataObjectService",
            "注册名不是带 datafrog 分组的 DataObjectService",
            "问候服务仍在源码或探测名单里",
        ],
    ),
    (
        {
            "kind": "hello_probe",
            "dubbo_service_key": "datafrog/world.willfrog.datafrog.idl.DataObjectService",
            "registration_service_name": "providers:world.willfrog.datafrog.idl.DataObjectService::datafrog",
        },
        "不通过",
        ["hello_service_present 必须是布尔值 false"],
    ),
    (
        {
            "kind": "hello_probe",
            "dubbo_service_key": "datafrog/world.willfrog.datafrog.idl.DataObjectService",
            "registration_service_name": "providers:world.willfrog.datafrog.idl.DataObjectService::datafrog",
            "hello_service_present": "yes",
        },
        "不通过",
        ["hello_service_present 必须是布尔值 false"],
    ),
    (
        {
            "kind": "hello_probe",
            "dubbo_service_key": "datafrog/world.willfrog.datafrog.idl.DataObjectService",
            "registration_service_name": "providers:world.willfrog.datafrog.idl.DataObjectService::datafrog",
            "hello_service_present": 1,
        },
        "不通过",
        ["hello_service_present 必须是布尔值 false"],
    ),
    (
        {
            "kind": "unit_test",
            "class_name": "LaneWebFilterTest",
            "tests_run": 5,
            "failures": False,
            "errors": 0,
        },
        "不通过",
        ["failures 必须是整数 0，不能是布尔值或浮点数"],
    ),
    (
        {
            "kind": "unit_test",
            "class_name": "LaneWebFilterTest",
            "tests_run": 5,
            "failures": 0.0,
            "errors": 0,
        },
        "不通过",
        ["failures 必须是整数 0，不能是布尔值或浮点数"],
    ),
    (
        {
            "kind": "source_grep",
            "pattern": "NacosConfigBridge",
            "path": "datafrog-server/src/main",
            "expected_count": 1,
            "actual_count": True,
        },
        "不通过",
        ["expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "CANCELLED",
        },
        "不通过",
        ["测试通道内生成或修改运行没有走到终态"],
    ),
    (
        {
            "kind": "merge_exclusion",
            "origin_v14": "e8b890c1ffced3312dc5216643365d51eae7841f",
            "ancestor_commits": "23768c95afeaf0c3c3e01f9a7e73920ccd21b9a4",
        },
        "不通过",
        ["ancestor_commits 必须是非空字符串组成的列表"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "main-beta",
            "traffic_scope_id": "main-beta",
            "renewed_at_after_created": True,
            "final_status": "COMPLETED",
        },
        "不通过",
        ["lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "",
            "traffic_scope_id": "",
            "renewed_at_after_created": True,
            "final_status": "COMPLETED",
        },
        "不通过",
        ["lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": 1,
            "traffic_scope_id": 1,
            "renewed_at_after_created": True,
            "final_status": "COMPLETED",
        },
        "不通过",
        ["lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable"],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 70,
            "total_credits": 100,
            "used_credits": 30,
            "used_is_zero": True,
            "zhiyuan_findings_checked": [1, 2, 3, 4, 5, 6, 7, 8],
            "debit_error_code": "OK",
            "settle_error_code": "OK",
        },
        "不通过",
        ["used_is_zero 为真时 used_credits 必须是 0"],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 0,
            "total_credits": 0,
            "used_credits": 0,
            "used_is_zero": True,
            "zhiyuan_findings_checked": [1.0, 2, 3, 4, 5, 6, 7, 8],
            "debit_error_code": "OK",
            "settle_error_code": "OK",
        },
        "不通过",
        ["zhiyuan_findings_checked 必须是 1 到 8 的整数列表"],
    ),
    (
        {
            "kind": "source_grep",
            "path": "datafrog-server/src/main",
            "expected_count": 0,
            "actual_count": 0,
        },
        "不通过",
        ["pattern 与 path 必须是非空字符串"],
    ),
    (
        {
            "kind": "unit_test",
            "class_name": "LaneWebFilterTest",
            "tests_run": 5,
            "skipped": 5,
            "failures": 0,
            "errors": 0,
        },
        "不通过",
        ["全部跳过不能判通过"],
    ),
    (
        [
            {
                "kind": "source_grep",
                "pattern": "NacosConfigBridge",
                "path": "datafrog-server/src/main",
                "expected_count": 0,
                "actual_count": 0,
            }
        ],
        "不通过",
        ["记录必须是 JSON 对象"],
    ),
]

FIELD_REJECT_CASES = [
    (1, "不通过", ['记录必须是 JSON 对象']),
    (True, "不通过", ['记录必须是 JSON 对象']),
    (None, "不通过", ['记录必须是 JSON 对象']),
    ({'kind': 'grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['kind 不是约定的核对种类']),
    ({'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['kind 不是约定的核对种类']),
    ({'kind': 'source_grep', 'pattern': '', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': ' ', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': True, 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': False, 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 1.0, 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': None, 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': '', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': ' ', 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': True, 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': False, 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 1.0, 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': None, 'expected_count': 0, 'actual_count': 0}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'unit_test', 'tests_run': 5, 'failures': 0, 'errors': 0}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'unit_test', 'class_name': '', 'tests_run': 5, 'failures': 0, 'errors': 0}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'unit_test', 'class_name': ' ', 'tests_run': 5, 'failures': 0, 'errors': 0}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'unit_test', 'class_name': True, 'tests_run': 5, 'failures': 0, 'errors': 0}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'unit_test', 'class_name': False, 'tests_run': 5, 'failures': 0, 'errors': 0}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'unit_test', 'class_name': 1.0, 'tests_run': 5, 'failures': 0, 'errors': 0}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'unit_test', 'class_name': None, 'tests_run': 5, 'failures': 0, 'errors': 0}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'merge_exclusion', 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f']),
    ({'kind': 'merge_exclusion', 'origin_v14': '', 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f']),
    ({'kind': 'merge_exclusion', 'origin_v14': ' ', 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f']),
    ({'kind': 'merge_exclusion', 'origin_v14': True, 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f']),
    ({'kind': 'merge_exclusion', 'origin_v14': False, 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f']),
    ({'kind': 'merge_exclusion', 'origin_v14': 1.0, 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f']),
    ({'kind': 'merge_exclusion', 'origin_v14': None, 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['origin/v1.4 不是 e8b890c1ffced3312dc5216643365d51eae7841f']),
    ({'kind': 'live_run', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': '', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': ' ', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': True, 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': False, 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 1.0, 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': None, 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': '', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': ' ', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': True, 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': False, 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 1.0, 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': None, 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True}, "不通过", ['测试通道内生成或修改运行没有走到终态']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': ''}, "不通过", ['测试通道内生成或修改运行没有走到终态']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': ' '}, "不通过", ['测试通道内生成或修改运行没有走到终态']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': True}, "不通过", ['测试通道内生成或修改运行没有走到终态']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': False}, "不通过", ['测试通道内生成或修改运行没有走到终态']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 1.0}, "不通过", ['测试通道内生成或修改运行没有走到终态']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': None}, "不通过", ['测试通道内生成或修改运行没有走到终态']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'settle_error_code': 'OK'}, "不通过", ['第一次真实预扣没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': '', 'settle_error_code': 'OK'}, "不通过", ['第一次真实预扣没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': ' ', 'settle_error_code': 'OK'}, "不通过", ['第一次真实预扣没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': True, 'settle_error_code': 'OK'}, "不通过", ['第一次真实预扣没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': False, 'settle_error_code': 'OK'}, "不通过", ['第一次真实预扣没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 1.0, 'settle_error_code': 'OK'}, "不通过", ['第一次真实预扣没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': None, 'settle_error_code': 'OK'}, "不通过", ['第一次真实预扣没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK'}, "不通过", ['第一次真实结算没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': ''}, "不通过", ['第一次真实结算没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': ' '}, "不通过", ['第一次真实结算没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': True}, "不通过", ['第一次真实结算没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': False}, "不通过", ['第一次真实结算没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 1.0}, "不通过", ['第一次真实结算没有返回 OK']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': None}, "不通过", ['第一次真实结算没有返回 OK']),
    ({'kind': 'hello_probe', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': False}, "不通过", ['探测键不是 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': '', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': False}, "不通过", ['探测键不是 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': ' ', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': False}, "不通过", ['探测键不是 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': True, 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': False}, "不通过", ['探测键不是 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': False, 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': False}, "不通过", ['探测键不是 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 1.0, 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': False}, "不通过", ['探测键不是 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': None, 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': False}, "不通过", ['探测键不是 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'hello_service_present': False}, "不通过", ['注册名不是带 datafrog 分组的 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': '', 'hello_service_present': False}, "不通过", ['注册名不是带 datafrog 分组的 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': ' ', 'hello_service_present': False}, "不通过", ['注册名不是带 datafrog 分组的 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': True, 'hello_service_present': False}, "不通过", ['注册名不是带 datafrog 分组的 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': False, 'hello_service_present': False}, "不通过", ['注册名不是带 datafrog 分组的 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 1.0, 'hello_service_present': False}, "不通过", ['注册名不是带 datafrog 分组的 DataObjectService']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': None, 'hello_service_present': False}, "不通过", ['注册名不是带 datafrog 分组的 DataObjectService']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'actual_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': '', 'actual_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': ' ', 'actual_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': True, 'actual_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': False, 'actual_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 1.0, 'actual_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': None, 'actual_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': ''}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': ' '}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': True}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': False}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 1.0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': None}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'failures': 0, 'errors': 0}, "不通过", ['tests_run 必须是大于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': '', 'failures': 0, 'errors': 0}, "不通过", ['tests_run 必须是大于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': ' ', 'failures': 0, 'errors': 0}, "不通过", ['tests_run 必须是大于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': True, 'failures': 0, 'errors': 0}, "不通过", ['tests_run 必须是大于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': False, 'failures': 0, 'errors': 0}, "不通过", ['tests_run 必须是大于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 1.0, 'failures': 0, 'errors': 0}, "不通过", ['tests_run 必须是大于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': None, 'failures': 0, 'errors': 0}, "不通过", ['tests_run 必须是大于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'errors': 0}, "不通过", ['failures 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': '', 'errors': 0}, "不通过", ['failures 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': ' ', 'errors': 0}, "不通过", ['failures 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': True, 'errors': 0}, "不通过", ['failures 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 1.0, 'errors': 0}, "不通过", ['failures 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': None, 'errors': 0}, "不通过", ['failures 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0}, "不通过", ['errors 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': ''}, "不通过", ['errors 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': ' '}, "不通过", ['errors 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': True}, "不通过", ['errors 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': False}, "不通过", ['errors 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': 1.0}, "不通过", ['errors 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': None}, "不通过", ['errors 必须是整数 0，不能是布尔值或浮点数']),
    ({'kind': 'component_count', 'data_object_version_row': 17}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'component_count', 'data_object_row': '', 'data_object_version_row': 17}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'component_count', 'data_object_row': ' ', 'data_object_version_row': 17}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'component_count', 'data_object_row': True, 'data_object_version_row': 17}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'component_count', 'data_object_row': False, 'data_object_version_row': 17}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'component_count', 'data_object_row': 1.0, 'data_object_version_row': 17}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'component_count', 'data_object_row': None, 'data_object_version_row': 17}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'component_count', 'data_object_row': 25}, "不通过", ['DataObjectVersionRow 组件个数不是 17']),
    ({'kind': 'component_count', 'data_object_row': 25, 'data_object_version_row': ''}, "不通过", ['DataObjectVersionRow 组件个数不是 17']),
    ({'kind': 'component_count', 'data_object_row': 25, 'data_object_version_row': ' '}, "不通过", ['DataObjectVersionRow 组件个数不是 17']),
    ({'kind': 'component_count', 'data_object_row': 25, 'data_object_version_row': True}, "不通过", ['DataObjectVersionRow 组件个数不是 17']),
    ({'kind': 'component_count', 'data_object_row': 25, 'data_object_version_row': False}, "不通过", ['DataObjectVersionRow 组件个数不是 17']),
    ({'kind': 'component_count', 'data_object_row': 25, 'data_object_version_row': 1.0}, "不通过", ['DataObjectVersionRow 组件个数不是 17']),
    ({'kind': 'component_count', 'data_object_row': 25, 'data_object_version_row': None}, "不通过", ['DataObjectVersionRow 组件个数不是 17']),
    ({'kind': 'no_bailian'}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'no_bailian', 'bailian_hit_count': ''}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'no_bailian', 'bailian_hit_count': ' '}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'no_bailian', 'bailian_hit_count': True}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'no_bailian', 'bailian_hit_count': False}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'no_bailian', 'bailian_hit_count': 1.0}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'no_bailian', 'bailian_hit_count': None}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'live_credit', 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': '', 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': ' ', 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': True, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': False, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 1.0, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': None, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': '', 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': ' ', 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': True, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': False, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 1.0, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': None, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': '', 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': ' ', 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': True, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': False, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 1.0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': None, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'final_status': 'COMPLETED'}, "不通过", ['租约行 renewed_at 没有出现晚于创建时刻的更新']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': '', 'final_status': 'COMPLETED'}, "不通过", ['租约行 renewed_at 没有出现晚于创建时刻的更新']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': ' ', 'final_status': 'COMPLETED'}, "不通过", ['租约行 renewed_at 没有出现晚于创建时刻的更新']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': False, 'final_status': 'COMPLETED'}, "不通过", ['租约行 renewed_at 没有出现晚于创建时刻的更新']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': 1.0, 'final_status': 'COMPLETED'}, "不通过", ['租约行 renewed_at 没有出现晚于创建时刻的更新']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': None, 'final_status': 'COMPLETED'}, "不通过", ['租约行 renewed_at 没有出现晚于创建时刻的更新']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['联调账号已用不是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': '', 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['联调账号已用不是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': ' ', 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['联调账号已用不是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': False, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['联调账号已用不是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': 1.0, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['联调账号已用不是 0']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': None, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['联调账号已用不是 0']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': ''}, "不通过", ['hello_service_present 必须是布尔值 false']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': ' '}, "不通过", ['hello_service_present 必须是布尔值 false']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': True}, "不通过", ['问候服务仍在源码或探测名单里']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': 1.0}, "不通过", ['hello_service_present 必须是布尔值 false']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': None}, "不通过", ['hello_service_present 必须是布尔值 false']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f'}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': ''}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': ' '}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': True}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': False}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': 1.0}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': None}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': '', 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': ' ', 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': True, 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': False, 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': 1.0, 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': None, 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': 0, 'skipped': ''}, "不通过", ['skipped 必须是不小于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': 0, 'skipped': ' '}, "不通过", ['skipped 必须是不小于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': 0, 'skipped': True}, "不通过", ['skipped 必须是不小于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': 0, 'skipped': False}, "不通过", ['skipped 必须是不小于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': 0, 'skipped': 1.0}, "不通过", ['skipped 必须是不小于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'class_name': 'LaneWebFilterTest', 'tests_run': 5, 'failures': 0, 'errors': 0, 'skipped': None}, "不通过", ['skipped 必须是不小于 0 的整数，不能是布尔值或浮点数']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': ''}, "不通过", ['request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': ' '}, "不通过", ['request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': True}, "不通过", ['request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': False}, "不通过", ['request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': 1.0}, "不通过", ['request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': None}, "不通过", ['request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': '', 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['user_table_credit 必须是不小于 0 的整数，表示用户表 credit 列']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': ' ', 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['user_table_credit 必须是不小于 0 的整数，表示用户表 credit 列']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': True, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['user_table_credit 必须是不小于 0 的整数，表示用户表 credit 列']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': False, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['user_table_credit 必须是不小于 0 的整数，表示用户表 credit 列']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 1.0, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['user_table_credit 必须是不小于 0 的整数，表示用户表 credit 列']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': None, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['user_table_credit 必须是不小于 0 的整数，表示用户表 credit 列']),
    ({'kind': 'source_grep', 'path': 'datafrog-server/src/main', 'expected_count': 0, 'actual_count': 0, 'pat': 'NacosConfigBridge'}, "不通过", ['pattern 与 path 必须是非空字符串']),
    ({'kind': 'source_grep', 'pattern': 'NacosConfigBridge', 'path': 'datafrog-server/src/main', 'actual_count': 0, 'expected': 0}, "不通过", ['expected_count 与 actual_count 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'unit_test', 'tests_run': 5, 'failures': 0, 'errors': 0, 'classname': 'LaneWebFilterTest'}, "不通过", ['class_name 必须是非空字符串']),
    ({'kind': 'component_count', 'data_object_version_row': 17, 'data_object_rows': 25}, "不通过", ['DataObjectRow 组件个数不是 25']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestors': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1']}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'no_bailian', 'hit_count': 0}, "不通过", ['条件筛选路径命中了百炼客户端或生产密钥配置']),
    ({'kind': 'live_run', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'lane': 'req09-scope'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_credit', 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK', 'remaining': 27}, "不通过", ['remaining_credits、total_credits、used_credits 必须是整数，不能是布尔值或浮点数']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_present': False}, "不通过", ['hello_service_present 必须是布尔值 false']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': []}, "不通过", ['ancestor_commits 必须是非空字符串组成的列表']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1', ' ']}, "不通过", ['ancestor_commits 每个元素必须是 40 位十六进制提交号']),
    ({'kind': 'merge_exclusion', 'origin_v14': 'e8b890c1ffced3312dc5216643365d51eae7841f', 'ancestor_commits': ['a67461aeb1f8dabb20195bb21f5b3980f6cc7a58', '0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1', True]}, "不通过", ['ancestor_commits 每个元素必须是 40 位十六进制提交号']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 27, 'total_credits': 27, 'used_credits': 0, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [True, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['zhiyuan_findings_checked 必须是 1 到 8 的整数列表']),
    ({'kind': 'live_credit', 'remaining_credits': 5, 'total_credits': -5, 'used_credits': -10, 'user_table_credit': 27, 'used_is_zero': True, 'zhiyuan_findings_checked': [1, 2, 3, 4, 5, 6, 7, 8], 'debit_error_code': 'OK', 'settle_error_code': 'OK'}, "不通过", ['remaining_credits、total_credits、used_credits 必须不小于 0', 'used_is_zero 为真时 used_credits 必须是 0']),
    ({'kind': 'live_run', 'lane_tag': 'stable', 'traffic_scope_id': 'stable', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': ' ', 'traffic_scope_id': ' ', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': ' req09-scope ', 'traffic_scope_id': ' req09-scope ', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'live_run', 'lane_tag': 'alpha', 'traffic_scope_id': 'beta', 'renewed_at_after_created': True, 'final_status': 'COMPLETED'}, "不通过", ['运行行 lane_tag 与实例 AF_LANE_TRAFFIC_SCOPE_ID 不相等']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': 'other'}, "不通过", ['请求头范围编号、运行行 lane_tag 与实例 AF_LANE_TRAFFIC_SCOPE_ID 必须三者相等']),
    ({'kind': 'live_run', 'lane_tag': 'req09-scope', 'traffic_scope_id': 'req09-scope', 'renewed_at_after_created': True, 'final_status': 'COMPLETED', 'request_scope_id': 'main-beta'}, "不通过", ['request_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable']),
    ({'kind': 'hello_probe', 'dubbo_service_key': 'datafrog/world.willfrog.datafrog.idl.DataObjectService', 'registration_service_name': 'providers:world.willfrog.datafrog.idl.DataObjectService::datafrog', 'hello_service_present': 0}, "不通过", ['hello_service_present 必须是布尔值 false']),
]

ROUND3_CASES = [
    (
        {"kind": [], "bailian_hit_count": 0},
        "不通过",
        ["kind 不是约定的核对种类"],
    ),
    (
        {"kind": {}, "bailian_hit_count": 0},
        "不通过",
        ["kind 不是约定的核对种类"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": [],
        },
        "不通过",
        ["测试通道内生成或修改运行没有走到终态"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": {},
        },
        "不通过",
        ["测试通道内生成或修改运行没有走到终态"],
    ),
    (
        {
            "kind": "merge_exclusion",
            "origin_v14": "e8b890c1ffced3312dc5216643365d51eae7841f",
            "ancestor_commits": [
                "a67461aeb1f8dabb20195bb21f5b3980f6cc7a58",
                "0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1",
                "23768C95AFEAF0C3C3E01F9A7E73920CCD21B9A4",
            ],
        },
        "不通过",
        ["工作副本祖先含被排除提交: 23768c95afeaf0c3c3e01f9a7e73920ccd21b9a4"],
    ),
    (
        {
            "kind": "merge_exclusion",
            "origin_v14": "e8b890c1ffced3312dc5216643365d51eae7841f",
            "ancestor_commits": [
                "a67461aeb1f8dabb20195bb21f5b3980f6cc7a58",
                "0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1",
                "23768c95",
            ],
        },
        "不通过",
        ["ancestor_commits 每个元素必须是 40 位十六进制提交号"],
    ),
    (
        {
            "kind": "merge_exclusion",
            "origin_v14": "e8b890c1ffced3312dc5216643365d51eae7841f",
            "ancestor_commits": [
                "a67461aeb1f8dabb20195bb21f5b3980f6cc7a58",
                "0dcc8171cf335e06ee48d90d11bbe7fb54cc8ca1",
                " 23768c95afeaf0c3c3e01f9a7e73920ccd21b9a4 ",
            ],
        },
        "不通过",
        ["工作副本祖先含被排除提交: 23768c95afeaf0c3c3e01f9a7e73920ccd21b9a4"],
    ),
    (
        {
            "kind": "merge_exclusion",
            "origin_v14": "e8b890c1ffced3312dc5216643365d51eae7841f",
            "ancestor_commits": [
                "A67461AEB1F8DABB20195BB21F5B3980F6CC7A58",
                "0DCC8171CF335E06EE48D90D11BBE7FB54CC8CA1",
            ],
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "SUCCEEDED",
        },
        "不通过",
        ["测试通道内生成或修改运行没有走到终态"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "FAILED_INCOMPLETE",
        },
        "不通过",
        ["测试通道内生成或修改运行没有走到终态"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "PARTIAL",
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "EXPIRED",
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "CANCELED",
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "FAILED",
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 27,
            "total_credits": 27,
            "used_credits": 0,
            "user_table_credit": 100,
            "used_is_zero": True,
            "zhiyuan_findings_checked": [1, 2, 3, 4, 5, 6, 7, 8],
            "debit_error_code": "OK",
            "settle_error_code": "OK",
        },
        "不通过",
        ["user_table_credit 必须等于 total_credits"],
    ),
    (
        {
            "kind": "source_grep",
            "pattern": "NacosConfigBridge",
            "path": "datafrog-server/src/main",
            "expected_count": -1,
            "actual_count": -1,
        },
        "不通过",
        ["expected_count 与 actual_count 必须不小于 0"],
    ),
    (
        {
            "kind": "unit_test",
            "class_name": "LaneWebFilterTest",
            "tests_run": 5,
            "failures": 0,
            "errors": 0,
            "skipped": 25,
        },
        "不通过",
        ["skipped 不能大于 tests_run"],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 27,
            "total_credits": 27,
            "used_credits": 0,
            "user_table_credit": 27,
            "used_is_zero": True,
            "zhiyuan_findings_checked": [1, 1, 2, 3, 4, 5, 6, 7, 8],
            "debit_error_code": "OK",
            "settle_error_code": "OK",
        },
        "不通过",
        ["zhiyuan_findings_checked 不能有重复元素"],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 3000000000,
            "total_credits": 3000000000,
            "used_credits": 0,
            "user_table_credit": 3000000000,
            "used_is_zero": True,
            "zhiyuan_findings_checked": [1, 2, 3, 4, 5, 6, 7, 8],
            "debit_error_code": "OK",
            "settle_error_code": "OK",
        },
        "不通过",
        ["remaining_credits、total_credits、used_credits 不能超过 int32 上限"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "MAIN-BETA",
            "traffic_scope_id": "MAIN-BETA",
            "renewed_at_after_created": True,
            "final_status": "COMPLETED",
        },
        "不通过",
        ["lane_tag 与 traffic_scope_id 必须是非空白字符串，并且不能是 main-beta 或 stable"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "COMPLETED",
            "created_at": "2026-12-10T10:00:00",
            "renewed_at": "2026-12-10T09:00:00",
        },
        "不通过",
        ["created_at 没有早于 renewed_at"],
    ),
    (
        {
            "kind": "live_run",
            "lane_tag": "req09-scope",
            "traffic_scope_id": "req09-scope",
            "request_scope_id": "req09-scope",
            "renewed_at_after_created": True,
            "final_status": "COMPLETED",
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "unit_test",
            "class_name": "LaneWebFilterTest",
            "tests_run": 5,
            "failures": 0,
            "errors": 0,
            "skipped": 0,
        },
        "通过",
        [],
    ),
    (
        {
            "kind": "live_credit",
            "remaining_credits": 27,
            "total_credits": 27,
            "used_credits": 0,
            "used_is_zero": True,
            "zhiyuan_findings_checked": [1, 2, 3, 4, 5, 6, 7, 8],
            "debit_error_code": "OK",
            "settle_error_code": "OK",
        },
        "通过",
        [],
    ),
]


def nested_array_bytes(depth: int) -> bytes:
    return ("[" * depth + "]" * depth).encode("ascii")


STDIN_CASES = [
    (b'{"kind":[],"bailian_hit_count":0}', "不通过"),
    (
        b'{"kind":"live_run","lane_tag":"req09-scope","traffic_scope_id":"req09-scope","renewed_at_after_created":true,"final_status":[]}',
        "不通过",
    ),
    (b"\xff\xfe", "不通过"),
    (nested_array_bytes(1000), "不通过"),
    (
        b'{"kind":"no_bailian","bailian_hit_count":0,"x":'
        + nested_array_bytes(1000)
        + b"}",
        "不通过",
    ),
    (
        '{"kind":"source_grep","pattern":"\\ud800","path":"datafrog-server/src/main","expected_count":0,"actual_count":1}'.encode(
            "ascii"
        ),
        "不通过",
    ),
    (b'{"kind":"no_bailian","bailian_hit_count":1,"bailian_hit_count":0}', "不通过"),
    (b'{"kind":"no_bailian","bailian_hit_count":NaN}', "不通过"),
    (b'{"kind":"no_bailian","bailian_hit_count":Infinity}', "不通过"),
]


SELF_TEST_CASES = SELF_TEST_CASES + FIELD_REJECT_CASES + ROUND3_CASES


def emit_result(result: dict) -> None:
    print(json.dumps(json_safe(result), ensure_ascii=False))


def evaluate_bytes(raw: bytes) -> dict:
    try:
        record, error = load_record(raw)
        if error is not None:
            return fail([error])
        return judge(record)
    except Exception as exc:
        return fail([f"判断过程异常: {type(exc).__name__}"])


def self_test() -> int:
    failed = []
    outputs = []
    for index, (record, expected_verdict, expected_reasons) in enumerate(SELF_TEST_CASES, start=1):
        result = judge(record)
        kind = record.get("kind") if isinstance(record, dict) else None
        outputs.append({"index": index, "kind": kind, **result})
        if result["verdict"] != expected_verdict or result["reasons"] != expected_reasons:
            failed.append(
                {
                    "index": index,
                    "expected_verdict": expected_verdict,
                    "expected_reasons": expected_reasons,
                    "actual": result,
                }
            )
    stdin_failed = []
    stdin_outputs = []
    for index, (raw, expected_verdict) in enumerate(STDIN_CASES, start=1):
        result = evaluate_bytes(raw)
        stdin_outputs.append({"index": index, **result})
        if result["verdict"] != expected_verdict:
            stdin_failed.append(
                {
                    "index": index,
                    "expected_verdict": expected_verdict,
                    "actual": result,
                }
            )
    report = {
        "cases": len(SELF_TEST_CASES),
        "failed": failed,
        "stdin_cases": len(STDIN_CASES),
        "stdin_failed": stdin_failed,
        "outputs": outputs,
        "stdin_outputs": stdin_outputs,
    }
    print(json.dumps(json_safe(report), ensure_ascii=False, indent=2))
    return 1 if failed or stdin_failed else 0


def main(argv: list[str]) -> int:
    if argv[1:] == ["--self-test"]:
        return self_test()
    try:
        raw = sys.stdin.buffer.read()
        emit_result(evaluate_bytes(raw))
        return 0
    except Exception:
        try:
            emit_result(fail(["记录无法解析或判断"]))
        except Exception:
            sys.stdout.buffer.write(
                b'{"verdict":"\xe4\xb8\x8d\xe9\x80\x9a\xe8\xbf\x87","reasons":["\xe8\xbe\x93\xe5\x87\xba\xe5\xbc\x82\xe5\xb8\xb8"]}\n'
            )
        return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
