import { expect, test } from "@playwright/test";
import { scan, tabTo } from "./accessibility.mjs";

test.use({ baseURL: "http://localhost:3000" });

async function openWallet(page, username) {
  await page.goto("/login");
  await expect(page.getByLabel("Username")).toBeFocused();
  if (username === "sender") await scan(page, "Sign in");
  await page.keyboard.type(username);
  await page.keyboard.press("Tab");
  await expect(page.getByLabel("Password")).toBeFocused();
  await page.getByLabel("Password").fill(process.env.CHECK_USER_PASSWORD);
  await page.keyboard.press("Tab");
  await expect(page.getByRole("button", { name: "Sign in" })).toBeFocused();
  await page.keyboard.press("Enter");
  await tabTo(page, page.getByRole("button", { name: "Open my wallet" }));
  await page.keyboard.press("Enter");
  const wallet = page.locator("section").filter({ hasText: "Available balance" });
  await expect(wallet.getByText("KES 0.00", { exact: true })).toBeVisible();
}

async function statement(page, reference, description, movement, balance, entries) {
  await page.goto("/activity");
  await expect(page.getByText(reference, { exact: true })).toBeVisible();
  await tabTo(page, page.getByRole("tab", { name: "Statement" }));
  await page.keyboard.press("Enter");
  await expect(page.getByRole("row")).toHaveCount(entries + 1);
  await statementRow(page, description, movement, balance);
  const region = page.getByRole("region", { name: "Wallet statement" });
  await tabTo(page, region);
  if (await region.evaluate((el) => el.scrollWidth > el.clientWidth)) {
    await page.keyboard.press("ArrowRight");
    await expect.poll(() => region.evaluate((el) => el.scrollLeft)).toBeGreaterThan(0);
  }
  await scan(page, description);
}

async function statementRow(page, description, movement, balance) {
  const row = page.getByRole("row").filter({
    has: page.getByRole("cell", { name: description, exact: true }),
  });
  await expect(row).toHaveCount(1);
  await expect(row.getByRole("cell").nth(2)).toHaveText(movement);
  await expect(row.getByRole("cell").nth(3)).toHaveText(balance);
}

