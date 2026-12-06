import { useState, type ReactNode } from "react";
import type { UseQueryResult } from "@tanstack/react-query";
import { ArrowLeftIcon, ChevronLeftIcon, ChevronRightIcon } from "lucide-react";
import { Link } from "react-router";
import { ApiError, messageOf, type TaskInputs } from "@/api";
import { Button, buttonVariants } from "@/components/ui/button";
import { Callout } from "@/components/ui/callout";
import { DescriptionList } from "@/components/ui/description-list";
import { Skeleton } from "@/components/ui/skeleton";
import { cn } from "@/lib/utils";

const timeFormat = new Intl.DateTimeFormat("ru-RU", {
  day: "numeric", month: "short", year: "numeric", hour: "2-digit", minute: "2-digit", second: "2-digit",
});

export function DateTime({ value }: { value: string }) {
  return <time dateTime={value} className="tabular-nums">{timeFormat.format(new Date(value))}</time>;
}

export function Panel({ title, children, className }: { title?: string; children: ReactNode; className?: string }) {
  return (
    <section className={cn("min-w-0 overflow-hidden rounded-xl border border-border bg-card", className)} aria-label={title}>
      {title && <h2 className="border-b border-border bg-surface px-4 py-3 text-sm font-semibold">{title}</h2>}
      {children}
    </section>
  );
}

export function EmptyState({ title, children, action }: { title: string; children: ReactNode; action?: ReactNode }) {
  return (
    <div className="grid justify-items-center gap-2 px-4 py-10 text-center">
      <h2 className="font-semibold">{title}</h2>
      <p className="max-w-sm text-sm text-muted-foreground">{children}</p>
      {action && <div className="mt-1">{action}</div>}
    </div>
  );
}

export function ErrorBlock({ error, title, retry }: { error: unknown; title: string; retry?: () => void }) {
  return (
    <Callout variant="danger" title={title} role="alert">
      <p>{messageOf(error)}</p>
      {retry && <Button variant="outline" size="sm" className="mt-2" onClick={retry}>Повторить запрос</Button>}
    </Callout>
  );
}

export function Loading({ label = "Загружаем данные" }: { label?: string }) {
  return (
    <div className="space-y-3 rounded-xl border border-border p-4" role="status" aria-label={label}>
      <Skeleton className="h-4 w-2/5" />
      <Skeleton className="h-8 w-full" />
      <Skeleton className="h-8 w-full" />
    </div>
  );
}

export function DataState<T>({ query, children, notFound }: {
  query: UseQueryResult<T>;
  children: (data: T) => ReactNode;
  notFound?: ReactNode;
}) {
  if (query.error instanceof ApiError) {
    if (query.error.status === 403) {
      return <EmptyState title="Нет доступа">У вашей учётной записи нет доступа к этим данным.</EmptyState>;
    }
    if (query.error.status === 404 && notFound) return notFound;
  }

  if (query.isPending) return <Loading />;
  if (query.data === undefined) {
    return <ErrorBlock error={query.error} title="Не удалось загрузить данные" retry={() => void query.refetch()} />;
  }

  return (
    <>
      {query.isError && (
        <Callout variant="warning" title="Данные могли устареть" role="status" className="mb-3">
          <p>Показываем данные с последнего успешного обновления.</p>
          <Button variant="outline" size="sm" className="mt-2" onClick={() => void query.refetch()}>Обновить</Button>
        </Callout>
      )}
      {children(query.data)}
    </>
  );
}

export function BackLink({ to, children }: { to: string; children: ReactNode }) {
  return <Link to={to} className={buttonVariants({ variant: "ghost", size: "sm" })}><ArrowLeftIcon />{children}</Link>;
}

export function useCursorPage() {
  const [cursors, setCursors] = useState<(string | null)[]>([null]);
  return {
    cursor: cursors[cursors.length - 1],
    number: cursors.length,
    previous: () => setCursors((values) => values.length > 1 ? values.slice(0, -1) : values),
    next: (cursor: string) => setCursors((values) => [...values, cursor]),
    reset: () => setCursors([null]),
  };
}

export function Pagination({ page, nextCursor }: { page: ReturnType<typeof useCursorPage>; nextCursor: string | null }) {
  if (page.number === 1 && !nextCursor) return null;
  return (
    <nav aria-label="Страницы списка" className="flex items-center justify-between gap-2 border-t border-border px-3 py-2 sm:px-4">
      <Button variant="outline" size="sm" onClick={page.previous} disabled={page.number === 1}><ChevronLeftIcon />Назад</Button>
      <span className="text-xs text-muted-foreground">Страница {page.number}</span>
      <Button variant="outline" size="sm" onClick={() => nextCursor && page.next(nextCursor)} disabled={!nextCursor}>Далее<ChevronRightIcon /></Button>
    </nav>
  );
}

export function InputSummary({ inputs }: { inputs: TaskInputs }) {
  return <DescriptionList className="p-4" items={[
    { term: "Склад", description: inputs.warehouseCode },
    { term: "Партия", description: inputs.batchCode },
    { term: "Ожидаемое количество", description: inputs.expectedQuantity },
    { term: "Фактическое количество", description: inputs.actualQuantity },
  ]} />;
}
