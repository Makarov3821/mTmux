import argparse
import json
import os
from pathlib import Path
import signal
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description="Isolated loopback Orca Server fixture (Linux)")
    parser.add_argument("node", type=Path)
    parser.add_argument("server", type=Path)
    parser.add_argument("profile", type=Path)
    parser.add_argument("port", type=int)
    parser.add_argument("--chat-codex", type=Path, help="Codex binary for a private loopback model fixture")
    parser.add_argument("--chat-opencode", type=Path, help="Also exercise OpenCode with the local model")
    parser.add_argument("--changes", action="store_true", help="Seed a disposable Git worktree for Chat review tests")
    args = parser.parse_args()
    if args.changes and not args.chat_codex:
        parser.error("--changes requires --chat-codex")
    if args.chat_opencode and not args.chat_codex:
        parser.error("--chat-opencode requires --chat-codex")
    home = args.profile.resolve()
    home.relative_to(Path(".tools/t").resolve())
    home.mkdir(mode=0o700)
    data = home / "data"
    work = home / "work"
    work.mkdir()
    cli = data / "cli/bin/orca-ide"
    env = dict(HOME=str(home), TMPDIR=str(home), PATH="/usr/bin:/bin",
               ORCA_USER_DATA=str(data), ORCA_USER_DATA_PATH=str(data))
    if args.changes:
        def git(*command):
            subprocess.run(["git", *command], cwd=work, check=True, env=env, stdout=subprocess.DEVNULL)
        git("init", "-b", "main")
        (work / "sample.txt").write_text("one\noriginal\n")
        (work / "gone.txt").write_text("deleted\n")
        (work / "binary.bin").write_bytes(b"\0old")
        git("add", ".")
        git("-c", "user.email=fixture@example.invalid", "-c", "user.name=Fixture", "commit", "-m", "baseline")
        (work / "sample.txt").write_text("one\nindex\n")
        git("add", "sample.txt")
        (work / "sample.txt").write_text("one\nworking\n")
        (work / "gone.txt").unlink()
        (work / "binary.bin").write_bytes(b"\0new")
        (work / "新 文件.md").write_text("# local preview\n")
    if not args.chat_codex:
        # The Android terminal probe changes directory before tapping relative links.
        import base64
        preview = work / "preview"
        preview.mkdir()
        (preview / "guide.md").write_text("# Orca terminal preview\n")
        (preview / "icon.svg").write_text('<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32"><circle cx="16" cy="16" r="12"/></svg>')
        (preview / "image.png").write_bytes(base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
    if args.chat_codex:
        import orca_chat_fixture
        model = orca_chat_fixture.install(home, env, args.chat_codex, args.chat_opencode)

    def run(*command):
        output = subprocess.check_output([cli, *command, "--environment", "local", "--json"],
                                         env=env, cwd=home, timeout=20)
        return json.loads(output)["result"]

    with (home / "server.log").open("x") as log:
        server = subprocess.Popen([args.node.resolve(), args.server.resolve(), "--bind", "127.0.0.1",
                                   "--port", str(args.port), "--no-pairing", "--refuse-public"],
                                  cwd=home, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 40
            while not (cli.exists() and (data / "orca-runtime.json").exists()):
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Orca startup failed, inspect the private fixture log")
                time.sleep(0.2)
            status = run("status")["runtime"]
            run("repo", "add", "--path", work, "--kind", "folder")
            command = 'export MTMUX_RUN=$$; echo G0-START-$$; sleep 3; echo G0-OFFLINE-$$'
            if not args.chat_codex:
                command += "; echo HISTORY preview/guide.md"
            terminal = run("terminal", "create", "--worktree", f"path:{work}", "--title", "mtmux-g0",
                           "--command", command)["terminal"]
            record = dict(cli=str(cli), port=args.port, runtime=status["runtimeId"],
                          version=status["appVersion"], terminal=terminal["handle"],
                          incarnation=terminal["incarnationId"], pid=terminal["processId"],
                          offlineSince=time.time())
            if args.chat_codex:
                record["chatFixture"] = "loopback-codex"
                record["changes"] = args.changes
                record["openCode"] = args.chat_opencode is not None
            (home / "fixture.json").write_text(json.dumps(record))
            print("ready", record["version"], args.port, flush=True)
            while not (home / "stop").exists():
                if server.poll() is not None:
                    raise RuntimeError("Orca stopped")
                time.sleep(0.5)
            run("terminal", "close", "--terminal", terminal["handle"])
        finally:
            if args.chat_codex:
                model.shutdown()
                model.server_close()
            server.terminate()
            server.wait(timeout=15)
            # 只清理此临时目录内启动的守护进程。
            for record in sorted((data / "daemon").glob("*.pid")):
                pid = json.loads(record.read_text())["pid"]
                cmd = Path(f"/proc/{pid}/cmdline")
                if cmd.exists() and os.fsencode(str(data / "daemon") + "/") in cmd.read_bytes():
                    os.kill(pid, signal.SIGTERM)


if __name__ == "__main__":
    main()
