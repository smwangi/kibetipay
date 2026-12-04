/** Response shapes of the KibetiPay customer API (Spring Boot, see api.http in the repo root). */

export type Money = { minor: number; currency: string };

export type Wallet = {
  id: string;
  ownerId: string;
  balance: Money;
  status: "ACTIVE" | "FROZEN";
  createdAt: string;
};

/** A newest-first page; pass `nextCursor` back as `cursor` for the next page (null on the last). */
export type Page<T> = { items: T[]; nextCursor: string | null };

export type StatementLine = {
  entryId: string;
  journalId: string;
  reference: string;
  /** Journal kind: DEPOSIT, TRANSFER, LOAN_DISBURSEMENT, LOAN_REPAYMENT, COMMISSION, ... */
  kind: string;
  direction: "DEBIT" | "CREDIT";
  amount: Money;
  balanceAfter: Money;
  /** The other person in a transfer; null for deposits, loans and fees. */
  counterparty: string | null;
  at: string;
};

export type WalletSummary = {
  from: string;
  to: string;
  openingBalance: Money;
  closingBalance: Money;
  totalIn: Money;
  totalOut: Money;
  byKind: { kind: string; in: Money; out: Money; count: number }[];
  daily: { date: string; in: Money; out: Money; closingBalance: Money }[];
};

export type PostingReceipt = { journalId: string; reference: string; fromBalanceAfter: Money; replayed: boolean };

export type TransferStatus = "PENDING_RISK" | "IN_REVIEW" | "COMPLETED" | "REJECTED" | "FAILED";

export type Transfer = {
  id: string;
  txnRef: string;
  initiatorId: string;
  recipientId: string;
  /** Major units as a decimal string, e.g. "1000.00". */
  amount: string;
  currency: string;
  note: string | null;
  status: TransferStatus;
  /** Plain-language explanation of the status; null once completed. */
  statusMessage: string | null;
  createdAt: string;
  updatedAt: string;
};

export type TransferAccepted = { transferId: string; txnRef: string; replayed: boolean };

export type CollectionStatus = "SUBMITTING" | "PENDING" | "UNKNOWN" | "REJECTED" | "COMPLETED" | "FAILED";

export type Collection = {
  id: string;
  status: CollectionStatus;
  provider: string;
  providerRequestId: string | null;
  receipt: string | null;
  journalId: string | null;
  replayed: boolean;
};

/** A top-up in the customer's history. `msisdn` is masked, e.g. 2547••••5678. */
export type CollectionView = {
  id: string;
  status: CollectionStatus;
  amount: Money;
  msisdn: string;
  provider: string;
  receipt: string | null;
  createdAt: string;
  updatedAt: string;
};

export type LoanStatus =
  | "OFFERED"
  | "APPLIED"
  | "IN_REVIEW"
  | "DECLINED"
  | "ACTIVE"
  | "REPAID"
  | "DEFAULTED"
  | (string & {});

export type LoanProduct = {
  code: string;
  name: string;
  minPrincipalMinor: number;
  maxPrincipalMinor: number;
  firstLoanMaxMinor: number;
  interestBps: number;
  feeBps: number;
  tenorDays: number;
  installments: number;
  penaltyBpsPerDay: number;
  active: boolean;
};

export type LoanSummary = {
  id: string;
  product: string;
  principal: string;
  totalDue: string;
  outstanding: string;
  status: LoanStatus;
  daysPastDue: number;
  nextDueDate: string | null;
  appliedAt: string;
};

export type Installment = { seq: number; dueDate: string; due: string; paid: string; penalty: string; status: string };

export type LoanDetail = {
  summary: LoanSummary;
  agentUserId: string;
  /** Plain-language reason, only for a declined loan. Raw credit/fraud reasons are never sent. */
  decisionMessage: string | null;
  schedule: Installment[];
};

export type LoanOffer = {
  loanId: string;
  status: LoanStatus;
  productCode: string;
  currency: string;
  principal: string;
  interest: string;
  fee: string;
  total: string;
  interestBps: number;
  feeBps: number;
  tenorDays: number;
  penaltyBpsPerDay: number;
  schedule: { sequence: number; daysAfterDisbursement: number; principal: string; interest: string; fee: string; total: string }[];
  decision: string | null;
  decidedAt: string | null;
};

export type OfferResponse = { loanId: string; decision: string; decidedAt: string; replayed: boolean };

export type RepaymentReceipt = {
  repaymentId: string;
  loanId: string;
  paid: string;
  penalty: string;
  fee: string;
  interest: string;
  principal: string;
  outstanding: string;
  loanClosed: boolean;
  replayed: boolean;
};

export type Notification = { id: string; kind: string; message: string; createdAt: string; readAt: string | null };

export type SpendingSummary = {
  ownerId: string;
  month: string;
  currency: string;
  totalOut: string;
  totalIn: string;
  byCategory: { category: string; amount: string; count: number }[];
};

export type Narrative = { summary: SpendingSummary; narrative: string };

export type AnomalyAlert = {
  id: string;
  ownerId: string;
  transferId: string;
  kind: string;
  zScore: number;
  details: string;
  acknowledged: boolean;
  createdAt: string;
};

// ---------- Agent portal ----------

export type Agent = {
  id: string;
  userId: string;
  parentId: string | null;
  code: string;
  displayName: string;
  region: string;
  depth: number;
  status: "ACTIVE" | "SUSPENDED";
  lendingLimit: Money;
  createdAt: string;
};

