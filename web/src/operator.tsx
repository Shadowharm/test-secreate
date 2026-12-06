import { useRef, useState, type FormEvent } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ChevronRightIcon, RefreshCwIcon, SearchIcon, XIcon } from "lucide-react";
import { Link, useLocation, useNavigate, useParams, useSearchParams } from "react-router";
import {
  ApiError, liveQuery, operatorOperationPath, operatorPath, operatorTasksPath, pagePath, read, uuidPattern, write,
  type ExternalState, type Incident, type IncidentDetail, type IncidentStatus, type Operation, type Page, type Reconciliation,
} from "@/api";
import { Button, buttonVariants } from "@/components/ui/button";
import { Callout } from "@/components/ui/callout";
import { DescriptionList } from "@/components/ui/description-list";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle, DialogTrigger } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { InspectorPanelHeader } from "@/components/ui/inspector-panel";
import { PageHeader } from "@/components/ui/page-header";
import { StatusBadge, type StatusVariant } from "@/components/ui/status-badge";
import { Textarea } from "@/components/ui/textarea";
import { Timeline, TimelineItem } from "@/components/ui/timeline";
import { cn } from "@/lib/utils";
import { BackLink, DataState, DateTime, EmptyState, ErrorBlock, InputSummary, Pagination, Panel, useCursorPage } from "@/shared";
import { resultLabel } from "@/tasks";

const kinds: Record<string, string> = {
  DELIVERY: "Сбой доставки",
  RESULT_TIMEOUT: "Ожидание результата",
  EXTERNAL_FAILURE: "Ошибка внешней системы",
  INVALID_MESSAGE: "Некорректное сообщение",
  DISCREPANCY: "Расхождение",
};

const stateLabels: Record<ExternalState["state"], string> = {
  ACCEPTED: "Принято",
  COMPLETED: "Выполнено",
  REJECTED: "Отклонено",
  FAILED: "Ошибка исполнения",
};

const attemptLabels: Record<string, string> = {
  CONFIRMED: "Получен ответ",
  TEMPORARY_FAILURE: "Временный сбой",
  PERMANENT_ERROR: "Постоянная ошибка",
  UNKNOWN: "Исход неизвестен",
};

const reconciliationLabels: Record<Reconciliation["outcome"], { label: string; tone: StatusVariant }> = {
  MATCH: { label: "Состояния совпадают", tone: "success" },
  APPLIED: { label: "Состояние обновлено", tone: "success" },
  NOT_FOUND: { label: "Операция не найдена", tone: "warning" },
  STALE: { label: "Ответ устарел", tone: "warning" },
  MISMATCH: { label: "Расхождение", tone: "danger" },
  UNAVAILABLE: { label: "Внешний сервис недоступен", tone: "warning" },
  INVALID_RESPONSE: { label: "Некорректный ответ", tone: "danger" },
};

function IncidentBadge({ status }: { status: IncidentStatus }) {
  return <StatusBadge status={status} variant={status === "OPEN" ? "warning" : "neutral"} label={status === "OPEN" ? "Открыт" : "Закрыт"} />;
}

function Identifier({ value }: { value: string }) {
  return <span className="font-mono text-2xs [overflow-wrap:anywhere]">{value}</span>;
}

function actorLabel(actorType: string, actorId: string | null) {
  return actorId ?? (actorType === "SYSTEM" ? "Система" : actorType);
}

