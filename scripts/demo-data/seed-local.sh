#!/bin/bash
# Populates the LOCAL compose stack with a demo clinic a person can talk to:
# the eight demo triage trees, eight doctors covering every specialist those
# trees route to, weekly hours, and Almaty clinic settings.
#
# DEMO CONTENT, NOT CLINICALLY REVIEWED — see scripts/demo-data/gen_trees.py.
#
# Usage (from anywhere, stack already up via `docker compose up -d`):
#   ./scripts/demo-data/seed-local.sh
#
# DEMO_CLINIC_SLUG overrides the clinic (default: CLINIC_SLUG from .env, the bot's).
#
# Idempotent: an existing clinic, tree or doctor list is left as it is. The
# clinic-admin password exists only in the response that creates the clinic, so
# it is printed then; on a re-run against an existing clinic pass it as
# DEMO_ADMIN_PASSWORD to (re)apply settings, or the doctor step is skipped.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TREES="$ROOT/core/src/test/resources/demo/algorithms"
set -a; . "$ROOT/.env"; set +a

CORE="${CORE_URL:-http://localhost:8080}"
SLUG="${DEMO_CLINIC_SLUG:-${CLINIC_SLUG:-demo-clinic}}"
ADMIN_EMAIL="admin@demo.test"
PSQL=(docker exec -i symptree-postgres psql -q -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB")
json() { python3 -I -c "import sys,json; d=json.load(sys.stdin); print($1)"; }

curl -sf "$CORE/health" >/dev/null || { echo "core is not answering at $CORE — start the stack first" >&2; exit 1; }

# 1. Clinic
status=$(curl -s -o /dev/null -w '%{http_code}' "$CORE/api/v1/clinics/$SLUG" -H "X-API-Key: $PLATFORM_ADMIN_API_KEY")
PASSWORD="${DEMO_ADMIN_PASSWORD:-}"
if [ "$status" = 404 ]; then
    body=$(printf '{"slug":"%s","name":"Demo Clinic","default_language":"ru","allowed_languages":["ru","kk"],"admin_email":"%s"}' "$SLUG" "$ADMIN_EMAIL")
    PASSWORD=$(curl -sf -X POST "$CORE/api/v1/clinics" -H "X-API-Key: $PLATFORM_ADMIN_API_KEY" \
        -H 'Content-Type: application/json' -d "$body" | json 'd["admin"]["temp_password"]')
    echo "clinic '$SLUG' created — admin login: clinic=$SLUG email=$ADMIN_EMAIL password=$PASSWORD"
else
    echo "clinic '$SLUG' already exists (HTTP $status)"
fi

# 2. Trees: inserted the way the seed loader inserts, skipped when present.
python3 -I - "$TREES"/*.json <<'PY' | "${PSQL[@]}"
import json, sys
for path in sys.argv[1:]:
    raw = open(path, encoding="utf-8").read()
    d = json.loads(raw)
    meta = json.dumps(d["metadata"], ensure_ascii=False)
    print(f"INSERT INTO algorithms (algorithm_key, version, metadata, tree, is_active) "
          f"SELECT '{d['algorithm_id']}', '{d['version']}', $m${meta}$m$::jsonb, $t${raw}$t$::jsonb, TRUE "
          f"WHERE NOT EXISTS (SELECT 1 FROM algorithms WHERE algorithm_key = '{d['algorithm_id']}' "
          f"AND version = '{d['version']}');")
PY
for f in "$TREES"/*.json; do
    key=$(json 'd["algorithm_id"]' < "$f")
    curl -sf -o /dev/null -X POST "$CORE/api/v1/clinics/$SLUG/algorithms/$key/enable" -H "X-API-Key: $PLATFORM_ADMIN_API_KEY"
    echo "tree enabled: $key"
done
# The shipped placeholder tree's generic name pulls complaints away from the topic trees.
curl -sf -o /dev/null -X POST "$CORE/api/v1/clinics/$SLUG/algorithms/symptom_demo_adult/disable" -H "X-API-Key: $PLATFORM_ADMIN_API_KEY"
echo "tree disabled: symptom_demo_adult"

# 3. Settings, doctors and hours go through the clinic-admin API.
if [ -z "$PASSWORD" ]; then
    echo "no admin password (clinic pre-existed, DEMO_ADMIN_PASSWORD unset) — settings and doctors skipped"
    exit 0
fi
login=$(printf '{"clinic_slug":"%s","email":"%s","password":"%s"}' "$SLUG" "$ADMIN_EMAIL" "$PASSWORD")
TOKEN=$(curl -sf -X POST "$CORE/api/v1/admin/login" -H 'Content-Type: application/json' -d "$login" | json 'd["token"]')
AUTH="Authorization: Bearer $TOKEN"
API="$CORE/api/v1/admin"

curl -sf -o /dev/null -X PUT "$API/clinic-settings" -H "$AUTH" -H 'Content-Type: application/json' \
    -d '{"timezone":"Asia/Almaty","min_lead_hours":2,"first_day_of_week":1,"default_language":"ru","allowed_languages":["ru","kk"]}'
echo "settings: Asia/Almaty, min lead 2h"

existing=$(curl -sf "$API/doctors" -H "$AUTH" | json 'len(d)')
if [ "$existing" != 0 ]; then
    echo "clinic already has $existing doctor(s) — doctors left as they are"
    exit 0
fi

# day_of_week: 0=Sun .. 6=Sat, clinic-local.
row() { printf '{"day_of_week":%s,"start_time":"%s","end_time":"%s"}' "$1" "$2" "$3"; }
days() { local out="" d; for d in $1; do out="$out$(row "$d" "$2" "$3"),"; done; printf '%s' "${out%,}"; }

doctor() { # name, specialist, slot minutes, weekly-hours rows
    local id
    id=$(curl -sf -X POST "$API/doctors" -H "$AUTH" -H 'Content-Type: application/json' \
        -d "$(printf '{"full_name":"%s","specialist_codes":["%s"],"slot_minutes":%s}' "$1" "$2" "$3")" | json 'd["id"]')
    curl -sf -o /dev/null -X PUT "$API/doctors/$id/weekly-hours" -H "$AUTH" -H 'Content-Type: application/json' \
        -d "{\"weekly_hours\":[$4]}"
    echo "doctor $id: $1 ($2)"
}

doctor "Айгерим Сапарова" therapist 20 "$(days '1 2 3 4 5' 09:00 13:00),$(days '1 2 3 4 5' 14:00 18:00),$(row 6 10:00 14:00)"
doctor "Ерлан Жумабеков" therapist 30 "$(days '1 2 3 4 5' 12:00 20:00),$(row 0 10:00 14:00)"
doctor "Дина Ахметова" neurologist 30 "$(days '1 3 5' 09:00 17:00)"
doctor "Марат Касымов" cardiologist 30 "$(days '2 4' 10:00 19:00),$(row 6 10:00 15:00)"
doctor "Асель Нурланова" ent 20 "$(days '1 2 3 4 5' 09:00 15:00)"
doctor "Тимур Абенов" gastroenterologist 30 "$(days '1 3 5' 10:00 18:00),$(row 6 10:00 14:00)"
doctor "Бауыржан Сейткали" surgeon 30 "$(days '2 4' 09:00 17:00),$(row 6 09:00 13:00)"
doctor "Жанна Ким" dermatologist 20 "$(days '1 2 3 4' 11:00 19:00)"
