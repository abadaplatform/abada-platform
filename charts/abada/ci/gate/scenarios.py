#!/usr/bin/env python3
"""Disruption scenarios of the Kubernetes gate (M7 C3), run by kind-c3.sh.

  pod-kill-engine   50 agent tasks in flight, one engine pod deleted
  pod-kill-worker   50 agent tasks in flight, the busiest agent worker pod deleted
  rolling-upgrade   a chart upgrade replaces every pod while work keeps arriving

People keep sending commands during each scenario. A scenario passes when every
instance completed, the model was called once per agent task, no work was leased
twice, no state transition is recorded twice and no command failed: a client
never retries here. Standard library only; needs kubectl and helm.
"""
import base64
import collections
import concurrent.futures
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid

HERE = pathlib.Path(__file__).resolve().parent
CHART = HERE.parent.parent
NS = os.environ.get("ABADA_NAMESPACE", "abada")
RELEASE = os.environ.get("ABADA_RELEASE", "abada")
BASE = os.environ.get("ABADA_BASE_URL", "http://abada.localhost").rstrip("/")
REPORT_DIR = pathlib.Path(os.environ.get("ABADA_GATE_REPORT_DIR", "kubernetes-gate-report"))
IN_FLIGHT = int(os.environ.get("ABADA_GATE_TASKS", "50"))
AGENT, APPROVAL = "k8s_gate_agent", "k8s_gate_approval"
# Every event of these two linear processes happens once per instance; only lease extensions repeat.
REPEATABLE = "'EXTERNAL_TASK_LOCK_EXTENDED'"


class GateFailure(Exception):
    pass


def log(message):
    print(f"{time.strftime('%H:%M:%S')} {message}", flush=True)


def run(*command, stdin=None):
    done = subprocess.run(command, input=stdin, capture_output=True, text=True)
    if done.returncode != 0:
        raise GateFailure(f"{' '.join(command[:6])} failed: {done.stderr.strip()[-600:]}")
    return done.stdout


def kubectl(*args, stdin=None):
    return run("kubectl", "-n", NS, *args, stdin=stdin)


def sql(query):
    """Rows of a query, as lists of strings."""
    out = kubectl("exec", "-i", "abada-dev-postgres-0", "--", "psql", "-U", "abada", "-d", "abada_engine",
                  "-v", "ON_ERROR_STOP=1", "-At", "-F", "\t", stdin=query)
    return [line.split("\t") for line in out.splitlines() if line]


class Api:
    """Calls the engine through the ingress as alice. Nothing is retried: a failed command is a finding."""

    def __init__(self):
        self.failures = []
        self.commands = 0
        self._token = None
        self._expires = 0
        self._lock = threading.Lock()

    def token(self):
        with self._lock:
            if time.time() >= self._expires:
                body = b"grant_type=password&client_id=abada-frontend&username=alice&password=alice"
                with urllib.request.urlopen(f"{BASE}/auth/realms/abada-dev/protocol/openid-connect/token",
                                            data=body, timeout=30) as response:
                    self._token = json.load(response)["access_token"]
                claims = self._token.split(".")[1]
                expiry = json.loads(base64.urlsafe_b64decode(claims + "=" * (-len(claims) % 4)))["exp"]
                self._expires = min(expiry - 30, time.time() + 60)
            return self._token

    def call(self, method, path, body=None, content_type="application/json"):
        data = json.dumps(body).encode() if isinstance(body, dict) else body
        request = urllib.request.Request(f"{BASE}/api{path}", data=data, method=method, headers={
            "Authorization": f"Bearer {self.token()}", "Content-Type": content_type,
            "Idempotency-Key": f"k8s-gate-{uuid.uuid4()}"})
        with self._lock:
            self.commands += 1
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                text = response.read()
                return json.loads(text) if text else None
        except (urllib.error.URLError, OSError, ValueError) as error:
            detail = error.read().decode(errors="replace")[:300] if isinstance(error, urllib.error.HTTPError) else ""
            finding = f"{time.strftime('%H:%M:%S')} {method} {path.split('?')[0]}: {error} {detail}".strip()
            with self._lock:
                self.failures.append(finding)
            raise GateFailure(finding) from error

    def deploy(self, name):
        boundary = uuid.uuid4().hex
        body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{name}\"\r\n"
                "Content-Type: application/yaml\r\n\r\n").encode() + (HERE / name).read_bytes() \
            + f"\r\n--{boundary}--\r\n".encode()
        return self.call("POST", "/v1/processes/deploy", body, f"multipart/form-data; boundary={boundary}")

    def start(self, process, variables):
        return self.call("POST", f"/v1/processes/start?processId={process}&username=alice",
                         variables)["processInstanceId"]


