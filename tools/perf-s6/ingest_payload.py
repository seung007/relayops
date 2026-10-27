"""실제 수집 주소 측정용 합성 묶음(COMMERCE, 실제 고객 아님). 사용: python3 -I ingest_payload.py <batchKey> <주문 수> <고객 수> <출력 파일>
고객 기록·상품 하나·주문(품목 1개, 결제 1건)만 넣는다. 중간 실패는 ingest.sh가 측정 DB에 임시 트리거를 걸어 만든다."""
import json, sys
key, n_orders, n_customers, out = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
body = {"sourceSystem": "COMMERCE", "batchKey": key,
        "products": [{"sku": "S6-ING-A", "name": "S6 수집 품목", "category": "HOME_APPLIANCE", "unitCost": 3000, "listPrice": 9000}],
        "customers": [{"sourceCustomerId": f"{key}-c{i}", "recordKind": "MEMBER", "displayName": "S6 수집 고객",
                       "email": f"{key}-c{i}@s6.relayops.test"} for i in range(n_customers)],
        "orders": [{"sourceOrderId": f"{key}-o{i}", "sourceCustomerId": f"{key}-c{i % n_customers}",
                    "orderedAt": f"2026-0{1 + i % 9}-{1 + i % 28:02d}T10:00:00+09:00",
                    "items": [{"sku": "S6-ING-A", "quantity": 1, "unitPrice": 9000}], "payment": {"amount": 9000}} for i in range(n_orders)]}
json.dump(body, open(out, "w"))
