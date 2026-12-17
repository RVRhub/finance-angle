import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

from worker import CODEX, CODEX_HOME, CODEX_WORKDIR, INSTRUCTIONS, SCHEMA, configure_planner


@unittest.skipUnless(sys.platform == "linux", "requires the Linux worker process controls")
class CodexAdapterTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.cwd = directory.name
        self.commands = []
        self.version = b"codex-cli 0.178.0\n"
        self.status = b"Logged in using ChatGPT\n"
        self.reply = b'{"tool":"CURRENT_SUMMARY","month":null,"compareMonth":null}'
        self.diagnostics = b"synthetic diagnostic"
        self.exit_code = 0
        self.delay = 0
        self.request = {"question": '--resume $(printf synthetic)\né', "today": "2026-12-17"}
        self.plan, self.preflight = configure_planner("codex", launch_isolated=self.launch_synthetic)

    def launch_synthetic(self, argv, **kwargs):
        self.commands.append(argv)
        self.assertEqual(argv[0], CODEX)
        self.assertEqual(kwargs["cwd"], CODEX_WORKDIR)
        self.assertEqual(kwargs["env"], {
            "HOME": CODEX_WORKDIR, "CODEX_HOME": CODEX_HOME, "PATH": "/nonexistent",
            "LC_ALL": "C.UTF-8",
        })
        self.assertTrue(kwargs["start_new_session"])
        self.assertTrue(kwargs["close_fds"])
        kwargs["cwd"] = self.cwd
        if argv[-1] == "--version":
            stdout, stderr, status, delay = self.version, b"", 0, 0
            expected = b""
        elif argv[-2:] == ("login", "status"):
            stdout, stderr, status, delay = b"", self.status, 0, 0
            expected = b""
        else:
            stdout, stderr, status, delay = self.reply, self.diagnostics, self.exit_code, self.delay
            expected = json.dumps({"instructions": INSTRUCTIONS, **self.request},
                                  ensure_ascii=False).encode("utf-8")
        script = (
            "import sys, time\n"
            f"assert sys.stdin.buffer.read() == {expected!r}\n"
            f"time.sleep({delay!r})\n"
            f"sys.stdout.buffer.write({stdout!r})\n"
            f"sys.stderr.buffer.write({stderr!r})\n"
            f"sys.exit({status})\n"
        )
        self.child = subprocess.Popen([sys.executable, "-I", "-c", script], **kwargs)
        return self.child

    def test_fixed_command_and_structured_output_with_untrusted_question(self):
        with patch.dict(os.environ, {"OPENAI_API_KEY": "synthetic", "PLANNER_TOKEN": "synthetic",
                                     "CODEX_HOME": "/unrelated"}):
            deadline = time.monotonic() + 5
            self.preflight(deadline)
            self.assertEqual(self.plan({**self.request, "unrelated": "synthetic"}, deadline),
                             json.loads(self.reply))

        version, login, execute = self.commands
        self.assertEqual(version[1:], ("--version",))
        self.assertEqual(login[1:], (
            "-c", 'forced_login_method="chatgpt"', "-c", 'cli_auth_credentials_store="file"',
            "login", "status",
        ))
        self.assertEqual(execute[:5], login[:5])
        self.assertEqual(execute[-8:], (
            "--skip-git-repo-check", "--color", "never", "--model", "gpt-6-luna",
            "--output-schema", str(SCHEMA), "-",
        ))
        for option in ("--ephemeral", "--ignore-user-config", "--ignore-rules",
                       'approval_policy="never"', 'web_search="disabled"', 'mcp_servers={}',
                       "shell_tool", "apps", "plugins", "hooks", "read-only"):
            self.assertIn(option, execute)
        self.assertNotIn(self.request["question"], execute)
        self.assertNotIn("resume", execute)

    def test_rejects_missing_isolation_and_unknown_mode(self):
        for mode in ("codex", "unknown"):
            with self.subTest(mode=mode), self.assertRaises(SystemExit):
                configure_planner(mode)

    def test_rejects_unverified_version_before_login(self):
        self.version = b"codex-cli 0.178.1\n"
        with self.assertRaises(ValueError):
            self.preflight(time.monotonic() + 5)
        self.assertEqual(self.commands, [(CODEX, "--version")])

    def test_rejects_missing_or_non_chatgpt_auth(self):
        for status in (b"Not logged in", b"Logged in using an API key", b""):
            self.status = status
            with self.subTest(status=status), self.assertRaises(ValueError):
                self.preflight(time.monotonic() + 5)
        self.assertTrue(all(command[-1] != "-" for command in self.commands))

    def test_rejects_bad_response_nonzero_exit_and_large_streams(self):
        for reply, diagnostics, status in (
            (b"invalid JSON", b"", 0),
            (b'{"tool":"RUN_SQL","month":null,"compareMonth":null}', b"", 0),
            (b'{"tool":"UNSUPPORTED","tool":"CURRENT_SUMMARY","month":null,"compareMonth":null}', b"", 0),
            (b'{"tool":"CURRENT_SUMMARY","month":null,"compareMonth":null,"data":"synthetic"}', b"", 0),
            (self.reply, b"", 1),
            (self.reply + b" " * 512, b"", 0),
            (self.reply, b"x" * (16 * 1024 + 1), 0),
        ):
            self.reply, self.diagnostics, self.exit_code = reply, diagnostics, status
            with self.subTest(reply=reply[:20], status=status), self.assertRaises(ValueError):
                self.plan(self.request, time.monotonic() + 5)

    def test_timeout_reaps_process(self):
        self.delay = 10
        with self.assertRaises(TimeoutError):
            self.plan(self.request, time.monotonic() + 1.2)
        self.assertIsNotNone(self.child.returncode)
        with self.assertRaises(ProcessLookupError):
            os.kill(self.child.pid, 0)
