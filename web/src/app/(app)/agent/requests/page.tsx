"use client";

import Link from "next/link";
import { useState } from "react";
import { useSWRConfig } from "swr";
import { AgentGate } from "@/components/agent";
import { Button, Card, EmptyState, ErrorNote, Field, Loading, PageHeader, StatusBadge } from "@/components/ui";
import { api } from "@/lib/api";
import { formatDate, formatDateTime, formatMoney } from "@/lib/format";
import { useAgentLoanRequests } from "@/lib/hooks";
import type { AgentLoanRequest } from "@/lib/types";
import { useAmountInput } from "@/lib/use-amount-input";

/** Customers who chose this agent for a loan. Each becomes an offer the customer accepts, or is declined. */
export default function LoanRequestsPage() {
  return (
    <AgentGate title="Loan requests">
      {() => (
        <>
          <PageHeader title="Loan requests" description="Customers who asked you for a loan. Make them an offer or decline." />
          <div className="space-y-6">
            <Open />
            <Recent />
          </div>
        </>
      )}
    </AgentGate>
  );
}

function Open() {
  const { data, error, isLoading } = useAgentLoanRequests("PENDING");
  return (
    <Card>
      <h2 className="mb-2 font-semibold">Waiting for you</h2>
      {isLoading ? (
        <Loading />
      ) : error ? (
        <ErrorNote error={error} />
      ) : !data?.length ? (
        <EmptyState title="No open requests">When a customer asks you for a loan, it shows up here.</EmptyState>
      ) : (
        <ul className="divide-y divide-border">
          {data.map((r) => <OpenRequest key={r.id} request={r} />)}
        </ul>
      )}
    </Card>
  );
}

function OpenRequest({ request: r }: { request: AgentLoanRequest }) {
  const { mutate } = useSWRConfig();
  const [busy, setBusy] = useState<"offer" | "decline" | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [lower, setLower] = useState(false);
  const canOfferFull = r.maxOffer !== null && r.maxOffer.minor >= r.principal.minor;
  const principalInput = useAmountInput(r.principal.currency, { name: "principal", max: r.maxOffer ?? undefined });

  async function act(action: "offer" | "decline", principal?: string) {
    setBusy(action);
    setError(null);
    try {
      await api(`/agents/me/loan-requests/${r.id}/${action}`, {
        method: "POST",
        body: action === "offer" && principal !== undefined ? { principal } : undefined,
      });
      void mutate((k) => typeof k === "string" && k.includes("/agents/me"));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(null);
    }
  }

  return (
    <li className="space-y-3 py-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0">
          <p className="font-medium">{r.borrowerName ?? r.borrower}</p>
          <p className="text-xs text-muted">
            {r.borrower}
            {r.borrowerPhone ? ` · +${r.borrowerPhone}` : ""} · asked {formatDateTime(r.requestedAt)}
          </p>
        </div>
        <div className="text-right">
          <p className="tabular font-semibold">{formatMoney(r.principal)}</p>
          <p className="text-xs text-muted">{r.productName}</p>
        </div>
      </div>
      {r.maxOffer === null ? (
        <p className="text-sm text-danger">You can&apos;t offer this customer a loan right now. Decline the request so they can ask another agent.</p>
      ) : !canOfferFull ? (
        <p className="text-sm text-warning">You can offer up to {formatMoney(r.maxOffer)} (your lending limit or theirs has changed).</p>
      ) : null}
      <p className="text-xs text-muted">Open until {formatDateTime(r.expiresAt)}. The customer reviews the full cost before accepting.</p>

      {lower && r.maxOffer ? (
        <form
          className="flex flex-wrap items-end gap-3"
          onSubmit={(e) => {
            e.preventDefault();
            const principal = principalInput.read(new FormData(e.currentTarget));
            if (principal) void act("offer", principal.decimal);
          }}
        >
          <div className="w-44">
            <Field id={`amount-${r.id}`} label={`Amount (${r.principal.currency})`} {...principalInput.field} />
          </div>
          <Button type="submit" busy={busy === "offer"} disabled={busy !== null}>Offer this amount</Button>
          <Button type="button" variant="ghost" onClick={() => setLower(false)}>Back</Button>
        </form>
      ) : (
        <div className="flex flex-wrap gap-3">
          {canOfferFull && (
            <Button busy={busy === "offer"} disabled={busy !== null} onClick={() => act("offer")}>
              Offer {formatMoney(r.principal)}
            </Button>
          )}
          {r.maxOffer !== null && (
            <Button variant="secondary" disabled={busy !== null} onClick={() => setLower(true)}>Offer less</Button>
          )}
          <Button variant="secondary" busy={busy === "decline"} disabled={busy !== null} onClick={() => act("decline")}>Decline</Button>
        </div>
      )}
      <ErrorNote error={error} />
    </li>
  );
}

const LABELS: Record<string, string> = { OFFERED: "Offered", DECLINED: "Declined", CANCELLED: "Cancelled by customer", EXPIRED: "Expired" };

function Recent() {
  const { data } = useAgentLoanRequests("ALL");
  const closed = data?.filter((r) => r.status !== "PENDING") ?? [];
  if (!closed.length) return null;
  return (
    <Card>
      <h2 className="mb-2 font-semibold">Last 30 days</h2>
      <ul className="divide-y divide-border">
        {closed.map((r) => (
          <li key={r.id} className="flex items-center gap-4 py-3">
            <div className="min-w-0 flex-1">
              <p className="font-medium">{r.borrowerName ?? r.borrower}</p>
              <p className="text-xs text-muted">{r.productName} · {formatDate(r.requestedAt)}</p>
            </div>
            <p className="tabular text-sm">{formatMoney(r.principal)}</p>
            <StatusBadge status={r.status === "CANCELLED" || r.status === "EXPIRED" ? "NEUTRAL" : r.status} label={LABELS[r.status]} />
          </li>
        ))}
      </ul>
      <p className="mt-3 text-sm">
        <Link href="/agent/loans?filter=OFFERED" className="font-medium text-brand">See open offers in the loan book</Link>
      </p>
    </Card>
  );
}
