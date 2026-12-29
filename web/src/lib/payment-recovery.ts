import type { api } from "./api";
import type { TransferAccepted } from "./types";

const SLOT = "kp.p2p.v1";
const TOKEN = /^[\w-]{43}$/;
const UUID = /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i;

type Pending = { scope: string; key: string; proof: string };
type Accepted = { scope: string; transferId: string };
export type Recovery = Pending | Accepted | null | "interrupted" | "invalid" | "unavailable";

export function readPayment(): Recovery {
  let raw;
  try {
    raw = window.sessionStorage.getItem(SLOT);
  } catch {
    return "unavailable";
  }
  if (raw === null) return null;
  try {
    const item = JSON.parse(raw);
    if (item === null) return "interrupted";
    if (typeof item.scope !== "string" || !TOKEN.test(item.scope)) return "invalid";
    if (typeof item.transferId === "string" && UUID.test(item.transferId)) {
      return { scope: item.scope, transferId: item.transferId };
    }
    if (typeof item.key === "string" && UUID.test(item.key) && typeof item.proof === "string" && TOKEN.test(item.proof)) {
      return { scope: item.scope, key: item.key, proof: item.proof };
    }
  } catch {
    // Never turn a corrupt recovery record into permission to start a fresh payment.
  }
  return "invalid";
}

export function clearPayment() {
  try {
    window.sessionStorage.removeItem(SLOT);
    return readPayment() === null;
  } catch {
    return false;
  }
}

// Retain only a generic warning when authentication expires. No cross-login retry.
export function interruptPayment() {
  try {
    if (readPayment() !== null) window.sessionStorage.setItem(SLOT, "null");
  } catch {
    // Unavailable storage already prevents submission.
  }
}

export function clearOtherPayment(scope: string) {
  const item = readPayment();
  if (item && typeof item === "object" && item.scope !== scope) interruptPayment();
}

function isCurrent(expected: Recovery) {
  return JSON.stringify(readPayment()) === JSON.stringify(expected);
}

export function resolvePayment(expected: Recovery) {
  return isCurrent(expected) && clearPayment();
}

export class PaymentMismatch extends Error {}

export async function sendPayment(
  scope: string,
  previous: Pending | null,
  body: object,
  transport: { api: typeof api; newIdempotencyKey: () => string; signal: AbortSignal },
) {
  const key = previous?.key ?? transport.newIdempotencyKey();
  const request = { idempotencyKey: key, body: Object.freeze({ ...body }) };
  const prepared = await transport.api<{ scope: string; proof: string }>("/transfers/prepare", {
    method: "PUT", ...request,
  });
  if (prepared.scope !== scope || (previous && (previous.scope !== scope || previous.proof !== prepared.proof))) {
    throw new PaymentMismatch();
  }
  const pending = { scope, key, proof: prepared.proof };
  transport.signal.throwIfAborted();
  if (!isCurrent(previous)) throw new PaymentMismatch();
  if (!previous) window.sessionStorage.setItem(SLOT, JSON.stringify(pending));
  if (!isCurrent(pending)) throw new Error("Recovery unavailable");

  const accepted = await transport.api<TransferAccepted>("/transfers", {
    method: "POST", ...request, paymentProof: pending.proof,
  });
  if (typeof accepted?.transferId !== "string" || !UUID.test(accepted.transferId)) {
    throw new Error("Missing transfer identifier");
  }
  // A late acknowledgement must not restore a signed-out or already resolved attempt.
  if (!isCurrent(pending)) throw new Error("Recovery changed after submission");
  try {
    window.sessionStorage.setItem(SLOT, JSON.stringify({ scope, transferId: accepted.transferId }));
  } catch {
    // Still poll in memory. Reload will offer the original safe retry, never a fresh key.
  }
  return accepted;
}
