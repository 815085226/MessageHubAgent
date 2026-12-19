package com.gavinsilas.messagehub.agent

import android.content.pm.PackageInstaller
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL
import javax.net.ssl.SSLException

internal enum class ApkSource(val label: String) {
    GITHUB("GitHub"), MIRROR("备用站");

    fun url(task: Upgrade): URL {
        val name = "MessageHub-Agent-v${task.version}.apk"
        return URL(when (this) {
            GITHUB -> "https://github.com/815085226/MessageHubAgent/releases/download/v${task.version}/$name"
            MIRROR -> "https://sms.gavinsilas.top/agent-updates/$name"
        })
    }

    fun permitsRedirect(to: URL) = this == GITHUB && to.protocol == "https" &&
        to.host == "release-assets.githubusercontent.com" && to.userInfo == null && to.port == -1
}

internal fun verifyDownload(input: InputStream, output: OutputStream, digest: String) {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        if (total > 128L * 1024 * 1024) throw DownloadFailure("安装包超限",false)
        hash.update(buffer,0,count)
        output.write(buffer,0,count)
    }
    if (total == 0L || hash.digest().joinToString("") { "%02x".format(it) } != digest)
        throw DownloadFailure("SHA-256 不匹配",false)
}

internal class DownloadFailure(val detail: String, val retryable: Boolean) : IOException(detail)

internal fun downloadError(e: IOException) = when (e) {
    is SocketTimeoutException -> "连接或读取超时"
    is UnknownHostException -> "域名解析失败"
    is SSLException -> "TLS 连接失败"
    is SyncHttpError -> "HTTP ${e.code}"
    is DownloadFailure -> e.detail
    else -> "传输中断"
}

internal fun downloadWithFallback(fetch: (ApkSource) -> Unit) {
    val errors = mutableListOf<String>()
    var retry = false
    for (source in ApkSource.entries) {
        try {
            fetch(source)
            return
        } catch (e: IOException) {
            errors += "${source.label} ${downloadError(e)}"
            retry = retry || when (e) {
                is DownloadFailure -> e.retryable
                is SyncHttpError -> e.transientSyncFailure() || e.code == 403
                else -> true
            }
        }
    }
    throw DownloadFailure(errors.joinToString(" / "),retry)
}

// Never forward arbitrary system text, paths, URIs or package names to the gateway.
internal fun installFailure(status: Int, message: String?): String {
    val reason = when (status) {
        PackageInstaller.STATUS_FAILURE_ABORTED -> "安装中止，请检查确认弹窗或系统取消记录"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "系统策略阻止，请检查安装权限或设备管理策略"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "安装冲突，请核对已有应用及签名"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "系统版本或设备架构不兼容"
        PackageInstaller.STATUS_FAILURE_INVALID -> "安装包无效，请重新下载"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "存储空间不足或存储不可用"
        PackageInstaller.STATUS_FAILURE_TIMEOUT -> "安装超时"
        else -> "系统安装失败"
    }
    val text = message.orEmpty().take(1024)
    val detail = when {
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in text -> "已有版本签名不兼容"
        "INSTALL_FAILED_VERSION_DOWNGRADE" in text -> "系统拒绝降级"
        "INSTALL_FAILED_INSUFFICIENT_STORAGE" in text -> "可用空间不足"
        "INSTALL_FAILED_USER_RESTRICTED" in text -> "用户或设备策略限制安装"
        "INSTALL_FAILED_VERIFICATION_FAILURE" in text -> "系统安装验证未通过"
        "INSTALL_FAILED_VERIFICATION_TIMEOUT" in text -> "系统安装验证超时"
        "INSTALL_FAILED_NO_MATCHING_ABIS" in text -> "CPU 架构不支持"
        "INSTALL_FAILED_OLDER_SDK" in text -> "Android 版本过低"
        "INSTALL_PARSE_FAILED_NO_CERTIFICATES" in text -> "安装包缺少有效证书"
        "user rejected" in text.lowercase() || "user denied" in text.lowercase() -> "系统报告用户拒绝"
        "abandon" in text.lowercase() -> "安装会话已放弃"
        else -> null
    }
    return "安装($status) · $reason" + (detail?.let { " · $it" } ?: "")
}

internal fun retryDelayMinutes(attempt: Int) = when (attempt) {
    0 -> 1
    1 -> 2
    2 -> 4
    else -> null
}
