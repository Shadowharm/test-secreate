import { useState, type FormEvent, type ReactNode } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ClipboardListIcon, FileCheckIcon, LogOutIcon, TriangleAlertIcon } from "lucide-react";
import { Link, Navigate, Route, Routes, useLocation } from "react-router";
import { ApiError, operatorOperationPath, operatorPath, operatorTasksPath, read, refreshCsrf, resetCsrf, write, type Role, type Session } from "@/api";
import { Button, buttonVariants } from "@/components/ui/button";
import { DropdownMenu, DropdownMenuContent, DropdownMenuGroup, DropdownMenuItem, DropdownMenuLabel, DropdownMenuTrigger } from "@/components/ui/dropdown-menu";
import { Input } from "@/components/ui/input";
import {
  Sidebar, SidebarContent, SidebarGroup, SidebarGroupContent, SidebarGroupLabel, SidebarHeader,
  SidebarInset, SidebarMenu, SidebarMenuButton, SidebarMenuItem, SidebarProvider, SidebarTrigger, useSidebar,
} from "@/components/ui/sidebar";
import { Operator, OperatorOperation } from "@/operator";
import { OperatorTasks } from "@/operator-tasks";
import { EmptyState, ErrorBlock, Loading, Panel } from "@/shared";
import { NewTask, Report, TaskDetails, TaskList } from "@/tasks";

function home(role: Role) {
  return role === "OPERATOR" ? operatorPath : "/tasks";
}

function Brand() {
  return (
    <span className="flex items-center gap-2 font-semibold">
      <span className="grid size-8 shrink-0 place-items-center rounded-lg bg-brand text-sm text-brand-foreground" aria-hidden="true">S</span>
      <span className="group-data-[collapsible=icon]:hidden">Secreate</span>
    </span>
  );
}

function Login({ onLogin }: { onLogin: (user: Session) => void }) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const login = useMutation({
    mutationFn: async () => {
      const session = await write<Session>("/session", "POST", { username: username.trim(), password });
      resetCsrf();
      await refreshCsrf().catch(() => undefined);
      return session;
    },
    onSuccess: onLogin,
  });

  function submit(event: FormEvent) {
    event.preventDefault();
    if (!login.isPending) login.mutate();
  }

  return (
    <main className="grid min-h-svh place-items-center bg-sidebar px-4 py-8">
      <div className="w-full max-w-sm">
        <div className="mb-5 flex justify-center"><Brand /></div>
        <Panel>
          <div className="border-b border-border bg-surface px-6 py-5">
            <h1 className="type-display text-2xl">Вход</h1>
            <p className="mt-1 text-muted-foreground">Обмен заданиями с внешней системой</p>
          </div>
          <form onSubmit={submit} className="space-y-4 p-6">
            <div className="space-y-1.5">
              <label className="text-sm font-medium" htmlFor="username">Логин</label>
              <Input id="username" name="username" autoComplete="username" required value={username} onChange={(event) => setUsername(event.target.value)} />
            </div>
            <div className="space-y-1.5">
              <label className="text-sm font-medium" htmlFor="password">Пароль</label>
              <Input id="password" name="password" type="password" autoComplete="current-password" required value={password} onChange={(event) => setPassword(event.target.value)} />
            </div>
            {login.isError && <ErrorBlock error={login.error} title="Не удалось войти" />}
            <Button type="submit" className="w-full" disabled={login.isPending}>
              {login.isPending ? "Входим…" : "Войти"}
            </Button>
          </form>
        </Panel>
      </div>
    </main>
  );
}

function Navigation({ role }: { role: Role }) {
  const { setOpenMobile } = useSidebar();
  const pathname = useLocation().pathname;
  const items = role === "OPERATOR"
    ? [
      { label: "Реестр заданий", path: operatorTasksPath, icon: ClipboardListIcon },
      { label: "Инциденты обмена", path: operatorPath, icon: TriangleAlertIcon },
    ]
    : [
      { label: "Мои задания", path: "/tasks", icon: ClipboardListIcon },
      { label: "Отчёт о выполнении", path: "/reports/completed-tasks", icon: FileCheckIcon },
    ];

  return (
    <Sidebar variant="inset" collapsible="icon" aria-label="Основная навигация">
      <SidebarHeader className="px-2 pt-2">
        <Link to={home(role)} aria-label="Secreate" className="focus-ring mx-1 flex rounded-lg p-1" onClick={() => setOpenMobile(false)}><Brand /></Link>
      </SidebarHeader>
      <SidebarContent>
        <SidebarGroup>
          <SidebarGroupLabel>{role === "OPERATOR" ? "Оператор" : "Инициатор"}</SidebarGroupLabel>
          <SidebarGroupContent>
            <SidebarMenu>
              {items.map(({ label, path, icon: Icon }) => {
                const active = pathname === path || pathname.startsWith(path + "/")
                  || (path === operatorTasksPath && pathname.startsWith(operatorOperationPath + "/"));
                return (
                  <SidebarMenuItem key={path}>
                    <SidebarMenuButton isActive={active} tooltip={label}
                      render={<Link to={path} aria-current={active ? "page" : undefined} onClick={() => setOpenMobile(false)} />}>
                      <Icon /><span>{label}</span>
                    </SidebarMenuButton>
                  </SidebarMenuItem>
                );
              })}
            </SidebarMenu>
          </SidebarGroupContent>
        </SidebarGroup>
      </SidebarContent>
    </Sidebar>
  );
}

