import { expect, test } from "@playwright/test";

test.use({ baseURL: "http://localhost:3000" });

async function openWallet(page, username) {
  await page.goto("/login");
  await page.getByLabel("Username").fill(username);
  await page.getByLabel("Password").fill(process.env.CHECK_USER_PASSWORD);
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.getByRole("button", { name: "Open my wallet" }).click();
  const wallet = page.locator("section").filter({ hasText: "Available balance" });
  await expect(wallet.getByText("KES 0.00", { exact: true })).toBeVisible();
}

async function statement(page, reference, description, movement, balance, entries) {
  await page.goto("/activity");
  await expect(page.getByText(reference, { exact: true })).toBeVisible();
  await page.getByRole("tab", { name: "Statement" }).click();
  await expect(page.getByRole("row")).toHaveCount(entries + 1);
  await statementRow(page, description, movement, balance);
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
  const receiver = await browser.newPage({ baseURL: "http://localhost:3000" });
  await openWallet(receiver, "receiver");
  await openWallet(page, "sender");
  await page.goto("/top-up");
  await page.getByLabel("Amount").fill("100.00");
  await page.getByRole("button", { name: "Simulate deposit" }).click();
  await expect(page.getByText(/Simulated deposit complete.*KES\s+100\.00/)).toBeVisible();

  await page.goto("/send");
  await expect(page.getByText(/Available: KES\s+100\.00/)).toBeVisible();
  await page.getByLabel("Phone number or username").fill("receiver");
  const amount = page.getByLabel("Amount");
  const send = page.getByRole("button", { name: "Send money" });
  let submissions = 0;
  page.on("request", (r) => {
    if (r.method() === "POST" && new URL(r.url()).pathname === "/api/kp/transfers") submissions++;
  });
  await amount.fill("100.01");
  await send.click();
  await expect(page.getByText("That is more than your balance")).toBeVisible();
  expect(submissions).toBe(0);
  await amount.fill("12.34");
  await send.click();
  await expect(page.getByText("Money sent.", { exact: true })).toBeVisible({ timeout: 30_000 });
  expect(submissions).toBe(1);
  await expect(page.getByText("KES 12.34", { exact: true })).toBeVisible();
  await expect(page.getByText("receiver", { exact: true })).toBeVisible();
  const receipt = page.getByText(/^KP[A-Z0-9]+$/);
  await expect(receipt).toBeVisible();
  const reference = await receipt.innerText();
  await statement(page, reference, "Transfer to receiver", "−KES 12.34", "KES 87.66", 2);
  await statementRow(page, "Deposit", "+KES 100.00", "KES 100.00");
  await statement(receiver, reference, "Transfer from sender", "+KES 12.34", "KES 12.34", 1);
  await receiver.close();

  const auth = Buffer.from(`verifier:${process.env.CHECK_ADMIN_PASSWORD}`).toString("base64");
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
