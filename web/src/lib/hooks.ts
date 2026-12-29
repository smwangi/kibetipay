"use client";

import { useEffect, useState } from "react";
import useSWR, { type SWRConfiguration } from "swr";
import useSWRInfinite from "swr/infinite";
import { ApiError, fetcher } from "./api";
import { clearOtherPayment, interruptPayment } from "./payment-recovery";
import type {
  Agent,
  AgentOverview,
  AgentPerformance,
  AnomalyAlert,
  BookFilter,
  BookLoan,
  Commission,
  CollectionView,
  LoanDetail,
  LoanOffer,
  LoanProduct,
  LoanSummary,
  Notification,
  Page,
  SpendingSummary,
  StatementLine,
  Transfer,
  Wallet,
  WalletSummary,
  AgentEligibilityCheck,
  CustomerEligibilityRequest,
  CustomerMe,
  LookupResult,
  AgentLoanRequest,
  AgentOption,
  CustomerLoanRequest,
  LoanLimits,
} from "./types";

function useApi<T>(path: string | null, config?: SWRConfiguration<T, ApiError>) {
  return useSWR<T, ApiError>(path, fetcher<T>, { revalidateOnFocus: true, ...config });
}

/** The signed-in username (from the web session, not the backend). */
export function useMe() {
  return useSWR("/api/session", async (url: string) => {
    const response = await fetch(url);
    if (!response.ok) {
      if (response.status === 401) interruptPayment();
      throw new ApiError(response.status, "Not signed in");
    }
    const session: { username: string; paymentScope: string } = await response.json();
    clearOtherPayment(session.paymentScope);
    return session;
  });
}

/** `error.status === 404` means the user has not opened a wallet yet. */
export const useWallet = () => useApi<Wallet>("/wallets/me", { shouldRetryOnError: false });
export const useTopUpCapabilities = () =>
  useApi<{ mobileMoneyEnabled: boolean; simulatedDepositEnabled: boolean }>("/wallets/me/top-up-capabilities");
/** The platform operating currency, as shown on the wallet. Some API amounts omit the currency. */
export function useCurrency(): string | undefined {
  return useWallet().data?.balance.currency;
}
/** Inclusive dates (yyyy-MM-dd, Nairobi time). Omit either end for an open range. */
export type DateRange = { from?: string; to?: string };

/**
 * A newest-first history the user can page through with "Load more". Each page asks for the
 * rows strictly older than the previous page's last row (keyset cursor), so nothing is skipped
 * or repeated when new rows arrive.
 */
export function usePagedHistory<T>(path: string, range: DateRange = {}, pageSize = 25) {
  return usePaged<T>(path, { from: range.from, to: range.to }, pageSize);
}

/** Cursor paging for any `Page<T>` endpoint; `params` (undefined values dropped) go on every page. */
export function usePaged<T>(path: string, params: Record<string, string | undefined> = {}, pageSize = 25) {
  const result = useSWRInfinite<Page<T>, ApiError>(
    (index, previous: Page<T> | null) => {
      if (previous && !previous.nextCursor) return null;
      const query = new URLSearchParams({ limit: String(pageSize) });
      for (const [key, value] of Object.entries(params)) {
        if (value) query.set(key, value);
      }
      if (previous?.nextCursor) query.set("cursor", previous.nextCursor);
      return `${path}?${query}`;
    },
    fetcher<Page<T>>,
    { revalidateFirstPage: true, revalidateOnFocus: true },
  );
  const pages = result.data ?? [];
  const last = pages.at(-1);
  return {
    items: pages.flatMap((p) => p.items),
    error: result.error,
    isLoading: result.isLoading,
    isLoadingMore: result.isValidating && result.size > pages.length,
    hasMore: Boolean(last?.nextCursor),
    loadMore: () => result.setSize(result.size + 1),
  };
}

export const useStatementHistory = (range?: DateRange) => usePagedHistory<StatementLine>("/wallets/me/statement", range);
export const useTransferHistory = (range?: DateRange) => usePagedHistory<Transfer>("/transfers", range);
export const useTopUpHistory = (range?: DateRange) => usePagedHistory<CollectionView>("/mobile-money/collections", range);

/** Just the newest few rows, for summaries such as the home dashboard. */
export const useTransfers = (limit = 20) => useApi<Page<Transfer>>(`/transfers?limit=${limit}`);
export const useTopUps = (limit = 5) => useApi<Page<CollectionView>>(`/mobile-money/collections?limit=${limit}`);
export const useWalletSummary = (days = 30) => useApi<WalletSummary>(`/wallets/me/summary?days=${days}`);
export const useTransfer = (id: string | null, refreshInterval?: number | ((latest?: Transfer) => number)) =>
  useApi<Transfer>(id ? `/transfers/${id}` : null, { refreshInterval });
