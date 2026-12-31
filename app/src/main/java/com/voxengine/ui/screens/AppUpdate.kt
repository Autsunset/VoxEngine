package com.voxengine.ui.screens

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

private const val repository = "Autsunset/VoxEngine"
private const val mirror = "https://gh-proxy.com/"
private val sources = listOf("自动测速", "GitHub 官方", "gh-proxy.com 镜像")

private data class Release(val version: String, val url: String, val size: Long, val digest: String)

internal fun showAppUpdate(context: Context) {
    val preferences = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)
    var choice = preferences.getInt("source", 0).coerceIn(sources.indices)
    val current = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    AlertDialog.Builder(context)
        .setTitle("检查更新 · $current")
        .setSingleChoiceItems(sources.toTypedArray(), choice) { _, index ->
            choice = index
            preferences.edit().putInt("source", index).apply()
        }
        .setNegativeButton("取消", null)
        .setPositiveButton("检查更新") { _, _ ->
            val prefixes = when (choice) {
                1 -> listOf("")
                2 -> listOf(mirror)
                else -> listOf("", mirror)
            }
            runUpdate(context, "正在检查更新…", { latest(prefixes) }) { release ->
                val newer = isNewer(release.version, current)
                val dialog = AlertDialog.Builder(context)
                    .setTitle(if (newer) "发现新版本 ${release.version}" else "已是最新版本")
                    .setMessage("当前版本 $current\n更新源 ${sources[choice]}")
                    .setNegativeButton("关闭", null)
                if (newer) {
                    dialog.setPositiveButton("下载并安装") { _, _ ->
                        runUpdate(context, "正在下载并校验安装包…", {
                            download(context, release, prefixes)
                        }) { apk ->
                            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
                            context.startActivity(Intent(Intent.ACTION_VIEW)
                                .setDataAndType(uri, "application/vnd.android.package-archive")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                        }
                    }
                }
                dialog.show()
            }
        }.show()
}

private fun <T> runUpdate(context: Context, title: String, task: () -> T, complete: (T) -> Unit) {
    val dialog = AlertDialog.Builder(context).setTitle(title).setNegativeButton("取消", null).show()
    val view = dialog.window!!.decorView
    val worker = thread {
        val result = runCatching(task)
        view.post {
            if (!dialog.isShowing) return@post
            dialog.dismiss()
            result.mapCatching(complete).onFailure {
                AlertDialog.Builder(context).setTitle("更新失败")
                    .setMessage(it.message ?: "请检查网络或切换更新源")
                    .setPositiveButton("确定", null).show()
            }
        }
    }
    dialog.setOnDismissListener { worker.interrupt() }
}

internal fun isNewer(remote: String, local: String): Boolean {
    fun parts(version: String): List<Int> {
        return version.split('.').map { it.toInt() }
    }
    val a = parts(remote)
    val b = parts(local)
    require(a.size == b.size) { "无法比较版本号" }
    return a.indices.firstOrNull { a[it] != b[it] }?.let { a[it] > b[it] } ?: false
}

private fun <T> request(address: String, probe: Boolean = false, read: (java.io.InputStream) -> T): T {
    val connection = URL(address).openConnection() as HttpsURLConnection
    connection.connectTimeout = if (probe) 3500 else 10000
    connection.readTimeout = if (probe) 3500 else 20000
    connection.setRequestProperty("Accept-Encoding", "identity")
    if (probe) connection.setRequestProperty("Range", "bytes=0-32767")
    try {
        val code = connection.responseCode
        check(code == 200 || (probe && code == 206)) { "更新源请求失败 HTTP $code" }
        return connection.inputStream.use(read)
    } finally {
        connection.disconnect()
    }
}

private fun <T> trySources(prefixes: List<String>, action: (String) -> T): T {
    for (prefix in prefixes) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        try {
            return action(prefix)
        } catch (error: Exception) {
            if (prefix == prefixes.last()) throw error
        }
    }
    error("没有可用的更新源")
}

private fun latest(prefixes: List<String>): Release = trySources(prefixes) { prefix ->
    val data = request(prefix + "https://api.github.com/repos/$repository/releases/latest") {
        it.bufferedReader().readText()
    }
    val release = JSONObject(data)
    val version = release.getString("tag_name").removePrefix("v")
    val assets = release.getJSONArray("assets")
    val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
    val asset = apks.firstOrNull { it.getString("name") == "app-release.apk" } ?: error("没有适用的安装包")
    val url = asset.getString("browser_download_url")
    require(url.startsWith("https://github.com/$repository/releases/download/") && url.endsWith(".apk"))
    Release(version, url, asset.getLong("size"), asset.optString("digest"))
}

private fun ranked(prefixes: List<String>, url: String): List<String> {
    if (prefixes.size == 1) return prefixes
    val pool = Executors.newFixedThreadPool(prefixes.size)
    try {
        val probes = prefixes.associateWith { prefix ->
            pool.submit<Long> {
                val start = System.nanoTime()
                runCatching {
                    request(prefix + url, probe = true) {
                        val input = java.io.DataInputStream(it)
                        val sample = ByteArray(32768)
                        input.readFully(sample)
                        check(sample[0].toInt() == 80 && sample[1].toInt() == 75)
                    }
                    System.nanoTime() - start
                }.getOrDefault(Long.MAX_VALUE)
            }
        }
        return prefixes.sortedBy { probes.getValue(it).get() }
    } finally {
        pool.shutdownNow()
    }
}

@Suppress("DEPRECATION")
private fun download(context: Context, release: Release, prefixes: List<String>): File {
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    return trySources(ranked(prefixes, release.url)) { prefix ->
        val file = File.createTempFile("update-", ".apk", dir)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            request(prefix + release.url) { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var count = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val n = input.read(buffer)
                        if (n < 0) break
                        count += n
                        check(count <= release.size) { "安装包大小异常" }
                        hash.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                    check(count == release.size) { "安装包下载不完整" }
                }
            }
            if (release.digest.startsWith("sha256:")) {
                val checksum = hash.digest().joinToString("") { "%02x".format(it) }
                check("sha256:$checksum" == release.digest) { "安装包校验失败" }
            }
            val pm = context.packageManager
            val flags = android.content.pm.PackageManager.GET_SIGNATURES
            val installed = pm.getPackageInfo(context.packageName, flags)
            val apk = pm.getPackageArchiveInfo(file.path, flags) ?: error("无法读取安装包")
            check(apk.packageName == installed.packageName && apk.versionName == release.version &&
                apk.versionCode > installed.versionCode && !apk.signatures.isNullOrEmpty() &&
                apk.signatures.contentEquals(installed.signatures)) { "安装包版本、包名或签名不匹配" }
            file
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }
}
