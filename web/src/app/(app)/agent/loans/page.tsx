"use client";

import { useRouter, useSearchParams } from "next/navigation";
import { Suspense, useState, type SubmitEvent } from "react";
import { useSWRConfig } from "swr";
import { AgentGate } from "@/components/agent";
import { Button, Card, cn, EmptyState, ErrorNote, Loading, Notice, PageHeader, StatusBadge } from "@/components/ui";
import { api, newIdempotencyKey } from "@/lib/api";
import { formatAmount, formatDate, formatMoney } from "@/lib/format";
import { useAgentNetwork, useLoanBook } from "@/lib/hooks";
import type { BookFilter, BookLoan, RepaymentReceipt } from "@/lib/types";

const FILTERS: [BookFilter, string][] = [
  ["ALL", "All"],
  ["OVERDUE", "Overdue"],
  ["ACTIVE", "Active"],
  ["OFFERED", "Offered"],
  ["PENDING", "Awaiting decision"],
  ["DEFAULTED", "Defaulted"],
  ["REPAID", "Repaid"],
  ["DECLINED", "Declined"],
];

export default function LoanBookPage() {
  return (
    <AgentGate title="Loan book">
      {() => (
        <>
          <PageHeader title="Loan book" description="Every loan made by you and your sub-agents, newest first." />
          <Suspense fallback={<Card><Loading /></Card>}>
            <Book />
          </Suspense>
        </>
      )}
    </AgentGate>
  );
}

/** Filter and agent live in the URL so the overview can link straight to "overdue" or one sub-agent. */
function Book() {
  const router = useRouter();
  const params = useSearchParams();
  const filter = (FILTERS.find(([f]) => f === params.get("filter"))?.[0] ?? "ALL") as BookFilter;
  const agentId = params.get("agentId") ?? undefined;
  const { data: network } = useAgentNetwork();
  const book = useLoanBook(filter, agentId);

  function update(next: Record<string, string | undefined>) {
    const query = new URLSearchParams(params.toString());
    for (const [key, value] of Object.entries(next)) {
      if (value) query.set(key, value);
      else query.delete(key);
    }
    router.replace(`/agent/loans?${query}`, { scroll: false });
  }

  return (
    <>
      <div className="mb-4 flex flex-wrap items-center gap-3">
        <div role="tablist" aria-label="Loan status" className="flex flex-wrap gap-1 rounded-xl border border-border bg-surface p-1 text-sm">
          {FILTERS.map(([value, label]) => (
            <button
              key={value}
              role="tab"
              aria-selected={filter === value}
              onClick={() => update({ filter: value === "ALL" ? undefined : value })}
              className={cn("rounded-lg px-3 py-1.5 font-medium", filter === value ? "bg-brand text-on-brand" : "text-muted hover:text-text")}
            >
              {label}
            </button>
          ))}
        </div>
        {network && network.length > 1 && (
          <>
            <label htmlFor="agent" className="sr-only">Agent</label>
            <select
              id="agent"
              value={agentId ?? ""}
              onChange={(e) => update({ agentId: e.target.value || undefined })}
              className="h-10 rounded-xl border border-border bg-surface px-3 text-sm outline-none focus:border-brand focus:ring-2 focus:ring-brand-soft"
            >
              <option value="">Whole network</option>
              {network.map((r) => (
                <option key={r.agent.id} value={r.agent.id}>
                  {r.agent.you ? `You (${r.agent.code})` : `${r.agent.displayName} (${r.agent.code})`}
                </option>
              ))}
            </select>
          </>
        )}
      </div>

      <Card flush>
        {book.isLoading ? (
          <div className="px-5"><Loading /></div>
        ) : book.error ? (
          <div className="p-5"><ErrorNote error={book.error} /></div>
        ) : !book.items.length ? (
          <div className="p-5">
            <EmptyState title={filter === "OVERDUE" ? "No overdue loans" : "No loans here"}>
              {filter === "OVERDUE" ? "Every borrower in this view is up to date." : "Try another filter, or make a new offer."}
            </EmptyState>
          </div>
        ) : (
          <>
            <ul className="divide-y divide-border">
              {book.items.map((loan) => <LoanRow key={loan.id} loan={loan} showAgent={!agentId && (network?.length ?? 0) > 1} />)}
            </ul>
            {book.hasMore && (
              <div className="flex justify-center border-t border-border p-4">
                <Button variant="secondary" busy={book.isLoadingMore} onClick={book.loadMore}>Load more</Button>
              </div>
            )}
          </>
        )}
      </Card>
    </>
  );
}

