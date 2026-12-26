# Production Readiness Assessment

## Local implementation update

The sections below preserve the original assessment. The revised build remains a single-owner loopback application. See [local operations](LOCAL_OPERATIONS.md) for access, limits, storage, maintenance commands and residual risks.

- Priority 1 now includes a private owner token, HTTPS, browser origin checks, upload validation, a bounded PDF worker, request and provider quotas, structured audit events, extraction validation and citation checks. Directory permissions isolate local data. The host must supply disk and backup encryption. This does not implement multi-user authorization or a hardened OS sandbox.
- Priority 3 keeps local Lucene by design. Private versioned records replace profile commit metadata. The server migrates legacy libraries, reconciles stale search data and rejects another writer. Maintenance commands support verification and local reindexing. Shared, replicated hosting is outside this local deployment.
- The synchronous API remains in place. The Codex adapter bounds concurrency and execution time. The index still serializes library operations. There is no asynchronous job scheduler or distributed quota service.
- Verify with `mvn verify -Peval -Deval.mode=offline -DcompareBaseline=true` and `python3 scripts/check-local.py` after packaging. The transport test starts an isolated HTTPS server with a synthetic resume and fake provider.

## Original assessment

**Quality: good prototype / not production-ready**

The implementation is well structured for a local single-user application, has useful unit and evaluation coverage, and uses sensible boundaries around PDF parsing, Lucene retrieval, and LLM calls. It is not currently suitable for an internet-facing or multi-tenant backend without substantial hardening.

Validation performed:

- `mvn test -q` passed.
- `mvn package -q -DskipTests` passed.
- Maven tests cover PDF upload, replacement/removal, persistence, retrieval thresholds, routing, and matching.
- Evaluation profiles cover offline retrieval/ranking and optional live Codex checks.

## Priority 1: Security and trust boundaries

1. **Remove or replace the header-only gate**

   `/api` requires `X-Resume-App=1`, but this header is not authentication or authorization. Anyone able to reach the service can upload resumes, read indexed profiles, ask questions, and delete files.

   Add authenticated sessions or bearer-token authentication, CSRF protection for browser mutations, and authorization that assigns data ownership. Do not expose the service outside a protected network until this is addressed.

2. **Protect data at rest and in transit**

   The Lucene index contains plaintext resume text, filenames, pages, vectors, and extracted contact/profile values. It is unencrypted, as is the current local HTTP server.

   Move hosting behind TLS, encrypt or isolate persistent storage, define retention and deletion behavior, and ensure backups are encrypted and access-controlled. Add a formal privacy/data-handling policy before processing real resumes.

3. **Validate uploaded content**

   The PDF check is filename-based (`.pdf`) and Lucene parsing confirms that PDFBox can read the content. Add MIME and magic-byte validation, reject encrypted/password-protected PDFs, bound decompressed PDF resources, and scan or sandbox file processing.

   The TXT job-description route decodes strict UTF-8 and should retain explicit UTF-8 validation, but it has no MIME validation.

4. **Make mutation APIs auditable and rate-limited**

   Upload, delete, matching, and model calls have no rate limiting, quota controls, audit logs, or per-user limits. Add request limits, model-cost limits, upload quotas, and structured audit events that exclude resume text and prompts.

5. **Reduce prompt-injection exposure**

   Resume and job text are sent to Codex with instructions to treat them as untrusted. This is a useful defense, but it is not a security boundary. Keep Codex tools, shell, apps, web search, and subagents disabled, and add post-output validation for JSON and citations.

## Priority 2: Concurrency and reliability

1. **Remove or narrow global synchronization**

   `ResumeIndex` synchronizes every upload, search, profile lookup, match, file-list, and delete method. `Codex.ask` also has a global lock. This serializes unrelated users and can make all API operations block behind a slow Codex call or large PDF.

   Use short Lucene-writer/read locks, an explicit executor, bounded queues, and per-operation timeout/cancellation. Keep the expensive embedding, PDF parsing, and Codex generation off shared application locks.

2. **Add bounded model and worker executors**

   Codex has a 120-second process timeout but no HTTP timeout policy, queue, retry policy, or concurrency limit. A burst of requests can consume process slots, memory, and account quotas unpredictably.

   Use Spring async or dedicated executors with bounded queues, maximum concurrency, cancellation, circuit breaking, and retry rules limited to transient process failures.

3. **Separate synchronous and asynchronous states**

   Upload currently performs PDF parsing, profile extraction, embedding, Lucene document creation, and commit in one request. This is simple but may exceed API latency budgets for large PDFs.

   For production, introduce a job state machine (`QUEUED`, `PROCESSING`, `COMPLETED`, `FAILED`) and accept uploads asynchronously. Preserve the existing synchronous API for compatibility or provide an explicit mode.

4. **Improve process cleanup and interruption handling**

   The Codex process is forcibly destroyed on timeout. Keep complete cleanup, re-interrupt threads after `InterruptedException`, and report explicit timeout, provider failure, and cancellation categories rather than a generic `Codex failed`.

   Add process/prompt size limits and ensure temp directories are removed even if process or file operations fail.

