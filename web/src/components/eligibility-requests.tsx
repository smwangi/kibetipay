"use client";

import { useState } from "react";
import { api } from "@/lib/api";
import { formatDateTime, formatMoney } from "@/lib/format";
import { useEligibilityRequests } from "@/lib/hooks";
import type { CustomerEligibilityRequest } from "@/lib/types";
import { Button, Card, ErrorNote } from "./ui";

/**
 * Agents asking to see how much the customer can borrow, and agents who already can. Shown only
 * when there is something to answer or to withdraw.
 */
export function EligibilityRequests() {
  const { data, mutate } = useEligibilityRequests();
  if (!data?.length) return null;
  return (
    <Card>
      <h2 className="mb-1 font-semibold">Loan limit requests</h2>
      <p className="mb-3 text-sm text-muted">
        An agent who can see your limit sees only the most you can borrow on each loan product. They don&apos;t see your
        balance, your transactions or, if you can&apos;t borrow, the reason.
      </p>
      <ul className="divide-y divide-border">
        {data.map((r) => <Request key={r.id} request={r} onChanged={() => void mutate()} />)}
      </ul>
    </Card>
  );
}

function Request({ request: r, onChanged }: { request: CustomerEligibilityRequest; onChanged: () => void }) {
  const [busy, setBusy] = useState<"allow" | "deny" | null>(null);
  const [error, setError] = useState<unknown>(null);

  async function answer(action: "allow" | "deny") {
    setBusy(action);
    setError(null);
    try {
      await api(`/loans/eligibility-checks/${r.id}/${action}`, { method: "POST" });
      onChanged();
    } catch (e) {
      setError(e);
    } finally {
      setBusy(null);
    }
  }

  const agent = <strong>{r.agentName}</strong>;

  return (
    <li className="space-y-3 py-4 first:pt-1 last:pb-1">
      {r.status === "PENDING" ? (
        <>
          <p>
            {agent} <span className="text-muted">({r.agentCode})</span> wants to see how much you can borrow, so they can offer
            you a loan.
          </p>
          <p className="text-xs text-muted">
            If you allow it, they can see your limit for 24 hours. Answer by {formatDateTime(r.respondBy)}.
          </p>
          <div className="flex flex-wrap gap-3">
            <Button busy={busy === "allow"} disabled={busy !== null} onClick={() => answer("allow")}>Allow</Button>
            <Button variant="secondary" busy={busy === "deny"} disabled={busy !== null} onClick={() => answer("deny")}>Deny</Button>
          </div>
        </>
      ) : (
        <>
          <p>
            {agent} can see your borrowing limit{r.accessUntil ? ` until ${formatDateTime(r.accessUntil)}` : ""}.
          </p>
          {r.eligibility && (
            <div className="rounded-xl bg-surface-2 px-4 py-3 text-sm">
              {r.eligibility.products.length > 0 && (
                <ul className="space-y-1">
                  {r.eligibility.products.map((p) => (
                    <li key={p.code} className="flex justify-between gap-4">
                      <span>{p.name}</span>
                      <span className="tabular shrink-0 whitespace-nowrap font-medium">up to {formatMoney(p.max)}</span>
                    </li>
                  ))}
                </ul>
              )}
              {r.eligibility.message && (
                <p className={r.eligibility.products.length > 0 ? "mt-2 text-muted" : ""}>{r.eligibility.message}</p>
              )}
            </div>
          )}
          <Button variant="secondary" busy={busy === "deny"} onClick={() => answer("deny")}>Withdraw permission</Button>
        </>
      )}
      <ErrorNote error={error} />
    </li>
  );
}
