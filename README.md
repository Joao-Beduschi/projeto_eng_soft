# Cloud Storage

Spring Boot cloud storage with a Thymeleaf web interface, PostgreSQL metadata, and private filesystem storage.

## Run with Docker

From the repository root, copy the example environment file if you do not already have a root `.env`. Set a local database password before the first start.

```bash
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

[Testing guide](docs/task-reports/TESTING_GUIDE.md) · [Docker implementation and verification](docs/task-reports/TASK_15_DOCKERIZATION_REPORT.md)

## Back up and recover data

Use the [backup and recovery guide](docs/BACKUP_AND_RECOVERY_GUIDE.md) to create verified database and object-storage backups, configure optional scheduling, or restore into a separate Compose project.
