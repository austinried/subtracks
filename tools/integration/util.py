import json
import socket
import subprocess
import time
import urllib.request


def poll(label, check, attempts=120):
    for attempt in range(attempts):
        try:
            value = check()
        except Exception:
            value = None
        if value is not None:
            return value
        if attempt > 0 and attempt % 5 == 0:
            print(f"waiting for {label}...")
        time.sleep(1)
    raise RuntimeError(f"timed out waiting for {label}")


def port_in_use(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=1):
            return True
    except ConnectionRefusedError:
        return False
    except OSError:
        return True


def http_get(url, timeout):
    with urllib.request.urlopen(url, timeout=timeout) as response:
        return response.read()


def get_json(url, timeout=10):
    return json.loads(http_get(url, timeout))


def post_json(url, body, timeout=10):
    request = urllib.request.Request(url, data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
    urllib.request.urlopen(request, timeout=timeout).close()


def run(*args, log=None):
    if log is None:
        subprocess.run(args, check=True)
        return
    with open(log, "wb") as out:
        subprocess.run(args, stdout=out, stderr=subprocess.STDOUT, check=True)


def stop(process):
    process.terminate()
    try:
        process.wait(10)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


def start(label, args, log, ready):
    """Spawn a daemon logging to `log`, and stop it again if `ready` raises."""
    with open(log, "wb") as out:
        process = subprocess.Popen(args, stdout=out, stderr=subprocess.STDOUT)
    try:
        ready()
    except Exception as e:
        stop(process)
        raise RuntimeError(f"{label} did not become ready") from e
    except BaseException:
        stop(process)
        raise
    return process
