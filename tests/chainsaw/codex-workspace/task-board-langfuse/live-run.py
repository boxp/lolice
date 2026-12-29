import datetime, json, pathlib, sys
now = datetime.datetime.now(datetime.timezone.utc)
def iso(seconds): return (now + datetime.timedelta(seconds=seconds)).isoformat().replace("+00:00", "Z")
runs = pathlib.Path("/home/.codex-task-board/runs/BOXP-429")
projects = pathlib.Path("/home/.claude/projects")
if sys.argv[1] == "start":
    run = (now + datetime.timedelta(seconds=3)).strftime("%Y%m%dT%H%M%SZ") + "-live"
    (runs / run).mkdir(parents=True)
    (runs / run / "prompt.md").write_text("synthetic running request")
    (runs / run / "summary.edn").write_text('{:status :running :agent "claude" :updated-at "' + iso(0) + '"}')
    # Older than the five seconds the exporter leaves to the next pass.
    lines = [{"type": "assistant", "timestamp": iso(-20), "message": {"id": "m1", "model": "synthetic", "role": "assistant",
              "content": [{"type": "tool_use", "id": "t1", "name": "Bash", "input": {"command": "echo livecommandmarker"}}]}}]
else:
    run = next(runs.iterdir()).name
    lines = [{"type": "user", "timestamp": iso(-10), "message": {"role": "user", "content": [
              {"type": "tool_result", "tool_use_id": "t1", "content": "liveresultmarker\nplain one\nplain two\npassword=syntheticpassword428"}]}}]
project = projects / ("-home-boxp--codex-task-board-workspaces-BOXP-429-" + run)
project.mkdir(parents=True, exist_ok=True)
with open(project / "session.jsonl", "a") as f:
    f.writelines(json.dumps(x) + "\n" for x in lines)
if sys.argv[1] == "finish":
    (runs / run / "last-message.md").write_text("synthetic completion")
    (runs / run / "summary.edn").write_text('{:status :succeeded :agent "claude" :finished-at "' + iso(-120) + '"}')