class People:
    """Starts, claims and completes human tasks, one after the other, until stopped."""

    def __init__(self, api):
        self.api = api
        self.instances = []
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, daemon=True)

    def _loop(self):
        while not self._stop.is_set():
            try:
                instance = self.api.start(APPROVAL, {"requestedBy": "gate"})
                self.instances.append(instance)
                tasks = self.api.call("GET", "/v1/tasks?status=AVAILABLE&size=100")
                task = next(t["id"] for t in tasks if t["processInstanceId"] == instance)
                self.api.call("POST", f"/v1/tasks/claim?taskId={task}")
                self.api.call("POST", f"/v1/tasks/complete?taskId={task}", {"approved": True})
            except GateFailure:
                pass  # recorded by the client; the scenario fails on it
            except StopIteration:
                self.api.failures.append(f"the task of instance {instance} is not in the task list")
            self._stop.wait(0.2)

    def __enter__(self):
        self._thread.start()
        return self

    def __exit__(self, *_):
        self._stop.set()
        self._thread.join(timeout=300)


def start_agents(api, prefix, count):
    with concurrent.futures.ThreadPoolExecutor(10) as pool:
        return list(pool.map(lambda n: api.start(AGENT, {"mode": "SLOW", "caseId": f"{prefix}-{n}"}), range(count)))


def ids(instances):
    return ",".join(f"'{uuid.UUID(instance)}'" for instance in instances)


def wait_until(what, seconds, check):
    deadline = time.time() + seconds
    while True:
        value = check()
        if value is True:
            return
        if time.time() > deadline:
            raise GateFailure(f"{what} not reached within {seconds} s (last: {value})")
        time.sleep(1)


def locked(instances):
    return int(sql(f"select count(*) from external_tasks where status = 'LOCKED' and worker_id is not null "
                   f"and lock_expiration_time > now() and process_instance_id in ({ids(instances)})")[0][0])


def wait_in_flight(instances):
    wait_until(f"{len(instances)} agent tasks in flight", 60,
               lambda: locked(instances) == len(instances) or f"{locked(instances)} in flight")


def wait_completed(instances, seconds):
    def check():
        states = sql(f"select status, count(*) from process_instances where id in ({ids(instances)}) group by 1")
        return states == [["COMPLETED", str(len(instances))]] or states
    wait_until(f"{len(instances)} instances completed", seconds, check)


def model_calls(prefix):
    pod = kubectl("get", "pods", "-l", "app=mock-llm", "-o", "jsonpath={.items[0].metadata.name}").strip()
    calls = json.loads(kubectl("exec", pod, "--", "wget", "-qO-", "http://127.0.0.1:8000/calls"))
    return collections.Counter(call["case"] for call in calls if call["case"].startswith(f"{prefix}-"))


