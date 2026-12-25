# Claude Telegram Bot

A Telegram bot that provides access to Claude CLI with streaming responses, session management, and parallel task support.

## Features

### Main Bot (`bot.py`)
- **Streaming responses** - See Claude's response as it generates
- **Multi-session support** - Work on multiple projects simultaneously
- **Session persistence** - Resume conversations with `--resume`
- **Smart compaction** - Auto-summarizes context when hitting limits
- **Long message chunking** - Splits long responses into multiple messages
- **Parallel tasks** - Run tasks in different sessions concurrently
- **Goal Mode** - `/goal` decomposes a larger objective into milestones, iterates with assessment/verification, and records learnings
- **Question handling** - Interactive buttons for Claude's questions
- **Photo, video & file uploads** - Send images, videos, and files for Claude to analyze (up to 50MB)
- **Inline images (Android)** - Preview Markdown images, direct image URLs, and QR image links in chat. Tap to enlarge and pinch to zoom; use Open original to open the URL externally. Explicit Markdown images support image endpoints without a filename extension.

## Commands

| Command | Description |
|---------|-------------|
| `/new <project>` | Start new session in ~/project |
| `/sessions` | List all sessions |
| `/resume` | Pick a session to resume |
| `/switch <name>` | Switch to session by name |
| `/reset` | Clear conversation history (fresh start) |
| `/delete <name>` | Delete a session |
| `/status` | Show current session info |
| `/cancel` | Cancel current task |
| `/goal <description>` | Start an autonomous goal with milestones, verification, and learning |
| `/goal status` | Show current goal progress |
| `/goal plan` | Show milestone plan |
| `/goal pause` / `/goal resume` | Pause or resume the active goal |
| `/goal cancel` | Abandon the active goal and stop its subprocess |
| `/goal journal` | Show goal learnings |
| `/plan` | Ask Claude to enter plan mode |
| `/approve` | Approve current plan |
| `/reject` | Reject current plan |

## Setup

1. Clone the repo
2. Create virtual environment:
   ```bash
   python3 -m venv venv
   source venv/bin/activate
   pip install -r requirements.txt
   ```

3. Create `.env` file:
   ```
   TELEGRAM_TOKEN=your_bot_token
   ALLOWED_CHAT_IDS=your_chat_id
   PROJECTS_DIR=/home/user
   ```

4. Run:
   ```bash
   python bot.py
   ```

## Systemd Service

Use the setup script to automatically install as a service:
```bash
./setup.sh
```

Or manually:
```bash
sudo systemctl enable claude-telegram-bot
sudo systemctl start claude-telegram-bot
```

## Configuration

### Environment Variables

| Variable | Description | Default |
|----------|-------------|---------|
| `TELEGRAM_TOKEN` | Bot token from @BotFather | Required |
| `ALLOWED_CHAT_IDS` | Comma-separated allowed user IDs | All users |
| `PROJECTS_DIR` | Base directory for projects | `~` |
| `CLAUDE_ALLOWED_TOOLS` | Tools Claude can use | All tools |

### Claude CLI

The bot routes Claude CLI calls by task type. General/implementation work uses `CLAUDE_GENERAL_MODEL` (default Opus); planning/decomposition/routing uses `CLAUDE_PLANNING_MODEL` (default Opus; `claude-fable-5` is a supported override). Both are overridable via their env vars.
```bash
export CLAUDE_GENERAL_MODEL=opus
export CLAUDE_PLANNING_MODEL=opus
```

## Codex models

The default is `gpt-6.3-astra`, with quota-aware fallback to `gpt-6.2-sol`.
Using GPT-6.3 Astra with a ChatGPT login requires Codex CLI 0.177.1 or later.
Use `/model codex astra` or `/model codex sol` to select the latest model for a session;
`/model codex default` clears that session's override. Full model IDs also work.
Older models remain selectable as `astra-6.2`, `astra-6`, `sol-6.1`, `sol-6`, and `sol-5.6`.
`CODEX_MODEL` and `CODEX_FALLBACK_MODEL` can override the defaults.

## Action buttons for local notifications

A trusted local job can send a private question even when no CLI turn is running. Tapping a numbered button starts a turn in the saved session or queues it behind the current turn. Switching to another chat does not change the destination.

