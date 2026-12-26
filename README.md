# Resume RAG

[![Verify](https://github.com/ervishu91/resume-rag/actions/workflows/verify.yml/badge.svg)](https://github.com/ervishu91/resume-rag/actions/workflows/verify.yml)
[![Java 21](https://img.shields.io/badge/Java-21-235347)](pom.xml)

Ask questions about resume PDFs, inspect the passages behind each answer, or compare a temporary job description against a local library. Built with **Java 21, Spring Boot, LangChain4j and Apache Lucene**.

[Watch the 20-second demo](docs/demo.mp4) · [Quick start](#start) · [Evaluation harness](#evaluation-harness) · [Local operations](LOCAL_OPERATIONS.md)

![Resume desk showing skill coverage and semantic scores for synthetic backend resumes](docs/matching.png)

The screenshots and silent demo replay recorded results from synthetic fixtures. No personal library or provider credentials are included.

## Why use hybrid ranking?

In one backend search, the resume listing Java, Spring Boot, Kafka and AWS ranked **sixth** by cosine similarity. Combining normalized similarity with the fraction of required skills found in the resume moved it to **first**. The [matcher](src/main/java/resume/JobMatcher.java) returns both components so a reviewer can see why the ordering changed.

| Synthetic job | Cosine NDCG@5 | Hybrid NDCG@5 |
| --- | ---: | ---: |
| Backend | 0.389 | 1.000 |
| Data | 0.945 | 1.000 |
| Frontend | 0.692 | 1.000 |
| Cloud infrastructure | 0.949 | 0.996 |
| Product design | 0.932 | 1.000 |
| **Mean** | **0.781** | **0.999** |

These are development results on [10 synthetic resumes](src/test/resources/evals/resumes.json) and [five graded jobs](src/test/resources/evals/jobs.json). The offline comparison reuses recorded skill extractions. It measures ranking on this small dataset and cannot establish real-world accuracy or fairness. Use the score for review only. Never automate hiring decisions from it.

Reproduce both rankings with JDK 21 and Maven. No Codex login is needed for this check.

```sh
mvn verify -Peval -Deval.mode=offline -DcompareBaseline=true
```

Open `target/evaluation-reports/offline/results.html` to inspect each ranking and retrieval case. [GitHub Actions](.github/workflows/verify.yml) runs the offline comparison and an HTTPS smoke test on pushes and pull requests.

## Architecture

```mermaid
flowchart TD
    UI["Browser or CLI"] --> API["Spring Boot · loopback HTTPS · bearer token"]
    API -->|Resume PDF| PDF["PDFBox worker → overlapping passages"]
    PDF --> Extract["Codex · profile and skills"]
    Extract --> Records["Private versioned records"]
    Records --> Embed["LangChain4j · local MiniLM embeddings"]
    Embed --> Index["Lucene vector index"]
    API -->|Question| Router["Auto route or manual override"]
    Router -->|General| Answer["Codex answer"]
    Router -->|Resume| Retrieve["Top K with cosine threshold"]
    Index --> Retrieve
    Retrieve -->|Selected excerpts| Answer
    API -->|Temporary job description| JD["Codex skills + local embeddings"]
    JD --> Rank["Rank by similarity and skill coverage"]
    Records --> Rank
    Index --> Rank
```

- **Storage and recovery.** Extracted text and profiles are the source of truth. Rebuilding Lucene uses local embeddings and needs no model API calls.
- **Question answering.** Resume questions use the best qualifying passages. A search with no matches skips answer generation. Job matching scans every resume independently of this cutoff.
- **Privacy.** The app runs on one machine for one owner. Codex receives document text for extraction, questions and retrieved evidence. Review [data handling](LOCAL_OPERATIONS.md) before uploading personal information.

<details>
<summary>See a cited answer and its supporting evidence</summary>

![Synthetic answer showing the supporting PDF passage and cosine score](docs/answer.png)

</details>

## Start

Use macOS or Linux with POSIX permissions, JDK 21+, Maven and the Codex CLI on your PATH. Run these commands from the project directory.

```sh
codex login status
mvn spring-boot:run
```

If signed out, run `codex login`. Open https://127.0.0.1:8081. The first run generates a local self-signed certificate. Compare the SHA-256 fingerprint in your browser with `openssl x509 -in data/localhost.pem -noout -fingerprint -sha256` before accepting the local certificate. Read `data/owner.token` privately and paste it into the unlock field. On macOS use `pbcopy < data/owner.token` and clear the clipboard after pasting. The browser forgets the token on refresh.

For API calls use `scripts/api files`. The helper trusts the generated certificate and sends the bearer token in a header. The old X-Resume-App header no longer grants access. The helper reserves stdin for authentication. Use actual file paths with curl options.

You can add one or more text-based resumes. Each PDF can contain up to 12 pages and 100 chunks, with a 5 MB file limit. Scans require OCR first. Uploading the same filename replaces the previous version. Different names are searched together.

## What happens to a question?

- **Auto route** asks Codex to answer general questions directly or signal that it needs resume evidence. A resume question takes a second call. Routing can misclassify questions, so you can select either mode manually.
- **Resume only** searches the local index and sends up to four matching excerpts to Codex with instructions to cite evidence and flag missing details. Expand numbered excerpts to check the answer. Try “What Java projects are on my resume?”
- **General only** skips retrieval. Try “Explain dependency injection in Java.”

Each question is independent. PDFBox extracts text by page. LangChain4j runs All-MiniLM-L6-v2 locally on overlapping text chunks. Apache Lucene stores vectors, plaintext excerpts, filenames and page numbers under `data/index` and searches by cosine similarity. Search can miss details, especially across multiple resumes.

## Privacy and operation

Use only your own trusted resume files. Uploads are limited to PDFs but their subject matter is not validated. The app keeps no original PDF. Private local records in `data/index.records` are authoritative. Removing only the vector index triggers a rebuild. Use the remove button for deletion. See [local operations and data handling](LOCAL_OPERATIONS.md) for permissions, retention, migration, backup, repair and limitations.

Codex runs through the CLI using your existing login, with ephemeral sessions, a read-only sandbox and shell, apps and web search disabled. Resume text, job descriptions, questions and retrieved data go to Codex and count toward your usage. A single owner token controls one private library. Keep the server on loopback.

Run `mvn test` for local tests or `mvn -Dlive=true test` to also send synthetic examples through Codex.

## Synchronous resume upload

Send one multipart field named `file` with a matching MIME type.

```sh
scripts/api resumes \
  -F 'file=@/path/to/resume.pdf'
```

HTTP 200 means PDF extraction, page-based chunking (up to 600 characters with 90 characters of overlap), local embedding generation and the Lucene commit have completed. You can search immediately. Example response for a two-page document with four chunks

```json
{"filename":"resume.pdf","pages":2,"chunks":4,"embeddings":4,"profile":{"name":"Sam Lee","email":null,"phone":null,"skills":["Temporal"]}}
```

Invalid or textless PDFs return HTTP 400. Failed validation leaves any existing version intact. The web UI uses POST /api/files, which runs the same pipeline and returns the updated file list.

## Candidate profiles

Codex extracts skills and the candidate’s contact details synchronously on upload. The app keeps contact values only when found verbatim in the PDF text. Missing values are null. Extraction can miss details or misidentify the owner, so verify before use. Upload only resumes you are authorized to process.

List profiles by filename with the following command. Startup imports existing profiles from legacy Lucene commits. Replacement and deletion update the source record and commit the corresponding vector changes before success.

```sh
scripts/api resumes | jq
```

## Retrieval and diagnostics

In src/main/resources/application.properties, set `resume.top-k` (default 4, range 1–100) and `resume.min-cosine` (default 0.10, range −1 to 1). Restart to apply changes. Existing vectors work without re-uploading. A higher threshold may miss useful evidence. If no chunks qualify, the resume route skips answer generation.

POST /api/ask returns ranked sources with raw cosine similarity and a diagnostics object. Source order matches citation numbers. Cosine measures similarity, not factual confidence. Expand the timing summary in the web UI or run

```sh
scripts/api ask \
  -H 'Content-Type: application/json' \
  -d '{"question":"What are my technical skills?","mode":"auto"}' |
  jq '{route,diagnostics,sources:[.sources[] | {file,page,cosine}]}'
```

Timings are server-side milliseconds. routingMs counts a separate Codex routing call. For an automatic general answer, a single call handles both tasks and is counted once under llmMs. Codex times include CLI startup and waiting. embeddingMs measures query embedding and searchMs measures index access and retrieval. totalMs covers the handler through answer generation.

## Rank all resumes against a temporary job description

Use **Match resumes to a job** in the browser or send a text-based PDF or UTF-8 TXT file (5 MB maximum, up to 12 PDF pages and 100 chunks).

```sh
scripts/api jobs/match \
  -F 'file=@/path/to/job.pdf'
```

The response is an array with one entry per indexed filename, sorted by descending score and then filename. An empty library returns an empty array. Use distinct filenames when adding resumes.

- **score** is now the hybrid ranking score on a 0–1 scale. The formula is `0.5 × ((semanticSimilarity + 1) / 2) + 0.5 × (matched count / required count)`. When no requirements are extracted, the score is just normalized cosine similarity. A missing resume skill counts as unmatched, so check for extraction errors. Clients using the former raw cosine score should read `semanticSimilarity` instead.
- **semanticSimilarity** averages the best cosine similarity in that resume for each job description chunk. Values range from −1 to 1 and measure text similarity. They do not estimate a candidate's likelihood of success.
- **matchingSkills** lists the intersection of extracted skills and required JD skills. Codex is prompted to normalize names. Comparison ignores case, but differing aliases can still lead to misses.
- **skillMatchPercentage** is 100 times the matched count divided by the required count, or null for no requirements. **missingSkills** means absent from the extracted profile. Each result also includes **requiredSkills**, **name**, **email** and **phone**.

This endpoint scans all live vectors independently of the chat search settings. It sends each job description to Codex for skill extraction. The app does not index the description or retain match history. Provider data handling applies. Results remain visible in the browser until replaced, refreshed or the library changes.

## Evaluation harness

Run from the project root on JDK 21 or newer. The evaluation profile runs at Maven's verify phase, after ordinary tests. Each run builds PDFs from synthetic text and uses a JUnit temporary Lucene directory. It never connects to the running server or opens the resume library.

| Command | Coverage | Codex usage |
| --- | --- | --- |
| `mvn test` | Functional and metric unit tests | None by default |
| `mvn verify -Peval -Deval.mode=offline` | PDF text, 30 retrieval probes, 5 job rankings across 10 resumes | None |
| `mvn verify -Peval -Deval.mode=smoke` | Offline checks plus extraction, matching, routing, answers and judging for the first 4 questions | About 26 calls |
| `mvn verify -Peval` | All checks and all 50 questions | About 155 calls |

Live modes use your signed-in Codex CLI. Calls are sequential and count toward usage. Only synthetic inputs belong in `src/test/resources/evals`. Offline ranking replays the skill lists extracted during the original synthetic smoke run from `recorded-skills.json`. It recomputes embeddings and compares hybrid and cosine-only orderings on the same inputs. Each job case includes both NDCG values. Refresh the recorded lists from live outputs when changing fixtures. The original baseline measures cosine-only ranking. Offline results cannot measure extraction drift.

Open `target/evaluation-reports/<mode>/results.html` for the dashboard and expandable case details. The folder also contains `summary.json`, `cases.json` and `failures.json` (blocking failures only). Each run replaces its mode's reports. Maven clean removes reports, leaving accepted baselines intact.

### Interpreting results

- PDF completeness averages the fraction of source lines recovered in stored chunks. Contact accuracy counts exact field matches including expected nulls.
- Skill, JD requirement and matched-skill precision, recall and F1 use micro counts across cases after trimming and case folding. Aliases are distinct unless normalized by the model.
- Recall@K checks one labeled passage per answerable question, including its filename and evidence string. It tests search independently of routing. Fact coverage checks whether a reference phrase appears in the answer. Review synonyms manually.
- Ranking uses mean NDCG@5 with exponential gains from synthetic 0–3 relevance grades. Inspect grades in `jobs.json` before adopting them as business requirements.
- A separate Codex call judges each answer. Faithfulness counts resume questions with no unsupported candidate claims. Hallucination rate is the fraction with at least one unsupported claim. Abstention can be faithful while failing relevance. Relevance includes general questions. The same model family generates and judges answers, so independently review disputed cases before relying on scores.
- P50 and P95 measure the question handler, including routing and generation, excluding judging. Smoke results cover only four answers and are useful for checking integration. They are too small to estimate production accuracy.

### Regression checks

```sh
mvn verify -Peval -Deval.mode=offline -DcompareBaseline=true
mvn verify -Peval -Deval.mode=offline -Dresume.top-k=6 -Dresume.min-cosine=0.15
```

Use `-DcompareBaseline=true` to fail on quality drops greater than two percentage points, or a corresponding increase in hallucination rate. Latency is informational. The comparison requires a matching mode and dataset fingerprint. Baseline files live outside the build directory. To approve a new reference after reviewing its cases, copy the relevant summary manually, for example

```sh
cp target/evaluation-reports/live/summary.json eval-baselines/live.json
```

Targets in `src/test/resources/evals/targets.json` are advisory unless you add `-Deval.strict=true`. Strict mode fails on any missed target measured in the selected mode, even without a regression. Execution errors always fail the build. The fixtures include missing contacts, optional and negated requirements, an embedded instruction, and questions about absent salary data. They are small, single-column synthetic examples. Add representative, authorized, anonymized examples before drawing conclusions about real resumes.
