#!/usr/bin/env python3
"""
Tomato Live Simulator (G2)
Simulates 100 moving riders and 200 concurrent orders (configurable),
executes HMAC-signed payment webhooks, moves orders PLACED -> ACCEPTED -> READY,
polls rider offers, accepts concurrently, verifies ZERO double assignments and
ZERO over-capacity violations, then delivers orders.

Uses only Python 3 standard library (no pip installs required).
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import json
import random
import threading
import time
import urllib.error
import urllib.request


def http_json(method, url, body=None, headers=None, timeout=15):
    req_headers = {"Content-Type": "application/json"}
    if headers:
        req_headers.update(headers)
    raw = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=raw, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            text = resp.read().decode("utf-8")
            return resp.status, json.loads(text) if text else {}
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8")
        try:
            payload = json.loads(text) if text else {}
        except Exception:
            payload = {"raw": text}
        return e.code, payload


def sign_webhook(secret, raw_body_bytes, ts=None):
    t = int(time.time()) if ts is None else ts
    signed_payload = f"{t}.".encode("utf-8") + raw_body_bytes
    sig = hmac.new(secret.encode("utf-8"), signed_payload, hashlib.sha256).hexdigest()
    return f"t={t},v1={sig}"


def main():
    parser = argparse.ArgumentParser(description="Tomato Live load simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=50)
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--rider-capacity", type=int, default=2)
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
    parser.add_argument("--lat", type=float, default=12.9716)
    parser.add_argument("--lng", type=float, default=77.5946)
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    print(f"[sim] Provisioning {args.riders} riders, {args.restaurants} restaurants, {args.customers} customers...")
    code, actors = http_json("POST", f"{base}/api/eval/actors", {
        "riders": args.riders,
        "restaurants": args.restaurants,
        "customers": args.customers,
        "near": {"lat": args.lat, "lng": args.lng},
        "rider_capacity": args.rider_capacity,
    })
    assert code == 200, f"Failed to provision actors: {code} {actors}"

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]

    stop_event = threading.Event()
    lock = threading.Lock()
    assignments = {}       # order_id -> set(rider_ids)
    rider_active = {r["id"]: 0 for r in riders}
    max_rider_load = {r["id"]: 0 for r in riders}
    orders_created = []
    double_assignments = []
    over_capacity_violations = []
    delivered_count = 0
    errors = 0

    def rider_loop(rider, idx):
        lat = args.lat + random.uniform(-0.015, 0.015)
        lng = args.lng + random.uniform(-0.015, 0.015)
        auth = {"Authorization": f"Bearer {rider['token']}"}
        held_orders = []
        last_ping = 0.0

        while not stop_event.is_set():
            now = time.time()
            if now - last_ping >= 4.0:
                lat += random.uniform(-0.0005, 0.0005)
                lng += random.uniform(-0.0005, 0.0005)
                http_json("POST", f"{base}/api/riders/{rider['id']}/location", {
                    "lat": lat, "lng": lng, "speed_mps": 7.0, "heading": random.uniform(0, 360)
                }, headers=auth)
                last_ping = now

            code, data = http_json("GET", f"{base}/api/riders/{rider['id']}/offers", headers=auth)
            if code == 200:
                for offer in data.get("offers", []):
                    offer_id = offer["offer_id"]
                    order_id = offer["order_id"]
                    acode, aresp = http_json(
                        "POST",
                        f"{base}/api/riders/{rider['id']}/offers/{offer_id}/accept",
                        headers=auth,
                    )
                    if acode == 200:
                        with lock:
                            s = assignments.setdefault(order_id, set())
                            s.add(rider["id"])
                            if len(s) > 1:
                                double_assignments.append((order_id, list(s)))
                            rider_active[rider["id"]] += 1
                            max_rider_load[rider["id"]] = max(
                                max_rider_load[rider["id"]], rider_active[rider["id"]]
                            )
                            if rider_active[rider["id"]] > rider["capacity"]:
                                over_capacity_violations.append(
                                    (rider["id"], rider_active[rider["id"]], rider["capacity"])
                                )
                        held_orders.append((order_id, time.time()))

            still_held = []
            for order_id, accepted_at in held_orders:
                age = time.time() - accepted_at
                if age >= 0.4 and age < 1.0:
                    http_json("POST", f"{base}/api/orders/{order_id}/status",
                              {"status": "PICKED_UP"}, headers=auth)
                    still_held.append((order_id, accepted_at))
                elif age >= 1.0:
                    pcode, _ = http_json("POST", f"{base}/api/orders/{order_id}/status",
                                         {"status": "PICKED_UP"}, headers=auth)
                    dcode, _ = http_json("POST", f"{base}/api/orders/{order_id}/status",
                                         {"status": "DELIVERED"}, headers=auth)
                    if dcode == 200:
                        nonlocal delivered_count
                        with lock:
                            rider_active[rider["id"]] = max(0, rider_active[rider["id"]] - 1)
                            delivered_count += 1
                    else:
                        still_held.append((order_id, accepted_at))
                else:
                    still_held.append((order_id, accepted_at))
            held_orders = still_held
            time.sleep(0.25)

    def create_and_ready_order(i):
        nonlocal errors
        cust = customers[i % len(customers)]
        rest = restaurants[i % len(restaurants)]
        cust_headers = {
            "Authorization": f"Bearer {cust['token']}",
            "Idempotency-Key": f"sim-order-{i}-{int(time.time()*1000)}",
        }
        code, order = http_json("POST", f"{base}/api/orders", {
            "restaurant_id": rest["id"],
            "items": [{"name": "Masala Dosa", "quantity": 1, "unit_price": 180.0}],
            "delivery_location": {
                "lat": args.lat + random.uniform(-0.02, 0.02),
                "lng": args.lng + random.uniform(-0.02, 0.02),
            },
        }, headers=cust_headers)
        if code not in (200, 201):
            with lock:
                errors += 1
            return

        order_id = order["id"]
        webhook_body = json.dumps({
            "id": f"evt_sim_{order_id}",
            "type": "payment.succeeded",
            "data": {"order_id": order_id, "amount": float(order["total"])},
        }).encode("utf-8")
        sig = sign_webhook(args.webhook_secret, webhook_body)
        req = urllib.request.Request(
            f"{base}/api/payments/webhook",
            data=webhook_body,
            headers={"Content-Type": "application/json", "X-Signature": sig},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=15) as resp:
            assert resp.status == 200

        rest_headers = {"Authorization": f"Bearer {rest['token']}"}
        c1, _ = http_json("POST", f"{base}/api/orders/{order_id}/status",
                          {"status": "ACCEPTED"}, headers=rest_headers)
        c2, _ = http_json("POST", f"{base}/api/orders/{order_id}/status",
                          {"status": "READY"}, headers=rest_headers)
        if c1 == 200 and c2 == 200:
            with lock:
                orders_created.append(order_id)
        else:
            with lock:
                errors += 1

    start = time.time()
    print(f"[sim] Starting {len(riders)} moving rider threads...")
    rider_threads = []
    for idx, r in enumerate(riders):
        t = threading.Thread(target=rider_loop, args=(r, idx), daemon=True)
        t.start()
        rider_threads.append(t)

    print(f"[sim] Submitting {args.orders} orders concurrently...")
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
        futs = [pool.submit(create_and_ready_order, i) for i in range(args.orders)]
        concurrent.futures.wait(futs)

    print(f"[sim] All {len(orders_created)}/{args.orders} orders READY. Waiting for dispatch & delivery...")
    deadline = time.time() + 90
    while time.time() < deadline:
        with lock:
            done = delivered_count
            assigned = len(assignments)
        if done >= len(orders_created) and len(orders_created) > 0:
            break
        print(f"  progress: assigned={assigned}/{len(orders_created)} delivered={done}/{len(orders_created)}")
        time.sleep(2.0)

    stop_event.set()
    for t in rider_threads:
        t.join(timeout=2.0)

    elapsed = time.time() - start
    peak_load = max(max_rider_load.values()) if max_rider_load else 0
    print("\n=== SIMULATION SUMMARY ===")
    print(f"Elapsed:                 {elapsed:.1f}s")
    print(f"Orders READY:            {len(orders_created)}/{args.orders}")
    print(f"Orders Assigned:         {len(assignments)}")
    print(f"Orders Delivered:        {delivered_count}")
    print(f"HTTP Errors:             {errors}")
    print(f"Peak Rider Load:         {peak_load} (capacity={args.rider_capacity})")
    print(f"Double Assignments:      {len(double_assignments)}")
    print(f"Capacity Violations:     {len(over_capacity_violations)}")

    assert len(double_assignments) == 0, f"DOUBLE ASSIGNMENTS DETECTED: {double_assignments}"
    assert len(over_capacity_violations) == 0, f"CAPACITY VIOLATIONS DETECTED: {over_capacity_violations}"
    print("[sim] PASS: zero double assignments and zero capacity violations.")


if __name__ == "__main__":
    main()
