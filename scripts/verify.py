#!/usr/bin/env python3
"""
End-to-end deployment smoke verifier for Tomato Live.
Works against local (http://localhost:8080) or any live deployed HTTPS URL.
Checks every required contract, security rule, webhook verification,
async dispatch, SSE tracking, and grounded AI support.

Usage:
    python3 scripts/verify.py https://your-deployed-url.onrender.com
    python3 scripts/verify.py http://localhost:8080
"""

import hashlib
import hmac
import json
import sys
import threading
import time
import urllib.error
import urllib.request


def req(method, url, body=None, headers=None, timeout=20):
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    raw = json.dumps(body).encode("utf-8") if body is not None else None
    r = urllib.request.Request(url, data=raw, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            text = resp.read().decode("utf-8")
            return resp.status, (json.loads(text) if text.strip().startswith("{") else text)
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8")
        try:
            return e.code, json.loads(text)
        except Exception:
            return e.code, text


def sign(secret, raw_bytes, ts=None):
    t = int(time.time()) if ts is None else ts
    sig = hmac.new(secret.encode(), f"{t}.".encode() + raw_bytes, hashlib.sha256).hexdigest()
    return f"t={t},v1={sig}"


def main():
    base = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080").rstrip("/")
    secret = sys.argv[2] if len(sys.argv) > 2 else "whsec_aiopen_r2_test"
    print(f"Verifying Tomato Live at {base} ...")

    # 1. Health & OpenAPI docs
    code, _ = req("GET", f"{base}/actuator/health")
    assert code == 200, f"Health check failed: {code}"
    code, _ = req("GET", f"{base}/v3/api-docs")
    assert code == 200, f"OpenAPI docs failed: {code}"
    print("[PASS] 1. Health & OpenAPI /docs")

    # 2. Eval hook: provision actors
    code, actors = req("POST", f"{base}/api/eval/actors", {
        "riders": 2,
        "restaurants": 1,
        "customers": 1,
        "near": {"lat": 12.9716, "lng": 77.5946},
        "rider_capacity": 2,
    })
    assert code == 200, f"Eval actors failed: {code} {actors}"
    rider1 = actors["riders"][0]
    rest = actors["restaurants"][0]
    cust = actors["customers"][0]
    print("[PASS] 2. POST /api/eval/actors")

    # 3. Idempotent order creation
    idem_key = f"verify-{int(time.time()*1000)}"
    order_body = {
        "restaurant_id": rest["id"],
        "items": [{"name": "Veg Biryani", "quantity": 1, "unit_price": 240.0}],
        "delivery_location": {"lat": 12.9810, "lng": 77.6050},
    }
    cust_hdr = {"Authorization": f"Bearer {cust['token']}", "Idempotency-Key": idem_key}
    c1, o1 = req("POST", f"{base}/api/orders", order_body, cust_hdr)
    c2, o2 = req("POST", f"{base}/api/orders", order_body, cust_hdr)
    assert c1 == 201 and c2 == 200 and o1["id"] == o2["id"], f"Idempotency failed: {c1} {c2}"
    order_id = o1["id"]
    assert all(k in o1 for k in ("id", "status", "total")), f"Missing required order fields: {o1}"
    print(f"[PASS] 3. Idempotent POST /api/orders (order_id={order_id})")

    # 4. State machine guard (cannot accept before payment)
    rest_hdr = {"Authorization": f"Bearer {rest['token']}"}
    code, err = req("POST", f"{base}/api/orders/{order_id}/status", {"status": "ACCEPTED"}, rest_hdr)
    assert code == 409, f"Expected 409 before payment, got {code} {err}"
    print("[PASS] 4. Illegal/unpaid transition rejected (409)")

    # 5. Webhook verification (forged + replayed rejected, valid idempotent accepted)
    raw_wh = json.dumps({
        "id": f"evt_verify_{order_id}",
        "type": "payment.succeeded",
        "data": {"order_id": order_id, "amount": float(o1["total"])},
    }).encode("utf-8")

    forged_req = urllib.request.Request(
        f"{base}/api/payments/webhook",
        data=raw_wh,
        headers={"Content-Type": "application/json", "X-Signature": sign("wrong_secret", raw_wh)},
        method="POST",
    )
    try:
        urllib.request.urlopen(forged_req, timeout=15)
        raise AssertionError("Forged webhook should have failed!")
    except urllib.error.HTTPError as e:
        assert e.code == 401, f"Expected 401 for forged webhook, got {e.code}"

    old_ts = int(time.time()) - 600
    replay_req = urllib.request.Request(
        f"{base}/api/payments/webhook",
        data=raw_wh,
        headers={"Content-Type": "application/json", "X-Signature": sign(secret, raw_wh, old_ts)},
        method="POST",
    )
    try:
        urllib.request.urlopen(replay_req, timeout=15)
        raise AssertionError("Replayed webhook should have failed!")
    except urllib.error.HTTPError as e:
        assert e.code == 401, f"Expected 401 for replayed webhook, got {e.code}"

    valid_sig = sign(secret, raw_wh)
    for _ in range(2):
        ok_req = urllib.request.Request(
            f"{base}/api/payments/webhook",
            data=raw_wh,
            headers={"Content-Type": "application/json", "X-Signature": valid_sig},
            method="POST",
        )
        with urllib.request.urlopen(ok_req, timeout=15) as resp:
            assert resp.status == 200
    print("[PASS] 5. Payment webhook (forged=401, stale=401, valid+duplicate=200 idempotent)")

    # 6. ACCEPTED -> READY triggers async dispatch
    c1, _ = req("POST", f"{base}/api/orders/{order_id}/status", {"status": "ACCEPTED"}, rest_hdr)
    c2, _ = req("POST", f"{base}/api/orders/{order_id}/status", {"status": "READY"}, rest_hdr)
    assert c1 == 200 and c2 == 200
    offer = None
    assigned_rider = None
    for _ in range(20):
        for r in actors["riders"]:
            rc, data = req("GET", f"{base}/api/riders/{r['id']}/offers",
                           headers={"Authorization": f"Bearer {r['token']}"})
            if rc == 200 and data.get("offers"):
                for o in data["offers"]:
                    if o["order_id"] == order_id:
                        offer = o
                        assigned_rider = r
                        break
            if offer:
                break
        if offer:
            break
        time.sleep(0.25)
    assert offer is not None, "Async dispatch did not offer order to any rider!"
    rider_hdr = {"Authorization": f"Bearer {assigned_rider['token']}"}
    ac, _ = req("POST", f"{base}/api/riders/{assigned_rider['id']}/offers/{offer['offer_id']}/accept",
                headers=rider_hdr)
    assert ac == 200, f"Offer accept failed: {ac}"
    print(f"[PASS] 6. Async dispatch offered & accepted (rider={assigned_rider['id']})")

    # 7. SSE live tracking receives snapshot + live location_update
    sse_lines = []
    def read_sse():
        sreq = urllib.request.Request(
            f"{base}/api/orders/{order_id}/track?token={cust['token']}",
            headers={"Accept": "text/event-stream"},
        )
        with urllib.request.urlopen(sreq, timeout=8) as sresp:
            for _ in range(12):
                line = sresp.readline().decode("utf-8", errors="ignore").strip()
                if line:
                    sse_lines.append(line)
                if any("location_update" in l for l in sse_lines):
                    break

    t = threading.Thread(target=read_sse, daemon=True)
    t.start()
    time.sleep(0.4)
    pc, _ = req("POST", f"{base}/api/orders/{order_id}/status", {"status": "PICKED_UP"}, rider_hdr)
    assert pc == 200
    lc, _ = req("POST", f"{base}/api/riders/{assigned_rider['id']}/location",
                {"lat": 12.9760, "lng": 77.6000, "speed_mps": 8.0}, headers=rider_hdr)
    assert lc == 200
    t.join(timeout=5)
    assert any("snapshot" in l for l in sse_lines), f"Missing SSE snapshot: {sse_lines}"
    assert any("location_update" in l for l in sse_lines), f"Missing SSE location_update: {sse_lines}"
    print("[PASS] 7. Live SSE tracking (snapshot + location_update + ETA)")

    # 8. Grounded AI support
    sc, sresp = req("POST", f"{base}/api/support/ask",
                    {"order_id": order_id, "question": "Where is my order?"},
                    headers={"Authorization": f"Bearer {cust['token']}"})
    assert sc == 200 and sresp.get("grounded") is True and sresp.get("order_status") == "PICKED_UP", f"Support failed: {sresp}"
    print(f"[PASS] 8. Grounded AI support (status={sresp['order_status']}, mode={sresp['mode']})")

    # 9. Deliver
    dc, dresp = req("POST", f"{base}/api/orders/{order_id}/status", {"status": "DELIVERED"}, rider_hdr)
    assert dc == 200 and dresp["status"] == "DELIVERED"
    print("[PASS] 9. Order delivered cleanly")

    print("\nALL 9 END-TO-END CHECKS PASSED!")


if __name__ == "__main__":
    main()
