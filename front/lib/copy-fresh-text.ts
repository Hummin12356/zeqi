/** 在点击回调中发起写入，同时允许 ClipboardItem 等待本次现取的文本。 */
export async function copyFreshText(loadText: () => Promise<string>) {
  const clipboard = navigator.clipboard
  if (!clipboard) throw new Error('剪贴板不可用')

  const text = loadText()
  if (clipboard.write && typeof ClipboardItem !== 'undefined') {
    const item = text.then((value) => new Blob([value], { type: 'text/plain' }))
    // 浏览器可能在读取条目内容前就拒绝写入，此时由下方的文本写入处理失败。
    void item.catch(() => {})
    try {
      await clipboard.write([new ClipboardItem({ 'text/plain': item })])
      return
    } catch {
      // 支持 writeText 的浏览器仍可直接写入已取得的文本。
    }
  }
  await clipboard.writeText(await text)
}
