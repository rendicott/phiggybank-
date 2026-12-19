"""Phiggy Bank HTTP API v2."""
import base64
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import time
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
from functools import lru_cache
from uuid import uuid4

import boto3
from boto3.dynamodb.types import TypeDeserializer, TypeSerializer
from botocore.exceptions import BotoCoreError, ClientError

USERS = "phiggy-users"
SESSIONS = "phiggy-sessions"
TX = "phiggy-transactions"
NOTES = "phiggy-notifications"
B64 = base64.b64encode
serialize = TypeSerializer().serialize
deserialize = TypeDeserializer().deserialize
client = lru_cache(None)(boto3.client)


class Error(Exception):
    def __init__(self, status, code, message):
        self.status = status
        self.body = {"error": code, "message": message}


def require(test, message):
    if not test:
        raise Error(400, "invalid_request", message)


def username(value):
    require(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9._-]{3,32}", value),
            "Use 3–32 letters, digits, dots, underscores or hyphens for usernames.")
    return value.lower()


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def password_hash(password, stored=None):
    salt = base64.b64decode(stored.split("$")[2]) if stored else secrets.token_bytes(16)
    key = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000)
    return f"pbkdf2_sha256$600000${B64(salt).decode()}${B64(key).decode()}"


def now():
    return datetime.now(timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z")


def cents(value):
    if isinstance(value, str):
        require(re.fullmatch(r"[0-9]+(?:\.[0-9]{1,2})?", value), "Invalid amount.")
    require(type(value) in (int, Decimal, str), "Amount is required.")
    amount = Decimal(value)
    require(amount.is_finite() and 0 < amount < 10**24 and amount.as_tuple().exponent >= -2,
            "Use a positive amount with at most two decimal places.")
    return int(amount * 100)


def money(value):
    return f"{int(value) // 100}.{int(value) % 100:02d}"


def encode(row):
    return {k: serialize(v) for k, v in row.items()}


def decode(row):
    return {k: deserialize(v) for k, v in row.items()}


def get(table, **key):
    return decode(client("dynamodb").get_item(
        TableName=table, Key=encode(key), ConsistentRead=True).get("Item", {}))


def user(name):
    return get(USERS, username=name)


def rows(table, name, limit=None):
    key = "account" if table == TX else "recipient"
    args = dict(TableName=table, KeyConditionExpression="#pk = :pk",
                ExpressionAttributeNames={"#pk": key}, ExpressionAttributeValues=encode({":pk": name}),
                ScanIndexForward=False, ConsistentRead=True)
    while True:
        if limit is not None:
            args["Limit"] = limit
        page = client("dynamodb").query(**args)
        for item in page["Items"]:
            yield decode(item)
        if limit is not None:
            limit -= len(page["Items"])
        if not page.get("LastEvaluatedKey") or limit == 0:
            return
        args["ExclusiveStartKey"] = page["LastEvaluatedKey"]


def insert(table, row, key):
    return {"Put": dict(TableName=table, Item=encode(row),
                        ConditionExpression="attribute_not_exists(#pk)",
                        ExpressionAttributeNames={"#pk": key})}


def update(name, expression, condition, **values):
    return {"Update": dict(TableName=USERS, Key=encode({"username": name}),
                           UpdateExpression=expression, ConditionExpression=condition,
                           ExpressionAttributeValues=encode({":" + k: v for k, v in values.items()}))}


def commit(actions):
    require(len(actions) <= 100, "Too many links for one update.")
    try:
        client("dynamodb").transact_write_items(TransactItems=actions)
    except ClientError as exc:
        if exc.response["Error"]["Code"] != "TransactionCanceledException":
            raise
        raise Error(409, "conflict", "Account data changed. Please try again.") from exc


def account(row):
    result = {k: row[k] for k in ("username", "fullName", "accountType", "phoneNumber",
                                  "linkedAdults", "linkedChildren") if k in row}
    if "balanceCents" in row:
        result["balance"] = money(row["balanceCents"])
    return result


def links(values):
    require(isinstance(values, list) and values, "Select at least one adult.")
    names = list(dict.fromkeys(username(v) for v in values))
    require(len(names) <= 97, "Select at most 97 adults.")
    return names


def reverse_links(child, old, new):
    actions = []
    for name in set(old) ^ set(new):
        adult = user(name)
        require(adult.get("accountType") == "adult", "Each link must reference an existing adult.")
        before = adult["linkedChildren"]
        after = [n for n in before if n != child]
        if name in new:
            after.append(child)
        actions.append(update(name, "SET linkedChildren = :after",
                              "accountType = :adult AND linkedChildren = :before",
                              adult="adult", before=before, after=after))
    return actions


def subscribe(phone):
    client("sns").subscribe(TopicArn=os.environ["TOPIC_ARN"], Protocol="sms", Endpoint=phone,
                            Attributes={"FilterPolicy": json.dumps({"phones": [digest(phone)]})})


def authenticate(body, register):
    name = username(body.get("username"))
    password = body.get("password")
    require(isinstance(password, str) and password, "Enter a password.")
    row = user(name)
    actions = []
    if register:
        if row:
            raise Error(409, "username_taken", "Username is already taken.")
        kind, full = body.get("accountType"), body.get("fullName")
        require(kind in ("adult", "child"), "Select an account type.")
        require(isinstance(full, str) and 0 < len(full.strip()) <= 256, "Enter a valid full name.")
        row = dict(username=name, accountType=kind, fullName=full.strip(), createdAt=now())
        if kind == "adult":
            require("linkedAdults" not in body, "Adults cannot select linked adults.")
            row["linkedChildren"] = []
            phone = body.get("phoneNumber")
            if phone is not None:
                require(isinstance(phone, str) and re.fullmatch(r"\+[1-9][0-9]{1,14}", phone),
                        "Use an E.164 phone number.")
                row["phoneNumber"] = phone
        else:
            require("phoneNumber" not in body, "Only adults can set a phone number.")
            row.update(balanceCents=0, linkedAdults=links(body.get("linkedAdults")))
            actions.extend(reverse_links(name, [], row["linkedAdults"]))
        row["passwordHash"] = password_hash(password)
        actions.insert(0, insert(USERS, row, "username"))
    elif not hmac.compare_digest(password_hash(password, row.get("passwordHash")),
                                 row.get("passwordHash", "")):
        raise Error(401, "invalid_credentials", "Incorrect username or password.")

    token = secrets.token_hex(32)
    session = dict(tokenHash=digest(token), username=name, expiresAt=int(time.time()) + 30 * 86400)
    actions.append(insert(SESSIONS, session, "tokenHash"))
    try:
        commit(actions)
    except Error as exc:
        if register and user(name):
            raise Error(409, "username_taken", "Username is already taken.") from exc
        raise
    if row.get("phoneNumber"):
        # Idempotent on login, so a transient subscription failure can recover.
        send_sms(subscribe, row["phoneNumber"])
    return {"token": token, "account": account(row)}


def send_sms(operation, *args):
    try:
        operation(*args)
    except (ClientError, BotoCoreError):
        logging.error("SNS %s failed after commit", operation.__name__)


def publish(adults, message):
    phones = {p for name in adults if (p := user(name).get("phoneNumber"))}
    if phones:
        client("sns").publish(TopicArn=os.environ["TOPIC_ARN"], Message=message,
                              MessageAttributes={"phones": {"DataType": "String.Array",
                                                            "StringValue": json.dumps([digest(p) for p in phones])}})


def transaction(row):
    result = {k: row[k] for k in ("id", "account", "type", "source", "byUsername")}
    return dict(result, amount=money(row["amountCents"]), createdAt=row["createdAtISO"])


def transfer(actor, child, kind, amount):
    name = child["username"]
    adults = child["linkedAdults"]
    require(kind in ("deposit", "withdrawal"), "Select deposit or withdrawal.")
    value = cents(amount)
    delta = value if kind == "deposit" else -value
    balance = int(child["balanceCents"]) + delta
    if balance < 0:
        raise Error(409, "insufficient_funds", "Insufficient funds for this withdrawal.")
    require(balance < 10**28, "Balance is too large.")
    stamp = now()
    tx = dict(id=uuid4().hex, account=name, createdAtISO=stamp, amountCents=value,
              type=kind, source=actor["accountType"], byUsername=actor["username"])
    actions = [update(name, "SET balanceCents = :new, lastActivity = :stamp",
                      "balanceCents = :old AND linkedAdults = :adults AND "
                      "(attribute_not_exists(lastActivity) OR lastActivity < :stamp)",
                      new=balance, old=child["balanceCents"], adults=adults, stamp=stamp),
               insert(TX, tx, "account")]
    message = f"Phiggy Bank: {name} {kind} of ${money(value)} by {actor['username']}."
    recipients = adults + ([name] if actor["accountType"] == "adult" else [])
    for recipient in recipients:
        note = dict(id=uuid4().hex, recipient=recipient, createdAtISO=stamp, type=kind,
                    message=message, read=False, txId=tx["id"])
        actions.append(insert(NOTES, note, "recipient"))
    try:
        commit(actions)
    except Error as exc:
        if delta < 0 and user(name)["balanceCents"] < value:
            raise Error(409, "insufficient_funds", "Insufficient funds for this withdrawal.") from exc
        raise
    send_sms(publish, adults, message)
    return {"transaction": transaction(tx), "balance": money(balance)}


def children(adult, activity):
    result = []
    for name in adult["linkedChildren"]:
        child = user(name)
        if adult["username"] in child.get("linkedAdults", []):
            item = dict(username=name, fullName=child["fullName"], balance=money(child["balanceCents"]))
            if activity:
                item["lastActivity"] = child.get("lastActivity")
            result.append(item)
    return result


def session_user(event):
    headers = {k.lower(): v for k, v in (event.get("headers") or {}).items()}
    match = re.fullmatch(r"Bearer +([0-9a-f]{64})", headers.get("authorization", ""), re.I)
    key = digest(match[1]) if match else None
    session = get(SESSIONS, tokenHash=key) if key else {}
    if session.get("expiresAt", 0) <= time.time():
        raise Error(401, "unauthorized", "Please sign in again.")
    return user(session["username"]), key


def route(event):
    http = event["requestContext"]["http"]
    path = event.get("rawPath", http.get("path", ""))
    if not path.startswith("/api/v1/"):
        raise Error(404, "not_found", "Unknown endpoint.")
    endpoint = http["method"] + " " + path[8:]
    raw = event.get("body") or "{}"
    if event.get("isBase64Encoded"):
        raw = base64.b64decode(raw, validate=True)
    body = json.loads(raw, parse_float=Decimal)
    require(isinstance(body, dict), "Expected a JSON object.")
    if endpoint == "POST auth/register":
        return 201, authenticate(body, True)
    if endpoint == "POST auth/login":
        return 200, authenticate(body, False)

    actor, key = session_user(event)
    name = actor["username"]
    adult = actor["accountType"] == "adult"
    if endpoint == "POST auth/logout":
        client("dynamodb").delete_item(TableName=SESSIONS, Key=encode({"tokenHash": key}))
        return 200, {}
    if endpoint == "GET me":
        result = dict(account=account(actor), unreadNotifications=sum(
            not n["read"] for n in rows(NOTES, name)))
        if adult:
            result["children"] = children(actor, False)
        else:
            result.update(balance=money(actor["balanceCents"]),
                          recentTransactions=[transaction(t) for t in rows(TX, name, 10)])
        return 200, result
    if endpoint == "GET notifications":
        return 200, {"notifications": [
            dict(id=n["id"], type=n["type"], message=n["message"], createdAt=n["createdAtISO"],
                 read=n["read"]) for n in rows(NOTES, name)]}
    if endpoint == "POST notifications/read-all":
        for note in rows(NOTES, name):
            if not note["read"]:
                client("dynamodb").update_item(
                    TableName=NOTES, Key=encode(dict(recipient=name, createdAtISO=note["createdAtISO"])),
                    UpdateExpression="SET #r = :yes", ExpressionAttributeNames={"#r": "read"},
                    ExpressionAttributeValues=encode({":yes": True}))
        return 200, {}

    deposit = re.fullmatch(r"POST children/([^/]+)/deposit", endpoint)
    if deposit or endpoint == "GET children":
        if adult:
            if not deposit:
                return 200, {"children": children(actor, True)}
            child = user(username(deposit[1]))
            if name in child.get("linkedAdults", []):
                return 200, transfer(actor, child, "deposit", body.get("amount"))
        raise Error(403, "forbidden", "Linked adult access required.")
    if endpoint in ("PUT me/links", "GET transactions", "POST transactions") and adult:
        raise Error(403, "forbidden", "Child account required.")
    if endpoint == "PUT me/links":
        old, new = actor["linkedAdults"], links(body.get("adults"))
        actions = reverse_links(name, old, new)
        actions.append(update(name, "SET linkedAdults = :new", "linkedAdults = :old", old=old, new=new))
        commit(actions)
        return 200, {"account": account(user(name))}
    if endpoint == "POST transactions":
        return 200, transfer(actor, actor, body.get("type"), body.get("amount"))
    if endpoint == "GET transactions":
        limit = int((event.get("queryStringParameters") or {}).get("limit", "50"))
        require(1 <= limit <= 1000, "Limit must be between 1 and 1000.")
        return 200, {"transactions": [transaction(t) for t in rows(TX, name, limit)]}
    raise Error(404, "not_found", "Unknown endpoint.")


def handler(event, context):
    try:
        status, body = route(event)
    except Error as exc:
        status, body = exc.status, exc.body
    except (ValueError, InvalidOperation, RecursionError):
        status, body = 400, {"error": "invalid_request", "message": "Check the request format."}
    except Exception as exc:
        logging.error("Request failed (%s)", type(exc).__name__)
        status, body = 500, {"error": "internal_error", "message": "Unable to process request."}
    return {"statusCode": status, "headers": {"content-type": "application/json", "cache-control": "no-store"},
            "body": json.dumps(body)}
