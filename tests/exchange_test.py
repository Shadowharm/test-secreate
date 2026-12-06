import http.cookiejar
import json
import os
from pathlib import Path
import subprocess
import time
import unittest
from urllib.error import HTTPError
from urllib.request import HTTPCookieProcessor, Request, build_opener
from uuid import uuid4


ROOT = Path(__file__).resolve().parents[1]
TASKS = "/api/v1/tasks"
REPORT = "/api/v1/reports/completed-tasks"
OPERATIONS = "/api/v1/operator/operations/"
DEMO_OPERATIONS = "/demo/api/operations/"
PASSWORD = "secreate-demo"


class UnexpectedStatus(AssertionError):
    def __init__(self, method, path, expected, status, body):
        super().__init__(f"{method} {path}: expected HTTP {expected}, got {status}: {body!r}")
        self.status = status


class Client:
    def __init__(self, base):
        self.base = base
        self.opener = build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.csrf = None

    def request(self, path, *, method="GET", body=None, headers=None, statuses=(200,), allow_missing=False):
        request = Request(self.base + path, method=method,
                          data=json.dumps(body).encode() if body is not None else None,
                          headers={"Content-Type": "application/json", **(headers or {})})
        if self.csrf and method == "POST":
            request.add_header("X-CSRF-Token", self.csrf)
        try:
            response = self.opener.open(request, timeout=5)
        except HTTPError as error:
            response = error
        with response:
            data = response.read()
            if response.status == 404 and allow_missing:
                return None
            if response.status not in statuses:
                raise UnexpectedStatus(method, path, statuses, response.status, data)
            return json.loads(data) if data else None

    def sign_in(self, username):
        self.csrf = self.request("/api/v1/csrf")["csrfToken"]
        self.request("/api/v1/session", method="POST", body={"username": username, "password": PASSWORD})
        self.csrf = self.request("/api/v1/csrf")["csrfToken"]
        return self


def wait_for(description, read, matches, timeout=30):
    deadline = time.monotonic() + timeout
    while True:
        value = read()
        if matches(value):
            return value
        if time.monotonic() >= deadline:
            raise AssertionError(f"Timed out waiting for {description}. Last observation: {value!r}")
        time.sleep(0.1)


class ExchangeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.project = f"secreate-test-{uuid4().hex[:12]}"
        cls.env = dict(os.environ, APP_PORT="0", EMULATOR_PORT="0", SECREATE_DEMO_PASSWORD=PASSWORD,
                       SECREATE_INTEGRATION_DELIVERY_ENABLED="true", SECREATE_EMULATOR_DEMO_ENABLED="true",
                       SECREATE_EMULATOR_EVENTS_URL="http://app:8080/api/integration/v1/events")
        cls.addClassCleanup(cls.compose, "down", "--volumes", "--rmi", "local")
        cls.compose("up", "--build", "--wait", "--wait-timeout", "90", "app", "emulator")

    @classmethod
    def service_url(cls, service):
        return "http://" + cls.compose("port", service, "8080", capture=True)

    @classmethod
    def compose(cls, *args, capture=False):
        result = subprocess.run(["docker", "compose", "--env-file", os.devnull, "-p", cls.project,
                                 "-f", "compose.yaml", "-f", "tests/compose.yaml", *args],
                                cwd=ROOT, env=cls.env, check=True, text=True, timeout=600,
                                stdout=subprocess.PIPE if capture else None)
        return result.stdout.strip() if capture else None

    def setUp(self):
        self.emulator = Client(self.service_url("emulator"))
        self.sign_in()
        self.modes()

    def sign_in(self):
        app_url = self.service_url("app")
        self.initiator = Client(app_url).sign_in("initiator-1")
        self.operator = Client(app_url).sign_in("operator")

    def modes(self, *, unavailable=False, lose_response=False, delay_notification=False):
        self.emulator.request("/demo/api/modes", method="PUT", statuses=(204,), headers={"X-Emulator-Demo": "1"},
                              body={"unavailable": unavailable, "loseResponse": lose_response,
                                    "delayNotification": delay_notification, "repeatNotification": False,
                                    "failExecution": False})

    def create_task(self):
        task = self.initiator.request(TASKS, method="POST", statuses=(201,),
                                      headers={"Idempotency-Key": str(uuid4())},
                                      body={"warehouseCode": "WH-01", "batchCode": f"TEST-{uuid4().hex[:8]}",
                                            "expectedQuantity": 100, "actualQuantity": 96})
        task_id = task["taskId"]
        registry = self.operator.request(f"/api/v1/operator/tasks?taskId={task_id}")
        return task_id, registry["items"][0]["operationId"]

    def operation(self, operation_id):
        return self.operator.request(OPERATIONS + operation_id)

    def report(self, task_id):
        return [row for row in self.initiator.request(REPORT)["items"] if row["taskId"] == task_id]

    def sql(self, query):
        return self.compose("exec", "-T", "app-db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                            "-U", "secreate_app", "-d", "secreate_app", "-c", query, capture=True)

    def assert_completed(self, task_id, operation_id, receipts_expected):
        path = f"{TASKS}/{task_id}"
        card = wait_for("completed task", lambda: self.initiator.request(path),
                        lambda task: task["status"] == "COMPLETED")
        details = self.emulator.request(DEMO_OPERATIONS + operation_id)
        self.assertEqual(details["snapshot"]["operationId"], operation_id)
        self.assertEqual(details["snapshot"]["state"], "COMPLETED")
        self.assertEqual(details["executionCount"], 1)
        self.assertEqual(details["snapshot"]["result"], {"kind": "SHORTAGE", "differenceQuantity": 4})
        self.assertEqual(card["result"], {**details["snapshot"]["result"], "executedAt": details["executedAt"]})
        self.assertEqual(self.report(task_id), [{"taskId": task_id, "result": card["result"]}])
        receipts = [row["attemptId"] for row in details["receipts"]]
        operation = self.operation(operation_id)
        attempts = [row["attemptId"] for row in operation["attempts"]]
        self.assertEqual(len(receipts), receipts_expected)
        self.assertEqual(len(set(receipts)), receipts_expected)
        self.assertEqual(receipts, attempts[-receipts_expected:])
        self.assertIsNone(operation["nextAttemptAt"])
        return operation

    def test_lost_response_retries_same_operation(self):
        self.modes(lose_response=True, delay_notification=True)
        task_id, operation_id = self.create_task()
        pending = wait_for("first timed-out attempt", lambda: self.operation(operation_id),
                           lambda op: op["attempts"] and op["attempts"][0]["outcome"] == "UNKNOWN")
        self.assertIsNone(pending["confirmedState"])
        self.assertIsNotNone(pending["nextAttemptAt"])
        self.assertTrue(any(row.get("reasonCode") == "HTTP_TIMEOUT" for row in pending["history"]))
        self.assertEqual(self.report(task_id), [])
        done = self.assert_completed(task_id, operation_id, 2)
        self.assertEqual([row["outcome"] for row in done["attempts"]], ["UNKNOWN", "CONFIRMED"])

    def test_reconciliation_recovers_delayed_result_and_replay_stays_single(self):
        self.modes(delay_notification=True)
        task_id, operation_id = self.create_task()
        wait_for("accepted task", lambda: self.initiator.request(f"{TASKS}/{task_id}"),
                 lambda card: card["status"] == "IN_PROGRESS")
        self.assertEqual(self.report(task_id), [])
        path = DEMO_OPERATIONS + operation_id
        wait_for("saved external result", lambda: self.emulator.request(path),
                 lambda details: details["executionCount"] == 1, timeout=10)
        reconciliation = self.operator.request(OPERATIONS + operation_id + "/reconcile", method="POST")
        self.assertEqual(reconciliation["outcome"], "APPLIED")
        self.emulator.request(path + "/replay", method="POST", statuses=(204,), headers={"X-Emulator-Demo": "1"})
        wait_for("duplicate result in audit history", lambda: self.operation(operation_id),
                 lambda op: any(row["type"] == "STATE_DUPLICATE" for row in op["history"]), timeout=10)
        self.assert_completed(task_id, operation_id, 1)

    def test_restart_recovers_interrupted_delivery(self):
        self.modes(lose_response=True, delay_notification=True)
        task_id, operation_id = self.create_task()
        path = DEMO_OPERATIONS + operation_id
        wait_for("first HTTP receipt", lambda: self.emulator.request(path, allow_missing=True),
                 lambda details: details and len(details["receipts"]) == 1, timeout=10)
        self.compose("kill", "-s", "SIGKILL", "app")
        self.assertEqual(self.sql(f"SELECT count(*) FROM delivery_attempts WHERE task_id = {task_id} "
                                  "AND finished_at IS NULL"), "1")
        before = wait_for("emulator execution", lambda: self.emulator.request(path),
                          lambda details: details["executionCount"] == 1, timeout=10)
        self.compose("stop", "emulator")
        self.compose("start", "--wait", "emulator")
        self.emulator = Client(self.service_url("emulator"))
        after = self.emulator.request(path)
        for field in ("snapshot", "executionCount", "executedAt", "receipts"):
            self.assertEqual(after[field], before[field])

        self.compose("start", "--wait", "app")
        self.sign_in()
        done = self.assert_completed(task_id, operation_id, 2)
        self.assertEqual([row["outcome"] for row in done["attempts"]], ["UNKNOWN", "CONFIRMED"])
        self.assertTrue(any(row.get("reasonCode") == "DELIVERY_LEASE_EXPIRED" for row in done["history"]))

    def test_unavailable_stops_after_retry_budget_and_operator_recovers(self):
        self.modes(unavailable=True)
        task_id, operation_id = self.create_task()
        retry_path = OPERATIONS + operation_id + "/retry"
        for number, delay in enumerate((10, 30, 120, 300, 900, None), start=1):
            observed = wait_for(f"failed delivery attempt {number}", lambda: self.operation(operation_id),
                                lambda op: len(op["attempts"]) == number
                                and op["attempts"][-1]["outcome"] == "TEMPORARY_FAILURE", timeout=10)
            if delay is None:
                self.assertIsNone(observed["nextAttemptAt"])
                self.assertEqual(observed["incidents"][0]["status"], "OPEN")
            else:
                seconds = self.sql("SELECT extract(epoch FROM w.next_attempt_at - a.finished_at)::int "
                                   "FROM task_work w JOIN delivery_attempts a USING (task_id) "
                                   f"WHERE w.task_id = {task_id} AND a.series_no = 1 AND a.attempt_no = {number}")
                self.assertEqual(int(seconds), delay)
                self.sql(f"UPDATE task_work SET next_attempt_at = now() WHERE task_id = {task_id}")
                if number == 1:
                    # The automatic retry is now due. The worker or the operator can acquire the task first.
                    manual = self.operator.request(retry_path, method="POST", statuses=(202, 409),
                                                   body={"expectedRevision": observed["revision"]})
                    if "code" in manual:
                        self.assertEqual(manual["code"], "REVISION_CONFLICT")
                    else:
                        self.assertEqual(manual["operationId"], operation_id)

        self.assertEqual(self.report(task_id), [])
        self.modes()
        self.operator.request(retry_path, method="POST", statuses=(202,),
                              body={"expectedRevision": observed["revision"]})
        done = self.assert_completed(task_id, operation_id, 1)
        self.assertEqual(len(done["attempts"]), 7)
        self.assertEqual(self.sql(f"SELECT series_no, attempt_no FROM delivery_attempts "
                                  f"WHERE task_id = {task_id} ORDER BY series_no DESC, attempt_no DESC LIMIT 1"), "2|1")


if __name__ == "__main__":
    unittest.main(verbosity=2)