function IncidentQueue({ userId, status, search, incidentId, applySearch }: {
  userId: string; status: IncidentStatus; search: string; incidentId?: string;
  applySearch: (status: IncidentStatus, search: string) => void;
}) {
  const { search: urlSearch } = useLocation();
  const [draft, setDraft] = useState(search);
  const [searchError, setSearchError] = useState(false);
  const page = useCursorPage();
  const query = useQuery({
    ...liveQuery,
    queryKey: ["user", userId, "incidents", status, search, page.cursor],
    queryFn: ({ signal }) => read<Page<Incident>>(pagePath("/operator/incidents", page.cursor, { status, ...(search ? { query: search } : {}) }), signal),
  });

  function submit(event: FormEvent) {
    event.preventDefault();
    const value = draft.trim();
    if (value && !/^[1-9][0-9]{0,18}$/.test(value) && !uuidPattern.test(value)) {
      setSearchError(true);
      return;
    }
    page.reset();
    applySearch(status, value);
  }

  return (
    <div className="operator-queue min-w-0 space-y-4">
      <div className="space-y-2.5">
        <nav aria-label="Статус инцидентов" className="inline-flex gap-1 rounded-lg bg-muted p-0.5">
          {(["OPEN", "CLOSED"] as const).map((value) => (
            <Button key={value} variant={status === value ? "outline" : "ghost"} size="sm" aria-pressed={status === value}
              onClick={() => { page.reset(); applySearch(value, search); }}>
              {value === "OPEN" ? "Открытые" : "Закрытые"}
            </Button>
          ))}
        </nav>
        <form className="flex flex-wrap gap-2" onSubmit={submit} role="search" aria-label="Поиск инцидентов">
          <div className="relative min-w-40 flex-1">
            <SearchIcon aria-hidden="true" className="pointer-events-none absolute start-2.5 top-2.5 z-1 size-4 text-muted-foreground" />
            <Input aria-label="Номер задания или UUID операции" placeholder="Номер задания или UUID" className="h-9 ps-8"
              value={draft} aria-invalid={searchError} aria-describedby={searchError ? "incident-search-error" : undefined}
              onChange={(event) => { setDraft(event.target.value); setSearchError(false); }} />
          </div>
          <Button type="submit" variant="outline" className="h-9">Найти</Button>
          {search && <Button variant="ghost" size="icon-lg" aria-label="Сбросить поиск" onClick={() => applySearch(status, "")}><XIcon /></Button>}
          {searchError && <p id="incident-search-error" className="basis-full text-xs text-danger" role="alert">Укажите полный номер задания или UUID операции.</p>}
        </form>
      </div>
      <DataState query={query}>
        {({ items, nextCursor }) => (
          <Panel title={status === "OPEN" ? "Открытые инциденты" : "Закрытые инциденты"}>
            {items.length > 0 ? (
              <ul className="divide-y divide-border">
                {items.map((incident) => (
                  <li key={incident.incidentId}>
                    <Link
                      to={`${operatorPath}/${incident.incidentId}${urlSearch}`}
                      aria-current={incident.incidentId === incidentId ? "true" : undefined}
                      className="focus-ring-inset grid min-h-15 grid-cols-[minmax(0,1fr)_auto] items-center gap-3 px-4 py-3 hover:bg-surface aria-[current=true]:bg-muted"
                    >
                      <span className="min-w-0 space-y-1">
                        <span className="block font-medium">{kinds[incident.kind] ?? incident.kind}</span>
                        <span className="block wrap-break-word text-xs text-muted-foreground">
                          {incident.taskId != null ? `Задание № ${incident.taskId}` : "Без задания"} · <DateTime value={incident.openedAt} />
                        </span>
                        <span className="block wrap-break-word text-xs text-muted-foreground">{incident.message}</span>
                      </span>
                      <span className="flex items-center gap-1.5">
                        <IncidentBadge status={incident.status} />
                        <ChevronRightIcon className="size-4 text-muted-foreground" aria-hidden="true" />
                      </span>
                    </Link>
                  </li>
                ))}
              </ul>
            ) : search ? (
              <EmptyState title="Совпадений нет" action={<Button variant="outline" onClick={() => applySearch(status, "")}>Сбросить поиск</Button>}>
                В этом статусе нет инцидентов с указанным номером или UUID.
              </EmptyState>
            ) : (
              <EmptyState title={status === "OPEN" ? "Нет открытых инцидентов" : "Нет закрытых инцидентов"}>
                {page.number > 1 ? "На этой странице больше нет записей. Вернитесь назад." : "Инциденты появятся здесь при изменении состояния обмена."}
              </EmptyState>
            )}
            <Pagination page={page} nextCursor={nextCursor} />
          </Panel>
        )}
      </DataState>
    </div>
  );
}

