import ctypes
import errno
import os
from pathlib import Path
import sys


class PathBeneathRule(ctypes.Structure):
    _pack_ = 1
    _fields_ = [("allowed_access", ctypes.c_uint64), ("parent_fd", ctypes.c_int32)]


def restrict_filesystem(resolve):
    # Landlock ABI 3 handles all filesystem rights through truncate.
    syscall = ctypes.CDLL(None).syscall
    syscall.restype = ctypes.c_long
    create = resolve(b"landlock_create_ruleset")
    add = resolve(b"landlock_add_rule")
    restrict = resolve(b"landlock_restrict_self")
    if min(create, add, restrict) < 0 or syscall(create, None, 0, 1) < 3:
        raise SystemExit("Required fixture filesystem restrictions unavailable.")
    handled = ctypes.c_uint64((1 << 15) - 1)
    ruleset = syscall(create, ctypes.byref(handled), ctypes.c_size_t(ctypes.sizeof(handled)), 0)
    if ruleset < 0:
        raise SystemExit(1)
    try:
        execute, read = 1 << 0, (1 << 2) | (1 << 3)
        for path in ("/usr", "/planner"):
            parent = os.open(path, os.O_PATH | os.O_CLOEXEC)
            try:
                # LANDLOCK_RULE_PATH_BENEATH = 1
                rule = PathBeneathRule(execute | read, parent)
                if syscall(add, ruleset, 1, ctypes.byref(rule), 0):
                    raise SystemExit(1)
            finally:
                os.close(parent)
        if syscall(restrict, ruleset, 0):
            raise SystemExit(1)
    finally:
        os.close(ruleset)


def main():
    seccomp = ctypes.CDLL("libseccomp.so.2")
    seccomp.seccomp_init.argtypes = [ctypes.c_uint32]
    seccomp.seccomp_init.restype = ctypes.c_void_p
    seccomp.seccomp_rule_add.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int, ctypes.c_uint]
    seccomp.seccomp_syscall_resolve_name.argtypes = [ctypes.c_char_p]
    seccomp.seccomp_load.argtypes = [ctypes.c_void_p]
    seccomp.seccomp_release.argtypes = [ctypes.c_void_p]
    restrict_filesystem(seccomp.seccomp_syscall_resolve_name)
    allow, deny = 0x7FFF0000, 0x00050000 | errno.EPERM
    rules = seccomp.seccomp_init(allow)
    if not rules:
        raise SystemExit(1)
    try:
        # Deny sockets, process-group escapes and mode changes (outside Landlock's scope).
        resolve = seccomp.seccomp_syscall_resolve_name
        denied = [resolve(name) for name in (b"socket", b"socketpair", b"io_uring_setup", b"setsid",
                                             b"setpgid", b"fchmod", b"fchmodat", b"fchmodat2")]
        chmod = resolve(b"chmod")
        if chmod >= 0:  # Architectures such as arm64 only provide the *at variants.
            denied.append(chmod)
        for number in denied:
            if number < 0 or seccomp.seccomp_rule_add(rules, deny, number, 0):
                raise SystemExit(1)
        if seccomp.seccomp_load(rules):
            raise SystemExit(1)
    finally:
        seccomp.seccomp_release(rules)
    fixture = str(Path(__file__).with_name("fake_cli.py"))
    os.execv(fixture, [fixture, *sys.argv[1:]])


if __name__ == "__main__":
    main()
