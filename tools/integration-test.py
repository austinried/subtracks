#!/usr/bin/env python3
"""Run inside the integration shell:

    nix develop .#integration --command python3 tools/integration-test.py
"""

import os
import shutil
import signal
import subprocess
import sys
import tempfile
from pathlib import Path

from integration.servers import (
    PORTS, PRUNE_PORT, ensure_music, prepare_fixtures, start_gonic, start_lms, start_navidrome, start_nextcloud, start_prune, test_servers,
)
from integration.util import port_in_use, stop


def main():
    if not os.environ.get("NEXTCLOUD_DIR"):
        sys.exit("integration servers are not on PATH; enter the integration shell with 'nix develop .#integration'")

    ensure_music()

    for port in PORTS:
        if port_in_use(port):
            sys.exit(f"port {port} is already in use; stop the leftover server and retry")

    work = Path(tempfile.mkdtemp())
    daemons = []
    try:
        for name, start in [("navidrome", start_navidrome), ("gonic", start_gonic), ("lms", start_lms), ("nextcloud", start_nextcloud), ("prune navidrome", start_prune)]:
            print(f"starting {name}")
            daemons.append(start(work))

        print("preparing fixtures")
        for server in test_servers():
            prepare_fixtures(server)

        print("running kotlin integration tests")
        return subprocess.run([
            "gradle", ":app:integrationTest", "--rerun", "--no-configuration-cache", "--console=plain",
            f"-PpruneBaseUrl=http://localhost:{PRUNE_PORT}/",
            f"-PpruneMusicDir={work / 'prune/music'}",
        ]).returncode
    except Exception as e:
        print(f"error: {e}")
        return 1
    finally:
        for daemon in daemons:
            stop(daemon)
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.stdout.reconfigure(line_buffering=True)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    sys.exit(main())
