# Cloud Mail Android

独立 Android 原生客户端，直接调用现有 Cloud Mail Worker API，不依赖 WebView。

## 已实现

- 多服务器、多登录身份管理；各身份 JWT 独立加密保存。
- 身份切换，不需要退出当前账号再登录；切换时清空上一身份的界面数据，避免邮箱列表串号。
- 登录身份下获取多个邮箱账号，并支持单邮箱收件箱和该身份的全部收件箱。
- 收件箱列表、邮件详情、标记已读。
- 本地草稿箱：收件人、抄送、密送、主题、正文和回复/转发元数据保存在加密存储中，按服务器登录身份隔离；可继续编辑、删除和发送。
- 按邮件主题搜索。
- 添加/取消星标、删除邮件；支持查看服务器垃圾箱并恢复软删除邮件。
- 显示邮件普通附件清单，并通过 Android DownloadManager 下载附件。
- 选择发件邮箱发送邮件，支持收件人、抄送、密送、纯文本正文及附件。
- 附件选择使用 Android 系统文件选择器；单个附件上限 10 MB、附件总量上限 20 MB。
- API 路径自动补充 `/api`；如果服务器地址已包含 `/api`，不会重复添加。

## 构建

需要 JDK 17、Android SDK 35、Gradle 8.9。GitHub Actions 会自动安装 Gradle 8.9；本地构建需自行安装对应版本。

```bash
cd android
gradle assembleDebug
```

APK 输出：`app/build/outputs/apk/debug/app-debug.apk`。

也可在 GitHub Actions 页面手动运行 **Build Cloud Mail Android APK**，下载 `cloud-mail-android-debug` artifact。

## 已核对的服务端 API

- `POST /api/login`：`{email,password}`，返回 `{token}`。
- `GET /api/account/list`：返回当前登录身份拥有的邮箱账号。
- `GET /api/email/list`：必需 `accountId`；`allReceive=1` 可聚合当前身份的邮箱；`full=1` 获取详情字段；主题搜索使用 `text` 和 `searchType=subject`。
- `PUT /api/email/read`：`{emailIds:[...]}` 标记已读。
- `POST /api/star/add`、`DELETE /api/star/cancel?emailId=...`：星标操作。
- `DELETE /api/email/delete?emailIds=...`：删除邮件；服务端开启同步删除时会直接物理删除，否则进入垃圾箱。
- `GET /api/email/trash?emailId=...&size=30&full=0`：列出当前登录身份的软删除邮件，支持游标分页。
- `PUT /api/email/restore`：`{emailIds:[...]}`，恢复当前登录身份拥有的软删除邮件。
- `DELETE /api/email/expunge?emailIds=...`：永久删除当前登录身份垃圾箱中的邮件，并清理其附件与星标记录。
- `POST /api/email/send`：使用 `accountId` 指定发件邮箱；附件字段为 `attachments:[{filename,type,content}]`，其中 `content` 是 Base64。

受保护请求通过 `Authorization` 请求头传递 JWT。服务端执行身份、邮箱归属及发送权限校验；客户端不绕过服务端授权。

## 尚未完成

- 推送通知、离线同步、正式签名 Release APK。
- 草稿附件持久化：本地草稿目前保存文本字段和回复/转发元数据，不保存附件二进制；重新打开草稿后需重新添加附件。

## 验证状态

源码与接口参数已按当前仓库 `mail-worker/src/api` 和 `mail-worker/src/service` 核对。当前工作环境没有 Android SDK/Gradle，因此本轮没有在本机完成 APK 编译或真机安装验证；应以 GitHub Actions 构建结果为准。


## Phase 3 additions

- Added inbox, sent-mail, and starred-mail views using the server's `type=0`, `type=1`, and `/star/list` APIs.
- Added cursor-based "load more" using the server's `emailId` cursor and a 30-message page size.
- Starred-mail details are loaded through `/star/list?full=1`; sent-mail details use `type=1`.
- Fixed a Kotlin source header typo present in the prior archive.
- Removing a non-active login identity no longer switches the app to a different identity.

## Verification status

The source archive and workflow files can be inspected locally, but this environment does not have an Android SDK/Gradle installation. A real Android compile, emulator run, and device test have therefore **not** been performed. Use the GitHub Actions workflow to perform the Android build.


