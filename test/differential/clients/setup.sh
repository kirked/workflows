#!/bin/sh
# Deploys ec.bpmn. Needs WF_PASSWORD.
set -eu
curl -fsS -u "${WF_USER:-admin}:$WF_PASSWORD" \
  -F deployment-name=ec-clients -F "data=@$(dirname "$0")/ec.bpmn" \
  "${BASE_URL:-http://127.0.0.1:18090/engine-rest}/deployment/create" >/dev/null
