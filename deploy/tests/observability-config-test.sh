#!/bin/bash
# 관측 구성 검사(R5, 띄우지 않음): compose 해석, 이미지 digest 고정, 밖에 여는 포트, 수집 대상, 대시보드·알림 규칙 형식, Grafana 접근 설정.
# CI(deploy-config)와 로컬에서 같은 것을 돈다. 실제 기동·수집·알림 검증은 docs/DEPLOYMENT.md 14장의 절차로 따로 한다.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"; cd "$ROOT/deploy"
E=$(mktemp); trap 'rm -f "$E"' EXIT
printf '%s\n' OBS_GRAFANA_ADMIN_PASSWORD=x OBS_PG_MONITOR_PASSWORD=x > "$E"
docker compose -p relayops-obs -f compose.observability.yaml --env-file "$E" config --format json > "$E.json"
python3 - "$E.json" <<'PY'
import json, sys, re
s = json.load(open(sys.argv[1]))["services"]
for name, svc in s.items():
    image = svc["image"]
    assert re.search(r":[\w.-]+@sha256:[0-9a-f]{64}$", image) and ":latest" not in image, f"{name}: 태그+digest로 고정해야 함 ({image})"
ports = {n: [(p.get("host_ip", ""), str(p["published"])) for p in v.get("ports", [])] for n, v in s.items() if v.get("ports")}
assert list(ports) == ["grafana"] and all(ip == "127.0.0.1" for ip, _ in ports["grafana"]), f"밖에 여는 포트는 Grafana의 127.0.0.1뿐: {ports}"
g = s["grafana"]["environment"]
assert g["GF_AUTH_ANONYMOUS_ENABLED"] == "false" and g["GF_USERS_ALLOW_SIGN_UP"] == "false", "Grafana 익명·가입 꺼야 함"
assert "promtail" not in json.dumps(s).lower(), "Promtail(지원 종료) 대신 Alloy"
print("compose OK:", len(s), "services")
PY
rm -f "$E.json"
# 수집 대상 9개(배포 문서 14장)가 빠짐·중복·추가 없이 있는지. 대상을 지운 사본으로 검사가 실제로 실패하는지도 본다.
JOBS_CHECK='
import sys, yaml
p = yaml.safe_load(open(sys.argv[1]))
names = [j["job_name"] for j in p["scrape_configs"]]
want = ["backend", "ai", "postgres", "node", "prometheus", "loki", "alloy", "zipkin", "grafana"]
assert sorted(names) == sorted(want) and len(names) == len(set(names)), f"수집 대상 9개가 맞지 않음: 빠짐 {sorted(set(want) - set(names))}, 추가 {sorted(set(names) - set(want))}, 이름 {names}"
assert all(j["static_configs"] and all(c["targets"] for c in j["static_configs"]) for j in p["scrape_configs"]), "대상 주소가 빈 수집 작업이 있음"
print("jobs OK:", len(names))
'
python3 -c "$JOBS_CHECK" observability/prometheus.yml
M=$(mktemp); python3 -c "
import sys, yaml
p = yaml.safe_load(open('observability/prometheus.yml'))
p['scrape_configs'] = [j for j in p['scrape_configs'] if j['job_name'] != 'postgres']
yaml.safe_dump(p, open(sys.argv[1], 'w'))" "$M"
if python3 -c "$JOBS_CHECK" "$M" >/dev/null 2>&1; then rm -f "$M"; echo "음성 시험 실패: postgres 대상을 지운 설정을 통과시킴"; exit 1; fi
rm -f "$M"; echo "jobs negative OK: postgres 누락을 잡음"
python3 - <<'PY'
import json, glob, yaml
p = yaml.safe_load(open("observability/prometheus.yml"))
targets = {j["job_name"]: [t for c in j["static_configs"] for t in c["targets"]] for j in p["scrape_configs"]}
assert targets["backend"] == ["backend:9464"] and targets["ai"] == ["ai:9465"], f"앱은 관리 포트만 긁는다: {targets}"
assert p["global"]["scrape_interval"] == "30s"
assert all(not any(t.endswith((":8080", ":8000", ":3000", ":3001")) for t in v) for k, v in targets.items() if k != "grafana")
dash = sorted(glob.glob("observability/grafana/dashboards/*.json"))
assert len(dash) == 3, dash
for f in dash:
    d = json.load(open(f)); assert d["uid"] and d["panels"], f
    for panel in d["panels"]:
        for t in panel.get("targets", []):
            assert not any(k in t["expr"] for k in ("customer_id", "order_id", "requestId", "runId")), (f, t["expr"])
rules = yaml.safe_load(open("observability/grafana/provisioning/alerting/rules.yaml"))
n = sum(len(g["rules"]) for g in rules["groups"])
for g in rules["groups"]:
    for r in g["rules"]:
        assert r["execErrState"] == "Error" and r["noDataState"] in ("OK", "NoData", "Alerting") and r["labels"]["severity"] in ("critical", "warning"), r["uid"]
cp = yaml.safe_load(open("observability/grafana/provisioning/alerting/contact-points.yaml"))
assert cp["contactPoints"][0]["receivers"][0]["settings"]["url"] == "$OBS_ALERT_WEBHOOK_URL"
print("config OK: dashboards", len(dash), "rules", n)
PY
# 앱 묶음: 관리 포트(9464·9465)는 밖에 열지 않고, 상태 확인은 관리 포트를 부른다
printf '%s\n' RELAYOPS_DB_PASSWORD=x RELAYOPS_IDENTITY_HASH_KEY=x RELAYOPS_AI_SERVICE_TOKEN=x RELAYOPS_AUTH_KEY_HASH_SECRET=x \
  RELAYOPS_VISITOR_CODE_SECRET=x RELAYOPS_F0_SEED_PASSWORD=x RELAYOPS_PROFILES=f0,crm BASIC_AUTH_HASH=x AI_IMAGE=a@sha256:0 BACKEND_IMAGE=b@sha256:0 WEB_IMAGE=c@sha256:0 CUSTOMER_IMAGE=d@sha256:0 > "$E"
docker compose -f compose.prod.yaml --env-file "$E" config --format json | python3 -c "
import json,sys
s=json.load(sys.stdin)['services']; b=s['backend']; a=s['ai']
assert b['environment']['MANAGEMENT_SERVER_PORT']=='9464' and b['environment']['RELAYOPS_MANAGEMENT_EXPOSE']=='health,prometheus'
assert '9464/actuator/health/readiness' in ' '.join(b['healthcheck']['test']) and not b.get('ports') and not a.get('ports')
assert a['environment']['RELAYOPS_AI_METRICS_PORT']=='9465' and b['environment']['RELAYOPS_TRACING_ENABLED']=='false'
print('app compose OK')"
bash -n observability/monitor-role.sh
echo "관측 구성 검사 통과"
