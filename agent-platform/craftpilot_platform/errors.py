"""Failures with the ApiFailure codes of the contract (section 4); callers branch on ``code`` only."""

from __future__ import annotations

# Codes that mean "this run is no longer ours": stop reasoning, never retry the side effect.
FENCE_CODES = frozenset({"LEASE_FENCE", "RUN_CANCELLED", "RUN_NOT_ACTIVE", "DEADLINE", "RUN_TOKEN_INVALID"})
BUDGET_CODES = frozenset({"MAX_TURNS_EXCEEDED", "TOKEN_BUDGET_EXCEEDED", "COST_BUDGET_EXCEEDED"})


class PlatformError(Exception):
    def __init__(self, code: str, message: str = "", status: int = 409, retryable: bool = False):
        super().__init__(message or code)
        self.code = code
        self.message = message or code
        self.status = status
        self.retryable = retryable


class LeaseLost(PlatformError):
    """The run was fenced (taken over, cancelled, expired or past its deadline)."""

    def __init__(self, code: str = "LEASE_FENCE", message: str = ""):
        super().__init__(code, message or code, status=409)


class BudgetStop(PlatformError):
    """A budget refused the next turn or tool call; the run fails with ``code`` as terminal_reason."""


class ToolRefused(PlatformError):
    """The tool gateway refused a call outright (unknown tool, invalid arguments); the run fails."""


def invalid(message: str) -> PlatformError:
    return PlatformError("INVALID_REQUEST", message, status=400)
