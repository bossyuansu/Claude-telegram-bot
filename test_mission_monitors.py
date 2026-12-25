"""Exercise the monitor API without touching any real processes or timers."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch

from starlette.testclient import TestClient

import api
import mission_monitors as monitors

TIMER = dict(id="updates", kind="timer", chat_id=12, name="Updates", schedule="Hourly")
WORKER = dict(id="reviews", kind="pm2", chat_id=12, name="Reviews", schedule="Every minute")


def timer(active=True, running=False, enabled=None):
    if enabled is None:
        enabled = active
    return f"""Id=updates.timer
Unit=updates.service
LoadState=loaded
ActiveState={'active' if active else 'inactive'}
UnitFileState={'enabled' if enabled else 'disabled'}
NextElapseUSecRealtime=Fri 2026-12-25 08:45:00 UTC

Id=updates.service
LoadState=loaded
ActiveState={'activating' if running else 'inactive'}
ExecMainStartTimestamp=Fri 2026-12-25 08:30:03 UTC
Result=success"""


def pm(status="online", name="reviews", number=4):
    return dict(name=name, pm_id=number, pid=34, pm2_env=dict(status=status, pm_uptime=1777000000000,
                                                              private="don't expose this"))


class MonitorTests(TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.registry = Path(directory.name) / "monitors.json"
        for context in [patch.object(monitors, "REGISTRY", self.registry),
                        patch.object(api, "API_SECRET", "fixture"),
                        patch.object(api, "_default_chat_id", 12),
                        patch.object(api, "_is_allowed", lambda chat: chat in (12, 14)),
                        patch.object(Path, "is_socket", return_value=True)]:
            context.start()
            self.addCleanup(context.stop)
        mock = patch.object(monitors, "_run")
        self.run = mock.start()
        self.addCleanup(mock.stop)
        self.client = TestClient(api.app, headers={"Authorization": "Bearer fixture"})
        self.register(TIMER, WORKER)

    def register(self, *items):
        self.registry.write_text(json.dumps({"monitors": items}))

    def action(self, name="updates", action="pause", chat=0, **extra):
        return self.client.post(f"/api/monitors/{chat}/{name}", json=dict(action=action, **extra))

    def test_auth_and_chat_isolation(self):
        self.assertEqual(self.client.get("/api/monitors/0", headers={"Authorization":"bad"}).status_code, 401)
        self.assertEqual(self.action(chat=99).status_code, 403)
        self.assertEqual(self.action(chat=14).status_code, 404)
        self.assertEqual(self.client.get("/api/monitors/14").json(), [])
        self.assertEqual(self.action(name="unregistered").status_code, 404)
        self.assertEqual(self.action(action="delete").status_code, 422)
        self.assertEqual(self.action(unit="something-else").status_code, 422)
        self.run.assert_not_called()

    def test_tokenless_needs_device_registration(self):
        with patch.object(api, "API_SECRET", ""):
            self.assertEqual(self.action().status_code, 403)
            self.run.assert_not_called()
            self.registry.write_text(json.dumps(dict(clients=["testclient"], monitors=[TIMER])))
            self.run.return_value = timer(False)
            self.assertEqual(self.action().status_code, 200)

    def test_invalid_registry_fails_closed(self):
        for entries in [(TIMER,TIMER), (dict(TIMER,id="--all"),), (dict(WORKER,id="all"),)]:
            self.register(*entries)
            self.assertEqual(self.client.get("/api/monitors/0").status_code, 503)
        self.registry.unlink()
        self.assertEqual(self.client.get("/api/monitors/0").json(), [])
        self.run.assert_not_called()

    def test_one_snapshot_and_private_fields(self):
        self.register(TIMER,WORKER,dict(WORKER,id="other"))
        self.run.side_effect = [json.dumps([pm(),pm(name="other",number=5),pm(name="hidden")]),timer()]
        rows = self.client.get("/api/monitors/0").json()
        self.assertEqual(self.run.call_count, 2)
        self.assertEqual([m["id"] for m in rows], ["updates", "reviews", "other"])
        self.assertEqual(rows[0]["next_run"],1798188300)
        self.assertEqual(rows[0]["last_result"],"success")
        self.assertEqual(rows[1]["started_at"],1777000000)
        for field in ("pid", "private", "pm_id", "pm2_env", "chat_id"):
            self.assertNotIn(field, str(rows))

    def test_pm_failure_does_not_hide_timer(self):
        self.run.side_effect = [monitors.Unavailable, timer()]
        self.assertEqual([r["state"] for r in self.client.get("/api/monitors/0").json()],
                         ["active", "unavailable"])

    def test_timer_stops_only_future_runs(self):
        self.run.side_effect = [timer(running=True), "", timer(False,True)]
        row = self.action().json()
        self.assertTrue(row["running"])
        self.assertIsNone(row["last_result"])
        self.assertIsNone(row["next_run"])
        self.assertEqual(row["state"], "paused")
        self.assertEqual(self.run.call_args_list[1].args,
                         ("/usr/bin/systemctl","--user","disable","--now","updates.timer"))

    def test_timer_resume_and_repeated_requests(self):
        self.run.side_effect = [timer(False), "", timer(), timer()]
        self.assertEqual(self.action(action="resume").json()["state"],"active")
        self.assertEqual(self.action(action="resume").json()["state"],"active")
        self.assertEqual(self.run.call_args_list[1].args[-3:], ("enable","--now","updates.timer"))
        self.assertEqual(self.run.call_count,4)

    def test_timer_unverified_status_is_an_error(self):
        self.run.side_effect = [timer(), "", timer(False, enabled=True)]
        self.assertEqual(self.action().status_code,503)
        self.run.side_effect = [timer().replace("Unit=updates.service","Unit=other.service")]
        self.assertEqual(self.action().status_code,503)

    def test_missing_ambiguous_or_busy_pm_does_not_stop(self):
        for rows in [[],[pm(), pm(number=5)],[pm("launching")]]:
            self.run.return_value = json.dumps(rows)
            self.assertEqual(self.action("reviews").status_code,503)
        self.run.return_value = json.dumps([pm()])
        with patch.object(monitors, "_check_idle", side_effect=monitors.Busy):
            self.assertEqual(self.action("reviews").status_code,409)
        self.assertTrue(all(call.args[-1] == "jlist" for call in self.run.call_args_list))

    def test_pm_stop_resume_and_confirmation(self):
        online, stopped = json.dumps([pm()]), json.dumps([pm("stopped")])
        self.run.side_effect = [online,"",stopped,stopped,stopped,"",online,online,"",online]
        with patch.object(monitors, "_check_idle") as guard:
            self.assertEqual(self.action("reviews").json()["state"],"paused")
            self.assertEqual(self.action("reviews").json()["state"],"paused")
            guard.assert_called_once_with(34)
            self.assertEqual(self.action("reviews", "resume").json()["state"],"active")
            self.assertEqual(self.action("reviews").status_code,503)
        self.assertEqual(self.run.call_args_list[1].args, ("/usr/bin/pm2","stop","4"))
        self.assertEqual(self.run.call_args_list[5].args, ("/usr/bin/pm2","restart","4"))
