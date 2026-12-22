package com.msandh.stickermaker

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.AtomicFile
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/**
 * "From chats": stickers received in WhatsApp. WhatsApp keeps a copy of every received
 * sticker in its "WhatsApp Stickers" folder; once the user grants access to that folder,
 * Stix copies new ones (byte for byte) into a buffer of the most recent [BUFFER_COUNT], so
 * they survive even if WhatsApp's copies are lost. Stickers already in Stix groups, hidden
 * ones, and repeats are skipped. Nothing is added to a group without the user choosing it.
 */
object ChatStickers {
    private const val TAG = "ChatStickers"
    const val BUFFER_COUNT = 100
    const val BUFFER_BYTES = 30L * 1024 * 1024
    private const val PER_SCAN = 150
    private const val MAX_FILE_BYTES = 1024 * 1024
    private const val SEEN_CAP = 5000
    private const val HIDDEN_CAP = 2000
    private const val INDEX = "index.json"
    private const val SEEN = "seen.txt"
    private const val PREFS = "chat-stickers"
    private const val KEY_TREE = "tree"
    private const val KEY_SCANNED = "scannedOnce"
    private const val WORK_NAME = "chat-stickers-scan"
    private const val WA_STICKERS = "primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers"

    private class Item(
        val id: String, // sha-256 of the file
        val file: String,
        val received: Long,
        var isNew: Boolean,
        val animated: Boolean,
        val emojis: List<String>,
        val look: LongArray,
        val size: Long,
    ) {
        fun print() = ChatFingerprint.Print(id, look, animated)
    }

    private class State(val items: MutableList<Item>, val hidden: MutableList<ChatFingerprint.Print>)

    fun dir(context: Context) = File(context.filesDir, "chat-stickers").apply { mkdirs() }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Where Android's folder picker opens: WhatsApp's received-stickers folder. */
    fun initialFolderUri(): Uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", WA_STICKERS)