function Shell({ user, onSignOut, children }: { user: Session; onSignOut: () => void; children: ReactNode }) {
  const signOut = useMutation({
    mutationFn: () => write<void>("/session", "DELETE"),
    onSuccess: onSignOut,
  });

  return (
    <SidebarProvider className="min-w-0">
      <Navigation role={user.role} />
      <SidebarInset className="min-w-0 overflow-clip md:border md:border-sidebar-border md:shadow-none">
        <header className="sticky top-0 z-10 flex min-h-14 items-center justify-between gap-3 border-b border-border bg-background px-3 sm:px-4">
          <div className="flex min-w-0 items-center gap-3">
            <SidebarTrigger aria-label="Открыть или свернуть навигацию" />
            <span className="border-l border-border pl-3 text-muted-foreground">Secreate</span>
          </div>
          <DropdownMenu>
            <DropdownMenuTrigger render={<Button variant="ghost" aria-label={`Меню пользователя: ${user.displayName}`} />}>
              <span className="grid size-5 place-items-center rounded-full border border-border bg-muted text-xs font-semibold">{user.displayName.charAt(0)}</span>
              <span className="hidden sm:inline">{user.displayName}</span>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="min-w-44">
              <DropdownMenuGroup>
                <DropdownMenuLabel>{user.displayName}</DropdownMenuLabel>
                <DropdownMenuItem onClick={() => signOut.mutate()} disabled={signOut.isPending}><LogOutIcon />Выйти</DropdownMenuItem>
              </DropdownMenuGroup>
            </DropdownMenuContent>
          </DropdownMenu>
        </header>
        <div className="work-area space-y-4 px-4 py-5 sm:px-6 sm:py-6">
          {signOut.isError && <ErrorBlock error={signOut.error} title="Не удалось выйти" retry={() => signOut.mutate()} />}
          {children}
        </div>
      </SidebarInset>
    </SidebarProvider>
  );
}

function RoleScreen({ role, user, children }: { role: Role; user: Session; children: ReactNode }) {
  if (user.role === role) return children;
  return (
    <Panel>
      <EmptyState title="Нет доступа" action={<Link className={buttonVariants({ variant: "outline" })} to={home(user.role)}>На главный экран</Link>}>
        Этот экран недоступен для вашей роли.
      </EmptyState>
    </Panel>
  );
}

export function App({ onSignOut, sessionKey }: { onSignOut: () => void; sessionKey: readonly ["session"] }) {
  const client = useQueryClient();
  const location = useLocation();
  const session = useQuery({
    queryKey: sessionKey,
    queryFn: async ({ signal }) => {
      try {
        return await read<Session>("/session", signal);
      } catch (error) {
        if (error instanceof ApiError && error.code === "AUTH_REQUIRED") return null;
        throw error;
      }
    },
    staleTime: Infinity,
  });

  if (session.isPending) return <main className="mx-auto mt-12 max-w-md px-4"><Loading label="Проверяем сессию" /></main>;
  if (session.isError) {
    return <main className="mx-auto mt-12 max-w-md px-4"><ErrorBlock error={session.error} title="Не удалось проверить сессию" retry={() => void session.refetch()} /></main>;
  }

  const user = session.data;
  if (!user) {
    if (location.pathname !== "/login") {
      const returnTo = location.pathname === "/" ? undefined : location.pathname + location.search;
      return <Navigate to="/login" replace state={{ returnTo }} />;
    }
    return <Login onLogin={(nextUser) => client.setQueryData(sessionKey, nextUser)} />;
  }

  if (location.pathname === "/login") {
    const returnTo: unknown = location.state?.returnTo;
    const allowedPath = user.role === "OPERATOR" ? /^\/operator\/(?:tasks|incidents|operations)(?:[/?]|$)/ : /^\/(?:tasks|reports\/completed-tasks)(?:[/?]|$)/;
    return <Navigate to={typeof returnTo === "string" && allowedPath.test(returnTo) ? returnTo : home(user.role)} replace />;
  }

  return (
    <Shell key={user.userId} user={user} onSignOut={onSignOut}>
      <Routes>
        <Route index element={<Navigate to={home(user.role)} replace />} />
        <Route path="/tasks" element={<RoleScreen role="INITIATOR" user={user}><TaskList userId={user.userId} /></RoleScreen>} />
        <Route path="/tasks/new" element={<RoleScreen role="INITIATOR" user={user}><NewTask userId={user.userId} /></RoleScreen>} />
        <Route path="/tasks/:taskId" element={<RoleScreen role="INITIATOR" user={user}><TaskDetails userId={user.userId} /></RoleScreen>} />
        <Route path="/reports/completed-tasks" element={<RoleScreen role="INITIATOR" user={user}><Report userId={user.userId} /></RoleScreen>} />
        <Route path={operatorTasksPath} element={<RoleScreen role="OPERATOR" user={user}><OperatorTasks userId={user.userId} /></RoleScreen>} />
        <Route path={`${operatorOperationPath}/:operationId`} element={<RoleScreen role="OPERATOR" user={user}><OperatorOperation userId={user.userId} /></RoleScreen>} />
        <Route path="/operator/incidents/:incidentId?" element={<RoleScreen role="OPERATOR" user={user}><Operator userId={user.userId} /></RoleScreen>} />
        <Route path="*" element={<Panel><EmptyState title="Страница не найдена" action={<Link className={buttonVariants({ variant: "outline" })} to={home(user.role)}>На главный экран</Link>}>Проверьте адрес страницы.</EmptyState></Panel>} />
      </Routes>
    </Shell>
  );
}
