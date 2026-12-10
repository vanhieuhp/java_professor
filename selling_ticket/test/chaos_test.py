import asyncio
import os
import time
from collections import Counter

import aiohttp

BASE_URL = os.getenv("BASE_URL", "http://localhost:8080/api/tickets")
REDIS_HOST = os.getenv("REDIS_HOST", "localhost")
REDIS_PORT = int(os.getenv("REDIS_PORT", "6379"))

EVENT_ID = "chaos-test"
TOTAL_STOCK = int(os.getenv("TOTAL_STOCK", "10000"))
CONCURRENCY = 300
STEAL_COUNT = 100
SETTLE_TIMEOUT_SECONDS = 60

STREAM_KEY = "ticket:orders:stream"
GROUP_NAME = "ticket-order-group"

POISON_PILLS = [
    {"orderCode": "bad-1", "eventId": EVENT_ID, "userId": "u1", "quantity": "abc"},
    {"orderCode": "bad-2", "eventId": EVENT_ID, "userId": "u1", "quantity": "0"},
    {"orderCode": "bad-3", "eventId": EVENT_ID, "quantity": "1"},
    {"orderCode": "", "eventId": EVENT_ID, "userId": "u1", "quantity": "1"},
    {"orderCode": "x" * 65, "eventId": EVENT_ID, "userId": "u1", "quantity": "1"},
]


class RedisError(Exception):
    pass


class Redis:
    """Send RESP commands over a socket. The test then needs no redis-cli."""

    async def __aenter__(self):
        self.reader, self.writer = await asyncio.open_connection(REDIS_HOST, REDIS_PORT)
        return self

    async def __aexit__(self, *exc):
        self.writer.close()

    async def call(self, *args):
        out = [f"*{len(args)}\r\n".encode()]
        for arg in args:
            data = str(arg).encode()
            out.append(b"$%d\r\n%s\r\n" % (len(data), data))
        self.writer.write(b"".join(out))
        await self.writer.drain()
        return await self._read()

    async def _read(self):
        line = (await self.reader.readexactly(1)) + (await self.reader.readline())
        kind, rest = line[:1], line[1:-2].decode()
        if kind == b"-":
            raise RedisError(rest)
        if kind == b":":
            return int(rest)
        if kind == b"$":
            size = int(rest)
            return None if size < 0 else (await self.reader.readexactly(size + 2))[:-2].decode()
        if kind == b"*":
            size = int(rest)
            return None if size < 0 else [await self._read() for _ in range(size)]
        return rest


async def get_json(session, path, **params):
    async with session.get(f"{BASE_URL}/{path}", params=params) as resp:
        resp.raise_for_status()
        return await resp.json()


async def buy_all(session):
    stats = Counter()
    sem = asyncio.Semaphore(CONCURRENCY)

    async def buy_one(idx):
        async with sem:
            payload = {"eventId": EVENT_ID, "userId": f"user-{idx}", "quantity": 1}
            try:
                async with session.post(f"{BASE_URL}/buy", json=payload) as resp:
                    await resp.read()
                    stats[resp.status] += 1
            except Exception as ex:
                stats[type(ex).__name__] += 1

    await asyncio.gather(*(buy_one(i) for i in range(TOTAL_STOCK)))
    return stats


async def inject_poison_pills():
    async with Redis() as redis:
        for pill in POISON_PILLS:
            fields = [part for item in pill.items() for part in item]
            await redis.call("XADD", STREAM_KEY, "*", *fields)
            await asyncio.sleep(0.05)


async def steal_messages():
    """Read as dead-worker and send no XACK."""
    stolen = 0
    deadline = time.monotonic() + 10
    async with Redis() as redis:
        while stolen < STEAL_COUNT and time.monotonic() < deadline:
            reply = await redis.call(
                "XREADGROUP", "GROUP", GROUP_NAME, "dead-worker",
                "COUNT", STEAL_COUNT - stolen, "BLOCK", 200, "STREAMS", STREAM_KEY, ">")
            if reply:
                stolen += len(reply[0][1])
    return stolen


async def main():
    timeout = aiohttp.ClientTimeout(total=30)
    connector = aiohttp.TCPConnector(limit=CONCURRENCY)
    async with aiohttp.ClientSession(connector=connector, timeout=timeout) as session:
        before = await get_json(session, "stream-health")
        assert before["streamLength"] == 0 and before["pendingCount"] == 0, \
            f"Old messages remain. Wait until the workers finish, then start again: {before}"

        async with session.post(f"{BASE_URL}/init", params={"eventId": EVENT_ID, "stock": TOTAL_STOCK}) as resp:
            resp.raise_for_status()

        start = time.monotonic()
        http_stats, stolen, _ = await asyncio.gather(
            buy_all(session), steal_messages(), inject_poison_pills())
        print(f"Load done in {time.monotonic() - start:.2f}s: http={dict(http_stats)}, stolen={stolen}")

        def settled(stats, health):
            return (stats["consistent"] and stats["dbRemaining"] == 0
                    and health["streamLength"] == 0 and health["pendingCount"] == 0)

        start = time.monotonic()
        while True:
            stats = await get_json(session, "stats", eventId=EVENT_ID)
            health = await get_json(session, "stream-health")
            if settled(stats, health) or time.monotonic() - start > SETTLE_TIMEOUT_SECONDS:
                break
            await asyncio.sleep(0.5)

    dlq_added = health["dlqLength"] - before["dlqLength"]
    print(f"Settled after {time.monotonic() - start:.2f}s")
    print("Stats:        ", stats)
    print("Stream health:", health)

    checks = {
        f"all {TOTAL_STOCK} orders accepted": http_stats[202] == TOTAL_STOCK,
        "dead-worker stole messages": stolen > 0,
        "stats consistent": stats["consistent"] is True,
        "dbSold == totalStock": stats["dbSoldTickets"] == TOTAL_STOCK,
        "dbRemaining == 0": stats["dbRemaining"] == 0,
        "streamLength == 0": health["streamLength"] == 0,
        "pendingCount == 0": health["pendingCount"] == 0,
        f"DLQ grew by {len(POISON_PILLS)}": dlq_added == len(POISON_PILLS),
    }
    for name, ok in checks.items():
        print(f"[{'PASS' if ok else 'FAIL'}] {name}")
    if not all(checks.values()):
        raise SystemExit("TEST FAILED")
    print("TEST PASSED!")


if __name__ == "__main__":
    asyncio.run(main())
