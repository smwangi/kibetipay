"use client";

import type { usePersonLookup } from "@/lib/hooks";
import { cn, Spinner } from "./ui";

type Lookup = ReturnType<typeof usePersonLookup>;

/**
 * The line under a phone-number-or-username field: who it is ("Bob K. · 0712 ••• 678"), or why
 * the action can't go ahead. Announced to screen readers as it changes.
 */
export function PersonLookupStatus({ id, lookup, selfMessage }: { id: string; lookup: Lookup; selfMessage: string }) {
  const { tooShort, checking, result, error } = lookup;
  let tone: "muted" | "ok" | "bad" = "muted";
  let content: React.ReactNode = "Enter their phone number (e.g. 0712 345 678) or username.";

  if (!tooShort && checking) {
    content = <span className="inline-flex items-center gap-2"><Spinner className="size-3.5" /> Checking…</span>;
  } else if (error) {
    tone = "bad";
    content = error instanceof Error ? error.message : "Couldn't check that right now.";
  } else if (result) {
    switch (result.match) {
      case "FOUND":
        tone = "ok";
        content = (
          <>
            <span aria-hidden>✓ </span>
            <strong>{result.displayName ?? result.userId}</strong>
            {result.phone ? ` · ${result.phone}` : result.displayName ? ` · ${result.userId}` : " · no name on file"}
          </>
        );
        break;
      case "NO_WALLET":
        tone = "bad";
        content = <>{result.displayName ?? "This customer"} doesn&apos;t have a KibetiPay wallet yet.</>;
        break;
      case "SELF":
        tone = "bad";
        content = selfMessage;
        break;
      default:
        tone = "bad";
        content = "No KibetiPay customer has that phone number or username. Check it and try again.";
    }
  }

  return (
    <p
      id={id}
      aria-live="polite"
      className={cn("-mt-2 text-sm", tone === "ok" ? "text-success" : tone === "bad" ? "text-danger" : "text-muted")}
    >
      {content}
    </p>
  );
}
