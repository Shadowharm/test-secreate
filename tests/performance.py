import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
import json
import math
import os
import subprocess
import time
from urllib.error import URLError
from urllib.parse import urlencode
from uuid import uuid4

from exchange_test import Client, OPERATIONS, PASSWORD, ROOT, TASKS, UnexpectedStatus


SEED_SIZE = 5000
REJECTED = 100
USERS = 20
INITIATORS = 12
INTERVAL = 5
WARMUP = 15
DURATION = 300
PAGE_SIZE = 25
QUEUE = "/api/v1/operator/incidents"
OWNERS = ("initiator-1", "initiator-2")


class Stand:
    def __init__(self):
        self.project = f"secreate-perf-{uuid4().hex[:12]}"
        self.env = dict(os.environ, APP_PORT="0", EMULATOR_PORT="0", WEB_PORT="0",
                        SECREATE_DEMO_PASSWORD=PASSWORD, SECREATE_INTEGRATION_DELIVERY_ENABLED="true",
                        SECREATE_EMULATOR_DEMO_ENABLED="true",
                        SECREATE_EMULATOR_EVENTS_URL="http://app:8080/api/integration/v1/events")

    def compose(self, *args, seed=False, capture=False):
        command = ["docker", "compose", "--env-file", os.devnull, "-p", self.project, "-f", "compose.yaml"]
        if seed:
            command += ["-f", "tests/performance-seed.compose.yaml"]
        return subprocess.run(command + list(args), cwd=ROOT, env=self.env, check=True, text=True,
                              timeout=600, stdout=subprocess.PIPE if capture else None).stdout

    def url(self, service="app", port="8080"):
        return "http://" + self.compose("port", service, port, capture=True).strip()

    def sql(self, query, database="app"):
        name = f"secreate_{database}"
        output = self.compose("exec", "-T", f"{database}-db", "psql", "-XAt", "-F", "|",
                              "-v", "ON_ERROR_STOP=1", "-U", name, "-d", name, "-c", query, capture=True)
        return [line.split("|") for line in output.splitlines()]


def create(client, batch, warehouse, actual):
    return client.request(
        TASKS, method="POST", statuses=(201,), headers={"Idempotency-Key": str(uuid4())},
        body={"warehouseCode": warehouse, "batchCode": batch, "expectedQuantity": 100, "actualQuantity": actual},
    )["taskId"]


def wait_for(description, read, matches, timeout):
    deadline = time.monotonic() + timeout
    while True:
        value = read()
        if matches(value):
            return value
        if time.monotonic() >= deadline:
            raise RuntimeError(f"{description}: {str(value)[:1000]}")
        time.sleep(1)


