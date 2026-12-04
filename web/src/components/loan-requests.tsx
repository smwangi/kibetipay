"use client";

import Link from "next/link";
import { useState } from "react";
import { useSWRConfig } from "swr";
import { api } from "@/lib/api";
import { formatDate, formatDateTime, formatMoney } from "@/lib/format";
import { useMyLoanRequests } from "@/lib/hooks";
import type { CustomerLoanRequest, LoanRequestStatus } from "@/lib/types";
import { Button, Card, ErrorNote, StatusBadge } from "./ui";

const LABELS: Record<LoanRequestStatus, string> = {
  PENDING: "Waiting for agent",
  OFFERED: "Offer made",
  DECLINED: "Declined by agent",
  CANCELLED: "Cancelled",
  EXPIRED: "Expired",
};

/** The customer's recent loan requests; hidden until they've made one. */
export function MyLoanRequests() {
  const { data } = useMyLoanRequests();
  const recent = data?.slice(0, 5) ?? [];
  if (!recent.length) return null;
  return (
    <Card>
      <h2 className="mb-2 font-semibold">Your loan requests</h2>
      <ul className="divide-y divide-border">
        {recent.map((r) => <RequestRow key={r.id} request={r} />)}
      </ul>
    </Card>
  );
}

function RequestRow({ request: r }: { request: CustomerLoanRequest }) {
  const { mutate } = useSWRConfig();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);

  async function cancel() {
    setBusy(true);
    setError(null);
    try {
      await api(`/loans/requests/${r.id}/cancel`, { method: "POST" });
      void mutate((k) => typeof k === "string" && k.startsWith("/loans"));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  return (
    <li className="space-y-2 py-3">
      <div className="flex items-center gap-4">
        <div className="min-w-0 flex-1">
          <p className="font-medium">{r.productName} · <span className="tabular">{formatMoney(r.principal)}</span></p>
          <p className="text-xs text-muted">
            To {r.agentName} · {formatDate(r.requestedAt)}
            {r.status === "PENDING" ? ` · open until ${formatDateTime(r.expiresAt)}` : ""}
          </p>
        </div>
        <StatusBadge status={r.status === "CANCELLED" || r.status === "EXPIRED" ? "NEUTRAL" : r.status} label={LABELS[r.status]} />
      </div>
      {r.status === "PENDING" && <Button variant="secondary" busy={busy} onClick={cancel}>Cancel request</Button>}
      {r.status === "OFFERED" && r.loanId && (
        <Link href={`/loans/${r.loanId}`} className="text-sm font-medium text-brand">Review the offer</Link>
      )}
      <ErrorNote error={error} />
    </li>
  );
}