Run the producer as the bot user with the same environment and data directory. Set `TARGET_CHAT_ID` to an explicitly allowed private chat and `TARGET_SESSION_ID` to its saved session ID from `data/sessions.json`. This example is for a separate Python process with the bot directory on its import path.

```python
import os
import bot
import session_choices

bot.load_sessions()
chat = int(os.environ["TARGET_CHAT_ID"])
sid = os.environ["TARGET_SESSION_ID"]
session = bot.get_session_by_id(chat, sid)
if not session or session.get("id") != sid:
    raise ValueError("Choose a saved session in this chat")

actions = ["Draft release notes.", "Summarize changes since the last release."]
lines = [f"{i}. {action}" for i, action in enumerate(actions, start=1)]
session_choices.send(bot, chat, session, "\n".join(["The build passed. What next?", *lines]), actions)
```

Provide two to nine actions and show their full text in the message. Keep the actions under your control. A selection sends the chosen instruction and notification context to the session's normal CLI. **Other** lets you type an instruction in that session within five minutes. Type `cancel` to drop the custom response. **Dismiss** closes the question without starting work.

Telegram and the connected app share a single answer. Unanswered buttons expire after seven days. Resetting the session, changing its working directory or removing it invalidates old buttons. Pending messages and options are stored locally in `data/session-choices/choices.db`. Answered records are removed on selection and expired records are cleared on the next send. Keep the data directory private.

## Goal Mode Manual Tests

After automated tests pass, use [GOAL_MODE_MANUAL_TESTS.md](GOAL_MODE_MANUAL_TESTS.md)
to validate the live `/goal` workflow against a disposable project.

## License

MIT

### Local question history

Local producers can opt into decision history by passing a stable `history_scope` to
`session_choices.send`. Read it with `session_choices.history(data_dir, scope, chat_id, sid, cwd)`.
Telegram and the mobile app share the same single-use question. One to nine options are supported.
A selection records the zero-based choice. Dismissal applies to the question. Choosing Other
starts a short typing window. Only submission or explicit cancellation records a decision.
Typed answers are excluded from this history.

The local `data/session-choices/choices.db` retains opted-in questions, their options and
decisions across restarts and conversation resets. Undecided offers expire after seven days.
Decided records persist until removed locally. A selection can still be queued. Codex reports
`turn_completed`, `failed` or `cancelled` separately. A successful turn alone cannot confirm
that a requested change was delivered. Other runners can leave the outcome unset.

### Mission Control monitors

Open the lightning button in the Android app and choose **Monitors**. The tab lists registered
systemd user timers and PM2 processes, including paused ones. It refreshes while visible and
shows times in the device's time zone. The server reads live state and verifies each change.
The app marks unconfirmed status and offers **Refresh** if a request fails.

Create a private `data/monitors.json` on the bot host. For example, this configuration connects
one timer and one single-instance PM2 process to chat 12345.

```json
{
  "clients": ["192.0.2.10"],
  "monitors": [
    {"id": "team-watch", "name": "Team updates", "kind": "timer", "schedule": "Every 15 minutes", "chat_id": 12345},
    {"id": "build-monitor", "name": "Build checks", "kind": "pm2", "schedule": "Every minute", "chat_id": 12345}
  ]
}
```

- Use the actual allowed chat ID. The app uses the bot's default chat. The existing API token
  check applies. When no token is set, list the exact trusted client addresses in `clients`.
  Keep the API on a private network. The phone cannot register targets or supply commands.
- Use unique IDs beginning with a letter, followed by letters, digits, underscores or hyphens.
  The schedule describes the existing job. Editing the description does not reschedule it.
- A timer ID identifies matching `.timer` and `.service` units for the bot's Linux user.
  Pause disables and stops the timer while an ongoing check finishes. Resume enables and
  starts the timer. A persistent timer can catch up immediately. A successful check indicates
  a successful service exit.
- A PM2 ID is the unique process name under the same user. The app shows process uptime.
  Pause requests confirmation before stopping the process. The server checks for child work
  on Linux and declines a pause if it sees work beyond a sleep interval. This check is best
  effort. Work inside the process can still be interrupted. Resume restarts the registered
  process. These operations leave the PM2 startup snapshot untouched, so restoring a saved
  process list can undo a pause.
