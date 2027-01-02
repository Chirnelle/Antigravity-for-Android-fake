package com.antigravity.remoteapp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Declaration of one local tool exposed to the on-device phone agent. */
data class PhoneToolSpec(
    val name: String,
    val description: String,
    val parametersJson: JSONObject,
    val risk: PhoneAgentRisk
)

/** Outcome of one tool execution attempt. */
data class PhoneToolResult(
    val ok: Boolean,
    val output: String,
    val outcome: String
)

/** Callbacks into the host UI layer for in-app control tools. */
interface PhoneAgentHostBridge {
    fun listRecentConversations(): List<String>
    fun openAppTarget(target: String): Boolean
}

/**
 * Executes the 14 local phone-agent tools with master-switch, risk classification,
 * capability gating, confirmation prompts and audit logging enforced on every call.
 */
class PhoneAgentEngine(
    private val context: Context,
    private val hostBridge: PhoneAgentHostBridge? = null
) {

    private companion object {
        const val CHANNEL_ID = "phone_agent_notifications"
        const val CHANNEL_NAME = "Phone Agent"
        const val MAX_READ_BYTES = 128 * 1024
        const val MAX_LISTED_FILES = 200
        const val CLIPBOARD_TIMEOUT_SECONDS = 3L
        const val MIME_TEXT = "text/plain"

        val ALLOWED_APP_TARGETS = setOf(
            "conversations",
            "automations",
            "plugins",
            "meow",
            "terminal"
        )
    }

    // ---- Tool catalogue ----------------------------------------------------

    fun toolSpecs(): List<PhoneToolSpec> = listOf(
        spec(
            "get_device_status",
            "Read battery level, charging state, network transports, device model, Android version and current time.",
            schema()
        ),
        spec(
            "get_clipboard",
            "Read the current text content of the device clipboard.",
            schema()
        ),
        spec(
            "set_clipboard",
            "Replace the device clipboard with the given text. Requires user confirmation.",
            schema(prop("text", "string", "Text to place on the clipboard"), required = listOf("text"))
        ),
        spec(
            "set_alarm",
            "Create an alarm at the given 24h hour and minute.",
            schema(
                prop("hour", "integer", "Hour of day, 0-23"),
                prop("minute", "integer", "Minute, 0-59"),
                prop("message", "string", "Optional alarm label"),
                required = listOf("hour", "minute")
            )
        ),
        spec(
            "set_timer",
            "Start a countdown timer for the given number of seconds.",
            schema(
                prop("seconds", "integer", "Timer duration in seconds"),
                prop("message", "string", "Optional timer label"),
                required = listOf("seconds")
            )
        ),
        spec(
            "post_notification",
            "Post a local notification with a title and body.",
            schema(
                prop("title", "string", "Notification title"),
                prop("body", "string", "Notification body"),
                required = listOf("title", "body")
            )
        ),
        spec(
            "list_allowed_apps",
            "List the package names the user has explicitly whitelisted for launching.",
            schema()
        ),
        spec(
            "launch_app",
            "Launch a whitelisted app by package name or by display name.",
            schema(
                prop("package_name", "string", "Package name of a whitelisted app"),
                prop("app_name", "string", "Display name of a whitelisted app")
            )
        ),
        spec(
            "list_authorized_folders",
            "List the storage folders the user has authorized for file access.",
            schema()
        ),
        spec(
            "list_files",
            "List files inside an authorized folder.",
            schema(prop("folder_index", "integer", "Index from list_authorized_folders, default 0"))
        ),
        spec(
            "read_text_file",
            "Read a text file from an authorized folder (capped at 128KB).",
            schema(
                prop("file_name", "string", "File name without slashes"),
                prop("folder_index", "integer", "Index from list_authorized_folders, default 0"),
                required = listOf("file_name")
            )
        ),
        spec(
            "write_text_file",
            "Write text into a file inside an authorized folder. Requires user confirmation.",
            schema(
                prop("file_name", "string", "File name without slashes"),
                prop("content", "string", "Text content to write"),
                prop("folder_index", "integer", "Index from list_authorized_folders, default 0"),
                required = listOf("file_name", "content")
            )
        ),
        spec(
            "app_list_conversations",
            "List recent conversations in the host app.",
            schema()
        ),
        spec(
            "app_open_tab",
            "Navigate the host app to one of: conversations, automations, plugins, meow, terminal.",
            schema(
                prop("target", "string", "Tab target"),
                required = listOf("target")
            )
        )
    )

    private fun prop(name: String, type: String, description: String): Pair<String, JSONObject> = name to
        JSONObject().put("type", type).put("description", description)

    private fun schema(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val properties = JSONObject()
        for ((key, value) in props) properties.put(key, value)
        val obj = JSONObject()
        obj.put("type", "object")
        obj.put("properties", properties)
        if (required.isNotEmpty()) obj.put("required", JSONArray(required))
        return obj
    }

    private fun spec(
        name: String,
        description: String,
        parametersJson: JSONObject
    ): PhoneToolSpec = PhoneToolSpec(
        name = name,
        description = description,
        parametersJson = parametersJson,
        risk = PhoneAgentSecurity.classifyRisk(name)
    )

    // ---- Execution ---------------------------------------------------------

    fun executeTool(
        toolName: String,
        args: JSONObject,
        confirmAction: (title: String, message: String) -> Boolean
    ): PhoneToolResult {
        val name = toolName.trim()

        if (!PhoneAgentConfig.isEnabled(context)) {
            return deny(name, "DENIED", "Phone Agent disabled")
        }

        val argMap = toArgMap(args)
        val risk = PhoneAgentSecurity.classifyRisk(name, argMap)
        if (risk == PhoneAgentRisk.FORBIDDEN) {
            return deny(name, "FORBIDDEN", "Tool blocked by security policy")
        }

        val capabilityError = capabilityDenial(name)
        if (capabilityError != null) {
            return deny(name, "DENIED", capabilityError)
        }

        if (risk == PhoneAgentRisk.CONFIRM_REQUIRED) {
            val approved = try {
                confirmAction(confirmTitle(name), confirmSummary(name, argMap))
            } catch (e: Exception) {
                false
            }
            if (!approved) {
                return deny(name, "CANCELLED", "User declined confirmation")
            }
        }

        return try {
            val output = dispatch(name, args, argMap)
            PhoneAgentConfig.appendAudit(context, name, "OK", output)
            PhoneToolResult(true, output, "OK")
        } catch (e: Exception) {
            deny(name, "ERROR", e.javaClass.simpleName + ": " + (e.message ?: "no detail"))
        }
    }

    private fun deny(tool: String, outcome: String, message: String): PhoneToolResult {
        PhoneAgentConfig.appendAudit(context, tool, outcome, message)
        return PhoneToolResult(false, message, outcome)
    }

    private fun capabilityDenial(name: String): String? {
        val allowed = when (name) {
            "get_device_status" -> true
            "get_clipboard", "set_clipboard", "set_alarm", "set_timer", "post_notification" ->
                PhoneAgentConfig.allowSystemActions(context)
            "list_allowed_apps", "launch_app" -> PhoneAgentConfig.allowAppLaunch(context)
            "list_authorized_folders", "list_files", "read_text_file", "write_text_file" ->
                PhoneAgentConfig.allowFileAccess(context)
            "app_list_conversations", "app_open_tab" -> PhoneAgentConfig.allowInAppControl(context)
            else -> false
        }
        if (allowed) return null
        return "Capability disabled for tool: $name"
    }

    private fun confirmTitle(name: String): String = when (name) {
        "set_clipboard" -> "Allow clipboard write?"
        "write_text_file" -> "Allow file write?"
        else -> "Allow $name?"
    }

    private fun confirmSummary(name: String, argMap: Map<String, Any?>): String = when (name) {
        "set_clipboard" -> "The agent wants to replace your clipboard with: " + preview(argMap["text"])
        "write_text_file" ->
            "The agent wants to write " + preview(argMap["content"]) +
                " into " + preview(argMap["file_name"])
        else -> PhoneAgentSecurity.sanitizeForAudit(argMap.toString())
    }

    private fun preview(value: Any?, max: Int = 80): String {
        val raw = value?.toString().orEmpty()
        return if (raw.length > max) raw.take(max) + "\u2026" else raw
    }

    private fun toArgMap(args: JSONObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val keys = args.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = args.opt(key)
        }
        return out
    }

    private fun optIntArg(args: JSONObject, key: String): Int? {
        if (!args.has(key) || args.isNull(key)) return null
        return when (val raw = args.opt(key)) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun optStringArg(args: JSONObject, key: String): String? {
        if (!args.has(key) || args.isNull(key)) return null
        val raw = args.opt(key)?.toString()?.trim().orEmpty()
        return raw.ifEmpty { null }
    }

    private fun dispatch(name: String, args: JSONObject, argMap: Map<String, Any?>): String =
        when (name) {
            "get_device_status" -> deviceStatus()
            "get_clipboard" -> readClipboard()
            "set_clipboard" -> writeClipboard(argMap)
            "set_alarm" -> setAlarm(args)
            "set_timer" -> setTimer(args)
            "post_notification" -> postNotification(args)
            "list_allowed_apps" -> listAllowedApps()
            "launch_app" -> launchApp(args)
            "list_authorized_folders" -> listAuthorizedFolders()
            "list_files" -> listFiles(args)
            "read_text_file" -> readTextFile(args)
            "write_text_file" -> writeTextFile(args)
            "app_list_conversations" -> appListConversations()
            "app_open_tab" -> appOpenTab(args)
            else -> throw IllegalArgumentException("Unsupported tool: $name")
        }

    // ---- Device status -----------------------------------------------------

    private fun deviceStatus(): String {
        val out = JSONObject()
        out.put("model", Build.MODEL)
        out.put("manufacturer", Build.MANUFACTURER)
        out.put("android_version", Build.VERSION.RELEASE)
        out.put("sdk", Build.VERSION.SDK_INT)

        val battery = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        out.put("battery_level", battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1)
        out.put("charging", battery?.isCharging ?: false)

        val transports = ArrayList<String>()
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            if (caps != null) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.add("wifi")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.add("cellular")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.add("vpn")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.add("ethernet")
            }
        } catch (e: SecurityException) {
            transports.add("unknown")
        }
        out.put("network", JSONArray(transports))

        val tz = TimeZone.getDefault()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        fmt.timeZone = tz
        out.put("time", fmt.format(Date()))
        out.put("timezone", tz.id)
        out.put("timezone_offset_minutes", tz.getOffset(System.currentTimeMillis()) / 60000)
        return out.toString()
    }

    // ---- Clipboard (main-thread only) -------------------------------------

    private fun readClipboard(): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw IllegalStateException("Clipboard unavailable")
        var text: String? = null
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    text = clip.getItemAt(0).coerceToText(context)?.toString()
                }
            } catch (e: Exception) {
                text = null
            } finally {
                latch.countDown()
            }
        }
        latch.await(CLIPBOARD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val resolved = text
        return if (resolved.isNullOrEmpty()) "{}" else JSONObject().put("text", resolved).toString()
    }

    private fun writeClipboard(argMap: Map<String, Any?>): String {
        val text = argMap["text"]?.toString() ?: throw IllegalArgumentException("Missing text")
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw IllegalStateException("Clipboard unavailable")
        val latch = CountDownLatch(1)
        var ok = false
        Handler(Looper.getMainLooper()).post {
            try {
                cm.setPrimaryClip(ClipData.newPlainText("phone_agent", text))
                ok = true
            } catch (e: Exception) {
                ok = false
            } finally {
                latch.countDown()
            }
        }
        latch.await(CLIPBOARD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!ok) throw IllegalStateException("Clipboard write timed out or denied")
        return JSONObject().put("written", text.length).toString()
    }

    // ---- Alarm / timer / notifications ------------------------------------

    private fun setAlarm(args: JSONObject): String {
        val hour = optIntArg(args, "hour") ?: throw IllegalArgumentException("Missing hour")
        val minute = optIntArg(args, "minute") ?: throw IllegalArgumentException("Missing minute")
        if (hour !in 0..23 || minute !in 0..59) throw IllegalArgumentException("Invalid time")
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            optStringArg(args, "message")?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startSystemIntent(intent, "alarm", hour * 60 + minute)
    }

    private fun setTimer(args: JSONObject): String {
        val seconds = optIntArg(args, "seconds") ?: throw IllegalArgumentException("Missing seconds")
        if (seconds <= 0) throw IllegalArgumentException("seconds must be positive")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            optStringArg(args, "message")?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startSystemIntent(intent, "timer", seconds)
    }

    private fun startSystemIntent(intent: Intent, kind: String, value: Int): String {
        if (intent.resolveActivity(context.packageManager) == null) {
            throw IllegalStateException("No activity can handle $kind")
        }
        context.startActivity(intent)
        return JSONObject().put("kind", kind).put("value", value).toString()
    }

    private fun postNotification(args: JSONObject): String {
        val title = optStringArg(args, "title") ?: throw IllegalArgumentException("Missing title")
        val body = optStringArg(args, "body") ?: throw IllegalArgumentException("Missing body")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IllegalStateException("POST_NOTIFICATIONS permission not granted")
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: throw IllegalStateException("NotificationManager unavailable")
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT)
        )
        val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        manager.notify(id, builder.build())
        return JSONObject().put("id", id).put("title", title).toString()
    }

    // ---- Whitelisted app launching ----------------------------------------

    private fun listAllowedApps(): String {
        val allowed = PhoneAgentConfig.getAllowedApps(context)
        val pm = context.packageManager
        val apps = JSONArray()
        for (pkg in allowed) {
            val launchable = try {
                pm.getLaunchIntentForPackage(pkg) != null
            } catch (e: Exception) {
                false
            }
            apps.put(
                JSONObject()
                    .put("package_name", pkg)
                    .put("label", appLabel(pkg))
                    .put("launchable", launchable)
            )
        }
        return JSONObject().put("apps", apps).put("count", apps.length()).toString()
    }

    private fun appLabel(pkg: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    private fun launchApp(args: JSONObject): String {
        val requestedPkg = optStringArg(args, "package_name")
        val requestedName = optStringArg(args, "app_name")
        if (requestedPkg == null && requestedName == null) {
            throw IllegalArgumentException("Missing package_name or app_name")
        }
        val allowed = PhoneAgentConfig.getAllowedApps(context)
        if (allowed.isEmpty()) throw IllegalStateException("No whitelisted apps configured")
        val pkg = resolveAllowedPackage(requestedPkg, requestedName, allowed)
            ?: throw IllegalArgumentException("App is not whitelisted")
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw IllegalStateException("No launch intent for $pkg")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return JSONObject()
            .put("package_name", pkg)
            .put("label", appLabel(pkg))
            .put("launched", true)
            .toString()
    }

    private fun resolveAllowedPackage(
        requestedPkg: String?,
        requestedName: String?,
        allowed: Set<String>
    ): String? {
        if (requestedPkg != null) {
            if (!allowed.contains(requestedPkg)) {
                throw IllegalArgumentException("Package not whitelisted: $requestedPkg")
            }
            return requestedPkg
        }
        val needle = requestedName?.trim().orEmpty().lowercase()
        if (needle.isEmpty()) return null
        allowed.firstOrNull { it.equals(needle, ignoreCase = true) }?.let { return it }
        allowed.firstOrNull { appLabel(it).lowercase() == needle }?.let { return it }
        return allowed.firstOrNull { appLabel(it).lowercase().contains(needle) }
    }

    // ---- Authorized folders / files (SAF via DocumentsContract) -----------

    private fun folderIndexArg(args: JSONObject): Int {
        val index = optIntArg(args, "folder_index") ?: 0
        if (index < 0) throw IllegalArgumentException("folder_index must be >= 0")
        return index
    }

    private fun treeUriAt(index: Int): Uri {
        val uris = PhoneAgentConfig.getAllowedTreeUris(context)
        if (uris.isEmpty()) throw IllegalStateException("No authorized folders")
        if (index !in uris.indices) throw IllegalArgumentException("folder_index out of range: $index")
        return Uri.parse(uris[index])
    }

    private fun listAuthorizedFolders(): String {
        val uris = PhoneAgentConfig.getAllowedTreeUris(context)
        val folders = JSONArray()
        for ((index, raw) in uris.withIndex()) {
            val treeUri = try {
                Uri.parse(raw)
            } catch (e: Exception) {
                null
            }
            val docId = try {
                treeUri?.let { DocumentsContract.getTreeDocumentId(it) }
            } catch (e: Exception) {
                null
            }
            folders.put(
                JSONObject()
                    .put("folder_index", index)
                    .put("uri", raw)
                    .put("document_id", docId.orEmpty())
                    .put("display_name", folderDisplayName(treeUri, docId).ifEmpty { docId.orEmpty() })
                    .put("accessible", treeUri != null && docId != null)
            )
        }
        return JSONObject().put("folders", folders).put("count", folders.length()).toString()
    }

    private fun folderDisplayName(treeUri: Uri?, docId: String?): String {
        if (treeUri == null || docId == null) return ""
        return try {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            queryDisplayName(docUri).orEmpty()
        } catch (e: Exception) {
            ""
        }
    }

    private fun queryDisplayName(documentUri: Uri): String? {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        context.contentResolver.query(documentUri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0)
        }
        return null
    }

    private fun listFiles(args: JSONObject): String {
        val index = folderIndexArg(args)
        val treeUri = treeUriAt(index)
        val parentId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val files = JSONArray()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext() && files.length() < MAX_LISTED_FILES) {
                val mime = cursor.getString(2) ?: ""
                files.put(
                    JSONObject()
                        .put("name", cursor.getString(1) ?: "")
                        .put("mime_type", mime)
                        .put("is_directory", mime == DocumentsContract.Document.MIME_TYPE_DIR)
                        .put("size", if (cursor.isNull(3)) -1L else cursor.getLong(3))
                        .put("last_modified", if (cursor.isNull(4)) -1L else cursor.getLong(4))
                )
            }
        } ?: throw IllegalStateException("Unable to list folder at index $index")
        return JSONObject()
            .put("folder_index", index)
            .put("files", files)
            .put("count", files.length())
            .toString()
    }

    private fun findChildDocument(treeUri: Uri, name: String): Pair<Uri, String>? {
        val parentId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val displayName = cursor.getString(1) ?: continue
                if (displayName != name) continue
                val docId = cursor.getString(0) ?: continue
                val mime = cursor.getString(2) ?: MIME_TEXT
                return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) to mime
            }
        }
        return null
    }

    private fun readTextFile(args: JSONObject): String {
        val name = optStringArg(args, "file_name") ?: throw IllegalArgumentException("Missing file_name")
        if (!PhoneAgentSecurity.isSafeRelativePath(name)) {
            throw IllegalArgumentException("Unsafe file_name: $name")
        }
        val index = folderIndexArg(args)
        val treeUri = treeUriAt(index)
        val found = findChildDocument(treeUri, name)
            ?: throw IllegalArgumentException("File not found: $name")
        val (docUri, mime) = found
        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
            throw IllegalArgumentException("$name is a directory")
        }
        val bytes = context.contentResolver.openInputStream(docUri)?.use { stream ->
            readCapped(stream, MAX_READ_BYTES)
        } ?: throw IllegalStateException("Unable to open $name")
        return JSONObject()
            .put("folder_index", index)
            .put("file_name", name)
            .put("mime_type", mime)
            .put("bytes", bytes.size)
            .put("truncated", bytes.size >= MAX_READ_BYTES)
            .put("text", String(bytes, Charsets.UTF_8))
            .toString()
    }

    private fun readCapped(stream: InputStream, limit: Int): ByteArray {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < limit) {
            val read = stream.read(buffer, 0, minOf(buffer.size, limit - total))
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    private fun writeTextFile(args: JSONObject): String {
        val name = optStringArg(args, "file_name") ?: throw IllegalArgumentException("Missing file_name")
        if (!PhoneAgentSecurity.isSafeRelativePath(name)) {
            throw IllegalArgumentException("Unsafe file_name: $name")
        }
        if (!args.has("content") || args.isNull("content")) {
            throw IllegalArgumentException("Missing content")
        }
        val content = args.optString("content", "")
        val index = folderIndexArg(args)
        val treeUri = treeUriAt(index)
        val existing = findChildDocument(treeUri, name)
        if (existing != null && existing.second == DocumentsContract.Document.MIME_TYPE_DIR) {
            throw IllegalArgumentException("$name is a directory")
        }
        val docUri = existing?.first ?: run {
            val parentId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
            DocumentsContract.createDocument(context.contentResolver, parentUri, MIME_TEXT, name)
                ?: throw IllegalStateException("Unable to create $name")
        }
        val bytes = content.toByteArray(Charsets.UTF_8)
        context.contentResolver.openOutputStream(docUri, "wt")?.use { stream ->
            stream.write(bytes)
            stream.flush()
        } ?: throw IllegalStateException("Unable to open $name for writing")
        return JSONObject()
            .put("folder_index", index)
            .put("file_name", name)
            .put("bytes", bytes.size)
            .put("created", existing == null)
            .toString()
    }

    // ---- In-app control ---------------------------------------------------

    private fun appListConversations(): String {
        val bridge = hostBridge ?: throw IllegalStateException("In-app control unavailable")
        val items = bridge.listRecentConversations()
        val array = JSONArray()
        for (item in items) array.put(item)
        return JSONObject().put("conversations", array).put("count", array.length()).toString()
    }

    private fun appOpenTab(args: JSONObject): String {
        val target = optStringArg(args, "target")?.lowercase()
            ?: throw IllegalArgumentException("Missing target")
        if (target !in ALLOWED_APP_TARGETS) {
            throw IllegalArgumentException("Unsupported target: $target")
        }
        val bridge = hostBridge ?: throw IllegalStateException("In-app control unavailable")
        if (!bridge.openAppTarget(target)) {
            throw IllegalStateException("Host app rejected target: $target")
        }
        return JSONObject().put("target", target).put("opened", true).toString()
    }



}
