"""Platform settings from the environment (design section 10.2). Secrets are never logged or echoed in errors."""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from decimal import Decimal

MIN_SECRET_BYTES = 32
WORKFLOW_ID = "agent-platform"


def _int(name: str, default: int) -> int:
    raw = os.environ.get(name, "").strip()
    return int(raw) if raw else default


def _bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name, "").strip().lower()
    return default if not raw else raw in ("1", "true", "yes", "on")


@dataclass(frozen=True)
class Settings:
    database_url: str = ""
    api_secret: str = ""
    worker_secret: str = ""
    run_token_key: str = ""
    business_base_url: str = "http://127.0.0.1:18081"
    chat_base_url: str = ""
    chat_api_key: str = ""
    chat_model: str = "gpt-4o-mini"
    host: str = "127.0.0.1"
    port: int = 18082
    lease_seconds: int = 30
    run_timeout_seconds: int = 1200
    writeback_max_attempts: int = 8
    writeback_backoff_base: float = 1.0
    writeback_backoff_cap: float = 60.0
    max_output_tokens: int = 800
    research_token_budget: int = 24000
    max_turns: int = 8
    max_tool_calls: int = 16
    final_parse_repair: bool = True
    parallel_readonly_tools: bool = True
    parallel_readonly_limit: int = 4
    research_memory: bool = True
    research_memory_max_items: int = 5
    research_memory_max_tokens: int = 1500
    publish_research_report: bool = True
    input_usd_per_mtok: Decimal = Decimal("0.15")
    output_usd_per_mtok: Decimal = Decimal("0.60")
    expected_prompt_hash: str = ""
    expected_tools_hash: str = ""
    prompt_version: str = "5"
    terminal_sync_backoff_base: float = 1.0
    terminal_sync_backoff_cap: float = 300.0
    terminal_sync_interval: float = 5.0
    # U5: both off by default so the research tool list matches U4 byte-for-byte.
    delegation_enabled: bool = False
    followup_enabled: bool = False
    vision_delegation_quota: int = 1
    material_delegation_quota: int = 1
    # U6: all off by default.
    citation_self_check_enabled: bool = False
    explicit_plan_enabled: bool = False
    multi_agent_retrieve_enabled: bool = False
    citation_support_threshold: float = 0.5
    retrieve_delegation_quota: int = 3
    worker_id: str = field(default_factory=lambda: "ap-" + os.urandom(6).hex())

    @staticmethod
    def from_env() -> "Settings":
        env = os.environ.get
        return Settings(
            database_url=env("CRAFTPILOT_AGENT_DATABASE_URL", ""),
            api_secret=env("CRAFTPILOT_AGENT_API_SECRET", "").strip(),
            worker_secret=env("CRAFTPILOT_INTERNAL_WORKER_SECRET", "").strip(),
            run_token_key=env("CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY", "").strip(),
            business_base_url=env("CRAFTPILOT_BUSINESS_BASE_URL", "http://127.0.0.1:18081"),
            chat_base_url=env("CRAFTPILOT_CHAT_BASE_URL", ""),
            chat_api_key=env("CRAFTPILOT_CHAT_API_KEY", ""),
            chat_model=env("CRAFTPILOT_CHAT_MODEL", "gpt-4o-mini"),
            host=env("CRAFTPILOT_AGENT_HOST", "127.0.0.1"),
            port=_int("CRAFTPILOT_AGENT_PORT", 18082),
            lease_seconds=_int("CRAFTPILOT_AGENT_LEASE_SECONDS", 30),
            writeback_max_attempts=_int("CRAFTPILOT_AGENT_WRITEBACK_MAX_ATTEMPTS", 8),
            final_parse_repair=_bool("CRAFTPILOT_AGENT_FINAL_PARSE_REPAIR", True),
            parallel_readonly_tools=_bool("CRAFTPILOT_AGENT_PARALLEL_READONLY_TOOLS", True),
            parallel_readonly_limit=_int("CRAFTPILOT_AGENT_PARALLEL_READONLY_LIMIT", 4),
            research_memory=_bool("CRAFTPILOT_AGENT_RESEARCH_MEMORY", True),
            research_memory_max_items=_int("CRAFTPILOT_AGENT_RESEARCH_MEMORY_MAX_ITEMS", 5),
            research_memory_max_tokens=_int("CRAFTPILOT_AGENT_RESEARCH_MEMORY_MAX_TOKENS", 1500),
            publish_research_report=_bool("CRAFTPILOT_AGENT_PUBLISH_RESEARCH_REPORT", True),
            expected_prompt_hash=env("CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH", "").strip(),
            expected_tools_hash=env("CRAFTPILOT_AGENT_EXPECTED_TOOLS_HASH", "").strip(),
            delegation_enabled=_bool("CRAFTPILOT_AGENT_DELEGATION_ENABLED", False),
            followup_enabled=_bool("CRAFTPILOT_AGENT_FOLLOWUP_ENABLED", False),
            vision_delegation_quota=_int("CRAFTPILOT_AGENT_VISION_DELEGATION_QUOTA", 1),
            material_delegation_quota=_int("CRAFTPILOT_AGENT_MATERIAL_DELEGATION_QUOTA", 1),
            citation_self_check_enabled=_bool("CRAFTPILOT_AGENT_CITATION_SELF_CHECK_ENABLED", False),
            explicit_plan_enabled=_bool("CRAFTPILOT_AGENT_EXPLICIT_PLAN_ENABLED", False),
            multi_agent_retrieve_enabled=_bool("CRAFTPILOT_AGENT_MULTI_AGENT_RETRIEVE_ENABLED", False),
            retrieve_delegation_quota=_int("CRAFTPILOT_AGENT_RETRIEVE_DELEGATION_QUOTA", 3),
        )

    def validate(self) -> None:
        """Refuse to start on missing or weak secrets; messages name the variable, never its value."""
        for name, value in (("CRAFTPILOT_AGENT_API_SECRET", self.api_secret),
                            ("CRAFTPILOT_INTERNAL_WORKER_SECRET", self.worker_secret),
                            ("CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY", self.run_token_key)):
            if len(value.encode("utf-8")) < MIN_SECRET_BYTES:
                raise ValueError(f"{name} must be configured with at least {MIN_SECRET_BYTES} bytes")
        if self.worker_secret == self.run_token_key:
            raise ValueError("CRAFTPILOT_INTERNAL_WORKER_SECRET and CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY must differ")
        if not self.database_url:
            raise ValueError("CRAFTPILOT_AGENT_DATABASE_URL must be configured")
