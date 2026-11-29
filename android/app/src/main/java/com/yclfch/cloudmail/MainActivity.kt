package com.yclfch.cloudmail

import android.os.Bundle
import android.net.Uri
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.io.ByteArrayInputStream
import org.jsoup.Jsoup
import org.jsoup.safety.Safelist
import java.util.concurrent.TimeUnit
import java.util.UUID
import java.security.MessageDigest

data class Identity(val server: String, val email: String, val token: String) {
    val key: String get() = "$server|$email"
}
private fun Identity.storageKey(): String = MessageDigest.getInstance("SHA-256")
    .digest(key.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }
data class MailAccount(val id: Long, val email: String, val name: String)
data class MailPage(val items: List<MailItem>, val total: Int)
data class MailAttachment(val filename: String, val mimeType: String, val base64: String)
data class MailAttachmentInfo(val filename: String, val mimeType: String, val key: String, val size: Long)
data class MailDraft(
    val id: String, val identityKey: String, val accountId: Long,
    val to: String, val cc: String, val bcc: String,
    val subject: String, val body: String,
    val sendType: String = "", val emailId: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis(),
    val attachments: List<MailAttachment> = emptyList()
)
data class MailItem(
    val id: Long, val accountId: Long, val from: String, val subject: String,
    val preview: String, val date: String, val unread: Boolean, val content: String = "", val isStar: Boolean = false, val attachments: List<MailAttachmentInfo> = emptyList()
)

private fun JSONArray?.toMailAttachments(): List<MailAttachment> {
    val array = this ?: return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        runCatching {
            val item = array.getJSONObject(index)
            MailAttachment(item.getString("filename"), item.optString("mimeType", "application/octet-stream"), item.getString("base64"))
        }.getOrNull()
    }
}

class SecureStore(context: android.content.Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "cloud_mail_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    fun identities(): List<Identity> {
        val raw = prefs.getString("identities", "[]") ?: "[]"
        val a = JSONArray(raw)
        return (0 until a.length()).mapNotNull { i ->
            runCatching {
                val o = a.getJSONObject(i)
                Identity(o.getString("server"), o.getString("email"), o.getString("token"))
            }.getOrNull()
        }
    }
    fun saveIdentity(identity: Identity) {
        val list = identities().filterNot { it.key == identity.key } + identity
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("server", it.server).put("email", it.email).put("token", it.token)) }
        prefs.edit().putString("identities", a.toString()).putString("active", identity.key).apply()
    }
    fun active(): String? = prefs.getString("active", null)
    fun setActive(key: String) { prefs.edit().putString("active", key).apply() }

    // 草稿保存在 EncryptedSharedPreferences 中，并始终按登录身份隔离。
    fun drafts(identityKey: String): List<MailDraft> {
        val raw = prefs.getString("drafts", "[]") ?: "[]"
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val item = array.getJSONObject(index)
                MailDraft(
                    id = item.getString("id"), identityKey = item.getString("identityKey"),
                    accountId = item.optLong("accountId"), to = item.optString("to"),
                    cc = item.optString("cc"), bcc = item.optString("bcc"),
                    subject = item.optString("subject"), body = item.optString("body"),
                    sendType = item.optString("sendType"), emailId = item.optLong("emailId"),
                    updatedAt = item.optLong("updatedAt"),
                    attachments = item.optJSONArray("attachments").toMailAttachments()
                )
            }.getOrNull()
        }.filter { it.identityKey == identityKey }.sortedByDescending { it.updatedAt }
    }
    fun saveDraft(draft: MailDraft) {
        val all = readAllDrafts().filterNot { it.id == draft.id } + draft
        writeDrafts(all)
    }
    fun removeDraft(id: String) {
        writeDrafts(readAllDrafts().filterNot { it.id == id })
    }
    private fun readAllDrafts(): List<MailDraft> {
        val raw = prefs.getString("drafts", "[]") ?: "[]"
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { index ->
            runCatching {
                val item = array.getJSONObject(index)
                MailDraft(
                    item.getString("id"), item.getString("identityKey"), item.optLong("accountId"),
                    item.optString("to"), item.optString("cc"), item.optString("bcc"),
                    item.optString("subject"), item.optString("body"), item.optString("sendType"),
                    item.optLong("emailId"), item.optLong("updatedAt"),
                    item.optJSONArray("attachments").toMailAttachments()
                )
            }.getOrNull()
        }
    }
    private fun writeDrafts(drafts: List<MailDraft>) {
        val array = JSONArray()
        drafts.forEach { draft ->
            array.put(JSONObject()
                .put("id", draft.id).put("identityKey", draft.identityKey)
                .put("accountId", draft.accountId).put("to", draft.to)
                .put("cc", draft.cc).put("bcc", draft.bcc)
                .put("subject", draft.subject).put("body", draft.body)
                .put("sendType", draft.sendType).put("emailId", draft.emailId)
                .put("updatedAt", draft.updatedAt)
                .put("attachments", JSONArray().apply { draft.attachments.forEach { a -> put(JSONObject().put("filename", a.filename).put("mimeType", a.mimeType).put("base64", a.base64)) } }))
        }
        prefs.edit().putString("drafts", array.toString()).apply()
    }
    fun cacheMailPage(identity: Identity, accountId: Long, folder: Int, page: MailPage) {
        val array = JSONArray().apply {
            page.items.forEach { mail ->
                put(JSONObject().put("id", mail.id).put("accountId", mail.accountId)
                    .put("from", mail.from).put("subject", mail.subject).put("preview", mail.preview)
                    .put("date", mail.date).put("unread", mail.unread).put("content", mail.content)
                    .put("isStar", mail.isStar))
            }
        }
        prefs.edit().putString("cache_${identity.storageKey()}_${accountId}_$folder", array.toString()).apply()
    }
    fun cachedMailPage(identity: Identity, accountId: Long, folder: Int): MailPage? {
        val raw = prefs.getString("cache_${identity.storageKey()}_${accountId}_$folder", null) ?: return null
        return runCatching {
            val array = JSONArray(raw)
            val items = (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                MailItem(item.optLong("id"), item.optLong("accountId"), item.optString("from"),
                    item.optString("subject"), item.optString("preview"), item.optString("date"),
                    item.optBoolean("unread"), item.optString("content"), item.optBoolean("isStar"))
            }
            MailPage(items, items.size)
        }.getOrNull()
    }

    fun lastNotifiedId(identity: Identity, accountId: Long): Long =
        prefs.getLong("notify_${identity.storageKey()}_$accountId", -1L)
    fun setLastNotifiedId(identity: Identity, accountId: Long, id: Long) {
        prefs.edit().putLong("notify_${identity.storageKey()}_$accountId", id).apply()
    }

    fun remove(identity: Identity) {
        val list = identities().filterNot { it.key == identity.key }
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("server", it.server).put("email", it.email).put("token", it.token)) }
        val remainingDrafts = readAllDrafts().filterNot { it.identityKey == identity.key }
        writeDrafts(remainingDrafts)
        val prefix = "${identity.storageKey()}_"
        prefs.all.keys.filter { it.startsWith("cache_$prefix") || it.startsWith("notify_$prefix") }
            .forEach { prefs.edit().remove(it).apply() }
        val currentActive = active()
        val nextActive = list.firstOrNull { it.key == currentActive }?.key ?: list.firstOrNull()?.key
        prefs.edit().putString("identities", a.toString())
            .putString("active", nextActive).apply()
    }
}

