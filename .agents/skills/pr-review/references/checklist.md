# Review checklist

Select checks relevant to the changed paths.

- Trace money writes through retries, same-key payload conflicts, concurrent wallet access and rollback. Verify currency, decimal precision, consistent lock order, atomic postings, append-only corrections and balance agreement.
- Trace provider timeouts through status checks and replayed callbacks. Check transaction boundaries, event redelivery, projection recovery and safe AI fallbacks.
- Compare module dependencies and SQL ownership with the public interfaces and specs. Run ModularityTests for boundary changes.
- Exercise authorization across roles and resource owners. Check logs, model inputs and errors for personal data or credentials. Check API compatibility, limits and correlation IDs.
- Compare clean installs with upgrades from actual shipped histories. Check Flyway ordering, validation, backup restoration and restart. For runbooks verify network access, traffic isolation, readiness and failure handling with disposable synthetic data.
- Identify missing tests for the specific failure. Check test reports for skips, especially Docker-dependent integration tests.
