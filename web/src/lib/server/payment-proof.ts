import { createHmac } from "node:crypto";

type Owner = { username: string; expiresAt: number };

/** Bind the exact wire payload to this login and key without keeping a copy of the payment. */
export function paymentProof(secret: Buffer, owner: Owner, key?: string, body?: string) {
  return createHmac("sha256", secret)
    .update(JSON.stringify(["p2p-v1", owner.username, owner.expiresAt, key, body]))
    .digest("base64url");
}
