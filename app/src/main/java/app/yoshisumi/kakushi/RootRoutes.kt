package app.yoshisumi.kakushi

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream

// Fwmark bits 21..28 only. The listener filter and both route families must
// agree on this value without changing netId, VPN, billing or vendor bits.
internal const val CAPTURE_MASK = 0x1fe00000
internal fun captureTag(socket: String): Int =
    ((socket.takeLast(2).toInt(16) % 255) + 1) shl 21

// The helper accepts typed, bounded policy data, never shell commands, file
// names, package names or YAML. iptables-restore commits one table at a time.
internal class RoutePlan(
    val uid: Int, val socket: String, val ebpf: Boolean, val v6: Boolean, val bypassLan: Boolean,
    private val port: Int, val resolver: Int, private val access: AccessMode,
    private val apps: Set<Int>, private val pools: List<String>,
    private val proxyRcsVoWifi: Boolean = false, private val smsUid: Int = 0,
) {
    init {
        require(uid >= 10000 && socket.matches(Regex("kakushi-[0-9a-f]{32}")))
        require(port in 1024..65535 && (resolver == 0 || resolver in 1024..65535 && resolver != port))
        require(apps.size <= 16384 && apps.all { it >= 0 && it != uid })
        require(access != AccessMode.ALLOW || apps.isNotEmpty())
        require(smsUid == 0 || (proxyRcsVoWifi && smsUid >= 10000 && smsUid != uid && smsUid != 65534))
        require(pools.size <= 2)
        NetworkSettings(ipv6 = v6, bypassLan = bypassLan).validateFakeIpRoutes(pools)
    }

    fun write(out: DataOutputStream) = with(out) {
        writeInt(uid)
        writeUTF(socket)
        writeBoolean(ebpf)
        writeBoolean(v6)
        writeBoolean(bypassLan)
        writeInt(port)
        writeInt(resolver)
        writeInt(access.ordinal)
        writeInt(apps.size)
        apps.forEach(::writeInt)
        writeInt(pools.size)
        pools.forEach(::writeUTF)
        writeBoolean(proxyRcsVoWifi)
        writeInt(smsUid)
    }

    companion object {
        fun read(input: DataInputStream) = with(input) {
            RoutePlan(readInt(), readUTF(), readBoolean(), readBoolean(), readBoolean(), readInt(), readInt(),
                AccessMode.entries[readInt()], List(readInt().also { require(it in 0..16384) }) { readInt() }.toSet(),
                List(readInt().also { require(it in 0..2) }) { readUTF() }, readBoolean(), readInt())
        }
    }

    private val chain = "KKS${socket.takeLast(12)}"
    private val routeTable = 40000 + socket.takeLast(4).toInt(16) % 20000
    private val mask = "0x${CAPTURE_MASK.toString(16)}"
    private val mark = "0x${captureTag(socket).toString(16)}/$mask"

    private fun included(owner: Int) = when (access) {
        AccessMode.ALL -> true
        AccessMode.ALLOW -> owner in apps
        AccessMode.DENY -> owner !in apps
    }

    fun transactions(portal: Int = 0): List<RouteChange> = buildList {
        require(portal == 0 || portal >= 10000 && portal != uid)
        for (six in if (v6) listOf(false, true) else listOf(false)) {
            val ip = listOf("/system/bin/ip", if (six) "-6" else "-4")
            val loopback = if (six) "::1" else "127.0.0.1"
            val restore = if (six) "/system/bin/ip6tables-restore" else "/system/bin/iptables-restore"
            fun route(args: String, spec: String) {
                fun command(op: String) = RouteCommand(ip + "$args $op $spec".split(' '))
                add(RouteChange(command("add"), command("del")))
            }
            fun table(name: String, body: List<String>, remove: List<String>) {
                // Older Android iptables-restore accepts -w but not a numeric
                // argument. The outer process watchdog bounds lock acquisition.
                fun command(lines: List<String>) = RouteCommand(listOf(restore, "-w", "--noflush"),
                    lines.joinToString("\n", "*$name\n", "\nCOMMIT\n"))
                add(RouteChange(command(body), command(remove)))
            }
            route("route", "local default dev lo table $routeTable")
            route("rule", "priority 9990 fwmark $mark lookup $routeTable")
            val protocols = listOf("tcp", "udp")
            fun filters() = buildList {
                add("-N $chain")
                add("-N ${chain}R")
                // tcp_fwmark_accept can propagate the SYN's mark to a local
                // reply. Strip only our exact tag, even before UID exclusions.
                add("-A $chain -m mark --mark $mark -j MARK --set-xmark 0/$mask")
                // At LOCAL_OUT the initial route is already known. A local
                // destination uses lo. This avoids xt_addrtype, absent on GKI.
                add("-A $chain -o lo -j RETURN")
                add("-A $chain -m owner --uid-owner $uid -j RETURN")
                // NetworkMonitor probes a *candidate* before it can become the
                // default network. Priority 9990 would override even a socket
                // bound to that Wi-Fi. Leave Wi-Fi, DHCP and NetworkStack on
                // their original routes, including captive portals on port 80.
                for (control in listOf(1010, 1014, 1073))
                    add("-A $chain -m owner --uid-owner $control -j RETURN")
                if (portal != 0) add("-A $chain -m owner --uid-owner $portal -j RETURN")
                // The default SMS app can use the same explicit/protected mark
                // as NetworkMonitor. System IWLAN can also own marked IKE/NAT-T
                // sockets. Narrow only those exemptions, never the whole UID.
                // Goto (not jump) preserves the address chain's RETURN decision.
                if (proxyRcsVoWifi) {
                    if (smsUid != 0 && smsUid != portal && included(smsUid))
                        add("-A $chain -p udp --dport 443 -m owner --uid-owner $smsUid " +
                            "-m mark --mark 0xf0000/0xf0000 -g ${chain}R")
                    if (included(1000))
                        add("-A $chain -p udp -m multiport --dports 500,4500 -m owner --uid-owner 1000 -g ${chain}R")
                }
                // In-process NetworkStack / system_server. Also cover OEM
                // validation services with netd's explicit + protected +
                // PERMISSION_SYSTEM bits. Never exempt all selected networks:
                // normal application lookups via netd carry these bits too.
                add("-A $chain -m owner --uid-owner 1000 -m mark --mark 0x10000/0x10000 -j RETURN")
                add("-A $chain -m owner --uid-owner 1000 -m mark --mark 0x20000/0x20000 -j RETURN")
                for (proto in protocols) {
                    add("-A $chain -p $proto -m multiport --dports 53,853 -m owner --uid-owner 1000 -j RETURN")
                    add("-A $chain -p $proto -m multiport --dports 80,443,853 -m mark --mark 0xf0000/0xf0000 -j RETURN")
                }
                // At receive time sk_uid belongs to the listener, not the
                // sender. Do not loop system:// lookups back to Concord or
                // guess who requested a shared resolver socket.
                if (ebpf) {
                    for (system in listOf(0, 1051, 65534))
                        add("-A $chain -m owner --uid-owner $system -j RETURN")
                } else {
                    for (system in listOf(0, 1051)) for (proto in protocols)
                        add("-A $chain -p $proto -m multiport --dports 53,853,443 -m owner --uid-owner $system -j RETURN")
                }
                if (access != AccessMode.ALL) {
                    val jump = if (access == AccessMode.ALLOW) "${chain}R" else "RETURN"
                    for (app in apps) add("-A $chain -m owner --uid-owner $app -j $jump")
                }
                if (access != AccessMode.ALLOW) add("-A $chain -j ${chain}R")
            }
            val cleanup = listOf("-F $chain", "-F ${chain}R", "-X $chain", "-X ${chain}R")
            // netd replaces and revalidates *all* mangle matches on interface
            // changes. Keep private BPF references off this table entirely.
            val hooks = buildList {
                for (proto in protocols) {
                    val pre = "PREROUTING -i lo -p $proto -m mark --mark $mark"
                    fun target(to: Int) = "-j TPROXY --on-ip $loopback --on-port $to --tproxy-mark $mark"
                    add("$pre ${target(port)}")
                    // -I inserts at the head. The more specific DNS rule
                    // must run first, even on GKI without an IPv6 NAT table.
                    if (resolver != 0) add("$pre --dport 53 ${target(resolver)}")
                    add("OUTPUT -p $proto -j $chain")
                }
            }
            val rules = buildList {
                addAll(filters())
                fun rule(match: String, action: String = "RETURN") = add("-A ${chain}R $match -j $action")
                fun capture(match: String) {
                    rule(match, "MARK --set-xmark $mark")
                    rule(match)
                }
                val excluded = if (six) listOf("::/128", "::1/128", "fe80::/10", "ff00::/8")
                    else listOf("0.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16", "224.0.0.0/4", "255.255.255.255/32")
                excluded.forEach { rule("-d $it") }
                if (resolver != 0) protocols.forEach { capture("-p $it --dport 53") }
                if (bypassLan) {
                    for (pool in pools.filter { (':' in it) == six }) capture("-d $pool")
                    val lan = if (six) listOf("fc00::/7") else listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
                    lan.forEach { rule("-d $it") }
                }
                add("-A ${chain}R -j MARK --set-xmark $mark")
                hooks.forEach { add("-I $it") }
            }
            table("mangle", rules, hooks.map { "-D $it" } + cleanup)
        }
    }
}

internal class RouteCommand(val args: List<String>, val input: String = "")
internal class RouteChange(val apply: RouteCommand, val undo: RouteCommand)

internal class RouteLease(private val changes: List<RouteChange>, private val run: (RouteCommand) -> Boolean) : Closeable {
    private val installed = mutableListOf<RouteCommand>()

    @Synchronized fun enable() {
        if (installed.isNotEmpty()) return
        try {
            for (change in changes) {
                check(run(change.apply))
                installed.add(change.undo)
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    @Synchronized override fun close() {
        repeat(3) {
            for (index in installed.indices.reversed()) {
                if (runCatching { run(installed[index]) }.getOrDefault(false)) installed.removeAt(index)
            }
            if (installed.isEmpty()) return
        }
        check(installed.isEmpty())
    }
}