def verify(prefix, agents, approvals, api):
    """Every way a disruption could show in the durable state, as a list of findings."""
    everyone = ids(agents + approvals)
    findings = [f"failed command: {failure}" for failure in api.failures]

    calls = model_calls(prefix)
    if len(calls) != len(agents):
        findings.append(f"{len(agents)} agent tasks but model calls for {len(calls)} cases")
    findings += [f"model called {count} times for {case}" for case, count in calls.items() if count != 1]

    for instance, activity, event, count in sql(
            f"select process_instance_id, coalesce(activity_id, ''), event_type, count(*) from activity_history "
            f"where process_instance_id in ({everyone}) and event_type not in ({REPEATABLE}) "
            f"group by 1, 2, 3 having count(*) > 1"):
        findings.append(f"transition recorded {count} times: {event} {activity} in {instance}")
    history = dict((event, int(count)) for event, count in sql(
        f"select event_type, count(*) from activity_history where process_instance_id in ({everyone}) group by 1"))
    expected = {"PROCESS_STARTED": len(agents) + len(approvals), "EXTERNAL_TASK_LOCKED": len(agents),
                "EXTERNAL_TASK_COMPLETED": len(agents), "TIMER_JOB_COMPLETED": len(agents),
                "TASK_COMPLETED": len(approvals)}
    findings += [f"{event}: {history.get(event, 0)} recorded, {count} expected"
                 for event, count in expected.items() if history.get(event, 0) != count]

    for instance, status, attempt in sql(
            f"select process_instance_id, status, attempt from external_tasks where process_instance_id in "
            f"({everyone}) and (status <> 'COMPLETED' or attempt <> 1)"):
        findings.append(f"agent task of {instance} is {status} on attempt {attempt}")
    for aggregate, event, count in sql(
            f"select aggregate_id, event_type, count(*) from outbox_events where aggregate_id in ({everyone}) "
            f"and event_type not in ({REPEATABLE}) "
            f"group by 1, 2, payload_json::json->>'activityId' having count(*) > 1"):
        findings.append(f"event {event} written {count} times for {aggregate}")
    leftovers = sql(f"select status, count(*) from jobs where process_instance_id in ({everyone}) "
                    f"and status in ('AVAILABLE', 'LEASED') group by 1")
    if leftovers:
        findings.append(f"jobs left over: {leftovers}")
    incidents = sql(f"select count(*) from incidents where process_instance_id in ({everyone})")[0][0]
    if incidents != "0":
        findings.append(f"{incidents} incidents opened")
    if len(findings) > 40:
        findings = findings[:40] + [f"and {len(findings) - 40} more"]
    return findings


def pods(component):
    """name -> uid of the component's pods, without those of the previous rollout that are still draining."""
    items = json.loads(kubectl("get", "pods", "-l", f"app.kubernetes.io/component={component}", "-o", "json"))["items"]
    return {item["metadata"]["name"]: item["metadata"]["uid"] for item in items
            if "deletionTimestamp" not in item["metadata"]}


def rollout(component):
    kubectl("rollout", "status", f"deployment/{RELEASE}-{component}", "--timeout=600s")


def pod_kill(component):
    def scenario(api, prefix):
        agents = start_agents(api, prefix, IN_FLIGHT)
        wait_in_flight(agents)
        if component == "agent-worker":
            holder = sql(f"select worker_id from external_tasks where process_instance_id in ({ids(agents)}) "
                         f"group by 1 order by count(*) desc limit 1")[0][0]
            pod = holder.removeprefix("abada-agent-worker-")
        else:
            pod = sorted(pods(component))[0]
        with People(api) as people:
            time.sleep(2)
            in_flight = locked(agents)
            if in_flight != IN_FLIGHT:
                raise GateFailure(f"only {in_flight} tasks in flight when the pod is deleted")
            log(f"deleting pod {pod} with {in_flight} agent tasks in flight")
            started = time.time()
            kubectl("delete", "pod", pod, "--wait=true", "--timeout=200s")
            stopped = round(time.time() - started, 1)
            wait_completed(agents, 180)
            finished = round(time.time() - started, 1)
            rollout(component)
        wait_completed(agents + people.instances, 60)
        return agents, people.instances, {"deletedPod": pod, "agentTasksInFlight": in_flight,
                                          "podStoppedAfterSeconds": stopped, "allCompletedAfterSeconds": finished}
    return scenario


