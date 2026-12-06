import { createRoot } from "react-dom/client";
import { BrowserRouter } from "react-router";
import { MutationCache, QueryCache, QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ApiError, resetCsrf } from "@/api";
import { App } from "@/app";
import "@fontsource-variable/dm-sans";
import "@fontsource-variable/inter";
import "@fontsource-variable/geist-mono";
import "./style.css";

const sessionKey = ["session"] as const;

function clearSession() {
  resetCsrf();
  queryClient.setQueryData(sessionKey, null);
  queryClient.removeQueries({ queryKey: ["user"] });
}

function handleAuthError(error: unknown) {
  if (error instanceof ApiError && error.code === "AUTH_REQUIRED") clearSession();
}

const queryClient = new QueryClient({
  queryCache: new QueryCache({ onError: handleAuthError }),
  mutationCache: new MutationCache({ onError: handleAuthError }),
  defaultOptions: { queries: { retry: false } },
});

createRoot(document.getElementById("root")!).render(
  <QueryClientProvider client={queryClient}>
    <BrowserRouter>
      <App onSignOut={clearSession} sessionKey={sessionKey} />
    </BrowserRouter>
  </QueryClientProvider>,
);