function StateSummary({ state }: { state: ExternalState | null }) {
  if (!state) return <>Приём не подтверждён</>;
  return (
    <span>
      {stateLabels[state.state]} · версия {state.stateVersion}
      {state.result && <span className="block">{resultLabel(state.result)}</span>}
      {state.failure && <span className="block">{state.failure.message}</span>}
    </span>
  );
}

function ReconciliationSummary({ result }: { result: Reconciliation | null }) {
  if (!result) return <p className="text-sm text-muted-foreground">Сверок пока не было.</p>;
  const { label, tone } = reconciliationLabels[result.outcome];
  const outside = result.external.kind === "STATE" ? <StateSummary state={result.external.snapshot} /> : result.external.code;
  return (
    <div className="space-y-3">
      <StatusBadge status={result.outcome} variant={tone} label={label} className="h-auto min-h-5 whitespace-normal" />
      <p className="text-sm text-muted-foreground">{result.message}</p>
      <DescriptionList size="sm" items={[
        { term: "Время сверки", description: <DateTime value={result.checkedAt} /> },
        { term: "Состояние до сверки", description: <StateSummary state={result.before} /> },
        { term: "Состояние после сверки", description: <StateSummary state={result.after} /> },
        { term: "Ответ внешней системы", description: outside },
      ]} />
    </div>
  );
}

function OperationDetails({ operation }: { operation: Operation }) {
  const lastAttempt = operation.attempts.at(-1);
  return (
    <>
      <Panel title="Состояние обмена">
        <DescriptionList size="sm" className="p-4" items={[
          { term: "Подтверждённое состояние", description: <StateSummary state={operation.confirmedState} /> },
          { term: "Последняя попытка", description: lastAttempt ? (
            <><DateTime value={lastAttempt.startedAt} /><span className="block">{lastAttempt.outcome ? (attemptLabels[lastAttempt.outcome] ?? lastAttempt.outcome) : "Выполняется"}</span><Identifier value={lastAttempt.attemptId} /></>
          ) : "Попыток пока не было" },
          { term: "Следующая попытка", description: operation.nextAttemptAt ? <DateTime value={operation.nextAttemptAt} /> : "Не запланирована" },
          { term: "Доставка", description: operation.deliveryBlocked ? "Заблокирована" : "Без блокировки" },
        ]} />
      </Panel>
      <Panel title="Последняя сверка">
        <div className="p-4"><ReconciliationSummary result={operation.lastReconciliation} /></div>
      </Panel>
      <Panel title="История обмена">
        {operation.history.length > 0 ? (
          <Timeline className="p-4">
            {[...operation.history].sort((a, b) => a.sequence - b.sequence).map((entry) => (
              <TimelineItem key={entry.sequence} title={entry.message} time={<DateTime value={entry.occurredAt} />}
                description={
                  <span className="break-all">
                    {actorLabel(entry.actorType, entry.actorId)}
                    {entry.reasonCode && <> · <Identifier value={entry.reasonCode} /></>}
                    {entry.attemptId && <span className="block"><Identifier value={entry.attemptId} /></span>}
                  </span>
                }
              />
            ))}
          </Timeline>
        ) : <p className="p-4 text-muted-foreground">Событий пока нет.</p>}
      </Panel>
    </>
  );
}

function useExchange(userId: string, operationId: string | null) {
  const client = useQueryClient();
  const operationKey = ["user", userId, "operation", operationId] as const;
  const operationPath = `${operatorOperationPath}/${operationId}`;
  const operation = useQuery({
    ...liveQuery,
    queryKey: operationKey,
    queryFn: ({ signal }) => read<Operation>(operationPath, signal),
    enabled: operationId !== null,
  });

  function refresh() {
    void client.invalidateQueries({ queryKey: ["user", userId, "incidents"] });
    void client.invalidateQueries({ queryKey: ["user", userId, "incident"] });
    void client.invalidateQueries({ queryKey: ["user", userId, "operator-tasks"] });
    if (operationId) void client.invalidateQueries({ queryKey: operationKey });
  }

  const retry = useMutation({
    mutationFn: (revision: number) => write<{ scheduledAt: string }>(`${operationPath}/retry`, "POST", { expectedRevision: revision }),
    onSuccess: refresh,
    onError: async (error) => {
      if (error instanceof ApiError && error.status === 409 && error.body.operation) {
        await client.cancelQueries({ queryKey: operationKey });
        client.setQueryData(operationKey, error.body.operation);
      }
      refresh();
    },
  });
  const reconcile = useMutation({
    mutationFn: () => write<Reconciliation>(`${operationPath}/reconcile`, "POST"),
    onSuccess: async (result) => {
      await client.cancelQueries({ queryKey: operationKey });
      client.setQueryData<Operation>(operationKey, (current) => current && { ...current, lastReconciliation: result });
      refresh();
    },
  });

  return { operation, retry, reconcile, refresh, busy: retry.isPending || reconcile.isPending };
}

