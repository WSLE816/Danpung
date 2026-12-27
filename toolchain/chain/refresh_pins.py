#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""제품이 바뀐 버전의 기준 지문을 새 폴더에 만들고, 확인한 뒤 저장소에 옮긴다.

rebuild.py --refresh-pins TARGET이 package를 뺀 모든 단계, ARM 포터 빌드와 아홉 순정 조합의 규칙 재실행을 마치고
write()를 부른다. write()는 그 결과의 지문 파일을 저장소와 같은 경로로 TARGET에 쓴다.
저장소는 고치지 않는다. 옮길 때는 `refresh_pins.py apply TARGET`을 실행한다. 커밋은 사람이 한다.
그 커밋은 rebuild.py --refreshed가 단계를 다시 빌드하지 않고 조립한다. seal()이 남긴 기록을 take_over()가 대조한다.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

CHAIN_DIR = Path(__file__).resolve().parent
if str(CHAIN_DIR) not in sys.path:
    sys.path.insert(0, str(CHAIN_DIR))

import rebuild  # noqa: E402
from common import (  # noqa: E402
    PROFILE_DIR, ROOT, apply_lpd, md5_bytes, read_json, require, sha256_bytes, sha256_file, write_json,
)
from cp_history_check import backend_digest, backend_roots  # noqa: E402
import package_format as fmt  # noqa: E402
import package_usb  # noqa: E402
import porter_stage  # noqa: E402
import run_tests  # noqa: E402

RECORD = "refresh.json"
PINS = "packaging/binary-pins.json"
HOOKS = "src/kr-usbwifi-existing/hooks.json"
MANAGER = "toolchain/manager/release.json"
# 기준 프로필 두 개: 체인 폴더의 규칙 팩, 그 지문 문서, porter-fp 영수증에 적힌 팩 지문
REFERENCES = {
    "neev": ("porter-fp/pack", "porter-fp/porter-pins.json", "pack_sha256"),
    "neev040": ("neev040-port/ref040/pack", "neev040-port/porter-pins.json", "v040_pack_sha256"),
}


def clean_commit(root: Path) -> str:
    source = run_tests.checkout(root)
    require(source["clean"] is True, f"커밋하지 않은 변경이 있거나 Git 체크아웃이 아닙니다: {root}")
    return source["commit"]


def edited_since(root: Path, since: float) -> list[str]:
    """since(time.time())부터 고친 추적 파일. 고쳤다가 되돌려 커밋과 다시 같아진 파일도 나온다."""
    names = git(root, "ls-files", "-z").stdout.decode("utf-8").split("\0")[:-1]
    stats = ((name, os.lstat(root / name)) for name in names)
    return [name for name, stat in stats if max(stat.st_mtime, stat.st_ctime) >= since]


def git(root: Path, *args: str) -> subprocess.CompletedProcess:
    return subprocess.run(["git", "-C", str(root), *args], capture_output=True)


