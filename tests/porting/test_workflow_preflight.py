"""8대 프리/포스트플라이트 점검기(tools/workflow_preflight.py) 양성·음성 단위 테스트."""
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT)]
import package_format as fmt
import workflow_preflight as wp
from tests.porting.native_package import native_package, repacked
from tests.porting.test_qualify import evidence_files, qualification


def _git(repo: Path, *args: str, env: dict | None = None) -> subprocess.CompletedProcess:
    full_env = dict(os.environ)
    if env:
        full_env.update(env)
    return subprocess.run(
        ["git", *args], cwd=repo, capture_output=True, text=True,
        encoding="utf-8", errors="replace", env=full_env, check=True,
    )


def _init_temp_git_repo(
    repo: Path,
    *,
    author_name: str = "김단풍",
    author_email: str = "1234+danpung@users.noreply.github.com",
    committer_name: str | None = None,
    committer_email: str | None = None,
) -> None:
    repo.mkdir(parents=True, exist_ok=True)
    _git(repo, "init", "-q")
    (repo / "hello.py").write_bytes(b"print('ok')\n")
    _git(repo, "add", "hello.py")
    cname = author_name if committer_name is None else committer_name
    cemail = author_email if committer_email is None else committer_email
    _git(
        repo,
        "-c", f"user.name={cname}",
        "-c", f"user.email={cemail}",
        "commit", "-q", "-m", "initial commit",
        env={
            "GIT_AUTHOR_NAME": author_name,
            "GIT_AUTHOR_EMAIL": author_email,
            "GIT_COMMITTER_NAME": cname,
            "GIT_COMMITTER_EMAIL": cemail,
        },
    )


class WorkflowPreflightTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)

    def test_1_git_clean_positive_and_negative(self):
        repo = self.work / "repo-clean"
        _init_temp_git_repo(repo)
        self.assertEqual(wp.check_git_clean(repo)["status"], "PASS")

        # Untracked file fails by default, passes with allow_untracked=True
        (repo / "stray.txt").write_bytes(b"x\n")
        self.assertEqual(wp.check_git_clean(repo)["status"], "FAIL")
        self.assertEqual(wp.check_git_clean(repo, allow_untracked=True)["status"], "PASS")

        # Tracked modification always fails
        (repo / "hello.py").write_bytes(b"print('dirty')\n")
        self.assertEqual(wp.check_git_clean(repo, allow_untracked=True)["status"], "FAIL")

        # Non-git dir fails closed
        non_git = self.work / "not-git"
        non_git.mkdir()
        self.assertEqual(wp.check_git_clean(non_git)["status"], "FAIL")

    def test_2_no_pyc_positive_and_negative(self):
        repo = self.work / "repo-pyc"
        (repo / "pkg").mkdir(parents=True)
        (repo / "pkg/a.py").write_bytes(b"x = 1\n")
        self.assertEqual(wp.check_no_pyc(repo)["status"], "PASS")

        (repo / "pkg/__pycache__").mkdir()
        (repo / "pkg/__pycache__/a.cpython-312.pyc").write_bytes(b"\x00")
        res = wp.check_no_pyc(repo)
        self.assertEqual(res["status"], "FAIL")
        self.assertTrue(any("__pycache__" in item for item in res["found"]))

    def test_3_text_hygiene_positive_and_negative(self):
        repo = self.work / "repo-text"
        repo.mkdir()
        (repo / "good.py").write_bytes(b"x = 1\n")
        (repo / "good.md").write_bytes("한글 LF\n".encode("utf-8"))
        self.assertEqual(wp.check_text_hygiene(repo)["status"], "PASS")

        # CRLF fails
        (repo / "bad_crlf.py").write_bytes(b"x = 1\r\n")
        res_crlf = wp.check_text_hygiene(repo)
        self.assertEqual(res_crlf["status"], "FAIL")
        self.assertTrue(any("CRLF" in e for e in res_crlf["errors"]))
        (repo / "bad_crlf.py").unlink()

        # UTF-8 BOM fails
        (repo / "bad_bom.md").write_bytes(b"\xef\xbb\xbf# title\n")
        res_bom = wp.check_text_hygiene(repo)
        self.assertEqual(res_bom["status"], "FAIL")
        self.assertTrue(any("BOM" in e for e in res_bom["errors"]))
        (repo / "bad_bom.md").unlink()

        # Invalid UTF-8 fails
        (repo / "bad_utf8.txt").write_bytes(b"\xff\xfeinvalid\n")
        self.assertEqual(wp.check_text_hygiene(repo)["status"], "FAIL")

    def test_4_commit_attribution_contributors_and_web_merges(self):
        repo = self.work / "repo-attr"
        _init_temp_git_repo(repo, committer_name="GitHub", committer_email="noreply@github.com")
        identities = (
            ("Morgan Lee", "morgan.lee+docs@example.org"),
            ("GPT-6.3 Astra", "codex@openai.com"),
            ("Claude", "claude@users.noreply.github.com"),
            ("github-actions[bot]", "41898282+github-actions[bot]@users.noreply.github.com"),
            ("Gemini 4 Neon (XHigh)", "176961590+gemini-code-assist[bot]@users.noreply.github.com"),
        )
        for name, address in identities:
            _git(repo, "-c", f"user.name={name}", "-c", f"user.email={address}",
                 "commit", "--allow-empty", "-qm", "docs")
        result = wp.check_commit_attribution(repo, commit_range="HEAD")
        self.assertEqual(result["status"], "PASS", result["errors"])
        self.assertEqual(result["checked_commits"], len(identities) + 1)
        self.assertEqual(wp.check_commit_attribution(repo, commit_range="HEAD~2..HEAD")["checked_commits"], 2)

    def test_4_commit_attribution_validates_each_role_without_exposing_addresses(self):
        repo = self.work / "repo-attr"
        _init_temp_git_repo(repo)
        for index, role in ((1, "작성자"), (3, "커미터")):
            for name, address in (
                ("", "lee@example.org"), ("root", "lee@example.org"),
                ("Developer", "lee@example.org"), ("YOUR   NAME", "lee@example.org"),
                ("Lee", ""), ("Lee", "not-an-email"), ("Lee", "lee@@example.org"),
                ("Lee", ".lee@example.org"), ("Lee", "lee@-broken.org"),
                ("Lee", "lee @example.org"), ("Lee", "lee@example..org"),
                ("Lee", "lee@localhost"), ("Lee", "user@example.com"),
            ):
                with self.subTest(role=role, name=name, address=address):
                    fields = ["d" * 40, "박단풍", "park@example.org", "GitHub", "noreply@github.com"]
                    fields[index:index + 2] = [name, address]
                    proc = subprocess.CompletedProcess([], 0, "\x1f".join(fields) + "\0")
                    with patch.object(wp, "_run_git", return_value=proc):
                        result = wp.check_commit_attribution(repo)
                    self.assertEqual(result["status"], "FAIL")
                    self.assertEqual(len(result["errors"]), 1)
                    self.assertIn(role, result["errors"][0])
                    self.assertNotIn("@", json.dumps(result))

    def test_4_commit_attribution_optional_policy_applies_to_both_roles(self):
        repo = self.work / "repo-policy"
        author = "lee@example.org"
        committer = "morgan@example.org"
        _init_temp_git_repo(repo, author_name="Lee", author_email=author,
                            committer_name="Morgan", committer_email=committer)
        check = wp.check_commit_attribution
        self.assertEqual(check(repo, allowed_emails=frozenset({author, committer}),
                               name_regex="Lee|Morgan")["status"], "PASS")
        for addr in (author, committer):
            report = check(repo, allowed_emails=frozenset({addr}))
            self.assertEqual(report["status"], "FAIL")
            self.assertNotIn("@", json.dumps(report))
        self.assertEqual(check(repo, name_regex="Lee")["status"], "FAIL")
        self.assertEqual(check(repo, name_regex="Morgan")["status"], "FAIL")

    def test_4_commit_attribution_fails_closed_on_empty_or_invalid_history(self):
        repo = self.work / "repo-ranges"
        _init_temp_git_repo(repo)
        self.assertEqual(wp.check_commit_attribution(repo, count=0)["status"], "FAIL")
        for value in ("", "  ", "HEAD..HEAD", "missing-ref..HEAD", "--all", "hello.py"):
            with self.subTest(value=value):
                result = wp.check_commit_attribution(repo, commit_range=value)
                self.assertEqual(result["status"], "FAIL")
                self.assertEqual(result["checked_commits"], 0)
        for proc in (subprocess.CompletedProcess([], 0, "bad@example.org"),
                     subprocess.CompletedProcess([], 1, "", "private@example.org")):
            with patch.object(wp, "_run_git", return_value=proc):
                result = wp.check_commit_attribution(repo)
                self.assertEqual(result["status"], "FAIL")
                self.assertNotIn("@", json.dumps(result))
        with patch.object(wp, "_run_git", side_effect=subprocess.TimeoutExpired("git", 30)):
            self.assertEqual(wp.check_commit_attribution(repo)["status"], "FAIL")

    def test_5_tier_scope_guard_rejects_unresolved_base_and_git_errors(self):
        repo = self.work / "repo-base"
        _init_temp_git_repo(repo)
        self.assertEqual(wp.check_tier_scope_guard(repo, base_ref="HEAD")["status"], "PASS")
        for base in ("", "missing-base", "--all"):
            self.assertEqual(wp.check_tier_scope_guard(repo, base_ref=base)["status"], "FAIL")
        with patch.object(wp, "_run_git", return_value=subprocess.CompletedProcess([], 128)):
            self.assertEqual(wp.check_tier_scope_guard(repo)["status"], "FAIL")

    def test_5_removal_of_old_binary_does_not_reintroduce_it(self):
        repo = self.work / "cleanup"
        _init_temp_git_repo(repo)
        def commit():
            _git(repo, "add", "-A")
            _git(repo, "-c", "user.name=Tester", "-c", "user.email=test@localhost.test",
                 "commit", "-qm", "test")

        old = repo / "retired.apk"
        old.write_bytes(b"fixture")
        commit()
        base = _git(repo, "rev-parse", "HEAD").stdout.strip()
        old.unlink()
        for phase in ("working", "staged", "committed"):
            with self.subTest(phase=phase):
                if phase == "staged":
                    _git(repo, "add", "-u")
                if phase == "committed":
                    commit()
                self.assertEqual(wp.check_tier_scope_guard(
                    repo, tier="official-release", base_ref=base)["status"], "PASS")
                self.assertEqual(wp.check_tier_scope_guard(
                    repo, tier="fast-test", base_ref=base)["status"], "FAIL")
        (repo / "renamed.apk").write_bytes(b"fixture")
        commit()
        self.assertEqual(wp.check_tier_scope_guard(
            repo, tier="official-release", base_ref=base)["status"], "FAIL")

    def test_5_tier_scope_guard_positive_and_negative(self):
        # Fast-test allows code, tools, tests, AGENTS.md
        ok_fast = wp.check_tier_scope_guard(
            ROOT, tier="fast-test",
            changed_files=["src/kr-lanes/DanpungNav.java", "tools/package_usb.py", "AGENTS.md"],
        )
        self.assertEqual(ok_fast["status"], "PASS")

        # Fast-test blocks public release docs, USB seals, committed profile pins
        for forbidden in (
            "docs/CHANGELOG_KO.md",
            "docs/USER_GUIDE_KO.md",
            "artifacts/usb/0.9.7-r5/SHA256SUMS",
            "profiles/hyundai/neev/kor/261103/profile.json",
            "packaging/reference.sha256",
        ):
            with self.subTest(path=forbidden):
                res = wp.check_tier_scope_guard(ROOT, tier="fast-test", changed_files=[forbidden])
                self.assertEqual(res["status"], "FAIL")
                # Same paths are allowed in official-release
                rel = wp.check_tier_scope_guard(ROOT, tier="official-release", changed_files=[forbidden])
                self.assertEqual(rel["status"], "PASS")

        # Hard-forbidden secrets/OEM binaries blocked in BOTH tiers
        for tier in ("fast-test", "official-release"):
            for secret in ("keys/signing-password.txt", "control-ui.jks", "app/HKMC_GPM.odex", "tools/__pycache__/x.pyc"):
                res = wp.check_tier_scope_guard(ROOT, tier=tier, changed_files=[secret])
                self.assertEqual(res["status"], "FAIL")

        dot_path = wp.check_tier_scope_guard(ROOT, changed_files=[r".\.review\control-ui.jks"])
        self.assertEqual(dot_path["status"], "FAIL")
        self.assertTrue(dot_path["errors"][0].endswith(".review/control-ui.jks"))

        # Unknown tier fails closed
        self.assertEqual(wp.check_tier_scope_guard(ROOT, tier="beta", changed_files=[])["status"], "FAIL")

    def test_6_pins_consistency_positive_and_negative(self):
        # Current repo passes fast-test pins consistency
        res = wp.check_pins_consistency(ROOT, tier="fast-test")
        self.assertEqual(res["status"], "PASS", res["errors"])

        # Synthetic repo: tamper one pinned file -> FAIL
        fake = self.work / "fake-pins"
        for rel in (
            "packaging/binary-pins.json",
            "packaging/files.json",
            "packaging/reference.sha256",
            "profiles/hyundai/neev/kor/260902/profile.json",
            *wp.REPO_PIN_TARGETS.values(),
            "toolchain/manager/release.json",
            "toolchain/manager/app/AndroidManifest.xml",
            "toolchain/manager/app/res/values/strings.xml",
            "toolchain/manager/app/src/kr/danpung/manager/About.java",
            "toolchain/manager/app/src/kr/danpung/manager/UpdateOffer.java",
        ):
            dst = fake / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes((ROOT / rel).read_bytes())
        # Minimal files.json pointing to existing file so only the tampered pin triggers
        (fake / "packaging/files.json").write_text(
            json.dumps({"dp-manager/pattern.jar": "packaging/runtime/dp-manager/pattern.jar"}),
            encoding="utf-8", newline="\n",
        )
        self.assertEqual(wp.check_pins_consistency(fake, tier="fast-test")["status"], "PASS")
        for tier in ("fast-test", "official-release"):
            with self.subTest(tier=tier), patch.object(wp.fmt, "VERSION", "9.8.7-r6"):  # release.json만 올린 체크아웃
                raised = wp.check_pins_consistency(fake, tier=tier)
                self.assertEqual((raised["status"], sum("9.8.7-r6" in e for e in raised["errors"])), ("FAIL", 4))
        offer = fake / "toolchain/manager/app/src/kr/danpung/manager/UpdateOffer.java"
        valid_offer = offer.read_bytes()
        offer.write_bytes(b"int[] need = {0, 0, 0};")
        invalid = wp.check_pins_consistency(fake, tier="fast-test")
        self.assertEqual(invalid["status"], "FAIL")
        self.assertTrue(any("NEMESIS" in error for error in invalid["errors"]))
        offer.write_bytes(valid_offer)
        for jar in ("DClimateBinder.jar", "DTbtBinder.jar", "DEvBinder.jar"):
            with self.subTest(jar=jar):
                binder = fake / "packaging/runtime/dp-manager" / jar
                valid_binder = binder.read_bytes()
                binder.unlink()
                missing = wp.check_pins_consistency(fake, tier="fast-test")
                self.assertEqual(missing["status"], "FAIL")
                self.assertTrue(any(jar in error for error in missing["errors"]))
                binder.write_bytes(valid_binder)
        manager_release = fake / "toolchain/manager/release.json"
        valid_release = manager_release.read_bytes()
        for tier in ("fast-test", "official-release"):
            for invalid in (b"{", b"[]", b"\xff"):
                with self.subTest(tier=tier, invalid=invalid):
                    manager_release.write_bytes(invalid)
                    result = wp.check_pins_consistency(fake, tier=tier)
                    self.assertEqual(result["name"], "pins_consistency")
                    self.assertEqual(result["status"], "FAIL")
                    self.assertTrue(any("toolchain/manager/release.json" in e for e in result["errors"]))
        manager_release.write_bytes(valid_release)
        (fake / "packaging/runtime/dp-manager/pattern.jar").write_bytes(b"tampered")
        bad = wp.check_pins_consistency(fake, tier="fast-test")
        self.assertEqual(bad["status"], "FAIL")
        self.assertTrue(any("pattern.jar" in e for e in bad["errors"]))

    def test_7_archive_contract_positive_and_negative(self):
        # Skip when archive is None and not required; fail when required
        self.assertEqual(wp.check_archive_contract(None, require_archive=False)["status"], "SKIP")
        self.assertEqual(wp.check_archive_contract(None, require_archive=True)["status"], "FAIL")

        # 실제로 조립한 Native 시험본 옆에 시험 단계가 남기는 영수증을 둔다.
        package = native_package()
        candidate = package.receipt | dict.fromkeys(("commit", "product_commit", "test_commit"), "a" * 40)
        archive = self.work / package.name

        def check(receipt=candidate, tier="fast-test", without=()):
            for path in self.work.glob("*"):
                path.unlink()
            data = repacked(package, **receipt)
            archive.write_bytes(data)
            (self.work / fmt.SAFEMODE_NAME).write_bytes(package.files[fmt.SAFEMODE_NAME])
            files = evidence_files(data)
            for name, content in {**files, fmt.QUALIFICATION_NAME: json.dumps(qualification(data, files)).encode()}.items():
                if name not in without:
                    (self.work / name).write_bytes(content)
            return wp.check_archive_contract(archive, tier=tier, require_archive=True)

        ok = check()
        self.assertEqual(ok["status"], "PASS", ok["errors"])
        for label, options, error in (
            ("wrong tier", {"tier": "official-release"}, "build_tier"),
            ("payload", {"receipt": dict(candidate, payload_sha256="0" * 64)}, "payload_sha256"),
            ("members", {"receipt": dict(candidate, members={})}, "members"),
            ("outer sources", {"receipt": dict(candidate, outer_sources=1)}, "outer_sources"),
            ("version", {"receipt": dict(candidate, version="1.0.0-r1")}, "version"),
            ("no qualification", {"without": (fmt.QUALIFICATION_NAME,)}, "시험 영수증"),
            ("no evidence", {"without": (fmt.EVIDENCE[0],)}, "시험 영수증"),
        ):
            with self.subTest(label):
                refused = check(**options)
                self.assertEqual(refused["status"], "FAIL")
                self.assertTrue(any(error in e for e in refused["errors"]), refused["errors"])

    def test_8_private_vault_hygiene_positive_and_negative(self):
        vault = self.work / "vault"
        (vault / "history/sop").mkdir(parents=True)
        (vault / "keys/danpung-control").mkdir(parents=True)
        (vault / "MANIFEST.json").write_text(
            json.dumps({"schema": "danpung.private-vault/1", "inventory_excludes": ["history/"]}) + "\n",
            encoding="utf-8", newline="\n",
        )
        (vault / ".gitignore").write_text("\n".join(wp.REQUIRED_VAULT_GITIGNORE) + "\n", encoding="utf-8", newline="\n")
        (vault / "README_KO.md").write_text("# Vault\n", encoding="utf-8", newline="\n")
        (vault / "history/sop/ORCHESTRATION_SOP_KO.md").write_text("# SOP\n", encoding="utf-8", newline="\n")
        secret = "SuperSecretKeyPass2026!"
        (vault / "keys/danpung-control/signing-password.txt").write_text(secret + "\n", encoding="utf-8", newline="\n")

        self.assertEqual(wp.check_private_vault_hygiene(vault, require_vault=True)["status"], "PASS")

        # Stray file at root fails
        (vault / "stray.zip").write_bytes(b"PK")
        self.assertEqual(wp.check_private_vault_hygiene(vault)["status"], "FAIL")
        (vault / "stray.zip").unlink()

        # Secret plaintext leak in history fails (without echoing secret in error text)
        leak_md = vault / "history/leak.md"
        leak_md.write_text(f"oops {secret}\n", encoding="utf-8", newline="\n")
        res_leak = wp.check_private_vault_hygiene(vault)
        self.assertEqual(res_leak["status"], "FAIL")
        self.assertNotIn(secret, " ".join(res_leak["errors"]))

        # Secret SHA-256 hash leak in history also fails
        secret_sha = hashlib.sha256(secret.encode("utf-8")).hexdigest()
        leak_md.write_text(f"sha={secret_sha}\n", encoding="utf-8", newline="\n")
        self.assertEqual(wp.check_private_vault_hygiene(vault)["status"], "FAIL")
        leak_md.unlink()

        # Missing SOP fails
        (vault / "history/sop/ORCHESTRATION_SOP_KO.md").unlink()
        self.assertEqual(wp.check_private_vault_hygiene(vault)["status"], "FAIL")
        (vault / "history/sop/ORCHESTRATION_SOP_KO.md").write_text("# SOP\n", encoding="utf-8", newline="\n")

        # Remote configured on private vault git fails
        _git(vault, "init", "-q")
        _git(vault, "remote", "add", "origin", "https://example.invalid/leak.git")
        res_rem = wp.check_private_vault_hygiene(vault)
        self.assertEqual(res_rem["status"], "FAIL")
        self.assertTrue(any("remote" in e for e in res_rem["errors"]))

    def test_cli_json_output_and_exit_code(self):
        repo = self.work / "repo-cli"
        _init_temp_git_repo(repo)
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = wp.main([
                "--repo", str(repo),
                "--checks", "git_clean,no_pyc,text_hygiene,commit_attribution,tier_scope_guard",
                "--json",
            ])
        self.assertEqual(rc, 0, buf.getvalue())
        report = json.loads(buf.getvalue())
        self.assertEqual(report["status"], "PASS")
        self.assertEqual(len(report["passed"]), 5)


if __name__ == "__main__":
    unittest.main()
