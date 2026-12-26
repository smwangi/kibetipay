"use client";

import Link from "next/link";
import { useState, type SubmitEvent } from "react";
import { useSWRConfig } from "swr";
import { Button, Card, Dl, ErrorNote, Field, Loading, Notice, PageHeader } from "@/components/ui";
import { api } from "@/lib/api";
import { formatDateTime, formatMoney, formatPercentBps } from "@/lib/format";
import { useLoanAgents, useLoanLimits, useLoanProducts, useMyLoanRequests } from "@/lib/hooks";
import type { CustomerLoanRequest } from "@/lib/types";
import { useAmountInput } from "@/lib/use-amount-input";

/**
 * The customer asks an agent of their choice for a loan, within their own limit. The agent makes
 * the offer; the customer then sees the full cost and accepts or declines it.
 */
export default function RequestLoanPage() {
  const { data: limits, error, isLoading } = useLoanLimits();
  const { data: requests } = useMyLoanRequests();
  const waiting = requests?.find((r) => r.status === "PENDING");

  return (
    <>
      <PageHeader title="Request a loan" description="Choose an amount within your limit and the agent you'd like to arrange it." />
      {isLoading ? (
        <Card className="max-w-lg"><Loading /></Card>
      ) : error ? (
        <Card className="max-w-lg"><ErrorNote error={error} /></Card>
      ) : waiting ? (
        <Card className="max-w-lg space-y-4">
          <Notice tone="info">
            Your request to <strong>{waiting.agentName}</strong> for {formatMoney(waiting.principal)} is waiting for them. You can
            ask another agent after you cancel it.
          </Notice>
          <Link href="/loans" className="font-medium text-brand">Back to loans</Link>
        </Card>
      ) : !limits?.eligible ? (
        <Card className="max-w-lg space-y-4">
          <Notice tone="warning">{limits?.message ?? "You can't borrow right now."}</Notice>
          <Link href="/loans" className="font-medium text-brand">Back to loans</Link>
        </Card>
      ) : (
        <RequestForm limits={limits.products} limitMessage={limits.message} />
      )}
    </>
  );
}

function RequestForm({ limits, limitMessage }: { limits: NonNullable<ReturnType<typeof useLoanLimits>["data"]>["products"]; limitMessage: string | null }) {
  const { data: products } = useLoanProducts();
  const { data: agents, isLoading: agentsLoading } = useLoanAgents();
  const { mutate } = useSWRConfig();
  const [code, setCode] = useState("");
  const [picked, setPicked] = useState("");
  const [remember, setRemember] = useState<boolean | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [sent, setSent] = useState<CustomerLoanRequest | null>(null);

  const limit = limits.find((l) => l.code === code) ?? limits[0];
  const principalInput = useAmountInput(limit?.max.currency, { name: "principal", min: limit?.min, max: limit?.max });
  const product = products?.find((p) => p.code === limit?.code);
  const preferred = agents?.find((a) => a.preferred);
  // The preferred agent is filled in first; picking another one is always allowed.
  const agentId = picked || preferred?.id || "";
  const agent = agents?.find((a) => a.id === agentId);
  // Offer to remember the chosen agent unless it already is the preferred one. Ticked by default
  // only when there's no preferred agent yet, so an existing choice is never replaced silently.
  const canRemember = Boolean(agent && !agent.preferred);
  const rememberAgent = canRemember && (remember ?? !preferred);

  async function onSubmit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!limit || !agent) return;
    const principal = principalInput.read(new FormData(event.currentTarget));
    if (!principal) return;
    setBusy(true);
    setError(null);
    try {
      const created = await api<CustomerLoanRequest>("/loans/requests", {
        method: "POST",
        body: { agentId: agent.id, productCode: limit.code, principal: principal.decimal, rememberAgent },
      });
      setSent(created);
      void mutate((k) => typeof k === "string" && (k.startsWith("/loans") || k.includes("/notifications")));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  if (sent) {
    return (
      <Card className="max-w-lg space-y-4">
        <Notice tone="success">
          Request sent to <strong>{sent.agentName}</strong>: a {sent.productName} of {formatMoney(sent.principal)}. When they make
          you an offer, it appears under Loans for you to review. They have until {formatDateTime(sent.expiresAt)}.
        </Notice>
        <Link href="/loans" className="font-medium text-brand">Back to loans</Link>
      </Card>
    );
  }

  return (
    <Card className="max-w-lg">
      <form onSubmit={onSubmit} className="space-y-5">
        <div className="rounded-xl bg-surface-2 px-4 py-3 text-sm">
          <p className="mb-1 font-medium">You can borrow</p>
          <ul className="space-y-1">
            {limits.map((l) => (
              <li key={l.code} className="flex justify-between gap-4">
                <span>{l.name}</span>
                <span className="tabular shrink-0 whitespace-nowrap font-medium">up to {formatMoney(l.max)}</span>
              </li>
            ))}
          </ul>
          {limitMessage && <p className="mt-2 text-muted">{limitMessage}</p>}
        </div>

        <div className="space-y-1.5">
          <label htmlFor="product" className="block text-sm font-medium">Product</label>
          <select
            id="product"
            value={limit?.code ?? ""}
            onChange={(e) => setCode(e.target.value)}
            className="h-11 w-full rounded-xl border border-border bg-surface px-3 text-base outline-none focus:border-brand focus:ring-2 focus:ring-brand-soft"
          >
            {limits.map((l) => <option key={l.code} value={l.code}>{l.name}</option>)}
          </select>
        </div>
        {limit && (
          <>
            {product && (
              <Dl
                items={[
                  ["Term", `${product.tenorDays} days, ${product.installments} instalment${product.installments === 1 ? "" : "s"}`],
                  ["Interest", `${formatPercentBps(product.interestBps)} flat`],
                  ["Fee", formatPercentBps(product.feeBps)],
                ]}
              />
            )}
            <Field
              key={limit.code}
              id="principal"
              {...principalInput.field}
              label={`Amount (${limit.max.currency})`}
              hint={`${formatMoney(limit.min)} to ${formatMoney(limit.max)}. You'll see the full cost in the offer before you accept.`}
            />
          </>
        )}

        <div className="space-y-1.5">
          <label htmlFor="agent" className="block text-sm font-medium">Agent</label>
          <select
            id="agent"
            required
            value={agentId}
            onChange={(e) => setPicked(e.target.value)}
            disabled={agentsLoading}
            className="h-11 w-full rounded-xl border border-border bg-surface px-3 text-base outline-none focus:border-brand focus:ring-2 focus:ring-brand-soft"
          >
            <option value="" disabled>{agentsLoading ? "Loading agents…" : "Choose an agent"}</option>
            {agents?.map((a) => (
              <option key={a.id} value={a.id}>{a.name}{a.preferred ? " (your agent)" : ""} · {a.region} · {a.code}</option>
            ))}
          </select>
          <p className="text-sm text-muted">
            The agent you choose can see how much you can borrow while your request is open, so they can make you an offer.
          </p>
          {canRemember && (
            <label className="flex items-center gap-2 pt-1 text-sm">
              <input
                type="checkbox"
                checked={rememberAgent}
                onChange={(e) => setRemember(e.target.checked)}
                className="size-4 accent-brand"
              />
              {preferred ? `Make ${agent?.name} my agent instead of ${preferred.name}` : `Remember ${agent?.name} as my agent`}
            </label>
          )}
        </div>

        <ErrorNote error={error} />
        <Button type="submit" busy={busy} disabled={!limit || !agent}>Send request</Button>
      </form>
    </Card>
  );
}
