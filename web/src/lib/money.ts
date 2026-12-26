import type { Money } from "./types";

// Match java.util.Currency on JDK 25, not CLDR display defaults (e.g. IQD, MGA and COP).
const ZERO_DIGITS = new Set([
  "ADP", "BEF", "BIF", "BYB", "BYR", "CLP", "DJF", "ESP", "GNF", "GRD", "ISK", "ITL", "JPY", "KMF", "KRW",
  "LUF", "MGF", "PTE", "PYG", "ROL", "RWF", "TPE", "TRL", "UGX", "UYI", "VND", "VUV", "XAF", "XOF", "XPF",
]);
const THREE_DIGITS = new Set(["BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND"]);

/** The operating currency comes from the API, never a user-selected currency. */
export function fractionDigits(currency: string): number {
  if (ZERO_DIGITS.has(currency)) return 0;
  if (THREE_DIGITS.has(currency)) return 3;
  if (currency === "CLF") return 4;
  return 2;
}

export function inputDigits(currency: string): number {
  return Math.min(fractionDigits(currency), 2);
}

/** Only convert to a number after assembling the integer minor units. Never round input. */
export function parseAmount(value: string, currency: string): Money | null {
  const match = /^(\d+)(?:\.(\d+))?$/.exec(value.trim());
  if (!match || !/^[A-Z]{3}$/.test(currency)) return null;
  const digits = fractionDigits(currency);
  const fraction = match[2] ?? "";
  if (fraction.length > digits) return null;
  const minor = Number(match[1] + fraction.padEnd(digits, "0"));
  return Number.isSafeInteger(minor) ? { minor, currency } : null;
}

/** Unlocalized major units, preserving sub-unit amounts and trailing zeroes. */
export function decimalAmount({ minor, currency }: Money): string {
  if (!Number.isSafeInteger(minor)) throw new RangeError("Invalid minor units");
  const digits = fractionDigits(currency);
  if (!digits) return String(minor);
  const text = String(Math.abs(minor)).padStart(digits + 1, "0");
  return `${minor < 0 ? "-" : ""}${text.slice(0, -digits)}.${text.slice(-digits)}`;
}

function formatter(currency: string | undefined) {
  const digits = currency ? fractionDigits(currency) : 2;
  return new Intl.NumberFormat("en-KE", {
    ...(currency && { style: "currency", currency, currencyDisplay: "code" }),
    minimumFractionDigits: digits,
    maximumFractionDigits: digits,
  });
}

/** Intl accepts decimal strings directly, including values outside binary floating-point precision. */
export function formatAmount(amount: string, currency: string | undefined): string {
  return formatter(currency).format(amount as `${number}`);
}

export function formatMoney(money: Money): string {
  return Number.isSafeInteger(money.minor) ? formatAmount(decimalAmount(money), money.currency) : "—";
}

export type AmountLimits = { min?: Money; max?: Money | string; maxError?: string };

/** Current BigDecimal request DTOs require at least one major unit and @Digits(integer=9, fraction=2). */
export function paymentAmount(value: string, currency: string | undefined, limits: AmountLimits = {}) {
  if (!currency) return { error: "Currency unavailable. Check your wallet and try again." };
  const digits = fractionDigits(currency);
  const scale = inputDigits(currency);
  const text = value.trim();
  const [whole, fraction = ""] = text.split(".");
  const money = whole.length <= 9 && fraction.length <= scale && parseAmount(text, currency);
  if (!money) {
    return { error: scale ? `Enter up to 9 digits and ${scale} decimal places` : "Enter up to 9 whole digits" };
  }

  const { min } = limits;
  const max = typeof limits.max === "string" ? parseAmount(limits.max, currency) : limits.max;
  if (max === null || [min, max].some((m) => m && (m.currency !== currency || !Number.isSafeInteger(m.minor)))) {
    return { error: "Amount limits unavailable. Please try again." };
  }
  const minimum = { minor: Math.max(10 ** digits, min?.minor ?? 0), currency };
  if (money.minor < minimum.minor) return { error: `Enter at least ${formatMoney(minimum)}` };
  if (max && money.minor > max.minor) return { error: limits.maxError ?? `Enter no more than ${formatMoney(max)}` };

  // Pad to the API scale, not beyond it for currencies with three or four minor digits.
  const decimal = whole.replace(/^0+(?=\d)/, "") + (scale ? `.${fraction.padEnd(scale, "0")}` : "");
  return { money, decimal };
}
