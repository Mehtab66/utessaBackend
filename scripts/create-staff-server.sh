#!/usr/bin/env bash
# Makes a Utessa staff (platform SUPERADMIN) account on the server, or sets a new password for one that exists.
# Asks for the password (hidden), never shows or saves it. Refuses an email that a practice user already has,
# so nobody loses their practice. Reads DB_USERNAME and DB_PASSWORD from the backend's .env.
#
# Usage, from the backend folder on the server:
#   bash scripts/create-staff-server.sh                       # staff@utessa.local
#   EMAIL=you@example.com bash scripts/create-staff-server.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
EMAIL="${EMAIL:-staff@utessa.local}"
FULL_NAME="${FULL_NAME:-Utessa Staff}"
DB_HOST="${DB_HOST:-localhost}"
DB_PORT="${DB_PORT:-5432}"
DB_NAME="${DB_NAME:-utessa_crm}"

if [[ ! -f "$ROOT/.env" ]]; then
  echo "No .env in $ROOT. Run this from the backend folder on the server." >&2
  exit 1
fi
DB_USERNAME="$(grep -E '^DB_USERNAME=' "$ROOT/.env" | tail -1 | cut -d= -f2- | tr -d '\r' | sed -e "s/^[\"']//" -e "s/[\"']$//")"
DB_PASSWORD="$(grep -E '^DB_PASSWORD=' "$ROOT/.env" | tail -1 | cut -d= -f2- | tr -d '\r' | sed -e "s/^[\"']//" -e "s/[\"']$//")"
if [[ -z "$DB_USERNAME" ]]; then
  echo "DB_USERNAME is not in .env." >&2
  exit 1
fi

read -r -s -p "Choose a password for $EMAIL (12 characters or more): " PW; echo
read -r -s -p "Type it again: " PW2; echo
if [[ "$PW" != "$PW2" ]]; then echo "The passwords are different. Nothing was changed."; exit 1; fi
BYTES=$(printf '%s' "$PW" | wc -c)
if [[ ${#PW} -lt 12 || $BYTES -gt 72 ]]; then echo "Use 12 to 72 characters. Nothing was changed."; exit 1; fi

export PGPASSWORD="$DB_PASSWORD"
trap 'unset PGPASSWORD PW PW2' EXIT

# SQL text with each value quoted ('' for '). Sent through stdin, so the password is never on a command line.
q() { printf "'%s'" "${1//\'/\'\'}"; }

OUT="$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USERNAME" -d "$DB_NAME" -X -q -t -A -v ON_ERROR_STOP=1 <<SQL
SET standard_conforming_strings = on;
SET client_min_messages = warning;
SET log_min_error_statement = panic;
CREATE EXTENSION IF NOT EXISTS pgcrypto;
INSERT INTO users (id, email, password_hash, full_name, email_verified, platform_role, created_at, updated_at)
VALUES (gen_random_uuid(), lower($(q "$EMAIL")), crypt($(q "$PW"), gen_salt('bf', 10)), $(q "$FULL_NAME"), TRUE, 'SUPERADMIN', NOW(), NOW())
ON CONFLICT (email) DO UPDATE SET password_hash = EXCLUDED.password_hash, updated_at = NOW()
WHERE users.platform_role = 'SUPERADMIN'
RETURNING 'SAVED';
SQL
)" || { echo "The account was not saved. See the message above."; exit 1; }

if [[ "$OUT" != *SAVED* ]]; then
  echo "$EMAIL already belongs to a practice user. Choose another email. Nothing was changed."
  exit 1
fi
echo "Done. $EMAIL is a Utessa super admin with the new password."
