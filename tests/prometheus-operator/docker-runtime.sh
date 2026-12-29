# grafana-datasource-upgrade.sh と onitiku-discord-mute.sh が読む、コンテナの起動・再起動・ログの共通部分。
# 変数 (GRAFANA_NETWORK など) は run-docker.sh が設定する。
grafana_exec() { docker exec "$GRAFANA_CONTAINER" "$@"; }
diagnose() {
  docker logs "$GRAFANA_CONTAINER" 2>&1 || true
  if [ "$GRAFANA_TEST_KIND" = mute ]; then docker logs "$FIXTURE_CONTAINER" 2>&1 || true; fi
}
wait_rollout() {
  local deadline=$((SECONDS + ${1:-240})) running
  until { api GET /api/health | jq -e '.database == "ok"' >/dev/null; } 2>/dev/null &&
        { [ "$GRAFANA_TEST_KIND" != mute ] || fixture GET /healthz >/dev/null 2>&1; }; do
    running=$(docker inspect -f '{{.State.Running}}' "$GRAFANA_CONTAINER") || return 1
    if [ "$running" != true ] || [ "$SECONDS" -ge "$deadline" ]; then
      echo 'Grafana did not become ready' >&2
      diagnose >&2
      return 1
    fi
    sleep 2
  done
}
apply_fixture() {
  local mode=${1:-} image
  image=$(cat "$WORK/image")
  if [ "$GRAFANA_TEST_KIND" = mute ] && [ "$mode" != with-provisioning ]; then
    docker run -d --name "$FIXTURE_CONTAINER" --network "$GRAFANA_NETWORK" --network-alias fixture-server \
      --entrypoint bb -v "$HERE/fixture-server.clj:/fixture/server.clj:ro" "$FIXTURE_IMAGE" /fixture/server.clj >/dev/null
  fi
  docker rm -f "$GRAFANA_CONTAINER" >/dev/null 2>&1 || true
  local -a mounts=(-v "$GRAFANA_DATA:/var/lib/grafana")
  if [ "$mode" = with-provisioning ]; then
    if [ "$GRAFANA_TEST_KIND" = datasource ]; then
      mkdir -p "$WORK/provisioning"
      cp "$WORK/datasources.yaml" "$WORK/provisioning/datasources.yaml"
      mounts+=(-v "$WORK/provisioning:/etc/grafana/provisioning/datasources:ro")
    else
      mkdir -p "$WORK/provisioning"
      yq -r '.data | keys | .[]' "$WORK/alerting-cm.yaml" > "$WORK/provisioning-keys"
      test -s "$WORK/provisioning-keys" || { echo "Empty alerting provisioning" >&2; return 1; }
      while IFS= read -r key; do
        case "$key" in ''|*/*|.|..) echo "Invalid provisioning filename: $key" >&2; return 1;; esac
        KEY="$key" yq -r '.data[strenv(KEY)]' "$WORK/alerting-cm.yaml" > "$WORK/provisioning/$key"
      done < "$WORK/provisioning-keys"
      mounts+=(-v "$WORK/provisioning:/etc/grafana/provisioning/alerting:ro")
    fi
  fi
  docker run -d --name "$GRAFANA_CONTAINER" --network "$GRAFANA_NETWORK" \
    -e GF_SECURITY_ADMIN_PASSWORD="$ADMIN_PASSWORD" -e GF_ANALYTICS_REPORTING_ENABLED=false \
    -e GF_ANALYTICS_CHECK_FOR_UPDATES=false -e GF_PLUGINS_PREINSTALL_DISABLED=true \
    -e CLICKHOUSE_GRAFANA_PASSWORD=chainsaw-dummy "${mounts[@]}" "$image" >/dev/null
}
restart() {
  render
  docker restart "$GRAFANA_CONTAINER" >/dev/null
  wait_rollout 240
  if [ "$GRAFANA_TEST_KIND" = datasource ]; then verify_after; else verify_provisioned; fi
}
