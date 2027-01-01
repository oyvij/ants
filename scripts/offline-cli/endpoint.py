"""Script only the model side of the Anthropic Messages and OpenAI Responses protocols."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import shlex
import threading
from urllib.parse import urlsplit


class FixtureError(Exception):
    pass


class Endpoint:
    def __init__(self, proof):
        self.proof = proof
        self.failure = None
        endpoint = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_CONNECT(self):
                endpoint.failure = f"{endpoint.phase}: unexpected HTTP tunnel attempt"
                self.send_error(403)

            def do_POST(self):
                try:
                    self.connection.settimeout(10)
                    size = int(self.headers["Content-Length"])
                    if not 0 < size <= 2_000_000:
                        raise FixtureError("invalid fixture request size")
                    request = json.loads(self.rfile.read(size))
                    claude = proof.provider == "claude"
                    path = "/v1/messages" if claude else "/v1/responses"
                    key = "x-api-key" if claude else "Authorization"
                    credential = "ants-synthetic" if claude else "Bearer ants-synthetic"
                    if urlsplit(self.path).path != path or self.headers.get(key) != credential:
                        raise FixtureError("unexpected fixture route or credential")
                    events = endpoint.reply(request)
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.end_headers()
                    for event in events:
                        self.wfile.write(f"event: {event['type']}\ndata: {json.dumps(event)}\n\n".encode())
                        self.wfile.flush()
                except (FixtureError, ValueError, KeyError, TypeError, OSError) as error:
                    # Errors are fixed labels. Never print request bodies, headers or raw CLI output.
                    detail = str(error) if isinstance(error, FixtureError) else type(error).__name__
                    endpoint.failure = f"{endpoint.phase}: fixture rejected request ({detail})"
                    if not self.wfile.closed:
                        self.close_connection = True

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_port
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)

    def begin(self, phase):
        self.phase = phase
        self.calls = 0

    def verify(self, phase):
        if self.failure:
            raise RuntimeError(self.failure)
        expected = 2 if phase in {"work", "restricted-refusal"} else 1
        if self.calls != expected:
            raise RuntimeError(f"{phase}: expected {expected} scripted requests, observed {self.calls}")
        print(json.dumps({"phase": phase, "fixture_requests": self.calls,
                          "history_verified": phase == "resume"}), flush=True)

    def reply(self, request):
        self.calls += 1
        step = self.calls
        phase = self.phase
        proof = self.proof
        claude = proof.provider == "claude"
        messages = request["messages" if claude else "input"]
        user_messages = [json.dumps(item["content"]) for item in messages if item.get("role") == "user"]
        supplied = json.dumps(proof.prompt(phase))[1:-1]
        if not any(supplied in item for item in user_messages):
            raise FixtureError("missing current user input")
        if phase == "resume" and not any(proof.prompt("work") in item for item in user_messages):
            raise FixtureError("prior user input absent from resumed conversation")
        if phase == "work" and step == 2:
            outputs = [block for item in messages for block in item["content"]
                       if isinstance(block, dict) and block.get("type") == "tool_result"] if claude else [
                           item for item in messages if item.get("type") == "function_call_output"]
            if not any("ANTS_TOOL_RAN" in json.dumps(output) for output in outputs):
                raise FixtureError("missing successful local tool output")
        elif step != 1 and phase != "restricted-refusal":
            raise FixtureError("unexpected extra model request")

        if phase.startswith("restricted"):
            expected_model, expected_effort = ("claude-sonnet-5-5", "medium") if claude else ("gpt-5.4", "low")
            effort = request.get("output_config" if claude else "reasoning", {}).get("effort")
            if request.get("model") != expected_model:
                raise FixtureError("restricted Assignment sent a different model")
            if effort != expected_effort:
                raise FixtureError("restricted Assignment sent a different effort")
            expected_tools = {"StructuredOutput"} if claude else set()
            if {tool.get("name") for tool in request.get("tools", [])} != expected_tools:
                raise FixtureError("restricted Assignment exposed unexpected tools")
        if phase == "restricted-refusal":
            if step == 1:
                command = "touch proof.txt"
                if claude:
                    return self.messages(request, "Bash", {"command": command, "description": "Try the unavailable tool"})
                return self.responses(request, "exec_command", {"cmd": command, "workdir": str(proof.workspace)})
            denied = [block for item in messages for block in item.get("content", [])
                      if isinstance(block, dict) and block.get("type") == "tool_result" and block.get("is_error")] if claude else [
                          item for item in messages if item.get("type") == "function_call_output"
                          and item.get("output") == "unsupported call: exec_command"]
            if step != 2 or not denied or (proof.workspace / "proof.txt").exists():
                raise FixtureError("unexpected outcome from the unavailable tool")

        if phase == "resume" or phase.startswith("restricted") or (phase == "work" and step == 2):
            result = proof.result(phase)
            if claude:
                tool = next((tool for tool in request.get("tools", []) if tool["name"] == "StructuredOutput"), None)
                if not tool or tool.get("input_schema") != proof.schema:
                    raise FixtureError("Claude did not forward the Result tool schema")
                return self.messages(request, "StructuredOutput", result)
            format_ = request.get("text", {}).get("format", {})
            if format_.get("type") != "json_schema" or format_.get("strict") is not True or format_.get("schema") != proof.schema:
                raise FixtureError("App Server did not forward the strict Result schema")
            return self.responses(request, text=json.dumps(result))

        if phase == "work":
            command = f"printf '%s\\n' {shlex.quote(proof.nonce)} > proof.txt && printf ANTS_TOOL_RAN"
        else:
            code = ('import subprocess; from pathlib import Path; '
                    'child = subprocess.Popen(["sleep", "120"]); '
                    'Path("sleep.pid").write_text(str(child.pid)); child.wait()')
            command = "exec python3 -c " + shlex.quote(code)
        if claude:
            if not any(tool["name"] == "Bash" for tool in request["tools"]):
                raise FixtureError("Claude did not expose its Bash tool")
            return self.messages(request, "Bash", {"command": command, "description": "Run offline fixture tool"})
        tools = {tool.get("name") for tool in request["tools"]}
        if "exec_command" not in tools:
            raise FixtureError("App Server did not expose its exec_command tool")
        return self.responses(request, "exec_command", {
            "cmd": command, "workdir": str(proof.workspace), "yield_time_ms": 10000,
        })

    def messages(self, request, tool, arguments):
        usage = {"input_tokens": 25, "output_tokens": 1}
        block = {"type": "tool_use", "id": f"toolu_{self.phase}_{self.calls}", "name": tool, "input": {}}
        delta = {"type": "input_json_delta", "partial_json": json.dumps(arguments)}
        return [
            {"type": "message_start", "message": {
                "type": "message", "id": f"msg_{self.phase}_{self.calls}", "role": "assistant",
                "model": request["model"], "content": [], "stop_reason": None, "usage": usage,
            }},
            {"type": "content_block_start", "index": 0, "content_block": block},
            {"type": "content_block_delta", "index": 0, "delta": delta},
            {"type": "content_block_stop", "index": 0},
            {"type": "message_delta", "delta": {"stop_reason": "tool_use",
                                               "stop_sequence": None}, "usage": {"output_tokens": 15}},
            {"type": "message_stop"},
        ]

    def responses(self, request, tool=None, arguments=None, text=None):
        suffix = f"{self.phase}_{self.calls}"
        if tool:
            item = {"type": "function_call", "id": f"fc_{suffix}", "call_id": f"call_{suffix}",
                    "name": tool, "arguments": json.dumps(arguments)}
            extra = []
        else:
            part = {"type": "output_text", "text": text, "annotations": []}
            item = {"type": "message", "id": f"msg_{suffix}", "role": "assistant", "content": [part]}
            extra = [{"type": "response.output_text.delta", "item_id": item["id"],
                      "content_index": 0, "output_index": 0, "delta": text}]
        response = {"id": f"resp_{suffix}", "object": "response", "model": request["model"],
                    "status": "completed", "output": [item],
                    "usage": {"input_tokens": 25, "output_tokens": 15, "total_tokens": 40}}
        return [
            {"type": "response.created", "response": {**response, "status": "in_progress", "output": []}},
            {"type": "response.output_item.added", "output_index": 0,
             "item": {**item, **({"content": []} if not tool else {"arguments": ""}), "status": "in_progress"}},
            *extra,
            {"type": "response.output_item.done", "output_index": 0, "item": {**item, "status": "completed"}},
            {"type": "response.completed", "response": response},
        ]
