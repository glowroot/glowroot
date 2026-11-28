#!/bin/bash
set -e

# file_env function is same as from
# https://github.com/docker-library/postgres/blob/master/11/docker-entrypoint.sh
# and https://github.com/docker-library/mariadb/blob/master/10.4/docker-entrypoint.sh
#
# usage: file_env VAR [DEFAULT]
#    ie: file_env 'XYZ_DB_PASSWORD' 'example'
# (will allow for "$XYZ_DB_PASSWORD_FILE" to fill in the value of
#  "$XYZ_DB_PASSWORD" from a file, especially for Docker's secrets feature)
file_env() {
  local var="$1"
  local fileVar="${var}_FILE"
  local def="${2:-}"
  if [ "${!var:-}" ] && [ "${!fileVar:-}" ]; then
    echo >&2 "error: both $var and $fileVar are set (but are exclusive)"
    exit 1
  fi
  local val="$def"
  if [ "${!var:-}" ]; then
    val="${!var}"
  elif [ "${!fileVar:-}" ]; then
    val="$(< "${!fileVar}")"
  fi
  export "$var"="$val"
  unset "$fileVar"
}

file_env 'CASSANDRA_PASSWORD'
file_env 'CASSANDRA_SYMMETRIC_ENCRYPTION_KEY'
file_env 'JGROUPS_SYM_ENCRYPT_KEYSTORE_PASSWORD'
file_env 'JGROUPS_SYM_ENCRYPT_KEY_PASSWORD'

# Update key=value in glowroot-central.properties without sed delimiter/backreference
# pitfalls (e.g. "/" in CASSANDRA_CONSISTENCY_LEVEL="ONE/ANY" or "/", "&", "\" in passwords),
# while escaping characters that java.util.Properties.load treats specially.
update_property() {
  local key="$1"
  local val="$2"
  if [ -z "$val" ]; then
    return
  fi
  local escaped_val=""
  local i char
  for (( i = 0; i < ${#val}; i++ )); do
    char="${val:i:1}"
    case "$char" in
      '\') escaped_val+='\\' ;;
      $'\r') escaped_val+='\r' ;;
      $'\n') escaped_val+='\n' ;;
      $'\t') escaped_val+='\t' ;;
      $'\f') escaped_val+='\f' ;;
      ' ')
        if [ "$i" -eq 0 ]; then
          escaped_val+='\ '
        else
          escaped_val+=' '
        fi
        ;;
      *) escaped_val+="$char" ;;
    esac
  done
  local content=""
  local line
  local found=0
  while IFS= read -r line || [ -n "$line" ]; do
    if [[ "$line" == "${key}="* ]]; then
      line="${key}=${escaped_val}"
      found=1
    fi
    content+="${line}"$'\n'
  done < glowroot-central.properties
  if [ "$found" -eq 0 ]; then
    content+="${key}=${escaped_val}"$'\n'
  fi
  printf '%s' "$content" > glowroot-central.properties
}

update_property 'cassandra.contactPoints' "${CASSANDRA_CONTACT_POINTS:-}"
update_property 'cassandra.username' "${CASSANDRA_USERNAME:-}"
update_property 'cassandra.password' "${CASSANDRA_PASSWORD:-}"
update_property 'cassandra.keyspace' "${CASSANDRA_KEYSPACE:-}"
update_property 'cassandra.localDatacenter' "${CASSANDRA_LOCALDATACENTER:-}"
update_property 'cassandra.consistencyLevel' "${CASSANDRA_CONSISTENCY_LEVEL:-}"
update_property 'cassandra.symmetricEncryptionKey' "${CASSANDRA_SYMMETRIC_ENCRYPTION_KEY:-}"
update_property 'cassandra.configurationFile' "${CASSANDRA_CONFIGURATION_FILE:-}"
update_property 'ui.contextPath' "${UI_CONTEXT_PATH:-}"
update_property 'central.threadPoolMaxSize' "${CENTRAL_THREAD_POOL_MAX_SIZE:-}"
update_property 'jgroups.configurationFile' "${JGROUPS_CONFIGURATION_FILE:-}"
update_property 'jgroups.localAddress' "${JGROUPS_LOCAL_ADDRESS:-}"
update_property 'jgroups.localPort' "${JGROUPS_LOCAL_PORT:-}"
update_property 'jgroups.initialNodes' "${JGROUPS_INITIAL_NODES:-}"
update_property 'jgroups.symEncryptAlgorithm' "${JGROUPS_SYM_ENCRYPT_ALGORITHM:-}"
update_property 'jgroups.symEncryptKeystoreName' "${JGROUPS_SYM_ENCRYPT_KEYSTORE_NAME:-}"
update_property 'jgroups.symEncryptKeystorePassword' "${JGROUPS_SYM_ENCRYPT_KEYSTORE_PASSWORD:-}"
update_property 'jgroups.symEncryptKeyAlias' "${JGROUPS_SYM_ENCRYPT_KEY_ALIAS:-}"
update_property 'jgroups.symEncryptKeyPassword' "${JGROUPS_SYM_ENCRYPT_KEY_PASSWORD:-}"

exec "$@"
