package br.com.wanotifkeeper

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Copia para o armazenamento privado do app mídias recebidas que o WhatsApp grava
 * fora da notificação. Cobre voice notes, imagens e vídeos.
 */
object MediaVault {

    /**
     * Arquivos-fonte já copiados nesta sessão, para não anexar a mesma mídia duas vezes.
     * Vive só em memória, como sempre viveu para o áudio: se o listener for morto e
     * recriado, o set volta vazio. O dano é limitado pela janela de tempo, que é medida a
     * partir do `postTime` da notificação NOVA.
     */
    private val consumed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Discriminador para nomes de destino, para duas notificações não colidirem no mesmo arquivo. */
    private val destSeq = AtomicLong(0)

    /**
     * Locks SEPARADOS. `@Synchronized` num `object` usa o monitor do próprio MediaVault, então
     * áudio e imagem disputariam o mesmo lock: a varredura de imagem (listFiles em várias
     * pastas + copyTo de vários MB, até 4 vezes em 10,5 s) bloquearia a captura de áudio —
     * desfazendo, no nível do lock, o desacoplamento feito no nível da coroutine. As duas
     * exclusões não protegem nada em comum: as chaves de `consumed` vivem em árvores disjuntas.
     */
    private val voiceLock = Any()
    private val imageLock = Any()

    /** Cópias já feitas a partir de um URI de notificação, para não copiar a mesma imagem de novo. */
    private val uriCopies = ConcurrentHashMap<String, String>()

    // A regra de "isto parece mídia?" vive em MediaHints, sem Android, para ter teste.
    fun looksLikeVoiceMessage(text: String): Boolean = MediaHints.looksLikeVoiceMessage(text)

    fun looksLikeImageMessage(text: String, isGroup: Boolean = false): Boolean =
        MediaHints.looksLikeImageMessage(text, isGroup)

    /** Antes de 11 o acesso a arquivo era direto; de 11 em diante exige All Files Access. */
    fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    fun audioDir(ctx: Context): File =
        File(ctx.filesDir, "notif-audio").apply { mkdirs() }

