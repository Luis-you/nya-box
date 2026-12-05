package dev.kuangjia.container.runtime

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Host runtime metadata, independent of PackageStore and guest data. Never reuses an allocated ID. */
internal class NotificationNamespace(file: File) {
    data class Notice(val packageName: String, val tag: String?, val id: Int, val systemId: Int)
    data class Channel(val packageName: String, val id: String, val systemId: String)
    private val disk = AtomicFile(file)
    private var notices = emptyList<Notice>()
    private var channels = emptyList<Channel>()
    private var nextNotice = FIRST_ID
    private var nextChannel = 1

    init {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs()) { "Cannot create notification metadata directory" }
        if (file.exists() || File(file.path + ".bak").exists()) {
            val json = JSONObject(disk.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
            check(json.getInt("schema") == 1) { "Unsupported notification metadata schema" }
            nextNotice = json.getInt("nextNotice"); nextChannel = json.getInt("nextChannel")
            val savedNotices = json.getJSONArray("notices")
            notices = (0 until savedNotices.length()).map { i -> savedNotices.getJSONObject(i).let {
                Notice(it.getString("package"), if (it.isNull("tag")) null else it.getString("tag"), it.getInt("id"), it.getInt("systemId"))
            } }
            val savedChannels = json.getJSONArray("channels")
            channels = (0 until savedChannels.length()).map { i -> savedChannels.getJSONObject(i).let {
                Channel(it.getString("package"), it.getString("id"), it.getString("systemId"))
            } }
            check(nextNotice >= FIRST_ID && nextChannel > 0 &&
                notices.all { it.systemId in FIRST_ID until nextNotice } &&
                notices.map { it.systemId }.distinct().size == notices.size &&
                notices.map { Triple(it.packageName, it.tag, it.id) }.distinct().size == notices.size &&
                channels.all { it.systemId.removePrefix("kg.c.").toIntOrNull()?.let { id -> id in 1 until nextChannel } == true } &&
                channels.map { it.systemId }.distinct().size == channels.size &&
                channels.map { it.packageName to it.id }.distinct().size == channels.size) { "Invalid notification metadata; IDs must not be reassigned" }
        }
    }

    @Synchronized fun notice(packageName: String, tag: String?, id: Int): Notice {
        notices.firstOrNull { it.packageName == packageName && it.tag == tag && it.id == id }?.let { return it }
        check(nextNotice < Int.MAX_VALUE) { "Notification ID space exhausted" }
        val row = Notice(packageName, tag, id, nextNotice)
        save(notices + row, channels, nextNotice + 1, nextChannel)
        return row
    }

    @Synchronized fun channel(packageName: String, id: String): Channel {
        channels.firstOrNull { it.packageName == packageName && it.id == id }?.let { return it }
        check(nextChannel < Int.MAX_VALUE) { "Notification channel ID space exhausted" }
        val row = Channel(packageName, id, "kg.c.$nextChannel")
        save(notices, channels + row, nextNotice, nextChannel + 1)
        return row
    }

    @Synchronized fun originalChannel(packageName: String, systemId: String): String? =
        channels.firstOrNull { it.packageName == packageName && it.systemId == systemId }?.id

    @Synchronized fun noticesFor(packageName: String): List<Notice> = notices.filter { it.packageName == packageName }

    private fun save(newNotices: List<Notice>, newChannels: List<Channel>, newNextNotice: Int, newNextChannel: Int) {
        val json = JSONObject().put("schema", 1).put("nextNotice", newNextNotice).put("nextChannel", newNextChannel)
            .put("notices", JSONArray().apply { newNotices.forEach { row -> put(JSONObject()
                .put("package", row.packageName).put("tag", row.tag ?: JSONObject.NULL).put("id", row.id).put("systemId", row.systemId)) } })
            .put("channels", JSONArray().apply { newChannels.forEach { row -> put(JSONObject()
                .put("package", row.packageName).put("id", row.id).put("systemId", row.systemId)) } })
        val stream = disk.startWrite()
        try {
            stream.write(json.toString().toByteArray(Charsets.UTF_8)); disk.finishWrite(stream)
        } catch (failure: Throwable) { disk.failWrite(stream); throw failure }
        notices = newNotices; channels = newChannels; nextNotice = newNextNotice; nextChannel = newNextChannel
    }

    companion object {
        private const val FIRST_ID = 0x4b000000
        fun file(context: Context) = File(context.filesDir, "runtime/notification-ids.json")
    }
}
