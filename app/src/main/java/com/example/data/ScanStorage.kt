package com.example.data

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ScanSummary(
    val id: String,
    val name: String,
    val lastModifiedMs: Long,
    val segmentCount: Int,
    val photoCount: Int,
    val totalSizeBytes: Long,
    val isSaf: Boolean,
    val pathOrUri: String,
)

/**
 * Abstraction over a directory (either standard File in default Documents/ScanCapture
 * or SAF DocumentFile chosen via Android Folder Picker) so recording, checking,
 * renaming, deleting, and ZIP export work seamlessly on both.
 */
interface DirHandle {
    val name: String
    val lastModifiedMs: Long
    val pathOrUri: String
    val isSaf: Boolean

    fun getOrCreateSubdir(name: String): DirHandle?
    fun findSubdir(name: String): DirHandle?
    fun listSubdirs(): List<DirHandle>
    fun listFileNames(): List<String>
    fun fileExists(fileName: String): Boolean
    fun fileSize(fileName: String): Long
    fun writeBytes(fileName: String, mimeType: String, bytes: ByteArray): Boolean
    fun writeText(fileName: String, mimeType: String, content: String): Boolean
    fun appendLine(fileName: String, mimeType: String, headerIfNew: String, line: String): Boolean
    fun readText(fileName: String): String?
    fun openInputStream(fileName: String): InputStream?
    fun openOutputStream(fileName: String, mimeType: String): OutputStream?
    fun renameTo(newName: String): Boolean
    fun deleteRecursively(): Boolean
    fun computeTotalSizeBytes(): Long
}

class FileDirHandle(val dir: File) : DirHandle {
    override val name: String get() = dir.name
    override val lastModifiedMs: Long get() = dir.lastModified()
    override val pathOrUri: String get() = dir.absolutePath
    override val isSaf: Boolean get() = false

    override fun getOrCreateSubdir(name: String): DirHandle? {
        val child = File(dir, name)
        if (!child.exists() && !child.mkdirs()) return null
        return FileDirHandle(child)
    }

    override fun findSubdir(name: String): DirHandle? {
        val child = File(dir, name)
        return if (child.exists() && child.isDirectory) FileDirHandle(child) else null
    }

