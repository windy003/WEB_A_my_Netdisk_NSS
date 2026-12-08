package com.netdisk.app.storage

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import java.io.File

/**
 * Opening helper for downloaded files that are meant to be viewed in a browser
 * (MHTML archives and plain-text files).
 *
 * Android's system "open with" list is built by the OEM resolver, and on a few
 * ROMs (notably some Samsung builds) it only shows the system browser, ignoring
 * the other browsers that are installed. Because the list itself is controlled
 * by the system, adding EXTRA_INITIAL_INTENTS is not enough there.
 *
 * So this helper can also show its own browser picker, built from the installed
 * browsers that handle plain http/https links. Every browser registers for
 * those, which sidesteps the per-device per-MIME intent-filter differences.
 */
object BrowserOpenHelper {

    private const val TAG = "BrowserOpenHelper"

    // The normal resolver query keeps the historical wildcard type, so devices
    // that already show every browser keep behaving exactly as before.
    private const val BASE_MIME = "*/*"
    private const val MHTML_MIME = "multipart/related"
    private const val TEXT_MIME = "text/plain"

    data class BrowserOption(val label: String, val component: ComponentName)

    /** True for files the app hands to a browser after downloading. */
    fun opensInBrowser(filename: String): Boolean {
        return when (extensionOf(filename)) {
            "mhtml", "mht", "txt" -> true
            else -> false
        }
    }

    /** The MIME type used when opening [filename] in a browser. */
    fun browserMimeType(filename: String): String {
        return if (extensionOf(filename) == "mhtml" || extensionOf(filename) == "mht") {
            MHTML_MIME
        } else {
            TEXT_MIME
        }
    }