function ExchangeButtons({ exchange, closing = false }: { exchange: ReturnType<typeof useExchange>; closing?: boolean }) {
  const { operation, retry, reconcile, busy } = exchange;
  const current = operation.data;
  if (!current) return null;

  return (
    <>
      <Button size="sm" variant="outline" disabled={busy || closing || !current.actions.canRetry}
        onClick={() => { reconcile.reset(); retry.mutate(current.revision); }}>
        <RefreshCwIcon />{retry.isPending ? "Назначаем…" : "Повторить отправку"}
      </Button>
      <Button size="sm" variant="outline" disabled={busy || closing || !current.actions.canReconcile}
        onClick={() => { retry.reset(); reconcile.mutate(); }}>
        {reconcile.isPending ? "Сверяем…" : "Сверить"}
      </Button>
    </>
  );
}

function ExchangeFeedback({ exchange }: { exchange: ReturnType<typeof useExchange> }) {
  const { operation, retry, reconcile } = exchange;
  return (
    <>
      {operation.data?.actions.retryUnavailableReason && <p className="text-xs text-muted-foreground">{operation.data.actions.retryUnavailableReason}</p>}
      {retry.isSuccess && <Callout variant="info" title="Отправка запланирована" role="status"><DateTime value={retry.data.scheduledAt} /></Callout>}
      {retry.isError && <ErrorBlock error={retry.error} title="Повтор не назначен" />}
      {reconcile.isError && <ErrorBlock error={reconcile.error} title="Не удалось выполнить сверку" />}
    </>
  );
}

