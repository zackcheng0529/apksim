#!/usr/bin/env python3
"""Run a Maestro test against an isolated, headless apksim device. Requires grpcio, adb and Maestro 2.2.0."""
import argparse
import asyncio
import os
import signal
from pathlib import Path
import re
import shutil
import struct
import sys
import tempfile
import zipfile

os.environ.setdefault("GRPC_ENABLE_FORK_SUPPORT", "0")
try:
    import grpc
except ImportError:
    grpc = None  # said with whatever else is missing, below

ROOT = Path(__file__).resolve().parents[1]
LOCAL = "127.0.0.1"


async def adb(*args):
    proc = await asyncio.create_subprocess_exec("adb", *args, stdout=asyncio.subprocess.PIPE,
                                                stderr=asyncio.subprocess.PIPE)
    try:
        output, error = await asyncio.wait_for(proc.communicate(), 60)
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.wait()
    if proc.returncode or (args[0] == "connect" and not output.startswith((b"connected to ", b"already connected to "))):
        raise RuntimeError(f"adb {args}: {(output + error).decode(errors='replace').strip()}")
    return output.decode().strip()


class Device(grpc.GenericRpcHandler if grpc else object):
    """The CLI keeps one gRPC channel and one adb transport for the entire flow.
    Only their upstreams change when Android would replace the app process."""

    def __init__(self, apk, home, launch=()):
        self.apk, self.home, self.launch = apk, home, list(launch)
        self.lock = asyncio.Lock()
        self.proc = self.serial = self.channel = self.driver = None
        self.package = None
        self.permissions = {}

    async def reap(self):
        # An app can exit without a stop command. Discard its transport before the next launch.
        if self.proc and self.proc.returncode is not None:
            await self.stop()

    async def start(self):
        try:
            await self._start()
        except BaseException:
            await self.stop()
            raise

    async def _start(self):
        env = dict(os.environ, APKSIM_HOME=str(self.home), APKSIM_STANDBY="0", APKSIM_APK_AOT="0", APKSIM_NO_TRAIN="1")
        permissions = ",".join(op + name for name, op in self.permissions.items())
        self.proc = await asyncio.create_subprocess_exec(
            ROOT / "apksim", "--headless", "--adb", "auto", "--no-relaunch-on-exit",
            "--jvm", "-Dapksim.maestroPermissions=" + permissions, *self.launch, self.apk, env=env)
        port = self.home / "tmp" / str(self.proc.pid) / "adb.port"
        for _ in range(600):
            if self.proc.returncode is not None:
                raise RuntimeError("apksim exited during startup")
            if port.exists() and port.read_text().strip():
                break
            await asyncio.sleep(.05)
        else:
            raise TimeoutError("apksim adb startup")
        self.serial = "localhost:" + str(int(port.read_text()))
        await adb("connect", self.serial)
        package = await adb("-s", self.serial, "shell", "getprop", "apksim.package")
        if not re.fullmatch(r"[a-zA-Z_][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)*", package):
            raise RuntimeError("Invalid package name")
        if self.package and self.package != package:
            raise RuntimeError("APK changed during test")
        self.package = package
        print(f"Maestro: {package} started in PID {self.proc.pid}", flush=True)
        if self.driver:
            for name in ("maestro-app.apk", "maestro-server.apk"):
                result = await adb("-s", self.serial, "install", str(self.home / name))
                if "Success" not in result:
                    raise RuntimeError(result)
            await self.instrument()

    async def instrument(self):
        # AdbServer maps the device port to a private loopback listener.
        result = await adb("-s", self.serial, "shell", "am instrument -e class "
                           "'dev.mobile.maestro.MaestroDriverService#grpcServer' -e port 7001 "
                           "dev.mobile.maestro.test/androidx.test.runner.AndroidJUnitRunner")
        if result:
            raise RuntimeError(result)
        port = await adb("-s", self.serial, "forward", "tcp:0", "tcp:7001")
        self.channel = grpc.aio.insecure_channel(f"{LOCAL}:{int(port)}", options=[
            ("grpc.max_receive_message_length", 64 << 20)])
        await asyncio.wait_for(self.channel.channel_ready(), 30)

    async def stop(self):
        if self.channel:
            await self.channel.close()
            self.channel = None
        if self.proc:
            if self.proc.returncode is None:
                self.proc.terminate()
                try:
                    await asyncio.wait_for(self.proc.wait(), 5)
                except asyncio.TimeoutError:
                    self.proc.kill()
                    await self.proc.wait()
            self.proc = None
        if self.serial:
            await adb("disconnect", self.serial)
            self.serial = None

    def service(self, details):
        async def call(request, context):
            async with self.lock:
                await self.reap()
                if not self.proc:
                    if not details.method.endswith("/launchApp"):
                        await context.abort(grpc.StatusCode.FAILED_PRECONDITION, "App stopped. Run launchApp first.")
                    await self.start()
                try:
                    return await self.channel.unary_unary(details.method)(request, timeout=context.time_remaining())
                except grpc.aio.AioRpcError as e:
                    await context.abort(e.code(), e.details())
        return grpc.unary_unary_rpc_method_handler(call)

    def clear(self):
        root = self.home / "cache" / "data" / self.package
        sd = root / "default.device" / "sdcard" / "Android"
        for path in (root / "default", sd / "data" / self.package, sd / "media" / self.package):
            # No worker is alive. Never traverse links left by app code, even in a parent.
            if path.resolve() != path:
                raise RuntimeError("Refusing to clear linked app data")
            if path.exists():
                shutil.rmtree(path)

    async def open(self, service):
        # Keep lifecycle commands outside the app. Never delete files underneath a live SQLite connection.
        cmd = service.partition(":")[2].strip() if service.startswith("shell") else ""
        if service == f"tcp:{self.driver}":
            return await asyncio.open_connection(LOCAL, self.grpc_port)
        async with self.lock:
            await self.reap()
            if cmd in ("am force-stop " + self.package, "am kill " + self.package, "pm clear " + self.package):
                await self.stop()
                if cmd.startswith("pm clear"):
                    self.clear()
                    self.permissions.clear()
                    return b"Success\n"
                return b""
            permission = re.fullmatch(r"pm (grant|revoke) ([\w.]+) ([\w.]+)", cmd)
            if permission and permission[2] == self.package:
                self.permissions[permission[3]] = "+" if permission[1] == "grant" else "-"
                if not self.proc:
                    return b""
            if not self.proc:
                # Maestro reads the manifest before force-stop. Package queries and pulling
                # the original APK must not run Application.onCreate on a stopped app.
                if cmd == f"pm list packages --user 0 {self.package}":
                    return f"package:{self.package}\n".encode()
                if cmd == f"pm list packages -f --user 0 | grep {self.package} | head -1":
                    return f"package:/data/app/base.apk={self.package}\n".encode()
                if service == "sync:":
                    return self.apk
                # The worker took its two installed driver packages with it. Maestro
                # checks for them at teardown, even when stopApp was the last command.
                if cmd in ("pm list packages --user 0 dev.mobile.maestro",
                           "pm list packages --user 0 dev.mobile.maestro.test"):
                    return b""
                raise RuntimeError("App stopped. Run launchApp first.")
            if cmd.startswith("am instrument ") and "dev.mobile.maestro.test/" in cmd:
                self.driver = int(re.search(r" -e port (\d+)", cmd)[1])
                await self.instrument()
                return None
            # Ask the host adb server for a byte stream to this specific worker.
            if not service.startswith(("shell:", "shell,v2,raw:", "exec:")) and service != "sync:":
                raise ValueError("unsupported adb service")
            reader, writer = await asyncio.open_connection(LOCAL, 5037)
            for request in ("host:transport:" + self.serial, service):
                body = request.encode()
                writer.write(f"{len(body):04x}".encode() + body)
                if await reader.readexactly(4) != b"OKAY":
                    writer.close()
                    raise OSError(f"adb refused {request}")
            return reader, writer


