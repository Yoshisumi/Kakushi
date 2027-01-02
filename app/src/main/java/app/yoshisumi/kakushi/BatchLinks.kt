package app.yoshisumi.kakushi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val BATCH_LIMIT = 128 * 1024
internal const val BATCH_SUBSCRIPTIONS = 32
internal const val BATCH_NODES = 2048
private val nodeSchemes = setOf("ss", "ssr", "vmess", "vless", "trojan", "hysteria", "hysteria2",
    "hy2", "tuic", "anytls", "socks", "socks5", "socks5h", "naive+https", "naive+quic")
private val whitespace = Regex("\\s+")
private val base64Chars = Regex("[a-zA-Z0-9+/_=-]+")

internal fun validDownloadAgent(value: String) =
    value.length <= 256 && value.all { it in ' '..'~' } && "://" !in value

internal fun isNodeLink(value: String): Boolean {
    val scheme = value.substringBefore("://", "")
    return scheme.lowercase() in nodeSchemes && value.length > scheme.length + 3
}

// Never use a data class here: its generated toString would reveal the URLs.
internal class BatchLinks(
    val subscriptions: Map<String, Int> = emptyMap(),
    val nodes: String = "",
    val issue: Int? = null,
    private val nodeLines: List<Int> = emptyList(),
) {
    val count = if (nodes.isEmpty()) subscriptions.size else nodes.count { it == '\n' } + 1

    // The native decoder sees only the distinct, non-blank node links.
    fun sourceLine(line: Int) = nodeLines.getOrNull(line - 1) ?: line
}

internal fun parseBatch(raw: String): BatchLinks {
    if (raw.length > BATCH_LIMIT) return BatchLinks(issue = 0)
    val text = raw.trim().removePrefix("\uFEFF").trim()
    if (text.isEmpty()) return BatchLinks()
    if ("://" !in text && text.length >= 12 && text.lineSequence().all { base64Chars.matches(it.trim()) })
        return BatchLinks(nodes = text.lineSequence().joinToString("") { it.trim() })
    val urls = linkedMapOf<String, Int>()
    val nodes = linkedMapOf<String, Int>()
    raw.lineSequence().forEachIndexed { index, rawLine ->
        val line = if (nodes.isEmpty() && urls.isEmpty()) rawLine.trim().removePrefix("\uFEFF").trim()
            else rawLine.trim()
        if (line.isBlank()) return@forEachIndexed
        if (isNodeLink(line)) {
            if (urls.isNotEmpty() || line.length > 16384 || "://" in line.substringAfter("://"))
                return BatchLinks(issue = index + 1)
            nodes.putIfAbsent(line, index + 1)
            if (nodes.size > BATCH_NODES) return BatchLinks(issue = 0)
        } else {
            for (url in line.split(whitespace)) {
                if (nodes.isNotEmpty() || subscriptionHost(url) == null) return BatchLinks(issue = index + 1)
                urls.putIfAbsent(url, index + 1)
                if (urls.size > BATCH_SUBSCRIPTIONS) return BatchLinks(issue = 0)
            }
        }
    }
    return BatchLinks(urls, nodes.keys.joinToString("\n"), nodeLines = nodes.values.toList())
}

internal fun uniqueProfileName(raw: String, used: MutableSet<String>): String {
    val base = cleanProfileName(raw)
    var name = base
    var index = 1
    while (!used.add(name)) {
        val suffix = " (${++index})"
        name = base.take(100 - suffix.length) + suffix
    }
    return name
}

// Keep only unsuccessful URLs in memory. Line numbers are for presentation:
// multiple URLs may share the same line, and only one may need another try.
internal class BatchResult(val added: Int, val skipped: Int, val retry: BatchLinks? = null) {
    val failed get() = retry?.subscriptions?.values?.distinct().orEmpty()
}

internal suspend fun ProfileImporter.importBatch(
    batch: BatchLinks, label: String, cancellation: SubscriptionCancellation, progress: (Int) -> Unit,
): BatchResult {
    require(batch.issue == null && batch.count > 0)
    cancellation.checkActive()
    val profiles = store.list()
    val names = profiles.mapTo(mutableSetOf()) { it.name }
    val coroutine = currentCoroutineContext()
    if (batch.nodes.isNotEmpty()) {
        store.stageLinks(batch.nodes.byteInputStream(), subscription = false, { coroutine.ensureActive() }) {
            coroutine.ensureActive()
            store.installImport(mode, it, uniqueProfileName(label, names), beforePublish = cancellation::checkActive) {
                coroutine.ensureActive()
            }
        }
        return BatchResult(1, 0)
    }
    val existing = profiles.filter { it.host != null }.mapTo(mutableSetOf()) { store.source(it) }
    return importSubscriptions(batch, existing, progress) { url ->
        importSubscription(url, uniqueProfileName(requireNotNull(subscriptionHost(url)), names),
            beforePublish = cancellation::checkActive, cancellation = cancellation) {
            coroutine.ensureActive()
        }
    }
}

internal suspend fun importSubscriptions(
    batch: BatchLinks, existing: Set<String>, progress: (Int) -> Unit, install: (String) -> Unit,
): BatchResult {
    require(batch.issue == null && batch.nodes.isEmpty() && batch.subscriptions.isNotEmpty())
    val coroutine = currentCoroutineContext()
    var skipped = 0
    var added = 0
    val failed = linkedMapOf<String, Int>()
    for ((url, line) in batch.subscriptions) {
        coroutine.ensureActive()
        if (url in existing) {
            skipped++
        } else try {
            install(url)
            added++
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProfileBusy) {
            throw e
        } catch (_: Exception) {
            failed[url] = line
        }
        coroutine.ensureActive()
        progress(added + skipped + failed.size)
    }
    return BatchResult(added, skipped, if (failed.isEmpty()) null else BatchLinks(failed))
}