    /** Creates a system chooser for a local file that opens in a browser. */
    fun createChooser(context: Context, file: File, title: String = "选择打开方式"): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        return createChooserForUri(context, uri, title, browserMimeType(file.name))
    }

    /** Creates a system chooser for an already-built content [uri]. */
    fun createChooserForUri(
        context: Context,
        uri: Uri,
        title: String = "选择打开方式",
        mimeType: String = MHTML_MIME
    ): Intent {
        // Keep the historical wildcard base type for MHTML; for other types let
        // the system list only the apps that handle that type.
        val baseType = if (mimeType == MHTML_MIME) BASE_MIME else mimeType
        val baseIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, baseType)
            clipData = ClipData.newRawUri("file", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val matchedPackages = queryPackages(context.packageManager, baseIntent)
        val initialIntents = findFallbackBrowsers(context, uri, matchedPackages, mimeType)

        return Intent.createChooser(baseIntent, title).apply {
            if (initialIntents.isNotEmpty()) {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, initialIntents)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Shows an in-app browser picker. Returns false when no browser could be
     * found (or the activity is no longer visible), so the caller can fall back
     * to [createChooser].
     */
    fun showPicker(activity: Activity, file: File, title: String = "选择浏览器打开"): Boolean {
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            file
        )
        return showPickerForUri(activity, uri, title, browserMimeType(file.name))
    }

    fun showPickerForUri(
        activity: Activity,
        uri: Uri,
        title: String = "选择浏览器打开",
        mimeType: String = MHTML_MIME
    ): Boolean {
        if (activity.isFinishing || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)) {
            return false
        }

        val browsers = queryBrowsers(activity)
        Log.d(TAG, "showPicker: browsers = ${browsers.map { it.component.packageName }}")
        if (browsers.isEmpty()) return false

        val labels = browsers.map { it.label }.toMutableList()
        labels.add("系统打开方式…")

        return try {
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(labels.toTypedArray()) { dialog, which ->
                    dialog.dismiss()
                    if (which == browsers.size) {
                        try {
                            activity.startActivity(createChooserForUri(activity, uri, mimeType = mimeType))
                        } catch (e: Exception) {
                            Log.e(TAG, "system chooser failed: ${e.message}", e)
                            Toast.makeText(activity, "没有可用的打开方式", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        openWithBrowser(activity, browsers[which].component, uri, mimeType)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            true
        } catch (e: Exception) {
            Log.e(TAG, "showPicker failed: ${e.message}", e)
            false
        }
    }

    private fun openWithBrowser(context: Context, component: ComponentName, uri: Uri, mimeType: String) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    this.component = component
                    setDataAndType(uri, mimeType)
                    clipData = ClipData.newRawUri("file", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "openWithBrowser(${component.flattenToShortString()}) failed: ${e.message}", e)
            Toast.makeText(context, "这个浏览器无法打开该文件，请换一个", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Lists installed browsers: activities that handle generic http/https links
     * (BROWSABLE, no host restriction) rather than app-specific deep links.
     */
    private fun queryBrowsers(context: Context): List<BrowserOption> {
        val packageManager = context.packageManager
        val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER
        val found = LinkedHashMap<String, ResolveInfo>()

        // 1. Apps that handle generic http/https links (the usual browser filter).
        for (scheme in arrayOf("https", "http")) {
            val query = Intent(Intent.ACTION_VIEW, Uri.parse("$scheme://www.example.com"))
            val resolved = try {
                packageManager.queryIntentActivities(query, flags)
            } catch (e: Exception) {
                Log.e(TAG, "queryIntentActivities($scheme) failed: ${e.message}")
                emptyList<ResolveInfo>()
            }

            for (info in resolved) {
                val filter = info.filter ?: continue
                // Only generic link handlers. The query uses www.example.com, so
                // filters restricted to an app's own hosts do not match anyway.
                if (!filter.hasCategory(Intent.CATEGORY_BROWSABLE)) continue

                val packageName = info.activityInfo.packageName
                if (packageName == context.packageName) continue
                found.putIfAbsent(packageName, info)
            }
        }

        // 2. Apps that explicitly declare themselves in the "browser" launcher
        //    category (android.intent.category.APP_BROWSER). Some browsers use
        //    this instead of a generic http/https VIEW filter.
        val browserCategoryQuery = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_BROWSER)
        val categoryResolved = try {
            packageManager.queryIntentActivities(
                browserCategoryQuery,
                PackageManager.GET_RESOLVED_FILTER
            )
        } catch (e: Exception) {
            Log.e(TAG, "queryIntentActivities(APP_BROWSER) failed: ${e.message}")
            emptyList<ResolveInfo>()
        }
        for (info in categoryResolved) {
            val packageName = info.activityInfo.packageName
            if (packageName == context.packageName) continue
            found.putIfAbsent(packageName, info)
        }

        return found.values
            .map { info ->
                val packageName = info.activityInfo.packageName
                val label = try {
                    packageManager.getApplicationLabel(
                        packageManager.getApplicationInfo(packageName, 0)
                    ).toString()
                } catch (e: Exception) {
                    packageName
                }
                BrowserOption(
                    label,
                    ComponentName(packageName, info.activityInfo.name)
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun findFallbackBrowsers(
        context: Context,
        uri: Uri,
        matchedPackages: Set<String>,
        mimeType: String
    ): Array<Intent> {
        return queryBrowsers(context)
            .filter { it.component.packageName !in matchedPackages }
            .map { option ->
                Intent(Intent.ACTION_VIEW).apply {
                    component = option.component
                    setDataAndType(uri, mimeType)
                    clipData = ClipData.newRawUri("file", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            .toTypedArray()
    }

    private fun queryPackages(packageManager: PackageManager, intent: Intent): Set<String> {
        return try {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .map { it.activityInfo.packageName }
                .toSet()
        } catch (e: Exception) {
            Log.e(TAG, "queryIntentActivities failed: ${e.message}")
            emptySet()
        }
    }

    private fun extensionOf(filename: String): String =
        filename.substringAfterLast('.', "").lowercase()
}
