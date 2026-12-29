import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
import test from "node:test";
import { fractionDigits, decimalAmount, formatAmount, formatMoney, parseAmount, paymentAmount } from "../src/lib/money.ts";

test("sending the exact balance is valid, but one minor unit more is not", () => {
  const balance = { minor: 110, currency: "KES" };
  const limits = { max: balance, maxError: "Insufficient funds" };
  assert.deepEqual(paymentAmount("1.10", "KES", limits), { money: balance, decimal: "1.10" });
  assert.equal(paymentAmount("1.11", "KES", limits).error, "Insufficient funds");
});

test("minor-unit conversions round-trip at the Java currency scale without rounding", () => {
  for (const [currency, text, minor] of [
    ["JPY", "110", 110],
    ["KES", "0.29", 29],
    ["COP", "1.10", 110],
    ["IQD", "1.001", 1001],
    ["KWD", "1.100", 1100],
    ["CLF", "0.0001", 1],
  ]) {
    const money = parseAmount(text, currency);
    assert.deepEqual(money, { minor, currency });
    assert.equal(decimalAmount(money), text);
    assert.equal(formatMoney(money).replace(/\s/g, " "), `${currency} ${text}`);
  }
  assert.equal(parseAmount("1.0", "JPY"), null);
  assert.equal(parseAmount("0.001", "KES"), null);
  assert.equal(parseAmount("1.0001", "KWD"), null);
  assert.equal(decimalAmount({ minor: -1, currency: "KES" }), "-0.01");
});

test("decimal display preserves the last digit at and above the safe integer boundary", () => {
  const largest = parseAmount("90071992547409.91", "KES");
  assert.equal(largest.minor, Number.MAX_SAFE_INTEGER);
  assert.equal(decimalAmount(largest), "90071992547409.91");
  assert.equal(parseAmount("90071992547409.92", "KES"), null);
  assert.match(formatAmount("9007199254740993.01", "KES"), /9,007,199,254,740,993\.01$/);
});

test("the request DTO receives plain major-unit strings within its own precision", () => {
  assert.equal(paymentAmount(" 001.1 ", "KES").decimal, "1.10");
  assert.equal(paymentAmount("1", "KES").decimal, "1.00");
  assert.equal(paymentAmount("1", "JPY").decimal, "1");
  assert.deepEqual(paymentAmount("1.23", "KWD"), { money: { minor: 1230, currency: "KWD" }, decimal: "1.23" });
  assert.equal(paymentAmount("999999999.99", "KES").decimal, "999999999.99");
  assert.ok(paymentAmount("1.234", "KWD").error);
  assert.ok(paymentAmount("1.1", "JPY").error);
  assert.ok(paymentAmount("1", undefined).error);
});

test("invalid, sub-minimum and out-of-range inputs cannot produce a payload", () => {
  for (const value of ["", " ", "0", "0.99", "-1", "+1", ".5", "1.", "1.000", "1..1", "1e2",
    "NaN", "Infinity", "1,000", "1 0", "0x10", "1000000000"]) {
    const result = paymentAmount(value, "KES");
    assert.ok(result.error, value);
    assert.equal(result.decimal, undefined);
  }
});

test("top-up caps and lending limits are inclusive and never compare different currencies", () => {
  const topUp = { max: "150000" };
  assert.equal(paymentAmount("150000.00", "KES", topUp).decimal, "150000.00");
  assert.ok(paymentAmount("150000.01", "KES", topUp).error);
  const limits = { min: { minor: 101, currency: "KES" }, max: { minor: 110, currency: "KES" } };
  assert.ok(paymentAmount("1", "KES", limits).error);
  assert.equal(paymentAmount("1.01", "KES", limits).decimal, "1.01");
  assert.equal(paymentAmount("1.10", "KES", limits).decimal, "1.10");
  assert.ok(paymentAmount("1.11", "KES", limits).error);
  assert.ok(paymentAmount("1.10", "USD", limits).error);
  assert.ok(paymentAmount("1.11", "KES", { max: "1.10" }).error);
});

test("currency scales agree with the API runtime", () => {
  const rows = execFileSync("java", ["tests/CurrencyScales.java"], { encoding: "utf8" });
  for (const row of rows.trim().split(/\r?\n/)) {
    const [code, digits] = row.split(" ");
    if (digits === "-1") assert.equal(parseAmount("1", code), null);
    else assert.equal(fractionDigits(code), Number(digits), code);
  }
  assert.ok(paymentAmount("1", "ZZZ").error);
});
