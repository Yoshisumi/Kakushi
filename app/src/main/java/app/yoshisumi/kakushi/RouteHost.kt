package app.yoshisumi.kakushi

import android.os.Build
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.*
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess

internal const val HOST_READY = 75
internal const val CAPTURE = 1
internal const val BYPASS = 2
internal const val IDENTITY = 3
internal const val FINISH = 4

// A child of the service, loaded from the installed, signed APK. No classpath
// from app storage. EOF (including a service crash) releases the routing lease.
internal object RouteHost {
    @JvmStatic private external fun listen(name: String, uid: Int): Int
    @JvmStatic private external fun serve(fd: Int, uid: Int, filter: Int): Boolean
    @JvmStatic private external fun classifier(uid: Int, tag: Int, mask: Int, dns: Int): Int

    @JvmStatic fun main(args: Array<String>) {
        val success = try {
            check(Process.myUid() == 0 && args.isEmpty())
            val apk = requireNotNull(System.getenv("CLASSPATH"))
            check(validApk(apk))
            val abi = (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS).first()
            check(abi in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86"))
            loadInstalledLibrary(apk, abi)
            val input = DataInputStream(FileInputStream(FileDescriptor.`in`))
            val output = DataOutputStream(FileOutputStream(FileDescriptor.out))
            runSession(input, output)
            true
        } catch (_: Throwable) {
            // Do not print command output, Wi-Fi identifiers or stack traces.
            false
        }
        exitProcess(if (success) 0 else 1)
    }

    // app_process has no ApplicationInfo/nativeLibraryDir. With unextracted
    // JNI libs use the APK's own zip entry. Never extract native code to a
    // writable path or search the root manager's library directories.
    @android.annotation.SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun loadInstalledLibrary(apk: String, abi: String) {
        check(validApk(apk) && File(apk).canonicalPath == apk)
        System.load("$apk!/lib/$abi/libroute.so")
    }

    fun validApk(path: String) = path.matches(Regex("/(?:data/app|mnt/expand/[0-9a-fA-F-]+/app)/" +
        "(?:~~[a-zA-Z0-9_=-]+/)?app\\.yoshisumi\\.kakushi-[a-zA-Z0-9_=-]+/base\\.apk"))

    private fun runSession(input: DataInputStream, output: DataOutputStream) {
        val uid = input.readInt()
        val name = input.readUTF()
        val ebpf = input.readBoolean()
        val portal = input.readInt()
        require(portal == 0 || portal >= 10000 && portal != uid)
        val dns = input.readInt()
        require(dns == 0 || dns in 1024..65535)
        val fd = listen(name, uid)
        check(fd >= 0)
        // Like the Unix listener, the filter FD belongs to this single-use
        // process. Never close/recycle it under the descriptor worker. The
        // final references disappear with Concord's transparent sockets.
        val filter = if (ebpf) classifier(uid, captureTag(name), CAPTURE_MASK, dns).also {
            check(it >= 0)
        } else -1
        var lease: RouteLease? = null
        try {
            val live = AtomicBoolean(true)
            thread(isDaemon = true, name = "Kakushi sockets") {
                try {
                    while (serve(fd, uid, filter)) { /* a single unbound socket per request */ }
                } finally { live.set(false) }
            }
            output.writeByte(HOST_READY)
            val plan = RoutePlan.read(input)
            check(plan.uid == uid && plan.socket == name && plan.ebpf == ebpf && plan.resolver == dns)
            lease = RouteLease(plan.transactions(portal), ::execute)
            output.writeByte(HOST_READY)
            val poll = arrayOf(StructPollfd().apply {
                this.fd = FileDescriptor.`in`
                events = OsConstants.POLLIN.toShort()
            })
            while (true) {
                check(live.get())
                if (Os.poll(poll, 1000) == 0) continue
                when (input.read()) {
                    CAPTURE -> lease.enable()
                    BYPASS -> lease.close()
                    IDENTITY -> {
                        val identity = wifiIdentity()
                        output.writeUTF(identity?.first.orEmpty())
                        output.writeUTF(identity?.second.orEmpty())
                    }
                    FINISH, -1 -> break
                    else -> error("protocol")
                }
                output.writeByte(HOST_READY)
            }
        } finally {
            lease?.close()
        }
        output.writeByte(HOST_READY)
    }

    private fun <T> command(args: List<String>, action: (java.lang.Process) -> T): T {
        val builder = ProcessBuilder(args)
        builder.environment().apply { clear(); put("PATH", "/system/bin"); put("ANDROID_ROOT", "/system") }
        val child = builder.redirectErrorStream(true).start()
        val task = FutureTask { action(child) }
        val worker = thread(isDaemon = true) { task.run() }
        try {
            return task.get(5, TimeUnit.SECONDS)
        } finally {
            if (!task.isDone) worker.interrupt()
            child.destroy()
        }
    }

    private fun execute(cmd: RouteCommand): Boolean = command(cmd.args) { child ->
        child.outputStream.use { it.write(cmd.input.encodeToByteArray()) }
        child.inputStream.use { it.copyTo(Discard) }
        child.waitFor() == 0
    }

    private object Discard : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    private fun wifiIdentity(): Pair<String?, String?>? = runCatching {
        val args = if (Build.VERSION.SDK_INT >= 30) listOf("/system/bin/cmd", "wifi", "status")
            else listOf("/system/bin/dumpsys", "wifi")
        command(args) { child ->
            child.outputStream.close()
            child.inputStream.bufferedReader().useLines { lines ->
                lines.take(4096).firstNotNullOfOrNull(::currentWifi)
            }
        }
    }.getOrNull()
}

// Only the current association, never scan results, saved networks or history.
internal fun currentWifi(line: String): Pair<String?, String?>? {
    val info = line.trimStart()
    if (!info.startsWith("WifiInfo: SSID: ") && !info.startsWith("mWifiInfo SSID: ") &&
        !info.startsWith("mWifiInfo: SSID: ")) return null
    val value = info.substringAfter("SSID: ")
    val parts = value.lastIndexOf(", BSSID: ")
    if (parts < 0) return null
    val raw = value.take(parts)
    val bssid = value.substring(parts + 9).substringBefore(',').trim()
    val ssid = raw.takeIf { it.length in 3..66 && it.startsWith('"') && it.endsWith('"') }?.drop(1)?.dropLast(1)
    return ssid to bssid.takeIf { it.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")) }
}
