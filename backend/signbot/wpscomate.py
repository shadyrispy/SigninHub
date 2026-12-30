"""WPS Comate 每日签到 —— 纯 HTTP，整串登录 Cookie。

协议来源：L0NE-6 `wpscomate_daily.py` v1.0.0（MIT，https://github.com/L0NE-6），
与 Android 端 `WpsComateCheckin.kt` 是同一份协议的两个实现，改一处必须同步另一处。

    活动 606 / 任务 1009（Comate 每日签到领 100 智点）
    GET  .../activities/606/missions/1009          查任务
    POST .../activities/606/missions/1009/awards   领奖，body {}
    GET  /api/coserve/v1/billing/v3/compose/credits/entity/quota   回读智点

请求头必须带 `X-Proxy-Domain: http://plus.wps.cn`、`source: comate`、`x-app-id: comate`，
少了会被 ops 网关当成非 Comate 来源。

成功判据是**回读**：领奖返回 200 不算数，要重新 GET 到 status == "received" 才算签上。
"""

from __future__ import annotations

import json

import requests

HOST = "https://comate.wps.cn"
ACTIVITY_ID = 606
MISSION_ID = 1009
MISSION_URL = (
    f"{HOST}/api/coserve/v1/proxy/ops/activity/api/v1"
    f"/activities/{ACTIVITY_ID}/missions/{MISSION_ID}"
)
AWARD_URL = MISSION_URL + "/awards"
QUOTA_URL = f"{HOST}/api/coserve/v1/billing/v3/compose/credits/entity/quota"

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/150.0.0.0 Safari/537.36"
)
TIMEOUT = 30
STALE_HINT = "登录态已失效：请重新登录 comate.wps.cn"


def _resolve(cfg: dict) -> dict:
    """从配置里取 wps_sid / uid / 整串 Cookie。整串 Cookie 优先，缺 sid 时再拼。"""
    cookie = (cfg.get("cookie") or "").strip()
    sid = (cfg.get("wpsSid") or cfg.get("sid") or "").strip()
    uid = str(cfg.get("uid") or "").strip()
    if not cookie and sid:
        cookie = f"wps_sid={sid}"
        if uid:
            cookie += f"; uid={uid}"
    if not cookie:
        return {"error": "缺少凭据：填 comate.wps.cn 的 Cookie（含 wps_sid），或用 App 内登录页自动采集"}
    return {"cookie": cookie, "uid": uid}


def _headers(cookie: str, api: bool) -> dict:
    h = {
        "Cookie": cookie,
        "Accept": "*/*",
        "User-Agent": USER_AGENT,
        "Origin": HOST,
        "Referer": f"{HOST}/web",
    }
    if api:
        h.update({
            "Content-Type": "application/json",
            "X-Proxy-Domain": "http://plus.wps.cn",
            "source": "comate",
            "x-app-id": "comate",
        })
    return h


def _json(resp) -> dict | None:
    try:
        doc = resp.json()
    except Exception:
        return None
    return doc if isinstance(doc, dict) else None


def _is_login_html(resp) -> bool:
    text = (getattr(resp, "text", "") or "").lstrip()
    return resp.status_code in (301, 302, 401, 403) or text.startswith("<")


def fetch_mission(session: requests.Session, cookie: str) -> tuple[dict | None, str, bool]:
    """返回 (mission, 错误, authFailed)。mission 里至少要拿到 status。"""
    try:
        resp = session.get(MISSION_URL, headers=_headers(cookie, True), timeout=TIMEOUT)
    except requests.RequestException as exc:
        return None, f"网络请求失败：{str(exc)[:160]}", False
    if _is_login_html(resp):
        return None, STALE_HINT, True
    doc = _json(resp)
    if doc is None:
        return None, f"查询任务失败：响应不是 JSON（HTTP {resp.status_code}）", False
    if doc.get("code") not in (0, None):
        return None, f"查询任务失败：code={doc.get('code')} {doc.get('msg') or ''}".strip(), False
    data = doc if "status" in doc else (doc.get("data") if isinstance(doc.get("data"), dict) else {})
    if "status" not in data:
        return None, "查询任务失败：响应缺少 status", False
    return data, "", False


def fetch_quota(session: requests.Session, cookie: str) -> dict | None:
    try:
        resp = session.get(QUOTA_URL, headers=_headers(cookie, False), timeout=TIMEOUT)
    except requests.RequestException:
        return None
    doc = _json(resp)
    data = (doc or {}).get("data") if isinstance(doc, dict) else None
    items = data.get("list") if isinstance(data, dict) else None
    if not isinstance(items, list) or not items:
        return None
    return items[0] if isinstance(items[0], dict) else None


