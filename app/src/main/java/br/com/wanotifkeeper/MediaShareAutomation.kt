package br.com.wanotifkeeper

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Canal de mídia: abre o compartilhamento do WhatsApp e usa Accessibility apenas para
 * escolher exatamente a conversa já conhecida e tocar em Enviar.
 *
 * Não usa heurística aproximada para o contato: se não houver correspondência exata ou
 * houver ambiguidade, aborta em vez de correr o risco de mandar o arquivo à pessoa errada.
 */
object MediaShareAutomation {
    private const val TIMEOUT_MS = 90_000L

    enum class Phase { PICK_CONTACT, SEND }

    data class Pending(
        val packageName: String,
        val sender: String,
        val result: CompletableDeferred<ReplyResult>,
        val validateOnly: Boolean = false,
        @Volatile var phase: Phase = Phase.PICK_CONTACT,
        @Volatile var searchRequested: Boolean = false
    )

    @Volatile private var pending: Pending? = null

    fun isEnabled(context: Context): Boolean {
        val expected = ComponentName(context, MediaShareAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    suspend fun validateConversation(
        context: Context,
        packageName: String,
        sender: String
    ): ReplyResult {
        val lease = AutomatedSendGate.acquireUserInitiated()
        try {
        if (!isEnabled(context)) {
            return ReplyResult.Rejected(
                "ative o envio automático do WA Keeper em Acessibilidade",
                consumesAttempt = false
            )
        }

        synchronized(this) {
            if (pending != null) {
                return ReplyResult.Rejected(
                    "há outra automação de envio em andamento",
                    consumesAttempt = false
                )
            }
        }

        val result = CompletableDeferred<ReplyResult>()
        val job = Pending(packageName, sender, result, validateOnly = true)
        synchronized(this) { pending = job }

        val started = runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                setPackage(packageName)
                putExtra(Intent.EXTRA_TEXT, " ")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.isSuccess

        if (!started) {
            clear(job)
            return ReplyResult.Rejected(
                "não foi possível abrir o seletor de conversa do WhatsApp",
                consumesAttempt = false
            )
        }

        val outcome = withTimeoutOrNull(30_000L) { result.await() }
        if (outcome != null) return outcome

        clear(job)
        return ReplyResult.Rejected(
            "não consegui validar a conversa no WhatsApp em 30 segundos",
            consumesAttempt = false
        )
        } finally {
            lease.release()
        }
    }

    suspend fun sendText(
        context: Context,
        packageName: String,
        sender: String,
        text: String
    ): ReplyResult {
        val lease = AutomatedSendGate.acquire() ?: return AutomatedSendGate.busyResult()
        try {
        if (BankMode.isEnabled(context)) {
            return ReplyResult.Rejected(
                "Modo Banco ativo: envio pausado",
                consumesAttempt = false
            )
        }

        if (!isEnabled(context)) {
            return ReplyResult.Rejected(
                "ative a automação do WA Keeper em Acessibilidade",
                consumesAttempt = false
            )
        }

        synchronized(this) {
            if (pending != null) {
                return ReplyResult.Rejected(
                    "há outro envio sendo despachado agora",
                    consumesAttempt = false
                )
            }
        }

        val result = CompletableDeferred<ReplyResult>()
        val job = Pending(packageName, sender, result)
        synchronized(this) { pending = job }

        val started = runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                setPackage(packageName)
                putExtra(Intent.EXTRA_TEXT, text)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.isSuccess

        if (!started) {
            clear(job)
            return ReplyResult.Rejected(
                "não foi possível abrir o seletor de conversa do WhatsApp",
                consumesAttempt = false
            )
        }

        val outcome = withTimeoutOrNull(TIMEOUT_MS) { result.await() }
        if (outcome != null) return outcome

        clear(job)
        return ReplyResult.Rejected(
            "o envio por conversa não concluiu em 90 segundos",
            consumesAttempt = false
        )
        } finally {
            lease.release()
        }
    }

    suspend fun send(
        context: Context,
        packageName: String,
        sender: String,
        text: String,
        uriText: String,
        mimeType: String
    ): ReplyResult {
        val lease = AutomatedSendGate.acquire() ?: return AutomatedSendGate.busyResult()
        try {
        if (BankMode.isEnabled(context)) {
            return ReplyResult.Rejected(
                "Modo Banco ativo: envio de mídia pausado",
                consumesAttempt = false
            )
        }

        if (!isEnabled(context)) {
            return ReplyResult.Rejected(
                "ative a automação de mídia do WA Keeper em Acessibilidade",
                consumesAttempt = false
            )
        }

        synchronized(this) {
            if (pending != null) {
                return ReplyResult.Rejected(
                    "há outro anexo sendo despachado agora",
                    consumesAttempt = false
                )
            }
        }

        val result = CompletableDeferred<ReplyResult>()
        val job = Pending(packageName, sender, result)
        synchronized(this) { pending = job }

        val started = runCatching {
            val uri = Uri.parse(uriText)
            context.grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType.ifBlank { "*/*" }
                setPackage(packageName)
                putExtra(Intent.EXTRA_STREAM, uri)
                if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
                clipData = ClipData.newRawUri("WA Keeper attachment", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.isSuccess

        if (!started) {
            clear(job)
            return ReplyResult.Rejected(
                "não foi possível abrir o compartilhamento do WhatsApp",
                consumesAttempt = false
            )
        }

        val outcome = withTimeoutOrNull(TIMEOUT_MS) { result.await() }
        if (outcome != null) return outcome

        clear(job)
        return ReplyResult.Rejected(
            "o compartilhamento de mídia não concluiu em 90 segundos",
            consumesAttempt = false
        )
        } finally {
            lease.release()
        }
    }

    fun current(): Pending? = pending

    fun cancelForUserInteraction() {
        val job = pending ?: return
        job.result.complete(
            ReplyResult.Rejected(
                AutomatedSendGate.USER_BUSY,
                consumesAttempt = false
            )
        )
        clear(job)
    }

    fun contactSelected(job: Pending) {
        if (pending === job) job.phase = Phase.SEND
    }

    fun complete(job: Pending) {
        if (pending !== job) return
        job.result.complete(ReplyResult.Accepted)
        clear(job)
    }

    fun fail(job: Pending, reason: String) {
        if (pending !== job) return
        job.result.complete(ReplyResult.Rejected(reason, consumesAttempt = false))
        clear(job)
    }

    private fun clear(job: Pending) {
        synchronized(this) {
            if (pending === job) pending = null
        }
    }
}

class MediaShareAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        AudioArbiter.get(applicationContext).resetTextToSpeech()
    }

    override fun onDestroy() {
        AudioArbiter.get(applicationContext).resetTextToSpeech()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (BankMode.isEnabled(applicationContext)) return
        val root = rootInActiveWindow ?: return
        val eventPackage = event?.packageName?.toString()

        DirectContactAutomation.current()?.let {
            DirectContactAutomation.handle(root, eventPackage)
            return
        }

        val job = MediaShareAutomation.current() ?: return
        if (eventPackage != job.packageName) return

        when (job.phase) {
            MediaShareAutomation.Phase.PICK_CONTACT -> pickContact(root, job)
            MediaShareAutomation.Phase.SEND -> clickSend(root, job)
        }
    }

    private fun pickContact(root: AccessibilityNodeInfo, job: MediaShareAutomation.Pending) {
        val candidates = root.findAccessibilityNodeInfosByText(job.sender)
            .filterNot { it.isEditable }
            .mapNotNull { exactClickableAncestor(it, job.sender) }
            .distinctBy { System.identityHashCode(it) }

        when {
            candidates.size == 1 -> {
                if (job.validateOnly) {
                    MediaShareAutomation.complete(job)
                    performGlobalAction(GLOBAL_ACTION_BACK)
                } else if (candidates.single().performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    MediaShareAutomation.contactSelected(job)
                }
                return
            }
            candidates.size > 1 -> {
                MediaShareAutomation.fail(
                    job,
                    "há mais de uma conversa com esse título no WhatsApp"
                )
                if (job.validateOnly) performGlobalAction(GLOBAL_ACTION_BACK)
                return
            }
        }

        // O contato pode não estar visível na lista inicial. Abre a busca e digita o nome
        // exato capturado da conversa, sem escolher por aproximação.
        if (!job.searchRequested) {
            val search = findByDescription(root, listOf("Pesquisar", "Search", "Buscar"))
            if (search != null && search.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                job.searchRequested = true
                return
            }
        }

        if (job.searchRequested) {
            val field = findEditable(root)
            if (field != null && field.text?.toString() != job.sender) {
                val args = android.os.Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        job.sender
                    )
                }
                field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        }
    }

    private fun clickSend(root: AccessibilityNodeInfo, job: MediaShareAutomation.Pending) {
        val labels = listOf("Enviar", "Send", "Enviar mensagem", "Send message")
        for (label in labels) {
            val nodes = root.findAccessibilityNodeInfosByText(label)
            val exact = nodes.firstOrNull { node ->
                val text = node.text?.toString()
                val desc = node.contentDescription?.toString()
                (text.equals(label, true) || desc.equals(label, true)) && clickable(node) != null
            } ?: continue
            val button = clickable(exact) ?: continue
            if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                MediaShareAutomation.complete(job)
                return
            }
        }

        val button = findByDescription(root, labels)
        if (button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            MediaShareAutomation.complete(job)
        }
    }

    private fun exactClickableAncestor(node: AccessibilityNodeInfo, expected: String): AccessibilityNodeInfo? {
        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        if (!text.equals(expected, true) && !desc.equals(expected, true)) return null
        return clickable(node)
    }

    private fun clickable(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = start
        repeat(5) {
            if (current?.isClickable == true) return current
            current = current?.parent
        }
        return null
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = node.getChild(i)?.let(::findEditable)
            if (found != null) return found
        }
        return null
    }

    private fun findByDescription(
        node: AccessibilityNodeInfo,
        labels: List<String>
    ): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.trim()
        if (desc != null && labels.any { it.equals(desc, true) } && node.isClickable) return node
        for (i in 0 until node.childCount) {
            val found = node.getChild(i)?.let { findByDescription(it, labels) }
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() = Unit
}