class CloudMailApi {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun apiBase(server: String): String {
        val clean = server.trim().trimEnd('/')
        require(clean.startsWith("https://", ignoreCase = true)) { "服务器必须使用 HTTPS，以保护登录密码和身份令牌" }
        return if (clean.endsWith("/api")) clean else "$clean/api"
    }
    private fun request(identity: Identity?, url: String, method: String = "GET", body: JSONObject? = null): JSONObject {
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        if (identity != null) builder.header("Authorization", identity.token)
        when (method) {
            "POST" -> builder.post((body ?: JSONObject()).toString().toRequestBody(jsonType))
            "PUT" -> builder.put((body ?: JSONObject()).toString().toRequestBody(jsonType))
            "DELETE" -> builder.delete()
            else -> builder.get()
        }
        client.newCall(builder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}: $raw")
            val result = JSONObject(raw)
            if (result.optInt("code") != 200) throw IllegalStateException(result.optString("message", "请求失败"))
            val payload = result.opt("data")
            return when (payload) {
                is JSONObject -> payload
                is JSONArray -> JSONObject().put("list", payload)
                else -> JSONObject()
            }
        }
    }
    fun login(server: String, email: String, password: String): String {
        val base = apiBase(server)
        val data = request(null, "$base/login", "POST",
            JSONObject().put("email", email).put("password", password))
        return data.getString("token")
    }
    fun accounts(identity: Identity): List<MailAccount> {
        val data = request(identity, "${apiBase(identity.server)}/account/list?size=30&lastSort=9999999999")
        return (data.optJSONArray("list") ?: JSONArray()).toItems { o ->
            MailAccount(o.optLong("accountId"), o.optString("email"), o.optString("name"))
        }
    }
    fun emails(identity: Identity, accountId: Long, allReceive: Boolean, search: String = ""): List<MailItem> {
        val searchPart = if (search.isBlank()) "" else "&text=${URLEncoder.encode(search, "UTF-8")}&searchType=subject"
        val q = "accountId=$accountId&allReceive=${if (allReceive) 1 else 0}&size=50&timeSort=0&type=0&full=0$searchPart"
        val data = request(identity, "${apiBase(identity.server)}/email/list?$q")
        return (data.optJSONArray("list") ?: JSONArray()).toItems { o ->
            MailItem(o.optLong("emailId"), o.optLong("accountId"), o.optString("sendEmail"),
                o.optString("subject"), o.optString("listText").ifBlank { o.optString("text").ifBlank { o.optString("content") } },
                o.optString("createTime"), o.optInt("unread") != 0, isStar = o.optInt("isStar") == 1)
        }
    }
    private fun parseMail(o: JSONObject): MailItem = MailItem(
        o.optLong("emailId"), o.optLong("accountId"), o.optString("sendEmail"),
        o.optString("subject"),
        o.optString("listText").ifBlank { o.optString("text").ifBlank { o.optString("content") } },
        o.optString("createTime"), o.optInt("unread") != 0,
        o.optString("content"), o.optInt("isStar") == 1
    )

    fun emailPage(identity: Identity, accountId: Long, allReceive: Boolean, search: String, type: Int, beforeId: Long): MailPage {
        val searchPart = if (search.isBlank()) "" else "&text=${URLEncoder.encode(search, "UTF-8")}&searchType=subject"
        val q = "accountId=$accountId&allReceive=${if (allReceive) 1 else 0}&emailId=$beforeId&size=30&timeSort=0&type=$type&full=0$searchPart"
        val data = request(identity, "${apiBase(identity.server)}/email/list?$q")
        val list = (data.optJSONArray("list") ?: JSONArray()).toItems { parseMail(it) }
        return MailPage(list, data.optInt("total", list.size))
    }

    fun starPage(identity: Identity, beforeId: Long): MailPage {
        val data = request(identity, "${apiBase(identity.server)}/star/list?emailId=$beforeId&size=30&full=0")
        val list = (data.optJSONArray("list") ?: JSONArray()).toItems { parseMail(it) }
        return MailPage(list, data.optInt("total", list.size))
    }

    fun trashPage(identity: Identity, beforeId: Long): MailPage {
        val data = request(identity, "${apiBase(identity.server)}/email/trash?emailId=$beforeId&size=30&full=0")
        val list = (data.optJSONArray("list") ?: JSONArray()).toItems { parseMail(it) }
        return MailPage(list, data.optInt("total", list.size))
    }

    fun trashDetail(identity: Identity, mailId: Long): MailItem {
        val data = request(identity, "${apiBase(identity.server)}/email/trash?emailId=${mailId + 1}&size=1&full=1")
        val o = data.optJSONArray("list")?.optJSONObject(0) ?: throw IllegalStateException("邮件不存在")
        return parseMail(o)
    }

    fun restore(identity: Identity, mailIds: List<Long>) {
        request(identity, "${apiBase(identity.server)}/email/restore", "PUT",
            JSONObject().put("emailIds", JSONArray(mailIds)))
    }

    fun permanentlyDelete(identity: Identity, mailIds: List<Long>) {
        val ids = mailIds.joinToString(",")
        request(identity, "${apiBase(identity.server)}/email/expunge?emailIds=$ids", "DELETE")
    }

    fun starDetail(identity: Identity, mailId: Long): MailItem {
        val data = request(identity, "${apiBase(identity.server)}/star/list?emailId=${mailId + 1}&size=1&full=1")
        val o = data.optJSONArray("list")?.optJSONObject(0) ?: throw IllegalStateException("邮件不存在")
        return parseMail(o)
    }

    fun detail(identity: Identity, accountId: Long, mailId: Long, type: Int = 0): MailItem {
        val q = "accountId=$accountId&allReceive=0&emailId=${mailId + 1}&size=1&timeSort=0&type=$type&full=1"
        val data = request(identity, "${apiBase(identity.server)}/email/list?$q")
        val o = data.optJSONArray("list")?.optJSONObject(0) ?: throw IllegalStateException("邮件不存在")
        return MailItem(o.optLong("emailId"), o.optLong("accountId"), o.optString("sendEmail"),
            o.optString("subject"), o.optString("text"), o.optString("createTime"),
            o.optInt("unread") != 0, o.optString("content"), o.optInt("isStar") == 1)
    }
    fun attachments(identity: Identity, mailId: Long): List<MailAttachmentInfo> {
        val data = request(identity, "${apiBase(identity.server)}/email/attList?emailId=$mailId")
        return (data.optJSONArray("list") ?: JSONArray()).toItems { o ->
            MailAttachmentInfo(o.optString("filename"), o.optString("mimeType"), o.optString("key"), o.optLong("size"))
        }
    }
    fun setStar(identity: Identity, mailId: Long, starred: Boolean) {
        val url = if (starred) "${apiBase(identity.server)}/star/add" else "${apiBase(identity.server)}/star/cancel?emailId=$mailId"
        if (starred) request(identity, url, "POST", JSONObject().put("emailId", mailId))
        else request(identity, url, "DELETE")
    }
    fun delete(identity: Identity, mailId: Long) {
        request(identity, "${apiBase(identity.server)}/email/delete?emailIds=$mailId", "DELETE")
    }
    fun markRead(identity: Identity, ids: List<Long>) {
        request(identity, "${apiBase(identity.server)}/email/read", "PUT",
            JSONObject().put("emailIds", JSONArray(ids)))
    }
    fun send(
        identity: Identity, accountId: Long, to: String, cc: String, bcc: String,
        subject: String, text: String, attachments: List<MailAttachment>,
        sendType: String = "", emailId: Long = 0
    ) {
        fun addresses(value: String) = JSONArray(value.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() })
        val body = JSONObject()
            .put("accountId", accountId)
            .put("name", "")
            .put("sendType", sendType)
            .put("emailId", emailId)
            .put("receiveEmail", addresses(to))
            .put("ccEmail", addresses(cc))
            .put("bccEmail", addresses(bcc))
            .put("subject", subject)
            .put("text", text)
            .put("content", "<div>${text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")}</div>")
            .put("attachments", JSONArray().apply {
                attachments.forEach { item ->
                    put(JSONObject().put("filename", item.filename).put("type", item.mimeType).put("content", item.base64))
                }
            })
        request(identity, "${apiBase(identity.server)}/email/send", "POST", body)
    }
    private inline fun <T> JSONArray.toItems(mapper: (JSONObject) -> T): List<T> =
        (0 until length()).mapNotNull { i -> runCatching { mapper(getJSONObject(i)) }.getOrNull() }
}

