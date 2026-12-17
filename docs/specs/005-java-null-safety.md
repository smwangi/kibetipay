# 005 · Make Java nullability contracts explicit

Status: proposed · Priority: P2 (technical debt) · Owner: backend · Scope: Java source and tests

## Why P2

Repeated unchecked receiver warnings make genuine null-handling defects harder to spot.
The warnings alone do not establish a runtime failure. Schedule this separately from P0
financial recovery work. If investigation reveals a reachable defect that could affect
money movement or balances, escalate it immediately rather than waiting for this cleanup.

## Example

In [CustomerLookup](../../src/main/java/com/samwan/kibetipay/customer/internal/CustomerLookup.java),
the Java language server flags `profile.map(Profile::userId)`. An empty `Optional` never
invokes the mapper. The warning concerns the receiver's inferred nullability, not the
intentional absence of a match. An unknown phone number must still return `NOT_FOUND`;
a username without a profile must still be checked for a wallet.

## Approach

- Inventory Java null-safety diagnostics by module and cause using the same JDK, language
  server and null-analysis settings before and after the change.
- Distinguish nullable results, invalid inputs and gaps in library type information.
  Express optionality at the owning API, record field or collection boundary. Use a
  consistent annotation convention where the type system needs it.
- Preserve valid method references. Do not mechanically rewrite them as lambdas, disable
  diagnostics, suppress warnings broadly, or filter out missing amounts or treat them as zero.
- Submit the cleanup in a dedicated PR. Keep API response shapes, persistence and financial
  behavior unchanged.

## Acceptance

1. Record before/after diagnostic counts for main and test sources. Resolve each unchecked
   receiver warning or document a reproducible tooling limitation and its follow-up.
   Introduce no new null-safety warnings.
2. Verify customer lookup for an unknown phone, a wallet-only username, a profile without
   a wallet, a normal match and self-lookup. Preserve masking and absent fields.
3. Add focused regression tests for any confirmed defect. Run `mvn -B -ntp verify` and
   recheck IDE diagnostics separately; a passing Maven build alone does not verify them.
