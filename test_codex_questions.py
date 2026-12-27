"""Codex answers must reach the original request and never launch Claude."""

import io
import json
import sys
import unittest
from contextlib import ExitStack
from types import SimpleNamespace
from unittest import mock

sys.argv = ["bot.py"]
import bot
from codex_bot_bridge import CodexBridge


def questions():
    return [{"id": "color", "header": "Color", "question": "Which color?",
             "options": [{"label": "Blue", "description": "Cool"}, {"label": "Green", "description": "Fresh"}]}]


class BridgeTests(unittest.TestCase):
    def setUp(self):
        self.sent = []
        self.emitted = []
        self.bridge = CodexBridge(self.sent.append, self.emitted.append, "gpt-6.1-sol", "/tmp", resume="thread")
        self.bridge.thread_id = "thread"
        self.bridge.turn_id = "turn"
        self.bridge.running = True

    def request(self, rid=7):
        self.bridge.handle_server({"id": rid, "method": "item/tool/requestUserInput", "params": {
            "threadId": "thread", "turnId": "turn", "itemId": "item", "isBlocking": True, "questions": questions()}})

    def async_question(self):
        self.bridge.handle_server({"method": "item/completed", "params": {
            "threadId": "thread", "turnId": "turn", "item": {
                "id": "async-item", "type": "agentMessage", "text": "Which color?", "delivery": "async",
                "questions": [{"title": "Which color?", "options": ["Blue", "Green"]}]}}})
        return self.emitted[-1]

    def completed(self):
        self.bridge.handle_server({"method": "turn/completed", "params": {
            "threadId": "thread", "turn": {"id": "turn", "status": "completed"}}})

    def answer_async(self, event):
        self.bridge.handle_answer({"type": "user_input.response", "request_id": event["request_id"],
            "answers": {event["params"]["questions"][0]["id"]: {"answers": ["Green"]}}})

    def test_handshake_resumes_existing_thread_and_model(self):
        b = self.bridge
        b.start("Continue")
        b.handle_server({"id": self.sent[-1]["id"], "result": {}})
        self.assertEqual(self.sent[-2], {"method": "initialized"})
        self.assertEqual(self.sent[-1]["method"], "thread/resume")
        self.assertEqual(self.sent[-1]["params"]["threadId"], "thread")
        self.assertEqual(self.sent[-1]["params"]["model"], "gpt-6.1-sol")
        b.handle_server({"id": self.sent[-1]["id"], "result": {"thread": {"id": "thread", "turns": ["old-history"]}}})
        self.assertEqual(self.sent[-1]["method"], "turn/start")
        self.assertEqual(self.emitted, [{"type": "thread.started", "thread_id": "thread"}])

    def test_blocking_answer_uses_original_request_id(self):
        self.request("server:question")
        answers = {"color": {"answers": ["Green"]}}
        self.bridge.handle_answer({"type": "user_input.response", "request_id": "server:question", "answers": answers})
        self.assertEqual(self.sent[-1], {"id": "server:question", "result": {"answers": answers}})
        self.assertFalse(self.bridge.questions)
        self.assertFalse(self.bridge.done)

    def test_async_selection_steers_active_turn(self):
        event = self.async_question()
        self.answer_async(event)
        req = self.sent[-1]
        self.assertEqual(req["method"], "turn/steer")
        self.assertEqual(req["params"]["expectedTurnId"], "turn")
        self.assertIn("Green", req["params"]["input"][0]["text"])
        self.bridge.handle_server({"id": req["id"], "result": {"turnId": "turn"}})
        self.assertFalse(self.bridge.questions)

    def test_async_selection_after_completion_continues_same_thread(self):
        event = self.async_question()
        self.completed()
        self.assertFalse(self.bridge.done)
        self.assertEqual(self.emitted[-1]["type"], "turn.waiting_for_input")
        self.answer_async(event)
        req = self.sent[-1]
        self.assertEqual(req["method"], "turn/start")
        self.assertEqual(req["params"]["threadId"], "thread")
        self.bridge.handle_server({"id": req["id"], "result": {"turn": {"id": "turn-2"}}})
        self.assertEqual(self.bridge.turn_id, "turn-2")
        self.assertTrue(self.bridge.running)
        self.assertIn({"type": "turn.started", "turn_id": "turn-2"}, self.emitted)

    def test_start_notification_and_response_emit_one_boundary(self):
        self.bridge.start_turn("Continue")
        rid = self.sent[-1]["id"]
        self.bridge.handle_server({"method": "turn/started", "params": {
            "threadId": "thread", "turn": {"id": "turn-2"}}})
        self.bridge.handle_server({"id": rid, "result": {"turn": {"id": "turn-2"}}})
        self.assertEqual([e for e in self.emitted if e["type"] == "turn.started"],
                         [{"type": "turn.started", "turn_id": "turn-2"}])
        self.completed()  # Late completion for the old turn must not close the new one.
        self.assertTrue(self.bridge.running)
        self.assertFalse(self.bridge.done)

    def test_completion_racing_with_steer_retries_as_continuation(self):
        event = self.async_question()
        self.answer_async(event)
        req = self.sent[-1]
        self.completed()
        self.bridge.handle_server({"id": req["id"], "error": {"message": "No active turn"}})
        self.assertEqual(self.sent[-1]["method"], "turn/start")
        self.assertIn("Green", self.sent[-1]["params"]["input"][0]["text"])

    def test_active_steer_failure_is_visible(self):
        self.answer_async(self.async_question())
        self.bridge.handle_server({"id": self.sent[-1]["id"], "error": {"message": "Rejected"}})
        self.assertTrue(self.bridge.failed)
        self.assertEqual(self.emitted[-1]["error"]["message"], "Rejected")

    def test_completion_expires_blocking_request(self):
        self.request()
        self.completed()
        self.assertTrue(self.bridge.done)
        before = len(self.sent)
        self.bridge.handle_answer({"type": "user_input.response", "request_id": 7, "answers": {}})
        self.assertEqual(len(self.sent), before)

    def test_duplicate_async_answer_does_not_start_two_turns(self):
        event = self.async_question()
        self.answer_async(event)
        self.answer_async(event)
        self.assertEqual(len(self.sent), 1)

    def test_stream_deltas_are_cumulative_and_files_are_normalized(self):
        for delta in ["Hello", " world"]:
            self.bridge.handle_server({"method": "item/agentMessage/delta", "params": {
                "threadId": "thread", "itemId": "message", "delta": delta}})
        self.assertEqual(self.emitted[-1]["item"]["text"], "Hello world")
        self.bridge.handle_server({"method": "item/completed", "params": {
            "threadId": "thread", "turnId": "turn", "item": {"type": "fileChange", "id": "file",
            "changes": [{"path": "app.py", "kind": {"type": "update", "move_path": None}, "diff": "diff"}]}}})
        self.assertEqual(self.emitted[-1]["item"]["changes"][0]["kind"], "update")

    def test_retried_errors_do_not_fail_the_turn(self):
        """App-server marks reconnect notices willRetry; only a final error fails the turn."""
        self.bridge.handle_server({"method": "error", "params": {
            "threadId": "thread", "turnId": "turn", "willRetry": True,
            "error": {"message": "Reconnecting... 1/5"}}})
        self.assertFalse(self.bridge.failed)
        self.assertNotIn("turn.failed", [e.get("type") for e in self.emitted])
        self.bridge.handle_server({"method": "error", "params": {
            "threadId": "thread", "turnId": "turn", "willRetry": False,
            "error": {"message": "stream disconnected"}}})
        self.assertEqual(self.emitted[-1], {"type": "turn.failed", "error": {"message": "stream disconnected"}})

    def test_model_reroute_is_forwarded(self):
        self.bridge.handle_server({"method": "model/rerouted", "params": {
            "threadId": "thread", "turnId": "turn", "fromModel": "gpt-6.3-astra",
            "toModel": "gpt-6.2-sol", "reason": "highRiskCyberActivity"}})
        self.assertEqual(self.emitted[-1], {"type": "model.rerouted", "from_model": "gpt-6.3-astra",
                                            "to_model": "gpt-6.2-sol", "reason": "highRiskCyberActivity"})
        self.assertFalse(self.bridge.failed)

    def item(self, method, item):
        self.bridge.handle_server({"method": method, "params": {
            "threadId": "thread", "turnId": "turn", "item": item}})
        return self.emitted[-1]

    def test_status_items_are_forwarded_without_payloads(self):
        self.assertEqual(self.item("item/started", {"type": "contextCompaction", "id": "c1"}),
                         {"type": "item.started", "item": {"id": "c1", "type": "context_compaction"}})
        search = self.item("item/completed", {
            "type": "webSearch", "id": "w1", "query": "codex 0.178 release",
            "action": {"type": "search", "query": "codex 0.178 release", "queries": None},
            "results": [{"title": "x" * 5000}]})
        self.assertEqual(search["item"], {"id": "w1", "type": "web_search", "query": "codex 0.178 release",
                                          "action": {"type": "search", "query": "codex 0.178 release",
                                                     "queries": None}})
        mcp = self.item("item/completed", {
            "type": "mcpToolCall", "id": "m1", "server": "github", "tool": "create_issue",
            "status": "completed", "arguments": {"body": "y" * 5000}, "result": {"content": ["z" * 5000]}})
        self.assertEqual(mcp["item"], {"id": "m1", "type": "mcp_tool_call", "server": "github",
                                       "tool": "create_issue", "status": "completed"})
        dyn = self.item("item/started", {"type": "dynamicToolCall", "id": "d1", "namespace": "browser",
                                         "tool": "open", "arguments": {}, "status": "inProgress"})
        self.assertEqual(dyn["item"], {"id": "d1", "type": "tool_call", "tool": "browser.open"})

    def test_plan_updates_become_todo_lists(self):
        self.bridge.handle_server({"method": "turn/plan/updated", "params": {
            "threadId": "thread", "turnId": "turn", "explanation": None, "plan": [
                {"step": "Read the code", "status": "completed"},
                {"step": "Write the fix", "status": "inProgress"},
                {"step": "Run tests", "status": "pending"}]}})
        self.assertEqual(self.emitted[-1], {"type": "item.updated", "item": {
            "id": "plan:turn", "type": "todo_list", "items": [
                {"text": "Read the code", "completed": True, "in_progress": False},
                {"text": "Write the fix", "completed": False, "in_progress": True},
                {"text": "Run tests", "completed": False, "in_progress": False}]}})

    def test_other_threads_status_items_are_ignored(self):
        before = len(self.emitted)
        self.bridge.handle_server({"method": "item/started", "params": {
            "threadId": "sub-agent", "turnId": "t", "item": {"type": "contextCompaction", "id": "c"}}})
        self.assertEqual(len(self.emitted), before)

    def test_unsupported_requests_fail_explicitly(self):
        self.bridge.handle_server({"method": "unknown/request", "id": 9, "params": {}})
        self.assertEqual(self.sent[-1]["error"]["code"], -32601)


