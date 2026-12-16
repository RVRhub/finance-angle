FROM python:3.13-slim-bookworm
RUN apt-get update \
    && apt-get install -y --no-install-recommends libseccomp2 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /planner
COPY worker.py fixture_sandbox.py plan.schema.json ./
COPY --chmod=0555 fake_cli.py ./
USER 65532:65532
ENTRYPOINT ["/usr/local/bin/python3", "-I", "/planner/worker.py"]