test("a simulated deposit and one settled payment agree on both statements", async ({ page, browser, request }) => {
  test.setTimeout(90_000);
  const receiverContext = await browser.newContext({
    baseURL: "http://localhost:3000",
    viewport: { width: 390, height: 844 },
    colorScheme: "dark",
  });
  const receiver = await receiverContext.newPage();
  await openWallet(receiver, "receiver");
  await openWallet(page, "sender");
  await scan(page, "Wallet");
  await page.goto("/top-up");
  await tabTo(page, page.getByLabel("Amount"));
  await scan(page, "Sandbox top-up");
  await page.keyboard.type("100.00");
  await page.keyboard.press("Tab");
  await expect(page.getByRole("button", { name: "Simulate deposit" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByText(/Simulated deposit complete.*KES\s+100\.00/)).toBeVisible();
  await scan(page, "Deposit confirmation");

  await page.goto("/send");
  await expect(page.getByText(/Available: KES\s+100\.00/)).toBeVisible();
  const recipient = page.getByLabel("Phone number or username");
  await tabTo(page, recipient);
  await page.keyboard.type("receiver");
  await expect(recipient).toHaveAccessibleDescription(/receiver/);
  await page.keyboard.press("Tab");
  const amount = page.getByLabel("Amount");
  await expect(amount).toBeFocused();
  const send = page.getByRole("button", { name: "Send money" });
  let submissions = 0;
  page.on("request", (r) => {
    if (r.method() === "POST" && new URL(r.url()).pathname === "/api/kp/transfers") submissions++;
  });
  await page.keyboard.type("100.01");
  await page.keyboard.press("Tab");
  await expect(page.getByLabel("Note (optional)")).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(send).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByText("That is more than your balance")).toBeVisible();
  await expect(amount).toHaveAttribute("aria-invalid", "true");
  await expect(amount).toHaveAccessibleDescription("That is more than your balance");
  await scan(page, "Send validation");
  await expect(amount).toBeFocused();
  expect(submissions).toBe(0);
  await page.keyboard.press("Control+a");
  await page.keyboard.type("12.34");
  await page.keyboard.press("Enter");
  await expect(page.getByText("Money sent.", { exact: true })).toBeVisible({ timeout: 30_000 });
  expect(submissions).toBe(1);
  await expect(page.getByText("KES 12.34", { exact: true })).toBeVisible();
  await expect(page.getByText("receiver", { exact: true })).toBeVisible();
  await scan(page, "Payment receipt");
  const receipt = page.getByText(/^KP[A-Z0-9]+$/);
  await expect(receipt).toBeVisible();
  const reference = await receipt.innerText();
  await statement(page, reference, "Transfer to receiver", "−KES 12.34", "KES 87.66", 2);
  await statementRow(page, "Deposit", "+KES 100.00", "KES 100.00");
  await statement(receiver, reference, "Transfer from sender", "+KES 12.34", "KES 12.34", 1);
  await receiverContext.close();

  // Resuming an acknowledged transfer must poll, never post again.
  await page.goto("/send");
  await expect(page.getByText(reference, { exact: true })).toBeVisible();
  expect(submissions).toBe(1);
  await page.getByRole("button", { name: "Send another" }).click();
  // Spend the remaining balance, losing the acknowledgement after server acceptance.
  await expect(page.getByText(/Available: KES\s+87\.66/)).toBeVisible();
  await page.getByLabel("Phone number or username").fill("receiver");
  await amount.fill("87.66");
  const auth = Buffer.from(`verifier:${process.env.CHECK_ADMIN_PASSWORD}`).toString("base64");
  let original;
  await page.route("**/api/kp/transfers", async (route) => {
    const response = await route.fetch();
    expect(response.status()).toBe(202);
    expect(route.request().postDataJSON().amount).toBe("87.66");
    original = await response.json();
    await route.abort("failed");
  }, { times: 1 });
  await send.click();
  await expect(page.getByText(/couldn’t confirm this payment/)).toBeVisible();
  const status = async () => {
    const result = await page.request.get(`http://localhost:3000/api/kp/transfers/${original.transferId}`);
    expect(result.ok()).toBeTruthy();
    return (await result.json()).status;
  };
  await expect.poll(status, { timeout: 30_000 }).not.toBe("PENDING_RISK");
  if (await status() === "IN_REVIEW") {
    const approval = await request.post(`http://api:8080/api/admin/transfers/${original.transferId}/approve`, {
      headers: { Authorization: `Basic ${auth}` },
    });
    await expect(approval).toBeOK();
  }
  await expect.poll(status).toBe("COMPLETED");
  await page.reload();
  await expect(page.getByText(/Available: KES\s+0\.00/)).toBeVisible();
  await page.getByLabel("Phone number or username").fill("receiver");
  const retry = page.getByRole("button", { name: "Retry original payment" });
  await amount.fill("87.65");
  await retry.click();
  await expect(page.getByText(/Nothing was resubmitted/)).toBeVisible();
  expect(submissions).toBe(2);
  await amount.fill("87.66");
  const replay = page.waitForResponse((r) =>
    r.request().method() === "POST" && new URL(r.url()).pathname === "/api/kp/transfers",
  );
  await retry.click();
  expect(await (await replay).json()).toMatchObject({
    transferId: original.transferId, txnRef: original.txnRef, replayed: true,
  });
  await expect(page.getByText("Money sent.", { exact: true })).toBeVisible();
  await expect(page.getByText(original.txnRef, { exact: true })).toBeVisible();
  expect(submissions).toBe(3);
  await page.goto("/");
  await expect(page.getByText("KES 0.00", { exact: true }).first()).toBeVisible();

  const result = await request.post("http://api:8080/api/admin/ledger/reconciliation", {
    headers: { Authorization: `Basic ${auth}` },
  });
  await expect(result).toBeOK();
  expect(await result.json()).toMatchObject({
    mismatches: { unbalanced_journal: 0, balance_drift: 0, entry_currency: 0, trial_balance: 0 },
    samples: [],
  });
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page).toHaveURL(/\/login/);
  await page.goto("/activity");
  await expect(page).toHaveURL(/\/login/);
});
