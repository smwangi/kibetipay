"use client";

import { useEffect, useRef, useState } from "react";
import { api, ApiError, newIdempotencyKey } from "@/lib/api";
import { PaymentMismatch, readPayment, resolvePayment, sendPayment } from "@/lib/payment-recovery";
import type { LookupResult } from "@/lib/types";

type Progress = { transferId: string; replayed?: boolean; to?: LookupResult };

export function usePaymentRecovery(scope: string) {
  const [record, setRecord] = useState(readPayment);
  const [accepted, setAccepted] = useState<Progress | null>(() =>
    record && typeof record === "object" && record.scope === scope && "transferId" in record ? record : null,
  );
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const active = useRef<AbortController | null>(null);
  useEffect(() => () => active.current?.abort(), []);

  const pending = record && typeof record === "object" && record.scope === scope && "key" in record ? record : null;
  const blocked = record !== null && !pending;

  async function send(body: object, to: LookupResult) {
    if (busy || active.current || accepted || blocked) return;
    const controller = new AbortController();
    active.current = controller;
    setBusy(true);
    setError(null);
    try {
      const result = await sendPayment(scope, pending, body, { api, newIdempotencyKey, signal: controller.signal });
      if (!controller.signal.aborted) setAccepted({ ...result, to });
    } catch (e) {
      if (e instanceof PaymentMismatch || (e instanceof ApiError && e.code === "payment_mismatch")) {
        setError("The details or account differ from the original payment. Nothing was resubmitted.");
      } else if (e instanceof ApiError && e.code === "insufficient_funds") {
        setError("Insufficient funds. Check activity before starting a new payment.");
      } else {
        setError("We couldn’t confirm this payment. Check activity before trying again.");
      }
    } finally {
      active.current = null;
      setRecord(readPayment());
      setBusy(false);
    }
  }

  function reset() {
    if (active.current) return false;
    if (readPayment() !== null && !resolvePayment(record)) {
      setError("Recovery changed or is unavailable. Refresh and check activity.");
      return false;
    }
    setRecord(null);
    setAccepted(null);
    setError(null);
    return true;
  }

  return { accepted, blocked, busy, error, pending, reset, send, unavailable: record === "unavailable" };
}
