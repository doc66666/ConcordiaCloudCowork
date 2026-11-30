#!/usr/bin/env bash
set -euo pipefail
psql --username postgres --dbname postgres -v ON_ERROR_STOP=1 \
  -v core_password="$CORE_DB_PASSWORD" -v collab_password="$COLLAB_DB_PASSWORD" -v chat_password="$CHAT_DB_PASSWORD" <<'SQL'
CREATE ROLE core_app LOGIN PASSWORD :'core_password';
CREATE ROLE collab_app LOGIN PASSWORD :'collab_password';
CREATE ROLE chat_app LOGIN PASSWORD :'chat_password';
CREATE DATABASE concordia_core OWNER core_app;
CREATE DATABASE concordia_collab OWNER collab_app;
CREATE DATABASE concordia_chat OWNER chat_app;
REVOKE CONNECT ON DATABASE concordia_core, concordia_collab, concordia_chat FROM PUBLIC;
GRANT CONNECT ON DATABASE concordia_core TO core_app;
GRANT CONNECT ON DATABASE concordia_collab TO collab_app;
GRANT CONNECT ON DATABASE concordia_chat TO chat_app;
\connect concordia_core
CREATE EXTENSION IF NOT EXISTS ltree;
SQL