class TurnStreamingTests(unittest.TestCase):
    def run_events(self, events):
        class InlineThread:
            def __init__(self, target, args=(), **kwargs):
                self.target, self.args = target, args
            def start(self):
                self.target(*self.args)
            def join(self, **kwargs):
                pass

        proc = mock.Mock(
            stdout=io.BytesIO("".join(json.dumps(e) + "\n" for e in events).encode()),
            stderr=io.BytesIO(), stdin=io.BytesIO(), pid=42)
        proc.poll.return_value = 0
        session = {"id": "stream-session", "name": "dreamer (2)", "cwd": "/tmp"}
        with ExitStack() as stack:
            stack.enter_context(mock.patch.dict(bot.active_processes, {}, clear=True))
            for name in ("save_sessions", "update_session_state", "mark_session_active",
                         "mark_session_done", "process_message_queue", "_ws_busy"):
                stack.enter_context(mock.patch.object(bot, name))
            self.edits = stack.enter_context(mock.patch.object(bot, "edit_message"))
            stack.enter_context(mock.patch.object(bot, "_codex_model", return_value="gpt-6.1-sol"))
            stack.enter_context(mock.patch.object(bot, "increment_message_count", return_value=False))
            stack.enter_context(mock.patch.object(bot, "get_sibling_session_warning", return_value=""))
            stack.enter_context(mock.patch.object(bot, "get_context_bridge", return_value=""))
            stack.enter_context(mock.patch.object(bot.subprocess, "Popen", return_value=proc))
            stack.enter_context(mock.patch.object(bot.threading, "Thread", InlineThread))
            stack.enter_context(mock.patch.object(bot, "send_message", side_effect=range(100, 200)))
            saved = stack.enter_context(mock.patch.object(bot, "save_cli_last_response"))
            stream = stack.enter_context(mock.patch.object(bot, "_ws_stream"))
            bot.run_codex_task(123, "Review the cut", "/tmp", session=session)
        return stream.call_args_list, saved

    def test_answer_after_finished_turn_gets_its_own_stream_and_text(self):
        calls, saved = self.run_events([
            {"type": "turn.started", "turn_id": "one"},
            {"type": "item.completed", "item": {
                "type": "agent_message", "id": "a", "text": "Which scene needs repairs?"}},
            {"type": "turn.waiting_for_input"},
            {"type": "turn.started", "turn_id": "two"},
            {"type": "item.updated", "item": {
                "type": "agent_message", "id": "b", "text": "I will repair the transition."}},
            {"type": "item.completed", "item": {
                "type": "agent_message", "id": "b", "text": "I will repair the transition."}},
            {"type": "turn.completed"},
        ])
        starts = [c for c in calls if c.args[1] == "start"]
        dones = [c for c in calls if c.args[1] == "done"]
        appends = [c for c in calls if c.args[1] == "append"]
        self.assertEqual(len(starts), 2)
        self.assertEqual(len(dones), 2)
        self.assertNotEqual(starts[0].args[2], starts[1].args[2])
        self.assertEqual([c.args[2] for c in dones], [c.args[2] for c in starts])
        self.assertEqual(dones[0].kwargs["text"], "Which scene needs repairs?")
        self.assertEqual(dones[1].kwargs["text"], "I will repair the transition.")
        self.assertEqual(appends[-1].args[2], starts[1].args[2])
        self.assertEqual(saved.call_args.args[-1],
                         "Which scene needs repairs?\n\nI will repair the transition.")

    def test_compaction_shows_a_status_at_once_and_stays_out_of_the_reply(self):
        """Remote compaction of a long thread is 1.5-3 min of silence; it must not look frozen."""
        calls, saved = self.run_events([
            {"type": "turn.started", "turn_id": "one"},
            {"type": "item.started", "item": {"id": "c1", "type": "context_compaction"}},
            {"type": "item.completed", "item": {"id": "c1", "type": "context_compaction"}},
            {"type": "item.completed", "item": {"type": "agent_message", "id": "a", "text": "Done."}},
            {"type": "turn.completed"},
        ])
        tools = [c for c in calls if c.args[1] == "tool"]
        self.assertEqual([c.kwargs["tool"] for c in tools], ["Compacting context"],
                         "one status on start; completion sends nothing")
        self.assertEqual(tools[0].kwargs["session"], "dreamer (2)")
        forced = [c for c in self.edits.call_args_list
                  if "Compacting context" in c.args[2] and c.kwargs.get("force")]
        self.assertTrue(forced, "the Telegram edit must not be throttled away")
        dones = [c for c in calls if c.args[1] == "done"]
        self.assertEqual(dones[-1].kwargs["text"], "Done.")
        self.assertEqual(saved.call_args.args[-1], "Done.")

    def test_search_mcp_and_plan_statuses_reach_the_app(self):
        calls, _ = self.run_events([
            {"type": "turn.started", "turn_id": "one"},
            {"type": "item.updated", "item": {"id": "plan:one", "type": "todo_list", "items": [
                {"text": "Read", "completed": True}, {"text": "Fix", "completed": False}]}},
            {"type": "item.started", "item": {"id": "w", "type": "web_search", "query": "", "action": None}},
            {"type": "item.completed", "item": {"id": "w", "type": "web_search", "query": "bwrap docs",
                                                "action": {"type": "search", "query": "bwrap docs"}}},
            {"type": "item.started", "item": {"id": "m", "type": "mcp_tool_call", "server": "github",
                                              "tool": "get_pr", "status": "inProgress"}},
            {"type": "item.completed", "item": {"type": "agent_message", "id": "a", "text": "ok"}},
            {"type": "turn.completed"},
        ])
        tools = [(c.kwargs["tool"], c.kwargs["path"]) for c in calls if c.args[1] == "tool"]
        self.assertEqual(tools, [("Plan 1/2", "Fix"), ("Web search", "searching…"),
                                 ("Web search", "bwrap docs"), ("MCP tool", "github · get_pr")])

    def test_waiting_turn_is_not_closed_twice_if_bridge_exits(self):
        calls, _ = self.run_events([
            {"type": "item.completed", "item": {
                "type": "agent_message", "id": "a", "text": "Review this."}},
            {"type": "turn.waiting_for_input"},
        ])
        self.assertEqual(len([c for c in calls if c.args[1] == "done"]), 1)

    def test_reload_restores_only_the_owned_open_stream(self):
        proc = mock.Mock(pid=42)
        proc.poll.return_value = None
        state = {"process": proc, "session_id": "s", "chat_id": 123,
                 "_ws_stream_open": True, "_ws_stream_mid": 10,
                 "_ws_stream_label": "dreamer (2)", "accumulated_text": "old replyNew reply",
                 "_ws_turn_text_start": 9}
        frame = SimpleNamespace(f_code=SimpleNamespace(co_name="codex_thread", co_filename=bot.__file__),
                                f_locals=state, f_back=None)
        api = mock.Mock()
        with mock.patch.object(bot, "_api_module", api), \
             mock.patch.object(bot.sys, "_current_frames", return_value={1: frame}), \
             mock.patch.dict(bot.active_processes, {"s": proc}, clear=True):
            bot._restore_live_codex_streams()
            api.restore_active_stream.assert_called_once_with(123, 10, "dreamer (2)", "New reply", 42)
            api.reset_mock()
            state["_ws_stream_open"] = False
            bot._restore_live_codex_streams()
            api.restore_active_stream.assert_not_called()


