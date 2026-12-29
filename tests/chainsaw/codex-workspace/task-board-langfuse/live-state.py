# The tool of the running run: sent first as running, and at the end as completed under the same id and start time.
import json, sys
def meta(span, key): return next((a["value"].get("stringValue") for a in span["attributes"] if a["key"] == key), None)
spans = [s for line in open("/tmp/requests.jsonl") for r in json.loads(json.loads(line)["body"])["resourceSpans"]
         for s in r["scopeSpans"][0]["spans"] if meta(s, "langfuse.session.id") == "BOXP-429"]
tools = [s for s in spans if s["name"] == "tool:Bash"]
states = [meta(s, "langfuse.observation.metadata.state") for s in tools]
roots = [meta(s, "langfuse.observation.metadata.run_state") for s in spans if s["name"] == "task-board-run BOXP-429"]
assert "livecommandmarker" in json.dumps(tools)
assert len({(s["spanId"], s["startTimeUnixNano"]) for s in tools}) == 1
if sys.argv[1] == "running":
    assert set(states) == {"running"} and set(roots) == {"working"}
else:
    assert states[0] == "running" and states[-1] == "completed" and roots[-1] == "finished"
    assert "liveresultmarker" in json.dumps(tools[-1])
