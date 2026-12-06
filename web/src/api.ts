export type Role = "INITIATOR" | "OPERATOR";

export interface Session {
  userId: string;
  displayName: string;
  role: Role;
}

export interface Page<T> {
  items: T[];
  nextCursor: string | null;
}

export interface TaskInputs {
  warehouseCode: string;
  batchCode: string;
  expectedQuantity: number;
  actualQuantity: number;
}

export type TaskStatus = "AWAITING_SEND" | "IN_PROGRESS" | "OPERATOR_ATTENTION" | "NOT_COMPLETED" | "COMPLETED";

type ResultValue = {
  kind: "MATCHED" | "SHORTAGE" | "SURPLUS";
  differenceQuantity: number;
};

type Failure = { code: string; message: string };

export interface ReportRow {
  taskId: number;
  result: ResultValue & { executedAt: string };
}

export interface TaskCard {
  taskId: number;
  inputs: TaskInputs;
  status: TaskStatus;
  statusNote: string;
  createdAt: string;
  updatedAt: string;
  result: ReportRow["result"] | null;
  failure: Failure | null;
  reconciliationRequired: boolean;
}

export interface OperatorTask {
  taskId: number;
  operationId: string;
  warehouseCode: string;
  batchCode: string;
  status: TaskStatus;
  createdAt: string;
  updatedAt: string;
  result: ReportRow["result"] | null;
}

export type IncidentStatus = "OPEN" | "CLOSED";

export interface Incident {
  incidentId: string;
  taskId: number | null;
  operationId: string | null;
  kind: string;
  status: IncidentStatus;
  reasonCode: string;
  message: string;
  source: string;
  openedAt: string;
  updatedAt: string;
  closure: { actorType: string; actorId: string | null; closedAt: string; reason: string } | null;
}

export interface IncidentDetail extends Incident {
  diagnostics: {
    diagnosticId: number;
    source: string;
    reasonCode: string;
    operationId: string | null;
    stateVersion: number | null;
    observedAt: string;
    details: unknown;
  }[];
}

export interface Attempt {
  attemptId: string;
  startedAt: string;
  finishedAt: string | null;
  outcome: string | null;
}

export interface ExternalState {
  state: "ACCEPTED" | "COMPLETED" | "REJECTED" | "FAILED";
  stateVersion: number;
  occurredAt: string;
  result?: ResultValue;
  failure?: Failure;
}

export interface Reconciliation {
  checkedAt: string;
  outcome: "MATCH" | "APPLIED" | "NOT_FOUND" | "STALE" | "MISMATCH" | "UNAVAILABLE" | "INVALID_RESPONSE";
  before: ExternalState | null;
  after: ExternalState | null;
  external: { kind: "STATE"; snapshot: ExternalState } | { kind: "NOT_FOUND" | "UNAVAILABLE" | "INVALID_RESPONSE"; code: string };
  message: string;
}

export interface Operation {
  taskId: number;
  operationId: string;
  inputs: TaskInputs;
  confirmedState: ExternalState | null;
  revision: number;
  deliveryBlocked: boolean;
  nextAttemptAt: string | null;
  attempts: Attempt[];
  incidents: Incident[];
  history: {
    sequence: number;
    occurredAt: string;
    message: string;
    actorType: string;
    actorId: string | null;
    attemptId?: string;
    reasonCode?: string;
  }[];
  lastReconciliation: Reconciliation | null;
  actions: { canRetry: boolean; canReconcile: boolean; retryUnavailableReason: string | null };
}

interface ErrorBody {
  code?: string;
  message?: string;
  fieldErrors?: { field: string; code: string; message: string }[];
  taskId?: number;
  operation?: Operation;
}

export class ApiError extends Error {
  constructor(public status: number, public body: ErrorBody) {
    super(body.message || `Запрос завершился ошибкой (${status}).`);
  }

  get code() {
    return this.body.code;
  }
}

export function messageOf(error: unknown) {
  return error instanceof ApiError ? error.message : "Не удалось связаться с приложением.";
}

export async function read<T>(path: string, signal?: AbortSignal): Promise<T> {
  return request<T>(path, { signal });
}

async function request<T>(path: string, options: RequestInit): Promise<T> {
  const response = await fetch(`/api/v1${path}`, { credentials: "same-origin", cache: "no-store", ...options });
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new ApiError(response.status, body ?? {});
  }
  return response.status === 204 ? undefined as T : response.json();
}

let csrfToken: string | undefined;

export function resetCsrf() {
  csrfToken = undefined;
}

export async function refreshCsrf() {
  csrfToken = (await read<{ csrfToken: string }>("/csrf")).csrfToken;
  return csrfToken;
}

export async function write<T>(path: string, method: "POST" | "DELETE", body?: unknown, idempotencyKey?: string) {
  async function send(token: string) {
    const headers = new Headers({ "X-CSRF-Token": token });
    if (body !== undefined) headers.set("Content-Type", "application/json");
    if (idempotencyKey) headers.set("Idempotency-Key", idempotencyKey);
    return request<T>(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  }

  try {
    return await send(csrfToken ?? await refreshCsrf());
  } catch (error) {
    if (error instanceof ApiError && error.code === "CSRF_INVALID") {
      return send(await refreshCsrf());
    }
    throw error;
  }
}

export function pagePath(path: string, cursor: string | null, filters: Record<string, string> = {}) {
  const params = new URLSearchParams(filters);
  if (cursor) params.set("cursor", cursor);
  return `${path}?${params}`;
}

export const liveQuery = { refetchInterval: 5_000, refetchOnWindowFocus: "always" } as const;

export const operatorPath = "/operator/incidents";
export const operatorTasksPath = "/operator/tasks";
export const operatorOperationPath = "/operator/operations";

export const uuidPattern = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;
