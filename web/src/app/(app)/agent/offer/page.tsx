"use client";

import Link from "next/link";
import { useState, type SubmitEvent } from "react";
import { useSWRConfig } from "swr";
import { AgentGate } from "@/components/agent";
import { PersonLookupStatus } from "@/components/person-lookup";
import { Button, Card, Dl, ErrorNote, Field, Loading, Notice, PageHeader, Spinner } from "@/components/ui";
import { api, newIdempotencyKey } from "@/lib/api";
import { formatDateTime, formatMoney, formatPercentBps } from "@/lib/format";
import { useEligibilityCheck, useLoanProducts, usePersonLookup } from "@/lib/hooks";
import type { AgentEligibilityCheck, LoanProduct, OfferCreated, ProductLimit } from "@/lib/types";
import { useAmountInput } from "@/lib/use-amount-input";

/**
 * An agent offers a loan to a customer in two steps. First the customer allows the agent to see
 * how much they can borrow; then the agent offers an amount within that limit. The customer still
 * reviews the terms in their own app before anything is decided.
 */
export default function NewOfferPage() {
  return (
    <AgentGate title="New loan offer">
      {() => (
        <>
          <PageHeader
            title="New loan offer"
            description="Ask the customer to share how much they can borrow, then offer an amount within it."
          />
          <OfferFlow />
        </>
      )}
    </AgentGate>
  );
}

function OfferFlow() {
  const [checkId, setCheckId] = useState<string | null>(null);
  const { data: check, error } = useEligibilityCheck(checkId);

  if (!checkId) return <AskForm onAsked={setCheckId} />;
  if (error) {
    return (
      <Card className="max-w-lg space-y-4">
        <ErrorNote error={error} />
        <StartOver onClick={() => setCheckId(null)} />
      </Card>
    );
  }
  if (!check) return <Card className="max-w-lg"><Loading /></Card>;
  return <CheckStep check={check} onAskAgain={setCheckId} onStartOver={() => setCheckId(null)} />;
}

