"""Status lines for Codex items that add no reply text (compaction, web search, MCP, plans).

Before 2026-12-13 the bot dropped these items, so a turn showed only "⏳" while Codex compacted
context for 1.5-3 min, searched the web, or called MCP tools. Users cancelled turns mid-compaction.
"""
import io
import json
import sys
import unittest
from unittest import mock

sys.argv = ["bot.py"]
import bot


class TestItemStatus(unittest.TestCase):
    def test_each_status_item_type_has_a_status(self):
        cases = {
            "context_compaction": {},
            "web_search": {"query": "q"},
            "mcp_tool_call": {"server": "s", "tool": "t"},
            "tool_call": {"tool": "view_image"},
            "todo_list": {"items": [{"text": "a", "completed": False}]},
        }
        self.assertEqual(set(cases), bot._CODEX_STATUS_ITEM_TYPES)
        for itype, fields in cases.items():
            status = bot._codex_item_status({"type": itype, "id": "x", **fields})
            self.assertIsNotNone(status, itype)
            emoji, label, detail = status
            self.assertNotIn("_", label, "labels sit inside Telegram Markdown italics")
            self.assertTrue(detail, "the app renders `detail` in backticks; empty looks broken")

    def test_web_search_actions_from_both_paths(self):
        exec_open = {"type": "web_search", "query": "", "action": {"type": "open_page", "url": "https://a.b/c"}}
        app_find = {"type": "web_search", "query": "", "action": {"type": "findInPage", "url": "u", "pattern": "bwrap"}}
        multi = {"type": "web_search", "query": "", "action": {"type": "search", "queries": ["one", "two"]}}
        self.assertEqual(bot._codex_item_status(exec_open)[1:], ("Opening page", "https://a.b/c"))
        self.assertEqual(bot._codex_item_status(app_find)[1:], ("Searching page", "bwrap"))
        self.assertEqual(bot._codex_item_status(multi)[1:], ("Web search", "one"))

    def test_plan_progress_prefers_the_step_in_progress(self):
        plan = {"type": "todo_list", "items": [
            {"text": "a", "completed": True}, {"text": "b", "completed": False},
            {"text": "c", "completed": False, "in_progress": True}]}
        self.assertEqual(bot._codex_item_status(plan)[1:], ("Plan 1/3", "c"))
        done = {"type": "todo_list", "items": [{"text": "a", "completed": True}]}
        self.assertEqual(bot._codex_item_status(done)[1:], ("Plan 1/1", "all steps done"))
        self.assertIsNone(bot._codex_item_status({"type": "todo_list", "items": []}))

    def test_code_mode_cells_have_no_status(self):
        # 0.178 wraps each Code Mode cell in a tool_call; the commands inside it get their own items.
        for tool in ("exec", "wait"):
            self.assertIsNone(bot._codex_item_status({"type": "tool_call", "id": "x", "tool": tool}))
        self.assertEqual(bot._codex_item_status({"type": "tool_call", "tool": "view_image"})[1:],
                         ("Tool", "view_image"))

    def test_unknown_items_have_no_status(self):
        for item in ({"type": "reasoning"}, {"type": "error"}, None, "x"):
            self.assertIsNone(bot._codex_item_status(item))

    def test_telegram_line_is_safe_markdown(self):
        line = bot._format_codex_item_status(("🔍", "Web search", "a `b`\n" + "c" * 200))
        self.assertNotIn("`b`", line)
        self.assertNotIn("\n", line.strip())
        self.assertLessEqual(len(line), 120)


class _FakeProc:
    def __init__(self, events):
        self.stdout = io.StringIO("".join(json.dumps(e) + "\n" for e in events))
        self.stderr = io.StringIO("")
        self.returncode = 0
        self.pid = 4242

    def poll(self):
        return 0

    def wait(self, timeout=None):
        return 0

    def kill(self):
        pass


class TestExecPathStatus(unittest.TestCase):
    """run_codex (`codex exec --json`, used by goal/ralph/omni) shows the same statuses when streaming."""

    def test_web_search_and_plan_reach_the_app(self):
        events = [
            {"type": "thread.started", "thread_id": "status-test-thread"},
            {"type": "item.started", "item": {"id": "p", "type": "todo_list", "items": [
                {"text": "Search docs", "completed": False}]}},
            {"type": "item.started", "item": {"id": "w", "type": "web_search", "call_id": "c",
                                              "query": "", "action": {"type": "other"}}},
            {"type": "item.completed", "item": {"id": "w", "type": "web_search", "call_id": "c",
                                                "query": "bubblewrap", "action": {"type": "search", "query": "bubblewrap"}}},
            {"type": "item.completed", "item": {"id": "a", "type": "agent_message", "text": "answer"}},
            {"type": "item.completed", "item": {"id": "p", "type": "todo_list", "items": [
                {"text": "Search docs", "completed": True}]}},
            {"type": "turn.completed", "usage": {}},
        ]
        with mock.patch("subprocess.Popen", return_value=_FakeProc(events)), \
             mock.patch.object(bot, "save_sessions"), \
             mock.patch.object(bot, "save_cli_last_response"), \
             mock.patch.object(bot, "send_message", return_value=77), \
             mock.patch.object(bot, "edit_message"), \
             mock.patch.object(bot, "_ws_stream") as stream:
            out = bot.run_codex("q", cwd="/tmp", session={"name": "s"}, chat_id=123, ws_session="s")
        self.assertEqual(out, "answer")
        tools = [(c.kwargs["tool"], c.kwargs["path"]) for c in stream.call_args_list if c.args[1] == "tool"]
        self.assertEqual(tools, [("Plan 0/1", "Search docs"), ("Web search", "searching…"),
                                 ("Web search", "bubblewrap")])
        self.assertTrue(all(c.args[2] == 77 for c in stream.call_args_list if c.args[1] == "tool"))


if __name__ == "__main__":
    unittest.main()