Additional phase-3 mail rendering behavior:
- HTML message bodies render in an Android WebView.
- JavaScript, DOM storage, local-file access, content access, remote images, and mixed content are disabled by default.
- HTTP/HTTPS links are handed to the external browser instead of navigating inside the mail renderer.
- This is a privacy-oriented baseline, not a substitute for a full HTML email sanitizer. Review before production release.


## Phase 4 additions

- Added reply action for received messages. The Android client passes the original `emailId` and `sendType=reply`, matching the Cloud Mail Worker implementation.
- Added forward action. The client pre-fills a forwarded-message text block and passes `sendType=forward`.
- Added server-supported reply/forward metadata to `/email/send`.
- The selected sender account is switched to the account that owns the opened message before composing a reply or forward.
- The reply action is only shown in the received-mail view; the current API model does not expose original recipient metadata needed for a correct reply to a sent message.


## Phase 4 additions

- Added reply action for received messages. The client passes the original `emailId` and `sendType=reply`, matching the Worker `emailService.send()` contract.
- Added forward action. The compose screen is prefilled with the original sender, subject, and plain-text body excerpt, and passes `sendType=forward`.
- Added the server's `emailId` and `sendType` fields to the `/email/send` payload.
- Before replying or forwarding, the sender account is switched to the account that owns the opened message.
- Reply is exposed only in the received-mail view. The current mobile mail model does not include the original recipient list needed to implement a correct reply to a sent message.

Verification note: Worker source confirms that `sendType=reply` uses `emailId` to load the original message for thread metadata. `sendType=forward` is accepted and persisted as a forward. Android compilation and device tests have not yet been run in this environment.


## Phase 5 additions

- Mail HTML is cleaned with Jsoup's relaxed allowlist before display. Script-capable and embedded-content tags, images, stylesheets, forms, and inline CSS are removed.
- The mail WebView disables JavaScript, DOM storage, file/content access, image loading, and network loads. Subresource requests are blocked; HTTP(S)/mailto links are handed to external apps.
- This reduces the attack surface of untrusted email HTML. It does not make arbitrary email content risk-free; review before production release.

## Phase 5 verification

- Phase 5 时的 Worker 版本尚无移动端垃圾箱列表/恢复接口；Phase 9 已新增 `/email/trash` 与 `/email/restore`，详见下方 Phase 9 说明。
- Confirmed the Android build workflow uses JDK 17, Android SDK 35, Gradle 8.9, and uploads the debug APK as `cloud-mail-android-debug`.
- Source-level checks were performed for the sanitizer, WebView restrictions, Gradle dependency, manifest, and workflow. This environment does not have Gradle or Android SDK installed, so APK compilation and device testing were not performed.


## Phase 6 additions

- Added a local Drafts view. Drafts are stored in `EncryptedSharedPreferences` and filtered by the exact server/login identity key, so drafts from separate identities are not mixed.
- Drafts can be reopened, edited, saved again, deleted, and removed after successful sending. Removing a login identity also removes its local drafts.
- Drafts preserve account selection and reply/forward metadata. Attachments are intentionally not persisted in drafts and must be reselected before sending.
- In-flight UI requests are canceled when the active login identity changes, preventing an older identity response from overwriting the newly selected identity screen.
- Attachment file reads now stop at the 10 MB per-file limit instead of reading an arbitrarily large file fully into memory first.
- The send button is disabled while a send operation is in progress to reduce accidental duplicate submissions.
- Bumped Android app version to 1.1.0 (versionCode 2).

## Phase 6 verification

- Source-level checks cover draft identity filtering, encrypted preference storage, save/edit/delete/send flows, identity removal cleanup, bounded attachment reads, and APK workflow configuration.
- This environment has a Kotlin compiler but no Android SDK/Gradle installation. A real Android Gradle build, emulator run, and device test have not been performed.
## Phase 7（1.2.0）

- 修复邮件详情页 `verticalScroll` 缺失导入，避免 Kotlin 编译失败。
- 最新界面操作启动时取消旧操作，降低旧搜索/刷新结果覆盖新结果的风险。
- 修正转发正文换行，转发摘要以真实换行符组织。
- 删除非当前身份时保留原活动身份；仅在删除当前身份后切换到剩余身份。
- 附件选择按多次选择累计计算 20 MB 上限，并在客户端限制每封最多 10 个附件。
- 登录服务器地址强制使用 HTTPS，并关闭 Android 明文 HTTP 流量，保护密码与 JWT。
- GitHub Actions 仍使用 JDK 17、Gradle 8.9 和 Android API 35 构建 Debug APK。

