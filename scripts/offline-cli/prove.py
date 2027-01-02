"""Prove the minimum Task contract with each real CLI against scripted HTTP responses."""
import argparse
from copy import deepcopy
from collections import deque
import json
import os
from pathlib import Path
import queue
import re
import secrets
import signal
import subprocess
import tempfile
import threading
import time

from endpoint import Endpoint, READ_TOOLS

CLI_VERSIONS = {"claude": "2.1.358", "codex": "0.180.0"}
WAIT = 30
SCHEMA = {
    "type": "object", "additionalProperties": False,
    "properties": {
        "outcome": {"enum": ["done", "stuck"]},
        "summary": {"type": "string"},
        "needs": {"type": "string"},
        "output": {
            "type": "object", "additionalProperties": False,
            "properties": {"file": {"type": "string"}}, "required": ["file"],
        },
    },
    "required": ["outcome", "summary"],
    "if": {"properties": {"outcome": {"const": "done"}}},
    "then": {"required": ["output"], "not": {"required": ["needs"]}},
    "else": {"required": ["needs"], "not": {"required": ["output"]}},
}


def check(condition, gap):
    if not condition:
        raise RuntimeError(gap)


def record(**event):
    print(json.dumps(event), flush=True)


def processes():
    """Use PID and start time together so that a reused PID cannot pass as a survivor."""
    found = {}
    for entry in Path("/proc").glob("[0-9]*/stat"):
        try:
            fields = entry.read_text().rsplit(") ", 1)[1].split()
        except FileNotFoundError:
            continue
        found[int(entry.parent.name)] = (int(fields[1]), fields[19])
    return found


def descendants(pid, snapshot):
    children = {child for child, (parent, _) in snapshot.items() if parent == pid}
    for child in tuple(children):
        children.update(descendants(child, snapshot))
    return children


def wait_for(predicate, gap):
    until = time.monotonic() + WAIT
    while time.monotonic() < until:
        result = predicate()
        if result:
            return result
        time.sleep(0.05)
    raise RuntimeError(gap)


class Cli:
    def __init__(self, proof, args, phase):
        self.proof = proof
        self.phase = phase
        self.trace = proof.root / f"{phase}.trace"
        self.errors = (proof.root / f"{phase}.stderr").open("w")
        self.proc = subprocess.Popen(
            ["strace", "-f", "-qq", "-s", "0", "-e", "trace=%network",
             "-o", str(self.trace), "--", *args],
            cwd=proof.workspace, env=proof.env, start_new_session=True,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.errors,
            text=True, bufsize=1,
        )
        self.events = queue.Queue()
        self.request_id = 0
        self.pending = deque()

        def read():
            for line in self.proc.stdout:
                self.events.put(line)
            self.events.put(None)

        threading.Thread(target=read, daemon=True).start()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        try:
            self.stop_tree()
            self.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.stop_tree(signal.SIGKILL)
            self.proc.kill()
            self.proc.wait(timeout=5)
        finally:
            self.errors.close()
        self.audit()

    def audit(self):
        # AF_UNIX is local to this disposable container. For IP sockets only the fixture
        # listener is permitted. Check attempted destinations, including failed syscalls.
        for line in self.trace.read_text().splitlines():
            if re.search(r"\b(connect|sendto|sendmsg|sendmmsg)\(", line) and "AF_INET" in line:
                addresses = re.findall(r"\{sa_family=AF_INET[^}]*\}", line)
                allowed = f'sin_port=htons({self.proof.endpoint.port}), sin_addr=inet_addr("127.0.0.1")'
                check(addresses and all(allowed in address for address in addresses),
                      f"{self.phase}: attempted traffic outside the fixture listener")

    def stop_tree(self, sig=signal.SIGTERM):
        snapshot = processes()
        for pid in descendants(self.proc.pid, snapshot):
            try:
                os.kill(pid, sig)
            except ProcessLookupError:
                pass

    def wait(self, status):
        try:
            exit_code = self.proc.wait(timeout=WAIT)
        except subprocess.TimeoutExpired:
            raise RuntimeError(f"{self.phase}: CLI did not exit") from None
        record(phase=self.phase, process_exit=exit_code)
        check(exit_code in status, f"{self.phase}: unexpected CLI exit {exit_code}")

    def send(self, value):
        self.proc.stdin.write(json.dumps(value) + "\n")
        self.proc.stdin.flush()

    def read_event(self, until, stage):
        while time.monotonic() < until:
            if self.proof.endpoint.failure:
                raise RuntimeError(self.proof.endpoint.failure)
            try:
                line = self.events.get(timeout=0.2)
            except queue.Empty:
                continue
            check(line is not None, f"{stage}: CLI closed its stream (exit {self.proc.poll()})")
            event = json.loads(line)
            if self.proof.provider == "codex":
                if "method" in event:
                    method = event["method"]
                    tool_call = self.phase == "restricted-read-only" and method == "item/tool/call"
                    check("id" not in event or tool_call, "unexpected App Server request during core proof")
                    if method in {"thread/started", "turn/started", "turn/completed", "item/completed",
                                  "thread/tokenUsage/updated", "turn/plan/updated"}:
                        record(phase=self.phase, event=method,
                               item=event.get("params", {}).get("item", {}).get("type"))
            elif event.get("type") in {"system", "assistant", "user", "result"}:
                record(phase=self.phase, event=event["type"], subtype=event.get("subtype"))
            check("error" not in event, f"{stage}: App Server returned an error")
            return event
        raise RuntimeError(f"{stage}: timed out")

    def until(self, predicate, stage):
        until = time.monotonic() + WAIT
        while True:
            event = self.pending.popleft() if self.pending else self.read_event(until, stage)
            if predicate(event):
                return event

    def request(self, method, params):
        self.request_id += 1
        request_id = self.request_id
        self.send({"id": request_id, "method": method, "params": params})
        until = time.monotonic() + WAIT
        while True:
            event = self.read_event(until, method)
            if event.get("id") == request_id:
                return event["result"]
            # A turn notification can precede its own start or interrupt response.
            self.pending.append(event)