private const val MAIL_CHANNEL_ID = "cloud_mail_new_mail"

fun scheduleMailSync(context: Context) {
    val request = PeriodicWorkRequestBuilder<MailSyncWorker>(15, TimeUnit.MINUTES)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
    WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        "cloud-mail-periodic-sync", ExistingPeriodicWorkPolicy.UPDATE, request
    )
}

class MailSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val store = SecureStore(applicationContext)
            val api = CloudMailApi()
            ensureMailNotificationChannel(applicationContext)
            store.identities().forEach { identity ->
                api.accounts(identity).forEach { account ->
                    val page = api.emailPage(identity, account.id, false, "", 0, 0)
                    store.cacheMailPage(identity, account.id, 0, page)
                    val previous = store.lastNotifiedId(identity, account.id)
                    val newest = page.items.maxOfOrNull { it.id } ?: previous
                    if (previous < 0L) {
                        store.setLastNotifiedId(identity, account.id, newest)
                    } else {
                        page.items.filter { it.unread && it.id > previous }
                            .sortedByDescending { it.id }.forEach { mail ->
                                val launchIntent = applicationContext.packageManager
                                    .getLaunchIntentForPackage(applicationContext.packageName)
                                val pending = launchIntent?.let {
                                    PendingIntent.getActivity(applicationContext, mail.id.toInt(), it,
                                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                                }
                                val notification = NotificationCompat.Builder(applicationContext, MAIL_CHANNEL_ID)
                                    .setSmallIcon(android.R.drawable.sym_action_email)
                                    .setContentTitle(mail.subject.ifBlank { "新邮件" })
                                    .setContentText("${mail.from} · ${account.email}")
                                    .setStyle(NotificationCompat.BigTextStyle().bigText("${mail.from} · ${account.email}"))
                                    .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_DEFAULT)
                                    .apply { if (pending != null) setContentIntent(pending) }.build()
                                runCatching { NotificationManagerCompat.from(applicationContext).notify(
                                    (identity.key + account.id + mail.id).hashCode(), notification
                                ) }
                            }
                        store.setLastNotifiedId(identity, account.id, maxOf(previous, newest))
                    }
                }
            }
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.success()
        }
    }
}

private fun ensureMailNotificationChannel(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(
            MAIL_CHANNEL_ID, "新邮件通知", NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = "检查 Cloud Mail 邮箱中的新邮件" })
    }
}