class QuestionRoutingTests(unittest.TestCase):
    def setUp(self):
        self.session = {"id": "session-1", "name": "Codex tab"}
        self.process = mock.Mock(stdin=io.BytesIO())
        self.process.poll.return_value = None
        self.send = mock.Mock(side_effect=range(100, 500))
        self.patches = [mock.patch.dict(bot.pending_questions, {}, clear=True),
                        mock.patch.dict(bot.active_processes, {"session-1": self.process}, clear=True),
                        mock.patch.object(bot, "send_message", self.send),
                        mock.patch.object(bot, "edit_message_reply_markup"),
                        mock.patch.object(bot, "edit_message"),
                        mock.patch.object(bot, "answer_callback_query"),
                        mock.patch.object(bot, "run_claude_in_thread"),
                        mock.patch.object(bot, "get_active_session", return_value=self.session)]
        for patch in self.patches:
            patch.start()
            self.addCleanup(patch.stop)

    def register(self, qs=None, process=None, session=None, rid=7):
        bot._register_codex_question(123, session or self.session, process or self.process,
                                    {"request_id": rid, "params": {"questions": qs or questions()}})
        return next(p for p in bot.pending_questions.values() if p.get("request_id") == rid)

    def click(self, pending, option="0", chat=123, idx=None):
        bot.handle_callback_query({"id": "callback", "message": {
            "chat": {"id": chat}, "message_id": pending["message_id"]},
            "data": f"cq_{pending['token']}_{pending['current_idx'] if idx is None else idx}_{option}"})

    def result(self):
        return json.loads(self.process.stdin.getvalue())

    def test_buttons_reach_ws_during_streaming(self):
        bot._ws_suppress.active = True
        self.addCleanup(setattr, bot._ws_suppress, "active", False)
        visible = []
        self.send.side_effect = lambda *a, **kw: visible.append(not bot._ws_suppress.active) or 100
        p = self.register()
        self.assertEqual(visible, [True])
        self.assertTrue(bot._ws_suppress.active)
        keyboard = self.send.call_args.kwargs["reply_markup"]["inline_keyboard"]
        self.assertIn("Cool", self.send.call_args.args[1])
        self.assertTrue(all(len(row[0]["callback_data"].encode()) <= 64 for row in keyboard))
        self.assertEqual(self.send.call_args.kwargs["session_name"], "Codex tab")

    def test_button_targets_native_request_and_never_claude(self):
        self.click(self.register(), "1")
        self.assertEqual(self.result(), {"type": "user_input.response", "request_id": 7,
                                       "answers": {"color": {"answers": ["Green"]}}})
        bot.run_claude_in_thread.assert_not_called()
        self.assertFalse(bot.pending_questions)

    def test_other_text_only_answers_target_session(self):
        p = self.register()
        self.click(p, "other")
        self.assertFalse(bot._handle_codex_question_text(123, "wrong tab", {"id": "session-2"}))
        self.assertFalse(bot._handle_codex_question_text(999, "wrong chat", self.session))
        self.assertTrue(bot._handle_codex_question_text(123, "藍色", self.session))
        self.assertEqual(self.result()["answers"]["color"]["answers"], ["藍色"])
        bot.run_claude_in_thread.assert_not_called()

    def test_multiple_questions_send_one_complete_result(self):
        qs = questions() + [dict(questions()[0], id="backup", header="Backup")]
        p = self.register(qs)
        self.click(p, "0")
        self.assertEqual(self.process.stdin.getvalue(), b"")
        self.click(p, "1")
        self.assertEqual(self.result()["answers"], {
            "color": {"answers": ["Blue"]}, "backup": {"answers": ["Green"]}})

    def test_stale_click_cannot_answer_next_question(self):
        p = self.register(questions() + [dict(questions()[0], id="backup")])
        self.click(p, "0")
        self.click(p, "1", idx=0)
        self.assertEqual(p["current_idx"], 1)
        self.assertEqual(self.process.stdin.getvalue(), b"")

    def test_wrong_chat_or_message_cannot_answer_or_clear_buttons(self):
        p = self.register()
        self.click(p, chat=999)
        bot.edit_message_reply_markup.assert_not_called()
        self.assertEqual(self.process.stdin.getvalue(), b"")
        mid = p["message_id"]
        p["message_id"] = mid + 1
        bot._handle_codex_question_callback(123, mid, f"cq_{p['token']}_0_0")
        self.assertEqual(self.process.stdin.getvalue(), b"")

    def test_dead_or_replaced_process_cannot_receive_answer(self):
        p = self.register()
        self.process.poll.return_value = 0
        self.click(p)
        self.assertEqual(self.process.stdin.getvalue(), b"")
        self.process.poll.return_value = None
        bot.active_processes["session-1"] = mock.Mock()
        self.click(p)
        self.assertEqual(self.process.stdin.getvalue(), b"")

    def test_cancel_and_resolution_only_clear_matching_process_request(self):
        p = self.register()
        second = self.register(rid=8)
        bot._clear_codex_questions(self.process, 7)
        self.assertEqual(list(bot.pending_questions.values()), [second])
        bot._clear_codex_questions(self.process)
        self.assertFalse(bot.pending_questions)
        self.assertEqual(bot.edit_message_reply_markup.call_count, 2)

    def test_two_sessions_do_not_share_answers(self):
        first = self.register()
        proc2 = mock.Mock(stdin=io.BytesIO())
        proc2.poll.return_value = None
        bot.active_processes["session-2"] = proc2
        second = self.register(process=proc2, session={"id": "session-2", "name": "Other tab"}, rid=8)
        self.click(second, "1")
        self.assertEqual(json.loads(proc2.stdin.getvalue())["request_id"], 8)
        self.assertEqual(self.process.stdin.getvalue(), b"")
        self.click(first, "0")
        self.assertEqual(self.result()["request_id"], 7)

    def test_no_options_accepts_free_text(self):
        p = self.register([dict(questions()[0], options=None)])
        self.assertTrue(p["awaiting_text"])
        self.assertTrue(bot._handle_codex_question_text(123, "custom", self.session))
        self.assertEqual(self.result()["answers"]["color"]["answers"], ["custom"])

    def test_repeated_request_and_click_do_not_duplicate_answer(self):
        p = self.register()
        self.register()
        self.assertEqual(self.send.call_count, 1)
        self.click(p)
        before = self.process.stdin.getvalue()
        self.click(p, idx=0)
        self.assertEqual(self.process.stdin.getvalue(), before)

    def test_claude_options_still_use_claude(self):
        """A legacy (pre-token) entry still works after the hot reload that adds tokens."""
        bot.active_processes.pop("session-1")  # idle session: the answer starts Claude directly
        bot.pending_questions["123"] = {"questions": questions(), "answers": {}, "current_idx": 0,
                                         "session": self.session}
        with mock.patch.object(bot, "_ws_busy"):
            bot.handle_callback_query({"id": "callback", "message": {"chat": {"id": 123}, "message_id": 1}, "data": "opt_1"})
        bot.run_claude_in_thread.assert_called_once_with(123, "Green", self.session)



