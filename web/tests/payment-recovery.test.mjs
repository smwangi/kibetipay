import assert from "node:assert/strict";
import { randomBytes, randomUUID } from "node:crypto";
import test, { beforeEach } from "node:test";
import {
  clearOtherPayment, clearPayment, interruptPayment, PaymentMismatch, readPayment, resolvePayment, sendPayment,
} from "../src/lib/payment-recovery.ts";
import { paymentProof } from "../src/lib/server/payment-proof.ts";

const secret = randomBytes(32);
const owner = { username: "sender", expiresAt: 1000 };
const scope = paymentProof(secret, owner);
const body = { recipient: "receiver", amount: "87.66", note: "example" };
const transferId = randomUUID();
let raw;

beforeEach(() => {
  raw = null;
  globalThis.window = {
    sessionStorage: {
      getItem: () => raw,
      setItem: (_, value) => { raw = value; },
      removeItem: () => { raw = null; },
    },
  };
});

function client(post, session = owner) {
  return {
    newIdempotencyKey: randomUUID,
    signal: new AbortController().signal,
    async api(path, options) {
      const proof = paymentProof(secret, session, options.idempotencyKey, JSON.stringify(options.body));
      if (path === "/transfers/prepare") {
        return { proof, scope: paymentProof(secret, session) };
      }
      assert.equal(path, "/transfers");
      assert.equal(options.paymentProof, proof);
      assert.equal(readPayment().key, options.idempotencyKey);
      return post(options);
    },
  };
}

async function loseResponse() {
  await assert.rejects(sendPayment(scope, null, body, client(() => { throw Error("offline"); })), /offline/);
  assert.deepEqual(Object.keys(readPayment()).sort(), ["key", "proof", "scope"]);
  return readPayment();
}

test("retry reuses the persisted key and reload resumes only the accepted ID", async () => {
  const pending = await loseResponse();
  const transport = client(({ idempotencyKey }) => {
    assert.equal(idempotencyKey, pending.key);
    return { transferId, replayed: true };
  });
  transport.newIdempotencyKey = () => assert.fail("replacement key");
  await sendPayment(scope, pending, body, transport);
  assert.deepEqual(readPayment(), { scope, transferId });
  assert.equal(resolvePayment(pending), false);
  assert.equal(resolvePayment(readPayment()), true);
});

test("changed details or login never reach the posting endpoint", async () => {
  const pending = await loseResponse();
  for (const change of [{ amount: "87.67" }, { recipient: "other" }, { note: "changed" }]) {
    await assert.rejects(sendPayment(scope, pending, { ...body, ...change }, client(assert.fail)), PaymentMismatch);
  }
  for (const change of [{ username: "other" }, { expiresAt: 2000 }]) {
    await assert.rejects(sendPayment(scope, pending, body, client(assert.fail, { ...owner, ...change })), PaymentMismatch);
  }
  clearOtherPayment("another login");
  assert.equal(readPayment(), "interrupted");
  assert.equal(raw.includes(pending.key), false);
});

test("corrupt, unavailable or unwritable storage blocks posting", async () => {
  raw = "{";
  assert.equal(readPayment(), "invalid");
  await assert.rejects(sendPayment(scope, null, body, client(assert.fail)), PaymentMismatch);
  clearPayment();
  window.sessionStorage.setItem = () => { throw Error("quota"); };
  await assert.rejects(sendPayment(scope, null, body, client(assert.fail)), /quota/);
  window.sessionStorage.getItem = () => { throw Error("disabled"); };
  assert.equal(readPayment(), "unavailable");
  await assert.rejects(sendPayment(scope, null, body, client(assert.fail)), PaymentMismatch);
});

test("expiry and logout cannot be undone by late acknowledgement", async () => {
  for (const clear of [interruptPayment, clearPayment]) {
    clearPayment();
    await assert.rejects(sendPayment(scope, null, body, client(() => {
      clear();
      return { transferId };
    })), /Recovery changed/);
    assert.equal(readPayment(), clear === clearPayment ? null : "interrupted");
  }
});

test("concurrent clicks can prepare twice but post only once", async () => {
  let posts = 0;
  const transport = client(() => { posts++; return { transferId }; });
  const outcomes = await Promise.allSettled([1, 2].map(() => sendPayment(scope, null, body, transport)));
  assert.equal(posts, 1);
  assert.equal(outcomes.filter((result) => result.status === "fulfilled").length, 1);
});

test("aborting during preparation leaves no send or pending record", async () => {
  const controller = new AbortController();
  const transport = client(assert.fail);
  transport.signal = controller.signal;
  const result = sendPayment(scope, null, body, transport);
  controller.abort();
  await assert.rejects(result, { name: "AbortError" });
  assert.equal(readPayment(), null);
});

test("an interrupted submission can be resumed before the first acceptance", async () => {
  const pending = await loseResponse();
  const result = await sendPayment(scope, pending, body, client(({ idempotencyKey }) => {
    assert.equal(idempotencyKey, pending.key);
    return { transferId, replayed: false };
  }));
  assert.equal(result.replayed, false);
  assert.deepEqual(readPayment(), { scope, transferId });
});