# Device-side adb framing. Each OPEN gets an independent upstream stream, so replacing
# the worker does not disconnect the CLI. One unacknowledged write per stream.
async def transport(device, reader, writer):
    streams = {}
    limit = 256 << 10

    def send(tag, local, remote, data=b""):
        writer.write(struct.pack("<4s5I", tag, local, remote, len(data), 0,
                                 int.from_bytes(tag, "little") ^ 0xffffffff) + data)

    async def serve(remote, service, ack, incoming):
        upstream = pump = None
        try:
            target = await device.open(service)
            send(b"OKAY", remote, remote)
            if isinstance(target, Path):
                # sync v1 RECV for the single installed APK. Never open a client-supplied path.
                path = b"/data/app/base.apk"
                expected = b"RECV" + struct.pack("<I", len(path)) + path
                request = bytearray()
                while len(request) < len(expected):
                    request.extend(await incoming.get())
                    send(b"OKAY", remote, remote)
                    if not expected.startswith(request):
                        raise ValueError("unsupported sync request while stopped")
                with target.open("rb") as apk:
                    while chunk := apk.read(min(65536, limit - 8)):
                        send(b"WRTE", remote, remote, b"DATA" + struct.pack("<I", len(chunk)) + chunk)
                        await ack.wait()
                        ack.clear()
                send(b"WRTE", remote, remote, b"DONE" + bytes(4))
                await ack.wait()
                return
            if target is None:  # am instrument -w stays open until the CLI disconnects.
                message = b"Maestro driver ready\n"
                send(b"WRTE", remote, remote, struct.pack("<BI", 1, len(message)) + message)
                await asyncio.Future()
            if isinstance(target, bytes):
                if service.startswith("shell,v2"):
                    target = (struct.pack("<BI", 1, len(target)) + target if target else b"") + b"\3\1\0\0\0\0"
                if target:
                    send(b"WRTE", remote, remote, target)
                    await ack.wait()
                return
            source, upstream = target

            async def upload():
                while True:
                    upstream.write(await incoming.get())
                    await upstream.drain()
                    send(b"OKAY", remote, remote)

            pump = asyncio.create_task(upload())
            while data := await source.read(limit):
                send(b"WRTE", remote, remote, data)
                await ack.wait()
                ack.clear()
        except Exception as e:
            print(f"Maestro adb: {e}", flush=True)
            if service.startswith("shell,v2,raw:"):
                message = f"FAILED: {e}\n".encode()
                send(b"OKAY", remote, remote)
                send(b"WRTE", remote, remote, struct.pack("<BI", 2, len(message)) + message + b"\3\1\0\0\0\1")
        finally:
            if pump:
                pump.cancel()
            if upstream:
                upstream.close()
            streams.pop(remote, None)
            send(b"CLSE", remote, remote)

    try:
        while True:
            tag, remote, local, size, _, _ = struct.unpack("<4s5I", await reader.readexactly(24))
            if size > limit:
                return
            data = await reader.readexactly(size)
            if tag == b"CNXN":
                if local < 4096:
                    return
                limit = min(limit, local)
                send(tag, 0x01000001, limit, b"device::ro.product.model=apksim;features=fixed_push_mkdir\0")
            elif tag == b"OPEN":
                if remote in streams:
                    return
                ack, queue = asyncio.Event(), asyncio.Queue(1)
                task = asyncio.create_task(serve(remote, data.rstrip(b"\0").decode(), ack, queue))
                streams[remote] = task, ack, queue
            elif remote in streams:
                task, ack, queue = streams[remote]
                if tag == b"OKAY":
                    ack.set()
                elif tag == b"WRTE":
                    queue.put_nowait(data)
                elif tag == b"CLSE":
                    task.cancel()
    except (asyncio.IncompleteReadError, ConnectionError):
        pass
    finally:
        for task, _, _ in streams.values():
            task.cancel()
        writer.close()