def _quota_text(q: dict | None) -> str:
    if not q:
        return ""
    prec = q.get("precision") if isinstance(q.get("precision"), dict) else {}
    remain = prec.get("remain")
    if remain is None:
        return ""
    return f"智点余额 {remain}"


def claim_award(session: requests.Session, cookie: str) -> tuple[bool, int, str, bool]:
    """返回 (ok, http, 错误, authFailed)。领奖接口 200 只代表"请求被接受"。"""
    try:
        resp = session.post(
            AWARD_URL, headers=_headers(cookie, True), json={}, timeout=TIMEOUT
        )
    except requests.RequestException as exc:
        return False, 0, f"领取失败：{str(exc)[:160]}", False
    if _is_login_html(resp):
        return False, resp.status_code, STALE_HINT, True
    if resp.status_code in (200, 201, 204):
        return True, resp.status_code, "", False
    return False, resp.status_code, f"领取失败：HTTP {resp.status_code}", False


def run(cfg: dict) -> dict:
    r = _resolve(cfg)
    if "error" in r:
        return {"status": "fail", "http_status": None, "message": r["error"],
                "points": "", "detail": ""}
    cookie = r["cookie"]
    session = requests.Session()
    mission, err, auth = fetch_mission(session, cookie)
    if mission is None:
        return {"status": "fail", "http_status": None, "message": err,
                "points": "", "detail": "", "auth_failed": auth}

    status = str(mission.get("status") or "").lower()
    quota_text = _quota_text(fetch_quota(session, cookie))
    detail = json.dumps({"activity": ACTIVITY_ID, "mission": MISSION_ID,
                         "status": status}, ensure_ascii=False)

    if status == "received":
        return {"status": "already", "http_status": 200,
                "message": "今日已领取 Comate 签到智点"
                           + (f"（{quota_text}）" if quota_text else ""),
                "points": "", "detail": detail}

    if status != "finished":
        return {"status": "fail", "http_status": 200,
                "message": f"签到未完成：任务状态 {status or '未知'}",
                "points": "", "detail": detail}

    ok, http, cerr, cauth = claim_award(session, cookie)
    if not ok:
        return {"status": "fail", "http_status": http or None, "message": cerr,
                "points": "", "detail": detail, "auth_failed": cauth}

    # 回读确认：领奖 200 不等于签上，必须再查一次变成 received
    after, aerr, aauth = fetch_mission(session, cookie)
    if after is None:
        return {"status": "fail", "http_status": http, "message": "领取后回读失败：" + aerr,
                "points": "", "detail": detail, "auth_failed": aauth}
    after_status = str(after.get("status") or "").lower()
    quota_text = _quota_text(fetch_quota(session, cookie))
    detail = json.dumps({"activity": ACTIVITY_ID, "mission": MISSION_ID,
                         "status": status, "status_after": after_status},
                        ensure_ascii=False)
    if after_status == "received":
        return {"status": "success", "http_status": http,
                "message": "已领取 Comate 每日签到智点"
                           + (f"（{quota_text}）" if quota_text else ""),
                "points": "", "detail": detail}
    return {"status": "fail", "http_status": http,
            "message": f"领取后状态未变成 received（{after_status or '未知'}）",
            "points": "", "detail": detail}


def quick(cfg: dict) -> dict:
    """只查本地凭据，不联网。"""
    out = {"token_ok": False, "token_len": 0, "reachable": None, "auth_ok": None,
           "checked_in": False, "claimable": False, "issues": [], "light": True}
    r = _resolve(cfg)
    if "error" in r:
        out["issues"].append(r["error"])
        return out
    out["token_ok"] = True
    out["token_len"] = len(r["cookie"])
    return out


def probe(cfg: dict) -> dict:
    out = {"token_ok": False, "token_len": 0, "reachable": False, "auth_ok": False,
           "checked_in": False, "claimable": False, "issues": []}
    r = _resolve(cfg)
    if "error" in r:
        out["issues"].append(r["error"])
        return out
    out["token_ok"] = True
    out["token_len"] = len(r["cookie"])
    session = requests.Session()
    mission, err, auth = fetch_mission(session, r["cookie"])
    if mission is None:
        out["auth_ok"] = not auth
        out["issues"].append(err)
        return out
    out["reachable"] = True
    out["auth_ok"] = True
    status = str(mission.get("status") or "").lower()
    out["checked_in"] = status == "received"
    out["claimable"] = status == "finished"
    q = fetch_quota(session, r["cookie"])
    if q:
        out["quota"] = q
        prec = q.get("precision") if isinstance(q.get("precision"), dict) else {}
        out["held"] = prec.get("remain")
    return out
