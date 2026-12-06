import { useState, type FormEvent } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link, useSearchParams } from "react-router";
import {
  liveQuery, operatorOperationPath, operatorTasksPath, pagePath, read, uuidPattern,
  type OperatorTask, type Page, type TaskStatus,
} from "@/api";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { PageHeader } from "@/components/ui/page-header";
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from "@/components/ui/table";
import { DataState, DateTime, EmptyState, Pagination, Panel, useCursorPage } from "@/shared";
import { resultLabel, TaskBadge, TaskStatusFilter, taskStates } from "@/tasks";

type Filters = { status: TaskStatus | "all"; search: string };

export function OperatorTasks({ userId }: { userId: string }) {
  const [params, setParams] = useSearchParams();
  const status = params.get("status");
  const filters: Filters = {
    status: status && Object.hasOwn(taskStates, status) ? status as TaskStatus : "all",
    search: params.get("query") ?? "",
  };

  function apply(next: Filters) {
    const updated = new URLSearchParams();
    if (next.status !== "all") updated.set("status", next.status);
    if (next.search) updated.set("query", next.search);
    setParams(updated);
  }

  return (
    <>
      <PageHeader title="Реестр заданий" description="Задания всех инициаторов и их результаты." />
      <Registry key={params.toString()} userId={userId} filters={filters} apply={apply}
        queryString={params.size ? `?${params}` : ""} />
    </>
  );
}

function Registry({ userId, filters, apply, queryString }: {
  userId: string; filters: Filters; apply: (next: Filters) => void; queryString: string;
}) {
  const [draft, setDraft] = useState(filters.search);
  const [searchError, setSearchError] = useState(false);
  const page = useCursorPage();
  const { status, search } = filters;
  const query = useQuery({
    ...liveQuery,
    queryKey: ["user", userId, "operator-tasks", status, search, page.cursor],
    queryFn: ({ signal }) => {
      const parameters: Record<string, string> = {};
      if (status !== "all") parameters.status = status;
      if (search) parameters[uuidPattern.test(search) ? "operationId" : "taskId"] = search;
      return read<Page<OperatorTask>>(pagePath(operatorTasksPath, page.cursor, parameters), signal);
    },
  });
  const filtered = status !== "all" || Boolean(search);

  function submit(event: FormEvent) {
    event.preventDefault();
    const value = draft.trim();
    if (value && !/^[1-9][0-9]{0,18}$/.test(value) && !uuidPattern.test(value)) {
      setSearchError(true);
      return;
    }
    page.reset();
    apply({ status, search: value });
  }

  function reset() {
    page.reset();
    setDraft("");
    setSearchError(false);
    apply({ status: "all", search: "" });
  }

  return (
    <>
      <div className="flex flex-wrap items-start gap-2">
        <TaskStatusFilter status={status} onChange={(value) => apply({ status: value, search })} />
        <form className="flex min-w-0 flex-wrap gap-2" onSubmit={submit} role="search" aria-label="Поиск заданий">
          <Input className="w-56 max-w-full" aria-label="Номер задания или UUID операции" placeholder="Номер задания или UUID"
            value={draft} aria-invalid={searchError} aria-describedby={searchError ? "task-search-error" : undefined}
            onChange={(event) => { setDraft(event.target.value); setSearchError(false); }} />
          <Button type="submit" variant="outline">Найти</Button>
          {searchError && <p id="task-search-error" className="basis-full text-xs text-danger" role="alert">Укажите полный номер задания или UUID операции.</p>}
        </form>
        {filtered && <Button variant="ghost" onClick={reset}>Сбросить фильтры</Button>}
      </div>
      <DataState query={query}>
        {({ items, nextCursor }) => (
          <Panel>
            {items.length > 0 ? (
              <Table aria-label="Реестр заданий оператора">
                <TableHeader>
                  <TableRow>
                    <TableHead>Задание</TableHead>
                    <TableHead>Склад и партия</TableHead>
                    <TableHead>Статус</TableHead>
                    <TableHead className="hidden sm:table-cell">Результат</TableHead>
                    <TableHead className="hidden md:table-cell">Обновлено</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {items.map((task) => (
                    <TableRow key={task.taskId}>
                      <TableCell>
                        <Link className="focus-ring rounded-sm font-medium underline-offset-4 hover:underline"
                          to={`${operatorOperationPath}/${task.operationId}${queryString}`}>№ {task.taskId}</Link>
                      </TableCell>
                      <TableCell className="whitespace-normal">
                        <span className="block [overflow-wrap:anywhere] font-medium">{task.batchCode}</span>
                        <span className="text-xs text-muted-foreground">{task.warehouseCode}</span>
                      </TableCell>
                      <TableCell className="whitespace-normal">
                        <TaskBadge status={task.status} />
                        {task.result && <div className="mt-1 text-xs sm:hidden">{resultLabel(task.result)}</div>}
                      </TableCell>
                      <TableCell className="hidden whitespace-normal sm:table-cell">
                        {task.result ? (
                          <><span className="block">{resultLabel(task.result)}</span>
                            <span className="text-xs text-muted-foreground"><DateTime value={task.result.executedAt} /></span></>
                        ) : "—"}
                      </TableCell>
                      <TableCell className="hidden text-muted-foreground md:table-cell"><DateTime value={task.updatedAt} /></TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            ) : filtered ? (
              <EmptyState title="Совпадений нет">Измените статус или поисковый запрос.</EmptyState>
            ) : (
              <EmptyState title="Заданий пока нет">Задания появятся в реестре после создания инициаторами.</EmptyState>
            )}
            <Pagination page={page} nextCursor={nextCursor} />
          </Panel>
        )}
      </DataState>
    </>
  );
}
