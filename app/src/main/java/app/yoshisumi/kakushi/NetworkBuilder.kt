package app.yoshisumi.kakushi

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.Process
import java.io.File

internal fun Context.networkFile() = NetworkFile(File(noBackupFilesDir, "network.properties"))
internal fun Context.networkSettings() = networkFile().read()

internal fun VpnService.networkBuilder(mixedPort: Int): VpnService.Builder =
    networkBuilder(mixedPort, networkSettings())

private inline fun <T> installed(block: () -> T): T? = try {
    block()
} catch (_: PackageManager.NameNotFoundException) {
    null
}

internal fun VpnService.networkBuilder(
    mixedPort: Int, settings: NetworkSettings, mtu: Int = 1500, fakeIpRoutes: List<String> = emptyList(),
): VpnService.Builder {
    check(settings.useVpn)
    settings.validateFakeIpRoutes(fakeIpRoutes)
    val builder = this.Builder().setSession("Kakushi").setMtu(mtu).setBlocking(false)
        .addAddress("172.19.0.1", 30).addDnsServer(DNS4)
        .setConfigureIntent(PendingIntent.getActivity(
            this, 0, Intent(this, HomeActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        ))
    if (settings.ipv6) builder.addAddress("fdfe:dcba:9876::1", 126).addDnsServer(DNS6)
    settings.routes(fakeIpRoutes).forEach { (address, prefix) -> builder.addRoute(address, prefix) }
    if (settings.allowBypass) builder.allowBypass()

    // The UI and :concord share one UID. Never mix allowed/disallowed methods,
    // and never allow another package sharing our UID into the tunnel.
    settings.applyAccess(
        packageName, Process.myUid(),
        uid = { installed { packageManager.getPackageUid(it, 0) } },
        allow = { installed { builder.addAllowedApplication(it) } != null },
        deny = { installed { builder.addDisallowedApplication(it) } != null },
    )
    if (Build.VERSION.SDK_INT >= 29) {
        builder.setMetered(settings.metered)
        settings.proxyPort(mixedPort)?.let { port ->
            val exclude = buildList {
                add("localhost")
                add("127.*")
                if (settings.bypassLan) {
                    addAll(listOf("*.local", "10.*", "169.254.*", "192.168.*"))
                    for (i in 16..31) add("172.$i.*")
                }
            }
            builder.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", port, exclude))
        }
    }
    return builder
}