class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val store = SecureStore(this)
        scheduleMailSync(this)
        setContent { CloudMailApp(store, CloudMailApi()) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudMailApp(store: SecureStore, api: CloudMailApi) {
    val scope = rememberCoroutineScope()
    val taskJobs = remember { mutableListOf<Job>() }
    var taskSequence by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    var identities by remember { mutableStateOf(store.identities()) }
    var active by remember { mutableStateOf(identities.firstOrNull { it.key == store.active() } ?: identities.firstOrNull()) }
    var accounts by remember { mutableStateOf(emptyList<MailAccount>()) }
    var selectedAccount by remember { mutableStateOf<MailAccount?>(null) }
    var allInbox by remember { mutableStateOf(false) }
    var mails by remember { mutableStateOf(emptyList<MailItem>()) }
    var selectedMail by remember { mutableStateOf<MailItem?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var showLogin by remember { mutableStateOf(active == null) }
    var showCompose by remember { mutableStateOf(false) }
    var showIdentities by remember { mutableStateOf(false) }
    var showPermanentDeleteConfirm by remember { mutableStateOf(false) }
    var searchText by remember { mutableStateOf("") }
    var folder by remember { mutableIntStateOf(0) } // 0 收件箱，1 已发送，2 星标，3 本地草稿
    var totalMails by remember { mutableIntStateOf(0) }
    var hasMore by remember { mutableStateOf(false) }
    var composeTo by remember { mutableStateOf("") }
    var composeSubject by remember { mutableStateOf("") }
    var composeBody by remember { mutableStateOf("") }
    var composeSendType by remember { mutableStateOf("") }
    var composeEmailId by remember { mutableLongStateOf(0L) }
    var composeCc by remember { mutableStateOf("") }
    var composeBcc by remember { mutableStateOf("") }
    var editingDraftId by remember { mutableStateOf<String?>(null) }
    var composeAttachments by remember { mutableStateOf(emptyList<MailAttachment>()) }
    var drafts by remember { mutableStateOf(emptyList<MailDraft>()) }

    fun runTask(block: suspend () -> Unit) {
        // 同一界面只保留最新操作，避免较早的搜索/刷新结果覆盖较新的结果。
        taskJobs.toList().forEach { it.cancel() }
        taskJobs.clear()
        val sequence = ++taskSequence
        val job = scope.launch {
            loading = true; error = ""
            try {
                block()
            } catch (e: Exception) {
                if (sequence == taskSequence) error = e.message ?: "操作失败"
            } finally {
                if (sequence == taskSequence) loading = false
            }
        }
        taskJobs.removeAll { !it.isActive }
        taskJobs.add(job)
    }
    fun refreshMails(
        folderOverride: Int = folder,
        accountOverride: MailAccount? = selectedAccount,
        allInboxOverride: Boolean = allInbox,
        searchOverride: String = searchText
    ) {
        val id = active ?: return
        if (folderOverride == 3) {
            drafts = store.drafts(id.key)
            totalMails = drafts.size
            hasMore = false
            return
        }
        val account = accountOverride ?: return
        runTask {
            val page = withContext(Dispatchers.IO) {
                try {
                    val fetched = when (folderOverride) {
                        2 -> api.starPage(id, 0)
                        4 -> api.trashPage(id, 0)
                        else -> api.emailPage(
                            id, account.id, folderOverride == 0 && allInboxOverride,
                            searchOverride, if (folderOverride == 1) 1 else 0, 0
                        )
                    }
                    if (searchOverride.isBlank() && folderOverride in 0..1) store.cacheMailPage(id, account.id, folderOverride, fetched)
                    fetched
                } catch (failure: Exception) {
                    if (searchOverride.isBlank() && folderOverride in 0..1) {
                        store.cachedMailPage(id, account.id, folderOverride) ?: throw failure
                    } else throw failure
                }
            }
            mails = page.items
            totalMails = page.total
            hasMore = if (folderOverride == 2 || folderOverride == 4) page.items.size == 30
                else mails.size < totalMails && mails.isNotEmpty()
        }
    }

    fun loadMoreMails() {
        val id = active ?: return
        val account = selectedAccount ?: return
        if (!hasMore || loading || mails.isEmpty()) return
        val cursor = mails.last().id
        runTask {
            val page = withContext(Dispatchers.IO) {
                when (folder) {
                    2 -> api.starPage(id, cursor)
                    4 -> api.trashPage(id, cursor)
                    else -> api.emailPage(id, account.id, folder == 0 && allInbox, searchText, if (folder == 1) 1 else 0, cursor)
                }
            }
            val existing = mails.map { it.id }.toSet()
            mails = mails + page.items.filterNot { it.id in existing }
            totalMails = page.total
            hasMore = if (folder == 2 || folder == 4) page.items.size == 30 else mails.size < totalMails && page.items.isNotEmpty()
        }
    }

    fun selectFolder(next: Int) {
        folder = next
        allInbox = false
        if (next == 3) {
            drafts = active?.let { store.drafts(it.key) }.orEmpty()
            mails = emptyList()
            totalMails = drafts.size
            hasMore = false
        } else refreshMails(folderOverride = next, allInboxOverride = false)
    }

    fun saveCurrentDraft(to: String, cc: String, bcc: String, subject: String, body: String, attachments: List<MailAttachment>) {
        val identity = active ?: return
        val account = selectedAccount ?: return
        val draftId = editingDraftId ?: UUID.randomUUID().toString()
        if (to.isBlank() && cc.isBlank() && bcc.isBlank() && subject.isBlank() && body.isBlank() && attachments.isEmpty()) {
            if (editingDraftId != null) store.removeDraft(draftId)
        } else {
            store.saveDraft(MailDraft(
                id = draftId, identityKey = identity.key, accountId = account.id,
                to = to, cc = cc, bcc = bcc, subject = subject, body = body,
                sendType = composeSendType, emailId = composeEmailId, attachments = attachments
            ))
        }
        drafts = store.drafts(identity.key)
        editingDraftId = null
    }

    LaunchedEffect(active?.key) {
        // 身份切换时取消旧身份尚未完成的请求，避免旧结果覆盖新身份界面。
        taskSequence++
        taskJobs.toList().forEach { it.cancel() }
        taskJobs.clear()
        loading = false
        val identity = active
        if (identity != null) {
            store.setActive(identity.key)
            accounts = emptyList(); selectedAccount = null; mails = emptyList(); selectedMail = null; allInbox = false; searchText = ""; folder = 0; totalMails = 0; hasMore = false
            drafts = store.drafts(identity.key)
            editingDraftId = null
            showCompose = false
            runTask {
                val list = withContext(Dispatchers.IO) { api.accounts(identity) }
                accounts = list
                selectedAccount = list.firstOrNull()
                if (selectedAccount != null) {
                    val page = withContext(Dispatchers.IO) {
                        try {
                            api.emailPage(identity, selectedAccount!!.id, false, searchText, 0, 0).also {
                                store.cacheMailPage(identity, selectedAccount!!.id, 0, it)
                            }
                        } catch (failure: Exception) {
                            store.cachedMailPage(identity, selectedAccount!!.id, 0) ?: throw failure
                        }
                    }
                    mails = page.items
                    totalMails = page.total
                    hasMore = mails.size < totalMails && mails.isNotEmpty()
                } else {
                    mails = emptyList()
                    totalMails = 0
                    hasMore = false
                }
            }
        }
    }

    var accountMenuExpanded by remember { mutableStateOf(false) }

    MaterialTheme(colorScheme = lightColorScheme(
        primary = androidx.compose.ui.graphics.Color(0xFF6750A4),
        onPrimary = androidx.compose.ui.graphics.Color.White,
        secondary = androidx.compose.ui.graphics.Color(0xFF625B71),
        background = androidx.compose.ui.graphics.Color(0xFFF8F7FB),
        surface = androidx.compose.ui.graphics.Color(0xFFFFFBFF),
        surfaceVariant = androidx.compose.ui.graphics.Color(0xFFECE6F0)
    )) {
        val folderTitle = when (folder) {
            1 -> "已发送"
            2 -> "星标邮件"
            3 -> "草稿"
            4 -> "垃圾箱"
            else -> "收件箱"
        }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(if (selectedMail == null) folderTitle else "邮件详情", fontWeight = FontWeight.Bold)
                            Text(active?.email ?: "添加登录身份", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    },
                    navigationIcon = {
                        if (selectedMail != null) IconButton(onClick = { selectedMail = null }) {
                            Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                        }
                    },
                    actions = {
                        if (selectedMail == null && active != null) {
                            Box {
                                TextButton(onClick = { accountMenuExpanded = true }) {
                                    Text("切换邮箱  ▾", fontWeight = FontWeight.SemiBold)
                                }
                                DropdownMenu(expanded = accountMenuExpanded, onDismissRequest = { accountMenuExpanded = false }) {
                                    DropdownMenuItem(
                                        text = { Text("全部收件箱") },
                                        onClick = {
                                            accountMenuExpanded = false
                                            allInbox = true
                                            folder = 0
                                            refreshMails(folderOverride = 0, allInboxOverride = true)
                                        }
                                    )
                                    accounts.forEach { account ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(account.email, fontWeight = if (selectedAccount?.id == account.id && !allInbox) FontWeight.Bold else FontWeight.Normal)
                                                    if (account.name.isNotBlank()) Text(account.name, style = MaterialTheme.typography.labelSmall)
                                                }
                                            },
                                            onClick = {
                                                accountMenuExpanded = false
                                                selectedAccount = account
                                                allInbox = false
                                                folder = 0
                                                refreshMails(folderOverride = 0, accountOverride = account, allInboxOverride = false)
                                            }
                                        )
                                    }
                                    HorizontalDivider()
                                    DropdownMenuItem(text = { Text("管理登录身份 / 添加服务器") }, onClick = {
                                        accountMenuExpanded = false
                                        showIdentities = true
                                    })
                                }
                            }
                        }
                        if (selectedMail == null) {
                            IconButton(onClick = { refreshMails() }, enabled = !loading) {
                                Icon(Icons.Default.Refresh, contentDescription = "刷新")
                            }
                            IconButton(onClick = { showIdentities = true }) {
                                Icon(Icons.Default.Add, contentDescription = "添加登录身份")
                            }
                        } else if (folder == 4) {
                            TextButton(onClick = {
                                val identity = active!!; val mail = selectedMail!!
                                runTask {
                                    withContext(Dispatchers.IO) { api.restore(identity, listOf(mail.id)) }
                                    selectedMail = null
                                    mails = mails.filterNot { it.id == mail.id }
                                    totalMails = (totalMails - 1).coerceAtLeast(0)
                                }
                            }) { Text("恢复") }
                            TextButton(onClick = { showPermanentDeleteConfirm = true }) { Text("彻底删除") }
                        } else {
                            TextButton(onClick = {
                                val identity = active!!; val mail = selectedMail!!
                                runTask {
                                    withContext(Dispatchers.IO) { api.delete(identity, mail.id) }
                                    selectedMail = null
                                    mails = mails.filterNot { it.id == mail.id }
                                    totalMails = (totalMails - 1).coerceAtLeast(0)
                                }
                            }) { Text("删除") }
                            IconButton(onClick = {
                                val identity = active!!
                                val mail = selectedMail!!
                                runTask {
                                    val detail = withContext(Dispatchers.IO) {
                                        when (folder) {
                                            2 -> api.starDetail(identity, mail.id)
                                            4 -> api.trashDetail(identity, mail.id)
                                            else -> api.detail(identity, mail.accountId, mail.id, if (folder == 1) 1 else 0)
                                        }
                                    }
                                    val atts = withContext(Dispatchers.IO) { api.attachments(identity, mail.id) }
                                    selectedMail = detail.copy(attachments = atts)
                                }
                            }) { Icon(Icons.Default.Refresh, contentDescription = "重新加载") }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
                )
            },
            bottomBar = {
                if (active != null && !showLogin && !showIdentities && selectedMail == null) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        val navItems = listOf(0 to "收件箱", 1 to "已发送", 2 to "星标", 3 to "草稿", 4 to "垃圾箱")
                        navItems.forEach { (destination, label) ->
                            NavigationBarItem(
                                selected = folder == destination,
                                onClick = { selectFolder(destination) },
                                icon = { Text(when (destination) { 0 -> "✉"; 1 -> "↗"; 2 -> "★"; 3 -> "▤"; else -> "▣" }, style = MaterialTheme.typography.titleMedium) },
                                label = { Text(if (destination == 3 && drafts.isNotEmpty()) "$label ${drafts.size}" else label, maxLines = 1) }
                            )
                        }
                    }
                }
            },
            floatingActionButton = {
                if (active != null && selectedMail == null && selectedAccount != null && !showLogin && !showIdentities) {
                    ExtendedFloatingActionButton(
                        onClick = {
                            composeTo = ""; composeCc = ""; composeBcc = ""; composeSubject = ""; composeBody = ""
                            composeSendType = ""; composeEmailId = 0L; composeAttachments = emptyList(); editingDraftId = null
                            showCompose = true
                        },
                        icon = { Icon(Icons.Default.Send, contentDescription = null) },
                        text = { Text("写邮件") }
                    )
                }
            }
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (error.isNotBlank()) {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                        Text(error, color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.padding(12.dp))
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (showLogin || active == null) {
                    LoginScreen(loading, onLogin = { server, email, password ->
                        runTask {
                            val token = withContext(Dispatchers.IO) { api.login(server, email, password) }
                            val normalized = server.trim().trimEnd('/')
                            val identity = Identity(normalized, email.trim(), token)
                            store.saveIdentity(identity)
                            identities = store.identities()
                            active = identity
                            showLogin = false
                        }
                    })
                } else if (showIdentities) {
                    IdentityScreen(identities, active, onSelect = {
                        active = it; showIdentities = false
                    }, onAdd = { showIdentities = false; showLogin = true }, onRemove = {
                        val removingActive = it.key == active?.key
                        store.remove(it)
                        identities = store.identities()
                        if (removingActive) active = identities.firstOrNull()
                        if (active == null) showLogin = true
                    }, onBack = { showIdentities = false })
                } else if (selectedMail != null) {
                    MailDetail(
                        selectedMail!!,
                        allowReply = folder == 0,
                        onReply = { mail ->
                            accounts.firstOrNull { it.id == mail.accountId }?.let { selectedAccount = it }
                            composeTo = mail.from
                            composeSubject = if (mail.subject.startsWith("Re:", true) || mail.subject.startsWith("Re：")) mail.subject else "Re: ${mail.subject}"
                            composeBody = ""
                            composeAttachments = emptyList()
                            composeSendType = "reply"
                            composeEmailId = mail.id
                            showCompose = true
                        },
                        onForward = { mail ->
                            accounts.firstOrNull { it.id == mail.accountId }?.let { selectedAccount = it }
                            composeTo = ""
                            composeSubject = if (mail.subject.startsWith("Fwd:", true) || mail.subject.startsWith("转发:")) mail.subject else "Fwd: ${mail.subject}"
                            val plain = mail.content.replace(Regex("<[^>]+>"), " ")
                                .replace("&nbsp;", " ").replace("&amp;", "&")
                                .replace("&lt;", "<").replace("&gt;", ">")
                                .replace(Regex("\\s+"), " ").trim()
                            composeAttachments = emptyList()
                            composeBody = "\n\n---------- Forwarded message ----------\nFrom: ${mail.from}\nSubject: ${mail.subject}\n\n${plain.ifBlank { mail.preview }}"
                            composeSendType = "forward"
                            composeEmailId = 0L
                            showCompose = true
                        },
                        onDownload = { attachment -> downloadAttachment(context, active!!, attachment) }
                    )
                } else {
                    if (accounts.isNotEmpty() && folder == 0) {
                        Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large, tonalElevation = 1.dp) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(if (allInbox) "全部收件箱" else selectedAccount?.email ?: "选择邮箱", fontWeight = FontWeight.SemiBold)
                                    Text(if (allInbox) "汇总当前登录身份下的邮箱" else selectedAccount?.name?.ifBlank { "当前邮箱" } ?: "当前邮箱",
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { accountMenuExpanded = true }) { Text("切换") }
                            }
                        }
                    }
                    if (folder != 3 && folder != 4) {
                        OutlinedTextField(
                            value = searchText,
                            onValueChange = { searchText = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = MaterialTheme.shapes.extraLarge,
                            placeholder = { Text("搜索邮件主题") },
                            trailingIcon = {
                                TextButton(onClick = { refreshMails() }, enabled = !loading) { Text("搜索") }
                            }
                        )
                    } else {
                        Text(if (folder == 3) "保存在本机加密空间的草稿" else "已删除的邮件", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 4.dp))
                    }
                    if (folder == 3) {
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 88.dp)) {
                            items(drafts, key = { it.id }) { draft ->
                                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp), shape = MaterialTheme.shapes.large) {
                                    ListItem(
                                        headlineContent = { Text(draft.subject.ifBlank { "（无主题草稿）" }, fontWeight = FontWeight.SemiBold) },
                                        supportingContent = { Text("${draft.to.ifBlank { "未填写收件人" }}\n${draft.body.take(90)}", maxLines = 2) },
                                        trailingContent = {
                                            TextButton(onClick = { store.removeDraft(draft.id); drafts = store.drafts(active!!.key) }) { Text("删除") }
                                        },
                                        modifier = Modifier.clickable {
                                            accounts.firstOrNull { it.id == draft.accountId }?.let { selectedAccount = it }
                                            composeTo = draft.to; composeCc = draft.cc; composeBcc = draft.bcc
                                            composeSubject = draft.subject; composeBody = draft.body; composeAttachments = draft.attachments
                                            composeSendType = draft.sendType; composeEmailId = draft.emailId
                                            editingDraftId = draft.id; showCompose = true
                                        }
                                    )
                                }
                            }
                        }
                    } else {
                        if (mails.isEmpty() && !loading) {
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("✉", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.outline)
                                    Text("这里暂时没有邮件", style = MaterialTheme.typography.titleMedium)
                                    Text("下拉刷新或尝试搜索其他内容", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 88.dp)) {
                            items(mails, key = { it.accountId.toString() + ":" + it.id.toString() }) { mail ->
                                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp), shape = MaterialTheme.shapes.large,
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                                    ListItem(
                                        leadingContent = {
                                            Surface(shape = androidx.compose.foundation.shape.CircleShape,
                                                color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.size(44.dp)) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text(mail.from.trim().firstOrNull()?.uppercase() ?: "?", fontWeight = FontWeight.Bold,
                                                        color = MaterialTheme.colorScheme.onSecondaryContainer)
                                                }
                                            }
                                        },
                                        headlineContent = {
                                            Text(mail.from.ifBlank { "未知发件人" }, maxLines = 1,
                                                fontWeight = if (mail.unread) FontWeight.Bold else FontWeight.Medium)
                                        },
                                        supportingContent = {
                                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                Text(mail.subject.ifBlank { "(无主题)" }, maxLines = 1,
                                                    fontWeight = if (mail.unread) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = MaterialTheme.colorScheme.onSurface)
                                                Text(mail.preview.ifBlank { "（无摘要）" }, maxLines = 2,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        },
                                        trailingContent = {
                                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text(mail.date.take(10), style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                TextButton(onClick = {
                                                    val identity = active!!
                                                    runTask {
                                                        withContext(Dispatchers.IO) { api.setStar(identity, mail.id, !mail.isStar) }
                                                        mails = mails.map { if (it.id == mail.id) it.copy(isStar = !mail.isStar) else it }
                                                    }
                                                }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                                                    Text(if (mail.isStar) "★" else "☆", color = if (mail.isStar) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                                                }
                                            }
                                        },
                                        modifier = Modifier.clickable {
                                            selectedMail = mail
                                            val identity = active!!
                                            val accountId = mail.accountId
                                            runTask {
                                                val detail = withContext(Dispatchers.IO) {
                                                    when (folder) {
                                                        2 -> api.starDetail(identity, mail.id)
                                                        4 -> api.trashDetail(identity, mail.id)
                                                        else -> api.detail(identity, accountId, mail.id, if (folder == 1) 1 else 0)
                                                    }
                                                }
                                                val atts = withContext(Dispatchers.IO) { api.attachments(identity, mail.id) }
                                                selectedMail = detail.copy(attachments = atts)
                                                if (mail.unread) {
                                                    withContext(Dispatchers.IO) { api.markRead(identity, listOf(mail.id)) }
                                                    mails = mails.map { if (it.id == mail.id) it.copy(unread = false) else it }
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    if (hasMore) {
                        TextButton(onClick = { loadMoreMails() }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                            Text(if (loading) "正在加载…" else "加载更多（${mails.size}/$totalMails）")
                        }
                    }
                }
            }
        }
    }

    if (showPermanentDeleteConfirm && selectedMail != null && active != null) {
        AlertDialog(
            onDismissRequest = { showPermanentDeleteConfirm = false },
            title = { Text("永久删除邮件？") },
            text = { Text("此操作会永久删除这封邮件及其附件，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    val identity = active!!
                    val mail = selectedMail!!
                    showPermanentDeleteConfirm = false
                    runTask {
                        withContext(Dispatchers.IO) { api.permanentlyDelete(identity, listOf(mail.id)) }
                        selectedMail = null
                        mails = mails.filterNot { it.id == mail.id }
                        totalMails = (totalMails - 1).coerceAtLeast(0)
                    }
                }) { Text("永久删除") }
            },
            dismissButton = { TextButton(onClick = { showPermanentDeleteConfirm = false }) { Text("取消") } }
        )
    }

    if (showCompose && active != null && selectedAccount != null) {
        ComposeDialog(
            initialTo = composeTo,
            initialCc = composeCc,
            initialBcc = composeBcc,
            initialSubject = composeSubject,
            initialBody = composeBody,
            initialAttachments = composeAttachments,
            sending = loading,
            onDismiss = { to, cc, bcc, subject, body, attachments ->
                saveCurrentDraft(to, cc, bcc, subject, body, attachments)
                composeAttachments = emptyList()
                showCompose = false
            },
            onSend = { to, cc, bcc, subject, body, attachments ->
                val identity = active!!; val account = selectedAccount!!
                runTask {
                    withContext(Dispatchers.IO) {
                        api.send(identity, account.id, to, cc, bcc, subject, body, attachments, composeSendType, composeEmailId)
                    }
                    showCompose = false
                    editingDraftId?.let { store.removeDraft(it) }
                    editingDraftId = null
                    drafts = store.drafts(identity.key)
                    composeSendType = ""; composeEmailId = 0L; composeAttachments = emptyList()
                    folder = 0; allInbox = false
                    val page = withContext(Dispatchers.IO) {
                        api.emailPage(identity, account.id, false, searchText, 0, 0)
                    }
                    mails = page.items
                    totalMails = page.total
                    hasMore = mails.size < totalMails && mails.isNotEmpty()
                }
            }
        )
    }
}

