# 013 · Administrator request audit

Priority: P1-5 · Owner: adminaudit · Migration: V26

## Scope and privacy

Record each authenticated `POST`, `PUT`, `PATCH` or `DELETE` attempt under `/api/admin/**`,
including retries, unsuccessful validation, rolled-back operations and authenticated role
denials. Exclude reads, unauthenticated requests and other paths. The security filter wraps
authorization so that a denied request need not reach a controller.

Each entry has its own UUID, a database timestamp, the authenticated principal name, an
action (HTTP method and registered MVC route template), an optional target UUID and the
HTTP status. Where no route matches, use the method and a fixed `/api/admin/**` marker.
Extract only UUID-typed path variables, never a customer username or a free-form key.
Malformed identifiers yield no target. Never store raw URLs, query values, headers,
idempotency keys, bodies, exception details or response data.

## Storage and reading

`adminaudit` owns `admin_request_audit`; no domain table access or foreign keys. PostgreSQL
rejects updates, deletes and truncation. This does not protect against a privileged operator
changing the schema. Deploy V26 from the merged migration history after all earlier
migrations through V25. Resequence any late additions above V26 before deployment.

`GET /api/admin/audit?limit=50&cursor=…` requires ADMIN. Returns `items` and `nextCursor`,
newest first by `(recordedAt, id)`. Omit the cursor initially and pass the returned cursor
unchanged for the next page. The limit defaults to 50 and is clamped to 1–100.

## Guarantees and limits

Append synchronously in a separate transaction as the security chain unwinds. Record the
response status for synchronous handlers, or 500 for an escaping exception. An HTTP result
is not atomic evidence of a financial outcome: preserve and consult the domain's own audit,
receipts and journal. A process crash or audit-store failure can leave a gap. Log a sanitized
error on append failure without changing the original result or replaying the operation.
Requests rejected before authentication and asynchronous completion are outside this scope.

## Acceptance

Use real HTTP and PostgreSQL to verify successful and failed attempts, denial, unhandled
errors, safe metadata, read restrictions, bounded pagination and database immutability.
Verify module boundaries with `ModularityTests`.
