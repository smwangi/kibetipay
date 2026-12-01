"use client";

import Link from "next/link";
import { useState } from "react";
import { AgentGate, formatPercent, parTone } from "@/components/agent";
import { AreaChart, Meter, StatTile } from "@/components/charts";
import { Card, cn, EmptyState, ErrorNote, Loading, PageHeader, StatusBadge } from "@/components/ui";
import { formatAmount, formatCompact, formatDateTime, formatDay, formatMoney } from "@/lib/format";
import { useAgentCommissions, useAgentNetwork, useAgentOverview } from "@/lib/hooks";
import type { AgentOverview, AgentPerformance } from "@/lib/types";

const PERIODS = [7, 30, 90] as const;

/**
 * Agent portal overview: the health of the agent's whole network (its own loans and every
 * sub-agent's), commission over time, a per-agent breakdown and recent commission credits.
 */
export default function AgentOverviewPage() {
  const [days, setDays] = useState<(typeof PERIODS)[number]>(30);
  return (
    <AgentGate title="Agent portal">
      {(agent) => (
        <>
          <PageHeader
            title="Agent portal"
            description={`${agent.displayName} · ${agent.code} · ${agent.region}`}
            action={
              <Link href="/agent/offer" className="rounded-xl bg-brand px-4 py-2.5 text-sm font-semibold text-on-brand hover:bg-brand-strong">
                New loan offer
              </Link>
            }
          />
          <div className="mb-4 flex justify-end">
            <div role="radiogroup" aria-label="Period" className="inline-flex rounded-xl border border-border bg-surface p-1 text-sm">
              {PERIODS.map((p) => (
                <button
                  key={p}
                  role="radio"
                  aria-checked={days === p}
                  onClick={() => setDays(p)}
                  className={cn("rounded-lg px-3 py-1.5 font-medium", days === p ? "bg-brand text-on-brand" : "text-muted hover:text-text")}
                >
                  {p} days
                </button>
              ))}
            </div>
          </div>
          <Overview days={days} />
          <Network days={days} />
          <RecentCommissions />
        </>
      )}
    </AgentGate>
  );
}

function Overview({ days }: { days: number }) {
  const { data, error, isLoading } = useAgentOverview(days);
  if (error) return <ErrorNote error={error} />;
  if (!data) return isLoading ? <Card><Loading /></Card> : null;
  return (
    <div className={cn("space-y-6 transition-opacity", isLoading && "opacity-60")}>
      <Kpis o={data} />
      <Attention o={data} />
      <Card>
        <div className="mb-3">
          <h2 className="font-semibold">Commission earned, last {data.days} days</h2>
          <p className="text-xs text-muted">
            Running total, {formatDay(data.daily[0].date)} to {formatDay(data.daily.at(-1)!.date)}. Hover a day for what was
            collected and earned.
          </p>
        </div>
        <CommissionTrend o={data} />
      </Card>
    </div>
  );
}

function Kpis({ o }: { o: AgentOverview }) {
  const tone = parTone(o.par30Ratio);
  return (
    <div className="grid grid-cols-2 gap-3 lg:grid-cols-4 [&>*]:min-w-0">
      <StatTile
        label="Active loans"
        value={o.activeLoans.toLocaleString("en-KE")}
        detail={o.subAgents ? `across you and ${o.subAgents} sub-agent${o.subAgents === 1 ? "" : "s"}` : "your own book"}
      />
      <StatTile label="Outstanding principal" value={formatMoney(o.outstandingPrincipal)} detail={`${o.disbursedInPeriod} disbursed in ${o.days} days`} />
      <StatTile
        label="Portfolio at risk (30+ days)"
        value={formatPercent(o.par30Ratio)}
        detail={`${formatMoney(o.par30Principal)} overdue 30+ days`}
        tone={tone === "brand" ? "neutral" : "negative"}
      />
      <StatTile
        label={`Commission · ${o.days} days`}
        value={formatMoney(o.commissionInPeriod)}
        detail={`${formatMoney(o.commissionLifetime)} all time · ${formatMoney(o.collectedInPeriod)} collected`}
      />
    </div>
  );
}

function Attention({ o }: { o: AgentOverview }) {
  const items = [
    o.overdueLoans > 0 && {
      key: "overdue",
      tone: "bg-danger",
      text: `${o.overdueLoans} loan${o.overdueLoans === 1 ? " has" : "s have"} overdue repayments. Follow up with the borrowers.`,
      href: "/agent/loans?filter=OVERDUE",
      action: "View",
    },
    o.pendingLoans > 0 && {
      key: "pending",
      tone: "bg-info",
      text: `${o.pendingLoans} offer${o.pendingLoans === 1 ? " is" : "s are"} waiting for the borrower or a decision.`,
      href: "/agent/loans",
      action: "View",
    },
    o.defaultedLoans > 0 && {
      key: "defaulted",
      tone: "bg-warning",
      text: `${o.defaultedLoans} loan${o.defaultedLoans === 1 ? " is" : "s are"} in default.`,
      href: "/agent/loans?filter=DEFAULTED",
      action: "View",
    },
  ].filter(Boolean) as { key: string; tone: string; text: string; href: string; action: string }[];
  if (!items.length) return null;
  return (
    <Card>
      <h2 className="mb-3 font-semibold">Needs your attention</h2>
      <ul className="space-y-2">
        {items.map((item) => (
          <li key={item.key} className="flex items-start gap-3 rounded-xl bg-surface-2 p-3 text-sm">
            <span aria-hidden className={cn("mt-1.5 size-2 shrink-0 rounded-full", item.tone)} />
            <span className="flex-1">{item.text}</span>
            <Link href={item.href} className="shrink-0 font-medium text-brand">{item.action}</Link>
          </li>
        ))}
      </ul>
    </Card>
  );
}

