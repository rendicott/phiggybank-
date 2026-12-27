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
from bisect import bisect_right
from calendar import monthrange
from datetime import date, datetime, timezone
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
MATCHES = "phiggy-matches"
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


def cents(value, allow_zero=False):
    if isinstance(value, str):
        require(re.fullmatch(r"[0-9]+(?:\.[0-9]{1,2})?", value), "Invalid amount.")
    require(type(value) in (int, Decimal, str), "Amount is required.")
    amount = Decimal(value)
    require(amount.is_finite() and (0 <= amount if allow_zero else 0 < amount)
            and amount < 10**24 and amount.as_tuple().exponent >= -2,
            "Use a nonnegative amount with at most two decimal places." if allow_zero else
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


def rows(table, name, limit=None, role=None):
    key = "account" if table == TX else "recipient"
    args = dict(TableName=table, KeyConditionExpression="#pk = :pk",
                ExpressionAttributeNames={"#pk": key}, ExpressionAttributeValues=encode({":pk": name}),
                ScanIndexForward=False, ConsistentRead=True)
    if role:
        args.update(IndexName="by-" + role, ConsistentRead=False,
                    ExpressionAttributeNames={"#pk": role + "Username"})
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


def remaining(fund):
    return max(0, fund["capCents"] - fund["matchedCents"] - fund["pendingCents"])


def matching_fund(fund, today):
    result = {k: fund[k] for k in ("adultUsername", "childUsername", "startDate", "endDate",
                                   "name", "preset", "countDates", "status",
                                   "acceptedAt", "lastCountAt") if k in fund}
    result.update(id=fund["matchId"], createdAt=fund["createdAtISO"], expired=today > fund["endDate"],
                  matchPct=int(fund["matchPct"]),
                  remaining=money(remaining(fund)), counts=[])
    for key in ("cap", "matched", "pending", "baseline", "lastCount"):
        if key + "Cents" in fund:
            result[key] = money(fund[key + "Cents"])
    for count in fund["counts"]:
        item = {k: count[k] for k in ("id", "status", "recordedBy", "recordedAt",
                                      "countDate", "receivedAt", "receivedBy",
                                      "declinedAt", "declinedBy") if k in count}
        for key in ("counted", "previous", "increase", "match"):
            value = count[key + "Cents"]
            item[key] = ("-" if value < 0 else "") + money(abs(value))
        result["counts"].append(item)
    return result


def match_note(recipient, stamp, kind, message):
    return insert(NOTES, dict(id=uuid4().hex, recipient=recipient, createdAtISO=stamp,
                              type=kind, message=message, read=False), "recipient")


def match_update(row, **changes):
    names = {"#" + key: key for key in changes}
    values = {":" + key: value for key, value in changes.items()}
    values.update({":rev": row["rev"], ":next": row["rev"] + 1})
    assignments = [f"#{key} = :{key}" for key in changes]
    row.update(changes)
    return {"Update": dict(TableName=MATCHES, Key=encode({"matchId": row["matchId"]}),
                           UpdateExpression="SET rev = :next, " + ", ".join(assignments),
                           ConditionExpression="rev = :rev", ExpressionAttributeNames=names,
                           ExpressionAttributeValues=encode(values))}


def match_date(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", value),
            "Use YYYY-MM-DD dates.")
    return date.fromisoformat(value).isoformat()


FUND_NAMES = {"christmas": "Christmas Fund", "birthday": "Birthday Fund",
              "monthly": "Monthly Fund", "custom": "Matching Fund"}


def count_dates(body, start, end):
    preset = body["preset"]
    if preset == "custom":
        dates = body.get("countDates")
        require(isinstance(dates, list) and len(dates) <= 24, "Provide 1–24 count dates.")
        dates = sorted(match_date(d) for d in dates)
        require(len(set(dates)) == len(dates) and all(start <= d <= end for d in dates),
                "Count dates must be unique and within the term.")
    else:
        if preset == "monthly":
            day = body.get("countDay")
            require(type(day) is int and 1 <= day <= 31, "Count day must be an integer from 1 to 31.")
            months = range(1, 13)
        elif preset == "birthday":
            birthday = body.get("birthday")
            require(isinstance(birthday, str) and re.fullmatch(r"[0-9]{2}-[0-9]{2}", birthday),
                    "Use MM-DD for the birthday.")
            birthday_date = date.fromisoformat("2000-" + birthday)
            months, day = (birthday_date.month,), birthday_date.day
        else:
            months, day = (12,), 25
        dates = []
        for year in range(int(start[:4]), int(end[:4]) + 1):
            for month in months:
                if day <= monthrange(year, month)[1]:
                    candidate = date(year, month, day).isoformat()
                    if start <= candidate <= end:
                        dates.append(candidate)
    require(dates, "The term contains no count dates for this preset.")
    return dates


def invite(actor, body):
    adult = actor["username"]
    if actor["accountType"] != "adult":
        raise Error(403, "forbidden", "Adult account required.")
    child = username(body.get("childUsername"))
    if adult not in user(child).get("linkedAdults", []):
        raise Error(403, "forbidden", "Linked adult access required.")
    preset = body.get("preset")
    require(isinstance(preset, str) and preset in FUND_NAMES, "Select a matching fund preset.")
    name = body.get("name", FUND_NAMES[preset])
    require(isinstance(name, str) and 1 <= len(name.strip()) <= 60, "Use a fund name of 1–60 characters.")
    name = name.strip()
    pct = body.get("matchPct")
    require(type(pct) is int and 1 <= pct <= 100, "Match percentage must be an integer from 1 to 100.")
    cap = cents(body.get("cap"))
    require(cap <= 1000000, "The cap cannot exceed $10,000.00.")
    start, end = match_date(body.get("startDate")), match_date(body.get("endDate"))
    stamp = now()
    today = stamp[:10]
    require(end >= start and end >= today, "End date cannot precede the start date or today.")
    fund = dict(matchId=uuid4().hex, adultUsername=adult, childUsername=child, createdAtISO=stamp,
                name=name, preset=preset, countDates=count_dates(body, start, end),
                matchPct=pct, capCents=cap, matchedCents=0, pendingCents=0,
                startDate=start, endDate=end, status="invited", counts=[], rev=0)

    # GSIs are eventually consistent. Keep a pointer outside both indexes so concurrent
    # invitations must claim the same key. Closed or expired funds cannot reopen.
    pair = f"pair:{adult}:{child}"
    pointer = get(MATCHES, matchId=pair)
    previous_id = pointer.get("fundId")
    if pointer:
        previous = get(MATCHES, matchId=previous_id)
        if previous["status"] in ("invited", "active") and previous["endDate"] >= today:
            raise Error(409, "match_exists", "A matching fund already exists for this child.")
        claim = match_update(pointer, fundId=fund["matchId"])
    else:
        claim = insert(MATCHES, dict(matchId=pair, fundId=fund["matchId"], rev=0), "matchId")
    message = (f"{adult} invited you to {name}. They’ll match {pct}% of savings increases "
               f"up to ${money(cap)} total from {start} through {end}. First count: {fund['countDates'][0]}.")
    try:
        commit([claim, insert(MATCHES, fund, "matchId"),
                match_note(child, stamp, "match_invite", message)])
    except Error as exc:
        if get(MATCHES, matchId=pair).get("fundId") != previous_id:
            raise Error(409, "match_exists", "A matching fund already exists for this child.") from exc
        raise
    return {"match": matching_fund(fund, today)}


def change_match(actor, match_id, operation, count_id, body):
    fund = get(MATCHES, matchId=match_id)
    if "adultUsername" not in fund:
        raise Error(404, "not_found", "Matching fund not found.")
    adult, child = fund["adultUsername"], fund["childUsername"]
    name = actor["username"]
    if (name not in (adult, child) or (operation in ("respond", "receive") and name != child)
            or (operation == "decline" and name != adult)):
        raise Error(403, "forbidden", "You cannot perform this matching fund action.")
    stamp = now()
    today = stamp[:10]
    counts = fund["counts"]
    notes = []
    title = fund["name"]
    sms = None
    if operation == "respond":
        if fund["status"] != "invited":
            raise Error(409, "match_state", "This invitation is no longer open.")
        accept = body.get("accept")
        require(type(accept) is bool, "Specify whether to accept.")
        if accept:
            if today > fund["endDate"]:
                raise Error(409, "match_expired", "This matching fund has expired.")
            baseline = cents(body.get("baseline"), allow_zero=True)
            action = match_update(fund, status="active", acceptedAt=stamp, baselineCents=baseline,
                                  lastCountCents=baseline, lastCountAt=stamp)
        else:
            action = match_update(fund, status="declined")
        response = "accepted" if accept else "declined"
        notes.append(match_note(adult, stamp, "match_" + response, f"{child} {response} {title}."))
    elif operation == "count":
        if fund["status"] != "active":
            raise Error(409, "match_state", "This matching fund is not active.")
        dates = fund["countDates"]
        index = bisect_right(dates, today)
        if not index:
            raise Error(409, "not_count_day", f"The first count date is {dates[0]}.")
        due = dates[index - 1]
        if any(c["countDate"] == due for c in counts):
            following = (f"Next count date: {dates[index]}." if index < len(dates)
                         else "There are no more count dates.")
            raise Error(409, "already_counted", f"The count for {due} is already recorded. {following}")
        counted = cents(body.get("counted"), allow_zero=True)
        previous = int(fund["lastCountCents"])
        increase = counted - previous
        amount = min(max(0, increase) * int(fund["matchPct"]) // 100, remaining(fund))
        counts.append(dict(id=uuid4().hex, countDate=due, countedCents=counted, previousCents=previous,
                           increaseCents=increase, matchCents=amount, recordedAt=stamp,
                           recordedBy=name, status="expected" if amount else "no_match"))
        action = match_update(fund, counts=counts, lastCountCents=counted, lastCountAt=stamp,
                              pendingCents=fund["pendingCents"] + amount)
        if amount:
            summary = f"{title} count: ${money(counted)}, up ${money(increase)}."
            message = (f"{summary} Expect ${money(amount)} from {adult}. Once you have the money, "
                       "deposit it into your piggy bank and mark the match as received.")
            sms = f"Phiggy Bank: {summary} Please pay {child} ${money(amount)}."
            notes.append(match_note(child, stamp, "match_expected", message))
            notes.append(match_note(adult, stamp, "match_expected", sms))
    elif operation in ("receive", "decline"):
        count = next((c for c in counts if c["id"] == count_id), None)
        if not count:
            raise Error(404, "not_found", "Count not found.")
        if count["status"] != "expected":
            raise Error(409, "match_state", "This count has no outstanding match.")
        amount = count["matchCents"]
        matched = fund["matchedCents"]
        if operation == "receive":
            count.update(status="received", receivedBy=name, receivedAt=stamp)
            matched += amount
            notes.append(match_note(adult, stamp, "match_received",
                                    f"{child} received your ${money(amount)} match for {title}."))
        else:
            count.update(status="declined", declinedBy=name, declinedAt=stamp)
            notes.append(match_note(child, stamp, "match_count_declined",
                                    f"{adult} declined the ${money(amount)} match for {title}."))
        action = match_update(fund, counts=counts, pendingCents=fund["pendingCents"] - amount,
                              matchedCents=matched)
    else:
        if fund["status"] not in ("invited", "active"):
            raise Error(409, "match_state", "This matching fund cannot be cancelled.")
        for count in counts:
            if count["status"] == "expected":
                count.update(status="declined", declinedBy=name, declinedAt=stamp)
        action = match_update(fund, counts=counts, pendingCents=0, status="cancelled")
        notes.append(match_note(child if name == adult else adult, stamp, "match_cancelled",
                                f"{name} cancelled {title}."))

    commit([action, *notes])
    if sms:
        send_sms(publish, [adult], sms)
    return {"match": matching_fund(fund, today)}


def remind_fund(fund, today):
    if (fund.get("status") != "active" or today not in fund.get("countDates", [])
            or fund.get("lastReminderDate") == today
            or any(c["countDate"] == today for c in fund["counts"])):
        return False
    adult, child = fund["adultUsername"], fund["childUsername"]
    stamp = now()
    message = f"Phiggy Bank: Count {child}'s savings today for {fund['name']}."
    commit([match_update(fund, lastReminderDate=today),
            match_note(child, stamp, "count_reminder", f"Count your savings today for {fund['name']}."),
            match_note(adult, stamp, "count_reminder", message)])
    send_sms(publish, [adult], message)
    return True


def count_reminders():
    today = now()[:10]
    sent = 0
    args = dict(TableName=MATCHES, ConsistentRead=True,
                FilterExpression="#status = :active AND contains(countDates, :today)",
                ExpressionAttributeNames={"#status": "status"},
                ExpressionAttributeValues=encode({":active": "active", ":today": today}))
    while True:
        page = client("dynamodb").scan(**args)
        for item in page["Items"]:
            fund = decode(item)
            try:
                sent += remind_fund(fund, today)
            except Error as exc:
                if exc.body["error"] != "conflict":
                    raise
                # A count, cancellation or competing reminder may have won the revision.
                sent += remind_fund(get(MATCHES, matchId=fund["matchId"]), today)
        if not page.get("LastEvaluatedKey"):
            return {"date": today, "reminded": sent}
        args["ExclusiveStartKey"] = page["LastEvaluatedKey"]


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

    if endpoint == "POST matches":
        return 201, invite(actor, body)
    if endpoint == "GET matches":
        today = now()[:10]
        return 200, {"matches": [matching_fund(f, today)
                                 for f in rows(MATCHES, name, role=actor["accountType"])]}
    match = re.fullmatch(r"POST matches/([^/]+)/(?:(respond|count|cancel)|counts/([^/]+)/(receive|decline))", endpoint)
    if match:
        return 200, change_match(actor, match[1], match[2] or match[4], match[3], body)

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
    if event.get("source") == "phiggy.schedule":
        if event.get("task") == "count-reminders":
            return count_reminders()
        return {"error": "unknown_task"}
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
