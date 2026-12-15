"use client";

import { useState } from "react";
import { useSWRConfig } from "swr";
import { api } from "@/lib/api";
import { usePreferredAgent } from "@/lib/hooks";
import { Button, Card, ErrorNote } from "./ui";

/** The customer's preferred agent, with a way to remove it. Hidden when none is set. */
export function PreferredAgent() {
  const { data: agent } = usePreferredAgent();
  const { mutate } = useSWRConfig();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  if (!agent) return null;

  async function remove() {
    setBusy(true);
    setError(null);
    try {
      await api("/loans/preferred-agent", { method: "DELETE" });
      void mutate((k) => typeof k === "string" && (k.startsWith("/loans/preferred-agent") || k.startsWith("/loans/agents")));
    } catch (e) {
      setError(e);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Card>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="min-w-0">
          <p className="text-sm text-muted">Your agent</p>
          <p className="font-medium">{agent.name}</p>
          <p className="text-xs text-muted">{agent.region} · {agent.code} · filled in first when you request a loan</p>
        </div>
        <Button variant="secondary" busy={busy} onClick={remove}>Remove</Button>
      </div>
      <ErrorNote error={error} />
    </Card>
  );
}