function IncidentContent({ incident, userId, headingRef }: {
  incident: IncidentDetail; userId: string; headingRef: React.RefObject<HTMLHeadingElement | null>;
}) {
  const client = useQueryClient();
  const [closing, setClosing] = useState(false);
  const [reason, setReason] = useState("");
  const [reasonError, setReasonError] = useState(false);
  const reasonRef = useRef<HTMLTextAreaElement>(null);
  const closeTriggerRef = useRef<HTMLButtonElement>(null);
  const incidentKey = ["user", userId, "incident", incident.incidentId] as const;
  const exchange = useExchange(userId, incident.operationId);
  const close = useMutation({
    mutationFn: (value: string) => write<IncidentDetail>(`/operator/incidents/${incident.incidentId}/close`, "POST", { reason: value }),
    onSuccess: async (data) => {
      await client.cancelQueries({ queryKey: incidentKey });
      client.setQueryData(incidentKey, data);
      setClosing(false);
      exchange.refresh();
    },
  });
  const busy = exchange.busy || close.isPending;

  function submitClose(event: FormEvent) {
    event.preventDefault();
    if (busy) return;
    if (!reason.trim()) {
      setReasonError(true);
      reasonRef.current?.focus();
      return;
    }
    close.mutate(reason.trim());
  }

  function showClose(open: boolean) {
    if (close.isPending) return;
    setClosing(open);
    if (open) {
      setReason("");
      setReasonError(false);
      close.reset();
    }
  }

  return (
    <div className="min-w-0 space-y-4 p-4">
      <div className="space-y-3">
        <p className="wrap-break-word text-sm">{incident.message}</p>
        <DescriptionList size="sm" items={[
          { term: "Задание", description: incident.taskId != null ? `№ ${incident.taskId}` : "Без привязки" },
          { term: "ID операции", description: incident.operationId ? <Identifier value={incident.operationId} /> : "Без привязки" },
          { term: "Источник", description: incident.source },
          { term: "Код причины", description: <Identifier value={incident.reasonCode} /> },
          { term: "Открыт", description: <DateTime value={incident.openedAt} /> },
        ]} />
      </div>
      <div className="space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <ExchangeButtons exchange={exchange} closing={close.isPending} />
          <Dialog open={closing} onOpenChange={showClose}>
            {incident.status === "OPEN" && (
              <DialogTrigger render={<Button ref={closeTriggerRef} size="sm" variant="outline" disabled={busy} />}>
                Закрыть инцидент
              </DialogTrigger>
            )}
            <DialogContent showCloseButton={false} initialFocus={reasonRef}
              finalFocus={() => closeTriggerRef.current ?? headingRef.current}>
              <DialogHeader>
                <DialogTitle>Закрыть инцидент</DialogTitle>
                <DialogDescription>Причина сохранится в истории инцидента.</DialogDescription>
              </DialogHeader>
              <form className="space-y-4" onSubmit={submitClose}>
                <div className="space-y-1.5">
                  <label className="font-medium" htmlFor="closure-reason">Причина закрытия</label>
                  <Textarea id="closure-reason" ref={reasonRef} value={reason} readOnly={close.isPending}
                    aria-invalid={reasonError} aria-describedby={reasonError ? "closure-error" : undefined}
                    onChange={(event) => { setReason(event.target.value); setReasonError(false); }} />
                  {reasonError && <p id="closure-error" className="text-xs text-danger">Укажите причину закрытия.</p>}
                </div>
                {close.isError && <ErrorBlock error={close.error} title="Не удалось закрыть инцидент" />}
                <DialogFooter>
                  <Button variant="outline" disabled={close.isPending} onClick={() => showClose(false)}>Отмена</Button>
                  <Button type="submit" disabled={close.isPending}>{close.isPending ? "Закрываем…" : "Подтвердить"}</Button>
                </DialogFooter>
              </form>
            </DialogContent>
          </Dialog>
        </div>
      </div>
      <ExchangeFeedback exchange={exchange} />
      {incident.closure && (
        <Panel title="Закрытие">
          <DescriptionList size="sm" className="p-4" items={[
            { term: "Причина", description: incident.closure.reason },
            { term: "Кем закрыт", description: actorLabel(incident.closure.actorType, incident.closure.actorId) },
            { term: "Время", description: <DateTime value={incident.closure.closedAt} /> },
          ]} />
        </Panel>
      )}
      {incident.operationId && <DataState query={exchange.operation}>{(data) => <OperationDetails operation={data} />}</DataState>}
      {incident.diagnostics.length > 0 && (
        <Panel title="Диагностика">
          <Timeline className="p-4">
            {incident.diagnostics.map((entry) => (
              <TimelineItem key={entry.diagnosticId} title={<Identifier value={entry.reasonCode} />}
                time={<DateTime value={entry.observedAt} />} description={entry.source}>
                {entry.details != null && (
                  <details className="mt-1 text-xs">
                    <summary className="focus-ring w-fit cursor-pointer rounded-sm">Детали сообщения</summary>
                    <pre className="mt-2 whitespace-pre-wrap [overflow-wrap:anywhere]">{JSON.stringify(entry.details, null, 2)}</pre>
                  </details>
                )}
              </TimelineItem>
            ))}
          </Timeline>
        </Panel>
      )}
    </div>
  );
}

