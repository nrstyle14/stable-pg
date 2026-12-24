#!/usr/bin/env python3
"""장애 재현용 클라이언트(WP-22). 표준 라이브러리만 쓴다.

가맹점 API(서명 요청), 백오피스 API, 로컬 EVM 노드(anvil)를 다룬다. 키와 비밀번호는 lib.sh가 작업 폴더(저장소 밖)에
만든 파일에서 읽고, 화면에 출력하지 않는다. 노드는 호스트에서 anvil에 바로 붙는다(toxiproxy를 거치지 않는다).

사용법: client.py <명령> [인자...]  (작업 폴더는 CHAOS_WORK 환경 변수)
  pay <가맹점> <건수> <금액> <파일>       결제를 만들고 한 줄에 하나씩 JSON으로 덧붙인다
  deposit <파일> [시작] [끝]              파일의 결제마다 결제 금액만큼 입금한다. 보낸 전송 해시를 <파일>.tx에 덧붙인다
  get <파일> [--shift-days N]             결제를 모두 조회해 상태별 건수와 오류 건수를 출력한다
  refund <가맹점> <paymentKey> <금액> <받는 주소>
  mint <주소> <토큰 수> | mine <블록 수> | automine <on|off> | drop-all | block-time <블록 번호...>
  token-transfers <받는 주소> [보낸 주소]  토큰 Transfer 로그 건수와 합계
  admin <OPERATOR|APPROVER> <메서드> <경로> [본문 JSON]
"""
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

WORK = os.environ["CHAOS_WORK"]
API = os.environ.get("CHAOS_API", "http://localhost:8080")
TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"


def load(name):
    with open(os.path.join(WORK, name)) as f:
        return json.load(f)


def chain():
    return load("chain.json")


def rpc(method, *params):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": list(params)}).encode()
    req = urllib.request.Request(chain()["rpc"], body, {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        res = json.load(r)
    if "error" in res:
        raise RuntimeError(f"{method}: {res['error']}")
    return res["result"]


def word(v):
    return (v[2:].lower() if isinstance(v, str) else "%x" % v).rjust(64, "0")


def send_token(data):
    c = chain()
    return rpc("eth_sendTransaction", {"from": c["funder"], "to": c["token"], "data": data})


def merchant_api(merchant, method, path, body=None, shift_days=0):
    m = load(f"merchant-{merchant}.json")
    ts = str(int(time.time()) + shift_days * 86400)
    raw = json.dumps(body).encode() if body is not None else b""
    sig = hmac.new(m["signingSecret"].encode(), (ts + method + path).encode() + raw, hashlib.sha256).hexdigest()
    headers = {"X-Api-Key": m["apiKey"], "X-Timestamp": ts, "X-Signature": sig, "Content-Type": "application/json",
               "Idempotency-Key": uuid.uuid4().hex}
    req = urllib.request.Request(API + path, raw or None, headers, method=method)
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.load(r)


def admin_token(role):
    path = os.path.join(WORK, f"token-{role}")
    if os.path.exists(path) and time.time() - os.path.getmtime(path) < 600:
        return open(path).read()
    creds = load(f"admin-{role}.json")
    req = urllib.request.Request(API + "/admin/v1/auth/login", json.dumps(creds).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=10) as r:
        token = json.load(r)["accessToken"]
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(token)
    return token


def cmd_pay(merchant, count, amount, out):
    units = int(amount) * 10 ** 6
    with open(out, "a") as f:
        for _ in range(int(count)):
            p = merchant_api(merchant, "POST", "/api/v1/payments", {"orderNo": "C-" + uuid.uuid4().hex[:16], "amount": str(units)})
            f.write(json.dumps({"key": p["paymentKey"], "address": p["depositAddress"], "amount": units, "merchant": merchant,
                                "createdAt": time.time()}) + "\n")
            f.flush()


def payments(path):
    with open(path) as f:
        return [json.loads(line) for line in f if line.strip()]


def cmd_deposit(path, start=0, end=None):
    rows = payments(path)[int(start):(int(end) if end is not None else None)]
    with open(path + ".tx", "a") as f:
        for p in rows:
            tx = send_token("0xa9059cbb" + word(p["address"]) + word(p["amount"]))
            f.write(json.dumps({"key": p["key"], "tx": tx, "sentAt": time.time()}) + "\n")


def cmd_get(path, *opts):
    shift = int(opts[opts.index("--shift-days") + 1]) if "--shift-days" in opts else 0
    status, errors = {}, 0
    for p in payments(path):
        try:
            s = merchant_api(p["merchant"], "GET", "/api/v1/payments/" + p["key"], shift_days=shift)["status"]
            status[s] = status.get(s, 0) + 1
        except (urllib.error.URLError, OSError):
            errors += 1
    print(json.dumps({"payments": sum(status.values()) + errors, "errors": errors, "status": status}, ensure_ascii=False))


def cmd_refund(merchant, key, amount, to):
    r = merchant_api(merchant, "POST", f"/api/v1/payments/{key}/refunds", {"amount": str(int(amount) * 10 ** 6), "toAddress": to})
    print(json.dumps({"refundKey": r.get("refundKey"), "status": r.get("status")}))


def cmd_token_transfers(to, frm=None):
    logs = rpc("eth_getLogs", {"fromBlock": "0x0", "toBlock": "latest", "address": chain()["token"],
                               "topics": [TRANSFER_TOPIC, ("0x" + word(frm)) if frm else None, "0x" + word(to)]})
    print(json.dumps({"count": len(logs), "sum": sum(int(l["data"], 16) for l in logs), "tx": [l["transactionHash"] for l in logs]}))


def cmd_admin(role, method, path, body=None):
    req = urllib.request.Request(API + path, body.encode() if body else None,
                                 {"Authorization": "Bearer " + admin_token(role), "Content-Type": "application/json"}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=600) as r:
            print(r.read().decode())
    except urllib.error.HTTPError as e:
        print(json.dumps({"httpStatus": e.code, "body": e.read().decode()}, ensure_ascii=False))
        sys.exit(1)


def main(argv):
    cmd, args = argv[0], argv[1:]
    if cmd == "pay":
        cmd_pay(*args)
    elif cmd == "deposit":
        cmd_deposit(*args)
    elif cmd == "get":
        cmd_get(*args)
    elif cmd == "refund":
        cmd_refund(*args)
    elif cmd == "mint":
        send_token("0x40c10f19" + word(args[0]) + word(int(args[1]) * 10 ** 6))
    elif cmd == "mine":
        rpc("anvil_mine", hex(int(args[0])))
    elif cmd == "automine":
        rpc("evm_setAutomine", args[0] == "on")
    elif cmd == "drop-all":
        rpc("anvil_dropAllTransactions")
    elif cmd == "block-time":
        for b in args:
            print(b, int(rpc("eth_getBlockByNumber", hex(int(b)), False)["timestamp"], 16))
    elif cmd == "token-transfers":
        cmd_token_transfers(*args)
    elif cmd == "admin":
        cmd_admin(*args)
    else:
        print(__doc__, file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main(sys.argv[1:])
