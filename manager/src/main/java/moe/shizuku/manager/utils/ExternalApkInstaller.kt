package moe.shizuku.manager.utils

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.ParcelFileDescriptor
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

    private suspend fun awaitResumedActivity(): Activity = resumed.mapNotNull { activities ->
        activities.lastOrNull { !it.isFinishing && !it.isDestroyed }
    }.first()

    fun pruneStaleHandoffs(context: Context) {
        val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
        context.cacheDir.listFiles()?.forEach { file ->
            // Each path is unique. Release publishes the refreshed timestamp by removing
            // the file from the concurrent set, so always check ownership before reading it.
            if (file.name.startsWith("installer-handoff-") && file !in retained &&
                file.lastModified() < cutoff && file.isFile
            ) {
                // A chooser or confirmation screen can outlive the grace period. Check the
                // actual grant, including after process restart, before removing the snapshot.
                runCatching { if (!hasReader(context, file)) file.delete() }
            }
        }
    }

    private fun hasReader(context: Context, file: File): Boolean {
        val types = if (file.extension == "apk") listOf(APK) else splitTypes[file.extension] ?: return false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return types.any { type ->
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            context.packageManager.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY).any { match ->
                val uid = match.activityInfo.applicationInfo.uid
                context.checkUriPermission(uri, -1, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED
            }
        }
    }

    // An APK can contain other APKs as assets. Check the entire directory for the outer
    // manifest, including after entry 256. getEntry may also match AndroidManifest.xml/.
    // An ordinary .apk download must never install an embedded package in its place.
    suspend fun format(zip: ZipFile, suffix: String): String? {
        val job = currentCoroutineContext()
        var containsApk = false
        var bundletool = false
        for ((index, entry) in zip.entries().asSequence().withIndex()) {
            job.ensureActive()
            if (entry.isDirectory) continue
            if (entry.name == "AndroidManifest.xml") return "apk"
            if (entry.name == "toc.pb") bundletool = true
            // Looking up the directory must not expand which unnamed archives may be unpacked.
            if ((index < AppInstall.MAX_PROBE_ENTRIES || suffix in splitTypes) &&
                entry.name.endsWith(".apk", ignoreCase = true)
            ) containsApk = true
        }
        if (!containsApk || suffix == "apk") return null
        // An unnamed bundle is safe to unpack locally, but has no reliable external MIME type.
        return if (bundletool) "apks" else suffix.takeIf(splitTypes::containsKey) ?: "bundle"
    }

    fun catalogSource(url: String): Source {
        // Query strings and fragments can name a different APK. Let the archive probe
        // identify downloads whose path has no package extension.
        val name = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        return Source(name.ifBlank { "package" })
    }

    // A picker selection and a catalog download own exactly one copy. Keep ownership here
    // even if the caller is cancelled while the provider returns to the main dispatcher.
    class Source(val name: String) {
        private val suffix = name.substringAfterLast('.', "").lowercase()
        private var staged: String? = null
        private var format: String? = null
        private var handedOff = false
        var cached: File? = null
            private set
        val target get() = staged ?: name
        val allowedBySettings get() = ShizukuSettings.getUseDefaultPackageHandler() &&
            (suffix !in splitTypes || ShizukuSettings.getUseDefaultHandlerForSplits())
        val eligible get() = ShizukuSettings.getUseDefaultPackageHandler() &&
            (format == "apk" || (format in splitTypes && ShizukuSettings.getUseDefaultHandlerForSplits()))

        suspend fun prepare(context: Context, read: suspend (suspend (InputStream) -> Unit) -> Unit) {
            // Keep direct shell staging when disabled. A second copy can exhaust the data volume.
            if (allowedBySettings) {
                try {
                    read { cache(context, it) }
                    return
                } catch (_: CacheFailure) {
                    // Only a cache write failure warrants reopening the source in the shell workspace.
                    currentCoroutineContext().ensureActive()
                }
            }
            read { staged = AppInstall.stage(it, name) }
        }

        suspend fun cache(context: Context, input: InputStream, size: Long? = null): File {
            val dir = context.cacheDir
            pruneStaleHandoffs(context)
            if (size != null && (size <= 0 || size >= dir.usableSpace)) throw IOException("Package does not fit in cache")
            val temp = write { File.createTempFile("installer-handoff-", ".tmp", dir) }
            retained.add(temp)
            try {
                write { temp.outputStream() }.use { out ->
                    AppInstall.copyPackage(input, size) { bytes, count -> write { out.write(bytes, 0, count) } }
                }
                val kind = try {
                    ZipFile(temp).use { format(it, suffix) }
                } catch (_: IOException) {
                    null
                }
                // Preserve the original suffix for a damaged ZIP with readable local entries.
                val ext = when (kind) {
                    "bundle" -> "apks" // An unnamed bundle is only eligible for the built-in installer.
                    null -> suffix.takeIf { it == "apk" || it in splitTypes } ?: "bin"
                    else -> kind
                }
                val file = File(dir, "${temp.nameWithoutExtension}.$ext")
                currentCoroutineContext().ensureActive()
                retained.add(file)
                try {
                    if (!temp.renameTo(file)) throw CacheFailure(IOException("Could not name the cached package"))
                    cached = file
                } finally {
                    if (cached !== file) retained.remove(file)
                }
                format = kind
                return file
            } finally {
                retained.remove(temp)
                if (cached == null) temp.delete()
            }
        }

        suspend fun dispatch(): Boolean {
            if (!eligible) return false
            val activity = awaitResumedActivity()
            // Settings can change while an in-app update waits for the foreground.
            if (!eligible) return false
            return try {
                open(activity, checkNotNull(cached))
                handedOff = true
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }

        // Preview, external dispatch and the shell fallback all use the same bytes. Stage a
        // cached file only for a built-in install, removing the extra copy after that attempt.
        suspend fun install(options: AppInstall.Options, onOutput: (String) -> Unit = {}) =
            withContext(Dispatchers.IO) {
                val file = cached ?: return@withContext AppInstall.install(target, options, onOutput)
                // Extract directly from the preview copy. Only the resulting APKs need
                // shell paths, and another complete archive can exhaust the data volume.
                if (file.extension in splitTypes) {
                    return@withContext AppInstall.install(file.path, options, onOutput) {
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    }
                }
                if (format == "apk" && file.usableSpace <= file.length()) {
                    val result = AppInstall.installStream(file, AppInstall.flags(options))
                    onOutput(result.output)
                    return@withContext result
                }
                val path = file.inputStream().use { AppInstall.stage(it, file.name) }
                try {
                    AppInstall.install(path, options, onOutput)
                } finally {
                    AppInstall.removeStaged(path)
                }
            }

        fun release() {
            cached?.let { file ->
                retained.remove(file)
                if (!handedOff) file.delete()
            }
            staged?.let(AppInstall::removeStaged)
        }
    }

    private class CacheFailure(cause: IOException) : IOException(cause)

    private inline fun <T> write(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw CacheFailure(e)
    }

    private fun open(activity: Activity, apk: File) {
        // Android can silently reject background launches. Wait for the manager UI and
        // restart the retention window immediately before granting temporary read access.
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        val view = Intent(Intent.ACTION_VIEW).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!apk.setLastModified(System.currentTimeMillis())) throw ActivityNotFoundException()
        if (apk.extension == "apk") {
            val intent = view.setDataAndType(uri, APK)
            val pm = activity.packageManager
            val matches = pm.queryIntentActivities(
                intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER
            )
            val targets = matches.mapNotNull { match ->
                val info = usableInfo(activity, match) ?: return@mapNotNull null
                val filter = match.filter ?: return@mapNotNull null
                val types = (0 until filter.countDataTypes()).map(filter::getDataType)
                // Never hand an APK to a generic wildcard viewer. Require an explicit APK filter
                // or the install action that marks a package installer.
                if (APK !in types && !filter.hasAction(Intent.ACTION_INSTALL_PACKAGE)) return@mapNotNull null
                val component = ComponentName(info.packageName, info.name)
                component to Intent(intent).setComponent(component)
            }.toMap()
            if (targets.isEmpty()) throw ActivityNotFoundException()
            // Keep the implicit intent when every match declares APK handling so Android's
            // default installer applies directly without a chooser wrapper.
            if (targets.size == matches.size) {
                activity.startActivity(intent)
            } else {
                val direct = targets[preferred(pm, intent, matches)] ?: targets.values.singleOrNull()
                if (direct != null) activity.startActivity(direct)
                else startChooser(activity, targets.values.toList())
            }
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
                val info = usableInfo(activity, match) ?: continue
                val filter = match.filter ?: continue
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
        startChooser(activity, candidates)
    }

    private fun usableInfo(activity: Activity, match: ResolveInfo) = match.activityInfo?.takeIf { info ->
        info.exported && info.packageName != activity.packageName &&
            (info.permission == null || activity.checkSelfPermission(info.permission) == PackageManager.PERMISSION_GRANTED)
    }

    private fun startChooser(activity: Activity, candidates: List<Intent>) {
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
