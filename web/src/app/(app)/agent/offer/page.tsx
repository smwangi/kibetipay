"use client";

import Link from "next/link";
import { useState, type SubmitEvent } from "react";
import { useSWRConfig } from "swr";
import { AgentGate } from "@/components/agent";
import { Button, Card, Dl, ErrorNote, Field, Loading, Notice, PageHeader } from "@/components/ui";
import { api, newIdempotencyKey } from "@/lib/api";
import { formatMoney, formatPercentBps } from "@/lib/format";
import { useCurrency, useLoanProducts } from "@/lib/hooks";
import type { LoanProduct, OfferCreated } from "@/lib/types";

/**
 * An agent offers a loan to a customer. The customer reviews the terms in their own app and
 * accepts or declines; only acceptance starts the credit decision and disbursement.
 */
export default function NewOfferPage() {
  return (
    <AgentGate title="New loan offer">
      {() => (
        <>
          <PageHeader
            title="New loan offer"
            description="The customer sees the offer in their KibetiPay app and decides whether to accept it."
          />
          <OfferForm />
        </>
      )}
    </AgentGate>
  );
}

function OfferForm() {
  const { data: products, isLoading } = useLoanProducts();
  const currency = useCurrency() ?? "KES";
  const { mutate } = useSWRConfig();
  const [key, setKey] = useState(newIdempotencyKey);
  const [code, setCode] = useState<string>("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [sent, setSent] = useState<{ borrower: string; product: string; amount: string } | null>(null);

  const active = products?.filter((p) => p.active) ?? [];
  const product: LoanProduct | undefined = active.find((p) => p.code === code) ?? active[0];

  async function onSubmit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!product) return;
    const form = new FormData(event.currentTarget);
    const borrower = String(form.get("borrower") ?? "").trim();
    const principal = Number(form.get("principal"));
    setBusy(true);
    setError(null);
    try {
      await api<OfferCreated>("/agents/me/loans", {
        method: "POST",
        idempotencyKey: key,
        body: { borrower, productCode: product.code, principal },
      });
      setSent({ borrower, product: product.name, amount: formatMoney({ minor: Math.round(principal * 100), currency }) });
      void mutate((k) => typeof k === "string" && k.includes("/agents/me"));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  if (isLoading) return <Card><Loading /></Card>;

  if (sent) {
    return (
      <Card className="max-w-lg space-y-4">
        <Notice tone="success">
          Offer sent: a {sent.product} of {sent.amount} for <strong>{sent.borrower}</strong>. They&apos;ll get a notification and
          can accept or decline it in their app.
        </Notice>
        <div className="flex flex-wrap gap-3">
          <Link href="/agent/loans?filter=OFFERED" className="font-medium text-brand">See open offers</Link>
          <button
            onClick={() => {
              setSent(null);
              setKey(newIdempotencyKey());
            }}
            className="font-medium text-brand"
          >
            Make another offer
          </button>
        </div>
      </Card>
    );
  }

  return (
    <Card className="max-w-lg">
      <form onSubmit={onSubmit} className="space-y-5">
        <Field id="borrower" name="borrower" label="Customer's username" required maxLength={64} autoComplete="off"
          hint="They need a KibetiPay wallet and no other open loan or offer." />
        <div className="space-y-1.5">
          <label htmlFor="product" className="block text-sm font-medium">Product</label>
          <select
            id="product"
            value={product?.code ?? ""}
            onChange={(e) => setCode(e.target.value)}
            className="h-11 w-full rounded-xl border border-border bg-surface px-3 text-base outline-none focus:border-brand focus:ring-2 focus:ring-brand-soft"
          >
            {active.map((p) => <option key={p.code} value={p.code}>{p.name}</option>)}
          </select>
        </div>
        {product && (
          <>
            <Dl
              items={[
                ["Term", `${product.tenorDays} days, ${product.installments} instalment${product.installments === 1 ? "" : "s"}`],
                ["Interest", formatPercentBps(product.interestBps)],
                ["Fee", formatPercentBps(product.feeBps)],
                ["Amount", `${formatMoney({ minor: product.minPrincipalMinor, currency })} to ${formatMoney({ minor: product.maxPrincipalMinor, currency })}`],
                ["First loan", `up to ${formatMoney({ minor: product.firstLoanMaxMinor, currency })}`],
              ]}
            />
            <Field
              id="principal"
              name="principal"
              type="number"
              label={`Amount (${currency})`}
              required
              min={product.minPrincipalMinor / 100}
              max={product.maxPrincipalMinor / 100}
              step="0.01"
              hint="A customer's first loan is capped lower; the limit grows as they repay."
            />
          </>
        )}
        <ErrorNote error={error} />
        <Button type="submit" busy={busy} disabled={!product}>Send offer</Button>
      </form>
    </Card>
  );
}
