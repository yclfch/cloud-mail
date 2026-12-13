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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import java.util.UUID
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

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
    val preview: String, val date: String, val unread: Boolean, val content: String = "",
    val isStar: Boolean = false, val attachments: List<MailAttachmentInfo> = emptyList(),
    val senderName: String = "", val toEmail: String = "", val cc: String = "", val bcc: String = ""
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
        val entered = server.trim().removeSurrounding("\"").removeSurrounding("'").replace(Regex("\\s+"), "")
        val clean = (if (entered.startsWith("https://", true) || entered.startsWith("http://", true)) entered else "https://$entered").trimEnd('/')
        val parsed = okhttp3.HttpUrl.parse(clean)
            ?: throw IllegalArgumentException("服务器地址格式不正确，请填写域名，例如 https://mail.example.com")
        require(parsed.isHttps) { "服务器必须使用 HTTPS，以保护登录密码和身份令牌" }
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
        val call = client.newCall(builder.build())
        try {
            call.execute().use { response ->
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
        } catch (e: java.net.UnknownHostException) {
            val host = android.net.Uri.parse(url).host ?: "服务器域名"
            throw IllegalStateException("无法解析服务器域名：$host。请检查服务器地址是否正确，以及该域名的 DNS A/AAAA 记录是否正常。", e)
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
        o.optString("content"), o.optInt("isStar") == 1,
        senderName = o.optString("name"),
        toEmail = o.optString("toEmail").ifBlank { o.optString("recipient") },
        cc = o.optString("cc"), bcc = o.optString("bcc")
    )

    fun emailPage(identity: Identity, accountId: Long, allReceive: Boolean, search: String, type: Int, beforeId: Long): MailPage {
        val searchPart = if (search.isBlank()) "" else "&text=${URLEncoder.encode(search, "UTF-8")}&searchType=subject"
        val q = "accountId=$accountId&allReceive=${if (allReceive) 1 else 0}&emailId=$beforeId&size=30&timeSort=0&type=$type&full=0$searchPart"
        val data = request(identity, "${apiBase(identity.server)}/email/list?$q")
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

    fun detail(identity: Identity, accountId: Long, mailId: Long, type: Int = 0): MailItem {
        val q = "accountId=$accountId&allReceive=0&emailId=${mailId + 1}&size=1&timeSort=0&type=$type&full=1"
        val data = request(identity, "${apiBase(identity.server)}/email/list?$q")
        val o = data.optJSONArray("list")?.optJSONObject(0) ?: throw IllegalStateException("邮件不存在")
        return MailItem(o.optLong("emailId"), o.optLong("accountId"), o.optString("sendEmail"),
            o.optString("subject"), o.optString("text"), o.optString("createTime"),
            o.optInt("unread") != 0, o.optString("content"), o.optInt("isStar") == 1,
            senderName = o.optString("name"),
            toEmail = o.optString("toEmail").ifBlank { o.optString("recipient") },
            cc = o.optString("cc"), bcc = o.optString("bcc"))
    }
    fun attachments(identity: Identity, mailId: Long): List<MailAttachmentInfo> {
        val data = request(identity, "${apiBase(identity.server)}/email/attList?emailId=$mailId")
        return (data.optJSONArray("list") ?: JSONArray()).toItems { o ->
            MailAttachmentInfo(o.optString("filename"), o.optString("mimeType"), o.optString("key"), o.optLong("size"))
        }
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
    var folder by remember { mutableIntStateOf(0) } // 0 收件箱，1 已发送，3 本地草稿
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
        // 同一界面只保留最新操作，避免较早的请求结果覆盖较新的结果。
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
                    val fetched = if (folderOverride == 4) api.trashPage(id, 0) else api.emailPage(
                        id, account.id, folderOverride == 0 && allInboxOverride,
                        "", if (folderOverride == 1) 1 else 0, 0
                    )
                    if (folderOverride in 0..1) store.cacheMailPage(id, account.id, folderOverride, fetched)
                    fetched
                } catch (failure: Exception) {
                    if (folderOverride in 0..1) store.cachedMailPage(id, account.id, folderOverride) ?: throw failure
                    else throw failure
                }
            }
            mails = page.items
            totalMails = page.total
            hasMore = if (folderOverride == 4) page.items.size == 30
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
                if (folder == 4) api.trashPage(id, cursor)
                else api.emailPage(id, account.id, folder == 0 && allInbox, "", if (folder == 1) 1 else 0, cursor)
            }
            val existing = mails.map { it.id }.toSet()
            mails = mails + page.items.filterNot { it.id in existing }
            totalMails = page.total
            hasMore = if (folder == 4) page.items.size == 30 else mails.size < totalMails && page.items.isNotEmpty()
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
            accounts = emptyList(); selectedAccount = null; mails = emptyList(); selectedMail = null; allInbox = false; "" = ""; folder = 0; totalMails = 0; hasMore = false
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
                            api.emailPage(identity, selectedAccount!!.id, false, "", 0, 0).also {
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

    MaterialTheme(colorScheme = lightColorScheme(
        primary = Color(0xFF315C9B), onPrimary = Color.White,
        secondary = Color(0xFF5277A8), background = Color(0xFFF4F6FA),
        surface = Color(0xFFFFFFFF), surfaceVariant = Color(0xFFE9EEF6)
    )) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Column {
                    Text(if (selectedMail != null) "邮件详情" else if (folder == 1) "已发送" else if (folder == 3) "草稿" else if (folder == 4) "垃圾箱" else "收件箱", fontWeight = FontWeight.Bold)
                    Text(active?.email ?: "添加登录身份", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                } },
                navigationIcon = {
                    if (selectedMail != null) IconButton(onClick = { selectedMail = null }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(onClick = { showIdentities = true }) { Text("身份切换") }
                    if (selectedMail != null && folder == 4) {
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
                    } else if (selectedMail != null) {
                        TextButton(onClick = {
                            val identity = active!!; val mail = selectedMail!!
                            runTask {
                                withContext(Dispatchers.IO) { api.delete(identity, mail.id) }
                                selectedMail = null
                                mails = mails.filterNot { it.id == mail.id }
                                totalMails = (totalMails - 1).coerceAtLeast(0)
                            }
                        }) { Text("删除") }
                    }
                    IconButton(onClick = {
                        if (selectedMail == null) {
                            refreshMails()
                        } else {
                            val identity = active!!
                            val mail = selectedMail!!
                            runTask {
                                val detail = withContext(Dispatchers.IO) {
                                    if (folder == 4) api.trashDetail(identity, mail.id)
                                    else api.detail(identity, mail.accountId, mail.id, if (folder == 1) 1 else 0)
                                }
                                val atts = withContext(Dispatchers.IO) { api.attachments(identity, mail.id) }
                                selectedMail = detail.copy(attachments = atts)
                            }
                        }
                    }) {
                        Icon(Icons.Default.Refresh, "刷新")
                    }
                }
            )
        }, bottomBar = {
            if (active != null && !showIdentities && selectedMail == null && !showLogin) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    listOf(0 to "收件箱", 1 to "已发送", 3 to "草稿", 4 to "垃圾箱").forEach { (target, label) ->
                        NavigationBarItem(
                            selected = folder == target,
                            onClick = { selectFolder(target) },
                            icon = { Text(when (target) { 0 -> "收"; 1 -> "发"; 2 -> "★"; 3 -> "稿"; else -> "删" }, fontWeight = FontWeight.Bold) },
                            label = { Text(label, maxLines = 1) }
                        )
                    }
                }
            }
        }, floatingActionButton = {
            if (active != null && selectedMail == null && selectedAccount != null) {
                FloatingActionButton(onClick = {
                    composeTo = ""; composeCc = ""; composeBcc = ""; composeSubject = ""; composeBody = ""
                    composeSendType = ""; composeEmailId = 0L; composeAttachments = emptyList(); editingDraftId = null
                    showCompose = true
                }) { Icon(Icons.Default.Send, "写邮件") }
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (showLogin || active == null) {
                    LoginScreen(loading, onLogin = { server, email, password ->
                        runTask {
                            val normalized = server.trim().trim('"', '\\'').trim().let {
                                if (it.startsWith("https://", true) || it.startsWith("http://", true)) it.trimEnd('/')
                                else "https://$it".trimEnd('/')
                            }
                            val token = withContext(Dispatchers.IO) { api.login(normalized, email, password) }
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
                        onDownload = { attachment ->
                            val identity = active!!
                            downloadAttachment(context, identity, attachment)
                        }
                    )
                } else {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = MaterialTheme.shapes.extraLarge,
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("当前登录身份", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(active?.email ?: "未登录", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            }
                            TextButton(onClick = { showIdentities = true }) { Text("切换身份  ▾") }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("邮箱", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (accounts.isEmpty()) Text("当前登录身份下没有邮箱账号", modifier = Modifier.padding(12.dp))
                    else Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp, bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = allInbox && folder == 0, onClick = {
                            folder = 0
                            allInbox = true
                            refreshMails(folderOverride = 0, allInboxOverride = true)
                        }, label = { Text("全部收件箱") })
                        accounts.forEach { account ->
                            FilterChip(selected = !allInbox && selectedAccount?.id == account.id,
                                onClick = {
                                    selectedAccount = account
                                    allInbox = false
                                    folder = 0
                                    refreshMails(folderOverride = 0, accountOverride = account, allInboxOverride = false)
                                }, label = { Text(account.email, maxLines = 1) })
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        when {
                            folder == 1 -> "已发送邮件"
                            folder == 3 -> "本地草稿（仅当前登录身份可见）"
                            folder == 4 -> "已删除邮件（服务器垃圾箱）"
                            allInbox -> "全部邮箱的收件邮件"
                            else -> (selectedAccount?.email ?: "")
                        },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    if (folder == 3) {
                        LazyColumn(Modifier.weight(1f)) {
                            items(drafts, key = { it.id }) { draft ->
                                Card(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp).clickable {
                                        accounts.firstOrNull { it.id == draft.accountId }?.let { selectedAccount = it }
                                        composeTo = draft.to; composeCc = draft.cc; composeBcc = draft.bcc
                                        composeSubject = draft.subject; composeBody = draft.body; composeAttachments = draft.attachments
                                        composeSendType = draft.sendType; composeEmailId = draft.emailId
                                        editingDraftId = draft.id; showCompose = true
                                    },
                                    shape = MaterialTheme.shapes.large,
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                ) {
                                    ListItem(
                                    headlineContent = { Text(draft.subject.ifBlank { "（无主题草稿）" }) },
                                    supportingContent = { Text("${draft.to.ifBlank { "未填写收件人" }}\n${draft.body.take(90)}", maxLines = 2) },
                                    trailingContent = {
                                        TextButton(onClick = {
                                            store.removeDraft(draft.id)
                                            drafts = store.drafts(active!!.key)
                                        }) { Text("删除") }
                                    },
                                    )
                                }
                            }
                        }
                    } else LazyColumn(Modifier.weight(1f)) {
                        items(mails, key = { it.id }) { mail ->
                            MailPreviewCard(
                                mail = mail,
                                modifier = Modifier.padding(vertical = 5.dp).clickable {
                                    selectedMail = mail
                                    val identity = active!!
                                    val accountId = mail.accountId
                                    runTask {
                                        val detail = withContext(Dispatchers.IO) {
                                            if (folder == 4) api.trashDetail(identity, mail.id)
                                            else api.detail(identity, accountId, mail.id, if (folder == 1) 1 else 0)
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
                        api.emailPage(identity, account.id, false, "", 0, 0)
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
private fun MailPreviewCard(mail: MailItem, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = if (mail.unread) Color(0xFFF0F5FD) else MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = if (mail.unread) 1.dp else 0.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
            Surface(
                modifier = Modifier.size(42.dp), shape = androidx.compose.foundation.shape.CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text((mail.senderName.ifBlank { mail.from.substringBefore("@") }).take(1).uppercase(),
                        color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(mail.senderName.ifBlank { mail.from }, modifier = Modifier.weight(1f), maxLines = 1,
                        style = MaterialTheme.typography.titleSmall, fontWeight = if (mail.unread) FontWeight.Bold else FontWeight.Medium)
                    Text(mail.date.take(10), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(mail.subject.ifBlank { "（无主题）" }, maxLines = 1,
                    style = MaterialTheme.typography.bodyMedium, fontWeight = if (mail.unread) FontWeight.Bold else FontWeight.Normal)
                Text(mail.preview.ifBlank { "（无邮件摘要）" }, maxLines = 2,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun LoginScreen(loading: Boolean, onLogin: (String, String, String) -> Unit) {
    var server by remember { mutableStateOf("https://") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
            color = Color(0xFFEAF1FB)
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), color = Color(0xFF315C9B), modifier = Modifier.size(46.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("✉", color = Color.White, style = MaterialTheme.typography.headlineSmall)
                        }
                    }
                    Text("CloudMail", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = Color(0xFF234675))
                }
                Text("连接你的 Cloud Mail 服务器", style = MaterialTheme.typography.bodySmall, color = Color(0xFF52657D))
            }
        }
        Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("添加登录身份", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(server, { server = it }, label = { Text("服务器地址") }, placeholder = { Text("https://mail.example.com") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(email, { email = it }, label = { Text("登录邮箱") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
                OutlinedTextField(password, { password = it }, label = { Text("登录密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Button(onClick = { onLogin(server, email, password) }, enabled = !loading && server.trim().removePrefix("https://").isNotBlank() && email.contains("@") && password.isNotEmpty(), modifier = Modifier.fillMaxWidth().height(50.dp)) {
                    if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("登录并添加身份")
                }
                Text("每个服务器与登录身份独立保存。添加后可在应用内切换，不同身份的数据相互隔离。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun IdentityScreen(items: List<Identity>, active: Identity?, onSelect: (Identity) -> Unit, onAdd: () -> Unit, onRemove: (Identity) -> Unit, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "返回") }
            Column(Modifier.weight(1f)) {
                Text("登录身份", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text("管理不同 Cloud Mail 服务器", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (items.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("尚未添加登录身份", style = MaterialTheme.typography.titleMedium)
                    Text("添加服务器登录信息后即可开始收发邮件。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(items, key = { it.key }) { identity ->
                val isActive = identity.key == active?.key
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onSelect(identity) },
                    colors = CardDefaults.cardColors(containerColor = if (isActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface),
                    border = if (isActive) androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)) else null
                ) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = androidx.compose.foundation.shape.CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(42.dp)) {
                            Box(contentAlignment = Alignment.Center) { Text(identity.email.take(1).uppercase(), color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold) }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(identity.email, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            Text(identity.server, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                            if (isActive) Text("当前使用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        TextButton(onClick = { onRemove(identity) }) { Text("移除", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
        Button(onClick = onAdd, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).height(50.dp)) { Text("添加另一个登录身份") }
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
            modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 900.dp),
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
    var showAllRecipients by remember(mail.id) { mutableStateOf(false) }
    fun recipientText(raw: String): String {
        if (raw.isBlank()) return ""
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.opt(index)
                when (item) {
                    is JSONObject -> item.optString("address").ifBlank { item.optString("email") }
                    is String -> item
                    else -> null
                }
            }.filter { it.isNotBlank() }.joinToString("、")
        }.getOrDefault(raw.trim().removePrefix("[").removeSuffix("]").replace("\"", ""))
    }
    val to = recipientText(mail.toEmail)
    val cc = recipientText(mail.cc)
    val bcc = recipientText(mail.bcc)
    val senderTitle = mail.senderName.ifBlank { mail.from.substringBefore("@") }
    val initials = senderTitle.trim().take(1).uppercase().ifBlank { "?" }

    Column(
        Modifier.fillMaxSize()
            .padding(horizontal = 14.dp)
            .padding(top = 10.dp, bottom = 20.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header and envelope metadata are intentionally kept in their own surface.
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    mail.subject.ifBlank { "（无主题）" },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(
                        modifier = Modifier.size(44.dp),
                        shape = androidx.compose.foundation.shape.CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(initials, color = MaterialTheme.colorScheme.onPrimaryContainer,
                                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(senderTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(mail.from, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(mail.date, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (to.isNotBlank() || cc.isNotBlank() || bcc.isNotBlank()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (to.isNotBlank()) RecipientLine("收件人", to)
                        if (showAllRecipients && cc.isNotBlank()) RecipientLine("抄送", cc)
                        if (showAllRecipients && bcc.isNotBlank()) RecipientLine("密送", bcc)
                        if (cc.isNotBlank() || bcc.isNotBlank()) {
                            TextButton(onClick = { showAllRecipients = !showAllRecipients },
                                contentPadding = PaddingValues(0.dp)) {
                                Text(if (showAllRecipients) "收起收件信息" else "显示抄送/密送")
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (allowReply) OutlinedButton(onClick = { onReply(mail) }) { Text("回复") }
                    OutlinedButton(onClick = { onForward(mail) }) { Text("转发") }
                }
            }
        }

        // The actual message is a separate reading surface, not mixed with the header.
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text("邮件正文", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(12.dp))
                SafeHtmlMailBody(mail.content, mail.preview.ifBlank { "（无正文）" })
            }
        }

        if (mail.attachments.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("附件 · ${mail.attachments.size}", style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold)
                    mail.attachments.forEachIndexed { index, attachment ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(attachment.filename, maxLines = 2, style = MaterialTheme.typography.bodyMedium)
                                Text("${(attachment.size / 1024).coerceAtLeast(1)} KB · ${attachment.mimeType}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { onDownload(attachment) }) { Text("下载") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecipientLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, modifier = Modifier.width(48.dp), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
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
    Dialog(
        onDismissRequest = { if (!sending) onDismiss(to, cc, bcc, subject, body, attachments) },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            shape = androidx.compose.ui.graphics.RectangleShape
        ) {
            Column(Modifier.fillMaxSize()) {
                Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
                    Row(
                        Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { if (!sending) onDismiss(to, cc, bcc, subject, body, attachments) }, enabled = !sending) {
                            Icon(Icons.Default.ArrowBack, contentDescription = "关闭写邮件")
                        }
                        Column(Modifier.weight(1f)) {
                            Text("写邮件", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            Text("使用当前登录身份发送", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { onDismiss(to, cc, bcc, subject, body, attachments) }, enabled = !sending) { Text("存草稿") }
                        Button(onClick = { onSend(to, cc, bcc, subject, body, attachments) }, enabled = to.isNotBlank() && !sending) {
                            Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(if (sending) "发送中" else "发送")
                        }
                    }
                }
                Column(
                    Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(to, { to = it }, label = { Text("收件人") }, placeholder = { Text("多个地址用逗号分隔") }, singleLine = false, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(cc, { cc = it }, label = { Text("抄送（可选）") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(bcc, { bcc = it }, label = { Text("密送（可选）") }, modifier = Modifier.fillMaxWidth())
                    HorizontalDivider()
                    OutlinedTextField(subject, { subject = it }, label = { Text("主题") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        body, { body = it }, label = { Text("邮件正文") }, placeholder = { Text("请输入邮件内容…") },
                        minLines = 12, modifier = Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodyLarge
                    )
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("附件", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                Text("${attachments.size}/10", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !sending) { Text("添加附件") }
                            }
                            if (attachments.isEmpty()) Text("尚未添加附件", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            attachments.forEachIndexed { index, item ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(item.filename, modifier = Modifier.weight(1f), maxLines = 2, style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = { attachments = attachments.filterIndexed { i, _ -> i != index } }, enabled = !sending) { Text("移除") }
                                }
                            }
                        }
                    }
                    if (attachmentError.isNotBlank()) Text(attachmentError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    Text("草稿及附件保存在本机加密存储中。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}
