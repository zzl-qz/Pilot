/** 按真实导航路径打开侧栏底部入口或「更多功能」菜单入口，覆盖键盘/读屏所用的角色。 */
export async function openGlobalFunction(page, name) {
  const exact = typeof name === 'string';
  const footerBtn = page.locator('.sidebar-footer-nav').getByRole('button', { name, exact });
  if (await footerBtn.count() && await footerBtn.first().isVisible()) {
    await footerBtn.first().click();
    return;
  }
  await page.getByRole('button', { name: '更多功能', exact: true }).click();
  await page.getByRole('menuitem', { name, exact }).click();
}
