package com.kaeni.assistant.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * External model vault (0.14.5).
 *
 * The user's complaint, verbatim: every uninstall/reinstall wiped
 * the in-app downloads, so he re-downloaded ~1.6 GB each time and
 * burned his data bundle and storage. The fix is NOT Wi-Fi-only
 * (he rejected that): the big files live in a folder HE picks once
 * through SAF, outside app data, so uninstalling Kaeni leaves them
 * untouched. After a reinstall he picks the same folder once and
 * everything restores locally — zero network.
 *
 * Rules:
 *  - A valid internal file is never re-downloaded or re-copied.
 *  - A valid vault file is imported instead of downloaded.
 *  - Copies verify size and, where pinned, SHA-256 before the
 *    destination is accepted; a corrupt copy never replaces a
 *    good file.
 *  - One model download at a time across the whole app.
 *  - If a server ignores a Range resume, the partial file is kept
 *    and the attempt fails instead of truncating and re-downloading
 *    from zero (that silent restart was pure bundle waste).
 */
object ModelVault {

    data class Spec(
        val id: String,
        val label: String,
        val internalRel: String,
        val vaultName: String,
        val minBytes: Long,
        val maxBytes: Long,
        val sha256: String? = null
    ) {
        fun sizeOk(bytes: Long): Boolean = bytes in minBytes..maxBytes
    }

    val SPECS: List<Spec> = listOf(
        Spec(
            id = "masry", label = "المخ المصري",
            internalRel = "models/masrygpt-chat-1.5b-q4_k_m.gguf",
            vaultName = "masrygpt-chat-1.5b-q4_k_m.gguf",
            minBytes = 986_049_280L, maxBytes = 986_049_280L,
            sha256 = "69fd9b27171cfea3f8f3001f6645c59c97b52e86d02e3ce80d80263c7d8af752"
        ),
        Spec(
            id = "small", label = "المخ الصغير",
            internalRel = "models/qwen2.5-0.5b-instruct-q8.task",
            vaultName = "qwen2.5-0.5b-instruct-q8.task",
            minBytes = 500_000_000L, maxBytes = 600_000_000L,
            sha256 = "e608953f169aeb1bd7b9155fec2559825e08453fc209b84eda3a781ed0452fd2"
        ),
        Spec(
            id = "midad", label = "السماع الأوفلاين",
            internalRel = "models/midad/midad.q4.onnx",
            vaultName = "midad.q4.onnx",
            minBytes = 65_000_000L, maxBytes = 82_000_000L
        ),
        Spec(
            id = "midad-tokenizer", label = "قاموس السماع",
            internalRel = "models/midad/tokenizer.model",
            vaultName = "midad-tokenizer.model",
            minBytes = 50_000L, maxBytes = 2_000_000L
        ),
        Spec(
            id = "voice", label = "الصوت المصري",
            internalRel = "tiny-voca/model.onnx",
            vaultName = "tiny-voca-model.onnx",
            minBytes = 27_285_164L, maxBytes = 27_285_164L,
            sha256 = "f3099dc042bfb9c66d0f61802c23e11c0f601102c618a751deb3dee4e8716a64"
        )
    )

    fun spec(id: String): Spec = SPECS.first { it.id == id }

    // ---- one download at a time, app-wide -------------------------

    private val downloadMutex = Mutex()

    /** Runs [block] as the app's single model download. A second
     *  download pressed while one runs fails immediately instead
     *  of doubling the bundle drain. */
    suspend fun <T> withSingleDownload(block: suspend () -> T): T {
        if (!downloadMutex.tryLock()) {
            throw IllegalStateException(
                "فيه تحميل شغال أصلاً، استنى يخلص أو وقّفه الأول " +
                    "عشان ما نسحبش من الباقة مرتين."
            )
        }
        try {
            return block()
        } finally {
            downloadMutex.unlock()
        }
    }

    val downloadRunning: Boolean get() = downloadMutex.isLocked

    // ---- pure policy (unit-tested) --------------------------------

    enum class RangeDecision { APPEND, START_FRESH, KEEP_PART_AND_FAIL }

