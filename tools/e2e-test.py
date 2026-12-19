#!/usr/bin/env python3
"""Run inside the integration shell, from a host on the phones' network:

    nix develop .#integration --command python3 tools/e2e-test.py --grid <url> (--host <address> | --iface <name>)
"""

import argparse
import fcntl
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

from integration.servers import ensure_music, prepare_fixtures, start_navidrome
from integration.util import port_in_use, stop

SIOCGIFADDR = 0x8915


def iface_address(iface):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            request = fcntl.ioctl(s.fileno(), SIOCGIFADDR, struct.pack("256s", iface.encode()[:15]))
        except OSError:
            raise RuntimeError(f"no IPv4 address on {iface}") from None
    return socket.inet_ntoa(request[20:24])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--grid", required=True)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--host")
    target.add_argument("--iface")
    parser.add_argument("--port", type=int, default=18000)
    parser.add_argument("--device", default="")
    parser.add_argument("--apk")
    args = parser.parse_args()

    host = args.host or iface_address(args.iface)
    ensure_music()
    if port_in_use(args.port):
        sys.exit(f"port {args.port} is already in use; stop the leftover server and retry")

    work = Path(tempfile.mkdtemp())
    navidrome = None
    try:
        print(f"starting navidrome on {host}:{args.port}")
        navidrome = start_navidrome(work, address="0.0.0.0", port=args.port)
        prepare_fixtures({"base": f"http://127.0.0.1:{args.port}/", "user": "admin", "pass": "password"})

        if args.apk is None:
            subprocess.run(["gradle", ":app:assembleNightly", "--no-configuration-cache", "--console=plain"], check=True)
        apk = Path(args.apk or "app/build/outputs/apk/nightly/app-nightly.apk").resolve()

        print("running e2e tests")
        return subprocess.run([
            "gradle", ":e2e:test", "--no-configuration-cache", "--console=plain",
            f"-Pe2eGridUrl={args.grid}", f"-Pe2eApk={apk}", f"-Pe2eServerUrl=http://{host}:{args.port}/", f"-Pe2eDevice={args.device}",
        ]).returncode
    except Exception as e:
        print(f"error: {e}")
        return 1
    finally:
        if navidrome is not None:
            stop(navidrome)
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.stdout.reconfigure(line_buffering=True)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    sys.exit(main())
