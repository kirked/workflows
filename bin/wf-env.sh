# shellcheck shell=bash
# Sourced by the other scripts here; not run directly.
# Loads wf.env, picks java and the uberjar (same directory), and runs wf.main.

WF_HOME="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
WF_ENV_FILE="${WF_ENV_FILE:-$WF_HOME/wf.env}"

wf_die() {
  echo "wf: $*" >&2
  exit 78
}

# Values already in the environment win over the file.
wf_load_env() {
  [[ -f "$WF_ENV_FILE" ]] || return 0
  local saved
  saved="$(export -p | grep '^declare -x WF_' || true)"
  set -a
  # shellcheck disable=SC1090
  . "$WF_ENV_FILE"
  set +a
  eval "$saved"
}

# Selects the database login for a role (SERVICE, OWNER, MAINTENANCE) from
# WF_<ROLE>_DB_USER and WF_<ROLE>_DB_PASSWORD or WF_<ROLE>_DB_PASSWORD_FILE.
# SERVICE falls back to WF_DB_USER and WF_DB_PASSWORD.
wf_role() {
  local role="$1" u p f
  u="WF_${role}_DB_USER"
  p="WF_${role}_DB_PASSWORD"
  f="WF_${role}_DB_PASSWORD_FILE"
  if [[ -n "${!u:-}" ]]; then
    export WF_DB_USER="${!u}"
    unset WF_DB_PASSWORD WF_DB_PASSWORD_FILE
    if [[ -n "${!p:-}" ]]; then
      export WF_DB_PASSWORD="${!p}"
    elif [[ -n "${!f:-}" ]]; then
      export WF_DB_PASSWORD_FILE="${!f}"
    fi
  elif [[ "$role" != SERVICE ]]; then
    wf_die "set $u and its password in $WF_ENV_FILE to run this command"
  fi
}

# wf_run ROLE ARGS...: runs wf.main as the role's database login; never returns.
wf_run() {
  local role="$1" jar java cp
  shift
  wf_load_env
  wf_role "$role"
  export WF_PROFILE="${WF_PROFILE:-prod}"
  jar="${WF_JAR:-$WF_HOME/wf.jar}"
  [[ -f "$jar" ]] || wf_die "uberjar not found: $jar (set WF_JAR)"
  if [[ -n "${JAVA_HOME:-}" ]]; then
    java="$JAVA_HOME/bin/java"
  else
    java="$(command -v java || true)"
  fi
  [[ -n "$java" && -x "$java" ]] || wf_die "java not found (set JAVA_HOME)"
  # conf/ ahead of the jar overrides the shipped config.edn
  cp="$jar"
  [[ -d "$WF_HOME/conf" ]] && cp="$WF_HOME/conf:$jar"
  # shellcheck disable=SC2086
  exec "$java" ${WF_JAVA_OPTS:--XX:+ExitOnOutOfMemoryError} -cp "$cp" wf.main "$@"
}
