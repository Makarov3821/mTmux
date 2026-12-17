import os
import argparse
import base64
import json
from pathlib import Path
import pwd
import shutil
import socket
import shlex
import sys
import subprocess
import tempfile
import time


def main():
    parser = argparse.ArgumentParser(description="Disposable OpenSSH fixture on loopback")
    parser.add_argument("--android", action="store_true", help="Run Android UI + shell tests on an attached test device/emulator")
    parser.add_argument("--test-class", help="Optional Android instrumentation class or class#method filter")
    parser.add_argument("--core-test", action="append", help="Optional Gradle --tests filter for the loopback JVM fixture")
    parser.add_argument("--orca", action="store_true", help="Run Mobile integration against an isolated local Orca fixture")
    parser.add_argument("--orca-fixture", type=Path, help="Private fixture directory created by orca_fixture.py")
    parser.add_argument("--orca-chat", action="store_true", help="Run only the Phase 3 Mobile chat probes")
    parser.add_argument("--second-orca", type=Path, help="Second independent fixture for concurrent JVM testing")
    parser.add_argument("--third-orca", type=Path, help="Third independent fixture for the G1 inventory test")
    parser.add_argument("--long-orca-idle", action="store_true", help="Keep the live terminal quiet for 75 seconds")
    parser.add_argument("--orca-recovery", action="store_true", help="Exercise SSH drop and WebView restart on a disposable API 29+ emulator")
    parser.add_argument("--orca-stress", action="store_true", help="Run ten minutes of output through the Android terminal")
    parser.add_argument("--probe-pty", action="store_true", help="Check fixture PTY allocation using an isolated OpenSSH client")
    parser.add_argument("--android-variant", choices=("standard", "voice"), default="standard",
                        help="Product flavor used for Android tests (default: standard)")
    options = parser.parse_args()
    if options.orca_chat and (not options.orca_fixture or options.second_orca or options.long_orca_idle or options.orca_stress or options.orca_recovery):
        parser.error("--orca-chat requires one --orca-fixture without terminal stress/recovery flags")
    if options.orca_fixture:
        options.orca = True
        profile = options.orca_fixture.resolve()
        profile.relative_to(Path(".tools/t").resolve())
        fixture = json.loads((profile / "fixture.json").read_text())
        if options.orca_chat and fixture.get("chatFixture") != "loopback-codex":
            parser.error("--orca-chat requires a disposable fixture started with --chat-codex")
        if Path(fixture["cli"]) != profile / "data/cli/bin/orca-ide":
            parser.error("Orca CLI does not belong to this fixture")
        for key, field in (("CLI", "cli"), ("PORT", "port"), ("ID", "runtime"), ("TERMINAL", "terminal")):
            os.environ[f"MTMUX_ORCA_TEST_{key}"] = str(fixture[field])
        os.environ["MTMUX_ORCA_FIXTURE"] = str(profile)
        print("Orca", fixture["version"], "seconds since terminal creation:",
              round(time.time() - fixture["offlineSince"]), flush=True)
    if options.second_orca:
        if not options.orca_fixture or options.android:
            parser.error("--second-orca requires --orca-fixture in JVM mode")
        secondary = options.second_orca.resolve()
        secondary.relative_to(Path(".tools/t").resolve())
        os.environ["MTMUX_ORCA_SECOND"] = str(secondary)
    if options.third_orca:
        if not options.second_orca:
            parser.error("--third-orca requires --second-orca and --orca-fixture")
        third = options.third_orca.resolve()
        third.relative_to(Path(".tools/t").resolve())
        if len({profile, secondary, third}) != 3:
            parser.error("G1 requires three distinct fixture directories")
        os.environ["MTMUX_ORCA_G1_SERVERS"] = ",".join(map(str, (profile, secondary, third)))
    if options.long_orca_idle:
        if not options.orca_fixture or options.android:
            parser.error("--long-orca-idle requires --orca-fixture in JVM mode")
        os.environ["MTMUX_ORCA_LONG_IDLE"] = "1"
    if (options.orca_stress or options.orca_recovery) and not (options.android and options.orca_fixture):
        parser.error("--orca-stress and --orca-recovery require --android and --orca-fixture")
    if options.orca and (options.core_test or options.test_class):
        parser.error("--orca selects its own tests")
    if options.orca:
        for name in ("MTMUX_ORCA_TEST_CLI", "MTMUX_ORCA_TEST_PORT", "MTMUX_ORCA_TEST_ID"):
            if not os.environ.get(name):
                parser.error(f"--orca requires {name} for a disposable instance")
        if options.android and not os.environ.get("MTMUX_ORCA_TEST_TERMINAL"):
            parser.error("--android --orca requires MTMUX_ORCA_TEST_TERMINAL")
    sshd = shutil.which("sshd") or "/usr/sbin/sshd"
    if not Path(sshd).is_file():
        raise SystemExit("Install openssh-server to run this integration test")
    with tempfile.TemporaryDirectory(prefix="mtmux-ssh-") as temporary:
        folder = Path(temporary)
        for name, phrase in [("host", ""), ("client", ""), ("encrypted", "p0-test-only")]:
            subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", phrase, "-f", str(folder / name)], check=True)
        (folder / "authorized_keys").write_text((folder / "client.pub").read_text() + (folder / "encrypted.pub").read_text())
        with socket.socket() as candidate:
            candidate.bind(("127.0.0.1", 0))
            port = candidate.getsockname()[1]
        user = pwd.getpwuid(os.getuid()).pw_name
        config = folder / "sshd_config"
        config.write_text(f"""ListenAddress 127.0.0.1
Port {port}
HostKey {folder / 'host'}
PidFile {folder / 'sshd.pid'}
AuthorizedKeysFile {folder / 'authorized_keys'}
StrictModes no
PubkeyAuthentication yes
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
PermitRootLogin prohibit-password
AllowUsers {user}
AllowTcpForwarding yes
X11Forwarding no
PermitTunnel no
LogLevel ERROR
Subsystem sftp /usr/lib/openssh/sftp-server
""")
        # Dedicated tmux socket: tests never touch the user's default server.
        # Mirror the user's desktop wheel bindings in an isolated server only.
        tmux_config = folder / "tmux.conf"
        tmux_config.write_text("""set -g mouse on
set -g history-limit 500000
bind -n WheelUpPane {
    if -F '#{||:#{pane_in_mode},#{mouse_any_flag}}' {
        send -M
    } {
        copy-mode -e
    }
}
bind -n WheelDownPane {
    if -F '#{||:#{pane_in_mode},#{mouse_any_flag}}' {
        send -M
    }
}
""")
        wrapper = folder / "tmux-fixture"
        wrapper.write_text("#!/bin/sh\nexec tmux -S " + shlex.quote(str(folder / "tmux.sock")) + ' -f ' + shlex.quote(str(tmux_config)) + ' "$@"\n')
        wrapper.chmod(0o700)
        subprocess.run([str(wrapper), "new-session", "-d", "-s", "测试会话", "-n", "工作窗口", "-x", "100", "-y", "24",
                        "printf 'BEFORE_ATTACH_HISTORY\\n'; i=0; while [ $i -lt 160 ]; do printf 'history-%03d\\n' \"$i\"; i=$((i+1)); done; exec sleep 300"], check=True)
        if options.android and not options.orca:
            shell = folder / "fixture-shell"
            shell.write_text('#!/bin/sh\nif [ -n "$SSH_ORIGINAL_COMMAND" ]; then exec /bin/sh -c "$SSH_ORIGINAL_COMMAND"; fi\n' + "cd " + shlex.quote(str(folder)) + "\nprintf '\\033[32mMTMUX_SSH_WELCOME\\033[0m\\n'\nexport PS1='mtmux-test$ '\nexec /bin/sh -i\n")
            shell.chmod(0o700)
            with config.open("a") as configuration:
                configuration.write(f"ForceCommand {shell}\n")
        with (folder / "server.log").open("w+") as log:
            server = subprocess.Popen([sshd, "-D", "-e", "-f", str(config)], stdout=log, stderr=log)
            try:
                for _ in range(100):
                    if server.poll() is not None:
                        log.seek(0)
                        raise RuntimeError("Fixture sshd failed: " + log.read())
                    try:
                        with socket.create_connection(("127.0.0.1", port), timeout=0.1):
                            break
                    except OSError:
                        time.sleep(0.05)
                else:
                    raise RuntimeError("Fixture did not become ready")
                env = {**os.environ,
                       "MTMUX_TEST_TMUX": str(wrapper), "MTMUX_TEST_PORT": str(port), "MTMUX_TEST_USER": user,
                       "MTMUX_TEST_KEY": str(folder / "client"),
                       "MTMUX_TEST_ENCRYPTED_KEY": str(folder / "encrypted"),
                       "MTMUX_TEST_HOST_KEY": (folder / "host.pub").read_text().split()[1]}
                if options.android:
                    adb = os.environ.get("ADB", "adb")
                    subprocess.run([adb, "reverse", f"tcp:{port}", f"tcp:{port}"], check=True)
                    try:
                        # All credentials here are generated, temporary fixture keys, never user keys.
                        variant = options.android_variant.capitalize()
                        command = ["./gradlew", f":app:connected{variant}DebugAndroidTest", "--console=plain", "--no-daemon",
                                   "-Pkotlin.compiler.execution.strategy=in-process", "--max-workers=2",
                                   f"-Pandroid.testInstrumentationRunnerArguments.fixturePort={port}",
                                   f"-Pandroid.testInstrumentationRunnerArguments.fixtureTmux={wrapper}",
                                   "-Pandroid.testInstrumentationRunnerArguments.fixtureMouseCommand=" + shlex.join([sys.executable, str(Path(__file__).resolve().with_name("mouse_tui_fixture.py"))]),
                                   f"-Pandroid.testInstrumentationRunnerArguments.fixtureUser={user}",
                                   "-Pandroid.testInstrumentationRunnerArguments.fixtureKey=" + base64.b64encode((folder / "client").read_bytes()).decode(),
                                   "-Pandroid.testInstrumentationRunnerArguments.fixtureEncryptedKey=" + base64.b64encode((folder / "encrypted").read_bytes()).decode(),
                                   "-Pandroid.testInstrumentationRunnerArguments.fixtureHostKey=" + env["MTMUX_TEST_HOST_KEY"]]
                        if options.test_class:
                            command.append("-Pandroid.testInstrumentationRunnerArguments.class=" + options.test_class)
                        if options.orca:
                            tests = "dev.mtmux.OrcaProbeTest" + (",dev.mtmux.OrcaUiProbeTest" if options.orca_fixture else "")
                            if options.orca_chat:
                                tests = "dev.mtmux.OrcaUiProbeTest"
                                if fixture.get("changes"):
                                    command.append("-Pandroid.testInstrumentationRunnerArguments.orcaChanges=true")
                                for agent in (["codex", "opencode"] if fixture.get("openCode") else ["codex"]):
                                    session = (profile / f"ui-{agent}.id").read_text().strip()
                                    command.append(f"-Pandroid.testInstrumentationRunnerArguments.chat{agent}={session}")
                            command.extend(["-Pmtmux.orcaProbe=true",
                                            "-Pandroid.testInstrumentationRunnerArguments.class=" + tests])
                            if options.orca_recovery:
                                command.append("-Pandroid.testInstrumentationRunnerArguments.orcaRecovery=true")
                            if options.orca_stress:
                                command.append("-Pandroid.testInstrumentationRunnerArguments.orcaStress=true")
                            for name in ("CLI", "PORT", "ID", "TERMINAL"):
                                value = env[f"MTMUX_ORCA_TEST_{name}"]
                                command.append(f"-Pandroid.testInstrumentationRunnerArguments.orca{name}={value}")
                        result = subprocess.run(command, env=env)
                        if result.returncode:
                            raise RuntimeError("Android fixture tests failed; inspect app/build/reports/androidTests")
                    finally:
                        subprocess.run([adb, "reverse", "--remove", f"tcp:{port}"], check=False)
                else:
                    if options.probe_pty:
                        probe = subprocess.run(["ssh", "-F", "/dev/null", "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes",
                            "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null", "-i", str(folder / "client"),
                            "-p", str(port), "-tt", f"{user}@127.0.0.1", "printf PTY_FIXTURE_OK; exit"], capture_output=True, timeout=10)
                        print("Fixture PTY probe:", "OK" if b"PTY_FIXTURE_OK" in probe.stdout else "FAILED",
                            "(PTY allocation refused)" if b"PTY allocation" in probe.stderr else "", flush=True)
                    tasks = [":orca:test", "--rerun"] if options.orca else [":core:test", "--rerun-tasks"]
                    command = ["./gradlew", *tasks, "--no-daemon", "-Pkotlin.compiler.execution.strategy=in-process",
                               "--console=plain", "--max-workers=2"]
                    if options.orca_chat:
                        env["MTMUX_ORCA_CHAT"] = "1"
                        command.extend(["--tests", "dev.mtmux.orca.Phase3ChatTest", "--offline"])
                    for test in options.core_test or []:
                        command.extend(["--tests", test])
                    subprocess.run(command, env=env, check=True)
                print("PASS: disposable OpenSSH integration tests", flush=True)
            finally:
                subprocess.run([str(wrapper), "kill-server"], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                server.terminate()
                server.wait(timeout=5)


if __name__ == "__main__":
    main()