def seed_registry(stand, web):
    stand.compose("up", "--build", "--wait", "--wait-timeout", "90", "app", "emulator", seed=True)
    url = stand.url()

    def seed_lane(lane):
        client = Client(url).sign_in(OWNERS[lane % len(OWNERS)])
        for number in range(lane, SEED_SIZE, INITIATORS):
            warehouse = "WH-99" if number % 100 < 2 else ("WH-01", "WH-02")[(number // 2) % 2]
            create(client, f"SEED-{number:04d}", warehouse, (96, 100, 104)[number % 3])

    with ThreadPoolExecutor(max_workers=INITIATORS) as pool:
        list(pool.map(seed_lane, range(INITIATORS)))
    print(f"Создано {SEED_SIZE} заданий. Ожидаю завершения обмена.", flush=True)
    wait_for("Наполнение реестра", lambda: stand.sql("""
        SELECT (SELECT count(*) FROM tasks),
               (SELECT count(*) FROM tasks WHERE confirmed_state = 'COMPLETED'),
               (SELECT count(*) FROM tasks WHERE confirmed_state = 'REJECTED'),
               (SELECT count(*) FROM task_results),
               (SELECT count(*) FROM incidents WHERE status = 'OPEN')
        """), lambda rows: rows == [[str(SEED_SIZE), str(SEED_SIZE - REJECTED), str(REJECTED),
                                     str(SEED_SIZE - REJECTED), str(REJECTED)]], timeout=240)
    wait_for("Уведомления эмулятора", lambda: stand.sql("""
        SELECT (SELECT count(*) FROM operation_executions),
               count(*) FILTER (WHERE next_attempt_at IS NOT NULL OR started_at IS NOT NULL)
          FROM operation_notifications
        """, "emulator"), lambda rows: rows == [[str(SEED_SIZE - REJECTED), "0"]], timeout=15)
    stand.sql("ANALYZE")
    stand.sql("ANALYZE", "emulator")

    services = ["app", "emulator", "web"] if web else ["app", "emulator"]
    stand.compose("up", "--build", "--wait", "--wait-timeout", "90", *services)
    print(f"Реестр готов. API {stand.url()}, эмулятор {stand.url('emulator')}.", flush=True)
    if web:
        print(f"Веб-интерфейс {stand.url('web', '5173')}.", flush=True)


@dataclass
class Measurements:
    samples: dict = field(default_factory=lambda: defaultdict(list))
    errors: Counter = field(default_factory=Counter)
    examples: dict = field(default_factory=dict)
    accepted: list = field(default_factory=list)

    def measure(self, action, request, valid):
        start = time.perf_counter()
        try:
            value = request()
            elapsed = (time.perf_counter() - start) * 1000
            if not valid(value):
                raise ValueError(f"Unexpected result for {action}: {str(value)[:240]}")
        except (UnexpectedStatus, URLError, OSError, ValueError, KeyError, TypeError) as error:
            kind = f"HTTP {error.status}" if isinstance(error, UnexpectedStatus) else type(error).__name__
            key = f"{action}: {kind}"
            self.errors[key] += 1
            self.examples.setdefault(key, str(error)[:400])
            return None
        self.samples[action].append(elapsed)
        return value


def initiator_cycle(client, cycle, user, phase, result):
    page = result.measure("registry", lambda: client.request(f"{TASKS}?limit={PAGE_SIZE}"),
                          lambda data: len(data["items"]) == PAGE_SIZE and bool(data["nextCursor"]))
    if page and cycle % 6 == 3:
        query = urlencode({"limit": PAGE_SIZE, "cursor": page["nextCursor"]})
        page = result.measure("registry", lambda: client.request(f"{TASKS}?{query}"),
                              lambda data: len(data["items"]) == PAGE_SIZE)
    if page:
        task_id = page["items"][(user + cycle) % PAGE_SIZE]["taskId"]
        result.measure("card", lambda: client.request(f"{TASKS}/{task_id}"),
                       lambda card: card["taskId"] == task_id)
    if (user + cycle) % 6 == 0:
        batch = f"LOAD-{phase}-{user:02d}-{cycle:03d}"
        task_id = result.measure("create", lambda: create(client, batch, "WH-01", 96),
                                 lambda value: isinstance(value, int) and value > 0)
        if task_id is not None:
            result.accepted.append(task_id)


def operator_cycle(client, cycle, user, targets, result):
    page = result.measure("queue", lambda: client.request(f"{QUEUE}?limit={PAGE_SIZE}&status=OPEN"),
                          lambda data: len(data["items"]) == PAGE_SIZE and bool(data["nextCursor"]))
    if page and cycle % 6 == 3:
        query = urlencode({"limit": PAGE_SIZE, "status": "OPEN", "cursor": page["nextCursor"]})
        result.measure("queue", lambda: client.request(f"{QUEUE}?{query}"),
                       lambda data: len(data["items"]) == PAGE_SIZE)
    if (user + cycle) % 6 == 0:
        operation = targets[(cycle // 6) % len(targets)]
        result.measure("reconcile", lambda: client.request(f"{OPERATIONS}{operation}/reconcile", method="POST"),
                       lambda data: data["operationId"] == operation and data["outcome"] == "MATCH")


def run_phase(pool, clients, targets, duration, phase):
    start = time.monotonic() + 0.5

    def worker(user):
        result = Measurements()
        for cycle in range(duration // INTERVAL):
            due = start + cycle * INTERVAL
            time.sleep(max(0, due - time.monotonic()))
            if time.monotonic() >= start + duration:
                result.errors["missed_cycle"] += 1
                continue
            if user < INITIATORS:
                initiator_cycle(clients[user], cycle, user, phase, result)
            else:
                operator_cycle(clients[user], cycle, user, targets[user - INITIATORS::USERS - INITIATORS], result)
        return result

    results = list(pool.map(worker, range(USERS)))
    time.sleep(max(0, start + duration - time.monotonic()))
    return results


def distribution(values):
    ordered = sorted(values)
    return {
        "count": len(ordered),
        "p50_ms": round(ordered[math.ceil(0.50 * len(ordered)) - 1], 2),
        "p95_ms": round(ordered[math.ceil(0.95 * len(ordered)) - 1], 2),
        "max_ms": round(ordered[-1], 2),
    }


def load_rows(stand):
    return stand.sql("""
        SELECT t.task_id, t.operation_id, t.owner_id, t.batch_code,
               extract(epoch FROM s.observed_at - t.created_at) * 1000,
               extract(epoch FROM s.observed_at - s.occurred_at) * 1000
          FROM tasks t
          JOIN task_results r USING (task_id)
          JOIN external_states s USING (task_id)
         WHERE t.batch_code LIKE 'LOAD-%'
           AND t.confirmed_state = 'COMPLETED' AND r.kind = 'SHORTAGE' AND r.difference_quantity = 4
           AND s.state = 'COMPLETED' AND s.source = 'NOTIFICATION'
         ORDER BY t.task_id
        """)


def check_preservation(stand, accepted):
    rows = wait_for("Сохранённые результаты нагрузочных заданий", lambda: load_rows(stand),
                    lambda items: {int(row[0]) for row in items} >= set(accepted), timeout=30)
    ids = {int(row[0]) for row in rows}
    stored = {int(task_id) for task_id, in stand.sql("SELECT task_id FROM tasks WHERE batch_code LIKE 'LOAD-%'")}
    if len(accepted) != len(ids) or set(accepted) != ids or stored != ids:
        raise RuntimeError(f"Задания: HTTP 201={len(accepted)}, в БД={len(stored)}, завершено={len(ids)}")

    def executions():
        return stand.sql("""
            SELECT o.operation_id, count(e.operation_id),
                   extract(epoch FROM max(e.executed_at) - o.accepted_at) * 1000
              FROM operations o LEFT JOIN operation_executions e USING (operation_id)
             WHERE o.batch_code LIKE 'LOAD-%' AND o.state = 'COMPLETED'
             GROUP BY o.operation_id ORDER BY o.operation_id
            """, "emulator")

    executed = executions()
    if {row[0] for row in executed} != {row[1] for row in rows} or any(row[1] != "1" for row in executed):
        raise RuntimeError("Набор операций или число исполнений эмулятора расходится с реестром.")

    stand.compose("restart", "app", "emulator")
    stand.compose("up", "--no-build", "--wait", "--wait-timeout", "90", "app", "emulator")
    if load_rows(stand) != rows or executions() != executed:
        raise RuntimeError("Результаты или исполнения изменились после перезапуска.")
    for owner in OWNERS:
        sample = next(row for row in rows if row[2] == owner)
        card = Client(stand.url()).sign_in(owner).request(f"{TASKS}/{sample[0]}")
        if card["status"] != "COMPLETED" or card["result"]["differenceQuantity"] != 4:
            raise RuntimeError(f"Итог задания {sample[0]} недоступен после перезапуска.")

    measured = [row for row in rows if row[3].startswith("LOAD-M-")]
    measured_operations = {row[1] for row in measured}
    return {
        "accepted": len(accepted), "saved_after_restart": len(rows),
        "operations_executed_once": len(executed), "warmup_creates": len(rows) - len(measured),
        "create_to_result": distribution([float(row[4]) for row in measured]),
        "emulator_execution": distribution([float(row[2]) for row in executed if row[0] in measured_operations]),
        "result_delivery": distribution([float(row[5]) for row in measured]),
    }


def run_load(stand):
    url = stand.url()
    targets = [row[0] for row in stand.sql("""
        SELECT operation_id FROM tasks WHERE confirmed_state = 'COMPLETED' ORDER BY task_id LIMIT 80
        """)]
    usernames = [OWNERS[user % len(OWNERS)] if user < INITIATORS else "operator" for user in range(USERS)]
    with ThreadPoolExecutor(max_workers=USERS) as pool:
        clients = list(pool.map(lambda name: Client(url).sign_in(name), usernames))
        print(f"Прогрев {WARMUP} с, затем замер {DURATION} с, сессий: {USERS}.", flush=True)
        warmed = run_phase(pool, clients, targets, WARMUP, "W")
        measured = run_phase(pool, clients, targets, DURATION, "M")

    samples, errors, examples = defaultdict(list), Counter(), {}
    for result in measured:
        for action, values in result.samples.items():
            samples[action].extend(values)
    for result in warmed + measured:
        errors.update(result.errors)
        examples.update(result.examples)
    timings = {action: distribution(values) for action, values in sorted(samples.items())}
    print(json.dumps({"duration_seconds": DURATION, "http": timings, "errors": errors,
                      "error_examples": examples}, indent=2), flush=True)
    print("Сверяю сохранённые результаты и перезапускаю оба сервиса.", flush=True)
    accepted = [task_id for result in warmed + measured for task_id in result.accepted]
    if not any(result.accepted for result in measured):
        raise RuntimeError("За время замера ни одно задание не получило HTTP 201.")
    print(json.dumps({"preservation": check_preservation(stand, accepted)}, indent=2), flush=True)
    limits = {"registry": 500, "card": 500, "queue": 500, "create": 1000}
    return int(bool(errors) or "reconcile" not in timings
               or any(action not in timings or timings[action]["p95_ms"] > limit for action, limit in limits.items()))


def main():
    parser = argparse.ArgumentParser(description="Стенд с 5000 заданиями и замер для 20 сессий")
    parser.add_argument("--seed-only", action="store_true", help="подготовить отдельный стенд для ручного демо")
    args = parser.parse_args()
    stand = Stand()
    print(f"Compose-проект {stand.project}", flush=True)
    keep = False
    try:
        seed_registry(stand, web=args.seed_only)
        if args.seed_only:
            keep = True
            print(f"Удалить стенд после демо: docker compose -p {stand.project} down --volumes")
            return 0
        return run_load(stand)
    finally:
        if not keep:
            stand.compose("down", "--volumes", "--rmi", "local")


if __name__ == "__main__":
    raise SystemExit(main())