    /** What to do with a .part of [existing] bytes when the server
     *  answered [code] to a Range request. The old behaviour on a
     *  200 (range ignored) truncated the partial and re-downloaded
     *  everything — the exact waste the user reported. */
    fun rangeDecision(existing: Long, code: Int): RangeDecision = when {
        existing <= 0L -> RangeDecision.START_FRESH
        code == 206 -> RangeDecision.APPEND
        else -> RangeDecision.KEEP_PART_AND_FAIL
    }

    fun remainingBytes(total: Long, existing: Long): Long =
        (total - existing).coerceAtLeast(0L)

    fun formatMb(bytes: Long): String {
        val mb = bytes / 1_000_000.0
        return if (mb >= 100) "حوالي ${mb.toInt()} ميجا"
        else "حوالي ${"%.0f".format(mb)} ميجا"
    }

    fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(file: File): String = file.inputStream().buffered().use { sha256(it) }

    /** True when [file] is a complete, verified copy for [spec]. */
    fun isValid(spec: Spec, file: File): Boolean {
        if (!file.isFile || !spec.sizeOk(file.length())) return false
        val pinned = spec.sha256 ?: return true
        return sha256(file).equals(pinned, ignoreCase = true)
    }

    /**
     * Copies [openSource] to [target] through a .part file and only
     * accepts it after size/hash verification. An already-valid
     * target is left untouched (returns false = nothing copied).
     * A corrupt source never replaces a good target.
     */
    fun copyVerified(
        spec: Spec,
        target: File,
        sourceBytes: Long,
        openSource: () -> InputStream
    ): Boolean {
        if (isValid(spec, target)) return false
        if (!spec.sizeOk(sourceBytes)) {
            throw IllegalStateException(
                "نسخة ${spec.label} اللي في المجلد الخارجي حجمها مش سليم، مش هستخدمها."
            )
        }
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".vault-part")
        openSource().buffered().use { input ->
            part.outputStream().buffered().use { output -> input.copyTo(output) }
        }
        if (!isValid(spec, part)) {
            part.delete()
            throw IllegalStateException(
                "نسخة ${spec.label} اللي في المجلد الخارجي مش سليمة (الحجم أو البصمة)، مش هستخدمها."
            )
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        return true
    }

    /** Writes [source] to [openDest] only when the vault copy is
     *  missing/invalid; returns false when already vaulted. */
    fun exportVerified(
        spec: Spec,
        source: File,
        vaultBytes: Long?,
        vaultSha256: (() -> String)?,
        openDest: () -> OutputStream
    ): Boolean {
        if (!isValid(spec, source)) return false
        if (vaultBytes != null && spec.sizeOk(vaultBytes)) {
            val pinned = spec.sha256
            if (pinned == null) return false
            if (vaultSha256 != null &&
                vaultSha256().equals(pinned, ignoreCase = true)
            ) return false
        }
        openDest().buffered().use { output ->
            source.inputStream().buffered().use { it.copyTo(output) }
        }
        return true
    }

    // ---- SAF vault folder -----------------------------------------

    private const val PREFS = "kaeni_model_vault"
    private const val KEY_TREE_URI = "tree_uri"

    fun vaultUri(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)?.let { Uri.parse(it) }

