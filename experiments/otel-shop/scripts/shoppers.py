#!/usr/bin/env python3
"""Real browsers shopping through the public address, each visit a new session.

The demo's own test browsers can't be used here: the shop recognises them and has them
report straight to the internal collector, so nothing would come in by the public door.
"""

import argparse
import asyncio
import time

from playwright.async_api import async_playwright


async def visit(browser, base):
    ctx = await browser.new_context()
    try:
        page = await ctx.new_page()
        page.set_default_timeout(20000)
        await page.goto(base + "/")
        await page.wait_for_selector('[data-cy="product-card"]')
        await page.wait_for_timeout(1500)              # let the page start its telemetry
        await page.locator("body").click(position={"x": 5, "y": 5})
        await page.wait_for_timeout(500)
        await page.locator('[data-cy="product-card"]').first.click()
        await page.locator('[data-cy="product-add-to-cart"]').click()
        await page.wait_for_url("**/cart")
        await page.wait_for_timeout(1500)              # let it send its reports
    finally:
        await ctx.close()


async def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("base")
    ap.add_argument("--seconds", type=float, required=True)
    ap.add_argument("--at-once", type=int, default=3)
    a = ap.parse_args()
    end, ok, bad = time.time() + a.seconds, 0, []

    async def shopper(browser):
        nonlocal ok
        while time.time() < end:
            try:
                await visit(browser, a.base)
                ok += 1
            except Exception as e:                      # noqa: BLE001 - count it and go on
                bad.append(str(e).splitlines()[0][:150])

    async with async_playwright() as p:
        browser = await p.chromium.launch()
        await asyncio.gather(*(shopper(browser) for _ in range(a.at_once)))
        await browser.close()
    print(f"   shoppers: {ok} visits finished, {len(bad)} failed {bad[:2]}", flush=True)


asyncio.run(main())
