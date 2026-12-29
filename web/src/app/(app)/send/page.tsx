"use client";

import Link from "next/link";
import { useEffect, useState, type SubmitEvent } from "react";
import { useSWRConfig } from "swr";
import { PersonLookupStatus } from "@/components/person-lookup";
import { TERMINAL_TRANSFER } from "@/components/transfers";
import { Button, Card, Dl, Field, Loading, Notice, PageHeader, Spinner, StatusBadge } from "@/components/ui";
import { formatAmount, formatMoney } from "@/lib/format";
import { useMe, usePersonLookup, useTransfer, useWallet } from "@/lib/hooks";
import type { LookupResult } from "@/lib/types";
import { useAmountInput } from "@/lib/use-amount-input";
import { usePaymentRecovery } from "./use-payment-recovery";

export default function SendPage() {
  const { data, error } = useMe();
  if (error) return <Notice tone="danger">Could not confirm your account. Refresh before sending.</Notice>;
  if (!data?.paymentScope) return <Loading />;
  return <SendForm key={data.paymentScope} scope={data.paymentScope} />;
}

function SendForm({ scope }: { scope: string }) {
  const { data: wallet } = useWallet();
  const { accepted, blocked, busy, error, pending, reset, send, unavailable } = usePaymentRecovery(scope);
  const [recipientText, setRecipientText] = useState("");
  const lookup = usePersonLookup(recipientText);
  const amountInput = useAmountInput(wallet?.balance.currency, {
    // A lost acknowledgement may follow a completed debit. The original key and proof
    // must reach the backend before a new balance check can reject a safe replay.
    max: pending ? undefined : wallet?.balance,
    maxError: "That is more than your balance",
  });

  useEffect(() => {
    // Focus after the error description is attached, including repeat submissions.
    if (amountInput.validation.error) document.getElementById("amount")?.focus();
  }, [amountInput.validation]);

  async function onSubmit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const to = lookup.person;
    const amount = amountInput.read(form);
    const note = String(form.get("note") ?? "").trim();
    if (!amount || !to) return;

    await send({ recipient: to.userId, amount: amount.decimal, note: note || undefined }, to);
  }

  function startOver() {
    if (reset()) {
      setRecipientText("");
    }
  }

  if (accepted) {
    return <TransferProgress accepted={accepted} onAnother={startOver} error={error} />;
  }

  return (
    <>
      <PageHeader title="Send money" description="Pay another KibetiPay user instantly." />
      <Card className="max-w-lg space-y-4">
        {(pending || blocked) && (
          <Notice tone="warning">
            {unavailable ? "Enable browser session storage and refresh before sending." : (
              <>
                A previous payment may have gone through. <Link className="underline" href="/activity">Check activity</Link> first.
                {pending && " To retry with the same key, enter the original recipient, amount and note exactly."}
                {blocked && " The recovery record cannot be used. Do not send again until you confirm the outcome."}
              </>
            )}
          </Notice>
        )}
        {error && <Notice tone="danger">{error}</Notice>}
        {!blocked && <form key={pending?.key ?? "new"} onSubmit={onSubmit} className="space-y-4" noValidate autoComplete="off">
          <Field
            id="recipient"
            name="recipient"
            label="Phone number or username"
            placeholder="e.g. 0712 345 678"
            maxLength={64}
            autoComplete="off"
            value={recipientText}
            onChange={(e) => setRecipientText(e.target.value)}
            aria-describedby="recipient-status"
            aria-invalid={lookup.result && lookup.result.match !== "FOUND" ? true : undefined}
          />
          <PersonLookupStatus id="recipient-status" lookup={lookup} selfMessage="That's you. You can't send money to yourself." />
          <Field
            id="amount"
            {...amountInput.field}
            label="Amount"
            hint={wallet ? `Available: ${formatMoney(wallet.balance)}` : undefined}
          />
          <Field id="note" name="note" label="Note (optional)" placeholder="What's it for?" maxLength={140} />
          <Button type="submit" busy={busy} disabled={!lookup.person} className="w-full">
            {pending ? "Retry original payment" : "Send money"}
          </Button>
        </form>}
        {(pending || blocked) && !unavailable && (
          <Button variant="secondary" disabled={busy} onClick={() => {
            if (window.confirm("Have you confirmed the outcome? Clearing recovery does not cancel a payment. Sending again could pay twice.")) {
              startOver();
            }
          }}>I’ve checked the outcome — clear recovery</Button>
        )}
      </Card>
    </>
  );
}

function TransferProgress({ accepted, onAnother, error }: {
  accepted: { transferId: string; replayed?: boolean; to?: LookupResult };
  onAnother: () => void;
  error: string | null;
}) {
  const { mutate } = useSWRConfig();
  // Poll until the risk check finishes; SWR stops polling once a final status arrives.
  const { data: transfer, error: pollError } = useTransfer(accepted.transferId, (latest) =>
    latest && TERMINAL_TRANSFER.has(latest.status) ? 0 : 1500,
  );
  const status = transfer?.status ?? "PENDING_RISK";
  const done = TERMINAL_TRANSFER.has(status);
  useEffect(() => {
    if (done) {
      // Balance and lists changed: refresh everything that shows them.
      // `includes`, not `startsWith`: paged lists use SWR infinite keys ("$inf$/transfers?...").
      void mutate((k) => typeof k === "string" && (k.includes("/wallets") || k.includes("/transfers")));
    }
  }, [done, mutate]);

  const message = {
    PENDING_RISK: { tone: "info", text: "Checking your transfer…" },
    IN_REVIEW: { tone: "warning", text: "Your transfer is being reviewed by our team. The money stays in your wallet until it is approved." },
    COMPLETED: { tone: "success", text: "Money sent." },
    REJECTED: { tone: "danger", text: transfer?.statusMessage ?? "This transfer was declined by our security checks. No money left your wallet." },
    FAILED: { tone: "danger", text: transfer?.statusMessage ?? "The transfer failed. No money left your wallet." },
  }[status] as { tone: "info" | "warning" | "success" | "danger"; text: string };

  return (
    <>
      <PageHeader title="Send money" />
      <Card className="max-w-lg space-y-5">
        <div className="flex items-center gap-3">
          {!TERMINAL_TRANSFER.has(status) && status !== "IN_REVIEW" && <Spinner className="text-brand" />}
          <StatusBadge status={status} />
          {accepted.replayed && <span className="text-xs text-muted">Already submitted earlier</span>}
        </div>
        {pollError ? <Notice tone="warning">Status unavailable. Check activity; do not resend.</Notice>
          : <Notice tone={message.tone}>{message.text}</Notice>}
        {error && <Notice tone="danger">{error}</Notice>}
        {transfer && (
          <Dl
            items={[
              ["To", accepted.to?.displayName ? `${accepted.to.displayName} (${transfer.recipientId})` : transfer.recipientId],
              ["Amount", formatAmount(transfer.amount, transfer.currency)],
              ...(transfer.note ? ([["Note", transfer.note]] as [string, string][]) : []),
              ["Reference", <span key="ref" className="font-mono">{transfer.txnRef}</span>],
            ]}
          />
        )}
        <div className="flex gap-3">
          {(done || status === "IN_REVIEW") && <Button onClick={onAnother}>Send another</Button>}
          <Link href="/activity" className="inline-flex h-11 items-center rounded-xl px-4 text-sm font-medium hover:bg-surface-2">
            View activity
          </Link>
        </div>
      </Card>
    </>
  );
}