## Priority 3: Persistence and multi-instance behavior

1. **Replace the local filesystem index model for scaled deployment**

   Lucene data is stored in `data/index` and is process-local. It will not support horizontal scaling, zero-downtime restarts, replicas, or cross-instance consistency.

   Introduce a managed document/vector store or share a durable replicated Lucene-compatible service. Add explicit migrations and backup/restore procedures.

2. **Move from commit metadata profiles to durable records**

   Candidate profiles are stored in Lucene commit user data (`profile:<filename>`), with lazy migration for older files. This works locally but couples profile schema and data lifecycle to Lucene commits.

   Move to a relational or document database for resumes, profiles, and processing status. Use Lucene or a vector database only for retrieval, and keep migration/version fields explicit.

3. **Add storage invariants and repair commands**

   Replacement and deletion should be tested after crashes and concurrent restarts. Add orphan detection, reindex support, deterministic rebuild from authorized source documents, and consistency checks between profile records and vectors.

4. **Make paths and configuration environment-aware**

   `data/index` is relative to the process working directory. In containers or orchestrators, this makes index location and persistence operator-dependent.

   Externalize the index path, configuration, model/provider settings, and limits. Validate startup configuration and fail fast on unsafe values.

## Priority 4: API, validation, and domain correctness

1. **Adopt typed request/response contracts**

   The controller currently uses one header-gated mapping and primitive response types. Add versioned DTOs, OpenAPI documentation, stable error objects, correlation IDs, and explicit HTTP status codes.

2. **Standardize validation and errors**

   Add bean validation and a global exception handler for provider, timeout, PDF, content-limit, and index failures. Do not leak local paths or process internals.

   Distinguish `400` for invalid input, `413` for oversized uploads, `429` for quota/rate limits, `502`/`503` for provider/storage failures, and `504` for provider timeout.

3. **Correct and document ranking semantics**

   Job matching combines a normalized cosine component and skill coverage at 50/50. `score` is a ranking heuristic, not a candidate likelihood. Document that it is advisory and must not be used for automatic hiring decisions.

   Preserve best-candidate/jD passage semantics, and consider candidate-level requirement aggregation, alias normalization, and confidence/uncertainty rather than only chunk-level or profile-level matches.

4. **Improve filename and identity behavior**

   Replacing the same filename replaces the previous version, while different names are independent. Add an immutable resume ID, stable versions, explicit duplicate/replace semantics, and Unicode normalization.

   Do not expose extracted PII in bulk APIs unless the caller is authorized.

## Priority 5: Observability and operations

1. **Add health and metrics**

   Add Spring Boot Actuator with `/health`, `/ready`, and `/live` endpoints. Export metrics for request latency, upload size, Lucene document count, embedding/search latency, Codex calls, provider failures, queue depth, and process cleanup.

2. **Add structured logs and traces**

   Use structured, correlation-aware logs. Never log resume text, prompts, extracted PII, API keys, or full provider responses. Trace upload, retrieval, provider routing, answer generation, and match runs.

3. **Add graceful shutdown**

   Stop accepting new work, drain active requests, cancel provider processes, flush Lucene commits, and close readers/writers cleanly. Add container startup/readiness probes.

4. **Provide deployment assets**

   Add a container image, Docker Compose or Kubernetes manifests, resource limits, JVM/native dependencies, persistent-volume configuration, secrets injection, and documented minimum memory/CPU requirements.

## Priority 6: Quality and verification

1. **Strengthen test boundaries**

   The current unit tests are strong for core behavior, but they use standalone MockMvc and fake Codex implementations. Add full Spring context tests, real multipart transport tests, provider timeout/failure tests, process-interruption tests, malformed PDF/TXT tests, and concurrent upload/search tests.

2. **Add determinism and quality gates**

   Version the embedding model and fixtures, pin provider/model configuration, and record model/provider versions in evaluation reports. Add independent judge review and a larger anonymized/authorized test set before relying on production quality metrics.

3. **Expand security and dependency checks**

   Add dependency vulnerability scanning, Maven build reproducibility checks, static analysis, container scanning, and secret scanning in CI. Pin the JDK/runtime and native embedding runtime dependencies.

4. **Complete evaluation packaging**

   The evaluation profile and baselines are sophisticated. Production CI should distinguish fast unit tests from live evaluation, run offline evaluation on normal builds or scheduled jobs, and require explicit approval for live or baseline changes.

## Recommended implementation sequence

1. Authentication, authorization, ownership, TLS, and secrets.
2. Secure multipart validation and resource limits.
3. Bounded executors, provider timeout/circuit breaker, and async upload state.
4. Separate database metadata from Lucene/vector retrieval.
5. Structured DTOs, errors, metrics, tracing, and health checks.
6. Replicated/durable persistence and container deployment.
7. Independent quality testing and authorization-aware data governance.
