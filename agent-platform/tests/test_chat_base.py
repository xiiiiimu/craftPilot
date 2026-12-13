"""Chat base URL joining must match Java ChatModelGateway (append /v1 when missing)."""

from craftpilot_platform.gateway.model import normalize_chat_base


def test_normalize_chat_base_appends_v1():
    assert normalize_chat_base("https://api.openai.com") == "https://api.openai.com/v1"
    assert normalize_chat_base("https://api.openai.com/") == "https://api.openai.com/v1"


def test_normalize_chat_base_keeps_existing_v1():
    assert normalize_chat_base("https://api.openai.com/v1") == "https://api.openai.com/v1"
    assert normalize_chat_base("https://api.openai.com/v1/") == "https://api.openai.com/v1"