function LoanRow({ loan, showAgent }: { loan: BookLoan; showAgent: boolean }) {
  const [collecting, setCollecting] = useState(false);
  const canCollect = loan.status === "ACTIVE" || loan.status === "DEFAULTED";
  return (
    <li className="px-5 py-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0">
          <p className="font-medium">
            {loan.borrowerId}
            <span className="ml-2 align-middle">
              <StatusBadge status={loan.overdue ? "OVERDUE" : loan.status} label={loan.overdue ? `${loan.daysPastDue} days overdue` : undefined} />
            </span>
          </p>
          <p className="text-xs text-muted">
            {loan.product} · {formatMoney(loan.principal)} · applied {formatDate(loan.appliedAt)}
            {showAgent && ` · ${loan.agent.you ? "your loan" : `by ${loan.agent.displayName}`}`}
          </p>
        </div>
        <div className="text-right">
          {canCollect && <p className="tabular font-semibold">{formatMoney(loan.outstanding)} <span className="text-xs font-normal text-muted">outstanding</span></p>}
          {canCollect && loan.nextDueDate && <p className="text-xs text-muted">Next due {formatDate(loan.nextDueDate)}</p>}
        </div>
      </div>
      {canCollect && (
        <div className="mt-2">
          {collecting ? (
            <CashCollection loan={loan} onDone={() => setCollecting(false)} />
          ) : (
            <button onClick={() => setCollecting(true)} className="text-sm font-medium text-brand">Record cash repayment</button>
          )}
        </div>
      )}
    </li>
  );
}

/**
 * Cash the borrower handed to the agent: the agent's float wallet is debited and the loan credited.
 * One idempotency key per form, so a retry never collects twice.
 */
function CashCollection({ loan, onDone }: { loan: BookLoan; onDone: () => void }) {
  const { mutate } = useSWRConfig();
  const [key] = useState(newIdempotencyKey);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [receipt, setReceipt] = useState<RepaymentReceipt | null>(null);

  async function onSubmit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    const amount = Number(new FormData(event.currentTarget).get("amount"));
    setBusy(true);
    setError(null);
    try {
      setReceipt(await api<RepaymentReceipt>("/agents/me/collections", {
        method: "POST",
        idempotencyKey: key,
        body: { loanId: loan.id, amount },
      }));
      void mutate((k) => typeof k === "string" && (k.includes("/agents/me") || k.includes("/wallets")));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  if (receipt) {
    return (
      <Notice tone="success">
        Recorded {formatAmount(receipt.paid, loan.principal.currency)} from {loan.borrowerId}.{" "}
        {receipt.loanClosed
          ? "The loan is now fully repaid."
          : `Outstanding immediately after this payment: ${formatAmount(receipt.outstanding, loan.principal.currency)}.`}{" "}
        <button onClick={onDone} className="font-semibold underline">Done</button>
      </Notice>
    );
  }
  return (
    <form onSubmit={onSubmit} className="flex flex-wrap items-end gap-2 rounded-xl bg-surface-2 p-3">
      <div className="space-y-1">
        <label htmlFor={`amount-${loan.id}`} className="block text-xs font-medium">Cash received ({loan.principal.currency})</label>
        <input
          id={`amount-${loan.id}`}
          name="amount"
          type="number"
          min="1"
          step="0.01"
          required
          className="h-10 w-40 rounded-xl border border-border bg-surface px-3 text-sm outline-none focus:border-brand focus:ring-2 focus:ring-brand-soft"
        />
      </div>
      <Button type="submit" busy={busy}>Record</Button>
      <Button type="button" variant="ghost" onClick={onDone}>Cancel</Button>
      <p className="w-full text-xs text-muted">This takes the amount from your float wallet and pays it into the loan.</p>
      {error ? <div className="w-full"><ErrorNote error={error} /></div> : null}
    </form>
  );
}
