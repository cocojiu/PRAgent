"""Read active Grafana SQLite rule counts and Loki rule health on the production host."""
import json
import os
from pathlib import Path
import sqlite3
import subprocess
from urllib.request import urlopen


def grafana_counts():
    pid = subprocess.check_output(
        ["docker", "inspect", "--format", "{{.State.Pid}}", "repoguard-grafana"], text=True
    ).strip()
    if not pid.isdecimal() or int(pid) <= 1:
        raise ValueError("Grafana is not running")
    proc = Path("/proc") / pid
    database = proc / "root/var/lib/grafana/grafana.db"
    identity = database.stat()
    for fd in (proc / "fd").iterdir():
        try:
            if os.path.samestat(fd.stat(), identity):
                break
        except FileNotFoundError:
            continue
    else:
        raise ValueError("Could not confirm active SQLite database")
    # SQLite resolves paths itself; use the host volume path for journal lookups.
    source = subprocess.check_output(
        ["docker", "inspect", "--format",
         '{{range .Mounts}}{{if eq .Destination "/var/lib/grafana"}}{{.Source}}{{end}}{{end}}',
         "repoguard-grafana"], text=True
    ).strip()
    mounted = Path(source) / "grafana.db"
    if not mounted.is_absolute() or not os.path.samestat(mounted.stat(), identity):
        raise ValueError("Mounted database identity mismatch")
    with sqlite3.connect(mounted.as_uri() + "?mode=ro", uri=True, timeout=3) as db:
        db.execute("PRAGMA query_only=ON")
        columns = {row[1] for row in db.execute("PRAGMA table_info(alert_rule)")}
        # Count every rule as potentially enabled when pause metadata is unavailable.
        active = "COALESCE(r.is_paused,0)=0" if "is_paused" in columns else "1=1"
        rows = db.execute(f"""
            SELECT o.id, COUNT(r.id),
                   COUNT(CASE WHEN r.id IS NOT NULL AND {active} THEN 1 END)
            FROM org o LEFT JOIN alert_rule r ON r.org_id=o.id
            GROUP BY o.id ORDER BY o.id
        """).fetchall()
    if not rows:
        raise ValueError("No organizations found")
    for org, total, enabled in rows:
        print(f"GRAFANA_ORG={org} RULES={total} ENABLED={enabled}")


def loki_rules():
    expected = {
        "RepoGuardApiHeartbeatMissing", "RepoGuardWorkerHeartbeatMissing",
        "RepoGuardUsageSnapshotStale", "RepoGuardUncertainUsageAged",
        "RepoGuardBudgetAdmissionDenied", "RepoGuardQueueWaitHigh",
        "RepoGuardReviewNoConsumers",
        "RepoGuardReviewOldestQueued",
        "RepoGuardReviewStalled",
        "RepoGuardReviewRetryBurst",
        "RepoGuardReviewDeadLetters",
        "RepoGuardReviewEvidenceMissing",
    }
    with urlopen("http://127.0.0.1:3100/prometheus/api/v1/rules", timeout=10) as response:
        data = json.load(response)
    if data.get("status") != "success":
        raise ValueError("Rules endpoint unsuccessful")
    found = set()
    for group in data["data"]["groups"]:
        for rule in group["rules"]:
            name = rule["name"]
            if name in expected:
                state, health = rule.get("state"), rule.get("health")
                if state not in {"inactive", "pending", "firing"} or health != "ok":
                    raise ValueError("Invalid evaluation state or health")
                print(f"LOKI_RULE={name} STATE={state} HEALTH=ok")
                found.add(name)
    if found != expected:
        raise ValueError("Required rules missing")


if __name__ == "__main__":
    failures = 0
    for probe in (grafana_counts, loki_rules):
        try:
            probe()
        except Exception as error:
            print(f"PROBE_FAILED={probe.__name__} ERROR_TYPE={type(error).__name__}")
            failures += 1
    raise SystemExit(bool(failures))
