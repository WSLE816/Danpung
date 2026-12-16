"""무선 전환 관측을 시간순으로 읽는다. py -3.13 -B tools/wireless_replay.py LOG.zip

USB 로그 ZIP의 seg/*/events.txt[.N]과 conn.txt[.N] 또는 단일 텍스트 파일을 읽는다.
events-first.txt, detail.txt는 events.txt와 겹치므로 자동 병합하지 않는다.
wall_ms는 구간 내 첫 관측부터의 벽시계 차이다. ppstate와 AP의 up_ms는 각각
기록한 단조 시각이다. 발행자 간에 순번·세대를 결합하거나 관측을 명령으로 재생하지 않는다.
"""
from __future__ import annotations

import argparse
from datetime import datetime
import json
from pathlib import Path
import re
from zipfile import BadZipFile, ZipFile, is_zipfile


# DCore logd/basic.rs의 숫자 계약 중 전환 판독에 쓰는 행만 허용한다.
_SCHEMAS = {
    "ppstate": "v:1:1 src:1:99999999 seq:1:2147483647 lost:0:2147483647 sec:0:2147483647 ms:0:999 "
               "ev:0:14 sel:0:99999999 gen:0:99999999 target:0:2 phase:0:6 confirmed:0:1 queued:0:1 "
               "other:0:99999999 spp:0:1 cp:-1:99999999 cps:-1:3 aa:-1:99999999 aas:-1:3 same:-1:1",
    "switchdiag": "v:1:1 seq:1:99999999 event:1:8 gen:0:99999999 target:0:2 phase:0:6 status:-1:4 "
                  "attempt:0:20 confirmed:0:1 queued:0:1 result:0:15",
    "connselect": "v:1:1 seq:1:99999999 sw:0:99999999 reason:0:24 ttype:-1:255 ttransfer:-1:255 "
                  "ptype:-1:255 ptransfer:-1:255 status:-1:15",
    "connstatus": "v:1:1 seq:1:99999999 status:-1:15 type:-1:255 transfer:-1:255 caller:0:5",
    "connmask": "v:1:1 seq:1:99999999 site:1:3 mask:-1:15 gpm:-1:255 mode:-1:255 type:-1:255 "
                "transfer:-1:255 cur:-1:15 same:-1:1",
    "connattach": "v:1:1 seq:1:99999999 gen:0:99999999 op:1:2 result:0:8 why:0:15 ms:-1:9999999 "
                  "end:-1:9999999 go:-1:9999999 spp:-1:9999999 s2:-1:9999999",
    "connbt": "v:1:1 seq:1:99999999 gen:0:99999999 acl:-1:9999999 uuid:-1:9999999 hfp1:-1:9999999 "
              "hfp2:-1:9999999 rf:-1:9999999",
    "iap2-builtin": "v:1:1 channel:0:255",
    "systemevent": "v:1:1 domain:1:18 event:1:43 a:-1:255 b:-1:255 c:-1:255",
}
_SITES = (
    "initial", "selection_start", "selected", "end_schedule", "status", "busy", "message",
    "spp_request", "delegate_cp", "delegate_aa", "reset", "remove", "timeout", "disconnect", "idle_dispatch",
)
# 순정 콜백은 특정 폰이나 시도에 귀속할 수 없다. 화면 시작도 첫 프레임과 구별한다.
_SYSTEM = {
    ("CarPlayService", 2, 3): "cp_session_failed",
    ("CarPlayService", 2, 4): "cp_session_started",
    ("CarPlayService", 2, 5): "cp_session_finalized",
    ("CarPlayService", 2, 14): "cp_screen_callback",
    ("PhoneProjection", 6, 9): "disconnect_pp",
    ("PhoneProjection", 6, 10): "connect_pp",
    ("PhoneProjection", 6, 21): "connection_timeout",
    ("PhoneProjection", 6, 22): "spp_request",
    ("PhoneProjection", 6, 32): "spp_callback",
    ("AAProjection", 12, 1): "aa_connect_received",
    ("AAProjection", 12, 7): "gpm_status",
}
_LOG = re.compile(
    r"(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}) +([0-9]+) +[0-9]+ [VDIWEF] (\w+) *: "
    r"([a-z0-9-]+) (.+)", re.ASCII
)
_AP = re.compile(r"up=([0-9]{1,10})\.([0-9]{1,3}) connsnap v=1 .*? lease=(10|[0-9])/([0-9]{1,10})/([01-])(?: |$)")


