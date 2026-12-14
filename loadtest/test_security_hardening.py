#!/usr/bin/env python3
"""Repository-level S5 security hardening tests (#73).

Verifies non-root runtime containers, absence of hard-coded secrets in properties/compose/CI,
explicit host IP port binding (including PostgreSQL), and parameterized database initialization.
"""
from __future__ import annotations

import re
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
BASELINE_JWT_SECRET = "404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970"


class SecurityHardeningS5Test(unittest.TestCase):
    def test_dockerfile_runtime_stage_runs_as_non_root_and_prepares_key_dirs(self) -> None:
        text = (REPO_ROOT / "Dockerfile").read_text(encoding="utf-8")
        stages = re.split(r"(?m)^FROM\s+", text)
        self.assertGreaterEqual(len(stages), 3, "Dockerfile should use a multi-stage build")
        runtime_stage = stages[-1]

        user_matches = re.findall(r"(?m)^\s*USER\s+(\S+)", runtime_stage)
        self.assertTrue(user_matches, "Runtime stage must declare a non-root USER")
        final_user = user_matches[-1].strip()
        self.assertNotIn(final_user.lower(), {"root", "0", "0:0"}, f"Runtime USER must not be root: {final_user!r}")

        self.assertIn("/var/lib/identity/keys", runtime_stage, "Runtime stage must pre-create identity key dir")
        self.assertIn("/var/lib/waiting-room/keys", runtime_stage, "Runtime stage must pre-create waiting-room key dir")

    def test_application_properties_contain_no_hardcoded_secrets(self) -> None:
        prop_files = sorted(REPO_ROOT.glob("*/src/main/resources/application.properties"))
        self.assertTrue(prop_files, "Expected service application.properties files")

        for path in prop_files:
            content = path.read_text(encoding="utf-8")
            self.assertNotIn(BASELINE_JWT_SECRET, content, f"Static baseline JWT secret found in {path}")
            self.assertNotRegex(
                content,
                r"(?im)^\s*jwt\.secret\s*=",
                f"Static jwt.secret property must not exist in {path}",
            )
            for line_no, raw_line in enumerate(content.splitlines(), start=1):
                line = raw_line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, value = (part.strip() for part in line.split("=", 1))
                lowered_key = key.lower()
                if "password" in lowered_key or "secret" in lowered_key:
                    self.assertRegex(
                        value,
                        r"^\$\{[A-Z0-9_]+:\}$",
                        f"{path}:{line_no} {key} must parameterize secret with an empty default, got {value!r}",
                    )

    def test_compose_and_ci_contain_no_unparameterized_secrets_and_bind_postgres_explicitly(self) -> None:
        compose_files = (
            REPO_ROOT / "docker-compose.yml",
            REPO_ROOT / "docker-compose.ha.yml",
            REPO_ROOT / "deploy/observability/compose.yml",
            REPO_ROOT / "deploy/observability/exporters.yml",
        )
        forbidden_defaults = {"123", "change-me", "changeme", "secret", "password"}

        for compose_path in compose_files:
            text = compose_path.read_text(encoding="utf-8")
            self.assertNotIn(BASELINE_JWT_SECRET, text, f"Static baseline JWT secret found in {compose_path}")
            for line_no, raw_line in enumerate(text.splitlines(), start=1):
                line = raw_line.strip()
                if not line or line.startswith("#"):
                    continue
                m = re.match(r"^(?:-\s*)?([A-Z0-9_]*(?:PASSWORD|SECRET)[A-Z0-9_]*)\s*[:=]\s*(.+)$", line)
                if not m:
                    continue
                key, val = m.group(1), m.group(2).strip().strip("\"'")
                m_env = re.match(r"^\$\{([A-Z0-9_]+)(?:([:?]-?)([^}]*))?\}$", val)
                self.assertIsNotNone(
                    m_env,
                    f"{compose_path}:{line_no} {key} must be parameterized via env var, got {val!r}",
                )
                assert m_env is not None
                default_val = (m_env.group(3) or "").strip()
                self.assertNotIn(
                    default_val.lower(),
                    forbidden_defaults,
                    f"{compose_path}:{line_no} {key} uses weak default {default_val!r}",
                )

        compose = (REPO_ROOT / "docker-compose.yml").read_text(encoding="utf-8")
        self.assertRegex(
            compose,
            r'-\s*"\$\{PRIVATE_IP:-127\.0\.0\.1\}:\$\{POSTGRES_PORT:-5432\}:5432"',
            "PostgreSQL port must bind PRIVATE_IP/127.0.0.1 explicitly, never 0.0.0.0",
        )
        self.assertNotRegex(
            compose,
            r'(?m)^\s*-\s*"?(?:0\.0\.0\.0:)?(?:\$\{POSTGRES_PORT:-5432\}|5432):5432"?\s*$',
            "PostgreSQL must not publish on all interfaces",
        )

        obs_compose = (REPO_ROOT / "deploy/observability/compose.yml").read_text(encoding="utf-8")
        self.assertIn("GF_SECURITY_ADMIN_PASSWORD: ${GRAFANA_ADMIN_PASSWORD:?}", obs_compose)

        ci = (REPO_ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        self.assertNotIn(BASELINE_JWT_SECRET, ci)
        self.assertNotRegex(ci, r"(?im)^\s*(?:POSTGRES_PASSWORD|SPRING_DATASOURCE_PASSWORD|JWT_SECRET):")

    def test_ha_overlay_guards_patroni_rest_api_and_isolates_etcd(self) -> None:
        overlay = (REPO_ROOT / "docker-compose.ha.yml").read_text(encoding="utf-8")
        self.assertRegex(overlay, r"PATRONI_RESTAPI_PASSWORD: \$\{PATRONI_RESTAPI_PASSWORD(:-[^}]*)?\}",
                         "Patroni's REST API must require a password from the environment")
        self.assertRegex(overlay, r"(?m)^  etcd:\n    internal: true$", "etcd must sit on an internal network")
        self.assertRegex(overlay, r"(?m)^x-etcd: &etcd\n  image: .*\n  networks: \[etcd\]$",
                         "etcd must join only its own network")

    def test_postgres_init_script_reads_passwords_from_environment(self) -> None:
        init_sql = (REPO_ROOT / "deploy/postgres/init.sql").read_text(encoding="utf-8")
        for psql_var, env_var in (
            ("sales_password", "SALES_DB_PASSWORD"),
            ("identity_password", "IDENTITY_DB_PASSWORD"),
            ("catalogue_password", "CATALOGUE_DB_PASSWORD"),
        ):
            set_pos = init_sql.find(f"\\set {psql_var} ''")
            getenv_pos = init_sql.find(f"\\getenv {psql_var} {env_var}")
            self.assertGreaterEqual(
                set_pos,
                0,
                f"deploy/postgres/init.sql must pre-initialize {psql_var} with \\set before \\getenv",
            )
            self.assertGreater(
                getenv_pos,
                set_pos,
                f"deploy/postgres/init.sql must call \\getenv {psql_var} {env_var} after \\set",
            )
        self.assertNotRegex(
            init_sql,
            r"(?i)CREATE\s+ROLE\s+\w+\s+LOGIN\s+PASSWORD\s+'[^']+'",
            "deploy/postgres/init.sql must not hard-code literal role passwords",
        )

    def test_deploy_lint_guardrails_pass(self) -> None:
        proc = subprocess.run(
            ["bash", str(REPO_ROOT / "deploy/lint.sh")],
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, f"deploy/lint.sh failed:\n{proc.stdout}\n{proc.stderr}")

    def test_payment_stub_prometheus_scrape_and_management_port(self) -> None:
        compose = (REPO_ROOT / "docker-compose.yml").read_text(encoding="utf-8")
        self.assertRegex(
            compose,
            r'-\s*"\$\{PRIVATE_IP:-127\.0\.0\.1\}:\$\{PAYMENT_STUB_MANAGEMENT_PORT:-9140\}:8081"',
            "payment-stub must publish management port 8081 on explicit host IP",
        )
        prometheus = (REPO_ROOT / "deploy/observability/prometheus.yml").read_text(encoding="utf-8")
        self.assertIn("job_name: payment-stub", prometheus)
        self.assertIn('"sut:9140"', prometheus)
        self.assertNotIn("pony" "tail:", prometheus)


if __name__ == "__main__":
    unittest.main()
