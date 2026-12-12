package moe.shizuku.manager.utils

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.install.AppInstall

/** A successful handoff only means ACTION_VIEW was dispatched. The handler may read the file later. */
internal object ExternalApkInstaller {
    private const val APK = "application/vnd.android.package-archive"
    private val splitTypes = mapOf(
        "apks" to listOf("application/x-apks"),
        "apkm" to listOf("application/vnd.apkm", "application/x-apkm"),
        "xapk" to listOf("application/xapk-package-archive", "application/x-xapk")
    )
    private val retained = ConcurrentHashMap.newKeySet<File>()

    private val resumed = MutableStateFlow<Set<Activity>>(emptySet())

    // Only the manager UI can resume a handoff. A permission prompt must not open the installer.
    fun setResumed(activity: Activity, active: Boolean) {
        if (active) resumed.value += activity else resumed.value -= activity
    }

    suspend fun awaitResumedActivity(): Activity = resumed.mapNotNull { activities ->
        activities.lastOrNull { !it.isFinishing && !it.isDestroyed }
    }.first()

    fun pruneStaleHandoffs(context: Context) {
        val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
        context.cacheDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("installer-handoff-") &&
                file.lastModified() < cutoff && file !in retained && file.isFile
            ) file.delete()
        }
    }

    // An APK can contain other APKs as assets. Check the entire directory for the outer
    // manifest, including after entry 256. getEntry may also match AndroidManifest.xml/.
    // An ordinary .apk download must never install an embedded package in its place.
    suspend fun format(zip: ZipFile, suffix: String): String? {
        val job = currentCoroutineContext()
        var containsApk = false
        var bundletool = false
        for (entry in zip.entries()) {
            job.ensureActive()
            if (entry.isDirectory) continue
            if (entry.name == "AndroidManifest.xml") return "apk"
            if (entry.name == "toc.pb") bundletool = true
            if (entry.name.endsWith(".apk", ignoreCase = true)) containsApk = true
        }
        if (!containsApk || suffix == "apk") return null
        // An unnamed bundle is safe to unpack locally, but has no reliable external MIME type.
        return if (bundletool) "apks" else suffix.takeIf(splitTypes::containsKey) ?: "bundle"
    }

    class Snapshot(val file: File, private val format: String?, private val installName: String = file.name) {
        private var handedOff = false
        val eligible get() = ShizukuSettings.getUseDefaultPackageHandler() &&
            (format == "apk" || (format in splitTypes && ShizukuSettings.getUseDefaultHandlerForSplits()))

        suspend fun dispatch(): Boolean {
            if (!eligible) return false
            return try {
                open(awaitResumedActivity(), file)
                handedOff = true
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }

        // Preview, external dispatch and the shell fallback all use the same bytes.
        suspend fun install(options: AppInstall.Options, onOutput: (String) -> Unit = {}) =
            withContext(Dispatchers.IO) {
                val path = file.inputStream().use { AppInstall.stage(it, installName) }
                try {
                    AppInstall.install(path, options, onOutput)
                } finally {
                    AppInstall.removeStaged(path)
                }
            }

        fun release() {
            if (!handedOff) file.delete()
            retained.remove(file)
        }
    }

    // Cache only a local copy the user can preview and hand off. A content provider may
    // return different bytes on a second open. Only a cache write error warrants restaging.
    class CacheFailure(cause: IOException) : IOException(cause)

    private inline fun <T> write(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw CacheFailure(e)
    }

    suspend fun snapshot(context: Context, name: String, input: InputStream, size: Long? = null): Snapshot {
        if (size != null && (size <= 0 || size >= context.cacheDir.usableSpace)) {
            throw CacheFailure(IOException("Package does not fit in cache"))
        }
        val suffix = name.substringAfterLast('.', "").lowercase()
        val temp = write { File.createTempFile("installer-handoff-", ".tmp", context.cacheDir) }
        retained.add(temp)
        try {
            val job = currentCoroutineContext()
            write { temp.outputStream() }.use { out ->
                val buffer = ByteArray(256 * 1024)
                var copied = 0L
                while (true) {
                    job.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    if (size != null && copied > size) throw IOException("Package grew during copy")
                    write { out.write(buffer, 0, count) }
                }
                if (copied == 0L || (size != null && copied != size)) throw IOException("Incomplete package")
            }
            val format = try { ZipFile(temp).use { format(it, suffix) } } catch (_: IOException) { null }
            val ext = when (format) {
                "bundle" -> "apks" // Shell-only, even when metadata exceeds the streaming probe limit.
                null -> suffix.takeIf { it == "apk" || it in splitTypes } ?: "bin"
                else -> format
            }
            val file = File(temp.parentFile, "${temp.nameWithoutExtension}.$ext")
            job.ensureActive()
            if (!temp.renameTo(file)) return Snapshot(temp, null, file.name)
            retained.add(file)
            retained.remove(temp)
            return Snapshot(file, format)
        } catch (t: Throwable) {
            temp.delete()
            retained.remove(temp)
            throw t
        }
    }

    private fun open(activity: Activity, apk: File) {
        // Android can silently reject background launches. Wait for the manager UI and
        // restart the retention window immediately before granting temporary read access.
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        val view = Intent(Intent.ACTION_VIEW).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!apk.setLastModified(System.currentTimeMillis())) throw ActivityNotFoundException()
        if (apk.extension == "apk") {
            // An implicit intent lets Android apply the user's current preferred installer.
            activity.startActivity(view.setDataAndType(uri, APK))
            return
        }

        // Some APK installers declare only a wildcard for split archives. Offer the selected
        // installer in the chooser in that case, but never include generic wildcard viewers.
        val pm = activity.packageManager
        val apkUri = uri.buildUpon().path("${uri.path?.substringBeforeLast('/')}/package.apk").build()
        val apkIntent = Intent(view).setDataAndType(apkUri, APK)
        val apkHandler = preferred(pm, apkIntent, pm.queryIntentActivities(apkIntent, PackageManager.MATCH_DEFAULT_ONLY))
        val choices = mutableMapOf<ComponentName, Intent>()
        val defaults = mutableSetOf<ComponentName>()
        var wildcard: Intent? = null
        for (type in splitTypes[apk.extension].orEmpty()) {
            val intent = Intent(view).setDataAndType(uri, type)
            val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER
            val matches = pm.queryIntentActivities(intent, flags)
            val resolved = preferred(pm, intent, matches)
            for (match in matches) {
                val info = match.activityInfo ?: continue
                val filter = match.filter ?: continue
                if (!info.exported || info.packageName == activity.packageName) continue
                if (info.permission != null && activity.checkSelfPermission(info.permission) != PackageManager.PERMISSION_GRANTED) continue
                val types = (0 until filter.countDataTypes()).map(filter::getDataType)
                val path = (0 until filter.countDataPaths()).any {
                    val pattern = filter.getDataPath(it)
                    pattern.path.endsWith(".${apk.extension}", true) && pattern.match(uri.path.orEmpty())
                }
                val component = ComponentName(info.packageName, info.name)
                val target = Intent(intent).setComponent(component)
                if (type in types || path) {
                    choices.putIfAbsent(component, target)
                    if (component == resolved && matches.size > 1) defaults.add(component)
                } else if (component == apkHandler && APK in types && filter.hasAction(Intent.ACTION_INSTALL_PACKAGE)) {
                    wildcard = target
                }
            }
        }
        val direct = choices[defaults.singleOrNull()] ?: choices[apkHandler]
        if (direct != null) return activity.startActivity(direct)
        wildcard?.let { choices.putIfAbsent(requireNotNull(it.component), it) }
        val candidates = choices.values.toList()
        if (candidates.isEmpty()) throw ActivityNotFoundException()
        if (candidates.size == 1 && wildcard == null) return activity.startActivity(candidates.first())
        activity.startActivity(Intent.createChooser(candidates.first(), null)
            .putExtra(Intent.EXTRA_ALTERNATE_INTENTS, candidates.drop(1).toTypedArray()))
    }

    private fun preferred(pm: PackageManager, intent: Intent, matches: List<ResolveInfo>): ComponentName? {
        // A higher priority can win resolution without the user having chosen a default.
        val first = matches.firstOrNull() ?: return null
        val second = matches.getOrNull(1)
        if (second != null && (first.priority != second.priority ||
                first.preferredOrder != second.preferredOrder || first.isDefault != second.isDefault)
        ) return null
        return intent.resolveActivity(pm)
    }
}
