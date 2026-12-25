"""Opt-in, chat-scoped status and controls for existing local monitors."""
import json
import os
import re
import subprocess
import threading
from datetime import datetime, timezone
from pathlib import Path

REGISTRY = Path(__file__).resolve().parent / "data" / "monitors.json"
_LOCK = threading.Lock()
_NAME = re.compile(r"[a-zA-Z][A-Za-z0-9_-]{0,95}")


class Unavailable(Exception):
    pass


class Busy(Exception):
    pass


def _config():
    try:
        config = json.loads(REGISTRY.read_text())
    except FileNotFoundError:
        return {}
    except (OSError, ValueError) as exc:
        raise Unavailable from exc
    if not isinstance(config, dict):
        raise Unavailable
    return config


def allowed_peer(host):
    # Tokenless deployments must explicitly opt devices into local process controls.
    config = _config()
    peers = config.get("clients", [])
    return not config or (isinstance(peers, list) and bool(host) and host in peers)


def _registered(chat_id):
    entries = _config().get("monitors", [])
    if not isinstance(entries, list):
        raise Unavailable
    seen = set()
    for item in entries:
        if (not isinstance(item, dict) or type(item.get("chat_id")) is not int
                or item.get("kind") not in ("timer", "pm2")
                or any(not isinstance(item.get(k), str) or not item[k].strip()
                       for k in ("id", "name", "schedule"))
                or not _NAME.fullmatch(item["id"]) or item["id"].lower() == "all"
                or item["id"] in seen):
            raise Unavailable
        seen.add(item["id"])
    return [m for m in entries if m["chat_id"] == chat_id]


def _run(*args):
    # The bot can be a system service running as the same user as the timers.
    env = {key: os.environ[key] for key in ("PATH", "HOME", "USER", "LOGNAME", "PM2_HOME")
           if key in os.environ}
    env.update(XDG_RUNTIME_DIR=f"/run/user/{os.getuid()}", TZ="UTC", LC_ALL="C")
    try:
        return subprocess.run(args, env=env, capture_output=True, text=True, check=True,
                              stdin=subprocess.DEVNULL, timeout=12).stdout.strip()
    except (OSError, subprocess.SubprocessError, UnicodeError) as exc:
        raise Unavailable from exc


def _timestamp(value):
    if value:
        try:
            return int(datetime.strptime(value, "%a %Y-%m-%d %H:%M:%S UTC")
                       .replace(tzinfo=timezone.utc).timestamp())
        except ValueError:
            pass
    return None


def _timer(name):
    props = ("Id,Unit,ActiveState,UnitFileState,LoadState,NextElapseUSecRealtime,"
             "LastTriggerUSec,ExecMainStartTimestamp,Result")
    raw = _run("/usr/bin/systemctl", "--user", "show", name+".timer", name+".service",
               "--property="+props)
    units = {}
    for block in raw.split("\n\n"):
        unit = dict(line.split("=", 1) for line in block.splitlines() if "=" in line)
        units[unit.get("Id")] = unit
    timer, service = units.get(name+".timer", {}), units.get(name+".service", {})
    if (timer.get("Unit") != name+".service" or timer.get("LoadState") != "loaded"
            or service.get("LoadState") != "loaded"
            or timer.get("UnitFileState") not in ("enabled", "disabled")):
        raise Unavailable
    state = {"active": "active", "inactive": "paused", "failed": "failed"}.get(timer.get("ActiveState"))
    if not state:
        raise Unavailable
    running = service.get("ActiveState") in ("active", "activating", "deactivating", "reloading")
    last = _timestamp(service.get("ExecMainStartTimestamp"))
    result = None
    if last and not running and service.get("Result"):
        result = "success" if service["Result"] == "success" else "failed"
    return dict(state=state, running=running, last_run=last or _timestamp(timer.get("LastTriggerUSec")),
                last_result=result, enabled=timer["UnitFileState"] == "enabled",
                next_run=_timestamp(timer.get("NextElapseUSecRealtime")) if state == "active" else None)