    private fun voiceRoot(pkg: String): File? {
        val base = Environment.getExternalStorageDirectory()
        return when (pkg) {
            Prefs.PKG_WHATSAPP ->
                File(base, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes")
            Prefs.PKG_BUSINESS ->
                File(base, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Voice Notes")
            else -> null
        }
    }

    private fun imageRoot(pkg: String): File? {
        val base = Environment.getExternalStorageDirectory()
        return when (pkg) {
            Prefs.PKG_WHATSAPP ->
                File(base, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images")
            Prefs.PKG_BUSINESS ->
                File(base, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images")
            else -> null
        }
    }

    private fun videoRoot(pkg: String): File? {
        val base = Environment.getExternalStorageDirectory()
        return when (pkg) {
            Prefs.PKG_WHATSAPP ->
                File(base, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video")
            Prefs.PKG_BUSINESS ->
                File(base, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Video")
            else -> null
        }
    }

    /**
     * Procura o `.opus` recebido próximo de [aroundTs] e o copia para [audioDir].
     * Retorna o caminho local, ou null se nada elegível foi encontrado (ainda).
     */
    fun captureLatest(ctx: Context, pkg: String, aroundTs: Long): String? = synchronized(voiceLock) {
        if (!hasAllFilesAccess()) return null
        val root = voiceRoot(pkg)?.takeIf { it.isDirectory } ?: return null

        val cutoff = aroundTs - VOICE_WINDOW_BACK_MS
        val ceiling = aroundTs + VOICE_WINDOW_FORWARD_MS
        val settled = System.currentTimeMillis() - FILE_SETTLE_MS

        // Áudios vão para a pasta da semana atual; olhar as 2 mais recentes basta e é barato.
        val weekDirs = root.listFiles { f -> f.isDirectory }
            ?.sortedByDescending { it.name }
            ?.take(2)
            ?: return null

        val candidates = weekDirs
            .flatMap { dir ->
                dir.listFiles { f -> f.isFile && f.name.endsWith(".opus") }
                    ?.toList()
                    ?: emptyList()
            }
            .filter {
                it.lastModified() in cutoff..ceiling &&
                    it.lastModified() <= settled &&
                    key(it) !in consumed
            }
            .sortedBy { kotlin.math.abs(it.lastModified() - aroundTs) }

        val candidate = candidates.firstOrNull() ?: return null
        val bestDelta = kotlin.math.abs(candidate.lastModified() - aroundTs)

        // Sem identidade do remetente no nome do arquivo, horário sozinho não pode decidir
        // entre dois áudios quase simultâneos. Nesse caso é preferível deixar sem associação
        // a colocar o áudio de uma pessoa dentro da conversa de outra.
        val secondDelta = candidates.getOrNull(1)
            ?.let { kotlin.math.abs(it.lastModified() - aroundTs) }

        if (bestDelta > VOICE_MAX_MATCH_DELTA_MS) return null
        if (secondDelta != null && secondDelta - bestDelta < VOICE_MIN_SEPARATION_MS) return null

        return runCatching {
            val dest = File(
                audioDir(ctx),
                "voice-${aroundTs}-${candidate.name}"
            )
            candidate.copyTo(dest, overwrite = true)
            consumed.add(key(candidate))
            dest.absolutePath
        }.getOrNull()
    }

    /**
     * Copia uma imagem referenciada diretamente pela notificação para o armazenamento privado.
     * O URI pode deixar de ser válido quando a notificação some, então a cópia é imediata.
     */
    fun captureImageUri(ctx: Context, uri: Uri, mimeType: String?, aroundTs: Long): String? = synchronized(imageLock) {
        captureMediaUriLocked(ctx, uri, mimeType, aroundTs, "img-uri", Retention.imageDir(ctx))
    }

    fun captureVideoUri(ctx: Context, uri: Uri, mimeType: String?, aroundTs: Long): String? = synchronized(imageLock) {
        captureMediaUriLocked(ctx, uri, mimeType, aroundTs, "video-uri", videoDir(ctx))
    }

    private fun captureMediaUriLocked(
        ctx: Context,
        uri: Uri,
        mimeType: String?,
        aroundTs: Long,
        prefix: String,
        destinationDir: File
    ): String? {
      return runCatching {
        val cacheKey = "$prefix:${uri}"
        uriCopies[cacheKey]?.let { if (File(it).length() > 0L) return@runCatching it }
        val ext = when {
            mimeType.equals("image/jpeg", ignoreCase = true) -> ".jpg"
            mimeType.equals("image/png", ignoreCase = true) -> ".png"
            mimeType.equals("image/webp", ignoreCase = true) -> ".webp"
            mimeType.equals("image/heic", ignoreCase = true) -> ".heic"
            mimeType.equals("video/mp4", ignoreCase = true) -> ".mp4"
            mimeType.equals("video/3gpp", ignoreCase = true) -> ".3gp"
            mimeType.equals("video/webm", ignoreCase = true) -> ".webm"
            else -> ".img"
        }
        // O sufixo de sequência existe porque duas notificações podem ter o MESMO postTime
        // (o resumo do grupo e a filha, ou uma atualização da mesma notificação). Sem ele,
        // duas linhas apontariam para o mesmo arquivo e uma ficaria com a imagem da outra.
        val dest = File(destinationDir, "$prefix-$aroundTs-${destSeq.incrementAndGet()}$ext")
        val input = ctx.contentResolver.openInputStream(uri) ?: return null
        try {
            input.use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
        } catch (t: Throwable) {
            dest.delete()   // cópia parcial não vira lixo esperando a retenção
            throw t
        }
        // Stream vazio (URI já revogado, mídia não baixada) gravaria um arquivo de 0 byte que
        // conta como sucesso, trava o fallback de diretório (que só roda com imagePath nulo) e
        // some sem aviso na tela de detalhe. Melhor não ter imagem do que ter um arquivo morto.
        if (dest.length() == 0L) {
            dest.delete()
            return@runCatching null
        }
        uriCopies[cacheKey] = dest.absolutePath
        dest.absolutePath
      }.getOrNull()
    }

    /**
     * Fallback para WhatsApp que não coloca bitmap/URI utilizável na notificação.
     * Só deve ser chamado quando a notificação tiver indício de foto/imagem.
     */
    fun captureLatestImage(ctx: Context, pkg: String, aroundTs: Long): String? = synchronized(imageLock) {
        if (!hasAllFilesAccess()) return null
        val root = imageRoot(pkg)?.takeIf { it.isDirectory } ?: return null
        val cutoff = aroundTs - IMAGE_WINDOW_BACK_MS
        val ceiling = aroundTs + IMAGE_WINDOW_FORWARD_MS

        // Não sabemos (sem o aparelho) se esta versão do WhatsApp grava as imagens direto na
        // raiz ou dentro de uma subpasta de semana, como faz com as notas de voz. Varrer os
        // dois é barato e correto nos dois casos — melhor que supor um deles.
        //
        // Só subpastas com NOME NUMÉRICO (ano+semana). "WhatsApp Images" também tem `Sent/` e
        // `Private/`: varrer "qualquer diretório" faria uma imagem que VOCÊ acabou de enviar
        // competir com a recebida e, por estar mais perto no tempo, vencer o desempate.
        val dirs = buildList {
            add(root)
            root.listFiles { f -> f.isDirectory && WEEK_DIR.matches(f.name) }
                ?.sortedByDescending { it.name }
                ?.take(2)
                ?.let(::addAll)
        }

        // Um arquivo cujo mtime é de agora mesmo provavelmente ainda está sendo baixado; copiá-lo
        // produz uma imagem truncada, e como o retry para no primeiro sucesso ninguém corrige
        // depois. Exigimos que ele esteja parado há FILE_SETTLE_MS.
        val settled = System.currentTimeMillis() - FILE_SETTLE_MS

        val candidate = dirs
            .flatMap { dir -> dir.listFiles { f -> f.isFile && isImageFile(f) }?.toList() ?: emptyList() }
            .filter { it.lastModified() in cutoff..ceiling && it.lastModified() <= settled && key(it) !in consumed }
            .minByOrNull { kotlin.math.abs(it.lastModified() - aroundTs) }
            ?: return null

        return runCatching {
            val dest = File(Retention.imageDir(ctx), "img-$aroundTs-${candidate.name}")
            candidate.copyTo(dest, overwrite = true)
            consumed.add(key(candidate))
            dest.absolutePath
        }.getOrNull()
    }

    fun captureLatestVideo(ctx: Context, pkg: String, aroundTs: Long): String? = synchronized(imageLock) {
        if (!hasAllFilesAccess()) return null
        val root = videoRoot(pkg)?.takeIf { it.isDirectory } ?: return null
        val cutoff = aroundTs - IMAGE_WINDOW_BACK_MS
        val ceiling = aroundTs + IMAGE_WINDOW_FORWARD_MS
        val dirs = buildList {
            add(root)
            root.listFiles { f -> f.isDirectory && WEEK_DIR.matches(f.name) }
                ?.sortedByDescending { it.name }
                ?.take(2)
                ?.let(::addAll)
        }
        val settled = System.currentTimeMillis() - FILE_SETTLE_MS
        val candidate = dirs
            .flatMap { dir -> dir.listFiles { f -> f.isFile && isVideoFile(f) }?.toList() ?: emptyList() }
            .filter { it.lastModified() in cutoff..ceiling && it.lastModified() <= settled && key(it) !in consumed }
            .minByOrNull { kotlin.math.abs(it.lastModified() - aroundTs) }
            ?: return null
        return runCatching {
            val dest = File(videoDir(ctx), "video-$aroundTs-${candidate.name}")
            candidate.copyTo(dest, overwrite = true)
            consumed.add(key(candidate))
            dest.absolutePath
        }.getOrNull()
    }

    /** Subpasta de semana do WhatsApp (ex.: `202635`). Exclui `Sent/` e `Private/`. */
    private val WEEK_DIR = Regex("^\\d{4,8}$")

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

    private fun isImageFile(f: File): Boolean = f.extension.lowercase() in IMAGE_EXTENSIONS

    private val VIDEO_EXTENSIONS = setOf("mp4", "3gp", "mkv", "webm", "avi", "mov")

    private fun isVideoFile(f: File): Boolean = f.extension.lowercase() in VIDEO_EXTENSIONS

    private fun key(f: File): String = "${f.absolutePath}:${f.lastModified()}"

    /** Áudio sem identidade forte: janelas deliberadamente conservadoras para não cruzar contatos. */
    private const val VOICE_WINDOW_BACK_MS = 3_000L
    private const val VOICE_WINDOW_FORWARD_MS = 12_000L
    private const val VOICE_MAX_MATCH_DELTA_MS = 6_000L
    private const val VOICE_MIN_SEPARATION_MS = 1_500L

    private const val IMAGE_WINDOW_BACK_MS = 15_000L

    /** Quanto tempo um arquivo precisa estar sem escrita para ser considerado baixado por inteiro. */
    private const val FILE_SETTLE_MS = 1_500L

    /**
     * Escada de retry da varredura de imagem — fonte única, consumida pelo
     * NotifListenerService. Cumulativo: 1,5 / 3 / 6 / 12 s depois do postTime.
     *
     * S2 do concílio: a primeira tentativa era em t+0,3 s, e o filtro de estabilização exige
     * mtime ≤ agora − 1,5 s. Em t+0,3 s isso significa mtime ≤ t−1,2 s: a primeira varredura
     * só conseguia devolver arquivo ANTERIOR à notificação — a coincidência temporal que a
     * #17 proíbe, entrando justamente pela porta construída para evitá-la. A primeira
     * tentativa agora não roda antes de FILE_SETTLE_MS.
     */
    val IMAGE_RETRY_DELAYS_MS = longArrayOf(1_500, 1_500, 3_000, 6_000)

    /**
     * Janela adiante: **derivada** da escada de retry, não escrita à mão.
     *
     * S2 do concílio: as três grandezas (janela, estabilização, escada) foram escritas em
     * momentos diferentes e ficaram contraditórias — a janela declarada de 12 s valia 9 s de
     * fato, porque a última varredura acontecia em t+10,5 s e nada com mtime posterior a
     * t+9 s podia ter estabilizado. Agora o teto é o que a última varredura consegue mesmo
     * enxergar, por construção: nenhum comentário precisa manter isso alinhado.
     */
    private val IMAGE_WINDOW_FORWARD_MS = IMAGE_RETRY_DELAYS_MS.sum() - FILE_SETTLE_MS

    fun videoDir(ctx: Context): File =
        File(ctx.filesDir, "notif-videos").apply { mkdirs() }
}
