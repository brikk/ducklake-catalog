# DuckDB CLI hosting a Quack RPC listener that serves as the remote DuckLake
# catalog backend in tests. Client side is the DuckDB JDBC driver running
# in-process inside our JVM; this container is the out-of-process DatabaseInstance
# that breaks the connection-id self-RPC loop documented upstream in
# duckdb/ducklake's scripts/run_quack_tests.py.
#
# Pinned to match duckdb_jdbc:2.0.1.0 on the client side. Bumping this version
# requires the matching bump in gradle/libs.versions.toml (key: `duckdb`).

FROM debian:bookworm-slim

ARG DUCKDB_VERSION=v2.0.1

RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl \
 && rm -rf /var/lib/apt/lists/*

# Detect arch via `uname -m` rather than relying on $TARGETARCH — the latter is
# a buildkit-only built-in and isn't reliably populated under podman / vanilla
# `docker build`. DuckDB's GitHub release assets use `amd64` / `arm64` (not
# `aarch64`).
RUN set -eu; \
    case "$(uname -m)" in \
    x86_64)  DUCKDB_ARCH=amd64; DUCKDB_SHA256=b676268be4d39e4e41a904442c9796c9914e645cc085c7505f048f2c992b5eca ;; \
    aarch64) DUCKDB_ARCH=arm64; DUCKDB_SHA256=84e37891fcc45c887e30220f51a4914995cd8174139e87f8efd311ac83c956a7 ;; \
        *) echo "unsupported arch: $(uname -m)" >&2; exit 1 ;; \
    esac; \
    curl -fsSL "https://github.com/duckdb/duckdb/releases/download/${DUCKDB_VERSION}/duckdb-cli-linux-${DUCKDB_ARCH}.tar.gz" -o /tmp/duckdb.tar.gz; \
    echo "${DUCKDB_SHA256}  /tmp/duckdb.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/duckdb.tar.gz -C /usr/local/bin duckdb; \
    rm /tmp/duckdb.tar.gz; \
    chmod +x /usr/local/bin/duckdb

# Pre-pull the Quack extension at image build time so container startup doesn't
# pay the network round-trip. Quack ships as a core extension as of DuckDB
# 1.5.3 (announced 2026-05-20), so the stable repo is sufficient — no
# core_nightly or -unsigned flag required.
RUN duckdb -no-agent -batch -bail -c "INSTALL quack; LOAD quack; \
    SELECT CASE WHEN version() = 'v2.0.1' \
    AND (SELECT source_id FROM pragma_version()) = '8d78114e90' \
    AND (SELECT extension_version FROM duckdb_extensions() WHERE extension_name = 'quack') = '3bc63c01f8' \
    AND NOT current_setting('allow_unsigned_extensions') \
    THEN true ELSE error('Unexpected signed Quack/core release identity') END;"

COPY entrypoint.sh /usr/local/bin/quack-entrypoint.sh
RUN chmod +x /usr/local/bin/quack-entrypoint.sh

EXPOSE 9494
ENTRYPOINT ["/usr/local/bin/quack-entrypoint.sh"]