class ClaudeQuestionIsolationTests(unittest.TestCase):
    """2026-12-25: Claude questions had one slot per chat and buttons that carried only the
    option number, so a second session's question replaced the first and a tap on the first
    message answered the second. "Other" also took the next message typed in any session."""

    def setUp(self):
        self.dreamer = {"id": "s-dreamer", "name": "dreamer"}
        self.lc = {"id": "s-lc", "name": "life-companion (3)"}
        self.send = mock.Mock(side_effect=range(100, 500))
        self.ws = mock.Mock()
        self.patches = [mock.patch.dict(bot.pending_questions, {}, clear=True),
                        mock.patch.dict(bot.active_processes, {}, clear=True),
                        mock.patch.dict(bot.message_queue, {}, clear=True),
                        mock.patch.object(bot, "send_message", self.send),
                        mock.patch.object(bot, "edit_message_reply_markup"),
                        mock.patch.object(bot, "edit_message"),
                        mock.patch.object(bot, "answer_callback_query"),
                        mock.patch.object(bot, "run_claude_in_thread"),
                        mock.patch.object(bot, "_ws_busy"),
                        mock.patch.object(bot, "_ws_broadcast", self.ws),
                        mock.patch.object(bot, "get_active_session", return_value=self.dreamer)]
        for patch in self.patches:
            patch.start()
            self.addCleanup(patch.stop)

    def ask(self, session, qs=None):
        bot.set_pending_questions(123, qs or questions(), session)
        return next(p for k, p in bot.pending_questions.items()
                    if k.startswith("claude:") and p["session_id"] == session["id"])

    def tap(self, pending, choice, idx=None):
        bot.handle_callback_query({"id": "callback", "message": {"chat": {"id": 123}, "message_id": 1},
            "data": f"cl_{pending['token']}_{pending['current_idx'] if idx is None else idx}_{choice}"})

    def awaiting_events(self):
        return [c.args[2] for c in self.ws.call_args_list if c.args[1] == "awaiting_answer"]

    def test_two_sessions_keep_separate_questions(self):
        first, second = self.ask(self.dreamer), self.ask(self.lc)
        self.tap(first, "1")
        bot.run_claude_in_thread.assert_called_once_with(123, "Green", self.dreamer)
        self.assertIn(f"claude:{second['token']}", bot.pending_questions, "the other session still waits")

    def test_buttons_name_their_question(self):
        pending = self.ask(self.dreamer)
        keyboard = self.send.call_args.kwargs["reply_markup"]["inline_keyboard"]
        self.assertTrue(all(row[0]["callback_data"].startswith(f"cl_{pending['token']}_0_") for row in keyboard))

    def test_stale_tap_is_rejected_not_misrouted(self):
        old = self.ask(self.dreamer)
        new = self.ask(self.dreamer)  # Claude asked again in the same session
        self.tap(old, "1")
        bot.run_claude_in_thread.assert_not_called()
        self.assertIn("expired", self.send.call_args.args[1])
        self.assertIn(f"claude:{new['token']}", bot.pending_questions)

    def test_typed_answer_only_counts_in_the_asking_session(self):
        pending = self.ask(self.dreamer)
        self.tap(pending, "other")
        self.assertFalse(bot._handle_claude_question_text(123, "unrelated", self.lc))
        bot.run_claude_in_thread.assert_not_called()
        self.assertTrue(bot._handle_claude_question_text(123, "Teal", self.dreamer))
        bot.run_claude_in_thread.assert_called_once_with(123, "Teal", self.dreamer)

    def test_busy_session_queues_the_answer(self):
        bot.active_processes["s-dreamer"] = object()
        self.tap(self.ask(self.dreamer), "0")
        bot.run_claude_in_thread.assert_not_called()
        self.assertEqual(bot.message_queue["s-dreamer"], ["Blue"])

    def test_other_tells_the_app_and_back_restores_the_options(self):
        pending = self.ask(self.dreamer)
        self.tap(pending, "other")
        start = self.awaiting_events()[-1]
        self.assertTrue(start["active"])
        self.assertEqual(start["session"], "dreamer")
        self.assertEqual(start["cancel_data"], f"cl_{pending['token']}_0_back")
        sent_before = self.send.call_count
        self.tap(pending, "back")
        self.assertFalse(self.awaiting_events()[-1]["active"])
        self.assertGreater(self.send.call_count, sent_before, "the question is offered again")
        self.assertIn("reply_markup", self.send.call_args.kwargs)
        self.assertFalse(bot._handle_claude_question_text(123, "now a normal message", self.dreamer))

    def test_answering_by_text_ends_the_awaiting_state(self):
        pending = self.ask(self.dreamer)
        self.tap(pending, "other")
        bot._handle_claude_question_text(123, "Teal", self.dreamer)
        self.assertFalse(self.awaiting_events()[-1]["active"])


