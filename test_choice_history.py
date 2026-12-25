"""Local decision receipts for shared Telegram and mobile questions."""
import io
import json
import unittest
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import Mock, patch

import bot
import session_choices as choices
import test_session_choices as fixtures

_RUN_CODEX = bot.run_codex_task


class ChoiceHistory(unittest.TestCase):
    setUp = fixtures.SessionChoices.setUp
    tap = fixtures.SessionChoices.tap

    def send(self, options=None):
        choices.send(bot, 41, self.target, self.body, options or self.options, history_scope="updates")
        keys = self.post.call_args.kwargs["json"]["reply_markup"]["inline_keyboard"]
        self.token = keys[0][0]["callback_data"].split(":")[1]

    def read(self, scope="updates", chat=41, sid="one", cwd="/example"):
        return choices.history(bot.DATA_DIR, scope, chat, sid, cwd)

    def test_opt_in_and_scope(self):
        self.assertEqual(self.read(), [])
        fixtures.SessionChoices.send(self)
        self.tap("dismiss")
        self.assertEqual(self.read(), [])
        self.send()
        for other in (dict(scope="another"), dict(chat=42), dict(sid="two"), dict(cwd="/other")):
            self.assertEqual(self.read(**other), [])
        self.tap("1", sender=42)
        self.tap("2")
        self.tap("0", mid=20)
        self.assertIsNone(self.read()[0]["decision"])
        self.tap("dismiss", mobile=True)
        self.tap("1")
        self.assertEqual(self.read()[0]["decision"], "dismissed")
        self.assertIsNone(self.read()[0]["picked"])
        self.run_codex_task.assert_not_called()

    def test_queue_and_racing_devices(self):
        self.send()
        bot.active_processes["one"] = object()
        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(lambda i: self.tap(str(i), mobile=bool(i)), [0, 1]))
        row, = self.read()
        self.assertEqual(row["decision"], "selected")
        self.assertEqual(row["options"], self.options)
        task, = bot.message_queue["one"]
        self.assertEqual(json.loads(task.splitlines()[-1])["selected_action"], self.options[row["picked"]])
        self.assertNotIn(self.token, task)
        self.assertNotIn(self.token, str(row))
        choices.finish(bot, str(task), "failed")  # copied text cannot complete a receipt
        self.assertIsNone(self.read()[0]["outcome"])
        bot.process_message_queue(41, self.target)
        choices.finish(bot, self.run_codex_task.call_args.args[1], "turn_completed")
        choices.finish(bot, task, "failed")
        self.assertEqual(self.read()[0]["outcome"], "turn_completed")

    def test_other_cancel_and_custom_privacy(self):
        self.send()
        self.tap("other")
        self.assertEqual(self.read()[0]["decision"], "typing")
        choices.take_text(bot, 41, self.target, "cancel")
        self.assertEqual(self.read()[0]["decision"], "dismissed")
        self.send()
        self.tap("other", mobile=True)
        choices.take_text(bot, 41, self.target, "my private instruction")
        self.assertEqual(self.read()[0]["decision"], "custom")
        self.assertNotIn("private instruction", str(self.read()))

    def test_expired_buttons_do_not_erase_decisions(self):
        self.send(self.options[:1])
        self.tap("0")
        self.send()
        self.tap("dismiss")
        self.send()
        with patch.object(choices.time, "time", return_value=10**12):
            self.tap("0")
            self.send()
            self.assertEqual([r["decision"] for r in self.read()], [None, "dismissed", "selected"])

    def test_refused_and_changed_sessions(self):
        self.send()
        self.check_memory_pressure.return_value = False, 0
        self.tap()
        self.assertEqual(self.read()[0]["outcome"], "failed")
        self.send()
        self.send_message.side_effect = lambda *a, **kw: self.target.update(conversation_generation=2)
        self.tap()
        self.assertEqual(self.read()[0]["outcome"], "failed")
        self.run_codex_task.assert_not_called()

    def test_codex_receipt_for_success_failure_and_cancel(self):
        event = dict(type="item.completed", item=dict(type="agent_message", id="1", text="Done"))
        for rc, cancel, expected in [(0, False, "turn_completed"), (1, False, "failed"), (0, True, "cancelled")]:
            bot.active_processes.clear()
            self.send()
            self.tap()
            task = self.run_codex_task.call_args.args[1]
            proc = Mock(returncode=rc, stdout=io.BytesIO((json.dumps(event)+"\n").encode()), stderr=[])
            with patch.object(bot.subprocess, "Popen", return_value=proc), patch.multiple(
                    bot, mark_session_active=Mock(), mark_session_done=Mock(), edit_message=Mock(),
                    _ws_stream=Mock(), _finalize_sched_result=Mock(), cancelled_sessions={"41"} if cancel else set()):
                thread = _RUN_CODEX(41, task, "/example")
                thread.join(timeout=5)
                self.assertFalse(thread.is_alive())
                self.assertEqual(self.read()[0]["outcome"], expected)