def encode(value) -> bytes:
    return (json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode("utf-8")


class Files(dict):
    """저장소 경로 -> 새 바이트. 저장소에 이미 있는 파일만 받는다."""

    def add(self, name: str, data: bytes) -> bytes:
        require((ROOT / name).is_file(), f"저장소에 없는 파일은 갱신하지 않습니다: {name}")
        self[name] = data
        return data

    def add_json(self, name: str, value) -> bytes:
        before = (ROOT / name).read_bytes()
        require(encode(json.loads(before)) == before, f"JSON 형식이 달라 그대로 다시 쓸 수 없습니다: {name}")
        return self.add(name, encode(value))


def check_source() -> None:
    """오래 걸리는 단계에 앞서, 사람이 소스 커밋에서 고쳐야 하는 값을 한꺼번에 확인한다."""
    problems = fmt.version_problems(ROOT)
    for folder in ("src/kr-usbwifi-existing", "src/kr-bluetooth"):
        problems += [f"fragment_sha256이 다릅니다: {folder}/{hook['fragment']}" for hook in read_json(ROOT / folder / "hooks.json")["hooks"]
                     if sha256_file(ROOT / folder / hook["fragment"]) != hook["fragment_sha256"]]
    try:
        package_usb.check_templates()
        package_usb.asm_package_rows.portable_tool(b"")
    except ValueError as exc:
        problems.append(f"{exc}. tools/build-lp-danpung.py와 tools/build-native-porter.py로 템플릿을 다시 빌드하고 {PINS}에 적으세요")
    require(not problems, "\n  ".join(["지문을 만들기 전에 고쳐서 커밋하세요.", *problems]))
    backend_digest_with(Files())
    if git(ROOT, "tag", "--list", "v" + fmt.VERSION).stdout.strip():
        print(f"{fmt.VERSION}은 이미 배포한 버전입니다. 규칙이 바뀌었으면 porter-fp에서 멈춥니다.", flush=True)


def check_published(built: dict) -> None:
    """porter-fp 결과의 두 규칙 팩에 rebuild.check_published를 적용한다."""
    rebuild.check_published({fmt.OFFICIAL_PROFILES[model]: built[field] for model, (_, _, field) in REFERENCES.items()})


def check_native_pins(stages: dict) -> None:
    """이 도구가 고치지 않는 네이티브 출력 지문. 어긋난 채 갱신하면 다음 Native 조립이 거절한다."""
    rows = {row["key"]: row for row in read_json(PROFILE_DIR / "profile.json")["patches"]}
    for name, stage in rebuild.SOURCE_STAGES.items():
        require(stages[stage]["output_sha256"] == rows[name]["output_sha256"],
                f"{name}이 프로필과 다릅니다. native-specs와 아홉 프로필의 네이티브 지문을 먼저 고치세요")


def refresh_binaries(files: Files, pins: dict, chain: Path, stages: dict, package: Path) -> None:
    def pin(name, digest):
        require(name in pins, f"{PINS}에 없는 항목: {name}")
        pins[name] = digest

    d_native = rebuild._build_d_native()
    folder = d_native.verify_d_native_dir(chain / "d-native", require_pins=False)
    for name in d_native.PRODUCT_NAMES:
        pin("d-native/" + name, sha256_file(folder / name))
    pin("d_native_source_sha256", d_native.d_native_source_digest(ROOT))

    members = {p.relative_to(package).as_posix(): p.read_bytes() for p in package.rglob("*") if p.is_file()}
    require(members.pop(fmt.DEX_NATIVE_INDEX) == fmt.native_dex_index(members), "ARM 포터와 규칙 목록이 다릅니다")
    pin(fmt.DEX_NATIVE_TOOL, sha256_file(package / fmt.DEX_NATIVE_TOOL))
    pin(fmt.DEX_NATIVE_INDEX, sha256_file(package / fmt.DEX_NATIVE_INDEX))

    for name, digest in stages["components"]["built_sha256"].items():
        data = files.add("packaging/runtime/" + name, (chain / "components" / name).read_bytes())
        require(sha256_bytes(data) == digest, f"components 단계 뒤에 바뀐 파일: {name}")
        pin(name, digest)

    manager = stages["manager"]
    pin("dp-manager/DanpungManager.apk", manager["apk_sha256"])
    if manager["mode"] == "rebuilt-and-signed":
        signed, _ = json.JSONDecoder().raw_decode((chain / "manager/sign.log").read_text(encoding="utf-8"))
        apk = files.add("artifacts/DanpungManager.apk", (chain / "manager/DanpungManager.apk").read_bytes())
        release = read_json(ROOT / MANAGER)
        require(sha256_bytes(apk) == signed["apk_sha256"] == manager["apk_sha256"]
                and signed["cert_sha256"] == release["cert_sha256"], "서명한 관리 앱이 서명 결과나 인증서와 다릅니다")
        files.add_json(MANAGER, {**release, **{key: signed[key] for key in ("apk_sha256", "compared_members_sha256")}})


def refresh_stage_inputs(files: Files, stages: dict) -> None:
    """앞 단계의 DEX를 입력으로 고정한 두 명세."""
    spec = read_json(PROFILE_DIR / "chain-specs/chain.json")
    for key in ("dex_sha256", "delta_sha256"):
        spec["owner"]["expected_" + key] = stages["owner"][key]
    files.add_json((PROFILE_DIR / "chain-specs/chain.json").relative_to(ROOT).as_posix(), spec)
    hooks = read_json(ROOT / HOOKS)
    for app, row in stages["lanes"]["apps"].items():  # lanes를 거치지 않는 앱의 입력은 순정에서 바로 복원한 DEX다.
        if app in hooks["input_dex_sha256"]:
            hooks["input_dex_sha256"][app] = row["dex_sha256"]
    files.add_json(HOOKS, hooks)


def refresh_pack(files: Files, chain: Path, stages: dict, model: str, folder: str, profile: dict, stock: Path) -> dict:
    """기준 프로필의 규칙 팩과 직접 빌드한 DEX의 지문. 새 porter-pins.json 문서를 돌려준다."""
    pack, pins_path, field = REFERENCES[model]
    doc, was = read_json(chain / pins_path), read_json(ROOT / folder / "porter-pins.json")
    require(doc["pack_sha256"] == stages["porter-fp"][field]
            and doc["porter_sources_sha256"] == porter_stage.porter_sources_sha256(), f"{model}: 규칙 팩이 이 빌드의 것이 아닙니다")
    members = {f"files/porter/{name}": files.add(f"{folder}/porter/{name}", (chain / pack / name).read_bytes())
               for name in was["files"]}
    direct = read_json(chain / "neev040-port/fast-reference-rows.json") if model == "neev040" else {}
    for row in (r for r in profile["patches"] if r["kind"] == "odex"):
        app, built = row["key"], doc["reference_dex"][row["key"]]
        if model == "neev040":  # V040 델타는 지문만 남기고 파일은 저장소에 두지 않는다.
            fresh = direct[app]
            require(all(fresh[k] == built[k] for k in ("stock_md5", "out_md5", "output_sha256"))
                    and fresh["pkg_delta"] == row["pkg_delta"], f"{model}/{app}: 기준 델타가 규칙 팩의 DEX와 다릅니다")
            row["delta_sha256"] = fresh["delta_sha256"]
        else:
            delta = files.add(f"{folder}/{row['pkg_delta']}", (chain / row["pkg_delta"]).read_bytes())
            require(sha256_bytes(apply_lpd((stock / row["stock_rel"]).read_bytes(), delta)) == built["output_sha256"],
                    f"{model}/{app}: 델타가 규칙 팩과 다른 DEX를 복원합니다")
            row["delta_sha256"] = sha256_bytes(delta)
        row["out_md5"], row["output_sha256"] = built["out_md5"], built["output_sha256"]
    fmt.validate_porter_pins(members, doc, profile)
    return doc


def refresh_profiles(files: Files, chain: Path, stages: dict, ported: dict, stock_dirs: dict[str, Path]) -> dict[str, dict]:
    """아홉 프로필의 복원 지문. 기준 두 프로필은 직접 빌드한 DEX를, 나머지는 규칙 팩이 복원한 DEX를 고정한다."""
    rebuild.check_vehicle_receipts(ported)
    docs = {}
    for model, profile_id in fmt.OFFICIAL_PROFILES.items():
        folder, report = f"profiles/{profile_id}", ported["verify_" + model]
        require(all(not row["new_unresolved"] and not row["danpung_or_patched_unresolved"]
                    for row in report["dalvik_verify"].values()), f"{model}: 해석하지 못한 참조가 있습니다")
        profile = read_json(ROOT / folder / "profile.json")
        rebuild.vp.check_stock(profile, stock_dirs[model])
        if model in REFERENCES:
            docs[folder + "/porter-pins.json"] = refresh_pack(files, chain, stages, model, folder, profile, stock_dirs[model])
        for row in (r for r in profile["patches"] if r["kind"] == "odex"):
            restored = (chain / f"porter-fp/verify-{model}/{row['key']}.rebuilt.dex").read_bytes()
            require(sha256_bytes(restored) == report["apps"][row["key"]]["rebuilt_dex_sha256"],
                    f"{model}/{row['key']}: 검증 뒤에 바뀐 DEX")
            if model not in REFERENCES:
                row["out_md5"], row["output_sha256"] = md5_bytes(restored), sha256_bytes(restored)
        data = files.add_json(folder + "/profile.json", profile)
        if model == "neev":
            files.add("packaging/reference.sha256", (sha256_bytes(data) + "\n").encode("ascii"))
    return docs


def backend_digest_with(files: Files) -> str:
    """새 파일을 옮긴 뒤의 소스 지문. 저장소를 고치지 않도록 임시 사본에서 계산한다."""
    with tempfile.TemporaryDirectory(prefix="danpung-refresh-") as temp:
        copied = Path(temp)
        for name in git(ROOT, "ls-files", "-z", "--", *backend_roots(ROOT)).stdout.decode("utf-8").split("\0")[:-1]:
            (copied / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / name, copied / name)
        require(backend_digest(copied) == backend_digest(ROOT),
                "커밋에 없는 파일이 소스 지문에 들어갑니다. git status --ignored로 찾아 옮기세요")
        for name, data in files.items():
            if (copied / name).is_file():
                (copied / name).write_bytes(data)
        return backend_digest(copied)


def review(files: Files, pins: dict, stages: dict) -> dict:
    """검토할 요약. 거절할 잘못은 아니어도 고친 소스와 맞는지 확인해야 하는 변경은 notices에 적는다."""
    def outputs(data):
        return {row["key"]: row["output_sha256"] for row in json.loads(data)["patches"] if row["kind"] == "odex"}
    apps = {}
    for model, profile_id in fmt.OFFICIAL_PROFILES.items():
        name = f"profiles/{profile_id}/profile.json"
        old, new = outputs((ROOT / name).read_bytes()), outputs(files[name])
        apps[model] = [app for app in new if new[app] != old[app]]
    was, notices = read_json(ROOT / PINS), []
    changed = [name for name in pins if pins[name] != was[name]]
    for generation in ("260902", "261103"):
        models = [model for model, profile_id in fmt.OFFICIAL_PROFILES.items() if profile_id.endswith(generation)]
        for app in fmt.PORTER_APPS:
            found = [model for model in models if app in apps[model]]
            if found and found != models:
                notices.append(f"{app}이 같은 세대의 일부 차종에서만 바뀝니다: {', '.join(found)}")
    products = [name for name in changed if name.startswith("d-native/")]
    if products and "d_native_source_sha256" not in changed:
        notices.append(f"D-native 소스는 그대로인데 제품이 바뀝니다: {', '.join(products)}")
    name = f"profiles/{fmt.OFFICIAL_PROFILES['neev']}/porter-pins.json"
    field = "porter_sources_sha256"
    return {"apps": apps, "binary_pins": changed, "manager": stages["manager"]["mode"],
            "porter_sources_changed": json.loads(files[name])[field] != read_json(ROOT / name).get(field), "notices": notices}


def write(tools, chain: Path, target: Path, *, stages: dict, stock_dirs: dict[str, Path], ported: dict, package: Path,
          private_dir: Path, since: float) -> dict:
    """since는 단계를 시작하면서 체크아웃을 확인하기 전의 time.time()이다."""
    chain, target = Path(chain).resolve(), Path(target).resolve()
    commit = read_json(chain / "chain-receipt.json")["commit"]
    require(clean_commit(ROOT) == commit, f"체인을 만든 커밋이 아닙니다: {commit}")
    for protected in (ROOT, Path(private_dir).resolve()):
        require(not target.is_relative_to(protected), f"지문은 {protected} 밖의 새 폴더에 써야 합니다")
    require(not target.exists() or not any(target.iterdir()), f"새 폴더가 필요합니다: {target}")
    require(set(stock_dirs) == set(fmt.OFFICIAL_PROFILES), "아홉 순정 조합이 모두 필요합니다")
    missing = [name for name in rebuild.STAGES if name != "package" and stages.get(name, {}).get("pass") is not True]
    require(not missing, f"끝나지 않은 단계가 있습니다: {', '.join(missing)}")
    check_native_pins(stages)
    check_published(stages["porter-fp"])

    files, pins = Files(), read_json(ROOT / PINS)
    refresh_binaries(files, pins, chain, stages, package)
    refresh_stage_inputs(files, stages)
    docs = refresh_profiles(files, chain, stages, ported, stock_dirs)
    backend = backend_digest_with(files)
    for name, doc in docs.items():
        doc["backend_sources_sha256"] = backend
        pins[name] = sha256_bytes(files.add_json(name, doc))
    files.add_json(PINS, pins)

    summary, rows = review(files, pins, stages), {}
    for name, data in sorted(files.items()):
        (target / name).parent.mkdir(parents=True, exist_ok=True)
        (target / name).write_bytes(data)
        old, new = sha256_file(ROOT / name), sha256_bytes(data)
        rows[name] = {"old": old, "new": new, "changed": old != new}
    require(clean_commit(ROOT) == commit, "지문을 만드는 동안 체크아웃이 바뀌었습니다")
    edited = edited_since(ROOT, since)  # 조립은 이 결과를 다시 빌드하지 않는다. 잠깐 고친 소스로 만든 단계가 섞이면 안 된다.
    require(not edited, f"지문을 만드는 동안 고친 파일이 있습니다. 되돌렸어도 다시 실행하세요: {', '.join(edited[:5])}")
    record = {"schema": 1, "commit": commit, "host_os": "windows-native" if os.name == "nt" else "linux",
              "package_version": fmt.PACKAGE_VERSION, "backend_sources_sha256": backend, "review": summary, "files": rows}
    write_json(target / RECORD, record)
    changed = [name for name, row in rows.items() if row["changed"]]
    print(f"지문 파일 {len(rows)}개 가운데 {len(changed)}개가 바뀝니다: {target}", *("  " + name for name in changed),
          *(f"DEX {model}: {', '.join(apps) or '그대로'}" for model, apps in summary["apps"].items()),
          f"{PINS}: {', '.join(summary['binary_pins']) or '그대로'}",
          f"포터 소스: {'바뀜' if summary['porter_sources_changed'] else '그대로'}, 관리 앱: {summary['manager']}",
          *("확인 필요: " + notice for notice in summary["notices"]), sep="\n")
    return record


# ---- 지문만 바뀐 커밋의 조립 ----------------------------------------------------------------------------

def tool_state(tools) -> dict:
    """결과를 정하는 도구. 소스에 지문을 고정한 도구(Rust, Zig, R8 등)는 rebuild.py가 시작할 때마다 따로 대조한다."""
    java = subprocess.run([tools.java, "-version"], capture_output=True, text=True, check=True, timeout=60)
    files = [*str(tools.smali_cp).split(os.pathsep), tools.android_jar, tools.r8_jar, tools.aapt2_jar, tools.zig,
             *(tools.arm_tool(name) for name in ("as", "ld", "objcopy"))]
    return {"python": sys.version, "java": java.stderr + java.stdout,
            "files": [[Path(path).name, sha256_file(Path(path))] for path in files if path]}


def seal(tools, chain: Path, record: dict) -> None:
    """갱신이 끝난 폴더의 모든 파일과 도구의 지문을 적는다. 이 뒤에는 폴더를 고치지 않는다."""
    import qualify
    listed = sha256_file(qualify.write_handover(chain))
    write_json(chain / RECORD, {**record, "tools": tool_state(tools), "handover_sha256": listed})


def check_pin_commit(record: dict, root: Path) -> str:
    """HEAD가 단계를 빌드한 커밋에 기록한 지문 파일만 더한 바로 다음 커밋인지 확인한다. 지문이 그대로면 같은 커밋이다."""
    head, rows = clean_commit(root), record["files"]
    changed = sorted(name for name, row in rows.items() if row["old"] != row["new"])
    parents = git(root, "rev-list", "--parents", "-n", "1", "HEAD").stdout.decode("ascii").split()[1:]
    require(parents == [record["commit"]] if changed else head == record["commit"],
            f"단계를 빌드한 커밋 {record['commit']} 바로 뒤의 지문 커밋이 아닙니다: {head}")
    raw = git(root, "diff", "--raw", "--no-renames", "--no-ext-diff", record["commit"], "HEAD").stdout.decode("utf-8")
    edits = [line.split("\t") for line in raw.splitlines()]
    require(all((old, status) == (":" + new, "M") for old, new, _, _, status in (info.split() for info, _ in edits))
            and sorted(name for _, name in edits) == changed, "지문 파일이 아닌 변경이 커밋에 있거나 지문 파일이 빠졌습니다")
    wrong = [name for name, row in rows.items() if sha256_file(root / name) != row["new"]]
    require(not wrong, f"커밋한 지문 파일이 기록과 다릅니다: {', '.join(wrong)}")
    require(backend_digest(root) == record["backend_sources_sha256"], "소스 지문이 기록과 다릅니다")
    return head


def take_over(tools, chain: Path, out: Path, stock_dirs: dict[str, Path]) -> dict:
    """갱신에서 만든 결과를 새 폴더에 옮기고 새 커밋의 체인 영수증에 쓸 값을 돌려준다. 하나라도 다르면 거절한다.

    지문 파일에 따라 달라지는 결과는 셋이다. 규칙 팩 문서의 backend_sources_sha256은 여기서 새로 쓰고, 관리 앱 검증(manager)과
    커밋을 적는 ZIP(package)은 다시 실행한다. D-native, components, DEX, 규칙과 lp-dex-porter는 지문을 비교에만 쓴다.
    """
    import qualify
    record = read_json(chain / RECORD)
    head = check_pin_commit(record, ROOT)
    require(record["host_os"] == ("windows-native" if os.name == "nt" else "linux") and record["tools"] == tool_state(tools),
            "단계를 빌드한 도구와 지금 도구가 다릅니다")
    require(sha256_file(chain / qualify.HANDOVER) == record["handover_sha256"], "갱신 폴더의 파일 목록이 바뀌었습니다")
    rows = qualify.read_handover(chain)
    found = {path.relative_to(chain).as_posix() for path in chain.rglob("*") if not path.is_dir()}
    differ = sorted(found ^ {RECORD, qualify.HANDOVER, *(row["path"] for row in rows)})
    require(not differ, f"갱신 폴더의 파일이 빠졌거나 늘었습니다: {', '.join(differ[:3])}")

    def copy(row):
        data = (chain / row["path"]).read_bytes()
        require(len(data) == row["size"] and sha256_bytes(data) == row["sha256"], f"갱신 뒤에 바뀐 파일: {row['path']}")
        (out / row["path"]).parent.mkdir(parents=True, exist_ok=True)
        (out / row["path"]).write_bytes(data)
    with ThreadPoolExecutor(8) as pool:
        list(pool.map(copy, rows))

    was = read_json(out / "chain-receipt.json")
    require(was["commit"] == record["commit"] and set(was["stages"]) == set(rebuild.STAGES) - {"package"}
            and all(row["pass"] is True for row in was["stages"].values()), "끝나지 않은 갱신 폴더입니다")
    was = qualify.relocate(was, was["chain_root"], out)
    stages, rules, pins = was["stages"], was["rule_port"], read_json(ROOT / PINS)
    files = Files()
    refresh_stage_inputs(files, stages)
    for name, digest in stages["components"]["built_sha256"].items():
        files.add("packaging/runtime/" + name, (out / "components" / name).read_bytes())
        require(pins[name] == digest == sha256_bytes(files["packaging/runtime/" + name]), f"components가 핀과 다릅니다: {name}")
    for model, (_, path, _) in REFERENCES.items():
        name = f"profiles/{fmt.OFFICIAL_PROFILES[model]}/porter-pins.json"
        (out / path).write_bytes(files.add(name, encode({**read_json(out / path), "backend_sources_sha256": backend_digest(ROOT)})))
    wrong = [name for name, data in files.items() if (ROOT / name).read_bytes() != data]
    require(not wrong, f"단계 결과가 커밋된 지문과 다릅니다: {', '.join(wrong)}")
    require(rules["inputs"] == {
        "packs": {model: read_json(out / path)["pack_sha256"] for model, (_, path, _) in REFERENCES.items()},
        "porter_sources": porter_stage.porter_sources_sha256(), "commit": record["commit"],
        "stock": {model: porter_stage._vehicle_input_digest(path) for model, path in stock_dirs.items()},
    }, "규칙을 재실행한 입력이 지금과 다릅니다")
    rules["inputs"]["commit"] = head  # 입력이 모두 같으므로 이 커밋의 기록이다. 실제로 실행한 커밋은 stages_built에 있다.
    del stages["manager"]
    return {"stages": stages, "rule_port": rules, "rust_rebuild": was["rust_rebuild"], "stages_built": {
        "commit": record["commit"], "refresh_record_sha256": sha256_file(chain / RECORD),
        "pins": {name: row["new"] for name, row in record["files"].items() if row["old"] != row["new"]}}}


def apply(target: Path, root: Path = ROOT) -> list[str]:
    """기록한 커밋과 이전 지문이 모두 맞을 때만 바뀐 파일을 옮긴다. 옮기지 못했거나 결과가 기록과 다르면 되돌린다."""
    target, root = Path(target).resolve(), Path(root).resolve()
    record = read_json(target / RECORD)
    require(clean_commit(root) == record["commit"], f"지문을 만든 커밋이 아닙니다: {record['commit']}")
    pending, before = {}, {}
    for name, row in record["files"].items():
        path = root / name
        require(path.resolve().is_relative_to(root), f"저장소 밖의 경로: {name}")
        require(path.is_file() and sha256_file(path) == row["old"], f"이전 지문이 다릅니다: {name}")
        data = (target / name).read_bytes()
        require(sha256_bytes(data) == row["new"], f"새 파일이 기록과 다릅니다: {target / name}")
        if row["new"] != row["old"]:
            pending[name], before[name] = data, path.read_bytes()
    try:
        for name, data in pending.items():
            (root / name).write_bytes(data)
        moved = git(root, "diff", "--name-only", "-z").stdout.decode("utf-8").split("\0")[:-1]
        require(sorted(moved) == sorted(pending) and backend_digest(root) == record["backend_sources_sha256"],
                "옮긴 결과가 기록한 지문과 다릅니다")
    except BaseException:
        for name, data in before.items():
            if (root / name).read_bytes() != data:
                (root / name).write_bytes(data)
        raise
    return sorted(pending)


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("apply",))
    p.add_argument("target", type=Path, help="rebuild.py --refresh-pins가 만든 폴더")
    changed = apply(p.parse_args().target)
    print(f"{len(changed)}개 파일을 옮겼습니다. git diff로 확인하고 커밋하세요.", *("  " + name for name in changed), sep="\n")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError, KeyError) as exc:
        sys.exit(f"refresh_pins: {exc}")
