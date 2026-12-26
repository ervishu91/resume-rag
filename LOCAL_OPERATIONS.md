# Local library operations and data handling

This deployment serves one trusted OS user and a single library. It deliberately uses local Lucene. It does not provide shared storage, concurrent servers, account separation within a library, or automatic failover. Keep the machine and its OS account private. Do not publish the port or forward it through a proxy.

## Access and configuration

Run from the project directory. The default data root is `$PWD/data`. For a stable location set `RESUME_DATA_DIR` to an **absolute, dedicated directory** before starting. The app restricts that directory, its records and index to owner access. Never point it at a home directory or project root. Keep the directory outside source control and cloud sync. Use a volume protected by disk encryption. Files contain readable personal data for the OS owner.

The single owner credential authorizes all operations, including bulk profile reads and deletes. Only the static UI is public. Requests use Authorization Bearer, no login cookies, and same-origin checks on browser requests. The UI holds the credential in memory. To rotate, stop the server, move `owner.token` out of the data directory into private temporary storage, restart to generate a new token, verify access and dispose of the old credential. To renew the one-year local certificate, stop the server and move `local.p12`, `localhost.pem` and `tls.password` together out of the data directory. Verify the new certificate fingerprint before signing in. Never share the private key, password or token.

Spring properties in `src/main/resources/application.properties` control retrieval, port, quotas, upload and provider settings. Examples of overrides are `RESUME_MAXFILES=100`, `RESUME_REQUESTSPERMINUTE=40`, `RESUME_UPLOADSPERHOUR=20`, `RESUME_MODELCALLSPERHOUR=80`, `RESUME_CODEXMODEL` and `RESUME_CODEXTIMEOUTSECONDS`. The model defaults to the signed-in Codex CLI selection. The API defaults to 60 authenticated requests per minute, 30 multipart operations per hour, 120 provider calls per hour and 200 distinct files. Automatic resume questions can use two calls. Limits reset on restart. A busy provider, exhausted budget or full library returns HTTP 429. A replacement can reuse its filename at capacity.

## Handling and retention

- Process only resumes you have authorization to use for the current review. Review the provider's data handling before uploading. Resume and job text go to Codex during extraction. Questions and any selected excerpts also go to Codex. Ephemeral execution does not set provider retention.
- The app stores extracted resume text, pages, filenames, candidate contact fields, skills and vectors until the owner deletes them. Review and remove stale records when their purpose ends. Job descriptions and chat history have no application database. Clear browser results by locking or refreshing. Temporary files and backups require the same controls as source documents.
- Use the UI Remove action or `scripts/api files -X DELETE -G --data-urlencode 'name=example.pdf'`. Deletion removes the source record and commits vector deletion. Lucene may keep deleted bytes in segments until compaction or rebuilding. This is logical deletion. It cannot erase prior backups, browser copies or provider records.
- Audit events include the request ID, owner/anonymous classification, method, allowlisted endpoint and status. Keep logs private. No resume text, filenames, questions, credentials or answers belong in logs.
- Only passive text PDFs with the correct signature and MIME type are accepted. PDFs are scanned for active content and parsed in a separate JVM with heap, direct memory and wall-clock limits. This is not a full OS sandbox or antivirus service. Avoid untrusted sources. TXT job descriptions require text/plain and strict UTF-8. Verify model output and source references manually. Do not use rankings for automated hiring decisions.

## Migration and repair

Before an initial upgrade, stop the previous server and back up its legacy index on encrypted media. On first startup a library without the schema marker imports live chunks and existing profiles from legacy Lucene commit metadata. Missing legacy profiles stop migration. Recover them from a trusted backup or re-upload the source resumes to a fresh directory. Migration never contacts Codex. Each version-1 record has an ID, revision, READY status, extracted chunks and profile. The original PDF is not retained.

Atomic record replacement precedes Lucene commit. If a write fails after that point, restart and check the file list before retrying. Startup compares live vectors, dimensions, embedding model version, revision, counts, page and text against the records. It rebuilds stale or missing search data. The owner lock prevents simultaneous writers. Never edit the records by hand.

Stop the server before running either maintenance command. Use the same data directory and app version.

```sh
mvn package -DskipTests
RESUME_MAINTENANCE=check java -jar target/resume-rag-1.0.0.jar
RESUME_MAINTENANCE=rebuild java -jar target/resume-rag-1.0.0.jar
```

Check exits unsuccessfully for missing or inconsistent vectors. Rebuild recreates vectors from saved text with local MiniLM. It does not re-extract skills, require PDF originals or call Codex. For an unreadable index, move the damaged index aside while stopped and rebuild from verified records. Missing or invalid records require a backup. Check cannot detect data missing from both stores.

## Encrypted backup and restore on macOS

Stop the app. Use a private destination outside the project. For the original pre-migration index use `index` instead of `index.records` as the source. Do not include TLS keys or the bearer token. Use a unique backup filename and store the prompted password separately.

```sh
umask 077
hdiutil create -encryption AES-256 -srcfolder "${RESUME_DATA_DIR:-$PWD/data}/index.records" "$HOME/resume-records.dmg"
hdiutil verify "$HOME/resume-records.dmg"
```

To restore, mount the image read-only and copy the contents of the directory containing `schema-v1` and JSON files to a new private data root under `index.records`. For a legacy backup copy the Lucene files under `index` instead. Point `RESUME_DATA_DIR` at that new root, run rebuild and check, then start the server and verify expected counts and representative searches. Reapply deletions made after the backup. Unmount the image, restrict access to the owner and dispose of expired backups. Keep the original directory until restore is verified.
