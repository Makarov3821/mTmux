"""Loopback-only synthetic model for the Orca Mobile chat probes."""
import json
import re
import shlex
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Model(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        try:
            self.respond()
        except (BrokenPipeError, ConnectionResetError):
            pass  # Cancelling an active turn closes its model connection.

    def respond(self):
        if self.path == "/v1/chat/completions":
            request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            latest = request["messages"][-1]
            reply = {"role": "assistant", "content": "P3_MODEL_OK"}
            finish = "stop"
            if latest["role"] == "user" and "P3_APPROVAL" in str(latest["content"]):
                arguments = json.dumps(dict(command="printf P3_FIXTURE", description="Fixture approval"))
                tool = dict(index=0, id="call_" + uuid.uuid4().hex, type="function",
                            function=dict(name="bash", arguments=arguments))
                reply = {"role": "assistant", "tool_calls": [tool]}
                finish = "tool_calls"
            if latest["role"] == "user" and "P3_WAIT" in str(latest["content"]):
                time.sleep(8)
            for delta, reason in [(reply, None), ({}, finish)]:
                chunk = dict(id="p3", object="chat.completion.chunk", created=int(time.time()), model="fixture",
                             choices=[dict(index=0, delta=delta, finish_reason=reason)])
                self.wfile.write(f"data: {json.dumps(chunk)}\n\n".encode())
            self.wfile.write(b"data: [DONE]\n\n")
            return
        if self.path != "/v1/responses":
            return self.send_error(404)
        raw = self.rfile.read(int(self.headers["Content-Length"]))
        data = json.loads(raw)

        inputs = data.get("input", [])
        modes = re.findall(r'P3_[A-Z]+', json.dumps(inputs[-1:]))
        mode = modes[-1] if modes else ""

        if mode == "P3_WAIT":
            time.sleep(8)
        marker = "P3_MODEL_OK"
        identifier = uuid.uuid4().hex
        message = dict(id="msg_" + identifier, type="message", role="assistant", status="completed",
                       content=[dict(type="output_text", text=marker, annotations=[])])
        if mode == "P3_QUESTION":
            name = "request_user_input"
            args = dict(questions=[dict(id="color", header="Color", question="Choose a color",
                                        options=[dict(label="Blue", description="Use blue"),
                                                 dict(label="Red", description="Use red")])])
            message = dict(id="fc_" + identifier, type="function_call", call_id="call_" + identifier,
                           name=name, arguments=json.dumps(args), status="completed")
        elif mode == "P3_APPROVAL":
            # Exercise the approval card with a fixed no-op in this disposable workspace.
            args = dict(cmd="printf P3_FIXTURE", sandbox_permissions="require_escalated",
                        justification="Run the isolated printf approval fixture?")
            message = dict(id="fc_" + identifier, type="function_call", call_id="call_" + identifier,
                           name="exec_command", arguments=json.dumps(args), status="completed")
        response = dict(id="resp_" + identifier, object="response", status="in_progress", output=[])
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()

        def event(kind, **data):
            payload = json.dumps(dict(type=kind, **data))
            self.wfile.write(f"event: {kind}\ndata: {payload}\n\n".encode())
            self.wfile.flush()

        event("response.created", response=response)
        if message["type"] == "message":
            event("response.output_item.added", output_index=0, item={**message, "content": [], "status": "in_progress"})
            event("response.output_text.delta", output_index=0, item_id=message["id"], content_index=0, delta=marker)
        else:
            event("response.output_item.added", output_index=0, item={**message, "arguments": "", "status": "in_progress"})
        event("response.output_item.done", output_index=0, item=message)
        event("response.completed", response={**response, "output": [message], "status": "completed"})


def install(home, env, codex, opencode):
    server = ThreadingHTTPServer(("127.0.0.1", 0), Model)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    bindir = home / ".local/bin"
    bindir.mkdir(parents=True)
    url = f"http://127.0.0.1:{server.server_port}/v1"
    flags = ["model_provider=\"fixture\"", "model_providers.fixture.name=\"fixture\"",
             f'model_providers.fixture.base_url="{url}"', 'model_providers.fixture.wire_api="responses"',
             'model="gpt-5.4"', "check_for_update_on_startup=false", "features.default_mode_request_user_input=true",
             "features.enable_request_compression=false"]
    args = " ".join("-c " + shlex.quote(flag) for flag in flags)
    executable = bindir / "codex"
    executable.write_text(f'#!/bin/sh\nexec {shlex.quote(str(codex.resolve(strict=True)))} {args} "$@"\n')
    executable.chmod(0o700)
    env.update(PATH=f"{bindir}:/usr/bin:/bin", OPENAI_BASE_URL=url)
    if opencode:
        (bindir / "opencode").symlink_to(opencode.resolve(strict=True))
        provider = {"npm": "@ai-sdk/openai-compatible", "name": "Fixture",
                    "options": {"baseURL": url, "apiKey": "fixture"}, "models": {"fixture": {"name": "Fixture"}}}
        config = {"model": "fixture/fixture", "enabled_providers": ["fixture"], "provider": {"fixture": provider},
                  "permission": {"bash": "ask"}}
        env.update(OPENCODE_CONFIG_CONTENT=json.dumps(config), OPENCODE_DISABLE_AUTOUPDATE="true",
                   OPENCODE_DISABLE_MODELS_FETCH="true", OPENCODE_DISABLE_DEFAULT_PLUGINS="true")
        folder = home / ".config/opencode"
        folder.mkdir(parents=True)
        (folder / "opencode.json").write_text(json.dumps(config))
    return server
