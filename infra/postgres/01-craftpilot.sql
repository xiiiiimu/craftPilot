\getenv app_user CRAFT_DB_USER
\getenv app_password CRAFT_DB_PASSWORD
\getenv app_database POSTGRES_DB

CREATE EXTENSION IF NOT EXISTS vector;
CREATE ROLE :"app_user" LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'app_password';
ALTER DATABASE :"app_database" OWNER TO :"app_user";
GRANT USAGE, CREATE ON SCHEMA public TO :"app_user";

CREATE SCHEMA IF NOT EXISTS craftpilot_app AUTHORIZATION :"app_user";
ALTER ROLE :"app_user" IN DATABASE :"app_database" SET search_path TO craftpilot_app, public;

-- U4-6: Agent platform DB on the same Postgres instance (also ensured by scripts/agent-platform-up.ps1).
-- Runs only on first init of an empty data directory.
CREATE DATABASE craftpilot_agent OWNER :"app_user";