function CommissionTrend({ o }: { o: AgentOverview }) {
  const currency = o.commissionInPeriod.currency;
  const totals = o.daily.reduce<number[]>((acc, d) => [...acc, (acc.at(-1) ?? 0) + d.commission.minor], []);
  const points = o.daily.map((d, i) => ({
    label: formatDay(d.date),
    value: totals[i],
    detail: `Earned ${formatMoney(d.commission)} · Collected ${formatMoney(d.collected)}`,
  }));
  return (
    <AreaChart
      points={points}
      ariaLabel={`Commission earned over ${o.days} days: ${formatMoney(o.commissionInPeriod)} in total. Use the arrow keys to read each day.`}
      formatValue={(v) => formatMoney({ minor: v, currency })}
      formatTick={(v) => formatCompact(v, currency)}
    />
  );
}

/** One row per agent: compare your own book with each sub-agent's. Rows open that agent's loans. */
function Network({ days }: { days: number }) {
  const { data, error, isLoading } = useAgentNetwork(days);
  return (
    <Card flush className="mt-6">
      <div className="px-5 pt-5">
        <h2 className="font-semibold">Your network</h2>
        <p className="text-xs text-muted">
          Each agent&apos;s own loans. &ldquo;Your commission&rdquo; is what you earned from that agent&apos;s repayments in the last {days} days.
        </p>
      </div>
      {isLoading ? (
        <div className="px-5"><Loading /></div>
      ) : error ? (
        <div className="p-5"><ErrorNote error={error} /></div>
      ) : (
        <div className="mt-3 overflow-x-auto">
          <table className="w-full min-w-[720px] text-sm">
            <thead className="text-left text-xs uppercase tracking-wide text-muted">
              <tr className="border-y border-border">
                <th className="px-5 py-3 font-medium">Agent</th>
                <th className="px-3 py-3 text-right font-medium">Active</th>
                <th className="px-3 py-3 text-right font-medium">Overdue</th>
                <th className="px-3 py-3 text-right font-medium">Outstanding</th>
                <th className="w-36 px-3 py-3 font-medium">At risk (30+)</th>
                <th className="px-3 py-3 text-right font-medium">Collected</th>
                <th className="px-5 py-3 text-right font-medium">Your commission</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border">
              {data?.map((row) => <NetworkRow key={row.agent.id} row={row} />)}
            </tbody>
          </table>
          {data && data.length === 1 && (
            <p className="px-5 py-4 text-sm text-muted">You have no sub-agents yet. Their figures will appear here when you recruit some.</p>
          )}
        </div>
      )}
    </Card>
  );
}

function NetworkRow({ row }: { row: AgentPerformance }) {
  const a = row.agent;
  return (
    <tr className="hover:bg-surface-2">
      <td className="px-5 py-3">
        <Link href={`/agent/loans?agentId=${a.id}`} className="block">
          <span className="font-medium">{a.displayName}</span>
          {a.you && <span className="ml-2 rounded-full bg-brand-soft px-2 py-0.5 text-xs font-medium text-brand">You</span>}
          {a.status !== "ACTIVE" && <span className="ml-2"><StatusBadge status={a.status} /></span>}
          <span className="block text-xs text-muted">
            {a.code} · {a.region}
            {!a.you && a.depth > 1 && ` · level ${a.depth}`}
          </span>
        </Link>
      </td>
      <td className="tabular px-3 py-3 text-right">{row.activeLoans}</td>
      <td className={cn("tabular px-3 py-3 text-right", row.overdueLoans > 0 && "font-semibold text-danger")}>{row.overdueLoans}</td>
      <td className="tabular px-3 py-3 text-right">{formatMoney(row.outstandingPrincipal)}</td>
      <td className="px-3 py-3">
        <Meter value={row.par30Ratio} label={`${a.displayName}: share of principal 30+ days overdue`} tone={parTone(row.par30Ratio)} />
        <span className="tabular mt-1 block text-xs text-muted">{formatPercent(row.par30Ratio)}</span>
      </td>
      <td className="tabular px-3 py-3 text-right">{formatMoney(row.collectedInPeriod)}</td>
      <td className="tabular px-5 py-3 text-right font-medium">{formatMoney(row.yourCommissionInPeriod)}</td>
    </tr>
  );
}

function RecentCommissions() {
  const { data, error, isLoading } = useAgentCommissions();
  return (
    <Card className="mt-6">
      <h2 className="mb-2 font-semibold">Recent commission</h2>
      {isLoading ? (
        <Loading />
      ) : error ? (
        <ErrorNote error={error} />
      ) : !data?.length ? (
        <EmptyState title="No commission yet">Commission is credited to your wallet when your network&apos;s borrowers repay.</EmptyState>
      ) : (
        <ul className="divide-y divide-border text-sm">
          {data.slice(0, 8).map((c) => (
            <li key={c.id} className="flex items-center justify-between gap-3 py-2.5">
              <div>
                <p className="font-medium">{c.level === 0 ? "From your own loan" : c.level === 1 ? "From a sub-agent's loan" : `From your network (level ${c.level})`}</p>
                <p className="text-xs text-muted">{formatDateTime(c.earnedAt)}</p>
              </div>
              <p className="tabular font-semibold text-success">+{formatAmount(c.amount, c.currency)}</p>
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}
