"""Exercise actual dispatch and callback routing with fake network and CLI boundaries."""
import json
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import Mock, patch

import bot
import session_choices as choices


class SessionChoices(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        tmp = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        self.target = dict(id="one", name="Planning", cwd="/example", last_cli="Codex")
        self.other = dict(id="two", name="Elsewhere", cwd="/other", last_cli="Codex")
        sessions = {"41": {"sessions": [self.target, self.other], "active": "two"}}
        self.options = ["Refresh the release docs.", "Wait for the next build."]
        self.body = "Which option?\n1. " + self.options[0] + "\n2. " + self.options[1]
        for name, value in dict(DATA_DIR=tmp, ALLOWED_CHAT_IDS=["41", "42"],
                                user_sessions=sessions, _api_module=Mock(), pending_questions={},
                                message_queue={}, active_processes={}, session_locks={}).items():
            stack.enter_context(patch.object(bot, name, value))
        self.post = stack.enter_context(patch.object(bot.requests, "post"))
        self.post.return_value.json.return_value = {
            "ok": True, "result": {"chat": {"id": 41, "type": "private"}, "message_id": 19}}
        for name in ("_ws_broadcast", "send_message", "run_codex_task", "answer_callback_query",
                     "check_memory_pressure", "run_claude_in_thread"):
            setattr(self, name, stack.enter_context(patch.object(bot, name)))
        self.check_memory_pressure.return_value = True, 2048

    def send(self):
        choices.send(bot, 41, self.target, self.body, self.options)
        self.keys = self.post.call_args.kwargs["json"]["reply_markup"]["inline_keyboard"]
        self.token = self.keys[0][0]["callback_data"].split(":")[1]

    def tap(self, pick="0", chat=41, mid=19, sender=41, mobile=False):
        query = {"id": "api_0" if mobile else "tg", "message": {"message_id": mid, "chat": {"id": chat}},
                 "data": f"sq:{self.token}:{pick}"}
        if not mobile:
            query["from"] = {"id": sender}
        bot.handle_callback_query(query)

    def test_app_and_telegram_one_answer_even_after_reopen(self):
        self.send()
        self.assertTrue(all(len(b["callback_data"].encode()) <= 64 for r in self.keys for b in r))
        choices.broadcast_pending(bot)
        choices.broadcast_pending(bot)
        self._ws_broadcast.assert_called_once_with(41, "message", dict(
            session="Planning", message_id=19, text=self.body, reply_markup={"inline_keyboard":self.keys}))
        self.tap("1", mobile=True)
        self.tap()
        self.run_codex_task.assert_called_once()
        args,kwargs = self.run_codex_task.call_args
        self.assertEqual(args[0], 41)
        self.assertEqual(args[2], "/example")
        self.assertIs(kwargs["session"], self.target)
        self.assertEqual(json.loads(args[1].splitlines()[-1])["selected_action"],self.options[1])
        self.assertEqual(bot.user_sessions["41"]["active"],"two")
        self._ws_broadcast.assert_any_call(41, "reply_markup", dict(
            session="Planning", message_id=19, reply_markup={"inline_keyboard":[]}))
        self.run_claude_in_thread.assert_not_called()

    def test_wrong_target_invalid_choice_then_racing_clicks(self):
        self.send()
        for wrong in (dict(sender=42),dict(chat=42,sender=42),dict(mid=20),dict(pick="7"),dict(pick="x")):
            self.tap(**wrong)
        self.run_codex_task.assert_not_called()
        with ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(self.tap, ["0","1"]))
        self.run_codex_task.assert_called_once()
        self.assertFalse(bot.message_queue)

    def test_queues_without_answering_an_unrelated_question(self):
        self.send()
        bot.active_processes["one"] = object()
        bot.pending_questions["41"] = {"awaiting_text":True}
        self.tap()
        self.run_codex_task.assert_not_called()
        self.assertEqual(len(bot.message_queue["one"]),1)
        self.assertIn(self.options[0],bot.message_queue["one"][0])
        self.assertTrue(bot.pending_questions["41"]["awaiting_text"])
        bot.process_message_queue(41,self.target)
        self.run_codex_task.assert_called_once()
        self.assertIs(self.run_codex_task.call_args.kwargs["session"],self.target)

    def test_other_bound_to_original_session(self):
        self.send()
        self.tap("other")
        self.run_codex_task.assert_not_called()
        self.assertFalse(choices.take_text(bot,41,self.other,"Wrong thread"))
        bot.handle_message(41,"Compare the two approaches",session=self.target)
        self.run_codex_task.assert_called_once()
        answer=self.run_codex_task.call_args.args[1]
        self.assertEqual(json.loads(answer.splitlines()[-1])["selected_action"],"Compare the two approaches")
        self.assertFalse(choices.take_text(bot,41,self.target,"Another prompt"))

    def test_other_expires_and_cancel_only_clears_this_answer(self):
        self.send()
        self.tap("other")
        self.assertTrue(choices.take_text(bot, 41, self.target, "cancel"))
        self.send()
        self.tap("other")
        with patch.object(choices.time, "time", return_value=10**12):
            self.assertFalse(choices.take_text(bot, 41, self.target, "A new request"))
        self.run_codex_task.assert_not_called()

    def test_reset_command_invalidates_saved_buttons_across_restarts(self):
        bot.user_sessions["41"]["active"] = self.target["id"]
        with patch.object(bot, "SESSIONS_FILE", bot.DATA_DIR / "sessions.json"):
            self.send()
            self.assertTrue(bot.handle_command(41, "/reset"))
            bot.load_sessions()
            self.tap()
            self.run_codex_task.assert_not_called()
            self.target = bot.get_session_by_id(41, "one")
            self.send()
            self.tap()
            self.run_codex_task.assert_called_once()

    def test_reset_during_network_call_prevents_dispatch(self):
        self.send()
        self.send_message.side_effect = lambda *a, **kw: self.target.update(conversation_generation=2)
        self.tap()
        self.run_codex_task.assert_not_called()

    def test_dismissed_expired_reset_moved_and_removed(self):
        self.send()
        self.tap("dismiss")
        self.tap()
        self.send()
        with patch.object(choices.time,"time",return_value=10**12):
            self.tap()
        self.send()
        self.target["conversation_generation"]=1
        self.tap()
        self.send()
        self.target["cwd"]="/changed"
        self.tap()
        self.send()
        bot.user_sessions["41"]["sessions"].remove(self.target)
        self.tap()
        self.run_codex_task.assert_not_called()
        self.run_claude_in_thread.assert_not_called()

    def test_no_hidden_choice_or_delivery_to_another_chat(self):
        with self.assertRaises(ValueError):
            choices.send(bot,41,self.target,'Missing actions',self.options)
        with self.assertRaises(ValueError):
            choices.send(bot,44,self.target,self.body,self.options)
        self.post.assert_not_called()
        self.post.return_value.json.return_value["result"]["chat"]["type"]="group"
        with self.assertRaises(RuntimeError):
            self.send()
        choices.broadcast_pending(bot)
        self._ws_broadcast.assert_not_called()

    def awaiting(self):
        return [c.args[2] for c in self._ws_broadcast.call_args_list if c.args[1] == "awaiting_answer"]

    def test_other_tells_the_app_with_a_dismiss_that_matches_typing_cancel(self):
        self.send()
        self.tap("other", mobile=True)
        event = self.awaiting()[-1]
        self.assertTrue(event["active"])
        self.assertEqual(event["session"], "Planning")
        self.assertEqual(event["cancel_data"], f"sqx:{self.token}")
        self.assertGreater(event["expires_at"], 0)
        bot.handle_callback_query({"id": "api_0", "message": {"message_id": 19, "chat": {"id": 41}},
                                   "data": event["cancel_data"]})
        self.assertFalse(self.awaiting()[-1]["active"])
        self.assertFalse(choices.take_text(bot, 41, self.target, "no longer an answer"))
        self.run_codex_task.assert_not_called()

    def test_typed_answer_ends_the_awaiting_state(self):
        self.send()
        self.tap("other")
        bot.handle_message(41, "Compare the two approaches", session=self.target)
        self.assertFalse(self.awaiting()[-1]["active"])

    def test_cancel_for_an_used_answer_is_harmless(self):
        self.send()
        self.tap("other")
        self.assertTrue(choices.take_text(bot, 41, self.target, "cancel"))
        choices.cancel_custom(bot, 41, f"sqx:{self.token}")
        self.assertIn("Nothing to cancel", bot.send_message.call_args.args[1])


if __name__ == "__main__":
    unittest.main()
