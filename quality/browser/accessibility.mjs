import AxeBuilder from "@axe-core/playwright";
import { expect, test } from "@playwright/test";

export async function scan(page, screen) {
  await test.step(`WCAG A/AA: ${screen}`, async () => {
    const { violations } = await new AxeBuilder({ page })
      .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
      .analyze();
    const findings = violations.flatMap(({ id, nodes }) =>
      nodes.map(({ target, failureSummary }) => ({ id, target, failureSummary })),
    );
    expect.soft(findings, screen).toEqual([]);
  });
}

export async function tabTo(page, control) {
  await expect(control).toBeVisible();
  for (let i = 0; i < 25 && !(await control.evaluate((el) => el === document.activeElement)); i++) {
    await page.keyboard.press("Tab");
  }
  await expect(control).toBeFocused();
}