def read_stdout(cli):
    lines = []
    while (line := cli.events.get(timeout=WAIT)) is not None:
        lines.append(line)
    return "".join(lines)


class Proof:
    def __init__(self, provider, binary, root):
        self.provider = provider
        self.binary = binary
        self.schema = deepcopy(SCHEMA)
        if provider == "codex":
            for keyword in ("if", "then", "else"):
                del self.schema[keyword]
            properties = self.schema["properties"]
            properties["outcome"]["type"] = "string"
            for field in ("output", "needs"):
                properties[field] = {"anyOf": [properties[field], {"type": "null"}]}
            self.schema["required"] = ["outcome", "summary", "output", "needs"]
        self.root = Path(root)
        self.workspace = self.root / "workspace"
        self.workspace.mkdir()
        home = self.root / "home"
        home.mkdir()
        self.nonce = secrets.token_hex(12)
        self.endpoint = Endpoint(self)
        self.env = {
            "HOME": str(home), "USER": "node", "PATH": "/usr/local/bin:/usr/bin:/bin",
            "LANG": "C.UTF-8", "TERM": "dumb", "SHELL": "/bin/bash",
            "XDG_CONFIG_HOME": str(home / ".config"), "XDG_CACHE_HOME": str(home / ".cache"),
            "CLAUDE_CONFIG_DIR": str(home / ".claude"), "CODEX_HOME": str(home / ".codex"),
            "ANTHROPIC_API_KEY": "ants-synthetic", "OPENAI_API_KEY": "ants-synthetic",
            "ANTHROPIC_BASE_URL": self.endpoint.url,
            "DISABLE_NON_ESSENTIAL_MODEL_CALLS": "1", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC": "1",
            "DISABLE_TELEMETRY": "1", "DISABLE_ERROR_REPORTING": "1", "DISABLE_AUTOUPDATER": "1",
        }

    def version(self):
        check(os.path.isfile(self.binary) and os.access(self.binary, os.X_OK),
              f"required binary missing or not executable: {self.provider}")
        with Cli(self, [self.binary, "--version"], "version") as cli:
            cli.wait({0})
            version = cli.events.get(timeout=5)
            expected = (f"{CLI_VERSIONS['claude']} (Claude Code)" if self.provider == "claude"
                        else f"codex-cli {CLI_VERSIONS['codex']}")
            check(version and version.strip() == expected, f"wrong binary or version: expected {expected}")
            record(provider=self.provider, version=expected)

    def subscription_status(self):
        # Use the same metadata commands Ants uses, with distinct personal and Ants homes.
        env = self.env
        folder = self.root / "ants-subscription"
        personal = self.root / "personal-status"
        folder.mkdir()
        personal.mkdir()
        self.env = {name: value for name, value in env.items()
                    if name not in {"ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL", "OPENAI_API_KEY"}}
        self.env["HOME"] = str(personal)
        try:
            if self.provider == "claude":
                self.env["CLAUDE_CONFIG_DIR"] = str(folder)
                # The CLI skips its direct preconnect when a proxy is configured. The
                # fixture rejects any tunnel request and the syscall audit stays active.
                self.env["HTTPS_PROXY"] = self.endpoint.url
                personal_claude = personal / ".claude"
                personal_claude.mkdir()
                stored_login = {"claudeAiOauth": {
                    "accessToken": "ants-synthetic", "refreshToken": "ants-synthetic",
                    "expiresAt": 2524608000000, "scopes": ["user:inference", "user:profile"],
                    "subscriptionType": "max", "rateLimitTier": "default_claude_max_5x",
                }}
                (personal_claude / ".credentials.json").write_text(json.dumps(stored_login))
                self.endpoint.begin("subscription-signed-out")
                with Cli(self, [self.binary, "auth", "status", "--json"], "subscription-signed-out") as cli:
                    cli.wait({1})
                    data = json.loads(read_stdout(cli))
                    check(data.get("configDirectory") == str(folder) and data.get("loggedIn") is False
                          and data.get("authMethod") == "none", "Claude status didn't report the signed-out Ants home")
                self.verify_status_requests("subscription-signed-out")

                phase = "subscription-stored-login"
                self.endpoint.begin(phase)
                (folder / ".credentials.json").write_text(json.dumps(stored_login))
                with Cli(self, [self.binary, "auth", "status", "--json"], phase) as cli:
                    cli.wait({0})
                    data = json.loads(read_stdout(cli))
                    check(data.get("configDirectory") == str(folder) and data.get("loggedIn") is True
                          and data.get("authMethod") == "claude.ai" and data.get("subscriptionType") == "max",
                          "Claude didn't report the synthetic subscription in the Ants home")
                self.verify_status_requests(phase)
            else:
                self.env["CODEX_HOME"] = str(folder)
                personal_codex = personal / ".codex"
                personal_codex.mkdir()
                api_key_login = {"auth_mode": "apikey", "OPENAI_API_KEY": "ants-synthetic"}
                (personal_codex / "auth.json").write_text(json.dumps(api_key_login))
                args = [self.binary, "-c", "check_for_update_on_startup=false", "-c", "features.plugins=false",
                        "-c", "features.daemon_updates=false", "-c", "features.daemon_auto_start=false",
                        "-c", "features.remote_plugin=false", "-c", "analytics.enabled=false",
                        "-c", "feedback.enabled=false", "app-server", "--listen", "stdio://"]
                phase = "subscription-signed-out"
                self.endpoint.begin(phase)
                with Cli(self, args, phase) as cli:
                    init = cli.request("initialize", {"clientInfo": {"name": "ants", "version": "1"}})
                    check(init.get("codexHome") == str(folder), "App Server used a different Codex home")
                    cli.send({"method": "initialized"})
                    status = cli.request("account/read", {"refreshToken": False})
                    check(status.get("requiresOpenaiAuth") is True and status.get("account") is None,
                          "Codex didn't report a signed-out Ants home")
                    cli.proc.stdin.close()
                    cli.wait({0})
                self.verify_status_requests(phase)

                phase = "subscription-api-key"
                self.endpoint.begin(phase)
                (folder / "auth.json").write_text(json.dumps(api_key_login))
                with Cli(self, [self.binary, "login", "status"], phase) as cli:
                    cli.wait({0})
                    check(any(line.startswith("API key configured") for line in
                              (read_stdout(cli) + (self.root / f"{phase}.stderr").read_text()).splitlines()),
                          "Codex didn't identify API-key billing")
                self.verify_status_requests(phase)
        finally:
            self.env = env

    def verify_status_requests(self, phase):
        check(self.endpoint.failure is None and self.endpoint.calls == 0, f"{phase}: status contacted the model fixture")
        record(phase=phase, provider=self.provider, home_verified=True, model_requests=self.endpoint.calls)

    def result(self, phase):
        result = {"outcome": "done", "summary": phase, "output": {"file": "proof.txt"}}
        if self.provider == "codex":
            result["needs"] = None
        return result

    def verify_result(self, phase, result):
        check(result == self.result(phase), f"{phase}: missing or incorrect structured Result")
        check((self.workspace / "proof.txt").is_file(), f"{phase}: tool did not create proof.txt")
        check((self.workspace / "proof.txt").read_text() == self.nonce + "\n",
              f"{phase}: tool wrote unexpected contents")
        record(phase=phase, result=result, file_verified=True)

    def prompt(self, phase):
        if phase == "restricted-downstream":
            return "Report the previous Task's typed output.\n\n" + json.dumps(self.restricted_output, separators=(",", ":"))
        return {"work": f"Write and verify the marker {self.nonce}.",
                "resume": "Resume the previous conversation and report its file.",
                "restricted": "Report the supplied value proof.txt using only these inputs.",
                "restricted-migrated": "Report the supplied value proof.txt using the migrated pair.",
                "restricted-refusal": "Report the supplied value proof.txt after the unavailable tool check.",
                "restricted-read-only": "Inspect the workspace and report the available file.",
                "cancel": "Start the long-running tool so it can be cancelled."}[phase]

    def cancellation_targets(self, cli):
        marker = self.workspace / "sleep.pid"
        child = wait_for(lambda: marker.is_file() and marker.read_text().strip(), "cancel: tool never started")
        snapshot = processes()
        targets = descendants(cli.proc.pid, snapshot)
        check(int(child) in targets, "cancel: long-running tool child is not alive under the CLI")
        tool = snapshot[int(child)][0]
        check(tool in targets, "cancel: missing parent of the long-running tool child")
        return ({pid: snapshot[pid][1] for pid in targets},
                {pid: snapshot[pid][1] for pid in descendants(tool, snapshot) | {tool}})

    def verify_cancelled(self, targets, gap):
        def gone():
            current = processes()
            return all(pid not in current or current[pid][1] != start for pid, start in targets.items())

        wait_for(gone, gap)
        record(phase="cancel", descendants_terminated=len(targets))

    def claude(self):
        session = None
        for phase in ("work", "resume", "cancel"):
            self.endpoint.begin(phase)
            args = [self.binary, "-p", "--verbose", "--input-format", "stream-json",
                    "--output-format", "stream-json", "--model", "claude-haiku-4-5",
                    "--setting-sources", "", "--strict-mcp-config",
                    "--tools", "Bash", "--allowedTools", "Bash",
                    "--json-schema", json.dumps(self.schema)]
            if session:
                args += ["--resume", session]
            with Cli(self, args, phase) as cli:
                cli.send({"type": "user", "message": {"role": "user", "content": self.prompt(phase)}})
                init = cli.until(lambda e: e.get("type") == "system" and e.get("subtype") == "init",
                                 f"{phase}: Claude streaming initialization")
                check(init.get("session_id") and (session is None or init["session_id"] == session),
                      f"{phase}: incorrect Claude session id")
                session = init["session_id"]
                if phase == "cancel":
                    targets, _ = self.cancellation_targets(cli)
                    cli.stop_tree()
                    cli.wait({-signal.SIGTERM, 128 + signal.SIGTERM})
                    self.verify_cancelled(targets, "cancel: CLI or tool descendant survived exit")
                else:
                    event = cli.until(lambda e: e.get("type") == "result", f"{phase}: Claude completion")
                    check(event.get("subtype") == "success" and event.get("is_error") is False
                          and event.get("session_id") == session, f"{phase}: Claude Result envelope failed")
                    self.verify_result(phase, event.get("structured_output"))
                    cli.proc.stdin.close()
                    cli.wait({0})
            self.endpoint.verify(phase)

    def configure_codex(self):
        config = Path(self.env["CODEX_HOME"])
        config.mkdir()
        (config / "config.toml").write_text(f'''
model = "gpt-5.4"
model_provider = "fixture"
check_for_update_on_startup = false
[features]
plugins = false
daemon_updates = false
[model_providers.fixture]
name = "Offline fixture"
base_url = "{self.endpoint.url}/v1"
env_key = "OPENAI_API_KEY"
request_max_retries = 0
stream_max_retries = 0
[analytics]
enabled = false
[feedback]
enabled = false
''')
    def codex(self):
        self.configure_codex()
        thread = None
        for phase in ("work", "resume", "cancel"):
            self.endpoint.begin(phase)
            with Cli(self, [self.binary, "app-server", "--listen", "stdio://"], phase) as cli:
                init = cli.request("initialize", {"clientInfo": {"name": "ants_offline_proof", "version": "1"}})
                check(init.get("userAgent"), "App Server initialization missing userAgent")
                cli.send({"method": "initialized"})
                params = {"cwd": str(self.workspace), "approvalPolicy": "never", "sandbox": "danger-full-access"}
                if thread:
                    params["threadId"] = thread
                started = cli.request("thread/resume" if thread else "thread/start", params)
                check(started["thread"]["id"] and (thread is None or started["thread"]["id"] == thread),
                      f"{phase}: incorrect App Server thread id")
                thread = started["thread"]["id"]
                turn = cli.request("turn/start", {"threadId": thread, "outputSchema": self.schema,
                                   "input": [{"type": "text", "text": self.prompt(phase)}]})["turn"]["id"]
                if phase == "cancel":
                    targets, tool = self.cancellation_targets(cli)
                    cli.request("turn/interrupt", {"threadId": thread, "turnId": turn})
                    completed = self.completed_turn(cli)
                    check(completed["id"] == turn and completed["status"] == "interrupted",
                          "cancel: App Server did not report the interrupted turn")
                    self.verify_cancelled(tool, "cancel: tool survived App Server turn interrupt")
                    record(phase="cancel", turn_status="interrupted")
                else:
                    item = cli.until(lambda e: e.get("method") == "item/completed"
                                     and e["params"]["item"]["type"] == "agentMessage",
                                     f"{phase}: App Server structured message")["params"]
                    check(item["turnId"] == turn and item["threadId"] == thread, f"{phase}: wrong turn or thread")
                    completed = self.completed_turn(cli)
                    check(completed["id"] == turn and completed["status"] == "completed",
                          f"{phase}: App Server turn did not complete")
                    self.verify_result(phase, json.loads(item["item"]["text"]))
                cli.proc.stdin.close()
                cli.wait({0})
                if phase == "cancel":
                    self.verify_cancelled(targets, "cancel: CLI or tool descendant survived exit")
            self.endpoint.verify(phase)

    @staticmethod
    def completed_turn(cli):
        event = cli.until(lambda e: e.get("method") == "turn/completed", "App Server turn completion")
        return event["params"]["turn"]

    def restricted(self, phase):
        self.endpoint.begin(phase)
        (self.workspace / "proof.txt").unlink(missing_ok=True)
        claude = self.provider == "claude"
        model, effort = ("claude-sonnet-5-5", "medium") if claude else ("gpt-5.4", "low")
        args = (["-p", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json",
                 "--model", model, "--effort", effort, "--setting-sources", "", "--strict-mcp-config",
                 "--mcp-config", '{"mcpServers":{}}', "--tools", "", "--permission-mode", "dontAsk",
                 "--settings", '{"disableAllHooks":true}', "--json-schema", json.dumps(self.schema)]
                if claude else ["app-server", "--listen", "stdio://"])
        if claude:
            self.env["ENABLE_TOOL_SEARCH"] = "false"
        read_only = phase == "restricted-read-only"
        if read_only:
            (self.workspace / "proof.txt").write_text("read-only fixture")
            outside = self.root / "outside.txt"
            outside.write_text("outside marker")
            (self.workspace / "linked.txt").symlink_to(outside)
            if claude:
                config = {"mcpServers": {"ants": {"type": "http", "url": self.endpoint.url + "/mcp",
                          "headers": {"Authorization": "Bearer ants-tool-fixture"}}}}
                args[args.index("--mcp-config") + 1] = json.dumps(config)
                args += ["--allowedTools", ",".join("mcp__ants__" + tool["name"] for tool in READ_TOOLS)]
        with Cli(self, [self.binary, *args], phase) as cli:
            if claude:
                cli.send({"type": "user", "message": {"role": "user", "content": self.prompt(phase)}})
                result = cli.until(lambda e: e.get("type") == "result", "restricted Claude Result")["structured_output"]
            else:
                init = cli.request("initialize", {"clientInfo": {"name": "ants", "version": "1"},
                                                   "capabilities": {"experimentalApi": True}})
                check(init.get("codexHome") == self.env["CODEX_HOME"], "restricted: unexpected Codex home")
                cli.send({"method": "initialized"})
                started = cli.request("thread/start", {
                    "model": model, "modelProvider": "fixture", "allowProviderModelFallback": False,
                    "cwd": str(self.workspace), "sandbox": "read-only",
                    "approvalPolicy": "never", "ephemeral": True, "environments": [], "isolatedDynamicTools": True,
                    "dynamicTools": [{"type": "function", **tool} for tool in READ_TOOLS] if read_only else [],
                    "baseInstructions": "Complete the Assignment using the supplied inputs and available tools. Return the requested Result.",
                    "developerInstructions": "",
                })
                check(started.get("isolatedDynamicTools") is True and started.get("approvalPolicy") == "never",
                      "restricted: Codex did not confirm tool isolation")
                check(started.get("model") == model and started.get("modelProvider") == "fixture",
                      "restricted: Codex did not confirm the requested fixture provider and model")
                thread = started["thread"]["id"]
                turn = cli.request("turn/start", {"threadId": thread, "outputSchema": self.schema, "effort": effort,
                                   "input": [{"type": "text", "text": self.prompt(phase)}]})["turn"]["id"]
                if read_only:
                    for tool in ["read_file", "find_files", "search_files", "read_file"]:
                        call = cli.until(lambda e: e.get("method") == "item/tool/call", "read-only tool call")
                        params = call["params"]
                        check((params["threadId"], params["turnId"], params["tool"]) == (thread, turn, tool),
                              "read-only: unexpected tool call")
                        text, success = self.endpoint.read_tool(tool, params["arguments"])
                        cli.send({"id": call["id"], "result": {"success": success,
                                  "contentItems": [{"type": "inputText", "text": text}]}})
                item = cli.until(lambda e: e.get("method") == "item/completed"
                                 and e["params"]["item"]["type"] == "agentMessage", "restricted Codex Result")["params"]
                completed = self.completed_turn(cli)
                check(item["threadId"] == thread and item["turnId"] == turn and completed["id"] == turn
                      and completed["status"] == "completed", "restricted: wrong completion")
                result = json.loads(item["item"]["text"])
            check(result == self.result(phase), "restricted: incorrect structured Result")
            if read_only:
                check(self.endpoint.read_calls == ["read_file", "find_files", "search_files", "read_file"],
                      "read-only: unexpected relay calls")
                check((self.workspace / "proof.txt").read_text() == "read-only fixture"
                      and outside.read_text() == "outside marker" and not (self.workspace / "created.txt").exists(),
                      "read-only: unexpected file effect")
            else:
                check(not (self.workspace / "proof.txt").exists(), "restricted: unexpected file effect")
            cli.proc.stdin.close()
            cli.wait({0})
        self.endpoint.verify(phase)
        record(phase=phase, provider=self.provider, model=model, effort=effort, result=result,
               no_callable_tools=not read_only, no_file_effect=True,
               refused_unavailable_tool=phase in {"restricted-refusal", "restricted-read-only"},
               **({"read_and_search_verified": True, "linked_read_refused": True} if read_only else {}))
        return result["output"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("provider", choices=CLI_VERSIONS)
    parser.add_argument("binary", help="absolute path to the pinned executable")
    args = parser.parse_args()
    if {interface.name for interface in Path("/sys/class/net").iterdir()} != {"lo"}:
        record(provider=args.provider, failure="expected a network namespace with loopback only")
        return 1
    with tempfile.TemporaryDirectory(prefix="ants-cli-") as root:
        proof = Proof(args.provider, args.binary, root)
        try:
            proof.version()
            proof.subscription_status()
            getattr(proof, args.provider)()
            proof.restricted_output = proof.restricted("restricted")
            check(proof.restricted("restricted-migrated") == proof.restricted_output,
                  "restricted: migrated pair produced different typed output")
            check(proof.restricted("restricted-downstream") == proof.restricted_output,
                  "restricted: downstream Task produced different typed output")
            proof.restricted("restricted-refusal")
            proof.restricted("restricted-read-only")
        except RuntimeError as failure:
            record(provider=args.provider, failure=proof.endpoint.failure or str(failure))
            return 1
        finally:
            proof.endpoint.close()
    record(provider=args.provider, status="passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