/** An agent as it appears in the caller's network; `you` marks the caller. */
export type AgentRef = {
  id: string;
  code: string;
  displayName: string;
  region: string;
  depth: number;
  status: string;
  parentId: string | null;
  you: boolean;
};

/** One agent's own book (sub-agents not included) and its activity over the period. */
export type AgentPerformance = {
  agent: AgentRef;
  lendingLimit: Money;
  activeLoans: number;
  overdueLoans: number;
  defaultedLoans: number;
  pendingLoans: number;
  outstandingPrincipal: Money;
  par30Principal: Money;
  /** Share of outstanding principal more than 30 days overdue, 0-1. */
  par30Ratio: number;
  disbursedInPeriod: number;
  disbursedAmountInPeriod: Money;
  collectedInPeriod: Money;
  /** Commission the caller earned from this agent's loans in the period. */
  yourCommissionInPeriod: Money;
};

export type AgentOverview = {
  you: AgentRef;
  subAgents: number;
  days: number;
  activeLoans: number;
  overdueLoans: number;
  defaultedLoans: number;
  pendingLoans: number;
  outstandingPrincipal: Money;
  par30Principal: Money;
  par30Ratio: number;
  disbursedInPeriod: number;
  disbursedAmountInPeriod: Money;
  collectedInPeriod: Money;
  commissionInPeriod: Money;
  commissionLifetime: Money;
  daily: { date: string; collected: Money; commission: Money }[];
};

export type BookFilter = "ALL" | "OVERDUE" | "ACTIVE" | "OFFERED" | "PENDING" | "DEFAULTED" | "REPAID" | "DECLINED";

export type BookLoan = {
  id: string;
  borrowerId: string;
  agent: AgentRef;
  product: string;
  principal: Money;
  outstanding: Money;
  status: LoanStatus;
  overdue: boolean;
  daysPastDue: number;
  nextDueDate: string | null;
  appliedAt: string;
  disbursedAt: string | null;
};

export type Commission = {
  id: string;
  loanId: string;
  repaymentId: string;
  /** 0 = the agent's own loan, 1 = a direct sub-agent's loan, ... */
  level: number;
  /** Major units as a decimal string. */
  amount: string;
  currency: string;
  earnedAt: string;
};

export type OfferCreated = { loanId: string; replayed: boolean };

// ---------- Eligibility checks (customer consent before an agent sees their borrowing limit) ----------

export type EligibilityStatus = "PENDING" | "APPROVED" | "DENIED" | "EXPIRED";

/** The most the customer can borrow on one product right now. */
export type ProductLimit = { code: string; name: string; min: Money; max: Money };

/** The agent's view. `eligibility` is present only while the customer's permission lasts. */
export type AgentEligibilityCheck = {
  id: string;
  borrower: string;
  status: EligibilityStatus;
  requestedAt: string;
  respondBy: string;
  accessUntil: string | null;
  eligibility: {
    eligible: boolean;
    /** null when eligible; "customer_not_eligible" (no reason given) or "agent_limit_reached". */
    reason: string | null;
    message: string | null;
    products: ProductLimit[];
  } | null;
};

/** The customer's view of one request, including their own limit once they've allowed it. */
export type CustomerEligibilityRequest = {
  id: string;
  agentName: string;
  agentCode: string;
  status: EligibilityStatus;
  requestedAt: string;
  respondBy: string;
  accessUntil: string | null;
  eligibility: { eligible: boolean; message: string | null; products: ProductLimit[] } | null;
};

// ---------- Customer lookup ----------

/** Result of an exact phone-number or username lookup; `userId` is what follow-up requests send. */
export type LookupResult = {
  match: "FOUND" | "NO_WALLET" | "NOT_FOUND" | "SELF";
  userId: string | null;
  /** Masked, e.g. "Bob K."; null when the account has no name on file. */
  displayName: string | null;
  /** Masked, e.g. "0712 ••• 678". */
  phone: string | null;
};

export type CustomerMe = { userId: string; fullName: string | null; phone: string | null };

// ---------- Customer loan requests ----------

/** What the signed-in customer can borrow now; `message` explains when they can't. */
export type LoanLimits = { eligible: boolean; message: string | null; products: ProductLimit[] };

/** `preferred`: the customer's preferred agent, listed first. */
export type AgentOption = { id: string; code: string; name: string; region: string; preferred: boolean };

export type LoanRequestStatus = "PENDING" | "OFFERED" | "DECLINED" | "CANCELLED" | "EXPIRED";

export type CustomerLoanRequest = {
  id: string;
  agentName: string;
  agentCode: string;
  productCode: string;
  productName: string;
  principal: Money;
  status: LoanRequestStatus;
  requestedAt: string;
  expiresAt: string;
  loanId: string | null;
};

export type AgentLoanRequest = {
  id: string;
  borrower: string;
  borrowerName: string | null;
  /** International digits, e.g. 254700000102: the customer chose this agent and can be called. */
  borrowerPhone: string | null;
  productCode: string;
  productName: string;
  principal: Money;
  /** The most the agent can offer right now (requested amount, capped by limits); null once closed. */
  maxOffer: Money | null;
  status: LoanRequestStatus;
  requestedAt: string;
  expiresAt: string;
  loanId: string | null;
};
