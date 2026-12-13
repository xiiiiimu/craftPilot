-- Agent DB 0003: cached OpenAI tool schemas fetched from Java tool_release at startup.
CREATE TABLE tool_release_cache (
    content_hash varchar(128) NOT NULL PRIMARY KEY,
    openai_tools jsonb NOT NULL,
    fetched_at timestamptz NOT NULL DEFAULT clock_timestamp()
);