    fun setVaultUri(context: Context, uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_TREE_URI, uri.toString()).apply()
    }

    private fun treeDocId(uri: Uri): String =
        DocumentsContract.getTreeDocumentId(uri)

    private fun children(context: Context, tree: Uri): List<Pair<String, String>> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            tree, treeDocId(tree)
        )
        val out = mutableListOf<Pair<String, String>>()
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            ),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                out += cursor.getString(0) to (cursor.getString(1) ?: "")
            }
        }
        return out
    }

    private fun findDoc(context: Context, tree: Uri, name: String): Uri? {
        val docId = children(context, tree)
            .firstOrNull { it.second == name }?.first ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(tree, docId)
    }

    private fun docSize(context: Context, doc: Uri): Long {
        context.contentResolver.query(
            doc,
            arrayOf(DocumentsContract.Document.COLUMN_SIZE),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getLong(0)
            }
        }
        return -1L
    }

    data class VaultReport(
        val imported: List<String>,
        val exported: List<String>,
        val alreadyOk: List<String>,
        val missing: List<String>,
        val errors: List<String>
    ) {
        fun summary(): String {
            val parts = mutableListOf<String>()
            if (imported.isNotEmpty()) {
                parts += "استرجعت من المجلد الخارجي من غير نت: ${imported.joinToString("، ")}"
            }
            if (exported.isNotEmpty()) {
                parts += "حفظت في المجلد الخارجي: ${exported.joinToString("، ")}"
            }
            if (alreadyOk.isNotEmpty()) {
                parts += "موجود وسليم: ${alreadyOk.joinToString("، ")}"
            }
            if (missing.isNotEmpty()) {
                parts += "لسه مش موجود: ${missing.joinToString("، ")}"
            }
            if (errors.isNotEmpty()) parts += errors.joinToString("\n")
            return parts.joinToString("\n").ifBlank { "مفيش حاجة تتعمل." }
        }
    }

    /** Imports one model from the vault if present. Returns true
     *  when the internal file is valid afterwards without network. */
    fun importOne(context: Context, spec: Spec): Boolean {
        val target = File(context.filesDir, spec.internalRel)
        if (isValid(spec, target)) return true
        val tree = vaultUri(context) ?: return false
        val doc = findDoc(context, tree, spec.vaultName) ?: return false
        return runCatching {
            copyVerified(spec, target, docSize(context, doc)) {
                context.contentResolver.openInputStream(doc)
                    ?: throw IllegalStateException("مش قادر أفتح ملف المجلد الخارجي")
            }
            isValid(spec, target)
        }.getOrDefault(false)
    }

    /** Exports one internal model to the vault (no-op when the
     *  vault copy is already valid or no folder was chosen). */
    fun exportOne(context: Context, spec: Spec): Boolean {
        val tree = vaultUri(context) ?: return false
        val source = File(context.filesDir, spec.internalRel)
        if (!isValid(spec, source)) return false
        return runCatching {
            val existing = findDoc(context, tree, spec.vaultName)
            val existingSize = existing?.let { docSize(context, it) }
            exportVerified(
                spec = spec,
                source = source,
                vaultBytes = existingSize,
                vaultSha256 = existing?.let { doc ->
                    {
                        context.contentResolver.openInputStream(doc)
                            ?.buffered()?.use { sha256(it) } ?: ""
                    }
                }
            ) {
                val doc = existing ?: DocumentsContract.createDocument(
                    context.contentResolver,
                    DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId(tree)),
                    "application/octet-stream",
                    spec.vaultName
                ) ?: throw IllegalStateException("مش قادر أنشئ ملف في المجلد الخارجي")
                context.contentResolver.openOutputStream(doc, "wt")
                    ?: throw IllegalStateException("مش قادر أكتب في المجلد الخارجي")
            }
        }.getOrDefault(false)
    }

    /** Full sync: import what the vault has, export what the app
     *  has. Run after picking the folder and before any uninstall
     *  the user plans. Never touches the network. */
    fun syncAll(context: Context): VaultReport {
        val imported = mutableListOf<String>()
        val exported = mutableListOf<String>()
        val ok = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val errors = mutableListOf<String>()
        if (vaultUri(context) == null) {
            return VaultReport(
                imported, exported, ok, missing,
                listOf("اختار مجلد التحميلات الخارجي الأول.")
            )
        }
        for (spec in SPECS) {
            val target = File(context.filesDir, spec.internalRel)
            try {
                val wasValid = isValid(spec, target)
                if (!wasValid && importOne(context, spec)) {
                    imported += spec.label
                    continue
                }
                if (isValid(spec, target)) {
                    if (exportOne(context, spec)) exported += spec.label
                    else ok += spec.label
                } else {
                    missing += spec.label
                }
            } catch (e: Throwable) {
                errors += "${spec.label}: ${e.localizedMessage ?: "مشكلة"}"
            }
        }
        return VaultReport(imported, exported, ok, missing, errors)
    }

    /** Bytes still to download for [spec] given its .part file. */
    fun partBytes(context: Context, spec: Spec): Long {
        val target = File(context.filesDir, spec.internalRel)
        val part = File(target.parentFile, target.name + ".part")
        return if (part.isFile) part.length() else 0L
    }
}
