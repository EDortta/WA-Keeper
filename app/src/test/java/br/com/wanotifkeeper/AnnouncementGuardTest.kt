package br.com.wanotifkeeper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncementGuardTest {

    @Test
    fun `sending e anunciado uma vez por operacao`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "Sending…", 1_000))
        assertFalse(guard.shouldAnnounce("com.whatsapp", "Ana", "Sending...", 5_000))
    }

    @Test
    fun `variantes localizadas do envio de video sao um unico anuncio`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "WhatsApp", "Sending video to Clipboard", 1_000))
        assertFalse(guard.shouldAnnounce("com.whatsapp", "WhatsApp", "Enviando 1 vídeo", 1_050))
    }

    @Test
    fun `sending volta a poder ser anunciado depois da janela`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "Enviando", 1_000))
        assertTrue(
            guard.shouldAnnounce(
                "com.whatsapp",
                "Ana",
                "Enviando",
                1_000 + AnnouncementGuard.SENDING_TTL_MS + 1
            )
        )
    }

    @Test
    fun `localizacao repetida nao e relida`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "📍 Localização", 1_000))
        assertFalse(guard.shouldAnnounce("com.whatsapp", "Ana", "Localização", 8_000))
    }

    @Test
    fun `nova notificacao de localizacao continua permitida`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "Location", 1_000, 101L))
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "Location", 2_000, 102L))
    }

    @Test
    fun `repost com outra chave da mesma mensagem nao e relido`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "Enviando um vídeo", 1_000, 101L))
        assertFalse(guard.shouldAnnounce("com.whatsapp", "Ana", "Enviando vídeo", 5_000, 101L))
    }

    @Test
    fun `localizacao sem timestamp tambem usa identidade da mensagem`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "📍 Localização", 1_000))
        assertFalse(guard.shouldAnnounce("com.whatsapp", "Ana", "Localização", 8_000))
    }

    @Test
    fun `mensagem comum nao sofre cooldown adicional`() {
        val guard = AnnouncementGuard()
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "ok", 1_000))
        assertTrue(guard.shouldAnnounce("com.whatsapp", "Ana", "ok", 1_100))
    }
}