/** Step 1: ask the customer for permission. */
function AskForm({ onAsked }: { onAsked: (id: string) => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [text, setText] = useState("");
  const lookup = usePersonLookup(text);

  async function onSubmit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    const borrower = lookup.person?.userId;
    if (!borrower) return;
    setBusy(true);
    setError(null);
    try {
      const check = await api<AgentEligibilityCheck>("/agents/me/eligibility-checks", { method: "POST", body: { borrower } });
      onAsked(check.id);
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card className="max-w-lg">
      <form onSubmit={onSubmit} className="space-y-5">
        <Field id="borrower" name="borrower" label="Customer's phone number or username" required maxLength={64}
          autoComplete="off" placeholder="e.g. 0712 345 678" value={text} onChange={(e) => setText(e.target.value)}
          aria-describedby="borrower-status" />
        <PersonLookupStatus id="borrower-status" lookup={lookup} selfMessage="That's you. Agents can't lend to themselves." />
        <p className="text-sm text-muted">
          They get a request in their KibetiPay app to let you see how much they can borrow.
        </p>
        <ErrorNote error={error} />
        <Button type="submit" busy={busy} disabled={!lookup.person}>Check eligibility</Button>
      </form>
    </Card>
  );
}

function CheckStep({ check, onAskAgain, onStartOver }: {
  check: AgentEligibilityCheck;
  onAskAgain: (id: string) => void;
  onStartOver: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);

  async function askAgain() {
    setBusy(true);
    setError(null);
    try {
      const next = await api<AgentEligibilityCheck>("/agents/me/eligibility-checks", { method: "POST", body: { borrower: check.borrower } });
      onAskAgain(next.id);
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  const who = <strong>{check.borrower}</strong>;

  if (check.status === "PENDING") {
    return (
      <Card className="max-w-lg space-y-4">
        <div className="flex items-center gap-3">
          <Spinner />
          <p>Waiting for {who} to allow the check…</p>
        </div>
        <p className="text-sm text-muted">
          Ask them to open <strong>Loans</strong> in their KibetiPay app and tap Allow. The request expires at{" "}
          {formatDateTime(check.respondBy)}.
        </p>
        <StartOver onClick={onStartOver} />
      </Card>
    );
  }

  if (check.status !== "APPROVED" || !check.eligibility) {
    return (
      <Card className="max-w-lg space-y-4">
        <Notice tone="warning">
          {check.status === "DENIED"
            ? <>{who} didn&apos;t allow the check. You can&apos;t make them an offer without it.</>
            : <>The request to {who} has expired, or they withdrew their permission.</>}
        </Notice>
        <ErrorNote error={error} />
        <div className="flex flex-wrap items-center gap-4">
          <Button variant="secondary" busy={busy} onClick={askAgain}>Ask again</Button>
          <StartOver onClick={onStartOver} />
        </div>
      </Card>
    );
  }

  if (!check.eligibility.eligible) {
    return (
      <Card className="max-w-lg space-y-4">
        <Notice tone="warning">
          {check.eligibility.reason === "agent_limit_reached"
            ? check.eligibility.message
            : <>{who} can&apos;t take a new loan right now. They can see why in their app.</>}
        </Notice>
        <StartOver onClick={onStartOver} />
      </Card>
    );
  }

  return <OfferForm check={check} limits={check.eligibility.products} onStartOver={onStartOver} />;
}

/** Step 2: the offer, limited to what the customer can borrow on each product. */
function OfferForm({ check, limits, onStartOver }: {
  check: AgentEligibilityCheck;
  limits: ProductLimit[];
  onStartOver: () => void;
}) {
  const { data: products, isLoading } = useLoanProducts();
  const { mutate } = useSWRConfig();
  const [key, setKey] = useState(newIdempotencyKey);
  const [code, setCode] = useState<string>("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [sent, setSent] = useState<{ product: string; amount: string } | null>(null);

  const limit = limits.find((l) => l.code === code) ?? limits[0];
  const principalInput = useAmountInput(limit?.max.currency, { name: "principal", min: limit?.min, max: limit?.max });
  const product: LoanProduct | undefined = products?.find((p) => p.code === limit?.code);

  async function onSubmit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!limit) return;
    const principal = principalInput.read(new FormData(event.currentTarget));
    if (!principal) return;
    setBusy(true);
    setError(null);
    try {
      await api<OfferCreated>("/agents/me/loans", {
        method: "POST",
        idempotencyKey: key,
        body: { borrower: check.borrower, productCode: limit.code, principal: principal.decimal },
      });
      setSent({ product: limit.name, amount: formatMoney(principal.money) });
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
          Offer sent: a {sent.product} of {sent.amount} for <strong>{check.borrower}</strong>. They&apos;ll get a notification and
          can accept or decline it in their app.
        </Notice>
        <div className="flex flex-wrap gap-3">
          <Link href="/agent/loans?filter=OFFERED" className="font-medium text-brand">See open offers</Link>
          <button
            onClick={() => {
              setKey(newIdempotencyKey());
              onStartOver();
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
        <Notice tone="success">
          <strong>{check.borrower}</strong> allowed the check. You can offer them a loan until{" "}
          {check.accessUntil ? formatDateTime(check.accessUntil) : "their permission ends"}.
        </Notice>
        <div className="space-y-1.5">
          <label htmlFor="product" className="block text-sm font-medium">Product</label>
          <select
            id="product"
            value={limit?.code ?? ""}
            onChange={(e) => setCode(e.target.value)}
            className="h-11 w-full rounded-xl border border-border bg-surface px-3 text-base outline-none focus:border-brand focus:ring-2 focus:ring-brand-soft"
          >
            {limits.map((l) => <option key={l.code} value={l.code}>{l.name}: up to {formatMoney(l.max)}</option>)}
          </select>
        </div>
        {limit && (
          <>
            <Dl
              items={[
                ["Can borrow", `${formatMoney(limit.min)} to ${formatMoney(limit.max)}`],
                ...(product
                  ? ([
                      ["Term", `${product.tenorDays} days, ${product.installments} instalment${product.installments === 1 ? "" : "s"}`],
                      ["Interest", formatPercentBps(product.interestBps)],
                      ["Fee", formatPercentBps(product.feeBps)],
                    ] as [string, string][])
                  : []),
              ]}
            />
            <Field
              key={limit.code}
              id="principal"
              {...principalInput.field}
              label={`Amount (${limit.max.currency})`}
              hint="The customer still reviews the terms and decides whether to accept."
            />
          </>
        )}
        <ErrorNote error={error} />
        <div className="flex flex-wrap items-center gap-4">
          <Button type="submit" busy={busy} disabled={!limit}>Send offer</Button>
          <StartOver onClick={onStartOver} />
        </div>
      </form>
    </Card>
  );
}

function StartOver({ onClick }: { onClick: () => void }) {
  return (
    <button type="button" onClick={onClick} className="text-sm font-medium text-brand">
      Use a different customer
    </button>
  );
}