def _fields(name, body):
    spec = _SCHEMAS[name].split()
    pairs = body.split(" ")
    if len(pairs) != len(spec):
        return None
    out = {}
    for pair, rule in zip(pairs, spec):
        key, lo, hi = rule.split(":")
        k, _, value = pair.partition("=")
        if key != k or not re.fullmatch(r"0|-?[1-9][0-9]{0,9}", value) or not int(lo) <= int(value) <= int(hi):
            return None
        out[key] = int(value)
    return out


def replay(lines):
    """단일 구간을 입력 순서대로 읽고 비식별 관측과 누락·역순 표식을 반환한다."""
    events, leases = [], []
    sequences, publishers = {}, {}
    start = last = last_ap = None
    rejected = 0
    for raw in lines:
        line = raw.decode("ascii", "replace").strip()
        if match := _AP.match(line):
            sec, frac, state, gen, valid = match.groups()
            if state != "0" and valid != "-":
                rejected += 1
                continue
            # 상태 1은 내장·순정 관리 USB를, 0은 GRT·기타 외부 AP를 각각 구별하지 못한다.
            if (state, gen, valid) != last_ap:
                last_ap = state, gen, valid
                leases.append(dict(up_ms=int(sec) * 1000 + int(frac.ljust(3, "0")), state=int(state),
                                   gen=int(gen), valid=None if valid == "-" else int(valid)))
            continue
        m = _LOG.fullmatch(line)
        if not m:
            continue
        stamp, pid, tag, name, body = m.groups()
        if name not in _SCHEMAS:
            continue
        expected_tag = "DanpungExistingAp" if name == "iap2-builtin" else "DanpungPPSwitch"
        if name != "systemevent" and tag != expected_tag:
            continue
        values = _fields(name, body)
        if values is None:
            rejected += name != "systemevent"
            continue
        if name == "systemevent":
            site = _SYSTEM.get((tag, values["domain"], values["event"]))
            if not site:
                continue
            values["site"] = site
        try:
            now = datetime.strptime("2000-" + stamp, "%Y-%m-%d %H:%M:%S.%f")
        except ValueError:
            rejected += 1
            continue
        if last is not None and now < last:
            values["wall_reset"] = True
            start = now
        last = now
        start = start or now
        if name == "ppstate":
            values["site"] = _SITES[values["ev"]]
            values["up_ms"] = values.pop("sec") * 1000 + values.pop("ms")
        if name in ("ppstate", "switchdiag"):
            # 두 순번은 서로 독립적이다. seq 이전 값은 과거 자료로 표시하고 기준을 후퇴시키지 않는다.
            key = name, pid, values.get("src")
            values["publisher"] = publishers.setdefault(key, len(publishers) + 1)
            seq = values["seq"]
            prev = sequences.get(key)
            if name == "switchdiag" and prev == 99999999 and seq == 1:
                sequences[key] = seq
            elif prev is not None and seq <= prev:
                values["stale"] = True
            else:
                if prev is not None and seq > prev + 1:
                    values["gap"] = seq - prev - 1
                sequences[key] = seq
        events.append(dict(wall_ms=round((now - start).total_seconds() * 1000), kind=name, **values))
    return dict(events=events, lease_changes=leases, rejected=rejected)


def read_log(path):
    """ZIP을 풀지 않고 구간별로 읽는다. 원본 경로·PID·기기 번호를 출력하지 않는다."""
    if not is_zipfile(path):
        with path.open("rb") as f:
            return [replay(f)]
    with ZipFile(path) as z:
        segments = {}
        for info in z.infolist():
            m = re.fullmatch(r"((?:.*/)?seg/s[0-9]+)/(events|conn)\.txt(?:\.([0-9]{1,3}))?", info.filename)
            if m:
                segment, kind, index = m.groups()
                segments.setdefault(segment, []).append((kind, -int(index or 0), info))

        def rows(files):
            for _, _, info in sorted(files, key=lambda item: item[:2]):
                with z.open(info) as f:
                    yield from f

        return [replay(rows(segments[key])) for key in sorted(segments)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    args = parser.parse_args()
    try:
        segments = read_log(args.log)
    except (BadZipFile, OSError, RuntimeError):
        parser.error("로그 입력을 읽을 수 없습니다.")
    if not any(s["events"] or s["lease_changes"] for s in segments):
        parser.error("지원되는 무선 관측이 없습니다.")
    print(json.dumps(segments, indent=2))


if __name__ == "__main__":
    main()
