import { useRef, useState, type FormEvent } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { PlusIcon } from "lucide-react";
import { Link, useNavigate, useParams } from "react-router";
import {
  ApiError, liveQuery, pagePath, read, write,
  type Page, type ReportRow, type TaskCard, type TaskInputs, type TaskStatus,
} from "@/api";
import { Button, buttonVariants } from "@/components/ui/button";
import { Callout } from "@/components/ui/callout";
import { DescriptionList } from "@/components/ui/description-list";
import { Input } from "@/components/ui/input";
import { PageHeader } from "@/components/ui/page-header";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "@/components/ui/select";
import { StatusBadge, type StatusVariant } from "@/components/ui/status-badge";
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from "@/components/ui/table";
import { BackLink, DataState, DateTime, EmptyState, ErrorBlock, InputSummary, Pagination, Panel, useCursorPage } from "@/shared";

export const taskStates: Record<TaskStatus, { label: string; tone: StatusVariant }> = {
  AWAITING_SEND: { label: "Ожидает отправки", tone: "neutral" },
  IN_PROGRESS: { label: "В работе", tone: "info" },
  OPERATOR_ATTENTION: { label: "Требует внимания оператора", tone: "warning" },
  NOT_COMPLETED: { label: "Не выполнено", tone: "danger" },
  COMPLETED: { label: "Выполнено", tone: "success" },
};

export function TaskBadge({ status }: { status: TaskStatus }) {
  const { label, tone } = taskStates[status];
  return <StatusBadge status={status} label={label} variant={tone} className="h-auto min-h-5 whitespace-normal" />;
}

export function TaskStatusFilter({ status, onChange }: {
  status: TaskStatus | "all";
  onChange: (status: TaskStatus | "all") => void;
}) {
  return (
    <Select value={status} onValueChange={(value) => onChange(value ?? "all")}>
      <SelectTrigger aria-label="Статус задания" className="max-w-full">
        <SelectValue>{status === "all" ? "Все статусы" : taskStates[status].label}</SelectValue>
      </SelectTrigger>
      <SelectContent>
        <SelectItem value="all">Все статусы</SelectItem>
        {Object.entries(taskStates).map(([value, state]) => <SelectItem key={value} value={value}>{state.label}</SelectItem>)}
      </SelectContent>
    </Select>
  );
}

export function resultLabel(result: Pick<ReportRow["result"], "kind" | "differenceQuantity">) {
  switch (result.kind) {
    case "MATCHED": return "Партия комплектна";
    case "SHORTAGE": return `Недостача ${result.differenceQuantity}`;
    case "SURPLUS": return `Излишек ${result.differenceQuantity}`;
  }
}

const taskUrl = (taskId: number) => `/tasks/${taskId}`;
const recordLink = "focus-ring rounded-sm font-medium underline-offset-4 hover:underline";