async def run(args):
    main = asyncio.current_task()
    asyncio.get_running_loop().add_signal_handler(signal.SIGTERM, main.cancel)
    with tempfile.TemporaryDirectory(prefix="apksim-maestro-") as tmp:
        home = Path(tmp).resolve()
        with zipfile.ZipFile(args.client) as jar:
            for name in ("maestro-app.apk", "maestro-server.apk"):
                jar.extract(name, home)
        if args.startup_cache:  # the launcher's, which found that it fits; links, which the launcher reads through
            for name in ("app.aot", "app.aot.root", "app.aot.release"):
                if (args.startup_cache / name).exists():
                    (home / name).symlink_to((args.startup_cache / name).resolve())
        device = Device(args.apk.resolve(), home, args.launch)
        rpc = grpc.aio.server(options=[("grpc.max_receive_message_length", 64 << 20)])
        rpc.add_generic_rpc_handlers((device,))
        device.grpc_port = rpc.add_insecure_port(LOCAL + ":0")
        await rpc.start()
        try:
            await device.start()
            async with await asyncio.start_server(lambda r, w: transport(device, r, w), LOCAL, 0) as server:
                serial = "localhost:" + str(server.sockets[0].getsockname()[1])
                await adb("connect", serial)
                try:
                    cli = await asyncio.create_subprocess_exec("maestro", "--device", serial, "test", *args.flow)
                    try:
                        return await cli.wait()
                    finally:
                        if cli.returncode is None:
                            cli.terminate()
                            await cli.wait()
                finally:
                    await adb("disconnect", serial)
        finally:
            await rpc.stop(None)
            await device.stop()


