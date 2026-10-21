#!/usr/bin/env python3
"""Foreground, disposable integration fixture. Always run under the outer supervisor.

Usage: run-integrated-lifecycle.py BASE RUN_DIR PHASE
PHASE=fixture starts the dependencies, checks them, idles for ten seconds, and exits.
PHASE=fixture-abort deliberately kills its PostgreSQL leader after readiness to test cleanup.
Other phases invoke a per-run frozen copy of integrated-phase.sh as an owned child.
The outer supervisor enforces total tree RSS, host memory/disk, and the final timeout.
"""
import json
import os
import pathlib
import re
import resource
import signal
import socket
import stat
import subprocess
import sys
import time
import urllib.request
import uuid

from freeze_integrated_tools import freeze_tools, verify_tools

MIB = 1024 ** 2
PORTS = (16380, 15433, 18090)
PASSWORD = "123456"  # Public, disposable test-fixture credential, never a user account.


class LifecycleError(RuntimeError):
    pass


class Lifecycle:
    def __init__(self, base, directory, phase):
        self.base = base.resolve()
        self.directory = directory.resolve()
        self.phase = phase
        self.ports = PORTS + ((18080, 18091, 18092) if phase == "real-core" else ())
        self.started = time.monotonic()
        self.next_sample = 0.0
        self.interrupted = False
        self.children = []
        self.services = {}
        self.events = None
        self.samples = None
        self.maximum_data = 0
        self.maximum_logs = {}
        self.cleanup_errors = []
        self.injected_dependency_exit = None
        self.frozen_tools = None
        self.tool_integrity_error = None
        blocked_prefixes = ("SPRING_", "NACOS_", "APP_", "DOCUMENT_", "YJS_", "REDIS_",
                            "POSTGRES_", "COLLAB_", "PERMISSION_MQ_", "ROCKETMQ_", "REAL_CORE_FLOW_")
        self.env = {key: value for key, value in os.environ.items()
                    if not key.startswith(blocked_prefixes)
                    and key not in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS") }
        self.repo = self.base / "repo"
        self.tools = self.base / "tools"
        self.logs = self.directory / "logs"
        self.data = self.directory / "data"
        self.redis_data = self.data / "redis"
        self.pg_data = self.data / "postgres"
        self.sockets = self.directory / "pgsocket"
        self.tmp = self.directory / "tmp"

    def event(self, kind, **values):
        self.events.write(json.dumps({
            "elapsed_seconds": round(time.monotonic() - self.started, 3),
            "event": kind, **values,
        }) + "\n")
        self.events.flush()

    def prepare(self):
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}", self.phase):
            raise LifecycleError("Invalid phase name")
        self.directory.relative_to(self.base)
        if not self.repo.is_dir():
            raise LifecycleError("BASE/repo does not exist")
        if os.geteuid() == 0:
            raise LifecycleError("PostgreSQL fixture must run as a non-root user")
        required = [
            self.tools / "redis/bin/redis-server",
            self.tools / "redis/bin/redis-cli",
            *[self.tools / ("postgres/bin/" + name)
              for name in ("initdb", "postgres", "pg_isready", "createdb", "psql")],
            self.tools / "node22/bin/node",
        ]
        for path in required:
            if not path.is_file() or not os.access(path, os.X_OK):
                raise LifecycleError("Missing executable: " + str(path))
        if self.phase not in ("fixture", "fixture-abort") and \
                not (self.tools / "integrated-phase.sh").is_file():
            raise LifecycleError("Missing tools/integrated-phase.sh")
        for port in self.ports:
            if not self.port_free(port):
                raise LifecycleError(f"Port {port} is already occupied; will not reuse or stop it")
        reserved = (
            self.logs, self.data, self.sockets, self.tmp,
            self.directory / "lifecycle-events.jsonl",
            self.directory / "lifecycle-resources.jsonl",
            self.directory / "lifecycle-result.json",
            self.directory / "frozen-tools",
        )
        if any(path.exists() or path.is_symlink() for path in reserved):
            raise LifecycleError("Run directory contains prior lifecycle artifacts; use a fresh run")
        self.directory.mkdir(parents=True, exist_ok=True)
        for path in (self.logs, self.redis_data, self.sockets, self.tmp):
            path.mkdir(parents=True, exist_ok=False)
        self.events = (self.directory / "lifecycle-events.jsonl").open("x", buffering=1)
        self.samples = (self.directory / "lifecycle-resources.jsonl").open("x", buffering=1)
        self.env.update({
            "PATH": ":".join(str(self.tools / name / "bin")
                             for name in ("node22", "redis", "postgres"))
                    + ":" + self.env.get("PATH", ""),
            "TMPDIR": str(self.tmp),
            "PGPASSWORD": PASSWORD,
            "PGCONNECT_TIMEOUT": "3",
            "INTEGRATED_RUN_DIR": str(self.directory),
            "INTEGRATED_BASE": str(self.base),
            "SHARDED_CODEC_ROOT": str(self.repo / "backend/services/yjs-codec"),
            "NO_PROXY": "127.0.0.1,localhost",
            "no_proxy": "127.0.0.1,localhost",
        })
        resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
        fd = os.pidfd_open(os.getpid())
        try:
            signal.pidfd_send_signal(fd, 0)
        finally:
            os.close(fd)
        self.frozen_tools = freeze_tools(self.base, self.directory)
        self.env["INTEGRATED_FROZEN_TOOLS"] = str(self.directory / "frozen-tools")
        self.event("tools_frozen", directory=self.env["INTEGRATED_FROZEN_TOOLS"],
                   manifest_sha256=self.frozen_tools["manifest_sha256"])
        self.event("prepared", phase=self.phase, pgid=os.getpgrp(),
                   data_limit_bytes=1024 ** 3, log_limit_bytes=32 * MIB)

    @staticmethod
    def port_free(port):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.bind(("127.0.0.1", port))
                return True
            except OSError:
                return False

    @staticmethod
    def directory_bytes(root):
        def traversal_failed(error):
            raise error

        size = 0
        for directory, _, names in os.walk(root, followlinks=False, onerror=traversal_failed):
            for name in names:
                try:
                    info = (pathlib.Path(directory) / name).lstat()
                except FileNotFoundError:
                    continue
                if stat.S_ISREG(info.st_mode):
                    size += info.st_size
        return size

    def check(self, force=False):
        if self.interrupted:
            raise LifecycleError("INTERRUPTED")
        now = time.monotonic()
        if not force and now < self.next_sample:
            return
        self.next_sample = now + 1
        if self.frozen_tools is not None:
            try:
                verify_tools(self.frozen_tools)
            except Exception as error:
                self.tool_integrity_error = repr(error)
                raise LifecycleError("TOOL_SOURCE_CHANGED_OR_UNVERIFIABLE: " + repr(error)) from error
        for name, child in self.services.items():
            code = self.poll(child)
            if code is not None:
                raise LifecycleError(f"Dependency {name} exited unexpectedly: {code}")
        data_bytes = self.directory_bytes(self.data) + self.directory_bytes(self.tmp)
        self.maximum_data = max(self.maximum_data, data_bytes)
        sizes = {}
        if not self.logs.is_dir():
            raise LifecycleError("Log directory is unavailable")
        log_paths = list(self.logs.glob("*.log"))
        for service in ("collaboration-service", "core-service"):
            target = self.repo / "backend/services" / service / "target"
            log_paths.extend(target.rglob("*.log"))
        for path in log_paths:
            name = str(path.relative_to(self.base))
            sizes[name] = path.stat().st_size
            self.maximum_logs[name] = max(self.maximum_logs.get(name, 0), sizes[name])
        self.samples.write(json.dumps({
            "elapsed_seconds": round(now - self.started, 3),
            "data_and_temp_bytes": data_bytes, "log_bytes": sizes,
            "service_pids": {name: child["proc"].pid for name, child in self.services.items()},
        }) + "\n")
        self.samples.flush()
        if data_bytes > 1024 ** 3:
            raise LifecycleError("DATA_AND_TEMP_GT_1GIB")
        oversized = [name for name, size in sizes.items() if size > 32 * MIB]
        if oversized:
            raise LifecycleError("LOG_GT_32MIB: " + ", ".join(oversized))

    def launch(self, name, command, *, cwd=None, extra_env=None, service=False,
               input_bytes=None):
        self.check()
        env = dict(self.env)
        env.update(extra_env or {})
        log_path = self.logs / (name + ".log")
        with log_path.open("ab", buffering=0) as log:
            proc = subprocess.Popen(
                [str(part) for part in command], cwd=str(cwd or self.repo),
                env=env, stdin=subprocess.PIPE if input_bytes is not None else subprocess.DEVNULL,
                stdout=log, stderr=subprocess.STDOUT, close_fds=True,
            )
        # Register before any other fallible operation so every child is cleaned up.
        child = {"name": name, "proc": proc, "fd": None, "log": log_path}
        self.children.append(child)
        child["fd"] = os.pidfd_open(proc.pid)
        # Native PostgreSQL backend processes may later use setsid themselves.
        # This condition concerns only each foreground leader launched here.
        if os.getpgid(proc.pid) != os.getpgrp() or os.getsid(proc.pid) != os.getsid(0):
            raise LifecycleError(f"{name} did not inherit the execution group/session")
        if service:
            self.services[name] = child
        self.event("started", name=name, pid=proc.pid, command=[str(p) for p in command])
        if input_bytes is not None:
            try:
                proc.stdin.write(input_bytes)
                proc.stdin.close()
            except BrokenPipeError:
                pass
        return child

    def poll(self, child):
        code = child["proc"].poll()
        if code is not None and child["fd"] is not None:
            os.close(child["fd"])
            child["fd"] = None
        return code

    def wait_command(self, child, seconds, require_success=True):
        deadline = time.monotonic() + seconds
        while True:
            self.check()
            code = self.poll(child)
            if code is not None:
                self.check(force=True)
                self.event("finished", name=child["name"], pid=child["proc"].pid, code=code)
                if require_success and code != 0:
                    raise LifecycleError(f"{child['name']} failed: exit {code}; see {child['log'].name}")
                return code
            if time.monotonic() >= deadline:
                raise LifecycleError(f"{child['name']} timed out after {seconds}s")
            time.sleep(0.1)

    def command(self, name, command, seconds=60, require_success=True, **kwargs):
        return self.wait_command(self.launch(name, command, **kwargs),
                                 seconds, require_success)

    def ready_command(self, name, command, seconds=30):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if self.command(name, command, seconds=5, require_success=False) == 0:
                self.check(force=True)
                return
            time.sleep(0.25)
        raise LifecycleError(name + " readiness deadline exceeded")

    def start_dependencies(self):
        redis = self.tools / "redis/bin"
        self.launch("redis", [
            redis / "redis-server", "--bind", "127.0.0.1", "--port", "16380",
            "--daemonize", "no", "--protected-mode", "yes", "--dir", self.redis_data,
            "--save", "", "--appendonly", "yes", "--appendfsync", "always",
            "--auto-aof-rewrite-percentage", "0", "--maxmemory", "256mb",
            "--maxmemory-policy", "noeviction", "--requirepass", PASSWORD,
            "--logfile", "", "--loglevel", "notice",
        ], service=True)
        self.ready_command("redis-health", [
            redis / "redis-cli", "--no-auth-warning", "-h", "127.0.0.1",
            "-p", "16380", "-a", PASSWORD, "PING",
        ])
        # Verify readiness belongs to the newly started server, not another listener.
        self.command("redis-identity", [
            redis / "redis-cli", "--no-auth-warning", "-h", "127.0.0.1",
            "-p", "16380", "-a", PASSWORD, "INFO", "server",
        ])
        identity = (self.logs / "redis-identity.log").read_text()
        if f"process_id:{self.services['redis']['proc'].pid}\n" not in identity:
            raise LifecycleError("Redis endpoint did not identify our foreground leader")

        pg = self.tools / "postgres/bin"
        self.command("initdb", [
            pg / "initdb", "-D", self.pg_data, "-U", "collab_app", "--encoding=UTF8",
            "--locale=C", "--auth-local=scram-sha-256", "--auth-host=scram-sha-256",
            "--pwfile=/dev/stdin",
        ], seconds=90, input_bytes=(PASSWORD + "\n").encode())
        self.launch("postgres", [
            pg / "postgres", "-D", self.pg_data, "-h", "127.0.0.1", "-p", "15433",
            # All clients use TCP; the long workspace path exceeds AF_UNIX limits.
            "-k", "", "-c", "shared_buffers=128MB", "-c", "work_mem=4MB",
            "-c", "maintenance_work_mem=64MB", "-c", "max_connections=30",
            "-c", "max_wal_size=256MB", "-c", "logging_collector=off",
            "-c", "log_destination=stderr", "-c", "fsync=on",
            "-c", "synchronous_commit=on", "-c", "full_page_writes=on",
        ], service=True)
        self.ready_command("postgres-health", [
            pg / "pg_isready", "-h", "127.0.0.1", "-p", "15433",
            "-U", "collab_app", "-d", "postgres", "-t", "2",
        ], seconds=60)
        self.command("postgres-identity", [
            pg / "psql", "-X", "-h", "127.0.0.1", "-p", "15433",
            "-U", "collab_app", "-d", "postgres", "-A", "-t",
            "-v", "ON_ERROR_STOP=1", "-c", "SHOW data_directory",
        ])
        if (self.logs / "postgres-identity.log").read_text().strip() != str(self.pg_data):
            raise LifecycleError("PostgreSQL endpoint does not use this run's data directory")
        if int((self.pg_data / "postmaster.pid").read_text().splitlines()[0]) != \
                self.services["postgres"]["proc"].pid:
            raise LifecycleError("PostgreSQL postmaster identity mismatch")
        self.command("createdb", [
            pg / "createdb", "-h", "127.0.0.1", "-p", "15433",
            "-U", "collab_app", "-O", "collab_app", "collaboration",
        ])
        self.command("postgres-database", [
            pg / "psql", "-X", "-h", "127.0.0.1", "-p", "15433",
            "-U", "collab_app", "-d", "collaboration", "-A", "-t",
            "-v", "ON_ERROR_STOP=1", "-c", "SELECT current_database(), current_user",
        ])
        if (self.logs / "postgres-database.log").read_text().strip() != \
                "collaboration|collab_app":
            raise LifecycleError("Unexpected PostgreSQL database/user")

        codec = self.repo / "backend/services/yjs-codec"
        self.launch("codec", [self.tools / "node22/bin/node", "--import", "tsx", "src/server.ts"],
                    cwd=codec, service=True, extra_env={
                        "NODE_OPTIONS": "--max-old-space-size=192",
                        "CODEC_TOKEN": "local-codec-development-token",
                        "PORT": "18090", "HOST": "127.0.0.1",
                    })
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            self.check()
            try:
                with opener.open("http://127.0.0.1:18090/health", timeout=0.5) as response:
                    ready = response.status == 200
                    response.read(4096)
                if ready:
                    self.check(force=True)
                    self.event("dependencies_ready")
                    return
            except (OSError, ValueError):
                pass
            time.sleep(0.2)
        raise LifecycleError("Codec readiness deadline exceeded")

    def ready_http(self, name, url, seconds=90):
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            self.check()
            try:
                with opener.open(url, timeout=0.5) as response:
                    body = response.read(4096)
                    if response.status == 200 and b'"UP"' in body:
                        self.event("application_ready", name=name)
                        return
            except (OSError, ValueError):
                pass
            time.sleep(0.2)
        raise LifecycleError(name + " HTTP readiness deadline exceeded")

    def start_real_applications(self):
        pg = self.tools / "postgres/bin"
        self.command("create-core-db", [pg / "createdb", "-h", "127.0.0.1", "-p", "15433",
                     "-U", "collab_app", "-O", "collab_app", "core_flow"])
        keys = self.data / "ephemeral-jwt"
        keys.mkdir(mode=0o700)
        self.command("generate-fixture-key", ["openssl", "genpkey", "-algorithm", "RSA",
                     "-pkeyopt", "rsa_keygen_bits:2048", "-out", keys / "private.pem"])
        self.command("derive-fixture-public-key", ["openssl", "pkey", "-in", keys / "private.pem",
                     "-pubout", "-out", keys / "public.pem"])
        scope = "it-" + uuid.uuid4().hex[:20]
        self.env.update({
            "JWT_PRIVATE_KEY_LOCATION": "file:" + str(keys / "private.pem"),
            "JWT_PUBLIC_KEY_LOCATION": "file:" + str(keys / "public.pem"),
            "INTERNAL_SERVICE_TOKEN": "isolated-real-core-fixture-token",
            "DOCUMENT_LOG_SCOPE": scope,
            "REAL_CORE_DOCUMENT_FLOW_IT": "true",
            "REAL_CORE_FLOW_CORE_URL": "http://127.0.0.1:18080",
            "REAL_CORE_FLOW_WS_URL": "ws://127.0.0.1:18092/realtime",
            "REAL_CORE_FLOW_ARCHIVE_JDBC_URL": "jdbc:postgresql://127.0.0.1:15433/collaboration",
            "REAL_CORE_FLOW_ARCHIVE_USER": "collab_app", "REAL_CORE_FLOW_ARCHIVE_PASSWORD": PASSWORD,
            "REAL_CORE_FLOW_SCOPE": scope, "REAL_CORE_FLOW_CODEC_URL": "http://127.0.0.1:18090",
            "REAL_CORE_FLOW_CODEC_TOKEN": "local-codec-development-token",
        })
        java = [self.tools / "jdk21/bin/java", "-Xmx256m", "-XX:MaxDirectMemorySize=64m",
                "-XX:MaxMetaspaceSize=192m", "-XX:ReservedCodeCacheSize=64m",
                "-XX:ActiveProcessorCount=2", "-XX:+ExitOnOutOfMemoryError",
                "-Djava.io.tmpdir=" + str(self.tmp), "-jar"]
        common = ["--server.address=127.0.0.1", "--server.tomcat.threads.max=8",
                  "--server.tomcat.threads.min-spare=1", "--server.tomcat.max-connections=64",
                  "--spring.cloud.nacos.discovery.enabled=false", "--app.rocketmq.enabled=false",
                  "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=16380",
                  "--spring.data.redis.password=" + PASSWORD]
        self.launch("real-core", java + [self.repo / "backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar"]
                    + common + ["--spring.profiles.active=local", "--server.port=18080",
                    "--app.realtime.routing-mode=fixed", "--app.realtime.public-url=ws://127.0.0.1:18092/realtime",
                    "--spring.datasource.url=jdbc:postgresql://127.0.0.1:15433/core_flow",
                    "--spring.datasource.username=collab_app", "--spring.datasource.password=" + PASSWORD,
                    "--spring.datasource.hikari.maximum-pool-size=2", "--spring.datasource.hikari.minimum-idle=1"], service=True)
        self.ready_http("real-core", "http://127.0.0.1:18080/actuator/health")
        self.launch("real-collaboration", java + [self.repo / "backend/services/collaboration-service/target/collaboration-service-0.1.0-SNAPSHOT.jar"]
                    + common + ["--spring.profiles.active=local,realtime-dev,content", "--server.port=18091",
                    "--app.realtime.port=18092", "--app.document-log.redis.host=127.0.0.1",
                    "--app.document-log.redis.port=16380", "--app.document-log.redis.password=" + PASSWORD,
                    "--app.document-log.postgres.url=jdbc:postgresql://127.0.0.1:15433/collaboration?socketTimeout=15",
                    "--app.document-log.postgres.username=collab_app", "--app.document-log.postgres.password=" + PASSWORD,
                    "--app.document-log.codec.url=http://127.0.0.1:18090",
                    "--app.document-log.codec.token=local-codec-development-token",
                    "--spring.cloud.discovery.client.simple.instances.core-service[0].uri=http://127.0.0.1:18080"], service=True)
        self.ready_http("real-collaboration", "http://127.0.0.1:18091/actuator/health")
        self.event("real_core_chain_ready", scope=scope, real_core=True, real_ticket=True, mq=False,
                   core_database="core_flow", archive_database="collaboration")

    def capture_dependency_counters(self, label):
        self.event("counter_snapshot_started", label=label, unix_seconds=time.time())
        # Read-only counters from this verified, owned Redis. Child stays supervised.
        self.command("redis-info-" + label, [self.tools / "redis/bin/redis-cli",
                     "--no-auth-warning", "-h", "127.0.0.1", "-p", "16380",
                     "-a", PASSWORD, "INFO", "all"], seconds=5)
        for source in ("stat", "diskstats", "meminfo"):
            (self.logs / ("host-" + source + "-" + label + ".txt")).write_text(
                pathlib.Path("/proc", source).read_text())
        self.event("counter_snapshot_finished", label=label, unix_seconds=time.time())

    def execute(self):
        self.start_dependencies()
        if self.phase == "real-core":
            self.start_real_applications()
        if self.phase in ("fixture", "fixture-abort"):
            idle_seconds = 10 if self.phase == "fixture" else 3
            deadline = time.monotonic() + idle_seconds
            while time.monotonic() < deadline:
                self.check()
                time.sleep(0.1)
            self.check(force=True)
            self.event("fixture_idle_completed", seconds=idle_seconds)
            if self.phase == "fixture-abort":
                postgres = self.services["postgres"]
                self.event("injecting_expected_fixture_failure", dependency="postgres",
                           pid=postgres["proc"].pid, signal="SIGKILL",
                           purpose="Verify abnormal dependency death and descendant cleanup")
                signal.pidfd_send_signal(postgres["fd"], signal.SIGKILL)
                self.injected_dependency_exit = "postgres"
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline:
                    self.check(force=True)
                    time.sleep(0.1)
                raise LifecycleError("Expected PostgreSQL exit was not observed")
        else:
            timeout = int(self.env.get("INTEGRATED_PHASE_TIMEOUT_SECONDS", "1200"))
            if not 1 <= timeout <= 1700:
                raise LifecycleError("Phase timeout must be between 1 and 1700 seconds")
            self.capture_dependency_counters("before")
            phase_completed = False
            try:
                self.command("phase", ["/bin/bash", self.directory / "frozen-tools/integrated-phase.sh", self.phase],
                             seconds=timeout)
                phase_completed = True
            finally:
                # Never postpone a protective shutdown for optional telemetry.
                if phase_completed and not self.interrupted and all(self.poll(c) is None for c in self.services.values()):
                    try:
                        self.capture_dependency_counters("after")
                    except Exception as error:
                        self.event("counter_snapshot_failed", label="after", error=repr(error))

    def send_owned(self, child, sig):
        try:
            if self.poll(child) is None:
                if child["fd"] is None:
                    # The direct child has not been reaped, so its PID cannot be reused.
                    child["fd"] = os.pidfd_open(child["proc"].pid)
                signal.pidfd_send_signal(child["fd"], sig)
        except ProcessLookupError:
            pass
        except Exception as error:
            self.cleanup_errors.append(f"{child['name']} signal {sig}: {error!r}")

    def cleanup(self):
        # Signal all owned leaders, even if one fails. Never signal an arbitrary PID,
        # process name, process group, shared service, or another run's data directory.
        for child in reversed(self.children):
            self.send_owned(child, signal.SIGINT if child["name"] == "postgres"
                            else signal.SIGTERM)
        for grace, kill in ((8, False), (3, True)):
            if kill:
                for child in self.children:
                    self.send_owned(child, signal.SIGKILL)
            deadline = time.monotonic() + grace
            while True:
                active = []
                for child in self.children:
                    try:
                        if self.poll(child) is None:
                            active.append(child)
                    except Exception as error:
                        self.cleanup_errors.append(f"{child['name']} wait: {error!r}")
                        active.append(child)
                if not active:
                    break
                if time.monotonic() >= deadline:
                    break
                time.sleep(0.1)
            if not active:
                break
        for child in self.children:
            try:
                child["proc"].wait(timeout=0)
            except subprocess.TimeoutExpired:
                self.cleanup_errors.append(child["name"] + " is still alive")
            except Exception as error:
                self.cleanup_errors.append(f"{child['name']} final wait: {error!r}")
            if child["fd"] is not None:
                try:
                    os.close(child["fd"])
                except OSError as error:
                    self.cleanup_errors.append(f"{child['name']} close: {error!r}")
                child["fd"] = None
        deadline = time.monotonic() + 3
        occupied = []
        while time.monotonic() < deadline:
            occupied = [port for port in self.ports if not self.port_free(port)]
            if not occupied:
                break
            time.sleep(0.1)
        if occupied:
            self.cleanup_errors.append("Ports not released: " + repr(occupied))

    def run(self):
        problem = None
        prepared = False
        try:
            self.prepare()
            prepared = True
            self.execute()
        except Exception as error:
            problem = repr(error)
        finally:
            if self.children:
                try:
                    self.cleanup()
                except Exception as error:
                    self.cleanup_errors.append("Cleanup failed: " + repr(error))
            if self.frozen_tools is not None:
                try:
                    verify_tools(self.frozen_tools)
                except Exception as error:
                    self.tool_integrity_error = repr(error)
                    if problem is None:
                        problem = "Final tool integrity verification failed: " + repr(error)
        result = {
            "status": "PASS" if problem is None and not self.cleanup_errors else "ABORTED",
            "phase": self.phase, "reason": problem,
            "cleanup_errors": self.cleanup_errors,
            "tool_integrity_verified": (self.frozen_tools is not None
                                       and self.tool_integrity_error is None),
            "tool_integrity_error": self.tool_integrity_error,
            "frozen_tools_manifest_sha256": (self.frozen_tools["manifest_sha256"]
                                             if self.frozen_tools is not None else None),
            "injected_dependency_exit": self.injected_dependency_exit,
            "expected_fixture_abort_observed": (
                self.phase == "fixture-abort"
                and self.injected_dependency_exit == "postgres"
                and problem == "LifecycleError('Dependency postgres exited unexpectedly: -9')"
            ),
            "owned_leaders_reaped": all(child["proc"].returncode is not None
                                       for child in self.children),
            "owned_ports_released": prepared and all(self.port_free(p) for p in self.ports),
            "cleanup_scope": "Owned direct-child leaders and ports; outer supervisor must verify the full tree",
            "maximum_data_and_temp_bytes": self.maximum_data,
            "maximum_log_bytes": self.maximum_logs,
            "elapsed_seconds": round(time.monotonic() - self.started, 3),
            "children": [{"name": child["name"], "pid": child["proc"].pid,
                          "exit_code": child["proc"].returncode} for child in self.children],
        }
        if result["status"] == "PASS" and not result["owned_ports_released"]:
            result["status"] = "ABORTED"
            result["reason"] = "Final port-release verification failed"
        try:
            if prepared:
                (self.directory / "lifecycle-result.json").write_text(
                    json.dumps(result, indent=2) + "\n")
        except OSError as error:
            result["status"] = "ABORTED"
            result["reason"] = "Could not preserve result: " + repr(error)
        print(json.dumps(result), flush=True)
        return 0 if result["status"] == "PASS" else 99


def main():
    if len(sys.argv) != 4:
        print(__doc__, file=sys.stderr)
        return 2
    lifecycle = Lifecycle(pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), sys.argv[3])

    def stop(_signum, _frame):
        lifecycle.interrupted = True

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    return lifecycle.run()


if __name__ == "__main__":
    sys.exit(main())