class CodexAwaitingAnswerTests(QuestionRoutingTests):
    """Codex questions report typed-answer state to the app and support "Back to options"."""

    def setUp(self):
        super().setUp()
        self.ws = mock.Mock()
        patch = mock.patch.object(bot, "_ws_broadcast", self.ws)
        patch.start()
        self.addCleanup(patch.stop)

    def events(self):
        return [c.args[2] for c in self.ws.call_args_list if c.args[1] == "awaiting_answer"]

    def test_other_then_back(self):
        p = self.register()
        self.click(p, "other")
        self.assertTrue(self.events()[-1]["active"])
        self.assertEqual(self.events()[-1]["cancel_data"], f"cq_{p['token']}_0_back")
        self.click(p, "back")
        self.assertFalse(self.events()[-1]["active"])
        self.assertFalse(p["awaiting_text"])
        self.click(p, "1")  # the re-sent buttons work
        self.assertEqual(self.result()["answers"]["color"]["answers"], ["Green"])

    def test_free_text_question_reports_awaiting_without_back(self):
        self.register(qs=[{"id": "why", "header": "Why", "question": "Why?", "options": []}])
        event = self.events()[-1]
        self.assertTrue(event["active"])
        self.assertEqual(event["cancel_data"], "")

    def test_process_end_clears_awaiting(self):
        p = self.register()
        self.click(p, "other")
        bot._clear_codex_questions(self.process)
        self.assertFalse(self.events()[-1]["active"])


