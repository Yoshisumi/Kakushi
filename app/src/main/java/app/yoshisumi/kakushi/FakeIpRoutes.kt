package app.yoshisumi.kakushi

import java.math.BigInteger

// Only RFC 1918 and ULA holes are eligible. Public space is already routed;
// loopback, multicast, link-local and other special destinations stay untouched.
// Require a strict subnet so a default route or a whole LAN block cannot win.
private class Pool(val host: String, val prefix: Int, val address: BigInteger) {
    val bits = if (':' in host) 128 else 32

    fun contains(other: Pool) = bits == other.bits && prefix <= other.prefix &&
        address.xor(other.address).bitLength() <= bits - prefix
    fun overlaps(other: Pool) = contains(other) || other.contains(this)
}

private val privateBlocks = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7")
    .map { checkNotNull(parsePool(it)) }
private val dnsHosts = listOf("$DNS4/32", "$DNS6/128").map { checkNotNull(parsePool(it)) }
private val reserved = listOf(
    "0.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16", "224.0.0.0/4", "255.255.255.255/32",
    "::/128", "::1/128", "fe80::/10", "ff00::/8", "172.19.0.0/30", "fdfe:dcba:9876::/126",
).map { checkNotNull(parsePool(it)) }

// A synthetic address must not escape to the LAN. If the configured pool
// cannot be added without capturing an entire private block, fail explicitly
// before establish() instead of silently omitting the route.
internal fun NetworkSettings.validateFakeIpRoutes(routes: List<String>) {
    for (cidr in routes) {
        val pool = parsePool(cidr) ?: throw CoreFailure("fake_ip_routes")
        if (!ipv6 && pool.bits == 128) continue
        if (reserved.any(pool::overlaps) || bypassLan && privateBlocks.any(pool::contains))
            throw CoreFailure("fake_ip_routes")
    }
}

internal fun MutableList<Pair<String, Int>>.addFakeIpRoutes(routes: List<String>, ipv6: Boolean) {
    val added = mutableListOf<Pool>()
    for (pool in routes.mapNotNull(::parsePool).sortedBy { it.prefix }) {
        if (!ipv6 && pool.bits == 128) continue
        if (privateBlocks.none { it.prefix < pool.prefix && it.contains(pool) }) continue
        if (dnsHosts.any { it.contains(pool) } || added.any { it.contains(pool) }) continue
        added.add(pool)
        add(pool.host to pool.prefix)
    }
}

// Parse the native numeric CIDR format without DNS or API 29 InetAddresses.
// Reject host bits instead of silently rounding the supplied network down.
private fun parsePool(cidr: String): Pool? {
    if (cidr.length !in 4..43) return null
    val host = cidr.substringBefore('/')
    val length = cidr.substringAfter('/', "")
    val prefix = length.toIntOrNull() ?: return null
    if (length != prefix.toString()) return null
    val address = if (':' in host) {
        val halves = host.split("::")
        if (halves.size > 2) return null
        fun groups(s: String) = if (s.isEmpty()) emptyList() else s.split(':')
        val left = groups(halves.first())
        val right = groups(halves.getOrElse(1) { "" })
        val missing = 8 - left.size - right.size
        if (halves.size == 1 && missing != 0) return null
        if (halves.size == 2 && missing < 1) return null
        val words = left + List(missing) { "0" } + right
        if (words.any { it.length !in 1..4 || it.any { c -> c !in "0123456789abcdefABCDEF" } }) return null
        BigInteger(words.joinToString("") { it.padStart(4, '0') }, 16)
    } else {
        val octets = host.split('.')
        if (octets.size != 4) return null
        val bytes = ByteArray(4)
        for (i in octets.indices) {
            val n = octets[i].toIntOrNull() ?: return null
            if (n !in 0..255 || octets[i] != n.toString()) return null
            bytes[i] = n.toByte()
        }
        BigInteger(1, bytes)
    }
    val pool = Pool(host, prefix, address)
    if (prefix !in 0..pool.bits) return null
    if (address.signum() != 0 && address.lowestSetBit < pool.bits - prefix) return null
    return pool
}
