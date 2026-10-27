"""관측 알림 내부 수신기(R5). Grafana 알림(webhook)을 받아 한 줄 JSON으로 파일과 표준 출력에 남긴다. 바깥으로 보내지 않는다.
받은 본문에서 알림 이름·상태·심각도·요약·시각만 남긴다(값·이름표 전체는 남기지 않음).
"""
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, HTTPServer

INBOX = sys.argv[1] if len(sys.argv) > 1 else "/var/tmp/alerts.jsonl"


class Receiver(BaseHTTPRequestHandler):
    def do_POST(self) -> None:  # noqa: N802
        length = min(int(self.headers.get("Content-Length") or 0), 1_000_000)
        try:
            body = json.loads(self.rfile.read(length) or b"{}")
        except ValueError:
            self.send_response(400)
            self.end_headers()
            return
        received = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        with open(INBOX, "a", encoding="utf-8") as inbox:
            for alert in body.get("alerts", []):
                labels = alert.get("labels", {})
                line = {"ts": received, "service": "alert-receiver", "level": "INFO", "event": "alert_received",
                        "alertname": labels.get("alertname"), "severity": labels.get("severity"), "scope": labels.get("scope"),
                        "status": alert.get("status"), "startsAt": alert.get("startsAt"), "endsAt": alert.get("endsAt"),
                        "summary": alert.get("annotations", {}).get("summary")}
                inbox.write(json.dumps(line, ensure_ascii=False) + "\n")
                print(json.dumps(line, ensure_ascii=False), flush=True)
        self.send_response(200)
        self.end_headers()

    def do_GET(self) -> None:  # noqa: N802
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, *args: object) -> None:
        pass


HTTPServer(("0.0.0.0", 9000), Receiver).serve_forever()