def three_parts():
    return [{"id": f"q{i}", "header": h, "question": f"{h}?", "options": [{"label": "A"}, {"label": "B"}]}
            for i, h in enumerate(("Take", "Sound", "Title"))]


class ClaudeFormTests(unittest.TestCase):
    setUp = ClaudeQuestionIsolationTests.setUp
    ask = ClaudeQuestionIsolationTests.ask
    tap = ClaudeQuestionIsolationTests.tap

    def test_all_parts_are_listed_and_sent_together_once(self):
        pending = self.ask(self.dreamer, three_parts())
        form, = bot.list_question_forms(123)
        self.assertEqual([p["header"] for p in form["parts"]], ["Take", "Sound", "Title"])
        self.assertEqual((form["message_id"], form["session"]), (pending["message_id"], "dreamer"))
        self.assertTrue(bot.submit_question_form(123, form["id"], ["B", "A", " my title "]))
        bot.run_claude_in_thread.assert_called_once_with(
            123, "Take: B\nSound: A\nTitle: my title", self.dreamer)
        self.assertFalse(bot.submit_question_form(123, form["id"], ["A", "A", "A"]))
        self.assertEqual(bot.list_question_forms(123), [])

    def test_parts_already_answered_in_telegram_are_prefilled(self):
        self.tap(self.ask(self.dreamer, three_parts()), "1")
        self.assertEqual([p["answer"] for p in bot.list_question_forms(123)[0]["parts"]], ["B", "", ""])

    def test_incomplete_wrong_chat_and_single_questions(self):
        self.ask(self.dreamer, three_parts())
        form_id = bot.list_question_forms(123)[0]["id"]
        for answers in (["A"], ["A", " ", "B"]):
            with self.assertRaises(ValueError):
                bot.submit_question_form(123, form_id, answers)
        self.assertFalse(bot.submit_question_form(999, form_id, ["A", "A", "A"]))
        self.assertEqual(bot.list_question_forms(999), [])
        self.ask(self.dreamer)
        self.assertEqual(bot.list_question_forms(123), [], "one part keeps its buttons")

    def test_answer_is_shown_on_the_question(self):
        pending = self.ask(self.dreamer)
        mid = pending["message_id"]
        self.tap(pending, "1")
        args = bot.edit_message.call_args.args
        self.assertEqual(args[1], mid)
        self.assertTrue(args[2].endswith("✓ Answered: Green"))


class CodexFormTests(unittest.TestCase):
    setUp = QuestionRoutingTests.setUp
    register = QuestionRoutingTests.register
    result = QuestionRoutingTests.result

    def test_codex_gets_every_answer_in_one_result(self):
        self.register(three_parts())
        form, = bot.list_question_forms(123)
        self.assertTrue(bot.submit_question_form(123, form["id"], ["A", "B", "own"]))
        self.assertEqual({k: v["answers"] for k, v in self.result()["answers"].items()},
                         {"q0": ["A"], "q1": ["B"], "q2": ["own"]})
        bot.run_claude_in_thread.assert_not_called()

    def test_ended_codex_process_reports_expired(self):
        self.register(three_parts())
        form_id = bot.list_question_forms(123)[0]["id"]
        self.process.poll.return_value = 0
        self.assertEqual(bot.list_question_forms(123), [])
        self.assertFalse(bot.submit_question_form(123, form_id, ["A", "A", "A"]))


if __name__ == "__main__":
    unittest.main()