export const useNotifications = () => useApi<Notification[]>("/notifications", { refreshInterval: 30_000 });
export const useLoans = () => useApi<LoanSummary[]>("/loans");
export const useLoan = (id: string) => useApi<LoanDetail>(`/loans/${id}`);
export const useLoanOffer = (id: string | null) =>
  useApi<LoanOffer>(id ? `/loans/${id}/offer` : null, { shouldRetryOnError: false });
export const useLoanProducts = () => useApi<LoanProduct[]>("/loans/products", { revalidateOnFocus: false });
export const useSpending = (month?: string) =>
  useApi<SpendingSummary>(`/insights/me${month ? `?month=${month}` : ""}`);
export const useAnomalies = () => useApi<AnomalyAlert[]>("/anomalies/me");

// ---------- Agent portal ----------

/** The caller's agent record; an error (not_an_agent) means a customer-only account. */
export const useAgent = () => useApi<Agent>("/agents/me", { shouldRetryOnError: false, revalidateOnFocus: false });
export const useAgentOverview = (days = 30) => useApi<AgentOverview>(`/agents/me/overview?days=${days}`);
export const useAgentNetwork = (days = 30) => useApi<AgentPerformance[]>(`/agents/me/network/performance?days=${days}`);
export const useAgentCommissions = () => useApi<Commission[]>("/agents/me/commissions");
/** One eligibility check; polls while the customer hasn't answered yet. */
export const useEligibilityCheck = (id: string | null) =>
  useApi<AgentEligibilityCheck>(id ? `/agents/me/eligibility-checks/${id}` : null, {
    refreshInterval: (latest) => (latest?.status === "PENDING" ? 3_000 : 0),
  });
/** Customers' loan requests to this agent: open ones, or ALL (includes the last 30 days' closed ones). */
export const useAgentLoanRequests = (status: "PENDING" | "ALL" = "PENDING") =>
  useApi<AgentLoanRequest[]>(`/agents/me/loan-requests?status=${status}`, { refreshInterval: 30_000 });
export const useLoanBook = (filter: BookFilter, agentId?: string) =>
  usePaged<BookLoan>("/agents/me/loans", { filter, agentId });

/** Agents waiting for the customer's answer, and agents who can currently see their limit. */
export const useEligibilityRequests = () =>
  useApi<CustomerEligibilityRequest[]>("/loans/eligibility-checks", { refreshInterval: 15_000 });

/** The signed-in user's name and phone, when on file. */
export const useCustomerMe = () => useApi<CustomerMe>("/customers/me", { revalidateOnFocus: false });

function useDebounced<T>(value: T, ms: number): T {
  const [debounced, setDebounced] = useState(value);
  useEffect(() => {
    const timer = setTimeout(() => setDebounced(value), ms);
    return () => clearTimeout(timer);
  }, [value, ms]);
  return debounced;
}

/**
 * Confirms who a typed phone number or username belongs to, 300 ms after typing stops. Matches the
 * exact value only (no suggestions), so it confirms someone the user already knows. `person` is set
 * only for a customer with a wallet who isn't the caller: enable the action only then.
 */
export function usePersonLookup(text: string) {
  const typed = text.trim();
  const query = useDebounced(typed, 300);
  const key = query.length >= 3 ? `/customers/lookup?q=${encodeURIComponent(query)}` : null;
  const { data, error, isLoading } = useApi<LookupResult>(key, {
    revalidateOnFocus: false,
    shouldRetryOnError: false,
    dedupingInterval: 60_000,
  });
  const settled = typed === query && key !== null;
  const result = settled ? data : undefined;
  return {
    /** Fewer than 3 characters: nothing is looked up yet. */
    tooShort: typed.length < 3,
    checking: typed.length >= 3 && (!settled || isLoading),
    result,
    error: settled ? error : undefined,
    person: result?.match === "FOUND" ? result : null,
  };
}

// ---------- Customer loan requests ----------

export const useLoanLimits = () => useApi<LoanLimits>("/loans/limits");
export const useLoanAgents = () => useApi<AgentOption[]>("/loans/agents", { revalidateOnFocus: false });
/** The customer's preferred agent; undefined when none is set (the API answers 204). */
export const usePreferredAgent = () => useApi<AgentOption | undefined>("/loans/preferred-agent");
export const useMyLoanRequests = () => useApi<CustomerLoanRequest[]>("/loans/requests");