def rolling_upgrade(api, prefix):
    components = ("engine", "agent-worker", "studio")
    before = {component: pods(component) for component in components}
    agents = start_agents(api, prefix, IN_FLIGHT)
    wait_in_flight(agents)
    stamp = str(int(time.time()))
    with tempfile.TemporaryDirectory() as directory, People(api) as people:
        chart = pathlib.Path(directory) / "abada"
        shutil.copytree(CHART, chart)
        meta = (chart / "Chart.yaml").read_text().splitlines()
        version = next(line for line in meta if line.startswith("version:")).split()[1] + f"-gate.{stamp}"
        (chart / "Chart.yaml").write_text("\n".join(
            f"version: {version}" if line.startswith("version:") else line for line in meta) + "\n")
        annotations = [f"--set-string={key}.podAnnotations.gate-upgrade={stamp}"
                       for key in ("engine", "agentWorker", "studio")]
        log(f"helm upgrade to chart {version} with {locked(agents)} agent tasks in flight")
        started = time.time()
        with concurrent.futures.ThreadPoolExecutor(1) as pool:
            upgrade = pool.submit(run, "helm", "upgrade", RELEASE, str(chart), "-n", NS, "--reuse-values",
                                  *annotations, "--wait", "--timeout", "15m")
            wave = 0
            while not upgrade.done():
                wave += 1
                agents += start_agents(api, f"{prefix}-wave{wave}", 5)
                time.sleep(4)
            upgrade.result()
        for component in components:
            rollout(component)
        seconds = round(time.time() - started, 1)
        agents += start_agents(api, f"{prefix}-after", 5)
        # Old worker pods may still finish their last model calls.
        wait_completed(agents, 300)
    wait_completed(agents + people.instances, 60)
    for component in components:
        kept = set(before[component].values()) & set(pods(component).values())
        if kept:
            raise GateFailure(f"the upgrade kept {len(kept)} {component} pods")
    return agents, people.instances, {"chart": version, "upgradeSeconds": seconds}


SCENARIOS = {"pod-kill-engine": pod_kill("engine"), "pod-kill-worker": pod_kill("agent-worker"),
             "rolling-upgrade": rolling_upgrade}


def main():
    names = sys.argv[1:] or list(SCENARIOS)
    REPORT_DIR.mkdir(parents=True, exist_ok=True)
    api = Api()
    provider = api.call("PUT", "/v1/ai-providers/gate", {
        "providerType": "openai-compatible", "displayName": "Scripted model", "baseUrl": "http://mock-llm:8000/v1",
        "apiKey": "gate-not-a-secret", "modelPatterns": ["*"], "defaultModel": "gpt-6.1-terra", "enabled": True,
        "insightDefault": False})
    if not provider.get("configured"):
        raise GateFailure("the scripted model is not configured")
    for name in ("gate-agent.apl.yaml", "gate-approval.apl.yaml"):
        api.deploy(name)
    report, failed = [], False
    for name in names:
        log(f"## {name}")
        api = Api()
        prefix = f"{name}-{uuid.uuid4().hex[:8]}"
        entry = {"scenario": name, "startedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
        try:
            agents, approvals, facts = SCENARIOS[name](api, prefix)
            entry.update(facts, agentTasks=len(agents), humanTasks=len(approvals), commands=api.commands)
            entry["findings"] = verify(prefix, agents, approvals, api)
            if not approvals:
                entry["findings"].append("no human command ran during the disruption")
        except GateFailure as failure:
            entry["findings"] = [str(failure)] + [f"failed command: {finding}" for finding in api.failures]
        entry["result"] = "FAILED" if entry["findings"] else "PASSED"
        failed = failed or bool(entry["findings"])
        report.append(entry)
        (REPORT_DIR / "scenarios.json").write_text(json.dumps(report, indent=2) + "\n")
        log(json.dumps(entry, indent=2))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
