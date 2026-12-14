# Finance Angle on Hetzner

The Hetzner Compose project runs the Spring Boot backend and PostgreSQL 18. PostgreSQL uses a project-scoped named volume mounted at `/var/lib/postgresql` and has no published host port. The API listens on host loopback at port 18080. Use Docker Engine 28.0.0 or later for localhost port isolation. [Docker port publishing documentation](https://docs.docker.com/engine/network/port-publishing/)

## Rehearse on an isolated project

Run these commands from the Finance Angle checkout on the rehearsal host. Use a host where loopback port 18080 is free and a rehearsal project with a fresh PostgreSQL 18 volume. Store the database password outside the Git checkout and Docker build context.

```sh
docker version --format '{{.Server.Version}}'
docker compose version
ss -lnt '( sport = :18080 )'
install -d -m 700 "$HOME/.config/finance-angle"
env_file="$HOME/.config/finance-angle/rehearsal.env"
if [ ! -e "$env_file" ]; then
  (
    umask 077
    password=$(openssl rand -hex 32) || exit 1
    printf 'FINANCE_ANGLE_DB_PASSWORD=%s\n' "$password" > "$env_file"
  )
fi

rehearsal() {
  docker compose -p finance-angle-rehearsal --env-file "$env_file" -f docker-compose.hetzner.yml "$@"
}

rehearsal config --quiet
rehearsal up --build --wait --wait-timeout 180
rehearsal ps
curl -fsS http://127.0.0.1:18080/actuator/health
```

Check that `docker compose ps` shows `127.0.0.1:18080->8080/tcp` for `app` and no host port mapping for `db`.

On a fresh rehearsal database, enter one synthetic transaction. Check that the summary reports the same single amount before and after the rehearsal project is stopped and started.

```sh
curl -fsS -H 'Content-Type: application/json' \
  -d '{"amount":12.34,"occurredAt":"2026-01-15T12:00:00Z","notes":"Synthetic deployment check"}' \
  http://127.0.0.1:18080/api/transactions
summary_url='http://127.0.0.1:18080/api/transactions/summary?period=MONTH&reference=2026-01-15T12:00:00Z'
curl -fsS "$summary_url"
rehearsal down
rehearsal up --wait --wait-timeout 180
curl -fsS "$summary_url"
rehearsal down
```

Use a dedicated environment file and the default `finance-angle` Compose project name for production after rollout approval. Metal Man connectivity will be verified from its runtime when the bot integration is wired.