function IncidentInspector({ incidentId, userId, backTo }: { incidentId: string; userId: string; backTo: string }) {
  const headingRef = useRef<HTMLHeadingElement>(null);
  const valid = uuidPattern.test(incidentId);
  const query = useQuery({
    ...liveQuery,
    queryKey: ["user", userId, "incident", incidentId],
    queryFn: ({ signal }) => read<IncidentDetail>(`/operator/incidents/${incidentId}`, signal),
    enabled: valid,
  });
  const missing = <EmptyState title="Инцидент не найден">Проверьте ссылку или вернитесь к очереди.</EmptyState>;

  return (
    <Panel>
      <InspectorPanelHeader className="items-center border-border bg-surface">
        <h2 className="focus-ring rounded-sm font-semibold" tabIndex={-1} ref={headingRef}>
          {query.data ? kinds[query.data.kind] ?? query.data.kind : "Карточка инцидента"}
        </h2>
        <div className="flex shrink-0 items-center gap-2">
          {query.data && <IncidentBadge status={query.data.status} />}
          <Link to={backTo} aria-label="Вернуться в очередь" className={cn(buttonVariants({ variant: "ghost", size: "icon-sm" }), "-mr-1.5")}><XIcon /></Link>
        </div>
      </InspectorPanelHeader>
      {valid ? (
        <DataState query={query} notFound={missing}>
          {(incident) => <IncidentContent key={incident.incidentId} userId={userId} incident={incident} headingRef={headingRef} />}
        </DataState>
      ) : missing}
    </Panel>
  );
}

export function Operator({ userId }: { userId: string }) {
  const { incidentId } = useParams();
  const [params] = useSearchParams();
  const location = useLocation();
  const navigate = useNavigate();
  const status = params.get("status") === "CLOSED" ? "CLOSED" : "OPEN";
  const search = params.get("query") ?? "";
  const backTo = operatorPath + location.search;

  function applySearch(nextStatus: IncidentStatus, nextSearch: string) {
    const next = new URLSearchParams();
    if (nextStatus === "CLOSED") next.set("status", "CLOSED");
    if (nextSearch) next.set("query", nextSearch);
    navigate(`${operatorPath}${next.size ? `?${next}` : ""}`);
  }

  return (
    <>
      <PageHeader title="Инциденты обмена" description="Сбои доставки, получения результата и сверки." />
      <div className="operator-layout" data-selected={incidentId ? "" : undefined}>
        <IncidentQueue key={JSON.stringify([status, search])} userId={userId} status={status} search={search}
          incidentId={incidentId} applySearch={applySearch} />
        {incidentId && <IncidentInspector key={incidentId} incidentId={incidentId} userId={userId} backTo={backTo} />}
      </div>
    </>
  );
}

export function OperatorOperation({ userId }: { userId: string }) {
  const { operationId } = useParams();
  const { search } = useLocation();
  const id = operationId && uuidPattern.test(operationId) ? operationId : null;
  const exchange = useExchange(userId, id);
  const missing = <EmptyState title="Операция не найдена">Проверьте ссылку или вернитесь к реестру.</EmptyState>;

  return (
    <>
      <BackLink to={operatorTasksPath + search}>Реестр заданий</BackLink>
      {id ? (
        <DataState query={exchange.operation} notFound={missing}>
          {(operation) => (
            <>
              <PageHeader title={`Обмен по заданию № ${operation.taskId}`}
                description={<Identifier value={operation.operationId} />}
                actions={<ExchangeButtons exchange={exchange} />} />
              <ExchangeFeedback exchange={exchange} />
              <div className="grid items-start gap-4 xl:grid-cols-[minmax(0,1.3fr)_minmax(0,1fr)]">
                <div className="min-w-0 space-y-4"><OperationDetails operation={operation} /></div>
                <div className="min-w-0 space-y-4">
                  <Panel title="Данные партии"><InputSummary inputs={operation.inputs} /></Panel>
                  {operation.incidents.length > 0 && (
                    <Panel title="Инциденты обмена">
                      <ul className="divide-y divide-border">
                        {operation.incidents.map((incident) => (
                          <li key={incident.incidentId}>
                            <Link to={`${operatorPath}/${incident.incidentId}${incident.status === "CLOSED" ? "?status=CLOSED" : ""}`}
                              className="focus-ring-inset flex flex-wrap items-center justify-between gap-2 px-4 py-3 hover:bg-surface">
                              <span>{kinds[incident.kind] ?? incident.kind}</span>
                              <IncidentBadge status={incident.status} />
                            </Link>
                          </li>
                        ))}
                      </ul>
                    </Panel>
                  )}
                </div>
              </div>
            </>
          )}
        </DataState>
      ) : missing}
    </>
  );
}