    override fun listSubdirs(): List<DirHandle> {
        return dir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }
            ?.map { FileDirHandle(it) } ?: emptyList()
    }

    override fun listFileNames(): List<String> {
        return dir.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted() ?: emptyList()
    }

    override fun fileExists(fileName: String): Boolean {
        val f = File(dir, fileName)
        return f.exists() && f.isFile
    }

    override fun fileSize(fileName: String): Long {
        val f = File(dir, fileName)
        return if (f.exists() && f.isFile) f.length() else 0L
    }

    override fun writeBytes(fileName: String, mimeType: String, bytes: ByteArray): Boolean {
        return try {
            val target = File(dir, fileName)
            val tmp = File(dir, ".$fileName.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun writeText(fileName: String, mimeType: String, content: String): Boolean {
        return writeBytes(fileName, mimeType, content.toByteArray(Charsets.UTF_8))
    }

    override fun appendLine(
        fileName: String,
        mimeType: String,
        headerIfNew: String,
        line: String,
    ): Boolean {
        return try {
            val target = File(dir, fileName)
            val needsHeader = !target.exists() || target.length() == 0L
            target.appendText(
                if (needsHeader) "$headerIfNew\n$line\n" else "$line\n",
                Charsets.UTF_8,
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun readText(fileName: String): String? {
        return try {
            val f = File(dir, fileName)
            if (f.exists() && f.isFile) f.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    override fun openInputStream(fileName: String): InputStream? {
        return try {
            val f = File(dir, fileName)
            if (f.exists() && f.isFile) FileInputStream(f) else null
        } catch (_: Exception) {
            null
        }
    }

    override fun openOutputStream(fileName: String, mimeType: String): OutputStream? {
        return try {
            FileOutputStream(File(dir, fileName), false)
        } catch (_: Exception) {
            null
        }
    }

    override fun renameTo(newName: String): Boolean {
        val sanitized = sanitizeFolderName(newName)
        if (sanitized.isBlank()) return false
        val target = File(dir.parentFile ?: return false, sanitized)
        if (target.exists()) return false
        return dir.renameTo(target)
    }

    override fun deleteRecursively(): Boolean = dir.deleteRecursively()

    override fun computeTotalSizeBytes(): Long {
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }
}

class SafDirHandle(
    private val context: Context,
    private val doc: DocumentFile,
) : DirHandle {
    override val name: String get() = doc.name ?: "Scan"
    override val lastModifiedMs: Long get() = doc.lastModified()
    override val pathOrUri: String get() = doc.uri.toString()
    override val isSaf: Boolean get() = true

    // DocumentFile.findFile() lists the WHOLE folder and then asks the provider for the name
    // of every entry, one query each. Doing that before every photo/depth/CSV write made each
    // save slower as the folder filled up (the 500th photo cost ~500 extra queries per file),
    // which backs up the writer queue and drops photos on long scans. Instead, list the folder
    // once per handle and remember the files this handle creates.
    //
    // The cache is only trusted for names it contains; this handle is the only writer of its
    // folder while a scan is recording, and read paths (verify, ZIP, list) use fresh handles.
    private val childLock = Any()
    private var childFilesByName: HashMap<String, DocumentFile>? = null

    private fun cachedChildFilesLocked(): HashMap<String, DocumentFile> {
        childFilesByName?.let { return it }
        val map = HashMap<String, DocumentFile>()
        for (child in doc.listFiles()) {
            val childName = child.name ?: continue
            if (child.isFile) map[childName] = child
        }
        childFilesByName = map
        return map
    }

    private fun findOrCreateFile(fileName: String, mimeType: String): DocumentFile? {
        synchronized(childLock) {
            val cache = cachedChildFilesLocked()
            cache[fileName]?.let { return it }
            val created = doc.createFile(mimeType, fileName) ?: return null
            cache[fileName] = created
            return created
        }
    }

    private fun findCachedFile(fileName: String): DocumentFile? {
        synchronized(childLock) {
            return cachedChildFilesLocked()[fileName]
        }
    }

    override fun getOrCreateSubdir(name: String): DirHandle? {
        val existing = doc.findFile(name)
        if (existing != null && existing.isDirectory) {
            return SafDirHandle(context, existing)
        }
        val created = doc.createDirectory(name) ?: return null
        return SafDirHandle(context, created)
    }

    override fun findSubdir(name: String): DirHandle? {
        val existing = doc.findFile(name)
        return if (existing != null && existing.isDirectory) SafDirHandle(context, existing) else null
    }

    override fun listSubdirs(): List<DirHandle> {
        return doc.listFiles().filter { it.isDirectory }
            .sortedBy { it.name ?: "" }
            .map { SafDirHandle(context, it) }
    }

    override fun listFileNames(): List<String> {
        return doc.listFiles().filter { it.isFile }.mapNotNull { it.name }.sorted()
    }

    override fun fileExists(fileName: String): Boolean {
        return findCachedFile(fileName) != null
    }

    override fun fileSize(fileName: String): Long {
        return findCachedFile(fileName)?.length() ?: 0L
    }

    override fun writeBytes(fileName: String, mimeType: String, bytes: ByteArray): Boolean {
        return try {
            val target = findOrCreateFile(fileName, mimeType) ?: return false
            context.contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: return false
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun writeText(fileName: String, mimeType: String, content: String): Boolean {
        return writeBytes(fileName, mimeType, content.toByteArray(Charsets.UTF_8))
    }

    override fun appendLine(
        fileName: String,
        mimeType: String,
        headerIfNew: String,
        line: String,
    ): Boolean {
        return try {
            val existing = findCachedFile(fileName)
            val needsHeader = existing == null || existing.length() == 0L
            val target = existing ?: findOrCreateFile(fileName, mimeType) ?: return false
            val text = if (needsHeader) "$headerIfNew\n$line\n" else "$line\n"
            context.contentResolver.openOutputStream(target.uri, "wa")?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: return false
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun readText(fileName: String): String? {
        return openInputStream(fileName)?.use { it.bufferedReader(Charsets.UTF_8).readText() }
    }

    override fun openInputStream(fileName: String): InputStream? {
        return try {
            val f = findCachedFile(fileName) ?: return null
            context.contentResolver.openInputStream(f.uri)
        } catch (_: Exception) {
            null
        }
    }

    override fun openOutputStream(fileName: String, mimeType: String): OutputStream? {
        return try {
            val target = findOrCreateFile(fileName, mimeType) ?: return null
            context.contentResolver.openOutputStream(target.uri, "wt")
        } catch (_: Exception) {
            null
        }
    }

    override fun renameTo(newName: String): Boolean {
        val sanitized = sanitizeFolderName(newName)
        if (sanitized.isBlank()) return false
        return doc.renameTo(sanitized)
    }

    override fun deleteRecursively(): Boolean = doc.delete()

    override fun computeTotalSizeBytes(): Long {
        var total = 0L
        fun walk(d: DocumentFile) {
            for (child in d.listFiles()) {
                if (child.isDirectory) walk(child) else total += child.length()
            }
        }
        walk(doc)
        return total
    }
}

fun sanitizeFolderName(raw: String): String {
    return raw.trim()
        .replace(Regex("[/\\\\:*?\"<>|]"), "_")
        .replace(Regex("\\s+"), "_")
        .take(64)
}

class ScanStorageManager(private val context: Context) {

    fun getDefaultRootFile(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: File(context.filesDir, "Documents")
        val root = File(base, "ScanCapture")
        if (!root.exists()) root.mkdirs()
        return root
    }

    fun getRootHandle(saveFolderUri: String?): DirHandle {
        if (!saveFolderUri.isNullOrBlank()) {
            try {
                val uri = Uri.parse(saveFolderUri)
                val doc = DocumentFile.fromTreeUri(context, uri)
                if (doc != null && doc.exists() && doc.canWrite()) {
                    return SafDirHandle(context, doc)
                }
            } catch (_: Exception) {
                // Fall back to default Documents/ScanCapture folder
            }
        }
        return FileDirHandle(getDefaultRootFile())
    }

    fun createNewScanFolder(saveFolderUri: String?): DirHandle? {
        val root = getRootHandle(saveFolderUri)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return root.getOrCreateSubdir("scan_$stamp")
    }

    fun createSegmentFolder(scanDir: DirHandle, segmentIndex: Int): SegmentDirs? {
        val segName = String.format(Locale.US, "segment_%03d", segmentIndex)
        val segDir = scanDir.getOrCreateSubdir(segName) ?: return null
        val imagesDir = segDir.getOrCreateSubdir("images") ?: return null
        val depthDir = segDir.getOrCreateSubdir("depth") ?: return null
        val confidenceDir = segDir.getOrCreateSubdir("confidence") ?: return null
        return SegmentDirs(
            segmentIndex = segmentIndex,
            segmentName = segName,
            segmentDir = segDir,
            imagesDir = imagesDir,
            depthDir = depthDir,
            confidenceDir = confidenceDir,
        )
    }

    suspend fun listScans(saveFolderUri: String?): List<ScanSummary> = withContext(Dispatchers.IO) {
        val root = getRootHandle(saveFolderUri)
        root.listSubdirs()
            .filter { dir ->
                // Include scan folders containing segments or created by Scan Capture
                dir.listSubdirs().any { it.name.startsWith("segment_") } ||
                    dir.name.startsWith("scan_") ||
                    dir.fileExists("transforms.json")
            }
            .map { scanDir ->
                val segments = scanDir.listSubdirs().filter { it.name.startsWith("segment_") }
                var photoCount = 0
                if (segments.isNotEmpty()) {
                    for (seg in segments) {
                        val images = seg.findSubdir("images")
                        photoCount += images?.listFileNames()?.count {
                            it.endsWith(".jpg", ignoreCase = true)
                        } ?: 0
                    }
                } else {
                    photoCount = scanDir.findSubdir("images")?.listFileNames()?.count {
                        it.endsWith(".jpg", ignoreCase = true)
                    } ?: 0
                }
                ScanSummary(
                    id = scanDir.pathOrUri,
                    name = scanDir.name,
                    lastModifiedMs = scanDir.lastModifiedMs,
                    segmentCount = segments.size.coerceAtLeast(1),
                    photoCount = photoCount,
                    totalSizeBytes = scanDir.computeTotalSizeBytes(),
                    isSaf = scanDir.isSaf,
                    pathOrUri = scanDir.pathOrUri,
                )
            }
            .sortedByDescending { it.lastModifiedMs }
    }

    fun findScanDir(saveFolderUri: String?, scanName: String): DirHandle? {
        return getRootHandle(saveFolderUri).findSubdir(scanName)
    }

    suspend fun getMostRecentScanDir(saveFolderUri: String?): DirHandle? =
        withContext(Dispatchers.IO) {
            val root = getRootHandle(saveFolderUri)
            root.listSubdirs()
                .filter { dir ->
                    dir.listSubdirs().any { it.name.startsWith("segment_") } ||
                        dir.fileExists("transforms.json")
                }
                .maxByOrNull { it.lastModifiedMs }
        }

    suspend fun exportScanToZip(scanDir: DirHandle, outputStream: OutputStream): Boolean =
        withContext(Dispatchers.IO) {
            try {
                ZipOutputStream(outputStream.buffered()).use { zos ->
                    // Photos and depth PNGs are already compressed; fastest level keeps the
                    // export quick while still shrinking the CSV/JSON/PLY text files.
                    zos.setLevel(Deflater.BEST_SPEED)
                    zipDirectoryRecursive(scanDir, scanDir.name, zos)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

    private fun zipDirectoryRecursive(dir: DirHandle, prefix: String, zos: ZipOutputStream) {
        val buffer = ByteArray(16 * 1024)
        for (fileName in dir.listFileNames()) {
            dir.openInputStream(fileName)?.use { input ->
                zos.putNextEntry(ZipEntry("$prefix/$fileName"))
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    zos.write(buffer, 0, read)
                }
                zos.closeEntry()
            }
        }
        for (sub in dir.listSubdirs()) {
            zipDirectoryRecursive(sub, "$prefix/${sub.name}", zos)
        }
    }

    fun getAvailableStorageBytes(): Long {
        return try {
            val dir = getDefaultRootFile()
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        } catch (_: Exception) {
            0L
        }
    }
}

data class SegmentDirs(
    val segmentIndex: Int,
    val segmentName: String,
    val segmentDir: DirHandle,
    val imagesDir: DirHandle,
    val depthDir: DirHandle,
    val confidenceDir: DirHandle,
)
