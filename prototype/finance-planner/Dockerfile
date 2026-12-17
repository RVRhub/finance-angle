FROM python:3.13-slim-bookworm
RUN apt-get update \
    && apt-get install -y --no-install-recommends libseccomp2 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /planner
COPY worker.py attempt_budget.py fixture_sandbox.py plan.schema.json ./
COPY --chmod=0555 fake_cli.py ./
RUN install -d -o 65532 -g 65532 -m 0700 /var/lib/finance-planner \
    && python3 -Bc 'from attempt_budget import STATE_PATH, provision; provision(STATE_PATH)' \
    && chown 65532:65532 /var/lib/finance-planner/attempts.db \
    && chmod 0600 /var/lib/finance-planner/attempts.db
USER 65532:65532
ENTRYPOINT ["/usr/local/bin/python3", "-EsB", "/planner/worker.py"]
