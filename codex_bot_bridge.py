"""Adapt Codex app-server to the bot's JSONL stream, with live user answers.

The bot sends user_input.response records on stdin. Blocking questions receive
their original JSON-RPC result; async questions steer the active turn or start a
continuation on the same thread when the turn has already finished.
"""

import argparse
from datetime import datetime, timezone
import json
import queue
import signal
import subprocess
import sys
import threading

# App-server items the bot shows only as a status line, mapped to `codex exec --json` item types.
STATUS_ITEMS = {"contextCompaction": "context_compaction", "webSearch": "web_search",
                "mcpToolCall": "mcp_tool_call", "dynamicToolCall": "tool_call"}


class CodexBridge:
    def __init__(self, send, emit, model, cwd, reasoning="xhigh", resume=None):
        self.send = send
        self.emit = emit
        self.model = model
        self.cwd = cwd
        self.reasoning = reasoning
        self.resume = resume
        self.thread_id = None
        self.turn_id = None
        self.running = False
        self.done = False
        self.failed = False
        self.requests = {}
        self.questions = {}
        self.texts = {}
        self.seq = 0
        self.prompt = ""

    def request(self, method, params, context=None):
        self.seq += 1
        rid = f"bot:{self.seq}"
        self.requests[rid] = (method, context)
        self.send({"id": rid, "method": method, "params": params})

    def start(self, prompt):
        self.prompt = prompt
        self.request("initialize", {
            "clientInfo": {"name": "claudebot", "version": "1"},
            "capabilities": {"experimentalApi": True},
        })

    def start_turn(self, text, context=None):
        self.request("turn/start", {
            "threadId": self.thread_id,
            "input": [{"type": "text", "text": text}],
            "effort": self.reasoning,
        }, context)

    def resolve(self, rid):
        if self.questions.pop(rid, None) is not None:
            self.emit({"type": "user_input.resolved", "request_id": rid})

    def begin_turn(self, turn_id):
        changed = turn_id != self.turn_id
        self.turn_id = turn_id
        self.running = True
        if changed:
            self.emit({"type": "turn.started", "turn_id": turn_id})

    def fail(self, error):
        self.failed = True
        self.done = True
        self.emit({"type": "turn.failed", "error": error})

    def handle_server(self, event):
        method = event.get("method")
        rid = event.get("id")
        params = event.get("params", {})
        if method and rid is not None:
            if method == "item/tool/requestUserInput":
                self.questions[rid] = {"kind": "rpc", "params": params}
                self.emit({"type": "user_input.request", "request_id": rid, "params": params})
            elif method == "currentTime/read":
                self.send({"id": rid, "result": {"currentTimeAt": int(datetime.now(timezone.utc).timestamp())}})
            else:
                # Never hang or silently approve an unsupported server request.
                self.send({"id": rid, "error": {"code": -32601, "message": f"Unsupported bot request: {method}"}})
            return

        if not method and rid in self.requests:
            request_method, context = self.requests.pop(rid)
            error = event.get("error")
            if error:
                # A turn can finish between reading a click and receiving steer.
                # Only retry this race; other errors must remain visible.
                if request_method == "turn/steer" and not self.running:
                    self.start_turn(context["text"], context)
                else:
                    self.fail(error)
                return
            result = event.get("result", {})
            if request_method == "initialize":
                self.send({"method": "initialized"})
                config = {"model": self.model, "cwd": self.cwd,
                          "approvalPolicy": "never", "sandbox": "danger-full-access",
                          "config": {"model_reasoning_effort": self.reasoning}}
                if self.resume:
                    config["threadId"] = self.resume
                self.request("thread/resume" if self.resume else "thread/start", config)
            elif request_method in ("thread/start", "thread/resume"):
                self.thread_id = result["thread"]["id"]
                self.emit({"type": "thread.started", "thread_id": self.thread_id})
                self.start_turn(self.prompt)
            elif request_method == "turn/start":
                self.begin_turn(result["turn"]["id"])
                if context:
                    self.resolve(context["request_id"])
            elif request_method == "turn/steer" and context:
                self.resolve(context["request_id"])
                if not self.running and not self.questions:
                    self.done = True
                    self.emit({"type": "turn.completed"})
            return

        # Do not replay historic thread items returned by thread/resume.
        if params.get("threadId") and params["threadId"] != self.thread_id:
            return
        if method == "turn/started":
            self.begin_turn(params["turn"]["id"])
        elif method == "item/agentMessage/delta":
            iid = params["itemId"]
            self.texts[iid] = self.texts.get(iid, "") + params.get("delta", "")
            self.emit({"type": "item.updated", "item": {
                "id": iid, "type": "agent_message", "text": self.texts[iid]}})
        elif method in ("item/started", "item/completed"):
            item = dict(params.get("item", {}))
            kind = item.get("type")
            mapped = {"agentMessage": "agent_message", "commandExecution": "command_execution",
                      "fileChange": "file_change"}.get(kind)
            if mapped:
                item["type"] = mapped
                if kind == "fileChange":
                    item["changes"] = [dict(ch, kind=ch["kind"].get("type", ""),
                                             new_path=ch["kind"].get("move_path"))
                                       if isinstance(ch.get("kind"), dict) else ch
                                       for ch in item.get("changes", [])]
                self.emit({"type": "item.completed" if method.endswith("completed") else "item.started", "item": item})
            elif kind in STATUS_ITEMS:
                # Status-only items: forward just what the bot shows. Results and arguments can be huge.
                slim = {"id": item.get("id"), "type": STATUS_ITEMS[kind]}
                if kind == "webSearch":
                    slim.update(query=item.get("query") or "", action=item.get("action"))
                elif kind == "mcpToolCall":
                    slim.update(server=item.get("server"), tool=item.get("tool"), status=item.get("status"))
                elif kind == "dynamicToolCall":
                    slim["tool"] = ".".join(p for p in (item.get("namespace"), item.get("tool")) if p)
                self.emit({"type": "item.completed" if method.endswith("completed") else "item.started", "item": slim})
            if kind == "agentMessage" and method == "item/completed" and item.get("questions"):
                iid = item["id"]
                rid = f"async:{iid}"
                questions = [{"id": f"{iid}:{i}", "header": "Codex question",
                              "question": q["title"], "isOther": True,
                              "options": [{"label": opt, "description": ""} for opt in q.get("options") or []]}
                             for i, q in enumerate(item["questions"])]
                question_params = {"threadId": self.thread_id, "turnId": params["turnId"],
                                   "itemId": iid, "isBlocking": False, "questions": questions}
                self.questions[rid] = {"kind": "async", "params": question_params}
                self.emit({"type": "user_input.request", "request_id": rid, "params": question_params})
        elif method == "serverRequest/resolved":
            self.resolve(params.get("requestId"))
        elif method == "turn/plan/updated":
            # Same shape as `codex exec --json` todo_list items, so the bot handles both alike.
            steps = [{"text": s.get("step", ""), "completed": s.get("status") == "completed",
                      "in_progress": s.get("status") == "inProgress"}
                     for s in params.get("plan") or [] if isinstance(s, dict)]
            self.emit({"type": "item.updated", "item": {
                "id": f"plan:{params.get('turnId')}", "type": "todo_list", "items": steps}})
        elif method == "model/rerouted":
            # The server ran this turn on another model than requested. Forward it so the bot can log it.
            self.emit({"type": "model.rerouted", "from_model": params.get("fromModel"),
                       "to_model": params.get("toModel"), "reason": params.get("reason")})
        elif method == "error":
            if not params.get("willRetry"):
                self.fail(params.get("error", params))
        elif method == "turn/completed":
            turn = params["turn"]
            # A late notification for an older turn must not close a continuation.
            if self.turn_id and turn["id"] != self.turn_id:
                return
            self.running = False
            if turn.get("status") in ("failed", "interrupted"):
                self.fail(turn.get("error") or {"message": f"Codex turn {turn['status']}"})
            else:
                for qid, q in list(self.questions.items()):
                    if q["kind"] == "rpc":
                        self.resolve(qid)
                if self.questions or any(ctx for _, ctx in self.requests.values()):
                    self.emit({"type": "turn.waiting_for_input"})
                else:
                    self.done = True
                    self.emit({"type": "turn.completed"})

    def handle_answer(self, event):
        if event.get("type") != "user_input.response":
            return
        rid = event.get("request_id")
        question = self.questions.get(rid)
        if not question or question.get("answering"):
            return
        answers = event.get("answers", {})
        if question["kind"] == "rpc":
            self.send({"id": rid, "result": {"answers": answers}})
            self.resolve(rid)
        else:
            parts = []
            for q in question["params"]["questions"]:
                selected = answers.get(q["id"], {}).get("answers", [])
                parts.append(f"{q['question']}: {', '.join(selected)}")
            text = "[Answer to your question]\n" + "\n".join(parts)
            question["answering"] = True
            context = {"request_id": rid, "text": text}
            if self.running:
                self.request("turn/steer", {"threadId": self.thread_id, "expectedTurnId": self.turn_id,
                                          "input": [{"type": "text", "text": text}]}, context)
            else:
                self.start_turn(text, context)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--cwd", required=True)
    parser.add_argument("--reasoning", default="xhigh")
    parser.add_argument("--resume")
    parser.add_argument("prompt")
    args = parser.parse_args()
    child = None
    def interrupted(_signum, _frame):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGINT, interrupted)
    emit = lambda event: print(json.dumps(event, ensure_ascii=False), flush=True)
    try:
        child = subprocess.Popen(["codex", "app-server"], cwd=args.cwd,
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                 stderr=sys.stderr, text=True, encoding="utf-8", bufsize=1)
        def send(event):
            child.stdin.write(json.dumps(event, ensure_ascii=False) + "\n")
            child.stdin.flush()
        bridge = CodexBridge(send, emit, args.model, args.cwd, args.reasoning, args.resume)
        events = queue.Queue()
        def read(source, stream):
            try:
                for line in stream:
                    try:
                        events.put((source, json.loads(line)))
                    except json.JSONDecodeError:
                        continue
            finally:
                events.put((source, None))
        threading.Thread(target=read, args=("server", child.stdout), daemon=True).start()
        threading.Thread(target=read, args=("answer", sys.stdin), daemon=True).start()
        bridge.start(args.prompt)
        while not bridge.done:
            source, event = events.get()
            if event is None:
                bridge.fail({"message": f"Codex {source} connection closed before completion"})
            elif source == "server":
                bridge.handle_server(event)
            else:
                bridge.handle_answer(event)
        return 1 if bridge.failed else 0
    except KeyboardInterrupt:
        return 130
    except Exception as exc:
        emit({"type": "turn.failed", "error": {"message": str(exc)}})
        return 1
    finally:
        if child:
            child.terminate()
            try:
                child.wait(timeout=5)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


if __name__ == "__main__":
    sys.exit(main())