    /** Daily-ish background check (every 6 hours, when the battery isn't low). */
    fun scheduleBackgroundScan(context: Context) {
        val request = PeriodicWorkRequestBuilder<ChatStickersWorker>(6, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    // ---- folder access ----

    private fun tree(context: Context): Uri? {
        val uri = prefs(context).getString(KEY_TREE, null)?.let(Uri::parse) ?: return null
        val granted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        return uri.takeIf { granted }
    }

    fun connect(context: Context, uri: Uri) {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val old = prefs(context).getString(KEY_TREE, null)?.let(Uri::parse)
        if (old != null && old != uri) {
            runCatching { context.contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        prefs(context).edit().putString(KEY_TREE, uri.toString()).remove(KEY_SCANNED).apply()
    }

    /** Stops reading WhatsApp's folder. Stickers already in the buffer are kept. */
    fun disconnect(context: Context) {
        prefs(context).getString(KEY_TREE, null)?.let(Uri::parse)?.let {
            runCatching { context.contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        prefs(context).edit().remove(KEY_TREE).apply()
    }

    // ---- public operations (all serialised) ----

    @Synchronized
    fun status(context: Context): JSONObject {
        val state = load(context)
        val tree = tree(context)
        return JSONObject()
            .put("connected", tree != null)
            .put("folder", tree?.let { DocumentsContract.getTreeDocumentId(it).substringAfterLast('/') } ?: JSONObject.NULL)
            .put("newCount", state.items.count { it.isNew })
            .put("total", state.items.size)
            .put("bytes", state.items.sumOf { it.size })
            .put("limit", BUFFER_COUNT)
    }

    /** Copies newly received stickers into the buffer. Returns how many were added. */
    @Synchronized
    fun scan(context: Context): Int {
        val tree = tree(context) ?: return 0
        val state = load(context)
        val seen = loadSeen(context)
        val firstScan = !prefs(context).getBoolean(KEY_SCANNED, false)
        val library = libraryPrints(context)
        val dir = dir(context)

        val files = listFiles(context, tree)
            .filter { it.name.endsWith(".webp", ignoreCase = true) && it.size in 1..MAX_FILE_BYTES }
        val fresh = files.filter { it.key !in seen }.sortedByDescending { it.modified }
        var added = 0
        for (f in fresh.take(PER_SCAN)) {
            try {
                val bytes = context.contentResolver.openInputStream(f.uri)?.use { it.readBytes() } ?: continue
                val info = ChatFingerprint.webpInfo(bytes) ?: continue
                val sha = ChatFingerprint.sha256(bytes)
                val look = lookOf(bytes) ?: continue
                val print = ChatFingerprint.Print(sha, look, info.animated)
                val known = library.asSequence() + state.items.asSequence().map { it.print() } + state.hidden.asSequence()
                if (known.any { ChatFingerprint.sameSticker(it, print) }) continue
                val name = "$sha.webp"
                File(dir, name).writeBytes(bytes)
                state.items.add(Item(sha, name, f.modified, !firstScan, info.animated, ChatFingerprint.embeddedEmojis(bytes), look, bytes.size.toLong()))
                added++
            } catch (e: Exception) {
                Log.w(TAG, "Skipping ${f.name}", e)
            }
        }
        fresh.forEach { seen.add(it.key) }
        evict(context, state)
        save(context, state)
        saveSeen(context, seen)
        prefs(context).edit().putBoolean(KEY_SCANNED, true).apply()
        return added
    }

    /** Buffered stickers, newest first, minus any that have since been added to a group. */
    @Synchronized
    fun list(context: Context): JSONArray {
        val state = load(context)
        val library = libraryPrints(context)
        val inLibrary = state.items.filter { item -> library.any { ChatFingerprint.sameSticker(it, item.print()) } }
        if (inLibrary.isNotEmpty()) {
            inLibrary.forEach { File(dir(context), it.file).delete() }
            state.items.removeAll(inLibrary.toSet())
            save(context, state)
        }
        return JSONArray().apply {
            for (item in state.items.sortedByDescending { it.received }) {
                put(JSONObject()
                    .put("id", item.id)
                    .put("url", "/chats/${item.file}")
                    .put("animated", item.animated)
                    .put("received", item.received)
                    .put("isNew", item.isNew)
                    .put("emojis", JSONArray(item.emojis)))
            }
        }
    }

    @Synchronized
    fun markSeen(context: Context) {
        val state = load(context)
        if (state.items.none { it.isNew }) return
        state.items.forEach { it.isNew = false }
        save(context, state)
    }

    /** Removes stickers from the buffer and never shows them again. */
    @Synchronized
    fun hide(context: Context, ids: Set<String>) {
        val state = load(context)
        val gone = state.items.filter { it.id in ids }
        gone.forEach { File(dir(context), it.file).delete() }
        state.items.removeAll(gone.toSet())
        state.hidden.addAll(gone.map { it.print() })
        while (state.hidden.size > HIDDEN_CAP) state.hidden.removeAt(0)
        save(context, state)
    }

    /**
     * Adds buffered stickers to groups, keeping the original file whenever WhatsApp accepts it
     * as is. Returns {added, needsEdit: [ids], errors: [messages]}.
     */
    @Synchronized
    fun addToGroups(context: Context, ids: List<String>, stillPack: String?, animatedPack: String?): JSONObject {
        val repo = StickerRepository.get(context)
        val state = load(context)
        val needsEdit = JSONArray()
        val errors = JSONArray()
        var added = 0
        for (id in ids) {
            val item = state.items.firstOrNull { it.id == id } ?: continue
            try {
                val file = File(dir(context), item.file)
                val bytes = file.readBytes()
                val info = ChatFingerprint.webpInfo(bytes) ?: throw IllegalStateException("Unreadable sticker")
                if (item.animated) {
                    val pack = animatedPack ?: throw IllegalArgumentException("Choose a GIF group")
                    if (info.width != 512 || info.height != 512 || bytes.size > 500 * 1024) {
                        needsEdit.put(id)
                        continue
                    }
                    val preview = firstFrame(bytes, null) ?: throw IllegalStateException("Unreadable sticker")
                    val png = ByteArrayOutputStream().also { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                    repo.addAnimatedSticker(pack, bytes, png, item.emojis)
                } else {
                    val pack = stillPack ?: throw IllegalArgumentException("Choose a group")
                    if (info.width == 512 && info.height == 512 && bytes.size <= 100 * 1024) {
                        repo.addStillAsIs(pack, bytes, item.emojis)
                    } else {
                        repo.addSticker(pack, bytes, item.emojis) // resized/compressed to WhatsApp's rules
                    }
                }
                file.delete()
                state.items.remove(item)
                added++
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't add $id", e)
                errors.put(e.message ?: e.javaClass.simpleName)
            }
        }
        save(context, state)
        return JSONObject().put("added", added).put("needsEdit", needsEdit).put("errors", errors)
    }

    // ---- backup ----

    /** Index + sticker files for the backup zip, as (zip path, file) pairs. */
    @Synchronized
    fun backupFiles(context: Context): List<Pair<String, File>> {
        val dir = dir(context)
        val state = load(context)
        return buildList {
            File(dir, INDEX).takeIf { it.isFile }?.let { add("chats/$INDEX" to it) }
            File(dir, SEEN).takeIf { it.isFile }?.let { add("chats/$SEEN" to it) }
            state.items.forEach { item -> File(dir, item.file).takeIf { it.isFile }?.let { add("chats/${item.file}" to it) } }
        }
    }

    /** Replaces the buffer with one restored from a backup (if the backup had one). */
    @Synchronized
    fun restoreFrom(context: Context, staged: File) {
        if (!File(staged, INDEX).isFile) return
        val dir = dir(context)
        dir.listFiles()?.forEach { it.delete() }
        staged.listFiles()?.forEach { f -> if (!f.renameTo(File(dir, f.name))) f.copyTo(File(dir, f.name), overwrite = true) }
        prefs(context).edit().remove(KEY_SCANNED).apply()
    }

    // ---- internals ----

    private class Entry(val uri: Uri, val name: String, val size: Long, val modified: Long) {
        val key get() = "$name|$size"
    }

    /** Files in the folder (and one level of subfolders). */
    private fun listFiles(context: Context, tree: Uri): List<Entry> {
        val out = mutableListOf<Entry>()
        fun walk(docId: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            context.contentResolver.query(children, columns, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < 1 && !name.startsWith(".")) walk(id, depth + 1)
                        continue
                    }
                    out.add(Entry(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, c.getLong(3), c.getLong(4)))
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), 0)
        return out
    }

    /** First frame of a (possibly animated) WebP, optionally downscaled. */
    private fun firstFrame(bytes: ByteArray, targetSide: Int?): Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                if (targetSide != null) {
                    val s = targetSide.toFloat() / maxOf(info.size.width, info.size.height)
                    if (s < 1f) decoder.setTargetSize(maxOf(1, (info.size.width * s).toInt()), maxOf(1, (info.size.height * s).toInt()))
                }
            }
        } else {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Can't decode sticker", e)
        null
    }

    private fun lookOf(bytes: ByteArray): LongArray? {
        val bitmap = firstFrame(bytes, 128) ?: return null
        val argb = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return ChatFingerprint.look(argb, bitmap.width, bitmap.height)
    }

    /** Fingerprints of every sticker in Stix groups (cached; only new files are read). */
    private fun libraryPrints(context: Context): List<ChatFingerprint.Print> {
        val cacheFile = File(context.noBackupFilesDir, "library-prints.json")
        val cache = runCatching { JSONObject(cacheFile.readText()) }.getOrDefault(JSONObject())
        val fresh = JSONObject()
        val prints = mutableListOf<ChatFingerprint.Print>()
        for ((key, file) in StickerRepository.get(context).stickerFiles()) {
            var entry = cache.optJSONObject(key)
            if (entry == null) {
                val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
                val info = ChatFingerprint.webpInfo(bytes)
                val look = lookOf(bytes) ?: continue
                entry = JSONObject()
                    .put("sha", ChatFingerprint.sha256(bytes))
                    .put("look", ChatFingerprint.lookToHex(look))
                    .put("animated", info?.animated == true)
            }
            fresh.put(key, entry)
            val look = ChatFingerprint.lookFromHex(entry.optString("look")) ?: continue
            prints.add(ChatFingerprint.Print(entry.optString("sha"), look, entry.optBoolean("animated")))
        }
        runCatching { cacheFile.writeText(fresh.toString()) }
        return prints
    }

    /** Keeps the newest [BUFFER_COUNT] stickers within [BUFFER_BYTES]. */
    private fun evict(context: Context, state: State) {
        val keep = mutableListOf<Item>()
        var bytes = 0L
        for (item in state.items.sortedByDescending { it.received }) {
            if (keep.size < BUFFER_COUNT && bytes + item.size <= BUFFER_BYTES) {
                keep.add(item)
                bytes += item.size
            } else {
                File(dir(context), item.file).delete()
            }
        }
        state.items.retainAll(keep.toSet())
    }

    private fun load(context: Context): State {
        val file = AtomicFile(File(dir(context), INDEX))
        val root = runCatching { JSONObject(String(file.readFully(), Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
        val items = mutableListOf<Item>()
        val list = root.optJSONArray("items") ?: JSONArray()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val look = ChatFingerprint.lookFromHex(o.optString("look")) ?: continue
            val name = o.optString("file")
            if (name.isEmpty() || !File(dir(context), name).isFile) continue
            val emojis = o.optJSONArray("emojis") ?: JSONArray()
            items.add(Item(
                o.optString("id"), name, o.optLong("received"), o.optBoolean("isNew"), o.optBoolean("animated"),
                List(emojis.length()) { emojis.optString(it) }, look, o.optLong("size"),
            ))
        }
        val hidden = mutableListOf<ChatFingerprint.Print>()
        val hiddenList = root.optJSONArray("hidden") ?: JSONArray()
        for (i in 0 until hiddenList.length()) {
            val o = hiddenList.optJSONObject(i) ?: continue
            val look = ChatFingerprint.lookFromHex(o.optString("look")) ?: continue
            hidden.add(ChatFingerprint.Print(o.optString("sha"), look, o.optBoolean("animated")))
        }
        return State(items, hidden)
    }

    private fun save(context: Context, state: State) {
        val root = JSONObject()
            .put("items", JSONArray().apply {
                state.items.forEach {
                    put(JSONObject()
                        .put("id", it.id).put("file", it.file).put("received", it.received).put("isNew", it.isNew)
                        .put("animated", it.animated).put("emojis", JSONArray(it.emojis))
                        .put("look", ChatFingerprint.lookToHex(it.look)).put("size", it.size))
                }
            })
            .put("hidden", JSONArray().apply {
                state.hidden.forEach {
                    put(JSONObject().put("sha", it.sha).put("look", ChatFingerprint.lookToHex(it.look)).put("animated", it.animated))
                }
            })
        val file = AtomicFile(File(dir(context), INDEX))
        val out = file.startWrite()
        try {
            out.write(root.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun loadSeen(context: Context): LinkedHashSet<String> =
        runCatching { File(dir(context), SEEN).readLines().filter { it.isNotBlank() }.toCollection(LinkedHashSet()) }
            .getOrDefault(LinkedHashSet())

    private fun saveSeen(context: Context, seen: LinkedHashSet<String>) {
        val trimmed = seen.toList().takeLast(SEEN_CAP)
        File(dir(context), SEEN).writeText(trimmed.joinToString("\n"))
    }
}

/** Background check for newly received stickers; backs up if anything new was buffered. */
class ChatStickersWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        return try {
            val added = ChatStickers.scan(applicationContext)
            if (added > 0) BackupManager.get(applicationContext).backupIfSetUp()
            Result.success()
        } catch (e: Exception) {
            Log.w("ChatStickersWorker", "Background scan failed", e)
            Result.success()
        }
    }
}
