import ctypes
import errno
import os
from pathlib import Path
import sys


def main():
    seccomp = ctypes.CDLL("libseccomp.so.2")
    seccomp.seccomp_init.argtypes = [ctypes.c_uint32]
    seccomp.seccomp_init.restype = ctypes.c_void_p
    seccomp.seccomp_rule_add.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int, ctypes.c_uint]
    seccomp.seccomp_syscall_resolve_name.argtypes = [ctypes.c_char_p]
    seccomp.seccomp_load.argtypes = [ctypes.c_void_p]
    seccomp.seccomp_release.argtypes = [ctypes.c_void_p]
    allow, deny = 0x7FFF0000, 0x00050000 | errno.EPERM
    rules = seccomp.seccomp_init(allow)
    if not rules:
        raise SystemExit(1)
    try:
        # No untrusted sockets or process-group escapes. Docker supplies the outer boundary.
        for name in (b"socket", b"socketpair", b"io_uring_setup", b"setsid", b"setpgid"):
            number = seccomp.seccomp_syscall_resolve_name(name)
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