def _processes():
    # Avoid starting a PM2 daemon just to display the tab.
    home = Path(os.environ.get("PM2_HOME") or Path.home()/".pm2")
    if not (home/"rpc.sock").is_socket():
        raise Unavailable
    try:
        rows = json.loads(_run("/usr/bin/pm2", "jlist"))
    except ValueError as exc:
        raise Unavailable from exc
    if not isinstance(rows, list):
        raise Unavailable
    # Do not retain the PM2 environment, arguments, log paths or command output.
    result = {}
    for row in rows:
        if not isinstance(row, dict) or not isinstance(row.get("name"), str):
            continue
        name, env = row["name"], row.get("pm2_env")
        if name in result or not isinstance(env, dict):
            result[name] = None  # ambiguous across instances or namespaces
        else:
            result[name] = (row.get("pm_id"), row.get("pid"), env.get("status"), env.get("pm_uptime"))
    return result


def _process(rows, name):
    entry = rows.get(name)
    if not entry:
        raise Unavailable
    number, pid, status, uptime = entry
    state = {"online": "active", "stopped": "paused", "errored": "failed"}.get(status)
    if not state or type(number) is not int or number < 0:
        raise Unavailable
    started = uptime // 1000 if state == "active" and isinstance(uptime, int) and uptime > 0 else None
    return dict(state=state, started_at=started)


def _check_idle(pid):
    """Best-effort guard against stopping a monitor in the middle of child work."""
    if type(pid) is not int or pid <= 0:
        raise Unavailable
    try:
        tasks = list(Path(f"/proc/{pid}/task").iterdir())
        if not tasks:
            raise Unavailable
        for task in tasks:
            try:
                children = (task/"children").read_text().split()
            except FileNotFoundError:  # worker thread exited
                continue
            for child in children:
                try:
                    # Shell polling loops wait in sleep between checks.
                    if Path(f"/proc/{child}/comm").read_text().strip() != "sleep":
                        raise Busy
                except FileNotFoundError:
                    continue
    except OSError as exc:
        raise Unavailable from exc


def _public(item, status):
    return {**{key: item[key] for key in ("id", "kind", "name", "schedule")}, **status}


def list_monitors(chat_id):
    with _LOCK:
        items = _registered(chat_id)
        rows = {}
        if any(item["kind"] == "pm2" for item in items):
            try:
                rows = _processes()
            except Unavailable:
                pass
        result = []
        for item in items:
            try:
                status = _timer(item["id"]) if item["kind"] == "timer" else _process(rows, item["id"])
            except Unavailable:
                status = {"state": "unavailable"}
            result.append(_public(item, status))
        return result


def set_paused(chat_id, monitor_id, paused):
    """Resolve the target exclusively from the registry and verify the requested state."""
    with _LOCK:
        item = next((m for m in _registered(chat_id) if m["id"] == monitor_id), None)
        if not item:
            return None
        name = item["id"]
        wanted = "paused" if paused else "active"
        if item["kind"] == "timer":
            status = _timer(name)
            if status["state"] != wanted or status["enabled"] == paused:
                _run("/usr/bin/systemctl", "--user", "disable" if paused else "enable",
                     "--now", name+".timer")
                status = _timer(name)
            if status["enabled"] == paused:
                raise Unavailable
        else:
            rows = _processes()
            status = _process(rows, name)
            if status["state"] != wanted:
                number, pid, _, _ = rows[name]
                if paused and status["state"] == "active":
                    _check_idle(pid)
                _run("/usr/bin/pm2", "stop" if paused else "restart", str(number))
                rows = _processes()
                status = _process(rows, name)
                if rows[name][0] != number:
                    raise Unavailable
        if status["state"] != wanted:
            raise Unavailable
        return _public(item, status)
