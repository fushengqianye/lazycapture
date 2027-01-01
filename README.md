# lazycapture · 懒人拍照

把练习册/试卷摊开，用摄像头连续抓拍每道题，最后一次性把整批图片扔给任意支持图片的 AI（豆包、微信、邮箱等），让 AI 按题号整理并给出解答。

## 功能

- **拍一张**：手动单张拍摄，保存到应用私有目录 `files/batch/`
- **连续抓取**：每 2.5 秒自动拍一张，适合翻页拍整页作业；画面没变化会自动跳过（16×16 灰度差比对）
- 底部显示当前版本号；不联网、不检查更新
- **一键发送**：把整批图片通过 `ACTION_SEND_MULTIPLE` + FileProvider 分享出去，不带任何附带文字（文案自己写）
- **导出 PDF**：把整批图片按拍摄顺序排成 A4 多页 PDF（长边压到约 2000px，打印清晰），自动存一份到「下载/lazycapture」并弹出分享
- **发送后自动清理**：从目标 App 返回时倒计时 5 秒自动删掉这批图（期间点状态栏可保留），不用再手动点「清空」
- **清空**：删掉本批次所有图片

## 构建

推送到 main 分支即可由 GitHub Actions 自动构建，产物在 Actions 的 `app-debug` artifact 里。

本地构建需要 JDK 17 + Android SDK 34 + Gradle 8.7：

```bash
gradle assembleDebug
```

## 技术栈

Kotlin 1.9.24 · AGP 8.5.2 · CameraX 1.3.4 · minSdk 28 / targetSdk 34
