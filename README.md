# Cloud Storage

Spring Boot cloud storage with a Thymeleaf web interface, PostgreSQL metadata, and private filesystem storage.

## Run with Docker

From the repository root, copy the example environment file if you do not already have a root `.env`. Set a local database password before the first start.

```bash
umask 077
cp -n .env.example .env
docker compose config --quiet
docker compose up -d --build --wait
```

Open [Cloud Storage](http://localhost:8080/). Docker and Compose are sufficient for startup. Existing host-run installations should follow the data migration notes before switching to Compose. [Docker operations and storage migration](backend/README.md#run-the-complete-stack-in-docker).

For disposable email tests, start the same stack with the Mailpit override.

```bash
docker compose -f compose.yaml -f compose.mailpit.yaml up -d --build --wait
```

Open the [local Mailpit inbox](http://localhost:8025/). The override explicitly selects local email capture. Use the same Compose file arguments for subsequent commands in that mode.

[Testing guide](docs/task-reports/TESTING_GUIDE.md) · [Final Docker verification](docs/task-reports/TASK_15_FINAL_DOCKERIZATION_VERIFICATION_REPORT.md)

## Compare file versions

Open a file’s version history, choose **Compare versions**, and select a base and target revision. Unified and side-by-side views show additions, removals, and nearby unchanged text in either comparison direction. The feature works with JavaScript disabled and uses the same read permissions and text comparison limits as the API. [Comparison guide](backend/README.md#browser-version-comparison).

## Share a file

Use **Manage access** beside an owned file to share it with an existing account. **Shared by me** lists owned files with active grants, and **Shared with me** provides downloads and version history. VIEW grants read access and EDIT also allows revision upload and restoration. Both roles use the original file and its existing history. Revocation takes effect for future access. Copies already downloaded remain with the recipient. [Sharing routes and permissions](backend/README.md#sharing-management-in-the-browser).

## Back up and recover data

Use the [backup and recovery guide](docs/BACKUP_AND_RECOVERY_GUIDE.md) to create verified database and object-storage backups, configure optional scheduling, or restore into a separate Compose project. The final recovery verification covers collaborations, historical permissions and security review before exposure. [Task 16 report](docs/task-reports/TASK_16_FINAL_BACKUP_RESTORATION_VERIFICATION_REPORT.md).
