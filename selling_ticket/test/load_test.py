import asyncio
import time
from collections import Counter
import aiohttp

BASE_URL = "http://localhost:8080/api/tickets"
EVENT_ID = "concert-02"
INITIAL_STOCK = 100000
TOTAL_REQUESTS = 100_000
CONCURRENCY = 300


async def buy_one(session, sem, idx, stats):
    async with sem:
        payload = {"eventId": EVENT_ID, "userId": f"user-{idx}", "quantity": 1}
        try:
            async with session.post(f"{BASE_URL}/buy", json=payload) as resp:
                await resp.read()
                stats[resp.status] += 1
        except Exception as e:
            stats[type(e).__name__] += 1


async def main():
    connector = aiohttp.TCPConnector(limit=CONCURRENCY)
    timeout = aiohttp.ClientTimeout(total=15)
    stats = Counter()
    sem = asyncio.Semaphore(CONCURRENCY)

    async with aiohttp.ClientSession(connector=connector, timeout=timeout) as session:
        # 1. Khoi tao ton kho tren ca Postgres va Redis
        async with session.post(
            f"{BASE_URL}/init",
            params={"eventId": EVENT_ID, "stock": INITIAL_STOCK},
        ) as r:
            body = await r.text()
            print("Init:", r.status, body)
            if r.status != 200:
                raise RuntimeError(f"Init failed ({r.status}): {body}")

        # 2. Ban 100.000 request async
        start = time.perf_counter()
        tasks = [buy_one(session, sem, i, stats) for i in range(TOTAL_REQUESTS)]
        await asyncio.gather(*tasks)
        elapsed = time.perf_counter() - start

        # 3. Doi worker ghi xong cac batch cuoi xuong Postgres va doi soat
        flush_start = time.perf_counter()
        server_stats = {}
        for _ in range(600):
            async with session.get(f"{BASE_URL}/stats", params={"eventId": EVENT_ID}) as r:
                server_stats = await r.json()
            if server_stats.get("consistent"):
                break
            await asyncio.sleep(0.1)
        flush_end = time.perf_counter()
        flush_elapsed = flush_end - flush_start
        total_e2e = flush_end - start

    print(f"\nAPI + Redis : {TOTAL_REQUESTS:,} reqs in {elapsed:.2f}s ({TOTAL_REQUESTS / elapsed:,.0f} RPS)")
    print(f"Worker tail : {flush_elapsed:.2f}s")
    print(f"End-to-End  : {INITIAL_STOCK:,} tickets in {total_e2e:.2f}s ({INITIAL_STOCK / total_e2e:,.0f} tickets/s)")
    print("HTTP Statuses:", dict(stats))
    print("Server Stats:", server_stats)

    assert stats[202] == INITIAL_STOCK, f"Expected {INITIAL_STOCK} accepted (202), got {stats[202]}"
    assert server_stats.get("consistent") is True, f"Inconsistent stats: {server_stats}"
    print("TEST PASSED!")


if __name__ == "__main__":
    asyncio.run(main())