@Composable
fun LoginScreen(loading: Boolean, onLogin: (String, String, String) -> Unit) {
    var server by remember { mutableStateOf("https://") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(top = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("添加 Cloud Mail 登录身份", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(server, { server = it }, label = { Text("服务器地址（例如 https://mail.example.com）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(email, { email = it }, label = { Text("登录邮箱") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
        OutlinedTextField(password, { password = it }, label = { Text("登录密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        Button(onClick = { onLogin(server, email, password) }, enabled = !loading && server.startsWith("https://", ignoreCase = true) && email.contains("@") && password.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text("登录并添加身份")
        }
        Text("每个服务器与登录身份独立保存，可在应用内切换。", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun IdentityScreen(items: List<Identity>, active: Identity?, onSelect: (Identity) -> Unit, onAdd: () -> Unit, onRemove: (Identity) -> Unit, onBack: () -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "返回") }
            Text("登录身份", style = MaterialTheme.typography.titleLarge)
        }
        LazyColumn {
            items(items, key = { it.key }) { identity ->
                ListItem(
                    headlineContent = { Text(identity.email) },
                    supportingContent = { Text(identity.server) },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (identity.key == active?.key) Text("当前", color = MaterialTheme.colorScheme.primary)
                            TextButton(onClick = { onRemove(identity) }) { Text("移除") }
                        }
                    },
                    modifier = Modifier.clickable { onSelect(identity) }
                )
                HorizontalDivider()
            }
        }
        Button(onClick = onAdd, modifier = Modifier.fillMaxWidth()) { Text("添加另一个登录身份") }
    }
}

fun downloadAttachment(context: Context, identity: Identity, attachment: MailAttachmentInfo) {
    val server = identity.server.trimEnd('/').removeSuffix("/api")
    val safeName = attachment.filename.substringAfterLast('/').substringAfterLast('\\').ifBlank { "attachment" }
    val url = "$server/oss/${attachment.key}"
    val request = DownloadManager.Request(Uri.parse(url))
        .setTitle(safeName)
        .setDescription("正在下载邮件附件")
        .setMimeType(attachment.mimeType.ifBlank { "application/octet-stream" })
        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        .setDestinationInExternalFilesDir(context, android.os.Environment.DIRECTORY_DOWNLOADS, safeName)
    val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    manager.enqueue(request)
}

@Composable
fun SafeHtmlMailBody(html: String, fallback: String) {
    if (html.isBlank()) {
        Text(fallback.ifBlank { "（无正文）" })
    } else {
        // 邮件 HTML 是不可信输入：先用 Jsoup 白名单清理，再交给禁网 WebView 展示。
        val safeHtml = remember(html) {
            val safelist = Safelist.relaxed()
                .removeTags(
                    "img", "iframe", "frame", "frameset", "object", "embed",
                    "form", "input", "button", "video", "audio", "source",
                    "style", "link", "meta", "base"
                )
                .removeAttributes(":all", "style", "srcset")
            Jsoup.clean(html, safelist)
        }
        AndroidView(
            modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 520.dp),
            factory = { context ->
                WebView(context).apply {
                    settings.javaScriptEnabled = false
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.domStorageEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.loadsImagesAutomatically = false
                    settings.blockNetworkImage = true
                    settings.blockNetworkLoads = true
                    settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.setSupportMultipleWindows(false)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val uri = request?.url ?: return true
                            if (uri.scheme == "https" || uri.scheme == "http" || uri.scheme == "mailto") {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                            }
                            return true
                        }

                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): android.webkit.WebResourceResponse? {
                            // 拦截所有子资源请求，避免 HTML/CSS/iframe 触发网络访问。
                            return android.webkit.WebResourceResponse(
                                "text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0))
                            )
                        }
                    }
                    loadDataWithBaseURL("https://cloud-mail.invalid/", safeHtml, "text/html", "UTF-8", null)
                }
            },
            update = { view ->
                view.loadDataWithBaseURL("https://cloud-mail.invalid/", safeHtml, "text/html", "UTF-8", null)
            }
        )
        Text("邮件 HTML 已进行白名单清理；远程图片和外部资源默认禁止，链接在外部应用打开。", style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun MailDetail(
    mail: MailItem,
    allowReply: Boolean,
    onReply: (MailItem) -> Unit,
    onForward: (MailItem) -> Unit,
    onDownload: (MailAttachmentInfo) -> Unit
) {
    Column(
        Modifier.fillMaxSize().padding(top = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(mail.subject.ifBlank { "(无主题)" }, style = MaterialTheme.typography.headlineSmall)
        Text("发件人：${mail.from}", style = MaterialTheme.typography.bodySmall)
        Text("时间：${mail.date}", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (allowReply) OutlinedButton(onClick = { onReply(mail) }) { Text("回复") }
            OutlinedButton(onClick = { onForward(mail) }) { Text("转发") }
        }
        HorizontalDivider()
        SafeHtmlMailBody(
            mail.content,
            mail.preview.ifBlank { "（无正文）" }
        )
        if (mail.attachments.isNotEmpty()) {
            HorizontalDivider()
            Text("附件（${mail.attachments.size}）", style = MaterialTheme.typography.titleMedium)
            mail.attachments.forEach { attachment ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(attachment.filename, maxLines = 1)
                        Text("${attachment.size / 1024} KB", style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(onClick = { onDownload(attachment) }) { Text("下载") }
                }
            }
        }
    }
}

@Composable
fun ComposeDialog(
    initialTo: String = "",
    initialCc: String = "",
    initialBcc: String = "",
    initialSubject: String = "",
    initialBody: String = "",
    initialAttachments: List<MailAttachment> = emptyList(),
    sending: Boolean = false,
    onDismiss: (String, String, String, String, String, List<MailAttachment>) -> Unit,
    onSend: (String, String, String, String, String, List<MailAttachment>) -> Unit
) {
    val context = LocalContext.current
    var to by remember { mutableStateOf(initialTo) }
    var cc by remember { mutableStateOf(initialCc) }
    var bcc by remember { mutableStateOf(initialBcc) }
    var subject by remember { mutableStateOf(initialSubject) }
    var body by remember { mutableStateOf(initialBody) }
    var attachments by remember { mutableStateOf(initialAttachments) }
    var attachmentError by remember { mutableStateOf("") }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        val loaded = mutableListOf<MailAttachment>()
        var totalBytes = attachments.sumOf { item ->
            runCatching { Base64.decode(item.base64, Base64.NO_WRAP).size.toLong() }.getOrDefault(0L)
        }
        for (uri in uris) {
            if (attachments.size + loaded.size >= 10) {
                attachmentError = "每封邮件最多添加 10 个附件"
                break
            }
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var count = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        count += read
                        if (count > 10 * 1024 * 1024) {
                            throw IllegalStateException("单个附件不得超过 10 MB，附件总量不得超过 20 MB")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                } ?: throw IllegalStateException("无法读取附件")
                totalBytes += bytes.size
                if (totalBytes > 20 * 1024 * 1024) {
                    throw IllegalStateException("单个附件不得超过 10 MB，附件总量不得超过 20 MB")
                }
                val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: "attachment"
                val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
                loaded += MailAttachment(name, mime, Base64.encodeToString(bytes, Base64.NO_WRAP))
            }.onFailure { attachmentError = it.message ?: "附件读取失败" }
        }
        if (loaded.isNotEmpty()) attachments = attachments + loaded
    }
    AlertDialog(onDismissRequest = { onDismiss(to, cc, bcc, subject, body, attachments) }, title = { Text("写邮件") },
        text = {
            Column(Modifier.heightIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(to, { to = it }, label = { Text("收件人（多个地址用逗号分隔）") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(cc, { cc = it }, label = { Text("抄送") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(bcc, { bcc = it }, label = { Text("密送") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(subject, { subject = it }, label = { Text("主题") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(body, { body = it }, label = { Text("正文") }, minLines = 4, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !sending) { Text("添加附件") }
                    Text("${attachments.size} 个附件", style = MaterialTheme.typography.bodySmall)
                }
                attachments.forEachIndexed { index, item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item.filename, modifier = Modifier.weight(1f), maxLines = 1, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { attachments = attachments.filterIndexed { i, _ -> i != index } }) { Text("移除") }
                    }
                }
                Text("草稿及附件保存在本机加密存储中。", style = MaterialTheme.typography.labelSmall)
                if (attachmentError.isNotBlank()) Text(attachmentError, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = { onSend(to, cc, bcc, subject, body, attachments) }, enabled = to.isNotBlank() && !sending) { Text(if (sending) "正在发送…" else "发送") } },
        dismissButton = { TextButton(onClick = { onDismiss(to, cc, bcc, subject, body, attachments) }, enabled = !sending) { Text("保存草稿") } }
    )
}
