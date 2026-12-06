package br.com.wanotifkeeper

import java.security.MessageDigest

/**
 * Evita que estados transitórios do WhatsApp dominem a leitura em voz alta.
 *
 * O RepostGuard protege a identidade da mensagem. Este guard é deliberadamente mais estreito:
 * atua somente no anúncio automático de estados que o WhatsApp pode republicar por vários
 * segundos (por exemplo "Sending…") e de localização. Assim não sacrificamos armazenamento
 * nem o botão PLAY manual.
 */
class AnnouncementGuard(
    private val sendingTtlMs: Long = SENDING_TTL_MS,
    private val locationTtlMs: Long = LOCATION_TTL_MS
) {
    private data class Seen(val at: Long, val ttl: Long)
    private val seen = LinkedHashMap<String, Seen>()

    @Synchronized
    fun shouldAnnounce(
        packageName: String,
        sender: String,
        text: String,
        now: Long,
        messageTimestamp: Long? = null
    ): Boolean {
        purge(now)
        val kind = semanticKind(text) ?: return true
        val ttl = if (kind == "sending") sendingTtlMs else locationTtlMs
        // A StatusBarNotification key is not a message identity: WhatsApp can create a
        // different key each time it republishes a long-running sending/location state.
        // Prefer the MessagingStyle timestamp when available. Without it, the semantic
        // state is the only stable identity exposed by these transient notifications;
        // the TTL prevents a later, independent operation from being suppressed forever.
        val messageIdentity = messageTimestamp?.takeIf { it > 0L }?.toString() ?: kind
        val key = fingerprint("$packageName|$sender|$kind|$messageIdentity")
        val previous = seen[key]
        if (previous != null && now - previous.at <= previous.ttl) return false

        seen[key] = Seen(now, ttl)
        if (seen.size > MAX_ENTRIES) seen.remove(seen.keys.first())
        return true
    }

    private fun semanticKind(text: String): String? {
        val normalized = text
            .trim()
            .lowercase()
            .replace('…', '.')
            .replace(Regex("\\s+"), " ")

        if (SENDING.matches(normalized)) return "sending"
        if (LOCATION.containsMatchIn(normalized)) return "location"
        return null
    }

    private fun purge(now: Long) {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (now - entry.at > entry.ttl) it.remove()
        }
    }

    companion object {
        const val SENDING_TTL_MS = 2 * 60_000L
        const val LOCATION_TTL_MS = 10 * 60_000L
        private const val MAX_ENTRIES = 300

        /**
         * Rótulos de progresso do WhatsApp. Além de `Sending…`, versões recentes alternam
         * entre, por exemplo, `Sending video to <group>` e `Enviando 1 vídeo`; ambos são a
         * mesma operação transitória e não mensagens que alguém escreveu na conversa.
         */
        private val SENDING = Regex(
            "^(?:" +
                "sending(?:\\s+(?:\\d+\\s+)?(?:message|file|audio|video|image|photo|document|media)(?:\\s+to\\s+.+)?)?" +
                "|enviando(?:\\s+(?:\\d+\\s+)?(?:um\\s+|uma\\s+)?(?:mensagem|archivo|arquivo|audio|áudio|video|vídeo|image|imagem|photo|foto|document|documento|media|mídia|midia)(?:\\s+(?:para|ao|à)\\s+.+)?)?" +
                ")[.! ]*$",
            RegexOption.IGNORE_CASE
        )
        private val LOCATION = Regex(
            "📍|\\b(location|live location|localização|localizacao|localização em tempo real|" +
                "ubicación|ubicacion|ubicación en tiempo real)\\b",
            RegexOption.IGNORE_CASE
        )

        private fun fingerprint(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
