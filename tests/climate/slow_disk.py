"""저장 장치가 밀린 상태를 만든다. 표식 파일이 있는 동안 대상 프로그램이 부른 fdatasync는 끝나지 않는다.

사용: slow_disk.py <표식 파일> <프로그램> [인수...]
"""
import ctypes
import os
import platform
import signal
import struct
import sys

TRACEME, SYSCALL, SETOPTIONS, SYSCALL_INFO = 0, 24, 0x4200, 0x420E
OPTIONS = 0x1 | 0x8 | 0x10 | 0x100000  # TRACESYSGOOD, TRACECLONE, TRACEEXEC, EXITKILL
WALL, ENTRY = 0x40000000, 1
FDATASYNC = {"x86_64": 75, "aarch64": 83}.get(platform.machine())
libc = ctypes.CDLL(None)
libc.ptrace.argtypes = (ctypes.c_long, ctypes.c_long, ctypes.c_void_p, ctypes.c_void_p)
libc.ptrace.restype = ctypes.c_long


def syncing(thread):
    info = ctypes.create_string_buffer(88)
    libc.ptrace(SYSCALL_INFO, thread, len(info), ctypes.addressof(info))
    return info.raw[0] == ENTRY and struct.unpack_from("<Q", info.raw, 24)[0] == FDATASYNC


def main(flag, *program):
    child = os.fork()
    if not child:
        libc.ptrace(TRACEME, 0, None, None)
        os.kill(os.getpid(), signal.SIGSTOP)
        os.execv(program[0], program)
    os.waitpid(child, 0)
    libc.ptrace(SETOPTIONS, child, None, OPTIONS)
    signal.pthread_sigmask(signal.SIG_BLOCK, (signal.SIGCHLD, signal.SIGTERM))
    known, held = {child}, set()
    libc.ptrace(SYSCALL, child, None, None)
    while True:
        thread, status = os.waitpid(-1, WALL | os.WNOHANG)
        if not thread:
            if held and not os.path.exists(flag):
                for stuck in held:
                    libc.ptrace(SYSCALL, stuck, None, None)
                held.clear()
            woken = signal.sigtimedwait((signal.SIGCHLD, signal.SIGTERM), .01 if held else 1)
            if woken and woken.si_signo == signal.SIGTERM:
                os.kill(child, signal.SIGTERM)
            continue
        if not os.WIFSTOPPED(status):
            if thread == child:
                return os.waitstatus_to_exitcode(status)
            continue
        cause = os.WSTOPSIG(status)
        if cause == signal.SIGTRAP | 0x80:
            if syncing(thread) and os.path.exists(flag):
                held.add(thread)
                continue
            cause = 0
        elif status >> 16 or cause == signal.SIGSTOP and thread not in known:
            cause = 0  # exec, 새 스레드의 시작
        known.add(thread)
        libc.ptrace(SYSCALL, thread, None, cause)


if __name__ == "__main__":
    raise SystemExit(main(*sys.argv[1:]))
