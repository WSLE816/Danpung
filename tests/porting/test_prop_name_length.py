# SPDX-License-Identifier: GPL-3.0-or-later
"""C-22. V039 속성 쓰기의 이름은 끝 NUL을 제외하고 ASCII 31바이트까지다."""
import ast
import itertools
import os
import re
import sys
import tomllib
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools import package_format


SCAN = ("packaging", "src", "toolchain", "tools")
WORD = r"[A-Za-z0-9_.-]+"
SHELL_SET = r"(?<![\w.])(?:/system/bin/)?((?:ll_|ls_)?setprop(?:_checked)?|prop_set|prop_clear_if_set|prop_restore)"
SHELL_CALL = re.compile(SHELL_SET + r"""['"]?\s+([^\s;&|)`]+)""")
API_CALL = re.compile(
    r"\b(?:SystemProperties\s*\.\s*set|__system_property_set|property_set)\s*\(\s*"
    r'|Class\s*\.\s*forName\(\s*"android\.os\.SystemProperties"\s*\)'
    r'\s*\.\s*get(?:Declared)?Method\(\s*"set"\s*,[^)]*\)'
    r"\s*\.\s*invoke\(\s*null\s*,\s*"
)
JAVA_NON_DECL = frozenset({
    "return", "throw", "new", "case", "yield", "assert", "super", "this",
    "else", "do", "try", "import", "package", "break", "continue", "switch",
    "if", "while", "for", "synchronized", "catch", "finally",
})
SHELL_PREFIX_KEYWORDS = frozenset({
    "if", "then", "elif", "else", "while", "until", "do",
    "!", "time", "builtin", "command",
})
READ_ARG_FLAGS = frozenset({"-d", "-n", "-N", "-t", "-u", "-i"})
_SHELL_LEADING_REDIR_RE = re.compile(
    r"^(?:\d*(?:>>|<>|<&|>&|<|>)[ \t]*(?:\"[^\"]*\"|'[^']*'|[^\s;&|()<>]+)[ \t]*)*"
)
_SHELL_TRAILING_COND_OP_RE = re.compile(r"(?:&&|\|\||(?<!>)\|&?)$")


def check(name):
    if not re.fullmatch(WORD, name):
        raise ValueError(f"ASCII 속성 이름을 결정할 수 없음: {name!r}")
    if len(name.encode("ascii")) > 31:
        raise ValueError(f"{name} ({len(name)} B > 31 B)")


def check_settings(settings):
    file_only = set(settings["file_cleanup_only"])
    if not file_only <= set(settings["retired"].values()):
        raise ValueError("file_cleanup_only에는 은퇴 키만 지정할 수 있다")
    for name in (*settings["public"].values(), *(row["property"] for row in settings.get("internal", {}).values()),
                 settings["cleanup_alias"]):
        check(name)
    for name in settings["retired"].values():
        if name not in file_only:
            check(name)


def check_descriptor(source):
    sections, _ = package_format.parse_ini_strict(source)
    for section, fields in sections.items():
        if section.startswith("prop."):
            check(fields["key"])


def _skip_ansi_sq(text, i):
    # text[i:i+2] == "$'"
    i += 2
    n = len(text)
    while i < n:
        if text[i] == "\\" and i + 1 < n:
            i += 2
        elif text[i] == "'":
            return i + 1
        else:
            i += 1
    return i


def _skip_sq(text, i):
    i += 1
    end = text.find("'", i)
    return len(text) if end == -1 else end + 1


def _skip_backtick(text, i):
    # text[i] == "`"
    i += 1
    n = len(text)
    while i < n:
        c = text[i]
        if c == "\\" and i + 1 < n:
            i += 2
        elif c == "`":
            return i + 1
        else:
            i += 1
    return i


def _skip_cmdsubst(text, i):
    # text[i:i+2] == "$("
    i += 2
    n = len(text)
    depth = 1
    case_stack = []
    while i < n and depth > 0:
        c = text[i]
        if c == "#" and (i == 0 or text[i - 1] in " \t\n;&|(){"):
            while i < n and text[i] != "\n":
                i += 1
            continue
        if c == "\\" and i + 1 < n:
            i += 2
        elif c == "$" and i + 1 < n and text[i + 1] == "{":
            i = _skip_param_expansion(text, i)
        elif c == "$" and i + 1 < n and text[i + 1] == "(":
            i = _skip_cmdsubst(text, i)
        elif c == "$" and i + 1 < n and text[i + 1] == "'":
            i = _skip_ansi_sq(text, i)
        elif c == "'":
            i = _skip_sq(text, i)
        elif c == '"':
            i = _skip_dq(text, i)
        elif c == "`":
            i = _skip_backtick(text, i)
        elif c == ";" and i + 1 < n and text[i + 1] in ";&|":
            if case_stack and case_stack[-1] == (depth, "body"):
                case_stack[-1] = (depth, "pat")
            i += 3 if text[i:i + 3] == ";;&" else 2
        elif c == "(":
            if case_stack and case_stack[-1] == (depth, "pat"):
                i += 1
            else:
                depth += 1
                i += 1
        elif c == ")":
            if case_stack and case_stack[-1] == (depth, "pat"):
                case_stack[-1] = (depth, "body")
                i += 1
            else:
                depth -= 1
                i += 1
        elif c.isalpha() or c == "_":
            j = i + 1
            while j < n and (text[j].isalnum() or text[j] in "_.-/"):
                j += 1
            word = text[i:j]
            if j >= n or text[j] != "=":
                if (
                    word == "case"
                    and (i == 0 or text[i - 1] in " \t\n;&|(){")
                    and not (case_stack and case_stack[-1] == (depth, "pat"))
                ):
                    case_stack.append((depth, "wait_in"))
                elif case_stack and case_stack[-1] == (depth, "wait_in") and word == "in":
                    case_stack[-1] = (depth, "pat")
                elif (
                    case_stack
                    and case_stack[-1][0] == depth
                    and case_stack[-1][1] in {"pat", "body"}
                    and word == "esac"
                ):
                    case_stack.pop()
            i = j
        else:
            i += 1
    return i


def _skip_param_expansion(text, i):
    # text[i:i+2] == "${"
    i += 2
    n = len(text)
    depth = 1
    while i < n and depth > 0:
        c = text[i]
        if c == "\\" and i + 1 < n:
            i += 2
        elif c == "$" and i + 1 < n and text[i + 1] == "{":
            depth += 1
            i += 2
        elif c == "$" and i + 1 < n and text[i + 1] == "(":
            i = _skip_cmdsubst(text, i)
        elif c == "$" and i + 1 < n and text[i + 1] == "'":
            i = _skip_ansi_sq(text, i)
        elif c == "'":
            i = _skip_sq(text, i)
        elif c == '"':
            i = _skip_dq(text, i)
        elif c == "`":
            i = _skip_backtick(text, i)
        elif c == "}":
            depth -= 1
            i += 1
        else:
            i += 1
    return i


def _skip_dq(text, i):
    i += 1
    n = len(text)
    while i < n:
        c = text[i]
        if c == "\\" and i + 1 < n:
            i += 2
        elif c == "$" and i + 1 < n and text[i + 1] == "{":
            i = _skip_param_expansion(text, i)
        elif c == "$" and i + 1 < n and text[i + 1] == "(":
            i = _skip_cmdsubst(text, i)
        elif c == "`":
            i = _skip_backtick(text, i)
        elif c == '"':
            return i + 1
        else:
            i += 1
    return i


def _shell_preprocess_lines(source):
    """줄 단위 주석을 제거하고 다중 줄 따옴표·매개변수 확장·명령 치환·case 패턴 상태를 유지하며 괄호 이벤트를 수집한다."""
    src = source.replace("\r\n", "\n")
    n = len(src)
    # 스택 프레임: "'" (단일 따옴표), '"' (이중 따옴표), "$'" (ANSI-C), "${" (매개변수 확장),
    # "$(" (명령 치환), "(" (명령 치환 내부 괄호), "`" (백틱 명령 치환)
    stack = []
    # case ... in ... ) ... ;; ... esac 상태 스택: "case_wait_in" | "case_pattern" | "case_body"
    case_stack = []
    cmdsubst_case_stacks = []
    cmd_start_words = {"if", "then", "elif", "else", "while", "until", "do", "!", "time"}
    result = []

    def _is_line_cont(pos):
        return pos + 1 < n and src[pos] == "\\" and src[pos + 1] == "\n"

    def _peek_after_cont(pos):
        while pos + 1 < n and src[pos] == "\\" and src[pos + 1] == "\n":
            pos += 2
        return pos

    def _prev_out_char():
        if not out:
            return None
        last = out[-1]
        return last[-1] if last else None

    lineno = 1
    stmt_lineno = 1
    out = []
    braces = []
    expect_cmd = True
    after_function_kw = False
    i = 0

    def _flush_line(in_stack):
        nonlocal out, braces, expect_cmd, after_function_kw
        result.append((stmt_lineno, "".join(out), braces, in_stack))
        out = []
        braces = []
        if not in_stack:
            expect_cmd = True
            after_function_kw = False

    def _pop_stack():
        nonlocal expect_cmd, after_function_kw
        popped = stack.pop()
        if popped == "$(":
            cmdsubst_case_stacks.pop()
        if not stack:
            expect_cmd = False
            after_function_kw = False

    while i < n:
        c = src[i]
        top = stack[-1] if stack else None

        if c == "\n":
            _flush_line(bool(stack))
            lineno += 1
            stmt_lineno = lineno
            i += 1
            continue

        if top == "'":
            out.append(c)
            if c == "'":
                _pop_stack()
            i += 1
            continue

        if top == "$'":
            if c == "\\" and i + 1 < n and src[i + 1] != "\n":
                out.append(src[i:i + 2])
                i += 2
            else:
                out.append(c)
                if c == "'":
                    _pop_stack()
                i += 1
            continue

        # 단일 따옴표·ANSI-C·주석 밖에서만 이스케이프되지 않은 \<newline>을 줄 이어쓰기로 처리한다.
        if _is_line_cont(i):
            i += 2
            lineno += 1
            continue

        if top == "`":
            if c == "\\" and i + 1 < n:
                out.append(src[i:i + 2])
                i += 2
            else:
                out.append(c)
                if c == "`":
                    _pop_stack()
                i += 1
            continue

        if top == '"':
            if c == "\\" and i + 1 < n:
                out.append(src[i:i + 2])
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "{":
                out.append("${")
                stack.append("${")
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "(":
                out.append("$(")
                stack.append("$(")
                cmdsubst_case_stacks.append([])
                i += 2
            elif c == "`":
                out.append("`")
                stack.append("`")
                i += 1
            else:
                out.append(c)
                if c == '"':
                    _pop_stack()
                i += 1
            continue

        if top == "${":
            if c == "\\" and i + 1 < n:
                out.append(src[i:i + 2])
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "{":
                out.append("${")
                stack.append("${")
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "(":
                out.append("$(")
                stack.append("$(")
                cmdsubst_case_stacks.append([])
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "'":
                out.append("$'")
                stack.append("$'")
                i += 2
            elif c == "'":
                out.append(c)
                stack.append("'")
                i += 1
            elif c == '"':
                out.append(c)
                stack.append('"')
                i += 1
            elif c == "`":
                out.append("`")
                stack.append("`")
                i += 1
            elif c == "}":
                out.append(c)
                _pop_stack()
                i += 1
            else:
                out.append(c)
                i += 1
            continue

        if top in {"$(", "("}:
            cs_case = cmdsubst_case_stacks[-1] if cmdsubst_case_stacks else []
            prev_ch = _prev_out_char()
            if c == "#" and (prev_ch is None or prev_ch in " \t;&|(){"):
                # $(...) 내부 주석은 물리 개행 전까지만 건너뛴다(주석 끝 '\'는 이어쓰기 금지).
                while i < n and src[i] != "\n":
                    i += 1
                continue
            if c == "\\" and i + 1 < n:
                out.append(src[i:i + 2])
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "{":
                out.append("${")
                stack.append("${")
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "(":
                out.append("$(")
                stack.append("$(")
                cmdsubst_case_stacks.append([])
                i += 2
            elif c == "$" and i + 1 < n and src[i + 1] == "'":
                out.append("$'")
                stack.append("$'")
                i += 2
            elif c == "'":
                out.append(c)
                stack.append("'")
                i += 1
            elif c == '"':
                out.append(c)
                stack.append('"')
                i += 1
            elif c == "`":
                out.append("`")
                stack.append("`")
                i += 1
            elif c == ";" and i + 1 < n and src[i + 1] in ";&|":
                step = 3 if src[i:i + 3] == ";;&" else 2
                out.append(src[i:i + step])
                if cs_case and cs_case[-1] == (len(stack), "case_body"):
                    cs_case[-1] = (len(stack), "case_pattern")
                i += step
            elif c == "(":
                out.append(c)
                if not (cs_case and cs_case[-1] == (len(stack), "case_pattern")):
                    stack.append("(")
                i += 1
            elif c == ")":
                out.append(c)
                if cs_case and cs_case[-1] == (len(stack), "case_pattern"):
                    cs_case[-1] = (len(stack), "case_body")
                else:
                    _pop_stack()
                i += 1
            elif c.isalpha() or c == "_":
                wchars = [c]
                j = i + 1
                while j < n:
                    if _is_line_cont(j):
                        j += 2
                        lineno += 1
                        continue
                    if src[j].isalnum() or src[j] in "_.-/":
                        wchars.append(src[j])
                        j += 1
                    else:
                        break
                word = "".join(wchars)
                if j >= n or src[j] != "=":
                    if (
                        word == "case"
                        and (prev_ch is None or prev_ch in " \t;&|(){")
                        and not (cs_case and cs_case[-1] == (len(stack), "case_pattern"))
                    ):
                        cs_case.append((len(stack), "case_wait_in"))
                    elif cs_case and cs_case[-1] == (len(stack), "case_wait_in") and word == "in":
                        cs_case[-1] = (len(stack), "case_pattern")
                    elif (
                        cs_case
                        and cs_case[-1][0] == len(stack)
                        and cs_case[-1][1] in {"case_pattern", "case_body"}
                        and word == "esac"
                    ):
                        cs_case.pop()
                out.append(word)
                i = j
            else:
                out.append(c)
                i += 1
            continue

        # 최상위 셸 코드 영역(stack == [])
        prev_ch = _prev_out_char()
        if c == "#" and (prev_ch is None or prev_ch in " \t;&|(){"):
            # 주석은 물리 개행 전까지만 건너뛴다(주석 끝의 '\'는 다음 줄을 이어붙이지 않는다).
            while i < n and src[i] != "\n":
                i += 1
            continue
        if c == "\\" and i + 1 < n:
            out.append(src[i:i + 2])
            expect_cmd = False
            after_function_kw = False
            i += 2
        elif c == "$" and i + 1 < n and src[i + 1] == "{":
            out.append("${")
            stack.append("${")
            expect_cmd = False
            after_function_kw = False
            i += 2
        elif c == "$" and i + 1 < n and src[i + 1] == "(":
            out.append("$(")
            stack.append("$(")
            cmdsubst_case_stacks.append([])
            expect_cmd = False
            after_function_kw = False
            i += 2
        elif c == "$" and i + 1 < n and src[i + 1] == "'":
            out.append("$'")
            stack.append("$'")
            expect_cmd = False
            after_function_kw = False
            i += 2
        elif c == "'":
            out.append(c)
            stack.append("'")
            expect_cmd = False
            after_function_kw = False
            i += 1
        elif c == '"':
            out.append(c)
            stack.append('"')
            expect_cmd = False
            after_function_kw = False
            i += 1
        elif c == "`":
            out.append(c)
            stack.append("`")
            expect_cmd = False
            after_function_kw = False
            i += 1
        elif c in " \t":
            out.append(c)
            i += 1
        elif c == ";" and i + 1 < n and src[i + 1] in ";&|":
            step = 3 if src[i:i + 3] == ";;&" else 2
            out.append(src[i:i + step])
            if case_stack and case_stack[-1] == "case_body":
                case_stack[-1] = "case_pattern"
            expect_cmd = True
            after_function_kw = False
            i += step
        elif c in ";&|":
            out.append(c)
            if not (c == "&" and prev_ch is not None and prev_ch in "<>"):
                expect_cmd = True
                after_function_kw = False
            i += 1
        elif c == "(":
            out.append(c)
            if not (case_stack and case_stack[-1] == "case_pattern"):
                expect_cmd = True
                after_function_kw = False
            i += 1
        elif c == ")":
            out.append(c)
            if case_stack and case_stack[-1] == "case_pattern":
                case_stack[-1] = "case_body"
                expect_cmd = True
            else:
                expect_cmd = True
            after_function_kw = False
            i += 1
        elif c == "{":
            in_case_pat = bool(case_stack and case_stack[-1] == "case_pattern")
            prev_ok = (prev_ch is None or prev_ch in " \t;&|()")
            nxt = _peek_after_cont(i + 1)
            next_ok = (nxt >= n or src[nxt] in " \t;\n")
            if not in_case_pat and expect_cmd and prev_ok and next_ok:
                braces.append((len("".join(out)), 1))
                expect_cmd = True
            else:
                expect_cmd = False
            after_function_kw = False
            out.append(c)
            i += 1
        elif c == "}":
            in_case_pat = bool(case_stack and case_stack[-1] == "case_pattern")
            prev_ok = (prev_ch is None or prev_ch in " \t;&|)")
            nxt = _peek_after_cont(i + 1)
            next_ok = (nxt >= n or src[nxt] in " \t;\n&|)<>[0123456789")
            if not in_case_pat and expect_cmd and prev_ok and next_ok:
                braces.append((len("".join(out)), -1))
            expect_cmd = False
            after_function_kw = False
            out.append(c)
            i += 1
        elif expect_cmd and c == "!":
            nxt = _peek_after_cont(i + 1)
            out.append(c)
            if nxt >= n or src[nxt] in " \t\n":
                expect_cmd = True
            else:
                expect_cmd = False
            after_function_kw = False
            i += 1
        elif c.isalpha() or c == "_":
            wchars = [c]
            j = i + 1
            while j < n:
                if _is_line_cont(j):
                    j += 2
                    lineno += 1
                    continue
                if src[j].isalnum() or src[j] in "_.-/":
                    wchars.append(src[j])
                    j += 1
                else:
                    break
            word = "".join(wchars)
            is_assign = j < n and src[j] == "="
            if not is_assign:
                if expect_cmd and word == "function" and not (case_stack and case_stack[-1] == "case_pattern"):
                    after_function_kw = True
                    expect_cmd = False
                elif after_function_kw:
                    after_function_kw = False
                    expect_cmd = True
                elif expect_cmd and word == "case" and not (case_stack and case_stack[-1] == "case_pattern"):
                    case_stack.append("case_wait_in")
                    expect_cmd = False
                elif case_stack and case_stack[-1] == "case_wait_in" and word == "in":
                    case_stack[-1] = "case_pattern"
                    expect_cmd = False
                elif case_stack and word == "esac" and (
                    case_stack[-1] == "case_pattern" or (case_stack[-1] == "case_body" and expect_cmd)
                ):
                    case_stack.pop()
                    expect_cmd = False
                elif expect_cmd and word in cmd_start_words:
                    expect_cmd = True
                else:
                    expect_cmd = False
            else:
                after_function_kw = False
                expect_cmd = False
            out.append(word)
            i = j
        else:
            out.append(c)
            after_function_kw = False
            expect_cmd = False
            i += 1
    if out or braces:
        _flush_line(bool(stack))
    return result


def _shell_unwrap_open_cmdsubst(before):
    """호출 지점까지 닫히지 않은 $(...) 및 `...` 명령 치환을 같은 길이의 ';'로 풀어 내부 재바인딩을 드러낸다."""
    n = len(before)
    # 스택 원소: (kind, start_idx, length)
    stack = []
    i = 0
    while i < n:
        c = before[i]
        top = stack[-1][0] if stack else None
        if top == "'":
            if c == "'":
                stack.pop()
            i += 1
            continue
        if top == "$'":
            if c == "\\" and i + 1 < n:
                i += 2
            else:
                if c == "'":
                    stack.pop()
                i += 1
            continue
        if top == '"':
            if c == "\\" and i + 1 < n:
                i += 2
            elif c == "$" and i + 1 < n and before[i + 1] == "{":
                stack.append(("${", i, 2))
                i += 2
            elif c == "$" and i + 1 < n and before[i + 1] == "(":
                stack.append(("$(", i, 2))
                i += 2
            elif c == "`":
                stack.append(("`", i, 1))
                i += 1
            elif c == '"':
                stack.pop()
                i += 1
            else:
                i += 1
            continue
        if top == "${":
            if c == "\\" and i + 1 < n:
                i += 2
            elif c == "$" and i + 1 < n and before[i + 1] == "{":
                stack.append(("${", i, 2))
                i += 2
            elif c == "$" and i + 1 < n and before[i + 1] == "(":
                stack.append(("$(", i, 2))
                i += 2
            elif c == "$" and i + 1 < n and before[i + 1] == "'":
                stack.append(("$'", i, 2))
                i += 2
            elif c == "'":
                stack.append(("'", i, 1))
                i += 1
            elif c == '"':
                stack.append(('"', i, 1))
                i += 1
            elif c == "`":
                stack.append(("`", i, 1))
                i += 1
            elif c == "}":
                stack.pop()
                i += 1
            else:
                i += 1
            continue
        # 최상위 또는 열린 $(...) / `...` / (...) 내부 코드
        if c == "\\" and i + 1 < n:
            i += 2
        elif c == "$" and i + 1 < n and before[i + 1] == "{":
            stack.append(("${", i, 2))
            i += 2
        elif c == "$" and i + 1 < n and before[i + 1] == "(":
            stack.append(("$(", i, 2))
            i += 2
        elif c == "$" and i + 1 < n and before[i + 1] == "'":
            stack.append(("$'", i, 2))
            i += 2
        elif c == "'":
            stack.append(("'", i, 1))
            i += 1
        elif c == '"':
            stack.append(('"', i, 1))
            i += 1
        elif c == "`":
            if top == "`":
                stack.pop()
            else:
                stack.append(("`", i, 1))
            i += 1
        elif c == "(":
            stack.append(("(", i, 1))
            i += 1
        elif c == ")":
            if top in {"$(", "("}:
                stack.pop()
            i += 1
        else:
            i += 1

    if not any(kind in {"$(", "`"} for kind, _, _ in stack):
        return before
    chars = list(before)
    for kind, pos, length in stack:
        if kind in {"$(", "`", '"'}:
            chars[pos:pos + length] = [";"] * length
    return "".join(chars)


def _shell_split_commands_meta(text):
    """따옴표·매개변수 확장을 존중해 셸 텍스트를 [start, end, words, isolated] 목록으로 분할한다."""
    commands = []
    n = len(text)
    i = 0
    cur = []
    cmd_start = None
    prev_was_pipe = False
    paren_stack = []  # 각 원소: 열린 '(' 안에서 추가된 command 인덱스 목록
    brace_stack = []  # 각 원소: (in_pipe_from_left, [cmd_indices])
    expect_cmd = True
    after_function_kw = False
    cmd_start_words = {"if", "then", "elif", "else", "while", "until", "do", "!", "time"}

    def _flush_cmd(followed_by_pipe=False, followed_by_bg=False):
        nonlocal cur, cmd_start, prev_was_pipe
        if not cur:
            return
        iso = prev_was_pipe or followed_by_pipe or followed_by_bg or any(bp for bp, _ in brace_stack)
        idx_c = len(commands)
        commands.append([cmd_start, cur[-1][1], cur, iso])
        for plist in paren_stack:
            plist.append(idx_c)
        for _bp, blist in brace_stack:
            blist.append(idx_c)
        cur = []
        cmd_start = None

    while i < n:
        c = text[i]
        if c in " \t":
            i += 1
            continue
        if c in "\n;|&()":
            if c == "|":
                if i + 1 < n and text[i + 1] == "|":
                    _flush_cmd()
                    prev_was_pipe = False
                    i += 2
                elif i + 1 < n and text[i + 1] == "&":
                    _flush_cmd(followed_by_pipe=True)
                    prev_was_pipe = True
                    i += 2
                else:
                    _flush_cmd(followed_by_pipe=True)
                    prev_was_pipe = True
                    i += 1
                expect_cmd = True
                after_function_kw = False
                continue
            if c == "&":
                if i + 1 < n and text[i + 1] == "&":
                    _flush_cmd()
                    prev_was_pipe = False
                    i += 2
                else:
                    _flush_cmd(followed_by_bg=True)
                    prev_was_pipe = False
                    i += 1
                expect_cmd = True
                after_function_kw = False
                continue
            if c == "(":
                _flush_cmd()
                paren_stack.append([])
                prev_was_pipe = False
                expect_cmd = True
                after_function_kw = False
                i += 1
                continue
            if c == ")":
                _flush_cmd()
                if paren_stack:
                    closed_cmds = paren_stack.pop()
                    for ci in closed_cmds:
                        commands[ci][3] = True
                prev_was_pipe = False
                expect_cmd = True
                after_function_kw = False
                i += 1
                continue
            # ';' 또는 '\n': '\n'은 파이프('|' / '|&') 뒤 빈 줄바꿈에서 파이프 상태를 유지한다.
            had_cur = bool(cur)
            _flush_cmd()
            if c == ";" or had_cur:
                prev_was_pipe = False
            expect_cmd = True
            after_function_kw = False
            i += 1
            continue
        if c == "{" and expect_cmd and (i + 1 == n or text[i + 1] in " \t\n;"):
            _flush_cmd()
            brace_stack.append((prev_was_pipe, []))
            prev_was_pipe = False
            expect_cmd = True
            after_function_kw = False
            i += 1
            continue
        if c == "}" and expect_cmd and brace_stack and (i + 1 == n or text[i + 1] in " \t\n;&|)<>[0123456789"):
            _flush_cmd()
            _bp, closed_cmds = brace_stack.pop()
            ahead = text[i + 1:].lstrip(" \t")
            ahead_no_redir = _SHELL_LEADING_REDIR_RE.sub("", ahead)
            if (ahead_no_redir.startswith("|") and not ahead_no_redir.startswith("||")) or (
                ahead_no_redir.startswith("&") and not ahead_no_redir.startswith("&&")
            ):
                for ci in closed_cmds:
                    commands[ci][3] = True
            prev_was_pipe = False
            expect_cmd = False
            after_function_kw = False
            i += 1
            continue
        start = i
        while i < n:
            ch = text[i]
            if ch in " \t\n;|()":
                break
            if ch == "&":
                # 2>&1 / <&0 같은 FD 리다이렉션은 백그라운드 '&'가 아니다.
                if i > start and text[i - 1] in "<>":
                    i += 1
                    continue
                break
            if ch == "\\" and i + 1 < n:
                i += 2
            elif ch == "$" and i + 1 < n and text[i + 1] == "{":
                i = _skip_param_expansion(text, i)
            elif ch == "$" and i + 1 < n and text[i + 1] == "(":
                # $(...) 명령 치환 전체를 한 단어로 묶는다.
                i = _skip_cmdsubst(text, i)
            elif ch == "`":
                i = _skip_backtick(text, i)
            elif ch == "$" and i + 1 < n and text[i + 1] == "'":
                i = _skip_ansi_sq(text, i)
            elif ch == "'":
                i = _skip_sq(text, i)
            elif ch == '"':
                i = _skip_dq(text, i)
            else:
                i += 1
        word = text[start:i]
        if cmd_start is None:
            cmd_start = start
        cur.append((start, i, word))
        if expect_cmd:
            if word == "function":
                after_function_kw = True
                expect_cmd = False
            elif word in cmd_start_words:
                expect_cmd = True
                after_function_kw = False
            else:
                expect_cmd = False
                after_function_kw = False
        elif after_function_kw:
            after_function_kw = False
            expect_cmd = True
    _flush_cmd()
    return commands


def _shell_split_commands(text):
    """따옴표·매개변수 확장을 존중해 셸 텍스트를 (start, end, words) 명령 목록으로 분할한다."""
    return [(s, e, w) for s, e, w, _iso in _shell_split_commands_meta(text)]


def _shell_static_rhs(raw_rhs):
    """대입 우변이 확장 없는 정적 ASCII WORD인지 판정한다."""
    if not raw_rhs:
        return False, ""
    if raw_rhs.startswith("'") and raw_rhs.endswith("'") and "'" not in raw_rhs[1:-1]:
        val = raw_rhs[1:-1]
        return bool(re.fullmatch(WORD, val)), val
    if raw_rhs.startswith('"') and raw_rhs.endswith('"'):
        inner = raw_rhs[1:-1]
        if not re.search(r'[$`\\"]', inner):
            return bool(re.fullmatch(WORD, inner)), inner
        return False, raw_rhs
    if re.fullmatch(WORD, raw_rhs):
        return True, raw_rhs
    return False, raw_rhs


def _is_shell_redir(word):
    return bool(re.match(r"^(?:\d*)(?:<<|>>|<>|<&|>&|<|>)", word))


READ_ARG_CHARS = frozenset({"d", "n", "N", "t", "u", "i", "p"})
_TYPESET_MUTATING_FLAGS = frozenset({"u", "l", "L", "R", "Z", "i", "a", "A"})


def _shell_arith_assign_re(var):
    return re.compile(
        rf"(?:(?<![\w$])(?:\+\+|--)\s*{re.escape(var)}(?![\w$])"
        rf"|(?<![\w$]){re.escape(var)}(?:\[[^\]]*\])?\s*(?:\+\+|--|(?:<<|>>|[+\-*/%&^|])?=(?!=)))"
    )


def _shell_scan_word_mutations(text, var):
    """단일 따옴표 밖에서 ${var:=...}/${var=...} 매개변수 대입 및 $((...))/((...)) 산술 대입을 탐지한다."""
    found = []
    if var.isdigit():
        return found
    param_re = re.compile(rf"{re.escape(var)}(?:\[[^\]]*\])?:?=")
    arith_re = _shell_arith_assign_re(var)
    n = len(text)
    i = 0
    in_dq = False
    while i < n:
        c = text[i]
        if c == "\\" and i + 1 < n:
            i += 2
            continue
        if not in_dq:
            if c == "'":
                i = _skip_sq(text, i)
                continue
            if c == "$" and i + 1 < n and text[i + 1] == "'":
                i = _skip_ansi_sq(text, i)
                continue
            if c == '"':
                in_dq = True
                i += 1
                continue
            if c == "(" and i + 1 < n and text[i + 1] == "(":
                # mksh/bash 산술 명령 (( ... ))
                start = i
                j = i + 2
                depth = 2
                while j < n and depth > 0:
                    if text[j] == "\\" and j + 1 < n:
                        j += 2
                        continue
                    if text[j] == "(":
                        depth += 1
                    elif text[j] == ")":
                        depth -= 1
                    j += 1
                inner = text[start + 2:max(start + 2, j - 2)]
                if arith_re.search(inner):
                    found.append((start, j, "arith_assign", None))
                i += 2
                continue
        else:
            if c == '"':
                in_dq = False
                i += 1
                continue
        if c == "$" and i + 2 < n and text[i + 1] == "(" and text[i + 2] == "(":
            start = i
            j = i + 3
            depth = 2
            while j < n and depth > 0:
                if text[j] == "\\" and j + 1 < n:
                    j += 2
                    continue
                if text[j] == "(":
                    depth += 1
                elif text[j] == ")":
                    depth -= 1
                j += 1
            inner = text[start + 3:max(start + 3, j - 2)]
            if arith_re.search(inner):
                found.append((start, j, "arith_assign", None))
            i += 3
            continue
        if c == "$" and i + 1 < n and text[i + 1] == "(":
            # 닫힌 $(...) 내부의 따옴표가 바깥 "..." 상태를 깨뜨리지 않도록 통째로 건너뛴다.
            i = _skip_cmdsubst(text, i)
            continue
        if c == "`":
            i = _skip_backtick(text, i)
            continue
        if c == "$" and i + 1 < n and text[i + 1] == "{":
            if param_re.match(text, i + 2):
                end = _skip_param_expansion(text, i)
                found.append((i, end, "param_assign", None))
            # 중첩된 ${a:-${var:=...}}도 탐지하기 위해 내부를 계속 순회한다.
            i += 2
            continue
        i += 1
    return found


def _shell_find_rebinds(text, var):
    """var를 갱신·해제하거나 재바인딩하는 모든 셸 구문(대입·+=·배열·unset·${var:=}·산술·let·typeset속성·read·printf -v·getopts·set·shift·for·select·nameref·eval)을 찾는다."""
    rebinds = _shell_scan_word_mutations(text, var)
    assign_re = re.compile(r"^([A-Za-z_]\w*)(\[[^\]]*\])?(\+?=)(.*)$", re.S)
    arith_re = _shell_arith_assign_re(var) if not var.isdigit() else None
    is_pos_param = var.isdigit()

    def _record_assign(w_start, w_end, arr_idx, op, raw_rhs, isolated):
        if arr_idx or op == "+=":
            rebinds.append((w_start, w_end, "dynamic_assign", raw_rhs))
            return
        is_static, val = _shell_static_rhs(raw_rhs)
        # 닫힌 서브셸/파이프라인/백그라운드의 유효한 정적 대입은 부모 셸 바인딩으로 인정하지 않는다.
        # 반면 31B 초과 정적 대입이나 동적 대입은 mksh 파이프라인 끝단 등에서 실제 실행될 수 있으므로 유지한다.
        if isolated and is_static and len(val.encode("ascii")) <= 31:
            return
        rebinds.append((w_start, w_end, "assign", (is_static, val, raw_rhs)))

    for cmd_start, cmd_end, words, isolated in _shell_split_commands_meta(text):
        idx = 0
        # 선행 예약어(then/do/elif/else/while/if/until/!/builtin/command)를 건너뛴다.
        while idx < len(words) and words[idx][2] in SHELL_PREFIX_KEYWORDS:
            idx += 1
        if idx >= len(words):
            continue

        # 1) for <var> [in ...] / select <var> [in ...]
        if words[idx][2] == "for" and idx + 1 < len(words):
            loop_var = words[idx + 1][2]
            if loop_var == var:
                if idx + 2 < len(words) and words[idx + 2][2] == "in":
                    coll_tokens = [w[2] for w in words[idx + 3:]]
                    collection = " ".join(coll_tokens).strip()
                else:
                    collection = None
                rebinds.append((cmd_start, cmd_end, "for", collection))
            continue
        if words[idx][2] == "select" and idx + 1 < len(words):
            if words[idx + 1][2] == var:
                rebinds.append((cmd_start, cmd_end, "select", None))
            continue

        # 2) 선행 env 대입(IFS= 등) 및 단순 대입문 처리
        while idx < len(words):
            w_start, w_end, w = words[idx]
            m = assign_re.match(w)
            if not m:
                break
            name, arr_idx, op, raw_rhs = m.groups()
            if name == var:
                _record_assign(w_start, w_end, arr_idx, op, raw_rhs, isolated)
            idx += 1
        if idx >= len(words):
            continue

        head = words[idx][2]

        # 3) local / typeset / export / readonly / declare 대입 및 typeset -n / 변형 플래그(-u/-l/-L/-R/-Z/-i/-a/-A)
        if head in {"local", "typeset", "export", "readonly", "declare", "nameref"}:
            is_nameref = head == "nameref"
            has_mutating_flag = False
            for w_start, w_end, w in words[idx + 1:]:
                if w.startswith("-") or w.startswith("+"):
                    if head in {"local", "typeset", "declare"} and w.startswith("-"):
                        flag_chars = w[1:]
                        if "n" in flag_chars:
                            is_nameref = True
                        if any(ch in _TYPESET_MUTATING_FLAGS for ch in flag_chars):
                            has_mutating_flag = True
                    continue
                m = assign_re.match(w)
                if m:
                    name, arr_idx, op, raw_rhs = m.groups()
                    if is_nameref:
                        target = raw_rhs.strip("\"'").split("[", 1)[0]
                        if target == var or name == var:
                            rebinds.append((w_start, w_end, "nameref", w))
                        continue
                    if name == var:
                        if has_mutating_flag:
                            rebinds.append((w_start, w_end, "typeset_attr", w))
                        else:
                            _record_assign(w_start, w_end, arr_idx, op, raw_rhs, isolated)
                elif is_nameref and re.fullmatch(r"[A-Za-z_]\w*", w):
                    # 대상 미지정 nameref(typeset -n ref; ref=p)는 임의 별칭 가능성으로 보수 차단한다.
                    rebinds.append((w_start, w_end, "nameref", w))
                elif has_mutating_flag:
                    target = w.strip("\"'").split("[", 1)[0]
                    if target == var:
                        rebinds.append((w_start, w_end, "typeset_attr", w))
            continue

        # 3b) unset [-v] <var>...: 기존 local/정적 증명을 무효화한다(unset -f는 함수 전용).
        if head == "unset":
            unset_func_only = False
            opts_done = False
            j = idx + 1
            while j < len(words):
                w = words[j][2]
                if _is_shell_redir(w):
                    if re.fullmatch(r"\d*(?:<<|>>|<>|<&|>&|<|>)", w):
                        j += 2
                    else:
                        j += 1
                    continue
                if not opts_done and w == "--":
                    opts_done = True
                    j += 1
                    continue
                if not opts_done and w.startswith("-") and len(w) > 1:
                    if "f" in w[1:] and "v" not in w[1:]:
                        unset_func_only = True
                    elif "v" in w[1:]:
                        unset_func_only = False
                    j += 1
                    continue
                opts_done = True
                if not unset_func_only:
                    target = w.strip("\"'").split("[", 1)[0]
                    if target == var:
                        rebinds.append((cmd_start, cmd_end, "unset", None))
                j += 1
            continue

        # 3c) let <arith_expr>...: 산술 대입
        if head == "let" and arith_re is not None:
            for _ws, _we, w in words[idx + 1:]:
                if _is_shell_redir(w):
                    continue
                if arith_re.search(w.strip("\"'")):
                    rebinds.append((cmd_start, cmd_end, "arith_assign", None))
                    break
            continue

        # 4) eval: 임의의 변수 재바인딩 가능
        if head == "eval":
            rebinds.append((cmd_start, cmd_end, "eval", text[cmd_start:cmd_end]))
            continue

        # 5) read: 묶음 옵션(-rd x, -ru 3, -a arr) 포함 대상 변수 목록을 파싱한다.
        if head == "read":
            targets = []
            j = idx + 1
            opts_done = False
            while j < len(words):
                w = words[j][2]
                if _is_shell_redir(w):
                    if re.fullmatch(r"\d*(?:<<|>>|<>|<&|>&|<|>)", w):
                        j += 2
                    else:
                        j += 1
                    continue
                if not opts_done and w == "--":
                    opts_done = True
                    j += 1
                    continue
                if not opts_done and w.startswith("-") and len(w) > 1:
                    consumed_next = False
                    flags = w[1:]
                    for fi, ch in enumerate(flags):
                        if ch == "a":
                            rest_a = flags[fi + 1:]
                            if rest_a:
                                t = rest_a.strip("\"'").split("[", 1)[0]
                                if re.fullmatch(r"[A-Za-z_]\w*", t):
                                    targets.append(t)
                            elif j + 1 < len(words):
                                t = words[j + 1][2].strip("\"'").split("[", 1)[0]
                                if re.fullmatch(r"[A-Za-z_]\w*", t):
                                    targets.append(t)
                                consumed_next = True
                            break
                        if ch in READ_ARG_CHARS:
                            if fi == len(flags) - 1:
                                consumed_next = True
                            break
                    j += 2 if consumed_next else 1
                    continue
                opts_done = True
                target = w.strip("\"'").split("?", 1)[0].split("[", 1)[0]
                if re.fullmatch(r"[A-Za-z_]\w*", target):
                    targets.append(target)
                j += 1
            if not targets:
                targets = ["REPLY"]
            if var in targets:
                rebinds.append((cmd_start, cmd_end, "read", None))
            continue

        # 6) printf -v <var>
        if head == "printf":
            j = idx + 1
            while j < len(words):
                w = words[j][2]
                if w == "--":
                    break
                if w == "-v":
                    if j + 1 < len(words):
                        t = words[j + 1][2].strip("\"'").split("[", 1)[0]
                        if t == var:
                            rebinds.append((cmd_start, cmd_end, "printf_v", None))
                    j += 2
                    continue
                if w.startswith("-v") and len(w) > 2:
                    t = w[2:].strip("\"'").split("[", 1)[0]
                    if t == var:
                        rebinds.append((cmd_start, cmd_end, "printf_v", None))
                    j += 1
                    continue
                if not w.startswith("-"):
                    break
                j += 1
            continue

        # 6b) getopts <optstring> <var> [args...]: <var>와 OPTARG를 모두 동적 재바인딩한다.
        if head == "getopts":
            operands = []
            j = idx + 1
            opts_done = False
            while j < len(words):
                w = words[j][2]
                if _is_shell_redir(w):
                    if re.fullmatch(r"\d*(?:<<|>>|<>|<&|>&|<|>)", w):
                        j += 2
                    else:
                        j += 1
                    continue
                if not opts_done and w == "--":
                    opts_done = True
                    j += 1
                    continue
                opts_done = True
                operands.append(w)
                j += 1
            opt_var = operands[1].strip("\"'").split("[", 1)[0] if len(operands) >= 2 else ""
            if var == "OPTARG" or (opt_var and var == opt_var):
                rebinds.append((cmd_start, cmd_end, "getopts", None))
            continue

        # 7) shift: 위치 매개변수($1..$9) 재바인딩
        if head == "shift":
            if is_pos_param:
                rebinds.append((cmd_start, cmd_end, "shift", None))
            continue

        # 8) set -A / set +A <array_var> 및 set -- / set <args> 위치 매개변수 재바인딩
        if head == "set":
            j = idx + 1
            while j < len(words):
                w = words[j][2]
                if w in {"-A", "+A"}:
                    if j + 1 < len(words):
                        arr_name = words[j + 1][2].strip("\"'")
                        if arr_name == var:
                            rebinds.append((cmd_start, cmd_end, "set_A", None))
                    break
                if w in {"-o", "+o"}:
                    j += 2
                    continue
                if w in {"--", "-"}:
                    if is_pos_param:
                        rebinds.append((cmd_start, cmd_end, "set_pos", None))
                    break
                if w.startswith("-") or w.startswith("+"):
                    j += 1
                    continue
                # 옵션이 아닌 첫 인수부터 위치 매개변수($1..$9)를 덮어쓴다.
                if is_pos_param:
                    rebinds.append((cmd_start, cmd_end, "set_pos", None))
                break
            continue

    rebinds.sort(key=lambda item: (item[0], item[1]))
    return rebinds


_SHELL_CMD_POS_OPEN_BRACE_RE = re.compile(
    r"(?:^|[\s;&|])(?:if|then|elif|else|while|until|do|!|time)$"
)
_SHELL_CMD_POS_BG_END_RE = re.compile(r"(?<![<>&])&$")


def _shell_is_cmd_pos_open_brace(prev_buf):
    if not prev_buf:
        return True
    if _SHELL_TRAILING_COND_OP_RE.search(prev_buf) or _SHELL_CMD_POS_BG_END_RE.search(prev_buf):
        return True
    if _SHELL_CMD_POS_OPEN_BRACE_RE.search(prev_buf):
        return True
    if _SHELL_FUNC_HDR_END_RE.search(prev_buf):
        return True
    return False


def _shell_is_cmd_pos_close_brace(prev_buf):
    return not prev_buf or bool(_SHELL_CMD_POS_BG_END_RE.search(prev_buf))


def _shell_has_top_level_length_guard(unchanged, var):
    """unchanged 안에서 조건 분기·서브셸·'|| true' 없이 실행되는 최상위 길이 가드를 구조적으로 확인한다."""
    # 문장 구분자(';', '\n')와 서브셸/제어 블록 경계를 추적해 현재 호출 지점까지 열려 있는 비-서브셸 프레임의 문장만 수집한다.
    guard_exact_re = re.compile(
        rf'^\[\s+"?\$\{{#{re.escape(var)}\}}"?\s+-le\s+31\s+\]\s*\|\|\s*return(?:\s+\d+)?$'
    )
    file_guard_if_re = re.compile(
        rf'^if\s+\[\s+"?\$\{{#{re.escape(var)}\}}"?\s+-gt\s+31\s+\](?:\s*\|\|\s*\[\s+"\$_file_only"\s*=\s*1\s+\])?$'
    )

    # 1) 따옴표·명령 치환을 존중해 최상위 구문 단위(괄호·세미콜론·줄바꿈 기준)로 토큰화한다.
    stmts_in_frames = [[]]  # 각 원소: 현재 열린 프레임의 완전한 문장 목록
    frame_kinds = ["root"]  # "root" | "subshell" | "if" | "loop" | "case" | "group" | "cond_group"
    case_expect_pat = [False]
    file_guard_state = None  # None | (frame_depth, saw_return)
    paren_depth = 0
    pending_cond_op = False

    n = len(unchanged)
    i = 0
    buf = []

    def _push_frame(kind):
        frame_kinds.append(kind)
        stmts_in_frames.append([])
        case_expect_pat.append(kind == "case")

    def _pop_frame():
        case_expect_pat.pop()
        return frame_kinds.pop(), stmts_in_frames.pop()

    def _flush_stmt(from_newline=False):
        nonlocal file_guard_state, pending_cond_op
        raw_stmt = "".join(buf).strip()
        buf.clear()
        if not raw_stmt:
            if not from_newline:
                pending_cond_op = False
            return False
        was_cond = pending_cond_op
        pending_cond_op = False
        norm = re.sub(r"\s+", " ", raw_stmt)
        # 제어 키워드 경계 처리(if / then / elif / else / fi / for / while / until / select / do / done / case / esac)
        # 단일 문장 앞의 'then ' / 'do ' / 'else ' / 'elif '는 앞선 분기 경계로 분리한다.
        while True:
            head_m = re.match(r"^(then|do|else|elif|fi|done|esac)(?:$|(?=\s|[|&<>])\s*(.*))$", norm)
            if not head_m:
                break
            kw, rest = head_m[1], (head_m[2] or "").strip()
            if kw == "then":
                # 직전 if가 file_guard 헤더였으면 그 본문으로 진입한다.
                pass
            elif kw in {"elif", "else"}:
                # 앞선 if/elif 분기의 문장을 폐기해 다음 분기로 누출되지 않게 한다.
                if frame_kinds[-1] == "if":
                    stmts_in_frames[-1].clear()
                if file_guard_state and file_guard_state[0] == len(frame_kinds) - 1:
                    file_guard_state = None
            elif kw == "fi":
                closing_depth = len(frame_kinds) - 1
                rest_no_redir = _SHELL_LEADING_REDIR_RE.sub("", rest)
                fi_trailing_op = rest_no_redir.startswith(("&&", "||", "|", "&"))
                matched_fg = (
                    not fi_trailing_op
                    and file_guard_state is not None
                    and file_guard_state[0] == closing_depth
                    and file_guard_state[1]
                    and paren_depth == 0
                    and all(k not in {"subshell", "cond_group"} for k in frame_kinds[:-1])
                )
                if frame_kinds[-1] == "if":
                    _pop_frame()
                if file_guard_state is not None and file_guard_state[0] >= closing_depth:
                    file_guard_state = None
                if matched_fg:
                    stmts_in_frames[-1].append("__FILE_GUARD_OK__")
            elif kw == "done":
                if frame_kinds[-1] == "loop":
                    _pop_frame()
            elif kw == "esac":
                if frame_kinds[-1] == "case":
                    _pop_frame()
            if not rest:
                return False
            norm = rest

        if _SHELL_TRAILING_COND_OP_RE.search(norm):
            pending_cond_op = True

        if re.match(r"^if\b", norm):
            _push_frame("if")
            if (
                not was_cond
                and "cond_group" not in frame_kinds
                and "subshell" not in frame_kinds
                and paren_depth == 0
                and file_guard_if_re.fullmatch(norm)
            ):
                file_guard_state = (len(frame_kinds) - 1, False)
            return False
        if re.search(r"(?:&&|\|\||(?<!>)\|&?)\s*if\b", norm):
            _push_frame("if")
            return False
        if re.match(r"^(?:for|while|until|select)\b", norm) or re.search(
            r"(?:&&|\|\||(?<!>)\|&?)\s*(?:for|while|until|select)\b", norm
        ):
            _push_frame("loop")
            return False
        if re.match(r"^case\b", norm) or re.search(r"(?:&&|\|\||(?<!>)\|&?)\s*case\b", norm):
            _push_frame("case")
            return False

        if file_guard_state is not None and file_guard_state[0] == len(frame_kinds) - 1:
            if not was_cond and re.fullmatch(r"return(?:\s+(?:\$\?|\d+))?", norm):
                file_guard_state = (file_guard_state[0], True)
            return False

        if not was_cond and paren_depth == 0 and all(k not in {"subshell", "cond_group"} for k in frame_kinds):
            stmts_in_frames[-1].append(norm)
        return False

    while i < n:
        c = unchanged[i]
        if c == "\\" and i + 1 < n:
            buf.append(unchanged[i:i + 2])
            i += 2
        elif c == "$" and i + 1 < n and unchanged[i + 1] == "{":
            end = _skip_param_expansion(unchanged, i)
            buf.append(unchanged[i:end])
            i = end
        elif c == "$" and i + 1 < n and unchanged[i + 1] == "(":
            # 닫힌 $(...)는 단일 토큰으로 묶는다.
            end = _skip_cmdsubst(unchanged, i)
            buf.append(unchanged[i:end])
            i = end
        elif c == "`":
            end = _skip_backtick(unchanged, i)
            buf.append(unchanged[i:end])
            i = end
        elif c == "$" and i + 1 < n and unchanged[i + 1] == "'":
            end = _skip_ansi_sq(unchanged, i)
            buf.append(unchanged[i:end])
            i = end
        elif c == "'":
            end = _skip_sq(unchanged, i)
            buf.append(unchanged[i:end])
            i = end
        elif c == '"':
            end = _skip_dq(unchanged, i)
            buf.append(unchanged[i:end])
            i = end
        elif c in ";\n":
            if c == ";" and i + 1 < n and unchanged[i + 1] in ";&|":
                _flush_stmt(from_newline=False)
                if frame_kinds[-1] == "case":
                    stmts_in_frames[-1].clear()
                    case_expect_pat[-1] = True
                i += 3 if unchanged[i:i + 3] == ";;&" else 2
            else:
                _flush_stmt(from_newline=(c == "\n"))
                i += 1
        elif c == "(":
            _flush_stmt(from_newline=False)
            pending_cond_op = False
            if frame_kinds[-1] == "case" and case_expect_pat[-1]:
                i += 1
                continue
            paren_depth += 1
            _push_frame("subshell")
            i += 1
        elif c == ")":
            _flush_stmt(from_newline=False)
            pending_cond_op = False
            if frame_kinds[-1] == "subshell":
                _pop_frame()
                paren_depth = max(0, paren_depth - 1)
            elif frame_kinds[-1] == "case" and case_expect_pat[-1]:
                stmts_in_frames[-1].clear()
                case_expect_pat[-1] = False
            i += 1
        elif c == "{":
            prev_ok = (i == 0 or unchanged[i - 1] in " \t\n;&|()")
            next_ok = (i + 1 == n or unchanged[i + 1] in " \t\n;")
            prev_buf = "".join(buf).strip()
            if prev_ok and next_ok and _shell_is_cmd_pos_open_brace(prev_buf):
                is_cond_group = pending_cond_op or bool(_SHELL_TRAILING_COND_OP_RE.search(prev_buf))
                _flush_stmt(from_newline=False)
                pending_cond_op = False
                _push_frame("cond_group" if is_cond_group else "group")
            else:
                buf.append(c)
            i += 1
        elif c == "}":
            prev_ok = (i == 0 or unchanged[i - 1] in " \t\n;&|)")
            next_ok = (i + 1 == n or unchanged[i + 1] in " \t\n;&|)<>[0123456789")
            prev_buf = "".join(buf).strip()
            if (
                prev_ok
                and next_ok
                and _shell_is_cmd_pos_close_brace(prev_buf)
                and frame_kinds[-1] in {"group", "cond_group"}
            ):
                _flush_stmt(from_newline=False)
                pending_cond_op = False
                # 현재 셸의 무조건 '{ ...; }'만 부모로 승격하고, 조건부(&&/||)/파이프(|)/백그라운드(&) 그룹은 폐기한다.
                gkind, closed = _pop_frame()
                ahead = unchanged[i + 1:].lstrip(" \t")
                ahead_no_redir = _SHELL_LEADING_REDIR_RE.sub("", ahead)
                if gkind == "group" and not ahead_no_redir.startswith(("&&", "||", "|", "&")):
                    stmts_in_frames[-1].extend(closed)
            else:
                buf.append(c)
            i += 1
        else:
            buf.append(c)
            i += 1
    _flush_stmt(from_newline=False)

    for fkind, frame_stmts in zip(frame_kinds, stmts_in_frames):
        if fkind == "cond_group":
            continue
        for stmt in frame_stmts:
            if stmt == "__FILE_GUARD_OK__" or guard_exact_re.fullmatch(stmt):
                return True
    return False


def _shell_for_is_open(text_after_for):
    """for 헤더 이후 현재 호출 지점까지 루프가 done으로 닫히지 않았는지 확인한다."""
    depth = 0
    seen_do = False
    for _, _, words in _shell_split_commands(text_after_for):
        for _, _, w in words:
            if w == "do":
                depth += 1
                seen_do = True
            elif w == "done":
                depth -= 1
                if seen_do and depth <= 0:
                    return False
    return seen_do and depth > 0


def _shell_first_uncond_pipeline_cmd(stmt):
    """문장 첫 명령이 파이프(|/|&)·백그라운드(&) 없이 무조건 실행되면 그 앞부분(&&/|| 이전)을 반환한다."""
    n = len(stmt)
    i = 0
    while i < n:
        c = stmt[i]
        if c == "\\" and i + 1 < n:
            i += 2
            continue
        if c == "$" and i + 1 < n and stmt[i + 1] == "{":
            i = _skip_param_expansion(stmt, i)
            continue
        if c == "$" and i + 1 < n and stmt[i + 1] == "(":
            i = _skip_cmdsubst(stmt, i)
            continue
        if c == "`":
            i = _skip_backtick(stmt, i)
            continue
        if c == "$" and i + 1 < n and stmt[i + 1] == "'":
            i = _skip_ansi_sq(stmt, i)
            continue
        if c == "'":
            i = _skip_sq(stmt, i)
            continue
        if c == '"':
            i = _skip_dq(stmt, i)
            continue
        if c == "|":
            if i + 1 < n and stmt[i + 1] == "|":
                return stmt[:i]
            return None
        if c == "&":
            if i > 0 and stmt[i - 1] in "<>":
                i += 1
                continue
            if i + 1 < n and stmt[i + 1] == "&":
                return stmt[:i]
            return None
        i += 1
    return stmt


def _shell_open_path_uncond_cmds(text, include_closed_case=False):
    """text의 끝 지점까지 현재 실행 경로(열린 프레임·무조건 그룹 포함, 닫힌 분기/서브셸 제외)에서 무조건 실행되는 (end_pos, cmd) 목록을 수집한다."""
    stmts_in_frames = [[]]
    frame_kinds = ["root"]
    case_expect_pat = [False]
    case_meta = [None]
    pending_cond_op = False
    n = len(text)
    i = 0
    buf = []
    buf_start = 0

    def _push(kind, cmeta=None):
        frame_kinds.append(kind)
        stmts_in_frames.append([])
        case_expect_pat.append(kind == "case")
        case_meta.append(cmeta)

    def _pop():
        case_expect_pat.pop()
        return frame_kinds.pop(), stmts_in_frames.pop(), case_meta.pop()

    def _flush(from_newline=False, end_pos=0):
        nonlocal pending_cond_op, buf_start
        raw_full = "".join(buf)
        raw_stmt = raw_full.strip()
        lead_ws = len(raw_full) - len(raw_full.lstrip())
        stmt_origin = buf_start + lead_ws
        buf.clear()
        buf_start = end_pos
        if not raw_stmt:
            if not from_newline:
                pending_cond_op = False
            return
        was_cond = pending_cond_op
        pending_cond_op = False
        norm = raw_stmt
        kw_offset = 0
        while True:
            head_m = re.match(r"^(then|do|else|elif|fi|done|esac)(?:$|(?=\s|[|&<>])\s*([\s\S]*))$", norm)
            if not head_m:
                break
            kw, rest = head_m[1], (head_m[2] or "").strip()
            if kw in {"elif", "else"}:
                if frame_kinds[-1] == "if":
                    stmts_in_frames[-1].clear()
            elif kw == "fi":
                if frame_kinds[-1] == "if":
                    _pop()
            elif kw == "done":
                if frame_kinds[-1] == "loop":
                    _pop()
            elif kw == "esac":
                if frame_kinds[-1] == "case":
                    _, _, cmeta = _pop()
                    if include_closed_case and cmeta is not None:
                        c_start, c_uncond = cmeta
                        rest_no_redir = _SHELL_LEADING_REDIR_RE.sub("", rest).strip()
                        if (
                            c_uncond
                            and not rest_no_redir
                            and "subshell" not in frame_kinds
                            and "cond_group" not in frame_kinds
                        ):
                            esac_kw_end = stmt_origin + kw_offset + len("esac")
                            stmts_in_frames[-1].append((end_pos, text[c_start:esac_kw_end]))
                            return
            if not rest:
                return
            kw_offset += len(norm) - len(rest)
            norm = rest

        if _SHELL_TRAILING_COND_OP_RE.search(norm):
            pending_cond_op = True

        if re.match(r"^if\b", norm) or re.search(r"(?:&&|\|\||(?<!>)\|&?)\s*if\b", norm):
            _push("if")
            return
        if re.match(r"^(?:for|while|until|select)\b", norm) or re.search(
            r"(?:&&|\|\||(?<!>)\|&?)\s*(?:for|while|until|select)\b", norm
        ):
            _push("loop")
            return
        if re.match(r"^case\b", norm):
            is_uncond_case = (
                not was_cond
                and "subshell" not in frame_kinds
                and "cond_group" not in frame_kinds
            )
            _push("case", (stmt_origin + kw_offset, is_uncond_case) if is_uncond_case else None)
            return
        if re.search(r"(?:&&|\|\||(?<!>)\|&?)\s*case\b", norm):
            _push("case", None)
            return

        if not was_cond:
            first_cmd = _shell_first_uncond_pipeline_cmd(norm)
            if first_cmd and first_cmd.strip():
                cmd_end = min(end_pos, stmt_origin + kw_offset + len(first_cmd))
                stmts_in_frames[-1].append((cmd_end, first_cmd))

    while i < n:
        c = text[i]
        if c == "\\" and i + 1 < n:
            if not buf:
                buf_start = i
            buf.append(text[i:i + 2])
            i += 2
        elif c == "$" and i + 1 < n and text[i + 1] == "{":
            if not buf:
                buf_start = i
            end = _skip_param_expansion(text, i)
            buf.append(text[i:end])
            i = end
        elif c == "$" and i + 1 < n and text[i + 1] == "(":
            if not buf:
                buf_start = i
            end = _skip_cmdsubst(text, i)
            buf.append(text[i:end])
            i = end
        elif c == "`":
            if not buf:
                buf_start = i
            end = _skip_backtick(text, i)
            buf.append(text[i:end])
            i = end
        elif c == "$" and i + 1 < n and text[i + 1] == "'":
            if not buf:
                buf_start = i
            end = _skip_ansi_sq(text, i)
            buf.append(text[i:end])
            i = end
        elif c == "'":
            if not buf:
                buf_start = i
            end = _skip_sq(text, i)
            buf.append(text[i:end])
            i = end
        elif c == '"':
            if not buf:
                buf_start = i
            end = _skip_dq(text, i)
            buf.append(text[i:end])
            i = end
        elif c in ";\n":
            if c == ";" and i + 1 < n and text[i + 1] in ";&|":
                step = 3 if text[i:i + 3] == ";;&" else 2
                _flush(from_newline=False, end_pos=i + step)
                if frame_kinds[-1] == "case":
                    stmts_in_frames[-1].clear()
                    case_expect_pat[-1] = True
                i += step
            else:
                _flush(from_newline=(c == "\n"), end_pos=i + 1)
                i += 1
        elif c == "(":
            _flush(from_newline=False, end_pos=i + 1)
            pending_cond_op = False
            if frame_kinds[-1] == "case" and case_expect_pat[-1]:
                i += 1
                continue
            _push("subshell")
            i += 1
        elif c == ")":
            _flush(from_newline=False, end_pos=i + 1)
            pending_cond_op = False
            if frame_kinds[-1] == "subshell":
                _pop()
            elif frame_kinds[-1] == "case" and case_expect_pat[-1]:
                stmts_in_frames[-1].clear()
                case_expect_pat[-1] = False
            i += 1
        elif c == "{":
            prev_ok = (i == 0 or text[i - 1] in " \t\n;&|()")
            next_ok = (i + 1 == n or text[i + 1] in " \t\n;")
            prev_buf = "".join(buf).strip()
            if prev_ok and next_ok and _shell_is_cmd_pos_open_brace(prev_buf):
                is_cond_group = pending_cond_op or bool(_SHELL_TRAILING_COND_OP_RE.search(prev_buf))
                _flush(from_newline=False, end_pos=i + 1)
                pending_cond_op = False
                _push("cond_group" if is_cond_group else "group")
            else:
                if not buf:
                    buf_start = i
                buf.append(c)
            i += 1
        elif c == "}":
            prev_ok = (i == 0 or text[i - 1] in " \t\n;&|)")
            next_ok = (i + 1 == n or text[i + 1] in " \t\n;&|)<>[0123456789")
            prev_buf = "".join(buf).strip()
            if (
                prev_ok
                and next_ok
                and _shell_is_cmd_pos_close_brace(prev_buf)
                and frame_kinds[-1] in {"group", "cond_group"}
            ):
                _flush(from_newline=False, end_pos=i + 1)
                pending_cond_op = False
                gkind, closed, _ = _pop()
                ahead = text[i + 1:].lstrip(" \t")
                ahead_no_redir = _SHELL_LEADING_REDIR_RE.sub("", ahead)
                if gkind == "group" and not ahead_no_redir.startswith(("&&", "||", "|", "&")):
                    stmts_in_frames[-1].extend(closed)
            else:
                if not buf:
                    buf_start = i
                buf.append(c)
            i += 1
        else:
            if not buf:
                buf_start = i
            buf.append(c)
            i += 1
    _flush(from_newline=False, end_pos=n)
    out = []
    for frame_stmts in stmts_in_frames:
        out.extend(frame_stmts)
    return out


def _shell_func_has_local(text, var):
    """text 끝 지점까지 현재 실행 경로에서 var를 무조건 local/typeset/declare로 지역 선언했고 이후 unset되지 않았는지 확인한다."""
    last_local_end = None
    for cmd_end, cmd in _shell_open_path_uncond_cmds(text):
        for _, _, words in _shell_split_commands(cmd):
            idx = 0
            while idx < len(words) and words[idx][2] in SHELL_PREFIX_KEYWORDS:
                idx += 1
            if idx >= len(words):
                continue
            if words[idx][2] not in {"local", "typeset", "declare"}:
                continue
            for _, _, w in words[idx + 1:]:
                if w.startswith("-") or w.startswith("+"):
                    continue
                name = w.split("=", 1)[0].split("+", 1)[0].split("[", 1)[0]
                if name == var:
                    last_local_end = cmd_end
    if last_local_end is None:
        return False
    # 이후 unset <var>(조건부 포함)가 존재하면 local 스코프 보호가 해제되므로 False를 돌려준다.
    for rstart, _rend, rkind, _detail in _shell_find_rebinds(text, var):
        if rkind == "unset" and rstart >= last_local_end:
            return False
    return True


def _shell_has_unconditional_static_assign(text, var):
    """text 끝 지점까지 현재 실행 경로에서 var에 유효한 정적 ASCII 대입이 무조건 실행되는지 확인한다."""
    for _cmd_end, cmd in _shell_open_path_uncond_cmds(text):
        for _, _, rkind, detail in _shell_find_rebinds(cmd, var):
            if rkind == "assign" and detail[0] and len(detail[1].encode("ascii")) <= 31:
                return True
    return False


_SHELL_FUNC_HDR_END_RE = re.compile(
    r"(?:^|[;&|]|\b(?:then|do|else|elif)\b)\s*((?:function\s+(\w+)(?:\s*\(\))?|(\w+)\s*\(\))\s*)$"
)
_SHELL_HEADER_ONLY_RE = re.compile(
    r"^\s*(?:function\s+(\w+)(?:\s*\(\))?|(\w+)\s*\(\))\s*$"
)


def _shell_iter_events(processed):
    """전처리된 셸 줄을 함수 경계 기준 세그먼트와 함수 종료 이벤트로 분해한다(비함수 '{'/'}'는 원형 보존)."""
    brace_depth = 0
    function = ""
    func_id = None
    func_seq = 0
    func_depth = 0
    pending_func = ""

    for lineno, line, braces, _in_quote in processed:
        if not line.strip():
            continue
        cursor = 0
        for b_pos, delta in braces:
            before_brace = line[cursor:b_pos]
            if delta == 1:
                if brace_depth == 0:
                    dm = _SHELL_FUNC_HDR_END_RE.search(before_brace)
                    if dm:
                        prefix = before_brace[:dm.start(1)]
                        if prefix.strip():
                            yield ("seg", lineno, prefix, "", None, 0)
                        func_seq += 1
                        function = dm[2] or dm[3]
                        func_id = (function, func_seq)
                        func_depth = 0
                        brace_depth = 1
                        pending_func = ""
                        cursor = b_pos + 1
                        continue
                    if pending_func and not before_brace.strip():
                        func_seq += 1
                        function = pending_func
                        func_id = (function, func_seq)
                        func_depth = 0
                        brace_depth = 1
                        pending_func = ""
                        cursor = b_pos + 1
                        continue
                # 비함수 복합 그룹 '{'는 cursor를 이동하지 않고 원문 그대로 세그먼트에 보존한다.
                brace_depth += 1
                pending_func = ""
            else:
                if function and brace_depth - 1 <= func_depth:
                    if before_brace.strip():
                        yield ("seg", lineno, before_brace, function, func_id, brace_depth)
                    brace_depth = max(0, brace_depth - 1)
                    yield ("func_close", lineno, "", function, func_id, brace_depth)
                    function = ""
                    func_id = None
                    pending_func = ""
                    cursor = b_pos + 1
                else:
                    # 비함수 복합 그룹 '}'는 원문 그대로 보존해 && / || / | / & 경계를 유지한다.
                    brace_depth = max(0, brace_depth - 1)
                    pending_func = ""

        tail = line[cursor:]
        if not tail.strip():
            continue
        if brace_depth == 0:
            if not braces:
                hm = _SHELL_HEADER_ONLY_RE.match(tail)
                if hm:
                    pending_func = hm[1] or hm[2]
                    continue
                pending_func = ""
            else:
                hm = _SHELL_FUNC_HDR_END_RE.search(tail)
                if hm:
                    prefix = tail[:hm.start(1)]
                    if prefix.strip():
                        yield ("seg", lineno, prefix, "", None, 0)
                    pending_func = hm[2] or hm[3]
                    continue
                pending_func = ""
        yield ("seg", lineno, tail, function, func_id, brace_depth)


def _shell_direct_callees(text, func_names):
    """셸 코드 조각에서 명령 위치로 호출되는 정의 함수 이름 집합과 동적/간접 호출 여부($fn, eval 등)를 반환한다."""
    callees = set()
    has_dynamic = False
    for _, _, words in _shell_split_commands(text):
        idx = 0
        while idx < len(words):
            w = words[idx][2]
            if w in SHELL_PREFIX_KEYWORDS:
                idx += 1
                if w == "command" and idx < len(words) and words[idx][2] == "--":
                    idx += 1
                continue
            if _is_shell_redir(w):
                if re.fullmatch(r"\d*(?:<<|>>|<>|<&|>&|<|>)", w):
                    idx += 2
                else:
                    idx += 1
                continue
            if re.match(r"^[A-Za-z_]\w*=", w):
                idx += 1
                continue
            break
        if idx < len(words):
            raw_head = words[idx][2]
            is_single_quoted = (
                raw_head.startswith("'") and raw_head.endswith("'") and "'" not in raw_head[1:-1]
            )
            head = raw_head.strip("\"'")
            if head == "eval" or (not is_single_quoted and ("$" in raw_head or "`" in raw_head)):
                has_dynamic = True
            elif head in func_names:
                callees.add(head)
    return callees, has_dynamic


def _shell_transitive_callees(text, func_bodies_by_name, skip_fid=None):
    """text에서 직·간접(동적 호출 포함) 호출 가능한 (fid, fn_name, obody) 목록을 BFS로 수집한다."""
    func_names = set(func_bodies_by_name)
    seen_names = set()
    direct, has_dynamic = _shell_direct_callees(text, func_names)
    if has_dynamic:
        return [
            (fid, fn_name, obody)
            for fn_name, entries in func_bodies_by_name.items()
            for fid, obody in entries
            if fid != skip_fid
        ]
    queue = list(direct)
    result = []
    while queue:
        fn_name = queue.pop(0)
        if fn_name in seen_names:
            continue
        seen_names.add(fn_name)
        for fid, obody in func_bodies_by_name.get(fn_name, ()):
            if fid == skip_fid:
                continue
            result.append((fid, fn_name, obody))
            nxt_names, nxt_dyn = _shell_direct_callees(obody, func_names)
            if nxt_dyn:
                return [
                    (afid, afn, abody)
                    for afn, entries in func_bodies_by_name.items()
                    for afid, abody in entries
                    if afid != skip_fid
                ]
            for nxt in nxt_names:
                if nxt not in seen_names:
                    queue.append(nxt)
    return result


def _shell_collect_namerefs(texts):
    """스크립트 전체에서 typeset -n / declare -n / local -n / nameref 별칭 변수와 대상 집합을 수집한다."""
    nameref_vars = set()
    has_dynamic = False
    for text in texts:
        if not text:
            continue
        for _, _, words in _shell_split_commands(text):
            idx = 0
            while idx < len(words) and words[idx][2] in SHELL_PREFIX_KEYWORDS:
                idx += 1
            if idx >= len(words):
                continue
            head = words[idx][2]
            if head not in {"nameref", "local", "typeset", "declare"}:
                continue
            is_nameref = head == "nameref"
            j = idx + 1
            operands = []
            while j < len(words):
                w = words[j][2]
                if _is_shell_redir(w):
                    if re.fullmatch(r"\d*(?:<<|>>|<>|<&|>&|<|>)", w):
                        j += 2
                    else:
                        j += 1
                    continue
                if w.startswith("-") or w.startswith("+"):
                    if head in {"local", "typeset", "declare"} and w.startswith("-") and "n" in w[1:]:
                        is_nameref = True
                    j += 1
                    continue
                operands.append(w)
                j += 1
            if not is_nameref:
                continue
            for w in operands:
                if "=" in w:
                    lhs, rhs = w.split("=", 1)
                    lhs_name = lhs.strip("\"'").split("[", 1)[0]
                    if re.fullmatch(r"[A-Za-z_]\w*", lhs_name):
                        nameref_vars.add(lhs_name)
                    rhs_clean = rhs.strip("\"'").split("[", 1)[0]
                    if "$" in rhs_clean or "`" in rhs_clean:
                        has_dynamic = True
                        dm = re.fullmatch(r"\$\{?([A-Za-z_]\w*)\}?", rhs_clean)
                        if dm:
                            nameref_vars.add(dm[1])
                    elif re.fullmatch(r"[A-Za-z_]\w*", rhs_clean):
                        nameref_vars.add(rhs_clean)
                    else:
                        has_dynamic = True
                else:
                    # 대상 미지정 nameref(typeset -n ref)는 이후 대입으로 임의 변수를 별칭할 수 있으므로 보수 차단한다.
                    has_dynamic = True
                    lhs_name = w.strip("\"'").split("[", 1)[0]
                    if re.fullmatch(r"[A-Za-z_]\w*", lhs_name):
                        nameref_vars.add(lhs_name)
    return nameref_vars, has_dynamic


def _shell_enclosing_loop_spans(full_scope, call_pos, var):
    """full_scope 안에서 call_pos를 감싸는 do...done 루프 본문 구간 목록을 (do_end, done_start, is_for_var)로 반환한다."""
    loop_stack = []
    pending_for_var = None
    enclosing = []
    for _cs, _ce, words in _shell_split_commands(full_scope):
        idx = 0
        while idx < len(words):
            w_start, w_end, w = words[idx]
            if w == "do":
                loop_stack.append((w_end, pending_for_var == var))
                pending_for_var = None
                idx += 1
                continue
            if w == "done":
                if loop_stack:
                    do_end, is_for_var = loop_stack.pop()
                    if do_end <= call_pos < w_start:
                        enclosing.append((do_end, w_start, is_for_var))
                pending_for_var = None
                idx += 1
                continue
            if w in SHELL_PREFIX_KEYWORDS:
                idx += 1
                continue
            break
        if idx < len(words):
            head = words[idx][2]
            if head == "for" and idx + 1 < len(words):
                pending_for_var = words[idx + 1][2]
            elif head in {"while", "until", "select"}:
                pending_for_var = None
    for do_end, is_for_var in loop_stack:
        if do_end <= call_pos:
            enclosing.append((do_end, len(full_scope), is_for_var))
    return enclosing


def check_shell(source, file_only):
    processed = _shell_preprocess_lines(source)
    events = list(_shell_iter_events(processed))

    # 컬렉션 변수(for p in $PROPS)의 파일 전체 가시 범위를 위해 최상위 본문과 함수별 본문을 사전 수집한다.
    top_chunks = []
    func_chunks = {}
    for kind, _lineno, text, _fn, fid, _depth in events:
        if kind != "seg":
            continue
        if fid is None:
            top_chunks.append(text)
        else:
            func_chunks.setdefault(fid, []).append(text)
    top_all = "\n".join(top_chunks) + ("\n" if top_chunks else "")
    func_bodies = {fid: "\n".join(chunks) + "\n" for fid, chunks in func_chunks.items()}
    func_bodies_by_name = {}
    for fid, body in func_bodies.items():
        func_bodies_by_name.setdefault(fid[0], []).append((fid, body))
    nameref_vars, has_dynamic_nameref = _shell_collect_namerefs((top_all, *func_bodies.values()))

    top_scope = ""
    func_scope = ""
    for kind, lineno, seg_text, function, func_id, _depth in events:
        if kind == "func_close":
            func_scope = ""
            continue
        cur_scope = func_scope if func_id is not None else top_scope
        try:
            # ls_prop는 현행/은퇴/별칭 키를 실제 파일명으로 바꾼다.
            if function == "ls_prop" and "print -r -- " in seg_text:
                name = seg_text.split("print -r -- ")[1].split()[0]
                key = seg_text.strip().split(")", 1)[0]
                if file_only.get(key) != name:
                    check(name)

            for call in SHELL_CALL.finditer(seg_text):
                command, arg = call.groups()
                arg = arg.strip("\"'")
                if not arg.startswith("$"):
                    check(arg)
                    continue
                if not re.fullmatch(r"\$[\w]+", arg):
                    raise ValueError(f"분석되지 않은 쓰기 인수 {arg}")
                var = arg[1:]
                # nameref / typeset -n 별칭이 관여된 변수는 별칭을 통한 우회 변경 가능성이 있으므로 보수 차단한다.
                if not var.isdigit() and (has_dynamic_nameref or var in nameref_vars):
                    raise ValueError(f"nameref 별칭이 관여된 변수 {arg}는 정적으로 안전성을 보장할 수 없음")
                before = _shell_unwrap_open_cmdsubst(cur_scope + seg_text[:call.start()])
                rebinds = _shell_find_rebinds(before, var)
                # 모든 정적 대입값은 나중 덮어쓰기 여부와 무관하게 길이를 검증한다.
                for _, _, rkind, detail in rebinds:
                    if rkind == "assign" and detail[0]:
                        check(detail[1])

                # 호출 지점을 감싸는 루프(do...done)의 후방 엣지(호출 이후 재바인딩)를 검사한다.
                full_scope = func_bodies[func_id] if func_id is not None else top_all
                call_pos_in_scope = len(cur_scope) + call.start()
                call_end_in_scope = len(cur_scope) + call.end()
                enclosing_loops = _shell_enclosing_loop_spans(full_scope, call_pos_in_scope, var)
                # 가장 안쪽 'for <var>' 루프가 매 반복마다 <var>를 재바인딩하므로 그보다 안쪽의 비-for 루프만 후방 엣지 대상이다.
                for_var_loops = [d_e for d_e, _dn_s, is_fv in enclosing_loops if is_fv]
                innermost_for_var_do = max(for_var_loops) if for_var_loops else -1
                non_for_loops = [
                    (d_e, dn_s) for d_e, dn_s, is_fv in enclosing_loops
                    if not is_fv and d_e > innermost_for_var_do
                ]
                post_loop_has_rebind = False
                post_loop_has_dynamic = False
                post_loop_do_end = 0
                if non_for_loops:
                    outer_do_end = min(d_e for d_e, _ in non_for_loops)
                    outer_done_start = max(dn_s for _, dn_s in non_for_loops)
                    post_call_loop = full_scope[call_end_in_scope:outer_done_start]
                    post_rebinds = _shell_find_rebinds(post_call_loop, var)
                    for _, _, prkind, prdetail in post_rebinds:
                        if prkind == "assign" and prdetail[0]:
                            check(prdetail[1])
                        else:
                            post_loop_has_dynamic = True
                    if post_rebinds:
                        post_loop_has_rebind = True
                        post_loop_do_end = outer_do_end
                    if not var.isdigit():
                        for _cfid, _cfn_name, cbody in _shell_transitive_callees(
                            post_call_loop, func_bodies_by_name, skip_fid=func_id
                        ):
                            for _rs, rend, ckind, cdetail in _shell_find_rebinds(cbody, var):
                                if ckind == "eval":
                                    post_loop_has_rebind = True
                                    post_loop_has_dynamic = True
                                    post_loop_do_end = outer_do_end
                                    continue
                                if _shell_func_has_local(cbody[:rend], var):
                                    continue
                                if ckind == "assign" and cdetail[0]:
                                    check(cdetail[1])
                                post_loop_has_rebind = True
                                post_loop_has_dynamic = True
                                post_loop_do_end = outer_do_end

                # 현재 범위에서 local로 선언되지 않은 전역 변수는 타 함수·최상위의 비-local 변경도 검사한다.
                is_local_var = func_id is not None and (var.isdigit() or _shell_func_has_local(before, var))
                cross_dynamic = False
                if not is_local_var:
                    cross_texts = []
                    if func_id is not None and top_all:
                        cross_texts.append((top_all, False))
                    for ofid, obody in func_bodies.items():
                        if ofid == func_id:
                            continue
                        cross_texts.append((obody, True))
                    for ctext, is_fn_body in cross_texts:
                        for _rs, rend, ckind, cdetail in _shell_find_rebinds(ctext, var):
                            if ckind == "eval":
                                cross_dynamic = True
                                continue
                            # mksh 동적 스코핑: 호출 지점이 함수 내부(func_id is not None)이면 호출자의 local도 가시적이다.
                            # 최상위(func_id is None)에서만 타 함수의 무조건 local 변수를 제외한다.
                            if is_fn_body and func_id is None and _shell_func_has_local(ctext[:rend], var):
                                continue
                            if ckind == "assign" and cdetail[0]:
                                check(cdetail[1])
                            else:
                                cross_dynamic = True

                unchanged_start = rebinds[-1][1] if rebinds else 0
                if post_loop_has_rebind:
                    unchanged_start = max(unchanged_start, post_loop_do_end)
                unchanged = before[unchanged_start:]
                # mksh 동적 스코핑: 마지막 대입·가드 이후 호출(직접/동적 간접 포함)되는 하위 함수가
                # eval을 포함하거나 무조건 local 없이 같은 변수명을 재바인딩하면 현재 함수의 변수를 덮어쓴다.
                if not var.isdigit():
                    for _cfid, cfn_name, cbody in _shell_transitive_callees(
                        unchanged, func_bodies_by_name, skip_fid=func_id
                    ):
                        for _rs, rend, ckind, cdetail in _shell_find_rebinds(cbody, var):
                            if ckind == "eval":
                                raise ValueError(f"호출 가능한 함수 {cfn_name}의 eval이 변수 {arg}를 재바인딩할 수 있음")
                            if _shell_func_has_local(cbody[:rend], var):
                                continue
                            if ckind == "assign" and cdetail[0]:
                                check(cdetail[1])
                            raise ValueError(f"호출된 함수 {cfn_name}가 변수 {arg}를 재바인딩함")

                if command == "setprop" and not cross_dynamic:
                    if _shell_has_top_level_length_guard(unchanged, var):
                        continue

                # 활성 for 루프(마지막 재바인딩이 for이고 done으로 닫히지 않은 경우)를 검증한다.
                if (
                    not post_loop_has_dynamic
                    and rebinds
                    and rebinds[-1][2] == "for"
                    and _shell_for_is_open(before[rebinds[-1][1]:])
                ):
                    collection = rebinds[-1][3]
                    if collection is None:
                        raise ValueError(f"인수 목록이 없는 for 루프: for {var}")
                    if function == "ls_apply" and command == "ls_setprop_checked" and collection == "$_props":
                        props_rebinds = _shell_find_rebinds(before, "_props")
                        init_indices = [
                            idx for idx, (_, _, k, d) in enumerate(props_rebinds)
                            if k == "assign" and d[2] == '$(ls_prop "$_k")'
                        ]
                        mapped = r'(?:\$\(ls_prop "\$_k"\)|"\$_props \$\(ls_prop (?:lane_log|cp_theme)\)")'
                        if (
                            init_indices
                            and all(
                                k == "assign" and re.fullmatch(mapped, d[2])
                                for _, _, k, d in props_rebinds[init_indices[-1]:]
                            )
                        ):
                            continue
                    elif re.fullmatch(r"\$\w+", collection):
                        col_var = collection[1:]
                        # 컬렉션 변수 자체에 동적 재바인딩(read/printf -v/getopts/set -A/for/select/nameref/shift/set/eval/+=)이 없는지 검사한다.
                        dyn_kinds = {
                            "read", "printf_v", "getopts", "set_A", "for", "select",
                            "nameref", "shift", "set_pos", "eval", "dynamic_assign",
                            "unset", "param_assign", "arith_assign", "typeset_attr",
                        }
                        pre_col_rebinds = _shell_find_rebinds(before, col_var)
                        all_outer_done = max((dn_s for _de, dn_s, _ in enclosing_loops), default=0)
                        post_col_slice = (
                            full_scope[call_end_in_scope:all_outer_done]
                            if all_outer_done > call_end_in_scope
                            else ""
                        )
                        col_rebinds_before = pre_col_rebinds + (
                            _shell_find_rebinds(post_col_slice, col_var) if post_col_slice else []
                        )
                        if any(k in dyn_kinds for _, _, k, _ in col_rebinds_before):
                            raise ValueError(f"컬렉션 변수 {collection} 동적 재바인딩")
                        is_local_col = func_id is not None and _shell_func_has_local(before, col_var)
                        if is_local_col:
                            visible_rebinds = list(col_rebinds_before)
                            col_unchanged = (
                                before[pre_col_rebinds[-1][1]:] if pre_col_rebinds else before
                            ) + ("\n" + post_col_slice if post_col_slice else "")
                            for _cfid, cfn_name, cbody in _shell_transitive_callees(
                                col_unchanged, func_bodies_by_name, skip_fid=func_id
                            ):
                                for _rs, rend, ckind, _cdetail in _shell_find_rebinds(cbody, col_var):
                                    if ckind == "eval":
                                        raise ValueError(f"컬렉션 변수 {collection} 동적 재바인딩")
                                    if _shell_func_has_local(cbody[:rend], col_var):
                                        continue
                                    raise ValueError(f"호출된 함수 {cfn_name}가 컬렉션 변수 {collection}를 재바인딩함")
                            # mksh 동적 스코핑에서는 호출된 타 함수의 eval도 지역 변수를 덮어쓸 수 있다.
                            for fid, body in func_bodies.items():
                                if fid == func_id:
                                    continue
                                if any(k == "eval" for _, _, k, _ in _shell_find_rebinds(body, col_var)):
                                    raise ValueError(f"컬렉션 변수 {collection} 동적 재바인딩")
                        else:
                            visible_rebinds = []
                            for vt in (before, top_all):
                                visible_rebinds.extend(_shell_find_rebinds(vt, col_var))
                            for fid, body in func_bodies.items():
                                if fid == func_id:
                                    continue
                                for _rs, rend, ckind, cdetail in _shell_find_rebinds(body, col_var):
                                    if ckind == "eval":
                                        raise ValueError(f"컬렉션 변수 {collection} 동적 재바인딩")
                                    if func_id is None and _shell_func_has_local(body[:rend], col_var):
                                        continue
                                    visible_rebinds.append((_rs, rend, ckind, cdetail))
                        if any(k in dyn_kinds for _, _, k, _ in visible_rebinds):
                            raise ValueError(f"컬렉션 변수 {collection} 동적 재바인딩")
                        lists = [d[2] for _, _, k, d in visible_rebinds if k == "assign"]
                        if lists:
                            for entry in lists:
                                stripped = entry.strip("\"'")
                                if "$" in stripped or "`" in stripped:
                                    raise ValueError(f"동적 컬렉션 항목: {entry}")
                                for name in stripped.split():
                                    check(name)
                            continue
                    else:
                        for name in collection.split():
                            check(name.strip("\"'"))
                        continue

                if enclosing_loops:
                    innermost_do_end = max(d_e for d_e, _dn_s, _is_fv in enclosing_loops)
                    loop_body_before = before[innermost_do_end:]
                    loop_uncond = _shell_open_path_uncond_cmds(loop_body_before, include_closed_case=True)
                    uncond_case_cmds = _shell_open_path_uncond_cmds(unchanged, include_closed_case=True)
                    if loop_uncond and uncond_case_cmds:
                        loop_end, loop_cmd = loop_uncond[-1]
                        last_end, last_cmd = uncond_case_cmds[-1]
                        if (
                            loop_body_before[loop_end:].strip(" \t\n;") == ""
                            and unchanged[last_end:].strip(" \t\n;") == ""
                            and loop_cmd.strip() == last_cmd.strip()
                        ):
                            allow = re.fullmatch(
                                rf'case\s+"\${re.escape(var)}"\s+in\s+\(?([\w.|-]+)\)\s*;;\s*\*\)\s*continue\s*;;\s*esac',
                                last_cmd.strip(),
                            )
                            if allow:
                                for name in allow[1].split("|"):
                                    check(name)
                                continue

                # 기존의 전달 함수는 첫 인수($1) 단일 대입 외 재바인딩이 없어야 한다.
                if (
                    (function, command, arg) in {
                        ("ll_setprop_checked", "setprop", "$_prop"),
                        ("prop_clear_if_set", "prop_set", "$_p"),
                        ("prop_restore", "prop_clear_if_set", "$_p"),
                        ("prop_restore", "prop_set", "$_p"),
                    }
                    and len(rebinds) == 1
                    and rebinds[0][2] == "assign"
                    and rebinds[0][3][2] == "$1"
                ):
                    continue
                if (
                    function == "ls_apply_retired"
                    and command == "ls_setprop_checked"
                    and arg == "$_prop"
                    and len(rebinds) == 1
                    and rebinds[0][2] == "assign"
                    and rebinds[0][3][2] == '$(ls_prop "$_key")'
                ):
                    continue
                if (
                    function == "txn_rollback"
                    and command == "prop_restore"
                    and arg == "$_p"
                    and '*" $_p "*)' in unchanged
                    and "txn_writable_props" in cur_scope
                ):
                    continue

                if cross_dynamic:
                    raise ValueError(f"타 함수/전역 스코프에서 변수 {arg}가 동적으로 재바인딩됨")
                if post_loop_has_dynamic:
                    raise ValueError(f"루프 후방 엣지에서 변수 {arg}가 동적으로 재바인딩됨")

                # 단순 셸 대입은 같은 범위의 모든 재바인딩이 정적 WORD 대입이고
                # 현재 경로에 무조건 정적 대입 또는 무조건 local 선언(전역/호출자 값 차단)이 존재할 때만 완결된다.
                if (
                    rebinds
                    and all(k == "assign" and d[0] for _, _, k, d in rebinds)
                    and (
                        _shell_has_unconditional_static_assign(before, var)
                        or (func_id is not None and not var.isdigit() and is_local_var)
                    )
                ):
                    continue
                raise ValueError(f"쓰기 이름의 출처/길이 가드가 없음: {command} {arg}")
        except ValueError as error:
            raise ValueError(f"{lineno}: {error}") from error
        if func_id is not None:
            func_scope += seg_text + "\n"
        else:
            top_scope += seg_text + "\n"


def code_only(source, rust=False):
    # 문자열 안의 // 등은 보존한다. Rust는 raw 문자열과 라이프타임('a)을 문자 리터럴과 구분하고 C++11 raw 문자열도 보존한다.
    if rust:
        pattern = r'''b?r(#*)"[\s\S]*?"\1|b?"(?:\\.|[^"\\])*"|b?'(?:\\(?:x[0-9a-fA-F]{2}|u\{[0-9a-fA-F_]+\}|.)|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/'''
        return re.sub(
            pattern,
            lambda m: "\n" * m[0].count("\n") if m[0].startswith(("//", "/*")) else m[0],
            source,
        )
    pattern = (
        r'''(?<![\w$])(?:u8|u|U|L)?R"([^\s()\\]{0,16})\([\s\S]*?\)\1"'''
        r'''|(?<![\w$])(?:u8|u|U|L)?"(?:\\.|[^"\\])*"'''
        r'''|(?<![\w$])(?:u8|u|U|L)?'(?:\\.|[^'\\])*'|//[^\n]*|/\*[\s\S]*?\*/'''
    )
    return re.sub(
        pattern,
        lambda m: "\n" * m[0].count("\n") if m[0].startswith(("//", "/*")) else m[0],
        source,
    )


def _skip_c_string(text, i):
    quote = text[i]
    i += 1
    n = len(text)
    while i < n:
        if text[i] == "\\" and i + 1 < n:
            i += 2
        elif text[i] == quote:
            return i + 1
        else:
            i += 1
    return i


def _java_is_anon_class_header(header):
    """'new Type<...>(...)' 형태의 익명 클래스 본문 헤더인지 판별한다."""
    s = header.rstrip()
    if not s.endswith(")"):
        return False
    depth = 0
    open_p = -1
    for j in range(len(s) - 1, -1, -1):
        if s[j] == ")":
            depth += 1
        elif s[j] == "(":
            depth -= 1
            if depth == 0:
                open_p = j
                break
    if open_p == -1:
        return False
    prefix = s[:open_p].rstrip()
    # 선택적 제네릭 인수 <...>를 뒤에서 건너뛴다.
    if prefix.endswith(">"):
        depth_a = 0
        k = len(prefix) - 1
        while k >= 0:
            if prefix[k] == ">":
                depth_a += 1
            elif prefix[k] == "<":
                depth_a -= 1
                if depth_a == 0:
                    prefix = prefix[:k].rstrip()
                    break
            k -= 1
    # 'new <QualifiedType>' 패턴을 확인한다.
    return bool(re.search(r"\bnew\s+[A-Za-z_][\w$.]*$", prefix))


def _java_brace_frames(source):
    """Java 소스(주석 제거됨)의 모든 { ... } 블록을 [kind, open_pos, close_pos, header, name] 목록으로 분석한다."""
    frames = []
    stack = []
    n = len(source)
    i = 0
    stmt_start = 0
    type_re = re.compile(r"(?<!\.)\b(?:class|interface|enum)\s+(\w+)\b")
    while i < n:
        c = source[i]
        if c in "\"'":
            i = _skip_c_string(source, i)
            continue
        if c == ";":
            stmt_start = i + 1
            i += 1
            continue
        if c == "{":
            header = source[stmt_start:i].strip()
            tm = type_re.search(header)
            if tm and not re.search(r"\bnew\b", header[:tm.start()]):
                kind = "type"
                name = tm[1]
            elif _java_is_anon_class_header(header):
                kind = "anon_type"
                name = None
            else:
                kind = "code"
                name = None
            frame = [kind, i, n, header, name]
            frames.append(frame)
            stack.append(frame)
            stmt_start = i + 1
            i += 1
            continue
        if c == "}":
            if stack:
                stack.pop()[2] = i
            stmt_start = i + 1
            i += 1
            continue
        i += 1
    return frames


JAVA_FIELD_MODS = frozenset({
    "public", "private", "protected", "static", "final", "transient", "volatile",
})


def _java_parse_field_decl(stmt):
    """클래스/익명 클래스 본문의 직접 필드 선언이면 (is_final, is_string, [(name, init_or_None), ...])를 돌려준다."""
    s = stmt.strip()
    if not s:
        return None
    # 선행 애너테이션 제거
    while True:
        am = re.match(r"^@[A-Za-z_][\w$.]*(?:\([^)]*\))?\s*", s)
        if not am:
            break
        s = s[am.end():]
    is_final = False
    while True:
        mm = re.match(r"^([A-Za-z_]\w*)\s+", s)
        if mm and mm[1] in JAVA_FIELD_MODS:
            if mm[1] == "final":
                is_final = True
            s = s[mm.end():]
            continue
        break
    # 메서드·생성자 선언(대입 전 괄호)은 필드가 아니다.
    head_before_eq = s.split("=", 1)[0]
    if "(" in head_before_eq:
        return None
    m = re.match(r"^([A-Za-z_][\w$.]*(?:<[^<>]*>)?(?:\s*\[\s*\])*)\s+(.+)$", s, re.S)
    if not m:
        return None
    type_name = m[1].strip()
    rest = m[2].strip()
    if type_name in JAVA_NON_DECL or type_name in {"class", "interface", "enum", "void"}:
        return None
    decls = []
    for item in _split_top_level(rest, ","):
        dm = re.match(r"^([A-Za-z_]\w*)(?:\s*\[\s*\])*\s*(?:=\s*(.*))?$", item, re.S)
        if not dm or dm[1] in JAVA_NON_DECL:
            return None
        decls.append((dm[1], dm[2].strip() if dm[2] is not None else None))
    if not decls:
        return None
    is_string = type_name in {"String", "java.lang.String"}
    return is_final, is_string, decls


def _java_extract_type_fields(source, frames):
    """각 type/anon_type 프레임별 직접 필드 맵 {frame_idx: (final_string_lits, nonconst_fields)}를 추출한다."""
    type_fields = {}
    for idx, frame in enumerate(frames):
        if frame[0] not in {"type", "anon_type"}:
            continue
        lo, hi = frame[1] + 1, frame[2]
        chars = list(source[lo:hi])
        # 이 타입 프레임 내부의 모든 자식 블록({ ... })을 ';' + 공백으로 마스킹한다.
        for child_idx, cf in enumerate(frames):
            if child_idx == idx:
                continue
            if lo <= cf[1] and cf[2] < hi:
                s = cf[1] - lo
                e = min(hi, cf[2] + 1) - lo
                if s < e:
                    chars[s:e] = [";"] + [" "] * (e - s - 1)
        body = "".join(chars)
        final_lits = {}
        nonconst = set()
        for stmt in _split_top_level(body, ";"):
            parsed = _java_parse_field_decl(stmt)
            if not parsed:
                continue
            is_final, is_string, decls = parsed
            for name, init in decls:
                lit = re.fullmatch(r'"([^"\\]*)"', init) if (is_final and is_string and init is not None) else None
                if lit and name not in nonconst:
                    final_lits[name] = lit[1]
                else:
                    nonconst.add(name)
                    final_lits.pop(name, None)
        type_fields[idx] = (final_lits, nonconst)
    return type_fields


def _java_extract_class_constants(owner, source, frames=None, type_fields=None):
    """클래스 본문의 final String 상수(Outer.KEY, Outer.Inner.KEY)와 비-final 필드 오염(None)을 함께 추출한다."""
    if frames is None:
        frames = _java_brace_frames(source)
    if type_fields is None:
        type_fields = _java_extract_type_fields(source, frames)
    constants = {}
    for idx, frame in enumerate(frames):
        if frame[0] != "type" or not frame[4]:
            continue
        # 이 타입을 감싸는 named type 체인을 바깥쪽부터 모은다.
        chain = [
            f[4]
            for f in frames
            if f[0] == "type" and f[4] and f[1] <= frame[1] and frame[2] <= f[2]
        ]
        qual = ".".join(chain)
        final_lits, nonconst = type_fields.get(idx, ({}, set()))
        for key, value in final_lits.items():
            qkey = qual + "." + key
            if qkey in constants and constants[qkey] != value:
                constants[qkey] = None
            else:
                constants[qkey] = value
            # 최상위 클래스가 파일명(owner)과 일치하는 경우는 qual == owner이므로 이미 등록되었다.
            # 중첩 클래스의 상수를 바깥 클래스(owner.KEY)에 절대 섞지 않는다.
        # 비-final/비-리터럴 필드는 파일 간 constants 조회도 오염(None)시켜 오탐 통과를 막는다.
        for key in nonconst:
            constants[qual + "." + key] = None
    return constants


def _split_top_level(text, sep=",", rust=False):
    parts = []
    buf = []
    depth_p = depth_b = depth_c = depth_a = 0
    track_angles = sep != ";"
    track_braces = sep != ";"
    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if rust:
            skipped = _rust_skip_literal(text, i)
            if skipped is not None:
                buf.append(text[i:skipped])
                i = skipped
                continue
        elif c in "\"'":
            end = _skip_c_string(text, i)
            buf.append(text[i:end])
            i = end
            continue
        if c == "(":
            depth_p += 1
        elif c == ")":
            depth_p = max(0, depth_p - 1)
        elif c == "[":
            depth_b += 1
        elif c == "]":
            depth_b = max(0, depth_b - 1)
        elif track_braces and c == "{":
            depth_c += 1
        elif track_braces and c == "}":
            depth_c = max(0, depth_c - 1)
        elif track_angles and c == "<":
            depth_a += 1
        elif track_angles and c == ">":
            depth_a = max(0, depth_a - 1)
        elif c == sep and depth_p == 0 and depth_b == 0 and depth_c == 0 and depth_a == 0:
            parts.append("".join(buf).strip())
            buf = []
            i += 1
            continue
        buf.append(c)
        i += 1
    tail = "".join(buf).strip()
    if tail:
        parts.append(tail)
    return parts


def _parse_java_params(header):
    """메서드/생성자/catch/for 헤더의 괄호 안 매개변수 이름을 추출한다."""
    close_idx = header.rfind(")")
    if close_idx == -1:
        return set()
    depth = 0
    open_idx = -1
    for j in range(close_idx, -1, -1):
        if header[j] == ")":
            depth += 1
        elif header[j] == "(":
            depth -= 1
            if depth == 0:
                open_idx = j
                break
    if open_idx == -1:
        return set()
    inner = header[open_idx + 1:close_idx].strip()
    if not inner:
        return set()
    names = set()
    for part in _split_top_level(inner, ","):
        # enhanced-for: Type var : expr
        if ":" in part:
            part = part.split(":", 1)[0].strip()
        # classic for: Type var = init; ...
        if ";" in part:
            part = part.split(";", 1)[0].strip()
        if "=" in part:
            part = part.split("=", 1)[0].strip()
        part = re.sub(r"\[\s*\]", "", part).strip()
        m = re.search(r"(\w+)$", part)
        if m and m[1] not in JAVA_NON_DECL:
            # Type var 형태인지 확인(단독 식별자는 호출 인수일 수 있음)
            prefix = part[:m.start()].strip()
            if prefix:
                names.add(m[1])
    return names


def _parse_java_try_resources(header):
    """try (Res1 a = ...; Res2 b = ...) 헤더의 모든 리소스 변수 이름을 추출한다."""
    tm = re.search(r"\btry\s*\(", header)
    if not tm:
        return set()
    open_idx = tm.end() - 1
    depth = 0
    close_idx = -1
    i = open_idx
    n = len(header)
    while i < n:
        c = header[i]
        if c in "\"'":
            i = _skip_c_string(header, i)
            continue
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                close_idx = i
                break
        i += 1
    if close_idx == -1:
        return set()
    inner = header[open_idx + 1:close_idx].strip()
    names = set()
    for part in _split_top_level(inner, ";"):
        parsed = _java_parse_local_decl(part)
        if parsed:
            _, _, decls = parsed
            for name, _ in decls:
                names.add(name)
        else:
            # 'final Type name = expr' 폴백
            lhs = part.split("=", 1)[0].strip()
            lhs = re.sub(r"\[\s*\]", "", lhs).strip()
            m = re.search(r"(\w+)$", lhs)
            if m and m[1] not in JAVA_NON_DECL and lhs[:m.start()].strip():
                names.add(m[1])
    return names


def _java_strip_strings_for_scan(text):
    out = []
    i = 0
    n = len(text)
    while i < n:
        if text[i] in "\"'":
            end = _skip_c_string(text, i)
            out.append(" " * (end - i))
            i = end
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def _java_parse_local_decl(stmt):
    """Java 지역 변수 선언문이면 (is_final, is_string, [(name, init_or_None), ...])를 돌려준다."""
    s = stmt.strip()
    if not s:
        return None
    # 선행 switch case/default 및 라벨 접두 제거
    while True:
        lm = re.match(r"^(?:case\s+[^:]+:|default\s*:|[A-Za-z_]\w*\s*:)\s*", s)
        if not lm:
            break
        s = s[lm.end():]
    # 선행 애너테이션 제거
    s = re.sub(r"^(?:@\w+(?:\([^)]*\))?\s+)+", "", s)
    m = re.match(
        r"^(final\s+)?([A-Za-z_][\w$.]*(?:<[^<>]*>)?(?:\s*\[\s*\])*)\s+(.+)$",
        s,
        re.S,
    )
    if not m:
        return None
    is_final = bool(m[1])
    type_name = m[2].strip()
    rest = m[3].strip()
    if type_name in JAVA_NON_DECL:
        return None
    # 선언이 아닌 식(예: foo bar가 아닌 호출/대입)을 걸러낸다.
    decls = []
    for item in _split_top_level(rest, ","):
        dm = re.match(r"^([A-Za-z_]\w*)(?:\s*\[\s*\])*\s*(?:=\s*(.*))?$", item, re.S)
        if not dm or dm[1] in JAVA_NON_DECL:
            return None
        decls.append((dm[1], dm[2].strip() if dm[2] is not None else None))
    if not decls:
        return None
    is_string = type_name in {"String", "java.lang.String"}
    return is_final, is_string, decls


def _parse_java_lambda_params(prefix):
    """'->'로 끝나는 Java 람다 헤더에서 매개변수 이름 집합을 추출한다(단일·괄호·타입 생략 모두 지원)."""
    s = prefix.rstrip()
    if s.endswith("->"):
        s = s[:-2].rstrip()
    if not s:
        return set()
    names = set()
    if s.endswith(")"):
        depth = 0
        open_idx = -1
        for j in range(len(s) - 1, -1, -1):
            if s[j] == ")":
                depth += 1
            elif s[j] == "(":
                depth -= 1
                if depth == 0:
                    open_idx = j
                    break
        if open_idx == -1:
            return names
        inner = s[open_idx + 1:-1].strip()
        if not inner:
            return names
        for part in _split_top_level(inner, ","):
            p = re.sub(r"^(?:@\w+(?:\([^)]*\))?\s+)+", "", part.strip())
            p = re.sub(r"\[\s*\]", "", p).strip()
            if re.fullmatch(r"[A-Za-z_]\w*", p):
                if p not in JAVA_NON_DECL:
                    names.add(p)
            else:
                m = re.search(r"([A-Za-z_]\w*)$", p)
                if m and m[1] not in JAVA_NON_DECL and p[:m.start()].strip():
                    names.add(m[1])
        return names
    m = re.search(r"([A-Za-z_]\w*)$", s)
    if m and m[1] not in JAVA_NON_DECL:
        names.add(m[1])
    return names


def _java_active_expr_lambda_params(snippet):
    """현재 문장 안에서 pos까지 닫히지 않고 열려 있는 식 본문 람다(KEY -> ... / (String KEY) -> ...)의 매개변수를 추출한다."""
    stmts = _split_top_level(snippet, ";")
    if not stmts:
        return set()
    cur = stmts[-1]
    n = len(cur)
    # 문자열/문자 리터럴 밖의 모든 '->' 위치를 수집한다.
    arrows = []
    i = 0
    while i < n - 1:
        if cur[i] in "\"'":
            i = _skip_c_string(cur, i)
            continue
        if cur[i] == "-" and cur[i + 1] == ">":
            arrows.append(i)
            i += 2
            continue
        i += 1
    names = set()
    for arrow in arrows:
        # arrow 이후 끝(pos)까지 감싸던 괄호가 닫히거나 최상위 ','가 나오지 않으면 현재 람다 본문 안이다.
        depth = 0
        enclosed = True
        j = arrow + 2
        while j < n:
            if cur[j] in "\"'":
                j = _skip_c_string(cur, j)
                continue
            ch = cur[j]
            if ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth < 0:
                    enclosed = False
                    break
            elif ch == "," and depth == 0:
                enclosed = False
                break
            j += 1
        if enclosed:
            names |= _parse_java_lambda_params(cur[:arrow + 2])
    return names


def _java_balanced_parens(text, open_pos):
    """Java text[open_pos] == '('에 대응하는 ')' 인덱스를 문자열/문자 리터럴을 건너뛰어 찾는다."""
    n = len(text)
    i = open_pos + 1
    depth = 1
    while i < n and depth > 0:
        c = text[i]
        if c in "\"'":
            i = _skip_c_string(text, i)
            continue
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


_JAVA_INSTANCEOF_PAT_RE = re.compile(
    r"\binstanceof\s+(?:final\s+)?(?:@[A-Za-z_][\w.]*(?:\([^)]*\))?\s+)*"
    r"[A-Za-z_][\w$.]*(?:\s*<[^>;{}]*>)?(?:\s*\[\s*\])*\s+([A-Za-z_]\w*)\b"
)


def _java_extract_instanceof_patterns(text):
    """Java 16+ 패턴 매칭 instanceof 바인딩 변수(if (x instanceof String KEY))를 수집한다."""
    scan = _java_strip_strings_for_scan(text)
    return {m[1] for m in _JAVA_INSTANCEOF_PAT_RE.finditer(scan) if m[1] not in JAVA_NON_DECL}


def _java_code_group_scope(source, pos, code_frames, frames):
    """동일 타입 경계 안의 연속 code 프레임 목록에 대한 (shadowed, local_finals, reassigned)를 계산한다."""
    shadowed = set()
    local_finals = {}
    reassigned = set()

    if code_frames:
        method_frame = code_frames[0]
        shadowed |= _parse_java_params(method_frame[3])
        # enclosing for/catch/try(...)/블록 람다/instanceof 패턴 헤더의 변수도 가림으로 등록한다.
        for cf in code_frames[1:]:
            hdr = cf[3]
            if re.search(r"\b(?:for|catch)\s*\(", hdr):
                shadowed |= _parse_java_params(hdr)
            if re.search(r"\btry\s*\(", hdr):
                shadowed |= _parse_java_try_resources(hdr)
            if hdr.rstrip().endswith("->"):
                shadowed |= _parse_java_lambda_params(hdr)
            if "instanceof" in hdr:
                shadowed |= _java_extract_instanceof_patterns(hdr)
        method_lo, method_hi = method_frame[1] + 1, method_frame[2]
        active_blocks = [(cf[1] + 1, min(pos, cf[2])) for cf in code_frames]
        inner_closed = [
            (f[1], f[2])
            for f in frames
            if method_lo <= f[1] and f[2] <= method_hi and not (f[1] < pos < f[2])
        ]
    else:
        method_lo, method_hi = 0, len(source)
        active_blocks = [(0, pos)]
        inner_closed = []

    def masked_range(lo, hi):
        # 현재 열린 블록 안의 닫힌 하위 블록을 ';' + 공백으로 마스킹해 뒤이은 선언문이 앞선 제어문 헤더와 합쳐지지 않게 한다.
        chars = list(source[lo:hi])
        for b_lo, b_hi in inner_closed:
            s = max(lo, b_lo) - lo
            e = min(hi, b_hi + 1) - lo
            if s < e:
                chars[s:e] = [";"] + [" "] * (e - s - 1)
        return "".join(chars)

    # 1) 현재 열린 블록들에서 pos 이전의 지역 변수 선언·패턴 바인딩·활성 식 람다 매개변수를 수집한다.
    for lo, hi in active_blocks:
        snippet = masked_range(lo, hi)
        shadowed |= _java_active_expr_lambda_params(snippet)
        if "instanceof" in snippet:
            shadowed |= _java_extract_instanceof_patterns(snippet)
        # 중괄호 없는 단일 문장 for (...) 헤더(내부 함수 호출 괄호 포함: for (String KEY : keys()))의 가림을 수집한다.
        for fm in re.finditer(r"\bfor\s*\(", snippet):
            open_p = fm.end() - 1
            close_p = _java_balanced_parens(snippet, open_p)
            if close_p != -1 and not re.search(r"[;{]", snippet[close_p + 1:]):
                shadowed |= _parse_java_params(f"for({snippet[open_p + 1:close_p]})")
        for stmt in _split_top_level(snippet, ";"):
            parsed = _java_parse_local_decl(stmt)
            if not parsed:
                continue
            is_final, is_string, decls = parsed
            for name, init in decls:
                lit = re.fullmatch(r'"([^"\\]*)"', init) if (is_final and is_string and init is not None) else None
                if lit and name not in shadowed:
                    local_finals[name] = lit[1]
                else:
                    shadowed.add(name)
                    local_finals.pop(name, None)

    # 2) 메서드 전체 범위(루프 후방 재대입 포함)에서 재대입을 탐지한다.
    method_body = source[method_lo:method_hi]
    for stmt in _split_top_level(method_body, ";"):
        for sub in re.split(r"[{}]", stmt):
            parsed = _java_parse_local_decl(sub)
            if parsed is not None:
                _, _, decls = parsed
                for _name, init in decls:
                    if init:
                        scan_init = _java_strip_strings_for_scan(init)
                        for am in re.finditer(r"(?<![.\w])([A-Za-z_]\w*)\s*(?:[+\-*/%&|^]|<<|>>|>>>)?=(?!=)", scan_init):
                            reassigned.add(am[1])
                continue
            scan_sub = _java_strip_strings_for_scan(sub)
            for am in re.finditer(r"(?:this\.|(?<![.\w]))([A-Za-z_]\w*)\s*(?:[+\-*/%&|^]|<<|>>|>>>)?=(?!=)", scan_sub):
                reassigned.add(am[1])

    for name in reassigned:
        local_finals.pop(name, None)
    return shadowed, local_finals, reassigned


def _java_lexical_chain(source, pos, frames):
    """pos를 감싸는 타입·메서드 스코프 체인을 안쪽에서 바깥쪽 순으로 반환한다."""
    enclosing = [(idx, f) for idx, f in enumerate(frames) if f[1] < pos < f[2]]
    if not enclosing:
        # 메서드/클래스 래퍼가 없는 단위 테스트 스니펫
        return [("code", _java_code_group_scope(source, pos, [], frames))]
    # type / anon_type 경계로 code 프레임 묶음을 나눈다(바깥쪽 -> 안쪽).
    layers = []
    cur_codes = []
    for idx, f in enclosing:
        if f[0] in {"type", "anon_type"}:
            if cur_codes:
                layers.append(("code", _java_code_group_scope(source, pos, cur_codes, frames)))
                cur_codes = []
            layers.append(("type", idx, f))
        else:
            cur_codes.append(f)
    if cur_codes:
        layers.append(("code", _java_code_group_scope(source, pos, cur_codes, frames)))
    layers.reverse()  # 안쪽 -> 바깥쪽
    return layers


_JAVA_KNOWN_SUPER_FIELDS = {
    "Object": frozenset(),
    "java.lang.Object": frozenset(),
    "Runnable": frozenset(),
    "java.lang.Runnable": frozenset(),
    "Thread": frozenset({"MIN_PRIORITY", "NORM_PRIORITY", "MAX_PRIORITY"}),
    "java.lang.Thread": frozenset({"MIN_PRIORITY", "NORM_PRIORITY", "MAX_PRIORITY"}),
    "TimerTask": frozenset(),
    "java.util.TimerTask": frozenset(),
    "Callable": frozenset(),
    "java.util.concurrent.Callable": frozenset(),
    "Serializable": frozenset(),
    "java.io.Serializable": frozenset(),
    "Closeable": frozenset(),
    "java.io.Closeable": frozenset(),
    "AutoCloseable": frozenset(),
    "java.lang.AutoCloseable": frozenset(),
    "Comparable": frozenset(),
    "java.lang.Comparable": frozenset(),
    "Comparator": frozenset(),
    "java.util.Comparator": frozenset(),
}


def _java_strip_generics(text):
    """중첩된 제네릭 인수(<...>)를 균형 있게 제거한다."""
    out = []
    depth = 0
    for ch in text:
        if ch == "<":
            depth += 1
        elif ch == ">":
            if depth > 0:
                depth -= 1
        elif depth == 0:
            out.append(ch)
    return "".join(out)


def _java_extract_supertypes(frame):
    """type / anon_type 프레임 헤더에서 직접 상위 타입(extends/implements 또는 new Super(...)) 목록을 추출한다."""
    kind, _, _, header, _ = frame
    if kind == "type":
        stripped = _java_strip_generics(header)
        m = re.search(r"(?<!\.)\b(?:class|interface|enum)\s+\w+\b", stripped)
        if not m:
            return []
        tail = stripped[m.end():]
        supers = []
        for clause in (
            re.search(r"\bextends\s+([^;{]+?)(?=\bimplements\b|$)", tail),
            re.search(r"\bimplements\s+([^;{]+)$", tail),
        ):
            if not clause:
                continue
            for item in clause[1].split(","):
                name = item.strip()
                if re.fullmatch(r"[A-Za-z_][\w$.]*", name):
                    supers.append(name)
        return supers
    if kind == "anon_type":
        s = header.rstrip()
        if not s.endswith(")"):
            return []
        depth = 0
        open_p = -1
        for j in range(len(s) - 1, -1, -1):
            if s[j] == ")":
                depth += 1
            elif s[j] == "(":
                depth -= 1
                if depth == 0:
                    open_p = j
                    break
        if open_p == -1:
            return []
        prefix = s[:open_p].rstrip()
        if prefix.endswith(">"):
            depth_a = 0
            k = len(prefix) - 1
            while k >= 0:
                if prefix[k] == ">":
                    depth_a += 1
                elif prefix[k] == "<":
                    depth_a -= 1
                    if depth_a == 0:
                        prefix = prefix[:k].rstrip()
                        break
                k -= 1
        m = re.search(r"\bnew\s+([A-Za-z_][\w$.]*)$", prefix)
        return [m[1]] if m else []
    return []


def _java_register_types(frames, type_fields, registry):
    """단일 Java 파일의 모든 명명 타입을 (final_lits, nonconst, supertypes, chain)으로 registry에 누적한다."""
    for idx, frame in enumerate(frames):
        if frame[0] != "type" or not frame[4]:
            continue
        chain = [
            f[4]
            for f in frames
            if f[0] == "type" and f[4] and f[1] <= frame[1] and frame[2] <= f[2]
        ]
        qual = ".".join(chain)
        flits, nconst = type_fields.get(idx, ({}, set()))
        supers = _java_extract_supertypes(frame)
        registry.setdefault(qual, []).append((flits, nconst, supers, chain))


def _java_resolve_inherited_field(tframe, token, frames, type_registry):
    """tframe의 상위 타입 체인에서 token 상속 여부를 검사한다(미지 상위 타입은 fail-closed)."""
    supers = _java_extract_supertypes(tframe)
    if not supers:
        return "none", None
    enclosing_chain = [
        f[4]
        for f in frames
        if f[0] == "type" and f[4] and f[1] <= tframe[1] and tframe[2] <= f[2]
    ]
    queue = [(sn, enclosing_chain) for sn in supers]
    visited = set()
    found_vals = set()
    while queue:
        sn, lchain = queue.pop(0)
        matched_key = None
        for k in range(len(lchain), -1, -1):
            cand = ".".join(lchain[:k] + [sn])
            if cand in type_registry:
                matched_key = cand
                break
        if matched_key is None:
            if sn in _JAVA_KNOWN_SUPER_FIELDS:
                if token in _JAVA_KNOWN_SUPER_FIELDS[sn]:
                    return "nonconst", sn
                continue
            return "unknown", sn
        if matched_key in visited:
            continue
        visited.add(matched_key)
        for flits, nconst, esupers, echain in type_registry[matched_key]:
            if token in nconst:
                return "nonconst", matched_key
            if token in flits:
                found_vals.add(flits[token])
            else:
                for esn in esupers:
                    queue.append((esn, echain))
    if len(found_vals) == 1:
        return "const", next(iter(found_vals))
    if len(found_vals) > 1:
        return "conflict", None
    return "none", None


def _resolve_java_expr(expr, owner, pos, source, constants, frames, type_fields=None, type_registry=None):
    """Java 문자열 결합식을 어휘적·상속 스코프(안쪽->상위 타입->바깥쪽)로 해석해 가능한 모든 후보 문자열 목록을 돌려준다."""
    lineno = source.count("\n", 0, pos) + 1
    if type_fields is None:
        type_fields = _java_extract_type_fields(source, frames)
    if type_registry is None:
        type_registry = {}
        _java_register_types(frames, type_fields, type_registry)
    layers = _java_lexical_chain(source, pos, frames)
    has_type_layer = any(layer[0] == "type" for layer in layers)
    all_reassigned = set()
    for layer in layers:
        if layer[0] == "code":
            all_reassigned |= layer[1][2]

    def resolve_unqualified(token):
        for layer in layers:
            if layer[0] == "code":
                shadowed, local_finals, reassigned = layer[1]
                if token in shadowed:
                    raise ValueError(f"{lineno}: 가려진 Java 변수 {token} ({expr})")
                if token in local_finals:
                    if token in reassigned:
                        raise ValueError(f"{lineno}: 재대입된 Java 변수 {token} ({expr})")
                    return local_finals[token]
            else:
                _, tidx, tframe = layer
                final_lits, nonconst = type_fields.get(tidx, ({}, set()))
                if token in nonconst:
                    raise ValueError(f"{lineno}: 가변/비상수 Java 필드 {token} ({expr})")
                if token in final_lits:
                    if token in all_reassigned:
                        raise ValueError(f"{lineno}: 재대입된 Java 필드 {token} ({expr})")
                    return final_lits[token]
                # JLS §6.4.1 / §6.5.6.1: 바깥 어휘 클래스보다 현재 타입의 상속 필드가 우선한다.
                inh_status, inh_val = _java_resolve_inherited_field(tframe, token, frames, type_registry)
                if inh_status == "const":
                    if token in all_reassigned:
                        raise ValueError(f"{lineno}: 재대입된 Java 필드 {token} ({expr})")
                    return inh_val
                if inh_status == "nonconst":
                    raise ValueError(f"{lineno}: 상위 타입 {inh_val}의 가변/비상수 Java 필드 {token} ({expr})")
                if inh_status == "conflict":
                    raise ValueError(f"{lineno}: 다중 상위 타입에서 충돌하는 Java 필드 {token} ({expr})")
                if inh_status == "unknown":
                    raise ValueError(f"{lineno}: 알 수 없는 상위 타입 {inh_val}의 상속 가림 가능성: {token} ({expr})")
        if not has_type_layer:
            if token in all_reassigned:
                raise ValueError(f"{lineno}: 재대입된 Java 변수 {token} ({expr})")
            key = owner + "." + token
            if key in constants and constants[key] is not None:
                return constants[key]
        raise ValueError(f"{lineno}: 분석되지 않은 쓰기 이름 {expr}")

    def resolve_qualified(token):
        # this.FIELD -> 가장 안쪽 type / anon_type 프레임
        if token.startswith("this."):
            field = token[5:]
            if field in all_reassigned:
                raise ValueError(f"{lineno}: 재대입된 필드 {token} ({expr})")
            for layer in layers:
                if layer[0] == "type":
                    _, tidx, _ = layer
                    final_lits, nonconst = type_fields.get(tidx, ({}, set()))
                    if field in nonconst:
                        raise ValueError(f"{lineno}: 가변/비상수 필드 {token} ({expr})")
                    if field in final_lits:
                        return final_lits[field]
                    raise ValueError(f"{lineno}: 분석되지 않은 쓰기 이름 {expr}")
            key = owner + "." + field
            if key in constants and constants[key] is not None:
                return constants[key]
            raise ValueError(f"{lineno}: 분석되지 않은 쓰기 이름 {expr}")

        # Outer.this.FIELD
        outer_this = re.fullmatch(r"([A-Za-z_]\w*)\.this\.([A-Za-z_]\w*)", token)
        if outer_this:
            cls_name, field = outer_this[1], outer_this[2]
            if field in all_reassigned:
                raise ValueError(f"{lineno}: 재대입된 필드 {token} ({expr})")
            for layer in layers:
                if layer[0] == "type" and layer[2][4] == cls_name:
                    final_lits, nonconst = type_fields.get(layer[1], ({}, set()))
                    if field in nonconst:
                        raise ValueError(f"{lineno}: 가변/비상수 필드 {token} ({expr})")
                    if field in final_lits:
                        return final_lits[field]
                    break
            raise ValueError(f"{lineno}: 분석되지 않은 쓰기 이름 {expr}")

        # 동일 파일의 타입(중첩 클래스 포함)을 우선 조회하되, 수신자(Helper) 가림을 먼저 확인한다.
        parts_q = token.split(".")
        if len(parts_q) >= 2:
            root_ident = parts_q[0]
            for layer in layers:
                if layer[0] == "code":
                    l_shadowed, l_finals, _l_reassigned = layer[1]
                    if root_ident in l_shadowed or root_ident in l_finals:
                        raise ValueError(f"{lineno}: 지역/매개변수로 가려진 Java 수신자 {root_ident} ({expr})")
                else:
                    _, tidx, _tframe = layer
                    f_lits, f_nonconst = type_fields.get(tidx, ({}, set()))
                    if root_ident in f_lits or root_ident in f_nonconst:
                        raise ValueError(f"{lineno}: 필드로 가려진 Java 수신자 {root_ident} ({expr})")
            field = parts_q[-1]
            target_chain = parts_q[:-1]
            matches = []
            for tidx, tf in enumerate(frames):
                if tf[0] != "type" or tf[4] != target_chain[-1]:
                    continue
                chain = [
                    f[4]
                    for f in frames
                    if f[0] == "type" and f[4] and f[1] <= tf[1] and tf[2] <= f[2]
                ]
                if chain == target_chain or (len(target_chain) == 1 and chain[-1] == target_chain[0]):
                    matches.append(tidx)
            if len(matches) == 1:
                final_lits, nonconst = type_fields.get(matches[0], ({}, set()))
                if field in nonconst:
                    raise ValueError(f"{lineno}: 가변/비상수 필드 {token} ({expr})")
                if field in final_lits:
                    return final_lits[field]
                raise ValueError(f"{lineno}: 분석되지 않은 쓰기 이름 {expr}")

        if token in constants and constants[token] is not None:
            return constants[token]
        raise ValueError(f"{lineno}: 분석되지 않은 쓰기 이름 {expr}")

    parts = []
    for token in re.split(r"\s*\+\s*", expr.strip()):
        token = token.strip()
        literal = re.fullmatch(r'b?"([^"\\]*)"', token)
        if literal:
            parts.append([literal[1]])
        elif token == "source" and owner == "DanpungStandard" and expr.startswith("PUBLISH_PREFIX"):
            method = re.search(r"static String processSource\(\) \{(.*?)\n    }", source, re.S)
            returns = re.findall(r'\breturn ([^;]*);', method[1]) if method else []
            variants = [v[1:-1] for v in returns if re.fullmatch('"[^"]*"', v)]
            if not variants or set(returns) - {'"' + v + '"' for v in variants} != {"null"}:
                raise ValueError("processSource 쓰기 접미사를 결정할 수 없음")
            parts.append(variants)
        elif "." not in token:
            if not re.fullmatch(r"[A-Za-z_]\w*", token):
                raise ValueError(f"{lineno}: 분석되지 않은 쓰기 이름 {expr}")
            parts.append([resolve_unqualified(token)])
        else:
            parts.append([resolve_qualified(token)])
    return ["".join(combo) for combo in itertools.product(*parts)]


def _unescape_string_literal(raw, lang):
    """Java/C/C++/Rust 비-raw 문자열의 이스케이프(\\t/\\n/\\r/\\f/\\v/8진/\\x../\\u..../\\u{..})를 단일 패스로 디코딩한다."""
    if "\\" not in raw:
        return raw
    out = []
    i = 0
    n = len(raw)
    simple = {
        "n": "\n",
        "r": "\r",
        "t": "\t",
        "f": "\f",
        "v": "\v",
        "b": "\b",
        "a": "\a",
        "\\": "\\",
        '"': '"',
        "'": "'",
        "?": "?",
    }
    while i < n:
        c = raw[i]
        if c != "\\" or i + 1 >= n:
            out.append(c)
            i += 1
            continue
        nxt = raw[i + 1]
        if lang == "rust" and nxt in "\r\n":
            j = i + 2
            if nxt == "\r" and j < n and raw[j] == "\n":
                j += 1
            while j < n and raw[j] in " \t":
                j += 1
            i = j
            continue
        if nxt == "0" and lang == "rust":
            out.append("\0")
            i += 2
            continue
        if nxt in simple and not (lang == "rust" and nxt in {"f", "v", "b", "a", "?"}):
            out.append(simple[nxt])
            i += 2
            continue
        if nxt == "x" and lang in {"c", "rust"}:
            m = re.match(r"[0-9a-fA-F]{2}" if lang == "rust" else r"[0-9a-fA-F]{1,2}", raw[i + 2:])
            if m:
                out.append(chr(int(m[0], 16)))
                i += 2 + len(m[0])
                continue
        if nxt == "u":
            if lang == "rust":
                m = re.match(r"\{([0-9a-fA-F_]{1,6})\}", raw[i + 2:])
                if m:
                    hx = m[1].replace("_", "")
                    cp = int(hx, 16) if hx else 0xFFFD
                    out.append(chr(cp) if 0 <= cp <= 0x10FFFF else "\ufffd")
                    i += 2 + len(m[0])
                    continue
            else:
                m = re.match(r"u*([0-9a-fA-F]{4})" if lang == "java" else r"([0-9a-fA-F]{4})", raw[i + 2:])
                if m:
                    out.append(chr(int(m[1], 16)))
                    i += 2 + len(m[0])
                    continue
        if nxt == "U" and lang == "c":
            m = re.match(r"([0-9a-fA-F]{8})", raw[i + 2:])
            if m:
                cp = int(m[1], 16)
                out.append(chr(cp) if 0 <= cp <= 0x10FFFF else "\ufffd")
                i += 2 + len(m[0])
                continue
        if nxt in "01234567" and lang in {"java", "c"}:
            if lang == "java":
                m = re.match(r"[0-3][0-7]{0,2}|[4-7][0-7]?", raw[i + 1:])
            else:
                m = re.match(r"[0-7]{1,3}", raw[i + 1:])
            if m:
                out.append(chr(int(m[0], 8) & 0xFF))
                i += 1 + len(m[0])
                continue
        out.append(nxt)
        i += 2
    return "".join(out)


def _extract_java_concat_after_plus(source, plus_pos, skip_leading_ws=False):
    """'+' 직후부터 공백 리터럴 또는 식 구분자 전까지의 Java 결합식 조각을 추출한다."""
    i = plus_pos
    n = len(source)
    depth = 0
    buf = []
    seen_non_ws = not skip_leading_ws
    while i < n:
        c = source[i]
        if c == '"':
            end = _skip_c_string(source, i)
            lit = _unescape_string_literal(source[i + 1:end - 1], "java")
            if not seen_non_ws:
                stripped = lit.lstrip()
                if not stripped:
                    i = end
                    after_ws_plus = re.match(r"\s*\+\s*", source[i:])
                    if after_ws_plus:
                        i += after_ws_plus.end()
                        continue
                    break
                lit = stripped
                seen_non_ws = True
            # 공백/구분자가 나오면 setprop 첫 번째 인수(속성 이름) 끝이다.
            m = re.search(r"[\s;&|)'\"]", lit)
            if m:
                prefix = lit[:m.start()]
                if prefix:
                    buf.append(f'"{prefix}"')
                break
            buf.append(f'"{lit}"')
            i = end
            continue
        if c == "(":
            depth += 1
        elif c == ")":
            if depth == 0:
                break
            depth -= 1
        elif c in ",;}" and depth == 0:
            break
        if not c.isspace():
            seen_non_ws = True
        buf.append(c)
        i += 1
    expr = "".join(buf).strip()
    return re.sub(r"\s*\+\s*$", "", expr).strip()


_JAVA_LIST_READONLY_METHODS = frozenset({
    "size", "isEmpty", "get", "contains", "indexOf", "lastIndexOf",
    "toArray", "toString", "hashCode", "equals",
})
_JAVA_LIST_HANDLED_METHODS = frozenset({"add", "set", "addAll", "remove", "clear"})


def _java_is_switch_block(header_prefix):
    """'{' 직전의 구문이 'switch (...)'인지 괄호 균형을 존중해 판별한다."""
    s = header_prefix.rstrip()
    if not s.endswith(")"):
        return False
    depth = 0
    open_p = -1
    for j in range(len(s) - 1, -1, -1):
        if s[j] == ")":
            depth += 1
        elif s[j] == "(":
            depth -= 1
            if depth == 0:
                open_p = j
                break
    if open_p == -1:
        return False
    return bool(re.search(r"\bswitch$", s[:open_p].rstrip()))


def _java_classify_block_header(header_prefix):
    """'{' 직전의 Java 블록 헤더를 'switch'|'plain_block'|'if'|'else_if'|'else'|'block'으로 분류한다."""
    s = header_prefix.strip()
    if not s:
        return "plain_block"
    if _java_is_switch_block(s):
        return "switch"
    if re.search(r"\belse$", s):
        return "else"
    if s.endswith(")"):
        depth = 0
        open_p = -1
        for j in range(len(s) - 1, -1, -1):
            if s[j] == ")":
                depth += 1
            elif s[j] == "(":
                depth -= 1
                if depth == 0:
                    open_p = j
                    break
        if open_p != -1:
            before_p = s[:open_p].rstrip()
            if re.search(r"\belse\s+if$", before_p):
                return "else_if"
            if re.search(r"\bif$", before_p):
                return "if"
    return "block"


def _java_collect_list_add_first_args(source, start_pos, end_pos, var_name, method_lo=None, add_start=None):
    """cmd.add("setprop"); 전후의 분기(if/else if/else/switch)·인덱스 변이·헬퍼 탈출(push(cmd, ...))·별칭/재대입을 모두 검사한다."""
    candidates = []
    # 각 프레임:
    # [0] kind, [1] base_had, [2] cur_had, [3] saw_default, [4] all_arms_added,
    # [5] in_arm, [6] arm_has_stmt, [7] if_chain_all_added, [8] mutated_remove,
    # [9] if_chain_entry_had, [10] cleared_prog
    block_stack = [["block", False, False, False, True, False, False, None, False, None, False]]
    pat = re.compile(rf"(?<![\w.]){re.escape(var_name)}\s*\.\s*(add|set|addAll|remove|clear)\s*\(")
    collections_addall = re.compile(rf"\bCollections\s*\.\s*addAll\s*\(\s*{re.escape(var_name)}\b")
    var_ref_re = re.compile(rf"(?<![\w.]){re.escape(var_name)}(?!\w)")
    switch_lbl_re = re.compile(r"\b(?:case\b[^:;{}]*|default)\s*(?::|->)")

    # cmd.add("setprop") 이전의 같은 메서드 내 별칭/헬퍼 탈출(List alias = cmd; register(cmd);)을 검사한다.
    if method_lo is not None and add_start is not None and method_lo < add_start:
        k = method_lo
        while k < add_start:
            ch = source[k]
            if ch in "\"'":
                k = _skip_c_string(source, k)
                continue
            rm = var_ref_re.match(source, k, add_start)
            if rm:
                after_ref = source[rm.end():add_start]
                before_ref = source[max(method_lo, k - 64):k]
                dm = re.match(r"\s*\.\s*([A-Za-z_]\w*)\s*\(", after_ref)
                if dm:
                    if dm[1] not in (_JAVA_LIST_HANDLED_METHODS | _JAVA_LIST_READONLY_METHODS):
                        candidates.append(("<escaped>", k))
                    k = rm.end()
                    continue
                if re.match(r"\s*\(", after_ref):
                    k = rm.end()
                    continue
                is_fresh_decl = bool(
                    re.match(r"\s*=\s*new\b", after_ref)
                    or (re.match(r"\s*;", after_ref) and re.search(r"(?:[A-Za-z_]\w*(?:<[^>]*>)?|\])\s+$", before_ref))
                )
                is_null_chk = bool(
                    re.match(r"\s*[!=]=\s*null\b", after_ref)
                    or re.search(r"\bnull\s*[!=]=\s*$", before_ref)
                )
                if not is_fresh_decl and not is_null_chk:
                    candidates.append(("<escaped>", k))
                k = rm.end()
                continue
            k += 1

    stmt_start = start_pos
    paren_depth = 0
    i = start_pos
    while i < end_pos:
        c = source[i]
        if c in "\"'":
            i = _skip_c_string(source, i)
            continue
        if c == "(":
            paren_depth += 1
            i += 1
            continue
        if c == ")":
            paren_depth = max(0, paren_depth - 1)
            i += 1
            continue
        if c == ";" and paren_depth == 0:
            if block_stack[-1][0] == "switch" and block_stack[-1][5]:
                block_stack[-1][6] = True
            block_stack[-1][7] = None
            block_stack[-1][9] = None
            stmt_start = i + 1
            i += 1
            continue
        if c == "{":
            hdr_prefix = source[stmt_start:i]
            bkind = _java_classify_block_header(hdr_prefix)
            parent = block_stack[-1]
            if bkind in {"else_if", "else"} and parent[9] is not None:
                entry_had = parent[9]
            else:
                entry_had = parent[2]
                parent[7] = None
                parent[9] = None
            if parent[0] == "switch" and parent[5] and bkind != "switch":
                parent[6] = True
            block_stack.append([bkind, entry_had, entry_had, False, True, False, False, None, False, None, parent[10]])
            stmt_start = i + 1
            i += 1
            continue
        if c == "}":
            if len(block_stack) > 1:
                closed = block_stack.pop()
                parent = block_stack[-1]
                ckind, closed_had, closed_mutated = closed[0], closed[2], closed[8]
                if ckind == "switch":
                    # switch 블록은 default: 포함 모든 분기가 argv[1]을 추가했을 때만 부모로 승격한다.
                    saw_default, all_arms_added, in_arm = closed[3], closed[4], closed[5]
                    if in_arm:
                        all_arms_added = all_arms_added and closed_had
                    if closed_mutated:
                        parent[8] = True
                    if saw_default and all_arms_added and in_arm:
                        parent[2] = True
                        parent[10] = False
                    elif closed_mutated:
                        parent[2] = False
                        if closed[10]:
                            parent[10] = True
                    parent[7] = None
                    parent[9] = None
                elif ckind == "plain_block":
                    if closed_mutated:
                        parent[8] = True
                    if closed_had:
                        parent[2] = True
                        parent[10] = False
                    elif closed_mutated:
                        parent[2] = False
                        if closed[10]:
                            parent[10] = True
                    parent[7] = None
                    parent[9] = None
                elif ckind == "if":
                    parent[7] = closed_had
                    parent[9] = closed[1]
                    if closed_mutated:
                        parent[8] = True
                        if not closed_had:
                            parent[2] = False
                            if closed[10]:
                                parent[10] = True
                elif ckind == "else_if":
                    parent[7] = bool(parent[7] and closed_had)
                    if closed_mutated:
                        parent[8] = True
                        if not closed_had:
                            parent[2] = False
                            if closed[10]:
                                parent[10] = True
                elif ckind == "else":
                    if closed_mutated:
                        parent[8] = True
                    if parent[7] is True and closed_had:
                        parent[2] = True
                        parent[10] = False
                    elif closed_mutated and not closed_had:
                        parent[2] = False
                        if closed[10]:
                            parent[10] = True
                    parent[7] = None
                    parent[9] = None
                else:
                    if closed_mutated:
                        parent[8] = True
                        if not closed_had:
                            parent[2] = False
                            if closed[10]:
                                parent[10] = True
                    parent[7] = None
                    parent[9] = None
            stmt_start = i + 1
            i += 1
            continue
        if paren_depth == 0 and block_stack[-1][0] == "switch":
            sm = switch_lbl_re.match(source, i, end_pos)
            if sm:
                frame = block_stack[-1]
                # 이전 분기에 실제 문장이 있었다면 그 분기의 argv[1] 완료 여부를 누적하고 새 분기 상태를 초기화한다.
                if frame[5] and frame[6]:
                    frame[4] = frame[4] and frame[2]
                frame[2] = frame[1]  # base_had로 리셋
                frame[10] = False
                if sm[0].lstrip().startswith("default"):
                    frame[3] = True
                frame[5] = True
                # 화살표 switch 규칙('->')은 빈 '{}'라도 다음 분기로 fall-through하지 않는다.
                frame[6] = sm[0].rstrip().endswith("->")
                frame[7] = None
                frame[9] = None
                stmt_start = sm.end()
                i = sm.end()
                continue
        cm = collections_addall.match(source, i, end_pos)
        if cm:
            candidates.append(("<dynamic_addAll>", cm.start()))
            i = cm.end()
            continue
        m = pat.match(source, i, end_pos)
        if m:
            method = m[1]
            open_p = m.end() - 1
            close_p = _java_balanced_parens(source, open_p)
            if close_p != -1 and close_p <= end_pos:
                inner = source[open_p + 1:close_p].strip()
                args = _split_top_level(inner, ",") if inner else []
                # 인수 안에서 var_name이 헬퍼로 재탈출하는 경우(cmd.add(evil(cmd)))도 차단한다.
                if any(var_ref_re.search(_java_strip_strings_for_scan(a)) for a in args):
                    candidates.append(("<escaped>", open_p + 1))
                stmt_prefix = source[stmt_start:i]
                is_unbraced_branch = bool(re.search(r"(?:\b(?:if|else|while|for|do)\b|\?)", stmt_prefix))
                if block_stack[-1][0] == "switch" and block_stack[-1][5]:
                    block_stack[-1][6] = True
                if method == "add":
                    if len(args) == 1:
                        if block_stack[-1][10]:
                            # clear() 직후 첫 번째 add도 동적·비정상 인수를 검사하되 argv[1] 완료(cur_had=True)는 보류한다.
                            candidates.append((args[0], open_p + 1))
                            if not is_unbraced_branch:
                                block_stack[-1][10] = False
                        elif not block_stack[-1][2]:
                            candidates.append((args[0], open_p + 1))
                            if not is_unbraced_branch:
                                block_stack[-1][2] = True
                    elif len(args) >= 2:
                        # cmd.add(idx, val): idx가 정적 >= 2가 아니면 argv[1]을 삽입/치환할 수 있다.
                        idx_expr = args[0].strip()
                        if not (re.fullmatch(r"\d+", idx_expr) and int(idx_expr) >= 2):
                            candidates.append((args[1], open_p + 1))
                elif method == "set":
                    if len(args) >= 2:
                        idx_expr = args[0].strip()
                        if not (re.fullmatch(r"\d+", idx_expr) and int(idx_expr) >= 2):
                            candidates.append((args[1], open_p + 1))
                            block_stack[-1][2] = False
                            block_stack[-1][8] = True
                    else:
                        candidates.append(("<dynamic_set>", open_p + 1))
                        block_stack[-1][2] = False
                        block_stack[-1][8] = True
                elif method == "addAll":
                    candidates.append(("<dynamic_addAll>", open_p + 1))
                elif method in {"remove", "clear"}:
                    block_stack[-1][2] = False
                    block_stack[-1][8] = True
                    if method == "clear":
                        block_stack[-1][10] = True
                i = close_p + 1
                continue
        rm = var_ref_re.match(source, i, end_pos)
        if rm:
            after_ref = source[rm.end():end_pos]
            before_ref = source[max(start_pos, i - 64):i]
            dm = re.match(r"\s*\.\s*([A-Za-z_]\w*)\s*\(", after_ref)
            if dm:
                if dm[1] not in _JAVA_LIST_READONLY_METHODS:
                    candidates.append(("<escaped>", i))
                i = rm.end()
                continue
            if re.match(r"\s*\(", after_ref):
                i = rm.end()
                continue
            is_pb_ctor = bool(
                re.search(r"\bnew\s+(?:java\.lang\.)?ProcessBuilder\s*\(\s*$", before_ref)
                and re.match(r"\s*\)", after_ref)
            )
            is_null_chk = bool(
                re.match(r"\s*[!=]=\s*null\b", after_ref)
                or re.search(r"\bnull\s*[!=]=\s*$", before_ref)
            )
            if not is_pb_ctor and not is_null_chk:
                candidates.append(("<escaped>", i))
            i = rm.end()
            continue
        i += 1
    return candidates


def _iter_string_literals(path, source):
    """언어별 문자열 리터럴(Rust raw/이스케이프, C/C++ raw/인접 결합/이스케이프, Java 이스케이프, Python AST)을 산출한다."""
    suffix = path.suffix
    if suffix == ".py":
        tree = ast.parse(source)
        child_add_ops = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
                if isinstance(node.left, ast.BinOp) and isinstance(node.left.op, ast.Add):
                    child_add_ops.add(id(node.left))
                if isinstance(node.right, ast.BinOp) and isinstance(node.right.op, ast.Add):
                    child_add_ops.add(id(node.right))

        def _fold_joined(jnode):
            parts = []
            for v in jnode.values:
                if isinstance(v, ast.Constant) and isinstance(v.value, str):
                    parts.append(v.value)
                else:
                    parts.append("{__dyn__}")
            return "".join(parts)

        def _collect_add_chain(node, parts, absorbed):
            if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
                left_has = _collect_add_chain(node.left, parts, absorbed)
                right_has = _collect_add_chain(node.right, parts, absorbed)
                return left_has or right_has
            if isinstance(node, ast.Constant) and isinstance(node.value, (str, bytes)):
                val = node.value.decode("utf-8", "replace") if isinstance(node.value, bytes) else node.value
                parts.append(val)
                absorbed.append(id(node))
                return True
            if isinstance(node, ast.JoinedStr):
                parts.append(_fold_joined(node))
                absorbed.append(id(node))
                for v in node.values:
                    if isinstance(v, ast.Constant):
                        absorbed.append(id(v))
                return True
            parts.append("{__dyn__}")
            return False

        in_folded = set()
        folded_adds = []
        for node in ast.walk(tree):
            if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add) and id(node) not in child_add_ops:
                parts = []
                absorbed = []
                if _collect_add_chain(node, parts, absorbed):
                    in_folded.update(absorbed)
                    folded_adds.append((node.lineno, "".join(parts)))
        for node in ast.walk(tree):
            if isinstance(node, ast.JoinedStr):
                for v in node.values:
                    if isinstance(v, ast.Constant):
                        in_folded.add(id(v))
        for lineno, text in folded_adds:
            yield (-1, -1, lineno, text)
        for node in ast.walk(tree):
            if isinstance(node, ast.JoinedStr) and id(node) not in in_folded:
                yield (-1, -1, node.lineno, _fold_joined(node))
            elif isinstance(node, ast.Constant) and isinstance(node.value, (str, bytes)) and id(node) not in in_folded:
                val = node.value.decode("utf-8", "replace") if isinstance(node.value, bytes) else node.value
                yield (-1, -1, node.lineno, val)
        return

    if suffix == ".rs":
        rs_str_re = re.compile(r'b?r(#*)"([\s\S]*?)"\1|b?"((?:\\.|[^"\\])*)"')
        for m in rs_str_re.finditer(source):
            if m[2] is not None:
                text = m[2]
            else:
                text = _unescape_string_literal(m[3], "rust")
            yield (m.start(), m.end(), source.count("\n", 0, m.start()) + 1, text)
        return

    if suffix in {".c", ".h", ".cpp"}:
        c_str_re = re.compile(
            r'(?<![\w$])(?:u8|u|U|L)?R"([^\s()\\]{0,16})\(([\s\S]*?)\)\1"'
            r'|(?<![\w$])(?:u8|u|U|L)?"((?:\\.|[^"\\])*)"'
        )
        matches = list(c_str_re.finditer(source))
        idx = 0
        while idx < len(matches):
            start = matches[idx].start()
            end = matches[idx].end()
            chunks = [
                matches[idx][2]
                if matches[idx][2] is not None
                else _unescape_string_literal(matches[idx][3], "c")
            ]
            j = idx + 1
            while j < len(matches) and source[end:matches[j].start()].strip() == "":
                chunks.append(
                    matches[j][2]
                    if matches[j][2] is not None
                    else _unescape_string_literal(matches[j][3], "c")
                )
                end = matches[j].end()
                j += 1
            yield (start, end, source.count("\n", 0, start) + 1, "".join(chunks))
            idx = j
        return

    if suffix == ".java":
        for m in re.finditer(r'"((?:\\.|[^"\\])*)"', source):
            unescaped = _unescape_string_literal(m[1], "java")
            yield (m.start(), m.end(), source.count("\n", 0, m.start()) + 1, unescaped)
        return

    str_re = re.compile(r'''"(?:\\.|[^"\\])*"|'[^']*' '''.strip())
    for m in str_re.finditer(source):
        inner = m[0][1:-1]
        unescaped = inner.replace('\\"', '"').replace("\\'", "'")
        yield (m.start(), m.end(), source.count("\n", 0, m.start()) + 1, unescaped)


_C_STR_TOKEN_RE = re.compile(
    r'(?<![\w$])(?:u8|u|U|L)?R"([^\s()\\]{0,16})\(([\s\S]*?)\)\1"'
    r'|(?<![\w$])(?:u8|u|U|L)?"((?:\\.|[^"\\])*)"'
)


def _extract_comma_arg(source, start_pos, lang):
    """start_pos 직후의 ',' 다음 최상위 인수 식 전체(개행 포함, 괄호·문자열 균형 존중)를 추출한다."""
    m = re.match(r"\s*,\s*", source[start_pos:])
    if not m:
        return None
    i = start_pos + m.end()
    arg_start = i
    n = len(source)
    dp = db = dc = 0
    while i < n:
        if lang == "rust":
            skipped = _rust_skip_literal(source, i)
            if skipped is not None:
                i = skipped
                continue
        elif lang == "c":
            cm = _C_STR_TOKEN_RE.match(source, i)
            if cm:
                i = cm.end()
                continue
            if source[i] == "'":
                i = _skip_c_string(source, i)
                continue
        else:
            if source[i] in "\"'":
                i = _skip_c_string(source, i)
                continue
        c = source[i]
        if c == "(":
            dp += 1
        elif c == ")":
            if dp == 0:
                break
            dp -= 1
        elif c == "[":
            db += 1
        elif c == "]":
            if db == 0:
                break
            db -= 1
        elif c == "{":
            dc += 1
        elif c == "}":
            if dc == 0:
                break
            dc -= 1
        elif c in ",;" and dp == 0 and db == 0 and dc == 0:
            break
        i += 1
    arg = source[arg_start:i].strip()
    return arg if arg else None


def _c_join_adjacent_string_expr(expr):
    """C/C++ 식이 오직 공백·개행으로 구분된 인접 문자열 리터럴(raw/접두 포함)만으로 이루어졌으면 결합값을 돌려준다."""
    s = expr.strip()
    if not s:
        return None
    pos = 0
    n = len(s)
    parts = []
    while pos < n:
        while pos < n and s[pos].isspace():
            pos += 1
        if pos >= n:
            break
        m = _C_STR_TOKEN_RE.match(s, pos)
        if not m:
            return None
        parts.append(m[2] if m[2] is not None else _unescape_string_literal(m[3], "c"))
        pos = m.end()
    return "".join(parts) if parts else None


_SHELL_SET_SAMPLES = (
    "setprop",
    "/system/bin/setprop",
    "ll_setprop",
    "ls_setprop",
    "ll_setprop_checked",
    "ls_setprop_checked",
    "prop_set",
    "prop_clear_if_set",
    "prop_restore",
)


def _rust_concat_nonlit_can_form_setter(lits):
    """비리터럴 항목(None)을 포함한 Rust concat! 리터럴 조각이 SHELL_SET 명령 이름을 형성할 수 있는지 판정한다."""
    joined_sp = "".join(v if v is not None else " " for v in lits)
    joined_cat = "".join(v if v is not None else "" for v in lits)
    if re.search(SHELL_SET, joined_sp) or re.search(SHELL_SET, joined_cat):
        return True
    for k, v in enumerate(lits):
        if v is None:
            continue
        if k + 1 < len(lits) and lits[k + 1] is None:
            tail_m = re.search(r"[\w./-]+$", v)
            if tail_m and any(s.startswith(tail_m[0]) for s in _SHELL_SET_SAMPLES):
                return True
        if k > 0 and lits[k - 1] is None:
            head_m = re.match(r"^[\w./-]+", v)
            if head_m and any(s.endswith(head_m[0]) for s in _SHELL_SET_SAMPLES):
                return True
    return False


def check_string_setprop(
    path, source, constants, frames=None, type_fields=None, rust_validated_spans=None, type_registry=None
):
    """문자열 리터럴 내부의 setprop 셸 호출과 결합식, argv 배열·List.add 호출을 검사한다."""
    is_java = path.suffix == ".java"
    is_c = path.suffix in {".c", ".h", ".cpp"}
    is_rust = path.suffix == ".rs"
    owner = path.stem
    if is_java and frames is None:
        frames = _java_brace_frames(source)
    if is_java and type_fields is None:
        type_fields = _java_extract_type_fields(source, frames)

    # Rust concat!(...) 매크로는 분할된 리터럴("set", "prop")까지 결합해 검사한다.
    rust_concat_spans = []
    if is_rust and "concat!" in source:
        for cm in re.finditer(r"\bconcat!\s*\(", source):
            open_p = cm.end() - 1
            close_p = _rust_balanced_parens(source, open_p)
            if close_p == -1:
                continue
            lineno = source.count("\n", 0, cm.start()) + 1
            inner = source[open_p + 1:close_p]
            items = [it for it in _split_top_level(inner, ",", rust=True) if it.strip()]
            lits = [_rust_extract_str_literal(it) for it in items]
            if any(v is None for v in lits):
                if _rust_concat_nonlit_can_form_setter(lits):
                    raise ValueError(f"{lineno}: Rust concat! setprop 쓰기 이름을 결정할 수 없음")
                continue
            combined = "".join(lits)
            if not re.search(SHELL_SET, combined):
                continue
            if re.fullmatch(SHELL_SET, combined):
                if rust_validated_spans and any(
                    lo <= cm.start() and close_p + 1 <= hi for lo, hi in rust_validated_spans
                ):
                    rust_concat_spans.append((cm.start(), close_p + 1))
                    continue
                arg_expr = _extract_comma_arg(source, close_p + 1, "rust")
                if arg_expr is not None:
                    lit_val = _rust_extract_str_literal(arg_expr)
                    if lit_val is not None:
                        try:
                            check(lit_val)
                        except ValueError as err:
                            raise ValueError(f"{lineno}: {err}") from err
                        rust_concat_spans.append((cm.start(), close_p + 1))
                        continue
                    raise ValueError(f"{lineno}: argv setprop 쓰기 이름을 결정할 수 없음: {arg_expr}")
                raise ValueError(f"{lineno}: 단독 Rust concat! setprop 쓰기 이름을 결정할 수 없음")
            c_matched = False
            for call in SHELL_CALL.finditer(combined):
                c_matched = True
                arg = call[2].strip("\"'")
                try:
                    check(arg)
                except ValueError as err:
                    raise ValueError(f"{lineno}: {err}") from err
            if re.search(SHELL_SET + r"""['"]?\s*$""", combined):
                raise ValueError(f"{lineno}: Rust concat! setprop 쓰기 이름을 결정할 수 없음")
            if not c_matched:
                raise ValueError(f"{lineno}: Rust concat! setprop 쓰기 이름을 결정할 수 없음")
            rust_concat_spans.append((cm.start(), close_p + 1))

    for m_start, m_end, lineno, unescaped in _iter_string_literals(path, source):
        if is_rust and rust_concat_spans and m_start >= 0:
            if any(lo <= m_start and m_end <= hi for lo, hi in rust_concat_spans):
                continue
        if not re.search(SHELL_SET, unescaped):
            continue
        matched_any = False
        for call in SHELL_CALL.finditer(unescaped):
            matched_any = True
            arg = call[2].strip("\"'")
            # 문자열 끝에 닿아 있고 바로 뒤에 '+ ...' 결합이 이어지면 전체 속성 이름을 결합해 검사한다.
            if is_java and call.end() == len(unescaped):
                after = re.match(r"\s*\+\s*", source[m_end:])
                if after:
                    tail = _extract_java_concat_after_plus(source, m_end + after.end())
                    combined = f'"{arg}" + {tail}' if tail else f'"{arg}"'
                    for name in _resolve_java_expr(
                        combined, owner, m_start, source, constants, frames, type_fields, type_registry=type_registry
                    ):
                        check(name)
                    continue
            try:
                check(arg)
            except ValueError as err:
                raise ValueError(f"{lineno}: {err}") from err
        # '"setprop " + KEY'뿐 아니라 '"sh -c setprop" + " " + KEY', '"setprop ok 1; setprop" + ...'도 검사한다.
        is_exact_standalone = bool(re.fullmatch(SHELL_SET, unescaped))
        if (
            re.search(SHELL_SET + r"""['"]?\s+$""", unescaped)
            or re.search(SHELL_SET + r"""['"]?\{__dyn__\}""", unescaped)
            or (re.search(SHELL_SET + r"""['"]?$""", unescaped) and (not is_exact_standalone or matched_any))
        ):
            matched_any = True
            after = re.match(r"\s*\+\s*", source[m_end:]) if m_end >= 0 else None
            if is_java and after:
                expr = _extract_java_concat_after_plus(source, m_end + after.end(), skip_leading_ws=True)
                if not expr:
                    raise ValueError(f"{lineno}: 문자열 리터럴 setprop 쓰기 이름을 결정할 수 없음")
                for name in _resolve_java_expr(
                    expr, owner, m_start, source, constants, frames, type_fields, type_registry=type_registry
                ):
                    check(name)
            else:
                raise ValueError(f"{lineno}: 문자열 리터럴 setprop 쓰기 이름을 결정할 수 없음")
        # 단독 '"setprop"' / '"/system/bin/setprop"' 처리(.py는 AST, .rs는 check_rust_command가 실제 검증한 스팬만 제외)
        if not matched_any and path.suffix != ".py" and is_exact_standalone:
            if is_rust and rust_validated_spans:
                if any(lo <= m_start and m_end <= hi for lo, hi in rust_validated_spans):
                    continue
            comma_lang = "rust" if is_rust else ("c" if is_c else "java")
            arg_expr = _extract_comma_arg(source, m_end, comma_lang)
            if arg_expr is not None:
                if is_java:
                    for name in _resolve_java_expr(
                        arg_expr, owner, m_end, source, constants, frames, type_fields, type_registry=type_registry
                    ):
                        check(name)
                elif is_c:
                    joined = _c_join_adjacent_string_expr(arg_expr)
                    if joined is not None:
                        try:
                            check(joined)
                        except ValueError as err:
                            raise ValueError(f"{lineno}: {err}") from err
                    else:
                        raise ValueError(f"{lineno}: argv setprop 쓰기 이름을 결정할 수 없음: {arg_expr}")
                elif is_rust:
                    lit_val = _rust_extract_str_literal(arg_expr)
                    if lit_val is not None:
                        try:
                            check(lit_val)
                        except ValueError as err:
                            raise ValueError(f"{lineno}: {err}") from err
                    else:
                        raise ValueError(f"{lineno}: argv setprop 쓰기 이름을 결정할 수 없음: {arg_expr}")
                else:
                    lit = re.fullmatch(r'''["']([^"']+)["']''', arg_expr)
                    if lit:
                        try:
                            check(lit[1])
                        except ValueError as err:
                            raise ValueError(f"{lineno}: {err}") from err
                    else:
                        raise ValueError(f"{lineno}: argv setprop 쓰기 이름을 결정할 수 없음: {arg_expr}")
                continue
            if is_java:
                plus = re.match(r"\s*\+\s*", source[m_end:])
                if plus:
                    expr = _extract_java_concat_after_plus(source, m_end + plus.end(), skip_leading_ws=True)
                    if not expr:
                        raise ValueError(f"{lineno}: 문자열 결합 setprop 쓰기 이름을 결정할 수 없음")
                    for name in _resolve_java_expr(
                        expr, owner, m_start, source, constants, frames, type_fields, type_registry=type_registry
                    ):
                        check(name)
                    continue
                add_m = re.search(r"([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)\s*\.\s*add\s*\(\s*$", source[:m_start])
                close_m = re.match(r"\s*\)\s*;", source[m_end:])
                if add_m and close_m:
                    var_name = add_m[1]
                    # 가장 안쪽 타입 경계 안의 감싸는 메서드 전체 범위에서 List 변이·탈출을 검사한다.
                    enclosing = [f for f in frames if f[1] < m_start < f[2]]
                    last_type_idx = -1
                    for idx_e, ef in enumerate(enclosing):
                        if ef[0] in {"type", "anon_type"}:
                            last_type_idx = idx_e
                    method_codes = [ef for ef in enclosing[last_type_idx + 1:] if ef[0] == "code"]
                    method_lo = method_codes[0][1] + 1 if method_codes else 0
                    block_end = method_codes[0][2] if method_codes else len(source)
                    candidates = _java_collect_list_add_first_args(
                        source, m_end + close_m.end(), block_end, var_name,
                        method_lo=method_lo, add_start=add_m.start(),
                    )
                    if not candidates:
                        raise ValueError(f"{lineno}: {var_name}.add(\"setprop\") 다음 속성 이름 인수를 찾을 수 없음")
                    for arg_expr, arg_pos in candidates:
                        for name in _resolve_java_expr(
                            arg_expr, owner, arg_pos, source, constants, frames, type_fields,
                            type_registry=type_registry,
                        ):
                            check(name)
                    continue
            raise ValueError(f"{lineno}: 단독 setprop 문자열 리터럴의 쓰기 이름을 결정할 수 없음")


RUST_KEYWORDS = frozenset({
    "as", "async", "await", "box", "break", "const", "continue", "crate",
    "dyn", "else", "enum", "extern", "false", "fn", "for", "if", "impl",
    "in", "let", "loop", "match", "mod", "move", "mut", "pub", "ref",
    "return", "self", "Self", "static", "struct", "super", "trait", "true",
    "type", "unsafe", "use", "where", "while", "_",
})
_RUST_CHAR_LIT_RE = re.compile(r"b?'(?:\\(?:x[0-9a-fA-F]{2}|u\{[0-9a-fA-F_]+\}|.)|[^'\\\n])'")
_RUST_RAW_STR_RE = re.compile(r'b?r(#*)"')


def _rust_skip_literal(source, i):
    """source[i]가 Rust 문자열·raw 문자열·문자/바이트 리터럴의 시작이면 끝 인덱스를 돌려준다(라이프타임은 None)."""
    n = len(source)
    if i >= n:
        return None
    c = source[i]
    if c == '"':
        return _skip_c_string(source, i)
    if c == "'":
        cm = _RUST_CHAR_LIT_RE.match(source, i)
        return cm.end() if cm else None
    if c == "b" and i + 1 < n:
        nxt = source[i + 1]
        if nxt == '"':
            return _skip_c_string(source, i + 1)
        if nxt == "'":
            cm = _RUST_CHAR_LIT_RE.match(source, i)
            return cm.end() if cm else None
        if nxt == "r":
            rm = _RUST_RAW_STR_RE.match(source, i)
            if rm:
                end_tok = '"' + rm[1]
                end = source.find(end_tok, rm.end())
                return n if end == -1 else end + len(end_tok)
    if c == "r" and i + 1 < n and source[i + 1] in '#"':
        if i == 0 or not (source[i - 1].isalnum() or source[i - 1] == "_"):
            rm = _RUST_RAW_STR_RE.match(source, i)
            if rm:
                end_tok = '"' + rm[1]
                end = source.find(end_tok, rm.end())
                return n if end == -1 else end + len(end_tok)
    return None


def _rust_balanced_parens(source, open_pos):
    """source[open_pos] == '('에 대응하는 ')'의 인덱스를 찾는다."""
    n = len(source)
    i = open_pos + 1
    depth = 1
    while i < n and depth > 0:
        skipped = _rust_skip_literal(source, i)
        if skipped is not None:
            i = skipped
            continue
        c = source[i]
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def _rust_brace_frames(source):
    """Rust 소스(주석 제거됨)의 모든 { ... } 블록을 [idx, open_pos, close_pos, header] 목록으로 분석한다."""
    frames = []
    stack = []
    n = len(source)
    i = 0
    stmt_start = 0
    while i < n:
        skipped = _rust_skip_literal(source, i)
        if skipped is not None:
            i = skipped
            continue
        c = source[i]
        if c == ";":
            stmt_start = i + 1
            i += 1
            continue
        if c == "{":
            hdr = source[stmt_start:i].strip()
            frame = [len(frames), i, n, hdr]
            frames.append(frame)
            stack.append(frame)
            stmt_start = i + 1
            i += 1
            continue
        if c == "}":
            if stack:
                stack.pop()[2] = i
            stmt_start = i + 1
            i += 1
            continue
        i += 1
    return frames


def _rust_extract_str_literal(expr):
    s = expr.strip()
    while s.startswith("&"):
        s = s[1:].strip()
    m = re.fullmatch(r'b?"((?:\\.|[^"\\])*)"', s)
    if m:
        return _unescape_string_literal(m[1], "rust")
    rm = re.fullmatch(r'b?r(#*)"([\s\S]*?)"\1', s)
    if rm:
        return rm[2]
    cm = re.fullmatch(r"concat!\s*\(([\s\S]*)\)", s)
    if cm:
        items = [it for it in _split_top_level(cm[1], ",", rust=True) if it.strip()]
        if not items:
            return ""
        parts = []
        for it in items:
            val = _rust_extract_str_literal(it)
            if val is None:
                return None
            parts.append(val)
        return "".join(parts)
    wm = re.fullmatch(r'(?:String::from|OsStr::new|Path::new)\(\s*(.+)\s*\)', s, re.S)
    if wm:
        return _rust_extract_str_literal(wm[1])
    return None


def _rust_direct_frame_id(pos, frames):
    """pos를 직접 감싸는 가장 안쪽 Rust 중괄호 프레임 인덱스(루트면 -1)를 반환한다."""
    best = -1
    best_span = None
    for idx, lo, hi, _hdr in frames:
        if lo < pos < hi:
            span = hi - lo
            if best_span is None or span < best_span:
                best_span = span
                best = idx
    return best


def _rust_extract_use_bindings(use_tree, prefix=None):
    """Rust `use` 트리에서 현재 스코프로 도입되는 식별자 집합과 글롭(*) 여부를 추출한다."""
    names = set()
    has_glob = False
    s = use_tree.strip()
    if not s:
        return names, has_glob
    # 중괄호 그룹: prefix::{a, b as c, d::{e, *}}
    brace_idx = -1
    depth = 0
    for i, ch in enumerate(s):
        if ch == "{":
            brace_idx = i
            break
    if brace_idx != -1:
        end_brace = s.rfind("}")
        if end_brace > brace_idx:
            head = s[:brace_idx].rstrip()
            if head.endswith("::"):
                head = head[:-2].strip()
            new_prefix = head.split("::")[-1].strip() if head else prefix
            inner = s[brace_idx + 1:end_brace]
            for item in _split_top_level(inner, ",", rust=True):
                sub_names, sub_glob = _rust_extract_use_bindings(item, prefix=new_prefix)
                names |= sub_names
                has_glob = has_glob or sub_glob
            return names, has_glob
    # 단일 항목: path::Name | path::Name as Alias | path::* | self | self as Alias
    as_m = re.match(r"^([\s\S]+?)\s+as\s+(\w+)$", s)
    if as_m:
        alias = as_m[2]
        if alias != "_":
            names.add(alias)
        return names, has_glob
    if s.endswith("*"):
        return names, True
    tail = s.split("::")[-1].strip()
    if tail == "self":
        if prefix and re.fullmatch(r"\w+", prefix):
            names.add(prefix)
    elif re.fullmatch(r"\w+", tail):
        names.add(tail)
    return names, has_glob


def _rust_extract_scoped_consts(source, frames):
    """각 Rust 스코프(파일 루트=-1, mod/fn/block 프레임=idx)별 const/static·use 가림 맵을 추출한다."""
    scoped = {}
    glob_use_scopes = set()
    mod_frames = {}
    for idx, _lo, _hi, hdr in frames:
        mm = re.search(r"\bmod\s+(\w+)\s*$", hdr)
        if mm:
            mod_frames.setdefault(mm[1], []).append(idx)
    const_re = re.compile(
        r"\b(?:pub(?:\([^)]*\))?\s+)?(const|static)\s+(mut\s+)?(\w+)\s*:\s*([^=;\n]+?)\s*=\s*([^;]+);"
    )
    for m in const_re.finditer(source):
        kind, is_mut, name, typ, rhs = m[1], bool(m[2]), m[3], m[4].strip(), m[5]
        scope_id = _rust_direct_frame_id(m.start(), frames)
        bucket = scoped.setdefault(scope_id, {})
        val = None
        if not is_mut and re.fullmatch(r"&(?:'\w+\s+)?str", typ):
            val = _rust_extract_str_literal(rhs)
        if name in bucket and bucket[name] != val:
            bucket[name] = None
        else:
            bucket[name] = val
    # 같은 스코프의 use / use ... as KEY / use ...::* 임포트는 바깥 const를 가릴 수 있으므로 None으로 오염시킨다.
    use_re = re.compile(r"(?:^|(?<=[;{}\]\n]))\s*(?:pub(?:\([^)]*\))?\s+)?use\s+([^;]+);")
    for m in use_re.finditer(source):
        use_m = re.search(r"\buse\b", m[0])
        use_kw = m.start() + (use_m.start() if use_m else 0)
        scope_id = _rust_direct_frame_id(use_kw, frames)
        imported, has_glob = _rust_extract_use_bindings(m[1])
        if has_glob:
            glob_use_scopes.add(scope_id)
        if imported:
            bucket = scoped.setdefault(scope_id, {})
            for name in imported:
                bucket[name] = None
    return scoped, mod_frames, glob_use_scopes


def _rust_pattern_idents(pat):
    """Rust 패턴(매개변수·let·for·if let·while let·match·클로저)에서 바인딩되는 식별자 집합을 추출한다."""
    idents = set()
    cleaned = []
    i = 0
    n = len(pat)
    while i < n:
        skipped = _rust_skip_literal(pat, i)
        if skipped is not None:
            cleaned.append(" " * (skipped - i))
            i = skipped
        else:
            cleaned.append(pat[i])
            i += 1
    s = "".join(cleaned)
    brace_depth = 0
    i = 0
    while i < n:
        c = s[i]
        if c == "{":
            brace_depth += 1
            i += 1
            continue
        if c == "}":
            brace_depth = max(0, brace_depth - 1)
            i += 1
            continue
        if c.isalpha() or c == "_":
            j = i + 1
            while j < n and (s[j].isalnum() or s[j] == "_"):
                j += 1
            tok = s[i:j]
            k = j
            while k < n and s[k].isspace():
                k += 1
            nxt = s[k:k + 2] if k < n else ""
            prev_k = i - 1
            while prev_k >= 0 and s[prev_k].isspace():
                prev_k -= 1
            prev2 = s[max(0, prev_k - 1):prev_k + 1] if prev_k >= 0 else ""
            if tok not in RUST_KEYWORDS:
                is_path_prefix = nxt == "::"
                is_ctor = nxt.startswith(("(", "{"))
                is_struct_label = brace_depth > 0 and nxt.startswith(":") and nxt != "::"
                is_path_variant = prev2 == "::" and not nxt.startswith("@")
                if not (is_path_prefix or is_ctor or is_struct_label or is_path_variant):
                    idents.add(tok)
            i = j
            continue
        i += 1
    return idents


def _rust_split_pat_type(text):
    """최상위 ':' 앞의 패턴 부분만 돌려준다(구조체 패턴 안의 ':'와 '::'는 보존)."""
    depth_p = depth_b = depth_c = depth_a = 0
    i = 0
    n = len(text)
    while i < n:
        skipped = _rust_skip_literal(text, i)
        if skipped is not None:
            i = skipped
            continue
        c = text[i]
        if c == "(":
            depth_p += 1
        elif c == ")":
            depth_p = max(0, depth_p - 1)
        elif c == "[":
            depth_b += 1
        elif c == "]":
            depth_b = max(0, depth_b - 1)
        elif c == "{":
            depth_c += 1
        elif c == "}":
            depth_c = max(0, depth_c - 1)
        elif c == "<":
            depth_a += 1
        elif c == ">":
            depth_a = max(0, depth_a - 1)
        elif c == ":" and depth_p == 0 and depth_b == 0 and depth_c == 0 and depth_a == 0:
            if i + 1 < n and text[i + 1] == ":":
                i += 2
                continue
            return text[:i]
        i += 1
    return text


def _rust_extract_fn_params(hdr):
    """fn 시그니처(pub(crate)/속성/제네릭 포함)의 실제 매개변수 목록에서 바인딩 식별자를 추출한다."""
    fn_matches = list(re.finditer(r"\bfn\s+\w+", hdr))
    if not fn_matches:
        return set()
    i = fn_matches[-1].end()
    n = len(hdr)
    while i < n and hdr[i].isspace():
        i += 1
    # 선택적 제네릭 목록 <...> 건너뛰기(내부 Fn(...) 괄호 무시)
    if i < n and hdr[i] == "<":
        depth_a = 1
        i += 1
        while i < n and depth_a > 0:
            skipped = _rust_skip_literal(hdr, i)
            if skipped is not None:
                i = skipped
                continue
            if hdr[i] == "<":
                depth_a += 1
            elif hdr[i] == ">":
                depth_a -= 1
            i += 1
    while i < n and hdr[i].isspace():
        i += 1
    if i >= n or hdr[i] != "(":
        return set()
    close_p = _rust_balanced_parens(hdr, i)
    if close_p == -1:
        return set()
    inner = hdr[i + 1:close_p]
    params = set()
    for item in _split_top_level(inner, ",", rust=True):
        s = item.strip()
        if not s or s in {"self", "&self", "&mut self", "mut self"}:
            continue
        pat = _rust_split_pat_type(s)
        if pat != s:
            params |= _rust_pattern_idents(pat)
    return params


def _rust_header_bindings(hdr):
    """for / if let / while let / match arm / 클로저 블록 헤더에서 바인딩되는 식별자를 추출한다."""
    names = set()
    # for <pat> in <expr>
    fm = re.search(r"\bfor\s+([\s\S]+?)\s+in\b", hdr)
    if fm:
        names |= _rust_pattern_idents(fm[1])
    # if let <pat> = ... / while let <pat> = ...
    for lm in re.finditer(r"\b(?:if|while)\s+let\s+([\s\S]+?)(?==(?!=))", hdr):
        names |= _rust_pattern_idents(lm[1])
    # match arm: <pat> [if guard] =>
    if hdr.rstrip().endswith("=>"):
        arm = hdr.rstrip()[:-2].strip()
        arm = arm.rsplit(",", 1)[-1].strip()
        arm = re.split(r"\bif\b", arm, maxsplit=1)[0].strip()
        names |= _rust_pattern_idents(arm)
    # 클로저 |<params>|
    cm = re.search(r"\|([^|]+)\|\s*(?:->\s*[^|{]+)?$", hdr)
    if cm:
        for item in _split_top_level(cm[1], ",", rust=True):
            names |= _rust_pattern_idents(_rust_split_pat_type(item.strip()))
    return names


def _rust_active_bindings(source, pos, frames):
    """pos를 감싸는 fn/블록에서 pos 이전에 유효한 매개변수·let·for·if let·while let·match·클로저 바인딩을 수집한다."""
    enclosing = [f for f in frames if f[1] < pos < f[2]]
    enclosing_fns = [f for f in enclosing if re.search(r"\bfn\s+\w+", f[3])]
    shadowed = set()
    if enclosing_fns:
        fn_frame = enclosing_fns[-1]
        fn_idx = enclosing.index(fn_frame)
        fn_blocks = enclosing[fn_idx:]
        shadowed |= _rust_extract_fn_params(fn_frame[3])
        for bf in fn_blocks[1:]:
            shadowed |= _rust_header_bindings(bf[3])
        fn_lo, fn_hi = fn_frame[1] + 1, fn_frame[2]
        active_ranges = [(bf[1] + 1, min(pos, bf[2])) for bf in fn_blocks]
        inner_closed = [
            (f[1], f[2])
            for f in frames
            if fn_lo <= f[1] and f[2] <= fn_hi and not (f[1] < pos < f[2])
        ]
    else:
        fn_hi = len(source)
        active_ranges = [(0, pos)]
        inner_closed = []

    def mask_closed(lo, hi):
        chars = list(source[lo:hi])
        for b_lo, b_hi in inner_closed:
            s = max(lo, b_lo) - lo
            e = min(hi, b_hi + 1) - lo
            if s < e:
                chars[s:e] = [";"] + [" "] * (e - s - 1)
        return "".join(chars)

    for lo, hi in active_ranges:
        snippet = mask_closed(lo, hi)
        # 활성 블록 내 let <pat> [: Type] = ...
        for stmt in _split_top_level(snippet, ";", rust=True):
            s = stmt.strip()
            if not s:
                continue
            lm = re.match(r"^let\s+([\s\S]+?)(?==(?!=)|$)", s)
            if lm:
                pat = _rust_split_pat_type(lm[1].strip())
                shadowed |= _rust_pattern_idents(pat)
        # 중괄호 없는 match arm (<pat> => expr) 및 클로저 (|<pat>| expr)
        tail_arm = re.search(r"(?:^|[,\n;])\s*([^,\n;=]+?)\s*=>\s*[^,]*$", snippet)
        if tail_arm:
            arm_pat = re.split(r"\bif\b", tail_arm[1].strip(), maxsplit=1)[0].strip()
            shadowed |= _rust_pattern_idents(arm_pat)
        tail_cls = re.search(r"(?:move\s+)?\|([^|\n]+)\|\s*[^;]*$", snippet)
        if tail_cls:
            for item in _split_top_level(tail_cls[1], ",", rust=True):
                shadowed |= _rust_pattern_idents(_rust_split_pat_type(item.strip()))

    return shadowed, fn_hi


def _rust_parse_args_collection(expr):
    """Rust .args([...]) / .args(&[...]) / .args(vec![...]) 안의 원소 식 목록을 분해한다."""
    s = expr.strip()
    s = re.sub(r"\.(?:iter|into_iter)\(\s*\)$", "", s).strip()
    if s.startswith("&"):
        s = s[1:].strip()
    if s.startswith("vec!"):
        s = s[4:].strip()
    if s.startswith("[") and s.endswith("]"):
        return _split_top_level(s[1:-1], ",", rust=True)
    return None


def _rust_collect_chain_args(source, start_pos):
    """Command::new(...) 직후의 .arg(...)/.args(...) 체인과 호출된 메서드 목록을 수집한다."""
    args = []
    methods = []
    pos = start_pos
    n = len(source)
    while pos < n:
        ws = re.match(r"\s*\.\s*(\w+)\s*\(", source[pos:])
        if not ws:
            break
        method = ws[1]
        open_p = pos + ws.end() - 1
        close_p = _rust_balanced_parens(source, open_p)
        if close_p == -1:
            break
        methods.append(method)
        inner = source[open_p + 1:close_p].strip()
        if method == "arg":
            args.append((inner, open_p + 1, close_p))
        elif method == "args":
            items = _rust_parse_args_collection(inner)
            if items is None:
                args.append((None, open_p + 1, close_p))  # 동적 컬렉션
            else:
                cur = open_p + 1
                for it in items:
                    idx = source.find(it, cur, close_p)
                    if idx == -1:
                        args.append((it, open_p + 1, close_p))
                    else:
                        args.append((it, idx, idx + len(it)))
                        cur = idx + len(it)
        pos = close_p + 1
        if method in {"status", "output", "spawn"}:
            break
    return args, pos, methods


_RUST_CMD_BUILDER_METHODS = frozenset({
    "arg", "args", "stdin", "stdout", "stderr",
    "env", "envs", "env_clear", "env_remove", "current_dir",
})
_RUST_BENIGN_CMD_METHODS = frozenset({
    "status", "output", "spawn", "stdin", "stdout", "stderr",
    "env", "envs", "env_clear", "env_remove", "current_dir",
    "get_program", "get_args", "get_envs", "get_current_dir",
})


_RUST_MAX_PREFIX_LEN = 6
_RUST_MAX_PATH_STATES = 64


def _rust_matching_brace(source, open_pos, end_pos):
    """source[open_pos] == '{'에 대응하는 '}' 인덱스를 리터럴을 건너뛰어 찾는다."""
    i = open_pos + 1
    depth = 1
    while i < end_pos and depth > 0:
        skipped = _rust_skip_literal(source, i)
        if skipped is not None:
            i = skipped
            continue
        c = source[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def _rust_find_header_brace(source, start_pos, end_pos):
    """Rust if/else if/while/for/match 헤더에서 괄호/클로저 블록을 건너뛰어 본문 '{' 인덱스를 찾는다."""
    i = start_pos
    dp = db = 0
    while i < end_pos:
        skipped = _rust_skip_literal(source, i)
        if skipped is not None:
            i = skipped
            continue
        c = source[i]
        if c == "(":
            dp += 1
        elif c == ")":
            dp = max(0, dp - 1)
        elif c == "[":
            db += 1
        elif c == "]":
            db = max(0, db - 1)
        elif c == "{" and dp == 0 and db == 0:
            # 클로저 본문('|x| { ... }') 또는 구조체 패턴('if let Foo { x } = v' / 'for Foo { x } in ...')이면 건너뛴다.
            prev = i - 1
            while prev >= start_pos and source[prev].isspace():
                prev -= 1
            close_b = _rust_matching_brace(source, i, end_pos)
            if close_b != -1 and (
                (prev >= start_pos and source[prev] == "|")
                or re.match(r"\s*(?:=(?!=)|in\b)", source[close_b + 1:end_pos])
            ):
                i = close_b + 1
                continue
            return i
        elif c == ";" and dp == 0 and db == 0:
            return -1
        i += 1
    return -1


def _rust_collect_bound_cmd_paths(source, start_pos, end_pos, var_name, base_args):
    """바인딩 변수 cmd의 모든 제어흐름 분기(if/else if/else·match·loop/while/for·클로저)별 유한 상태 집합을 정확히 추적한다."""
    events = []
    escaped = False
    var_pat = re.compile(rf"(?<![\w.]){re.escape(var_name)}\b")
    rebind_here_pat = re.compile(
        rf"\s*(?:let\s+(?:mut\s+)?)?{re.escape(var_name)}\s*(?::[^=;\n{{}}]+)?=\s*(?!=)"
    )

    def _advance_states(states, item):
        nxt = set()
        for st in states:
            nxt.add(st + (item,) if len(st) < _RUST_MAX_PREFIX_LEN else st)
        return nxt

    def _cap_states(states):
        nonlocal escaped
        if len(states) > _RUST_MAX_PATH_STATES:
            escaped = True
            return set(list(states)[:_RUST_MAX_PATH_STATES])
        return states

    def _eval_region(lo, hi, states, is_top=False):
        nonlocal escaped
        cur_states = _cap_states(set(states))
        i = lo
        while i < hi:
            skipped = _rust_skip_literal(source, i)
            if skipped is not None:
                i = skipped
                continue
            c = source[i]
            if is_top and (c in ";\n" or i == lo or (i > lo and source[i - 1] == "}")):
                rm_start = i + 1 if c in ";\n" else i
                rm = rebind_here_pat.match(source, rm_start, hi)
                if rm:
                    # 재바인딩 우변(<rhs>)은 기존 cmd의 수명 안에서 평가되므로 종료 전에 반드시 스캔한다.
                    rhs_lo = rm.end()
                    rhs_hi = rhs_lo
                    rdp = rdb = rdc = 0
                    while rhs_hi < hi:
                        rsk = _rust_skip_literal(source, rhs_hi)
                        if rsk is not None:
                            rhs_hi = rsk
                            continue
                        rc = source[rhs_hi]
                        if rc == "(":
                            rdp += 1
                        elif rc == ")":
                            rdp = max(0, rdp - 1)
                        elif rc == "[":
                            rdb += 1
                        elif rc == "]":
                            rdb = max(0, rdb - 1)
                        elif rc == "{":
                            rdc += 1
                        elif rc == "}":
                            rdc = max(0, rdc - 1)
                        elif rc == ";" and rdp == 0 and rdb == 0 and rdc == 0:
                            break
                        rhs_hi += 1
                    cur_states = _eval_region(rhs_lo, rhs_hi, cur_states, is_top=False)
                    rhs_vm = var_pat.match(source, rhs_lo, rhs_hi)
                    if rhs_vm:
                        _, rhs_after, rhs_methods = _rust_collect_chain_args(source, rhs_vm.end())
                        if (
                            rhs_methods
                            and all(cm in _RUST_CMD_BUILDER_METHODS for cm in rhs_methods)
                            and source[rhs_after:rhs_hi].strip() == ""
                        ):
                            i = rhs_hi
                            continue
                    break
            # 1) if / else if / else 체인(조건식 내부 클로저 '{ ... }'와 분기 본문 '{ ... }' 구분)
            if c == "i" and re.match(r"if\b", source[i:hi]):
                prev_ch = source[i - 1] if i > lo else ""
                if not (prev_ch.isalnum() or prev_ch in "_.:"):
                    b_open = _rust_find_header_brace(source, i + 2, hi)
                    if b_open != -1:
                        b_close = _rust_matching_brace(source, b_open, hi)
                        if b_close != -1:
                            # 첫 if 조건식 내부의 cmd 사용/탈출도 검사한다.
                            cond_states = _eval_region(i + 2, b_open, cur_states)
                            branch_outs = [_eval_region(b_open + 1, b_close, cond_states)]
                            has_final_else = False
                            j = b_close + 1
                            while j < hi:
                                j_ws_start = j
                                while j < hi and source[j].isspace():
                                    j += 1
                                eif_m = re.match(r"else\s+if\b", source[j:hi])
                                if eif_m:
                                    nb_open = _rust_find_header_brace(source, j + eif_m.end(), hi)
                                    if nb_open == -1:
                                        j = j_ws_start
                                        break
                                    nb_close = _rust_matching_brace(source, nb_open, hi)
                                    if nb_close == -1:
                                        j = j_ws_start
                                        break
                                    econd_states = _eval_region(j + eif_m.end(), nb_open, cond_states)
                                    branch_outs.append(_eval_region(nb_open + 1, nb_close, econd_states))
                                    cond_states = econd_states
                                    j = nb_close + 1
                                    continue
                                else_m = re.match(r"else\s*\{", source[j:hi])
                                if else_m:
                                    eb_open = j + else_m.end() - 1
                                    eb_close = _rust_matching_brace(source, eb_open, hi)
                                    if eb_close == -1:
                                        j = j_ws_start
                                        break
                                    branch_outs.append(_eval_region(eb_open + 1, eb_close, cond_states))
                                    has_final_else = True
                                    j = eb_close + 1
                                    break
                                j = j_ws_start
                                break
                            merged = set()
                            for bo in branch_outs:
                                merged |= bo
                            if not has_final_else:
                                merged |= cond_states
                            cur_states = _cap_states(merged)
                            i = j
                            continue
            # 2) loop / while / for 루프(고정점 반복으로 0/1/다회 실행 경로를 모두 포착)
            if c in "lwf":
                prev_ch = source[i - 1] if i > lo else ""
                if not (prev_ch.isalnum() or prev_ch in "_.:"):
                    lm = re.match(r"(loop|while|for)\b", source[i:hi])
                    if lm:
                        kw = lm[1]
                        b_open = _rust_find_header_brace(source, i + len(kw), hi)
                        if b_open != -1:
                            b_close = _rust_matching_brace(source, b_open, hi)
                            if b_close != -1:
                                hdr_states = _eval_region(i + len(kw), b_open, cur_states)
                                acc = set(hdr_states) if kw != "loop" else set()
                                step_in = set(hdr_states)
                                for _ in range(3):
                                    step_out = _eval_region(b_open + 1, b_close, step_in)
                                    if step_out <= acc:
                                        break
                                    acc = _cap_states(acc | step_out)
                                    step_in = set(acc)
                                cur_states = _cap_states(acc if acc else hdr_states)
                                i = b_close + 1
                                continue
            # 3) match <expr> { pat => arm, ... }
            if c == "m" and re.match(r"match\b", source[i:hi]):
                prev_ch = source[i - 1] if i > lo else ""
                if not (prev_ch.isalnum() or prev_ch in "_.:"):
                    b_open = _rust_find_header_brace(source, i + 5, hi)
                    if b_open != -1:
                        b_close = _rust_matching_brace(source, b_open, hi)
                        if b_close != -1:
                            scrut_states = _eval_region(i + 5, b_open, cur_states)
                            arm_outs = []
                            saw_catchall = False
                            k = b_open + 1
                            arm_pat_start = k
                            dp = db = dc = 0
                            while k < b_close:
                                sk = _rust_skip_literal(source, k)
                                if sk is not None:
                                    k = sk
                                    continue
                                ch = source[k]
                                if ch == "(":
                                    dp += 1
                                elif ch == ")":
                                    dp = max(0, dp - 1)
                                elif ch == "[":
                                    db += 1
                                elif ch == "]":
                                    db = max(0, db - 1)
                                elif ch == "{":
                                    dc += 1
                                elif ch == "}":
                                    dc = max(0, dc - 1)
                                elif ch == "=" and k + 1 < b_close and source[k + 1] == ">" and dp == 0 and db == 0 and dc == 0:
                                    pat_txt = source[arm_pat_start:k].strip()
                                    if pat_txt == "_" or (re.fullmatch(r"[a-z_]\w*", pat_txt) and pat_txt not in RUST_KEYWORDS):
                                        saw_catchall = True
                                    a_pos = k + 2
                                    while a_pos < b_close and source[a_pos].isspace():
                                        a_pos += 1
                                    if a_pos < b_close and source[a_pos] == "{":
                                        a_end = _rust_matching_brace(source, a_pos, b_close)
                                        if a_end == -1:
                                            a_end = b_close
                                        arm_outs.append(_eval_region(a_pos + 1, a_end, scrut_states))
                                        k = a_end + 1
                                        while k < b_close and source[k] in " \t\r\n,":
                                            k += 1
                                    else:
                                        # 중괄호 없는 단일 식 match 암: 최상위 ',' 또는 match 끝까지
                                        e_pos = a_pos
                                        edp = edb = edc = 0
                                        while e_pos < b_close:
                                            esk = _rust_skip_literal(source, e_pos)
                                            if esk is not None:
                                                e_pos = esk
                                                continue
                                            ec = source[e_pos]
                                            if ec == "(":
                                                edp += 1
                                            elif ec == ")":
                                                edp = max(0, edp - 1)
                                            elif ec == "[":
                                                edb += 1
                                            elif ec == "]":
                                                edb = max(0, edb - 1)
                                            elif ec == "{":
                                                edc += 1
                                            elif ec == "}":
                                                edc = max(0, edc - 1)
                                            elif ec == "," and edp == 0 and edb == 0 and edc == 0:
                                                break
                                            e_pos += 1
                                        arm_outs.append(_eval_region(a_pos, e_pos, scrut_states))
                                        k = e_pos + 1
                                    arm_pat_start = k
                                    continue
                                k += 1
                            merged = set()
                            for ao in arm_outs:
                                merged |= ao
                            if not arm_outs or not saw_catchall:
                                merged |= scrut_states
                            cur_states = _cap_states(merged)
                            i = b_close + 1
                            continue
            # 4) 일반 블록 '{ ... }' 및 클로저 블록 '|...| { ... }'
            if c == "{":
                b_close = _rust_matching_brace(source, i, hi)
                if b_close != -1:
                    prev = i - 1
                    while prev >= lo and source[prev].isspace():
                        prev -= 1
                    is_closure = prev >= lo and source[prev] == "|"
                    sub_states = _eval_region(i + 1, b_close, cur_states)
                    cur_states = _cap_states((cur_states | sub_states) if is_closure else sub_states)
                    i = b_close + 1
                    continue
            # 5) var_name 체인 호출 또는 비체인 탈출
            vm = var_pat.match(source, i, hi)
            if vm:
                prev_non_ws = i - 1
                while prev_non_ws >= lo and source[prev_non_ws].isspace():
                    prev_non_ws -= 1
                if prev_non_ws >= lo and (
                    source[prev_non_ws] == "."
                    or (prev_non_ws >= lo + 1 and source[prev_non_ws - 1:prev_non_ws + 1] == "::")
                ):
                    i = vm.end()
                    continue
                more_args, after, chain_methods = _rust_collect_chain_args(source, vm.end())
                unknown_chain = any(
                    cm not in _RUST_BENIGN_CMD_METHODS and cm not in {"arg", "args"} for cm in chain_methods
                )
                if more_args and not unknown_chain:
                    for arg_expr, arg_lo, arg_hi in more_args:
                        for st in cur_states:
                            events.append((arg_expr, arg_lo, arg_hi, list(st)))
                        cur_states = _advance_states(cur_states, (arg_expr, arg_lo, arg_hi))
                    i = after
                    continue
                if chain_methods and not unknown_chain:
                    i = after
                    continue
                # &mut cmd 전달, 별칭 바인딩, 미지의 확장 메서드 등 비체인 탈출은 동적 변경으로 fail-closed 처리한다.
                escaped = True
                for st in cur_states:
                    events.append((None, i, vm.end(), list(st)))
                cur_states = _advance_states(cur_states, (None, i, vm.end()))
                i = after if chain_methods else vm.end()
                continue
            i += 1
        return cur_states

    init_tuple = tuple(base_args[:_RUST_MAX_PREFIX_LEN])
    final_states = _eval_region(start_pos, end_pos, {init_tuple}, is_top=True)
    return events, escaped, final_states


DCORE_PROP = Path("src/d-native/crates/d-core/src/prop/mod.rs")


def _dcore_prop_spans(source, frames):
    """DCore의 속성 서비스 쓰기와 같은 검사를 거치는 toolbox 폴백 두 리터럴을 확인한다."""
    functions = {}
    for _, lo, hi, header in frames:
        if header.startswith("pub(crate) fn write("):
            header = header.removeprefix("pub(crate) ")
        match = re.fullmatch(r"fn (check|tool|write)\((.*?)\)\s*->\s*(.*)", header, re.S)
        if match and _rust_direct_frame_id(lo, frames) == -1:
            if match[1] in functions:
                raise ValueError("DCore 속성 함수 중복")
            functions[match[1]] = (header, lo + 1, hi)
    if set(functions) != {"check", "tool", "write"}:
        return set()

    def matches(name, header, body):
        actual, lo, hi = functions[name]
        return actual == header and re.fullmatch(body, source[lo:hi].strip(), re.S)

    # 반환을 무시하거나 한도를 완화하거나 다른 명령을 실행하면 검사된 스팬을 부여하지 않는다.
    if not matches("check", "fn check(name: &str) -> io::Result<()>",
                   r'if\s+name\.is_empty\(\)\s*\|\|\s*name\.len\(\)\s*>\s*31'
                   r'\s*\|\|\s*name\.starts_with\(\x27\.\x27\)\s*\|\|\s*name\.ends_with\(\x27\.\x27\)'
                   r'\s*\|\|\s*name\.contains\("\.\."\)\s*\|\|\s*!name\s*\.bytes\(\)\s*'
                   r'\.all\(\|b\|\s*b\.is_ascii_alphanumeric\(\)\s*\|\|\s*b"\._-"\.contains\(&b\)\)'
                   r'\s*\{\s*return Err\(invalid\(\)\);\s*\}\s*Ok\(\(\)\)'):
        return set()
    if not matches("tool", "fn tool(cmd: &str) -> Command",
                   r'let system = path\(&format!\("/system/bin/\{cmd\}"\)\);\s*'
                   r'Command::new\(if system\.is_file\(\)\s*\{\s*system\s*\}\s*else\s*\{\s*cmd\.into\(\)\s*\}\)'):
        return set()

    header, start, end = functions["write"]
    if header != "fn write(name: &str, value: &str) -> io::Result<()>" or not re.match(
        r"\s*check\(name\)\?;", source[start:end]
    ):
        return set()
    fallback = re.search(
        r'\bif\s+tool\(("setprop")\)\s*\.args\(\[name, value\]\)\s*'
        r'\.stdin\(Stdio::null\(\)\)\s*\.stdout\(Stdio::null\(\)\)\s*\.stderr\(Stdio::null\(\)\)\s*'
        r'\.status\(\)\?\s*\.success\(\)\s*\{\s*Ok\(\(\)\)\s*\}\s*else\s*'
        r'\{\s*Err\(io::Error::other\(("setprop")\)\)\s*\}', source[start:end],
    )
    if not fallback:
        return set()
    # 이름이 검사 후 다른 패턴·지역 변수로 바뀌면 증명이 끊긴다. 허용하는 사용은 읽기뿐이다.
    prefix = source[start:start + fallback.start()]
    prefix = re.sub(
        r'\b(?:check\(name\)\?;|dir\.join\(name\)|disk_file\(name\)|'
        r'if\s+name\s*==\s*d_common::hub::KEY\s*(?=\{)|'
        r'name\.(?:len\(\)|as_bytes\(\)|starts_with\("persist\."\)))', "", prefix)
    if re.search(r"\b(?:name|check|tool|fn|use|unsafe|include|macro_rules)\b", prefix):
        return set()
    return {(start + fallback.start(i), start + fallback.end(i)) for i in (1, 2)}


def check_rust_command(source, path=None):
    """Rust Command::new("setprop") 및 분기·체인·모듈 스코프 상수를 검사하고 검증된 setprop 스팬 집합을 돌려준다."""
    validated_spans = set()
    if "Command" not in source:
        return validated_spans
    frames = _rust_brace_frames(source)
    if path == DCORE_PROP:
        validated_spans.update(_dcore_prop_spans(source, frames))
    scoped_consts, mod_frames, glob_use_scopes = _rust_extract_scoped_consts(source, frames)
    shell_set_exact = re.compile(SHELL_SET + "$")

    def resolve_at(expr, pos):
        if expr is None or expr == "<branch_fixed>":
            return None
        lit = _rust_extract_str_literal(expr)
        if lit is not None:
            return lit
        s = expr.strip()
        while s.startswith("&"):
            s = s[1:].strip()
        # 경로 참조(crate::KEY, super::KEY, mod_name::KEY)
        if "::" in s:
            parts = [p.strip() for p in s.split("::")]
            if not all(re.fullmatch(r"\w+", p) for p in parts):
                return None
            name = parts[-1]
            if parts[0] == "crate" and len(parts) == 2:
                # crate::KEY는 크레이트 루트 파일(lib.rs/main.rs)에서만 파일 루트(-1) 상수로 해석한다.
                if path is None or path.name not in {"lib.rs", "main.rs"}:
                    return None
                return scoped_consts.get(-1, {}).get(name)
            if parts[0] == "super" and len(parts) == 2:
                enclosing_mods = [
                    f[0] for f in frames if f[1] < pos < f[2] and re.search(r"\bmod\s+\w+\s*$", f[3])
                ]
                # 파일 최상위(enclosing_mods == [])의 super::KEY는 외부 부모 모듈이므로 self 상수로 해석 금지.
                if not enclosing_mods:
                    return None
                parent_scope = enclosing_mods[-2] if len(enclosing_mods) >= 2 else -1
                return scoped_consts.get(parent_scope, {}).get(name)
            if len(parts) == 2 and len(mod_frames.get(parts[0], [])) == 1:
                return scoped_consts.get(mod_frames[parts[0]][0], {}).get(name)
            return None
        if not re.fullmatch(r"\w+", s):
            return None
        shadowed, _ = _rust_active_bindings(source, pos, frames)
        if s in shadowed:
            return None
        # pos를 감싸는 프레임을 안쪽 -> 바깥쪽 -> 파일 루트(-1) 순으로 조회한다.
        enclosing_ids = [f[0] for f in frames if f[1] < pos < f[2]]
        for scope_id in [*reversed(enclosing_ids), -1]:
            bucket = scoped_consts.get(scope_id)
            if bucket and s in bucket:
                return bucket[s]
            if scope_id in glob_use_scopes:
                return None
        return None

    for m in re.finditer(r"\bCommand\s*::\s*new\s*\(", source):
        open_p = m.end() - 1
        close_p = _rust_balanced_parens(source, open_p)
        if close_p == -1:
            continue
        lineno = source.count("\n", 0, m.start()) + 1
        prog_expr = source[open_p + 1:close_p].strip()
        _shadowed, fn_end_pos = _rust_active_bindings(source, m.start(), frames)

        chain_args, after_chain, _init_methods = _rust_collect_chain_args(source, close_p + 1)
        events = []
        prefix = [(prog_expr, open_p + 1, close_p)]
        for arg_expr, arg_lo, arg_hi in chain_args:
            events.append((arg_expr, arg_lo, arg_hi, list(prefix)))
            prefix.append((arg_expr, arg_lo, arg_hi))

        # let mut cmd = Command::new("setprop"); if ... { cmd.arg(...); } else { cmd.arg(...); } 추적
        cmd_escaped = any(cm not in _RUST_BENIGN_CMD_METHODS and cm not in {"arg", "args"} for cm in _init_methods)
        final_states = {tuple(prefix[:_RUST_MAX_PREFIX_LEN])}
        bind_m = re.search(r"(?:^|[;\n{])\s*(?:let\s+(?:mut\s+)?)?(\w+)\s*(?::[^=;\n{}]+)?=\s*$", source[:m.start()])
        if bind_m:
            var_name = bind_m[1]
            bound_events, bound_escaped, final_states = _rust_collect_bound_cmd_paths(
                source, after_chain, fn_end_pos, var_name, prefix
            )
            events.extend(bound_events)
            cmd_escaped = cmd_escaped or bound_escaped

        prog = resolve_at(prog_expr, open_p + 1)
        if prog is not None and shell_set_exact.fullmatch(prog):
            if cmd_escaped:
                raise ValueError(f"{lineno}: Rust Command::new({prog!r}) 바인딩 변수가 외부로 탈출함")
            # 첫 번째 인수 위치(len(prev) == 1, 즉 prog 직후)에 도달할 수 있는 모든 분기의 인수를 검증한다.
            first_candidates = [(expr, lo) for expr, lo, _hi, prev in events if len(prev) == 1]
            if not first_candidates:
                raise ValueError(f"{lineno}: Rust Command::new({prog!r}) 쓰기 인수가 없음")
            for arg_expr, arg_pos in first_candidates:
                prop_name = resolve_at(arg_expr, arg_pos)
                if prop_name is None:
                    raise ValueError(f"{lineno}: Rust Command::new({prog!r}) 쓰기 이름을 결정할 수 없음: {arg_expr}")
                try:
                    check(prop_name)
                except ValueError as err:
                    raise ValueError(f"{lineno}: {err}") from err
            validated_spans.add((open_p + 1, close_p))
            continue

        # Command::new("adb").args(["shell", "setprop", PROP, "1"]) / Command::new("env").args(["setprop", ...]) 등
        found_sub_setprop = set()
        checked_sub_targets = set()
        for arg_expr, arg_lo, arg_hi, prev in events:
            # 직전 인수가 shell/toolbox/sudo/su/env 뒤의 setprop이면 현재 인수가 속성 이름이다.
            if len(prev) >= 2:
                prev1_tok = resolve_at(prev[-1][0], prev[-1][1])
                prev2_tok = resolve_at(prev[-2][0], prev[-2][1])
                if (
                    prev1_tok is not None
                    and shell_set_exact.fullmatch(prev1_tok)
                    and prev2_tok in {"shell", "toolbox", "sudo", "su", "env"}
                ):
                    sp_span = (prev[-1][1], prev[-1][2])
                    checked_sub_targets.add(sp_span)
                    prop_name = resolve_at(arg_expr, arg_lo)
                    if prop_name is None:
                        raise ValueError(f"{lineno}: Rust Command {prev1_tok!r} 쓰기 이름을 결정할 수 없음: {arg_expr}")
                    try:
                        check(prop_name)
                    except ValueError as err:
                        raise ValueError(f"{lineno}: {err}") from err
            tok = resolve_at(arg_expr, arg_lo)
            if tok is not None and shell_set_exact.fullmatch(tok) and len(prev) >= 1:
                prev_tok = resolve_at(prev[-1][0], prev[-1][1])
                if prev_tok in {"shell", "toolbox", "sudo", "su", "env"}:
                    found_sub_setprop.add(((arg_lo, arg_hi), tok))
        if found_sub_setprop and cmd_escaped:
            raise ValueError(f"{lineno}: Rust Command setprop 바인딩 변수가 외부로 탈출함")
        for st in final_states:
            for si in range(1, len(st)):
                st_tok = resolve_at(st[si][0], st[si][1])
                st_prev = resolve_at(st[si - 1][0], st[si - 1][1])
                if (
                    st_tok is not None
                    and shell_set_exact.fullmatch(st_tok)
                    and st_prev in {"shell", "toolbox", "sudo", "su", "env"}
                    and si + 1 >= len(st)
                ):
                    raise ValueError(f"{lineno}: Rust Command {st_tok!r} 쓰기 인수가 없는 실행 경로가 존재함")
        for sp_span, tok in found_sub_setprop:
            if sp_span not in checked_sub_targets:
                raise ValueError(f"{lineno}: Rust Command {tok!r} 쓰기 인수가 없음")
            validated_spans.add(sp_span)
    return validated_spans


def _smali_strip_comment(line):
    in_str = False
    i = 0
    n = len(line)
    while i < n:
        c = line[i]
        if in_str:
            if c == "\\" and i + 1 < n:
                i += 2
                continue
            if c == '"':
                in_str = False
        else:
            if c == '"':
                in_str = True
            elif c == "#":
                return line[:i]
        i += 1
    return line


def _smali_reg_prev(reg):
    m = re.fullmatch(r"([vp])(\d+)", reg)
    if not m or int(m[2]) == 0:
        return None
    return f"{m[1]}{int(m[2]) - 1}"


def _smali_method_reg_aliases(clean, reg, is_method):
    """Dalvik .method의 .registers/.locals와 시그니처(static/this/J·D 2슬롯)로부터 reg의 별칭 집합과 직전 레지스터 별칭을 계산한다."""
    m_reg = re.fullmatch(r"([vp])(\d+)", reg)
    if not m_reg:
        return {reg}, set()
    if not is_method:
        prev = _smali_reg_prev(reg)
        return {reg}, ({prev} if prev else set())

    method_line = next((line.strip() for line in clean if line.strip().startswith(".method ")), "")
    sig_m = re.search(r"\(([^)]*)\)", method_line)
    if not sig_m:
        raise ValueError(f"smali 메서드 시그니처를 파싱할 수 없음: {method_line}")
    is_static = bool(re.search(r"\bstatic\b", method_line[:sig_m.start()]))
    ins = 0 if is_static else 1
    params_desc = sig_m[1]
    k = 0
    while k < len(params_desc):
        ch = params_desc[k]
        if ch in "JD":
            ins += 2
            k += 1
        elif ch in "ZBSCIF":
            ins += 1
            k += 1
        elif ch == "L":
            end = params_desc.find(";", k)
            if end == -1:
                raise ValueError(f"smali 메서드 파라미터 타입이 닫히지 않음: {method_line}")
            ins += 1
            k = end + 1
        elif ch == "[":
            while k < len(params_desc) and params_desc[k] == "[":
                k += 1
            if k < len(params_desc) and params_desc[k] == "L":
                end = params_desc.find(";", k)
                if end == -1:
                    raise ValueError(f"smali 배열 파라미터 타입이 닫히지 않음: {method_line}")
                k = end + 1
            else:
                k += 1
            ins += 1
        else:
            k += 1

    locals_count = None
    for line in clean:
        s = line.strip()
        lm = re.match(r"^\.locals\s+(\d+)\b", s)
        if lm:
            locals_count = int(lm[1])
            break
        rm = re.match(r"^\.registers\s+(\d+)\b", s)
        if rm:
            total = int(rm[1])
            if total < ins:
                raise ValueError(f"smali .registers {total} < 입력 슬롯 {ins}")
            locals_count = total - ins
            break

    if locals_count is None:
        if ins > 0:
            raise ValueError("smali .registers/.locals 선언이 없어 p/v 별칭을 결정할 수 없음")
        prev = _smali_reg_prev(reg)
        return {reg}, ({prev} if prev else set())

    kind, num = m_reg[1], int(m_reg[2])
    v_idx = num if kind == "v" else locals_count + num
    aliases = {f"v{v_idx}"}
    if 0 <= v_idx - locals_count < ins:
        aliases.add(f"p{v_idx - locals_count}")
    prev_aliases = set()
    if v_idx > 0:
        prev_v = v_idx - 1
        prev_aliases.add(f"v{prev_v}")
        if 0 <= prev_v - locals_count < ins:
            prev_aliases.add(f"p{prev_v - locals_count}")
    return aliases, prev_aliases


_SMALI_CLOBBER_RE = re.compile(
    r"^(move(?:-[\w/-]+|/\w+)?|sget(?:-[\w-]+)?|iget(?:-[\w-]+)?|aget(?:-[\w-]+)?|"
    r"const(?:/[\w-]+|-[\w/-]+)?|new-instance|new-array|array-length|instance-of|"
    r"neg-(?:int|long|float|double)|not-(?:int|long)|"
    r"(?:int|long|float|double)-to-(?:int|long|float|double|byte|char|short)|"
    r"(?:add|sub|rsub|mul|div|rem|and|or|xor|shl|shr|ushr)-(?:int|long|float|double)(?:/(?:2addr|lit16|lit8))?|"
    r"cmp(?:l|g)-(?:float|double)|cmp-long)\s+(\w+)\b"
)


SMALI_LABEL = r"(:[A-Za-z0-9_$-]+)"


def _smali_split_leading_labels(line):
    """줄 앞의 하나 이상의 ':label' 토큰을 분리해 (labels_list, rest_instruction)을 돌려준다."""
    s = line.strip()
    found = []
    while True:
        m = re.match(rf"^{SMALI_LABEL}(?:\s+(.*))?$", s)
        if not m:
            break
        found.append(m[1])
        s = (m[2] or "").strip()
    return found, s


def _smali_reg_write(line, reg_aliases, prev_aliases=(), cross_prefix=None):
    """smali 명령이 reg_aliases(또는 미지 .locals의 반대 접두 레지스터)를 덮어쓰면 ('const', val) 또는 ('clobber', opcode)를 돌려준다."""
    _, s = _smali_split_leading_labels(line)
    if not s or s.startswith("."):
        return None
    cm = re.match(r'^const-string(?:/jumbo)?\s+(\w+),\s*"((?:\\.|[^"\\])*)"\s*$', s)
    if cm:
        if cm[1] in reg_aliases:
            return ("const", cm[2])
        if cross_prefix and re.fullmatch(rf"{cross_prefix}\d+", cm[1]):
            return ("clobber", "const-string")
        return None
    cm_any = re.match(r"^const-string(?:/jumbo)?\s+(\w+)\b", s)
    if cm_any:
        if cm_any[1] in reg_aliases or (cross_prefix and re.fullmatch(rf"{cross_prefix}\d+", cm_any[1])):
            return ("clobber", "const-string")
        return None
    wm = _SMALI_CLOBBER_RE.match(s)
    if wm:
        op, dst = wm[1], wm[2]
        if dst in reg_aliases:
            return ("clobber", op)
        if cross_prefix and re.fullmatch(rf"{cross_prefix}\d+", dst):
            return ("clobber", op)
        is_wide_dst = "-wide" in op or (
            not op.startswith("cmp") and bool(re.search(r"-(?:long|double)(?:/2addr)?$", op))
        )
        if is_wide_dst and dst in prev_aliases:
            return ("clobber", op)
    return None


def _smali_blocks(source):
    """소스를 (start_lineno, lines, is_method) 목록으로 분할한다."""
    lines = source.splitlines()
    blocks = []
    cur_lines = []
    cur_start = 1
    in_method = False
    for idx, line in enumerate(lines, 1):
        stripped = line.strip()
        if stripped.startswith(".method "):
            if cur_lines:
                blocks.append((cur_start, cur_lines, False))
            cur_lines = [line]
            cur_start = idx
            in_method = True
        elif stripped.startswith(".end method") and in_method:
            cur_lines.append(line)
            blocks.append((cur_start, cur_lines, True))
            cur_lines = []
            cur_start = idx + 1
            in_method = False
        else:
            if not cur_lines:
                cur_start = idx
            cur_lines.append(line)
    if cur_lines:
        blocks.append((cur_start, cur_lines, in_method))
    return blocks


def check_smali(source):
    """smali .method/.smali.inc 전체 범위에서 p/v 별칭·외부 진입 라벨·인라인 ':label <insn>'·후방 분기·덮어쓰기를 포함해 도달 정의를 분석한다."""
    if "Landroid/os/SystemProperties;->set(" not in source:
        return
    for start_lineno, raw_lines, is_method in _smali_blocks(source):
        clean = [_smali_strip_comment(line) for line in raw_lines]
        call_indices = [
            i for i, line in enumerate(clean) if "Landroid/os/SystemProperties;->set(" in line
        ]
        if not call_indices:
            continue
        n = len(clean)
        # 1) .packed-switch / .sparse-switch / .array-data 데이터 영역과 데이터 테이블 라벨을 먼저 식별한다.
        data_lines = set()
        data_label_indices = set()
        switch_blocks = []
        i = 0
        while i < n:
            inline_lbls, s = _smali_split_leading_labels(clean[i])
            if s.startswith((".packed-switch", ".sparse-switch", ".array-data")):
                is_switch_data = s.startswith((".packed-switch", ".sparse-switch"))
                end_dir = ".end " + s.split()[0][1:]
                data_label = inline_lbls[-1] if inline_lbls else None
                if data_label:
                    data_label_indices.add(i)
                else:
                    for k in range(i - 1, -1, -1):
                        ks = clean[k].strip()
                        if not ks:
                            continue
                        if re.fullmatch(SMALI_LABEL, ks):
                            data_label = ks
                            data_label_indices.add(k)
                        break
                body_indices = []
                data_lines.add(i)
                i += 1
                while i < n and not clean[i].strip().startswith(end_dir):
                    data_lines.add(i)
                    if is_switch_data:
                        body_indices.append(i)
                    i += 1
                if i < n:
                    data_lines.add(i)
                if is_switch_data:
                    switch_blocks.append((data_label, body_indices))
            i += 1

        # 2) 데이터 영역 밖의 실제 코드 라벨 정의(단독 ':label' 및 인라인 ':label <insn>' 모두)를 수집한다.
        labels = {}
        for i, line in enumerate(clean):
            if i in data_lines:
                continue
            leading_lbls, _rest = _smali_split_leading_labels(line)
            for lbl in leading_lbls:
                labels[lbl] = i

        # 3) switch 데이터 테이블 대상 라벨을 해결한다(미해결 라벨은 fail-closed).
        switch_targets = {}
        for data_label, body_indices in switch_blocks:
            targets = []
            for idx in body_indices:
                entry = clean[idx].strip()
                if not entry:
                    continue
                tm = re.search(rf"{SMALI_LABEL}\s*$", entry)
                if not tm or tm[1] not in labels:
                    raise ValueError(
                        f"{start_lineno + idx}: smali 스위치 대상 라벨을 찾을 수 없음: {entry}"
                    )
                targets.append(labels[tm[1]])
            if data_label:
                switch_targets[data_label] = targets

        # CFG 후속 간선 구축(인라인 ':label <insn>' 포함, 미해결 분기/스위치 대상은 fail-closed)
        succ = [[] for _ in range(n)]
        explicit_targets = set()
        for i, line in enumerate(clean):
            if i in data_lines:
                continue
            _, s = _smali_split_leading_labels(line)
            if re.match(r"^goto(?:/16|/32)?\b", s):
                gm = re.match(rf"^goto(?:/16|/32)?\s+{SMALI_LABEL}\s*$", s)
                if not gm or gm[1] not in labels:
                    raise ValueError(f"{start_lineno + i}: smali goto 대상 라벨을 찾을 수 없음: {s}")
                tgt = labels[gm[1]]
                succ[i].append(tgt)
                explicit_targets.add(tgt)
                continue
            if re.match(r"^if-(?:eq|ne|lt|ge|gt|le)z?\b", s):
                im = re.match(rf"^if-(?:eq|ne|lt|ge|gt|le)z?\s+.*,\s*{SMALI_LABEL}\s*$", s)
                if not im or im[1] not in labels:
                    raise ValueError(f"{start_lineno + i}: smali 분기 대상 라벨을 찾을 수 없음: {s}")
                if i + 1 < n:
                    succ[i].append(i + 1)
                tgt = labels[im[1]]
                succ[i].append(tgt)
                explicit_targets.add(tgt)
                continue
            if re.match(r"^(?:packed|sparse)-switch\b", s):
                sm = re.match(rf"^(?:packed|sparse)-switch\s+\w+,\s*{SMALI_LABEL}\s*$", s)
                if not sm or sm[1] not in switch_targets:
                    raise ValueError(f"{start_lineno + i}: smali 스위치 테이블을 찾을 수 없음: {s}")
                if i + 1 < n:
                    succ[i].append(i + 1)
                for tgt in switch_targets[sm[1]]:
                    succ[i].append(tgt)
                    explicit_targets.add(tgt)
                continue
            if re.match(r"^(?:return(?:-void|-wide|-object)?|throw)\b", s):
                continue
            if i + 1 < n:
                succ[i].append(i + 1)

        # .catch / .catchall 예외 핸들러 간선 추가(미해결 라벨 및 역전 범위 lo > hi는 fail-closed)
        for i, line in enumerate(clean):
            _, s_catch = _smali_split_leading_labels(line)
            if not re.match(r"^\.catch(?:all)?\b", s_catch):
                continue
            cm = re.search(
                rf"^\.catch(?:all)?\s+.*?\{{{SMALI_LABEL}\s*\.\.\s*{SMALI_LABEL}\}}\s+{SMALI_LABEL}\s*$",
                s_catch,
            )
            if not cm or cm[1] not in labels or cm[2] not in labels or cm[3] not in labels:
                raise ValueError(f"{start_lineno + i}: smali catch 라벨을 찾을 수 없음: {line.strip()}")
            lo, hi, handler = labels[cm[1]], labels[cm[2]], labels[cm[3]]
            if lo > hi:
                raise ValueError(f"{start_lineno + i}: smali catch 범위가 역전됨: {line.strip()}")
            explicit_targets.add(handler)
            for k in range(lo, hi + 1):
                if handler not in succ[k]:
                    succ[k].append(handler)

        # 외부 진입 가능 라벨을 보수적으로 시드한다:
        # - .smali.inc 스니펫(not is_method): 내부 분기/catch 대상이 아닌 모든 비-데이터 라벨은 호스트 진입점일 수 있다.
        # - .method 블록: 진입 차수(indegree)가 0인 비-데이터 라벨도 보수적으로 시드한다.
        indegree = [0] * n
        for u in range(n):
            for v in succ[u]:
                indegree[v] += 1
        entry_seeds = {0}
        for lbl_idx in labels.values():
            if lbl_idx in data_label_indices:
                continue
            if (not is_method and lbl_idx not in explicit_targets) or indegree[lbl_idx] == 0:
                entry_seeds.add(lbl_idx)

        for call_idx in call_indices:
            lineno = start_lineno + call_idx
            registers = re.search(r"invoke-static(?:/range)?\s+\{(\w+)(?:,|\s+\.\.)", clean[call_idx])
            if not registers:
                raise ValueError(f"{lineno}: smali 쓰기 이름 레지스터를 결정할 수 없음")
            reg = registers[1]
            try:
                reg_aliases, prev_aliases = _smali_method_reg_aliases(clean, reg, is_method)
            except ValueError as err:
                raise ValueError(f"{lineno}: {err}") from err
            # .method 래퍼가 없는 .smali.inc 스니펫은 호스트 .locals를 알 수 없으므로 p*<->v* 교차 쓰기를 보수적으로 clobber 처리한다.
            cross_prefix = None
            if not is_method and re.fullmatch(r"[vp]\d+", reg):
                cross_prefix = "p" if reg.startswith("v") else "v"
            writes = [_smali_reg_write(line, reg_aliases, prev_aliases, cross_prefix=cross_prefix) for line in clean]
            in_defs = [set() for _ in range(n)]
            out_defs = [set() for _ in range(n)]
            worklist = []
            for seed in sorted(entry_seeds):
                in_defs[seed] = {("entry", "entry")}
                worklist.append(seed)
            while worklist:
                u = worklist.pop()
                if not in_defs[u]:
                    new_out = set()
                elif writes[u] is not None:
                    new_out = {writes[u]}
                else:
                    new_out = set(in_defs[u])
                if new_out != out_defs[u]:
                    out_defs[u] = new_out
                    for v in succ[u]:
                        if not new_out <= in_defs[v]:
                            in_defs[v] |= new_out
                            worklist.append(v)

            reaching = in_defs[call_idx]
            if not reaching:
                raise ValueError(f"{lineno}: smali 쓰기 이름을 결정할 수 없음")
            for kind, payload in sorted(reaching):
                if kind == "clobber":
                    raise ValueError(f"{lineno}: smali 쓰기 이름 레지스터 {reg}이(가) {payload}로 덮어써짐")
                if kind == "entry":
                    raise ValueError(f"{lineno}: smali 쓰기 이름을 결정할 수 없음")
                try:
                    check(payload)
                except ValueError as err:
                    raise ValueError(f"{lineno}: {err}") from err


def _py_const_text(node):
    if isinstance(node, ast.Constant):
        if isinstance(node.value, str):
            return node.value
        if isinstance(node.value, bytes):
            return node.value.decode("utf-8", "replace")
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        left = _py_const_text(node.left)
        right = _py_const_text(node.right)
        if left is not None and right is not None:
            return left + right
    return None


def check_python_argv(source):
    tree = ast.parse(source)
    setters = re.compile(SHELL_SET + "$")
    wrappers = {"shell", "toolbox", "env", "sudo", "su", "/system/bin/env", "/system/bin/toolbox", "/system/xbin/su"}
    for node in ast.walk(tree):
        if not isinstance(node, (ast.List, ast.Tuple)):
            continue
        for i, item in enumerate(node.elts):
            item_text = _py_const_text(item)
            if item_text is None or not setters.fullmatch(item_text):
                continue
            # argv[0] 또는 adb shell/toolbox/env/sudo/su 하위 명령. ELF 함수 이름 테이블은 실행 인수가 아니다.
            if i:
                has_wrapper = any(
                    _py_const_text(prev) in wrappers
                    for prev in node.elts[:i]
                )
                if not has_wrapper:
                    continue
            if i + 1 == len(node.elts):
                raise ValueError(f"{node.lineno}: Python argv 쓰기 이름을 결정할 수 없음")
            next_text = _py_const_text(node.elts[i + 1])
            if next_text is None:
                raise ValueError(f"{node.lineno}: Python argv 쓰기 이름을 결정할 수 없음")
            check(next_text)


def check_api(path, source, constants, frames=None, type_fields=None, type_registry=None):
    owner = path.stem
    is_java = path.suffix == ".java"
    if is_java and frames is None:
        frames = _java_brace_frames(source)
    if is_java and type_fields is None:
        type_fields = _java_extract_type_fields(source, frames)
    calls = [m.end() for m in API_CALL.finditer(source)]
    # 아래 두 Java 헬퍼는 리플렉션으로 SystemProperties.set을 호출한다.
    wrapper = r"\b(?:DanpungClimate\.setProp|CpLayoutDiag\.setSystemProp)"
    if owner == "DanpungClimate":
        wrapper += r"|(?<![\w.])setProp"
    if owner == "CpLayoutDiag":
        wrapper += r"|(?<![\w.])(?:prop|post|write)"
    calls.extend(m.end() for m in re.finditer(rf"(?:{wrapper})\s*\(\s*", source)
                 if not source.startswith("String ", m.end()))
    if is_java and re.search(r"\bimport\s+static\s+(?:android\.os\.)?SystemProperties\s*\.\s*(?:set|\*)\s*;", source):
        for sm in re.finditer(r"(?<![.\w])set\s*\(\s*", source):
            if source.startswith("String ", sm.end()):
                continue
            # 메서드 선언('void set(...)', 'GoodBuilder set(int x) { ... }', 'List<T> set(...) throws ...')은 제외한다.
            if re.search(
                r"(?<![.\w])(?!(?:return|throw|case|yield|else|do)\b)[A-Za-z_][\w$.]*(?:\s*<[^>;{}]*>)?(?:\s*\[\s*\])*\s+$",
                source[max(0, sm.start() - 96):sm.start()],
            ):
                continue
            open_p = source.find("(", sm.start())
            close_p = _java_balanced_parens(source, open_p) if open_p != -1 else -1
            if close_p != -1 and re.match(r"\s*(?:throws\b[^{;]*|\{)", source[close_p + 1:]):
                continue
            calls.append(sm.end())
    for pos in calls:
        expr = source[pos:].split(",", 1)[0].strip()
        # 키 전달만 하는 기존 메서드도 호출자가 넘기는 이름을 위에서 검사한다.
        if owner in {"CpLayoutDiag", "DanpungClimate"} and expr in {"key", "next[0]"}:
            methods = re.findall(r'\b(?:static\s+)?void\s+(\w+)\([^)]*\)\s*(?:throws \w+\s*)?\{', source[:pos])
            if methods and (owner, methods[-1], expr) in {
                ("DanpungClimate", "setProp", "key"),
                ("CpLayoutDiag", "setSystemProp", "key"),
                ("CpLayoutDiag", "prop", "key"),
                ("CpLayoutDiag", "run", "next[0]"),
                ("CpLayoutDiag", "write", "key"),
            }:
                continue
        expressions = [expr]
        if expr == "p.key" and owner == "DanpungGuide":
            expressions = re.findall(r"\bnew Pub\([^,]*,\s*([^)]*)\)", source)
        if not expressions:
            raise ValueError(f"빈 쓰기 이름 집합: {expr}")
        for value in expressions:
            if is_java:
                for candidate in _resolve_java_expr(
                    value, owner, pos, source, constants, frames, type_fields, type_registry=type_registry
                ):
                    check(candidate)
            else:
                parts = []
                for token in re.split(r"\s*\+\s*", value):
                    literal = re.fullmatch(r'(?:b|u8|u|U|L)?"([^"\\]*)"', token)
                    raw_lit = None if literal else re.fullmatch(
                        r'(?:u8|u|U|L)?R"([^\s()\\]{0,16})\(([\s\S]*?)\)\1"', token
                    )
                    if literal:
                        parts.append([literal[1]])
                    elif raw_lit:
                        parts.append([raw_lit[2]])
                    else:
                        key = token if "." in token else owner + "." + token
                        if key not in constants or constants[key] is None:
                            raise ValueError(f"{source.count(chr(10), 0, pos)+1}: 분석되지 않은 쓰기 이름 {expr}")
                        parts.append([constants[key]])
                for combination in itertools.product(*parts):
                    check("".join(combination))


def tree_sources(root):
    for folder in SCAN:
        for directory, subdirs, files in os.walk(root / folder):
            subdirs[:] = [d for d in subdirs if d not in {"target", "__pycache__", ".git"}]
            for filename in files:
                path = Path(directory) / filename
                raw = path.read_bytes()
                if b"\0" in raw or path.suffix in {".md", ".txt"}:
                    continue
                yield path.relative_to(root), raw.decode("utf-8", errors="replace")


def scan(files, file_only):
    sources = {}
    constants = {}
    java_frames = {}
    java_type_fields = {}
    java_type_registry = {}
    for path, source in files:
        if path.parts[0] not in SCAN:
            continue
        if path.suffix == ".java":
            source = code_only(source)
            frames = _java_brace_frames(source)
            tfields = _java_extract_type_fields(source, frames)
            java_frames[path] = frames
            java_type_fields[path] = tfields
            _java_register_types(frames, tfields, java_type_registry)
            for k, v in _java_extract_class_constants(path.stem, source, frames, tfields).items():
                if v is None or (k in constants and constants[k] != v):
                    constants[k] = None
                else:
                    constants[k] = v
        sources[path] = source
    errors = []
    for path, source in sources.items():
        try:
            if path.name == "NEMESIS.data":
                check_descriptor(source)
            elif path.suffix in {".sh", ".rc"} or source.startswith(("#!/system/bin/sh", "#!/bin/sh")):
                check_shell(source, file_only)
            else:
                if path.suffix in {".c", ".h", ".cpp"}:
                    source = code_only(source)
                elif path.suffix == ".rs":
                    source = code_only(source, rust=True)
                frames = java_frames.get(path)
                tfields = java_type_fields.get(path)
                check_api(
                    path, source, constants, frames=frames, type_fields=tfields,
                    type_registry=java_type_registry if path.suffix == ".java" else None,
                )
                # 도구가 argv 배열이나 셸 문자열, Rust Command로 생성하는 명령도 검사한다.
                if path.suffix == ".py":
                    check_python_argv(source)
                rust_spans = None
                if path.suffix == ".rs":
                    rust_spans = check_rust_command(source, path=path)
                check_string_setprop(
                    path,
                    source,
                    constants,
                    frames=frames,
                    type_fields=tfields,
                    rust_validated_spans=rust_spans,
                    type_registry=java_type_registry if path.suffix == ".java" else None,
                )
                check_smali(source)
                if path.name == "pcm_write.S":
                    # ARM의 property_call은 r0에 property 레이블의 .asciz를 넘긴다.
                    label = re.search(r"adr\s+r0,(\w+)\s*\n[^\n]*\nproperty_call:", source)
                    if not label:
                        raise ValueError("property_call의 r0 인수를 찾지 못함")
                    key = re.search(rf'^{label[1]}:\s*\.asciz "([^"]+)"', source, re.M)
                    if not key:
                        raise ValueError("property_call의 문자열을 찾지 못함")
                    check(key[1])
        except ValueError as error:
            errors.append(f"{path.as_posix()}: {error}")
    return errors


class PropNameLength(unittest.TestCase):
    def test_dcore_checked_toolbox_fallback(self):
        source = (ROOT / DCORE_PROP).read_text("utf-8")
        self.assertEqual(scan([(DCORE_PROP, source)], {}), [])
        for old, new in (
            ("name.len() > 31", "name.len() > 32"),
            ("if name == d_common::hub::KEY", "let name = value;\n        if name == d_common::hub::KEY"),
            ("check(name)?;\n    if value.len()", "let _ = check(name);\n    if value.len()"),
            ("if tool(\"setprop\")", "let name = value;\n            if tool(\"setprop\")"),
            (".args([name, value])", ".args([value, name])"),
            (".args([name, value])", ".arg(value).args([name, value])"),
            ("cmd.into()", "cmd.into_iter().next().unwrap()"),
            ("Err(io::Error::other(\"setprop\"))", "Err(f(\"setprop\"))"),
        ):
            with self.subTest(mutation=new):
                self.assertIn(old, source)
                self.assertTrue(scan([(DCORE_PROP, source.replace(old, new))], {}))

    def test_process_source_allows_only_literal_suffixes_and_null(self):
        path = Path("src/kr-lanes/DanpungStandard.java")
        source = (ROOT / path).read_text("utf-8")
        self.assertEqual(scan([(path, source)], {}), [])
        for expr in ("test", "other()", '"' + "x" * 32 + '"'):
            with self.subTest(expr=expr):
                changed = source.replace('return "aa";', f"return {expr};")
                self.assertNotEqual(changed, source)
                self.assertTrue(scan([(path, changed)], {}))

    def test_all_repository_writes(self):
        settings = tomllib.loads((ROOT / "src/d-native/schema/danpung_contract.toml").read_text("utf-8"))["settings"]
        check_settings(settings)
        file_only = {key: name for key, name in settings["retired"].items() if name in settings["file_cleanup_only"]}
        errors = scan(tree_sources(ROOT), file_only)
        self.assertFalse(errors, "\n" + "\n".join(errors))

    def test_generated_install_descriptor(self):
        source = package_format.render_inner_descriptor("test", [], [], [], "test", "")
        check_descriptor(source.decode("utf-8"))

    def test_31_byte_boundary_and_read_only_names(self):
        name = "p" * 32
        for command in ("setprop", "ll_setprop", "ls_setprop", "ll_setprop_checked", "ls_setprop_checked", "prop_set"):
            with self.subTest(command=command):
                check_shell(f'getprop {name}\n{command} "{name[:-1]}" 1', {})
                with self.assertRaisesRegex(ValueError, "32 B"):
                    check_shell(f'{command} "{name}" 1', {"old": name})
        with self.assertRaisesRegex(ValueError, "32 B"):
            check_shell(f'p="{name}"\nsetprop "$p" 1', {})
        for setter in ("SystemProperties.set", "__system_property_set"):
            with self.subTest(setter=setter), self.assertRaisesRegex(ValueError, "32 B"):
                check_api(Path("Probe.java"), f'{setter}(\n KEY + "x", value);', {"Probe.KEY": name[:-1]})
        with self.assertRaisesRegex(ValueError, "32 B"):
            check_descriptor(f"[prop.1]\nkey={name}\nvalue=1\n")
        base = dict(public={}, retired={"old": name}, file_cleanup_only=[name], cleanup_alias="old.alias")
        check_settings(base)
        for change in (dict(public={"new": name}), dict(file_cleanup_only=[]), dict(cleanup_alias=name)):
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "32 B"):
                check_settings(dict(base, **change))

    def test_shell_reassignment_invalidates_name_and_length_proof(self):
        long_name = "p" * 32
        for value in (long_name, "$unknown"):
            with self.subTest(value=value):
                cases = (
                    f'p=short\np={value}; setprop "$p" 1',
                    f'PROPS="short"\nPROPS="{value}"\nfor p in $PROPS; do\nsetprop "$p" 1\ndone',
                    f'for p in short; do\np={value}; setprop "$p" 1\ndone',
                    f'll_setprop_checked() {{\nlocal _prop=$1\n_prop={value}; setprop "$_prop" 1\n}}',
                    f'p=$1\n[ "${{#p}}" -le 31 ] || return 1\np={value}; setprop "$p" 1',
                )
                for code in cases:
                    with self.subTest(code=code), self.assertRaises(ValueError):
                        check_shell(code, {})

    def test_blindspot1_shell_brace_depth_and_dynamic_rebind(self):
        # 긍정: 함수 안의 중첩 '{ ... } 2>/dev/null < "$f"'는 함수 스코프를 닫지 않는다.
        check_shell(
            'good_fn() {\n'
            '    local _p=sys.danpung.ok\n'
            '    {\n'
            '        echo hi\n'
            '    } 2>/dev/null < /dev/null\n'
            '    setprop "$_p" 1\n'
            '} 2>/dev/null\n',
            {},
        )
        # 긍정: read 뒤에 명시적 case 허용 목록이 오면 허용된다.
        check_shell(
            'while IFS="=" read -r _k _v; do\n'
            '    case "$_k" in persist.danpung.ok) ;; *) continue ;; esac\n'
            '    setprop "$_k" 1\n'
            'done < /tmp/x\n',
            {},
        )
        # 부정: '} 2>/dev/null < ...'로 함수가 끝난 뒤의 호출은 함수 내부의 가드·지역 변수를 물려받을 수 없다.
        negative_cases = {
            "func_close_with_redir_leaks_var": (
                'f() {\n'
                '    local _p=short\n'
                '    [ "${#_p}" -le 31 ] || return 1\n'
                '} 2>/dev/null < /dev/null\n'
                'setprop "$_p" 1\n'
            ),
            "func_close_same_line_setprop": (
                'll_setprop_checked() {\n'
                '    local _prop=$1\n'
                '} 2>/dev/null; setprop "$_prop" 1\n'
            ),
            "read_rebind_after_static": 'p=short\nread -r p < /tmp/x\nsetprop "$p" 1\n',
            "read_rebind_after_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    IFS="=" read -r a p < /tmp/x\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "set_A_rebind_after_static": f'p=short\nset -A p "{"p" * 32}"\nsetprop "$p" 1\n',
            "set_A_rebind_after_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    set -f -A p -- "$2"\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "closed_for_rebind_after_static": 'p=short\nfor p in $UNKNOWN; do :; done\nsetprop "$p" 1\n',
            "for_without_in_positional": 'for p; do\n    setprop "$p" 1\ndone\n',
            "eval_rebind_after_static": 'p=short\neval "p=$BAD"\nsetprop "$p" 1\n',
            "eval_rebind_after_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    eval "$CMD"\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "eval_rebind_inside_for": 'for p in short; do\n    eval "p=$BAD"\n    setprop "$p" 1\ndone\n',
            "collection_read_rebind": 'PROPS="short"\nread -r PROPS < /tmp/x\nfor p in $PROPS; do\n    setprop "$p" 1\ndone\n',
            "collection_set_A_rebind": f'PROPS="short"\nset -A PROPS "{"p" * 32}"\nfor p in $PROPS; do\n    setprop "$p" 1\ndone\n',
            "append_rebind": 'p=short\np+=xxxxxxxxxxxxxxxxxxxxxxxxxxx\nsetprop "$p" 1\n',
        }
        for label, code in negative_cases.items():
            with self.subTest(case=label), self.assertRaises(ValueError):
                check_shell(code, {})

    def test_blindspot2_java_shadowing_string_setprop_and_rust_command(self):
        long_name = "p" * 32
        # 긍정: 가려지지 않은 클래스 상수, 로컬 final 리터럴, 안전한 문자열 setprop, 안전한 Rust Command.
        good_files = {
            "src/GoodConst.java": (
                'class GoodConst {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run() {\n'
                '        if (true) { String KEY = "inner_only"; }\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/GoodLocalFinal.java": (
                'class GoodLocalFinal {\n'
                '    void run() {\n'
                '        final String K = "sys.danpung.ok";\n'
                '        SystemProperties.set(K, "1");\n'
                '        String cmd = "sh -c \\"setprop " + K + " 1\\"";\n'
                '    }\n'
                '}\n'
            ),
            "src/good_cmd.rs": (
                'use std::process::Command;\n'
                'const PROP: &\'static str = "sys.danpung.ok";\n'
                'fn ok<\'a>(_s: &\'a str) {\n'
                '    let _ = Command::new("setprop").arg(PROP).arg("1").status();\n'
                '    let mut c = Command::new("/system/bin/setprop");\n'
                '    c.args(["sys.danpung.ok2", "0"]);\n'
                '}\n'
            ),
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in good_files.items()), {}), [])

        # 부정: Java 가림·재대입·지역상수 누출·문자열 리터럴 setprop + Rust Command::new("setprop")
        bad_files = {
            "src/ShadowLocal.java": (
                'class ShadowLocal {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run() {\n'
                '        String KEY = "sys.danpung.ok";\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/ShadowParam.java": (
                'class ShadowParam {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(String KEY) {\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/ShadowBracelessFor.java": (
                'class ShadowBracelessFor {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(String[] keys) {\n'
                '        for (String KEY : keys)\n'
                '            SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/ShadowFinalDyn.java": (
                'class ShadowFinalDyn {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(String arg) {\n'
                '        final String KEY = arg;\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/ShadowReassign.java": (
                'class ShadowReassign {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(String arg) {\n'
                '        for (int i = 0; i < 2; i++) {\n'
                '            SystemProperties.set(KEY, "1");\n'
                '            KEY = arg;\n'
                '        }\n'
                '    }\n'
                '}\n'
            ),
            "src/LocalFinalLeak.java": (
                'class LocalFinalLeak {\n'
                '    void a() { final String KEY = "sys.danpung.ok"; }\n'
                '    void b(String KEY) { SystemProperties.set(KEY, "1"); }\n'
                '}\n'
            ),
            "src/LocalFinalLong.java": (
                'class LocalFinalLong {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run() {\n'
                f'        final String KEY = "{long_name}";\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/JavaShellStringLong.java": (
                'class JavaShellStringLong {\n'
                f'    void run() {{ String c = "echo ok && setprop {long_name} 1"; }}\n'
                '}\n'
            ),
            "src/JavaShellStringConcatDyn.java": (
                'class JavaShellStringConcatDyn {\n'
                '    void run(String k) { String c = "sh -c \'setprop " + k + " 1\'"; }\n'
                '}\n'
            ),
            "src/JavaProcessBuilderDyn.java": (
                'class JavaProcessBuilderDyn {\n'
                '    void run(String k) { new ProcessBuilder("/system/bin/setprop", k, "1"); }\n'
                '}\n'
            ),
            "src/rust_cmd_long.rs": (
                'use std::process::Command;\n'
                'fn bad<\'a>(_x: &\'a str) {\n'
                f'    let _ = Command::new("setprop").arg("{long_name}").arg("1");\n'
                '}\n'
            ),
            "src/rust_cmd_args_long.rs": (
                'use std::process::Command;\n'
                'fn bad() {\n'
                f'    let _ = Command::new("/system/bin/setprop").args(&["{long_name}", "1"]);\n'
                '}\n'
            ),
            "src/rust_cmd_bound_dyn.rs": (
                'use std::process::Command;\n'
                'fn bad(key: &str) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    cmd.arg(key).arg("1");\n'
                '}\n'
            ),
            "src/rust_cmd_shadowed_const.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'fn bad(KEY: &str) {\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_cmd_adb_long.rs": (
                'use std::process::Command;\n'
                'fn bad() {\n'
                f'    let _ = Command::new("adb").args(["shell", "setprop", "{long_name}", "1"]);\n'
                '}\n'
            ),
        }
        for rel, src in bad_files.items():
            with self.subTest(file=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

    def test_blindspot3_smali_full_method_branches_and_clobbers(self):
        long_name = "p" * 32
        # 긍정 1: 호출 뒤 후방 분기 없이 v0를 긴 로그 문자열로 재사용하는 정상 메서드.
        check_smali(
            '.method static ok()V\n'
            '    .registers 2\n'
            '    const-string v0, "sys.danpung.ok"\n'
            '    const-string v1, "1"\n'
            '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            '    const-string v0, "this log message is intentionally longer than thirty one bytes"\n'
            '    invoke-static {v0, v1}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I\n'
            '    return-void\n'
            '.end method\n'
        )
        # 긍정 2: 분기 양쪽 모두 31바이트 이하 정적 const-string으로 적재하고 합류.
        check_smali(
            '.method static okBranch(I)V\n'
            '    .registers 3\n'
            '    if-eqz p0, :alt\n'
            '    const-string v0, "sys.danpung.a"\n'
            '    goto :call\n'
            '    :alt\n'
            '    const-string v0, "sys.danpung.b"\n'
            '    :call\n'
            '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            '    return-void\n'
            '.end method\n'
        )
        # 긍정 3: 덮어쓰기가 const-string 이전에 일어나고 우회 분기가 없는 경우.
        check_smali(
            '.method static okRedef(Ljava/lang/String;)V\n'
            '    .registers 3\n'
            '    move-object v0, p0\n'
            '    const-string v0, "sys.danpung.ok"\n'
            '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            '    return-void\n'
            '.end method\n'
        )

        # 부정: 후방 분기·전방+후방 점프·각종 레지스터 덮어쓰기(move*/sget*/iget*/aget*/move-result*)
        bad_cases = {
            "backward_branch_long_const": (
                '.method static badLoop()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    :loop\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                f'    const-string v0, "{long_name}"\n'
                '    goto :loop\n'
                '.end method\n'
            ),
            "forward_then_backward_long_const": (
                '.method static badJump()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    goto :load\n'
                '    :call\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '    :load\n'
                f'    const-string v0, "{long_name}"\n'
                '    goto :call\n'
                '.end method\n'
            ),
            "backward_branch_clobber": (
                '.method static badLoopClobber(Ljava/lang/String;)V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    :loop\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    move-object v0, p0\n'
                '    goto :loop\n'
                '.end method\n'
            ),
            "clobber_move_object": (
                '.method static bad(Ljava/lang/String;)V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    move-object v0, p0\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "clobber_move_from16": (
                '.method static bad()V\n'
                '    .registers 20\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    move-object/from16 v0, v18\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "clobber_sget_object": (
                '.method static bad()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    sget-object v0, LProbe;->KEY:Ljava/lang/String;\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "clobber_iget_object": (
                '.method bad()V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    iget-object v0, p0, LProbe;->key:Ljava/lang/String;\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "clobber_aget_object": (
                '.method static bad([Ljava/lang/String;)V\n'
                '    .registers 4\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    aget-object v0, p0, v2\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "clobber_move_result_object": (
                '.method static bad()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    invoke-static {}, LProbe;->nextKey()Ljava/lang/String;\n'
                '    move-result-object v0\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "bypass_branch_missing_const": (
                '.method static bad(I)V\n'
                '    .registers 3\n'
                '    if-eqz p0, :skip\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    :skip\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
        }
        for label, smali in bad_cases.items():
            with self.subTest(case=label), self.assertRaises(ValueError):
                check_smali(smali)

    def test_blindspot_audit_regressions(self):
        """2차 감사에서 재현된 4개 사각지대(셸/Java/Rust/Smali) 우회 경로와 긍정 대조군을 모두 검증한다."""
        long_name = "p" * 32

        # 1) 셸: 최상위 { ... } 복합 그룹, 한 줄/닫힘 줄 함수, 함수 선언 너머 최상위 상태 유지, for 컬렉션 eval·타 함수 local
        check_shell(
            'PROPS="sys.danpung.ok sys.danpung.ok2"\n'
            'other() {\n'
            f'    local PROPS="{long_name}"\n'
            '}\n'
            'for p in $PROPS; do\n'
            '    setprop "$p" 1\n'
            'done\n',
            {},
        )
        check_shell(
            'p=sys.danpung.ok\n'
            'safe_helper() {\n'
            f'    local p="{long_name}"\n'
            '}\n'
            'safe_helper\n'
            'setprop "$p" 1\n',
            {},
        )
        shell_bypasses = {
            "global_var_clobbered_long_in_other_func": (
                'p=short\n'
                f'clobber() {{ p="{long_name}"; }}\n'
                'clobber\n'
                'setprop "$p" 1\n'
            ),
            "global_var_read_in_other_func": (
                'p=short\n'
                'clobber() { read -r p < /tmp/x; }\n'
                'clobber\n'
                'setprop "$p" 1\n'
            ),
            "global_var_eval_in_other_func": (
                'p=short\n'
                'clobber() { eval "$CMD"; }\n'
                'clobber\n'
                'setprop "$p" 1\n'
            ),
            "top_level_group_read": (
                'p=short\n'
                '{\n'
                '    read -r p < /tmp/x\n'
                '} 2>/dev/null\n'
                'setprop "$p" 1\n'
            ),
            "top_level_group_long_assign": (
                'p=short\n'
                '{\n'
                f'    p="{long_name}"\n'
                '}\n'
                'setprop "$p" 1\n'
            ),
            "top_level_group_eval": (
                'p=short\n'
                '{\n'
                '    eval "$CMD"\n'
                '}\n'
                'setprop "$p" 1\n'
            ),
            "top_level_group_set_A": (
                'p=short\n'
                '{\n'
                f'    set -A p "{long_name}"\n'
                '}\n'
                'setprop "$p" 1\n'
            ),
            "single_line_func_leaks_local": (
                'f() { local p=short; }\n'
                'setprop "$p" 1\n'
            ),
            "closing_line_func_leaks_local": (
                'f() {\n'
                '    local p=short; }\n'
                'setprop "$p" 1\n'
            ),
            "top_level_long_survives_func_decl": (
                f'p="{long_name}"\n'
                'helper() {\n'
                '    local q=short\n'
                '}\n'
                'setprop "$p" 1\n'
            ),
            "for_collection_eval_in_other_func": (
                'PROPS="short"\n'
                'mutate() {\n'
                '    eval "$CMD"\n'
                '}\n'
                'mutate\n'
                'for p in $PROPS; do\n'
                '    setprop "$p" 1\n'
                'done\n'
            ),
            "for_collection_unrelated_func_local": (
                'other() {\n'
                '    local PROPS="short"\n'
                '}\n'
                'for p in $PROPS; do\n'
                '    setprop "$p" 1\n'
                'done\n'
            ),
        }
        for label, code in shell_bypasses.items():
            with self.subTest(shell=label), self.assertRaises(ValueError):
                check_shell(code, {})

        # 2) Java: 닫힌 블록 뒤 지역 선언, 중첩 클래스 상수/가변 필드, 익명 클래스 매개변수, try-with-resources, 단독 setprop 결합/List.add
        java_good = {
            "src/GoodJavaConcatAndListAdd.java": (
                'import java.util.*;\n'
                'class GoodJavaConcatAndListAdd {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run() {\n'
                '        String a = "setprop" + " sys.danpung.ok 1";\n'
                '        String b = "setprop" + " " + KEY + " 1";\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add(KEY);\n'
                '        cmd.add("a very long property value that exceeds thirty one bytes");\n'
                '    }\n'
                '}\n'
            ),
            "src/GoodInnerOuterDistinct.java": (
                'class GoodInnerOuterDistinct {\n'
                '    static final String KEY = "sys.danpung.outer";\n'
                '    static class Inner {\n'
                '        static final String KEY = "sys.danpung.inner";\n'
                '        void run() { SystemProperties.set(KEY, "1"); }\n'
                '    }\n'
                '    void run() { SystemProperties.set(KEY, "1"); }\n'
                '}\n'
            ),
            "src/GoodClosedLambdaBeforeCall.java": (
                'import java.util.*;\n'
                'class GoodClosedLambdaBeforeCall {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(List<String> items) {\n'
                '        items.forEach(KEY -> hashCode());\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in java_good.items()), {}), [])

        java_bad = {
            "src/PostIfBlockDynShadow.java": (
                'class PostIfBlockDynShadow {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(boolean c, String dyn) {\n'
                '        if (c) { hashCode(); }\n'
                '        String KEY = dyn;\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/PostForBlockFinalLong.java": (
                'class PostForBlockFinalLong {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run() {\n'
                '        for (int i = 0; i < 1; i++) { hashCode(); }\n'
                f'        final String KEY = "{long_name}";\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/PostTryBlockDynShadow.java": (
                'class PostTryBlockDynShadow {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(String dyn) {\n'
                '        try { hashCode(); } catch (Exception e) { hashCode(); }\n'
                '        String KEY = dyn;\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/InnerLongBeforeOuterOk.java": (
                'class InnerLongBeforeOuterOk {\n'
                '    static class Inner {\n'
                f'        static final String KEY = "{long_name}";\n'
                '        void run() { SystemProperties.set(KEY, "1"); }\n'
                '    }\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '}\n'
            ),
            "src/InnerMutableShadowsOuter.java": (
                'class InnerMutableShadowsOuter {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    class Inner {\n'
                '        String KEY = "sys.danpung.ok";\n'
                '        void run() { SystemProperties.set(KEY, "1"); }\n'
                '    }\n'
                '}\n'
            ),
            "src/OuterMutablePollutedByInner.java": (
                'class OuterMutablePollutedByInner {\n'
                '    String KEY;\n'
                '    static class Inner {\n'
                '        static final String KEY = "sys.danpung.ok";\n'
                '    }\n'
                '    void run() { SystemProperties.set(KEY, "1"); }\n'
                '}\n'
            ),
            "src/AnonClassMethodParamShadow.java": (
                'class AnonClassMethodParamShadow {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run() {\n'
                '        Object r = new Object() {\n'
                '            void go(String KEY) { SystemProperties.set(KEY, "1"); }\n'
                '        };\n'
                '    }\n'
                '}\n'
            ),
            "src/TryResourceShadow.java": (
                'class TryResourceShadow {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run() throws Exception {\n'
                '        try (AutoCloseable a = null; AutoCloseable KEY = null) {\n'
                '            SystemProperties.set(KEY, "1");\n'
                '        }\n'
                '    }\n'
                '}\n'
            ),
            "src/StandaloneSetpropPlusDyn.java": (
                'class StandaloneSetpropPlusDyn {\n'
                '    void run(String dyn) throws Exception {\n'
                '        Runtime.getRuntime().exec("setprop" + " " + dyn + " 1");\n'
                '    }\n'
                '}\n'
            ),
            "src/StandaloneSetpropListAddDyn.java": (
                'import java.util.*;\n'
                'class StandaloneSetpropListAddDyn {\n'
                '    void run(String dyn) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add(dyn);\n'
                '        cmd.add("1");\n'
                '    }\n'
                '}\n'
            ),
            "src/StandaloneSetpropListAddBranchLong.java": (
                'import java.util.*;\n'
                'class StandaloneSetpropListAddBranchLong {\n'
                '    void run(boolean c) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        if (c) {\n'
                '            cmd.add("sys.danpung.ok");\n'
                '        } else {\n'
                f'            cmd.add("{long_name}");\n'
                '        }\n'
                '    }\n'
                '}\n'
            ),
            "src/StandaloneSetpropUnbound.java": (
                'class StandaloneSetpropUnbound {\n'
                '    void run() { String s = "setprop"; }\n'
                '}\n'
            ),
            "src/BracelessIfElseListAddLong.java": (
                'import java.util.*;\n'
                'class BracelessIfElseListAddLong {\n'
                '    void run(boolean c) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        if (c) cmd.add("sys.danpung.ok");\n'
                f'        else cmd.add("{long_name}");\n'
                '    }\n'
                '}\n'
            ),
            "src/LambdaExprParamShadow.java": (
                'import java.util.*;\n'
                'class LambdaExprParamShadow {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(List<String> items) {\n'
                '        items.forEach(KEY -> SystemProperties.set(KEY, "1"));\n'
                '    }\n'
                '}\n'
            ),
            "src/LambdaTypedExprParamShadow.java": (
                'import java.util.*;\n'
                'class LambdaTypedExprParamShadow {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(List<String> items) {\n'
                '        items.forEach((String KEY) -> SystemProperties.set(KEY, "1"));\n'
                '    }\n'
                '}\n'
            ),
            "src/LambdaBlockParamShadow.java": (
                'import java.util.*;\n'
                'class LambdaBlockParamShadow {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void run(Map<String, String> m) {\n'
                '        m.forEach((k, KEY) -> { SystemProperties.set(KEY, "1"); });\n'
                '    }\n'
                '}\n'
            ),
        }
        for rel, src in java_bad.items():
            with self.subTest(java=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

        # 3) Rust: pub(crate)/속성 매개변수, 문자 리터럴, for/if let/튜플 가림, if/else 분기 cmd.arg, 다중 mod 상수 충돌
        rust_good = {
            "src/good_branch_val.rs": (
                'use std::process::Command;\n'
                'fn ok(flag: bool) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    cmd.arg("sys.danpung.ok");\n'
                '    if flag {\n'
                '        cmd.arg("a very long property value exceeding thirty one bytes");\n'
                '    }\n'
                '    let mut cmd2 = Command::new("setprop");\n'
                '    if flag {\n'
                '        cmd2.arg("sys.danpung.ok1");\n'
                '    } else {\n'
                '        cmd2.arg("sys.danpung.ok2");\n'
                '    }\n'
                '    cmd2.arg("another very long property value exceeding thirty one bytes");\n'
                '}\n'
            ),
            "src/good_char_lit_and_mods.rs": (
                'mod a {\n'
                '    use std::process::Command;\n'
                '    const KEY: &str = "sys.danpung.a";\n'
                '    pub(crate) fn ok(c: char) {\n'
                '        if c == \'"\' || c == \'{\' || c == \'}\' { return; }\n'
                '        let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '        let _ = Command::new("env").args(["setprop", KEY, "1"]);\n'
                '    }\n'
                '}\n'
                'mod b {\n'
                f'    const KEY: &str = "{long_name}";\n'
                '}\n'
            ),
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in rust_good.items()), {}), [])

        rust_bad = {
            "src/rust_pub_crate_param.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'pub(crate) fn bad(KEY: &str) {\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_attr_parens_param.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                '#[inline(always)]\n'
                'fn bad(KEY: &str) {\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_char_lit_quote_desync.rs": (
                'use std::process::Command;\n'
                'fn bad(c: char) {\n'
                '    if c == \'"\' { return; }\n'
                f'    let _ = Command::new("setprop").arg("{long_name}").arg("1");\n'
                '}\n'
            ),
            "src/rust_for_shadow.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'fn bad(items: &[&str]) {\n'
                '    for KEY in items {\n'
                '        let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '    }\n'
                '}\n'
            ),
            "src/rust_if_let_shadow.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'fn bad(opt: Option<&str>) {\n'
                '    if let Some(KEY) = opt {\n'
                '        let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '    }\n'
                '}\n'
            ),
            "src/rust_tuple_let_shadow.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'fn bad(pair: (&str, &str)) {\n'
                '    let (_a, KEY) = pair;\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_branch_else_long.rs": (
                'use std::process::Command;\n'
                'fn bad(cond: bool) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    if cond {\n'
                '        cmd.arg("sys.danpung.ok");\n'
                '    } else {\n'
                f'        cmd.arg("{long_name}");\n'
                '    }\n'
                '    cmd.arg("1");\n'
                '}\n'
            ),
            "src/rust_multimod_const_collision.rs": (
                'mod a {\n'
                '    use std::process::Command;\n'
                f'    const KEY: &str = "{long_name}";\n'
                '    fn bad() {\n'
                '        let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '    }\n'
                '}\n'
                'mod b {\n'
                '    const KEY: &str = "sys.danpung.ok";\n'
                '}\n'
            ),
            "src/rust_lifetime_before_let_shadow.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'pub(crate) fn bad<\'a>(_a: &\'a str, dyn_k: &\'a str) {\n'
                '    let _x: &\'a str = _a;\n'
                '    let KEY = dyn_k;\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_command_import_unvalidated_array_long.rs": (
                'use std::process::Command;\n'
                'pub fn f() {\n'
                '    let mut c = Command::new("env");\n'
                f'    let a = ["/system/bin/setprop", "{long_name}", "1"];\n'
                '    let _ = c.args(a);\n'
                '}\n'
            ),
            "src/rust_command_kind_enum_array_dyn.rs": (
                'enum CommandKind { Set }\n'
                'pub fn f(d: &str) {\n'
                '    let _a = ["setprop", d, "1"];\n'
                '}\n'
            ),
            "src/rust_command_env_direct_args_long.rs": (
                'use std::process::Command;\n'
                'pub fn f() {\n'
                f'    let _ = Command::new("env").args(["setprop", "{long_name}", "1"]);\n'
                '}\n'
            ),
        }
        for rel, src in rust_bad.items():
            with self.subTest(rust=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

        # 4) Smali: 하이픈 포함 라벨(:loop-1, :pswitch-data-0) 및 미해결 분기 대상 fail-closed
        check_smali(
            '.method static okHyphen(I)V\n'
            '    .registers 3\n'
            '    packed-switch p0, :pswitch-data-0\n'
            '    const-string v0, "sys.danpung.a"\n'
            '    goto :call-site-1\n'
            '    :pswitch-0\n'
            '    const-string v0, "sys.danpung.b"\n'
            '    :call-site-1\n'
            '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            '    return-void\n'
            '    :pswitch-data-0\n'
            '    .packed-switch 0x0\n'
            '        :pswitch-0\n'
            '    .end packed-switch\n'
            '.end method\n'
        )
        smali_bad = {
            "hyphen_backward_branch_long": (
                '.method static badLoop()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    :loop-1\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                f'    const-string v0, "{long_name}"\n'
                '    goto :loop-1\n'
                '.end method\n'
            ),
            "hyphen_backward_branch_clobber": (
                '.method static badLoopClobber(Ljava/lang/String;)V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    :loop-1\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    move-object v0, p0\n'
                '    goto :loop-1\n'
                '.end method\n'
            ),
            "hyphen_packed_switch_long": (
                '.method static badSwitch(I)V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    packed-switch p0, :pswitch-data-0\n'
                '    :call-1\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '    :pswitch-0\n'
                f'    const-string v0, "{long_name}"\n'
                '    goto :call-1\n'
                '    :pswitch-data-0\n'
                '    .packed-switch 0x0\n'
                '        :pswitch-0\n'
                '    .end packed-switch\n'
                '.end method\n'
            ),
            "unresolved_goto_fail_closed": (
                '.method static badUnresolved()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    goto :missing-label\n'
                '.end method\n'
            ),
            "unresolved_if_fail_closed": (
                '.method static badUnresolvedIf(I)V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    if-eqz p0, :missing-target\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "unresolved_switch_fail_closed": (
                '.method static badUnresolvedSwitch(I)V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    packed-switch p0, :missing-table\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
        }
        for label, smali in smali_bad.items():
            with self.subTest(smali=label), self.assertRaises(ValueError):
                check_smali(smali)

    def test_round3_track_b1_to_b6_corner_cases(self):
        """Track B-1..B-6 정적 분석기 코너 케이스 우회 차단과 긍정 대조군을 모두 검증한다."""
        long_name = "p" * 32

        # Track B-1: $(...) / `...` 명령 치환 내부 setprop & case 패턴의 '}' 무시
        check_shell(
            'ok_case_brace() {\n'
            '    local p=sys.danpung.ok\n'
            '    case "$1" in\n'
            '        } ) ;;\n'
            '    esac\n'
            '    setprop "$p" 1\n'
            '}\n',
            {},
        )
        check_shell(
            'ok_cmdsubst() {\n'
            '    local p=sys.danpung.ok\n'
            '    local x=$(setprop "$p" 1)\n'
            '}\n',
            {},
        )
        b1_b2_bad = {
            "cmdsubst_long_assign": f'p=short\nx=$(p="{long_name}"; setprop "$p" 1)\n',
            "cmdsubst_read_rebind": 'p=short\nx=$(read -r p < /tmp/x; setprop "$p" 1)\n',
            "cmdsubst_in_dquote": f'p=short\nx="$(p="{long_name}"; setprop "$p" 1)"\n',
            "backtick_long_assign": f'p=short\nx=`p="{long_name}"; setprop "$p" 1`\n',
            "case_pattern_close_brace_does_not_close_func": (
                'p=short\n'
                'f() {\n'
                f'    local p="{long_name}"\n'
                '    case "$1" in\n'
                '        } ) ;;\n'
                '    esac\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "case_pattern_close_brace_no_leak_to_top": (
                'f() {\n'
                '    case "$1" in } ) ;; esac\n'
                '    local p=short\n'
                '}\n'
                'setprop "$p" 1\n'
            ),
            # Track B-2: set -- / set <args> / shift / select / typeset -n / nameref / 구조적 길이 가드
            "positional_set_dashdash": (
                'f() {\n'
                '    [ "${#1}" -le 31 ] || return 1\n'
                f'    set -- "{long_name}" 1\n'
                '    setprop "$1" "$2"\n'
                '}\n'
            ),
            "positional_set_bare_args": (
                'f() {\n'
                '    [ "${#1}" -le 31 ] || return 1\n'
                f'    set "{long_name}" 1\n'
                '    setprop "$1" "$2"\n'
                '}\n'
            ),
            "positional_shift_after_guard": (
                'f() {\n'
                '    [ "${#1}" -le 31 ] || return 1\n'
                '    shift\n'
                '    setprop "$1" 1\n'
                '}\n'
            ),
            "select_loop_rebind": (
                'p=short\n'
                'select p in a b; do\n'
                '    setprop "$p" 1\n'
                'done\n'
            ),
            "typeset_nameref_rebind": (
                'p=short\n'
                'typeset -n ref=p\n'
                f'ref="{long_name}"\n'
                'setprop "$p" 1\n'
            ),
            "nameref_keyword_rebind": (
                'p=short\n'
                'nameref ref=p\n'
                f'ref="{long_name}"\n'
                'setprop "$p" 1\n'
            ),
            "guard_inside_false_if": (
                'f() {\n'
                '    local p=$1\n'
                '    if false; then [ "${#p}" -le 31 ] || return 1; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "guard_inside_subshell": (
                'f() {\n'
                '    local p=$1\n'
                '    ( [ "${#p}" -le 31 ] || return 1 )\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "guard_with_or_true": (
                'f() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1 || true\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "guard_with_leading_and": (
                'f() {\n'
                '    local p=$1\n'
                '    false && [ "${#p}" -le 31 ] || return 1\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
        }
        for label, code in b1_b2_bad.items():
            with self.subTest(shell=label), self.assertRaises(ValueError):
                check_shell(code, {})
        # 긍정: set -f 옵션 전용은 $1을 덮어쓰지 않고, 열린 if 분기 안의 최상위 가드는 유효하다.
        check_shell(
            'ok_pos() {\n'
            '    [ "${#1}" -le 31 ] || return 1\n'
            '    set -f\n'
            '    setprop "$1" 1\n'
            '}\n'
            'ok_open_if() {\n'
            '    local p=$1\n'
            '    if [ -n "$p" ]; then\n'
            '        [ "${#p}" -le 31 ] || return 1\n'
            '        setprop "$p" 1\n'
            '    fi\n'
            '}\n',
            {},
        )

        # Track B-3 & B-4 & B-5 긍정 대조군
        good_multi = {
            "src/GoodRustConcat.rs": (
                'pub fn ok() -> &\'static str {\n'
                '    concat!("sh -c setprop", " sys.danpung.ok 1")\n'
                '}\n'
            ),
            "src/GoodRustCmdStatus.rs": (
                'use std::process::Command;\n'
                'pub fn ok() {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    cmd.arg("sys.danpung.ok").arg("1");\n'
                '    let _ = cmd.status();\n'
                '}\n'
            ),
            "src/GoodHelper.java": (
                'class GoodHelper {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '}\n'
            ),
            "src/GoodHelperUser.java": (
                'class GoodHelperUser {\n'
                '    void run() { SystemProperties.set(GoodHelper.KEY, "1"); }\n'
                '}\n'
            ),
            "tools/good_py_argv.py": (
                'import subprocess\n'
                'ELF_SYMS = ("__system_property_get", "setprop")\n'
                'subprocess.run(["env", "setprop", "sys.danpung.ok", "1"])\n'
            ),
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in good_multi.items()), {}), [])

        # Track B-3: 접두 뒤 setprop 리터럴 결합, Java List 인덱스/변이 호출, Python env/sudo/su 래퍼
        b3_bad = {
            "src/JavaShCSetpropConcatDyn.java": (
                'class JavaShCSetpropConcatDyn {\n'
                '    void run(String dyn) throws Exception {\n'
                '        Runtime.getRuntime().exec("sh -c setprop" + " " + dyn + " 1");\n'
                '    }\n'
                '}\n'
            ),
            "src/JavaMultiSetpropTrailingConcatDyn.java": (
                'class JavaMultiSetpropTrailingConcatDyn {\n'
                '    void run(String dyn) throws Exception {\n'
                '        Runtime.getRuntime().exec("setprop sys.danpung.ok 1; setprop" + " " + dyn + " 1");\n'
                '    }\n'
                '}\n'
            ),
            "src/rust_concat_macro_long.rs": (
                'pub fn bad() -> &\'static str {\n'
                f'    concat!("sh -c setprop", " {long_name} 1")\n'
                '}\n'
            ),
            "src/JavaListAddIndexedLong.java": (
                'import java.util.*;\n'
                'class JavaListAddIndexedLong {\n'
                '    void run() {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                f'        cmd.add(1, "{long_name}");\n'
                '    }\n'
                '}\n'
            ),
            "src/JavaListSetIndexedLong.java": (
                'import java.util.*;\n'
                'class JavaListSetIndexedLong {\n'
                '    void run() {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                f'        cmd.set(1, "{long_name}");\n'
                '    }\n'
                '}\n'
            ),
            "src/JavaListAddAllDyn.java": (
                'import java.util.*;\n'
                'class JavaListAddAllDyn {\n'
                '    void run(List<String> extra) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        cmd.addAll(extra);\n'
                '    }\n'
                '}\n'
            ),
            "tools/py_env_long.py": f'CMD = ["env", "setprop", "{long_name}", "1"]\n',
            "tools/py_sudo_long.py": f'CMD = ["sudo", "-n", "setprop", "{long_name}", "1"]\n',
            "tools/py_su_long.py": f'CMD = ["su", "0", "setprop", "{long_name}", "1"]\n',
            # Track B-4: 괄호 포함 중괄호 없는 for, 수신자 Helper 가림
            "src/JavaBracelessForCallParen.java": (
                'class JavaBracelessForCallParen {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    String[] keys() { return new String[0]; }\n'
                '    void run() {\n'
                '        for (String KEY : keys())\n'
                '            SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/JavaReceiverParamShadowsClass.java": (
                'class Helper { static final String KEY = "sys.danpung.ok"; }\n'
                'class JavaReceiverParamShadowsClass {\n'
                '    void run(Object Helper) {\n'
                '        SystemProperties.set(Helper.KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/JavaReceiverFieldShadowsClass.java": (
                'class Helper { static final String KEY = "sys.danpung.ok"; }\n'
                'class JavaReceiverFieldShadowsClass {\n'
                '    Object Helper;\n'
                '    void run() {\n'
                '        SystemProperties.set(Helper.KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            # Track B-5: Rust use / use ... as KEY 가림 및 &mut cmd 탈출
            "src/rust_use_shadows_outer_const.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'mod inner {\n'
                f'    pub const KEY: &str = "{long_name}";\n'
                '}\n'
                'fn bad() {\n'
                '    use inner::KEY;\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_use_as_shadows_outer_const.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'mod inner {\n'
                f'    pub const LONG: &str = "{long_name}";\n'
                '}\n'
                'fn bad() {\n'
                '    use inner::LONG as KEY;\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_use_glob_shadows_outer_const.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'mod inner {\n'
                f'    pub const KEY: &str = "{long_name}";\n'
                '}\n'
                'fn bad() {\n'
                '    use inner::*;\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_same_line_and_attr_use_shadow.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'mod a { pub const X: &str = "sys.danpung.x"; }\n'
                'mod inner {\n'
                f'    pub const KEY: &str = "{long_name}";\n'
                '}\n'
                'fn bad() {\n'
                '    use a::X; #[allow(unused_imports)] use inner::KEY;\n'
                '    let _ = X;\n'
                '    let _ = Command::new("setprop").arg(KEY).arg("1");\n'
                '}\n'
            ),
            "src/rust_mut_cmd_escape.rs": (
                'use std::process::Command;\n'
                'fn push_key(c: &mut Command, k: &str) { c.arg(k); }\n'
                'fn bad(dyn_k: &str) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    push_key(&mut cmd, dyn_k);\n'
                '    cmd.arg("sys.danpung.ok");\n'
                '}\n'
            ),
        }
        for rel, src in b3_bad.items():
            with self.subTest(case=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

        # Track B-4 다중 파일: 다른 파일의 가변 Helper.KEY가 constants["Helper.KEY"]를 오염(None)시킨다.
        cross_file_nonconst = [
            (Path("src/HelperConst.java"), 'class Helper { static final String KEY = "sys.danpung.ok"; }\n'),
            (Path("src/HelperMutable.java"), 'class Helper { String KEY = "sys.danpung.ok"; }\n'),
            (Path("src/Caller.java"), 'class Caller { void run() { SystemProperties.set(Helper.KEY, "1"); } }\n'),
        ]
        errs_cross = scan(cross_file_nonconst, {})
        self.assertEqual(len(errs_cross), 1, errs_cross)

        # Track B-6: Smali pM <-> vN 레지스터 별칭, .smali.inc 외부 진입 라벨, 역전된 .catch 범위
        check_smali(
            '.method static okAlias(Ljava/lang/String;)V\n'
            '    .registers 2\n'
            '    const-string v1, "sys.danpung.ok"\n'
            '    invoke-static {p0, v0}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            '    return-void\n'
            '.end method\n'
        )
        b6_bad = {
            "smali_p0_clobbers_v1_static": (
                '.method static bad(Ljava/lang/String;)V\n'
                '    .registers 2\n'
                '    const-string v1, "sys.danpung.ok"\n'
                '    move-object p0, v0\n'
                '    invoke-static {v1, v0}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "smali_v1_clobbers_p0_static": (
                '.method static bad(Ljava/lang/String;)V\n'
                '    .registers 2\n'
                '    const-string p0, "sys.danpung.ok"\n'
                '    move-object v1, v0\n'
                '    invoke-static {p0, v0}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "smali_instance_wide_param_alias": (
                '.method bad(JLjava/lang/String;)V\n'
                '    .locals 2\n'
                '    const-string p3, "sys.danpung.ok"\n'
                '    move-object v5, v0\n'
                '    invoke-static {p3, v0}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "smali_wide_write_across_v_p_boundary": (
                '.method static bad(Ljava/lang/String;)V\n'
                '    .locals 1\n'
                '    const-string p0, "sys.danpung.ok"\n'
                '    const-wide/16 v0, 0x0\n'
                '    invoke-static {p0, v0}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "smali_inc_external_entry_long": (
                'const-string v0, "sys.danpung.ok"\n'
                'goto :do_set\n'
                ':from_host\n'
                f'const-string v0, "{long_name}"\n'
                ':do_set\n'
                'invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            ),
            "smali_inc_external_entry_clobber": (
                'const-string v0, "sys.danpung.ok"\n'
                'goto :do_set\n'
                ':from_host\n'
                'move-object v0, p0\n'
                ':do_set\n'
                'invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            ),
            "smali_inverted_catch_range": (
                '.method static badCatch()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    :loop\n'
                '    :try_end\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    :try_start\n'
                '    return-void\n'
                '    :handler\n'
                '    move-object v0, v1\n'
                '    goto :loop\n'
                '    .catchall {:try_end .. :try_start} :handler\n'
                '.end method\n'
            ),
        }
        for label, smali in b6_bad.items():
            with self.subTest(smali=label), self.assertRaises(ValueError):
                check_smali(smali)

    def test_round4_23_pocs_and_positive_controls(self):
        """3차 감사에서 재현된 23개 정적 분석기 우회 PoC 전부와 긍정 대조군을 검증한다."""
        long_name = "p" * 32

        # 긍정 대조군: 무조건 '{ ...; }' 가드, 열린 서브셸 내부 대입, 일반 C/Rust/Python 안전 문자열, long-to-int 32-bit 비중첩
        check_shell(
            'ok_uncond_brace() {\n'
            '    local p=$1\n'
            '    { [ "${#p}" -le 31 ] || return 1; }\n'
            '    setprop "$p" 1\n'
            '}\n',
            {},
        )
        check_shell('( p=sys.danpung.ok; setprop "$p" 1 )\n', {})
        good_multi = {
            "src/good_raw.rs": 'pub fn ok() { let _s = r#"sh -c "setprop sys.danpung.ok 1""#; }\n',
            "src/good_concat.rs": 'pub fn ok() -> &\'static str { concat!("setprop sys.danpung.", "ok 1") }\n',
            "src/good_adj.c": 'void ok(void) { const char *c = "setprop sys.danpung." "ok 1"; }\n',
            "tools/good_tq.py": 'S = """sh -c "setprop sys.danpung.ok 1" """\nA = "setprop sys.danpung." "ok 1"\n',
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in good_multi.items()), {}), [])
        check_smali(
            '.method static okNarrowConv(Ljava/lang/String;)V\n'
            '    .locals 1\n'
            '    const-string p0, "sys.danpung.ok"\n'
            '    long-to-int v0, v2\n'
            '    invoke-static {p0, v2}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            '    return-void\n'
            '.end method\n'
        )

        # 1~4. Shell PoC 12건
        shell_pocs = {
            "false_and_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    false && { [ "${#p}" -le 31 ] || return 1; }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "true_or_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    true || { [ "${#p}" -le 31 ] || return 1; }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "pipe_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    echo x | { [ "${#p}" -le 31 ] || return 1; }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "bg_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    { [ "${#p}" -le 31 ] || return 1; } &\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "subshell_assign_masks_unset": '( p=short )\nsetprop "$p" 1\n',
            "subshell_func_def_leaks": 'f() (\n    local p=short\n)\nsetprop "$p" 1\n',
            "bg_assign_subshell": 'p=short &\nsetprop "$p" 1\n',
            "pipe_assign_subshell": 'echo x | p=short\nsetprop "$p" 1\n',
            "dynamic_scope_caller_local_long": (
                'caller() {\n'
                f'    local p="{long_name}"\n'
                '    callee\n'
                '}\n'
                'callee() {\n'
                '    if false; then p=short; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
                'caller\n'
            ),
            "dynamic_scope_caller_local_dyn": (
                'caller() {\n'
                '    local p=$1\n'
                '    callee\n'
                '}\n'
                'callee() {\n'
                '    if false; then p=short; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
                'caller\n'
            ),
            "read_bundled_opt_reply": 'REPLY=short\nread -rd x < /tmp/x\nsetprop "$REPLY" 1\n',
            "read_bundled_ru_var": 'p=short\nread -ru 3 p\nsetprop "$p" 1\n',
            "printf_v_rebind": 'p=short\nprintf -v p "%s" "$1"\nsetprop "$p" 1\n',
        }
        for label, code in shell_pocs.items():
            with self.subTest(shell=label), self.assertRaises(ValueError):
                check_shell(code, {})

        # 5~7. Java / Rust / C / Python PoC 7건
        scan_pocs = {
            "src/BadListSet.java": (
                'import java.util.*;\n'
                'class BadListSet {\n'
                '    void run(boolean b, String dyn) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        if (b) {\n'
                '            cmd.add("setprop");\n'
                '            cmd.add("sys.danpung.ok");\n'
                '        }\n'
                '        cmd.set(1, dyn);\n'
                '    }\n'
                '}\n'
            ),
            "src/BadReflect.java": (
                'class BadReflect {\n'
                '    void run() throws Exception {\n'
                '        Class.forName("android.os.SystemProperties")\n'
                '            .getDeclaredMethod("set", String.class, String.class)\n'
                f'            .invoke(null, "{long_name}", "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/bad_raw.rs": f'pub fn f() {{ let _s = r#"sh -c "setprop {long_name} 1""#; }}\n',
            "src/bad_concat.rs": f'pub fn f() -> &\'static str {{ concat!("setprop sys.danpung.", "{long_name} 1") }}\n',
            "src/bad_adj.c": f'void f(void) {{ const char *c = "setprop sys.danpung." "{long_name} 1"; }}\n',
            "tools/bad_tq.py": f'S = """sh -c "setprop {long_name} 1" """\n',
            "tools/bad_adj.py": f'S = "setprop sys.danpung." "{long_name} 1"\n',
        }
        for rel, src in scan_pocs.items():
            with self.subTest(scan=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

        # 8. Smali PoC 4건
        smali_pocs = {
            "smali_inc_p_clobbers_v": (
                'const-string v1, "sys.danpung.ok"\n'
                'move-object p0, v2\n'
                'invoke-static {v1, v0}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            ),
            "smali_inc_v_clobbers_p": (
                'const-string p0, "sys.danpung.ok"\n'
                'move-object v1, v2\n'
                'invoke-static {p0, v0}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            ),
            "smali_add_long_wide_clobber": (
                '.method static bad(Ljava/lang/String;)V\n'
                '    .locals 1\n'
                '    const-string p0, "sys.danpung.ok"\n'
                '    add-long v0, v2, v4\n'
                '    invoke-static {p0, v2}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "smali_int_to_long_wide_clobber": (
                '.method static bad(Ljava/lang/String;)V\n'
                '    .locals 1\n'
                '    const-string p0, "sys.danpung.ok"\n'
                '    int-to-long v0, v2\n'
                '    invoke-static {p0, v2}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
        }
        for label, smali in smali_pocs.items():
            with self.subTest(smali=label), self.assertRaises(ValueError):
                check_smali(smali)

    def test_round4_reviewer_4_clusters(self):
        """4차 교차 감사에서 추가 발견된 4개 경계 우회(멀티라인 가드/파이프, mksh 동적 스코핑, C++11 raw/Python bytes)를 검증한다."""
        long_name = "p" * 32

        # 긍정 대조군
        check_shell(
            'ok_fi_redir() {\n'
            '    local p=$1\n'
            '    if [ "${#p}" -gt 31 ]; then\n'
            '        return 1\n'
            '    fi 2>/dev/null\n'
            '    setprop "$p" 1\n'
            '}\n',
            {},
        )
        check_shell(
            'ok_pipe_then_assign() {\n'
            '    echo x | cat\n'
            '    p=sys.danpung.ok\n'
            '    setprop "$p" 1\n'
            '}\n',
            {},
        )
        check_shell(
            'ok_callee_own_local() {\n'
            '    local p=sys.danpung.ok\n'
            '    inner_safe\n'
            '    setprop "$p" 1\n'
            '}\n'
            'inner_safe() {\n'
            '    local p=$1\n'
            '}\n',
            {},
        )
        good_multi = {
            "src/good_raw.cpp": (
                'void ok() {\n'
                '    const char *a = R"dp(sh -c "setprop sys.danpung.ok 1")dp";\n'
                '    const char *b = R"(setprop sys.danpung.)" "ok 1";\n'
                '    __system_property_set(R"(sys.danpung.ok)", "1");\n'
                '}\n'
            ),
            "tools/good_bytes.py": (
                'import subprocess\n'
                'subprocess.run(b"setprop sys.danpung.ok 1", shell=True)\n'
                'subprocess.run([b"setprop", b"sys.danpung.ok", b"1"])\n'
                'subprocess.run([b"adb", b"shell", b"setprop", b"sys.danpung.ok", b"1"])\n'
            ),
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in good_multi.items()), {}), [])

        # Cluster 1: 멀티라인 &&/||/|/|& 뒤 '{ ... }' / 'if ... fi' 및 'fi' 뒤 &&/||/|/&
        # Cluster 2: 멀티라인 파이프 '|\n' 및 '|&' 격리
        # Cluster 3: mksh 동적 스코핑(for p in $PROPS 및 하위 호출 함수의 비-local 재바인딩)
        shell_pocs = {
            "c1_multiline_and_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    false &&\n'
                '    { [ "${#p}" -le 31 ] || return 1; }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_multiline_or_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    true ||\n'
                '    { [ "${#p}" -le 31 ] || return 1; }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_multiline_pipe_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    echo x |\n'
                '    { [ "${#p}" -le 31 ] || return 1; }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_multiline_pipe_amp_brace_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    echo x |&\n'
                '    { [ "${#p}" -le 31 ] || return 1; }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_multiline_and_direct_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    false &&\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_multiline_and_if_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    false &&\n'
                '    if [ "${#p}" -gt 31 ]; then return 1; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_same_line_and_if_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    false && if [ "${#p}" -gt 31 ]; then return 1; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_if_guard_trailing_or_true": (
                'f() {\n'
                '    local p=$1\n'
                '    if [ "${#p}" -gt 31 ]; then return 1; fi || true\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_if_guard_trailing_bg": (
                'f() {\n'
                '    local p=$1\n'
                '    if [ "${#p}" -gt 31 ]; then return 1; fi &\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_if_guard_trailing_pipe": (
                'f() {\n'
                '    local p=$1\n'
                '    if [ "${#p}" -gt 31 ]; then return 1; fi | cat\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_if_guard_trailing_redir_or": (
                'f() {\n'
                '    local p=$1\n'
                '    if [ "${#p}" -gt 31 ]; then return 1; fi 2>/dev/null || true\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c1_if_guard_trailing_and_nospace": (
                'f() {\n'
                '    local p=$1\n'
                '    if [ "${#p}" -gt 31 ]; then return 1; fi&&echo ok\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "c2_multiline_pipe_assign": 'echo x |\np=short\nsetprop "$p" 1\n',
            "c2_multiline_pipe_brace_assign": 'echo x |\n{ p=short; }\nsetprop "$p" 1\n',
            "c2_multiline_pipe_amp_assign": 'echo x |&\np=short\nsetprop "$p" 1\n',
            "c2_single_line_pipe_amp_assign": 'echo x |& p=short\nsetprop "$p" 1\n',
            "c3a_for_collection_caller_local_long": (
                'PROPS="sys.danpung.ok"\n'
                'caller() {\n'
                f'    local PROPS="{long_name}"\n'
                '    callee\n'
                '}\n'
                'callee() {\n'
                '    for p in $PROPS; do\n'
                '        setprop "$p" 1\n'
                '    done\n'
                '}\n'
                'caller\n'
            ),
            "c3a_for_collection_caller_local_dyn": (
                'PROPS="sys.danpung.ok"\n'
                'caller() {\n'
                '    local PROPS="$1"\n'
                '    callee\n'
                '}\n'
                'callee() {\n'
                '    for p in $PROPS; do\n'
                '        setprop "$p" 1\n'
                '    done\n'
                '}\n'
                'caller\n'
            ),
            "c3b_subcallee_mutates_local_after_assign": (
                'outer() {\n'
                '    local p=short\n'
                '    inner\n'
                '    setprop "$p" 1\n'
                '}\n'
                'inner() {\n'
                '    p=$1\n'
                '}\n'
            ),
            "c3b_subcallee_mutates_local_after_guard": (
                'outer() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    inner\n'
                '    setprop "$p" 1\n'
                '}\n'
                'inner() {\n'
                '    p=$1\n'
                '}\n'
            ),
            "c3b_transitive_subcallee_mutates_local_long": (
                'outer() {\n'
                '    local p=short\n'
                '    mid\n'
                '    setprop "$p" 1\n'
                '}\n'
                'mid() {\n'
                '    inner\n'
                '}\n'
                'inner() {\n'
                f'    p="{long_name}"\n'
                '}\n'
            ),
            "c3b_subcallee_mutates_local_collection": (
                'outer() {\n'
                '    local PROPS="sys.danpung.ok"\n'
                '    inner\n'
                '    for p in $PROPS; do\n'
                '        setprop "$p" 1\n'
                '    done\n'
                '}\n'
                'inner() {\n'
                '    PROPS=$1\n'
                '}\n'
            ),
        }
        for label, code in shell_pocs.items():
            with self.subTest(shell=label), self.assertRaises(ValueError):
                check_shell(code, {})

        # Cluster 4: C++11 raw strings & Python bytes literals
        scan_pocs = {
            "src/bad_raw.cpp": f'void f() {{ system(R"(sh -c "setprop {long_name} 1")"); }}\n',
            "src/bad_raw_delim.cpp": f'void f() {{ const char *s = u8R"dp(sh -c "setprop // ok\\nsetprop {long_name} 1")dp"; }}\n',
            "src/bad_raw_adj.cpp": f'void f() {{ const char *s = R"(setprop sys.danpung.)" "{long_name} 1"; }}\n',
            "src/bad_raw_api.cpp": f'void f() {{ __system_property_set(R"({long_name})", "1"); }}\n',
            "tools/bad_bytes_shell.py": f'import subprocess\nsubprocess.run(b"setprop {long_name} 1", shell=True)\n',
            "tools/bad_bytes_argv.py": f'import subprocess\nsubprocess.run([b"setprop", b"{long_name}", b"1"])\n',
            "tools/bad_bytes_adb_argv.py": f'import subprocess\nsubprocess.run([b"adb", b"shell", b"setprop", b"{long_name}", b"1"])\n',
            "tools/bad_bytes_adj.py": f'S = b"setprop sys.danpung." b"{long_name} 1"\n',
        }
        for rel, src in scan_pocs.items():
            with self.subTest(scan=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

    def test_round5_6_micro_vectors(self):
        """5차 감사에서 도출된 6개 정적 분석기 미세 우회 벡터와 긍정 대조군을 모두 검증한다."""
        long_name = "p" * 32

        # 긍정 대조군
        check_shell(
            'ok_case_local() {\n'
            '    local p\n'
            '    case "$1" in\n'
            '        a) p=sys.danpung.ok ;;\n'
            '        b) p=sys.danpung.ok2 ;;\n'
            '    esac\n'
            '    setprop "$p" 1\n'
            '}\n',
            {},
        )
        check_shell(
            'ok_getopts_other_var() {\n'
            '    local p=sys.danpung.ok\n'
            '    getopts "a:" opt\n'
            '    setprop "$p" 1\n'
            '}\n',
            {},
        )
        good_java = {
            "src/GoodInheritSafe.java": (
                'class Outer {\n'
                '    static final String KEY = "sys.danpung.outer";\n'
                '    static class Base { static final String KEY = "sys.danpung.base"; }\n'
                '    static class EmptyBase {}\n'
                '    static class Sub1 extends Base { void run() { SystemProperties.set(KEY, "1"); } }\n'
                '    static class Sub2 extends EmptyBase { void run() { SystemProperties.set(KEY, "1"); } }\n'
                '    static class Worker extends Thread { void run() { SystemProperties.set(KEY, "1"); } }\n'
                '}\n'
            ),
            "src/GoodEscapedAndPb.java": (
                'import java.util.*;\n'
                'class GoodEscapedAndPb {\n'
                '    void run() throws Exception {\n'
                '        Runtime.getRuntime().exec("setprop\\t" + "sys.danpung.ok" + "\\t1");\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        cmd.add("1");\n'
                '        if (cmd.size() == 3) new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/good_esc.c": 'void ok(void) { const char *s = "echo ok\\nsetprop\\t" "sys.danpung.ok" " 1"; }\n',
            "src/good_esc.rs": 'pub fn ok() { let _s = "setprop\\tsys.danpung.ok\\t1"; }\n',
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in good_java.items()), {}), [])

        # Vector 1: 동적/간접 함수 호출($fn) 및 호출 가능한 함수의 eval
        # Vector 2: 서브셸/조건부 local 스푸핑 (전역 유무 무관)
        # Vector 3: case ;& / ;| 폴스루 가드 누출 및 getopts(OPTARG / <var>) 재바인딩
        shell_pocs = {
            "v1_dynamic_cmd_local_var_long": (
                f'helper() {{ p="{long_name}"; }}\n'
                'f() {\n'
                '    local p=sys.danpung.ok\n'
                '    fn=helper\n'
                '    "$fn"\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v1_dynamic_cmd_eval_after_guard": (
                'helper() { eval "$CMD"; }\n'
                'f() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    fn=helper\n'
                '    "$fn"\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v1_direct_callee_eval_even_with_local": (
                'helper() { local p=sys.danpung.ok; eval "$CMD"; }\n'
                'f() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    helper\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v1_dynamic_cmd_local_col": (
                f'helper() {{ PROPS="{long_name}"; }}\n'
                'f() {\n'
                '    local PROPS=sys.danpung.ok\n'
                '    fn=helper\n'
                '    "$fn"\n'
                '    for p in $PROPS; do\n'
                '        setprop "$p" 1\n'
                '    done\n'
                '}\n'
            ),
            "v1_callee_subshell_local_spoof": (
                f'helper() {{ ( local p=ok ); p="{long_name}"; }}\n'
                'f() {\n'
                '    local p=sys.danpung.ok\n'
                '    helper\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v2_subshell_local_spoof_global": (
                f'p="{long_name}"\n'
                'f() {\n'
                '    ( local p=sys.danpung.ok )\n'
                '    if [ -n "$1" ]; then p=sys.danpung.ok; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v2_conditional_if_local_spoof_global": (
                f'p="{long_name}"\n'
                'f() {\n'
                '    if false; then local p=sys.danpung.ok; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v2_conditional_if_local_without_global": (
                'f() {\n'
                '    if false; then local p=sys.danpung.ok; fi\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v2_and_local_spoof_global": (
                f'p="{long_name}"\n'
                'f() {\n'
                '    false && local p=sys.danpung.ok\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "v3_case_fallthrough_semi_amp": (
                'f() {\n'
                '    local p=$1\n'
                '    case "$2" in\n'
                '        safe) [ "${#p}" -le 31 ] || return 1 ;&\n'
                '        *) setprop "$p" 1 ;;\n'
                '    esac\n'
                '}\n'
            ),
            "v3_case_fallthrough_semi_pipe": (
                'f() {\n'
                '    local p=$1\n'
                '    case "$2" in\n'
                '        safe) [ "${#p}" -le 31 ] || return 1 ;|\n'
                '        *) setprop "$p" 1 ;;\n'
                '    esac\n'
            ),
            "v3_getopts_optarg": (
                'OPTARG=sys.danpung.ok\n'
                'getopts "a:" opt\n'
                'setprop "$OPTARG" 1\n'
            ),
            "v3_getopts_target_var": (
                'opt=sys.danpung.ok\n'
                'getopts "a:" opt\n'
                'setprop "$opt" 1\n'
            ),
        }
        for label, code in shell_pocs.items():
            with self.subTest(shell=label), self.assertRaises(ValueError):
                check_shell(code, {})

        # Vector 4: Java 상속 상수 가림(extends/implements/익명 클래스/미지 외부 상위 타입)
        # Vector 5: Java/C/C++/Rust 비-raw 문자열 이스케이프 공백(\t/\n/\r/\f/\x../\u....)
        # Vector 6: Java List<String> 헬퍼 탈출·별칭·재대입·변이 뷰 메서드
        scan_pocs = {
            "src/BadSubExtendsBase.java": (
                'class Outer {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                f'    static class Base {{ static final String KEY = "{long_name}"; }}\n'
                '    static class Sub extends Base {\n'
                '        void run() { SystemProperties.set(KEY, "1"); }\n'
                '    }\n'
                '}\n'
            ),
            "src/BadAnonExtendsBase.java": (
                'class Outer {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                f'    static class Base {{ static final String KEY = "{long_name}"; }}\n'
                '    void test() {\n'
                '        new Base() {\n'
                '            void run() { SystemProperties.set(KEY, "1"); }\n'
                '        };\n'
                '    }\n'
                '}\n'
            ),
            "src/BadSubImplementsIface.java": (
                'class Outer {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                f'    interface Iface {{ String KEY = "{long_name}"; }}\n'
                '    static class Sub implements Iface {\n'
                '        void run() { SystemProperties.set(KEY, "1"); }\n'
                '    }\n'
                '}\n'
            ),
            "src/BadUnknownSuper.java": (
                'class Outer {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    static class Sub extends ExternalUnknownBase {\n'
                '        void run() { SystemProperties.set(KEY, "1"); }\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaTabEscape.java": (
                'class BadJavaTabEscape {\n'
                f'    void run() throws Exception {{ Runtime.getRuntime().exec("setprop\\t" + "{long_name}" + "\\t1"); }}\n'
                '}\n'
            ),
            "src/BadJavaUnicodeEscape.java": (
                'class BadJavaUnicodeEscape {\n'
                f'    void run() throws Exception {{ Runtime.getRuntime().exec("setprop\\u0009{long_name}\\u00091"); }}\n'
                '}\n'
            ),
            "src/bad_c_tab_escape.c": (
                f'void f(void) {{ const char *s = "echo ok\\nsetprop\\t" "{long_name}" " 1"; }}\n'
            ),
            "src/bad_c_hex_escape.c": (
                f'void f(void) {{ const char *s = "setprop\\x09{long_name} 1"; }}\n'
            ),
            "src/bad_rs_tab_escape.rs": (
                f'pub fn f() {{ let _s = "setprop\\t{long_name}\\t1"; }}\n'
            ),
            "src/bad_rs_unicode_escape.rs": (
                f'pub fn f() {{ let _s = concat!("setprop\\u{{09}}", "{long_name} 1"); }}\n'
            ),
            "src/BadListEscapeHelper.java": (
                'import java.util.*;\n'
                'class BadListEscapeHelper {\n'
                '    static void push(List<String> l, String k) { l.add(k); }\n'
                '    void run(String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        push(cmd, dyn);\n'
                '        cmd.add("1");\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/BadListPreAlias.java": (
                'import java.util.*;\n'
                'class BadListPreAlias {\n'
                '    void run(String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        List<String> alias = cmd;\n'
                '        cmd.add("setprop");\n'
                '        alias.add(dyn);\n'
                '        cmd.add("1");\n'
                '    }\n'
                '}\n'
            ),
            "src/BadListSubListMut.java": (
                'import java.util.*;\n'
                'class BadListSubListMut {\n'
                '    void run(String dyn) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        cmd.subList(0, 2).set(1, dyn);\n'
                '    }\n'
                '}\n'
            ),
        }
        for rel, src in scan_pocs.items():
            with self.subTest(scan=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

    def test_round6_5_structural_defects(self):
        """6차 감사에서 도출된 5개 구조 문법 결함(비명령 위치 {/}, unset/확장/산술/typeset, 개행 식, switch, split concat!/인라인 라벨)을 검증한다."""
        long_name = "p" * 32

        # 긍정 대조군
        check_shell(
            'ok_arg_braces() {\n'
            '    local p=sys.danpung.ok\n'
            '    echo {\n'
            '    echo }\n'
            '    [ "$1" = { ] && echo hi\n'
            '    unset other\n'
            '    : "${p:-fallback}"\n'
            '    : $(( other = 1 ))\n'
            '    setprop "$p" 1\n'
            '}\n',
            {},
        )
        good_multi = {
            "src/GoodMultilineAndSwitch.java": (
                'import java.util.*;\n'
                'class GoodMultilineAndSwitch {\n'
                '    void run(int x) throws Exception {\n'
                '        Runtime.getRuntime().exec(\n'
                '            "setprop " + "sys.danpung."\n'
                '            + "ok" + " 1"\n'
                '        );\n'
                '        new ProcessBuilder(\n'
                '            "setprop",\n'
                '            "sys.danpung."\n'
                '                + "ok",\n'
                '            "1"\n'
                '        ).start();\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        switch (x) {\n'
                '            case 0:\n'
                '                cmd.add("sys.danpung.ok");\n'
                '                break;\n'
                '            default:\n'
                '                cmd.add("sys.danpung.ok2");\n'
                '                break;\n'
                '        }\n'
                '        cmd.add("a very long property value exceeding thirty one bytes");\n'
                '    }\n'
                '}\n'
            ),
            "src/GoodBracedSwitch.java": (
                'import java.util.*;\n'
                'class GoodBracedSwitch {\n'
                '    void run(int x) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        switch (x) {\n'
                '            case 0: { cmd.add("sys.danpung.ok"); break; }\n'
                '            default: { cmd.add("sys.danpung.ok2"); break; }\n'
                '        }\n'
                '        cmd.add("a long property value exceeding thirty one bytes");\n'
                '    }\n'
                '}\n'
            ),
            "src/good_multiline.c": (
                'void ok(void) {\n'
                '    const char *argv[] = {\n'
                '        "setprop",\n'
                '        "sys.danpung."\n'
                '        "ok",\n'
                '        "1", 0\n'
                '    };\n'
                '}\n'
            ),
            "src/good_split_concat.rs": (
                'use std::process::Command;\n'
                'pub fn ok() {\n'
                '    let _ = Command::new(concat!("set", "prop")).arg(concat!("sys.danpung.", "ok")).arg("1");\n'
                '    let _s = concat!("set", "prop ", "sys.danpung.ok", " 1");\n'
                '}\n'
            ),
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in good_multi.items()), {}), [])
        check_smali(
            '.method static okInlineLabel()V\n'
            '    .registers 2\n'
            '    :entry const-string v0, "sys.danpung.ok"\n'
            '    :do_set invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
            '    return-void\n'
            '.end method\n'
        )

        # Defect 1 & 2: Shell PoCs
        shell_pocs = {
            "d1_arg_open_brace_leaks_func_scope": (
                'p=$1\n'
                'f() {\n'
                '    local p=short\n'
                '    echo {\n'
                '}\n'
                'setprop "$p" 1\n'
            ),
            "d1_arg_close_brace_pops_cond_group": (
                'f() {\n'
                '    local p=$1\n'
                '    echo {\n'
                '    false && {\n'
                '        echo }\n'
                '        [ "${#p}" -le 31 ] || return 1\n'
                '    }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "d1_arg_close_brace_pops_pipe_group": (
                'echo x | {\n'
                '    echo }\n'
                '    p=short\n'
                '}\n'
                'setprop "$p" 1\n'
            ),
            "d2_unset_exposes_global_long": (
                f'p="{long_name}"\n'
                'f() {\n'
                '    local p=short\n'
                '    unset p\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "d2_unset_and_param_colon_assign": (
                'p=short\n'
                'unset p\n'
                ': "${p:=$1}"\n'
                'setprop "$p" 1\n'
            ),
            "d2_param_eq_assign": (
                'p=short\n'
                ': "${p=$1}"\n'
                'setprop "$p" 1\n'
            ),
            "d2_nested_param_assign": (
                'p=short\n'
                ': "${x:-${p:=$1}}"\n'
                'setprop "$p" 1\n'
            ),
            "d2_arith_dollar_assign": (
                'p=short\n'
                ': $((p = 1))\n'
                'setprop "$p" 1\n'
            ),
            "d2_arith_compound_assign": (
                'p=short\n'
                '(( p += 1 ))\n'
                'setprop "$p" 1\n'
            ),
            "d2_let_assign": (
                'p=short\n'
                'let "p = 1"\n'
                'setprop "$p" 1\n'
            ),
            "d2_typeset_mutating_pad": (
                'f() {\n'
                '    local p=short\n'
                '    typeset -L 40 p\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "d2_typeset_uppercase": (
                'f() {\n'
                '    typeset -u p=short\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
        }
        for label, code in shell_pocs.items():
            with self.subTest(shell=label), self.assertRaises(ValueError):
                check_shell(code, {})

        # Defect 3, 4, 5a: Java / C / Rust PoCs
        scan_pocs = {
            "src/BadJavaMultilineExec.java": (
                'class BadJavaMultilineExec {\n'
                '    void run(String dyn) throws Exception {\n'
                '        Runtime.getRuntime().exec(\n'
                '            "setprop " + "sys.danpung."\n'
                '            + dyn + " 1"\n'
                '        );\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaMultilinePb.java": (
                'class BadJavaMultilinePb {\n'
                '    void run() throws Exception {\n'
                '        new ProcessBuilder(\n'
                '            "setprop",\n'
                '            "sys.danpung."\n'
                f'                + "{long_name}",\n'
                '            "1"\n'
                '        ).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/bad_c_multiline_argv.c": (
                'void bad(void) {\n'
                '    const char *argv[] = {\n'
                '        "setprop",\n'
                '        "sys.danpung."\n'
                f'        "{long_name}",\n'
                '        "1", 0\n'
                '    };\n'
                '}\n'
            ),
            "src/BadJavaSwitchArmLong.java": (
                'import java.util.*;\n'
                'class BadJavaSwitchArmLong {\n'
                '    void run(int x) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        switch (x) {\n'
                '            case 0: cmd.add("sys.danpung.ok"); break;\n'
                f'            case 1: cmd.add("{long_name}"); break;\n'
                '        }\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaSwitchNoDefaultAfter.java": (
                'import java.util.*;\n'
                'class BadJavaSwitchNoDefaultAfter {\n'
                '    void run(int x, String dyn) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        switch (x) {\n'
                '            case 0: cmd.add("sys.danpung.ok"); break;\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaSwitchBracedNoAdd.java": (
                'import java.util.*;\n'
                'class BadJavaSwitchBracedNoAdd {\n'
                '    void run(int x, String dyn) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        switch (x) {\n'
                '            case 0: { System.out.println(x); break; }\n'
                '            default: cmd.add("sys.danpung.ok"); break;\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaSwitchEmptyArrow.java": (
                'import java.util.*;\n'
                'class BadJavaSwitchEmptyArrow {\n'
                '    void run(int x, String dyn) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        switch (x) {\n'
                '            case 0 -> {}\n'
                '            default -> cmd.add("sys.danpung.ok");\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '    }\n'
                '}\n'
            ),
            "src/bad_rs_split_cmd.rs": (
                'use std::process::Command;\n'
                'pub fn bad(dyn_k: &str) {\n'
                '    let _ = Command::new(concat!("set", "prop")).arg(dyn_k).arg("1");\n'
                '}\n'
            ),
            "src/bad_rs_split_nonlit_half.rs": (
                'use std::process::Command;\n'
                'pub fn bad() {\n'
                f'    let _ = Command::new(concat!("set", env!("X"))).arg("{long_name}");\n'
                '}\n'
            ),
            "src/bad_rs_split_str.rs": (
                f'pub fn bad() -> &\'static str {{ concat!("set", "prop ", "{long_name}", " 1") }}\n'
            ),
            "src/bad_rs_split_nonlit.rs": (
                'pub fn bad() -> &\'static str { concat!("set", "prop ", env!("KEY"), " 1") }\n'
            ),
        }
        for rel, src in scan_pocs.items():
            with self.subTest(scan=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

        # Defect 5b: Smali inline ':label <insn>' PoCs
        smali_pocs = {
            "smali_inline_label_clobber": (
                '.method static bad(Ljava/lang/String;)V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    :lbl move-object v0, p0\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "smali_inline_label_const_long": (
                '.method static bad()V\n'
                '    .registers 2\n'
                '    const-string v0, "sys.danpung.ok"\n'
                f'    :lbl const-string v0, "{long_name}"\n'
                '    invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
            "smali_inline_label_goto_target": (
                '.method static bad(I)V\n'
                '    .registers 3\n'
                '    const-string v0, "sys.danpung.ok"\n'
                '    if-eqz p0, :bad_path\n'
                '    goto :do_set\n'
                f'    :bad_path const-string v0, "{long_name}"\n'
                '    :do_set invoke-static {v0, v1}, Landroid/os/SystemProperties;->set(Ljava/lang/String;Ljava/lang/String;)V\n'
                '    return-void\n'
                '.end method\n'
            ),
        }
        for label, smali in smali_pocs.items():
            with self.subTest(smali=label), self.assertRaises(ValueError):
                check_smali(smali)

    def test_round7_workflow_5_bypasses(self):
        """7차 감사에서 도출된 5개 정적 분석기 우회(루프 후방 엣지, nameref, Java else-if, instanceof/static import, Rust 경로 상태 집합)를 검증한다."""
        long_name = "p" * 32

        # 긍정 대조군
        check_shell(
            'ok_loop_in_guard() {\n'
            '    local p=$1\n'
            '    while true; do\n'
            '        [ "${#p}" -le 31 ] || return 1\n'
            '        setprop "$p" 1\n'
            '        read -r p < /tmp/x\n'
            '    done\n'
            '}\n',
            {},
        )
        check_shell(
            'ok_loop_static_rebind() {\n'
            '    local p=sys.danpung.ok\n'
            '    for i in 1 2; do\n'
            '        setprop "$p" 1\n'
            '        p=sys.danpung.ok2\n'
            '    done\n'
            '}\n',
            {},
        )
        good_multi = {
            "src/GoodJavaElseIfAllAdd.java": (
                'import java.util.*;\n'
                'class GoodJavaElseIfAllAdd {\n'
                '    void run(boolean c1, boolean c2) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        if (c1) {\n'
                '            cmd.add("sys.danpung.ok1");\n'
                '        } else if (c2) {\n'
                '            cmd.add("sys.danpung.ok2");\n'
                '        } else {\n'
                '            cmd.add("sys.danpung.ok3");\n'
                '        }\n'
                '        cmd.add("a long property value exceeding thirty one bytes");\n'
                '    }\n'
                '}\n'
            ),
            "src/GoodStaticImportOk.java": (
                'import static android.os.SystemProperties.set;\n'
                'class GoodStaticImportOk {\n'
                '    void run() { set("sys.danpung.ok", "1"); }\n'
                '}\n'
            ),
            "src/GoodCustomReturnMethodSet.java": (
                'import static android.os.SystemProperties.*;\n'
                'class GoodCustomReturnMethodSet {\n'
                '    GoodCustomReturnMethodSet set(int x) { return this; }\n'
                '    void run() { set("sys.danpung.ok", "1"); }\n'
                '}\n'
            ),
            "src/good_rust_if_let_struct.rs": (
                'use std::process::Command;\n'
                'struct Foo { x: i32 }\n'
                'pub fn ok(v: Foo) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    if let Foo { x } = v {\n'
                '        let _ = x;\n'
                '        cmd.arg("sys.danpung.ok1");\n'
                '    } else {\n'
                '        cmd.arg("sys.danpung.ok2");\n'
                '    }\n'
                '    cmd.arg("a long property value exceeding thirty one bytes");\n'
                '}\n'
            ),
            "src/good_rust_elseif_closure_all.rs": (
                'use std::process::Command;\n'
                'pub fn ok(c1: bool, xs: &[i32]) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    if c1 {\n'
                '        cmd.arg("sys.danpung.ok1");\n'
                '    } else if xs.iter().any(|x| { *x > 0 }) {\n'
                '        cmd.arg("sys.danpung.ok2");\n'
                '    } else {\n'
                '        cmd.arg("sys.danpung.ok3");\n'
                '    }\n'
                '    cmd.arg("a long property value exceeding thirty one bytes");\n'
                '}\n'
            ),
            "src/good_rust_env_branch.rs": (
                'use std::process::Command;\n'
                'pub fn ok(c1: bool) {\n'
                '    let mut cmd = Command::new("env");\n'
                '    if c1 {\n'
                '        cmd.arg("setprop").arg("sys.danpung.ok").arg("1");\n'
                '    } else {\n'
                '        cmd.arg("echo").arg("a long non-property text exceeding thirty one bytes");\n'
                '    }\n'
                '}\n'
            ),
        }
        self.assertEqual(scan(((Path(rel), src) for rel, src in good_multi.items()), {}), [])

        # 1. Shell loop post-call / backward-edge rebinding & 2. nameref alias bypasses
        shell_pocs = {
            "r7_loop_post_call_static_long": (
                'f() {\n'
                '    local p=sys.danpung.ok\n'
                '    for i in 1 2; do\n'
                '        setprop "$p" 1\n'
                f'        p="{long_name}"\n'
                '    done\n'
                '}\n'
            ),
            "r7_loop_post_call_read_invalidates_pre_guard": (
                'f() {\n'
                '    local p=$1\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                '    while true; do\n'
                '        setprop "$p" 1\n'
                '        read -r p < /tmp/x\n'
                '    done\n'
                '}\n'
            ),
            "r7_loop_post_call_shift_pos_param": (
                'f() {\n'
                '    [ "${#1}" -le 31 ] || return 1\n'
                '    while [ $# -gt 0 ]; do\n'
                '        setprop "$1" 1\n'
                '        shift\n'
                '    done\n'
                '}\n'
            ),
            "r7_loop_post_call_helper_mutates_local": (
                'mut_p() { p=$1; }\n'
                'f() {\n'
                '    local p=sys.danpung.ok\n'
                '    for i in 1 2; do\n'
                '        setprop "$p" 1\n'
                '        mut_p "$i"\n'
                '    done\n'
                '}\n'
            ),
            "r7_loop_post_helper_mutates_local_col": (
                'mut_props() { PROPS=$1; }\n'
                'f() {\n'
                '    local PROPS=sys.danpung.ok\n'
                '    for i in 1 2; do\n'
                '        for p in $PROPS; do\n'
                '            setprop "$p" 1\n'
                '        done\n'
                '        mut_props "$i"\n'
                '    done\n'
                '}\n'
            ),
            "r7_nameref_var_is_alias": (
                'f() {\n'
                '    local REAL=short\n'
                '    typeset -n p=REAL\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                f'    REAL="{long_name}"\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "r7_nameref_var_is_target": (
                'f() {\n'
                '    local p=$1\n'
                '    typeset -n ref=p\n'
                '    [ "${#p}" -le 31 ] || return 1\n'
                f'    ref="{long_name}"\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
        }
        for label, code in shell_pocs.items():
            with self.subTest(shell=label), self.assertRaises(ValueError):
                check_shell(code, {})

        # 3. Java else-if chain reset, 4. instanceof pattern & static import, 5. Rust closure-in-cond & env partial branch
        scan_pocs = {
            "src/BadJavaElseIfReset.java": (
                'import java.util.*;\n'
                'class BadJavaElseIfReset {\n'
                '    void run(boolean c1, boolean c2, String dyn) {\n'
                '        List<String> cmd = new ArrayList<String>();\n'
                '        cmd.add("setprop");\n'
                '        if (c1) {\n'
                '            hashCode();\n'
                '        } else if (c2) {\n'
                '            cmd.add("sys.danpung.ok2");\n'
                '        } else {\n'
                '            cmd.add("sys.danpung.ok3");\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaInstanceofBlock.java": (
                'class BadJavaInstanceofBlock {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void f(Object obj) {\n'
                '        if (obj instanceof String KEY) {\n'
                '            SystemProperties.set(KEY, "1");\n'
                '        }\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaInstanceofBraceless.java": (
                'class BadJavaInstanceofBraceless {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void f(Object obj) {\n'
                '        if (obj instanceof String KEY) SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaInstanceofEarlyReturn.java": (
                'class BadJavaInstanceofEarlyReturn {\n'
                '    static final String KEY = "sys.danpung.ok";\n'
                '    void f(Object obj) {\n'
                '        if (!(obj instanceof String KEY)) return;\n'
                '        SystemProperties.set(KEY, "1");\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaStaticImportSet.java": (
                'import static android.os.SystemProperties.set;\n'
                'class BadJavaStaticImportSet {\n'
                f'    void run() {{ set("{long_name}", "1"); }}\n'
                '}\n'
            ),
            "src/BadJavaStaticImportStar.java": (
                'import static android.os.SystemProperties.*;\n'
                'class BadJavaStaticImportStar {\n'
                f'    void run() {{ set("{long_name}", "1"); }}\n'
                '}\n'
            ),
            "src/bad_rust_elseif_closure_cond.rs": (
                'use std::process::Command;\n'
                'pub fn bad(c1: bool, xs: &[i32], dyn_k: &str) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    if c1 {\n'
                '        /* empty */\n'
                '    } else if xs.iter().any(|x| { *x > 0 }) {\n'
                '        cmd.arg("sys.danpung.ok1");\n'
                '    } else {\n'
                '        cmd.arg("sys.danpung.ok2");\n'
                '    }\n'
                '    cmd.arg(dyn_k);\n'
                '}\n'
            ),
            "src/bad_rust_env_partial_branch.rs": (
                'use std::process::Command;\n'
                'pub fn bad(c1: bool, c2: bool, dyn_k: &str) {\n'
                '    let mut cmd = Command::new("env");\n'
                '    if c1 {\n'
                '        cmd.arg("setprop");\n'
                '        if c2 {\n'
                '            cmd.arg("sys.danpung.ok");\n'
                '        }\n'
                '    }\n'
                '    cmd.arg(dyn_k).arg("1");\n'
                '}\n'
            ),
            "src/bad_rust_env_missing_arg_branch.rs": (
                'use std::process::Command;\n'
                'pub fn bad(c1: bool, c2: bool) {\n'
                '    let mut cmd = Command::new("env");\n'
                '    if c1 {\n'
                '        cmd.arg("setprop");\n'
                '        if c2 {\n'
                '            cmd.arg("sys.danpung.ok");\n'
                '        }\n'
                '    }\n'
                '}\n'
            ),
        }
        for rel, src in scan_pocs.items():
            with self.subTest(scan=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

    def test_round8_lexer_and_ast_edges(self):
        """8차 감사에서 도출된 6개 렉서·AST 미세 우회(D1..D6)와 긍정 대조군을 모두 검증한다."""
        long_name = "persist.danpung.this_is_over_31_bytes"

        # 1) 긍정 대조군: 정상 줄 이어쓰기·다중줄 따옴표·명령 치환·루프 case 허용목록·Java/Rust/Python 안전 패턴
        check_shell(
            'setprop \\\n'
            '    persist.danpung.ok 1\n'
            'p="persist.danpung.ok\\\n'
            '2"\n'
            'setprop "$p" 1\n'
            'echo \\\\\n'
            'setprop persist.danpung.ok3 1\n'
            'f_multiline() {\n'
            '    local p=persist.danpung.ok4\n'
            '    echo "hello\n'
            'world"\n'
            '    setprop "$p" 1\n'
            '}\n'
            'x="$(echo " # "; echo \'"\')"\n'
            'y="`echo \'"\'`"\n'
            'z="$(case a in a) echo \'"\' ;; esac)"\n'
            'p2=persist.danpung.ok5\n'
            'setprop "$p2" 1\n'
            'while IFS="=" read -r _k _v; do\n'
            '    case "$_k" in persist.danpung.ok6|persist.danpung.ok7) ;; *) continue ;; esac\n'
            '    setprop "$_k" 1\n'
            'done < /tmp/x\n',
            {},
        )
        good_files = [
            (
                Path("src/GoodJavaCondRemoveReadd.java"),
                'import java.util.*;\n'
                'class GoodJavaCondRemoveReadd {\n'
                '    void run(boolean c, String val) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        if (c) {\n'
                '            cmd.remove(1);\n'
                '            cmd.add("sys.danpung.ok2");\n'
                '        } else {\n'
                '            cmd.remove(1);\n'
                '            cmd.add("sys.danpung.ok3");\n'
                '        }\n'
                '        cmd.add(val);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n',
            ),
            (
                Path("src/GoodJavaCondClearReaddBoth.java"),
                'import java.util.*;\n'
                'class GoodJavaCondClearReaddBoth {\n'
                '    void run(boolean c, String val) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        if (c) {\n'
                '            cmd.clear();\n'
                '            cmd.add("setprop");\n'
                '            cmd.add("sys.danpung.ok2");\n'
                '        }\n'
                '        cmd.add(val);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n',
            ),
            (
                Path("src/good_rust_rebind_ok.rs"),
                'use std::process::Command;\n'
                'pub fn ok(cond: bool) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    let cmd = cmd.arg("sys.danpung.ok").arg("1").status();\n'
                '    let _ = cmd.is_ok();\n'
                '    let mut cmd2 = Command::new("setprop");\n'
                '    cmd2.arg("sys.danpung.ok2").arg("1").status();\n'
                '    if cond { let _ = 1; }\n'
                '    let cmd2 = 42;\n'
                '    let _ = cmd2;\n'
                '}\n',
            ),
            (
                Path("src/lib.rs"),
                'use std::process::Command;\n'
                'pub const KEY: &str = "sys.danpung.ok";\n'
                'pub fn ok() {\n'
                '    let _ = Command::new("setprop").arg(crate::KEY).arg("1").status();\n'
                '}\n',
            ),
            (
                Path("src/sub_ok.rs"),
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'mod inner {\n'
                '    use std::process::Command;\n'
                '    pub fn ok() {\n'
                '        let _ = Command::new("setprop").arg(super::KEY).arg("1").status();\n'
                '    }\n'
                '}\n',
            ),
            (
                Path("tools/good_py_add_static.py"),
                'import subprocess\n'
                'def run(val):\n'
                '    subprocess.run("setprop" + " " + "persist.danpung.ok" + " " + val, shell=True)\n'
                '    subprocess.run(["set" + "prop", "persist.danpung.ok", "1"])\n',
            ),
        ]
        self.assertEqual(scan(good_files, {}), [])

        # 2) 부정 PoC: D1..D3 셸 렉서·명령 치환·case 허용 목록
        shell_pocs = {
            "d1a_comment_trailing_backslash": (
                '# comment \\\n'
                f'setprop "{long_name}" 1\n'
            ),
            "d1a_escaped_backslash_eol": (
                'echo \\\\\n'
                f'setprop "{long_name}" 1\n'
            ),
            "d1a_single_quote_backslash_newline": (
                "p='persist.danpung.ok\\\n"
                "x'\n"
                'setprop "$p" 1\n'
            ),
            "d1a_ansi_sq_backslash_newline": (
                "p=$'persist.danpung.ok\\\n"
                "x'\n"
                'setprop "$p" 1\n'
            ),
            "d1b_multiline_dquote_trailing_rbrace": (
                'p=short\n'
                'f() {\n'
                '    local p=$1\n'
                '    echo "hello\n'
                '" }\n'
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "d1b_multiline_squote_trailing_rbrace": (
                'p=short\n'
                'f() {\n'
                '    local p=$1\n'
                "    echo 'hello\n"
                "' }\n"
                '    setprop "$p" 1\n'
                '}\n'
            ),
            "d2_cmdsubst_in_dquote_hash_comment": (
                f'x="$(echo " # "; setprop "{long_name}" 1)"\n'
            ),
            "d2_cmdsubst_in_dquote_squote_dquote": (
                ': "$(echo \'"\')"\n'
                f'setprop "{long_name}" 1\n'
            ),
            "d2_cmdsubst_in_dquote_rebind_after": (
                'p=short\n'
                f'x="$(echo \'"\')"; p="{long_name}"\n'
                'setprop "$p" 1\n'
            ),
            "d2_cmdsubst_in_dquote_word_mutation": (
                'p=short\n'
                'x="$(echo \'"\')"; : "${p:=$1}"\n'
                'setprop "$p" 1\n'
            ),
            "d2_backtick_in_dquote_word_mutation": (
                'p=short\n'
                'x="`echo \'"\'`"; : "${p:=$1}"\n'
                'setprop "$p" 1\n'
            ),
            "d2_cmdsubst_case_in_dquote_rebind": (
                'p=short\n'
                f'x="$(case a in a) echo \'"\' ;; esac)"; p="{long_name}"\n'
                'setprop "$p" 1\n'
            ),
            "d2_cmdsubst_multiline_comment_paren": (
                'x="$(\n'
                '    # comment with ) and "\n'
                f'    setprop "{long_name}" 1\n'
                ')"\n'
            ),
            "d3_case_allowlist_outside_loop": (
                'read -r p < /tmp/x\n'
                'case "$p" in persist.danpung.ok) ;; *) continue ;; esac\n'
                'setprop "$p" 1\n'
            ),
            "d3_case_allowlist_false_and": (
                'while read -r p; do\n'
                '    false && case "$p" in persist.danpung.ok) ;; *) continue ;; esac\n'
                '    setprop "$p" 1\n'
                'done < /tmp/x\n'
            ),
            "d3_case_allowlist_true_or": (
                'while read -r p; do\n'
                '    true || case "$p" in persist.danpung.ok) ;; *) continue ;; esac\n'
                '    setprop "$p" 1\n'
                'done < /tmp/x\n'
            ),
            "d3_case_allowlist_pipe_in": (
                'while read -r p; do\n'
                '    echo hi | case "$p" in persist.danpung.ok) ;; *) continue ;; esac\n'
                '    setprop "$p" 1\n'
                'done < /tmp/x\n'
            ),
            "d3_case_allowlist_pipe_out": (
                'while read -r p; do\n'
                '    case "$p" in persist.danpung.ok) ;; *) continue ;; esac | cat\n'
                '    setprop "$p" 1\n'
                'done < /tmp/x\n'
            ),
            "d3_case_allowlist_subshell_outer_read": (
                'while read -r p; do\n'
                '    ( case "$p" in persist.danpung.ok) ;; *) continue ;; esac; setprop "$p" 1 )\n'
                'done < /tmp/x\n'
            ),
            "d3_case_allowlist_subshell_inner_read": (
                'while true; do\n'
                '    ( read -r p < /tmp/x; case "$p" in persist.danpung.ok) ;; *) continue ;; esac; setprop "$p" 1 )\n'
                'done\n'
            ),
            "d3_case_allowlist_closed_if": (
                'while read -r p; do\n'
                '    if false; then case "$p" in persist.danpung.ok) ;; *) continue ;; esac; fi\n'
                '    setprop "$p" 1\n'
                'done < /tmp/x\n'
            ),
            "d3_case_allowlist_intervening_stmt": (
                'while read -r p; do\n'
                '    case "$p" in persist.danpung.ok) ;; *) continue ;; esac\n'
                '    echo hi\n'
                '    setprop "$p" 1\n'
                'done < /tmp/x\n'
            ),
        }
        for name, script in shell_pocs.items():
            with self.subTest(shell=name):
                with self.assertRaises(ValueError):
                    check_shell(script, {})

        # 3) 부정 PoC: D4 Java List 조건부 remove/clear/set · D5 Rust 재바인딩 우변/모듈 스코프 · D6 Python BinOp(Add)
        scan_pocs = {
            "src/BadJavaCondRemove.java": (
                'import java.util.*;\n'
                'class BadJavaCondRemove {\n'
                '    void run(boolean c, String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        if (c) {\n'
                '            cmd.remove(1);\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaCondClear.java": (
                'import java.util.*;\n'
                'class BadJavaCondClear {\n'
                '    void run(boolean c, String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        if (c) {\n'
                '            cmd.clear();\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaCondClearReaddProg.java": (
                'import java.util.*;\n'
                'class BadJavaCondClearReaddProg {\n'
                '    void run(boolean c, String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        if (c) {\n'
                '            cmd.clear();\n'
                '            cmd.add("setprop");\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaSwitchRemove.java": (
                'import java.util.*;\n'
                'class BadJavaSwitchRemove {\n'
                '    void run(int x, String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        switch (x) {\n'
                '            case 1:\n'
                '                cmd.remove(1);\n'
                '                break;\n'
                '            default:\n'
                '                break;\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaCondSetReplace.java": (
                'import java.util.*;\n'
                'class BadJavaCondSetReplace {\n'
                '    void run(boolean c, String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        if (c) {\n'
                '            cmd.set(0, "env");\n'
                '            cmd.set(1, "setprop");\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/BadJavaNestedLoopRemove.java": (
                'import java.util.*;\n'
                'class BadJavaNestedLoopRemove {\n'
                '    void run(boolean a, int n, String dyn) throws Exception {\n'
                '        List<String> cmd = new ArrayList<>();\n'
                '        cmd.add("setprop");\n'
                '        cmd.add("sys.danpung.ok");\n'
                '        if (a) {\n'
                '            for (int i = 0; i < n; i++) {\n'
                '                cmd.remove(1);\n'
                '            }\n'
                '        }\n'
                '        cmd.add(dyn);\n'
                '        new ProcessBuilder(cmd).start();\n'
                '    }\n'
                '}\n'
            ),
            "src/bad_rust_rebind_rhs.rs": (
                'use std::process::Command;\n'
                'pub fn bad(dyn_k: &str) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    let cmd = cmd.arg(dyn_k).arg("1").status();\n'
                '    let _ = cmd;\n'
                '}\n'
            ),
            "src/bad_rust_rebind_self_builder.rs": (
                'use std::process::Command;\n'
                'pub fn bad(c: bool, dyn_k: &str) {\n'
                '    let mut cmd = Command::new("setprop");\n'
                '    if c {\n'
                '        cmd.arg("sys.danpung.ok");\n'
                '    }\n'
                '    let cmd = cmd.env("A", "B");\n'
                '    let _ = cmd.arg(dyn_k).arg("1").status();\n'
                '}\n'
            ),
            "src/sub.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'pub fn bad() {\n'
                '    let _ = Command::new("setprop").arg(super::KEY).arg("1").status();\n'
                '}\n'
            ),
            "src/sub_crate.rs": (
                'use std::process::Command;\n'
                'const KEY: &str = "sys.danpung.ok";\n'
                'pub fn bad() {\n'
                '    let _ = Command::new("setprop").arg(crate::KEY).arg("1").status();\n'
                '}\n'
            ),
            "tools/bad_py_add_shell_dyn.py": (
                'import subprocess\n'
                'def bad(dyn):\n'
                '    subprocess.run("setprop" + " " + dyn + " 1", shell=True)\n'
            ),
            "tools/bad_py_add_split_setprop.py": (
                'import subprocess\n'
                'LONG_NAME = "persist.danpung.this_is_over_31_bytes"\n'
                'def bad():\n'
                '    subprocess.run("set" + "prop " + LONG_NAME, shell=True)\n'
            ),
            "tools/bad_py_add_bytes_long.py": (
                'import subprocess\n'
                'def bad():\n'
                f'    subprocess.run(b"set" + b"prop " + b"{long_name} 1", shell=True)\n'
            ),
            "tools/bad_py_add_no_space_dyn.py": (
                'import subprocess\n'
                'def bad(dyn):\n'
                '    subprocess.run("setprop" + dyn, shell=True)\n'
            ),
            "tools/bad_py_argv_split_setprop.py": (
                'import subprocess\n'
                'def bad(dyn):\n'
                '    subprocess.run(["set" + "prop", dyn, "1"])\n'
            ),
        }
        for rel, src in scan_pocs.items():
            with self.subTest(scan=rel):
                errs = scan([(Path(rel), src)], {})
                self.assertEqual(len(errs), 1, (rel, errs))

    def test_synthetic_tree_scans_each_root_and_skips_legacy(self):
        name = "p" * 32
        inputs = {
            "packaging/runtime/test.sh": f'setprop "{name}" 1',
            "packaging/runtime/NEMESIS.data": f"[prop.18]\nkey={name}\nvalue=1",
            "src/Probe.java": (
                f'class Probe {{ static final String NAME = "{name}";\n'
                'void test() { Class.forName("android.os.SystemProperties").getMethod("set", String.class, '
                'String.class).invoke(null, NAME, ""); } }'
            ),
            "src/Probe.c": f'__system_property_set("{name}", "");',
            "src/Probe.rs": f'fn f() {{ let _ = Command::new("setprop").arg("{name}").arg("1"); }}',
            "src/hook.smali.inc": (f'const-string v0, "{name}"\n'
                                   'invoke-static {v0, v1}, Landroid/os/SystemProperties;->set('
                                   'Ljava/lang/String;Ljava/lang/String;)V'),
            "toolchain/build.py": f'subprocess.run(["adb", "shell", "setprop", "{name}", ""])',
            "tools/settings.sh": f'for p in $PROPS; do\n ls_setprop "$p" 1\ndone',
        }
        files = {**inputs, "legacy/old.sh": inputs["packaging/runtime/test.sh"]}
        errors = scan(((Path(rel), source) for rel, source in files.items()), {})
        self.assertEqual(set(inputs), {e.split(": ", 1)[0] for e in errors}, errors)


if __name__ == "__main__":
    unittest.main()