def check(parser, args):
    """Everything missing at once: the Linux image has none of it (docs/linux-docker.md "Maestro in Docker")."""
    cli = shutil.which("maestro")
    if not args.client:
        # The CLI on PATH has its own beside it; Maestro's installer puts both in ~/.maestro.
        beside = Path(cli).resolve().parent.parent / "lib/maestro-client.jar" if cli else None
        args.client = beside if beside and beside.is_file() else Path.home() / ".maestro/lib/maestro-client.jar"
    missing = [what for there, what in (
        (grpc, f"the grpcio package of {sys.executable} (python3 -m pip install grpcio in a virtual environment, "
               "or apt-get install python3-grpcio on Debian and Ubuntu)"),
        (shutil.which("adb"), "adb on PATH (Android's platform-tools, or apt-get install adb on Debian and Ubuntu)"),
        (cli, "maestro on PATH (the Maestro CLI, 2.2.0)"),
        (args.client.is_file(), f"{args.client} (part of the Maestro CLI; --client PATH before the APK names another)"),
    ) if not there]
    if missing:
        parser.error("missing:" + "".join("\n  - " + m for m in missing)
                     + "\nSee https://apksim.dev/latest/adb-device/#maestro")
    if os.getenv("ADB_SERVER_SOCKET") or os.getenv("ANDROID_ADB_SERVER_PORT", "5037") != "5037":
        parser.error("Maestro requires the default local adb server on port 5037")
    reserved = {"--adb", "--control", "--headless", "--window", "--instrument", "--no-relaunch-on-exit"}
    for word in args.launch:
        if word.split("=")[0] in reserved:
            parser.error(f"--launch={word}: the run sets this itself")
    if not args.apk.exists():  # a folder can be a set of split APKs
        parser.error(f"cannot find the APK {args.apk}")
    if not args.flow:
        parser.error("supply a Maestro flow or directory")
    # The rest is `maestro test`'s own command line: the words before its first option are flows, and so is a later .yaml.
    option = next((i for i, a in enumerate(args.flow) if a.startswith("-")), len(args.flow))
    for i, a in enumerate(args.flow):
        if (i < option or a.endswith((".yaml", ".yml")) and a[0] != "-" and "=" not in a) and not Path(a).exists():
            parser.error(f"cannot find {a}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(prog="apksim maestro", description=__doc__)
    parser.add_argument("--client", type=Path, help="maestro-client.jar (default: the one of the maestro on PATH, else "
                                                    "~/.maestro/lib/maestro-client.jar)")
    parser.add_argument("--launch", action="append", default=[], metavar="OPTION",
                        help="an option of apksim for every start of the app, one word each: --launch=--no-network "
                             "--launch=--device --launch=tablet")
    parser.add_argument("--startup-cache", type=Path, help=argparse.SUPPRESS)  # the launcher's state folder
    parser.add_argument("apk", type=Path)
    parser.add_argument("flow", nargs=argparse.REMAINDER, help="flows or a folder of them, and options of maestro test")
    args = parser.parse_args()
    check(parser, args)
    raise SystemExit(asyncio.run(run(args)))
