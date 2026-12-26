import type { Money } from "./types";

// JDK 25 ISO currency scales, checked by tests/CurrencyScales.java.
const scales = new Map<string, number>();
for (const code of "ADP BEF BIF BYB BYR CLP DJF ESP GNF GRD ISK ITL JPY KMF KRW LUF MGF PTE PYG ROL RWF TPE TRL UGX UYI VND VUV XAF XOF XPF".split(" ")) scales.set(code, 0);
for (const code of "AED AFA AFN ALL AMD ANG AOA ARS ATS AUD AWG AYM AZM AZN BAM BBD BDT BGL BGN BMD BND BOB BOV BRL BSD BTN BWP BYN BZD CAD CDF CHE CHF CHW CNY COP COU CRC CSD CUC CUP CVE CYP CZK DEM DKK DOP DZD EEK EGP ERN ETB EUR FIM FJD FKP FRF GBP GEL GHC GHS GIP GMD GTQ GWP GYD HKD HNL HRK HTG HUF IDR IEP ILS INR IRR JMD KES KGS KHR KPW KYD KZT LAK LBP LKR LRD LSL LTL LVL MAD MDL MGA MKD MMK MNT MOP MRO MRU MTL MUR MVR MWK MXN MXV MYR MZM MZN NAD NGN NIO NLG NOK NPR NZD PAB PEN PGK PHP PKR PLN QAR RON RSD RUB RUR SAR SBD SCR SDD SDG SEK SGD SHP SIT SKK SLE SLL SOS SRD SRG SSP STD STN SVC SYP SZL THB TJS TMM TMT TOP TRY TTD TWD TZS UAH USD USN USS UYU UZS VEB VED VEF VES WST XAD XCD XCG YER YUM ZAR ZMK ZMW ZWD ZWG ZWL ZWN ZWR".split(" ")) scales.set(code, 2);
for (const code of "BHD IQD JOD KWD LYD OMR TND".split(" ")) scales.set(code, 3);
for (const code of "CLF".split(" ")) scales.set(code, 4);

export function fractionDigits(currency: string): number {
  const digits = scales.get(currency);
  if (digits === undefined) throw new RangeError("Unsupported currency");
  return digits;
}

export function inputDigits(currency: string): number {
  return Math.min(scales.get(currency) ?? 0, 2);
}

/** Only convert to a number after assembling the integer minor units. Never round input. */
export function parseAmount(value: string, currency: string): Money | null {
  const match = /^(\d+)(?:\.(\d+))?$/.exec(value.trim());
  if (!match || !scales.has(currency)) return null;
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
  if (!currency || !scales.has(currency)) return { error: "Currency unavailable. Check your wallet and try again." };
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
