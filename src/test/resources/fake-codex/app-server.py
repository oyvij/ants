"""Pinned App Server envelopes at the same Run/Task/instance fixture seam as exec."""
import json
import os
from pathlib import Path
import sys
import time
import uuid

root = Path(__file__).parent
identity = "/".join(os.environ[name] for name in ("ANTS_RUN", "ANTS_TASK", "ANTS_INSTANCE"))
home = Path(os.environ["CODEX_HOME"])
thread = str(uuid.uuid4())
number = 0
tools = []
isolated = False


def send(**event):
    print(json.dumps(event), flush=True)


def notify(method, **params):
    send(method=method, params=params)


def fail(message):
    print(message, file=sys.stderr)
    sys.exit(64)


def await_path(path):
    until = time.monotonic() + 15
    while not path.exists():
        if time.monotonic() >= until:
            fail(f"Assignment fixture timed out: {path.name}")
        time.sleep(0.03)


for line in sys.stdin:
    request = json.loads(line)
    method, req_id, params = request["method"], request.get("id"), request.get("params", {})
    if method == "initialize":
        send(id=req_id, result={"codexHome": str(home), "userAgent": "codex-cli/0.180.0"})
    elif method == "initialized":
        continue
    elif method == "account/read" and params["refreshToken"] is False:
        status = home / "account-status.json"
        value = json.loads(status.read_text()) if status.exists() else {"account": None, "requiresOpenaiAuth": True}
        send(id=req_id, result=value)
    elif method == "thread/start":
        isolated = (params.get("isolatedDynamicTools") is True and params.get("ephemeral") is True
                    and params.get("sandbox") == "read-only" and params.get("approvalPolicy") == "never"
                    and params.get("environments") == [])
        tools = params.get("dynamicTools", [])
        if any(tool["type"] != "function" or tool["name"] not in {"read_file", "find_files", "search_files", "create_file", "edit_file", "inspect_git"} for tool in tools):
            fail("Unexpected restricted tool")
        model = params["model"]
        notify("thread/started", thread={"id": thread})
        send(id=req_id, result={"thread": {"id": thread}, "approvalPolicy": "never", "isolatedDynamicTools": isolated,
                                "model": params["model"], "modelProvider": params["modelProvider"]})
    elif method == "turn/start" and isolated and params.get("threadId") == thread:
        number += 1
        turn = f"{thread}:{number}"
        launch = root / "assignment-launches" / identity / str(number)
        launch.mkdir(parents=True)
        for file, value in {
            "argv": "\n".join(sys.argv[1:]) + "\n",
            "thread": thread,
            "model": model,
            "pid": str(os.getpid()),
            "request.json": line,
            "tools.json": json.dumps(tools),
            "stdin": params["input"][0]["text"],
        }.items():
            (launch / file).write_text(value)
        # The real server can emit notifications before its RPC response.
        notify("turn/started", threadId=thread, turn={"id": turn, "status": "inProgress"})
        send(id=req_id, result={"turn": {"id": turn, "status": "inProgress"}})
        await_path(root / "assignments" / "ready")
        mode = "start" if number == 1 else "resume"
        script = root / "assignments" / identity / f"{mode}.{number}.jsonl"
        if not script.exists():
            fail(f"Unexpected Assignment request: {identity}/{mode}.{number}")
        for event in script.read_text().splitlines():
            if event.startswith("wait "):
                await_path(root / event.removeprefix("wait "))
            elif event.startswith("exit "):
                sys.exit(int(event.removeprefix("exit ")))
            elif event.startswith("stderr "):
                print(event.removeprefix("stderr "), file=sys.stderr)
            elif event == "request tool":
                send(id="approval", method="item/commandExecution/requestApproval", params={"threadId": thread, "turnId": turn})
            elif event.startswith("call "):
                label, tool, arguments = event.removeprefix("call ").split(" ", 2)
                send(id=label, method="item/tool/call", params={"threadId": thread, "turnId": turn,
                     "callId": label, "tool": tool, "arguments": json.loads(arguments)})
                reply = json.loads(sys.stdin.readline())
                if reply["id"] != label:
                    fail("Tool reply has the wrong request id")
                (launch / f"{label}.json").write_text(json.dumps(reply["result"]))
            elif event == "foreign completion":
                wrong = "foreign"
                notify("item/completed", threadId=wrong, turnId=turn,
                       item={"type": "agentMessage", "id": "foreign", "text": "This belongs to another session."})
                notify("turn/completed", threadId=wrong, turn={"id": turn, "status": "completed", "items": []})
            else:
                try:
                    data = json.loads(event)
                except json.JSONDecodeError:
                    print(event, flush=True)
                    continue
                if data["type"] == "item.completed":
                    item = data["item"]
                    notify("item/completed", threadId=thread, turnId=turn, item={**item, "type": "agentMessage"})
                elif data["type"] == "turn.completed":
                    notify("turn/completed", threadId=thread, turn={"id": turn, "status": "completed", "items": []})
    else:
        fail(f"Unexpected App Server method: {method}")
