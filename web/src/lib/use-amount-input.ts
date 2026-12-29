"use client";

import { useState } from "react";
import { inputDigits, paymentAmount, type AmountLimits } from "./money";

/** A text field keeps the original digits intact, including on paste and mobile keyboards. */
export function useAmountInput(currency: string | undefined, options: AmountLimits & { name?: "amount" | "principal" } = {}) {
  const [validation, setValidation] = useState<{ error?: string }>({});
  const name = options.name ?? "amount";
  const digits = currency ? inputDigits(currency) : 0;

  function read(form: FormData) {
    const result = paymentAmount(String(form.get(name) ?? ""), currency, options);
    setValidation({ error: result.error });
    return result.money ? result : null;
  }

  const field = {
    name,
    type: "text",
    inputMode: digits ? "decimal" : "numeric",
    placeholder: digits ? `0.${"0".repeat(digits)}` : "0",
    required: true,
    error: validation.error,
  } as const;
  return { field, read, validation };
}
