"use client";

import type { ReactNode } from "react";
import { useAgent } from "@/lib/hooks";
import type { Agent } from "@/lib/types";
import { Card, Loading, Notice, PageHeader } from "./ui";

/** Renders `children` only for agents; customers who open an agent URL get a plain notice. */
export function AgentGate({ title, children }: { title: string; children: (agent: Agent) => ReactNode }) {
  const { data: agent, error, isLoading } = useAgent();
  if (isLoading) return <Card><Loading /></Card>;
  if (error || !agent) {
    return (
      <>
        <PageHeader title={title} />
        <Notice tone="info">This area is for KibetiPay agents. Your account isn&apos;t registered as an agent.</Notice>
      </>
    );
  }
  return <>{children(agent)}</>;
}

/** Portfolio-at-risk (PAR30) tone: the share of principal more than 30 days overdue. */
export function parTone(ratio: number): "brand" | "warning" | "danger" {
  if (ratio >= 0.1) return "danger";
  if (ratio >= 0.05) return "warning";
  return "brand";
}

export function formatPercent(ratio: number): string {
  return `${(ratio * 100).toLocaleString("en-KE", { maximumFractionDigits: 1 })}%`;
}
