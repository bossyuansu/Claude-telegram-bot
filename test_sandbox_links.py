"""`sandbox:/path` links must reach Telegram and the app as plain, tappable paths.

2026-12-15, dreamer: Codex (GPT-6.3 Astra) replied
  [Watch the revised take](sandbox:/mnt/data/roll-call-20261215/Wen-Ning.mp4)
The app only opens http(s) URLs and plain local paths, so the link was dead text.
"""
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.argv = ["bot.py"]
import bot


class TestRewriteSandboxLinks(unittest.TestCase):
    def setUp(self):
        fd, self.path = tempfile.mkstemp(suffix=".mp4", dir="/var/tmp")
        os.close(fd)
        self.addCleanup(os.unlink, self.path)

    def test_markdown_link_to_an_existing_file_becomes_a_plain_path(self):
        text = f"[Watch the take](sandbox:{self.path}) · done."
        self.assertEqual(bot._rewrite_sandbox_links(text), f"[Watch the take]({self.path}) · done.")

    def test_bare_link_keeps_trailing_punctuation(self):
        self.assertEqual(bot._rewrite_sandbox_links(f"See sandbox:{self.path}."), f"See {self.path}.")

    def test_missing_files_are_left_alone(self):
        for text in ("[x](sandbox:/mnt/data/never-made.mp4)",
                     "ChatGPT links look like `sandbox:/mnt/data/...`"):
            self.assertEqual(bot._rewrite_sandbox_links(text), text)

    def test_other_schemes_and_non_strings_are_untouched(self):
        text = f"notsandbox:{self.path} https://sandbox:{self.path}"
        self.assertEqual(bot._rewrite_sandbox_links(text), text)
        self.assertIsNone(bot._rewrite_sandbox_links(None))

    def test_every_outgoing_path_rewrites(self):
        link = f"[take](sandbox:{self.path})"
        want = f"[take]({self.path})"
        resp = mock.Mock()
        resp.json.return_value = {"ok": True, "result": {"message_id": 5}}
        with mock.patch.object(bot.requests, "post", return_value=resp) as post, \
             mock.patch.object(bot, "_ws_broadcast") as ws:
            bot.send_message(1, link)
            self.assertEqual(post.call_args.kwargs["json"]["text"], want, "Telegram send")
            bot.edit_message(1, 99, link, force=True)
            self.assertEqual(post.call_args.kwargs["json"]["text"], want, "Telegram edit")
            bot._ws_stream(1, "done", 99, session="s", text=link)
            self.assertEqual(ws.call_args.args[2]["text"], want, "app stream")


if __name__ == "__main__":
    unittest.main()