本阶段已完成源码与配置静态核对；当前执行环境没有 Android SDK，且无法连接 Gradle 下载源，因此没有声称 APK 已实际编译或真机验证。


## Phase 8（1.2.1）

- 修复 Compose 状态更新与同步刷新之间的竞态：切换邮箱、切换全部收件箱或切换收件箱/已发送/星标分类时，刷新请求显式使用本次点击对应的账号、分类和聚合标记，不再读取更新前的旧状态。
- 保留搜索条件作为本次刷新参数，避免刷新请求使用过期的搜索词。
- 版本更新为 1.2.1（versionCode 4）。

本阶段进行了源码级逻辑检查；由于当前环境无法访问 Gradle 下载源且没有 Android SDK，仍不能声称已完成 Android 编译或真机测试。


## Phase 8（1.2.1）

- 修复邮箱、聚合收件箱和邮件分类切换时的 Compose 状态竞态；刷新请求显式使用本次选择的邮箱、分类、聚合标记和搜索条件。

## Phase 9（1.3.1）

- Worker 邮件摘要字段新增 `accountId`，确保全部收件箱中的每封邮件都能正确定位所属邮箱，避免详情、回复和转发使用错误邮箱 ID。
- 新增用户级垃圾箱列表 API：仅列出当前登录用户的软删除邮件，过滤已删除邮箱，支持游标分页。
- 新增用户级恢复 API：仅允许恢复当前用户拥有且处于软删除状态的邮件；接口沿用现有 `email:delete` 权限控制。
- 新增永久删除 API：仅允许永久删除当前用户垃圾箱中的邮件，并同步清理附件和星标记录；同样受 `email:delete` 权限保护。
- Android 新增垃圾箱入口、详情查看、恢复和二次确认后的永久删除操作。服务端启用同步删除（物理删除）时，邮件不会进入垃圾箱。
- Android 版本更新为 1.3.1（versionCode 6）。

本阶段完成源码与静态检查；尚未完成 Android Gradle 实际编译、Worker 部署后的 API 集成测试及真机测试。部署 Worker 新接口后，客户端垃圾箱功能才可使用。


## Phase 10（1.3.2）

- 修复 Worker 测试脚本误将 `pnpm test` 指向 `wrangler deploy` 的问题；现在 `pnpm test` 只运行 Vitest，不会触发部署。
- 修复 Vitest 配置引用不存在的 `wrangler.jsonc`；测试环境改为使用仓库内的 `wrangler-test.toml`，并提供独立静态资源目录。
- 新增精确路径 `/api/health` 健康检查端点，供 CI 做 Worker 启动冒烟测试；该端点不读取用户数据。
- 新增 Worker CI 工作流，Pull Request、主分支相关文件变更和手动触发时执行依赖安装与 Vitest。
- 修正 Worker 全局异常处理：业务错误和未授权错误现在同时返回正确的 HTTP 状态码，不再只在 JSON `code` 字段中报告错误。
- 新增未认证访问垃圾箱接口的 401 测试，避免把垃圾箱数据意外暴露为公开接口。
- Android APK 工作流增加 Pull Request 构建和详细 Gradle 错误日志。
- Android 版本更新为 1.3.2（versionCode 7）。

本阶段完成 Node.js 源码语法检查和 GitHub Actions YAML 解析检查。当前环境没有 pnpm 依赖缓存、无法访问 npm/Gradle 下载源，也没有 Android SDK，因此 Vitest 实际运行、Android APK 编译和真机测试仍需由 GitHub Actions 与设备完成。

## Background mail checks and offline fallback

The Android app schedules a WorkManager task with a 15-minute minimum interval. It checks each saved login identity and each mailbox over HTTPS, stores a small encrypted first-page inbox/sent cache, and posts a notification for newly observed unread mail. Android can defer periodic work because of Doze mode, battery optimization, or network constraints; this is polling and is not equivalent to server push. Android 13 and newer require notification permission.

Only list-page metadata/preview fields are cached. Full message bodies and attachment bytes are not available offline. Removing a login identity clears its local draft/cache/notification state.

For signed release builds, see [RELEASE_SIGNING.md](RELEASE_SIGNING.md). The GitHub release workflow requires repository Actions secrets and a user-managed keystore.