export function TaskList({ userId }: { userId: string }) {
  const [status, setStatus] = useState<TaskStatus | "all">("all");
  const page = useCursorPage();
  const query = useQuery({
    ...liveQuery,
    queryKey: ["user", userId, "tasks", status, page.cursor],
    queryFn: ({ signal }) => read<Page<TaskCard>>(pagePath("/tasks", page.cursor, status === "all" ? {} : { status }), signal),
  });

  function changeStatus(value: TaskStatus | "all") {
    setStatus(value);
    page.reset();
  }

  return (
    <>
      <PageHeader title="Мои задания" description="Проверки комплектности партий и их результаты." actions={
        <Link to="/tasks/new" className={buttonVariants()}><PlusIcon />Новое задание</Link>
      } />
      <div className="flex items-center gap-2">
        <TaskStatusFilter status={status} onChange={changeStatus} />
      </div>
      <DataState query={query}>
        {({ items, nextCursor }) => (
          <Panel title="Реестр заданий">
            {items.length > 0 ? (
              <Table aria-label="Мои задания">
                <TableHeader>
                  <TableRow>
                    <TableHead>Задание</TableHead>
                    <TableHead>Склад и партия</TableHead>
                    <TableHead>Статус</TableHead>
                    <TableHead className="hidden sm:table-cell">Обновлено</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {items.map((task) => (
                    <TableRow key={task.taskId}>
                      <TableCell><Link to={taskUrl(task.taskId)} className={recordLink}>№ {task.taskId}</Link></TableCell>
                      <TableCell className="whitespace-normal">
                        <span className="block font-medium">{task.inputs.batchCode}</span>
                        <span className="text-xs text-muted-foreground">{task.inputs.warehouseCode}</span>
                      </TableCell>
                      <TableCell className="whitespace-normal">
                        <TaskBadge status={task.status} />
                        <div className="mt-1 text-xs text-muted-foreground sm:hidden"><DateTime value={task.updatedAt} /></div>
                      </TableCell>
                      <TableCell className="hidden text-muted-foreground sm:table-cell"><DateTime value={task.updatedAt} /></TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            ) : status === "all" && page.number === 1 ? (
              <EmptyState title="Заданий пока нет">
                Создайте первую проверку комплектности партии.
              </EmptyState>
            ) : (
              <EmptyState title="Задания не найдены" action={<Button variant="outline" onClick={() => changeStatus("all")}>Сбросить фильтр</Button>}>
                Измените статус или вернитесь к началу реестра.
              </EmptyState>
            )}
            <Pagination page={page} nextCursor={nextCursor} />
          </Panel>
        )}
      </DataState>
    </>
  );
}

type Draft = Record<keyof TaskInputs, string>;
type PendingSubmission = { key: string; inputs: TaskInputs };
type FieldErrors = Partial<Record<keyof TaskInputs, string>>;

const fields: { key: keyof TaskInputs; label: string; numeric?: boolean; hint?: string }[] = [
  { key: "warehouseCode", label: "Код склада", hint: "Формат WH-01" },
  { key: "batchCode", label: "Код партии", hint: "3–20 латинских букв, цифр или дефисов" },
  { key: "expectedQuantity", label: "Ожидаемое количество", numeric: true },
  { key: "actualQuantity", label: "Фактическое количество", numeric: true },
];

function loadSubmission(storageKey: string): PendingSubmission | null {
  try {
    const saved = sessionStorage.getItem(storageKey);
    return saved ? JSON.parse(saved) as PendingSubmission : null;
  } catch {
    return null;
  }
}

function validate(draft: Draft): FieldErrors {
  const errors: FieldErrors = {};
  if (!/^WH-[0-9]{2}$/.test(draft.warehouseCode.trim())) errors.warehouseCode = "Укажите код склада в формате WH-01.";
  if (!/^[a-z0-9-]{3,20}$/i.test(draft.batchCode.trim())) errors.batchCode = "Укажите от 3 до 20 латинских букв, цифр или дефисов.";
  for (const [field, minimum] of [["expectedQuantity", 1], ["actualQuantity", 0]] as const) {
    const value = draft[field].trim();
    if (!/^[0-9]+$/.test(value) || Number(value) < minimum || Number(value) > 1_000_000) {
      errors[field] = `Укажите целое число от ${minimum} до 1 000 000.`;
    }
  }
  return errors;
}

export function NewTask({ userId }: { userId: string }) {
  const client = useQueryClient();
  const navigate = useNavigate();
  const storageKey = `secreate:pending-task:${userId}`;
  const [pending, setPending] = useState(() => loadSubmission(storageKey));
  const [draft, setDraft] = useState<Draft>(() => ({
    warehouseCode: pending?.inputs.warehouseCode ?? "",
    batchCode: pending?.inputs.batchCode ?? "",
    expectedQuantity: pending ? String(pending.inputs.expectedQuantity) : "",
    actualQuantity: pending ? String(pending.inputs.actualQuantity) : "",
  }));
  const [errors, setErrors] = useState<FieldErrors>({});
  const [storageError, setStorageError] = useState(false);
  const sending = useRef(false);

  function clearPending() {
    sessionStorage.removeItem(storageKey);
    setPending(null);
  }

  const create = useMutation({
    mutationFn: ({ key, inputs }: PendingSubmission) => write<TaskCard>("/tasks", "POST", inputs, key),
    onSuccess: (task) => {
      clearPending();
      client.setQueryData(["user", userId, "task", String(task.taskId)], task);
      void client.invalidateQueries({ queryKey: ["user", userId, "tasks"] });
      navigate(taskUrl(task.taskId), { replace: true });
    },
    onError: (error) => {
      if (!(error instanceof ApiError)) return;
      if (error.status === 400 || error.code === "IDEMPOTENCY_CONFLICT") clearPending();
      if (error.body.fieldErrors) {
        setErrors(Object.fromEntries(error.body.fieldErrors.map(({ field, message }) => [field, message])));
      }
    },
    onSettled: () => { sending.current = false; },
  });

  function submit(event: FormEvent) {
    event.preventDefault();
    if (sending.current) return;
    if (pending) {
      sending.current = true;
      create.mutate(pending);
      return;
    }
    const fieldErrors = validate(draft);
    setErrors(fieldErrors);
    const firstError = Object.keys(fieldErrors)[0];
    if (firstError) {
      document.getElementById(firstError)?.focus();
      return;
    }

    try {
      const submission = {
        key: crypto.randomUUID(),
        inputs: {
          warehouseCode: draft.warehouseCode.trim(),
          batchCode: draft.batchCode.trim().toUpperCase(),
          expectedQuantity: Number(draft.expectedQuantity),
          actualQuantity: Number(draft.actualQuantity),
        },
      };
      sessionStorage.setItem(storageKey, JSON.stringify(submission));
      setStorageError(false);
      sending.current = true;
      setPending(submission);
      create.mutate(submission);
    } catch {
      setStorageError(true);
    }
  }

  const conflict = create.error instanceof ApiError && create.error.code === "IDEMPOTENCY_CONFLICT"
    ? create.error.body.taskId : undefined;

  return (
    <>
      <BackLink to="/tasks">Мои задания</BackLink>
      <PageHeader title="Новое задание" description="Проверка комплектности партии" />
      <Panel title="Данные партии" className="max-w-2xl">
        <form className="space-y-5 p-4 sm:p-5" noValidate onSubmit={submit}>
          {pending && !create.isPending && (
            <Callout variant="warning" title="Результат отправки неизвестен" role="status">
              Повторите отправку с сохранёнными данными, чтобы получить номер задания.
            </Callout>
          )}
          <div className="grid gap-4 sm:grid-cols-2">
            {fields.map(({ key, label, numeric, hint }) => (
              <div key={key} className="min-w-0 space-y-1.5">
                <label htmlFor={key} className="block font-medium">{label}</label>
                <Input
                  id={key} name={key} value={draft[key]} required autoComplete="off"
                  inputMode={numeric ? "numeric" : "text"} readOnly={pending !== null}
                  aria-invalid={Boolean(errors[key])}
                  aria-describedby={errors[key] || hint ? `${key}-note` : undefined}
                  onChange={(event) => {
                    setDraft({ ...draft, [key]: event.target.value });
                    setErrors({ ...errors, [key]: undefined });
                  }}
                />
                {(errors[key] || hint) && <p id={`${key}-note`} className={errors[key] ? "text-xs text-danger" : "text-xs text-muted-foreground"}>{errors[key] ?? hint}</p>}
              </div>
            ))}
          </div>
          {storageError && <Callout variant="danger" title="Не удалось сохранить данные отправки" role="alert">Разрешите хранение данных сайта в браузере и повторите отправку.</Callout>}
          {conflict !== undefined ? (
            <Callout variant="warning" title="С этой отправкой уже связано задание" role="alert">
              <Link to={taskUrl(conflict)} className="focus-ring rounded-sm underline">Открыть задание № {conflict}</Link>
            </Callout>
          ) : create.isError && <ErrorBlock error={create.error} title="Не удалось получить подтверждение" />}
          <div className="flex flex-wrap gap-2">
            <Button type="submit" disabled={create.isPending}>
              {create.isPending ? "Отправляем…" : pending ? "Повторить отправку" : "Создать задание"}
            </Button>
            <Link to="/tasks" className={buttonVariants({ variant: "outline" })}>В реестр</Link>
          </div>
        </form>
      </Panel>
    </>
  );
}

export function TaskDetails({ userId }: { userId: string }) {
  const { taskId } = useParams();
  const valid = typeof taskId === "string" && /^[1-9][0-9]*$/.test(taskId);
  const query = useQuery({
    ...liveQuery,
    queryKey: ["user", userId, "task", taskId],
    queryFn: ({ signal }) => read<TaskCard>(`/tasks/${taskId}`, signal),
    enabled: valid,
  });
  const missing = <Panel><EmptyState title="Задание не найдено">Проверьте номер задания или вернитесь в реестр.</EmptyState></Panel>;

  return (
    <>
      <BackLink to="/tasks">Мои задания</BackLink>
      {valid ? (
        <DataState query={query} notFound={missing}>
          {(task) => (
            <>
              <PageHeader title={`Задание № ${task.taskId}`} badge={<TaskBadge status={task.status} />}
                meta={<>Обновлено <DateTime value={task.updatedAt} /></>} />
              {task.reconciliationRequired && (
                <Callout variant="warning" title="Требуется сверка" role="status">
                  Обнаружено расхождение с внешней системой.
                </Callout>
              )}
              <div className="grid items-start gap-4 lg:grid-cols-[minmax(0,1.15fr)_minmax(0,1fr)]">
                <Panel title="Состояние и результат">
                  <div className="space-y-3 p-4">
                    {task.statusNote !== task.failure?.message && <p className="text-muted-foreground">{task.statusNote}</p>}
                    {task.result && (
                      <>
                        <p className="type-display break-words text-xl">{resultLabel(task.result)}</p>
                        <DescriptionList size="sm" items={[{ term: "Время исполнения", description: <DateTime value={task.result.executedAt} /> }]} />
                      </>
                    )}
                    {task.failure && <Callout variant="danger" title="Причина отказа">{task.failure.message}</Callout>}
                    {task.status === "NOT_COMPLETED" && <Link to="/tasks/new" className={buttonVariants({ variant: "outline" })}>Создать новое задание</Link>}
                  </div>
                </Panel>
                <Panel title="Данные партии"><InputSummary inputs={task.inputs} /></Panel>
              </div>
            </>
          )}
        </DataState>
      ) : missing}
    </>
  );
}

export function Report({ userId }: { userId: string }) {
  const page = useCursorPage();
  const query = useQuery({
    ...liveQuery,
    queryKey: ["user", userId, "report", page.cursor],
    queryFn: ({ signal }) => read<Page<ReportRow>>(pagePath("/reports/completed-tasks", page.cursor), signal),
  });
  return (
    <>
      <PageHeader title="Отчёт о выполнении" description="Задания с подтверждённым результатом проверки." />
      <DataState query={query}>
        {({ items, nextCursor }) => (
          <Panel title="Выполненные задания">
            {items.length > 0 ? (
              <Table aria-label="Выполненные задания">
                <TableHeader><TableRow><TableHead>Задание</TableHead><TableHead>Итог</TableHead><TableHead>Время исполнения</TableHead></TableRow></TableHeader>
                <TableBody>
                  {items.map(({ taskId, result }) => (
                    <TableRow key={taskId}>
                      <TableCell><Link to={taskUrl(taskId)} className={recordLink}>№ {taskId}</Link></TableCell>
                      <TableCell className="whitespace-normal font-medium">{resultLabel(result)}</TableCell>
                      <TableCell className="whitespace-normal text-muted-foreground"><DateTime value={result.executedAt} /></TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            ) : (
              <EmptyState title="На этой странице нет результатов">Подтверждённые результаты появятся в отчёте после исполнения задания.</EmptyState>
            )}
            <Pagination page={page} nextCursor={nextCursor} />
          </Panel>
        )}
      </DataState>
    </>
  );
}
