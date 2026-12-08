"""Run mixed-version Remote and kill/resume checks using isolated JVMs."""
import argparse
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time


MIGRATION_LEASE_SECONDS = 3


def wait_for(marker, process, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if marker.is_file() and marker.stat().st_size > 0:
            return marker.read_text()
        if process.poll() is not None:
            raise RuntimeError(f"Process exited ({process.returncode}) before {marker.name}")
        time.sleep(0.05)
    raise TimeoutError(f"Timed out waiting for {marker}")


def stop(process):
    if process.poll() is None:
        process.kill()
        process.wait(timeout=10)


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def run_matrix(work, cases, extended=False):
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin/java") if java_home else "java"
    repo_server = Path(__file__).resolve().parents[2] / "store/foundationdb/bin"
    library = os.environ.get("FDB_LIBRARY_DIR", str(repo_server / "lib") if (repo_server / "lib").is_dir() else "/usr/local/lib")
    run = Path(tempfile.mkdtemp(prefix="jvm-run-", dir=work))
    print(f"Probe files: {run}", flush=True)

    def checked(args, description, timeout=105):
        result = subprocess.run(args, timeout=timeout)
        if result.returncode != 0:
            raise RuntimeError(f"{description} exited with status {result.returncode}")

    def command(build, *args):
        classpath = (work / build / "release-compatibility-classpath.txt").read_text()
        return [
            java, f"-Djava.library.path={library}",
            f"-Dmaryk.releaseProbe.migrationLeaseMs={MIGRATION_LEASE_SECONDS * 1000}",
            "-cp", classpath,
            "maryk.datastore.remote.JvmProbeKt", *map(str, args),
        ]

    def remote(client, server):
        control = run / f"remote-{client}-to-{server}"
        control.mkdir()
        with subprocess.Popen(command(server, "server", control)) as process:
            try:
                port = wait_for(control / "ready", process).strip()
                checked(command(client, "client", port, control), f"{client} Remote client")
            finally:
                stop(process)

    def remote_receipt():
        control = run / "remote-receipt"
        control.mkdir()
        with subprocess.Popen(command("released", "receipt-server", control, 0)) as old_server:
            try:
                port = wait_for(control / "ready", old_server).strip()
                with subprocess.Popen(command("released", "receipt-client", port, control)) as client:
                    try:
                        wait_for(control / "commit-confirmed", client)
                        stop(old_server)
                        with subprocess.Popen(command("candidate", "receipt-server", control, port)) as candidate:
                            try:
                                wait_for(control / "upgraded", candidate)
                                if client.wait(timeout=45) != 0:
                                    raise RuntimeError("Released client could not resolve its commit after the upgrade")
                            finally:
                                stop(candidate)
                    finally:
                        stop(client)
            finally:
                stop(old_server)

    def portable_archive():
        control = run / "portable-archive"
        control.mkdir()
        checked(command("released", "archive-write", control), "Released Memory archive writer")
        for phase in ("archive-restore", "archive-reopen"):
            checked(command("candidate", phase, control), f"Candidate RocksDB {phase}")

    def interrupt(engine, data, phase, barrier):
        with subprocess.Popen(command("candidate", engine, phase, data)) as process:
            try:
                observed = wait_for(data / f"{engine}-{phase}-ready", process)
                if observed != barrier:
                    raise RuntimeError(f"{engine} reached {observed!r}, expected {barrier!r}")
                process.kill()
                if process.wait(timeout=10) != -9:
                    raise RuntimeError(f"{engine} did not terminate at {phase}")
            finally:
                stop(process)
        print(f"PASS {engine} interruption at {barrier}", flush=True)

    def verify_upgrade(engine, data, resume, reopen):
        for phase in (resume, reopen):
            checked(command("candidate", engine, phase, data), f"{engine} candidate {phase}")

    def upgrade(engine, data):
        checked(command("released", engine, "unique-set-seed", data), f"{engine} release unique-set seed")
        checked(command("candidate", engine, "unique-set-check", data), f"{engine} candidate unique-set migration check")
        checked(command("released", engine, "seed", data), f"{engine} release seed")
        interrupt(engine, data, "interrupt", "before schema publication")
        verify_upgrade(engine, data, "resume", "reopen")
        if extended:
            for scenario in ("uninterrupted", "interrupted"):
                target = data / scenario
                target.mkdir()
                if engine == "foundationdb":
                    (target / "fdb.cluster").write_text((data / "fdb.cluster").read_text())
                checked(command("released", engine, "seed", target), f"{engine} released {scenario} seed")
                checked(command("candidate", engine, "prepare-phased", target), f"{engine} prepare source layout")
                resume = "phased-resume"
                if scenario == "interrupted":
                    previous = None
                    for barrier in ("expand", "backfill", "verify", "contract"):
                        phase = f"phased-{barrier}" + (f"-{previous}" if previous else "")
                        interrupt(engine, target, phase, barrier)
                        if engine == "foundationdb":
                            # SIGKILL prevents the handler from releasing its real lease.
                            time.sleep(MIGRATION_LEASE_SECONDS + 0.1)
                        previous = barrier
                    resume = "phased-resume-contract"
                verify_upgrade(engine, target, resume, "phased-reopen")

    def foundationdb():
        data = run / "foundationdb"
        (data / "data").mkdir(parents=True)
        cluster = data / "fdb.cluster"
        address = f"127.0.0.1:{free_port()}"
        cluster.write_text(f"release:compat@{address}\n")
        def binary(name, setting):
            local = repo_server / name
            return os.environ.get(setting, str(local) if local.is_file() else name)

        server = binary("fdbserver", "FDB_SERVER")
        cli = binary("fdbcli", "FDB_CLI")
        with subprocess.Popen([
            server, "--cluster-file", str(cluster), "--listen-address", address, "--public-address", address,
            "--datadir", str(data / "data"), "--logdir", str(data),
            "--locality-machineid", "maryk-release-test", "--locality-zoneid", "release-test", "--memory", "512MiB",
            "--storage-memory", "256MiB", "--cache-memory", "64MiB", "--knob_disable_posix_kernel_aio=1",
            "--knob_min_available_space_ratio=0.001",
        ]) as process:
            try:
                checked([
                    cli, "-C", cluster, "--exec", "configure new single ssd logs=1 commit_proxies=1 grv_proxies=1",
                    "--timeout", "25",
                ], "FoundationDB cluster initialization", timeout=30)
                upgrade("foundationdb", data)
            finally:
                stop(process)

    failed = []
    for name in cases:
        print(f"Running {name}", flush=True)
        try:
            if name == "old-client":
                remote("released", "candidate")
            elif name == "old-server":
                remote("candidate", "released")
            elif name == "remote-receipt":
                remote_receipt()
            elif name == "portable-archive":
                portable_archive()
            elif name == "rocksdb":
                data = run / "rocksdb"
                data.mkdir()
                upgrade("rocksdb", data)
            else:
                foundationdb()
        except (OSError, RuntimeError, subprocess.TimeoutExpired) as failure:
            print(f"FAIL {name}: {failure}", flush=True)
            failed.append(name)
        else:
            print(f"PASS {name}", flush=True)
    if failed:
        raise SystemExit(f"Compatibility failures: {', '.join(failed)}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    choices = ("old-client", "old-server", "remote-receipt", "portable-archive", "rocksdb", "foundationdb")
    parser.add_argument("cases", nargs="*", metavar="CASE", help=", ".join(choices))
    parser.add_argument("--extended", action="store_true", help="interrupt and resume each persisted migration phase")
    args = parser.parse_args()
    cases = args.cases or choices
    if set(cases) - set(choices):
        parser.error(f"Unknown case in {cases}")
    run_matrix(args.work.resolve(), cases, args.extended)
