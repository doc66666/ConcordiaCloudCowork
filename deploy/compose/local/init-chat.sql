-- Local development only. Run as the existing Postgres administrator; never reset existing roles/passwords.
SELECT 'CREATE ROLE chat_app LOGIN PASSWORD ''123456'''
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'chat_app') \gexec
SELECT 'CREATE DATABASE concordia_chat OWNER chat_app'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'concordia_chat') \gexec
SELECT 'CREATE DATABASE concordia_chat_test OWNER chat_app'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'concordia_chat_test') \gexec
-- This is a separate logical database on the same PG server, not another PG container per Chat node.
