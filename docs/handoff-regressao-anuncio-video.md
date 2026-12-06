# Handoff: anúncio repetido ao enviar vídeo

## Objetivo

Corrigir a regressão em que o WA-Keeper anuncia várias vezes a mesma mensagem quando um vídeo é enviado pelo WhatsApp. O comportamento esperado é um único aviso, como ocorria antes.

## Resultado da correção (2026-12-06)

Status: DEVICE-VALIDATED.

- A captura sanitizada confirmou que o WhatsApp atualiza a mesma notificação de progresso
  `sending_media@1` com a mesma chave, sem `MessagingStyle`, mas com texto diferente.
- `RepostGuard` agora usa a chave da notificação **somente** para progresso sem
  `MessagingStyle`; a chave é esquecida na remoção da notificação. Conversas normais continuam
  usando a identidade por mensagem e mensagens consecutivas iguais permanecem permitidas.
- `AnnouncementGuard` reconhece os dois rótulos localizados observados para o mesmo envio.
- Na repetição no A15, a primeira atualização do vídeo foi `decision=new` e a segunda,
  356 ms depois e com hash de texto distinto, foi `decision=drop`; houve uma única decisão AUTO
  de TTS para a operação de progresso. Ver
  `evidence/device-screen/video-regression-after-fix-sanitized.txt`.
- `bash scripts/build.sh --lab --debug` e `bash scripts/build.sh --lab --release` passaram,
  incluindo a suíte unitária. O APK release foi instalado por `adb install -r`, sem limpar dados.

## Estado do trabalho

- A regressão foi reproduzida no A15 conectado por ADB (`RX8Y903RVWD`).
- O grupo de teste é `Clipboard`. Estava arquivado e foi desarquivado pelo operador.
- Foi enviado um vídeo existente na galeria (48 s) para esse grupo.
- O `dumpsys notification` registrou, na agregação corrente do WhatsApp, 21 atualizações da notificação (`numUpdatedByApp=21`).
- No logcat aparecem dois registros `WAK-TtsLocation: decision=AUTO allowed=true ... manual=true`, seguidos de dois `WAK-Audio: TTS speak result=0` e duas sínteses do Google TTS com cerca de 30 ms de intervalo. Portanto o teste confirmou pelo menos duas falas para o envio.
- Ainda não foi feita nenhuma correção nesta regressão nem uma segunda reprodução após correção.

## Evidências da reprodução

- `evidence/device-screen/video-regression-sent.png`: tela após tocar em enviar.
- `evidence/device-screen/video-regression-logcat.txt`: recorte do logcat após limpar o buffer antes do envio. Contém linhas de sistema/WhatsApp além das do WA-Keeper; filtrar por `WAK-TtsLocation`, `WAK-Audio`, `NotifListener` e Google TTS.
- `evidence/device-screen/video-regression-notifications.txt`: `dumpsys notification` após o envio; contém dados de notificações e deve ser tratado como evidência local sensível, não publicar sem sanitizar.
- Outras capturas `video-regression-*` documentam as telas do WhatsApp antes e durante a seleção. Não são necessárias para entender a lógica.

## Hipótese técnica a verificar

O `NotifListenerService` obtém o timestamp da última mensagem de `Notification.EXTRA_MESSAGES` e chama `RepostGuard.classify(package, sender, text, messageTime, ...)`. A chave exata em `RepostGuard` é `package|sender|messageTime|text`. As atualizações da mesma notificação podem mudar texto ou timestamp, fazendo o mesmo envio parecer uma mensagem nova. O `AnnouncementGuard` atual só deduplica estados transitórios (`Sending…` e localização); mensagens normais e rótulos de vídeo passam direto.

Ver arquivos:

- `app/src/main/java/br/com/wanotifkeeper/NotifListenerService.kt` — extração de `lastMessageTimestamp`, classificação e fala.
- `app/src/main/java/br/com/wanotifkeeper/RepostGuard.kt` — chave de identidade e janela de deduplicação.
- `app/src/main/java/br/com/wanotifkeeper/AnnouncementGuard.kt` — guard de fala atual, limitado a estados transitórios.
- `app/src/test/java/br/com/wanotifkeeper/RepostGuardTest.kt` e `AnnouncementGuardTest.kt` — testes existentes.

Não assumir que a causa é o horário de postagem do vídeo. Comparar os campos reais de cada `onNotificationPosted` durante nova captura instrumentada: `sbn.key`, `postTime`, título/remetente, texto, timestamps e mensagens do MessagingStyle, tipos/URIs de mídia e identidade da conversa. Não gravar conteúdo privado bruto em evidência versionável; sanitizar texto, nomes e URIs, mantendo hashes e diferenças estruturais suficientes para comparar atualizações.

## Próximas ações

1. Ler `AGENTS.md` e `docs/validated-features.md`; preservar histórico, arquivos de mídia, preferências e banco existentes.
2. Instrumentar temporariamente o processamento de notificações com evidência coletável e sanitizada para determinar quais campos mudam entre os reposts do mesmo vídeo.
3. Corrigir a identidade/deduplicação de forma que as atualizações de uma única mensagem de vídeo produzam um anúncio, sem silenciar mensagens legítimas consecutivas iguais nem impedir anexar a mídia à linha já criada.
4. Criar/ajustar testes para: repost com texto/timestamp alterados, mensagem nova igual enviada depois, vídeo anexado em atualização e atualização repetida da mesma notificação.
5. Rodar builds e testes somente pelo compilador oficial `scripts/build.sh` (debug e release). Instalar com `adb install -r`, sem limpar dados nem desinstalar.
6. Repetir no A15 o envio de um vídeo da galeria ao grupo `Clipboard`, confirmar um único anúncio e guardar evidências sanitizadas. Realizar os smoke tests protegidos afetados pelo listener/TTS.
7. Não fazer commit, push ou deploy sem pedido explícito. O operador pediu para continuar o trabalho com Claude; este arquivo é o handoff.

## Contexto do checkout

No início do diagnóstico, checkout estava em `feature/entities-typed-api-contract`. Já havia mudanças locais não relacionadas ao reparo, incluindo a implementação de leitura por localização. Preservá-las e não sobrescrever nem incluir inadvertidamente no escopo do reparo.
