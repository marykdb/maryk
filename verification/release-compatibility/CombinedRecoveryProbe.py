"""Run focused combined fault scenarios against prepared, independent JVM builds."""
import argparse
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile

from JvmProbe import stop, wait_for


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("cases", nargs="*", metavar="CASE")
    args = parser.parse_args()
    work = args.work.resolve()
    boundary_modes = {"before-commit", "before-receipt", "different-store", "different-store-matching-receipt", "different-store-then-origin",
                      "older-backup", "older-backup-matching-receipt", "older-backup-then-origin",
                      "backup-with-receipt", "portable-restore"}
    boundary_cases = {f"remote-{mode}" for mode in boundary_modes}
    cases = args.cases or ["history-candidate", "remote-candidate", *sorted(boundary_cases)]
    allowed = boundary_cases | {"history-released", "history-candidate", "history-released-between", "history-candidate-between",
               "history-released-quiet", "remote-released", "remote-candidate", "remote-candidate-no-restart",
               "remote-legacy-receipt", "remote-released-candidate-restart"}
    if set(cases) - allowed:
        parser.error(f"unknown cases: {', '.join(sorted(set(cases) - allowed))}")
    run = Path(tempfile.mkdtemp(prefix="combined-recovery-", dir=work))
    print(f"Evidence directory: {run}", flush=True)

    def start(build, phase, fixture, *args, main="CombinedRecoveryProbeKt"):
        jdk = os.environ.get("JAVA_HOME")
        java = str(Path(jdk) / "bin/java") if jdk else "java"
        classpath = (work / build / "release-compatibility-classpath.txt").read_text()
        return [java, "-cp", classpath, f"maryk.datastore.remote.{main}", phase, str(fixture), *args]

    def checked(build, phase, fixture, *args, main="CombinedRecoveryProbeKt"):
        command = start(build, phase, fixture, *args, main=main)
        result = subprocess.run(command, timeout=100)
        if result.returncode:
            raise RuntimeError(f"{build} {phase} exit {result.returncode}")

    seed = run / "released-seed"

    def history(build, boundary="exact", *args):
        if not (seed / "ledger").exists():
            seed.mkdir(exist_ok=True)
            checked("released", "history-seed", seed)
        suffix = "-".join((build, boundary, *args))
        fixture = run / f"history-{suffix}"
        shutil.copytree(seed, fixture)
        checked(build, "history-transfer", fixture, boundary, *args)

    def remote(build, assertion, crash=True, restart_build=None):
        restart_build = restart_build or build
        suffix = 'crash' if crash else 'no-restart'
        if restart_build != build:
            suffix += f'-to-{restart_build}'
        fixture = run / f"remote-{build}-{suffix}"
        fixture.mkdir()
        with (fixture / "first.log").open("w") as first_log, \
                (fixture / "restart.log").open("w") as restart_log:
            with subprocess.Popen(start(build, "remote-server", fixture, "first", "auto"),
                                  stdout=first_log, stderr=subprocess.STDOUT) as server:
                try:
                    port = wait_for(fixture / "first-ready", server).strip()
                    with subprocess.Popen(start(build, "remote-client", fixture, port, assertion)) as subscriber:
                        try:
                            drop = wait_for(fixture / "drop-confirmed", subscriber)
                            print(f"{fixture.name}: {drop}", flush=True)
                            if crash:
                                saw_crash = server.poll() is None
                                stop(server)
                                if not saw_crash or server.returncode != -signal.SIGKILL:
                                    raise AssertionError(f"Expected SIGKILL, got {server.returncode}")
                                with subprocess.Popen(start(restart_build, "remote-server", fixture, "restart", port),
                                                      stdout=restart_log, stderr=subprocess.STDOUT) as replacement:
                                    try:
                                        if wait_for(fixture / "restart-ready", replacement).strip() != port:
                                            raise AssertionError("Replacement must reuse the original origin port")
                                        print(f"{fixture.name}: original exit=-9, replacement ready on the same origin",
                                              flush=True)
                                        if subscriber.wait(timeout=45) != 0:
                                            raise RuntimeError(f"Subscriber exit {subscriber.returncode}")
                                    finally:
                                        stop(replacement)
                            else:
                                (fixture / "restart-ready").touch()
                                if subscriber.wait(timeout=45) != 0:
                                    raise RuntimeError(f"Subscriber exit {subscriber.returncode}")
                        finally:
                            stop(subscriber)
                finally:
                    stop(server)
        checked(restart_build, "remote-verify", fixture)
        if (fixture / "same-client-result").read_text() != "committed":
            raise AssertionError("Original transaction handle did not recover its committed response after restart")
        print(f"PASS {fixture.name}", flush=True)

    def receipt_boundary(mode):
        fixture = run / f"remote-{mode}"
        fixture.mkdir()
        main = "ReceiptRecoveryBoundaryProbe"

        def command(phase, *args):
            return start("candidate", phase, fixture, mode, *args, main=main)

        with (fixture / "origin.log").open("w") as origin_log, \
                (fixture / "replacement.log").open("w") as replacement_log:
            with subprocess.Popen(command("origin"), stdout=origin_log, stderr=subprocess.STDOUT) as origin:
                try:
                    port = wait_for(fixture / "origin-ready", origin, timeout=30).strip()
                    with subprocess.Popen(command("client", port)) as client:
                        try:
                            if mode in {"before-commit", "before-receipt"}:
                                barrier = wait_for(fixture / "pre-commit", origin, timeout=30)
                            else:
                                barrier = wait_for(fixture / "commit-response-dropped", client, timeout=30)
                            stop(origin)
                            if origin.returncode != -signal.SIGKILL:
                                raise AssertionError(f"Expected SIGKILL, got {origin.returncode}")
                            print(f"{mode}: origin exit=-9 at {barrier}", flush=True)
                            if mode == "backup-with-receipt":
                                checked("candidate", "capture-after", fixture, mode, main=main)
                            elif mode == "portable-restore":
                                checked("candidate", "restore-portable", fixture, mode, main=main)
                            with subprocess.Popen(command("replacement", port),
                                                  stdout=replacement_log, stderr=subprocess.STDOUT) as replacement:
                                try:
                                    reopened_port = wait_for(fixture / "replacement-ready", replacement, timeout=30).strip()
                                    if reopened_port != port:
                                        raise AssertionError("Replacement must reuse the original origin port")
                                    if mode in {"different-store-then-origin", "older-backup-then-origin"}:
                                        print(wait_for(fixture / "first-refused", client, timeout=30), flush=True)
                                        stop(replacement)
                                        with (fixture / "recovered.log").open("w") as recovered_log:
                                            with subprocess.Popen(command("recovered", port), stdout=recovered_log,
                                                                  stderr=subprocess.STDOUT) as recovered:
                                                try:
                                                    if wait_for(fixture / "recovered-ready", recovered, timeout=30).strip() != port:
                                                        raise AssertionError("Recovered store must reuse the original origin port")
                                                    if client.wait(timeout=45) != 0:
                                                        raise RuntimeError(f"Receipt boundary client exit {client.returncode}")
                                                finally:
                                                    stop(recovered)
                                    elif client.wait(timeout=45) != 0:
                                        raise RuntimeError(f"Receipt boundary client exit {client.returncode}")
                                finally:
                                    stop(replacement)
                        finally:
                            stop(client)
                finally:
                    stop(origin)
        checked("candidate", "verify", fixture, mode, main=main)

    def legacy_receipt():
        fixture = run / "remote-legacy-receipt"
        fixture.mkdir()
        with (fixture / "origin.log").open("w") as log:
            with subprocess.Popen(start("released", "remote-server", fixture, "first", "auto"),
                                  stdout=log, stderr=subprocess.STDOUT) as origin:
                try:
                    port = wait_for(fixture / "first-ready", origin, timeout=30).strip()
                    checked("candidate", "legacy-receipt-client", fixture, port)
                finally:
                    stop(origin)

    failed = []
    for case in cases:
        print(f"RUN {case}", flush=True)
        try:
            if case.startswith("history"):
                _, build, *variation = case.split("-")
                if variation == ["quiet"]:
                    history(build, "exact", "quiet-source")
                else:
                    history(build, "between" if variation else "exact")
            elif case in boundary_cases:
                receipt_boundary(case.removeprefix("remote-"))
            elif case == "remote-released":
                remote("released", "observe")
            elif case == "remote-legacy-receipt":
                legacy_receipt()
            elif case == "remote-released-candidate-restart":
                remote("released", "observe", restart_build="candidate")
            else:
                remote("candidate", "strict", crash=case == "remote-candidate")
        except (OSError, RuntimeError, AssertionError, subprocess.SubprocessError) as failure:
            print(f"FAIL {case}: {failure}", flush=True)
            failed.append(case)
    if failed:
        raise SystemExit(f"Combined recovery failures: {', '.join(failed)}")


if __name__ == "__main__":
    main()
